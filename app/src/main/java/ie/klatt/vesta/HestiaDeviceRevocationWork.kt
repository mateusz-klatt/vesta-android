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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
 * A revoke with [MaxRefusals] spent reservations stays on disk until the next foreground resets its budget.
 * If the counter is unavailable, defer the request until WorkManager retries.
 * Transient failures and incomplete local cleanup leave the drain unsettled. If a refund fails, its
 * reservation still counts against the automatic retry budget.
 *
 * @return false when the worker should try again.
 */
internal suspend fun drainHestiaDeviceRevocations(
    store: HestiaDeviceCredentialStore,
    api: HestiaDeviceExchangeApi,
): Boolean = hestiaDeviceRevocationLock.withLock {
    val pending = store.readRevocations(recoverCorruptInstalled = true)
    var settled = pending.complete
    for (credential in pending.credentials.distinctBy { it.origin to it.token }) {
        currentCoroutineContext().ensureActive()
        // Keep the reservation result if cancellation arrives after the counter was written.
        val reservation = withContext(NonCancellable) {
            store.reserveRevocationAttempt(credential, MaxRefusals)
        }
        val attempt = when (reservation) {
            is HestiaDeviceRevocationReservation.Reserved -> reservation.attempt
            HestiaDeviceRevocationReservation.Exhausted -> continue
            HestiaDeviceRevocationReservation.Unavailable -> {
                settled = false
                continue
            }
        }
        var refund = true
        try {
            val recorded = when (api.revoke(credential)) {
                HestiaDeviceRevocation.Done ->
                    store.clearIfCurrent(credential) != HestiaDeviceCredentialRemoval.Unavailable
                HestiaDeviceRevocation.Expired -> store.expire(credential)
            }
            refund = !recorded || !store.dropRevocation(credential)
            if (refund) settled = false
        } catch (failure: Exception) {
            val refused = when (failure) {
                is HestiaFailure -> failure.kind == HestiaFailureKind.Redirect
                is HestiaDeviceRequestFailure -> failure.isRefusal
                else -> throw failure
            }
            if (refused) {
                refund = false
                val confirmed = withContext(NonCancellable) { store.confirmRevocationRefusal(credential, attempt) }
                if (!confirmed || attempt != MaxRefusals) settled = false
            } else {
                settled = false
            }
        } finally {
            if (refund) {
                withContext(NonCancellable) { store.refundRevocationAttempt(credential, attempt) }
            }
        }
    }
    settled
}
