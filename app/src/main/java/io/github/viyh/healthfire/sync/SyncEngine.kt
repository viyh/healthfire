package io.github.viyh.healthfire.sync

import android.util.Log
import androidx.health.connect.client.records.Record
import com.google.firebase.storage.StorageException
import io.github.viyh.healthfire.envelope.EnvelopeMapper
import io.github.viyh.healthfire.envelope.HcEnvelope
import io.github.viyh.healthfire.envelope.JsonlFile
import io.github.viyh.healthfire.envelope.JsonlWriter
import io.github.viyh.healthfire.firebase.AuthManager
import io.github.viyh.healthfire.firebase.StorageUploader
import io.github.viyh.healthfire.hc.HcAvailability
import io.github.viyh.healthfire.hc.HealthConnectGateway
import io.github.viyh.healthfire.hc.RecordTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.reflect.KClass

/** Outcome of a sync run. */
sealed interface SyncResult {
    data class Success(val recordsExported: Int) : SyncResult

    /**
     * A sync did not complete. [retryable] is true for transient faults (a
     * network or Health Connect read error), and false for faults that re-running
     * cannot fix (not signed in, no permissions, or Storage access denied).
     */
    data class Failure(val reason: String, val retryable: Boolean) : SyncResult

    /** Another sync was already running, so this one did nothing. */
    data object Skipped : SyncResult

    /** The user stopped the sync before it finished. */
    data object Stopped : SyncResult
}

/** Live progress of the running sync, for the UI to observe. */
sealed interface SyncProgress {
    /** No sync is running. */
    data object Idle : SyncProgress

    /**
     * A sync is in progress. For a backfill, [recordTypesDone]/[recordTypesTotal]
     * and [currentType] track the per-type sweep; [currentDate] is the latest
     * record date reached. The counts move with every record.
     */
    data class Running(
        val backfill: Boolean,
        val recordTypesTotal: Int = 0,
        val recordTypesDone: Int = 0,
        val currentType: String? = null,
        val currentDate: String? = null,
        val recordsExported: Int = 0,
        val filesUploaded: Int = 0,
    ) : SyncProgress
}

/**
 * Orchestrates a sync: read Health Connect, wrap each record in an envelope,
 * and upload it as JSON Lines in size-capped files per record type. The first
 * run backfills history and takes a changes token; later runs export what
 * Health Connect reports as changed, and backfill record types granted since.
 * Progress is saved after every upload, so an interrupted sync resumes with
 * at most one file's worth of records sent again.
 */
class SyncEngine(
    private val gateway: HealthConnectGateway,
    private val authManager: AuthManager,
    private val uploader: StorageUploader,
    private val stateStore: SyncStateStore,
    private val metricsStore: SyncMetricsStore,
    private val appVersion: String,
) {

    private val _progress = MutableStateFlow<SyncProgress>(SyncProgress.Idle)

    /** Live progress of the current sync, or [SyncProgress.Idle] when none runs. */
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    private val lock = Mutex()

    @Volatile
    private var current: Job? = null

    /**
     * Runs one sync and returns its outcome; returns [SyncResult.Skipped] if
     * another sync is already running. [onBackfill] runs when a backfill
     * starts, so the caller can keep a long run alive. Never throws, except on
     * cancellation.
     */
    suspend fun sync(onBackfill: suspend () -> Unit = {}): SyncResult {
        if (!lock.tryLock()) {
            Log.i(TAG, "sync: skipped, another sync is running")
            return SyncResult.Skipped
        }
        try {
            return coroutineScope {
                val run = async { syncCatching(onBackfill) }
                current = run
                try {
                    run.await()
                } catch (e: CancellationException) {
                    // stop() cancels only the sync job; a cancelled caller rethrows.
                    if (!isActive) throw e
                    Log.i(TAG, "sync: stopped")
                    SyncResult.Stopped
                }
            }
        } finally {
            current = null
            _progress.value = SyncProgress.Idle
            lock.unlock()
        }
    }

    /** Stops the running sync, if any. A backfill resumes from its checkpoint. */
    fun stop() {
        current?.cancel()
    }

    private suspend fun syncCatching(onBackfill: suspend () -> Unit): SyncResult =
        try {
            runSync(onBackfill)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "sync: failed", e)
            SyncResult.Failure(e.message ?: "Sync failed.", retryable = isTransient(e))
        }

    /**
     * Checks the preconditions, exports the latest changes, then backfills
     * what needs it: everything on the first run or after the changes token
     * expires, and otherwise only record types granted since the last backfill.
     */
    private suspend fun runSync(onBackfill: suspend () -> Unit): SyncResult {
        if (gateway.availability() != HcAvailability.AVAILABLE) {
            return SyncResult.Failure("Health Connect is not available.", retryable = false)
        }
        val personUid = authManager.uid
            ?: return SyncResult.Failure("Not signed in.", retryable = false)
        val grantedTypes = gateway.grantedRecordTypes()
        if (grantedTypes.isEmpty()) {
            return SyncResult.Failure("No Health Connect permissions granted.", retryable = false)
        }

        val exportedAt = Instant.now()
        val granted = grantedTypes.map(RecordTypes::recordTypeName)
        var state = stateStore.load()
        val token = state.changesToken
        Log.i(TAG, "sync: starting (backfill=${token == null})")
        _progress.value = SyncProgress.Running(backfill = token == null)
        var records = 0
        if (token != null) {
            val covered = state.tokenTypes.ifEmpty { granted }
            val added = granted.filter { it !in covered }
            // Taken before the current token drains, so no change falls between the two.
            val widerToken = if (added.isEmpty()) {
                null
            } else {
                gateway.getChangesToken(grantedTypes.toSet())
            }
            val draining = state.copy(tokenTypes = covered)
            val drained = drainChanges(draining, token, personUid, exportedAt)
            if (drained != null && widerToken == null) return complete(drained)
            state = if (drained == null) {
                // The token aged out (unused for more than 30 days); re-baseline
                // with a fresh backfill.
                Log.i(TAG, "incremental: token expired, re-baselining")
                SyncState(lastSyncAt = state.lastSyncAt, backfillComplete = state.backfillComplete)
            } else {
                Log.i(TAG, "sync: backfilling newly granted ${added.joinToString()}")
                records += drained
                SyncState(
                    lastSyncAt = rfc3339(exportedAt),
                    backfillComplete = state.backfillComplete,
                    backfillToken = widerToken,
                    backfillTokenTypes = granted,
                    backfillDoneTypes = covered,
                )
            }
            stateStore.save(state)
        }
        onBackfill()
        records += backfill(state, grantedTypes, personUid, exportedAt)
        return complete(records)
    }

    private fun complete(records: Int): SyncResult {
        Log.i(TAG, "sync: complete, $records datapoints exported")
        return SyncResult.Success(records)
    }

    /**
     * Exports the full history of each record type the backfill token covers,
     * one type at a time, and returns the number of records exported.
     * Resumable: the token is taken once, and progress is saved after every
     * uploaded file, so an interrupted run picks up where it stopped.
     */
    private suspend fun backfill(
        start: SyncState,
        grantedTypes: List<KClass<out Record>>,
        personUid: String,
        exportedAt: Instant,
    ): Int {
        val granted = grantedTypes.map(RecordTypes::recordTypeName)
        // Keep the original token across resumes so the first incremental sync
        // still catches whatever changed while the backfill was running.
        var state = if (start.backfillToken == null) {
            start.copy(
                backfillToken = gateway.getChangesToken(grantedTypes.toSet()),
                backfillTokenTypes = granted,
            )
        } else {
            start.copy(backfillTokenTypes = start.backfillTokenTypes.ifEmpty { granted })
        }
        stateStore.save(state)
        // Types granted after the token was taken are added by a later sync.
        val types = grantedTypes.filter {
            RecordTypes.recordTypeName(it) in state.backfillTokenTypes
        }
        updateProgress { it.copy(backfill = true, recordTypesTotal = types.size) }
        var records = 0
        types.forEachIndexed { index, type ->
            val typeName = RecordTypes.recordTypeName(type)
            updateProgress {
                it.copy(recordTypesDone = index, currentType = typeName, currentDate = null)
            }
            val position = "${index + 1}/${types.size}"
            if (typeName in state.backfillDoneTypes) {
                Log.i(TAG, "backfill: $typeName ($position) already done")
                return@forEachIndexed
            }
            val partial = state.backfillPartial?.takeIf { it.recordType == typeName }
            val from = partial?.resumeFrom ?: "the start"
            Log.i(TAG, "backfill: reading $typeName ($position) from $from")
            val exported = exportType(type, typeName, partial, personUid, exportedAt) {
                state = state.copy(backfillPartial = it)
                stateStore.save(state)
            }
            Log.i(TAG, "backfill: $typeName done ($exported records)")
            records += exported
            state = state.copy(
                backfillDoneTypes = state.backfillDoneTypes + typeName,
                backfillPartial = null,
            )
            stateStore.save(state)
        }
        updateProgress { it.copy(recordTypesDone = types.size, currentType = null) }
        stateStore.save(
            SyncState(
                changesToken = state.backfillToken,
                tokenTypes = state.backfillTokenTypes,
                lastSyncAt = rfc3339(exportedAt),
                backfillComplete = true,
            ),
        )
        return records
    }

    /**
     * Reads one record type's history from [partial]'s checkpoint, or from the
     * start, and uploads it as size-capped files, calling [checkpoint] after
     * each file. Returns the number of records exported.
     */
    private suspend fun exportType(
        type: KClass<out Record>,
        typeName: String,
        partial: PartialBackfill?,
        personUid: String,
        exportedAt: Instant,
        checkpoint: suspend (PartialBackfill) -> Unit,
    ): Int {
        val writer = JsonlWriter()
        var coverage = partial?.coverage ?: TypeCoverage()
        val pendingDays = HashSet<String>()
        var records = 0
        val from = partial?.let { Instant.parse(it.resumeFrom) } ?: BACKFILL_START
        gateway.readPaged(type, from) { page ->
            for (record in page) {
                val envelope = envelope(record, personUid, exportedAt)
                pendingDays.add(dayOf(envelope))
                records++
                val file = writer.add(envelope) ?: continue
                uploadFile(file, personUid, exportedAt)
                coverage = coverage.extendedBy(pendingDays)
                pendingDays.clear()
                // Resume from this record's start: records sharing it may not be uploaded yet.
                val resumeFrom = EnvelopeMapper.sortTime(envelope) ?: continue
                checkpoint(PartialBackfill(typeName, rfc3339(resumeFrom), coverage))
            }
            Log.i(TAG, "backfill: $typeName +${page.size}")
        }
        writer.flush().forEach { uploadFile(it, personUid, exportedAt) }
        coverage = coverage.extendedBy(pendingDays)
        if (coverage.days > 0) {
            recordMetrics(emptyMap(), mapOf(typeName to coverage), exportedAt)
        }
        return records
    }

    /**
     * Exports the records changed since [token] one page at a time, saving the
     * token that follows each page once the page is uploaded. Returns the
     * number of records exported, or null if the token has expired.
     */
    private suspend fun drainChanges(
        start: SyncState,
        token: String,
        personUid: String,
        exportedAt: Instant,
    ): Int? {
        var state = start
        var records = 0
        val completed = gateway.changesSince(token) { upserted, nextToken ->
            Log.i(TAG, "incremental: ${upserted.size} changed records")
            val writer = JsonlWriter()
            val days = HashMap<String, MutableSet<String>>()
            for (record in upserted) {
                val envelope = envelope(record, personUid, exportedAt)
                days.getOrPut(envelope.record_type) { HashSet() }.add(dayOf(envelope))
                writer.add(envelope)?.let { uploadFile(it, personUid, exportedAt) }
            }
            writer.flush().forEach { uploadFile(it, personUid, exportedAt) }
            recordMetrics(
                emptyMap(),
                days.mapValues { TypeCoverage().extendedBy(it.value) },
                exportedAt,
            )
            records += upserted.size
            state = state.copy(changesToken = nextToken)
            stateStore.save(state)
        }
        if (!completed) return null
        stateStore.save(state.copy(lastSyncAt = rfc3339(exportedAt)))
        return records
    }

    /** Wraps [record] in an envelope and advances the live progress. */
    private fun envelope(record: Record, personUid: String, exportedAt: Instant): HcEnvelope {
        val envelope = EnvelopeMapper.toEnvelope(record, personUid, exportedAt, appVersion)
        updateProgress {
            it.copy(
                recordsExported = it.recordsExported + 1,
                currentDate = laterDate(it.currentDate, envelope.recorded_at),
            )
        }
        return envelope
    }

    /** Uploads [file], adds it to the metrics, and advances the file count. */
    private suspend fun uploadFile(file: JsonlFile, personUid: String, exportedAt: Instant) {
        uploader.upload(file, personUid, exportedAt)
        val bytes = file.jsonl.toByteArray(Charsets.UTF_8).size.toLong()
        val metrics = TypeMetrics(files = 1, records = file.recordCount, bytes = bytes)
        recordMetrics(mapOf(file.recordType to metrics), emptyMap(), exportedAt)
        updateProgress { it.copy(filesUploaded = it.filesUploaded + 1) }
    }

    /** Atomically applies [transform] to the progress state while a sync runs. */
    private fun updateProgress(transform: (SyncProgress.Running) -> SyncProgress.Running) {
        _progress.update { current ->
            if (current is SyncProgress.Running) transform(current) else current
        }
    }

    /** The later of a current `yyyy-MM-dd` and the date inside RFC 3339 [rfc3339]. */
    private fun laterDate(current: String?, rfc3339: String): String {
        val date = rfc3339.substringBefore('T')
        return if (current == null || date > current) date else current
    }

    /** The "yyyy-MM-dd" date the [envelope]'s record starts on. */
    private fun dayOf(envelope: HcEnvelope): String = envelope.recorded_at.substringBefore('T')

    /** Saves metrics for uploads and date coverage; a failure here does not fail the sync. */
    private suspend fun recordMetrics(
        uploads: Map<String, TypeMetrics>,
        coverage: Map<String, TypeCoverage>,
        at: Instant,
    ) {
        try {
            metricsStore.record(uploads, coverage, at)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sync: could not save metrics", e)
        }
    }

    /** Whether [error] may clear up on its own, so the sync is worth retrying. */
    private fun isTransient(error: Exception): Boolean = when (error) {
        is SecurityException -> false
        is StorageException -> error.errorCode !in PERMANENT_STORAGE_ERRORS
        else -> true
    }

    private fun rfc3339(instant: Instant): String =
        DateTimeFormatter.ISO_INSTANT.format(instant)

    private companion object {
        const val TAG = "Healthfire"

        /** Backfill horizon - earlier than typical consumer health-tracker data. */
        val BACKFILL_START: Instant = Instant.parse("2015-01-01T00:00:00Z")

        /** Storage errors that retrying cannot fix: auth, permissions, or a missing bucket. */
        val PERMANENT_STORAGE_ERRORS = setOf(
            StorageException.ERROR_NOT_AUTHENTICATED,
            StorageException.ERROR_NOT_AUTHORIZED,
            StorageException.ERROR_BUCKET_NOT_FOUND,
            StorageException.ERROR_PROJECT_NOT_FOUND,
        )
    }
}
