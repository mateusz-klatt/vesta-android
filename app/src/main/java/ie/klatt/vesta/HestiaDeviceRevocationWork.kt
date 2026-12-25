package ie.klatt.vesta

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val RevocationWork = "hestia-device-revocations"

private val revocationScheduleLock = Mutex()

/** In the worker's result: entries that nothing can read are set aside, and keep their bearers out of use. */
internal const val RevocationsSetAside = "set_aside"

/**
 * No network constraint: WorkManager's needs validated internet, which a hestia on the local network does not.
 * Attempts back off linearly, so a server that comes back after hours is still reached within minutes.
 */
internal fun hestiaDeviceRevocationRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<HestiaDeviceRevocationWorker>()
        .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, TimeUnit.MILLISECONDS)
        .build()

/**
 * @param policy for a worker already running; [ExistingWorkPolicy.KEEP] also keeps a waiting worker's backoff,
 *   for a process start that committed no new record.
 */
internal suspend fun scheduleHestiaDeviceRevocations(
    context: Context,
    // It might be draining a snapshot that misses a record just written by sign-out.
    policy: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE,
) {
    revocationScheduleLock.withLock {
        val manager = WorkManager.getInstance(context)
        val effectivePolicy = if (policy == ExistingWorkPolicy.KEEP) {
            ExistingWorkPolicy.KEEP
        } else {
            val waiting = setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED)
            val pending = manager.getWorkInfosForUniqueWorkFlow(RevocationWork).first().filter { it.state in waiting }
            when {
                // A waiting worker with prior attempts is sitting on linear backoff; replace it so a new revoke runs at once.
                pending.any { it.runAttemptCount > 0 } -> ExistingWorkPolicy.REPLACE
                // A worker that has yet to start reads every record committed so far, so reconciling again adds no other.
                pending.isNotEmpty() -> return
                else -> policy
            }
        }
        manager.enqueueUniqueWork(RevocationWork, effectivePolicy, hestiaDeviceRevocationRequest()).await()
    }
}

/**
 * Schedules the worker for revokes already on disk, left by an enqueue that failed or never ran. Exhausted ones wait
 * for the person to open the app.
 */
internal suspend fun resumeHestiaDeviceRevocations(
    store: HestiaDeviceCredentialStore,
    schedule: suspend () -> Unit,
) {
    val pass = store.reconcileRevocations()
    if (!pass.runnable && !pass.waiting) return
    schedule()
    store.coordinator.scheduled()
}

class HestiaDeviceRevocationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = HestiaDeviceCredentialStore(applicationContext)
        val pass = store.coordinator.drain(store, HestiaDeviceExchangeApi())
        return when {
            pass.runnable || pass.waiting -> Result.retry()
            // Not settled, but no retry can help. A failure would also fail the work a sign-out appended meanwhile.
            pass.quarantined -> Result.success(workDataOf(RevocationsSetAside to true))
            else -> Result.success()
        }
    }
}
