package io.github.viyh.healthfire

import android.app.Application
import android.util.Log
import io.github.viyh.healthfire.firebase.FirebaseConfig
import io.github.viyh.healthfire.firebase.FirebaseRuntime
import io.github.viyh.healthfire.sync.SyncNotifications
import io.github.viyh.healthfire.sync.SyncSchedule
import io.github.viyh.healthfire.sync.SyncScheduler
import kotlinx.coroutines.runBlocking

/**
 * Application entry point. Owns the [AppContainer] of app-scoped dependencies
 * and brings up Firebase from a previously imported config. Sync is never
 * started from here - it runs only on an explicit request, or on the
 * background schedule once the user turns that on.
 */
class HealthfireApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Reads the saved config and sync settings once, before any worker runs.
        val (config, schedule) = runBlocking {
            container.firebaseConfigStore.load() to container.syncSettingsStore.schedule()
        }
        config?.let { initializeFirebase(it) }
        SyncNotifications.ensureChannel(this)
        reconcileAutoSync(schedule)
    }

    /** Initializes Firebase from a previously imported [config]. */
    private fun initializeFirebase(config: FirebaseConfig) {
        runCatching { FirebaseRuntime.initialize(this, config) }
            .onFailure { Log.e("Healthfire", "Firebase initialization failed", it) }
    }

    /**
     * Brings WorkManager's recurring sync in line with the saved [schedule], so
     * a schedule left over from a previous install does not run unbidden.
     */
    private fun reconcileAutoSync(schedule: SyncSchedule) {
        if (schedule.enabled) {
            SyncScheduler.enablePeriodicSync(
                this, schedule.intervalHours.toLong(), schedule.onMetered,
            )
        } else {
            SyncScheduler.disablePeriodicSync(this)
        }
    }
}
