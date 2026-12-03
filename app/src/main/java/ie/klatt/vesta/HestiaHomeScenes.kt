package ie.klatt.vesta

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun HestiaHomeScenes(
    summary: HestiaHomeSummary,
    enabled: Boolean,
    onScene: (HestiaScene) -> Unit,
) {
    val hasLights = summary.hasSceneCategory(HestiaSceneCategory.Lights)
    val hasBlinds = summary.hasSceneCategory(HestiaSceneCategory.Blinds)
    if (!hasLights && !hasBlinds) return

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.hestia_scene_whole_home), style = MaterialTheme.typography.titleLarge)
        if (hasLights) {
            Text(stringResource(R.string.hestia_scene_all_lights), style = MaterialTheme.typography.titleMedium)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onScene(HestiaScene.LightsOn) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_lights_on))
                }
                OutlinedButton(
                    onClick = { onScene(HestiaScene.LightsOff) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_lights_off))
                }
            }
        }
        if (hasBlinds) {
            Text(stringResource(R.string.hestia_scene_all_blinds), style = MaterialTheme.typography.titleMedium)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onScene(HestiaScene.BlindsUp) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_blinds_up))
                }
                OutlinedButton(
                    onClick = { onScene(HestiaScene.BlindsDown) }, enabled = enabled, modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.hestia_scene_blinds_down))
                }
            }
        }
    }
}
