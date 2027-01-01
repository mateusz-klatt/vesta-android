package ie.klatt.vesta

import android.icu.text.DisplayContext
import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.RelativeDateTimeUnit
import android.icu.util.ULocale
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.abs
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.util.Locale

@Composable
internal fun HestiaClimateHeader(climate: HestiaClimate, scale: TemperatureScale) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val cribSampledAt = climate.crib?.sampledAt
    val outdoorSampledAt = climate.outdoor?.sampledAt
    var visible by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(lifecycle, visible, cribSampledAt, outdoorSampledAt) {
        if (visible && (cribSampledAt != null || outdoorSampledAt != null)) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    now = Instant.now()
                    delay(60_000)
                }
            }
        }
    }

    HestiaCard(Modifier.onVisibilityChanged(minFractionVisible = 0f) { visible = it }) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            climate.crib?.let {
                ClimateReading(stringResource(R.string.hestia_climate_crib), R.drawable.ic_thermometer, it, scale, now)
            }
            climate.outdoor?.let {
                ClimateReading(
                    stringResource(R.string.hestia_climate_outdoor), R.drawable.ic_outdoor_climate, it, scale, now,
                )
            }
        }
    }
}

@Composable
private fun ClimateReading(
    label: String,
    @DrawableRes icon: Int,
    reading: HestiaClimateReading,
    scale: TemperatureScale,
    now: Instant,
) {
    val locale = LocalConfiguration.current.locales[0]
    val caption = MaterialTheme.typography.bodySmall
    val warning = if (reading.isStale(now) || reading.batteryLow) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(modifier = Modifier.semantics(mergeDescendants = true) {}) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // As iOS: the icon stands for the place, and only a screen reader says its name.
                Icon(painterResource(icon), contentDescription = label, modifier = Modifier.size(20.dp))
                Text(reading.temperature?.let { formatTemperature(it, scale, locale, measured = true) } ?: "—")
            }
            reading.humidityPercent?.let { percent ->
                Text(
                    remember(locale, percent) { NumberFormat.getPercentInstance(locale).format(percent / 100.0) },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        reading.sampledAt?.let { Text(formatReadingAge(it, now, locale), color = warning, style = caption) }
        if (reading.batteryLow) {
            Text(stringResource(R.string.hestia_climate_low_battery), color = warning, style = caption)
        }
    }
}

private fun formatReadingAge(sampledAt: Instant, now: Instant, locale: Locale): String {
    val seconds = Duration.between(now, sampledAt).seconds
    val magnitude = abs(seconds)
    val (amount, unit) = when {
        magnitude < 60 -> 0L to RelativeDateTimeUnit.SECOND
        magnitude < 3_600 -> seconds / 60 to RelativeDateTimeUnit.MINUTE
        magnitude < 86_400 -> seconds / 3_600 to RelativeDateTimeUnit.HOUR
        else -> seconds / 86_400 to RelativeDateTimeUnit.DAY
    }
    val formatter = RelativeDateTimeFormatter.getInstance(
        ULocale.forLocale(locale), null, RelativeDateTimeFormatter.Style.SHORT, DisplayContext.CAPITALIZATION_NONE,
    )
    return formatter.format(amount.toDouble(), unit)
}

@Composable
internal fun HestiaSensorRow(label: String, sensor: HestiaSensor, scale: TemperatureScale) {
    val type = when (sensor.kind) {
        HestiaSensorKind.Door -> R.string.hestia_sensor_door
        HestiaSensorKind.Motion -> R.string.hestia_sensor_motion_detector
        HestiaSensorKind.Leak -> R.string.hestia_sensor_leak_detector
        HestiaSensorKind.Smoke -> R.string.hestia_sensor_smoke_detector
        null -> R.string.hestia_sensor_unknown
    }
    val state = when (val value = sensor.state) {
        is HestiaSensorState.Door -> when (value.value) {
            "open" -> stringResource(R.string.hestia_sensor_open)
            "closed" -> stringResource(R.string.hestia_sensor_closed)
            else -> value.value
        }
        is HestiaSensorState.Motion -> stringResource(
            if (value.detected) R.string.hestia_sensor_motion else R.string.hestia_sensor_no_motion,
        )
        is HestiaSensorState.Temperature ->
            formatTemperature(value.celsius, scale, LocalConfiguration.current.locales[0], measured = true)
        null -> null
    }
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label)
            Text(stringResource(type), style = MaterialTheme.typography.bodySmall)
        }
        Text(state ?: "—", style = MaterialTheme.typography.bodySmall)
    }
}
