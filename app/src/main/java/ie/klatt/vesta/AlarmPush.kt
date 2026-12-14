package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    /** Sets [enabled]. @return whether the next process is sure to read it: one that doesn't would drop every alert. */
    fun turnOn(): Boolean
    /**
     * Clears [enabled] and [registeredFingerprint] and, for [invalidate], sets [invalidationPending], in one write: a
     * process that died between them would leave the next one to delete the token and then register a new one.
     * Alerts are off in this process in any case, and every later write here stores that too.
     */
    fun turnOff(invalidate: Boolean)
    /** A one-way key of the (origin, actor) the intent belongs to. */
    val account: String?
    val loginId: String?
    /** Writes [account] and [loginId] in one edit so a crash cannot leave one account with another login's id. */
    fun setOwner(account: String?, loginId: String? = null)
    var registeredFingerprint: String?
    /** hestia may still hold a token this phone gave up: FCM must delete it before any token is registered again. */
    var invalidationPending: Boolean
    /** [alarmAccountKey] of the account whose registration hestia has not yet confirmed deleting. */
    var unregisterOwed: String?
    /** A random per-installation id, created on first use. */
    val installId: String
}

internal class MemoryAlarmPushPreferences(override val installId: String = newAlarmInstallId()) : AlarmPushPreferences {
    override var enabled = false
    override fun turnOn(): Boolean {
        enabled = true
        return true
    }
    override fun turnOff(invalidate: Boolean) {
        enabled = false
        registeredFingerprint = null
        if (invalidate) invalidationPending = true
    }
    override var account: String? = null
        private set
    override var loginId: String? = null
        private set
    override fun setOwner(account: String?, loginId: String?) {
        this.account = account
        this.loginId = loginId
    }
    override var registeredFingerprint: String? = null
    override var invalidationPending = false
    override var unregisterOwed: String? = null
}

/** As iOS AlarmPushRegistrar.Notice. */
internal enum class AlarmPushNotice(@StringRes val message: Int) {
    PermissionDenied(R.string.hestia_alarm_notifications_denied),
    Failed(R.string.hestia_alarm_notifications_failed),
    Unavailable(R.string.hestia_alarm_notifications_unavailable),
}

internal data class AlarmPushUi(
    /** FCM is configured and the account may view the alarm. */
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
 * token to hestia with the signed-in session; a new token from FCM is posted again. Turning it off, unpairing, and
 * signing out delete the registration on hestia first, then delete the FCM token. Writes run one at a time in
 * order, and each stop advances the generation, so a late response changes nothing.
 */
@MainThread
internal class AlarmPushCoordinator(
    private val store: AlarmPushPreferences,
    private val messaging: AlarmPushMessaging,
    private val registrar: AlarmPushRegistrar,
    private val scope: CoroutineScope,
    /** Has [retryInvalidation] run in the background, even in a new process. */
    private val scheduleInvalidation: () -> Unit = {},
    private val notificationsAllowed: () -> Boolean,
) {
    private val mutableUi = MutableStateFlow(AlarmPushUi(enabled = store.enabled))
    val ui = mutableUi.asStateFlow()
    private val mutableReceived = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** An alert arrived while Vesta is open: the alarm screen reloads. */
    val received = mutableReceived.asSharedFlow()

    private var session: HestiaSession? = null
    private var allowed = false
    private var generation = 0L
    private var upload: Job? = null
    /** [refresh] was asked for while an [upload] was pending, which may already have read an older token. */
    private var refreshAgain = false
    /** The newest registration or cleanup. Each waits for the one before, so hestia sees them in order. */
    private var lastWrite: Job? = null
    /** The newest of those that may send hestia something. */
    private var lastHestiaWrite: Job? = null
    /** A POST was sent in this generation, so hestia may hold a registration even if it was not confirmed. */
    private var mayBeRegistered = store.registeredFingerprint != null

    /**
     * The signed-in session, or null once it ends. It comes from sign-in itself, so a new account ends the old
     * one's alerts even if its capability check never succeeds. A rejected session is not a sign-out: alerts stay on
     * until somebody signs in.
     */
    fun onSession(session: HestiaSession?, adoptsLegacy: Boolean = false) {
        if (session === this.session) return
        this.session = session
        allowed = false
        if (session != null) bind(alarmAccountKey(session.origin, session.user), session.loginId, adoptsLegacy)
        publish()
        refresh()
    }

    /**
     * Whether [session]'s capabilities grant the alarm. [known] is a resolved check, so a missing grant stops push
     * locally (hestia would refuse the delete without it).
     */
    fun onAccess(session: HestiaSession?, allowed: Boolean, known: Boolean) {
        if (session == null || session !== this.session) return
        // On a cold start the grant resolves after the session.
        val granted = allowed && !this.allowed
        this.allowed = allowed
        if (known && !allowed && store.enabled) stop(null)
        publish()
        if (granted) refresh()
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

    /**
     * Foreground, a new session, or a new token: post FCM's current token if it changed. A permission revoked in
     * Android Settings ends the registration, and a token deletion that failed is tried again.
     */
    fun refresh() {
        if (store.enabled && !keepsPermission()) return
        if (!canRegister()) {
            if (store.invalidationPending && messaging.available) newWrite { invalidateOrSchedule() }.start()
            return
        }
        if (upload != null) {
            refreshAgain = true
            return
        }
        val ticket = generation
        val job = newWrite(toHestia = true) {
            try {
                while (ticket == generation) {
                    refreshAgain = false
                    register(ticket)
                    if (!refreshAgain) break
                }
            } finally {
                if (ticket == generation) upload = null
            }
        }
        // Set before the start: on the main dispatcher the job may finish inside start().
        upload = job
        job.start()
    }

    /** FCM issued a new token; [refresh] reads it. */
    fun onNewToken() = refresh()

    /** An alarm alert arrived while Vesta is open. */
    fun onMessageReceived() {
        mutableReceived.tryEmit(Unit)
    }

    /**
     * Toggle off, unpair, sign-out, or a removed grant: clear the intent, delete the registration on hestia with
     * [target] when there is one, then delete the FCM token. The token deletion is remembered until it succeeds.
     * Returns the newest pending write, which a sign-out awaits before it revokes the session it uses.
     */
    fun stop(target: HestiaSession?): Job? {
        val deleting = mayBeRegistered || upload != null || store.enabled
        generation++
        // A POST in flight is left to finish: cancelling it would not stop hestia from committing it late.
        upload = null
        refreshAgain = false
        store.turnOff(invalidate = deleting)
        mayBeRegistered = false
        mutableUi.value = mutableUi.value.copy(enabled = false, notice = null, requestPermission = false, busy = false)
        if (!messaging.available) return null
        if (store.invalidationPending) {
            // Recorded before the attempt, which this process may not live to finish.
            if (deleting && target != null) store.unregisterOwed = alarmAccountKey(target.origin, target.user)
            scheduleInvalidation()
            // If this fails, deleting the FCM token still ends delivery: hestia revokes a refused token.
            if (deleting && target != null) newWrite(toHestia = true) { unregister(target) }.start()
            newWrite { invalidateOrSchedule() }.start()
        }
        return lastWrite?.takeIf { it.isActive }
    }

    /**
     * For a sign-out retried in a new process: sends the delete [target]'s account still owes, if any. It waits only
     * for earlier requests to hestia: a slow FCM deletion would leave it no time before the session is revoked.
     * Returns the newest pending write, as [stop] does.
     */
    fun resumeUnregister(target: HestiaSession): Job? {
        if (!owesUnregister(target)) return null
        val earlier = lastHestiaWrite
        val delete = scope.launch {
            earlier?.join()
            unregister(target)
        }
        lastHestiaWrite = delete
        // Later writes wait for it as well as for everything before it.
        return newWrite { delete.join() }.also { it.start() }
    }

    /** Deletes [target]'s registration on hestia. A delete that did not get through stays owed. */
    private suspend fun unregister(target: HestiaSession) {
        val result = try {
            registrar.unregister(target, store.installId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AlarmPushResult.Retry
        }
        if (result != AlarmPushResult.Retry && owesUnregister(target)) store.unregisterOwed = null
    }

    private fun owesUnregister(target: HestiaSession) =
        store.unregisterOwed == alarmAccountKey(target.origin, target.user)

    /** Deletes the FCM token if a deletion is still owed. @return whether none is owed any more. */
    private suspend fun invalidateToken(): Boolean {
        if (!store.invalidationPending) return true
        try {
            messaging.deleteToken()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        store.invalidationPending = false
        return true
    }

    private suspend fun invalidateOrSchedule(): Boolean = invalidateToken().also { if (!it) scheduleInvalidation() }

    /**
     * The background attempt at a deletion still owed. It takes its turn among the writes and checks again there,
     * so it never deletes a token registered since. @return whether none is owed any more.
     */
    suspend fun retryInvalidation(): Boolean {
        if (!store.invalidationPending || !messaging.available) return true
        var settled = false
        val job = newWrite { settled = invalidateToken() }
        job.start()
        job.join()
        // A registration that waited for the deletion can go ahead.
        if (settled) refresh()
        return settled
    }

    /** A write that starts after every earlier one. The caller starts it. */
    private fun newWrite(toHestia: Boolean = false, write: suspend () -> Unit): Job {
        val previous = lastWrite
        return scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            write()
        }.also {
            lastWrite = it
            if (toHestia) lastHestiaWrite = it
        }
    }

    private fun canRegister() = store.enabled && allowed && session != null && messaging.available

    /** Ends a registration whose notification permission was revoked. @return whether it is still granted. */
    private fun keepsPermission(): Boolean {
        if (notificationsAllowed()) return true
        stop(session)
        mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.PermissionDenied)
        return false
    }

    /** Ties the intent to one login: another account, server, or login never inherits it unless legacy adoption applies. */
    private fun bind(account: String, loginId: String?, adoptsLegacy: Boolean) {
        val bound = store.account
        val boundLogin = store.loginId
        val adopted = adoptsLegacy && bound == account && boundLogin == null
        val differentOwner = (bound != null && bound != account) || (boundLogin != loginId && !adopted)
        if (differentOwner && (store.enabled || store.registeredFingerprint != null)) {
            // The old login's session is gone; deleting the FCM token ends its deliveries.
            stop(null)
        }
        if (bound != account || boundLogin != loginId) store.setOwner(account, loginId)
    }

    private fun enable() {
        if (!allowed || session == null) return
        if (!store.turnOn()) {
            store.enabled = false
            mutableUi.value = mutableUi.value.copy(enabled = false, notice = AlarmPushNotice.Failed)
            return
        }
        mutableUi.value = mutableUi.value.copy(enabled = true, notice = null)
        refresh()
    }

    private suspend fun register(ticket: Long) {
        // The old account's token must be gone before FCM hands one to this account.
        val invalidated = invalidateOrSchedule()
        if (ticket != generation || !canRegister() || !keepsPermission()) return
        val token = if (invalidated) fetchToken() else null
        if (ticket != generation || !canRegister() || !keepsPermission()) return
        if (token == null) {
            mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed)
            return
        }
        val target = session ?: return
        val fingerprint = fingerprint(target, token)
        if (store.registeredFingerprint == fingerprint) return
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
                mutableUi.value = mutableUi.value.copy(notice = null)
            }
            AlarmPushResult.Unavailable, AlarmPushResult.Rejected -> {
                // An older hestia, or no grant: nothing to deliver to this phone.
                stop(null)
                mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Unavailable)
            }
            // The session ended; the next sign-in posts again.
            AlarmPushResult.SignedOut -> Unit
            // Transient: the next foreground posts again.
            AlarmPushResult.Retry -> mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed)
        }
    }

    private suspend fun fetchToken(): String? = try {
        messaging.token()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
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
