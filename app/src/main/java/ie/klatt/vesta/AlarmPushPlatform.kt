package ie.klatt.vesta

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

internal const val AlarmNotificationChannel = "alarm"
internal const val AlarmOpenAction = "ie.klatt.vesta.action.OPEN_ALARM"

/** FCM client options, from BuildConfig fields generated from the gitignored app/google-services.json. */
internal data class AlarmFcmOptions(val projectId: String, val appId: String, val apiKey: String, val senderId: String) {
    override fun toString(): String = "AlarmFcmOptions"

    companion object {
        /** Null unless every value is present: a build without the file has no FCM. */
        fun of(projectId: String, appId: String, apiKey: String, senderId: String): AlarmFcmOptions? =
            if (listOf(projectId, appId, apiKey, senderId).any(String::isBlank)) null
            else AlarmFcmOptions(projectId, appId, apiKey, senderId)

        fun fromBuildConfig(): AlarmFcmOptions? =
            of(BuildConfig.FCM_PROJECT_ID, BuildConfig.FCM_APP_ID, BuildConfig.FCM_API_KEY, BuildConfig.FCM_SENDER_ID)
    }
}

/** Initializes Firebase once from [options]. @return whether FCM can be used in this process. */
internal fun initializeAlarmFirebase(context: Context, options: AlarmFcmOptions?): Boolean {
    if (FirebaseApp.getApps(context).isNotEmpty()) return true
    if (options == null) return false
    val firebase = FirebaseOptions.Builder()
        .setProjectId(options.projectId)
        .setApplicationId(options.appId)
        .setApiKey(options.apiKey)
        .setGcmSenderId(options.senderId)
        .build()
    return try {
        FirebaseApp.initializeApp(context, firebase)
        true
    } catch (_: IllegalStateException) {
        false
    }
}

internal class FirebaseAlarmPushMessaging(private val context: Context) : AlarmPushMessaging {
    override val available: Boolean get() = FirebaseApp.getApps(context).isNotEmpty()

    override suspend fun token(): String? = if (available) FirebaseMessaging.getInstance().token.await() else null

    override suspend fun deleteToken() {
        if (available) FirebaseMessaging.getInstance().deleteToken().await()
    }
}

internal class SharedAlarmPushPreferences(context: Context) : AlarmPushPreferences {
    private val prefs = context.getSharedPreferences("alarm_push", Context.MODE_PRIVATE)

    override var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = prefs.edit().putBoolean("enabled", value).apply()

    override var account: String?
        get() = prefs.getString("account", null)
        set(value) = prefs.edit().putString("account", value).apply()

    override var origin: String?
        get() = prefs.getString("origin", null)
        set(value) = prefs.edit().putString("origin", value).apply()

    override var registeredFingerprint: String?
        get() = prefs.getString("fingerprint", null)
        set(value) = prefs.edit().putString("fingerprint", value).apply()

    // Written at once: losing it would leave an old account's alerts coming.
    override var invalidationPending: Boolean
        get() = prefs.getBoolean("invalidation_pending", false)
        set(value) {
            prefs.edit().putBoolean("invalidation_pending", value).commit()
        }

    // Written at once: a sign-out retried in a new process must still find it.
    override var unregisterOwed: String?
        get() = prefs.getString("unregister_owed", null)
        set(value) {
            prefs.edit().putString("unregister_owed", value).commit()
        }

    override val installId: String
        @Synchronized get() = prefs.getString("install_id", null) ?: newAlarmInstallId().also {
            prefs.edit().putString("install_id", it).apply()
        }
}

/** The high-importance channel alarm pushes use, also FCM's default for a push shown while Vesta is closed. */
internal fun ensureAlarmNotificationChannel(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val channel = NotificationChannel(
        AlarmNotificationChannel,
        context.getString(R.string.hestia_alarm_channel_name),
        NotificationManager.IMPORTANCE_HIGH,
    )
    manager.createNotificationChannel(channel)
}

/** An intent that opens the alarm screen. */
internal fun alarmOpenIntent(context: Context): Intent =
    Intent(context, MainActivity::class.java)
        .setAction(AlarmOpenAction)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

/**
 * Whether a launch came from an alarm notification: Vesta's own (shown in the foreground) or the one FCM shows
 * while Vesta is closed, whose tap carries FCM's message extras. Alarm alerts are the only pushes hestia sends.
 */
internal fun isAlarmNotificationLaunch(action: String?, extras: Set<String>): Boolean =
    action == AlarmOpenAction || "google.message_id" in extras

/**
 * Shows hestia's generic alert. The copy comes from hestia; Vesta adds no sensor names. Without the
 * notification permission nothing is shown. A later alert replaces only one with the same [tag].
 */
internal fun showAlarmNotification(context: Context, title: String?, body: String?, tag: String? = null): Boolean {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return false
    }
    ensureAlarmNotificationChannel(context)
    val tap = PendingIntent.getActivity(
        context,
        0,
        alarmOpenIntent(context),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val notification = NotificationCompat.Builder(context, AlarmNotificationChannel)
        .setSmallIcon(R.drawable.ic_notification_alarm)
        .setContentTitle(title?.takeIf(String::isNotBlank) ?: context.getString(R.string.app_name))
        .setContentText(body?.takeIf(String::isNotBlank) ?: context.getString(R.string.hestia_alarm_notification_text))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setCategory(NotificationCompat.CATEGORY_ALARM)
        .setAutoCancel(true)
        .setContentIntent(tap)
        .build()
    return try {
        NotificationManagerCompat.from(context).notify(tag, AlarmNotificationId, notification)
        true
    } catch (_: SecurityException) {
        false
    }
}

private const val AlarmNotificationId = 4_101
private const val RecoveryTimeoutMillis = 5_000L

/** The process-wide alarm push coordinator FCM reports to. */
internal interface AlarmPushHost {
    val alarmPush: AlarmPushCoordinator

    /** Returns once this process has ended the alerts of a sign-out that an earlier one left unfinished. */
    suspend fun awaitSignOutRecovery() = Unit

    /** Whether a sign-out recorded on this phone, perhaps still unfinished, ends its alerts. Never waits. */
    fun signOutEndsAlerts(): Boolean = false
}

/** FCM calls its service on a worker thread; the coordinator belongs to the main one. */
internal fun onMainLooper(action: () -> Unit) {
    Handler(Looper.getMainLooper()).post(action)
}

class VestaMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        val host = application as? AlarmPushHost ?: return
        onMainLooper { host.alarmPush.onNewToken() }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val app = application
        // This alert may be what started the process. FCM gives a worker thread, and time enough.
        (app as? AlarmPushHost)?.let { host ->
            runBlocking { withTimeoutOrNull(RecoveryTimeoutMillis) { host.awaitSignOutRecovery() } }
            // It may have taken too long, or failed. A slow start alone never costs an alarm.
            if (host.signOutEndsAlerts()) return
        }
        // Also checked on arrival, as the token deletion may finish before the main thread gets to it.
        if (SharedAlarmPushPreferences(app).invalidationPending) return
        // Checked and shown on the main thread, so an account change there comes wholly before or after.
        onMainLooper {
            // The token still belongs to an account that left this phone, so the alert is not for whoever uses it now.
            val preferences = SharedAlarmPushPreferences(app)
            // With alerts off there is nobody to show it to: whoever asked for it left, perhaps while this waited, and
            // the token deletion may be over already.
            if (preferences.invalidationPending || !preferences.enabled) return@onMainLooper
            val notification = message.notification
            // hestia sends the text as data from hestia#474 on, and as a notification before it. The kind keeps
            // alerts apart (a fired alarm if hestia names none), so one about Auto mode does not replace one about activity at home.
            showAlarmNotification(
                app,
                notification?.title ?: message.data["title"],
                notification?.body ?: message.data["body"],
                message.data["kind"] ?: "fired",
            )
            (app as? AlarmPushHost)?.alarmPush?.onMessageReceived()
        }
    }
}
