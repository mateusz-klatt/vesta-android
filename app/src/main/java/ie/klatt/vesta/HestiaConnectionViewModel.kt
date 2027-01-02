package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface HestiaConnectionPage {
    data object Address : HestiaConnectionPage
    data class SignIn(val origin: HestiaOrigin) : HestiaConnectionPage
    data class SigningOut(val destination: HestiaSignOutDestination) : HestiaConnectionPage
    data class Home(
        val origin: HestiaOrigin,
        val identity: HestiaIdentity,
        // A connected account can have calendar or receipt access without room access.
        val summary: HestiaHomeSummary?,
    ) : HestiaConnectionPage
}

internal class HestiaReceiptSubmissionSession(
    val access: HestiaPairedDeviceAccess,
    val store: HestiaReceiptSubmissionStore,
)

internal enum class HestiaReceiptSubmissionOpening {
    Idle, Checking, Rejected,

    /** Hestia gave no answer. Nothing is known to have changed, so the person may try again. */
    Unavailable,
}

internal data class HestiaConnectionUi(
    val address: String = "",
    val page: HestiaConnectionPage = HestiaConnectionPage.Address,
    val isBusy: Boolean = false,
    val isRestoring: Boolean = false,
    @StringRes val message: Int? = null,
    val sessionWillNotPersist: Boolean = false,
    val switchControlDenied: Boolean = false,
    val canRetryRestore: Boolean = false,
    /** A superseded sign-in's record could not be removed or marked, so the action waits for an explicit retry. */
    val canRetryCleanup: Boolean = false,
    val qrLogin: HestiaQrLoginUi = HestiaQrLoginUi(),
) {
    /** As on iOS: before a server is chosen, or on sign-in when the server advertises `qr_login`. */
    val canScanQrLogin: Boolean
        get() = when (page) {
            HestiaConnectionPage.Address -> !isRestoring && !canRetryRestore && !canRetryCleanup
            is HestiaConnectionPage.SignIn -> qrLogin.availableOrigin == page.origin && !canRetryCleanup
            else -> false
        }
}

internal sealed interface HestiaQrLoginMessage {
    data class Text(@StringRes val resource: Int) : HestiaQrLoginMessage

    /** Whole seconds, at most [HestiaQrLoginApi.MaximumRetryDelaySeconds]. */
    data class RetryIn(val seconds: Long) : HestiaQrLoginMessage
}

internal data class HestiaQrLoginUi(
    /** The sign-in origin whose features advertise `qr_login`. */
    val availableOrigin: HestiaOrigin? = null,
    /** A scanned origin awaiting confirmation. The code itself never leaves the view model. */
    val pendingOrigin: HestiaOrigin? = null,
    val message: HestiaQrLoginMessage? = null,
)

@MainThread
internal class HestiaConnectionViewModel(
    private val api: HestiaApi = HestiaApi(),
    requestScope: CoroutineScope? = null,
    private val installationSessions: HestiaInstallationSessionStore? = null,
    val alarmPresence: AlarmPresenceCoordinator? = null,
    val alarmPush: AlarmPushCoordinator? = null,
    pairingFactory: ((CoroutineScope, HestiaDeviceExchangeApi) -> HestiaDevicePairingController)? = null,
) : ViewModel() {
    private val requests = requestScope ?: viewModelScope
    private val state = MutableStateFlow(HestiaConnectionUi())
    val ui = state.asStateFlow()

    // Keep a bearer in memory and use it only through the session's immutable origin.
    private var session: HestiaSession? = null
        set(value) {
            field = value
            alarmPush?.onSession(value)
        }
    private var signingOutSession: HestiaSession? = null
    private var signingOutUnsavedLogin = false
    private var signOutStarted = false
    // Attempts of the current sign-out that left it pending.
    private var failedSignOuts = 0
    // Sessions whose bearer the current sign-out has logged out directly, so a retry never sends them again.
    private val revokedSignOuts = mutableListOf<HestiaSession>()
    // Read under the session store's lock on the IO dispatcher.
    @Volatile private var generation = 0L

    /** Test hook: runs once a failed or superseded sign-in has rolled back and, if needed, logged out. */
    @VisibleForTesting internal var afterRollback: () -> Unit = {}

    /** Test hook: runs after each pass over the queued revocations. */
    @VisibleForTesting internal var afterRevocations: () -> Unit = {}
    private val revocationPass = Mutex()

    // The latest restore of the saved installation. A revocation pass starts only once it has settled.
    private var restoring: Job? = null

    // Bearers of sign-ins that are being verified or saved and are not the installed session yet.
    private val signingInBearers = mutableListOf<String>()

    // Bearers a revocation pass has sent, or is sending, a logout for in this process. Marked under the
    // installation lock before sending, so a sign-in that receives one knows it may be dead.
    private val sentLogouts = mutableListOf<String>()

    // An address edit that waits for cleanup before it is shown.
    @Volatile private var requestedAddress: String? = null

    // The address shown when a saved installation could not be restored yet. Editing back to it offers the retry.
    private var restoreRetryAddress: String? = null

    // Supersessions of sign-in records, by write id, not yet confirmed durable.
    private val cleanups = mutableMapOf<String, Deferred<Boolean>>()

    /** The one coroutine that waits for [cleanups] before an action completes; replaced by each newer action. */
    @VisibleForTesting internal var cleanupWaiter: Job? = null
        private set

    // Completes the action that waits for a failed cleanup, once an explicit retry succeeds.
    private var cleanupRetry: (() -> Unit)? = null

    // The write of a sign-in that has saved, or is saving, but is not applied yet.
    @Volatile private var savingWrite: String? = null
    private var request: Job? = null
    /** The alarm push delete a sign-out waits for before it revokes the session. */
    private var pushCleanup: Job? = null
    private var qrProbe: Job? = null
    private var pendingQrLogin: HestiaQrLoginPayload? = null
    private val discoveryLock = Mutex()
    private val installationChanges = Mutex()
    private var receiptSubmissionRequest = 0L
    private val submission = MutableStateFlow<HestiaReceiptSubmissionSession?>(null)

    /** Kept here, because a draft that nobody wants any more has to go before the next text is read. */
    private val draftCleanup = HestiaReceiptDraftCleanup()
    val receiptSubmission = submission.asStateFlow()
    private val submissionOpening = MutableStateFlow(HestiaReceiptSubmissionOpening.Idle)
    val receiptSubmissionOpening = submissionOpening.asStateFlow()
    private val pairingScreen = MutableStateFlow(false)
    /** Whether the full-screen "Pair device" flow is open for the current Home session. */
    val devicePairingScreen = pairingScreen.asStateFlow()
    val calendar = HestiaCalendarStore(requests, api.calendar, onUnauthorized = ::expireSession)
    /** Home highlights the devices whose state just changed live. */
    val changedDevices = HestiaChangedDevices(requests)
    val devicePairing = pairingFactory?.invoke(requests, api.deviceExchange)

    val alarm = HestiaAlarmStore(
        requests,
        api.alarm,
        currentAccess = { devicePairing?.alarmAccess() },
        events = api.alarmEvents,
        onSessionExpired = { expireSession(it.origin, it) },
        // This phone may remove itself. Removed elsewhere, it learns that from its next report.
        onRemovingDevice = { id ->
            // Held now: an expired login no longer tells which token is this phone's.
            val bearer = devicePairing?.presenceCredential(id)
            val confirmed: () -> Unit = { if (bearer != null) alarmPresence?.onReportingWithdrawn(bearer) }
            confirmed
        },
        onAccessLost = ::explainLostAlarm,
        checks = devicePairing,
        boundSession = { devicePairing?.boundSession() },
    )
    private var explainsLostAlarm = false
    @StringRes private var homeMessage: Int? = null

    /** The alarm screen does not just disappear when hestia takes its access away: Home says why. */
    private fun explainLostAlarm() {
        val access = devicePairing?.state?.value ?: return
        val refused = access.alarmKnown && !access.canViewAlarm ||
            access.denial == HestiaDevicePairingDenial.Forbidden || access.requiresUpdate
        if (refused && state.value.page is HestiaConnectionPage.Home) {
            explainsLostAlarm = true
            state.value = state.value.copy(message = R.string.hestia_control_forbidden)
        }
    }

    private fun clearLostAlarm() {
        if (!explainsLostAlarm) return
        explainsLostAlarm = false
        if (state.value.page is HestiaConnectionPage.Home) {
            state.value = state.value.copy(message = homeMessage)
        }
    }

    /** A notification tap asked for the alarm screen; it opens once the session's access allows it. */
    private var pendingAlarmScreen = false

    init {
        val pairing = devicePairing
        if (pairing != null) {
            requests.launch {
                pairing.state.collect { snapshot ->
                    alarmPush?.onAccess(
                        pairing.boundSession(), snapshot.canViewAlarm, snapshot.alarmKnown, viewLost = snapshot.alarmViewLost,
                    )
                    alarm.bind()
                    if (snapshot.canViewAlarm) clearLostAlarm()
                    if (pendingAlarmScreen && pairing.alarmAccess() != null) {
                        pendingAlarmScreen = false
                        alarm.open()
                    } else if (snapshot.alarmKnown && !snapshot.canViewAlarm) {
                        // A tap without access is dropped, so a later grant does not open the screen unasked.
                        pendingAlarmScreen = false
                    }
                }
            }
        }
    }

    init {
        alarmPush?.let { push -> requests.launch { push.received.collect { alarm.refreshLive() } } }
    }

    /** A tap on an alarm notification. */
    fun openAlarmFromNotification() {
        val access = devicePairing?.state?.value
        // Already refused: dropped, so a later grant does not open the screen unasked.
        if (access != null && access.alarmKnown && !access.canViewAlarm) return
        pendingAlarmScreen = true
        if (state.value.page is HestiaConnectionPage.Home && devicePairing?.alarmAccess() != null) {
            pendingAlarmScreen = false
            alarm.open()
        }
    }

    fun openAlarm() {
        if (state.value.page !is HestiaConnectionPage.Home) return
        alarm.open()
    }

    init {
        val pairing = devicePairing
        val presence = alarmPresence
        if (pairing != null) {
            // Unpair also ends alarm push: delete the registration with the session, then the FCM token.
            pairing.onUnpairing = { presence?.onUnpairing() ?: true }
            pairing.onUnpairAbandoned = { presence?.onUnpairAbandoned() }
            pairing.onUnpairStopPush = { alarmPush?.stop(pairing.boundSession()) }
            pairing.onUnpaired = {
                presence?.onUnpaired()
                alarmPush?.stop(pairing.boundSession())
            }
        }
        if (pairing != null && presence != null) {
            pairing.onSignedOut = {
                presence.clearEnrollment().also {
                    // The next login starts without this one's token, even before its first check resolves.
                    presence.onAccess(false, null, paired = false)
                }
            }
            // The reporter marked the stored token expired; re-read it so Settings offers Pair again.
            presence.onCredentialExpired = { pairing.onCredentialExpired() }
            presence.onTokenAccepted = { bearer -> pairing.confirmTokenAccepted(bearer.origin, bearer.token) }
            presence.onTokenInvalid = { bearer -> pairing.onTokenInvalid(bearer) }
            presence.onPresenceReadinessChanged = { pairing.onPresenceStateChanged() }
            pairing.isInForeground = { inForeground }
            pairing.onPresenceTokenInstalled = {
                presence.follow(pairing, pairing.state.value)
                presence.onEnrolled()
            }
            pairing.onPresenceRemoved = { bearer -> presence.keepRemoved(bearer) }
            pairing.probeExpiredPresence = { bearer, expectedRevision, isCurrent ->
                api.alarmPresence.probeExpiredToken(
                    bearer,
                    presence.lastKnownPlace(),
                    expectedAdmissionRevision = expectedRevision,
                    isCurrent = isCurrent,
                )
            }
            pairing.presenceNeedsUnpair = { presence.ui.value.repair == AlarmRepair.PairAgain }
            pairing.presenceRemoved = { presence.removed }
            presence.withdrawPresence = {
                pairing.rotatePresence().also {
                    // The rotated token may lack presence.report while the published state is unchanged.
                    presence.follow(pairing, pairing.state.value)
                }
            }
            presence.enrollPresence = { begin ->
                pairing.enrollPresence(begin).also {
                    if (it == AlarmEnrollOutcome.Installed) {
                        presence.follow(pairing, pairing.state.value)
                        presence.onEnrolled()
                    }
                }
            }
            requests.launch {
                pairing.state.collect { snapshot -> presence.follow(pairing, snapshot) }
            }
            requests.launch {
                presence.ui.collect { pairing.onPresenceStateChanged() }
            }
        }
    }
    val receiptInbox = HestiaReceiptInboxStore(
        requests,
        api.receiptInbox,
        currentAccess = { devicePairing?.receiptInboxAccess() },
        onDenied = { devicePairing?.refresh() },
        evidenceCooldown = { devicePairing?.evidenceDetailCooldown },
        groupsApi = api.receiptGroups,
        onTokenDenied = ::onDeviceTokenDenied,
        onTokenAccepted = { credential -> devicePairing?.confirmTokenAccepted(credential.origin, credential.token) },
    )
    val budget = HestiaBudgetStore(
        requests,
        api.budget,
        api.budgetTransactions,
        currentAccess = { devicePairing?.nativeBudgetAccess() },
        onDenied = { devicePairing?.refresh() },
        onTokenDenied = ::onDeviceTokenDenied,
        onTokenAccepted = { credential -> devicePairing?.confirmTokenAccepted(credential.origin, credential.token) },
    )

    private fun onDeviceTokenDenied(credential: HestiaDeviceCredential, denial: HestiaDeviceTokenDenial) {
        val pairing = devicePairing ?: return
        when (denial) {
            HestiaDeviceTokenDenial.Expired -> pairing.onTokenExpired(credential)
            HestiaDeviceTokenDenial.Invalid -> pairing.onTokenInvalid(credential)
        }
    }

    fun openBudget() {
        if (state.value.page !is HestiaConnectionPage.Home) return
        devicePairing?.refresh { budget.open() }
    }

    init {
        devicePairing?.observeBudget(budget, receiptInbox)
        restoreInstallation()
        retryRevocations()
    }

    private fun restoreInstallation() {
        val store = installationSessions ?: return
        restoring = startRequest(isRestoring = true) { revision ->
            try {
                val stored = store.read()
                requireCurrent(revision)
                when (stored) {
                    is HestiaInstallationSessionRead.Found -> restoreSavedInstallation(stored.session, revision)
                    is HestiaInstallationSessionRead.PendingSignOut -> {
                        signOutStarted = true
                        Outcome(
                            HestiaConnectionPage.SigningOut(stored.destination),
                            message = R.string.hestia_sign_out_pending,
                        )
                    }
                    HestiaInstallationSessionRead.Unavailable -> retryableRestore()
                    else -> Outcome(HestiaConnectionPage.Address)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: HestiaFailure) {
                retryableRestore(failure.messageResource())
            } catch (_: Exception) {
                retryableRestore()
            }
        }
    }

    private suspend fun restoreSavedInstallation(saved: HestiaSession, revision: Long): Outcome {
        state.value = state.value.copy(address = saved.origin.address)
        // A server that reports authentication off or another account has not rejected the bearer, so it is
        // revoked before its record goes. A bearer the server rejects needs no logout.
        val rejected = try {
            val identity = installationIdentity(saved, revision)
            if (identity != null) return openVerifiedInstallation(saved, identity, revision)
            false
        } catch (failure: HestiaFailure) {
            if (failure.kind != HestiaFailureKind.Unauthorized) throw failure
            true
        }
        requireCurrent(revision)
        forgetInstallation(saved, revoke = !rejected)
        requireCurrent(revision)
        return Outcome(HestiaConnectionPage.SignIn(saved.origin), message = R.string.hestia_session_ended.takeIf { rejected })
    }

    private fun retryableRestore(@StringRes message: Int? = null): Outcome =
        Outcome(HestiaConnectionPage.Address, message = message, canRetryRestore = true)

    fun openReceiptInbox() {
        // A refresh would re-verify the device and so discard the outcome of a Save in flight.
        if (state.value.page !is HestiaConnectionPage.Home || receiptInbox.isSaving()) return
        devicePairing?.refresh { receiptInbox.open() }
    }

    /** The login that may add a receipt now. Unlike its access, it stays the same when Hestia is asked again. */
    fun receiptLogin(): Long? = devicePairing?.receiptSubmissionAccess()?.sessionId
        .takeIf { state.value.page is HestiaConnectionPage.Home }

    /** Whether [login] may go on adding the receipt it started. */
    fun mayAddReceipt(login: Long): Boolean =
        state.value.page is HestiaConnectionPage.Home &&
            submissionOpening.value != HestiaReceiptSubmissionOpening.Rejected &&
            // A submission that lost its access may have saved the receipt, so its text is not offered again.
            submission.value?.let(::isCurrentReceiptSubmission) != false &&
            devicePairing?.mayAddReceipt(login) == true

    /** Has Hestia read [text], once, after asking whether [login] may still add a receipt. */
    fun readReceiptText(
        login: Long,
        text: String,
        source: HestiaReceiptTextSource,
        corrections: HestiaReceiptCorrections? = null,
    ) {
        if (submissionOpening.value == HestiaReceiptSubmissionOpening.Checking || submission.value != null) return
        val pairing = devicePairing
        if (pairing == null || !mayAddReceipt(login)) {
            submissionOpening.value = HestiaReceiptSubmissionOpening.Rejected
            return
        }
        val requestId = ++receiptSubmissionRequest
        submissionOpening.value = HestiaReceiptSubmissionOpening.Checking
        val onUnavailable = {
            if (requestId == receiptSubmissionRequest) {
                submissionOpening.value = if (pairing.mayAddReceipt(login)) {
                    HestiaReceiptSubmissionOpening.Unavailable
                } else {
                    HestiaReceiptSubmissionOpening.Rejected
                }
            }
        }
        val onCancelled = {
            if (requestId == receiptSubmissionRequest &&
                submissionOpening.value == HestiaReceiptSubmissionOpening.Checking
            ) {
                receiptSubmissionRequest++
                submissionOpening.value = HestiaReceiptSubmissionOpening.Idle
            }
        }
        pairing.refresh(onUnavailable = onUnavailable, onCancelled = onCancelled, onVerified = {
            if (requestId != receiptSubmissionRequest) return@refresh
            val access = pairing.receiptSubmissionAccess()?.takeIf { it.sessionId == login }
            if (access == null) {
                submissionOpening.value = HestiaReceiptSubmissionOpening.Rejected
                return@refresh
            }
            val writer = api.receiptSubmission(access) {
                requestId == receiptSubmissionRequest && isCurrentReceiptAccess(access)
            }
            val store = HestiaReceiptSubmissionStore(
                writer,
                requests,
                text,
                source,
                onTokenDenied = { denial -> onDeviceTokenDenied(access.credential, denial) },
                onTokenAccepted = {
                    pairing.confirmTokenAccepted(access.credential.origin, access.credential.token)
                },
                corrections,
                draftCleanup,
                onUnclaimed = ::deleteUnclaimedDraft,
                stillAllowsReceiptAdd = { pairing.stillAllowsReceiptAdd(access) },
            )
            store.readText()
            submission.value = HestiaReceiptSubmissionSession(access, store)
            submissionOpening.value = HestiaReceiptSubmissionOpening.Idle
        })
    }

    /**
     * The person leaves the receipt. The answer that opens the check can be here before the screen shows it, and then
     * nobody will see its draft.
     */
    fun leaveReceipt() {
        val unseen = submission.value?.takeIf(::isCurrentReceiptSubmission)?.store?.openDraft
        closeReceiptSubmission()
        unseen?.let(::deleteUnclaimedDraft)
    }

    /**
     * Hestia made [draft] for a receipt that the person has left. As on iOS it is deleted right away, and if that fails,
     * before the next text is read.
     */
    private fun deleteUnclaimedDraft(draft: HestiaDiscardedReceiptDraft) {
        draftCleanup.add(draft)
        val pairing = devicePairing ?: return
        requests.launch {
            // Home asks Hestia about this phone as soon as it opens, and there is no access before the answer.
            pairing.state.first { !it.isChecking }
            val access = pairing.receiptSubmissionAccess() ?: return@launch
            draftCleanup.settleUnseen(api.receiptSubmission(access) { isCurrentReceiptAccess(access) })
        }
    }

    /**
     * Stops the check of [readReceiptText] as long as nothing was sent, so that the text can be edited again.
     *
     * The screen may still show an earlier state, so only the answer counts here.
     *
     * @return whether the receipt stays at its text, because the check was stopped or because Hestia has the text by now.
     */
    fun stopReceiptCheck(): Boolean {
        if (submissionOpening.value != HestiaReceiptSubmissionOpening.Checking) return submission.value != null
        closeReceiptSubmission()
        return true
    }

    private fun isCurrentReceiptSubmission(candidate: HestiaReceiptSubmissionSession): Boolean =
        submission.value === candidate && isCurrentReceiptAccess(candidate.access)

    private fun isCurrentReceiptAccess(expected: HestiaPairedDeviceAccess): Boolean {
        val current = devicePairing?.receiptSubmissionAccess() ?: return false
        return current.generation == expected.generation && current.credential === expected.credential
    }

    fun closeReceiptSubmission() {
        receiptSubmissionRequest++
        submission.value = null
        submissionOpening.value = HestiaReceiptSubmissionOpening.Idle
    }

    fun openDevicePairingScreen() {
        if (state.value.page !is HestiaConnectionPage.Home || devicePairing == null || session == null) return
        pairingScreen.value = true
        openDevicePairing()
    }

    fun closeDevicePairingScreen() {
        pairingScreen.value = false
    }

    fun openDevicePairing() {
        if (state.value.page !is HestiaConnectionPage.Home) return
        val pairing = devicePairing ?: return
        val active = session ?: return
        if (!pairing.bind(active)) pairing.refresh()
    }

    fun refreshCalendarBinding() {
        val page = state.value.page as? HestiaConnectionPage.Home ?: return
        if (!calendar.bind(page.origin, page.identity, session)) calendar.refreshAvailability()
    }

    fun editAddress(address: String) {
        val current = state.value
        // Compare with the latest requested address, which may still wait for cleanup, so the last edit wins.
        val latest = requestedAddress ?: current.address
        if (current.page != HestiaConnectionPage.Address || current.isRestoring || latest == address) return
        stopRequest()
        requestedAddress = address
        afterCleanup(current) {
            requestedAddress = null
            state.value = HestiaConnectionUi(address = address, canRetryRestore = address == restoreRetryAddress)
        }
    }

    /**
     * A superseded sign-in may have committed its record. Leaving it completes only once that record is removed
     * or marked, so a process death in between never restores the cancelled sign-in. Main never waits.
     *
     * A supersession that could not make this durable is run again here, so each waiting action retries it. If it
     * still fails, the action is not completed: the page shows the failure and offers [retryCleanup]. Until then
     * only the store's in-memory mark keeps the record from being restored in this process.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun afterCleanup(current: HestiaConnectionUi, complete: () -> Unit) {
        cleanupWaiter?.cancel()
        cleanupWaiter = null
        cleanupRetry = null
        val store = installationSessions
        for ((writeId, job) in cleanups.toList()) {
            if (!job.isCompleted) continue
            if (job.getCompleted()) {
                cleanups.remove(writeId)
            } else {
                store?.supersede(writeId)?.let { cleanups[writeId] = it }
            }
        }
        if (cleanups.isEmpty()) return complete()
        // An address edit that waits keeps its address; a failure releases it, so the same address can be retyped.
        val address = requestedAddress
        val revision = generation
        state.value = current.copy(
            isBusy = true,
            canRetryCleanup = false,
            message = current.message.takeUnless { current.canRetryCleanup },
        )
        cleanupWaiter = requests.launch {
            for ((writeId, job) in cleanups.toList()) {
                if (job.await()) cleanups.remove(writeId, job)
            }
            if (revision != generation) return@launch
            if (cleanups.isEmpty()) {
                // The wait is over. This coroutine is still active, and startRequest refuses while a waiter is,
                // so a sign-out that starts its request from here would otherwise stall.
                cleanupWaiter = null
                complete()
            } else {
                requestedAddress = null
                cleanupRetry = {
                    requestedAddress = address
                    afterCleanup(current, complete)
                }
                state.value = current.copy(
                    isBusy = false,
                    message = R.string.hestia_session_cleanup_error,
                    canRetryCleanup = true,
                )
            }
        }
    }

    /** Retries the cleanup that keeps the last action from completing. */
    fun retryCleanup() {
        if (state.value.isBusy) return
        cleanupRetry?.invoke()
    }

    override fun onCleared() {
        cleanupWaiter?.cancel()
        super.onCleared()
    }

    fun connect() {
        val current = state.value
        // While a cleanup failed, only its retry may proceed; startRequest refuses the rest.
        if (current.isBusy || current.canRetryCleanup || current.page != HestiaConnectionPage.Address) return
        if (current.canRetryRestore) {
            restoreInstallation()
            retryRevocations()
            return
        }
        retryRevocations()
        val origin = HestiaOrigin.parse(current.address)
        if (origin == null) {
            state.value = current.copy(message = R.string.hestia_invalid_address)
            return
        }
        state.value = current.copy(address = origin.address)
        startRequest { revision ->
            val identity = api.whoami(origin)
            requireCurrent(revision)
            if (identity == HestiaIdentity.AuthenticationOff) {
                val summary = api.discovery(origin)
                Outcome(HestiaConnectionPage.Home(origin, identity, summary))
            } else {
                Outcome(HestiaConnectionPage.SignIn(origin))
            }
        }
    }

    fun signIn(user: String, password: String) {
        val origin = (state.value.page as? HestiaConnectionPage.SignIn)?.origin ?: return
        if (state.value.isBusy || user.isBlank() || password.isEmpty()) return
        startRequest { revision ->
            // The password stays in this request only, for one retry after a bearer collision.
            try {
                openSignedInInstallation(api.login(origin, user.trim(), password), revision)
            } catch (_: RefusedBearer) {
                refusedSignIn(origin, revision)
            } catch (_: BearerCollision) {
                // Hestia derives a bearer from the expiry second (hestia#408), so a login a second later differs.
                delay(CollisionRetryMillis)
                requireCurrent(revision)
                try {
                    openSignedInInstallation(api.login(origin, user.trim(), password), revision)
                } catch (_: RefusedBearer) {
                    refusedSignIn(origin, revision)
                } catch (_: BearerCollision) {
                    throw HestiaFailure(HestiaFailureKind.InvalidResponse)
                }
            }
        }
    }

    /** The password was right, so the message must not ask to check it. */
    private suspend fun refusedSignIn(origin: HestiaOrigin, revision: Long): Outcome {
        requireCurrent(revision)
        return Outcome(HestiaConnectionPage.SignIn(origin), message = R.string.hestia_session_ended)
    }

    /** A new bearer equals one this device has queued or sent a logout for, so it may be dead. */
    private class BearerCollision : Exception("Bearer collides with a revocation")

    /** Hestia accepted the password or the code, and then refused the bearer it had issued for it. */
    private class RefusedBearer : Exception("Issued bearer refused")

    /** Every new bearer, from a password or a QR code, is verified and persisted the same way. */
    private suspend fun openSignedInInstallation(candidate: HestiaSession, revision: Long): Outcome {
        val writeId = HestiaInstallationSessionStore.newWriteId()
        var admitted = false
        return try {
            admitSignIn(candidate)
            admitted = true
            val outcome = verifiedInstallation(candidate, revision)
            outcome.copy(sessionWillNotPersist = !saveInstallation(candidate, revision, writeId)).also {
                // From here the bearer is in the stored record and, without suspending, the installed session.
                signingInBearers -= candidate.bearerToken
                // A bearer queued by an earlier rollback may have stopped being live.
                retryRevocations()
            }
        } catch (failure: Exception) {
            // A colliding bearer is already queued for revocation or being logged out, so it needs no logout here.
            if (failure is BearerCollision) throw failure
            rollBack(candidate, writeId, admitted)
            if (failure is HestiaFailure && failure.kind == HestiaFailureKind.Unauthorized) {
                throw RefusedBearer()
            }
            throw failure
        }
    }

    /**
     * Rolls back a failed sign-in, even while its request or the whole view model is being cancelled: removes only
     * the record this attempt wrote, never a newer sign-in that holds the same bearer, and queues the bearer for
     * revocation under the installation lock. The revocation pass is the only sender of these logouts and skips a
     * bearer while the stored record, the session or a sign-in in flight holds it, so a newer sign-in that took
     * the same bearer is never logged out.
     *
     * Residuals, like the queue's bound of [HestiaInstallationSessionStore.MaxRevocations]: if the bearer cannot
     * be queued, for example because the Keystore or the disk fails, nothing more is done, and the bearer stays
     * valid on the server until it expires. Server-side revocation (hestia#408) is the remedy for both.
     */
    private suspend fun rollBack(candidate: HestiaSession, writeId: String, admitted: Boolean) =
        withContext(NonCancellable) {
            val store = installationSessions
            val logOutWithoutStore = installationChanges.withLock {
                if (admitted) signingInBearers -= candidate.bearerToken
                if (store != null) {
                    try {
                        store.clearIfWritten(writeId)
                        store.queueRevocation(candidate, live = liveBearers())
                    } catch (_: Exception) {
                        // Unexpected storage errors leave the bearer unqueued; see the residual above.
                    }
                }
                // Without a store there is no queue and no pass: logging out at once is the only option, as before.
                store == null && session?.let { sameBearer(it.bearerToken, candidate.bearerToken) } != true
            }
            if (logOutWithoutStore) revokeInstallation(candidate) else retryRevocations()
            afterRollback()
        }

    private fun liveBearers(): List<String> = listOfNotNull(session?.bearerToken) + signingInBearers

    /**
     * Admits a new bearer before it is verified, under the lock that revocation passes and rollbacks queue and
     * register their logouts under. A bearer that is queued for revocation, or that a logout was sent for, may be dead: it
     * is never verified or saved, and the queue is left as it is. From here on, revocation passes skip the bearer
     * until it is installed or rolled back.
     */
    private suspend fun admitSignIn(candidate: HestiaSession) {
        installationChanges.withLock {
            val queued = installationSessions?.pendingRevocations().orEmpty().map { it.bearerToken }
            if ((sentLogouts + queued).any { sameBearer(it, candidate.bearerToken) }) throw BearerCollision()
            signingInBearers += candidate.bearerToken
        }
    }

    private fun markSent(bearer: String) {
        if (sentLogouts.none { sameBearer(it, bearer) }) sentLogouts += bearer
    }

    /** Learns whether the sign-in server offers QR sign-in, as iOS does from its features probe. */
    fun refreshQrLoginAvailability() {
        val origin = (state.value.page as? HestiaConnectionPage.SignIn)?.origin ?: return
        qrProbe?.cancel()
        qrProbe = requests.launch {
            val features = try {
                api.qrLogin.features(origin)
            } catch (_: HestiaFailure) {
                HestiaQrLoginFeatures.Unsupported
            }
            val current = state.value
            if ((current.page as? HestiaConnectionPage.SignIn)?.origin != origin) return@launch
            state.value = current.copy(
                qrLogin = current.qrLogin.copy(availableOrigin = origin.takeIf { features.qrLogin }),
            )
        }
    }

    /** Validates a scanned value before any request. A different server must be confirmed first. */
    fun receiveQrScan(raw: String) {
        val current = state.value
        if (!current.canScanQrLogin || current.isBusy || pendingQrLogin != null) return
        val payload = HestiaQrLoginPayload.parse(raw)
        if (payload == null) {
            updateQrLogin { it.copy(message = HestiaQrLoginMessage.Text(R.string.hestia_qr_not_sign_in_code)) }
            return
        }
        val saved = (current.page as? HestiaConnectionPage.SignIn)?.origin
        if (saved == payload.origin) {
            updateQrLogin { it.copy(message = null) }
            submitQrLogin(payload)
        } else {
            pendingQrLogin = payload
            updateQrLogin { it.copy(pendingOrigin = payload.origin, message = null) }
        }
    }

    fun confirmQrLogin() {
        val payload = pendingQrLogin ?: return
        pendingQrLogin = null
        val current = state.value
        val confirmed = current.qrLogin.pendingOrigin == payload.origin && current.canScanQrLogin && !current.isBusy
        updateQrLogin { it.copy(pendingOrigin = null) }
        if (confirmed) submitQrLogin(payload)
    }

    fun cancelQrLogin() {
        pendingQrLogin = null
        updateQrLogin { it.copy(pendingOrigin = null) }
    }

    private fun updateQrLogin(change: (HestiaQrLoginUi) -> HestiaQrLoginUi) {
        state.value = state.value.copy(qrLogin = change(state.value.qrLogin))
    }

    private fun submitQrLogin(payload: HestiaQrLoginPayload) {
        val returnPage = state.value.page
        startRequest { revision ->
            try {
                qrInstallation(payload, revision)
            } catch (failure: HestiaQrLoginFailure) {
                requireCurrent(revision)
                Outcome(returnPage, qrMessage = failure.error.message())
            }
        }
    }

    private suspend fun qrInstallation(payload: HestiaQrLoginPayload, revision: Long): Outcome {
        val target = payload.origin
        val features = try {
            api.qrLogin.features(target)
        } catch (_: HestiaFailure) {
            throw HestiaQrLoginFailure(HestiaQrLoginError.Failed)
        }
        requireCurrent(revision)
        if (!features.qrLogin) throw HestiaQrLoginFailure(HestiaQrLoginError.Unsupported)
        if (features.qrOrigin != target) throw HestiaQrLoginFailure(HestiaQrLoginError.OriginMismatch)
        val outcome = try {
            openSignedInInstallation(api.qrLogin.redeem(target, payload.code), revision)
        } catch (_: RefusedBearer) {
            throw HestiaQrLoginFailure(HestiaQrLoginError.Refused)
        } catch (_: BearerCollision) {
            // The code is single-use, so a fresh scan is the retry.
            throw HestiaQrLoginFailure(HestiaQrLoginError.Failed)
        }
        state.value = state.value.copy(address = target.address)
        return outcome
    }

    private suspend fun verifiedInstallation(candidate: HestiaSession, revision: Long): Outcome {
        val identity = installationIdentity(candidate, revision)
            ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        return openVerifiedInstallation(candidate, identity, revision)
    }

    private suspend fun installationIdentity(candidate: HestiaSession, revision: Long): HestiaIdentity.User? {
        requireCurrent(revision)
        val identity = api.whoami(candidate.origin, candidate)
        requireCurrent(revision)
        return (identity as? HestiaIdentity.User)?.takeIf { it.name == candidate.user }
    }

    private suspend fun openVerifiedInstallation(
        candidate: HestiaSession,
        identity: HestiaIdentity.User,
        revision: Long,
    ): Outcome {
        val origin = candidate.origin
        var message: Int? = null
        val summary = try {
            api.discovery(origin, candidate)
        } catch (failure: HestiaFailure) {
            if (failure.kind == HestiaFailureKind.Unauthorized) throw failure
            if (failure.kind != HestiaFailureKind.Forbidden) message = failure.messageResource()
            null
        }
        requireCurrent(revision)
        return Outcome(HestiaConnectionPage.Home(origin, identity, summary), candidate, message)
    }

    private suspend fun saveInstallation(candidate: HestiaSession, revision: Long, writeId: String): Boolean {
        val store = installationSessions ?: return true
        return installationChanges.withLock {
            requireCurrent(revision)
            val job = currentCoroutineContext()[Job]
            // Superseding a sign-in, by editing the address or leaving, bumps the generation that the store checks
            // under its commit lock and then supersedes the write (see advanceGeneration), so the write either
            // never happens or is removed.
            // Shared by password and QR sign-in.
            val isCurrent = { revision == generation && job?.isActive != false }
            savingWrite = writeId
            val saved = withContext(NonCancellable) {
                val result = store.save(candidate, isCurrent, writeId)
                if (result && !isCurrent()) {
                    store.clearIfWritten(writeId)
                }
                result
            }
            requireCurrent(revision)
            saved
        }
    }

    private suspend fun forgetInstallation(previous: HestiaSession, revoke: Boolean = false) {
        installationChanges.withLock {
            installationSessions?.clearIfCurrent(previous, revoke)
        }
    }

    fun changeServer() {
        leaveInstallation(HestiaSignOutDestination.Address)
    }

    fun signOut() {
        if (state.value.page !is HestiaConnectionPage.Home) return
        leaveInstallation(HestiaSignOutDestination.SignIn)
    }

    /** The visible screen stopped only to be rebuilt, as in a rotation. One already in the background stopped for real. */
    private var rebuildingScreen = false
    private var inForeground = true

    fun onAppStopped(changingConfigurations: Boolean) {
        rebuildingScreen = changingConfigurations
        if (!changingConfigurations) inForeground = false
    }

    fun onAppForeground() {
        inForeground = true
        // Only the person coming back gives exhausted revokes and ended tokens a new attempt.
        if (!rebuildingScreen) {
            devicePairing?.retryPendingRevokes()
            devicePairing?.onAppForeground()
        }
        rebuildingScreen = false
        alarmPresence?.onForeground()
        alarmPush?.refresh()
    }

    private fun leaveInstallation(destination: HestiaSignOutDestination) {
        val current = state.value
        if (current.isRestoring || current.page is HestiaConnectionPage.SigningOut) return
        val previous = session
        // Delete the alarm push registration with this session; the sign-out waits for it before it revokes the session.
        pushCleanup = alarmPush?.stop(previous)
        pendingAlarmScreen = false
        // Explicit sign-out or server change: presence stops now, not once a pending cleanup lets sign-out start.
        devicePairing?.beginSignOut()
        stopRequest()
        session = null
        if (devicePairing == null && (previous == null || installationSessions == null)) {
            logOutRemotely(previous)
            afterCleanup(current) {
                state.value = HestiaConnectionUi(address = current.address, page = signedOutPage(destination, previous))
            }
            return
        }
        afterCleanup(current) {
            signingOutSession = previous
            signingOutUnsavedLogin = previous != null && current.sessionWillNotPersist
            signOutStarted = false
            failedSignOuts = 0
            revokedSignOuts.clear()
            state.value = HestiaConnectionUi(address = current.address, page = HestiaConnectionPage.SigningOut(destination))
            retrySignOut()
        }
    }

    fun retrySignOut() {
        val current = state.value
        val page = current.page as? HestiaConnectionPage.SigningOut ?: return
        val store = installationSessions
        if (current.isBusy) return
        val clearConfirmed = devicePairing?.beginSignOut() != false
        startRequest { revision ->
            val pending = Outcome(page, message = R.string.hestia_sign_out_pending)
            if (store != null && !signOutStarted) {
                signOutStarted = withStorage(false) {
                    store.beginSignOut(page.destination, signingOutSession, includeStored = signingOutUnsavedLogin)
                }
            }
            requireCurrent(revision)
            if (!clearConfirmed) return@startRequest pending
            // Like the session store, the first attempt that cannot queue the device revoke waits; an explicit
            // retry goes on, and a presence token left installed is revoked by the next account's binding.
            if (!withStorage(false) { devicePairing?.queueSignOutRevocation() != false } && failedSignOuts++ == 0) {
                return@startRequest pending
            }
            requireCurrent(revision)
            if (store == null) {
                val previous = signingOutSession
                logOutRemotely(previous)
                return@startRequest signedOut(page.destination, previous)
            }
            try {
                attemptSignOut(store, page.destination, revision, pending)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An unexpected storage error is a failed attempt like any other, never a crash.
                abandonSignOut(store, page.destination, signingOutSession, false, revision, pending)
            }
        }
    }

    private suspend fun attemptSignOut(
        store: HestiaInstallationSessionStore,
        destination: HestiaSignOutDestination,
        revision: Long,
        pending: Outcome,
    ): Outcome {
        val previous = signingOutSession ?: when (val stored = store.readPendingSignOutSession()) {
            is HestiaInstallationSessionRead.Found -> stored.session
            HestiaInstallationSessionRead.Missing, HestiaInstallationSessionRead.Corrupt -> null
            else -> return abandonSignOut(store, destination, null, false, revision, pending)
        }
        requireCurrent(revision)
        if (previous == null && !signOutStarted) return abandonSignOut(store, destination, null, false, revision, pending)
        signingOutSession = previous
        if (previous != null) state.value = state.value.copy(address = previous.origin.address)
        // The push registration, or one an earlier process still owes, is deleted with this bearer first, never for
        // longer than the cleanup bound.
        val cleanup = pushCleanup ?: previous?.let { alarmPush?.resumeUnregister(it) }
        cleanup?.let { withTimeoutOrNull(PushCleanupMillis) { it.join() } }
        pushCleanup = null
        // Queue the bearer before its record goes, so a failed logout is retried on a later launch. A bearer that
        // cannot be queued keeps its record and the pending sign-out until the server confirms the logout.
        val failure = previous?.let { accountForSignOut(store, it) }
        requireCurrent(revision)
        if (failure != null) {
            val stuck = pending.copy(message = failure.messageResource())
            return abandonSignOut(store, destination, previous, false, revision, stuck)
        }
        var finished = finishSignOut(store, previous)
        if (!finished) {
            // A targeted record that could not be queued can still be logged out directly.
            val stored = withStorage(null) {
                store.readPendingSignOutSession(previous, includeStored = signingOutUnsavedLogin)
                    as? HestiaInstallationSessionRead.Found
            }?.session
            if (stored != null && previous?.matchesBearer(stored) != true) {
                val storedFailure = accountForSignOut(store, stored)
                requireCurrent(revision)
                if (storedFailure != null) return pending.copy(message = storedFailure.messageResource())
                finished = finishSignOut(store, stored, target = previous ?: stored)
            }
        }
        requireCurrent(revision)
        if (!finished) return abandonSignOut(store, destination, previous, true, revision, pending)
        retryRevocations()
        return signedOut(destination, previous)
    }

    /**
     * Queues [signedOut]'s bearer or, if it cannot be queued, logs it out at once. Returns null once the bearer is
     * accounted for. A bearer this sign-out already logged out is not sent again.
     */
    private suspend fun accountForSignOut(store: HestiaInstallationSessionStore, signedOut: HestiaSession): HestiaFailure? {
        if (revokedInSignOut(signedOut)) return null
        // An unexpected storage error leaves the bearer in hand, so it falls back to the immediate logout.
        val queued = withStorage(false) {
            installationChanges.withLock { store.queueRevocation(signedOut, live = liveBearers()) }
        }
        if (queued) return null
        installationChanges.withLock { markSent(signedOut.bearerToken) }
        // A bearer the sign-out cannot queue is accounted for only once the server confirms the logout.
        return when (val outcome = revokeWithin(signedOut)) {
            HestiaLogoutOutcome.Done -> null.also { revokedSignOuts += signedOut }
            is HestiaLogoutOutcome.Retry -> HestiaFailure(outcome.kind)
            is HestiaLogoutOutcome.Drop -> HestiaFailure(outcome.kind)
        }
    }

    /** Whether this sign-out logged out the bearer at [signedOut]'s origin directly. */
    private fun revokedInSignOut(signedOut: HestiaSession): Boolean = revokedSignOuts.any {
        it.origin == signedOut.origin && sameBearer(it.bearerToken, signedOut.bearerToken)
    }

    /** [accounted] is already queued or revoked; an unexpected storage error leaves the sign-out pending. */
    private suspend fun finishSignOut(
        store: HestiaInstallationSessionStore,
        accounted: HestiaSession?,
        target: HestiaSession? = accounted,
    ): Boolean = withStorage(false) {
        installationChanges.withLock {
            store.finishSignOut(accounted, includeStored = signingOutUnsavedLogin, target = target)
        }
    }

    /** Runs a storage call; an unexpected error, which the store does not classify, yields [fallback]. */
    private suspend fun <T> withStorage(fallback: T, call: suspend () -> T): T = try {
        call()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        fallback
    }

    /**
     * The first attempt that cannot finish keeps the record and the intent, so a key that recovers can still clear
     * it. A later, explicit retry discards the local session rather than leaving the sign-out pending for good.
     * [accounted] tells whether the bearer in hand, if any, is already queued or revoked.
     */
    private suspend fun abandonSignOut(
        store: HestiaInstallationSessionStore,
        destination: HestiaSignOutDestination,
        previous: HestiaSession?,
        accounted: Boolean,
        revision: Long,
        pending: Outcome,
    ): Outcome {
        if (failedSignOuts++ == 0) return pending
        // The last resort cannot recover the bearer of a record it cannot read, so the store queues the one in
        // memory in the same operation and reports whether it ended up queued.
        val unaccounted = previous?.takeUnless { accounted || revokedInSignOut(it) }
        // One critical section: no revocation pass can drain the queue between discarding and deciding. A bearer
        // the queue does not hold is logged out at once if the server is reachable. It is marked sent first, under
        // the lock admission checks, so a sign-in that receives it meanwhile is refused.
        val (discarded, unqueued) = installationChanges.withLock {
            val result = withStorage(HestiaSignOutDiscard.Kept) {
                store.discardForSignOut(
                    unaccounted, live = liveBearers(), target = previous, includeStored = signingOutUnsavedLogin,
                )
            }
            val unqueued = unaccounted?.takeIf { result == HestiaSignOutDiscard.Discarded }
            unqueued?.let { markSent(it.bearerToken) }
            (result != HestiaSignOutDiscard.Kept) to unqueued
        }
        unqueued?.let { requests.launch { revokeWithin(it) } }
        requireCurrent(revision)
        if (!discarded) return pending
        retryRevocations()
        return signedOut(destination, previous)
    }

    private fun signedOut(destination: HestiaSignOutDestination, previous: HestiaSession?): Outcome {
        signingOutSession = null
        failedSignOuts = 0
        revokedSignOuts.clear()
        return Outcome(signedOutPage(destination, previous))
    }

    private fun signedOutPage(destination: HestiaSignOutDestination, previous: HestiaSession?): HestiaConnectionPage =
        if (destination == HestiaSignOutDestination.SignIn && previous != null) {
            HestiaConnectionPage.SignIn(previous.origin)
        } else {
            HestiaConnectionPage.Address
        }

    fun refreshHome() {
        val page = state.value.page as? HestiaConnectionPage.Home ?: return
        if (state.value.isBusy) return
        calendar.refreshAvailability()
        val candidate = session
        val revision = generation
        explainsLostAlarm = false
        homeMessage = null
        state.value = state.value.copy(isBusy = true, message = null)
        request = requests.launch {
            try {
                reloadHome(page, candidate, revision, showError = true)
            } finally {
                if (revision == generation) state.value = state.value.copy(isBusy = false)
            }
        }
    }

    fun setSwitch(deviceNode: String, endpoint: Int?, on: Boolean) {
        sendDeviceControl(deviceNode, accepts = { device ->
            device.isSwitch && if (endpoint == null) {
                device.aggregateSwitchState != null
            } else {
                device.channels?.any { it.number == endpoint } == true
            }
        }) { origin, candidate, node ->
            api.setSwitch(origin, candidate, node, on, endpoint)
        }
    }

    fun setBlindPosition(deviceNode: String, percent: Int) {
        if (percent !in 0..100) return
        sendDeviceControl(deviceNode, accepts = { device ->
            device.blindLevel?.let { HestiaBlindPosition.percent(it) != percent } == true
        }) { origin, candidate, node ->
            api.setBlindPosition(origin, candidate, node, HestiaBlindPosition.wireValue(percent))
        }
    }

    fun setThermostatPower(deviceNode: String, on: Boolean) {
        if (on) {
            sendDeviceControl(deviceNode, accepts = { it.thermostat != null }) { origin, candidate, node ->
                api.setThermostatPower(origin, candidate, node, on = true)
            }
            return
        }
        sendDeviceControl(
            deviceNode,
            accepts = { it.thermostat != null },
            followUp = { origin, candidate, node -> api.setThermostatPower(origin, candidate, node, on = false) },
        ) { origin, candidate, node ->
            // Lower to the frost-safe minimum before switching off, as on iOS.
            api.setThermostatTemperature(origin, candidate, node, HestiaThermostat.TargetRange.first)
        }
    }

    fun setThermostatTemperature(deviceNode: String, celsius: Int) {
        if (celsius !in HestiaThermostat.TargetRange) return
        sendDeviceControl(
            deviceNode,
            accepts = { it.thermostat != null },
            followUp = { origin, candidate, node -> api.setThermostatTemperature(origin, candidate, node, celsius) },
        ) { origin, candidate, node ->
            api.setThermostatPower(origin, candidate, node, on = true)
        }
    }

    fun runScene(scene: HestiaScene) {
        sendScene(scene.category) { origin, candidate -> api.runScene(origin, candidate, scene) }
    }

    fun setAllBlindsPosition(percent: Int) {
        if (percent !in 0..100) return
        sendScene(HestiaSceneCategory.Blinds) { origin, candidate ->
            api.setAllBlindsPosition(origin, candidate, HestiaBlindPosition.wireValue(percent))
        }
    }

    fun sendAirConditioning(origin: HestiaOrigin, command: HestiaIrCommand) {
        val page = state.value.page as? HestiaConnectionPage.Home ?: return
        if (!page.supportsAirConditioningCommand(origin, command)) return
        sendHomeControl(page, refreshOnFailure = AmbiguousIrFailures) { target, candidate ->
            val active = state.value.page as? HestiaConnectionPage.Home
            if (active?.supportsAirConditioningCommand(target, command) != true) {
                throw HestiaFailure(HestiaFailureKind.DeviceUnavailable)
            }
            api.sendIr(target, candidate, command)
        }
    }

    private fun HestiaConnectionPage.Home.supportsAirConditioningCommand(
        origin: HestiaOrigin,
        command: HestiaIrCommand,
    ): Boolean = this.origin == origin && summary?.airConditioning?.supports(command) == true

    private fun sendScene(
        category: HestiaSceneCategory,
        send: suspend (HestiaOrigin, HestiaSession?) -> Unit,
    ) {
        val page = state.value.page as? HestiaConnectionPage.Home ?: return
        if (page.summary?.hasSceneCategory(category) != true) return
        sendHomeControl(page, refreshOnFailure = AmbiguousControlFailures, send = send)
    }

    private fun sendDeviceControl(
        deviceNode: String,
        accepts: (HestiaDevice) -> Boolean,
        followUp: (suspend (HestiaOrigin, HestiaSession?, Int) -> Unit)? = null,
        send: suspend (HestiaOrigin, HestiaSession?, Int) -> Unit,
    ) {
        val page = state.value.page as? HestiaConnectionPage.Home ?: return
        val node = page.findControlNode(deviceNode, accepts) ?: return
        sendHomeControl(
            page,
            followUp = followUp?.let { next ->
                { origin, candidate ->
                    // Live discovery can withdraw room access or change the device during the first command.
                    val active = state.value.page as? HestiaConnectionPage.Home
                    val currentNode = active?.takeIf { it.origin == origin }?.findControlNode(deviceNode, accepts)
                    if (currentNode != node) throw HestiaFailure(HestiaFailureKind.DeviceUnavailable)
                    next(origin, candidate, node)
                }
            },
        ) { origin, candidate -> send(origin, candidate, node) }
    }

    private fun HestiaConnectionPage.Home.findControlNode(deviceNode: String, accepts: (HestiaDevice) -> Boolean): Int? {
        val summary = this.summary ?: return null
        return summary.rooms.asSequence().flatMap { it.devices.asSequence() }
            .firstOrNull { it.node == deviceNode }?.takeIf(accepts)?.controlNode
    }

    private fun sendHomeControl(
        page: HestiaConnectionPage.Home,
        refreshOnFailure: Set<HestiaFailureKind> = emptySet(),
        followUp: (suspend (HestiaOrigin, HestiaSession?) -> Unit)? = null,
        send: suspend (HestiaOrigin, HestiaSession?) -> Unit,
    ) {
        val current = state.value
        if (current.isBusy || current.switchControlDenied || !page.identity.allowsSwitchControl) return
        val candidate = session
        val revision = generation
        explainsLostAlarm = false
        homeMessage = null
        state.value = current.copy(isBusy = true, message = null)
        request = requests.launch {
            var firstStepAcknowledged = false
            try {
                requireCurrent(revision)
                send(page.origin, candidate)
                if (followUp != null) {
                    firstStepAcknowledged = true
                    requireCurrent(revision)
                    followUp(page.origin, candidate)
                }
                reloadHome(page, candidate, revision, showError = true)
            } catch (failure: HestiaFailure) {
                requireCurrent(revision)
                when (failure.kind) {
                    HestiaFailureKind.Unauthorized -> clearHomeAccess(page.origin, failure)
                    HestiaFailureKind.Forbidden -> {
                        homeMessage = R.string.hestia_control_forbidden
                        state.value = state.value.copy(
                            switchControlDenied = true, message = R.string.hestia_control_forbidden,
                        )
                        // The room grant may have changed along with control. Recheck only the read.
                        reloadHome(page, candidate, revision, showError = false)
                    }
                    else -> {
                        homeMessage = failure.messageResource()
                        state.value = state.value.copy(message = homeMessage)
                        // A refused device may be gone from a newer list.
                        val mayBeGone = failure.kind == HestiaFailureKind.CommandRefused
                        val mayHaveSent = failure.kind in refreshOnFailure ||
                            followUp != null && failure.kind in AmbiguousControlFailures
                        if (firstStepAcknowledged || mayHaveSent || mayBeGone) {
                            // A command may already have changed the device. Refresh without sending it again.
                            reloadHome(page, candidate, revision, showError = false)
                        }
                    }
                }
            } finally {
                if (revision == generation) state.value = state.value.copy(isBusy = false)
            }
        }
    }

    suspend fun watchHome() {
        val page = state.value.page as? HestiaConnectionPage.Home ?: return
        val candidate = session
        val revision = generation
        var retryDelay = InitialRetryMillis
        while (true) {
            requireCurrent(revision)
            if (!hasRoomAccess()) return
            try {
                api.updates(page.origin, candidate).collect { changed ->
                    requireCurrent(revision)
                    if (!hasRoomAccess()) throw HestiaFailure(HestiaFailureKind.Forbidden)
                    changedDevices.mark(changed)
                    reloadHome(page, candidate, revision, showError = false)?.let { throw it }
                    retryDelay = InitialRetryMillis
                    delay(250) // Coalesce bursts while a discovery response is being applied.
                }
            } catch (failure: HestiaFailure) {
                requireCurrent(revision)
                if (!hasRoomAccess()) return
                if (failure.kind == HestiaFailureKind.Unauthorized) {
                    clearHomeAccess(page.origin, failure)
                    return
                }
                reloadHome(page, candidate, revision, showError = false)
                if (failure.kind == HestiaFailureKind.Forbidden || !hasRoomAccess()) return
            }
            delay(retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(30_000)
        }
    }

    private suspend fun reloadHome(
        page: HestiaConnectionPage.Home,
        candidate: HestiaSession?,
        revision: Long,
        showError: Boolean,
    ): HestiaFailure? = discoveryLock.withLock {
        requireCurrent(revision)
        try {
            val summary = api.discovery(page.origin, candidate)
            requireCurrent(revision)
            state.value = state.value.copy(page = page.copy(summary = summary))
            null
        } catch (failure: HestiaFailure) {
            requireCurrent(revision)
            when (failure.kind) {
                HestiaFailureKind.Unauthorized -> clearHomeAccess(page.origin, failure)
                HestiaFailureKind.Forbidden -> {
                    if (candidate == null) {
                        clearHomeAccess(page.origin, failure)
                    } else {
                        homeMessage = null
                        state.value = state.value.copy(
                            page = page.copy(summary = null),
                            message = R.string.hestia_control_forbidden.takeIf { explainsLostAlarm },
                        )
                    }
                }
                else -> if (showError) {
                    homeMessage = failure.messageResource()
                    state.value = state.value.copy(message = homeMessage)
                }
            }
            failure
        }
    }

    private fun hasRoomAccess(): Boolean = (state.value.page as? HestiaConnectionPage.Home)?.summary != null

    private fun clearHomeAccess(origin: HestiaOrigin, failure: HestiaFailure) {
        val previous = session
        stopRequest()
        session = null
        state.value = HestiaConnectionUi(
            address = origin.address,
            page = HestiaConnectionPage.SignIn(origin),
            message = when {
                failure.kind != HestiaFailureKind.Unauthorized -> failure.messageResource()
                // Nobody typed a password here: Hestia ended this session, or now asks for a sign-in.
                previous != null -> R.string.hestia_session_ended
                else -> R.string.hestia_pairing_sign_in_required
            },
        )
        if (previous != null) requests.launch { forgetInstallation(previous) }
    }

    private fun expireSession(origin: HestiaOrigin, candidate: HestiaSession?) {
        val page = state.value.page as? HestiaConnectionPage.Home ?: return
        if (page.origin == origin && session === candidate) {
            clearHomeAccess(origin, HestiaFailure(HestiaFailureKind.Unauthorized))
        }
    }

    /**
     * Supersedes the running request. A sign-in that already committed its record but has not been applied
     * yet is removed in the background under the store's commit lock, so a superseded sign-in is never restorable.
     */
    private fun advanceGeneration(): Long {
        // The in-flight save rechecks the generation under the store's commit lock, so it is bumped at once.
        val revision = ++generation
        // A pending address edit completes only for its own generation, so any newer action drops it.
        requestedAddress = null
        val superseded = savingWrite
        savingWrite = null
        if (superseded != null) installationSessions?.supersede(superseded)?.let { cleanups[superseded] = it }
        // A newer action replaces the one that waited; an edit or a sign-out waits for the cleanup in turn.
        cleanupWaiter?.cancel()
        return revision
    }

    /**
     * The one way a request starts. None starts while a superseded sign-in's cleanup is unresolved: waiting for it,
     * or failed and waiting for [retryCleanup]. A request would otherwise move on and leave that record restorable.
     * Only an edit or a sign-out, which wait for the cleanup themselves, or the retry can resolve it.
     */
    private fun startRequest(isRestoring: Boolean = false, operation: suspend (Long) -> Outcome): Job? {
        if (cleanupRetry != null || cleanupWaiter?.isActive == true) return null
        val revision = advanceGeneration()
        explainsLostAlarm = false
        homeMessage = null
        state.value = state.value.copy(
            isBusy = true,
            isRestoring = isRestoring,
            message = null,
            qrLogin = state.value.qrLogin.copy(message = null),
        )
        return requests.launch {
            try {
                val outcome = operation(revision)
                requireCurrent(revision)
                session = outcome.session
                // A failed request, such as a QR sign-in that did not go through, keeps the retry. Only a definitive
                // restore result or a sign-in that replaced the saved installation ends it.
                when {
                    outcome.canRetryRestore -> restoreRetryAddress = state.value.address
                    isRestoring || outcome.session != null -> restoreRetryAddress = null
                }
                // The sign-in is now the installation; leaving it later is a sign-out, not a rollback.
                savingWrite = null
                homeMessage = outcome.message.takeIf { outcome.page is HestiaConnectionPage.Home }
                state.value = state.value.copy(
                    page = outcome.page,
                    isBusy = false,
                    isRestoring = false,
                    message = outcome.message,
                    sessionWillNotPersist = outcome.sessionWillNotPersist,
                    canRetryRestore = outcome.canRetryRestore,
                    qrLogin = state.value.qrLogin.copy(message = outcome.qrMessage),
                )
            } catch (failure: HestiaFailure) {
                if (revision == generation) {
                    state.value = state.value.copy(isBusy = false, isRestoring = false, message = failure.messageResource())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An unexpected error, say from storage or a platform API, fails the request instead of the app.
                if (revision == generation) {
                    state.value = state.value.copy(
                        isBusy = false, isRestoring = false, message = R.string.hestia_invalid_response,
                    )
                }
            } finally {
                if (revision == generation && state.value.isBusy) {
                    state.value = state.value.copy(isBusy = false, isRestoring = false)
                }
            }
        }.also { request = it }
    }

    private suspend fun requireCurrent(revision: Long) {
        currentCoroutineContext().ensureActive()
        if (revision != generation) throw CancellationException()
    }

    private fun stopRequest() {
        advanceGeneration()
        explainsLostAlarm = false
        homeMessage = null
        request?.cancel()
        request = null
        qrProbe?.cancel()
        qrProbe = null
        pendingQrLogin = null
        calendar.unbind()
        changedDevices.clear()
        receiptInbox.close()
        budget.close()
        alarm.close()
        closeReceiptSubmission()
        pairingScreen.value = false
        devicePairing?.bind(null)
    }

    private fun logOutRemotely(previous: HestiaSession?) {
        if (previous == null) return
        val cleanup = pushCleanup
        requests.launch {
            // The push registration is deleted with this bearer before it is revoked.
            cleanup?.let { withTimeoutOrNull(PushCleanupMillis) { it.join() } }
            forgetInstallation(previous)
            revokeInstallation(previous)
        }
    }

    /**
     * Logs out each queued bearer in the background, never waiting longer than [RevokeTimeoutMillis] per bearer.
     * A bearer leaves the queue once the server revokes or rejects it, or answers with a status that sending it
     * again cannot change; an unreachable server or a transient status keeps it for the next launch or connection.
     * A bearer the current session uses stays queued.
     */
    private fun retryRevocations() {
        val store = installationSessions ?: return
        requests.launch {
            // A restore may be about to install a bearer from disk, so the pass waits until it has settled.
            restoring?.join()
            try {
                // Passes run one at a time, so a later pass sees what an earlier one dropped.
                revocationPass.withLock { revokeQueued(store) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An unexpected storage error ends the pass and leaves the queue as it is for the next one.
            }
            afterRevocations()
        }
    }

    /**
     * Each bearer is checked and logged out under the installation lock, so no sign-in can save or roll back in
     * between. A bearer is skipped, and stays queued, while the stored record, a sign-in in flight or the current
     * session holds it. A record that cannot be read ends the pass, as it might hold any of them.
     */
    private suspend fun revokeQueued(store: HestiaInstallationSessionStore) {
        for (queued in store.pendingRevocations()) {
            installationChanges.withLock {
                val stored = when (val record = store.readForSignOut()) {
                    is HestiaInstallationSessionRead.Found -> record.session
                    HestiaInstallationSessionRead.Missing, HestiaInstallationSessionRead.Corrupt -> null
                    else -> return
                }
                if (stored?.matchesBearer(queued) == true || session?.matchesBearer(queued) == true ||
                    signingInBearers.any { sameBearer(it, queued.bearerToken) }
                ) return@withLock
                markSent(queued.bearerToken)
                // hestia#408: until the server enforces it, a 200 from /api/logout does not revoke the
                // bearer. Once it does, a 2xx means revoked; a 401 means the bearer was already invalid. Any other
                // non-transient status is dropped too, so the queue never re-sends a bearer forever.
                if (revokeWithin(queued) !is HestiaLogoutOutcome.Retry) store.dropRevocation(queued)
            }
        }
    }

    /** Like [revokeInstallation], but bounded, and a timeout or an unexpected error is retried later. */
    private suspend fun revokeWithin(previous: HestiaSession): HestiaLogoutOutcome = try {
        withTimeoutOrNull(RevokeTimeoutMillis) { revokeInstallation(previous) }
            ?: HestiaLogoutOutcome.Retry(HestiaFailureKind.Network)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HestiaLogoutOutcome.Retry(HestiaFailureKind.Network)
    }

    private suspend fun revokeInstallation(previous: HestiaSession): HestiaLogoutOutcome = api.logout(previous)

    private data class Outcome(
        val page: HestiaConnectionPage,
        val session: HestiaSession? = null,
        @StringRes val message: Int? = null,
        val sessionWillNotPersist: Boolean = false,
        val canRetryRestore: Boolean = false,
        val qrMessage: HestiaQrLoginMessage? = null,
    )

    private companion object {
        const val InitialRetryMillis = 1_000L
        const val RevokeTimeoutMillis = 10_000L
        const val CollisionRetryMillis = 1_100L
        const val PushCleanupMillis = 5_000L
        val AmbiguousControlFailures = setOf(HestiaFailureKind.Network, HestiaFailureKind.InvalidResponse)
        val AmbiguousIrFailures = AmbiguousControlFailures + HestiaFailureKind.DeviceUnavailable
    }
}

private fun HestiaQrLoginError.message(): HestiaQrLoginMessage = when (this) {
    HestiaQrLoginError.Unsupported -> HestiaQrLoginMessage.Text(R.string.hestia_qr_unsupported)
    HestiaQrLoginError.AmbiguousAuth, HestiaQrLoginError.Refused -> HestiaQrLoginMessage.Text(R.string.hestia_qr_refused)
    HestiaQrLoginError.OriginMismatch -> HestiaQrLoginMessage.Text(R.string.hestia_qr_origin_mismatch)
    HestiaQrLoginError.InvalidCode -> HestiaQrLoginMessage.Text(R.string.hestia_qr_invalid_code)
    is HestiaQrLoginError.RateLimited -> {
        val delay = retryAfterSeconds
        if (delay != null && delay > 0 && delay <= HestiaQrLoginApi.MaximumRetryDelaySeconds) {
            HestiaQrLoginMessage.RetryIn(ceil(delay).toLong())
        } else {
            HestiaQrLoginMessage.Text(R.string.hestia_qr_rate_limited)
        }
    }
    HestiaQrLoginError.OriginUnavailable -> HestiaQrLoginMessage.Text(R.string.hestia_qr_origin_unavailable)
    HestiaQrLoginError.Failed -> HestiaQrLoginMessage.Text(R.string.hestia_qr_failed)
}

private fun HestiaFailure.messageResource(): Int = when (kind) {
    HestiaFailureKind.Unauthorized -> R.string.hestia_unauthorized
    HestiaFailureKind.Forbidden -> R.string.hestia_forbidden
    HestiaFailureKind.Redirect -> R.string.hestia_redirect
    HestiaFailureKind.Network -> R.string.hestia_network_unavailable
    HestiaFailureKind.InvalidResponse -> R.string.hestia_invalid_response
    HestiaFailureKind.DeviceUnavailable -> R.string.hestia_control_unavailable
    HestiaFailureKind.CommandRefused -> R.string.hestia_alarm_refused
}

/** Tells the coordinator what a pairing state says about its access, which may be nothing. */
internal fun AlarmPresenceCoordinator.follow(pairing: HestiaDevicePairingController, snapshot: HestiaDevicePairingState) {
    val account = pairing.accountKey()
    val unauthorized = snapshot.denial == HestiaDevicePairingDenial.SignInRequired
    // Hestia answered the capability check. One still running, or one that failed or was refused, settles nothing,
    // and neither does a features probe that looks like an older server.
    val resolved = snapshot.presenceKnown || snapshot.canReportPresence
    if (account != null && resolved) {
        val admission = pairing.admission()
        pairing.reloadIfVaultRecovered(admission)
        onAccess(
            snapshot.canReportPresence,
            pairing.presenceCredential(admission),
            pairing.hasPairedDevice(admission),
            grantKnown = snapshot.presenceKnown,
            account = account,
            deviceExpired = pairing.hasExpiredDevice(),
            credentialMissing = pairing.credentialMissing(),
            credentialUnreadable = pairing.credentialUnreadable(admission),
        )
        return
    }
    if (account != null && snapshot.presenceUnsupported) {
        val admission = pairing.admission()
        pairing.reloadIfVaultRecovered(admission)
        // Existing reporting with a stored live presence token must not stop because the server lacks 0.133.0 pairing.
        if (pairing.presenceCredential(admission) == null && !pairing.credentialUnreadable(admission)) {
            onAccess(
                allowed = false,
                credential = null,
                paired = pairing.hasPairedDevice(admission),
                grantKnown = false,
                account = account,
                deviceExpired = pairing.hasExpiredDevice(),
                credentialMissing = pairing.credentialMissing(),
                credentialUnreadable = false,
            )
            return
        }
    }
    if (account != null) onAccessUnresolved(account)
    // No session, or hestia refused it: keep reporting with the device token. Only an explicit sign-out stops it.
    if (account == null || unauthorized) onSessionEnded()
}
