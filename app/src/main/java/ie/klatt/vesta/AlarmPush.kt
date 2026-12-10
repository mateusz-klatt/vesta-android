package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Firebase Cloud Messaging, or nothing when this build has no FCM configuration. */
internal interface AlarmPushMessaging {
    /** False without app/google-services.json at build time: the toggle stays hidden. */
    val available: Boolean

    /** The current FCM token, or null when FCM cannot give one now. */
    suspend fun token(): String?

    /** Invalidates the FCM token, so hestia's next send to it is refused and the registration revoked. */
    suspend fun deleteToken()
}

/**
 * What this phone remembers about alarm push. The FCM token itself is never stored: only a fingerprint of the
 * registration hestia accepted, so a changed token is sent again.
 */
internal interface AlarmPushPreferences {
    var enabled: Boolean
    /** A one-way key of the (origin, actor) the intent belongs to. */
    var account: String?
    var registeredFingerprint: String?
    /** A random per-installation id, created on first use. */
    val installId: String
}

internal class MemoryAlarmPushPreferences(override val installId: String = newAlarmInstallId()) : AlarmPushPreferences {
    override var enabled = false
    override var account: String? = null
    override var registeredFingerprint: String? = null
}

/** As iOS AlarmPushRegistrar.Notice. */
internal enum class AlarmPushNotice(@StringRes val message: Int) {
    PermissionDenied(R.string.hestia_alarm_notifications_denied),
    Failed(R.string.hestia_alarm_notifications_failed),
    Unavailable(R.string.hestia_alarm_notifications_unavailable),
}

internal data class AlarmPushUi(
    /** FCM is configured and the account has alarm.view. */
    val visible: Boolean = false,
    val enabled: Boolean = false,
    /** A toggle change is in flight; the switch is disabled so a double tap acts once. */
    val busy: Boolean = false,
    /** The screen should launch the POST_NOTIFICATIONS request now. */
    val requestPermission: Boolean = false,
    val notice: AlarmPushNotice? = null,
)

/**
 * Registers this phone for hestia's alarm push (#441) once the person opts in, as iOS AlarmPushRegistrar does.
 *
 * Turning the toggle on asks Android for the notification permission and, only if it is granted, posts the FCM
 * token to hestia with the manager session; a new token from FCM is posted again. Turning it off, unpairing, and
 * signing out delete the registration on hestia first, then delete the FCM token. Each stop advances the
 * generation, so a late response changes nothing.
 */
@MainThread
internal class AlarmPushCoordinator(
    private val store: AlarmPushPreferences,
    private val messaging: AlarmPushMessaging,
    private val registrar: AlarmPushRegistrar,
    private val scope: CoroutineScope,
    private val notificationsAllowed: () -> Boolean,
) {
    private val mutableUi = MutableStateFlow(AlarmPushUi(enabled = store.enabled))
    val ui = mutableUi.asStateFlow()

    private var session: HestiaSession? = null
    private var allowed = false
    private var generation = 0L
    private var desiredToken: String? = null
    private var upload: Job? = null
    /** A POST was sent in this generation, so hestia may hold a registration even if it was not confirmed. */
    private var mayBeRegistered = store.registeredFingerprint != null

    /**
     * The signed-in session and whether its capabilities grant alarm.view. [known] is a resolved check, so a
     * missing grant stops push locally (hestia would refuse the delete without it).
     */
    fun onAccess(session: HestiaSession?, allowed: Boolean, known: Boolean) {
        val changed = session !== this.session
        this.session = session
        this.allowed = allowed && session != null
        if (session != null) bind(alarmAccountKey(session.origin, session.user))
        if (known && session != null && !allowed && store.enabled) stop(null)
        publish()
        if (changed) refresh()
    }

    /** The **Alarm notifications** toggle. */
    fun setEnabled(enabled: Boolean) {
        val current = mutableUi.value
        if (current.busy || enabled == store.enabled || !current.visible) return
        if (!enabled) {
            stop(session)
            return
        }
        mutableUi.value = current.copy(notice = null)
        if (notificationsAllowed()) enable() else mutableUi.value = mutableUi.value.copy(requestPermission = true, busy = true)
    }

    fun onPermissionLaunchStarted() {
        mutableUi.value = mutableUi.value.copy(requestPermission = false)
    }

    fun onPermissionResult(granted: Boolean) {
        mutableUi.value = mutableUi.value.copy(requestPermission = false, busy = false)
        // Nothing is registered or sent without permission.
        if (!granted) {
            mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.PermissionDenied)
            return
        }
        enable()
    }

    /** Foreground or a new session: ask FCM for the current token. It is posted only if it changed. */
    fun refresh() {
        if (!store.enabled || !allowed || session == null) return
        val ticket = generation
        scope.launch {
            val token = fetchToken() ?: return@launch
            if (ticket != generation) return@launch
            offer(token)
        }
    }

    /** FCM issued a new token. Called from any thread. */
    fun onNewToken(token: String) {
        scope.launch { if (store.enabled) offer(token) }
    }

    /**
     * Toggle off, unpair, sign-out, or a removed grant: clear the intent, delete the registration on hestia with
     * [target] when there is one, then delete the FCM token. Returns the cleanup, which a sign-out awaits before it
     * revokes the session it uses.
     */
    fun stop(target: HestiaSession?): Job? {
        val deleting = mayBeRegistered || upload != null
        generation++
        val ticket = generation
        upload?.cancel()
        upload = null
        desiredToken = null
        store.enabled = false
        store.registeredFingerprint = null
        mayBeRegistered = false
        mutableUi.value = mutableUi.value.copy(enabled = false, notice = null, requestPermission = false, busy = false)
        if (!messaging.available) return null
        val installId = store.installId
        return scope.launch {
            if (deleting && target != null) {
                try {
                    registrar.unregister(target, installId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Deleting the FCM token below still ends delivery: hestia revokes a refused token.
                }
            }
            // A re-enable while the delete was in flight keeps its own token.
            if (ticket != generation || store.enabled) return@launch
            try {
                messaging.deleteToken()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Unit
            }
        }
    }

    /** Ties the intent to one (origin, actor): another account or server never inherits it. */
    private fun bind(account: String) {
        val bound = store.account
        if (bound != null && bound != account && (store.enabled || store.registeredFingerprint != null)) {
            // The old account's session is gone; deleting the FCM token ends its deliveries.
            stop(null)
        }
        store.account = account
    }

    private fun enable() {
        if (!allowed || session == null) return
        store.enabled = true
        mutableUi.value = mutableUi.value.copy(enabled = true, notice = null)
        refresh()
    }

    private suspend fun fetchToken(): String? = try {
        messaging.token()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }.also { if (it == null && store.enabled) mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed) }

    private fun offer(token: String) {
        desiredToken = token
        if (upload != null) return
        val ticket = generation
        upload = scope.launch {
            try {
                uploadLoop(ticket)
            } finally {
                if (ticket == generation) upload = null
            }
        }
    }

    private suspend fun uploadLoop(ticket: Long) {
        while (ticket == generation) {
            val token = desiredToken ?: return
            val target = session
            if (!store.enabled || !allowed || target == null) return
            val fingerprint = fingerprint(target, token)
            if (store.registeredFingerprint == fingerprint) {
                if (desiredToken == token) desiredToken = null
                continue
            }
            mayBeRegistered = true
            val result = try {
                registrar.register(target, store.installId, token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AlarmPushResult.Retry
            }
            if (ticket != generation) return
            when (result) {
                AlarmPushResult.Done -> {
                    // Only the origin this POST used is recorded; another server posts again.
                    if (session?.origin == target.origin) store.registeredFingerprint = fingerprint
                    if (desiredToken == token) desiredToken = null
                    mutableUi.value = mutableUi.value.copy(notice = null)
                }
                AlarmPushResult.Unavailable, AlarmPushResult.Rejected -> {
                    // An older hestia, or no alarm.view: nothing to deliver to this phone.
                    stop(null)
                    mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Unavailable)
                    return
                }
                AlarmPushResult.SignedOut -> {
                    desiredToken = null
                    return
                }
                AlarmPushResult.Retry -> {
                    // Transient: the next foreground asks FCM for the token and posts again.
                    desiredToken = null
                    mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed)
                    return
                }
            }
        }
    }

    private fun publish() {
        mutableUi.value = mutableUi.value.copy(visible = messaging.available && allowed, enabled = store.enabled)
    }

    private fun fingerprint(target: HestiaSession, token: String): String =
        // The session bearer stays out: a new sign-in of the same account keeps hestia's registration.
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(listOf(target.origin.address, store.installId, token).joinToString("\n").encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}
