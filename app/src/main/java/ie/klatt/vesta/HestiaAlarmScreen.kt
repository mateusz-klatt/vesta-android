package ie.klatt.vesta

import android.Manifest
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal class HestiaAlarmActions(
    val onRefresh: () -> Unit,
    val onRequestMode: (AlarmMode) -> Unit,
    val onConfirmMode: () -> Unit,
    val onCancelMode: () -> Unit,
    val onAcknowledge: (String) -> Unit,
    val onRequestAcknowledgeAll: () -> Unit = {},
    val onConfirmAcknowledgeAll: () -> Unit = {},
    val onCancelAcknowledgeAll: () -> Unit = {},
    val onLoadMore: () -> Unit,
    val onClose: () -> Unit,
    val onOpenDevices: () -> Unit = {},
    val onRequestLeaveOut: (AlarmLeaveOut) -> Unit = {},
    val onConfirmLeaveOut: () -> Unit = {},
    val onCancelLeaveOut: () -> Unit = {},
) {
    companion object {
        fun of(store: HestiaAlarmStore) = HestiaAlarmActions(
            onRefresh = store::refresh,
            onRequestMode = store::requestMode,
            onConfirmMode = store::confirmPendingMode,
            onCancelMode = store::cancelPendingMode,
            onAcknowledge = store::acknowledge,
            onRequestAcknowledgeAll = store::requestAcknowledgeAll,
            onConfirmAcknowledgeAll = store::confirmAcknowledgeAll,
            onCancelAcknowledgeAll = store::cancelAcknowledgeAll,
            onLoadMore = store::loadMore,
            onClose = store::close,
            onOpenDevices = store.devices::open,
            onRequestLeaveOut = store::requestLeaveOut,
            onConfirmLeaveOut = store::confirmLeaveOut,
            onCancelLeaveOut = store::cancelLeaveOut,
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
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hestia_alarm_title)) },
                actions = {
                    HestiaTextButton(onClick = actions.onClose) { Text(stringResource(R.string.display_settings_done)) }
                },
            )
        },
    ) { insets ->
        PullToRefreshBox(
            isRefreshing = state.isLoading && state.status != null,
            onRefresh = actions.onRefresh,
            modifier = Modifier.fillMaxSize().padding(insets),
        ) {
            Column(Modifier.fillMaxSize()) {
                val status = state.status
                val failure = state.failure
                failure?.takeIf { if (status == null) !state.isLoading else state.modeFailure == null }
                    ?.let { HestiaNotice(it.message, Modifier.padding(16.dp)) }
                state.notAcknowledged.entries.lastOrNull()?.let { (id, refused) ->
                    key(id) { HestiaNotice(refused.message, Modifier.padding(16.dp)) }
                }
                state.ackAllNotice?.let { notice ->
                    key(notice) { HestiaNotice(notice.text(), Modifier.padding(16.dp)) }
                }
                if (status == null && (state.isLoading || failure == null)) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else if (status == null) {
                    if (failure != HestiaAlarmFailure.Unavailable) {
                        OutlinedButton(onClick = actions.onRefresh, modifier = Modifier.padding(horizontal = 16.dp)) {
                            Text(stringResource(R.string.hestia_alarm_retry))
                        }
                    }
                    if (state.canManageDevices) AlarmDevicesLink(actions.onOpenDevices)
                } else {
                    LazyColumn(Modifier.fillMaxSize(), list) {
                        item { AlarmStatusSection(status) }
                        item { AlarmModeSection(state, actions.onRequestMode) }
                        if (status.members.isNotEmpty()) item { AlarmMembersSection(status.members) }
                        if (status.uncountedInAuto.isNotEmpty()) item { AlarmUncountedSection(state, status, actions.onRequestLeaveOut) }
                        if (state.canManageDevices) item { AlarmDevicesLink(actions.onOpenDevices) }
                        item {
                            AlarmEventsHeading(
                                showAckAll = state.canAcknowledgeAll,
                                acknowledgingAll = state.acknowledgingAll,
                                onAcknowledgeAll = actions.onRequestAcknowledgeAll,
                            )
                        }
                        if (state.events.isEmpty()) {
                            item { Text(stringResource(R.string.hestia_alarm_events_empty), Modifier.padding(horizontal = 16.dp)) }
                        }
                        itemsIndexed(state.events, key = { _, event -> event.id }) { index, event ->
                            if (index > 0) AlarmRowDivider()
                            AlarmEventRow(
                                event = event,
                                time = time(event.occurredAt),
                                canAcknowledge = state.canControl && event.canAcknowledge,
                                acknowledging = event.id in state.acknowledging,
                                failure = state.notAcknowledged[event.id],
                                onAcknowledge = { actions.onAcknowledge(event.id) },
                            )
                        }
                        if (state.hasMoreEvents) {
                            item {
                                AlarmRowDivider()
                                HestiaTextButton(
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
    }
    state.pendingConfirmation?.let { mode ->
        val armed = mode == AlarmMode.Armed
        AlertDialog(
            onDismissRequest = actions.onCancelMode,
            title = {
                Text(stringResource(if (armed) R.string.hestia_alarm_confirm_arm else R.string.hestia_alarm_confirm_disarm))
            },
            confirmButton = {
                HestiaTextButton(
                    onClick = actions.onConfirmMode,
                    colors = if (armed) {
                        ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.accentText)
                    } else {
                        ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    },
                ) {
                    Text(stringResource(if (armed) R.string.hestia_alarm_arm else R.string.hestia_alarm_disarm))
                }
            },
            dismissButton = {
                HestiaTextButton(onClick = actions.onCancelMode) { Text(stringResource(R.string.hestia_alarm_cancel)) }
            },
        )
    }
    state.pendingLeaveOut?.let { choice ->
        AlertDialog(
            onDismissRequest = actions.onCancelLeaveOut,
            title = { Text(stringResource(choice.title(), choice.username)) },
            text = { Text(stringResource(choice.message())) },
            confirmButton = {
                HestiaTextButton(onClick = actions.onConfirmLeaveOut) { Text(stringResource(choice.label())) }
            },
            dismissButton = {
                HestiaTextButton(onClick = actions.onCancelLeaveOut) { Text(stringResource(R.string.hestia_alarm_cancel)) }
            },
        )
    }
    if (state.pendingAckAll != null) {
        AlertDialog(
            onDismissRequest = actions.onCancelAcknowledgeAll,
            title = { Text(stringResource(R.string.hestia_alarm_ack_all)) },
            text = { Text(stringResource(R.string.hestia_alarm_confirm_ack_all)) },
            confirmButton = {
                HestiaTextButton(onClick = actions.onConfirmAcknowledgeAll) {
                    Text(stringResource(R.string.hestia_alarm_ack_all))
                }
            },
            dismissButton = {
                HestiaTextButton(onClick = actions.onCancelAcknowledgeAll) {
                    Text(stringResource(R.string.hestia_alarm_cancel))
                }
            },
        )
    }
}

@Composable
private fun HestiaAlarmAckAllNotice.text(): String = when (this) {
    is HestiaAlarmAckAllNotice.RateLimited -> {
        val seconds = retryAfterSeconds
        if (seconds != null && seconds > 0) {
            pluralStringResource(R.plurals.hestia_alarm_ack_all_rate_limited_seconds, seconds, seconds)
        } else {
            stringResource(R.string.hestia_alarm_rate_limited)
        }
    }
    HestiaAlarmAckAllNotice.ListChanged -> stringResource(R.string.hestia_alarm_ack_all_list_changed)
    HestiaAlarmAckAllNotice.Refused -> stringResource(R.string.hestia_alarm_refused)
    HestiaAlarmAckAllNotice.Failed -> stringResource(R.string.hestia_alarm_ack_all_failed)
}

@Composable
private fun AlarmEventsHeading(
    showAckAll: Boolean,
    acknowledgingAll: Boolean,
    onAcknowledgeAll: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.hestia_alarm_events_heading),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (showAckAll) {
            OutlinedButton(onClick = onAcknowledgeAll, enabled = !acknowledgingAll) {
                Text(stringResource(R.string.hestia_alarm_ack_all))
            }
        }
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

/** The line between two rows of a list, as iOS draws it: inset like the text, and none after the last row. */
@Composable
internal fun AlarmRowDivider() {
    HorizontalDivider(Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp))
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
        status.idleReason?.let {
            Text(
                stringResource(it.label()),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun AlarmMembersSection(members: List<AlarmMember>) {
    AlarmHeading(R.string.hestia_alarm_household_heading)
    members.forEachIndexed { index, member ->
        if (index > 0) AlarmRowDivider()
        ListItem(
            headlineContent = { Text(member.username) },
            trailingContent = { Text(stringResource(member.place.label())) },
        )
    }
}

/** The sentences are long, so the button stands below them. */
@Composable
private fun AlarmUncountedSection(state: HestiaAlarmUi, status: AlarmStatus, onRequest: (AlarmLeaveOut) -> Unit) {
    AlarmHeading(R.string.hestia_alarm_uncounted_heading)
    status.uncountedInAuto.forEachIndexed { index, member ->
        if (index > 0) AlarmRowDivider()
        ListItem(
            headlineContent = { Text(member.username) },
            supportingContent = {
                Column {
                    Text(stringResource(member.status.label(status.isNobodyCounted)))
                    state.leaveOutChoice(member)?.let { choice ->
                        OutlinedButton(
                            onClick = { onRequest(choice) },
                            enabled = state.changingMember == null,
                            modifier = Modifier.padding(top = 8.dp),
                        ) { Text(stringResource(choice.label())) }
                    }
                }
            },
        )
    }
    // Choosing Automatic while it is on ends no hold, so say what does.
    if (status.canStartAfresh) {
        Text(
            stringResource(R.string.hestia_alarm_uncounted_start_afresh),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun AlarmModeSection(state: HestiaAlarmUi, onRequestMode: (AlarmMode) -> Unit) {
    AlarmHeading(R.string.hestia_alarm_mode_heading)
    val enabled = state.canControl && state.changingMode == null
    // As iOS: a segmented picker; arming and disarming ask for confirmation in the store.
    HestiaChoice(AlarmMode.selectable, state.status?.mode, enabled, onRequestMode, Modifier.padding(horizontal = 16.dp)) {
        stringResource(it.label())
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
    val action: (@Composable () -> Unit)? = when {
        event.isAcknowledged -> {
            { Text(stringResource(R.string.hestia_alarm_event_acknowledged), style = MaterialTheme.typography.bodySmall) }
        }
        canAcknowledge -> {
            {
                OutlinedButton(onClick = onAcknowledge, enabled = !acknowledging) { Text(stringResource(R.string.hestia_alarm_ack)) }
            }
        }
        else -> null
    }
    val below = isTextVeryLarge()
    ListItem(
        headlineContent = { Text(stringResource(event.kind.label())) },
        supportingContent = {
            Column {
                Text("${stringResource(event.state.label())} · $time")
                failure?.let {
                    Text(
                        stringResource(it.message),
                        modifier = Modifier.padding(top = 4.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (below) action?.invoke()
            }
        },
        trailingContent = action.takeUnless { below },
    )
}

/** **Alarm notifications** in Settings' Away alarm section; hidden without alarm access. A build without FCM says so. */
@Composable
internal fun HestiaAlarmNotificationsRow(push: AlarmPushCoordinator, showHeading: Boolean) {
    val ui by push.ui.collectAsState()
    if (!ui.visible && !ui.missingFromBuild) return
    if (showHeading) {
        Text(
            text = stringResource(R.string.hestia_alarm_section_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
        )
    }
    if (ui.missingFromBuild) {
        Text(
            text = stringResource(R.string.hestia_alarm_notifications_not_in_build),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        return
    }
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
            HestiaTextButton(onClick = { context.openNotificationSettings() }, modifier = Modifier.padding(horizontal = 16.dp)) {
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
internal fun AlarmIdleReason.label(): Int = when (this) {
    AlarmIdleReason.NoDevice -> R.string.hestia_alarm_idle_no_device
    AlarmIdleReason.SilentDevices -> R.string.hestia_alarm_idle_silent_devices
    AlarmIdleReason.LocationUnknown -> R.string.hestia_alarm_idle_location_unknown
    AlarmIdleReason.MemberNotCounted -> R.string.hestia_alarm_idle_member_not_counted
    AlarmIdleReason.Unknown -> R.string.hestia_alarm_idle_other
}

/** What it means that Auto doesn't count a member. With nobody counted the reasons don't matter. */
@StringRes
internal fun AlarmUncountedStatus.label(nobodyCounted: Boolean): Int =
    when (if (nobodyCounted) AlarmUncountedStatus.Unknown else this) {
        AlarmUncountedStatus.Missing -> R.string.hestia_alarm_uncounted_missing
        AlarmUncountedStatus.Held -> R.string.hestia_alarm_uncounted_held
        AlarmUncountedStatus.LeftOut -> R.string.hestia_alarm_uncounted_left_out
        AlarmUncountedStatus.NeverCounted -> R.string.hestia_alarm_uncounted_never
        AlarmUncountedStatus.Unknown -> R.string.hestia_alarm_uncounted_other
    }

@StringRes
internal fun AlarmLeaveOut.label(): Int = if (leftOut) R.string.hestia_alarm_leave_out else R.string.hestia_alarm_leave_out_undo

@StringRes
internal fun AlarmLeaveOut.title(): Int =
    if (leftOut) R.string.hestia_alarm_leave_out_title else R.string.hestia_alarm_leave_out_undo_title

/** Either choice can change at once whether the alarm is armed. */
@StringRes
internal fun AlarmLeaveOut.message(): Int =
    if (leftOut) R.string.hestia_alarm_leave_out_message else R.string.hestia_alarm_leave_out_undo_message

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
