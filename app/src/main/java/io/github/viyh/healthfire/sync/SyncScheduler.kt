package io.github.viyh.healthfire.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.util.concurrent.TimeUnit

/** What the sync work is doing, as far as the UI needs to know. */
enum class SyncWork {
    /** Nothing is running or queued to run now. */
    IDLE,

    /** A manual sync is queued, waiting for a network. */
    WAITING,

    /** A manual sync failed and is queued to try again. */
    RETRYING,

    /** A sync is running. */
    RUNNING,
}

/**
 * Schedules Health Connect sync work: an on-demand "sync now" and an optional
 * recurring background sync. Nothing is scheduled automatically - the recurring
 * sync runs only after the user turns it on; see [SyncSettingsStore]. Its
 * interval and network policy are user-configurable; a change applies from
 * the next run.
 */
object SyncScheduler {

    private const val PERIODIC_WORK = "healthfire-periodic-sync"
    private const val MANUAL_WORK = "healthfire-manual-sync"

    /** Manual sync: the user asked for it now, so only require connectivity. */
    private val manualConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    /**
     * Enables the recurring background sync every [intervalHours] hours; the
     * first run is one interval away. With [allowMetered] off the sync waits
     * for unmetered Wi-Fi. Keeps any schedule already in place.
     */
    fun enablePeriodicSync(context: Context, intervalHours: Long, allowMetered: Boolean) =
        enqueuePeriodic(context, intervalHours, allowMetered, ExistingPeriodicWorkPolicy.KEEP)

    /**
     * Applies a changed interval or network setting to the recurring sync. A
     * sync that is running keeps going; the change applies from the next run.
     */
    fun updatePeriodicSync(context: Context, intervalHours: Long, allowMetered: Boolean) =
        enqueuePeriodic(context, intervalHours, allowMetered, ExistingPeriodicWorkPolicy.UPDATE)

    private fun enqueuePeriodic(
        context: Context,
        intervalHours: Long,
        allowMetered: Boolean,
        policy: ExistingPeriodicWorkPolicy,
    ) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (allowMetered) NetworkType.CONNECTED else NetworkType.UNMETERED,
            )
            .setRequiresBatteryNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<SyncWorker>(intervalHours, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setInitialDelay(intervalHours, TimeUnit.HOURS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            policy,
            request,
        )
    }

    /** Disables the recurring background sync. */
    fun disablePeriodicSync(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
    }

    /** Queues an immediate sync; a no-op if one is already pending or running. */
    fun syncNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(manualConstraints)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            MANUAL_WORK,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    /** The combined state of the manual and recurring sync work. */
    fun workState(context: Context): Flow<SyncWork> {
        val workManager = WorkManager.getInstance(context)
        return combine(
            workManager.getWorkInfosForUniqueWorkFlow(MANUAL_WORK),
            workManager.getWorkInfosForUniqueWorkFlow(PERIODIC_WORK),
        ) { manual, periodic ->
            val queued = manual.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
            when {
                (manual + periodic).any { it.state == WorkInfo.State.RUNNING } -> SyncWork.RUNNING
                queued == null -> SyncWork.IDLE
                queued.runAttemptCount > 0 -> SyncWork.RETRYING
                else -> SyncWork.WAITING
            }
        }
    }

    /** Cancels a queued or running manual sync. */
    fun cancelManualSync(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(MANUAL_WORK)
    }
}
