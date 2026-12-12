package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Firebase Cloud Messaging, or nothing when this build has no FCM configuration. */
internal interface AlarmPushMessaging {
    /** False without app/google-services.json at build time: the toggle stays hidden. */
    val available: Boolean

    /** The current FCM token, or null when FCM cannot give one now. */
    suspend fun token(): String?

    /** Invalidates the FCM token, so hestia's next send to it is refused and the registration revoked. */
    suspend fun deleteToken()
}

internal data class AlarmPushRegistration(val installId: String, val id: String)
internal data class AlarmPushUnregister(val account: String, val installId: String, val registrationId: String?)

internal val AlarmPushStorage = Dispatchers.IO.limitedParallelism(1)
internal val AlarmPushRegistrationLock = Any()

internal interface AlarmPushPreferences {
    var enabled: Boolean
    /** Sets [enabled]. @return whether the next process is sure to read it: one that doesn't would drop every alert. */
    fun turnOn(): Boolean
    /**
     * Clears [enabled] and [registeredFingerprint] and, for [invalidate], sets [invalidationPending], in one write: a
     * process that died between them would leave the next one to delete the token and then register a new one.
     * Alerts are off in this process in any case, and every later write here stores that too.
     */
    fun turnOff(invalidate: Boolean, unregisterAccount: String? = null)
    /** A one-way key of the (origin, actor) the intent belongs to. */
    var account: String?
    var loginId: String?
    val registeredFingerprint: String?
    val registrationAccepted: Boolean
    val registrationRecoveryPending: Boolean get() = false
    val legacyProtocol: Boolean
    val probeAfter: Long
    fun prepareRegistration(): AlarmPushRegistration?
    fun rememberUnsupported(probeAfter: Long): Boolean
    fun rememberRegistered(fingerprint: String, legacy: Boolean, probeAfter: Long)
    /** hestia may still hold a token this phone gave up: FCM must delete it before any token is registered again. */
    val invalidationPending: Boolean
    fun confirmInvalidation(): Boolean = true
    fun finishInvalidation(): Boolean
    var unregisterOwed: AlarmPushUnregister?
}

internal class MemoryAlarmPushPreferences : AlarmPushPreferences {
    override var enabled = false
    var registration: AlarmPushRegistration? = null
        private set
    override fun turnOn(): Boolean {
        enabled = true
        return true
    }
    override fun turnOff(invalidate: Boolean, unregisterAccount: String?) {
        val slot = registration
        if (unregisterAccount != null && slot != null) {
            unregisterOwed = AlarmPushUnregister(unregisterAccount, slot.installId, slot.id.takeUnless { legacyProtocol })
        }
        enabled = false
        registration = null
        registeredFingerprint = null
        registrationAccepted = false
        legacyProtocol = false
        probeAfter = 0L
        if (invalidate) invalidationPending = true
    }
    override var account: String? = null
    override var loginId: String? = null
    override var registeredFingerprint: String? = null
    override var registrationAccepted = false
        private set
    override var legacyProtocol = false
        private set
    override var probeAfter = 0L
        private set
    override var invalidationPending = false
    override var unregisterOwed: AlarmPushUnregister? = null

    override fun finishInvalidation(): Boolean {
        invalidationPending = false
        return true
    }

    override fun prepareRegistration(): AlarmPushRegistration =
        registration ?: AlarmPushRegistration(newAlarmInstallId(), newAlarmInstallId()).also { registration = it }

    override fun rememberUnsupported(probeAfter: Long): Boolean {
        legacyProtocol = true
        this.probeAfter = probeAfter
        return true
    }

    override fun rememberRegistered(fingerprint: String, legacy: Boolean, probeAfter: Long) {
        registeredFingerprint = fingerprint
        registrationAccepted = !legacy
        legacyProtocol = legacy
        this.probeAfter = probeAfter
    }
}

internal const val AlarmPushProbeMillis = 60 * 60 * 1000L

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
 * token to hestia with the manager session; a new token from FCM is posted again. Turning it off, unpairing, and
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
    private val now: () -> Long = System::currentTimeMillis,
    private val storageDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    private val notificationsAllowed: () -> Boolean,
) {
    private val mutableUi = MutableStateFlow(AlarmPushUi(enabled = store.enabled))
    val ui = mutableUi.asStateFlow()
    private val mutableReceived = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** An alert arrived while Vesta is open: the alarm screen reloads. */
    val received = mutableReceived.asSharedFlow()

    private var session: HestiaSession? = null
    private var allowed = false
    @Volatile private var generation = 0L
    private var upload: Job? = null
    /** [refresh] was asked for while an [upload] was pending, which may already have read an older token. */
    private var refreshAgain = false
    /** The newest registration or cleanup. Each waits for the one before, so hestia sees them in order. */
    private var lastWrite: Job? = null
    /** The newest of those that may send hestia something. */
    private var lastHestiaWrite: Job? = null
    /**
     * The signed-in session, or null once it ends. It comes from sign-in itself, so a new account ends the old
     * one's alerts even if its capability check never succeeds. A rejected session is not a sign-out: alerts stay on
     * until somebody signs in.
     */
    fun onSession(session: HestiaSession?) {
        if (session === this.session) return
        this.session = session
        allowed = false
        if (session != null) bind(alarmAccountKey(session.origin, session.user))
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
    fun refresh(): Job? {
        if (store.enabled && !keepsPermission()) return null
        if (!canRegister()) {
            if (store.invalidationPending && messaging.available) newWrite { invalidateOrSchedule() }.start()
            return null
        }
        upload?.let {
            refreshAgain = true
            return it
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
        return job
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
        val deleting = store.registeredFingerprint != null || upload != null || store.enabled
        val account = target?.takeIf { deleting }?.let { alarmAccountKey(it.origin, it.user) }
        generation++
        // A POST in flight is left to finish: cancelling it would not stop hestia from committing it late.
        upload = null
        refreshAgain = false
        synchronized(AlarmPushRegistrationLock) { store.turnOff(invalidate = deleting, unregisterAccount = account) }
        mutableUi.value = mutableUi.value.copy(enabled = false, notice = null, requestPermission = false, busy = false)
        if (!messaging.available) return null
        if (store.invalidationPending) {
            scheduleInvalidation()
            // If this fails, deleting the FCM token still ends delivery: hestia revokes a refused token.
            val owed = store.unregisterOwed
            if (target != null && account != null && owed?.account == account) {
                newWrite(toHestia = true) { unregister(target, owed) }.start()
            }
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
        val owed = store.unregisterOwed?.takeIf { it.account == alarmAccountKey(target.origin, target.user) } ?: return null
        val earlier = lastHestiaWrite
        val delete = scope.launch {
            earlier?.join()
            unregister(target, owed)
        }
        lastHestiaWrite = delete
        // Later writes wait for it as well as for everything before it.
        return newWrite { delete.join() }.also { it.start() }
    }

    /** Deletes [target]'s registration on hestia. A delete that did not get through stays owed. */
    private suspend fun unregister(target: HestiaSession, owed: AlarmPushUnregister) {
        if (store.unregisterOwed != owed) return
        val result = attempt { registrar.unregister(target, owed.installId, owed.registrationId) }
        val settled = if (result == AlarmPushResult.RegistrationIdUnsupported) {
            attempt { registrar.unregister(target, owed.installId) }
        } else result
        if (settled != AlarmPushResult.Retry) writeStorage {
            if (store.unregisterOwed == owed) store.unregisterOwed = null
        }
    }

    /** Deletes the FCM token if a deletion is still owed. @return whether none is owed any more. */
    private suspend fun invalidateToken(): Boolean {
        if (!store.invalidationPending) return true
        if (!writeStorage { store.confirmInvalidation() }) return false
        try {
            messaging.deleteToken()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        return writeStorage { store.finishInvalidation() }
    }

    private suspend fun invalidateOrSchedule(): Boolean = invalidateToken().also { if (!it) scheduleInvalidation() }

    /**
     * The background attempt at a deletion or its replacement registration. It waits its turn among the writes
     * and checks the debt there, so it leaves any newer registration alone.
     */
    suspend fun retryInvalidation(): Boolean {
        if (!messaging.available) return true
        val deletionOwed = store.invalidationPending
        if (deletionOwed) {
            var settled = false
            val job = newWrite { settled = invalidateToken() }
            job.start()
            job.join()
            if (!settled) return false
        }
        if (store.registrationRecoveryPending) {
            if (canRegister()) (upload ?: refresh())?.join()
            return !store.registrationRecoveryPending
        }
        if (deletionOwed) refresh()
        return true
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
        if (!synchronized(AlarmPushRegistrationLock) { store.turnOn() }) {
            store.enabled = false
            mutableUi.value = mutableUi.value.copy(enabled = false, notice = AlarmPushNotice.Failed)
            return
        }
        mutableUi.value = mutableUi.value.copy(enabled = true, notice = null)
        refresh()
    }

    private suspend fun register(ticket: Long) {
        if (ticket != generation || !canRegister() || !keepsPermission()) return
        val wasRecovering = store.registrationRecoveryPending
        val slot = writeStorage { if (ticket == generation) store.prepareRegistration() else null }
        val recovering = store.registrationRecoveryPending
        if (recovering && !wasRecovering) scheduleInvalidation()
        if (ticket != generation || !canRegister() || !keepsPermission()) return
        if (slot == null) {
            mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed)
            return
        }
        // The old account's token must be gone before FCM hands one to this account.
        val invalidated = if (recovering) invalidateToken() else invalidateOrSchedule()
        if (ticket != generation || !canRegister() || !keepsPermission()) return
        val token = if (invalidated) fetchToken() else null
        if (ticket != generation || !canRegister() || !keepsPermission()) return
        if (token == null) {
            mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed)
            return
        }
        val target = session ?: return
        val waitingToProbe = store.probeAfter - now() in 1..AlarmPushProbeMillis
        var legacy = waitingToProbe && store.legacyProtocol
        var fingerprint = fingerprint(target, slot, token, legacy)
        if (!recovering && waitingToProbe && store.registeredFingerprint == fingerprint) return
        var result = attempt { registrar.register(target, slot.installId, token, slot.id.takeUnless { legacy }) }
        if (ticket != generation) return
        if (result == AlarmPushResult.RegistrationIdUnsupported) {
            legacy = true
            fingerprint = fingerprint(target, slot, token, legacy)
            val saved = writeStorage {
                ticket == generation && store.rememberUnsupported(now() + AlarmPushProbeMillis)
            }
            if (ticket != generation || !canRegister() || !keepsPermission()) return
            result = if (saved) {
                attempt { registrar.register(target, slot.installId, token) }
            } else AlarmPushResult.Retry
        }
        if (ticket != generation) return
        when (result) {
            AlarmPushResult.Done -> {
                // Only the origin this POST used is recorded; another server posts again.
                if (session?.origin == target.origin) {
                    val nextProbe = if (legacy) store.probeAfter else now() + AlarmPushProbeMillis
                    writeStorage {
                        if (ticket == generation) store.rememberRegistered(fingerprint, legacy, nextProbe)
                    }
                }
                if (ticket == generation) mutableUi.value = mutableUi.value.copy(notice = null)
            }
            AlarmPushResult.Forbidden -> {
                stop(null)
                mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Unavailable)
            }
            AlarmPushResult.Unavailable, AlarmPushResult.Rejected -> {
                if (store.registeredFingerprint != null || store.registrationAccepted || recovering) {
                    mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed)
                } else {
                    stop(null)
                    mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Unavailable)
                }
            }
            // The session ended; the next sign-in posts again.
            AlarmPushResult.SignedOut -> Unit
            // Transient: the next foreground posts again.
            AlarmPushResult.Retry, AlarmPushResult.RegistrationIdUnsupported ->
                mutableUi.value = mutableUi.value.copy(notice = AlarmPushNotice.Failed)
        }
    }

    private suspend fun <T> writeStorage(write: () -> T): T =
        withContext(storageDispatcher) { synchronized(AlarmPushRegistrationLock, write) }

    private suspend fun attempt(send: suspend () -> AlarmPushResult): AlarmPushResult = try {
        send()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        AlarmPushResult.Retry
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

    private fun fingerprint(target: HestiaSession, slot: AlarmPushRegistration, token: String, legacy: Boolean): String =
        // The session bearer stays out: a new sign-in of the same account keeps hestia's registration.
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(listOf(target.origin.address, slot.installId, slot.id, token, legacy).joinToString("\n").encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
}
