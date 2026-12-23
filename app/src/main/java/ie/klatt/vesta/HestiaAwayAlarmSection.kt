package ie.klatt.vesta

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun HestiaAwayAlarmSection(
    alarm: AlarmPresenceCoordinator,
    modifier: Modifier = Modifier,
    /** Opens device pairing, so an expired presence token can be replaced from here. */
    onPair: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val ui by alarm.ui.collectAsState()
    if (!ui.visible) return
    val fine = { context.hasLocation(Manifest.permission.ACCESS_FINE_LOCATION) }
    val background = { context.hasLocation(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
    val fineLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        alarm.onFineResult(fineLocationGranted(result), background())
    }
    val backgroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        alarm.onBackgroundResult(granted)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, alarm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) alarm.refreshPermissions(fine(), background())
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(ui.phase) {
        when (ui.phase) {
            AlarmPermissionPhase.RequestFine -> {
                alarm.onPermissionLaunchStarted()
                fineLauncher.launch(AlarmForegroundLocationPermissions)
            }
            AlarmPermissionPhase.RequestBackground -> {
                alarm.onPermissionLaunchStarted()
                backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            else -> Unit
        }
    }

    Text(
        text = stringResource(R.string.hestia_alarm_section_title),
        style = MaterialTheme.typography.titleMedium,
        modifier = modifier.padding(horizontal = 24.dp).semantics { heading() },
    )
    ListItem(
        supportingContent = { Text(stringResource(R.string.hestia_alarm_report_summary)) },
        trailingContent = { Switch(checked = ui.optedIn, onCheckedChange = null) },
        modifier = Modifier.toggleable(
            value = ui.optedIn,
            role = Role.Switch,
            onValueChange = { enabled -> alarm.onToggle(enabled, fine(), background()) },
        ),
    ) { Text(stringResource(R.string.hestia_alarm_report_away)) }
    // A phone that a manager removed too: setting home is one way to report again.
    if (ui.optedIn && fine() && background()) {
        HestiaTextButton(
            onClick = alarm::setHomeHere,
            enabled = !ui.savingHome,
            modifier = Modifier.padding(horizontal = 16.dp),
        ) { Text(stringResource(R.string.hestia_alarm_set_home)) }
    }
    if (ui.homeSaved) {
        Text(
            text = stringResource(R.string.hestia_alarm_home_saved),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
    if (ui.homeFailed) {
        Text(
            text = stringResource(R.string.hestia_alarm_home_unavailable),
            modifier = Modifier.padding(horizontal = 24.dp),
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (ui.homeUnwatched) {
        Text(
            text = stringResource(R.string.hestia_alarm_home_unwatched),
            modifier = Modifier.padding(horizontal = 24.dp),
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (ui.pairingUnreadable) {
        Text(
            text = stringResource(R.string.hestia_alarm_pairing_unreadable),
            modifier = Modifier.padding(horizontal = 24.dp),
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (ui.accuracyOff) {
        Text(
            text = stringResource(R.string.hestia_alarm_accuracy_off),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
    if (ui.locationSettings) {
        HestiaTextButton(
            onClick = { context.openDeviceLocationSettings() },
            modifier = Modifier.padding(horizontal = 16.dp),
        ) { Text(stringResource(R.string.hestia_alarm_open_settings)) }
    }
    if (ui.phase == AlarmPermissionPhase.Denied) {
        Text(
            text = stringResource(R.string.hestia_alarm_permission_denied),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        HestiaTextButton(
            onClick = { context.openLocationSettings() },
            modifier = Modifier.padding(horizontal = 16.dp),
        ) { Text(stringResource(R.string.hestia_alarm_open_settings)) }
    }
    if (ui.repair == AlarmRepair.Expired && !ui.reporting) {
        // A removed phone: pairing again is more than a renewal.
        Text(
            text = stringResource(R.string.hestia_alarm_pair_to_report),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
    if (ui.tokenUnrecognized || ui.reportRejected) {
        Text(
            text = stringResource(R.string.hestia_alarm_token_unrecognized),
            modifier = Modifier.padding(horizontal = 24.dp),
            color = MaterialTheme.colorScheme.error,
        )
    }
    when (ui.repair) {
        AlarmRepair.Pair -> Text(
            text = stringResource(R.string.hestia_alarm_pair_to_report),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        AlarmRepair.PairAgain -> Text(
            text = stringResource(R.string.hestia_alarm_repair_to_report),
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        AlarmRepair.Expired -> if (onPair != null) {
            HestiaTextButton(onClick = onPair, modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(R.string.hestia_pairing_pair_again))
            }
        } else {
            Text(
                text = stringResource(R.string.hestia_pairing_pair_again),
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
        AlarmRepair.None -> Unit
    }
    val rationale = when (ui.phase) {
        AlarmPermissionPhase.FineRationale -> R.string.hestia_alarm_fine_rationale
        AlarmPermissionPhase.BackgroundRationale -> R.string.hestia_alarm_background_rationale
        else -> null
    }
    if (rationale != null) {
        AlertDialog(
            onDismissRequest = alarm::onRationaleDismiss,
            title = { Text(stringResource(R.string.hestia_alarm_section_title)) },
            text = { Text(stringResource(rationale)) },
            confirmButton = {
                HestiaTextButton(onClick = alarm::onRationaleContinue) {
                    Text(stringResource(R.string.hestia_alarm_continue))
                }
            },
            dismissButton = {
                HestiaTextButton(onClick = alarm::onRationaleDismiss) {
                    Text(stringResource(R.string.hestia_alarm_not_now))
                }
            },
        )
    }
}

/** Android 12+ silently denies a fine-location request that does not also ask for coarse. */
internal val AlarmForegroundLocationPermissions = arrayOf(
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
)

/** Approximate location alone cannot watch a 150 m home boundary, so only a fine grant counts. */
internal fun fineLocationGranted(result: Map<String, Boolean>): Boolean =
    result[Manifest.permission.ACCESS_FINE_LOCATION] == true

private fun Context.hasLocation(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** The phone's own location settings, which hold Location Accuracy. */
private fun Context.openDeviceLocationSettings() {
    try {
        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        openLocationSettings()
    }
}

private fun Context.openLocationSettings() {
    startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}
