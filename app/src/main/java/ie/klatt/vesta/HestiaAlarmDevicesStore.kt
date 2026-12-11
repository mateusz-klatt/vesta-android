package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class HestiaAlarmDevicesFailure(@StringRes val message: Int) {
    Load(R.string.hestia_alarm_devices_load_failed),
    Remove(R.string.hestia_alarm_devices_remove_failed),
    Unsupported(R.string.hestia_alarm_devices_unsupported),
    Forbidden(R.string.hestia_alarm_devices_forbidden),
    RateLimited(R.string.hestia_alarm_devices_rate_limited),
}

internal data class HestiaAlarmDevicesUi(
    /** Null until a list has arrived. */
    val devices: List<AlarmDevice>? = null,
    val isLoading: Boolean = false,
    /** The device whose removal waits for confirmation. */
    val pendingRemoval: AlarmDevice? = null,
    /** The device a removal is in flight for. Until it settles, no other removal starts. */
    val removing: String? = null,
    /** The last removal left the alarm armed. */
    val nowArmed: Boolean = false,
    val failure: HestiaAlarmDevicesFailure? = null,
) {
    /** Another read can help. An older server or a withdrawn grant answers the same again. */
    val canRetry: Boolean
        get() = failure == HestiaAlarmDevicesFailure.Load || failure == HestiaAlarmDevicesFailure.RateLimited
}

/**
 * The devices enrolled for alarm presence, and the removal of one (hestia #453). The screen opens over the alarm
 * screen for an account that may control the alarm. It reads on open and when asked, never on a timer, and removes
 * one device at a time.
 *
 * Every request captures [generation] and the session before it suspends. A reply for a closed screen, another
 * login or a withdrawn grant changes nothing.
 */
@MainThread
internal class HestiaAlarmDevicesStore(
    private val scope: CoroutineScope,
    private val api: HestiaAlarmDevicesApi,
    /** The access of the open alarm screen, or null once there is none. */
    private val currentAccess: () -> HestiaAlarmAccess?,
    /** hestia refused the session: the alarm screen's own path, which closes both screens. */
    private val onUnauthorized: () -> Unit,
    /** hestia refused the grant: the capability check runs again. */
    private val onForbidden: () -> Unit,
    /** The device with this id left the quorum, so the alarm may have armed. */
    private val onRemoved: (String) -> Unit,
) {
    private val state = MutableStateFlow<HestiaAlarmDevicesUi?>(null)

    /** Null while the screen is closed. */
    val ui = state.asStateFlow()

    private var generation = 0L
    private var loadRevision = 0L
    private var session: HestiaSession? = null
    private var load: Job? = null

    fun open() {
        val access = currentAccess()?.takeIf { it.canControl } ?: return
        if (state.value != null && session === access.session) return
        generation++
        session = access.session
        state.value = HestiaAlarmDevicesUi()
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

    /** Applies a published capability change. */
    fun bind() {
        stillAllowed()
    }

    /** A pull, or Try again. */
    fun refresh() {
        if (!stillAllowed()) return
        state.value = state.value?.copy(nowArmed = false, failure = null)
        reload()
    }

    /** A tap on Remove. Nothing is sent until [confirmRemoval]. */
    fun requestRemoval(deviceId: String) {
        val current = state.value ?: return
        if (current.removing != null) return
        val device = current.devices?.firstOrNull { it.id == deviceId } ?: return
        state.value = current.copy(pendingRemoval = device)
    }

    fun cancelRemoval() {
        state.value = state.value?.copy(pendingRemoval = null)
    }

    /** Sends the confirmed removal once: a second tap finds nothing pending. */
    fun confirmRemoval() {
        if (!stillAllowed()) return
        val current = state.value ?: return
        val device = current.pendingRemoval ?: return
        val held = session ?: return
        if (current.removing != null) return
        val ticket = generation
        state.value = current.copy(pendingRemoval = null, removing = device.id, nowArmed = false, failure = null)
        scope.launch {
            val reply = api.unenroll(held, device.id)
            // The removal stands even if this screen closed meanwhile, but it means nothing to another login.
            if (reply is AlarmDevicesReply.Done && currentAccess()?.session === held) onRemoved(device.id)
            if (ticket != generation || !stillAllowed()) return@launch
            val settled = state.value?.copy(removing = null) ?: return@launch
            when {
                reply is AlarmDevicesReply.Done -> {
                    state.value = settled.copy(nowArmed = reply.value.effectiveArmed)
                    reload()
                }
                reply is AlarmDevicesReply.Refused && reply.reason == AlarmDevicesRefusal.Missing -> {
                    // Somebody else removed it first: show hestia's current list.
                    state.value = settled
                    reload()
                }
                reply is AlarmDevicesReply.Refused -> {
                    state.value = settled
                    refuse(reply.reason, HestiaAlarmDevicesFailure.Remove)
                }
            }
        }
    }

    /** Reads the list. The newest read wins, so one that started before a removal cannot bring the device back. */
    private fun reload() {
        val current = state.value ?: return
        val held = session ?: return
        val ticket = generation
        val revision = ++loadRevision
        load?.cancel()
        state.value = current.copy(isLoading = true)
        load = scope.launch {
            val reply = api.list(held)
            if (ticket != generation || revision != loadRevision || !stillAllowed()) return@launch
            val settled = state.value?.copy(isLoading = false) ?: return@launch
            when (reply) {
                is AlarmDevicesReply.Done -> state.value = settled.copy(devices = reply.value)
                is AlarmDevicesReply.Refused -> {
                    state.value = settled
                    refuse(reply.reason, HestiaAlarmDevicesFailure.Load)
                }
            }
        }
    }

    /** Shows why hestia refused. [retryable] names the action for a failure that another try may get past. */
    private fun refuse(reason: AlarmDevicesRefusal, retryable: HestiaAlarmDevicesFailure) {
        if (reason == AlarmDevicesRefusal.Unauthorized) {
            onUnauthorized()
            return
        }
        val failure = when (reason) {
            AlarmDevicesRefusal.Unsupported -> HestiaAlarmDevicesFailure.Unsupported
            AlarmDevicesRefusal.Forbidden -> HestiaAlarmDevicesFailure.Forbidden
            AlarmDevicesRefusal.RateLimited -> HestiaAlarmDevicesFailure.RateLimited
            else -> retryable
        }
        state.value = state.value?.copy(failure = failure)
        if (reason == AlarmDevicesRefusal.Forbidden) onForbidden()
    }

    /**
     * Whether the open screen may still read and remove. Another login or lost alarm access closes it. Without
     * alarm.control it stays open to say so, with nothing left to act on.
     */
    private fun stillAllowed(): Boolean {
        if (state.value == null) return false
        val access = currentAccess()
        if (access == null || access.session !== session) {
            close()
            return false
        }
        if (access.canControl) return true
        generation++
        load?.cancel()
        load = null
        state.value = HestiaAlarmDevicesUi(failure = HestiaAlarmDevicesFailure.Forbidden)
        return false
    }
}
