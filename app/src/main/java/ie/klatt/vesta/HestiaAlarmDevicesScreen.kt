package ie.klatt.vesta

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal class HestiaAlarmDevicesActions(
    val onRefresh: () -> Unit,
    val onRequestRemoval: (String) -> Unit,
    val onConfirmRemoval: () -> Unit,
    val onCancelRemoval: () -> Unit,
    val onClose: () -> Unit,
) {
    companion object {
        fun of(store: HestiaAlarmDevicesStore) = HestiaAlarmDevicesActions(
            onRefresh = store::refresh,
            onRequestRemoval = store::requestRemoval,
            onConfirmRemoval = store::confirmRemoval,
            onCancelRemoval = store::cancelRemoval,
            onClose = store::close,
        )
    }
}

/** The devices enrolled for alarm presence. The back arrow and Back return to the alarm screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaAlarmDevicesScreen(state: HestiaAlarmDevicesUi, actions: HestiaAlarmDevicesActions) {
    BackHandler(onBack = actions.onClose)
    val time = rememberAlarmTimeFormat()
    val date = rememberAlarmDateFormat()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { HestiaTitle(stringResource(R.string.hestia_alarm_devices_title), MaterialTheme.typography.titleLarge) },
                navigationIcon = { HestiaBackButton(actions.onClose) },
            )
        },
    ) { insets ->
        PullToRefreshBox(
            isRefreshing = state.isLoading && state.devices != null,
            onRefresh = actions.onRefresh,
            modifier = Modifier.fillMaxSize().padding(insets),
        ) {
            val devices = state.devices
            val failure = state.failure
            if (devices == null && failure == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else Column(Modifier.fillMaxSize()) {
                // Above the list, not in it: a refused removal further down must not go unseen.
                if (state.nowArmed) {
                    HestiaNotice(
                        R.string.hestia_alarm_devices_armed,
                        Modifier.padding(16.dp),
                        icon = R.drawable.ic_alarm_armed,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                failure?.let { HestiaNotice(it.message, Modifier.padding(16.dp)) }
                if (devices == null) {
                    if (state.canRetry) {
                        OutlinedButton(onClick = actions.onRefresh, modifier = Modifier.padding(horizontal = 16.dp)) {
                            Text(stringResource(R.string.hestia_alarm_retry))
                        }
                    }
                } else LazyColumn(Modifier.fillMaxSize()) {
                    if (devices.isEmpty()) {
                        item { Text(stringResource(R.string.hestia_alarm_devices_empty), Modifier.padding(16.dp)) }
                    }
                    items(devices, key = { it.id }) { device ->
                        AlarmDeviceRow(
                            device = device,
                            lastSeen = device.lastSeenAt?.let(time),
                            pairingEnd = device.pairingEndsAt?.let(date),
                            canRemove = state.removing == null,
                            onRemove = { actions.onRequestRemoval(device.id) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
    state.pendingRemoval?.let { device ->
        AlertDialog(
            onDismissRequest = actions.onCancelRemoval,
            title = { Text(stringResource(R.string.hestia_alarm_devices_remove_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(device.title)
                    Text(stringResource(R.string.hestia_alarm_devices_remove_confirm))
                }
            },
            confirmButton = {
                HestiaTextButton(
                    onClick = actions.onConfirmRemoval,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.hestia_alarm_devices_remove))
                }
            },
            dismissButton = {
                HestiaTextButton(onClick = actions.onCancelRemoval) { Text(stringResource(R.string.hestia_alarm_cancel)) }
            },
        )
    }
}

@Composable
private fun AlarmDeviceRow(
    device: AlarmDevice,
    lastSeen: String?,
    pairingEnd: String?,
    canRemove: Boolean,
    onRemove: () -> Unit,
) {
    val remove: @Composable () -> Unit = {
        OutlinedButton(
            onClick = onRemove,
            enabled = canRemove,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            Text(stringResource(R.string.hestia_alarm_devices_remove))
        }
    }
    val below = isTextVeryLarge()
    ListItem(
        supportingContent = {
            Column {
                if (device.owner.isNotEmpty()) Text(device.owner)
                Text(stringResource(device.place.label()))
                if (lastSeen != null) Text(stringResource(R.string.hestia_alarm_devices_last_seen, lastSeen))
                if (pairingEnd != null) Text(stringResource(R.string.hestia_alarm_devices_pairing_end, pairingEnd))
                if (device.needsNewPairing) {
                    Text(stringResource(R.string.hestia_alarm_devices_pair_again), color = MaterialTheme.colorScheme.accentText)
                }
                if (below) remove()
            }
        },
        trailingContent = remove.takeUnless { below },
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(device.title)
            if (device.silent) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Text(
                        stringResource(R.string.hestia_alarm_devices_silent),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@StringRes
internal fun AlarmDevicePlace.label(): Int = when (this) {
    AlarmDevicePlace.Home -> R.string.hestia_alarm_presence_home
    AlarmDevicePlace.Away -> R.string.hestia_alarm_presence_away
    AlarmDevicePlace.NotReported -> R.string.hestia_alarm_devices_not_reported
    AlarmDevicePlace.Unknown -> R.string.hestia_alarm_presence_unknown
}
