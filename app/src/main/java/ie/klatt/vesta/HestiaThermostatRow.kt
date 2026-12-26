package ie.klatt.vesta

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun HestiaThermostatRow(
    label: String,
    thermostat: HestiaThermostat,
    scale: TemperatureScale,
    enabled: Boolean,
    onSetPower: (Boolean) -> Unit,
    onSetTemperature: (Int) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val range = HestiaThermostat.TargetRange
    val reported = thermostat.setpoint
    val measured = thermostat.temperature?.let { formatTemperature(it, scale, locale, measured = true) }
    val reportedLabel = reported?.let { formatTemperature(it.toDouble(), scale, locale) }
    val arrow = if (LocalLayoutDirection.current == LayoutDirection.Rtl) "←" else "→"
    val status = when {
        measured != null && reportedLabel != null -> "$measured $arrow $reportedLabel"
        reportedLabel != null -> "$arrow $reportedLabel"
        else -> measured
    }
    var pendingTarget by remember(enabled) { mutableStateOf<Int?>(null) }
    val interactions = remember(enabled) { HestiaSliderInteractions() }
    val target = pendingTarget ?: (reported ?: HestiaThermostat.DefaultTarget).coerceIn(range)
    val targetLabel = stringResource(
        R.string.hestia_thermostat_target, formatTemperature(target.toDouble(), scale, locale),
    )
    val thermostatTitle = stringResource(R.string.hestia_thermostat_title)
    val sliderState = remember(range) {
        SliderState(
            value = target.toFloat(),
            steps = range.last - range.first - 1,
            trackRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
    sliderState.value = target.toFloat()

    Column {
        DeviceSwitch(
            label,
            checked = thermostat.on == true,
            enabled = enabled,
            subtitle = thermostatTitle,
            onCheckedChange = onSetPower,
        )
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Text(targetLabel, style = MaterialTheme.typography.bodySmall)
        Slider(
            state = sliderState,
            onValueChange = { pendingTarget = it.roundToInt().coerceIn(range) },
            onValueChangeFinished = {
                val selection = pendingTarget
                pendingTarget = null
                val cancelled = interactions.consumeCancellation()
                if (enabled && !cancelled && selection != null) onSetTemperature(selection)
            },
            enabled = enabled,
            interactionSource = interactions,
            modifier = Modifier.semantics {
                contentDescription = "$label, $thermostatTitle"
                stateDescription = targetLabel
            },
        )
    }
}

internal fun formatTemperature(
    celsius: Double,
    scale: TemperatureScale,
    locale: Locale,
    measured: Boolean = false,
): String = when {
    scale == TemperatureScale.Fahrenheit -> String.format(locale, "%.0f°F", celsius * 9 / 5 + 32)
    measured -> String.format(locale, "%.1f°", celsius)
    else -> String.format(locale, "%d°", celsius.toInt())
}
