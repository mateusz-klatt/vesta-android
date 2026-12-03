package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun HestiaAirConditioningCard(
    airConditioning: HestiaAirConditioning,
    scale: TemperatureScale,
    enabled: Boolean,
    onCommand: (HestiaIrCommand) -> Unit,
) {
    val programs = airConditioning.programs
    val modes = remember(programs) { programs.keys.sorted() }
    val reported = airConditioning.state
    var selectedMode by remember(programs) { mutableStateOf<String?>(null) }
    var selectedTemperature by remember(programs) { mutableStateOf<Int?>(null) }
    val mode = selectedMode ?: reported?.mode?.takeIf { it in modes } ?: modes.firstOrNull() ?: return
    val temperatures = programs.getValue(mode)
    val temperature = selectedTemperature ?: reported?.celsius?.takeIf { it in temperatures }
        ?: temperatures.firstOrNull() ?: return
    val locale = LocalConfiguration.current.locales[0]
    val setCommand = airConditioning.set(mode, temperature)
    val offCommand = airConditioning.turnOff()

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.hestia_air_conditioning_title),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            reported?.let { state ->
                val status = if (state.power) {
                    listOfNotNull(
                        stringResource(R.string.hestia_air_conditioning_on),
                        state.mode?.let { airConditioningModeLabel(it) },
                        state.celsius?.let { formatTemperature(it.toDouble(), scale, locale) },
                    ).joinToString(" · ")
                } else {
                    stringResource(R.string.hestia_air_conditioning_off)
                }
                Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AirConditioningSelector(
                label = R.string.hestia_air_conditioning_mode,
                options = modes,
                selection = mode,
                enabled = enabled,
                onSelect = { nextMode ->
                    selectedMode = nextMode
                    selectedTemperature = temperature.takeIf { it in programs.getValue(nextMode) }
                },
            ) { airConditioningModeLabel(it) }
            AirConditioningSelector(
                label = R.string.display_settings_temperature,
                options = temperatures,
                selection = temperature,
                enabled = enabled,
                onSelect = { selectedTemperature = it },
            ) { formatTemperature(it.toDouble(), scale, locale) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { setCommand?.let(onCommand) }, enabled = enabled && setCommand != null) {
                    Text(stringResource(R.string.hestia_scene_blinds_set))
                }
                offCommand?.let { command ->
                    OutlinedButton(onClick = { onCommand(command) }, enabled = enabled) {
                        Text(stringResource(R.string.hestia_scene_lights_off))
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> AirConditioningSelector(
    @StringRes label: Int,
    options: List<T>,
    selection: T,
    enabled: Boolean,
    onSelect: (T) -> Unit,
    format: @Composable (T) -> String,
) {
    val caption = stringResource(label)
    val value = format(selection)
    Column {
        Text(caption, style = MaterialTheme.typography.labelMedium)
        if (options.size == 1) {
            Text(value)
        } else {
            var expanded by remember(enabled) { mutableStateOf(false) }
            Box {
                OutlinedButton(
                    onClick = { expanded = true },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$caption, $value" },
                    enabled = enabled,
                ) {
                    Text(value)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    options.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(format(option)) },
                            modifier = Modifier.semantics { selected = option == selection },
                            onClick = {
                                expanded = false
                                onSelect(option)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun airConditioningModeLabel(mode: String): String = when (mode) {
    "cool" -> stringResource(R.string.hestia_air_conditioning_cool)
    "heat" -> stringResource(R.string.hestia_air_conditioning_heat)
    "auto" -> stringResource(R.string.hestia_air_conditioning_auto)
    "dry" -> stringResource(R.string.hestia_air_conditioning_dry)
    "fan" -> stringResource(R.string.hestia_air_conditioning_fan)
    else -> mode
}
