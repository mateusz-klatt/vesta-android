package ie.klatt.vesta

import androidx.annotation.MainThread
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class HestiaCalendarState(
    val isAvailable: Boolean = false,
    val agenda: HestiaCalendarUi? = null,
)

@MainThread
internal class HestiaCalendarStore(
    private val scope: CoroutineScope,
    private val api: HestiaCalendarApi = HestiaCalendarApi(),
    private val onUnauthorized: (HestiaOrigin, HestiaSession?) -> Unit = { _, _ -> },
    private val now: () -> ZonedDateTime = { ZonedDateTime.now() },
) {
    private val state = MutableStateFlow(HestiaCalendarState())
    val ui = state.asStateFlow()

    private var connection: Connection? = null
    private var availabilityRequest: Job? = null
    private var agendaRequest: Job? = null

    fun bind(origin: HestiaOrigin, identity: HestiaIdentity, session: HestiaSession?): Boolean {
        val next = Connection(origin, identity, session)
        if (next == connection) return false
        unbind()
        connection = next
        refreshAvailability()
        return true
    }

    fun unbind() {
        connection = null
        availabilityRequest?.cancel()
        availabilityRequest = null
        denyAccess()
    }

    fun refreshAvailability() {
        val current = connection ?: return
        availabilityRequest?.cancel()
        val request = scope.launch(start = CoroutineStart.LAZY) {
            val available = try {
                api.isAvailable(current.origin, current.identity, current.session)
            } catch (failure: HestiaFailure) {
                currentCoroutineContext().ensureActive()
                when (failure.kind) {
                    HestiaFailureKind.Unauthorized -> {
                        expire(current)
                        return@launch
                    }
                    // A retryable probe failure keeps the last known availability instead of hiding Calendar.
                    in RetryableProbeFailures -> return@launch
                    else -> false
                }
            }
            currentCoroutineContext().ensureActive()
            if (available) {
                state.value = state.value.copy(isAvailable = true)
            } else {
                denyAccess()
            }
        }
        availabilityRequest = request
        request.start()
    }

    fun open() {
        if (!state.value.isAvailable || state.value.agenda != null) return
        val time = now()
        load(HestiaCalendarUi(time.toLocalDate(), time.zone))
    }

    fun close() {
        cancelAgenda()
        state.value = state.value.copy(agenda = null)
    }

    fun selectGroup(group: String?) {
        val current = state.value.agenda ?: return
        if (group != null && group !in current.groups) return
        val selection = group?.takeUnless { it == current.groups.firstOrNull() }
        if (selection == current.selectedGroup) return
        reload(current.copy(selectedGroup = selection, content = HestiaCalendarContent.Loading))
    }

    fun refresh() {
        val current = state.value.agenda ?: return
        reload(current)
    }

    private fun reload(current: HestiaCalendarUi) {
        val time = now()
        val today = time.toLocalDate()
        val sameWindow = today == current.today && time.zone == current.timeZone
        val keepData = sameWindow && current.content is HestiaCalendarContent.Loaded
        load(current.copy(
            today = today,
            timeZone = time.zone,
            content = if (keepData) current.content else HestiaCalendarContent.Loading,
            isRefreshing = keepData,
        ))
    }

    private fun load(agenda: HestiaCalendarUi) {
        val current = connection ?: return
        val to = agenda.today.plusDays(30)
        agendaRequest?.cancel()
        val request = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                api.agenda(current.origin, current.session, agenda.today, to, agenda.timeZone, agenda.selectedGroup)
            } catch (failure: HestiaFailure) {
                currentCoroutineContext().ensureActive()
                when (failure.kind) {
                    HestiaFailureKind.Unauthorized -> expire(current)
                    HestiaFailureKind.Forbidden -> {
                        denyAccess()
                        refreshAvailability()
                    }
                    else -> show(agenda, HestiaCalendarContent.Failed())
                }
                return@launch
            }
            currentCoroutineContext().ensureActive()
            when (result) {
                is HestiaCalendarResult.Page -> showPage(agenda, result.agenda, to)
                HestiaCalendarResult.Unavailable -> show(agenda, HestiaCalendarContent.Unavailable)
            }
        }
        agendaRequest = request
        state.value = state.value.copy(agenda = agenda)
        request.start()
    }

    private fun showPage(agenda: HestiaCalendarUi, page: HestiaAgendaPage, to: LocalDate) {
        val selected = agenda.selectedGroup
        val selection = selected?.takeIf { it in page.groups }?.takeUnless { it == page.groups.firstOrNull() }
        val updated = agenda.copy(groups = page.groups, selectedGroup = selection)
        when {
            !page.enabled -> show(updated, HestiaCalendarContent.Disabled)
            selected != null && selected !in page.groups -> reload(updated.copy(content = HestiaCalendarContent.Loading))
            else -> show(
                updated,
                HestiaCalendarContent.Loaded(page.sections(agenda.today, to, agenda.timeZone), page.truncated),
            )
        }
    }

    private fun show(agenda: HestiaCalendarUi, content: HestiaCalendarContent) {
        state.value = state.value.copy(agenda = agenda.copy(content = content, isRefreshing = false))
    }

    private fun denyAccess() {
        cancelAgenda()
        state.value = HestiaCalendarState()
    }

    private fun cancelAgenda() {
        agendaRequest?.cancel()
        agendaRequest = null
    }

    private fun expire(current: Connection) {
        unbind()
        onUnauthorized(current.origin, current.session)
    }

    private data class Connection(
        val origin: HestiaOrigin,
        val identity: HestiaIdentity,
        val session: HestiaSession?,
    )
}

// Network covers I/O failures and timeouts; InvalidResponse covers a 5xx or a malformed probe reply.
private val RetryableProbeFailures = setOf(HestiaFailureKind.Network, HestiaFailureKind.InvalidResponse)
