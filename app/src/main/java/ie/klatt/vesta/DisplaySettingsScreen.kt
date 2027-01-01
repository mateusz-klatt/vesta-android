package ie.klatt.vesta

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun DisplaySettingsScreen(
    page: HestiaConnectionPage.Home,
    onDone: () -> Unit,
    onChangeServer: () -> Unit,
    onSignOut: () -> Unit,
    devicePairing: HestiaDevicePairingController? = null,
    onOpenPairing: () -> Unit = {},
    alarm: AlarmPresenceCoordinator? = null,
    alarmPush: AlarmPushCoordinator? = null,
) {
    val context = LocalContext.current
    val settings = remember(context) { DisplaySettings(context) }
    var temperature by remember(settings) { mutableStateOf(settings.temperature) }
    var language by remember(settings) { mutableStateOf(settings.language) }
    var picker by remember { mutableStateOf<DisplayPicker?>(null) }

    BackHandler(onBack = onDone)
    Scaffold { insets ->
        Box(
            modifier = Modifier.fillMaxSize().padding(insets),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HestiaTitle(
                        stringResource(R.string.display_settings_title),
                        MaterialTheme.typography.headlineMedium,
                        Modifier.weight(1f).semantics { heading() },
                    )
                    HestiaTextButton(onClick = onDone) { Text(stringResource(R.string.display_settings_done)) }
                }
                Text(
                    text = stringResource(R.string.display_settings_server),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
                )
                ListItem(
                    supportingContent = { Text(page.origin.address) },
                    modifier = Modifier.clickable(role = Role.Button, onClick = onChangeServer),
                ) { Text(stringResource(R.string.hestia_change_server)) }
                Text(
                    text = stringResource(R.string.display_settings_display),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
                )
                ListItem(
                    supportingContent = { Text(stringResource(temperature.title)) },
                    modifier = Modifier.clickable(role = Role.Button) { picker = DisplayPicker.Temperature },
                ) { Text(stringResource(R.string.display_settings_temperature)) }
                val system = stringResource(R.string.display_settings_system)
                ListItem(
                    supportingContent = { Text(language?.autonym() ?: system) },
                    modifier = Modifier.clickable(role = Role.Button) { picker = DisplayPicker.Language },
                ) { Text(stringResource(R.string.display_settings_language)) }
                val alarmUi = alarm?.ui?.collectAsState()?.value
                val presenceNeedsUnpair = alarmUi?.repair == AlarmRepair.PairAgain
                val pairing = devicePairing?.state?.collectAsState()?.value
                val presenceOnlyPairing = pairing?.ui?.presenceOnly == true
                val pairingSection: @Composable (Boolean) -> Unit = { showHeading ->
                    if (devicePairing != null && pairing != null) {
                        HestiaDevicePairingSection(
                            state = pairing.ui?.let {
                                it.copy(
                                    canPairAgain = it.canPairAgain && !presenceNeedsUnpair,
                                    message = pairing.displayMessage(),
                                )
                            },
                            onPair = onOpenPairing,
                            onUnpair = devicePairing::unpair,
                            onSignInAgain = onSignOut,
                            canPair = pairing.canPair,
                            onResetAttempt = if (pairing.canResetAttempt) {
                                devicePairing::resetUncertainPairingAfterConfirmation
                            } else {
                                null
                            },
                            requiresUpdate = pairing.requiresUpdate,
                            denied = pairing.denial != null,
                            showHeading = showHeading,
                        )
                    }
                }
                if (!presenceOnlyPairing) pairingSection(true)
                if (alarm != null) {
                    // An expired token offers Pair again only where pairing itself can be opened.
                    HestiaAwayAlarmSection(alarm, onPair = onOpenPairing.takeIf { pairing?.canPair == true })
                }
                if (presenceOnlyPairing) pairingSection(alarmUi?.visible != true)
                if (alarmPush != null) {
                    // As iOS: one Away alarm section for presence reporting, alarm notifications, or both.
                    HestiaAlarmNotificationsRow(alarmPush, showHeading = alarmUi?.visible != true && !presenceOnlyPairing)
                }
                if (alarmUi?.visible == true) {
                    // As iOS: the footer of the whole Away alarm section, not a part of its switch.
                    Text(
                        text = stringResource(R.string.hestia_alarm_report_summary),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                }
                HestiaTextButton(onClick = onSignOut, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Text(
                        stringResource(
                            if (page.identity is HestiaIdentity.User) R.string.hestia_sign_out
                            else R.string.hestia_disconnect,
                        ),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                when (picker) {
                    DisplayPicker.Temperature -> {
                        val scales = TemperatureScale.entries
                        DisplayChoiceDialog(
                            title = stringResource(R.string.display_settings_temperature),
                            labels = scales.map { stringResource(it.title) },
                            selected = temperature.ordinal,
                            onClose = { picker = null },
                            onPick = { index ->
                                temperature = scales[index]
                                settings.temperature = temperature
                            },
                        )
                    }
                    DisplayPicker.Language -> {
                        val languages = listOf(null) + settings.languages
                        DisplayChoiceDialog(
                            title = stringResource(R.string.display_settings_language),
                            labels = languages.map { it?.autonym() ?: system },
                            selected = languages.indexOf(language),
                            onClose = { picker = null },
                            onPick = { index ->
                                language = languages[index]
                                settings.language = language
                            },
                        )
                    }
                    null -> Unit
                }
            }
        }
    }
}

private enum class DisplayPicker { Temperature, Language }

@Composable
private fun DisplayChoiceDialog(
    title: String,
    labels: List<String>,
    selected: Int,
    onClose: () -> Unit,
    onPick: (Int) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp).selectableGroup()) {
                itemsIndexed(labels) { index, label ->
                    val isSelected = index == selected
                    Row(
                        modifier = Modifier.fillMaxWidth().selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = {
                                onClose()
                                onPick(index)
                            },
                        ).padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = isSelected, onClick = null)
                        Text(label)
                    }
                }
            }
        },
        confirmButton = {
            HestiaTextButton(onClick = onClose) { Text(stringResource(R.string.display_settings_done)) }
        },
    )
}
