package ie.klatt.vesta

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Mirrors the Vesta iOS `KlimaCard`: header pictogram, segmented modes, setpoint slider, Set and Turn off. */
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
    val mode = selectedMode ?: reported?.mode?.takeIf { it in modes } ?: modes.first()
    val temperatures = programs.getValue(mode)
    val temperature = selectedTemperature?.takeIf { it in temperatures }
        ?: reported?.celsius?.takeIf { it in temperatures }
        ?: temperatures.first()
    val locale = LocalConfiguration.current.locales[0]
    val title = stringResource(R.string.hestia_air_conditioning_title)
    val temperatureCaption = stringResource(R.string.display_settings_temperature)
    val temperatureLabel = formatTemperature(temperature.toDouble(), scale, locale)
    val status = airConditioningStatus(reported, scale, locale)
    val setCommand = airConditioning.set(mode, temperature)
    val offCommand = airConditioning.turnOff()

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.ic_air_conditioning), contentDescription = null)
                Text(
                    title,
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                val pictogram = airConditioningPictogram(reported, scale, locale)
                if (pictogram == null) {
                    // A vector icon: U+23FB has no glyph in some device fonts and renders as tofu.
                    // Sized like the body text the other pictograms are drawn in.
                    val iconSize = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.fontSize.toDp() }
                    Icon(
                        painterResource(R.drawable.ic_air_conditioning_power_off),
                        contentDescription = status,
                        modifier = Modifier.size(iconSize),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        pictogram,
                        modifier = Modifier.semantics { contentDescription = status },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = option == mode,
                        onClick = {
                            val advertised = programs.getValue(option)
                            selectedMode = option
                            selectedTemperature = temperature.takeIf { it in advertised } ?: advertised.first()
                        },
                        shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                        enabled = enabled,
                        icon = {},
                        label = { Text(airConditioningModeLabel(option), maxLines = 1) },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    temperatureCaption,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(temperatureLabel)
            }
            if (temperatures.size == 2) {
                // A two-stop continuous slider cannot step reliably by touch, keyboard and TalkBack alike.
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$title, $temperatureCaption" },
                ) {
                    temperatures.forEachIndexed { index, option ->
                        SegmentedButton(
                            selected = option == temperature,
                            onClick = { selectedTemperature = option },
                            shape = SegmentedButtonDefaults.itemShape(index, temperatures.size),
                            enabled = enabled,
                            icon = {},
                            label = { Text(formatTemperature(option.toDouble(), scale, locale), maxLines = 1) },
                        )
                    }
                }
            } else if (temperatures.size > 2) {
                val index = temperatures.indexOf(temperature)
                val tint = airConditioningTint(index, temperatures.lastIndex)
                Slider(
                    value = index.toFloat(),
                    onValueChange = { selectedTemperature = temperatures[it.roundToInt().coerceIn(temperatures.indices)] },
                    valueRange = 0f..temperatures.lastIndex.toFloat(),
                    steps = temperatures.size - 2,
                    enabled = enabled,
                    colors = SliderDefaults.colors(thumbColor = tint, activeTrackColor = tint),
                    modifier = Modifier.semantics {
                        contentDescription = "$title, $temperatureCaption"
                        stateDescription = temperatureLabel
                    },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                Button(onClick = { setCommand?.let(onCommand) }, enabled = enabled && setCommand != null) {
                    Text(stringResource(R.string.hestia_scene_blinds_set))
                }
                FilledTonalButton(onClick = { offCommand?.let(onCommand) }, enabled = enabled && offCommand != null) {
                    Text(stringResource(R.string.hestia_scene_lights_off))
                }
            }
        }
    }
}

/** Blue at the coldest advertised setpoint through red at the warmest, as on iOS. */
internal fun airConditioningTint(index: Int, lastIndex: Int): Color {
    val fraction = if (lastIndex <= 0) 0f else (index.toFloat() / lastIndex).coerceIn(0f, 1f)
    return Color.hsv(hue = (1 - fraction) * MaxTintHue, saturation = 0.8f, value = 0.9f)
}

/** The status pictogram, or null when the A/C is off and the power-off icon is shown instead. */
@Composable
private fun airConditioningPictogram(state: HestiaAirConditioningState?, scale: TemperatureScale, locale: java.util.Locale): String? {
    if (state == null || !state.power) return null
    val icon = ModePictograms[state.mode] ?: ModePictograms.getValue("cool")
    return state.celsius?.let { "$icon ${formatTemperature(it.toDouble(), scale, locale)}" } ?: icon
}

@Composable
private fun airConditioningStatus(state: HestiaAirConditioningState?, scale: TemperatureScale, locale: java.util.Locale): String =
    if (state == null || !state.power) {
        stringResource(R.string.hestia_air_conditioning_off)
    } else {
        listOfNotNull(
            stringResource(R.string.hestia_air_conditioning_on),
            state.mode?.let { airConditioningModeLabel(it) },
            state.celsius?.let { formatTemperature(it.toDouble(), scale, locale) },
        ).joinToString(" · ")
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

private const val MaxTintHue = 216f
private val ModePictograms = mapOf("cool" to "❄️", "heat" to "🔥", "auto" to "🔄", "dry" to "💧", "fan" to "🌀")
