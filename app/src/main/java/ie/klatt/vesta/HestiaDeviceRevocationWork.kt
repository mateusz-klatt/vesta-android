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
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

private const val RevocationWork = "hestia-device-revocations"

/**
 * No network constraint: WorkManager's needs validated internet, which a hestia on the local network does not.
 * Attempts back off linearly, so a server that comes back after hours is still reached within minutes.
 */
internal fun hestiaDeviceRevocationRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<HestiaDeviceRevocationWorker>()
        .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, TimeUnit.MILLISECONDS)
        .build()

internal suspend fun scheduleHestiaDeviceRevocations(context: Context) {
    val manager = WorkManager.getInstance(context)
    // A worker that has yet to start reads every record committed so far, so reconciling again adds no other.
    val waiting = setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED)
    if (manager.getWorkInfosForUniqueWorkFlow(RevocationWork).first().any { it.state in waiting }) return
    // A worker already draining its snapshot might miss a record just written by sign-out.
    manager.enqueueUniqueWork(RevocationWork, ExistingWorkPolicy.APPEND_OR_REPLACE, hestiaDeviceRevocationRequest()).await()
}

/** Schedules the worker for revokes already on disk, left by an enqueue that failed or never ran. */
internal suspend fun resumeHestiaDeviceRevocations(store: HestiaDeviceCredentialStore, schedule: suspend () -> Unit) {
    val queue = store.readRevocations()
    if (queue.credentials.isNotEmpty() || !queue.complete) schedule()
}

class HestiaDeviceRevocationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (drainHestiaDeviceRevocations(HestiaDeviceCredentialStore(applicationContext), HestiaDeviceExchangeApi())) {
            Result.success()
        } else {
            Result.retry()
        }
}

internal suspend fun drainHestiaDeviceRevocations(
    store: HestiaDeviceCredentialStore,
    api: HestiaDeviceExchangeApi,
): Boolean {
    val pending = store.readRevocations()
    var settled = pending.complete
    for (credential in pending.credentials) {
        val outcome = try {
            api.revoke(credential)
        } catch (_: HestiaFailure) {
            settled = false
            continue
        } catch (_: HestiaDeviceRequestFailure) {
            settled = false
            continue
        }
        val recorded = when (outcome) {
            HestiaDeviceRevocation.Done ->
                store.clearIfCurrent(credential) != HestiaDeviceCredentialRemoval.Unavailable
            HestiaDeviceRevocation.Expired -> store.expire(credential)
        }
        if (!recorded || !store.dropRevocation(credential)) settled = false
    }
    return settled
}
