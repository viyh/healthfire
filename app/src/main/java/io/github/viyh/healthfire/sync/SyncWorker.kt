package io.github.viyh.healthfire.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.viyh.healthfire.HealthfireApp
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Runs one [SyncEngine] sync. WorkManager invokes this for manual "sync now"
 * requests and, when the user enables it, on the recurring schedule; see
 * [SyncScheduler].
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        Log.i(TAG, "SyncWorker: started")
        val container = (applicationContext as HealthfireApp).container

        // A backfill reads years of history and can run long; promote it to a
        // foreground service so the OS keeps it alive. Routine incremental
        // syncs are short and stay as silent background work.
        val result = container.syncEngine.sync(onBackfill = ::promoteToForeground)
        Log.i(TAG, "SyncWorker: finished - $result")
        val store = container.syncStateStore
        return when (result) {
            is SyncResult.Success -> {
                store.saveFailure(null)
                Result.success()
            }
            is SyncResult.Failure -> {
                val retry = result.retryable && runAttemptCount < MAX_RETRIES
                store.saveFailure(
                    SyncFailure(
                        reason = result.reason,
                        at = DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
                        willRetry = retry,
                    ),
                )
                if (retry) Result.retry() else Result.failure()
            }
            SyncResult.Skipped, SyncResult.Stopped -> Result.success()
        }
    }

    /** Shows the backfill notification and runs on as a foreground service, when allowed. */
    private suspend fun promoteToForeground() {
        runCatching {
            setForeground(SyncNotifications.backfillForegroundInfo(applicationContext))
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "SyncWorker: setForeground failed", it)
        }
    }

    private companion object {
        const val TAG = "Healthfire"

        /** Retries after a transient failure before giving up until the next run. */
        const val MAX_RETRIES = 4
    }
}
