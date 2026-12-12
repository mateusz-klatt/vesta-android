package ie.klatt.vesta

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
import kotlinx.coroutines.tasks.await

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

internal const val AlarmPushPreferencesName = "alarm_push"

internal class SharedAlarmPushPreferences(context: Context) : AlarmPushPreferences {
    private val prefs = context.getSharedPreferences(AlarmPushPreferencesName, Context.MODE_PRIVATE)

    override var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = prefs.edit().putBoolean("enabled", value).apply()

    override fun turnOn(): Boolean {
        val edit = prefs.edit().putBoolean("enabled", true)
        if (!enabled) edit.writeUnregisterOwed(unregisterOwed).remove("install_id")
        return edit.commit()
    }

    override fun turnOff(invalidate: Boolean, unregisterAccount: String?) {
        val edit = prefs.edit().putBoolean("enabled", false).remove("fingerprint")
        val install = installId
        val id = registrationId
        val owed = if (unregisterAccount != null && install != null) {
            AlarmPushUnregister(unregisterAccount, install, id.takeUnless { legacyProtocol })
        } else unregisterOwed
        edit.writeUnregisterOwed(owed)
            .remove("install_id").remove("registration_id").remove("registration_accepted")
            .remove("registration_legacy").remove("registration_probe_after")
        if (id != null) {
            val retired = prefs.getString("retired_registrations", "").orEmpty().split(' ').filter(String::isNotEmpty)
            edit.putString("retired_registrations", (retired + id).takeLast(16).joinToString(" "))
        }
        if (invalidate) edit.putBoolean("invalidation_pending", true)
        edit.commit()
    }

    override var account: String?
        get() = prefs.getString("account", null)
        set(value) = prefs.edit().putString("account", value).apply()

    override var loginId: String?
        get() = prefs.getString("login_id", null)
        set(value) = prefs.edit().putString("login_id", value).apply()

    override val registeredFingerprint: String?
        get() = prefs.getString("fingerprint", null)

    override val legacyProtocol: Boolean get() = prefs.getBoolean("registration_legacy", false)
    override val probeAfter: Long get() = prefs.getLong("registration_probe_after", 0L)

    val installId: String? get() = prefs.getString("install_id", null)
    val registrationId: String? get() = prefs.getString("registration_id", null)
    val registrationAccepted: Boolean get() = prefs.getBoolean("registration_accepted", false)

    private var registrationSaveFailed = false

    override fun prepareRegistration(): AlarmPushRegistration? {
        val current = installId
        val id = registrationId
        if (current != null && id != null && !registrationSaveFailed) return AlarmPushRegistration(current, id)
        val owed = unregisterOwed
        // An older build kept its install ID even with an unconfirmed DELETE.
        val retireLegacyInstall = current != null && (owed?.installId == current || invalidationPending && id == null)
        val slot = AlarmPushRegistration(current?.takeUnless { retireLegacyInstall } ?: newAlarmInstallId(), id ?: newAlarmInstallId())
        val edit = prefs.edit().putString("install_id", slot.installId).putString("registration_id", slot.id)
        if (retireLegacyInstall) {
            edit.writeUnregisterOwed(owed).putBoolean("invalidation_pending", true).remove("fingerprint")
        }
        registrationSaveFailed = !edit.commit()
        return slot.takeUnless { registrationSaveFailed }
    }

    override fun rememberUnsupported(probeAfter: Long): Boolean {
        val previousLegacy = legacyProtocol
        val previousProbe = this.probeAfter
        if (prefs.edit().putBoolean("registration_legacy", true).putLong("registration_probe_after", probeAfter).commit()) return true
        prefs.edit().putBoolean("registration_legacy", previousLegacy).putLong("registration_probe_after", previousProbe).apply()
        return false
    }

    override fun rememberRegistered(fingerprint: String, legacy: Boolean, probeAfter: Long) {
        val edit = prefs.edit().putString("fingerprint", fingerprint)
            .putBoolean("registration_legacy", legacy).putLong("registration_probe_after", probeAfter)
        if (!legacy) edit.putBoolean("registration_accepted", true)
        edit.commit()
    }

    fun rememberRegistrationEcho() {
        if (!registrationAccepted) prefs.edit().putBoolean("registration_accepted", true).commit()
    }

    fun isRetired(id: String): Boolean =
        id.isNotEmpty() && id in prefs.getString("retired_registrations", "").orEmpty().split(' ')

    fun alarmArrival(): Pair<Boolean, String?> {
        val snapshot = prefs.all
        val canShowDetails = snapshot["enabled"] == true && snapshot["invalidation_pending"] != true
        return canShowDetails to (snapshot["install_id"] as? String)
    }

    fun recordUnshownAlarm() {
        val count = prefs.getInt("unshown_alarm_count", 0).coerceIn(0, 999) + 1
        prefs.edit().putLong("unshown_alarm_time", System.currentTimeMillis())
            .putInt("unshown_alarm_count", count).commit()
    }

    // Written at once: losing it would leave an old account's alerts coming.
    override var invalidationPending: Boolean
        get() = prefs.getBoolean("invalidation_pending", false)
        set(value) {
            prefs.edit().putBoolean("invalidation_pending", value).commit()
        }

    override fun finishInvalidation(): Boolean {
        if (prefs.edit().remove("invalidation_pending").commit()) return true
        invalidationPending = true
        return false
    }

    // Written at once: a sign-out retried in a new process must still find it.
    override var unregisterOwed: AlarmPushUnregister?
        get() {
            val account = prefs.getString("unregister_owed", null) ?: return null
            val install = prefs.getString("unregister_install_id", null) ?: installId ?: return null
            return AlarmPushUnregister(account, install, prefs.getString("unregister_registration_id", null))
        }
        set(value) {
            prefs.edit().writeUnregisterOwed(value).commit()
        }

    private fun SharedPreferences.Editor.writeUnregisterOwed(value: AlarmPushUnregister?) =
        putString("unregister_owed", value?.account)
            .putString("unregister_install_id", value?.installId)
            .putString("unregister_registration_id", value?.registrationId)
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
internal fun showAlarmNotification(
    context: Context, title: String?, body: String?, tag: String? = null, openAlarm: Boolean = true,
): Boolean {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return false
    }
    ensureAlarmNotificationChannel(context)
    val manager = NotificationManagerCompat.from(context)
    if (!manager.areNotificationsEnabled() ||
        manager.getNotificationChannel(AlarmNotificationChannel)?.importance == NotificationManager.IMPORTANCE_NONE
    ) return false
    val intent = if (openAlarm) alarmOpenIntent(context) else Intent(Intent.ACTION_MAIN)
        .setClass(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val tap = PendingIntent.getActivity(
        context,
        0,
        intent,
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
        manager.notify(tag, if (openAlarm) AlarmNotificationId else NeutralAlarmNotificationId, notification)
        true
    } catch (_: SecurityException) {
        false
    }
}

private const val AlarmNotificationId = 4_101
private const val NeutralAlarmNotificationId = 4_102

/** The process-wide alarm push coordinator FCM reports to. */
internal interface AlarmPushHost {
    val alarmPush: AlarmPushCoordinator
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
        // Token deletion or a slot change may finish before the main thread gets to this push.
        val preferences = SharedAlarmPushPreferences(app)
        val (detailsOnArrival, installOnArrival) = preferences.alarmArrival()
        onMainLooper {
            val id = message.data["registration_id"]
            val matches = id != null && id == preferences.registrationId
            val shown = when {
                !preferences.enabled || id != null && preferences.isRetired(id) -> false
                !detailsOnArrival || preferences.invalidationPending ||
                    id == null && installOnArrival != null && installOnArrival != preferences.installId ||
                    !matches && (id != null || preferences.registrationAccepted) ->
                    showAlarmNotification(
                        app, null, app.getString(R.string.hestia_alarm_notification_check), openAlarm = false,
                    )
                else -> {
                    if (matches) preferences.rememberRegistrationEcho()
                    val notification = message.notification
                    val posted = showAlarmNotification(
                        app,
                        notification?.title ?: message.data["title"],
                        notification?.body ?: message.data["body"],
                        message.data["kind"] ?: "fired",
                    )
                    (app as? AlarmPushHost)?.alarmPush?.onMessageReceived()
                    posted
                }
            }
            if (!shown) preferences.recordUnshownAlarm()
        }
    }
}
