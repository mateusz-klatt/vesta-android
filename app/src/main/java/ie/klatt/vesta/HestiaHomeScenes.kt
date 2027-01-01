package ie.klatt.vesta

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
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
            SceneLabel(stringResource(R.string.hestia_scene_all_lights), R.drawable.ic_light)
            ButtonPair {
                FilledTonalButton(onClick = { onScene(HestiaScene.LightsOn) }, enabled = enabled) {
                    Text(stringResource(R.string.hestia_scene_lights_on))
                }
                FilledTonalButton(onClick = { onScene(HestiaScene.LightsOff) }, enabled = enabled) {
                    Text(stringResource(R.string.hestia_scene_lights_off))
                }
            }
        }
        if (hasBlinds) {
            val label = stringResource(R.string.hestia_scene_all_blinds)
            val reported = summary.averageBlindPercent()
            val preview = remember(enabled) { mutableStateOf<Int?>(null) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SceneLabel(label, R.drawable.ic_blinds_closed, Modifier.weight(1f))
                Text(blindPercentLabel(preview.value ?: reported), style = MaterialTheme.typography.bodySmall)
            }
            ButtonPair {
                FilledTonalButton(onClick = { onScene(HestiaScene.BlindsUp) }, enabled = enabled) {
                    Text(stringResource(R.string.hestia_scene_blinds_up))
                }
                FilledTonalButton(onClick = { onScene(HestiaScene.BlindsDown) }, enabled = enabled) {
                    Text(stringResource(R.string.hestia_scene_blinds_down))
                }
            }
            HestiaBlindSlider(
                label, reported, enabled, preview,
                setLabel = stringResource(R.string.hestia_scene_blinds_set),
                onSetPosition = onSetAllBlindsPosition,
            )
        }
    }
}

@Composable
private fun SceneLabel(label: String, @DrawableRes icon: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
