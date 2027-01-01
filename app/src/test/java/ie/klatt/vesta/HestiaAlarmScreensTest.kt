package ie.klatt.vesta

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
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
import org.robolectric.annotation.GraphicsMode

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
        onRequestAcknowledgeAll = { actions += "ack-all" },
        onConfirmAcknowledgeAll = { actions += "confirm-ack-all" },
        onCancelAcknowledgeAll = { actions += "cancel-ack-all" },
        onLoadMore = { actions += "more" },
        onClose = { actions += "close" },
        onOpenDevices = { actions += "devices" },
        onRequestLeaveOut = { actions += "leave-out $it" },
        onConfirmLeaveOut = { actions += "confirm-leave-out" },
        onCancelLeaveOut = { actions += "cancel-leave-out" },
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
        val session = HestiaSession(checkNotNull(HestiaOrigin.parse("https://hestia.example.test")), "fixture-user", "fixture")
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
                    HestiaAuthFeaturesPath -> HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null}""")
                    else -> write(request)
                }
            },
            currentAccess = { HestiaAlarmAccess(session, true, canManageUsers = true) },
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

    private val uncounted = listOf(
        AlarmUncountedMember("fixture-gone", AlarmUncountedStatus.Missing),
        AlarmUncountedMember("fixture-kept", AlarmUncountedStatus.Held),
        AlarmUncountedMember("fixture-excused", AlarmUncountedStatus.LeftOut),
        AlarmUncountedMember("fixture-phoneless", AlarmUncountedStatus.NeverCounted),
        AlarmUncountedMember("fixture-future", AlarmUncountedStatus.Unknown),
    )

    private fun reach(text: String): SemanticsNodeInteraction {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = true))
        return compose.onNodeWithText(text, substring = true)
    }

    @Test
    fun membersThatAutoDoesNotCountAreExplainedAndCanBeLeftOut() {
        val counted = status.copy(
            effectiveArmed = false, members = listOf(AlarmMember("fixture-owner", AlarmMemberPlace.Home)),
            autoIdleReason = AlarmIdleReason.MemberNotCounted, uncountedMembers = uncounted,
        )
        var state by mutableStateOf(HestiaAlarmUi(counted, canControl = true, canManageDevices = true))
        compose.setContent { MaterialTheme { HestiaAlarmScreen(state, alarmActions()) } }

        reach("someone who used to be counted no longer is").assertIsDisplayed()
        reach("Not counted in automatic mode").assertIsDisplayed()
        reach("won’t arm the alarm until it does or a manager leaves them out").assertIsDisplayed()
        reach("can still arm the alarm without them until").assertIsDisplayed()
        reach("Left out by a manager").assertIsDisplayed()
        reach("They’ve never had a phone that counts").assertIsDisplayed()
        reach("doesn’t check whether they’re home").assertIsDisplayed()
        reach("To start afresh, switch to Disarmed and back to Automatic").assertIsDisplayed()

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Leave out"))
        assertEquals("Only for the two who hold Auto back", 2, compose.onAllNodesWithText("Leave out").fetchSemanticsNodes().size)
        compose.onAllNodesWithText("Leave out")[0].performClick()
        reach("Don’t leave out").performClick()
        assertEquals(
            listOf("leave-out ${AlarmLeaveOut("fixture-gone", true)}", "leave-out ${AlarmLeaveOut("fixture-excused", false)}"),
            actions,
        )

        compose.runOnIdle { state = state.copy(changingMember = "fixture-gone") }
        reach("Don’t leave out").assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(changingMember = null, canManageDevices = false) }
        compose.onNodeWithText("Leave out").assertDoesNotExist()
        compose.onNodeWithText("Don’t leave out").assertDoesNotExist()
        reach("Left out by a manager").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(status = counted.copy(mode = AlarmMode.Disarmed)) }
        compose.onNodeWithText("Not counted in automatic mode").assertDoesNotExist()
        compose.onNodeWithText("someone who used to be counted", substring = true).assertDoesNotExist()
    }

    @Test
    fun withNobodyCountedEveryRowSaysTheSame() {
        val nobody = status.copy(effectiveArmed = false, uncountedMembers = uncounted)
        compose.setContent {
            MaterialTheme { HestiaAlarmScreen(HestiaAlarmUi(nobody, canControl = true, canManageDevices = true), alarmActions()) }
        }
        reach("Not counted in automatic mode")
        assertEquals(
            uncounted.size,
            compose.onAllNodesWithText("Automatic mode doesn’t check whether they’re home.").fetchSemanticsNodes().size,
        )
        compose.onNodeWithText("Leave out").assertDoesNotExist()
        compose.onNodeWithText("Don’t leave out").assertExists()
        compose.onNodeWithText("To start afresh", substring = true).assertDoesNotExist()
    }

    @Test
    fun bothChoicesAskFirstAndSayWhatTheyChange() {
        var state by mutableStateOf(HestiaAlarmUi(status, canControl = true, canManageDevices = true))
        compose.setContent { MaterialTheme { HestiaAlarmScreen(state, alarmActions()) } }
        fun inDialog(text: String) = compose.onNode(hasText(text, substring = true) and hasAnyAncestor(isDialog()))

        compose.runOnIdle { state = state.copy(pendingLeaveOut = AlarmLeaveOut("fixture-gone", true)) }
        inDialog("Leave fixture-gone out?").assertIsDisplayed()
        inDialog("possibly right away").assertIsDisplayed()
        inDialog("Cancel").performClick()
        compose.onNode(hasText("Leave out") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { state = state.copy(pendingLeaveOut = AlarmLeaveOut("fixture-gone", false)) }
        inDialog("Stop leaving fixture-gone out?").assertIsDisplayed()
        inDialog("this can turn it off").assertIsDisplayed()
        compose.onNode(hasText("Don’t leave out") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf("cancel-leave-out", "confirm-leave-out", "confirm-leave-out"), actions)
    }

    /** The heights of the lines that run from 16dp to 16dp before the other edge; one dp is one pixel here. */
    private fun lines(): List<Float> {
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val line = lightColorScheme().outlineVariant
        val inset = 16 until pixels.width - 16
        return (0 until pixels.height).filter { y ->
            inset.all { pixels[it, y] == line } && pixels[15, y] != line && pixels[pixels.width - 16, y] != line
        }.map { it + 0.5f }
    }

    /** One line between each two neighbours of [rows], and no other line on the screen. */
    private fun assertLinesBetween(vararg rows: List<String>) {
        val expected = rows.flatMap { list ->
            list.map { compose.onNodeWithText(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }.zipWithNext()
        }
        val lines = lines()
        assertEquals(expected.size, lines.size)
        expected.zip(lines).forEach { (rows, line) ->
            assertTrue("$line is not between $rows", rows.first.bottom < line && line < rows.second.top)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h1400dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun linesStandOnlyBetweenTheRowsOfAnAlarmList() {
        val people = status.copy(
            members = listOf(AlarmMember("fixture-owner", AlarmMemberPlace.Home), AlarmMember("fixture-guest", AlarmMemberPlace.Away)),
            uncountedMembers = uncounted.take(2),
        )
        val kinds = AlarmEventKind.entries
        var state by mutableStateOf(
            HestiaAlarmUi(people, events = kinds.mapIndexed { id, kind -> event(id).copy(kind = kind) }, nextCursor = "older"),
        )
        compose.setContent { MaterialTheme(lightColorScheme()) { HestiaAlarmScreen(state, alarmActions()) } }
        val members = listOf("fixture-owner", "fixture-guest")
        val notCounted = listOf("fixture-gone", "fixture-kept")
        val events = listOf("Door opened", "Motion detected", "Sensor triggered")

        assertLinesBetween(members, notCounted, events + "Load more")
        compose.runOnIdle { state = state.copy(nextCursor = null) }
        assertLinesBetween(members, notCounted, events)
        compose.runOnIdle { state = HestiaAlarmUi(status, events = listOf(event(0))) }
        assertLinesBetween(listOf("Door opened"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun linesStandOnlyBetweenThePresenceDevices() {
        var state by mutableStateOf(HestiaAlarmDevicesUi(devices = List(3) { device(it) }))
        compose.setContent { MaterialTheme(lightColorScheme()) { HestiaAlarmDevicesScreen(state, devicesActions()) } }

        assertLinesBetween(listOf("Synthetic 0", "Synthetic 1", "Synthetic 2"))
        compose.runOnIdle { state = state.copy(devices = listOf(device(0))) }
        assertLinesBetween(listOf("Synthetic 0"))
    }

    @Test
    fun aRefusalIsPinnedWhileTheListStaysScrolledFarDown() {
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
            runBlocking { list.scrollToItem(28, scrollOffset = 12) }
        }
        compose.runOnIdle { answer.complete(HestiaResponse(403)) }

        val message = hasText("The server refused the change.")
        val inList = hasAnyAncestor(hasScrollAction())
        val live = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        compose.onNode(message and !inList).assertIsDisplayed().assert(live)
        compose.onNode(message and inList).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(28, list.firstVisibleItemIndex)
            assertEquals(12, list.firstVisibleItemScrollOffset)
            runBlocking { list.scrollToItem(9) }
        }
        compose.onNode(message and inList).assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
    }

    @Test
    fun twoRefusalsKeepTheirRowsAndOnlyTheLatestIsPinnedAlongsideAReadFailure() {
        val refused = hasText("The server refused the change.")
        val limited = hasText("Too many changes.", substring = true)
        val inList = hasAnyAncestor(hasScrollAction())
        val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.setContent {
            MaterialTheme {
                HestiaAlarmScreen(
                    HestiaAlarmUi(
                        status,
                        events = listOf(event(0), event(1)),
                        notAcknowledged = linkedMapOf(
                            "e1" to HestiaAlarmFailure.AcknowledgeRefused,
                            "e0" to HestiaAlarmFailure.RateLimited,
                        ),
                        failure = HestiaAlarmFailure.Load,
                    ),
                    alarmActions(),
                )
            }
        }

        compose.onNodeWithText("Couldn’t load the alarm. Try again.").assertIsDisplayed()
        compose.onNode(limited and !inList).assertIsDisplayed().assert(live)
        compose.onNode(refused and !inList).assertDoesNotExist()
        compose.onNode(refused and inList).assertIsDisplayed().assert(!live)
        compose.onNode(limited and inList).assertIsDisplayed().assert(!live)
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
                HestiaAlarmScreen(
                    HestiaAlarmUi(failure = HestiaAlarmFailure.Unavailable, canControl = true, canManageDevices = true),
                    alarmActions(),
                )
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

    @Test
    fun aDeviceSaysUntilWhenItsPairingIsValidAndWhenToPairAgain() {
        // Noon UTC on 11 and 26 January 2027, so the day is the same almost everywhere.
        val valid = device(1).copy(pairingEndsAt = 1_799_668_800.0)
        val ending = device(2).copy(pairingEndsAt = 1_800_964_800.0, needsNewPairing = true)
        var devices by mutableStateOf(listOf(valid, ending))
        compose.setContent { MaterialTheme { HestiaAlarmDevicesScreen(HestiaAlarmDevicesUi(devices = devices), devicesActions()) } }
        compose.onNodeWithText("Pairing valid until Jan 11, 2027").assertIsDisplayed()
        compose.onNodeWithText("Pairing valid until Jan 26, 2027").assertIsDisplayed()
        compose.onAllNodesWithText("Unpair and pair again").assertCountEquals(1)

        devices = listOf(device(1))
        compose.onNodeWithText("Pairing valid", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Unpair and pair again").assertDoesNotExist()
    }

    @Test
    fun acknowledgeAllConfirmationCoversOlderEventsWithoutAVisibleCount() {
        val ui = HestiaAlarmUi(
            status = status,
            events = listOf(event(5)),
            nextCursor = "older",
            canControl = true,
            ackAllSupported = true,
            pendingAckAll = HestiaAlarmAckAllConfirmation("e5"),
        )
        compose.setContent {
            MaterialTheme { HestiaAlarmScreen(ui, alarmActions()) }
        }
        compose.onNodeWithText(
            "Acknowledge all fired events up to now, including older events that aren’t shown?",
        ).assertIsDisplayed()
    }

    @Test
    @Config(sdk = [37], qualifiers = "hu-rHU-w411dp-h891dp")
    fun hungarianBulkConfirmationCoversOlderEventsWithoutAVisibleCount() {
        val ui = HestiaAlarmUi(
            status = status,
            events = List(5) { event(it) },
            canControl = true,
            ackAllSupported = true,
            pendingAckAll = HestiaAlarmAckAllConfirmation("e4"),
        )
        compose.setContent {
            MaterialTheme { HestiaAlarmScreen(ui, alarmActions()) }
        }
        compose.onNodeWithText(
            "Nyugtázod az összes eddigi riasztási eseményt, beleértve a listában nem látható régebbieket is?",
        ).assertIsDisplayed()
    }

    @Test
    @Config(sdk = [37], qualifiers = "hu-rHU-w411dp-h891dp")
    fun hungarianBulkRateLimitUsesInformalAddress() {
        var ui by mutableStateOf(HestiaAlarmUi(status = status))
        compose.setContent {
            MaterialTheme { HestiaAlarmScreen(ui, alarmActions()) }
        }
        for (seconds in listOf(1, 5)) {
            ui = ui.copy(ackAllNotice = HestiaAlarmAckAllNotice.RateLimited(seconds))
            compose.onNodeWithText("Túl sok kérés. Próbáld újra $seconds másodperc múlva.").assertIsDisplayed()
        }
    }

    @Test
    fun acknowledgeAllButtonDialogDisabledStateAndNotices() {
        var ui by mutableStateOf(
            HestiaAlarmUi(
                status = status,
                events = listOf(event(1), event(2)),
                canControl = true,
                ackAllSupported = true,
            ),
        )
        compose.setContent {
            MaterialTheme { HestiaAlarmScreen(ui, alarmActions()) }
        }
        compose.onNodeWithText("Acknowledge all").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("ack-all"), actions) }

        ui = ui.copy(pendingAckAll = HestiaAlarmAckAllConfirmation("e2"))
        compose.onNode(hasText("Acknowledge all") and !hasClickAction() and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("Acknowledge all") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("ack-all", "confirm-ack-all", "cancel-ack-all"), actions) }

        ui = ui.copy(pendingAckAll = null, acknowledgingAll = true)
        compose.onNodeWithText("Acknowledge all").assertIsDisplayed().assertIsNotEnabled()

        ui = ui.copy(acknowledgingAll = false, ackAllNotice = HestiaAlarmAckAllNotice.RateLimited(15))
        compose.onNodeWithText("Too many requests. Try again in 15 seconds.").assertIsDisplayed()

        ui = ui.copy(ackAllNotice = HestiaAlarmAckAllNotice.RateLimited(1))
        compose.onNodeWithText("Too many requests. Try again in 1 second.").assertIsDisplayed()

        ui = ui.copy(ackAllNotice = HestiaAlarmAckAllNotice.ListChanged)
        compose.onNodeWithText("The event list changed. Check the current events.").assertIsDisplayed()

        ui = ui.copy(ackAllNotice = HestiaAlarmAckAllNotice.Refused)
        compose.onNodeWithText("The server refused the change.").assertIsDisplayed()

        ui = ui.copy(ackAllSupported = false, ackAllNotice = null)
        compose.onNodeWithText("Acknowledge all").assertDoesNotExist()
    }

    @Test
    @Config(sdk = [37], qualifiers = "pl-rPL-w411dp-h891dp")
    fun polishBulkConfirmationAndRateLimitUseNaturalForms() {
        var ui by mutableStateOf(
            HestiaAlarmUi(
                status = status,
                events = listOf(event(1), event(2)),
                canControl = true,
                ackAllSupported = true,
                pendingAckAll = HestiaAlarmAckAllConfirmation("e2"),
                ackAllNotice = HestiaAlarmAckAllNotice.RateLimited(1),
            ),
        )
        compose.setContent {
            MaterialTheme { HestiaAlarmScreen(ui, alarmActions()) }
        }
        compose.onNode(hasText("Potwierdź wszystkie") and !hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText(
            "Potwierdzić wszystkie dotychczasowe zdarzenia alarmowe, w tym starsze zdarzenia, których tu nie widać?",
        ).assertIsDisplayed()
        compose.onNodeWithText("Zbyt wiele żądań. Spróbuj ponownie za 1 sekundę.").assertIsDisplayed()

        ui = ui.copy(ackAllNotice = HestiaAlarmAckAllNotice.RateLimited(3))
        compose.onNodeWithText("Zbyt wiele żądań. Spróbuj ponownie za 3 sekundy.").assertIsDisplayed()

        ui = ui.copy(ackAllNotice = HestiaAlarmAckAllNotice.RateLimited(5))
        compose.onNodeWithText("Zbyt wiele żądań. Spróbuj ponownie za 5 sekund.").assertIsDisplayed()
    }
}
