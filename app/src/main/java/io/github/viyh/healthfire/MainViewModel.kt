package io.github.viyh.healthfire

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.viyh.healthfire.firebase.FirebaseConfig
import io.github.viyh.healthfire.firebase.FirebaseRuntime
import io.github.viyh.healthfire.hc.HcAvailability
import io.github.viyh.healthfire.hc.RecordTypes
import io.github.viyh.healthfire.sync.MetricsLog
import io.github.viyh.healthfire.sync.SyncFailure
import io.github.viyh.healthfire.sync.SyncProgress
import io.github.viyh.healthfire.sync.SyncScheduler
import io.github.viyh.healthfire.sync.SyncSettingsStore
import io.github.viyh.healthfire.sync.SyncWork
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * UI state for [MainActivity]. The same state drives both the first-run setup
 * flow and the home screen; [setupComplete] decides which is shown.
 */
data class MainUiState(
    val loading: Boolean = true,
    val availability: HcAvailability = HcAvailability.NOT_SUPPORTED,
    val configImported: Boolean = false,
    val signedIn: Boolean = false,
    val accountEmail: String? = null,
    val grantedTypeCount: Int = 0,
    val knownTypeCount: Int = RecordTypes.ALL.size,
    val historyGranted: Boolean = false,
    val backgroundGranted: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    val lastSyncAt: String? = null,
    val backfillComplete: Boolean = false,
    val metrics: MetricsLog = MetricsLog(),
    val syncProgress: SyncProgress = SyncProgress.Idle,
    val syncWork: SyncWork = SyncWork.IDLE,
    val lastFailure: SyncFailure? = null,
    val autoSyncEnabled: Boolean = false,
    val syncIntervalHours: Int = SyncSettingsStore.DEFAULT_INTERVAL_HOURS,
    val syncOnMetered: Boolean = false,
    val notificationsAsked: Boolean = false,
) {
    val healthConnectReady: Boolean get() = availability == HcAvailability.AVAILABLE

    /** True while a sync runs or a manual sync waits to run. */
    val syncActive: Boolean
        get() = syncProgress is SyncProgress.Running || syncWork != SyncWork.IDLE
    val permissionsGranted: Boolean get() = grantedTypeCount > 0
    val setupComplete: Boolean
        get() = healthConnectReady && configImported && signedIn && permissionsGranted

    /** True when every record type plus the history and background access are granted. */
    val allPermissionsGranted: Boolean
        get() = grantedTypeCount == knownTypeCount && historyGranted && backgroundGranted
}

/**
 * Drives [MainActivity]: derives setup progress and home-screen status from the
 * app's stores and Health Connect, and runs the first-run setup actions.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as HealthfireApp
    private val container get() = app.container

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    /** The Health Connect permission set to hand to the permission request. */
    val permissionsToRequest: Set<String> = container.healthConnectGateway.readPermissions

    init {
        refresh()
        observeSyncProgress()
        observeSyncWork()
        observeAutoSync()
        observeSyncInterval()
        observeSyncOnMetered()
        observeNotificationsAsked()
    }

    /** Mirrors the sync engine's live progress into the UI state. */
    private fun observeSyncProgress() {
        viewModelScope.launch {
            var wasRunning = false
            var typesDone = 0
            container.syncEngine.progress.collect { progress ->
                _uiState.update { it.copy(syncProgress = progress) }
                val running = progress is SyncProgress.Running
                // When a sync finishes, pull the fresh sync state and metrics.
                if (wasRunning && !running) refresh()
                // Each finished record type writes its metrics; reload as it goes.
                val done = (progress as? SyncProgress.Running)?.recordTypesDone ?: 0
                if (done > typesDone) refreshMetrics()
                typesDone = done
                wasRunning = running
            }
        }
    }

    /** Mirrors the WorkManager state of the sync work into the UI state. */
    private fun observeSyncWork() {
        viewModelScope.launch {
            var wasRunning = false
            SyncScheduler.workState(app).collect { work ->
                _uiState.update { it.copy(syncWork = work) }
                val running = work == SyncWork.RUNNING
                // When the work finishes, pull its outcome: sync state, metrics, and failure.
                if (wasRunning && !running) refresh()
                wasRunning = running
            }
        }
    }

    /** Reloads just the export metrics, e.g. as a backfill finishes each type. */
    private fun refreshMetrics() {
        viewModelScope.launch {
            val metrics = runCatching { container.syncMetricsStore.load() }
                .getOrDefault(MetricsLog())
            _uiState.update { it.copy(metrics = metrics) }
        }
    }

    /** Mirrors the saved background-sync preference into the UI state. */
    private fun observeAutoSync() {
        viewModelScope.launch {
            container.syncSettingsStore.autoSyncEnabled.collect { enabled ->
                _uiState.update { it.copy(autoSyncEnabled = enabled) }
            }
        }
    }

    /** Mirrors the saved background-sync interval into the UI state. */
    private fun observeSyncInterval() {
        viewModelScope.launch {
            container.syncSettingsStore.syncIntervalHours.collect { hours ->
                _uiState.update { it.copy(syncIntervalHours = hours) }
            }
        }
    }

    /** Mirrors the saved metered-network preference into the UI state. */
    private fun observeSyncOnMetered() {
        viewModelScope.launch {
            container.syncSettingsStore.syncOnMetered.collect { enabled ->
                _uiState.update { it.copy(syncOnMetered = enabled) }
            }
        }
    }

    /** Mirrors whether the app has asked for notification permission. */
    private fun observeNotificationsAsked() {
        viewModelScope.launch {
            container.syncSettingsStore.notificationsAsked.collect { asked ->
                _uiState.update { it.copy(notificationsAsked = asked) }
            }
        }
    }

    /** Records that the app has asked for notification permission. */
    fun markNotificationsAsked() {
        _uiState.update { it.copy(notificationsAsked = true) }
        viewModelScope.launch { container.syncSettingsStore.setNotificationsAsked() }
    }

    /** Re-derives the whole UI state. Safe to call on every resume. */
    fun refresh() {
        viewModelScope.launch {
            val gateway = container.healthConnectGateway
            val availability = gateway.availability()

            val config = runCatching { container.firebaseConfigStore.load() }.getOrNull()
            if (config != null && !FirebaseRuntime.isReady(app)) {
                runCatching { FirebaseRuntime.initialize(app, config) }
                    .onFailure { Log.e(TAG, "Firebase initialization failed", it) }
            }
            val configImported = config != null && FirebaseRuntime.isReady(app)
            val signedIn = configImported && container.authManager.isSignedIn

            val granted = if (availability == HcAvailability.AVAILABLE) {
                runCatching { gateway.grantedPermissions() }.getOrDefault(emptySet())
            } else {
                emptySet()
            }
            val syncState = runCatching { container.syncStateStore.load() }.getOrNull()
            val lastFailure = runCatching { container.syncStateStore.loadFailure() }.getOrNull()
            val metrics = runCatching { container.syncMetricsStore.load() }
                .getOrDefault(MetricsLog())

            _uiState.update {
                it.copy(
                    loading = false,
                    availability = availability,
                    configImported = configImported,
                    signedIn = signedIn,
                    accountEmail = if (configImported) container.authManager.email else null,
                    grantedTypeCount = RecordTypes.ALL.count { type ->
                        HealthPermission.getReadPermission(type) in granted
                    },
                    historyGranted =
                        HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted,
                    backgroundGranted =
                        HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted,
                    lastSyncAt = syncState?.lastSyncAt,
                    backfillComplete = syncState?.backfillComplete ?: false,
                    lastFailure = lastFailure,
                    metrics = metrics,
                )
            }
        }
    }

    /** Imports a google-services.json from [uri] and brings up Firebase. */
    fun importConfig(uri: Uri?) {
        if (uri == null || _uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            val error = runCatching {
                val json = app.contentResolver.openInputStream(uri)?.use { stream ->
                    stream.readBytes().decodeToString()
                } ?: error("Could not open the selected file.")
                val config = FirebaseConfig.parse(json, app.packageName)
                container.firebaseConfigStore.save(config)
                FirebaseRuntime.initialize(app, config)
            }.exceptionOrNull()
            _uiState.update { it.copy(busy = false, message = error?.message) }
            refresh()
        }
    }

    /** Runs Google sign-in; [activity] is required by Credential Manager. */
    fun signIn(activity: Activity) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            val error = container.authManager.signIn(activity).exceptionOrNull()
            _uiState.update { it.copy(busy = false, message = error?.message) }
            refresh()
        }
    }

    /** Signs out of Firebase Auth. */
    fun signOut() {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            container.authManager.signOut(app)
            _uiState.update { it.copy(busy = false) }
            refresh()
        }
    }

    /** Queues an immediate sync through WorkManager. */
    fun syncNow() {
        if (_uiState.value.syncActive) return
        _uiState.update { it.copy(message = null) }
        SyncScheduler.syncNow(app)
    }

    /** Stops the sync in progress. A backfill resumes from its checkpoint. */
    fun stopSync() {
        container.syncEngine.stop()
        SyncScheduler.cancelManualSync(app)
        val failure = _uiState.value.lastFailure
        if (failure == null || !failure.willRetry) return
        viewModelScope.launch {
            runCatching { container.syncStateStore.saveFailure(failure.copy(willRetry = false)) }
                .onFailure { Log.w(TAG, "Could not update the last sync failure", it) }
            refresh()
        }
    }

    /** Turns the recurring background sync on or off. */
    fun setAutoSync(enabled: Boolean) {
        viewModelScope.launch {
            container.syncSettingsStore.setAutoSyncEnabled(enabled)
            if (enabled) {
                val s = _uiState.value
                SyncScheduler.enablePeriodicSync(
                    app, s.syncIntervalHours.toLong(), s.syncOnMetered,
                )
            } else {
                SyncScheduler.disablePeriodicSync(app)
            }
        }
    }

    /** Sets how often the background sync runs, re-scheduling it if it is on. */
    fun setSyncInterval(hours: Int) {
        viewModelScope.launch {
            container.syncSettingsStore.setSyncIntervalHours(hours)
            if (_uiState.value.autoSyncEnabled) {
                SyncScheduler.updatePeriodicSync(app, hours.toLong(), _uiState.value.syncOnMetered)
            }
        }
    }

    /** Allows or forbids background syncs over a metered (mobile-data) network. */
    fun setSyncOnMetered(enabled: Boolean) {
        viewModelScope.launch {
            container.syncSettingsStore.setSyncOnMetered(enabled)
            if (_uiState.value.autoSyncEnabled) {
                SyncScheduler.updatePeriodicSync(
                    app, _uiState.value.syncIntervalHours.toLong(), enabled,
                )
            }
        }
    }

    /** Clears the sync checkpoint so the next sync re-exports the full history. */
    fun startOver() {
        if (_uiState.value.syncActive) return
        viewModelScope.launch {
            container.syncStateStore.clear()
            refresh()
        }
    }

    /** Clears all recorded export statistics. */
    fun resetMetrics() {
        viewModelScope.launch {
            runCatching { container.syncMetricsStore.clear() }
            refreshMetrics()
        }
    }

    /** Clears the transient status message. */
    fun dismissMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private companion object {
        const val TAG = "Healthfire"
    }
}
