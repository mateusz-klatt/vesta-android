package ie.klatt.vesta

import android.icu.text.DateFormat
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Date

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

/** The devices enrolled for alarm presence. Done and Back return to the alarm screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaAlarmDevicesScreen(state: HestiaAlarmDevicesUi, actions: HestiaAlarmDevicesActions) {
    BackHandler(onBack = actions.onClose)
    val locale = LocalLocale.current.platformLocale
    val format = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hestia_alarm_devices_title)) },
                actions = {
                    TextButton(onClick = actions.onClose) { Text(stringResource(R.string.display_settings_done)) }
                },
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
            if (devices == null) {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (failure == null) {
                        CircularProgressIndicator()
                    } else {
                        DevicesNotice(failure.message, MaterialTheme.colorScheme.error)
                        if (state.canRetry) {
                            OutlinedButton(onClick = actions.onRefresh) { Text(stringResource(R.string.hestia_alarm_retry)) }
                        }
                    }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    if (failure != null) {
                        item { DevicesNotice(failure.message, MaterialTheme.colorScheme.error, Modifier.padding(16.dp)) }
                    }
                    if (state.nowArmed) {
                        item { DevicesNotice(R.string.hestia_alarm_devices_armed, MaterialTheme.colorScheme.onSurface, Modifier.padding(16.dp)) }
                    }
                    if (devices.isEmpty()) {
                        item { Text(stringResource(R.string.hestia_alarm_devices_empty), Modifier.padding(16.dp)) }
                    }
                    items(devices, key = { it.id }) { device ->
                        AlarmDeviceRow(
                            device = device,
                            lastSeen = device.lastSeenAt?.let { format.format(Date((it * 1_000).toLong())) },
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
                TextButton(onClick = actions.onConfirmRemoval) {
                    Text(stringResource(R.string.hestia_alarm_devices_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = actions.onCancelRemoval) { Text(stringResource(R.string.hestia_alarm_cancel)) }
            },
        )
    }
}

@Composable
private fun DevicesNotice(@StringRes message: Int, color: Color, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(message),
        color = color,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun AlarmDeviceRow(device: AlarmDevice, lastSeen: String?, canRemove: Boolean, onRemove: () -> Unit) {
    ListItem(
        headlineContent = { Text(device.title) },
        supportingContent = {
            Column {
                if (device.owner.isNotEmpty()) Text(device.owner)
                Text(stringResource(device.place.label()))
                if (lastSeen != null) Text(stringResource(R.string.hestia_alarm_devices_last_seen, lastSeen))
                if (device.silent) {
                    Text(stringResource(R.string.hestia_alarm_devices_silent), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        trailingContent = {
            OutlinedButton(onClick = onRemove, enabled = canRemove) {
                Text(stringResource(R.string.hestia_alarm_devices_remove))
            }
        },
    )
}

@StringRes
internal fun AlarmDevicePlace.label(): Int = when (this) {
    AlarmDevicePlace.Home -> R.string.hestia_alarm_presence_home
    AlarmDevicePlace.Away -> R.string.hestia_alarm_presence_away
    AlarmDevicePlace.NotReported -> R.string.hestia_alarm_devices_not_reported
    AlarmDevicePlace.Unknown -> R.string.hestia_alarm_presence_unknown
}
