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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val RevocationWork = "hestia-device-revocations"
private const val MaxRefusals = 8

/** Serializes drains with a foreground reset while a request still has an outstanding reservation. */
internal val hestiaDeviceRevocationLock = Mutex()

/** An answer that trying again is unlikely to change, such as a 404 or a redirect. */
private val HestiaDeviceRequestFailure.isRefusal: Boolean
    get() = status in 300..499 && status != 408 && status != 429

/**
 * No network constraint: WorkManager's needs validated internet, which a hestia on the local network does not.
 * Attempts back off linearly, so a server that comes back after hours is still reached within minutes.
 */
internal fun hestiaDeviceRevocationRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<HestiaDeviceRevocationWorker>()
        .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, TimeUnit.MILLISECONDS)
        .build()

/** @param policy for a worker already running. */
internal suspend fun scheduleHestiaDeviceRevocations(
    context: Context,
    // It might be draining a snapshot that misses a record just written by sign-out.
    policy: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE,
) {
    val manager = WorkManager.getInstance(context)
    // A worker that has yet to start reads every record committed so far, so reconciling again adds no other.
    val waiting = setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED)
    if (manager.getWorkInfosForUniqueWorkFlow(RevocationWork).first().any { it.state in waiting }) return
    manager.enqueueUniqueWork(RevocationWork, policy, hestiaDeviceRevocationRequest()).await()
}

/** Schedules the worker for revokes already on disk, left by an enqueue that failed or never ran. */
internal suspend fun resumeHestiaDeviceRevocations(
    store: HestiaDeviceCredentialStore,
    schedule: suspend () -> Unit,
) {
    // Not while a replacement in this process holds its journal entry.
    if (HestiaDeviceReplacementLock.tryLock()) {
        try {
            store.settleRetirements()
        } finally {
            HestiaDeviceReplacementLock.unlock()
        }
    }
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

/**
 * A revoke hestia has refused [MaxRefusals] times stays on disk until the next foreground resets its budget.
 * Requests that could not reach hestia return their reservation and can retry.
 *
 * @return false when the worker should try again.
 */
internal suspend fun drainHestiaDeviceRevocations(
    store: HestiaDeviceCredentialStore,
    api: HestiaDeviceExchangeApi,
): Boolean = hestiaDeviceRevocationLock.withLock {
    val pending = store.readRevocations()
    var settled = pending.complete
    for (credential in pending.credentials) {
        val attempt = store.reserveRevocationAttempt(credential, MaxRefusals) ?: continue
        val outcome = try {
            api.revoke(credential)
        } catch (failure: HestiaFailure) {
            val retry = if (failure.kind == HestiaFailureKind.Redirect) attempt < MaxRefusals
                else store.refundRevocationAttempt(credential, attempt)
            if (retry) settled = false
            continue
        } catch (failure: HestiaDeviceRequestFailure) {
            val retry = if (failure.isRefusal) attempt < MaxRefusals else store.refundRevocationAttempt(credential, attempt)
            if (retry) settled = false
            continue
        }
        val recorded = when (outcome) {
            HestiaDeviceRevocation.Done ->
                store.clearIfCurrent(credential) != HestiaDeviceCredentialRemoval.Unavailable
            HestiaDeviceRevocation.Expired -> store.expire(credential)
        }
        if ((!recorded || !store.dropRevocation(credential)) && store.refundRevocationAttempt(credential, attempt)) {
            settled = false
        }
    }
    settled
}
