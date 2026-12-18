package io.github.viyh.healthfire.sync

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * State carried between syncs. A null [changesToken] means a backfill is
 * pending; once set, the token drives incremental syncs for [tokenTypes].
 * [backfillComplete] is true once the first backfill has finished.
 *
 * While a backfill runs, [backfillToken] holds the changes token taken at its
 * start, [backfillTokenTypes] the record types that token covers, and
 * [backfillDoneTypes] the types already exported. [backfillPartial] marks how
 * far the current type got, so an interrupted backfill resumes instead of
 * restarting. All four reset, and [changesToken] is set, when it completes.
 *
 * Empty [tokenTypes] or [backfillTokenTypes] come from state saved before
 * those fields existed; the sync treats them as the types granted now.
 */
@Serializable
data class SyncState(
    val changesToken: String? = null,
    val lastSyncAt: String? = null,
    val backfillComplete: Boolean = false,
    val backfillToken: String? = null,
    val backfillDoneTypes: List<String> = emptyList(),
    val tokenTypes: List<String> = emptyList(),
    val backfillTokenTypes: List<String> = emptyList(),
    val backfillPartial: PartialBackfill? = null,
)

/**
 * How far the backfill of [recordType] got: every record starting before
 * [resumeFrom] (RFC 3339) is uploaded, and [coverage] is their date span.
 */
@Serializable
data class PartialBackfill(
    val recordType: String,
    val resumeFrom: String,
    val coverage: TypeCoverage = TypeCoverage(),
)

/**
 * The most recent failed sync: its [reason], when it happened ([at], RFC 3339),
 * and whether WorkManager will retry it.
 */
@Serializable
data class SyncFailure(
    val reason: String,
    val at: String,
    val willRetry: Boolean,
)

private val Context.syncDataStore by preferencesDataStore(name = "sync_state")
private val SYNC_STATE = stringPreferencesKey("sync_state")
private val LAST_FAILURE = stringPreferencesKey("last_failure")

/** Persists [SyncState] in app-private storage. */
class SyncStateStore(private val context: Context) {

    /** The stored state, or a fresh [SyncState] if nothing has been saved. */
    suspend fun load(): SyncState = decode(context.syncDataStore.data.first()[SYNC_STATE])

    suspend fun save(state: SyncState) {
        context.syncDataStore.edit { it[SYNC_STATE] = Json.encodeToString(state) }
    }

    /** The last failed sync, or null if the latest sync succeeded. */
    suspend fun loadFailure(): SyncFailure? {
        val stored = context.syncDataStore.data.first()[LAST_FAILURE] ?: return null
        return runCatching { Json.decodeFromString<SyncFailure>(stored) }.getOrNull()
    }

    /** Records [failure] as the last failed sync, or clears it when null. */
    suspend fun saveFailure(failure: SyncFailure?) {
        context.syncDataStore.edit { prefs ->
            if (failure == null) {
                prefs.remove(LAST_FAILURE)
            } else {
                prefs[LAST_FAILURE] = Json.encodeToString(failure)
            }
        }
    }

    /** Clears all sync state so the next sync is a fresh full backfill. */
    suspend fun clear() {
        context.syncDataStore.edit {
            it.remove(SYNC_STATE)
            it.remove(LAST_FAILURE)
        }
    }

    internal companion object {
        /** The [SyncState] in [stored], or a fresh one if there is none or it can't be read. */
        fun decode(stored: String?): SyncState =
            stored?.let { runCatching { Json.decodeFromString<SyncState>(it) }.getOrNull() }
                ?: SyncState()
    }
}
