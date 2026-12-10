package ie.klatt.vesta

import android.Manifest
import android.content.Context
import android.content.Intent
import android.icu.text.DateFormat
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Date

internal class HestiaAlarmActions(
    val onRefresh: () -> Unit,
    val onRequestMode: (AlarmMode) -> Unit,
    val onConfirmMode: () -> Unit,
    val onCancelMode: () -> Unit,
    val onAcknowledge: (String) -> Unit,
    val onLoadMore: () -> Unit,
    val onClose: () -> Unit,
) {
    companion object {
        fun of(store: HestiaAlarmStore) = HestiaAlarmActions(
            onRefresh = store::refresh,
            onRequestMode = store::requestMode,
            onConfirmMode = store::confirmPendingMode,
            onCancelMode = store::cancelPendingMode,
            onAcknowledge = store::acknowledge,
            onLoadMore = store::loadMore,
            onClose = store::close,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaAlarmScreen(state: HestiaAlarmUi, actions: HestiaAlarmActions) {
    BackHandler(onBack = actions.onClose)
    val locale = LocalLocale.current.platformLocale
    val format = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hestia_alarm_title)) },
                actions = {
                    TextButton(onClick = actions.onClose) { Text(stringResource(R.string.display_settings_done)) }
                },
            )
        },
    ) { insets ->
        PullToRefreshBox(
            isRefreshing = state.isLoading && state.status != null,
            onRefresh = actions.onRefresh,
            modifier = Modifier.fillMaxSize().padding(insets),
        ) {
            val status = state.status
            if (status == null) {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val failure = state.failure
                    if (state.isLoading || failure == null) {
                        CircularProgressIndicator()
                    } else {
                        AlarmNotice(failure.message)
                        if (failure != HestiaAlarmFailure.Unavailable) {
                            OutlinedButton(onClick = actions.onRefresh) { Text(stringResource(R.string.hestia_alarm_retry)) }
                        }
                    }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    state.failure?.let { failure -> item { AlarmNotice(failure.message, Modifier.padding(16.dp)) } }
                    item { AlarmStatusSection(status) }
                    item { AlarmModeSection(state, actions.onRequestMode) }
                    item { AlarmHeading(R.string.hestia_alarm_events_heading) }
                    if (state.events.isEmpty()) {
                        item { Text(stringResource(R.string.hestia_alarm_events_empty), Modifier.padding(horizontal = 16.dp)) }
                    }
                    items(state.events, key = { it.id }) { event ->
                        AlarmEventRow(
                            event = event,
                            time = format.format(Date((event.occurredAt * 1_000).toLong())),
                            canAcknowledge = state.canControl && event.canAcknowledge,
                            acknowledging = event.id in state.acknowledging,
                            onAcknowledge = { actions.onAcknowledge(event.id) },
                        )
                        HorizontalDivider()
                    }
                    if (state.hasMoreEvents) {
                        item {
                            TextButton(
                                onClick = actions.onLoadMore,
                                enabled = !state.isLoadingMore,
                                modifier = Modifier.padding(8.dp),
                            ) { Text(stringResource(R.string.hestia_alarm_events_more)) }
                        }
                    }
                }
            }
        }
    }
    state.pendingConfirmation?.let { mode ->
        val armed = mode == AlarmMode.Armed
        AlertDialog(
            onDismissRequest = actions.onCancelMode,
            text = {
                Text(stringResource(if (armed) R.string.hestia_alarm_confirm_arm else R.string.hestia_alarm_confirm_disarm))
            },
            confirmButton = {
                TextButton(onClick = actions.onConfirmMode) {
                    Text(stringResource(if (armed) R.string.hestia_alarm_arm else R.string.hestia_alarm_disarm))
                }
            },
            dismissButton = {
                TextButton(onClick = actions.onCancelMode) { Text(stringResource(R.string.hestia_alarm_cancel)) }
            },
        )
    }
}

@Composable
private fun AlarmHeading(@StringRes title: Int) {
    Text(
        text = stringResource(title),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp).semantics { heading() },
    )
}

@Composable
private fun AlarmNotice(@StringRes message: Int, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(message),
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun AlarmStatusSection(status: AlarmStatus) {
    AlarmHeading(R.string.hestia_alarm_status_heading)
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(if (status.effectiveArmed) R.string.hestia_alarm_armed_now else R.string.hestia_alarm_disarmed_now),
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(stringResource(status.mode.label()))
        Text(stringResource(status.household.label()))
        status.members.forEach { member -> Text(stringResource(member.place.label(), member.username)) }
    }
}

@Composable
private fun AlarmModeSection(state: HestiaAlarmUi, onRequestMode: (AlarmMode) -> Unit) {
    AlarmHeading(R.string.hestia_alarm_mode_heading)
    if (!state.canControl) {
        Text(stringResource(R.string.hestia_alarm_read_only), Modifier.padding(horizontal = 16.dp))
    }
    Column(Modifier.selectableGroup()) {
        AlarmMode.selectable.forEach { mode ->
            val selected = state.status?.mode == mode
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = selected,
                        enabled = state.canControl && state.changingMode == null,
                        role = Role.RadioButton,
                        onClick = { onRequestMode(mode) },
                    )
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null, enabled = state.canControl && state.changingMode == null)
                Text(stringResource(mode.label()), Modifier.padding(start = 12.dp))
                if (state.changingMode == mode) {
                    CircularProgressIndicator(Modifier.padding(start = 12.dp).padding(2.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
}

@Composable
private fun AlarmEventRow(
    event: AlarmEvent,
    time: String,
    canAcknowledge: Boolean,
    acknowledging: Boolean,
    onAcknowledge: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(stringResource(event.kind.label())) },
        supportingContent = {
            val parts = listOfNotNull(
                time,
                event.state.label()?.let { stringResource(it) },
                if (event.isAcknowledged) stringResource(R.string.hestia_alarm_event_acknowledged) else null,
            )
            Text(parts.joinToString(" · "))
        },
        trailingContent = if (canAcknowledge) {
            {
                Box {
                    TextButton(onClick = onAcknowledge, enabled = !acknowledging) {
                        Text(stringResource(R.string.hestia_alarm_ack))
                    }
                }
            }
        } else {
            null
        },
    )
}

/** **Alarm notifications** in Settings' Away alarm section; hidden without FCM or alarm.view. */
@Composable
internal fun HestiaAlarmNotificationsRow(push: AlarmPushCoordinator, showHeading: Boolean) {
    val ui by push.ui.collectAsState()
    if (!ui.visible) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        push.onPermissionResult(granted)
    }
    LaunchedEffect(ui.requestPermission) {
        if (ui.requestPermission) {
            push.onPermissionLaunchStarted()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    if (showHeading) {
        Text(
            text = stringResource(R.string.hestia_alarm_section_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
        )
    }
    ListItem(
        supportingContent = { Text(stringResource(R.string.hestia_alarm_notifications_summary)) },
        trailingContent = { Switch(checked = ui.enabled, onCheckedChange = null, enabled = !ui.busy) },
        modifier = Modifier.toggleable(
            value = ui.enabled,
            enabled = !ui.busy,
            role = Role.Switch,
            onValueChange = push::setEnabled,
        ),
    ) { Text(stringResource(R.string.hestia_alarm_notifications)) }
    ui.notice?.let { notice ->
        Text(
            text = stringResource(notice.message),
            modifier = Modifier.padding(horizontal = 24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (notice == AlarmPushNotice.PermissionDenied) {
            TextButton(onClick = { context.openNotificationSettings() }, modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(R.string.hestia_alarm_notifications_settings))
            }
        }
    }
}

private fun Context.openNotificationSettings() {
    startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

@StringRes
internal fun AlarmMode.label(): Int = when (this) {
    AlarmMode.Auto -> R.string.hestia_alarm_mode_auto
    AlarmMode.Armed -> R.string.hestia_alarm_mode_armed
    AlarmMode.Disarmed -> R.string.hestia_alarm_mode_disarmed
    AlarmMode.Unknown -> R.string.hestia_alarm_mode_unknown
}

@StringRes
internal fun AlarmHousehold.label(): Int = when (this) {
    AlarmHousehold.Empty -> R.string.hestia_alarm_household_empty
    AlarmHousehold.Occupied -> R.string.hestia_alarm_household_occupied
    AlarmHousehold.Unknown -> R.string.hestia_alarm_household_unknown
}

@StringRes
internal fun AlarmMemberPlace.label(): Int = when (this) {
    AlarmMemberPlace.Home -> R.string.hestia_alarm_member_home
    AlarmMemberPlace.Away -> R.string.hestia_alarm_member_away
    AlarmMemberPlace.Unknown -> R.string.hestia_alarm_member_unknown
}

@StringRes
internal fun AlarmEventKind.label(): Int = when (this) {
    AlarmEventKind.Door -> R.string.hestia_alarm_event_door
    AlarmEventKind.Motion -> R.string.hestia_alarm_event_motion
    AlarmEventKind.Unknown -> R.string.hestia_alarm_event_other
}

@StringRes
internal fun AlarmEventState.label(): Int? = when (this) {
    AlarmEventState.Pending -> R.string.hestia_alarm_event_pending
    AlarmEventState.Fired -> R.string.hestia_alarm_event_fired
    AlarmEventState.Cancelled -> R.string.hestia_alarm_event_cancelled
    AlarmEventState.Unknown -> null
}
