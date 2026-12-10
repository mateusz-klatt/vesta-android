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

internal sealed interface HestiaAlarmContent {
    data object Loading : HestiaAlarmContent
    data class Loaded(val status: AlarmStatus, val events: List<AlarmEvent>) : HestiaAlarmContent
    data object Failed : HestiaAlarmContent
}

internal data class HestiaAlarmUi(
    val content: HestiaAlarmContent = HestiaAlarmContent.Loading,
    val canControl: Boolean = false,
    val isRefreshing: Boolean = false,
    /** The mode a PUT is in flight for; further mode taps are ignored until it settles. */
    val pendingMode: AlarmMode? = null,
    /** Events an acknowledgement is in flight for; a second tap on one sends nothing. */
    val acknowledging: Set<String> = emptySet(),
    @StringRes val message: Int? = null,
)

/**
 * The alarm screen: status, events, acknowledgements and mode. Settings stay on hestia.
 *
 * Every request captures [generation] and the session before its first suspension and is dropped when either has
 * changed by the time it returns, so a reply for a closed screen or another login never overwrites newer state.
 */
@MainThread
internal class HestiaAlarmStore(
    private val scope: CoroutineScope,
    private val api: HestiaAlarmApi,
    private val currentAccess: () -> HestiaAlarmAccess?,
    private val events: HestiaAlarmEventSource = HttpsHestiaEventSource(),
    /** The server refused the session or grant: the capability check runs again. */
    private val onDenied: () -> Unit = {},
) {
    private val state = MutableStateFlow<HestiaAlarmUi?>(null)
    val ui = state.asStateFlow()

    private val absent = MutableStateFlow(false)

    /** An older hestia has no alarm routes; the Home entry stays hidden for this login. */
    val unavailable = absent.asStateFlow()

    private var generation = 0L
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

    fun close() {
        generation++
        load?.cancel()
        load = null
        session = null
        state.value = null
    }

    fun refresh() {
        val current = state.value ?: return
        if (!stillAllowed()) return
        state.value = when (current.content) {
            is HestiaAlarmContent.Loaded -> current.copy(isRefreshing = true)
            else -> current.copy(content = HestiaAlarmContent.Loading)
        }
        reload()
    }

    /** Applies a published capability change: a lost alarm.view closes, a lost alarm.control turns read-only. */
    fun bind() {
        val current = state.value ?: return
        val access = currentAccess()
        if (access == null || access.session !== session) {
            close()
            return
        }
        if (access.canControl != current.canControl) state.value = current.copy(canControl = access.canControl)
    }

    /** A new login with no alarm routes known yet. */
    fun reset() {
        close()
        absent.value = false
    }

    fun setMode(mode: AlarmMode) {
        val current = state.value ?: return
        val loaded = current.content as? HestiaAlarmContent.Loaded ?: return
        if (mode !in AlarmMode.selectable || !current.canControl || current.pendingMode != null) return
        if (loaded.status.mode == mode) return
        val ticket = generation
        val held = session ?: return
        state.value = current.copy(pendingMode = mode, message = null)
        scope.launch {
            val result = guarded(ticket, { writeFailed(mode = true) }) { api.setMode(held, mode) } ?: return@launch
            val now = state.value ?: return@launch
            when (result) {
                is HestiaAlarmWrite.Done -> {
                    val shown = now.content as? HestiaAlarmContent.Loaded
                    val content = shown?.copy(
                        status = shown.status.copy(
                            mode = result.value.mode,
                            effectiveArmed = result.value.effectiveArmed,
                            household = result.value.household,
                        ),
                    ) ?: now.content
                    state.value = now.copy(content = content, pendingMode = null)
                    reload()
                }
                HestiaAlarmWrite.RateLimited -> state.value = now.copy(pendingMode = null, message = R.string.hestia_alarm_rate_limited)
                HestiaAlarmWrite.Stale, HestiaAlarmWrite.Failed ->
                    state.value = now.copy(pendingMode = null, message = R.string.hestia_alarm_change_failed)
            }
        }
    }

    fun acknowledge(eventId: String) {
        val current = state.value ?: return
        val loaded = current.content as? HestiaAlarmContent.Loaded ?: return
        if (!current.canControl || eventId in current.acknowledging) return
        if (loaded.events.none { it.id == eventId && it.canAcknowledge }) return
        val ticket = generation
        val held = session ?: return
        state.value = current.copy(acknowledging = current.acknowledging + eventId, message = null)
        scope.launch {
            val result = guarded(ticket, { writeFailed(event = eventId) }) { api.acknowledge(held, eventId) } ?: return@launch
            val now = state.value ?: return@launch
            val remaining = now.acknowledging - eventId
            when (result) {
                is HestiaAlarmWrite.Done -> {
                    val shown = now.content as? HestiaAlarmContent.Loaded
                    val content = shown?.copy(events = shown.events.map { if (it.id == eventId) result.value else it })
                        ?: now.content
                    state.value = now.copy(content = content, acknowledging = remaining)
                }
                HestiaAlarmWrite.Stale -> {
                    state.value = now.copy(acknowledging = remaining)
                    reload()
                }
                HestiaAlarmWrite.RateLimited ->
                    state.value = now.copy(acknowledging = remaining, message = R.string.hestia_alarm_rate_limited)
                HestiaAlarmWrite.Failed ->
                    state.value = now.copy(acknowledging = remaining, message = R.string.hestia_alarm_change_failed)
            }
        }
    }

    /**
     * Refreshes on each `alarm` live event while the screen is open, reconnecting with backoff.
     * Run it from the screen while it is started; it returns when the screen closes.
     */
    suspend fun watch() {
        val held = session ?: return
        val ticket = generation
        var wait = InitialRetryMillis
        while (ticket == generation) {
            try {
                events.alarms(held.origin, held.bearerToken).collect {
                    if (ticket != generation) throw CancellationException()
                    wait = InitialRetryMillis
                    refresh()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: HestiaFailure) {
                // A refused stream says nothing new about the screen's own reads; they report it themselves.
                if (failure.kind == HestiaFailureKind.Unauthorized || failure.kind == HestiaFailureKind.Forbidden) return
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(MaxRetryMillis)
        }
    }

    private fun reload() {
        val ticket = generation
        val held = session ?: return
        load?.cancel()
        load = scope.launch {
            val loaded = guarded(ticket, ::loadFailed) { api.status(held) to api.events(held) } ?: return@launch
            val now = state.value ?: return@launch
            val (statusRead, eventsRead) = loaded
            if (statusRead !is HestiaAlarmRead.Loaded || eventsRead !is HestiaAlarmRead.Loaded) {
                absent.value = true
                close()
                return@launch
            }
            state.value = now.copy(
                content = HestiaAlarmContent.Loaded(statusRead.value, eventsRead.value),
                isRefreshing = false,
            )
        }
    }

    /**
     * Runs [request] for [ticket]. A stale reply yields null. A refusal closes the screen and rechecks access;
     * any other failure is shown and yields null.
     */
    private suspend fun <T> guarded(ticket: Long, onFailure: () -> Unit, request: suspend () -> T): T? {
        val result = try {
            request()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: HestiaFailure) {
            if (ticket != generation) return null
            when (failure.kind) {
                HestiaFailureKind.Unauthorized, HestiaFailureKind.Forbidden -> {
                    close()
                    onDenied()
                }
                else -> onFailure()
            }
            return null
        }
        return result.takeIf { ticket == generation && stillAllowed() }
    }

    /** A failed load keeps what is shown, with a notice; with nothing shown yet, the screen offers a retry. */
    private fun loadFailed() {
        val now = state.value ?: return
        state.value = if (now.content is HestiaAlarmContent.Loaded) {
            now.copy(isRefreshing = false, message = R.string.hestia_alarm_load_failed)
        } else {
            now.copy(content = HestiaAlarmContent.Failed, isRefreshing = false)
        }
    }

    private fun writeFailed(mode: Boolean = false, event: String? = null) {
        val now = state.value ?: return
        state.value = now.copy(
            pendingMode = if (mode) null else now.pendingMode,
            acknowledging = now.acknowledging - setOfNotNull(event),
            message = R.string.hestia_alarm_change_failed,
        )
    }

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
