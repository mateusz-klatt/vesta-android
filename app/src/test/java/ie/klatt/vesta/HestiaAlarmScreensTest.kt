package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w411dp-h891dp")
class HestiaAlarmScreensTest {
    @get:Rule val compose = createComposeRule()

    private val status = AlarmStatus(
        AlarmMode.Auto, effectiveArmed = true, AlarmHousehold.Empty, members = emptyList(), lastEvent = null,
    )
    private val actions = mutableListOf<String>()

    private fun alarmActions() = HestiaAlarmActions(
        onRefresh = { actions += "refresh" },
        onRequestMode = { actions += "mode $it" },
        onConfirmMode = { actions += "confirm" },
        onCancelMode = { actions += "cancel" },
        onAcknowledge = { actions += "ack $it" },
        onLoadMore = { actions += "more" },
        onClose = { actions += "close" },
        onOpenDevices = { actions += "devices" },
    )

    private fun devicesActions() = HestiaAlarmDevicesActions(
        onRefresh = { actions += "refresh" },
        onRequestRemoval = { actions += "remove $it" },
        onConfirmRemoval = { actions += "confirm" },
        onCancelRemoval = { actions += "cancel" },
        onClose = { actions += "close" },
    )

    private fun event(id: Int) =
        AlarmEvent("e$id", id, AlarmEventKind.Door, 1_700_000_000.0 + id * 86_400, AlarmEventState.Fired, null, null)

    private fun device(id: Int, silent: Boolean = false) = AlarmDevice(
        "d$id", "fixture-$id", "Synthetic $id", AlarmDevicePlatform.Android, AlarmDevicePlace.Away, 1_700_000_000.0, silent,
    )

    @Test
    fun aRefusedAcknowledgementIsVisibleAtTheEventThatWasTapped() {
        var state by mutableStateOf(HestiaAlarmUi(status, events = List(40, ::event), canControl = true))
        compose.setContent { MaterialTheme { HestiaAlarmScreen(state, alarmActions()) } }
        val last = hasText("Dec 23", substring = true)
        compose.onNode(hasScrollAction()).performScrollToNode(last)
        compose.onNodeWithText("The alarm is armed").assertDoesNotExist()

        compose.runOnIdle { state = state.copy(failure = HestiaAlarmFailure.AcknowledgeRefused) }

        compose.onNodeWithText("The server refused the change.").assertIsDisplayed()
        compose.onNode(last).assertIsDisplayed()
    }

    @Test
    fun aRefusedRemovalIsVisibleAtTheDeviceThatWasTapped() {
        var state by mutableStateOf(HestiaAlarmDevicesUi(devices = List(30) { device(it) }))
        compose.setContent { MaterialTheme { HestiaAlarmDevicesScreen(state, devicesActions()) } }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Synthetic 29"))

        compose.runOnIdle { state = state.copy(failure = HestiaAlarmDevicesFailure.Remove) }

        compose.onNodeWithText("Couldn’t remove the device. Try again.").assertIsDisplayed()
        compose.onNodeWithText("Synthetic 29").assertIsDisplayed()
    }

    @Test
    fun alarmTimesLeaveOutTheYear() {
        compose.setContent {
            MaterialTheme { HestiaAlarmScreen(HestiaAlarmUi(status, events = listOf(event(0))), alarmActions()) }
        }
        compose.onNodeWithText("Alarm raised · Nov 1", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2023", substring = true).assertDoesNotExist()
    }

    @Test
    fun anUnsupportedServerIsExplainedWithoutARetry() {
        compose.setContent {
            MaterialTheme {
                HestiaAlarmScreen(HestiaAlarmUi(failure = HestiaAlarmFailure.Unavailable, canControl = true), alarmActions())
            }
        }
        val message = compose.onNodeWithText("The alarm isn’t available on this server.")
        message.assertIsDisplayed()
        assertTrue(message.fetchSemanticsNode().boundsInRoot.bottom < compose.onNodeWithText("Presence devices")
            .fetchSemanticsNode().boundsInRoot.bottom)
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Presence devices").performClick()
        compose.runOnIdle { assertEquals(listOf("devices"), actions) }
    }

    @Test
    fun theDisarmAndRemoveDialogsConfirmAndCancel() {
        var mode by mutableStateOf<AlarmMode?>(AlarmMode.Disarmed)
        compose.setContent {
            MaterialTheme {
                if (mode != null) {
                    HestiaAlarmScreen(HestiaAlarmUi(status, pendingConfirmation = mode), alarmActions())
                } else {
                    HestiaAlarmDevicesScreen(
                        HestiaAlarmDevicesUi(devices = listOf(device(1, silent = true)), pendingRemoval = device(1)),
                        devicesActions(),
                    )
                }
            }
        }
        compose.onNodeWithText("Disarm the alarm?").assertIsDisplayed()
        compose.onNodeWithText("Disarm").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { mode = null }

        compose.onNodeWithText("Silent").assertIsDisplayed()
        compose.onNode(hasText("Remove") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { assertEquals(listOf("confirm", "cancel", "confirm", "cancel", "close"), actions) }
    }
}
