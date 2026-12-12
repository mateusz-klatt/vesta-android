package ie.klatt.vesta

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.WorkerParameters
import androidx.work.await
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val AlarmTokenInvalidationWork = "alarm-push-invalidation"

/** Deleting an FCM token needs the internet. Attempts back off linearly, as the device revokes do. */
internal fun alarmTokenInvalidationRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<AlarmTokenInvalidationWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS, TimeUnit.MILLISECONDS)
        .build()

/** Replaces an earlier worker, which may have found nothing owed just before this deletion became so. */
internal fun scheduleAlarmTokenInvalidation(context: Context) {
    WorkManager.getInstance(context)
        .enqueueUniqueWork(AlarmTokenInvalidationWork, ExistingWorkPolicy.REPLACE, alarmTokenInvalidationRequest())
}

/**
 * On a process start: resumes a deletion or replacement in case the process died before WorkManager stored the job.
 * A job already stored keeps its place and its backoff.
 */
internal suspend fun resumeAlarmTokenInvalidation(context: Context) {
    val owed = try {
        val prefs = SharedAlarmPushPreferences(context)
        prefs.invalidationPending || prefs.registrationRecoveryPending
    } catch (_: Exception) {
        // Storage that is locked now may hold one; the worker finds out.
        true
    }
    if (!owed) return
    WorkManager.getInstance(context)
        .enqueueUniqueWork(AlarmTokenInvalidationWork, ExistingWorkPolicy.KEEP, alarmTokenInvalidationRequest())
        .await()
}

/** Deletes an FCM token an account left behind and retries its replacement once alarm access is available. */
class AlarmTokenInvalidationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val host = applicationContext as? AlarmPushHost ?: return Result.success()
        val settled = try {
            withContext(Dispatchers.Main.immediate) { host.alarmPush.retryInvalidation() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Storage that is locked now can be read later.
            false
        }
        return if (settled) Result.success() else Result.retry()
    }
}
