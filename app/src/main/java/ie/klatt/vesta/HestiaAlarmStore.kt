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
    /** hestia refused an alarm request, and no capability check that began after that has succeeded yet. */
    val isRechecking: Boolean = false,
)

/** As iOS AlarmStore.Failure. */
internal enum class HestiaAlarmFailure(@StringRes val message: Int) {
    Load(R.string.hestia_alarm_load_failed),
    Mode(R.string.hestia_alarm_mode_failed),
    Acknowledge(R.string.hestia_alarm_ack_failed),
    RateLimited(R.string.hestia_alarm_rate_limited),
    Unavailable(R.string.hestia_alarm_unavailable),
    /** hestia refused a read with 403. */
    Forbidden(R.string.hestia_control_forbidden),
    /** hestia refused a mode change or an acknowledgement with 403. */
    Refused(R.string.hestia_alarm_refused),
}

/** After a refused read nothing is shown until a capability check and then a read succeed. */
private enum class HestiaAlarmRefusal {
    None,
    /** Waits for the capability check. */
    Checking,
    /** The check confirmed access; the read it allows has not succeeded yet. */
    Reading,
    /** That read was refused as well. Only the user starts another round, so this cannot loop. */
    Repeated,
}

internal data class HestiaAlarmUi(
    val status: AlarmStatus? = null,
    val events: List<AlarmEvent> = emptyList(),
    val nextCursor: String? = null,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val canControl: Boolean = false,
    /** The mode a PUT is in flight for; further mode taps are ignored until it settles. */
    val changingMode: AlarmMode? = null,
    /** Arming or disarming waits for this confirmation. */
    val pendingConfirmation: AlarmMode? = null,
    /** Events an acknowledgement is in flight for; a second tap on one sends nothing. */
    val acknowledging: Set<String> = emptySet(),
    val failure: HestiaAlarmFailure? = null,
) {
    val hasMoreEvents: Boolean get() = nextCursor != null
}

/**
 * The alarm screen (hestia #436): status, the event list, acknowledgements, and the mode. Settings stay on hestia.
 * hestia enforces the quorum and timing; this store only shows what it reports and sends the user's choices.
 *
 * Loads are newest-wins; mode changes and acknowledgements are single-flight. Every request captures [generation]
 * and the session before its first suspension, and a reply for a closed screen or another login changes nothing.
 */
@MainThread
internal class HestiaAlarmStore(
    private val scope: CoroutineScope,
    private val api: HestiaAlarmApi,
    private val currentAccess: () -> HestiaAlarmAccess?,
    private val events: HestiaAlarmEventSource = HttpsHestiaEventSource(),
    /** hestia refused a request: the capability check runs again. */
    private val onDenied: () -> Unit = {},
    /** hestia no longer accepts this session: the usual expiry, which is not a sign-out. */
    private val onSessionExpired: (HestiaSession) -> Unit = {},
    /**
     * The manager confirmed removing the device with this id, which may be this phone. The result runs once hestia
     * has done it, even if the login expired meanwhile.
     */
    private val onRemovingDevice: (String) -> () -> Unit = { {} },
    /** The open screen closed because its access is gone. */
    private val onAccessLost: () -> Unit = {},
) {
    private val state = MutableStateFlow<HestiaAlarmUi?>(null)

    /** Null while the screen is closed. */
    val ui = state.asStateFlow()

    private var generation = 0L
    private var loadRevision = 0L
    private var session: HestiaSession? = null
    private var load: Job? = null
    private var more: Job? = null
    /** A reload back to page one was asked for; a reload that replaces it carries it out. */
    private var resetRequested = false
    /** A live update arrived during a read; one reload runs once that ends. */
    private var refreshAgain = false
    private var refusal = HestiaAlarmRefusal.None

    /** The presence devices screen, opened over this one by an account that may control the alarm. */
    val devices = HestiaAlarmDevicesStore(
        scope,
        api.devices,
        currentAccess = {
            currentAccess()?.takeIf { state.value != null && it.session === session }
                ?.let { it.copy(canControl = it.canControl && refusal == HestiaAlarmRefusal.None) }
        },
        onUnauthorized = { expired ->
            // A late refusal of an earlier login leaves this one's screens open.
            if (expired === session) close()
            onSessionExpired(expired)
        },
        onForbidden = onDenied,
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
        session = access.session
        state.value = HestiaAlarmUi(canControl = access.canControl)
        reload()
    }

    /** The screen closed or the session changed: nothing loads or changes any more. */
    fun close() {
        generation++
        load?.cancel()
        load = null
        more?.cancel()
        more = null
        resetRequested = false
        refreshAgain = false
        refusal = HestiaAlarmRefusal.None
        session = null
        state.value = null
        devices.close()
    }

    /** The user asked: the list starts over from page one. After a refused read, the access is checked first. */
    fun refresh() {
        if (state.value == null || !stillAllowed()) return
        if (refusal == HestiaAlarmRefusal.Checking || refusal == HestiaAlarmRefusal.Repeated) {
            refusal = HestiaAlarmRefusal.Checking
            onDenied()
        } else {
            reload(reset = true)
        }
    }

    /**
     * A live frame, a push, or a poll: reads as many rows again as are loaded. It never interrupts a read, so
     * frequent updates cannot keep one from finishing.
     */
    fun refreshLive() {
        val current = state.value ?: return
        if (!stillAllowed()) return
        if (current.isLoading || current.isLoadingMore) refreshAgain = true else reload()
    }

    /** Applies a published capability change: lost access closes, a lost alarm.control turns read-only. */
    fun bind() {
        val current = state.value ?: return
        if (!stillAllowed()) return
        val access = currentAccess() ?: return
        if (refusal == HestiaAlarmRefusal.None) {
            state.value = current.copy(
                canControl = access.canControl,
                pendingConfirmation = current.pendingConfirmation.takeIf { access.canControl },
            )
        } else if (refusal == HestiaAlarmRefusal.Checking && !access.isRechecking) {
            refusal = HestiaAlarmRefusal.Reading
            reload(reset = true)
        }
        devices.bind()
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
        val held = session ?: return
        state.value = current.copy(changingMode = mode)
        scope.launch {
            val result = guarded(ticket, HestiaAlarmFailure.Mode, { it.copy(changingMode = null) }) {
                api.setMode(held, mode)
            } ?: return@launch
            val now = state.value ?: return@launch
            val settled = now.copy(changingMode = null)
            when (result) {
                is HestiaAlarmWrite.Done -> {
                    state.value = settled.copy(
                        status = settled.status?.copy(
                            mode = result.value.mode,
                            effectiveArmed = result.value.effectiveArmed,
                            household = result.value.household,
                        ),
                        // A failure shown meanwhile is another request's.
                        failure = now.failure.takeUnless { it == current.failure },
                    )
                    // Who set it and when come from hestia's status.
                    reload()
                }
                HestiaAlarmWrite.RateLimited -> state.value = settled.failing(HestiaAlarmFailure.RateLimited)
                HestiaAlarmWrite.Stale, HestiaAlarmWrite.Failed -> state.value = settled.failing(HestiaAlarmFailure.Mode)
            }
        }
    }

    fun acknowledge(eventId: String) {
        val current = state.value ?: return
        if (!current.canControl || eventId in current.acknowledging) return
        if (current.events.none { it.id == eventId && it.canAcknowledge }) return
        val ticket = generation
        val held = session ?: return
        state.value = current.copy(acknowledging = current.acknowledging + eventId)
        scope.launch {
            val result = guarded(ticket, HestiaAlarmFailure.Acknowledge, { it.copy(acknowledging = it.acknowledging - eventId) }) {
                api.acknowledge(held, eventId)
            } ?: return@launch
            val now = state.value ?: return@launch
            val settled = now.copy(acknowledging = now.acknowledging - eventId)
            state.value = when (result) {
                is HestiaAlarmWrite.Done -> {
                    // A read that started before this write may hold the state from before it.
                    loadRevision++
                    load?.cancel()
                    settled.replacing(result.value).copy(
                        failure = now.failure.takeUnless { it == current.failure },
                        isLoading = false,
                    )
                }
                // Already acknowledged elsewhere, or no longer acknowledgeable: show hestia's current list.
                HestiaAlarmWrite.Stale -> settled
                HestiaAlarmWrite.RateLimited -> settled.failing(HestiaAlarmFailure.RateLimited)
                HestiaAlarmWrite.Failed -> settled.failing(HestiaAlarmFailure.Acknowledge)
            }
            // Show hestia's current list from the start.
            if (result == HestiaAlarmWrite.Stale) reload(reset = true)
            else if (result is HestiaAlarmWrite.Done && now.isLoading) reload()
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
        if (!current.isLoadingMore) return
        val cursor = current.nextCursor
        val held = session
        if (cursor == null || held == null) {
            state.value = current.copy(isLoadingMore = false)
            return
        }
        val ticket = generation
        more = scope.launch {
            val read = guarded(ticket, HestiaAlarmFailure.Load, { it.copy(isLoadingMore = false) }) {
                api.events(held, cursor)
            }
            val now = state.value
            if (ticket != generation || now == null) return@launch
            when (read) {
                // The failure is already shown.
                null -> Unit
                is HestiaAlarmRead.Loaded -> {
                    val known = now.events.map { it.id }.toSet()
                    state.value = now.copy(
                        events = now.events + read.value.events.filter { it.id !in known },
                        nextCursor = read.value.nextCursor,
                        isLoadingMore = false,
                    )
                }
                HestiaAlarmRead.Unavailable ->
                    state.value = now.copy(isLoadingMore = false, failure = HestiaAlarmFailure.Unavailable)
            }
            runPendingRefresh()
        }
    }

    /**
     * Reloads on each live `alarm` frame while the screen is open, reconnecting with backoff.
     * Each failed attempt reloads too, so a screen without a stream is stale for at most [MaxRetryMillis]; hestia may
     * refuse the stream to an account that may view the alarm. Run it from the screen while it is started.
     */
    suspend fun watch() {
        val held = session ?: return
        val ticket = generation
        var wait = InitialRetryMillis
        while (ticket == generation) {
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
     * Reads the status and the events from page one until they cover the rows loaded now, at most
     * [MaxReloadPages], or page one alone for a [reset]. The list and cursor change in one step; if any read
     * fails, the old ones stay.
     */
    private fun reload(reset: Boolean = false) {
        val current = state.value ?: return
        if (refusal == HestiaAlarmRefusal.Checking || refusal == HestiaAlarmRefusal.Repeated) return
        val ticket = generation
        val revision = ++loadRevision
        val held = session ?: return
        if (reset) resetRequested = true
        refreshAgain = false
        val wanted = if (resetRequested) 0 else current.events.size
        load?.cancel()
        // A Load more in flight would add to the list this replaces; it runs again afterwards.
        more?.cancel()
        state.value = current.copy(isLoading = true)
        load = scope.launch {
            val loaded = guarded(ticket, HestiaAlarmFailure.Load, { it.copy(isLoading = false) }) { readRows(held, wanted) }
            if (ticket != generation || revision != loadRevision) return@launch
            resetRequested = false
            val now = state.value ?: return@launch
            when (loaded) {
                // The failure is already shown.
                null -> Unit
                HestiaAlarmRead.Unavailable -> state.value = now.copy(isLoading = false, failure = HestiaAlarmFailure.Unavailable)
                is HestiaAlarmRead.Loaded -> {
                    refusal = HestiaAlarmRefusal.None
                    state.value = now.copy(
                        status = loaded.value.first,
                        events = loaded.value.second.events,
                        nextCursor = loaded.value.second.nextCursor,
                        isLoading = false,
                        canControl = currentAccess()?.canControl == true,
                        failure = now.failure.takeUnless {
                            it == HestiaAlarmFailure.Load || it == HestiaAlarmFailure.Unavailable ||
                                it == HestiaAlarmFailure.RateLimited || it == HestiaAlarmFailure.Forbidden
                        },
                    )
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
        var pages = 0
        do {
            val page = when (val read = api.events(held, cursor)) {
                is HestiaAlarmRead.Loaded -> read.value
                HestiaAlarmRead.Unavailable -> return HestiaAlarmRead.Unavailable
            }
            page.events.forEach { rows.putIfAbsent(it.id, it) }
            cursor = page.nextCursor
            pages++
        } while (cursor != null && rows.size < wanted && pages < MaxReloadPages)
        return HestiaAlarmRead.Loaded(status to AlarmEventsPage(rows.values.toList(), cursor))
    }

    /**
     * Runs [request] for [ticket]. A stale reply yields null. A refused session closes the screen and rechecks
     * access; a refused grant keeps it open, says so and rechecks. Any other failure is shown, after [settle] undoes
     * the in-flight marker, and yields null.
     */
    private suspend fun <T> guarded(
        ticket: Long,
        failure: HestiaAlarmFailure,
        settle: (HestiaAlarmUi) -> HestiaAlarmUi,
        request: suspend () -> T,
    ): T? {
        val result = try {
            request()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: HestiaFailure) {
            if (ticket != generation) return null
            when (refused.kind) {
                HestiaFailureKind.Unauthorized -> close().also { onDenied() }
                HestiaFailureKind.Forbidden -> {
                    if (failure == HestiaAlarmFailure.Load) {
                        hide()
                    } else {
                        state.value = state.value?.let(settle)?.copy(pendingConfirmation = null)
                            ?.failing(HestiaAlarmFailure.Refused)
                    }
                    onDenied()
                }
                else -> state.value = state.value?.let(settle)?.failing(failure)
            }
            return null
        }
        return result.takeIf { ticket == generation && stillAllowed() }
    }

    /** hestia refused a read: nothing it answered before stays on screen or in reach. */
    private fun hide() {
        refusal = if (refusal == HestiaAlarmRefusal.Reading) HestiaAlarmRefusal.Repeated else HestiaAlarmRefusal.Checking
        loadRevision++
        load?.cancel()
        more?.cancel()
        resetRequested = false
        refreshAgain = false
        state.value = HestiaAlarmUi(failure = HestiaAlarmFailure.Forbidden)
        devices.bind()
    }

    /** Shows [failure], unless a write failed while a refused read already says more. */
    private fun HestiaAlarmUi.failing(failure: HestiaAlarmFailure): HestiaAlarmUi =
        if (this.failure == HestiaAlarmFailure.Forbidden && failure != HestiaAlarmFailure.Load) this else copy(failure = failure)

    private fun HestiaAlarmUi.replacing(event: AlarmEvent): HestiaAlarmUi = copy(
        events = events.map { if (it.id == event.id) event else it },
        status = status?.let { if (it.lastEvent?.id == event.id) it.copy(lastEvent = event) else it },
    )

    private fun stillAllowed(): Boolean {
        val access = currentAccess()
        if (access == null || access.session !== session) {
            close()
            onAccessLost()
            return false
        }
        return true
    }

    private companion object {
        const val InitialRetryMillis = 1_000L
        const val MaxRetryMillis = 30_000L
        const val MaxReloadPages = 5
    }
}
