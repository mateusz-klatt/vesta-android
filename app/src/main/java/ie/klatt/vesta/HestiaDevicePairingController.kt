package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class HestiaDevicePairingProblem { Storage, Occupied, ExchangeUncertain, RequestRejected }

/** Why Hestia refused the capability check, so the pairing screen can offer recovery instead of closing. */
internal enum class HestiaDevicePairingDenial { SignInRequired, Forbidden }

/** The device slot Hestia refused at its active-device limit, shown like iOS ReceiptDeviceLimitDetails. */
internal data class HestiaDeviceLimit(val deviceName: String, val tokenId: String?, val isOwner: Boolean)

internal data class HestiaDevicePairingState(
    val ui: HestiaDevicePairingUi? = null,
    val canPair: Boolean = false,
    val problem: HestiaDevicePairingProblem? = null,
    val canResetAttempt: Boolean = false,
    val canReviewReceipts: Boolean = false,
    val canSubmitReceipt: Boolean = false,
    val canReadNativeBudget: Boolean = false,
    /** A server probe for this binding is in flight. */
    val isChecking: Boolean = false,
    /** The server answered but has no native device exchange, so this app cannot pair with it. */
    val requiresUpdate: Boolean = false,
    val deviceLimit: HestiaDeviceLimit? = null,
    /** Hestia refused the capability check; pairing stays disabled. */
    val denial: HestiaDevicePairingDenial? = null,
    /**
     * `delegated_budget.can_view` is live, but this device cannot read Budget. An empty slot asks the
     * user to pair. A bound token without `budget.view` sets [budgetNeedsUnpair]: Pair again sends
     * `prior_token` and keeps the permission ceiling, so it never adds `budget.view`.
     */
    val budgetNeedsPairing: Boolean = false,
    /** The bound token must be removed before a fresh pair. False when the slot is empty. */
    val budgetNeedsUnpair: Boolean = false,
    /** `presence.report` on this account. An older server leaves this false and the alarm section hidden. */
    val canReportPresence: Boolean = false,
    /** [canReportPresence] comes from a resolved capability check rather than the empty default. */
    val presenceKnown: Boolean = false,
    /** The alarm screen and alarm notifications, with the session bearer: `alarm.view`. */
    val canViewAlarm: Boolean = false,
    /** Mode changes and acknowledgements: `alarm.control` on top of [canViewAlarm]. */
    val canControlAlarm: Boolean = false,
    val canManageUsers: Boolean = false,
    val canReadEvents: Boolean = false,
    /** [canViewAlarm] comes from a resolved capability check, which a recheck keeps until it resolves. */
    val alarmKnown: Boolean = false,
)

internal class HestiaPairedDeviceAccess(
    val credential: HestiaDeviceCredential,
    val authorization: HestiaDeviceAuthorization,
    val generation: Long,
    /** The login this access belongs to: a new sign-in, even with the same credential, gets a new one. */
    val sessionId: Long = 0,
) {
    val grants: Set<String> get() = authorization.receiptGrants(credential)
}

@MainThread
internal class HestiaDevicePairingController(
    private val scope: CoroutineScope,
    private val store: HestiaDeviceCredentialStore,
    private val attemptStore: HestiaDevicePairingAttemptStore,
    private val api: HestiaDeviceExchangeApi = HestiaDeviceExchangeApi(),
    private val deviceName: String = "Vesta Android",
    /** Evidence-detail cooldowns for the 0.82.0 read and its 0.74.0 fallback; they outlive the Receipts screen but not the binding. */
    val evidenceDetailCooldown: HestiaReceiptEvidenceDetailCooldown = HestiaReceiptEvidenceDetailCooldown(),
    /**
     * The persisted "Report when I'm away" intent. A token carrying presence.report enrolls this device
     * in the household quorum, so the opt-in is requested only while the person wants to report.
     */
    private val presenceIntent: () -> Boolean = { false },
    /** Home and location access are there too, so a fresh token may enroll this device. */
    private val presenceReady: () -> Boolean = presenceIntent,
    private val scheduleRevocations: suspend () -> Unit,
) : HestiaAlarmChecks {
    /** The server revoked this device's token; the device-only home goes, the opt-in intent stays. */
    var onUnpaired: () -> Unit = {}
    /** Runs before an unpair revokes the token. @return false to keep the token, when the away alarm could not store its part. */
    var onUnpairing: () -> Boolean = { true }
    /** The unpair's revoke failed or found the token expired, so the token stays installed. */
    var onUnpairAbandoned: () -> Unit = {}
    /** An explicit sign-out or server change clears every away-alarm trace, the intent included. */
    var onSignedOut: () -> Unit = {}

    /** Revocations still owed to hestia, keyed by bearer; the flag also clears the stored credential. */
    private val pendingRevokes = linkedMapOf<String, Pair<HestiaDeviceCredential, Boolean>>()
    private val revoking = Mutex()
    private val mutableState = MutableStateFlow(HestiaDevicePairingState())
    val state = mutableState.asStateFlow()

    private var binding: Binding? = null
    private var syncOpenBudget: () -> Unit = {}
    private var probe: Job? = null
    private var generation = 0L
    private val mutations = mutableMapOf<CredentialScope, CompletableDeferred<Unit>>()

    fun bind(session: HestiaSession?): Boolean {
        if (binding?.session === session) return false
        binding?.alarmRecheckQueued = false
        probe?.cancel()
        // Sign-out and a new login start without the old session's cooldowns.
        evidenceDetailCooldown.clear()
        // A lost session keeps its bearer in hand: a server change may have to revoke it after its record corrupts.
        binding?.ownedCredential?.let { departing = it }
        binding = session?.let { Binding(it, ++generation) }
        if (session != null) departing = null
        mutableState.value = HestiaDevicePairingState()
        // Losing the session (a 401, or expiry) is not a sign-out: the device token stays valid on its own,
        // and with it the away-alarm intent, home and reports. Only [beginSignOut] clears them.
        refresh()
        return true
    }

    /** Device token that was issued with presence.report, if one is installed for this session. */
    fun presenceCredential(): AlarmReporterCredential? {
        val credential = binding?.ownedCredential ?: return null
        if (credential.expired || HestiaPresenceReportPermission !in credential.issuedPermissions) return null
        return credential.asReporter()
    }

    /**
     * This phone's token, if [tokenId] is its id, under which hestia lists the device in alarm presence. An expired
     * one counts: it can still be enrolled.
     */
    fun presenceCredential(tokenId: String): AlarmReporterCredential? =
        binding?.ownedCredential?.takeIf { it.tokenId == tokenId }?.asReporter()

    private fun HestiaDeviceCredential.asReporter() =
        AlarmReporterCredential(origin, token, alarmAccountKey(origin, actor))

    fun hasPairedDevice(): Boolean = binding?.ownedCredential != null

    /** The bound account's credential was read and is not there: not a vault that could not be read. */
    fun credentialMissing(): Boolean = binding?.let { it.ownedCredential == null && it.credentialMissing } == true

    /** The bound login, for the session-authorized alarm routes. */
    fun boundSession(): HestiaSession? = binding?.session

    /** The alarm screen's access; it uses the session bearer, so no paired device is needed. */
    fun alarmAccess(): HestiaAlarmAccess? {
        val session = binding?.session ?: return null
        val current = state.value
        return if (current.canViewAlarm) {
            HestiaAlarmAccess(
                session, current.canControlAlarm, current.canManageUsers,
                isRefused = binding?.alarmRefused == true,
            )
        } else {
            null
        }
    }

    fun hasExpiredDevice(): Boolean = binding?.ownedCredential?.expired == true

    /** The last credential in use, for a record that turns out to be unreadable at sign-out. */
    private var departing: HestiaDeviceCredential? = null

    /** Stop reporting as soon as the user leaves the installation, and keep hold of the bearer to revoke. */
    fun beginSignOut() {
        binding?.ownedCredential?.let { departing = it }
        onSignedOut()
    }

    /** A report found the token expired. A change in progress reads the store first, so this waits for it. */
    fun onCredentialExpired() {
        val current = binding ?: return
        if (current.key in mutations) current.refreshAfterMutation = true else refresh()
    }

    override fun onAlarmRefused() {
        binding?.let { it.alarmRefusals++ }
    }

    /** A running check is never cancelled for this. If it predates the last refusal, one more follows it. */
    override fun recheckAlarm() {
        val current = binding ?: return
        val answered = probe?.isActive == true && current.probedRefusals == current.alarmRefusals
        if (!answered) current.alarmRecheckQueued = true
        runQueuedAlarmRecheck(current)
    }

    private fun runQueuedAlarmRecheck(current: Binding) {
        if (binding !== current || !current.alarmRecheckQueued) return
        if (probe?.isActive != true) refresh()
    }

    /** Logout can complete once the encrypted credential and its worker have both been committed. */
    suspend fun queueSignOutRevocation(): Boolean {
        // An exchange already sent by this binding can still return a replacement after it is unbound.
        // Wait for that exchange to install the credential or account for its revoke.
        for (mutation in mutations.values.toList()) mutation.await()
        for ((credential, _) in pendingRevokes.values.toList()) {
            if (credential.needsPresenceRevocation && !queueDurableRevoke(credential)) return false
        }
        val credential = when (val installed = store.readInstalled()) {
            is HestiaDeviceCredentialRead.Found -> installed.credential
            // An earlier attempt may have committed the revoke and then failed to schedule the worker.
            HestiaDeviceCredentialRead.Missing -> return resumeRevocations()
            // The record holds no readable bearer, so the one in memory is revoked. Removing it lets sign-out finish.
            HestiaDeviceCredentialRead.Corrupt -> {
                val held = departing?.takeIf { it.needsPresenceRevocation }
                if (held != null && !queueDurableRevoke(held)) return false
                return store.discardCorrupt() && (held != null || resumeRevocations())
            }
            HestiaDeviceCredentialRead.Unavailable -> return false
        }
        // Installation logout only revokes the session. A presence token also holds a slot in the alarm quorum.
        return if (credential.needsPresenceRevocation) queueDurableRevoke(credential) else resumeRevocations()
    }

    /** Schedules the worker for every revoke already on disk. */
    private suspend fun resumeRevocations(): Boolean = try {
        // A token being replaced right now still has its journal entry in use.
        resumeHestiaDeviceRevocations(store, scheduleRevocations)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private val HestiaDeviceCredential.needsPresenceRevocation: Boolean
        get() = !expired && HestiaPresenceReportPermission in issuedPermissions

    private suspend fun queueDurableRevoke(credential: HestiaDeviceCredential): Boolean = try {
        if (store.queueRevocation(credential)) {
            scheduleRevocations()
            pendingRevokes.remove(credential.token)
            true
        } else {
            false
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /**
     * A different account signed in on this phone while another account's presence token still holds the slot
     * (left behind by a session 401). That token would keep this device enrolled for its owner, unreporting, so
     * it is revoked with its own bearer and the slot freed, as iOS does on a different-user login. The record is
     * retired on disk before anything is sent: its owner may sign in again before the revoke goes through, and
     * must then pair afresh rather than use a token that a later retry would take away.
     */
    private suspend fun revokeForeignPresence(current: Binding) {
        val stored = (store.readInstalled() as? HestiaDeviceCredentialRead.Found)?.credential ?: return
        if (stored.origin == current.session.origin && stored.actor == current.session.user) return
        if (!stored.needsPresenceRevocation) return
        queueDurableRevoke(stored)
    }

    /** Retries revocations that failed earlier, at each start and foreground, including any left on disk or refused. */
    fun retryPendingRevokes() {
        scope.launch {
            store.resetRefusals()
            if (pendingRevokes.isNotEmpty()) drainRevokes()
            resumeRevocations()
        }
    }

    private fun queueRevoke(credential: HestiaDeviceCredential, clearStored: Boolean) {
        val earlier = pendingRevokes[credential.token]?.second == true
        pendingRevokes[credential.token] = credential to (clearStored || earlier)
    }

    private suspend fun drainRevokes() = withContext(NonCancellable) {
        revoking.withLock {
            for ((token, entry) in pendingRevokes.toList()) {
                val (credential, clearStored) = entry
                val outcome = try {
                    api.revoke(credential)
                } catch (_: HestiaFailure) {
                    continue
                } catch (_: HestiaDeviceRequestFailure) {
                    continue
                }
                if (outcome == HestiaDeviceRevocation.Expired) {
                    if (store.expire(credential)) pendingRevokes.remove(token)
                } else if (!clearStored || store.clearIfCurrent(credential) != HestiaDeviceCredentialRemoval.Unavailable) {
                    pendingRevokes.remove(token)
                }
            }
        }
    }

    /** [alarmAccountKey] of the bound session, so away-alarm state never crosses accounts. */
    fun accountKey(): String? = binding?.session?.let { alarmAccountKey(it.origin, it.user) }

    /**
     * Rotates the bound token with `prior_token`. Rotation keeps presence.report only while the intent
     * is on and the token already carries it; otherwise hestia drops it and unenrolls this device.
     * @return true once the rotated token is installed.
     */
    suspend fun rotatePresence(): Boolean {
        val current = binding ?: return false
        val credential = current.ownedCredential ?: return false
        val authorization = current.authorization ?: return false
        if (mutableState.value.isChecking || !beginMutation(current.key)) return false
        publish(current)
        try {
            val keep = presenceIntent() && HestiaPresenceReportPermission in credential.issuedPermissions
            return rotate(current, authorization, credential, keep)
        } finally {
            finishMutation(current)
        }
    }

    /**
     * Exchanges [credential] as `prior_token`. Hestia retires the old bearer either way, so a replacement
     * this device cannot keep (sign-out meanwhile, or a failed save) is revoked rather than left enrolled.
     */
    private suspend fun rotate(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        credential: HestiaDeviceCredential,
        keep: Boolean,
    ): Boolean = withContext(NonCancellable) {
        // Uncancellable from the request to the settlement: hestia retires the old bearer as soon as it answers,
        // so a sign-out meanwhile must still see the replacement either installed or revoked.
        val result = try {
            api.exchange(authorization, deviceName, credential, presenceOptIn = keep) { binding === current }
        } catch (_: HestiaDeviceRequestFailure) {
            return@withContext false
        } catch (_: HestiaFailure) {
            return@withContext false
        }
        val rotated = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> return@withContext revokeStranded(result.credential)
            is HestiaDeviceExchangeResult.RejectedIssuance -> return@withContext revokeStranded(result.credential)
        }
        // Compare-and-swap, so a credential another path installed meanwhile is never overwritten.
        if (binding === current && store.replaceIfCurrent(credential, rotated)) {
            current.ownedCredential = rotated
            true
        } else {
            revokeStranded(rotated)
        }
    }

    /**
     * Pairs again, in a new slot, so that this device can report: a rotation cannot add presence.report. The old token
     * stays in use until the new one is installed, and for good if hestia refuses.
     * @param begin asked with the old token just before anything is sent.
     */
    suspend fun enrollPresence(begin: AlarmEnrollmentGate): AlarmEnrollOutcome {
        val notStarted = AlarmEnrollOutcome.NotStarted
        val current = binding ?: return notStarted
        val old = current.ownedCredential?.takeUnless { it.expired } ?: return notStarted
        val authorization = current.authorization ?: return notStarted
        if (!authorization.canReportPresence || !authorization.canPairDevice || authorization.exchangeContract == null) {
            return notStarted
        }
        if (mutableState.value.isChecking || current.needsSignIn || current.grantsStale ||
            current.attempt != HestiaPairingAttemptRead.Missing || current.key in mutations
        ) {
            return notStarted
        }
        if (!begin.allows(old.asReporter()) || !beginMutation(current.key)) return notStarted
        publish(current)
        try {
            // Start-up recovery settles journals only while no replacement holds this.
            HestiaDeviceReplacementLock.withLock {
                // Kept for revocation until it is retired, should the process die after the swap.
                if (!store.journalRetirement(old)) return notStarted
                // Asked again right before the send: reporting may have been turned off during the write.
                if (binding !== current || current.ownedCredential !== old || !begin.commit(old.asReporter())) {
                    store.dropRetirement(old)
                    return notStarted
                }
                return replaceForPresence(current, authorization, old)
            }
        } finally {
            finishMutation(current)
        }
    }

    private suspend fun replaceForPresence(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        old: HestiaDeviceCredential,
    ): AlarmEnrollOutcome = withContext(NonCancellable) {
        val refused = AlarmEnrollOutcome.Refused
        // Until the swap, the old token stays in use, and so needs no journal.
        suspend fun keepOld(outcome: AlarmEnrollOutcome) = outcome.also { store.dropRetirement(old) }
        val result = try {
            api.exchange(authorization, deviceName, presenceOptIn = true) { binding === current }
        } catch (failure: HestiaDeviceRequestFailure) {
            // Only hestia's own limit refusal is known to come before the insert, as for a pair.
            val limit = failure.status == 409 && failure.code == HestiaDeviceExchangeApi.DeviceLimitReached
            return@withContext keepOld(if (limit) refused else AlarmEnrollOutcome.Unknown)
        } catch (_: HestiaFailure) {
            return@withContext keepOld(AlarmEnrollOutcome.Unknown)
        }
        val fresh = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> return@withContext keepOld(discard(result.credential))
            is HestiaDeviceExchangeResult.RejectedIssuance -> return@withContext keepOld(discard(result.credential))
        }
        // The person may have opted out meanwhile, and a token that cannot report is no better than the old one.
        val wanted = binding === current && presenceIntent() && current.permits(fresh) &&
            HestiaPresenceReportPermission in fresh.issuedPermissions
        if (!wanted || !store.replaceIfCurrent(old, fresh)) return@withContext keepOld(discard(fresh))
        if (binding === current) {
            current.ownedCredential = fresh
            // What is open now holds the old token, so it binds again.
            current.generation = ++generation
        }
        // The journal goes only once the revoke is on disk or hestia has acknowledged it; otherwise the next start
        // queues it from there.
        if (fresh.tokenId == old.tokenId || retire(old)) store.dropRetirement(old)
        if (binding === current) AlarmEnrollOutcome.Installed else refused
    }

    /**
     * Revokes a token this device no longer uses; a failed revoke stays queued in memory.
     * @return whether the revoke is on disk or done.
     */
    private suspend fun retire(credential: HestiaDeviceCredential): Boolean {
        if (queueDurableRevoke(credential)) return true
        queueRevoke(credential, clearStored = false)
        drainRevokes()
        return credential.token !in pendingRevokes
    }

    /**
     * A fresh token from an enrollment that this phone will not use. With or without presence, hestia may count it,
     * so its revoke goes on disk first.
     * @return Refused once the revoke is on disk or done; Unknown while it lives only in memory, so the attempt stays
     *   unsettled.
     */
    private suspend fun discard(credential: HestiaDeviceCredential): AlarmEnrollOutcome =
        if (retire(credential)) AlarmEnrollOutcome.Refused else AlarmEnrollOutcome.Unknown

    /**
     * Expiry does not unenroll a device, so a replacement nobody can use is revoked now, and a failed revoke
     * stays queued for [retryPendingRevokes].
     * @return false: the rotation did not leave this device with a usable token.
     */
    private suspend fun revokeStranded(credential: HestiaDeviceCredential): Boolean {
        if (credential.needsPresenceRevocation && queueDurableRevoke(credential)) return false
        queueRevoke(credential, clearStored = false)
        drainRevokes()
        return false
    }

    fun refresh(onUnavailable: (() -> Unit)? = null, onVerified: (() -> Unit)? = null) {
        val current = binding
        if (current == null || current.key in mutations) {
            onUnavailable?.invoke()
            return
        }
        // This check answers every refusal so far.
        val refusals = current.alarmRefusals
        current.probedRefusals = refusals
        // Cancelling can run the old check's completion at once, which must find nothing queued to start.
        current.alarmRecheckQueued = false
        val superseded = probe
        probe = null
        superseded?.cancel()
        // An unchanged probe keeps the last verified authorization through the credential read.
        // Compose binds Budget from this state, and that gap must not close an owner sheet the
        // completed refresh leaves alone. A resolved-access change is published before the read.
        val keepBudget = mutableState.value.canReadNativeBudget &&
            current.authorization != null && current.ownedCredential != null
        val keepPresence = mutableState.value.canReportPresence
        // The alarm screen stays open through a recheck; the probe's result decides.
        val keepAlarm = mutableState.value.canViewAlarm
        val keepAlarmControl = mutableState.value.canControlAlarm
        val keepManageUsers = mutableState.value.canManageUsers
        val keepReadEvents = mutableState.value.canReadEvents
        val keepAlarmKnown = mutableState.value.alarmKnown
        val revision = ++generation
        current.generation = revision
        if (!keepBudget) current.authorization = null
        mutableState.value = HestiaDevicePairingState(
            isChecking = true,
            canReadNativeBudget = keepBudget,
            canReportPresence = keepPresence,
            canViewAlarm = keepAlarm,
            canControlAlarm = keepAlarmControl,
            canManageUsers = keepManageUsers,
            canReadEvents = keepReadEvents,
            alarmKnown = keepAlarmKnown,
        )
        probe = scope.launch {
            var legacy = false
            var denial: HestiaDevicePairingDenial? = null
            val authorization = try {
                api.probe(current.session) { binding === current }.also { legacy = it == null }
            } catch (failure: HestiaFailure) {
                denial = when (failure.kind) {
                    HestiaFailureKind.Unauthorized -> HestiaDevicePairingDenial.SignInRequired
                    HestiaFailureKind.Forbidden -> HestiaDevicePairingDenial.Forbidden
                    else -> null
                }
                null
            } catch (failure: HestiaDeviceRequestFailure) {
                denial = when (failure.status) {
                    401 -> HestiaDevicePairingDenial.SignInRequired
                    403 -> HestiaDevicePairingDenial.Forbidden
                    else -> null
                }
                null
            }
            if (binding !== current || current.generation != revision) return@launch
            if (authorization == null) {
                current.authorization = null
                // After a refused alarm request, a check that could not be made leaves the screen open to say so.
                val unresolved = keepAlarm && current.alarmRefused && denial == null && !legacy
                mutableState.value = HestiaDevicePairingState(
                    requiresUpdate = legacy,
                    denial = denial,
                    canViewAlarm = unresolved,
                    canControlAlarm = unresolved && keepAlarmControl,
                    canManageUsers = unresolved && keepManageUsers,
                    canReadEvents = unresolved && keepReadEvents,
                    // A failed recheck takes access away but does not undo a refusal.
                    alarmKnown = keepAlarmKnown && (unresolved || !keepAlarm),
                )
                onUnavailable?.invoke()
                return@launch
            }
            // iOS publishAuthorization applies the new capabilities and closes Budget before any
            // further credential work. This publish closes Budget only: isChecking stays true, so
            // Unpair and Pair stay gated until the credential read settles. An equal resolved access
            // stays on the last verified authorization until storage settles.
            if (keepBudget &&
                current.authorization?.resolvedBudgetAccess() != authorization.resolvedBudgetAccess()
            ) {
                current.authorization = authorization
                val readsBudget = current.pairedAccess()?.let { authorization.allowsBudget(it.credential) } == true
                mutableState.value = mutableState.value.copy(isChecking = true, canReadNativeBudget = readsBudget)
                syncOpenBudget()
            }
            val heldCredential = current.ownedCredential
            val stored = readInstalled(current)
            // A credential cleared or replaced while this read was in flight must not be republished.
            if (binding !== current || current.generation != revision || current.ownedCredential !== heldCredential) return@launch
            current.authorization = authorization
            current.confirmedRefusals = refusals
            current.needsSignIn = false
            current.grantsStale = false
            current.message = null
            current.ownedCredential = stored.credential
            current.credentialMissing = stored.missing
            current.problem = stored.problem
            current.attempt = stored.attempt
            publish(current)
            if (binding === current && currentCoroutineContext().isActive) onVerified?.invoke()
        }.also { check -> check.invokeOnCompletion { runQueuedAlarmRecheck(current) } }
    }

    fun receiptInboxAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canReviewReceipts) binding?.pairedAccess() else null

    fun receiptSubmissionAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canSubmitReceipt) binding?.pairedAccess() else null

    fun nativeBudgetAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canReadNativeBudget) binding?.pairedAccess() else null

    /**
     * Installs the observer [HestiaConnectionScreen] runs when pairing state changes. A resolved-access
     * change publishes that state and runs the observer before the credential read.
     */
    internal fun observeBudget(budget: HestiaBudgetStore, inbox: HestiaReceiptInboxStore? = null) {
        syncOpenBudget = { bindObservedPairing(inbox, budget) }
    }

    fun pair() {
        val current = binding ?: return
        val authorization = current.authorization?.takeIf { it.canPairDevice } ?: return
        val snapshot = mutableState.value
        val prior = current.ownedCredential?.takeUnless { it.expired }
        if (prior != null) {
            if (snapshot.ui?.canPairAgain != true || snapshot.ui.isBusy) return
            mutate(current) {
                rotateExisting(current, authorization, prior)
            }
            return
        }
        if (!snapshot.canPair) return
        mutate(current) {
            // Acquire the lease without a cancellation gap that could leak the open lock.
            when (val start = withContext(NonCancellable) {
                attemptStore.start(current.session.origin, current.session.user)
            }) {
                is HestiaPairingAttemptStart.Started -> start.lease.use { lease ->
                    currentCoroutineContext().ensureActive()
                    val readiness = store.availability(verifyWritable = true)
                    if (binding !== current || readiness != HestiaDeviceCredentialAvailability.Empty) {
                        current.problem = readiness.problem()
                        clearAttempt(lease)
                    } else {
                        exchange(current, authorization, lease)
                    }
                }
                HestiaPairingAttemptStart.Pending -> current.problem = HestiaDevicePairingProblem.ExchangeUncertain
                HestiaPairingAttemptStart.Unavailable -> current.problem = HestiaDevicePairingProblem.Storage
            }
            current.attempt = readAttempt(current)
        }
    }

    private suspend fun rotateExisting(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
    ) {
        val attempt = readAttempt(current)
        current.attempt = attempt
        if (binding !== current || current.ownedCredential !== prior || attempt != HestiaPairingAttemptRead.Missing) return
        val keep = presenceIntent() && HestiaPresenceReportPermission in prior.issuedPermissions
        val result = try {
            withContext(NonCancellable) {
                api.exchange(authorization, deviceName, prior, presenceOptIn = keep) { binding === current }
            }
        } catch (failure: HestiaDeviceRequestFailure) {
            when (failure.status) {
                401 -> current.needsSignIn = true
                403 -> {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                    current.grantsStale = true
                }
                409 -> if (failure.code == HestiaDeviceExchangeApi.PriorTokenInvalid) {
                    replaceInvalidPrior(current, authorization, prior)
                    return
                } else {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                }
                in 400..499 -> current.problem = HestiaDevicePairingProblem.RequestRejected
            }
            current.message = if (failure.status == 403) R.string.hestia_control_forbidden else failure.redirectMessage()
            return
        } catch (failure: HestiaFailure) {
            current.message = failure.messageResource()
            return
        }
        installReplacement(current, authorization, prior, result)
    }

    private suspend fun replaceInvalidPrior(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
    ) {
        val optIn = presenceReady() && authorization.canReportPresence
        val result = try {
            withContext(NonCancellable) {
                api.exchange(authorization, deviceName, presenceOptIn = optIn) { binding === current }
            }
        } catch (failure: HestiaDeviceRequestFailure) {
            when (failure.status) {
                401 -> current.needsSignIn = true
                403 -> {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                    current.grantsStale = true
                }
                409 -> if (failure.code == HestiaDeviceExchangeApi.DeviceLimitReached) {
                    current.deviceLimit = HestiaDeviceLimit(deviceName, null, authorization.pairsOwnSlot)
                } else {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                }
                in 400..499 -> current.problem = HestiaDevicePairingProblem.RequestRejected
            }
            current.message = if (failure.status == 403) R.string.hestia_control_forbidden else failure.redirectMessage()
            return
        } catch (failure: HestiaFailure) {
            current.message = failure.messageResource()
            return
        }
        installReplacement(current, authorization, prior, result)
    }

    private suspend fun installReplacement(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
        result: HestiaDeviceExchangeResult,
    ) = withContext(NonCancellable) {
        val replacement = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> {
                revokeStranded(result.credential)
                return@withContext
            }
            is HestiaDeviceExchangeResult.RejectedIssuance -> {
                if (binding === current) current.problem = HestiaDevicePairingProblem.RequestRejected
                revokeStranded(result.credential)
                return@withContext
            }
        }
        if (binding === current && current.ownedCredential === prior && current.permits(replacement) &&
            store.replaceIfCurrent(prior, replacement)
        ) {
            current.ownedCredential = replacement
            current.generation = ++generation
            current.deviceLimit = null
            if (!presenceIntent() && HestiaPresenceReportPermission in replacement.issuedPermissions) {
                rotate(current, authorization, replacement, keep = false)
            }
        } else {
            if (binding === current) {
                current.problem = if (current.permits(replacement)) {
                    HestiaDevicePairingProblem.Storage
                } else {
                    HestiaDevicePairingProblem.RequestRejected
                }
            }
            revokeStranded(replacement)
        }
    }

    fun resetUncertainPairingAfterConfirmation() {
        val current = binding ?: return
        val expected = (current.attempt as? HestiaPairingAttemptRead.Pending)?.attempt ?: return
        if (!mutableState.value.canResetAttempt || mutations.isNotEmpty()) return
        mutate(current) {
            val availability = store.availability()
            if (binding !== current || current.authorization?.canPairDevice != true) return@mutate
            if (availability == HestiaDeviceCredentialAvailability.Empty) {
                attemptStore.clearIfIdle(current.session.origin, current.session.user, expected)
            } else {
                current.problem = availability.problem()
            }
            current.attempt = readAttempt(current)
        }
    }

    fun unpair() {
        val current = binding ?: return
        val credential = current.ownedCredential ?: return
        if (current.authorization == null || mutableState.value.isChecking) return
        mutate(current) {
            val attempt = readAttempt(current)
            current.attempt = attempt
            if (binding !== current || attempt == HestiaPairingAttemptRead.Unavailable ||
                (attempt is HestiaPairingAttemptRead.Pending && attempt.inFlight)
            ) {
                return@mutate
            }
            if (!onUnpairing()) {
                current.problem = HestiaDevicePairingProblem.Storage
                return@mutate
            }
            val revoked = try {
                api.revoke(credential)
            } catch (failure: HestiaDeviceRequestFailure) {
                onUnpairAbandoned()
                current.message = failure.redirectMessage()
                current.problem = HestiaDevicePairingProblem.RequestRejected
                return@mutate
            } catch (failure: HestiaFailure) {
                onUnpairAbandoned()
                current.message = failure.messageResource()
                current.problem = HestiaDevicePairingProblem.RequestRejected
                return@mutate
            }
            if (revoked == HestiaDeviceRevocation.Expired) {
                onUnpairAbandoned()
                withContext(NonCancellable) {
                    val persisted = store.markExpired(credential.origin, credential.token)
                    if (binding === current && current.ownedCredential === credential) {
                        current.ownedCredential = credential.asExpired()
                        current.problem = HestiaDevicePairingProblem.Storage.takeUnless { persisted }
                    }
                }
                return@mutate
            }
            // The server acknowledged precisely this bearer. A new local bearer may already own the slot.
            withContext(NonCancellable) {
                val outcome = store.clearIfCurrent(credential)
                if (binding === current) {
                    if (outcome == HestiaDeviceCredentialRemoval.Unavailable) {
                        // The credential may still be installed, so its cooldown stays too.
                        current.problem = HestiaDevicePairingProblem.Storage
                    } else {
                        evidenceDetailCooldown.clear()
                        onUnpaired()
                        restore(current)
                    }
                }
            }
        }
    }

    private suspend fun exchange(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        lease: HestiaPairingAttemptLease,
    ) {
        val result = try {
            // Only an opted-in person's device joins the quorum: a silent enrolled device makes its person
            // unknown and blocks auto-arm. The intent survives unpair, so this pair includes it.
            val optIn = presenceReady() && authorization.canReportPresence
            api.exchange(authorization, deviceName, presenceOptIn = optIn) { binding === current }
        } catch (failure: HestiaDeviceRequestFailure) {
            when (failure.status) {
                // Only Hestia's exact limit refusal is known to precede the insert. Any other status may
                // come from an intermediary after a commit, so its marker waits for a confirmed reset.
                401 -> current.needsSignIn = true
                408 -> Unit
                409 -> if (failure.code == HestiaDeviceExchangeApi.DeviceLimitReached) {
                    current.deviceLimit = HestiaDeviceLimit(deviceName, null, authorization.pairsOwnSlot)
                    clearAttempt(lease)
                }
                // Hestia withdrew the grant after the capability check (budget_forbidden). Nothing is sent
                // again, even after a confirmed reset, until a fresh check of capabilities succeeds.
                403 -> {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                    current.grantsStale = true
                }
                in 400..499 -> current.problem = HestiaDevicePairingProblem.RequestRejected
            }
            current.message = if (failure.status == 403) R.string.hestia_control_forbidden else failure.redirectMessage()
            return
        } catch (failure: HestiaFailure) {
            current.message = failure.messageResource()
            return
        }
        withContext(NonCancellable) {
            when (result) {
                is HestiaDeviceExchangeResult.Issued -> {
                    install(current, result.credential, lease)
                    // The person may have opted out while the exchange was in flight: settle with the current
                    // intent, so a token they no longer want does not keep this device in the quorum.
                    val installed = current.ownedCredential
                    if (binding === current && installed != null && !presenceIntent() &&
                        HestiaPresenceReportPermission in installed.issuedPermissions
                    ) {
                        rotate(current, authorization, installed, keep = false)
                    }
                }
                is HestiaDeviceExchangeResult.RejectedIssuance -> {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                    settleUnused(result.credential, lease)
                }
                is HestiaDeviceExchangeResult.Superseded -> settleUnused(result.credential, lease)
            }
        }
    }

    private suspend fun install(
        current: Binding,
        credential: HestiaDeviceCredential,
        lease: HestiaPairingAttemptLease,
    ) {
        if (binding !== current || !current.permits(credential)) {
            if (binding === current) current.problem = HestiaDevicePairingProblem.RequestRejected
            settleUnused(credential, lease)
            return
        }
        if (!lease.recordVerifiedSlot(credential.tokenId)) {
            current.problem = HestiaDevicePairingProblem.Storage
            settleUnused(credential, lease)
            return
        }
        when (store.saveIfEmpty(credential)) {
            HestiaDeviceCredentialSave.Saved -> {
                if (binding === current) {
                    current.ownedCredential = credential
                    current.deviceLimit = null
                    lease.clear()
                } else {
                    settleUnused(credential, lease, clearStored = true)
                }
            }
            HestiaDeviceCredentialSave.AlreadyInstalled -> {
                if (binding === current) {
                    current.ownedCredential = credential
                    current.deviceLimit = null
                }
                lease.clear()
            }
            HestiaDeviceCredentialSave.DifferentCredential -> {
                current.problem = HestiaDevicePairingProblem.Occupied
                settleUnused(credential, lease)
            }
            HestiaDeviceCredentialSave.Unavailable -> {
                current.problem = HestiaDevicePairingProblem.Storage
                settleUnused(credential, lease, clearStored = true)
            }
        }
    }

    private suspend fun settleUnused(
        credential: HestiaDeviceCredential,
        lease: HestiaPairingAttemptLease,
        clearStored: Boolean = false,
    ) {
        // A failed revoke, or loss of the reply, must not look like a completed install.
        if (!lease.requireManualRecovery()) return
        try {
            if (api.revoke(credential) == HestiaDeviceRevocation.Expired) {
                store.expire(credential)
                return
            }
        } catch (_: HestiaFailure) {
            preserveUnusedPresence(credential, clearStored)
            return
        } catch (_: HestiaDeviceRequestFailure) {
            preserveUnusedPresence(credential, clearStored)
            return
        }
        if (!clearStored || store.clearIfCurrent(credential) != HestiaDeviceCredentialRemoval.Unavailable) {
            lease.clear()
        }
    }

    private suspend fun preserveUnusedPresence(credential: HestiaDeviceCredential, clearStored: Boolean) {
        if (credential.needsPresenceRevocation && !queueDurableRevoke(credential)) queueRevoke(credential, clearStored)
    }

    private suspend fun clearAttempt(lease: HestiaPairingAttemptLease) {
        withContext(NonCancellable) { lease.clear() }
    }

    private suspend fun restore(current: Binding) {
        val stored = readInstalled(current)
        if (binding !== current) return
        current.ownedCredential = stored.credential
        current.credentialMissing = stored.missing
        current.problem = stored.problem
        current.attempt = stored.attempt
    }

    /**
     * Disk reads finish before the caller replaces the published credential. Clearing it first would
     * make [pairedAccess] null while a month response or a Compose fence check is still in flight.
     */
    private suspend fun readInstalled(current: Binding): InstalledCredential {
        var credential: HestiaDeviceCredential? = null
        var missing = false
        val problem = when (val record = store.read(current.session.origin, current.session.user)) {
            is HestiaDeviceCredentialRead.Found -> if (current.owns(record.credential)) {
                // Receipt grants govern use and issuance. This record remains revocable by its owner.
                credential = record.credential
                null
            } else {
                HestiaDevicePairingProblem.Occupied
            }
            HestiaDeviceCredentialRead.Missing -> {
                revokeForeignPresence(current)
                store.availability().problem().also { missing = it == null }
            }
            HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                HestiaDevicePairingProblem.Storage
        }
        var attempt = readAttempt(current)
        val marker = (attempt as? HestiaPairingAttemptRead.Pending)?.attempt
        if (binding === current && marker != null && credential != null && marker.matches(credential.tokenId)) {
            attemptStore.clearIfIdle(current.session.origin, current.session.user, marker)
            attempt = readAttempt(current)
        }
        return InstalledCredential(credential, problem, attempt, missing)
    }

    private fun beginMutation(key: CredentialScope): Boolean =
        mutations.putIfAbsent(key, CompletableDeferred()) == null

    private fun finishMutation(current: Binding) {
        mutations.remove(current.key)?.complete(Unit)
        if (binding === current) {
            publish(current)
            if (current.refreshAfterMutation) {
                current.refreshAfterMutation = false
                refresh()
            }
            runQueuedAlarmRecheck(current)
        } else if (binding?.key == current.key) {
            refresh()
        }
    }

    private fun mutate(current: Binding, operation: suspend () -> Unit) {
        if (!beginMutation(current.key)) return
        current.message = null
        current.problem = null
        publish(current)
        scope.launch {
            try {
                if (binding === current) operation()
            } finally {
                finishMutation(current)
            }
        }
    }

    private suspend fun readAttempt(current: Binding): HestiaPairingAttemptRead =
        attemptStore.read(current.session.origin, current.session.user)

    private fun publish(current: Binding) {
        if (binding !== current) return
        val authorization = current.authorization ?: return
        // An expired token no longer holds a usable slot: the user pairs again, which replaces it.
        val paired = current.ownedCredential?.expired == false
        if (!paired && !authorization.canPairDevice) {
            // Nothing to pair, but the alarm uses the session, and Settings shows the presence toggle by its grant.
            mutableState.value = HestiaDevicePairingState(
                canReportPresence = authorization.canReportPresence,
                presenceKnown = authorization.presenceResolved,
                canViewAlarm = authorization.canViewAlarm,
                canControlAlarm = authorization.canControlAlarm,
                canManageUsers = authorization.canManageUsers,
                canReadEvents = authorization.canReadEvents,
                alarmKnown = true,
            )
            return
        }
        val status = if (paired) HestiaDevicePairingStatus.Paired else HestiaDevicePairingStatus.NotPaired
        val busy = current.key in mutations
        val problem = when (current.attempt) {
            HestiaPairingAttemptRead.Missing -> current.problem
            HestiaPairingAttemptRead.Unavailable -> HestiaDevicePairingProblem.Storage
            is HestiaPairingAttemptRead.Pending -> HestiaDevicePairingProblem.ExchangeUncertain
        }
        val canRecover = current.problem == null || current.problem == HestiaDevicePairingProblem.RequestRejected
        val deviceAccess = current.pairedAccess()
        val readsBudget = deviceAccess?.let { authorization.allowsBudget(it.credential) } == true
        val needsPairing = authorization.hasDelegatedBudgetGrant && !readsBudget
        val lacksPresence = presenceReady() && authorization.canReportPresence &&
            current.ownedCredential?.let { HestiaPresenceReportPermission !in it.issuedPermissions } == true
        // Mirrors iOS offersRotatingDevicePair: rotation keeps the token's permission ceiling, so it cannot
        // add budget.view or presence.report to a bound slot that lacks either grant.
        val canPairAgain = paired && authorization.canPairDevice && !current.needsSignIn &&
            problem == null && !current.grantsStale && !needsPairing && !lacksPresence
        mutableState.value = HestiaDevicePairingState(
            ui = HestiaDevicePairingUi(
                status = status,
                isBusy = busy,
                needsSignIn = current.needsSignIn,
                canPairAgain = canPairAgain,
                message = current.message ?: R.string.hestia_pairing_pair_again.takeIf { hasExpiredDevice() },
                accessGeneration = current.generation,
                budgetOnly = !authorization.canAddReceipt && authorization.canReadBudget,
                includesBudget = readsBudget,
            ),
            canPair = authorization.canPairDevice && !paired && !busy && !current.needsSignIn && problem == null &&
                !current.grantsStale,
            problem = problem,
            canResetAttempt = authorization.canPairDevice && !paired && !busy && !current.needsSignIn &&
                !current.grantsStale && canRecover && (current.attempt as? HestiaPairingAttemptRead.Pending)?.inFlight == false,
            // Scan and review follow the receipt credential, as they do without a budget grant.
            // The bound-slot status above is only the Settings paired and unpair presentation.
            canReviewReceipts = deviceAccess?.grants?.containsAll(ReceiptReviewPermissions) == true,
            canSubmitReceipt = deviceAccess?.grants?.contains(ReceiptAdd) == true,
            canReadNativeBudget = readsBudget,
            deviceLimit = current.deviceLimit,
            budgetNeedsPairing = needsPairing,
            budgetNeedsUnpair = needsPairing && paired,
            canReportPresence = authorization.canReportPresence,
            presenceKnown = authorization.presenceResolved,
            canViewAlarm = authorization.canViewAlarm,
            canControlAlarm = authorization.canControlAlarm,
            canManageUsers = authorization.canManageUsers,
            canReadEvents = authorization.canReadEvents,
            alarmKnown = true,
        )
    }

    private fun Binding.pairedAccess(): HestiaPairedDeviceAccess? {
        if (key in mutations || needsSignIn || attempt != HestiaPairingAttemptRead.Missing) return null
        val credential = ownedCredential?.takeUnless { it.expired } ?: return null
        val verifiedAuthorization = authorization ?: return null
        return HestiaPairedDeviceAccess(credential, verifiedAuthorization, generation, sessionId)
    }

    private class InstalledCredential(
        val credential: HestiaDeviceCredential?,
        val problem: HestiaDevicePairingProblem?,
        val attempt: HestiaPairingAttemptRead,
        val missing: Boolean,
    )

    private class Binding(val session: HestiaSession, var generation: Long) {
        /** Fixed for the binding's life, unlike [generation], which each refresh advances. */
        val sessionId = generation
        val key = CredentialScope(session.origin, session.user)
        var authorization: HestiaDeviceAuthorization? = null
        var ownedCredential: HestiaDeviceCredential? = null
        /** The last read found no credential, rather than a vault it could not read. */
        var credentialMissing = false
        var attempt: HestiaPairingAttemptRead = HestiaPairingAttemptRead.Unavailable
        var problem: HestiaDevicePairingProblem? = null
        var needsSignIn = false
        var deviceLimit: HestiaDeviceLimit? = null
        /** Hestia denied an exchange under these grants; they must be checked again before any retry. */
        var grantsStale = false
        var refreshAfterMutation = false
        /** Refused alarm requests so far, and how many of them came before the last check sent and confirmed. */
        var alarmRefusals = 0
        var probedRefusals = 0
        var confirmedRefusals = 0
        var alarmRecheckQueued = false
        val alarmRefused: Boolean get() = alarmRefusals != confirmedRefusals
        @StringRes var message: Int? = null

        fun owns(candidate: HestiaDeviceCredential): Boolean =
            candidate.origin == session.origin && candidate.actor == session.user && candidate.token != session.bearerToken

        fun permits(candidate: HestiaDeviceCredential): Boolean =
            owns(candidate) && authorization?.let {
                it.admits(candidate) && (ReceiptAdd in it.receiptGrants(candidate) || it.allowsBudget(candidate))
            } == true
    }

    private data class CredentialScope(val origin: HestiaOrigin, val actor: String)

    private companion object {
        const val ReceiptAdd = "budget.receipts.add"
        val ReceiptReviewPermissions = setOf(ReceiptAdd, "budget.receipts.view", "budget.receipts.edit")
    }
}

/** The bind [HestiaConnectionScreen] runs for each published pairing state. */
internal fun bindObservedPairing(inbox: HestiaReceiptInboxStore?, budget: HestiaBudgetStore) {
    inbox?.bind()
    budget.bind()
}

private fun HestiaDeviceCredentialAvailability.problem(): HestiaDevicePairingProblem? = when (this) {
    HestiaDeviceCredentialAvailability.Empty -> null
    HestiaDeviceCredentialAvailability.Present -> HestiaDevicePairingProblem.Occupied
    HestiaDeviceCredentialAvailability.Unavailable -> HestiaDevicePairingProblem.Storage
}

@StringRes
private fun HestiaDeviceRequestFailure.redirectMessage(): Int? =
    R.string.hestia_redirect.takeIf { status in 300..399 }

@StringRes
private fun HestiaFailure.messageResource(): Int? = when (kind) {
    HestiaFailureKind.Redirect -> R.string.hestia_redirect
    HestiaFailureKind.Network -> R.string.hestia_network_unavailable
    HestiaFailureKind.InvalidResponse -> R.string.hestia_invalid_response
    else -> null
}
