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
    /** Server cleanly reported that presence-only pairing is unsupported (not a temporary probe failure). */
    val presenceUnsupported: Boolean = false,
    /** An expired credential is still stored for the bound account. */
    val hasExpiredDevice: Boolean = false,
    /** The alarm screen and alarm notifications, with the session bearer: `alarm.view` (plus `system.manage_users` below 0.103.0). */
    val canViewAlarm: Boolean = false,
    /** Mode changes and acknowledgements: `alarm.control` on top of [canViewAlarm]. */
    val canControlAlarm: Boolean = false,
    val canManageUsers: Boolean = false,
    /** Server confirmed contract 0.103.0 or later via `/api/auth/features`. */
    val supportsAlarm0103: Boolean = false,
    val canReadEvents: Boolean = false,
    /** [canViewAlarm] comes from a resolved capability check, which a recheck keeps until it resolves. */
    val alarmKnown: Boolean = false,
    /** Hestia's own answer for this login lacks `alarm.view`; anything less certain leaves this false. */
    val alarmViewLost: Boolean = false,
    /** A refusal could not be verified and the open alarm screen can only ask to check again. */
    val alarmRecheckRequired: Boolean = false,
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
    /** Stops alarm push once hestia has revoked this device's token, even if local credential removal failed. */
    var onUnpairStopPush: () -> Unit = {}
    /** Runs before an unpair revokes the token. @return false to keep the token, when the away alarm could not store its part. */
    var onUnpairing: () -> Boolean = { true }
    /** The unpair's revoke failed or found the token expired, so the token stays installed. */
    var onUnpairAbandoned: () -> Unit = {}
    /**
     * An explicit sign-out or server change clears every away-alarm trace, the intent included.
     * @return whether that will survive a restart.
     */
    var onSignedOut: () -> Boolean = { true }
    /** True when away-alarm presence repair requires an explicit unpair before pairing afresh. */
    var presenceNeedsUnpair: () -> Boolean = { false }
    /** True once a manager removed this phone from the alarm. Only the person asking for it brings it back. */
    var presenceRemoved: () -> Boolean = { false }
    /** Background wakes never replace an ended token automatically. */
    var isInForeground: () -> Boolean = { true }
    /** Runs after an installation that enrolls this phone, so it asks for the current place if none is pending. */
    var onPresenceTokenInstalled: () -> Unit = {}
    /** Persists a removal learned during automatic renewal so the phone stays out of the alarm. @return true once durably stored. */
    var onPresenceRemoved: (AlarmReporterCredential) -> Boolean = { true }
    /** Sends one presence check for an ended token before auto-renewing from a budget or receipts 401. */
    var probeExpiredPresence: suspend (AlarmReporterCredential, Long, () -> Boolean) -> AlarmReportResult =
        { _, _, _ -> AlarmReportResult.DeviceExpired }

    /** One for each bearer given up, so that a repeated attempt never queues a revoke that has already finished. */
    private val handoffs = mutableMapOf<HestiaDeviceCredential, HestiaRevocationHandoff>()
    private val mutableState = MutableStateFlow(HestiaDevicePairingState())
    val state = mutableState.asStateFlow()

    private var binding: Binding? = null
    private var syncOpenBudget: () -> Unit = {}
    private var probe: Job? = null
    private var vaultReload: Job? = null
    private var verifying = false
    private var generation = 0L
    private var foregroundRenewalOwed = false
    private val mutations = mutableMapOf<CredentialScope, CompletableDeferred<Unit>>()

    fun bind(session: HestiaSession?): Boolean {
        if (binding?.session === session) return false
        store.coordinator.invalidate()
        binding?.alarmRecheckQueued = false
        probe?.cancel()
        vaultReload?.cancel()
        // Sign-out and a new login start without the old session's cooldowns.
        evidenceDetailCooldown.clear()
        // A lost session keeps its bearer in hand: a server change may have to revoke it after its record corrupts.
        binding?.ownedCredential?.let { departing = it }
        binding = session?.let { Binding(it, ++generation) }
        mutableState.value = HestiaDevicePairingState()
        // Losing the session (a 401, or expiry) is not a sign-out: the device token stays valid on its own,
        // and with it the away-alarm intent, home and reports. Only [beginSignOut] clears them.
        refresh()
        return true
    }

    /** Device token that was issued with presence.report, if one is installed for this session. */
    fun presenceCredential(admission: HestiaDeviceRevocationCoordinator.Admission = admission()): AlarmReporterCredential? {
        val credential = binding?.ownedCredential ?: return null
        if (credential.expired || credential.scope == HestiaDeviceScope.Unknown ||
            !store.cachedAdmission(credential, admission) ||
            HestiaPresenceReportPermission !in credential.issuedPermissions
        ) return null
        if (credential.isPresenceOnly &&
            (credential.scope != HestiaDeviceScope.Receipts || credential.owner != credential.actor)
        ) return null
        return credential.asReporter()
    }

    /** Re-evaluates published pairing UI when away-alarm opt-in or readiness changes. */
    fun onPresenceStateChanged() {
        val current = binding ?: return
        if (current.authorization != null && !mutableState.value.isChecking) {
            publish(current)
        }
    }

    /**
     * This phone's token, if [tokenId] is its id, under which hestia lists the device in alarm presence. An expired
     * one counts: it can still be enrolled.
     */
    fun presenceCredential(tokenId: String): AlarmReporterCredential? =
        binding?.ownedCredential?.takeIf { it.tokenId == tokenId }?.asReporter()

    private fun HestiaDeviceCredential.asReporter() =
        AlarmReporterCredential(origin, token, alarmAccountKey(origin, actor))

    /** What the store last said. It can change on another thread, so answers that belong together share one. */
    fun admission(): HestiaDeviceRevocationCoordinator.Admission = store.coordinator.admission.get()

    fun hasPairedDevice(admission: HestiaDeviceRevocationCoordinator.Admission = admission()): Boolean =
        binding?.ownedCredential?.let { it.expired || store.cachedAdmission(it, admission) } == true

    /** The bound account's credential was read and is not there: not a vault that could not be read. */
    fun credentialMissing(): Boolean = binding?.let { it.ownedCredential == null && it.credentialMissing } == true

    /** The vault could not be read, so the bound account may still have a credential in it. */
    fun credentialUnreadable(
        admission: HestiaDeviceRevocationCoordinator.Admission = admission(),
    ): Boolean = binding?.let {
        val credential = it.ownedCredential
        // A request can find the vault unreadable while the token is held here: it loses its admission, not its place.
        if (credential == null) it.credentialUnreadable else !credential.expired && admission.unreadable
    } == true

    /**
     * Reloads the installed credential from disk once a background worker moves past the unreadable admission
     * snapshot. Keeps [credentialUnreadable] true until that read finishes so no recovered token is dropped.
     */
    fun reloadIfVaultRecovered(admission: HestiaDeviceRevocationCoordinator.Admission = admission()): Boolean {
        if (!scope.isActive) return false
        val current = binding ?: return false
        val unreadableAdmission = current.unreadableAdmission ?: return false
        if (current.ownedCredential != null || !current.credentialUnreadable ||
            current.key in mutations || probe?.isActive == true || vaultReload?.isActive == true
        ) {
            return false
        }
        if (admission.unreadable || admission == unreadableAdmission) return false
        val reloadGeneration = current.generation
        vaultReload = scope.launch {
            val stored = readInstalled(current)
            if (binding !== current || current.generation != reloadGeneration ||
                current.ownedCredential != null || !current.credentialUnreadable ||
                current.key in mutations || probe?.isActive == true
            ) return@launch
            applyInstalled(current, stored)
            publish(current)
        }
        return true
    }

    /** The bound login, for the session-authorized alarm routes. */
    fun boundSession(): HestiaSession? = binding?.session

    /** The alarm screen's access; it uses the session bearer, so no paired device is needed. */
    fun alarmAccess(): HestiaAlarmAccess? {
        val session = binding?.session ?: return null
        val current = state.value
        return if (current.canViewAlarm) {
            HestiaAlarmAccess(
                session,
                current.canControlAlarm,
                current.canManageUsers,
                isRefused = binding?.alarmRefused == true,
                supportsAckAll = current.supportsAlarm0103,
            )
        } else {
            null
        }
    }

    fun hasExpiredDevice(): Boolean = binding?.ownedCredential?.expired == true

    /** The last credential in use, for a record that turns out to be unreadable at sign-out. */
    private var departing: HestiaDeviceCredential? = null

    /**
     * Stop reporting as soon as the user leaves the installation, and keep hold of the bearer to revoke.
     * @return whether the away alarm is off for good, or only until this process ends.
     */
    fun beginSignOut(): Boolean {
        binding?.ownedCredential?.let { departing = it }
        store.coordinator.invalidate()
        return onSignedOut()
    }

    /** A report found the token expired. A change in progress reads the store first, so this waits for it. */
    fun onCredentialExpired(fromPresenceReport: Boolean = true) {
        val current = binding ?: return
        val checkPresence = !fromPresenceReport
        if (current.key in mutations) {
            current.refreshAfterMutation = true
            current.autoRenewAfterRefresh = true
            current.checkPresenceBeforeRenew = current.checkPresenceBeforeRenew || checkPresence
        } else {
            refresh(onVerified = { maybeAutoRenew(checkPresence) })
        }
    }

    /** A budget or receipts request found [credential] expired. Marks it expired, then renews once in foreground. */
    fun onTokenExpired(credential: HestiaDeviceCredential) {
        val current = binding ?: return
        if (current.ownedCredential?.token != credential.token) return
        scope.launch {
            store.markExpired(credential.origin, credential.token)
            if (binding === current && current.ownedCredential?.token == credential.token) {
                onCredentialExpired(fromPresenceReport = false)
            }
        }
    }

    fun onTokenInvalid(bearer: AlarmReporterCredential) {
        val credential = binding?.ownedCredential ?: return
        if (credential.origin == bearer.origin && credential.token == bearer.token) {
            onTokenInvalid(credential)
        }
    }

    /**
     * A request met `device_token_invalid`. If [credential] is an unused renewal successor whose ended
     * `prior_token` is still saved, retries the 0.126.0 renewal once with that ended token in foreground.
     */
    fun onTokenInvalid(credential: HestiaDeviceCredential) {
        val current = binding ?: return
        if (current.ownedCredential?.token != credential.token) return
        if (!isInForeground()) {
            refresh()
            return
        }
        scope.launch {
            val prior = store.readRenewalPrior(credential)
            val authorization = current.authorization
            if (binding !== current || current.ownedCredential?.token != credential.token) return@launch
            if (prior != null && !prior.presenceOptedOut && !credential.unsettled &&
                authorization != null && authorization.canPairDevice &&
                authorization.exchangeContract != null &&
                !current.needsSignIn && !current.grantsStale &&
                current.attempt == HestiaPairingAttemptRead.Missing &&
                current.key !in mutations && isInForeground() &&
                prior.token !in current.invalidRetryAttemptedTokens
            ) {
                current.invalidRetryAttemptedTokens += prior.token
                renewExpired(current, authorization, prior, replaceTarget = credential, checkPresenceFirst = false)
            } else {
                refresh()
            }
        }
    }

    /** Drops the saved ended token once [token] has been accepted by hestia. */
    fun confirmTokenAccepted(origin: HestiaOrigin, token: String) {
        scope.launch { store.confirmAccepted(origin, token) }
    }

    /** Entering foreground resets the per-foreground renewal gate and retries an ended token once. */
    fun onAppForeground() {
        val current = binding
        if (current == null) {
            foregroundRenewalOwed = true
            return
        }
        current.autoRenewalAttemptedTokens.clear()
        current.invalidRetryAttemptedTokens.clear()
        current.optedOutDropAttemptedTokens.clear()
        val credential = current.ownedCredential
        if (credential == null && current.authorization == null) {
            foregroundRenewalOwed = true
            return
        }
        foregroundRenewalOwed = false
        val needsProbe = current.authorization == null ||
            current.authorization?.let { it.isPresenceOnlyCandidate && !it.isPresenceOnly && !it.presenceUnsupported } == true
        if (credential?.let { it.expired && !it.unsettled } == true) {
            if (!needsProbe) {
                maybeAutoRenew(checkPresenceFirst = false)
            } else if (probe?.isActive != true) {
                refresh(onVerified = { maybeAutoRenew(checkPresenceFirst = false) })
            } else {
                foregroundRenewalOwed = true
            }
        } else if (probe?.isActive == true && (current.authorization == null || credential == null)) {
            foregroundRenewalOwed = true
        }
    }

    private fun maybeAutoRenew(checkPresenceFirst: Boolean) {
        val current = binding ?: return
        if (!isInForeground()) return
        val prior = current.ownedCredential?.takeIf { it.expired && !it.unsettled } ?: return
        val presenceOnly = prior.isPresenceOnly || current.authorization?.isPresenceOnly == true
        if (prior.presenceOptedOut || (presenceOnly && !presenceIntent())) {
            val authorization = current.authorization ?: return
            val probeFailed = authorization.isPresenceOnlyCandidate &&
                !authorization.isPresenceOnly && !authorization.presenceUnsupported
            if (probeFailed) return
            if (current.key !in mutations && prior.token !in current.optedOutDropAttemptedTokens) {
                val expectedGeneration = current.generation
                scope.launch {
                    if (binding !== current || current.generation != expectedGeneration ||
                        prior.token in current.optedOutDropAttemptedTokens || !beginMutation(current.key)
                    ) {
                        return@launch
                    }
                    publish(current)
                    try {
                        clearEndedPresenceOnly(current, current.authorization, prior)
                    } finally {
                        finishMutation(current)
                    }
                }
            }
            return
        }
        val authorization = current.authorization?.takeIf { it.canPairDevice && it.exchangeContract != null } ?: return
        if (current.key in mutations || current.needsSignIn || current.grantsStale ||
            current.attempt != HestiaPairingAttemptRead.Missing ||
            prior.token in current.autoRenewalAttemptedTokens
        ) {
            return
        }
        current.autoRenewalAttemptedTokens += prior.token
        scope.launch { renewExpired(current, authorization, prior, replaceTarget = prior, checkPresenceFirst) }
    }

    private suspend fun renewExpired(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
        replaceTarget: HestiaDeviceCredential,
        checkPresenceFirst: Boolean,
    ) {
        if (binding !== current || !isInForeground() || authorization.exchangeContract == null || !beginMutation(current.key)) return
        val renewalGeneration = current.generation
        publish(current)
        try {
            val presenceOnly = prior.isPresenceOnly || replaceTarget.isPresenceOnly || authorization.isPresenceOnly
            if (prior.presenceOptedOut || replaceTarget.presenceOptedOut || (presenceOnly && !presenceIntent())) {
                if (replaceTarget.expired) {
                    if (replaceTarget.token !in current.optedOutDropAttemptedTokens) {
                        clearEndedPresenceOnly(current, authorization, replaceTarget)
                    }
                } else {
                    revokePresenceOnly(current, replaceTarget)
                    store.clearRenewalPrior(prior)
                }
                return
            }
            if (authorization.isPresenceOnly && presenceRemoved()) return
            if (!api.supportsDeviceTokenRenewalRetry(authorization) { binding === current }) return
            if (binding !== current || current.generation != renewalGeneration) return
            var removed = presenceRemoved()
            var optIn = !removed && presenceIntent() && HestiaPresenceReportPermission in prior.issuedPermissions
            if (checkPresenceFirst && optIn) {
                val probeRevision = admission().revision
                val probeOutcome = probeExpiredPresence(prior.asReporter(), probeRevision) { binding === current }
                if (binding !== current || current.generation != renewalGeneration) return
                when (probeOutcome) {
                    AlarmReportResult.Refused, AlarmReportResult.Replaced -> {
                        if (!onPresenceRemoved(prior.asReporter())) return
                        removed = true
                        optIn = false
                    }
                    AlarmReportResult.DeviceExpired -> Unit
                    else -> return
                }
            }
            if (authorization.isPresenceOnly && !optIn) return
            if (binding !== current || current.generation != renewalGeneration || !isInForeground()) return
            withContext(NonCancellable) {
                val result = try {
                    api.exchange(authorization, deviceName, prior, presenceOptIn = optIn) { binding === current }
                } catch (failure: HestiaDeviceRequestFailure) {
                    val priorRefused = failure.status == 409 && failure.code == HestiaDeviceExchangeApi.PriorTokenInvalid
                    val presenceOnlyRemoved = authorization.isPresenceOnly &&
                        failure.status == 403 && failure.code == HestiaDeviceExchangeApi.BudgetForbidden
                    if (priorRefused || presenceOnlyRemoved) {
                        if (binding !== current || current.generation != renewalGeneration || !isInForeground()) {
                            return@withContext
                        }
                        if (authorization.isPresenceOnly) {
                            retireRemovedPresenceOnly(current, prior, replaceTarget)
                        } else {
                            renewFreshWithoutPrior(current, authorization, prior, replaceTarget, removed)
                        }
                    } else {
                        recordExchangeFailure(current, failure)
                    }
                    return@withContext
                } catch (failure: HestiaFailure) {
                    current.message = failure.messageResource()
                    return@withContext
                }
                installAutoRenewed(current, authorization, prior, replaceTarget, result, optIn, removed, renewalGeneration)
            }
        } finally {
            finishMutation(current)
        }
    }

    private suspend fun installAutoRenewed(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
        replaceTarget: HestiaDeviceCredential,
        result: HestiaDeviceExchangeResult,
        requestedPresence: Boolean,
        wasRemoved: Boolean,
        renewalGeneration: Long,
    ) {
        val fresh = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> result.credential
            is HestiaDeviceExchangeResult.RejectedIssuance -> result.credential
        }
        if (result !is HestiaDeviceExchangeResult.Issued || binding !== current ||
            current.generation != renewalGeneration || !current.permits(fresh)
        ) {
            revokeStranded(fresh)
            return
        }
        if (!store.saveRenewalPrior(prior, fresh)) {
            revokeStranded(fresh)
            return
        }
        if (binding !== current || current.generation != renewalGeneration) {
            store.clearRenewalPrior(fresh)
            revokeStranded(fresh)
            return
        }
        val hasPresence = HestiaPresenceReportPermission in fresh.issuedPermissions
        val lostPresence = requestedPresence && !hasPresence
        val mustStayRemoved = lostPresence || wasRemoved
        if (mustStayRemoved && !onPresenceRemoved(fresh.asReporter())) {
            // Do not install or publish a successor that could re-enroll automatically if removal wasn't persisted.
            store.clearRenewalPrior(fresh)
            revokeStranded(fresh)
            return
        }
        if (!replaceInstalled(replaceTarget, fresh)) {
            store.clearRenewalPrior(fresh)
            if (mustStayRemoved && wasRemoved && binding === current) onPresenceRemoved(replaceTarget.asReporter())
            revokeStranded(fresh)
            return
        }
        if (replaceTarget.token != fresh.token) store.clearRenewalPrior(replaceTarget)
        if (binding !== current || current.generation != renewalGeneration) return
        if (!mustStayRemoved && hasPresence && presenceIntent()) {
            current.presenceInstalledPending = true
        }
        val installed = installedCredential(current, fresh)
        current.ownedCredential = installed
        current.generation = ++generation
        current.deviceLimit = null
        current.keepRemovedOnFreshPair = false
        current.pairSucceeded++
        if (!presenceIntent() && hasPresence) {
            withdrawPresenceToken(current, authorization, installed)
        }
    }

    /**
     * Marks a presence-only device removed when ended-token renewal meets `403 budget_forbidden` or
     * `409 device_token_prior_invalid` (for example after a manager removed the unused renewal successor),
     * then clears the ended token so later foregrounds do not repeat the request.
     */
    private suspend fun retireRemovedPresenceOnly(
        current: Binding,
        prior: HestiaDeviceCredential,
        replaceTarget: HestiaDeviceCredential,
    ) {
        if (!onPresenceRemoved(replaceTarget.asReporter())) return
        if (replaceTarget.expired) {
            if (store.clearIfCurrent(replaceTarget) == HestiaDeviceCredentialRemoval.Unavailable) return
            store.clearRenewalPrior(replaceTarget)
            store.clearRenewalPrior(prior)
            if (binding === current) {
                current.presenceInstalledPending = false
                if (current.ownedCredential?.token == replaceTarget.token) {
                    current.ownedCredential = null
                    current.credentialMissing = true
                    current.generation = ++generation
                }
                restore(current)
            }
        } else {
            revokePresenceOnly(current, replaceTarget)
            store.clearRenewalPrior(prior)
        }
    }

    private suspend fun renewFreshWithoutPrior(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
        replaceTarget: HestiaDeviceCredential,
        wasRemoved: Boolean,
    ) {
        if (binding !== current || !isInForeground() || prior.presenceOptedOut || replaceTarget.presenceOptedOut) return
        val keepRemoved = wasRemoved || HestiaPresenceReportPermission in prior.issuedPermissions
        if (keepRemoved && !onPresenceRemoved(replaceTarget.asReporter())) return
        val result = try {
            api.exchange(authorization, deviceName, prior = null, presenceOptIn = false) { binding === current }
        } catch (failure: HestiaDeviceRequestFailure) {
            recordExchangeFailure(current, failure)
            return
        } catch (failure: HestiaFailure) {
            current.message = failure.messageResource()
            return
        }
        val fresh = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> result.credential
            is HestiaDeviceExchangeResult.RejectedIssuance -> result.credential
        }
        if (result !is HestiaDeviceExchangeResult.Issued || binding !== current || !current.permits(fresh)) {
            revokeStranded(fresh)
            return
        }
        if (keepRemoved && !onPresenceRemoved(fresh.asReporter())) {
            revokeStranded(fresh)
            return
        }
        if (!replaceInstalled(replaceTarget, fresh)) {
            if (keepRemoved && binding === current) onPresenceRemoved(replaceTarget.asReporter())
            revokeStranded(fresh)
            return
        }
        store.clearRenewalPrior(replaceTarget)
        if (binding !== current) return
        current.ownedCredential = installedCredential(current, fresh)
        current.generation = ++generation
        current.deviceLimit = null
        current.keepRemovedOnFreshPair = false
        current.pairSucceeded++
    }

    override fun onAlarmRefused() {
        binding?.let { it.alarmRefusals++ }
    }

    override fun canRetryAlarm(session: HestiaSession): Boolean =
        binding?.session === session && state.value.alarmRecheckRequired

    /** A running check is never cancelled for this. If it predates the last refusal, one more follows it. */
    override fun recheckAlarm() {
        val current = binding ?: return
        val answered = probe?.isActive == true && current.probedRefusals == current.alarmRefusals
        if (!answered) current.alarmRecheckQueued = true
        runQueuedAlarmRecheck(current)
    }

    /**
     * Reads the alarm permissions again while the alarm is open. Only a resolved answer is applied, and only to the
     * alarm: a failed or unclear check leaves the screen and push as they are, while a 401 for the bound session
     * reports [HestiaAlarmVerification.Unauthorized]. A full check that runs, or starts meanwhile, decides instead,
     * and so does the one that follows a refusal.
     */
    override suspend fun verifyAlarm(): HestiaAlarmVerification {
        val current = binding ?: return HestiaAlarmVerification.Checked
        if (verifying || current.authorization == null || current.alarmRefused || probe?.isActive == true) {
            return HestiaAlarmVerification.Checked
        }
        val revision = current.generation
        val refusals = current.alarmRefusals
        verifying = true
        var unauthorized = false
        val answer = try {
            api.probeAlarm(current.session) { binding === current }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: HestiaFailure) {
            null
        } catch (failure: HestiaDeviceRequestFailure) {
            if (failure.status == 401 && failure.authenticated) unauthorized = true
            null
        } finally {
            verifying = false
        }
        if (binding !== current) return HestiaAlarmVerification.Checked
        if (unauthorized) return HestiaAlarmVerification.Unauthorized
        if (answer?.alarmResolved != true || current.generation != revision || current.alarmRefusals != refusals) {
            return HestiaAlarmVerification.Checked
        }
        // Version flags that cannot be read don't make a server older. Changed permissions still count.
        val shown = mutableState.value
        if (!answer.alarmVersionKnown && shown.supportsAlarm0103 &&
            answer.canViewAlarm == shown.canViewAlarm && answer.canControlAlarm == shown.canControlAlarm
        ) {
            return HestiaAlarmVerification.Checked
        }
        current.alarmAuthorization = answer
        mutableState.value = mutableState.value.withAlarm(answer)
        return HestiaAlarmVerification.Checked
    }

    private fun runQueuedAlarmRecheck(current: Binding) {
        if (binding !== current || !current.alarmRecheckQueued) return
        if (probe?.isActive != true) refresh()
    }

    /**
     * Puts the device token's revoke on disk before the session goes: installation logout revokes only the session, and
     * a presence token also holds a slot in the alarm quorum.
     * @return false when the token could not be accounted for, or no worker scheduled yet.
     */
    suspend fun queueSignOutRevocation(): Boolean {
        // An exchange already sent by this binding can still return a replacement after it is unbound.
        // Wait for that exchange to install the credential or account for its revoke.
        for (mutation in mutations.values.toList()) mutation.await()
        val held = departing?.takeIf { it.needsRevocation }
        val heldSettled = held == null || queueDurableRevoke(held)
        val installedSettled = when (val installed = store.readInstalled()) {
            is HestiaDeviceCredentialRead.Found ->
                !installed.credential.needsRevocation || queueDurableRevoke(installed.credential)
            HestiaDeviceCredentialRead.Missing -> true
            // The record holds no readable bearer, so only the one in memory is revoked.
            HestiaDeviceCredentialRead.Corrupt -> store.discardCorrupt()
            HestiaDeviceCredentialRead.Unavailable -> false
        }
        return requestRevocations() && heldSettled && installedSettled
    }

    /** Leaving gives up a presence token, which holds a slot in the alarm quorum, and an unsettled one, which is of no use. */
    private val HestiaDeviceCredential.needsRevocation: Boolean
        get() = unsettled || !expired && HestiaPresenceReportPermission in issuedPermissions

    /** @return whether the revoke is on disk. Otherwise the coordinator keeps the bearer and tries again. */
    private suspend fun queueDurableRevoke(
        credential: HestiaDeviceCredential,
        pairing: LinkedPairingAttempt? = null,
    ): Boolean {
        val committed = store.handoff(handoffs.getOrPut(credential) { HestiaRevocationHandoff(credential, pairing) })
        if (committed) departing = departing?.takeUnless { it.origin == credential.origin && it.token == credential.token }
        return committed
    }

    /**
     * Schedules the worker for whatever is owed. Without WorkManager this process keeps trying, and with [fallback] also
     * sends at once. @return whether the worker is scheduled, or nothing is owed.
     */
    private suspend fun requestRevocations(fallback: Boolean = false): Boolean = try {
        resumeHestiaDeviceRevocations(store, scheduleRevocations)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        store.coordinator.wake(store, scheduleRevocations)
        if (fallback) scope.launch { store.coordinator.drain(store, api) }
        false
    }

    /**
     * A different account signed in on this phone while another account's presence token is still held (left behind by a
     * session 401). That token would keep this device enrolled for its owner, unreporting, so it is revoked with its own
     * bearer and the slot freed, as iOS does on a different-user login. An unsettled token goes the same way. It is retired
     * on disk before anything is sent: its owner may sign in again before the revoke goes through, and must then pair
     * afresh.
     */
    private suspend fun revokeForeignPresence(current: Binding) {
        fun HestiaDeviceCredential.isForeign() =
            needsRevocation && (origin != current.session.origin || actor != current.session.user)

        val held = departing?.takeIf { it.isForeign() }
        if (held != null) queueDurableRevoke(held)
        val stored = (store.readInstalled() as? HestiaDeviceCredentialRead.Found)?.credential?.takeIf { it.isForeign() }
        if (stored != null) queueDurableRevoke(stored)
        if (held != null || stored != null) requestRevocations(fallback = true)
    }

    /** The person opened the app: revokes that ran out of attempts get a new budget. */
    fun retryPendingRevokes() {
        scope.launch {
            store.requestForegroundReset()
            requestRevocations(fallback = true)
        }
    }

    /** [alarmAccountKey] of the bound session, so away-alarm state never crosses accounts. */
    fun accountKey(): String? = binding?.session?.let { alarmAccountKey(it.origin, it.user) }

    /**
     * Drops presence on hestia: rotates a receipts/budget token without `presence_opt_in`, or revokes/clears a
     * presence-only token (which cannot rotate without `presence_opt_in` without answering 403 `budget_forbidden`).
     * @return true once presence has been withdrawn or durably queued for revocation.
     */
    suspend fun rotatePresence(): Boolean {
        val current = binding ?: return false
        val credential = current.ownedCredential ?: return false
        val authorization = current.authorization
        val presenceOnly = credential.isPresenceOnly || authorization?.isPresenceOnly == true
        if (credential.expired) {
            if (!presenceOnly && !credential.presenceOptedOut) return !credential.unsettled && !presenceIntent()
            if (!credential.presenceOptedOut && presenceIntent()) return false
            if (!credential.unsettled && credential.token in current.optedOutDropAttemptedTokens) return false
            if (mutableState.value.isChecking || !beginMutation(current.key)) return false
            publish(current)
            return try {
                if (credential.unsettled) {
                    revokePresenceOnly(current, credential)
                } else {
                    clearEndedPresenceOnly(current, authorization, credential)
                }
            } finally {
                finishMutation(current)
            }
        }
        if (!presenceOnly && authorization == null) return false
        if (mutableState.value.isChecking || !beginMutation(current.key)) return false
        publish(current)
        try {
            val keep = presenceIntent() && HestiaPresenceReportPermission in credential.issuedPermissions
            if (!keep && presenceOnly) {
                return revokePresenceOnly(current, credential)
            }
            val verifiedAuthorization = authorization ?: return false
            return rotate(current, verifiedAuthorization, credential, keep) && !keep
        } finally {
            finishMutation(current)
        }
    }

    /** Withdraws presence from [credential] after an in-flight opt-out: revokes if presence-only, else rotates. */
    private suspend fun withdrawPresenceToken(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        credential: HestiaDeviceCredential,
    ): Boolean = if (credential.isPresenceOnly || authorization.isPresenceOnly) {
        revokePresenceOnly(current, credential)
    } else {
        rotate(current, authorization, credential, keep = false)
    }

    /** Durably queues self-revoke for a presence-only token and drains now; WorkManager/foreground retries if offline. */
    private suspend fun revokePresenceOnly(
        current: Binding,
        credential: HestiaDeviceCredential,
    ): Boolean = withContext(NonCancellable) {
        val queued = queueDurableRevoke(credential)
        if (!queued) return@withContext false
        store.clearRenewalPrior(credential)
        if (binding === current) {
            current.presenceInstalledPending = false
            if (current.ownedCredential?.token == credential.token) {
                current.ownedCredential = null
                current.credentialMissing = true
                current.generation = ++generation
            }
        }
        store.coordinator.drain(store, api)
        requestRevocations()
        if (binding === current) restore(current)
        true
    }

    /**
     * Opt-out with an ended presence-only token: durably marks the ended token as opted out so it is never renewed
     * with `presence_opt_in`, asks hestia at 0.133.0 to drop any unused renewal successor (including after the
     * account gained receipts or a budget, probing 0.133.0 support for that case only), revokes any 200 token,
     * clears on `403 budget_forbidden`, `409 device_token_prior_invalid`, or when the probe confirmed unsupported /
     * no renewal retry, and keeps the marked token on disk across restarts if the probe or request failed.
     */
    private suspend fun clearEndedPresenceOnly(
        current: Binding,
        authorization: HestiaDeviceAuthorization?,
        credential: HestiaDeviceCredential,
        recordFailureMessage: Boolean = false,
    ): Boolean = withContext(NonCancellable) {
        val marked = store.markPresenceOptedOut(credential)
        if (marked && binding === current && current.ownedCredential?.token == credential.token) {
            current.ownedCredential = current.ownedCredential?.asPresenceOptedOut()
        }
        if (authorization == null) return@withContext false
        val canDropOnServer = when {
            authorization.isPresenceOnly -> authorization.supportsPresenceOnlyRenewalRetry
            authorization.isPresenceOnlyCandidate -> {
                if (!authorization.presenceUnsupported) return@withContext false
                false
            }
            else -> {
                if (binding !== current) return@withContext false
                current.optedOutDropAttemptedTokens += credential.token
                val negotiation = try {
                    api.probePresenceOnlySupport(authorization.session) { binding === current }
                } catch (_: CancellationException) {
                    return@withContext false
                }
                when (negotiation.support) {
                    HestiaPresenceOnlySupport.Failed -> {
                        if (recordFailureMessage && binding === current) {
                            current.message = R.string.hestia_network_unavailable
                        }
                        return@withContext false
                    }
                    HestiaPresenceOnlySupport.Unsupported -> false
                    HestiaPresenceOnlySupport.Supported -> negotiation.renewalRetry
                }
            }
        }
        if (canDropOnServer) {
            if (binding !== current) return@withContext false
            current.optedOutDropAttemptedTokens += credential.token
            val settled = try {
                val issued = api.dropEndedPresenceOnly(
                    authorization.session, deviceName, credential,
                ) { binding === current }
                queueDurableRevoke(issued)
                store.coordinator.drain(store, api)
                requestRevocations()
                true
            } catch (_: CancellationException) {
                return@withContext false
            } catch (failure: HestiaDeviceRequestFailure) {
                val done = (failure.status == 403 && failure.code == HestiaDeviceExchangeApi.BudgetForbidden) ||
                    (failure.status == 409 && failure.code == HestiaDeviceExchangeApi.PriorTokenInvalid)
                if (!done && recordFailureMessage && binding === current) {
                    recordExchangeFailure(current, failure)
                }
                done
            } catch (failure: HestiaFailure) {
                if (recordFailureMessage && binding === current) {
                    current.message = failure.messageResource()
                }
                false
            }
            if (!settled) return@withContext false
        }
        val removal = store.clearIfCurrent(credential)
        if (removal == HestiaDeviceCredentialRemoval.Unavailable) return@withContext false
        store.clearRenewalPrior(credential)
        if (binding === current) {
            current.presenceInstalledPending = false
            if (current.ownedCredential?.token == credential.token) {
                current.ownedCredential = null
                current.credentialMissing = true
                current.generation = ++generation
            }
            restore(current)
        }
        true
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
        if (binding === current && replaceInstalled(credential, rotated)) {
            current.ownedCredential = installedCredential(current, rotated)
            true
        } else {
            revokeStranded(rotated)
        }
    }

    /** A failed write may still have installed [replacement], and only a read can tell. */
    private suspend fun replaceInstalled(old: HestiaDeviceCredential, replacement: HestiaDeviceCredential): Boolean =
        store.replaceIfCurrent(old, replacement) ||
            (store.readInstalled() as? HestiaDeviceCredentialRead.Found)?.credential?.token == replacement.token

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
            if (!store.leaseRetirement(old)) return notStarted
            try {
                if (binding !== current || current.ownedCredential !== old || !begin.commit(old.asReporter())) {
                    return notStarted
                }
                return replaceForPresence(current, authorization, old)
            } finally {
                // The journal stays for this: it goes if the old token is still in use, and is revoked otherwise.
                withContext(NonCancellable) {
                    store.releaseRetirement(old)
                    requestRevocations(fallback = true)
                }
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
        val result = try {
            api.exchange(authorization, deviceName, presenceOptIn = true) { binding === current }
        } catch (failure: HestiaDeviceRequestFailure) {
            // Only hestia's own limit refusal is known to come before the insert, as for a pair.
            val limit = failure.status == 409 && failure.code == HestiaDeviceExchangeApi.DeviceLimitReached
            return@withContext if (limit) refused else AlarmEnrollOutcome.Unknown
        } catch (_: HestiaFailure) {
            return@withContext AlarmEnrollOutcome.Unknown
        }
        val fresh = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> return@withContext discard(result.credential)
            is HestiaDeviceExchangeResult.RejectedIssuance -> return@withContext discard(result.credential)
        }
        // The person may have opted out meanwhile, and a token that cannot report is no better than the old one.
        val wanted = binding === current && presenceIntent() && current.permits(fresh) &&
            HestiaPresenceReportPermission in fresh.issuedPermissions
        if (!wanted || !replaceInstalled(old, fresh)) return@withContext discard(fresh)
        if (binding === current) {
            current.ownedCredential = installedCredential(current, fresh)
            // What is open now holds the old token, so it binds again.
            current.generation = ++generation
        }
        // If this fails, the journal still queues it. In the same slot hestia has already retired it.
        if (fresh.tokenId != old.tokenId) queueDurableRevoke(old)
        if (binding === current) AlarmEnrollOutcome.Installed else refused
    }

    private suspend fun discard(credential: HestiaDeviceCredential): AlarmEnrollOutcome =
        if (queueDurableRevoke(credential)) AlarmEnrollOutcome.Refused else AlarmEnrollOutcome.Unknown

    /** A presence token may wait for the worker, like the one that sign-out queues. @return false: it is not installed. */
    private suspend fun revokeStranded(credential: HestiaDeviceCredential): Boolean {
        queueDurableRevoke(credential)
        if (!requestRevocations() || !credential.needsRevocation) store.coordinator.drain(store, api)
        return false
    }

    fun refresh(
        onUnavailable: (() -> Unit)? = null,
        onVerified: (() -> Unit)? = null,
        onCancelled: (() -> Unit)? = null,
    ) {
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
        vaultReload?.cancel()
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
        val keepSupportsAlarm0103 = mutableState.value.supportsAlarm0103
        val keepReadEvents = mutableState.value.canReadEvents
        val keepAlarmKnown = mutableState.value.alarmKnown
        val keepAlarmRecheck = mutableState.value.alarmRecheckRequired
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
            supportsAlarm0103 = keepSupportsAlarm0103,
            canReadEvents = keepReadEvents,
            alarmKnown = keepAlarmKnown,
            alarmRecheckRequired = keepAlarmRecheck,
        )
        var credentialApplied = false
        var settled = false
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
                val retryAlarm = current.alarmRefused && denial == null && !legacy
                mutableState.value = HestiaDevicePairingState(
                    requiresUpdate = legacy,
                    denial = denial,
                    // A failed check only preserves a denial already confirmed by a capability check.
                    alarmKnown = keepAlarmKnown && !keepAlarm,
                    alarmRecheckRequired = retryAlarm,
                )
                settled = true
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
            current.alarmAuthorization = null
            current.confirmedRefusals = refusals
            current.needsSignIn = false
            current.grantsStale = false
            current.message = null
            applyInstalled(current, stored)
            credentialApplied = true
            publish(current)
            val renewAfterForeground = foregroundRenewalOwed
            foregroundRenewalOwed = false
            if (binding === current && currentCoroutineContext().isActive) {
                settled = true
                if (onVerified != null) {
                    onVerified()
                } else if (renewAfterForeground ||
                    current.ownedCredential?.let { it.expired && !it.unsettled && it.presenceOptedOut } == true
                ) {
                    maybeAutoRenew(checkPresenceFirst = false)
                }
            }
        }.also { check ->
            check.invokeOnCompletion { cause ->
                runQueuedAlarmRecheck(current)
                // A reload asked for during this check was refused, so look once more. Not after a check that was
                // cancelled or refused: a reload also settles foreign tokens, which needs an answer from hestia first.
                // A reload never asks for another one, or the two could chain. The queued check above may have ended already.
                val isLatest = binding === current && current.generation == revision
                if (cause == null && credentialApplied && isLatest) reloadIfVaultRecovered()
                if (!settled) onCancelled?.invoke()
            }
        }
    }

    /**
     * Probes Hestia without changing pairing state so a 403 while deleting a discarded draft can be told apart
     * from losing receipt-submission access.
     */
    suspend fun stillAllowsReceiptAdd(expected: HestiaPairedDeviceAccess): Boolean {
        val current = binding?.takeIf {
            it.sessionId == expected.sessionId && it.ownedCredential === expected.credential
        } ?: return false
        val authorization = try {
            api.probe(current.session) { binding === current } ?: return false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        if (binding !== current || current.ownedCredential !== expected.credential) return false
        return ReceiptAdd in authorization.receiptGrants(expected.credential)
    }

    fun receiptInboxAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canReviewReceipts) binding?.pairedAccess() else null

    fun receiptSubmissionAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canSubmitReceipt) binding?.pairedAccess() else null

    /**
     * Whether [login], a [HestiaPairedDeviceAccess.sessionId], may go on adding the receipt it started. Only an
     * answer from Hestia ends that: while it is asked again or the token is renewed, and when it gives no answer,
     * nothing is known to have changed.
     */
    fun mayAddReceipt(login: Long): Boolean {
        val current = binding?.takeIf { it.sessionId == login } ?: return false
        val checked = state.value
        val unanswered = current.authorization == null && checked.denial == null && !checked.requiresUpdate
        return unanswered || checked.isChecking || current.key in mutations || receiptSubmissionAccess() != null
    }

    fun nativeBudgetAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canReadNativeBudget) binding?.pairedAccess() else null

    /**
     * Installs the observer [HestiaConnectionScreen] runs when pairing state changes. A resolved-access
     * change publishes that state and runs the observer before the credential read.
     */
    internal fun observeBudget(budget: HestiaBudgetStore, inbox: HestiaReceiptInboxStore? = null) {
        syncOpenBudget = { bindObservedPairing(inbox, budget) }
    }

    /** @return whether a pairing started. */
    fun pair(): Boolean {
        val current = binding ?: return false
        val authorization = current.authorization?.takeIf { it.canPairDevice } ?: return false
        val snapshot = mutableState.value
        // Hestia may still accept an unsettled token, so that one is replaced as well, rather than given a second slot.
        val prior = current.ownedCredential?.takeIf { it.unsettled || !it.expired }
        if (prior?.expired == false) {
            if (snapshot.ui?.canPairAgain != true || snapshot.ui.isBusy || presenceNeedsUnpair()) return false
        } else if (!snapshot.canPair) {
            return false
        }
        return mutate(current, tracksPair = true) {
            // Acquire the lease without a cancellation gap that could leak the open lock.
            when (val start = withContext(NonCancellable) {
                if (prior?.unsettled == true) {
                    val pending = readAttempt(current) as? HestiaPairingAttemptRead.Pending
                    if (pending != null && !pending.inFlight &&
                        (pending.attempt.verifiedSlot == null || pending.attempt.matches(prior.tokenId))
                    ) {
                        attemptStore.clearIfIdle(current.session.origin, current.session.user, pending.attempt)
                    }
                }
                attemptStore.start(current.session.origin, current.session.user)
            }) {
                is HestiaPairingAttemptStart.Started -> {
                    var automaticRevoke = false
                    try {
                        start.lease.use { lease ->
                            currentCoroutineContext().ensureActive()
                            if (prior != null) {
                                rotateExisting(current, authorization, prior, lease) { automaticRevoke = true }
                            } else {
                                pairFresh(current, authorization, lease) { automaticRevoke = true }
                            }
                        }
                    } finally {
                        // After the lease, which the marker's removal waits for.
                        if (automaticRevoke) {
                            withContext(NonCancellable) {
                                requestRevocations()
                                store.coordinator.drain(store, api)
                            }
                        }
                    }
                }
                HestiaPairingAttemptStart.Pending -> current.problem = HestiaDevicePairingProblem.ExchangeUncertain
                HestiaPairingAttemptStart.Unavailable -> current.problem = HestiaDevicePairingProblem.Storage
            }
            current.attempt = readAttempt(current)
        }
    }

    /** @param renews the person asked to replace a token that has ended, not for a new pairing. */
    private suspend fun pairFresh(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        lease: HestiaPairingAttemptLease,
        renews: Boolean = false,
        cleanupQueued: () -> Unit,
    ) {
        // Only a ready device (opted in, home saved, location granted) joins the quorum: a silent enrolled
        // device makes its person unknown and blocks auto-arm. A presence-only account needs presence_opt_in.
        val keepRemoved = (renews || current.keepRemovedOnFreshPair) && presenceRemoved()
        val initialOptIn = presenceReady() && authorization.canReportPresence && !keepRemoved
        if (authorization.isPresenceOnly && !initialOptIn) {
            clearAttempt(lease)
            return
        }
        // Finish dropping any ended presence-only token marked opted out before replacing it with a fresh pair,
        // bypassing the once-per-foreground limit because the person started this pair by hand.
        val markedEnded = current.ownedCredential?.takeIf { it.expired && !it.unsettled && it.presenceOptedOut }
            ?: (store.read(current.session.origin, current.session.user) as? HestiaDeviceCredentialRead.Found)
                ?.credential?.takeIf { it.expired && !it.unsettled && it.presenceOptedOut }
        if (markedEnded != null) {
            val settled = clearEndedPresenceOnly(current, authorization, markedEnded, recordFailureMessage = true)
            if (!settled || binding !== current) {
                clearAttempt(lease)
                return
            }
        }
        val readiness = store.availability(verifyWritable = true)
        if (binding !== current || readiness != HestiaDeviceCredentialAvailability.Empty) {
            current.problem = readiness.problem()
            clearAttempt(lease)
        } else {
            val optIn = presenceReady() && authorization.canReportPresence && !keepRemoved
            if (authorization.isPresenceOnly && !optIn) {
                clearAttempt(lease)
                return
            }
            exchange(current, authorization, optIn, lease, cleanupQueued)
        }
    }

    /**
     * Sends [prior] as `prior_token`, so that hestia replaces it in its slot. A journal marks it as unsettled from just
     * before the request until its end is known. What hestia refuses leaves it as it was. After a lost or unclear answer
     * nothing uses it until the person has checked the paired devices and pairs again.
     */
    private suspend fun rotateExisting(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
        lease: HestiaPairingAttemptLease,
        cleanupQueued: () -> Unit,
    ) {
        if (binding !== current || current.ownedCredential !== prior) {
            clearAttempt(lease)
            return
        }
        val keep = presenceIntent() && HestiaPresenceReportPermission in prior.issuedPermissions
        if ((prior.isPresenceOnly || authorization.isPresenceOnly) && !keep) {
            clearAttempt(lease)
            revokePresenceOnly(current, prior)
            return
        }
        var end = HestiaRotationEnd.Unchanged
        var priorInvalid = false
        var settled = false
        withContext(NonCancellable) {
            if (!store.beginRotation(prior)) {
                clearAttempt(lease)
                restore(current)
                // Any other credential, or none, speaks for itself.
                if (binding === current && current.ownedCredential?.token == prior.token) {
                    current.problem = HestiaDevicePairingProblem.Storage
                }
                return@withContext
            }
            try {
                val result = api.exchange(
                    authorization, deviceName, prior, presenceOptIn = keep, onSending = { end = HestiaRotationEnd.Unanswered },
                ) { binding === current }
                // Whatever hestia issued, it has replaced the old token.
                end = HestiaRotationEnd.Ended
                installRotated(current, authorization, prior, result, lease, cleanupQueued)
            } catch (failure: HestiaDeviceRequestFailure) {
                if (failure.status == 409 && failure.code == HestiaDeviceExchangeApi.PriorTokenInvalid) {
                    // It may have ended, or belong to another ledger now. Then hestia still accepts it, and would count
                    // this phone twice. So it is revoked, and what cannot be stored stays as it is.
                    priorInvalid = queueDurableRevoke(prior)
                    if (priorInvalid) end = HestiaRotationEnd.Ended
                    cleanupQueued()
                } else {
                    // Hestia's own refusals come before it changes anything. Without its code an intermediary may have
                    // answered, and a 5xx says nothing for sure.
                    if (failure.code != null && failure.status in 400..499) end = HestiaRotationEnd.Unchanged
                    recordExchangeFailure(current, failure)
                }
            } catch (failure: HestiaFailure) {
                current.message = failure.messageResource()
            } finally {
                settled = store.finishRotation(prior, end)
                // The journal goes first: a marker that is left beside a token in use then means that nothing was sent.
                if (end == HestiaRotationEnd.Unchanged) clearAttempt(lease)
                if (binding === current && current.ownedCredential === prior) {
                    val problem = current.problem
                    restore(current)
                    current.problem = if (settled) current.problem ?: problem else HestiaDevicePairingProblem.Storage
                }
            }
        }
        if (!priorInvalid) return
        if (settled && binding === current) {
            if (presenceRemoved()) current.keepRemovedOnFreshPair = true
            pairFresh(current, authorization, lease, renews = true, cleanupQueued)
        } else {
            clearAttempt(lease)
        }
    }

    /** Installs what hestia issued in place of [prior], or has it revoked. */
    private suspend fun installRotated(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        prior: HestiaDeviceCredential,
        result: HestiaDeviceExchangeResult,
        lease: HestiaPairingAttemptLease,
        cleanupQueued: () -> Unit,
    ) {
        val credential = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> result.credential
            is HestiaDeviceExchangeResult.RejectedIssuance -> result.credential
        }
        if (result !is HestiaDeviceExchangeResult.Issued || binding !== current || !current.permits(credential)) {
            if (binding === current) current.problem = HestiaDevicePairingProblem.RequestRejected
            settleUnused(credential, lease, cleanupQueued)
            return
        }
        if (!lease.recordVerifiedSlot(credential.tokenId) || !replaceInstalled(prior, credential)) {
            current.problem = HestiaDevicePairingProblem.Storage
            settleUnused(credential, lease, cleanupQueued)
            return
        }
        if (binding !== current) {
            settleUnused(credential, lease, cleanupQueued)
            return
        }
        val installed = installedCredential(current, credential)
        current.ownedCredential = installed
        current.generation = ++generation
        current.deviceLimit = null
        current.keepRemovedOnFreshPair = false
        current.pairSucceeded++
        lease.clear()
        if (!presenceIntent() && HestiaPresenceReportPermission in installed.issuedPermissions) {
            withdrawPresenceToken(current, authorization, installed)
        }
    }

    fun resetUncertainPairingAfterConfirmation() {
        val current = binding ?: return
        val expected = (current.attempt as? HestiaPairingAttemptRead.Pending)?.attempt ?: return
        if (!mutableState.value.canResetAttempt || mutations.isNotEmpty()) return
        mutate(current) {
            val availability = store.availability()
            if (binding !== current || current.authorization?.canPairDevice != true) return@mutate
            // An unsettled token stays installed, and the next pairing replaces it.
            val unsettled = current.ownedCredential?.unsettled == true &&
                availability == HestiaDeviceCredentialAvailability.Present
            if (unsettled || availability == HestiaDeviceCredentialAvailability.Empty) {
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
        if (current.authorization?.offersExchange != true || mutableState.value.isChecking) return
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
                if (outcome == HestiaDeviceCredentialRemoval.Unavailable) {
                    // Only the local removal is left, and nothing may use the token until then.
                    store.handoff(HestiaRevocationHandoff(credential, terminal = HestiaDeviceRevocation.Done))
                    requestRevocations()
                } else if (departing?.token == credential.token) {
                    departing = null
                }
                if (binding === current) {
                    if (outcome == HestiaDeviceCredentialRemoval.Unavailable) {
                        // The server already revoked the token, so stop alarm push even though local cleanup failed.
                        onUnpairStopPush()
                        // The credential may still be installed, so its cooldown stays too.
                        current.problem = HestiaDevicePairingProblem.Storage
                    } else {
                        current.keepRemovedOnFreshPair = false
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
        optIn: Boolean,
        lease: HestiaPairingAttemptLease,
        cleanupQueued: () -> Unit,
    ) {
        val result = try {
            api.exchange(authorization, deviceName, presenceOptIn = optIn) { binding === current }
        } catch (failure: HestiaDeviceRequestFailure) {
            if (failure.status == 409 && failure.code == HestiaDeviceExchangeApi.DeviceLimitReached) {
                current.deviceLimit = HestiaDeviceLimit(deviceName, null, authorization.pairsOwnSlot)
                clearAttempt(lease)
            } else {
                recordExchangeFailure(current, failure)
            }
            return
        } catch (failure: HestiaFailure) {
            current.message = failure.messageResource()
            return
        }
        withContext(NonCancellable) {
            when (result) {
                is HestiaDeviceExchangeResult.Issued -> {
                    install(current, result.credential, lease, cleanupQueued)
                    // The person may have opted out while the exchange was in flight: settle with the current
                    // intent, so a token they no longer want does not keep this device in the quorum.
                    val installed = current.ownedCredential
                    if (binding === current && installed != null && !presenceIntent() &&
                        HestiaPresenceReportPermission in installed.issuedPermissions
                    ) {
                        withdrawPresenceToken(current, authorization, installed)
                    }
                }
                is HestiaDeviceExchangeResult.RejectedIssuance -> {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                    settleUnused(result.credential, lease, cleanupQueued)
                }
                is HestiaDeviceExchangeResult.Superseded -> settleUnused(result.credential, lease, cleanupQueued)
            }
        }
    }

    private fun recordExchangeFailure(current: Binding, failure: HestiaDeviceRequestFailure) {
        when (failure.status) {
            // For a fresh pairing only Hestia's exact pre-commit 409 codes precede issuance; any other status may come
            // from an intermediary after a commit, so its marker waits for a confirmed reset.
            401 -> current.needsSignIn = true
            408 -> Unit
            // Hestia withdrew the grant after the capability check (budget_forbidden). Nothing is sent
            // again, even after a confirmed reset, until a fresh check of capabilities succeeds.
            403 -> {
                current.problem = HestiaDevicePairingProblem.RequestRejected
                current.grantsStale = true
            }
            in 400..499 -> current.problem = HestiaDevicePairingProblem.RequestRejected
        }
        current.message = if (failure.status == 403) R.string.hestia_control_forbidden else failure.redirectMessage()
    }

    private suspend fun install(
        current: Binding,
        credential: HestiaDeviceCredential,
        lease: HestiaPairingAttemptLease,
        cleanupQueued: () -> Unit,
    ) {
        if (binding !== current || !current.permits(credential)) {
            if (binding === current) current.problem = HestiaDevicePairingProblem.RequestRejected
            settleUnused(credential, lease, cleanupQueued)
            return
        }
        if (!lease.recordVerifiedSlot(credential.tokenId)) {
            current.problem = HestiaDevicePairingProblem.Storage
            settleUnused(credential, lease, cleanupQueued)
            return
        }
        when (store.saveIfEmpty(credential)) {
            HestiaDeviceCredentialSave.Saved -> {
                if (binding === current) {
                    val installed = installedCredential(current, credential)
                    current.ownedCredential = installed
                    current.generation = ++generation
                    current.deviceLimit = null
                    current.keepRemovedOnFreshPair = false
                    current.pairSucceeded++
                    if (HestiaPresenceReportPermission in installed.issuedPermissions) {
                        current.presenceInstalledPending = true
                    }
                    lease.clear()
                } else {
                    settleUnused(credential, lease, cleanupQueued)
                }
            }
            HestiaDeviceCredentialSave.AlreadyInstalled -> {
                if (binding === current) {
                    current.ownedCredential = installedCredential(current, credential)
                    current.generation = ++generation
                    current.deviceLimit = null
                    current.keepRemovedOnFreshPair = false
                    current.pairSucceeded++
                }
                lease.clear()
            }
            HestiaDeviceCredentialSave.DifferentCredential -> {
                current.problem = HestiaDevicePairingProblem.Occupied
                settleUnused(credential, lease, cleanupQueued)
            }
            HestiaDeviceCredentialSave.Unavailable -> {
                current.problem = HestiaDevicePairingProblem.Storage
                settleUnused(credential, lease, cleanupQueued)
            }
        }
    }

    /** Queues the revoke of a token that stays unused. Its marker goes once hestia confirms, which needs [lease] closed. */
    private suspend fun settleUnused(
        credential: HestiaDeviceCredential,
        lease: HestiaPairingAttemptLease,
        cleanupQueued: () -> Unit,
    ) {
        // Without a marker to link, the pairing stays uncertain until the person resets it.
        val marker = if (lease.requireManualRecovery()) attemptStore.read(credential.origin, credential.actor) else null
        val link = (marker as? HestiaPairingAttemptRead.Pending)?.let { LinkedPairingAttempt(credential.actor, it.attempt) }
        queueDurableRevoke(credential, link)
        cleanupQueued()
    }

    private suspend fun installedCredential(current: Binding, candidate: HestiaDeviceCredential): HestiaDeviceCredential =
        (store.read(current.session.origin, current.session.user) as? HestiaDeviceCredentialRead.Found)
            ?.credential?.takeIf { it.token == candidate.token } ?: candidate

    private suspend fun clearAttempt(lease: HestiaPairingAttemptLease) {
        withContext(NonCancellable) { lease.clear() }
    }

    private suspend fun restore(current: Binding) {
        val stored = readInstalled(current)
        if (binding !== current) return
        applyInstalled(current, stored)
    }

    private fun applyInstalled(current: Binding, stored: InstalledCredential) {
        // An unreadable record takes the token out of use, but sign-out may still need its last readable bearer.
        if (stored.credential != null) {
            departing = null
        } else if (stored.problem == HestiaDevicePairingProblem.Storage) {
            current.ownedCredential?.let { departing = it }
        }
        current.ownedCredential = stored.credential
        current.credentialMissing = stored.missing
        current.credentialUnreadable = stored.unreadable
        current.unreadableAdmission = stored.unreadableAdmission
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
        var unreadable = false
        revokeForeignPresence(current)
        val stored = store.readWithAdmission(current.session.origin, current.session.user)
        val problem = when (val record = stored.read) {
            is HestiaDeviceCredentialRead.Found -> if (current.owns(record.credential)) {
                // Receipt grants govern use and issuance. This record remains revocable by its owner.
                credential = record.credential
                null
            } else {
                HestiaDevicePairingProblem.Occupied
            }
            // Read, and there is none in use, even if the slot can't be used for another one yet.
            HestiaDeviceCredentialRead.Missing -> store.availability().problem().also { missing = it == null }
            // A corrupt credential never comes back, so this phone counts as not paired.
            HestiaDeviceCredentialRead.Corrupt -> HestiaDevicePairingProblem.Storage
            HestiaDeviceCredentialRead.Unavailable -> HestiaDevicePairingProblem.Storage.also { unreadable = true }
        }
        var attempt = readAttempt(current)
        val marker = (attempt as? HestiaPairingAttemptRead.Pending)?.attempt
        // Beside a token in use, a marker without a slot is from a "Pair again" that sent nothing: had it, the token would
        // be unsettled.
        if (binding === current && marker != null && credential != null && !credential.expired &&
            (marker.verifiedSlot == null || marker.matches(credential.tokenId))
        ) {
            attemptStore.clearIfIdle(current.session.origin, current.session.user, marker)
            attempt = readAttempt(current)
        }
        // A worker may have read the vault since. Only the admission of this read shows that it moved on.
        val unreadableAdmission = stored.admission.takeIf { unreadable }
        return InstalledCredential(credential, problem, attempt, missing, unreadable, unreadableAdmission)
    }

    private fun beginMutation(key: CredentialScope): Boolean {
        if (mutations.putIfAbsent(key, CompletableDeferred()) != null) return false
        vaultReload?.cancel()
        return true
    }

    private fun finishMutation(current: Binding, tracksPair: Boolean = false) {
        mutations.remove(current.key)?.complete(Unit)
        if (binding === current) {
            if (tracksPair) current.pairAttemptEnded++
            publish(current)
            if (current.presenceInstalledPending) {
                current.presenceInstalledPending = false
                onPresenceTokenInstalled()
            }
            if (current.refreshAfterMutation) {
                val renewAfter = current.autoRenewAfterRefresh
                val checkPresence = current.checkPresenceBeforeRenew
                current.refreshAfterMutation = false
                current.autoRenewAfterRefresh = false
                current.checkPresenceBeforeRenew = false
                if (renewAfter) refresh(onVerified = { maybeAutoRenew(checkPresence) }) else refresh()
            }
            runQueuedAlarmRecheck(current)
        } else if (binding?.key == current.key) {
            refresh()
        }
    }

    /** @return whether [operation] started: one runs at a time. */
    private fun mutate(current: Binding, tracksPair: Boolean = false, operation: suspend () -> Unit): Boolean {
        if (!beginMutation(current.key)) return false
        current.message = null
        current.problem = null
        publish(current)
        scope.launch {
            try {
                if (binding === current) operation()
            } finally {
                finishMutation(current, tracksPair)
            }
        }
        return true
    }

    private suspend fun readAttempt(current: Binding): HestiaPairingAttemptRead =
        attemptStore.read(current.session.origin, current.session.user)

    private fun publish(current: Binding) {
        if (binding !== current) return
        val authorization = current.authorization ?: return
        val alarm = current.alarmAuthorization ?: authorization
        // An expired token no longer holds a usable slot: the user pairs again, which replaces it.
        val paired = current.ownedCredential?.expired == false
        val unsettledPresenceToken = current.ownedCredential?.let {
            it.unsettled && HestiaPresenceReportPermission in it.issuedPermissions
        } == true
        val allowsPresenceFreshPair = !authorization.isPresenceOnly || presenceReady()
        val offersPairing = authorization.canPairDevice &&
            (allowsPresenceFreshPair || (unsettledPresenceToken && presenceIntent()))
        if (!paired && !offersPairing) {
            // Nothing to pair, but the alarm uses the session, and Settings shows the presence toggle by its grant.
            mutableState.value = HestiaDevicePairingState(
                requiresUpdate = !authorization.offersExchange && !authorization.isPresenceOnlyCandidate,
                canReportPresence = authorization.canReportPresence,
                presenceKnown = authorization.presenceResolved,
                presenceUnsupported = authorization.presenceUnsupported,
                hasExpiredDevice = hasExpiredDevice(),
            ).withAlarm(alarm)
            return
        }
        val pendingAttempt = current.attempt as? HestiaPairingAttemptRead.Pending
        val unsettledReplacement = current.ownedCredential?.takeIf { it.unsettled }?.let { owned ->
            current.attempt == HestiaPairingAttemptRead.Missing ||
                (pendingAttempt != null && !pendingAttempt.inFlight &&
                    (pendingAttempt.attempt.verifiedSlot == null || pendingAttempt.attempt.matches(owned.tokenId)))
        } == true
        val status = when {
            paired -> HestiaDevicePairingStatus.Paired
            unsettledReplacement -> HestiaDevicePairingStatus.PairAgain
            else -> HestiaDevicePairingStatus.NotPaired
        }
        val busy = current.key in mutations
        val problem = when (current.attempt) {
            HestiaPairingAttemptRead.Missing -> current.problem
            HestiaPairingAttemptRead.Unavailable -> HestiaDevicePairingProblem.Storage
            is HestiaPairingAttemptRead.Pending ->
                if (unsettledReplacement) current.problem else HestiaDevicePairingProblem.ExchangeUncertain
        }
        val canRecover = current.problem == null || current.problem == HestiaDevicePairingProblem.RequestRejected
        val deviceAccess = current.pairedAccess()
        val readsBudget = deviceAccess?.let { authorization.allowsBudget(it.credential) } == true
        val admittedCredential = current.ownedCredential?.takeIf { !it.expired && store.cachedAdmission(it) }
        val presenceTokenNeedsUpgrade = admittedCredential?.isPresenceOnly == true &&
            (authorization.canReadBudget || authorization.canAddReceipt)
        val needsPairing = (authorization.hasDelegatedBudgetGrant ||
            (authorization.canReadBudget && admittedCredential?.isPresenceOnly == true)) && !readsBudget
        val tokenNeedsBudget = (authorization.hasDelegatedBudgetGrant &&
            admittedCredential?.let(authorization::allowsBudget) != true) || presenceTokenNeedsUpgrade
        val lacksPresence = presenceReady() && authorization.canReportPresence &&
            admittedCredential?.let { HestiaPresenceReportPermission !in it.issuedPermissions } == true
        // Mirrors iOS offersRotatingDevicePair: rotation keeps the token's permission ceiling, so it cannot
        // add budget.view, receipts, or presence.report to a bound slot that lacks them. Without a contract it
        // would even take them away.
        val canRotate = authorization.exchangeContract != null
        val allowsPresenceRotation = !authorization.isPresenceOnly ||
            (presenceIntent() && admittedCredential?.let { HestiaPresenceReportPermission in it.issuedPermissions } == true)
        val canPairAgain = paired && admittedCredential != null && authorization.canPairDevice &&
            allowsPresenceRotation && !current.needsSignIn && problem == null && !current.grantsStale &&
            !tokenNeedsBudget && !lacksPresence && canRotate && !presenceNeedsUnpair()
        val presenceOnlyUi = !authorization.canAddReceipt && !authorization.canReadBudget &&
            (authorization.isPresenceOnly || current.ownedCredential?.isPresenceOnly == true)
        mutableState.value = HestiaDevicePairingState(
            ui = HestiaDevicePairingUi(
                status = status,
                isBusy = busy,
                needsSignIn = current.needsSignIn,
                canPairAgain = canPairAgain,
                message = current.message
                    ?: R.string.hestia_pairing_update_required.takeIf { !authorization.offersExchange }
                    ?: R.string.hestia_pairing_pair_again.takeIf { unsettledReplacement || hasExpiredDevice() },
                accessGeneration = current.generation,
                budgetOnly = !authorization.canAddReceipt && authorization.canReadBudget,
                presenceOnly = presenceOnlyUi,
                includesBudget = readsBudget,
                attemptEnded = current.pairAttemptEnded,
                pairSucceeded = current.pairSucceeded,
            ),
            canPair = offersPairing && !paired && !busy && !current.needsSignIn && problem == null &&
                !current.grantsStale && (canRotate || current.ownedCredential?.unsettled != true),
            problem = problem,
            canResetAttempt = offersPairing && !paired && !unsettledReplacement && !busy &&
                !current.needsSignIn && !current.grantsStale && canRecover &&
                (current.attempt as? HestiaPairingAttemptRead.Pending)?.inFlight == false,
            // Scan and review follow the receipt credential, as they do without a budget grant.
            // The bound-slot status above is only the Settings paired and unpair presentation.
            canReviewReceipts = deviceAccess?.grants?.containsAll(ReceiptReviewPermissions) == true,
            canSubmitReceipt = deviceAccess?.grants?.contains(ReceiptAdd) == true,
            canReadNativeBudget = readsBudget,
            requiresUpdate = !authorization.offersExchange,
            deviceLimit = current.deviceLimit.takeUnless { paired },
            budgetNeedsPairing = needsPairing,
            budgetNeedsUnpair = needsPairing && paired,
            canReportPresence = authorization.canReportPresence,
            presenceKnown = authorization.presenceResolved,
            presenceUnsupported = authorization.presenceUnsupported,
            hasExpiredDevice = hasExpiredDevice(),
        ).withAlarm(alarm)
    }

    private fun HestiaDevicePairingState.withAlarm(authorization: HestiaDeviceAuthorization) = copy(
        canViewAlarm = authorization.canViewAlarm,
        canControlAlarm = authorization.canControlAlarm,
        canManageUsers = authorization.canManageUsers,
        supportsAlarm0103 = authorization.supportsAlarm0103,
        canReadEvents = authorization.canReadEvents,
        alarmKnown = authorization.alarmResolved,
        alarmViewLost = authorization.alarmViewLost,
    )

    private fun Binding.pairedAccess(): HestiaPairedDeviceAccess? {
        if (key in mutations || needsSignIn || attempt != HestiaPairingAttemptRead.Missing) return null
        val credential = ownedCredential?.takeIf { !it.expired && store.cachedAdmission(it) } ?: return null
        val verifiedAuthorization = authorization ?: return null
        return HestiaPairedDeviceAccess(credential, verifiedAuthorization, generation, sessionId)
    }

    private class InstalledCredential(
        val credential: HestiaDeviceCredential?,
        val problem: HestiaDevicePairingProblem?,
        val attempt: HestiaPairingAttemptRead,
        val missing: Boolean,
        val unreadable: Boolean,
        val unreadableAdmission: HestiaDeviceRevocationCoordinator.Admission? = null,
    )

    private class Binding(val session: HestiaSession, var generation: Long) {
        /** Fixed for the binding's life, unlike [generation], which each refresh advances. */
        val sessionId = generation
        val key = CredentialScope(session.origin, session.user)
        var authorization: HestiaDeviceAuthorization? = null
        /** A later answer of [verifyAlarm], which decides only the alarm; null when [authorization] is the newest. */
        var alarmAuthorization: HestiaDeviceAuthorization? = null
        var ownedCredential: HestiaDeviceCredential? = null
        /** The last read found no credential, rather than a vault it could not read. */
        var credentialMissing = false
        var credentialUnreadable = false
        var unreadableAdmission: HestiaDeviceRevocationCoordinator.Admission? = null
        var attempt: HestiaPairingAttemptRead = HestiaPairingAttemptRead.Unavailable
        var problem: HestiaDevicePairingProblem? = null
        var needsSignIn = false
        var deviceLimit: HestiaDeviceLimit? = null
        /** Hestia denied an exchange under these grants; they must be checked again before any retry. */
        var grantsStale = false
        var refreshAfterMutation = false
        var autoRenewAfterRefresh = false
        var checkPresenceBeforeRenew = false
        var presenceInstalledPending = false
        val autoRenewalAttemptedTokens = mutableSetOf<String>()
        val invalidRetryAttemptedTokens = mutableSetOf<String>()
        val optedOutDropAttemptedTokens = mutableSetOf<String>()
        var keepRemovedOnFreshPair = false
        var pairAttemptEnded = 0L
        var pairSucceeded = 0L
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
                it.admits(candidate) && (
                    ReceiptAdd in it.receiptGrants(candidate) ||
                        it.allowsBudget(candidate) ||
                        (it.isPresenceOnly && candidate.isPresenceOnly)
                    )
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
