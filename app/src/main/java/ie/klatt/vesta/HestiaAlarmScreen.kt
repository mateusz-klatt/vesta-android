package ie.klatt.vesta

import android.Manifest
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal class HestiaAlarmActions(
    val onRefresh: () -> Unit,
    val onRequestMode: (AlarmMode) -> Unit,
    val onConfirmMode: () -> Unit,
    val onCancelMode: () -> Unit,
    val onAcknowledge: (String) -> Unit,
    val onLoadMore: () -> Unit,
    val onClose: () -> Unit,
    val onOpenDevices: () -> Unit = {},
    val onRefusalsSeen: (Set<String>) -> Unit = {},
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
            onOpenDevices = store.devices::open,
            onRefusalsSeen = store::refusalsSeen,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaAlarmScreen(
    state: HestiaAlarmUi,
    actions: HestiaAlarmActions,
    list: LazyListState = rememberLazyListState(),
) {
    BackHandler(onBack = actions.onClose)
    val time = rememberAlarmTimeFormat()
    ShowRefusedEvents(state, list, actions.onRefusalsSeen)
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
            val failure = state.failure
            if (status == null && (state.isLoading || failure == null)) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else if (status == null) {
                Column(Modifier.fillMaxWidth()) {
                    failure?.let { HestiaNotice(it.message, Modifier.padding(16.dp)) }
                    if (failure != HestiaAlarmFailure.Unavailable) {
                        OutlinedButton(onClick = actions.onRefresh, modifier = Modifier.padding(horizontal = 16.dp)) {
                            Text(stringResource(R.string.hestia_alarm_retry))
                        }
                    }
                    if (state.canControl) AlarmDevicesLink(actions.onOpenDevices)
                }
            } else Column(Modifier.fillMaxSize()) {
                // Above the list, so it is seen from any row. A refused change is shown at its own control instead.
                failure?.takeIf { state.modeFailure == null }?.let { HestiaNotice(it.message, Modifier.padding(16.dp)) }
                LazyColumn(Modifier.fillMaxSize(), list) {
                    item { AlarmStatusSection(status) }
                    item { AlarmModeSection(state, actions.onRequestMode) }
                    if (status.members.isNotEmpty()) item { AlarmMembersSection(status.members) }
                    if (state.canControl) item { AlarmDevicesLink(actions.onOpenDevices) }
                    item { AlarmHeading(R.string.hestia_alarm_events_heading) }
                    if (state.events.isEmpty()) {
                        item { Text(stringResource(R.string.hestia_alarm_events_empty), Modifier.padding(horizontal = 16.dp)) }
                    }
                    items(state.events, key = { it.id }) { event ->
                        AlarmEventRow(
                            event = event,
                            time = time(event.occurredAt),
                            canAcknowledge = state.canControl && event.canAcknowledge,
                            acknowledging = event.id in state.acknowledging,
                            failure = state.notAcknowledged[event.id],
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
                TextButton(
                    onClick = actions.onConfirmMode,
                    colors = if (armed) {
                        ButtonDefaults.textButtonColors()
                    } else {
                        ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    },
                ) {
                    Text(stringResource(if (armed) R.string.hestia_alarm_arm else R.string.hestia_alarm_disarm))
                }
            },
            dismissButton = {
                TextButton(onClick = actions.onCancelMode) { Text(stringResource(R.string.hestia_alarm_cancel)) }
            },
        )
    }
}

/**
 * Scrolls once to an event whose acknowledgement has just failed. Its message makes the row taller, so at the bottom
 * of the screen it would appear below the edge, and the user may have scrolled on before the answer came. A refusal
 * that arrives while this screen is not shown waits for it.
 */
@Composable
private fun ShowRefusedEvents(state: HestiaAlarmUi, list: LazyListState, onSeen: (Set<String>) -> Unit) {
    val current by rememberUpdatedState(state)
    LaunchedEffect(list) {
        snapshotFlow { current.unseenRefusals }.collect { unseen ->
            val event = unseen.lastOrNull() ?: return@collect
            // The taller row is measured by the second frame.
            repeat(2) { withFrameNanos {} }
            onSeen(unseen)
            // Its own job: a drag cancels this scroll, and the next refusal still gets one.
            launch { list.reveal(event, current) }
        }
    }
}

private suspend fun LazyListState.reveal(event: String, state: HestiaAlarmUi) {
    val row = layoutInfo.visibleItemsInfo.firstOrNull { it.key == event }
    if (row == null) {
        val after = if (state.hasMoreEvents) 1 else 0
        val first = layoutInfo.totalItemsCount - after - state.events.size
        val index = state.events.indexOfFirst { it.id == event }
        if (index >= 0) animateScrollToItem(first + index)
    } else {
        val below = row.offset + row.size - layoutInfo.viewportEndOffset
        val above = row.offset - layoutInfo.viewportStartOffset
        if (below > 0) animateScrollBy(below.toFloat()) else if (above < 0) animateScrollBy(above.toFloat())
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
private fun AlarmStatusSection(status: AlarmStatus) {
    HestiaCard(Modifier.padding(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(if (status.effectiveArmed) R.drawable.ic_alarm_armed else R.drawable.ic_alarm_disarmed),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                stringResource(if (status.effectiveArmed) R.string.hestia_alarm_armed_now else R.string.hestia_alarm_disarmed_now),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        Text(stringResource(status.household.label()), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AlarmMembersSection(members: List<AlarmMember>) {
    AlarmHeading(R.string.hestia_alarm_household_heading)
    members.forEach { member ->
        ListItem(
            headlineContent = { Text(member.username) },
            trailingContent = { Text(stringResource(member.place.label())) },
        )
    }
}

@Composable
private fun AlarmModeSection(state: HestiaAlarmUi, onRequestMode: (AlarmMode) -> Unit) {
    AlarmHeading(R.string.hestia_alarm_mode_heading)
    val enabled = state.canControl && state.changingMode == null
    val modes = AlarmMode.selectable
    // As iOS: a segmented picker; arming and disarming ask for confirmation in the store.
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        modes.forEachIndexed { index, mode ->
            SegmentedButton(
                selected = state.status?.mode == mode,
                onClick = { onRequestMode(mode) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                icon = {},
            ) { Text(stringResource(mode.label()), maxLines = 1) }
        }
    }
    state.modeFailure?.let { HestiaNotice(it.message, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
    if (state.status?.mode == AlarmMode.Unknown) {
        Text(stringResource(R.string.hestia_alarm_mode_unknown), Modifier.padding(horizontal = 16.dp))
    }
    if (!state.canControl) {
        Text(
            stringResource(R.string.hestia_alarm_read_only),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}

@Composable
private fun AlarmEventRow(
    event: AlarmEvent,
    time: String,
    canAcknowledge: Boolean,
    acknowledging: Boolean,
    failure: HestiaAlarmFailure?,
    onAcknowledge: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(stringResource(event.kind.label())) },
        supportingContent = {
            Column {
                Text("${stringResource(event.state.label())} · $time")
                failure?.let { HestiaNotice(it.message, Modifier.padding(top = 4.dp)) }
            }
        },
        trailingContent = when {
            event.isAcknowledged -> {
                { Text(stringResource(R.string.hestia_alarm_event_acknowledged), style = MaterialTheme.typography.bodySmall) }
            }
            canAcknowledge -> {
                {
                    OutlinedButton(onClick = onAcknowledge, enabled = !acknowledging) {
                        Text(stringResource(R.string.hestia_alarm_ack))
                    }
                }
            }
            else -> null
        },
    )
}

/** **Alarm notifications** in Settings' Away alarm section; hidden without FCM or alarm access. */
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
    AlarmMemberPlace.Home -> R.string.hestia_alarm_presence_home
    AlarmMemberPlace.Away -> R.string.hestia_alarm_presence_away
    AlarmMemberPlace.Unknown -> R.string.hestia_alarm_presence_unknown
}

@StringRes
internal fun AlarmEventKind.label(): Int = when (this) {
    AlarmEventKind.Door -> R.string.hestia_alarm_event_door
    AlarmEventKind.Motion -> R.string.hestia_alarm_event_motion
    AlarmEventKind.Unknown -> R.string.hestia_alarm_event_other
}

@StringRes
internal fun AlarmEventState.label(): Int = when (this) {
    AlarmEventState.Pending -> R.string.hestia_alarm_event_pending
    AlarmEventState.Fired -> R.string.hestia_alarm_event_fired
    AlarmEventState.Cancelled -> R.string.hestia_alarm_event_cancelled
    AlarmEventState.Unknown -> R.string.hestia_alarm_event_unknown
}

@Composable
private fun AlarmDevicesLink(onOpen: () -> Unit) {
    ListItem(
        trailingContent = { HestiaChevron() },
        modifier = Modifier.clickable(role = Role.Button, onClick = onOpen),
    ) { Text(stringResource(R.string.hestia_alarm_devices_title)) }
}
