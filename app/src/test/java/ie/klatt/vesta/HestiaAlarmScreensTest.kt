package ie.klatt.vesta

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private val scope = CoroutineScope(Dispatchers.Main.immediate)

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

    /** The real store over a server that has [events] and [devices] and answers writes with [write]. */
    private fun store(write: suspend (HestiaRequest) -> HestiaResponse): HestiaAlarmStore {
        val session = HestiaSession(checkNotNull(HestiaOrigin.parse("https://hestia.example")), "fixture-user", "fixture")
        val events = List(40) { """{"id":"e$it","node":$it,"kind":"door","occurred_at":${1_700_000_000 + it},"state":"fired"}""" }
        val devices = List(30) { """{"device_id":"d$it","username":"u$it","device_name":"Synthetic $it","state":"away"}""" }
        return HestiaAlarmStore(
            scope,
            HestiaAlarmApi { request ->
                when (request.path) {
                    HestiaAlarmStatusPath -> HestiaResponse(
                        200, """{"mode":"auto","effective_armed":true,"household":"empty","members":[],"last_event":null}""",
                    )
                    HestiaAlarmEventsPath -> HestiaResponse(200, """{"events":[${events.joinToString()}],"next_cursor":null}""")
                    HestiaAlarmDevicesPath -> HestiaResponse(200, """{"devices":[${devices.joinToString()}]}""")
                    else -> write(request)
                }
            },
            currentAccess = { HestiaAlarmAccess(session, true) },
        )
    }

    /** The button nearest the bottom edge that is wholly on the screen. */
    private fun lowest(label: String): SemanticsNodeInteraction {
        val buttons = compose.onAllNodesWithText(label)
        val edge = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
        val shown = buttons.fetchSemanticsNodes().withIndex().filter { (_, node) ->
            node.boundsInRoot.height == node.size.height.toFloat() && node.boundsInRoot.bottom <= edge
        }
        return buttons[shown.maxBy { (_, node) -> node.boundsInRoot.bottom }.index]
    }

    @After fun stopRequests() = scope.cancel()

    @Test
    fun eachRefusedAcknowledgementIsShownAtTheEventThatWasTapped() {
        val store = store { request ->
            if ("e30" in request.body.orEmpty()) {
                HestiaResponse(
                    200,
                    """{"ok":true,"event":{"id":"e30","node":30,"kind":"door","occurred_at":1700000030,"state":"fired","acked_by":"u","acked_at":1}}""",
                )
            } else {
                HestiaResponse(403)
            }
        }
        val list = LazyListState()
        compose.setContent {
            val state by store.ui.collectAsState()
            MaterialTheme { state?.let { HestiaAlarmScreen(it, HestiaAlarmActions.of(store), list) } }
        }
        compose.runOnIdle { store.open() }
        compose.runOnIdle { runBlocking { list.scrollToItem(20) } }

        // The lowest button on the screen: the message needs room the row did not have.
        lowest("Acknowledge").performClick()
        compose.onNodeWithText("The server refused the change.").assertIsDisplayed()
        compose.onNodeWithText("The alarm is armed").assertDoesNotExist()
        assertEquals(1, checkNotNull(store.ui.value).notAcknowledged.size)

        // An event that does go through says nothing about the refused one.
        compose.runOnIdle { store.acknowledge("e30") }
        compose.waitForIdle()
        assertEquals(1, checkNotNull(store.ui.value).notAcknowledged.size)
        assertTrue(checkNotNull(store.ui.value).events.single { it.id == "e30" }.isAcknowledged)
    }

    @Test
    fun aRefusalThatArrivesAfterScrollingAwayBringsItsEventBackOnce() {
        val answer = CompletableDeferred<HestiaResponse>()
        val store = store { answer.await() }
        val list = LazyListState()
        compose.setContent {
            val state by store.ui.collectAsState()
            MaterialTheme { state?.let { HestiaAlarmScreen(it, HestiaAlarmActions.of(store), list) } }
        }
        compose.runOnIdle { store.open() }
        compose.runOnIdle {
            store.acknowledge("e5")
            runBlocking { list.scrollToItem(35) }
        }
        compose.runOnIdle { answer.complete(HestiaResponse(403)) }
        compose.onNodeWithText("The server refused the change.").assertIsDisplayed()

        // Scrolling on is left alone.
        compose.runOnIdle { runBlocking { list.scrollToItem(35) } }
        compose.onNodeWithText("The server refused the change.").assertDoesNotExist()
    }

    @Test
    fun aRefusalWaitsForTheScreenAndAnInterruptedScrollDoesNotStopTheNext() {
        val store = store { HestiaResponse(403) }
        val list = LazyListState()
        var shown by mutableStateOf(true)
        compose.setContent {
            val state by store.ui.collectAsState()
            MaterialTheme { if (shown) state?.let { HestiaAlarmScreen(it, HestiaAlarmActions.of(store), list) } }
        }
        compose.runOnIdle { store.open() }
        compose.runOnIdle {
            runBlocking { list.scrollToItem(35) }
            shown = false
        }
        compose.runOnIdle { store.acknowledge("e5") }
        compose.runOnIdle { shown = true }
        compose.onNodeWithText("The server refused the change.").assertIsDisplayed()

        // A drag stops the scroll to the next one.
        compose.runOnIdle { runBlocking { list.scrollToItem(35) } }
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { store.acknowledge("e6") }
        compose.mainClock.advanceTimeUntil { list.isScrollInProgress }
        compose.runOnUiThread { scope.launch { list.scroll(MutatePriority.UserInput) {} } }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("The server refused the change.").assertDoesNotExist()

        compose.runOnIdle { store.acknowledge("e7") }
        compose.onAllNodesWithText("The server refused the change.").onLast().assertIsDisplayed()
    }

    @Test
    fun aRefusedModeChangeIsShownAtTheModePicker() {
        val store = store { HestiaResponse(403) }
        compose.setContent {
            val state by store.ui.collectAsState()
            MaterialTheme { state?.let { HestiaAlarmScreen(it, HestiaAlarmActions.of(store)) } }
        }
        compose.runOnIdle { store.open() }
        compose.onNodeWithText("Disarmed").performClick()
        compose.onNodeWithText("Disarm").performClick()
        val message = compose.onNodeWithText("The server refused the change.").assertIsDisplayed()
        assertTrue(message.fetchSemanticsNode().boundsInRoot.top >= compose.onNodeWithText("Disarmed").fetchSemanticsNode().boundsInRoot.top)
        assertTrue(message.fetchSemanticsNode().boundsInRoot.bottom <= compose.onNodeWithText("Presence devices").fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun aFailedRemovalIsVisibleFromTheDeviceThatWasTapped() {
        val store = store { HestiaResponse(500) }
        compose.setContent {
            val state by store.devices.ui.collectAsState()
            MaterialTheme { state?.let { HestiaAlarmDevicesScreen(it, HestiaAlarmDevicesActions.of(store.devices)) } }
        }
        compose.runOnIdle {
            store.open()
            store.devices.open()
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Synthetic 29"))
        lowest("Remove").performClick()
        compose.onNode(hasText("Remove") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Couldn’t remove the device. Try again.").assertIsDisplayed()
        compose.onNodeWithText("Synthetic 0").assertDoesNotExist()
    }

    @Test
    fun alarmTimesFollowTheClockTheUserChose() {
        assertTrue(alarmTimeFormat(Locale.US, is24Hour = false)(1_700_000_000.0).matches(Regex(".*[AP]M")))
        assertFalse(alarmTimeFormat(Locale.US, is24Hour = true)(1_700_000_000.0).contains(Regex("[AP]M")))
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
