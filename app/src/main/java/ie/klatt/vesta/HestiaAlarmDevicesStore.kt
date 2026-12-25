package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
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
 * screen for an account that may control the alarm. It reads on open, when asked and along with the open alarm's live
 * updates, and removes one device at a time.
 *
 * Every request captures the session before it suspends. A reply for a closed screen, another
 * login or a withdrawn grant changes nothing.
 */
@MainThread
internal class HestiaAlarmDevicesStore(
    private val scope: CoroutineScope,
    private val api: HestiaAlarmDevicesApi,
    /** The access of the open alarm screen, or null once there is none. */
    private val currentAccess: () -> HestiaAlarmAccess?,
    /** hestia refused this session: both screens close and the login expires. */
    private val onUnauthorized: (HestiaSession) -> Unit,
    /** hestia refused the grant: the capability check runs again. */
    private val onForbidden: () -> Unit,
    /** The removal of the device with this id is about to be sent. The result runs once hestia confirms it. */
    private val onRemoving: (String) -> () -> Unit,
    /** A device left this login's quorum, so the alarm may have armed. */
    private val onRemoved: (HestiaSession) -> Unit,
) {
    private val state = MutableStateFlow<HestiaAlarmDevicesUi?>(null)

    /** Null while the screen is closed. */
    val ui = state.asStateFlow()

    private var loadRevision = 0L
    private var session: HestiaSession? = null
    private var reloadAfterAccessReturns = false
    private var removalFailed = false
    /** The removal in flight. It belongs to its login rather than to the screen, so reopening does not allow a second. */
    private var removal: Removal? = null

    fun open() {
        val access = currentAccess()?.takeIf { it.canManageDevices } ?: return
        if (state.value != null && session === access.session) return
        session = access.session
        removalFailed = false
        state.value = HestiaAlarmDevicesUi(removing = removing())
        reload()
    }

    /** The screen closed or the session changed: nothing loads or changes any more. */
    fun close() {
        session = null
        reloadAfterAccessReturns = false
        removalFailed = false
        state.value = null
    }

    /** Applies a published capability change. */
    fun bind() {
        if (reloadAfterAccessReturns) refresh() else stillAllowed()
    }

    /** A pull, or Try again. */
    fun refresh() {
        if (!stillAllowed()) return
        removalFailed = false
        state.value = state.value?.copy(nowArmed = false, failure = null)
        reload()
    }

    /** Reads the shown list again along with the alarm. Only an answer changes it, so a failed read leaves the rows. */
    fun refreshLive() {
        if (!stillAllowed()) return
        val current = state.value ?: return
        if (current.devices != null && !current.isLoading && current.removing == null) reload(quiet = true)
    }

    /** A tap on Remove. Nothing is sent until [confirmRemoval]. */
    fun requestRemoval(deviceId: String) {
        val current = state.value ?: return
        if (removing() != null) return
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
        if (removing() != null) return
        val mine = Removal(held, device.id)
        removal = mine
        val confirmed = onRemoving(device.id)
        removalFailed = false
        state.value = current.copy(pendingRemoval = null, removing = device.id, nowArmed = false, failure = null)
        scope.launch {
            val reply = api.unenroll(held, device.id)
            if (removal === mine) removal = null
            if (reply is AlarmDevicesReply.Done) {
                confirmed()
                onRemoved(held)
            }
            if (lostAccess(held, reply) || session !== held || !stillAllowed()) return@launch
            val settled = state.value?.copy(removing = null) ?: return@launch
            when {
                reply is AlarmDevicesReply.Done -> {
                    state.value = settled.without(device).copy(nowArmed = reply.value.effectiveArmed)
                    reload()
                }
                reply is AlarmDevicesReply.Refused && reply.reason == AlarmDevicesRefusal.Missing -> {
                    // Somebody else removed it first: show hestia's current list.
                    state.value = settled.without(device)
                    reload()
                }
                reply is AlarmDevicesReply.Refused -> {
                    state.value = settled
                    fail(reply.reason, HestiaAlarmDevicesFailure.Remove)
                }
            }
        }
    }

    private fun HestiaAlarmDevicesUi.without(device: AlarmDevice) = copy(devices = devices?.filterNot { it.id == device.id })

    /** Reads the list. The newest read wins, so one that started before a removal cannot bring the device back. */
    private fun reload(quiet: Boolean = false) {
        val current = state.value ?: return
        val held = session ?: return
        reloadAfterAccessReturns = false
        val revision = ++loadRevision
        if (!quiet) state.value = current.copy(isLoading = true)
        scope.launch {
            val reply = api.list(held)
            // Even a superseded read's refusal counts; only its rows do not.
            if (lostAccess(held, reply) || session !== held || revision != loadRevision || !stillAllowed()) return@launch
            val settled = state.value?.copy(isLoading = false) ?: return@launch
            when (reply) {
                is AlarmDevicesReply.Done -> state.value = settled.copy(
                    devices = reply.value,
                    failure = settled.failure.takeIf { removalFailed },
                )
                is AlarmDevicesReply.Refused -> {
                    if (quiet) return@launch
                    state.value = settled
                    fail(reply.reason, HestiaAlarmDevicesFailure.Load)
                }
            }
        }
    }

    /**
     * Acts on a refusal of the login or the grant, whichever request brought it: a refused login expires even after
     * the screen closed, and a refused grant clears the open one's rows.
     * @return whether [reply] was such a refusal.
     */
    private fun lostAccess(held: HestiaSession, reply: AlarmDevicesReply<*>): Boolean {
        when ((reply as? AlarmDevicesReply.Refused)?.reason) {
            AlarmDevicesRefusal.Unauthorized -> onUnauthorized(held)
            AlarmDevicesRefusal.Forbidden -> if (session === held) {
                forbid()
                onForbidden()
            }
            else -> return false
        }
        return true
    }

    /** Shows why a request failed. [retryable] names the action for a failure that another try may get past. */
    private fun fail(reason: AlarmDevicesRefusal, retryable: HestiaAlarmDevicesFailure) {
        val failure = when (reason) {
            AlarmDevicesRefusal.Unsupported -> HestiaAlarmDevicesFailure.Unsupported
            AlarmDevicesRefusal.RateLimited -> HestiaAlarmDevicesFailure.RateLimited
            else -> retryable
        }
        removalFailed = retryable == HestiaAlarmDevicesFailure.Remove
        state.value = state.value?.copy(failure = failure)
    }

    /**
     * Another login or lost viewing or user management access closes the screen. Losing alarm.control
     * clears the list and shows the refusal.
     */
    private fun stillAllowed(): Boolean {
        if (state.value == null) return false
        val access = currentAccess()
        if (access == null || access.session !== session || !access.canManageUsers) {
            close()
            return false
        }
        if (access.canControl) return true
        reloadAfterAccessReturns = true
        forbid()
        return false
    }

    /** Says that there is no access, with nothing left to see or act on. Only a read that starts after this brings rows back. */
    private fun forbid() {
        loadRevision++
        removalFailed = false
        state.value = HestiaAlarmDevicesUi(removing = removing(), failure = HestiaAlarmDevicesFailure.Forbidden)
    }

    /** The device a removal of this login is in flight for. */
    private fun removing(): String? = removal?.takeIf { it.session === session }?.deviceId

    private class Removal(val session: HestiaSession, val deviceId: String)
}
