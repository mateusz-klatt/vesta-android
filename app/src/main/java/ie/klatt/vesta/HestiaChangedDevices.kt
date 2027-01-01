package ie.klatt.vesta

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The devices whose state changed live a moment ago, as `recentlyChanged` on iOS. Used on the main thread only. */
internal class HestiaChangedDevices(private val scope: CoroutineScope) {
    private val current = MutableStateFlow<Set<String>>(emptySet())
    val nodes: StateFlow<Set<String>> = current.asStateFlow()
    private val ends = mutableMapOf<String, Job>()

    /** A device that changes again stays marked for the whole time from then on. */
    fun mark(changed: Set<String>) {
        if (changed.isEmpty()) return
        current.update { it + changed }
        for (node in changed) {
            ends.remove(node)?.cancel()
            ends[node] = scope.launch {
                delay(MarkMillis)
                ends.remove(node)
                current.update { it - node }
            }
        }
    }

    fun clear() {
        ends.values.forEach { it.cancel() }
        ends.clear()
        current.value = emptySet()
    }

    internal companion object {
        const val MarkMillis = 1_400L
    }
}

/** A device on Home. Its background lights up for a moment when its state changes live, as on iOS. */
@Composable
internal fun HestiaDeviceRow(changed: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val highlight by animateColorAsState(
        MaterialTheme.colorScheme.primary.copy(alpha = if (changed) 0.14f else 0f),
        tween(durationMillis = 600, easing = EaseOut),
        label = "live change",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind { drawRoundRect(highlight, cornerRadius = CornerRadius(10.dp.toPx())) }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}
