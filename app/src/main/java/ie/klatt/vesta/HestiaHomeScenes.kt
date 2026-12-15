package ie.klatt.vesta

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun HestiaHomeScenes(
    summary: HestiaHomeSummary,
    enabled: Boolean,
    onScene: (HestiaScene) -> Unit,
    onSetAllBlindsPosition: (Int) -> Unit,
) {
    val hasLights = summary.hasSceneCategory(HestiaSceneCategory.Lights)
    val hasBlinds = summary.hasSceneCategory(HestiaSceneCategory.Blinds)
    if (!hasLights && !hasBlinds) return

    HestiaCard {
        Text(
            stringResource(R.string.hestia_scene_whole_home),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        if (hasLights) {
            Text(stringResource(R.string.hestia_scene_all_lights), style = MaterialTheme.typography.bodyLarge)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = { onScene(HestiaScene.LightsOn) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_lights_on))
                }
                FilledTonalButton(
                    onClick = { onScene(HestiaScene.LightsOff) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_lights_off))
                }
            }
        }
        if (hasBlinds) {
            val label = stringResource(R.string.hestia_scene_all_blinds)
            val reported = summary.averageBlindPercent()
            val preview = remember(enabled) { mutableStateOf<Int?>(null) }
            val target = reported ?: DefaultBlindTargetPercent
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(blindPercentLabel(preview.value ?: reported), style = MaterialTheme.typography.bodySmall)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = { onScene(HestiaScene.BlindsUp) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_blinds_up))
                }
                FilledTonalButton(
                    onClick = { onScene(HestiaScene.BlindsDown) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_blinds_down))
                }
            }
            HestiaBlindSlider(label, reported, enabled, preview, onSetAllBlindsPosition)
            // A group can deliberately target its existing average or the neutral position.
            TextButton(
                onClick = { if (preview.value == null) onSetAllBlindsPosition(target) },
                enabled = enabled && preview.value == null,
                modifier = Modifier.align(Alignment.End),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
            ) {
                Text(stringResource(R.string.hestia_scene_blinds_set))
                Spacer(Modifier.width(4.dp))
                Text(blindPercentLabel(target))
            }
        }
    }
}
