package ie.klatt.vesta

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await

private const val RevocationWork = "hestia-device-revocations"

internal suspend fun scheduleHestiaDeviceRevocations(context: Context) {
    val request = OneTimeWorkRequestBuilder<HestiaDeviceRevocationWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
    // A worker already draining its snapshot might miss a record just written by sign-out.
    WorkManager.getInstance(context).enqueueUniqueWork(RevocationWork, ExistingWorkPolicy.APPEND_OR_REPLACE, request).await()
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
    val pending = store.readRevocations() ?: return false
    var settled = true
    for (credential in pending) {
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
            HestiaDeviceRevocation.Expired -> store.markExpired(credential.origin, credential.token)
        }
        if (!recorded || !store.dropRevocation(credential)) settled = false
    }
    return settled
}
