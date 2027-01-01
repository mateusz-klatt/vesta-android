package ie.klatt.vesta

import androidx.annotation.DrawableRes
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import kotlin.math.roundToInt

@Composable
internal fun HestiaBlindRow(
    label: String,
    level: Int,
    enabled: Boolean,
    subtitle: String? = null,
    onSetPosition: (Int) -> Unit,
) {
    val reported = HestiaBlindPosition.percent(level)
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label)
                subtitle?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(
                painterResource(blindIcon(reported)),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(blindPositionLabel(reported), style = MaterialTheme.typography.bodySmall)
        }
        HestiaBlindSlider(label, reported, enabled) { if (it != reported) onSetPosition(it) }
    }
}

@Composable
internal fun HestiaBlindSlider(
    label: String,
    reportedPercent: Int?,
    enabled: Boolean,
    preview: MutableState<Int?> = remember(enabled) { mutableStateOf(null) },
    setLabel: String? = null,
    onSetPosition: (Int) -> Unit,
) {
    var pendingGesture by preview
    val interactions = remember(enabled) { HestiaSliderInteractions() }
    val position = pendingGesture ?: reportedPercent
    val shown = position ?: DefaultBlindTargetPercent
    // A screen reader and a keyboard can only change the value, so the action [setLabel] selects the position it shows.
    val setShown = setLabel?.takeIf { enabled && pendingGesture == null }?.let { "$it ${blindPercentLabel(shown)}" }
    // While a finger is on the slider, only that finger selects, when it leaves.
    fun select(percent: Int): Boolean {
        val free = enabled && !interactions.fingerDown
        if (free) {
            pendingGesture = null
            onSetPosition(percent)
        }
        return free
    }
    fun selectShown() = pendingGesture == null && select(shown)
    Slider(
        value = shown.toFloat(),
        onValueChange = { pendingGesture = it.roundToInt() },
        onValueChangeFinished = {
            val touched = interactions.consumeTouch()
            // As on iOS, touching the handle and letting go selects the position it shows, moved or not.
            val selection = pendingGesture ?: shown.takeIf { touched }
            pendingGesture = null
            val cancelled = interactions.consumeCancellation()
            if (enabled && !cancelled && selection != null) onSetPosition(selection)
        },
        valueRange = 0f..100f,
        steps = 99,
        enabled = enabled,
        interactionSource = interactions,
        modifier = Modifier
            .pointerInput(interactions) {
                awaitPointerEventScope {
                    while (true) {
                        interactions.fingerDown = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
                    }
                }
            }
            // A key must neither move nor end the touch of a finger. Keys of the system, such as the volume, still work.
            .onPreviewKeyEvent { interactions.fingerDown && !it.nativeKeyEvent.isSystem }
            .onKeyEvent { event ->
                val selects = setShown != null && event.key in SelectKeys
                // Once, however long the key is held.
                if (selects && event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) selectShown()
                selects
            }
            .semantics {
                contentDescription = label
                if (position == null) stateDescription = UnknownBlindPosition
                // In place of the action of Material's slider, which would also send during a touch.
                setProgress { target ->
                    val percent = target.roundToInt().coerceIn(0, 100)
                    percent != shown && select(percent)
                }
                if (setShown != null) {
                    customActions = listOf(CustomAccessibilityAction(setShown, ::selectShown))
                }
            },
    )
}

internal class HestiaSliderInteractions(
    private val delegate: MutableInteractionSource = MutableInteractionSource(),
) : MutableInteractionSource by delegate {
    private var cancelled = false
    private var pressed = false
    private var dragged = false

    /** Whether a finger is on the slider now. */
    var fingerDown = false

    override suspend fun emit(interaction: Interaction) {
        track(interaction)
        delegate.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        track(interaction)
        return delegate.tryEmit(interaction)
    }

    fun consumeCancellation(): Boolean {
        val result = cancelled
        cancelled = false
        return result
    }

    /** Whether a finger moved or pressed the slider: the finish callback also follows a released arrow key. */
    fun consumeTouch(): Boolean {
        val result = pressed || dragged
        pressed = false
        dragged = false
        return result
    }

    // The Slider finish callback is also invoked when its draggable gesture is cancelled.
    private fun track(interaction: Interaction) {
        when (interaction) {
            is DragInteraction.Cancel -> cancelled = true
            is DragInteraction.Start -> {
                cancelled = false
                dragged = true
            }
            is PressInteraction.Press -> {
                cancelled = false
                pressed = true
            }
            // A drag or a scroll took the press over.
            is PressInteraction.Cancel -> pressed = false
            else -> Unit
        }
    }
}

/** As iOS: a blind that is more lowered than raised has closed slats. */
@DrawableRes
internal fun blindIcon(percent: Int): Int = if (percent < 50) R.drawable.ic_blinds_closed else R.drawable.ic_blinds_open

@Composable
private fun blindPositionLabel(percent: Int): String = when (percent) {
    0 -> stringResource(R.string.hestia_blind_lowered)
    100 -> stringResource(R.string.hestia_blind_raised)
    else -> blindPercentLabel(percent)
}

@Composable
internal fun blindPercentLabel(percent: Int?): String {
    if (percent == null) return UnknownBlindPosition
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale, percent) { NumberFormat.getPercentInstance(locale).format(percent / 100.0) }
}

private val SelectKeys = setOf(Key.Enter, Key.NumPadEnter, Key.DirectionCenter)
private const val DefaultBlindTargetPercent = 50
private const val UnknownBlindPosition = "—"
