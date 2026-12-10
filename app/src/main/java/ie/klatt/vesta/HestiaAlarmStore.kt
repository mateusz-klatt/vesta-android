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
internal data class HestiaAlarmAccess(val session: HestiaSession, val canControl: Boolean)

/** As iOS AlarmStore.Failure. */
internal enum class HestiaAlarmFailure(@StringRes val message: Int) {
    Load(R.string.hestia_alarm_load_failed),
    Mode(R.string.hestia_alarm_mode_failed),
    Acknowledge(R.string.hestia_alarm_ack_failed),
    RateLimited(R.string.hestia_alarm_rate_limited),
    Unavailable(R.string.hestia_alarm_unavailable),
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
    /** hestia refused the session or grant: the capability check runs again. */
    private val onDenied: () -> Unit = {},
) {
    private val state = MutableStateFlow<HestiaAlarmUi?>(null)

    /** Null while the screen is closed. */
    val ui = state.asStateFlow()

    private var generation = 0L
    private var loadRevision = 0L
    private var session: HestiaSession? = null
    private var load: Job? = null

    fun open() {
        val access = currentAccess() ?: return
        if (state.value != null && session === access.session) return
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
        session = null
        state.value = null
    }

    /** The user asked: the list starts over from the newest page. */
    fun refresh() {
        if (state.value == null || !stillAllowed()) return
        reload(keepOlder = false)
    }

    /** A live frame, a push, or a poll: the newest page changes and the older pages the user loaded stay. */
    fun refreshLive() {
        if (state.value == null || !stillAllowed()) return
        reload()
    }

    /** Applies a published capability change: lost access closes, a lost alarm.control turns read-only. */
    fun bind() {
        val current = state.value ?: return
        val access = currentAccess()
        if (access == null || access.session !== session) {
            close()
            return
        }
        if (access.canControl != current.canControl) {
            state.value = current.copy(
                canControl = access.canControl,
                pendingConfirmation = current.pendingConfirmation.takeIf { access.canControl },
            )
        }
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
                        failure = null,
                    )
                    // Who set it and when come from hestia's status.
                    reload()
                }
                HestiaAlarmWrite.RateLimited -> state.value = settled.copy(failure = HestiaAlarmFailure.RateLimited)
                HestiaAlarmWrite.Stale, HestiaAlarmWrite.Failed -> state.value = settled.copy(failure = HestiaAlarmFailure.Mode)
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
                    settled.replacing(result.value).copy(failure = null, isLoading = false)
                }
                // Already acknowledged elsewhere, or no longer acknowledgeable: show hestia's current list.
                HestiaAlarmWrite.Stale -> settled
                HestiaAlarmWrite.RateLimited -> settled.copy(failure = HestiaAlarmFailure.RateLimited)
                HestiaAlarmWrite.Failed -> settled.copy(failure = HestiaAlarmFailure.Acknowledge)
            }
            // A stale event may be on an older page, so the whole list starts over.
            if (result == HestiaAlarmWrite.Stale) reload(keepOlder = false)
            else if (result is HestiaAlarmWrite.Done && now.isLoading) reload()
        }
    }

    fun loadMore() {
        val current = state.value ?: return
        val cursor = current.nextCursor ?: return
        if (current.isLoadingMore || current.isLoading) return
        val ticket = generation
        val revision = loadRevision
        val held = session ?: return
        state.value = current.copy(isLoadingMore = true)
        scope.launch {
            val read = guarded(ticket, HestiaAlarmFailure.Load, { it.copy(isLoadingMore = false) }) {
                api.events(held, cursor)
            } ?: return@launch
            val now = state.value ?: return@launch
            // A reload since this page was requested replaced the list and its cursor.
            if (revision != loadRevision || now.nextCursor != cursor) {
                state.value = now.copy(isLoadingMore = false)
                return@launch
            }
            state.value = when (read) {
                is HestiaAlarmRead.Loaded -> {
                    val known = now.events.map { it.id }.toSet()
                    now.copy(
                        events = now.events + read.value.events.filter { it.id !in known },
                        nextCursor = read.value.nextCursor,
                        isLoadingMore = false,
                    )
                }
                HestiaAlarmRead.Unavailable -> now.copy(isLoadingMore = false, failure = HestiaAlarmFailure.Unavailable)
            }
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

    private fun reload(keepOlder: Boolean = true) {
        val current = state.value ?: return
        val ticket = generation
        val revision = ++loadRevision
        val held = session ?: return
        load?.cancel()
        state.value = current.copy(isLoading = true)
        load = scope.launch {
            val loaded = guarded(ticket, HestiaAlarmFailure.Load, { it.copy(isLoading = false) }) {
                api.status(held) to api.events(held)
            } ?: return@launch
            if (revision != loadRevision) return@launch
            val now = state.value ?: return@launch
            val (status, page) = loaded
            state.value = if (status is HestiaAlarmRead.Loaded && page is HestiaAlarmRead.Loaded) {
                val older = if (keepOlder) now.events.olderThan(page.value) else emptyList()
                now.copy(
                    status = status.value,
                    events = page.value.events + older,
                    nextCursor = if (older.isEmpty()) page.value.nextCursor else now.nextCursor,
                    isLoading = false,
                    failure = now.failure.takeUnless {
                        it == HestiaAlarmFailure.Load || it == HestiaAlarmFailure.Unavailable ||
                            it == HestiaAlarmFailure.RateLimited
                    },
                )
            } else {
                now.copy(isLoading = false, failure = HestiaAlarmFailure.Unavailable)
            }
        }
    }

    /**
     * Runs [request] for [ticket]. A stale reply yields null. A refusal closes the screen and rechecks access;
     * a rate limit or any other failure is shown, after [settle] undoes the in-flight marker, and yields null.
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
                HestiaFailureKind.Unauthorized, HestiaFailureKind.Forbidden -> {
                    close()
                    onDenied()
                }
                else -> state.value?.let { state.value = settle(it).copy(failure = failure) }
            }
            return null
        }
        return result.takeIf { ticket == generation && stillAllowed() }
    }

    /** The loaded events after the newest [page]; none if the page does not reach them, which would leave a gap. */
    private fun List<AlarmEvent>.olderThan(page: AlarmEventsPage): List<AlarmEvent> {
        if (page.nextCursor == null) return emptyList()
        val newest = page.events.map { it.id }.toSet()
        val lastShared = indexOfLast { it.id in newest }
        return if (lastShared < 0) emptyList() else drop(lastShared + 1)
    }

    private fun HestiaAlarmUi.replacing(event: AlarmEvent): HestiaAlarmUi = copy(
        events = events.map { if (it.id == event.id) event else it },
        status = status?.let { if (it.lastEvent?.id == event.id) it.copy(lastEvent = event) else it },
    )

    private fun stillAllowed(): Boolean {
        val access = currentAccess()
        if (access == null || access.session !== session) {
            close()
            return false
        }
        return true
    }

    private companion object {
        const val InitialRetryMillis = 1_000L
        const val MaxRetryMillis = 30_000L
    }
}
