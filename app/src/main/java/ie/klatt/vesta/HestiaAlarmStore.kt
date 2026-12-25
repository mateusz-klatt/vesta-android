package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the signed-in account may do with the alarm, from the capability check. */
internal data class HestiaAlarmAccess(
    val session: HestiaSession,
    val canControl: Boolean,
    val canManageUsers: Boolean,
    /** hestia refused an alarm request, and no capability check that began after that has succeeded yet. */
    val isRefused: Boolean = false,
    /** Whether `/api/auth/features` already confirmed contract 0.103.0; null probes lazily in the store. */
    val supportsAckAll: Boolean? = null,
) {
    val canManageDevices: Boolean get() = canControl && canManageUsers
}

/** Result of a quiet alarm access check ([HestiaAlarmChecks.verifyAlarm]). */
internal enum class HestiaAlarmVerification { Checked, Unauthorized }

/** The capability checks that follow a 403, and those that run while the alarm is open. */
internal interface HestiaAlarmChecks {
    /** hestia refused an alarm request: only a check sent after this confirms the access again. */
    fun onAlarmRefused()

    /** Sends a check, or leaves it to one that is running or queued and answers the last refusal. */
    fun recheckAlarm()

    fun canRetryAlarm(session: HestiaSession): Boolean = false

    /** Checks the alarm access again. An answer that settles it is published; a 401 reports [HestiaAlarmVerification.Unauthorized]. */
    suspend fun verifyAlarm(): HestiaAlarmVerification = HestiaAlarmVerification.Checked
}

/** As iOS AlarmStore.Failure. */
internal enum class HestiaAlarmFailure(@StringRes val message: Int) {
    Load(R.string.hestia_alarm_load_failed),
    Mode(R.string.hestia_alarm_mode_failed),
    Acknowledge(R.string.hestia_alarm_ack_failed),
    RateLimited(R.string.hestia_alarm_rate_limited),
    Unavailable(R.string.hestia_alarm_unavailable),
    /** hestia refused a read with 403. */
    Forbidden(R.string.hestia_control_forbidden),
    /** hestia refused a mode change, or an acknowledgement, with 403. */
    ModeRefused(R.string.hestia_alarm_refused),
    AcknowledgeRefused(R.string.hestia_alarm_refused),
    /** A choice about a member that Auto doesn't count was not saved, came too soon, or was refused with 403. */
    Member(R.string.hestia_alarm_leave_out_failed),
    MemberRateLimited(R.string.hestia_alarm_rate_limited),
    MemberRefused(R.string.hestia_alarm_refused),
}

/** Captured when the "Acknowledge all" confirmation dialog opens; later arrivals do not shift the boundary. */
internal data class HestiaAlarmAckAllConfirmation(
    val boundaryEventId: String,
)

internal sealed interface HestiaAlarmAckAllNotice {
    data class RateLimited(val retryAfterSeconds: Int?) : HestiaAlarmAckAllNotice
    data object ListChanged : HestiaAlarmAckAllNotice
    data object Refused : HestiaAlarmAckAllNotice
    data object Failed : HestiaAlarmAckAllNotice
}

internal data class HestiaAlarmUi(
    val status: AlarmStatus? = null,
    val events: List<AlarmEvent> = emptyList(),
    val nextCursor: String? = null,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val canControl: Boolean = false,
    val canManageDevices: Boolean = false,
    /** Whether the server supports contract 0.103.0 bulk acknowledgement. */
    val ackAllSupported: Boolean = false,
    /** The mode a PUT is in flight for; further mode taps are ignored until it settles. */
    val changingMode: AlarmMode? = null,
    /** Arming or disarming waits for this confirmation. */
    val pendingConfirmation: AlarmMode? = null,
    /** Leaving a member out, or taking that back, waits for this confirmation. */
    val pendingLeaveOut: AlarmLeaveOut? = null,
    /** The member a choice is in flight for, until the status after it is read; other such taps are ignored meanwhile. */
    val changingMember: String? = null,
    /** Events an acknowledgement is in flight for; a second tap on one sends nothing. */
    val acknowledging: Set<String> = emptySet(),
    /** A bulk acknowledgement is in flight; the button stays disabled until it settles. */
    val acknowledgingAll: Boolean = false,
    /** Bulk acknowledgement waits for this confirmation, with its boundary already captured. */
    val pendingAckAll: HestiaAlarmAckAllConfirmation? = null,
    /** A notice from bulk acknowledgement (rate limit, list changed, refusal, or failure). */
    val ackAllNotice: HestiaAlarmAckAllNotice? = null,
    /** The last boundary hestia acknowledged everything through, so pages not loaded yet have nothing left for it. */
    val ackAllSettledBoundary: String? = null,
    /** Acknowledgement failures by event, in the order they arrived. */
    val notAcknowledged: Map<String, HestiaAlarmFailure> = emptyMap(),
    /** A failed read or mode change. */
    val failure: HestiaAlarmFailure? = null,
) {
    /** The failure belongs to the mode picker; any other one is about the whole screen. */
    val modeFailure: HestiaAlarmFailure? get() = failure?.takeIf { it in ModeFailures }
    val hasMoreEvents: Boolean get() = nextCursor != null

    /**
     * What the button beside a member would change. Null means no button: nobody has to confirm a member who never
     * counted, and with nobody counted Auto can't arm, whoever is left out.
     */
    fun leaveOutChoice(member: AlarmUncountedMember): AlarmLeaveOut? {
        // Leaving a member out takes the same grants as managing presence devices.
        if (!canManageDevices || status == null) return null
        return when (member.status) {
            AlarmUncountedStatus.LeftOut -> AlarmLeaveOut(member.username, leftOut = false)
            AlarmUncountedStatus.Missing, AlarmUncountedStatus.Held ->
                AlarmLeaveOut(member.username, leftOut = true).takeUnless { status.isNobodyCounted }
            AlarmUncountedStatus.NeverCounted, AlarmUncountedStatus.Unknown -> null
        }
    }

    val unacknowledgedFiredCount: Int get() = events.count { it.canAcknowledge }

    /** The newest fired event shown, acknowledged or not: bulk acknowledgement covers the history through it. */
    val ackAllBoundary: AlarmEvent?
        get() = events.filter { it.state == AlarmEventState.Fired }.maxWithOrNull(AlarmEventOrder)

    /** False when hestia would acknowledge nothing. Pages not loaded yet may hold eligible events. */
    val canAcknowledgeAll: Boolean
        get() {
            if (!ackAllSupported || !canControl || unacknowledgedFiredCount == 0) return false
            val boundary = ackAllBoundary ?: return false
            return events.any { it.isAcknowledgedThrough(boundary) } ||
                hasMoreEvents && boundary.fireAt != null && boundary.id != ackAllSettledBoundary
        }

    private companion object {
        val ModeFailures = setOf(HestiaAlarmFailure.Mode, HestiaAlarmFailure.ModeRefused, HestiaAlarmFailure.RateLimited)
    }
}

/**
 * The alarm screen (hestia #436): status, the event list, acknowledgements, and the mode. Settings stay on hestia.
 * hestia enforces the quorum and timing; this store only shows what it reports and sends the user's choices.
 *
 * Loads are newest-wins; mode changes and acknowledgements are single-flight. Every request captures [generation]
 * and the session before its first suspension. A bulk write can still report a grant or server change for its login.
 */
@MainThread
internal class HestiaAlarmStore(
    private val scope: CoroutineScope,
    private val api: HestiaAlarmApi,
    private val currentAccess: () -> HestiaAlarmAccess?,
    private val events: HestiaAlarmEventSource = HttpsHestiaEventSource(),
    /** hestia no longer accepts this session: the usual expiry, which is not a sign-out. */
    private val onSessionExpired: (HestiaSession) -> Unit = {},
    /**
     * The manager confirmed removing the device with this id, which may be this phone. The result runs once hestia
     * has done it, even if the login expired meanwhile.
     */
    private val onRemovingDevice: (String) -> () -> Unit = { {} },
    /** The open screen closed because its access is gone. */
    private val onAccessLost: () -> Unit = {},
    private val checks: HestiaAlarmChecks? = null,
    /** The login can still be bound when the screen is closed or its grant is being rechecked. */
    private val boundSession: () -> HestiaSession? = { currentAccess()?.session },
) {
    private val state = MutableStateFlow<HestiaAlarmUi?>(null)

    /** Null while the screen is closed. */
    val ui = state.asStateFlow()

    private var generation = 0L
    private var watchedGeneration: Long? = null
    private var loadRevision = 0L
    private var session: HestiaSession? = null
    private var load: Job? = null
    private var more: Job? = null
    private var featuresJob: Job? = null
    private var probingOrigin: HestiaOrigin? = null
    /** Servers that answered 404/405/contract-unsupported to ack-all: keep the button hidden for them. */
    private val ackAllRejectedOrigins = mutableSetOf<HestiaOrigin>()
    /** Cached result of the 0.103.0 `/api/auth/features` probe per server origin. */
    private val ackAllProbedOrigins = mutableMapOf<HestiaOrigin, Boolean>()
    /** A bulk write belongs to the login and continues when its screen closes. */
    private val ackAllInFlight = mutableSetOf<HestiaSession>()
    /** A reload back to page one was asked for; a reload that replaces it carries it out. */
    private var resetRequested = false
    /** A cursor whose page brought nothing new. A live reload doesn't offer it again; a reload from page one does. */
    private var exhaustedCursor: String? = null
    /** A live update arrived during a read; one reload runs once that ends. */
    private var refreshAgain = false
    /**
     * The login whose read hestia refused. Nothing is shown to it until a check confirms the access and a read
     * succeeds, also when the screen was closed meanwhile.
     */
    private var refusedSession: HestiaSession? = null
    /** The read after a confirming check ran. If hestia refuses that one too, nothing retries at once. */
    private var retried = false
    private val hidden: Boolean get() = session != null && refusedSession === session

    /** The presence devices screen, opened by an account with alarm control and user management. */
    val devices = HestiaAlarmDevicesStore(
        scope,
        api.devices,
        currentAccess = {
            currentAccess()?.takeIf { state.value != null && it.session === session }
                ?.let { it.copy(canControl = it.canControl && !hidden) }
        },
        onUnauthorized = { expired ->
            // A late refusal of an earlier login leaves this one's screens open.
            if (expired === session) close()
            onSessionExpired(expired)
        },
        onForbidden = {
            checks?.onAlarmRefused()
            checks?.recheckAlarm()
        },
        onRemoving = onRemovingDevice,
        onRemoved = { owner ->
            // hestia's status says whether the alarm armed, and for whom.
            if (currentAccess()?.session === owner) refreshLive()
        },
    )

    fun open() {
        val access = currentAccess() ?: return
        if (state.value != null && session === access.session) return
        devices.close()
        generation++
        exhaustedCursor = null
        session = access.session
        val acknowledgingAll = access.session in ackAllInFlight
        if (hidden) {
            state.value = HestiaAlarmUi(acknowledgingAll = acknowledgingAll, failure = HestiaAlarmFailure.Forbidden)
            resume()
        } else {
            state.value = HestiaAlarmUi(
                canControl = access.canControl,
                canManageDevices = access.canManageDevices,
                ackAllSupported = ackAllSupportedFor(access.session.origin, access.supportsAckAll),
                acknowledgingAll = acknowledgingAll,
            )
            reload()
        }
    }

    /** The screen closed or the session changed: nothing loads or changes any more. */
    fun close() {
        generation++
        load?.cancel()
        load = null
        more?.cancel()
        more = null
        featuresJob?.cancel()
        featuresJob = null
        probingOrigin = null
        resetRequested = false
        refreshAgain = false
        session = null
        state.value = null
        devices.close()
    }

    /** The user asked: the list starts over from page one. After a refused read, the access is checked first. */
    fun refresh() {
        val held = session ?: return
        if (checks?.canRetryAlarm(held) == true) {
            checks.recheckAlarm()
            return
        }
        if (!stillAllowed()) return
        session?.origin?.let { origin ->
            if (origin !in ackAllRejectedOrigins && ackAllProbedOrigins[origin] == false) {
                ackAllProbedOrigins.remove(origin)
            }
        }
        state.value = state.value?.copy(notAcknowledged = emptyMap(), ackAllNotice = null)
        if (hidden) resume() else reload(reset = true)
    }

    /**
     * A live frame, a push, or a poll: reads as many rows again as are loaded. It never interrupts a read, so
     * frequent updates cannot keep one from finishing.
     */
    fun refreshLive() {
        val current = state.value ?: return
        if (!stillAllowed()) return
        when {
            current.isLoading || current.isLoadingMore -> refreshAgain = true
            hidden -> {
                val access = currentAccess() ?: return
                if (access.canManageUsers) {
                    resume()
                } else if (!access.isRefused) {
                    // A confirmed grant lets live updates recover from a failed reload.
                    retried = true
                    reload(reset = true)
                }
            }
            else -> reload(live = true)
        }
    }

    /** Applies a published capability change: lost access closes, a lost alarm.control turns read-only. */
    fun bind() {
        val current = state.value ?: return
        if (!stillAllowed()) return
        val access = currentAccess() ?: return
        if (!hidden) {
            val supported = ackAllSupportedFor(access.session.origin, access.supportsAckAll)
            state.value = current.copy(
                canControl = access.canControl,
                canManageDevices = access.canManageDevices,
                ackAllSupported = supported,
                pendingConfirmation = current.pendingConfirmation.takeIf { access.canControl },
                pendingLeaveOut = current.pendingLeaveOut.takeIf { access.canManageDevices },
                pendingAckAll = current.pendingAckAll.takeIf { access.canControl && supported },
            )
            syncAckAllSupport()
        } else if (!access.isRefused && !current.isLoading) {
            retried = true
            reload(reset = true)
        }
        devices.bind()
    }

    /** Starts over after a refused read: the access is checked, and [bind] then reads. */
    private fun resume() {
        val access = currentAccess() ?: return
        retried = false
        if (access.isRefused) checks?.recheckAlarm() else reload(reset = true)
    }

    /** A mode tap. Auto applies at once; arming and disarming ask for confirmation first. */
    fun requestMode(mode: AlarmMode) {
        val current = state.value ?: return
        if (mode !in AlarmMode.selectable || !current.canControl || current.changingMode != null) return
        if (current.status?.mode == mode) return
        if (mode == AlarmMode.Auto) {
            setMode(mode)
        } else {
            state.value = current.copy(pendingConfirmation = mode)
        }
    }

    fun confirmPendingMode() {
        val current = state.value ?: return
        val mode = current.pendingConfirmation ?: return
        state.value = current.copy(pendingConfirmation = null)
        setMode(mode)
    }

    fun cancelPendingMode() {
        val current = state.value ?: return
        state.value = current.copy(pendingConfirmation = null)
    }

    private fun setMode(mode: AlarmMode) {
        val current = state.value ?: return
        if (!current.canControl || current.changingMode != null) return
        val ticket = generation
        val held = controlSession() ?: return
        // A repeated failure is a new message, also for TalkBack.
        state.value = current.copy(changingMode = mode, failure = current.failure.takeIf { current.modeFailure == null })
        scope.launch {
            val settle: (HestiaAlarmUi) -> HestiaAlarmUi = { it.copy(changingMode = null) }
            val result = try {
                guarded(held, ticket, HestiaAlarmFailure.Mode, settle) { api.setMode(held, mode) }
            } finally {
                if (ticket == generation && session === held) state.value = state.value?.let(settle)
            } ?: return@launch
            val now = state.value ?: return@launch
            when (result) {
                is HestiaAlarmWrite.Done -> {
                    state.value = now.copy(
                        status = now.status?.copy(
                            mode = result.value.mode,
                            effectiveArmed = result.value.effectiveArmed,
                            household = result.value.household,
                            autoIdleReason = null,
                        ),
                        failure = now.failure.takeIf { it == HestiaAlarmFailure.Forbidden },
                    ).withoutOutdatedQuestion()
                    // Who set it and when come from hestia's status.
                    reload()
                }
                HestiaAlarmWrite.RateLimited -> state.value = now.failing(HestiaAlarmFailure.RateLimited)
                HestiaAlarmWrite.Stale, HestiaAlarmWrite.Failed -> state.value = now.failing(HestiaAlarmFailure.Mode)
            }
        }
    }

    /** Either choice can change at once whether the alarm is armed, so both ask first. */
    fun requestLeaveOut(choice: AlarmLeaveOut) {
        val current = state.value ?: return
        if (!current.canManageDevices || current.changingMember != null) return
        state.value = current.copy(pendingLeaveOut = choice)
    }

    fun cancelLeaveOut() {
        val current = state.value ?: return
        state.value = current.copy(pendingLeaveOut = null)
    }

    fun confirmLeaveOut() {
        val asked = state.value ?: return
        val choice = asked.pendingLeaveOut ?: return
        val current = asked.copy(pendingLeaveOut = null)
        state.value = current
        if (!current.canManageDevices || current.changingMember != null) return
        val ticket = generation
        val held = controlSession()?.takeIf { currentAccess()?.canManageDevices == true } ?: return
        // A repeated failure is a new message, also for TalkBack.
        state.value = current.copy(changingMember = choice.username, failure = current.failure.takeUnless { it in MemberFailures })
        scope.launch {
            val settle: (HestiaAlarmUi) -> HestiaAlarmUi = { it.copy(changingMember = null) }
            try {
                val result = guarded(held, ticket, HestiaAlarmFailure.Member, settle) { sendLeaveOut(held, choice) } ?: return@launch
                val now = state.value ?: return@launch
                when (result) {
                    HestiaAlarmWrite.RateLimited -> {
                        state.value = now.failing(HestiaAlarmFailure.MemberRateLimited)
                        return@launch
                    }
                    HestiaAlarmWrite.Failed -> state.value = now.failing(HestiaAlarmFailure.Member)
                    // Shown at once, as after a mode change: the read below can fail. Whatever changed the state
                    // meanwhile has a newer answer.
                    is HestiaAlarmWrite.Done -> if (
                        now.status?.mode == current.status?.mode && now.status?.effectiveArmed == current.status?.effectiveArmed
                    ) {
                        state.value = now.copy(status = now.status?.copy(effectiveArmed = result.value, autoIdleReason = null))
                    }
                    // Counted again or gone meanwhile, and the current list says so.
                    HestiaAlarmWrite.Stale -> Unit
                }
                reload()
                // The buttons wait for the new list.
                load?.join()
            } finally {
                if (ticket == generation && session === held) state.value = state.value?.let(settle)?.settling(choice)
            }
        }
    }

    /** hestia may have saved the choice although its answer was lost, so that failure reads the list again too. */
    private suspend fun sendLeaveOut(held: HestiaSession, choice: AlarmLeaveOut): HestiaAlarmWrite<Boolean> = try {
        api.leaveOut(held, choice)
    } catch (failure: HestiaFailure) {
        if (failure.kind == HestiaFailureKind.Unauthorized || failure.kind == HestiaFailureKind.Forbidden) throw failure
        HestiaAlarmWrite.Failed
    }

    fun acknowledge(eventId: String) {
        val current = state.value ?: return
        if (!current.canControl || eventId in current.acknowledging) return
        if (current.events.none { it.id == eventId && it.canAcknowledge }) return
        val ticket = generation
        val held = controlSession() ?: return
        state.value = current.copy(
            acknowledging = current.acknowledging + eventId,
            notAcknowledged = current.notAcknowledged - eventId,
        )
        scope.launch {
            val settle: (HestiaAlarmUi) -> HestiaAlarmUi = { it.copy(acknowledging = it.acknowledging - eventId) }
            val result = try {
                guarded(held, ticket, HestiaAlarmFailure.Acknowledge, settle, show = { notAcknowledging(eventId, it) }) {
                    api.acknowledge(held, eventId)
                }
            } finally {
                if (ticket == generation && session === held) state.value = state.value?.let(settle)
            } ?: return@launch
            val now = state.value ?: return@launch
            state.value = when (result) {
                is HestiaAlarmWrite.Done -> {
                    // A read that started before this write may hold the state from before it.
                    loadRevision++
                    load?.cancel()
                    now.replacing(result.value).copy(
                        failure = now.failure.takeIf { now.modeFailure != null || it == HestiaAlarmFailure.Forbidden },
                        isLoading = false,
                    )
                }
                // Already acknowledged elsewhere, or no longer acknowledgeable: show hestia's current list.
                HestiaAlarmWrite.Stale -> now
                HestiaAlarmWrite.RateLimited -> now.notAcknowledging(eventId, HestiaAlarmFailure.RateLimited)
                HestiaAlarmWrite.Failed -> now.notAcknowledging(eventId, HestiaAlarmFailure.Acknowledge)
            }
            // Show hestia's current list from the start.
            if (result == HestiaAlarmWrite.Stale) reload(reset = true)
            else if (result is HestiaAlarmWrite.Done && now.isLoading) reload()
        }
    }

    /** Opens the bulk acknowledgement confirmation, capturing the newest fired event shown right now. */
    fun requestAcknowledgeAll() {
        val current = state.value ?: return
        if (!current.canAcknowledgeAll || current.acknowledgingAll || current.pendingAckAll != null) return
        val boundary = current.ackAllBoundary ?: return
        state.value = current.copy(
            pendingAckAll = HestiaAlarmAckAllConfirmation(boundaryEventId = boundary.id),
        )
    }

    fun cancelAcknowledgeAll() {
        val current = state.value ?: return
        state.value = current.copy(pendingAckAll = null)
    }

    /** Sends the confirmed bulk acknowledgement once (single-flight), using the boundary captured at dialog open. */
    fun confirmAcknowledgeAll() {
        val current = state.value ?: return
        val pending = current.pendingAckAll ?: return
        if (!current.canControl || !current.ackAllSupported) return
        val ticket = generation
        val held = controlSession() ?: return
        if (!ackAllInFlight.add(held)) return
        state.value = current.copy(
            pendingAckAll = null,
            acknowledgingAll = true,
            ackAllNotice = null,
        )
        scope.launch {
            val result = try {
                api.acknowledgeAll(held, pending.boundaryEventId)
            } finally {
                ackAllInFlight.remove(held)
                if (session === held) state.value = state.value?.copy(acknowledgingAll = false)
            }
            if (result == HestiaAlarmAckAll.Unauthorized) {
                if (ticket == generation) close()
                onSessionExpired(held)
                return@launch
            }
            if ((result == HestiaAlarmAckAll.Unsupported || result == HestiaAlarmAckAll.Forbidden) &&
                boundSession() !== held
            ) return@launch
            if (result == HestiaAlarmAckAll.Unsupported) {
                ackAllRejectedOrigins += held.origin
                ackAllProbedOrigins[held.origin] = false
                if (session === held) {
                    state.value = state.value?.copy(
                        ackAllSupported = false,
                        pendingAckAll = null,
                        ackAllNotice = null,
                    )
                }
                return@launch
            }
            if (result == HestiaAlarmAckAll.Forbidden) {
                checks?.onAlarmRefused()
                if (ticket == generation && !hidden) {
                    state.value = state.value?.copy(
                        pendingConfirmation = null,
                        pendingLeaveOut = null,
                        pendingAckAll = null,
                        ackAllNotice = HestiaAlarmAckAllNotice.Refused,
                    )
                }
                checks?.recheckAlarm()
                return@launch
            }
            if (session !== held || !stillAllowed()) return@launch
            if (ticket != generation) {
                // The reopened screen may have read before the write finished.
                if (result is HestiaAlarmAckAll.Done) {
                    if (!hidden) state.value = state.value?.copy(ackAllSettledBoundary = pending.boundaryEventId)
                    reload()
                }
                return@launch
            }
            val now = state.value ?: return@launch
            when (result) {
                is HestiaAlarmAckAll.Done -> {
                    // A read that started before this write may hold the state from before it.
                    loadRevision++
                    load?.cancel()
                    state.value = now.copy(
                        ackAllNotice = null,
                        ackAllSettledBoundary = pending.boundaryEventId,
                        failure = now.failure.takeIf { now.modeFailure != null || it == HestiaAlarmFailure.Forbidden },
                        isLoading = false,
                    )
                    reload()
                }
                HestiaAlarmAckAll.BoundaryMissing, HestiaAlarmAckAll.NotFired -> {
                    if (!hidden) state.value = now.copy(ackAllNotice = HestiaAlarmAckAllNotice.ListChanged)
                    reload(reset = true)
                }
                is HestiaAlarmAckAll.RateLimited -> {
                    if (!hidden) state.value = now.copy(
                        ackAllNotice = HestiaAlarmAckAllNotice.RateLimited(result.retryAfterSeconds),
                    )
                }
                HestiaAlarmAckAll.InvalidRequest,
                HestiaAlarmAckAll.Unavailable,
                HestiaAlarmAckAll.Failed -> {
                    if (!hidden) state.value = now.copy(ackAllNotice = HestiaAlarmAckAllNotice.Failed)
                }
                HestiaAlarmAckAll.Unauthorized, HestiaAlarmAckAll.Forbidden, HestiaAlarmAckAll.Unsupported -> Unit
            }
        }
    }

    private fun ackAllSupportedFor(origin: HestiaOrigin, advertised: Boolean? = currentAccess()?.supportsAckAll): Boolean =
        origin !in ackAllRejectedOrigins && (advertised ?: (ackAllProbedOrigins[origin] == true))

    private fun syncAckAllSupport() {
        val current = state.value ?: return
        val held = session ?: return
        if (hidden) return
        val origin = held.origin
        if (origin in ackAllRejectedOrigins) {
            if (current.ackAllSupported || current.pendingAckAll != null) {
                state.value = current.copy(ackAllSupported = false, pendingAckAll = null)
            }
            return
        }
        val advertised = currentAccess()?.takeIf { it.session === held }?.supportsAckAll
        if (advertised != null) {
            if (current.ackAllSupported != advertised) {
                state.value = current.copy(
                    ackAllSupported = advertised,
                    pendingAckAll = current.pendingAckAll.takeIf { advertised },
                )
            }
            return
        }
        if (!current.canControl || current.unacknowledgedFiredCount == 0) return
        ackAllProbedOrigins[origin]?.let { cached ->
            if (current.ackAllSupported != cached) {
                state.value = current.copy(
                    ackAllSupported = cached,
                    pendingAckAll = current.pendingAckAll.takeIf { cached },
                )
            }
            return
        }
        if (featuresJob?.isActive == true && probingOrigin == origin) return
        val ticket = generation
        probingOrigin = origin
        featuresJob?.cancel()
        featuresJob = scope.launch {
            val supported = api.supportsAckAll(origin)
            if (ticket != generation || session !== held || currentAccess()?.session !== held || hidden) return@launch
            val now = state.value ?: return@launch
            probingOrigin = null
            val effective = supported && origin !in ackAllRejectedOrigins
            ackAllProbedOrigins[origin] = effective
            state.value = now.copy(
                ackAllSupported = effective,
                pendingAckAll = now.pendingAckAll.takeIf { effective },
            )
        }
    }

    /** The next page. Asked for during a reload, it waits for the reload and then continues from its cursor. */
    fun loadMore() {
        val current = state.value ?: return
        if (current.nextCursor == null || current.isLoadingMore) return
        state.value = current.copy(isLoadingMore = true)
        if (!current.isLoading) readMore()
    }

    private fun readMore() {
        val current = state.value ?: return
        if (!current.isLoadingMore || !stillAllowed()) return
        val cursor = current.nextCursor
        val held = session
        if (cursor == null || held == null) {
            state.value = current.copy(isLoadingMore = false)
            return
        }
        val ticket = generation
        more = scope.launch {
            val read = guarded(held, ticket, HestiaAlarmFailure.Load, { it.copy(isLoadingMore = false) }) {
                api.events(held, cursor)
            }
            val now = state.value
            if (ticket != generation || now == null) return@launch
            when (read) {
                // The failure is already shown.
                null -> Unit
                is HestiaAlarmRead.Loaded -> {
                    val known = now.events.map { it.id }.toSet()
                    val newRows = read.value.events.filter { it.id !in known }
                    if (newRows.isEmpty()) exhaustedCursor = cursor
                    state.value = now.copy(
                        events = now.events + newRows,
                        notAcknowledged = now.notAcknowledged.afterReading(newRows),
                        // As in readRows: nothing new means the list ends here.
                        nextCursor = read.value.nextCursor.takeIf { newRows.isNotEmpty() },
                        isLoadingMore = false,
                    )
                    syncAckAllSupport()
                }
                HestiaAlarmRead.Unavailable ->
                    state.value = now.copy(isLoadingMore = false, failure = HestiaAlarmFailure.Unavailable)
            }
            runPendingRefresh()
        }
    }

    /** Keeps the access current while the alarm is open, also when live frames make polling for data unnecessary. */
    suspend fun watchAccess() {
        while (true) {
            delay(MaxRetryMillis)
            if (state.value == null || hidden) continue
            val held = session ?: continue
            if (boundSession() !== held) continue
            if (checks?.verifyAlarm() == HestiaAlarmVerification.Unauthorized && boundSession() === held) {
                if (session === held) close()
                onSessionExpired(held)
                return
            }
        }
    }

    /** Reloads on live alarm frames, or polls when the shared event stream is unavailable. */
    suspend fun watch(canReadEvents: Boolean = true) {
        val held = session ?: return
        val ticket = generation
        // The first watch already has the read from open().
        if (!canReadEvents && watchedGeneration == ticket) refreshLive()
        watchedGeneration = ticket
        var wait = InitialRetryMillis
        while (ticket == generation) {
            if (!canReadEvents) {
                delay(MaxRetryMillis)
                if (ticket == generation) refreshLive()
                continue
            }
            var failed = false
            try {
                events.alarms(held.origin, held.bearerToken).collect {
                    if (ticket != generation) throw CancellationException()
                    wait = InitialRetryMillis
                    refreshLive()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: HestiaFailure) {
                failed = true
                if (failure.kind == HestiaFailureKind.Unauthorized || failure.kind == HestiaFailureKind.Forbidden) wait = MaxRetryMillis
            }
            delay(wait)
            if (ticket != generation) return
            // The reload also closes the screen if the session itself was refused.
            if (failed) refreshLive()
            wait = (wait * 2).coerceAtMost(MaxRetryMillis)
        }
    }

    /**
     * Reads the status and the events from page one until they cover the rows loaded now, or page one alone for a
     * [reset]. The list and cursor change in one step; if any read fails, the old ones stay.
     */
    private fun reload(reset: Boolean = false, live: Boolean = false) {
        val current = state.value ?: return
        if (hidden && currentAccess()?.isRefused != false) return
        val ticket = generation
        val revision = ++loadRevision
        val held = session ?: return
        if (reset) resetRequested = true
        refreshAgain = false
        val startsOver = resetRequested
        val wanted = if (startsOver) 0 else current.events.size
        load?.cancel()
        // A Load more in flight would add to the list this replaces; it runs again afterwards.
        more?.cancel()
        state.value = current.copy(isLoading = true)
        load = scope.launch {
            val loaded = guarded(held, ticket, HestiaAlarmFailure.Load, { it.copy(isLoading = false) }) { readRows(held, wanted) }
            if (ticket != generation || revision != loadRevision) return@launch
            resetRequested = false
            val now = state.value ?: return@launch
            when (loaded) {
                // The failure is already shown.
                null -> Unit
                HestiaAlarmRead.Unavailable -> state.value = now.copy(isLoading = false, failure = HestiaAlarmFailure.Unavailable)
                is HestiaAlarmRead.Loaded -> {
                    val recovered = hidden
                    if (startsOver) exhaustedCursor = null
                    refusedSession = null
                    retried = false
                    val (status, page) = loaded.value
                    val access = currentAccess()
                    state.value = now.copy(
                        status = status,
                        events = page.events,
                        nextCursor = page.nextCursor.takeIf { it != exhaustedCursor },
                        isLoading = false,
                        canControl = access?.canControl == true,
                        canManageDevices = access?.canManageDevices == true,
                        ackAllSupported = ackAllSupportedFor(held.origin, access?.supportsAckAll),
                        notAcknowledged = now.notAcknowledged.afterReading(page.events),
                        failure = now.failure.takeUnless {
                            it == HestiaAlarmFailure.Load || it == HestiaAlarmFailure.Unavailable ||
                                it == HestiaAlarmFailure.RateLimited || it == HestiaAlarmFailure.MemberRateLimited ||
                                it == HestiaAlarmFailure.Forbidden
                        },
                    ).withoutOutdatedQuestion()
                    syncAckAllSupport()
                    if (recovered) {
                        devices.bind()
                    } else if (live) {
                        // A successful alarm read does not confirm access to the open device list.
                        devices.refreshLive()
                    }
                }
            }
            // A waiting Load more goes before the next live reload.
            readMore()
            if (state.value?.isLoadingMore == false) runPendingRefresh()
        }
    }

    private fun runPendingRefresh() {
        if (refreshAgain) refreshLive()
    }

    private suspend fun readRows(held: HestiaSession, wanted: Int): HestiaAlarmRead<Pair<AlarmStatus, AlarmEventsPage>> {
        val status = when (val read = api.status(held)) {
            is HestiaAlarmRead.Loaded -> read.value
            HestiaAlarmRead.Unavailable -> return HestiaAlarmRead.Unavailable
        }
        val rows = linkedMapOf<String, AlarmEvent>()
        var cursor: String? = null
        do {
            val page = when (val read = api.events(held, cursor)) {
                is HestiaAlarmRead.Loaded -> read.value
                HestiaAlarmRead.Unavailable -> return HestiaAlarmRead.Unavailable
            }
            val before = rows.size
            page.events.forEach { rows.putIfAbsent(it.id, it) }
            // A page without a new row ends the list, so a repeating cursor can keep neither this loop nor Load more.
            cursor = page.nextCursor.takeIf { rows.size > before }
            // No page limit, so a reload never drops a loaded page.
        } while (cursor != null && rows.size < wanted)
        return HestiaAlarmRead.Loaded(status to AlarmEventsPage(rows.values.toList(), cursor))
    }

    /**
     * Runs [request], which [login] sends, for [ticket]. A stale reply yields null. A refused session closes the screen and ends the
     * login, which says so; a refused grant keeps it open, says so and rechecks. Any other failure is shown with
     * [show], after [settle] undoes the in-flight marker, and yields null.
     */
    private suspend fun <T> guarded(
        login: HestiaSession,
        ticket: Long,
        failure: HestiaAlarmFailure,
        settle: (HestiaAlarmUi) -> HestiaAlarmUi,
        show: HestiaAlarmUi.(HestiaAlarmFailure) -> HestiaAlarmUi = { failing(it) },
        request: suspend () -> T,
    ): T? {
        val result = try {
            request()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: HestiaFailure) {
            if (ticket != generation) {
                // The screen closed, but the login is refused all the same. Its owner ignores an earlier one.
                if (refused.kind == HestiaFailureKind.Unauthorized) onSessionExpired(login)
                return null
            }
            when (refused.kind) {
                HestiaFailureKind.Unauthorized -> {
                    close()
                    onSessionExpired(login)
                }
                HestiaFailureKind.Forbidden -> {
                    checks?.onAlarmRefused()
                    val again = failure == HestiaAlarmFailure.Load && retried
                    if (failure == HestiaAlarmFailure.Load) {
                        hide()
                    } else {
                        val refusal = when (failure) {
                            HestiaAlarmFailure.Mode -> HestiaAlarmFailure.ModeRefused
                            HestiaAlarmFailure.Member -> HestiaAlarmFailure.MemberRefused
                            else -> HestiaAlarmFailure.AcknowledgeRefused
                        }
                        state.value = state.value?.let(settle)
                            ?.copy(pendingConfirmation = null, pendingLeaveOut = null)?.show(refusal)
                    }
                    // Refused right after a check confirmed the access: the next poll or foreground check starts over.
                    if (!again) checks?.recheckAlarm()
                }
                else -> state.value = state.value?.let(settle)?.show(failure)
            }
            return null
        }
        return result.takeIf { ticket == generation && stillAllowed() }
    }

    /** hestia refused a read: nothing it answered before stays on screen or in reach. */
    private fun hide() {
        val current = state.value ?: return
        refusedSession = session
        retried = false
        loadRevision++
        load?.cancel()
        more?.cancel()
        featuresJob?.cancel()
        featuresJob = null
        probingOrigin = null
        resetRequested = false
        refreshAgain = false
        // A write still in flight stays single.
        state.value = HestiaAlarmUi(
            changingMode = current.changingMode,
            changingMember = current.changingMember,
            acknowledging = current.acknowledging,
            acknowledgingAll = current.acknowledgingAll,
            failure = HestiaAlarmFailure.Forbidden,
        )
        devices.bind()
    }

    /**
     * Drops the notice that [choice] wasn't saved, unless the list still has a button for this very choice. Otherwise it
     * was saved after all or isn't needed any more, and "Try again" would do nothing, or the opposite.
     */
    private fun HestiaAlarmUi.settling(choice: AlarmLeaveOut): HestiaAlarmUi =
        if (failure == HestiaAlarmFailure.Member && !offers(choice)) copy(failure = null) else this

    /** The member was counted again meanwhile, or the mode isn't Auto any more: there is nothing left to ask. */
    private fun HestiaAlarmUi.withoutOutdatedQuestion(): HestiaAlarmUi =
        if (pendingLeaveOut == null || offers(pendingLeaveOut)) this else copy(pendingLeaveOut = null)

    /** The list on the screen has a button for this very choice. */
    private fun HestiaAlarmUi.offers(choice: AlarmLeaveOut) =
        status?.uncountedInAuto.orEmpty().any { leaveOutChoice(it) == choice }

    /** Shows [failure], unless a write failed while a refused read already says more. */
    private fun HestiaAlarmUi.failing(failure: HestiaAlarmFailure): HestiaAlarmUi =
        if (this.failure == HestiaAlarmFailure.Forbidden && failure != HestiaAlarmFailure.Load) this else copy(failure = failure)

    private fun HestiaAlarmUi.notAcknowledging(eventId: String, failure: HestiaAlarmFailure): HestiaAlarmUi =
        if (hidden || events.any { it.resolvesAcknowledgement(eventId) }) this else copy(notAcknowledged = notAcknowledged + (eventId to failure))

    /** Only the list decides: the status is read before it, so its last event may be older. */
    private fun Map<String, HestiaAlarmFailure>.afterReading(rows: List<AlarmEvent>) =
        filterKeys { id -> rows.none { it.resolvesAcknowledgement(id) } }

    private fun AlarmEvent.resolvesAcknowledgement(eventId: String) = id == eventId && !canAcknowledge

    private fun HestiaAlarmUi.replacing(event: AlarmEvent): HestiaAlarmUi = copy(
        // The reply to an acknowledgement has no fire_at.
        events = events.map { if (it.id == event.id) event.copy(fireAt = event.fireAt ?: it.fireAt) else it },
        status = status?.let { if (it.lastEvent?.id == event.id) it.copy(lastEvent = event) else it },
        notAcknowledged = if (event.canAcknowledge) notAcknowledged else notAcknowledged - event.id,
    )

    private fun controlSession(): HestiaSession? =
        currentAccess()?.takeIf { it.session === session && it.canControl && (!it.isRefused || it.canManageUsers) }?.session

    private fun stillAllowed(): Boolean {
        val access = currentAccess()
        if (access == null || access.session !== session) {
            val held = session
            if (held != null && checks?.canRetryAlarm(held) == true) {
                if (!hidden || state.value?.isLoading == true) hide()
                return false
            }
            close()
            onAccessLost()
            return false
        }
        return true
    }

    private companion object {
        val MemberFailures =
            setOf(HestiaAlarmFailure.Member, HestiaAlarmFailure.MemberRateLimited, HestiaAlarmFailure.MemberRefused)
        const val InitialRetryMillis = 1_000L
        const val MaxRetryMillis = 30_000L
    }
}
