package ie.klatt.vesta

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import java.time.Duration
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h2000dp")
class HestiaAlarmNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val files = TemporaryFolder()

    private lateinit var requestScope: CoroutineScope
    private val requests = mutableListOf<HestiaRequest>()
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
    private var permissions = ManagerPermissions
    private var role = "admin"
    private var ownBudget = """{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}"""
    private lateinit var viewModel: HestiaConnectionViewModel
    private lateinit var push: AlarmPushCoordinator
    private val pushStore = MemoryAlarmPushPreferences("0b7c2f7e-1d2a-4b4e-9c55-3a1f0e2d4c6b")
    private var fcmInBuild = true
    private var fcmDeletes = 0
    private var fcmDeleteFails = false
    private var capabilitiesStatus = 200
    private var featuresStatus = 200
    private var receiptDeviceEvidence = "false"
    private var heldCapabilities: CompletableDeferred<Unit>? = null
    private var heldDelete: CompletableDeferred<Unit>? = null
    private var alarmStatusCode = 200
    private var alarmModeCode = 200
    private var discoveryReply: HestiaResponse = HestiaResponse(403)
    private var controlCode = 200
    private val homeFrames = Channel<Set<String>>(Channel.UNLIMITED)
    private var ackAllSupported = false
    private var deviceExchange = true
    private var presenceOnlySupported = false
    private var ackAllDone = false
    private var pushTokenCode = 200
    private var alarmStreams = 0
    private var stoppedAlarmStreams = 0
    private val devicesReplies = ArrayDeque<HestiaResponse>()
    private var fences = 0
    private var fenceClears = 0
    private var heldFcmDelete: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }

    @After
    fun tearDown() {
        requestScope.cancel()
    }

    @Test
    fun theAlarmActionOpensStatusEventsAndAcknowledgesOnce() {
        showHome()
        enableAlarmNotifications()
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
        compose.onNodeWithText("Someone is home").assertIsDisplayed()
        compose.onNodeWithText("Household").assertIsDisplayed()
        compose.onNodeWithText("At home").assertIsDisplayed()
        compose.onNodeWithText("Alarm raised", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Door opened").assertIsDisplayed()
        compose.onNodeWithText("Acknowledge").performClick()
        awaitText("Acknowledged", substring = true)
        compose.runOnIdle {
            assertEquals(1, requests.count { it.path == HestiaAlarmAckPath })
            assertTrue(requests.filter { it.path.startsWith("/api/alarm/") }.all { it.bearerToken == Session })
        }

        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { requests.any { it.path == HestiaAlarmModePath } }
        compose.runOnIdle { assertEquals("""{"mode":"armed"}""", requests.single { it.path == HestiaAlarmModePath }.body) }

        compose.onNodeWithText("Done").performClick()
        awaitAction("Alarm")
        compose.onNodeWithText("Rooms").assertIsDisplayed()
    }

    @Test
    fun acknowledgeAllConfirmsPostsWith0103AndReloadsTheAlarmScreen() {
        ackAllSupported = true
        showHome()
        awaitAction("Alarm")
        val featuresBeforeOpen = requests.count { it.path == "/api/auth/features" }
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
        awaitText("Acknowledge all")
        compose.runOnIdle {
            // Reuses the 0.103.0 result from the capability probe without sending a new features request.
            assertEquals(featuresBeforeOpen, requests.count { it.path == "/api/auth/features" })
        }
        compose.onNodeWithText("Acknowledge all").performClick()
        awaitText("Acknowledge all fired events up to now, including older events that aren’t shown?")
        compose.onNode(hasText("Acknowledge all") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        awaitText("Acknowledged", substring = true)
        compose.onNodeWithText("Acknowledge all").assertDoesNotExist()
        compose.runOnIdle {
            val post = requests.single { it.path == HestiaAlarmAckAllPath }
            assertEquals("POST", post.method)
            assertEquals(HestiaAlarmAckAllContract, post.contractVersion)
            assertEquals(Session, post.bearerToken)
            assertEquals("""{"through":"e1"}""", post.body)
        }
    }

    @Test
    fun aMemberWithoutManageUsersHasNoAlarmAccessOrPushToggleOnAServerBelow0103() {
        role = "viewer"
        permissions = """["alarm.view","alarm.control"]"""
        alarmStatusCode = 403
        showHome()
        assertAlarmHidden()
        val checks = capabilityChecks()
        compose.mainClock.advanceTimeBy(120_000)
        repeat(5) { settle() }
        compose.runOnIdle {
            assertEquals(checks, capabilityChecks())
            assertTrue(alarmPaths().isEmpty())
            assertEquals(0, alarmStreams)
        }
    }

    @Test
    fun anAdminWhoLosesManageUsersOnAServerBelow0103LosesAlarmAccessButKeepsPush() {
        permissions = """["ioc.view","alarm.view","alarm.control","system.manage_users"]"""
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()
        compose.onNodeWithText("The alarm is not armed").assertIsDisplayed()
        compose.onNodeWithText("Acknowledge all").assertDoesNotExist()

        // Losing only system.manage_users on a server below 0.103.0 removes alarm access. Its alarm.view is still granted,
        // so push stays registered.
        permissions = """["ioc.view","alarm.view","alarm.control"]"""
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitRequest { viewModel.alarm.ui.value == null }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithContentDescription("Alarm").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Alarm notifications").assertDoesNotExist()
    }

    @Test
    fun aMemberWithAlarmViewCanReadAndOptIntoNotifications() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["alarm.view"]"""
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()
        awaitText("You can view the alarm but not change it.")
        compose.onNodeWithText("Door opened").assertIsDisplayed()
        compose.onNodeWithText("Acknowledge").assertDoesNotExist()
        compose.onNodeWithText("Presence devices").assertDoesNotExist()
        compose.onNodeWithText("Armed").assertIsNotEnabled()
        compose.runOnIdle {
            viewModel.alarm.devices.open()
            viewModel.alarm.requestMode(AlarmMode.Auto)
            viewModel.alarm.acknowledge("e1")
            assertNull(viewModel.alarm.devices.ui.value)
            assertEquals(0, alarmStreams)
            assertEquals(
                setOf(HestiaAlarmStatusPath, HestiaAlarmEventsPath, HestiaAlarmPushTokenPath),
                alarmPaths(),
            )
        }
    }

    @Test
    fun aMemberWithAlarmControlCanChangeModeAndAcknowledge() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["ioc.view","alarm.view","alarm.control"]"""
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()
        compose.onNodeWithText("Presence devices").assertDoesNotExist()
        compose.onNodeWithText("Acknowledge").performClick()
        awaitText("Acknowledged", substring = true)
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { requests.any { it.path == HestiaAlarmModePath } && alarmStreams == 1 }
        compose.runOnIdle {
            viewModel.alarm.devices.open()
            assertNull(viewModel.alarm.devices.ui.value)
            assertEquals(
                setOf(HestiaAlarmStatusPath, HestiaAlarmEventsPath, HestiaAlarmModePath, HestiaAlarmAckPath, HestiaAlarmPushTokenPath),
                alarmPaths(),
            )
        }

        permissions = """["alarm.view","alarm.control"]"""
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitRequest { !isChecking() && stoppedAlarmStreams == 1 }
        val reads = requests.count { it.path == HestiaAlarmStatusPath }
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { requests.count { it.path == HestiaAlarmStatusPath } > reads }
        compose.runOnIdle { assertEquals(1, alarmStreams) }
    }

    @Test
    fun withoutAlarmPermissionsTheAlarmIsHiddenAndNotificationTapsAreDropped() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["ioc.view"]"""
        showHome()
        assertAlarmHidden()

        // The tap is dropped: a later grant shows the toggle but does not open the screen unasked.
        permissions = """["alarm.view"]"""
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitText("Alarm notifications")
        compose.onNodeWithText("Mode").assertDoesNotExist()
    }

    @Test
    fun aManagerWithoutAlarmPermissionsCannotOpenTheAlarm() {
        permissions = """["ioc.view","system.manage_users"]"""
        showHome()
        assertAlarmHidden()
    }

    @Test
    fun aMemberRefusedByAnOlderServerSeesTheRefusalWithoutRepeatedReads() {
        openRefusedMemberAlarm()
        compose.onNodeWithText("Mode").assertDoesNotExist()
        compose.onNodeWithText("Presence devices").assertDoesNotExist()
        val reads = requests.count { it.path == HestiaAlarmStatusPath }
        compose.mainClock.advanceTimeBy(120_000)
        repeat(5) { settle() }
        compose.runOnIdle {
            assertEquals(2, reads)
            assertEquals(reads, requests.count { it.path == HestiaAlarmStatusPath })
            assertEquals(setOf(HestiaAlarmStatusPath), alarmPaths())
            assertEquals(0, alarmStreams)
        }
    }

    @Test
    fun aRefusedMemberCanTryAgain() {
        openRefusedMemberAlarm()
        alarmStatusCode = 200
        compose.onNodeWithText("Try again").performClick()
        awaitText("The alarm is not armed")
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
    }

    @Test
    fun aRefusedMemberCanRecoverOnForeground() {
        openRefusedMemberAlarm()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        alarmStatusCode = 200
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitRequest { viewModel.alarm.ui.value?.status != null }
        compose.onNodeWithText("The alarm is not armed").assertIsDisplayed()
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
    }

    @Test
    fun refusedMemberNotificationsStayOnAndRegisterLater() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["alarm.view"]"""
        pushTokenCode = 403
        showHome()
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications")
        val toggle = compose.onNodeWithText("Alarm notifications").performScrollTo()
        toggle.assertIsOff().performClick()
        // One refusal does not say that the grant is gone.
        awaitText("Couldn’t turn on alarm notifications. Try again.")
        toggle.assertIsOn()
        pushTokenCode = 200
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
            assertEquals(listOf("POST"), requests.filter { it.path == HestiaAlarmPushTokenPath }.map { it.method })
            viewModel.onAppForeground()
        }
        awaitRequest { pushStore.registeredFingerprint != null }
        toggle.assertIsOn()
        compose.onNodeWithText("Couldn’t turn on alarm notifications. Try again.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("POST", "POST"), requests.filter { it.path == HestiaAlarmPushTokenPath }.map { it.method })
        }
    }

    @Test
    fun anUnavailableForegroundCapabilityCheckKeepsAlarmNotificationsOn() {
        assertForegroundCapabilityFailureKeepsAlarmNotificationsOn(503)
    }

    @Test
    fun aMalformedFeaturesCheckKeepsExistingMemberNotifications() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["alarm.view","alarm.control"]"""
        showHome()
        enableAlarmNotifications()
        awaitRequest { pushStore.registeredFingerprint != null }
        val fingerprint = checkNotNull(pushStore.registeredFingerprint)

        receiptDeviceEvidence = "0"
        recheckOnForeground()
        compose.runOnIdle {
            val access = checkNotNull(viewModel.devicePairing).state.value
            assertFalse(access.canViewAlarm)
            assertFalse(access.alarmKnown)
            assertTrue(pushStore.enabled)
            assertEquals(fingerprint, pushStore.registeredFingerprint)
            assertEquals(0, fcmDeletes)
        }

        receiptDeviceEvidence = "false"
        recheckOnForeground()
        compose.runOnIdle {
            val access = checkNotNull(viewModel.devicePairing).state.value
            assertTrue(access.canViewAlarm)
            assertTrue(access.alarmKnown)
            assertTrue(pushStore.enabled)
            assertEquals(fingerprint, pushStore.registeredFingerprint)
            assertEquals(0, fcmDeletes)
            assertEquals(listOf("POST"), requests.filter { it.path == HestiaAlarmPushTokenPath }.map { it.method })
        }
    }

    @Test
    fun aRejectedForegroundCapabilityCheckKeepsAlarmNotificationsOn() {
        assertForegroundCapabilityFailureKeepsAlarmNotificationsOn(401)
    }

    private fun assertForegroundCapabilityFailureKeepsAlarmNotificationsOn(code: Int) {
        ackAllSupported = true
        role = "viewer"
        permissions = """["alarm.view","alarm.control"]"""
        showHome()
        enableAlarmNotifications()
        awaitRequest { pushStore.registeredFingerprint != null }
        openAlarmScreen()

        capabilitiesStatus = code
        recheckOnForeground()
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertFalse(checkNotNull(viewModel.devicePairing).state.value.alarmKnown)
            assertNull(viewModel.alarm.ui.value)
        }
        compose.onNodeWithText(NoPermission).assertDoesNotExist()

        capabilitiesStatus = 200
        recheckOnForeground()
        openAlarmScreen()
        val reads = requests.count { it.path == HestiaAlarmStatusPath }
        compose.runOnIdle { push.onMessageReceived() }
        awaitRequest { requests.count { it.path == HestiaAlarmStatusPath } > reads }
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
            assertEquals(listOf("POST"), requests.filter { it.path == HestiaAlarmPushTokenPath }.map { it.method })
        }
    }

    private fun recheckOnForeground() {
        val checks = capabilityChecks()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitRequest { capabilityChecks() > checks && !isChecking() }
    }

    @Test
    fun aNotificationTapOpensTheAlarmScreenOnceAccessResolves() {
        showHome(beforeSignIn = { viewModel.openAlarmFromNotification() })
        awaitText("The alarm is not armed")
        compose.onNodeWithText("Mode").assertIsDisplayed()

        // A push received while the screen is open reloads it, with or without a live stream.
        val reads = requests.count { it.path == HestiaAlarmStatusPath }
        compose.runOnIdle { push.onMessageReceived() }
        awaitRequest { requests.count { it.path == HestiaAlarmStatusPath } == reads + 1 }
    }

    @Test
    fun notificationsRegisterInSettingsAndUnpairDeletesTheRegistration() {
        showHome(deviceToken = BudgetToken)
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications")
        compose.onNodeWithText("Away alarm").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Alarm notifications").performScrollTo().performClick()
        awaitRequest { requests.any { it.path == HestiaAlarmPushTokenPath } }
        compose.runOnIdle {
            val post = requests.single { it.path == HestiaAlarmPushTokenPath }
            assertEquals("POST", post.method)
            assertEquals(HestiaAlarmPushContract, post.contractVersion)
            assertEquals(Session, post.bearerToken)
        }
        compose.onNodeWithText("Unpair phone").performScrollTo().performClick()
        compose.onNode(hasText("Unpair phone") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { requests.any { it.path == HestiaAlarmPushTokenPath && it.method == "DELETE" } }
        awaitRequest { fcmDeletes == 1 }
    }

    @Test
    fun losingAlarmViewWithoutAPairedDeviceStopsPushLocally() {
        ownBudget = """{"can_view":false,"can_use_receipts":false,"permissions":[]}"""
        showHome()
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications")
        compose.onNodeWithText("Alarm notifications").performScrollTo().performClick()
        awaitRequest { requests.any { it.path == HestiaAlarmPushTokenPath } }

        permissions = """["ioc.view"]"""
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitRequest { fcmDeletes == 1 }
        compose.waitForIdle()

        // Hestia would refuse the delete, so only the FCM token goes; the toggle is hidden.
        compose.runOnIdle { assertEquals(1, requests.count { it.path == HestiaAlarmPushTokenPath }) }
        compose.onNodeWithText("Alarm notifications").assertDoesNotExist()
    }

    @Test
    fun signOutDeletesTheRegistrationBeforeTheSessionIsRevoked() {
        showHome(sessions = sessionStore())
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home }
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications")
        compose.onNodeWithText("Alarm notifications").performScrollTo().performClick()
        awaitRequest { requests.any { it.path == HestiaAlarmPushTokenPath } }
        val held = CompletableDeferred<Unit>()
        heldDelete = held
        val heldFcm = CompletableDeferred<Unit>()
        heldFcmDelete = heldFcm
        compose.runOnIdle { viewModel.signOut() }
        awaitRequest { requests.any { it.path == HestiaAlarmPushTokenPath && it.method == "DELETE" } }
        // Well inside the cleanup bound, sign-out is still waiting.
        repeat(10) { settle() }
        compose.runOnIdle { assertFalse(requests.any { it.path == "/api/logout" }) }
        held.complete(Unit)
        repeat(10) { settle() }
        compose.runOnIdle {
            assertFalse(requests.any { it.path == "/api/logout" })
            assertEquals(0, fcmDeletes)
        }
        heldFcm.complete(Unit)
        awaitRequest { requests.any { it.path == "/api/logout" } }
        compose.runOnIdle { assertEquals(1, fcmDeletes) }
        compose.runOnIdle {
            val delete = requests.indexOfFirst { it.path == HestiaAlarmPushTokenPath && it.method == "DELETE" }
            val logout = requests.indexOfFirst { it.path == "/api/logout" }
            assertTrue(delete in 0 until logout)
            assertEquals(Session, requests[delete].bearerToken)
        }
    }

    @Test
    fun aSignOutRetriedInANewProcessSendsTheOwedDeleteBeforeTheLogout() {
        val sessions = sessionStore()
        runBlocking {
            check(sessions.save(HestiaSession(origin, Actor, Session)))
            check(sessions.beginSignOut(HestiaSignOutDestination.SignIn))
        }
        pushStore.unregisterOwed = alarmAccountKey(origin, Actor)
        show(sessions = sessions)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.SigningOut && !viewModel.ui.value.isBusy }
        compose.runOnIdle { viewModel.retrySignOut() }
        awaitRequest { requests.any { it.path == "/api/logout" } }
        compose.runOnIdle {
            val delete = requests.indexOfFirst { it.path == HestiaAlarmPushTokenPath && it.method == "DELETE" }
            assertTrue(delete in 0 until requests.indexOfFirst { it.path == "/api/logout" })
            assertEquals(Session, requests[delete].bearerToken)
            assertNull(pushStore.unregisterOwed)
        }
    }

    @Test
    fun anotherAccountEndsTheOldAccountsAlertsEvenIfItsCapabilityCheckFails() {
        val sessions = sessionStore()
        runBlocking { check(sessions.save(HestiaSession(origin, "fixture-owner", RejectedSession))) }
        pushStore.enabled = true
        pushStore.account = alarmAccountKey(origin, "fixture-owner")
        pushStore.registeredFingerprint = "fixture-fingerprint"
        fcmDeleteFails = true
        capabilitiesStatus = 500
        show(sessions = sessions)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.SignIn && !viewModel.ui.value.isBusy }
        // A rejected session is not a sign-out: alerts stay on until somebody signs in.
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertFalse(pushStore.invalidationPending)
        }

        compose.runOnIdle { viewModel.signIn(Actor, "synthetic-password") }
        awaitRequest { requests.any { it.path == "/api/me/capabilities" } }
        repeat(5) { settle() }
        compose.runOnIdle {
            assertFalse(checkNotNull(viewModel.devicePairing).state.value.alarmKnown)
            assertFalse(pushStore.enabled)
            assertEquals(alarmAccountKey(origin, Actor), pushStore.account)
            assertTrue(pushStore.invalidationPending)
        }

        fcmDeleteFails = false
        compose.runOnIdle { viewModel.onAppForeground() }
        awaitRequest { fcmDeletes == 1 }
        compose.runOnIdle {
            assertFalse(pushStore.invalidationPending)
            assertTrue(requests.none { it.path == HestiaAlarmPushTokenPath })
        }
    }

    @Test
    fun aTapDuringTheRecheckOfARefusalIsDropped() {
        permissions = """["ioc.view"]"""
        showHome()
        awaitRequest { checkNotNull(viewModel.devicePairing).state.value.alarmKnown }
        val held = CompletableDeferred<Unit>()
        heldCapabilities = held
        permissions = """["alarm.view","system.manage_users"]"""
        val checks = requests.count { it.path == "/api/me/capabilities" }
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitRequest { requests.count { it.path == "/api/me/capabilities" } > checks }
        compose.runOnIdle { viewModel.openAlarmFromNotification() }
        held.complete(Unit)
        awaitRequest { checkNotNull(viewModel.devicePairing).state.value.canViewAlarm }
        repeat(5) { settle() }
        compose.runOnIdle { assertNull(viewModel.alarm.ui.value) }
    }

    @Test
    fun aPresenceOnlyAccountHidesThePresenceToggleOnAnOlderServer() {
        presenceOnlySupported = false
        deviceExchange = false
        ownBudget = "null"
        permissions = """["presence.report"]"""
        showHome(presence = presenceCoordinator())
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Pair phone").assertDoesNotExist()
        compose.onNodeWithContentDescription("Review receipts").assertDoesNotExist()
        compose.onNodeWithContentDescription("Budget").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add receipt").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Display")
        compose.onNodeWithText("Report when I’m away").assertDoesNotExist()
        compose.onNodeWithText("Receipts").assertDoesNotExist()
        compose.onNodeWithText("Budget").assertDoesNotExist()
        compose.onNodeWithText("Pair phone").assertDoesNotExist()
    }

    @Test
    fun aPresenceOnlyAccountShowsPairingOnlyAfterTurningReportingOnAndRevokesOnOptOut() {
        presenceOnlySupported = true
        deviceExchange = false
        ownBudget = "null"
        permissions = """["presence.report"]"""
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val presence = presenceCoordinator(
            location = {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    app, android.Manifest.permission.ACCESS_FINE_LOCATION,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        app, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            },
            locator = AlarmLocator { AlarmHome.of(10.0, 20.0) },
        )
        showHome(presence = presence)
        awaitAction("Settings")
        // No receipts, no budget, no scan button, no budget notice, no Pair button before turning reporting on.
        compose.onNodeWithContentDescription("Review receipts").assertDoesNotExist()
        compose.onNodeWithContentDescription("Budget").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add receipt").assertDoesNotExist()
        compose.onNodeWithContentDescription("Pair phone").assertDoesNotExist()

        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Report when I’m away")
        compose.onNodeWithText("Receipts").assertDoesNotExist()
        compose.onNodeWithText("Budget").assertDoesNotExist()
        compose.onNodeWithText("Pair phone").assertDoesNotExist()

        // Without location permission, toggling asks for location consent first and keeps pairing hidden.
        compose.onNodeWithText("Report when I’m away").performClick()
        awaitText("The coordinates stay on this phone.", substring = true)
        compose.onNodeWithText("Not now").performClick()
        compose.onNodeWithText("Pair phone").assertDoesNotExist()

        // Granting fine and background location and turning reporting on still keeps pairing hidden until home is set.
        org.robolectric.Shadows.shadowOf(app).grantPermissions(
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        compose.onNodeWithText("Report when I’m away").performClick()
        awaitText("Set home here")
        compose.onNodeWithText("Pair phone").assertDoesNotExist()

        // Setting home makes the phone ready and automatically reveals pairing under one Away alarm heading.
        compose.onNodeWithText("Set home here").performClick()
        awaitText("Home is set")
        awaitText("Pair phone")
        compose.onNodeWithText("Receipts").assertDoesNotExist()
        compose.onNodeWithText("Budget").assertDoesNotExist()
        assertEquals(1, compose.onAllNodesWithText("Away alarm").fetchSemanticsNodes().size)

        // Pair from Settings -> full-screen pairing -> paired with presence-only token.
        compose.onNodeWithText("Pair phone").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("Pair phone") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("Pair phone") and hasClickAction()).performClick()
        awaitText("Paired")
        compose.onNodeWithText("Receipts").assertDoesNotExist()
        compose.onNodeWithText("Budget").assertDoesNotExist()
        compose.runOnIdle {
            val exchange = requests.single { it.path == "/api/auth/device-token" }
            assertEquals(HestiaPresenceOnlyExchangeContract, exchange.contractVersion)
            assertTrue(exchange.body?.contains(""""presence_opt_in":true""") == true)
        }

        // Toggle reporting off revokes the presence-only token and hides pairing again.
        compose.onNodeWithText("Report when I’m away").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Paired").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Pair phone").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, requests.count { it.path == "/api/budget/receipts/device-token/revoke" })
        }
    }

    @Test
    fun aBuildWithoutFcmSaysThatAlarmNotificationsAreMissing() {
        fcmInBuild = false
        showHome()
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications aren’t available in this version of the app.")
        compose.onNodeWithText("Alarm notifications").assertDoesNotExist()
    }

    @Test
    fun aPairingForPresenceAloneAndTheNotificationsHaveOneHeading() {
        ackAllSupported = true
        ownBudget = """{"can_view":false,"can_use_receipts":false,"permissions":[]}"""
        permissions = """["alarm.view"]"""
        // Only a token with budget.view has the device scope.
        showHome(
            BudgetToken.replace("\"scope\":\"device\"", "\"scope\":\"receipts\"")
                .replace("[\"budget.view\"]", "[\"presence.report\"]"),
        )
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications")
        awaitText("Paired")
        compose.onAllNodesWithText("Away alarm").assertCountEquals(1)
    }

    @Test
    fun aPresenceOnlyAccountStillHasThePresenceToggle() {
        presenceOnlySupported = true
        ownBudget = """{"can_view":false,"can_use_receipts":false,"permissions":[]}"""
        permissions = """["presence.report"]"""
        showHome(presence = presenceCoordinator())
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Report when I’m away")
        compose.onNodeWithText("Alarm notifications").assertDoesNotExist()
        // Pairing stays hidden until reporting is turned on.
        compose.onNodeWithText("Pair phone").assertDoesNotExist()
        compose.onNodeWithText("Receipts").assertDoesNotExist()
    }

    @Test
    fun thePrivacySentenceEndsTheAwayAlarmSectionBelowBothSwitches() {
        permissions = """["alarm.view","presence.report"]"""
        openAwayAlarmSettings()

        val reporting = bounds("Report when I’m away")
        val notifications = bounds("Alarm notifications")
        val privacy = bounds(PrivacySentence)
        assertTrue(reporting.bottom <= notifications.top)
        assertTrue(notifications.bottom <= privacy.top)
        assertTrue(privacy.bottom <= bounds("Sign out").top)
        compose.onNode(hasText(PrivacySentence) and hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun withoutPresenceReportingThePrivacySentenceIsLeftOut() {
        permissions = """["alarm.view"]"""
        openAwayAlarmSettings()

        compose.onNodeWithText("Report when I’m away").assertDoesNotExist()
        compose.onNodeWithText(PrivacySentence).assertDoesNotExist()
    }

    private fun openAwayAlarmSettings() {
        ackAllSupported = true
        showHome(presence = presenceCoordinator())
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications")
    }

    private fun bounds(text: String) =
        compose.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    @Test
    fun aRefusedCapabilityCheckKeepsReportingUntilTheGrantIsReallyGone() {
        permissions = """["presence.report"]"""
        val enrollment = MemoryAlarmEnrollmentStore()
        enrollment.update {
            AlarmEnrollment(true, AlarmHome.of(10.0, 20.0), homeId = "synthetic-home", account = alarmAccountKey(origin, Actor))
        }
        val presence = presenceCoordinator(enrollment)
        showHome(BudgetToken.replace("[\"budget.view\"]", "[\"budget.view\",\"presence.report\"]"), presence = presence)
        awaitRequest { fences == 1 && viewModel.devicePairing?.presenceCredential() != null && !isChecking() }

        // A refused session, a failed check, and a 401 on the features probe, which reads like an older server.
        for ((features, status) in listOf(200 to 401, 200 to 503, 401 to 200, 403 to 200, 200 to 401)) {
            featuresStatus = features
            capabilitiesStatus = status
            val probes = requests.count { it.path == "/api/auth/features" }
            compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
            awaitRequest { requests.count { it.path == "/api/auth/features" } > probes && !isChecking() }
            compose.runOnIdle {
                assertEquals(0, fenceClears)
                assertTrue(presence.reportingIntent)
                assertTrue(presence.ui.value.visible)
            }
        }

        featuresStatus = 200
        capabilitiesStatus = 200
        permissions = "[]"
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitRequest { fenceClears > 0 }
        compose.runOnIdle {
            assertFalse(presence.reportingIntent)
            assertNull(enrollment.read().home)
        }
    }

    @Test
    fun aManagerRemovesThisPhoneAndItStopsClaimingThatItReports() {
        permissions = """["alarm.view","alarm.control","system.manage_users","presence.report"]"""
        val enrollment = MemoryAlarmEnrollmentStore()
        enrollment.update {
            AlarmEnrollment(true, AlarmHome.of(10.0, 20.0), homeId = "synthetic-home", account = alarmAccountKey(origin, Actor))
        }
        val presence = presenceCoordinator(enrollment)
        devicesReplies += HestiaResponse(200, """{"devices":[$ThisPhone,$Tablet]}""")
        devicesReplies += HestiaResponse(200, """{"devices":[$Tablet]}""")
        showHome(BudgetToken.replace("[\"budget.view\"]", "[\"budget.view\",\"presence.report\"]"), presence = presence)
        awaitAction("Alarm")
        awaitRequest { viewModel.devicePairing?.presenceCredential() != null && presence.ui.value.visible }
        compose.runOnIdle { assertEquals(AlarmRepair.None, presence.ui.value.repair) }
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("Presence devices")
        compose.onNodeWithText("Presence devices").performClick()
        awaitText("Synthetic Phone")
        compose.onNodeWithText("fixture-manager · Android").assertIsDisplayed()
        compose.onNodeWithText("Last seen", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Silent").assertIsDisplayed()
        compose.onNodeWithText("Not reported yet").assertIsDisplayed()

        compose.onAllNodesWithText("Remove")[0].performClick()
        compose.onNodeWithText("Remove this device?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onAllNodesWithText("Remove")[0].performClick()
        compose.onNode(hasText("Remove") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { devicesReplies.isEmpty() }
        awaitText("The alarm is now armed.")
        compose.onNodeWithText("Synthetic Phone").assertDoesNotExist()
        compose.onNodeWithText("Synthetic Tablet").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, requests.count { it.path == HestiaAlarmDevicesUnenrollPath })
            assertEquals(AlarmRepair.PairAgain, presence.ui.value.repair)
            assertFalse(presence.ui.value.reporting)
            assertTrue(presence.reportingIntent)
        }
        compose.onNodeWithContentDescription("Back").performClick()
        awaitText("Mode")
    }

    @Test
    fun thePresenceDevicesScreenShowsFailuresAndAnEmptyList() {
        devicesReplies += HestiaResponse(503)
        devicesReplies += HestiaResponse(200, """{"devices":[]}""")
        devicesReplies += HestiaResponse(404)
        showHome()
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("Presence devices")
        compose.onNodeWithText("Presence devices").performClick()
        awaitText("Couldn’t load presence devices. Try again.")
        compose.onNodeWithText("Try again").performClick()
        awaitText("No devices report presence yet.")
        compose.onNodeWithContentDescription("Back").performClick()
        awaitText("Mode")
        compose.onNodeWithText("Presence devices").performClick()
        awaitText("Your server doesn’t support this yet.")
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        awaitText("The alarm is not armed")
    }

    @Test
    fun aFailedAlarmReadStillLeadsToThePresenceDevices() {
        alarmStatusCode = 503
        devicesReplies += HestiaResponse(200, """{"devices":[$Tablet]}""")
        showHome()
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("Presence devices")
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("Presence devices").performClick()
        awaitText("Synthetic Tablet")
    }

    @Test
    fun aRefusedModeChangeSaysSoAndLosingControlDisablesTheControls() {
        alarmModeCode = 403
        openAlarm()
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { viewModel.alarm.ui.value?.failure == HestiaAlarmFailure.ModeRefused && !isChecking() }
        compose.onNodeWithText("The server refused the change.").assertIsDisplayed()
        compose.onNodeWithText("Acknowledge").assertIsDisplayed()

        permissions = """["ioc.view","alarm.view","system.manage_users"]"""
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { viewModel.alarm.ui.value?.canControl == false }
        compose.onNodeWithText("The server refused the change.").assertIsDisplayed()
        compose.onNodeWithText("The alarm is not armed").assertIsDisplayed()
        compose.onNodeWithText("Armed").assertIsNotEnabled()
        compose.onNodeWithText("Acknowledge").assertDoesNotExist()
        compose.runOnIdle { assertNull(viewModel.ui.value.message) }
    }

    @Test
    fun lostAlarmAccessClosesTheScreenAndHomeSaysWhy() {
        alarmModeCode = 403
        openAlarm()
        permissions = """["ioc.view","system.manage_users","alarm.control"]"""
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { viewModel.alarm.ui.value == null }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithText("Rooms").assertIsDisplayed()

        // A foreground check that repeats the answer keeps the explanation.
        compose.runOnIdle {
            viewModel.onAppForeground()
            viewModel.openDevicePairing()
        }
        awaitRequest { !isChecking() }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()

        // A check that confirms the access is back takes it away.
        permissions = """["alarm.view","system.manage_users"]"""
        compose.runOnIdle { viewModel.openDevicePairing() }
        awaitAction("Alarm")
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
    }

    @Test
    fun refusedHomeCommandAndLostAlarmAccessKeepEachOthersMessage() {
        discoveryReply = SwitchDiscovery
        controlCode = 200
        alarmModeCode = 403
        openAlarm()

        fun loseAlarmAccess() {
            permissions = """["ioc.view","system.manage_users","alarm.control"]"""
            compose.onNodeWithText("Armed").performClick()
            compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
            awaitRequest { viewModel.alarm.ui.value == null }
            compose.onNodeWithText(NoPermission).assertIsDisplayed()
        }

        fun restoreAlarmAccess() {
            permissions = ManagerPermissions
            compose.runOnIdle { viewModel.openDevicePairing() }
            awaitAction("Alarm")
        }

        // A command on Home that succeeds dismisses the lost-alarm notice.
        loseAlarmAccess()
        compose.runOnIdle { viewModel.setSwitch("7", null, true) }
        awaitRequest { requests.any { it.path == "/api/control" } && !viewModel.ui.value.isBusy }
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
        compose.runOnIdle { assertNull(viewModel.ui.value.message) }

        // Refreshing Home also dismisses the lost-alarm notice.
        restoreAlarmAccess()
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
        loseAlarmAccess()
        compose.runOnIdle { viewModel.refreshHome() }
        awaitRequest { !viewModel.ui.value.isBusy }
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
        compose.runOnIdle { assertNull(viewModel.ui.value.message) }

        // A background reload losing room access does not clear the lost-alarm notice.
        restoreAlarmAccess()
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
        loseAlarmAccess()
        discoveryReply = HestiaResponse(403)
        homeFrames.trySend(emptySet())
        awaitRequest { (viewModel.ui.value.page as? HestiaConnectionPage.Home)?.summary == null }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        discoveryReply = SwitchDiscovery
        restoreAlarmAccess()
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
        compose.runOnIdle { viewModel.refreshHome() }
        awaitRequest {
            (viewModel.ui.value.page as? HestiaConnectionPage.Home)?.summary != null && !viewModel.ui.value.isBusy
        }

        // A refused device command on Home keeps its message even after alarm access comes back.
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
        loseAlarmAccess()
        controlCode = 403
        compose.runOnIdle { viewModel.setSwitch("7", null, true) }
        awaitRequest { viewModel.ui.value.switchControlDenied && !viewModel.ui.value.isBusy }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        restoreAlarmAccess()
        compose.onNodeWithText(NoPermission).assertIsDisplayed()

        // Losing alarm access while the refused command's message is shown still keeps it when alarm access returns.
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
        loseAlarmAccess()
        restoreAlarmAccess()
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.runOnIdle { viewModel.refreshHome() }
        awaitRequest { !viewModel.ui.value.isBusy }
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
    }

    @Test
    fun aQuietAccessCheck401EndsTheSessionOnce() {
        val sessions = sessionStore()
        showHome(deviceToken = BudgetToken, sessions = sessions)
        enableAlarmNotifications()
        openAlarmScreen()
        awaitRequest { alarmStreams == 1 }

        capabilitiesStatus = 401
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.SignIn }
        compose.onNodeWithText("Your session ended. Sign in again.").assertIsDisplayed()
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.runOnIdle {
            assertNull(viewModel.alarm.ui.value)
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
            assertTrue(requests.none { it.path == "/api/logout" || it.path == "/api/budget/receipts/device-token/revoke" })
            assertEquals(HestiaInstallationSessionRead.Missing, runBlocking { sessions.read() })
        }
    }

    @Test
    fun losingUserManagementClosesOnlyTheDeviceListAndKeepsNotifications() {
        ackAllSupported = true
        permissions = """["alarm.view","alarm.control","system.manage_users"]"""
        devicesReplies += HestiaResponse(200, """{"devices":[$Tablet]}""")
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()
        compose.onNodeWithText("Presence devices").performClick()
        awaitText("Synthetic Tablet")
        compose.onNodeWithText("Remove").performClick()
        awaitText("Remove this device?")

        permissions = """["alarm.view","alarm.control"]"""
        devicesReplies += HestiaResponse(403)
        val checks = capabilityChecks()
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { viewModel.alarm.devices.ui.value == null }
        assertTrue(capabilityChecks() > checks)
        awaitText("The alarm is not armed")
        val listed = requests.count { it.path == HestiaAlarmDevicesPath }
        compose.onNodeWithText("Presence devices").assertDoesNotExist()
        compose.onNodeWithText("Remove this device?").assertDoesNotExist()
        compose.onNodeWithText("Acknowledge").assertIsDisplayed()
        compose.runOnIdle {
            viewModel.alarm.devices.refresh()
            viewModel.alarm.devices.confirmRemoval()
            viewModel.alarm.devices.open()
            assertNull(viewModel.alarm.devices.ui.value)
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
            assertEquals(listed, requests.count { it.path == HestiaAlarmDevicesPath })
            assertFalse(requests.any { it.path == HestiaAlarmDevicesUnenrollPath })
        }
        val reads = requests.count { it.path == HestiaAlarmStatusPath }
        val settled = capabilityChecks()
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { requests.count { it.path == HestiaAlarmStatusPath } > reads }
        awaitRequest { capabilityChecks() > settled }
        // Only the regular check: the answer it confirms starts no further one.
        assertEquals(settled + 1, capabilityChecks())
    }

    @Test
    fun losingAlarmControlAndThenViewWhileTheAlarmIsOpenNeedsNoRefusal() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["ioc.view","alarm.view","alarm.control"]"""
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()
        compose.onNodeWithText("Acknowledge").assertIsDisplayed()
        // With the live stream there is no poll for data.
        awaitRequest { alarmStreams == 1 }

        // A check that fails changes nothing.
        capabilitiesStatus = 503
        var checks = capabilityChecks()
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { capabilityChecks() > checks }
        compose.onNodeWithText("Acknowledge").assertIsDisplayed()

        capabilitiesStatus = 200
        permissions = """["ioc.view","alarm.view"]"""
        compose.mainClock.advanceTimeBy(31_000)
        awaitText("You can view the alarm but not change it.")
        compose.onNodeWithText("Acknowledge").assertDoesNotExist()
        compose.onNodeWithText("Armed").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(pushStore.enabled) }

        permissions = """["ioc.view"]"""
        checks = capabilityChecks()
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { capabilityChecks() > checks && viewModel.alarm.ui.value == null }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithText("Rooms").assertIsDisplayed()
    }

    @Test
    fun aMemberOpensTheAlarmOnAServerWithoutDeviceExchange() {
        ackAllSupported = true
        deviceExchange = false
        role = "viewer"
        permissions = """["alarm.view"]"""
        openAlarm()
        awaitText("You can view the alarm but not change it.")
        compose.runOnIdle {
            val state = checkNotNull(viewModel.devicePairing).state.value
            assertTrue(state.requiresUpdate)
            assertFalse(state.canPair)
            assertFalse(state.canReadNativeBudget)
        }
    }

    @Test
    fun aRefusedSessionOnTheAlarmScreenAsksForANewSignInAndSaysWhy() {
        alarmModeCode = 401
        openAlarm()
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { viewModel.alarm.ui.value == null }
        compose.onNodeWithText("Your session ended. Sign in again.").assertIsDisplayed()
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.onNodeWithContentDescription("Alarm").assertDoesNotExist()
    }

    @Test
    fun losingOnlyAlarmControlKeepsAlarmNotificationsAndDeletesNoFcmToken() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["ioc.view","alarm.view","alarm.control"]"""
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()
        awaitRequest { alarmStreams == 1 }

        permissions = """["ioc.view","alarm.view"]"""
        val checks = capabilityChecks()
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { capabilityChecks() > checks }
        awaitText("You can view the alarm but not change it.")
        compose.onNodeWithText("Acknowledge").assertDoesNotExist()
        compose.onNodeWithText("Armed").assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
        }
    }

    @Test
    fun a401PlusAFailedCapabilityCheckHidesTheAlarmButton() {
        showHome()
        compose.onNodeWithText("Rooms").assertIsDisplayed()
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").assertIsDisplayed()

        // An unresolved 403/refusal followed by a 401 capability check clears alarm access.
        capabilitiesStatus = 401
        var checks = capabilityChecks()
        compose.runOnIdle {
            val pairing = checkNotNull(viewModel.devicePairing)
            pairing.onAlarmRefused()
            pairing.recheckAlarm()
        }
        awaitRequest { capabilityChecks() > checks && checkNotNull(viewModel.devicePairing).state.value.isChecking == false }
        compose.runOnIdle {
            val state = checkNotNull(viewModel.devicePairing).state.value
            assertEquals(HestiaDevicePairingDenial.SignInRequired, state.denial)
            assertFalse(state.canViewAlarm)
            assertFalse(state.alarmKnown)
        }

        // A subsequent failed capability check (503) keeps the Alarm button hidden while still on Home.
        capabilitiesStatus = 503
        checks = capabilityChecks()
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitRequest { capabilityChecks() > checks && checkNotNull(viewModel.devicePairing).state.value.isChecking == false }
        compose.onNodeWithText("Rooms").assertIsDisplayed()
        compose.onNodeWithContentDescription("Alarm").assertDoesNotExist()
        compose.runOnIdle {
            val state = checkNotNull(viewModel.devicePairing).state.value
            assertFalse(state.canViewAlarm)
            assertFalse(state.alarmKnown)
            assertTrue(state.alarmRecheckRequired)
        }
    }

    @Test
    fun anOpenConfirmationDialogFollowsQuietAccessChecks() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["ioc.view","alarm.view","alarm.control"]"""
        openAlarm()
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).assertIsDisplayed()

        // While alarm.control stays granted, the quiet check leaves the confirmation open.
        var checks = capabilityChecks()
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { capabilityChecks() > checks }
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).assertIsDisplayed()

        // Losing alarm.control closes the confirmation dialog immediately.
        permissions = """["ioc.view","alarm.view"]"""
        checks = capabilityChecks()
        compose.mainClock.advanceTimeBy(31_000)
        awaitRequest { capabilityChecks() > checks }
        awaitText("You can view the alarm but not change it.")
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        compose.runOnIdle { assertNull(viewModel.alarm.ui.value?.pendingConfirmation) }
    }

    @Test
    fun aCheckFromBeforeARefusalCannotBringTheAlarmBack() {
        openAlarm()
        val held = CompletableDeferred<Unit>()
        heldCapabilities = held
        alarmStatusCode = 403
        var checks = capabilityChecks()
        compose.runOnIdle { viewModel.alarm.refresh() }
        awaitRequest { capabilityChecks() > checks }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithText("Mode").assertDoesNotExist()
        compose.onNodeWithText("Presence devices").assertDoesNotExist()

        // Refused twice more while that check, which still saw the grant, is held: it is neither cancelled nor repeated.
        val second = CompletableDeferred<Unit>()
        heldCapabilities = second
        permissions = """["ioc.view"]"""
        checks = capabilityChecks()
        compose.runOnIdle {
            repeat(2) {
                checkNotNull(viewModel.devicePairing).onAlarmRefused()
                checkNotNull(viewModel.devicePairing).recheckAlarm()
            }
        }
        repeat(5) { settle() }
        assertEquals(checks, capabilityChecks())
        alarmStatusCode = 200
        held.complete(Unit)
        awaitRequest { capabilityChecks() == checks + 1 }
        repeat(5) { settle() }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithText("Mode").assertDoesNotExist()

        second.complete(Unit)
        awaitRequest { viewModel.alarm.ui.value == null }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithText("Rooms").assertIsDisplayed()
    }

    @Test
    fun aFailedCheckAfterARefusalKeepsTheScreenOpenUntilOneSucceeds() {
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()
        alarmStatusCode = 403
        capabilitiesStatus = 500
        val checks = capabilityChecks()
        compose.runOnIdle { viewModel.alarm.refresh() }
        awaitRequest { capabilityChecks() > checks && !isChecking() }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithText("Mode").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
        }

        alarmStatusCode = 200
        capabilitiesStatus = 200
        compose.onNodeWithText("Try again").performClick()
        awaitRequest { viewModel.alarm.ui.value?.status != null }
        compose.onNodeWithText("The alarm is not armed").assertIsDisplayed()
        compose.onNodeWithText("Presence devices").assertIsDisplayed()
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
    }

    @Test
    fun aFailedRecheckAfterAMemberWriteRefusalWithdrawsReadAndControlUntilRetrySucceeds() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["alarm.view","alarm.control"]"""
        showHome()
        enableAlarmNotifications()
        openAlarmScreen()

        alarmModeCode = 403
        capabilitiesStatus = 503
        val checks = capabilityChecks()
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { capabilityChecks() > checks && !isChecking() }
        compose.runOnIdle {
            val pairing = checkNotNull(viewModel.devicePairing)
            val state = pairing.state.value
            assertFalse(state.canViewAlarm)
            assertFalse(state.canControlAlarm)
            assertFalse(state.supportsAlarm0103)
            assertNull(pairing.alarmAccess())
            val before = requests.size
            viewModel.alarm.refreshLive()
            viewModel.alarm.acknowledge("e1")
            viewModel.alarm.requestMode(AlarmMode.Armed)
            viewModel.alarm.confirmPendingMode()
            viewModel.alarm.requestAcknowledgeAll()
            viewModel.alarm.confirmAcknowledgeAll()
            assertEquals(before, requests.size)
        }
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
        }
        compose.onNodeWithText("Door opened").assertDoesNotExist()
        compose.onNodeWithText(NoPermission).assertIsDisplayed()

        capabilitiesStatus = 200
        compose.onNodeWithText("Try again").performClick()
        awaitText("The alarm is not armed")
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            val methods = requests.filter { it.path == HestiaAlarmPushTokenPath }.map { it.method }
            assertEquals(listOf("POST"), methods)
        }
        compose.onNodeWithText("Acknowledge").performClick()
        awaitText("Acknowledged", substring = true)
    }

    @Test
    fun aRefusedCapabilityCheckClosesTheAlarmAndHomeSaysWhy() {
        alarmModeCode = 403
        showHome()
        enableAlarmNotifications()
        awaitRequest { pushStore.registeredFingerprint != null }
        openAlarmScreen()
        capabilitiesStatus = 403
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { viewModel.alarm.ui.value == null }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
            assertEquals(listOf("POST"), requests.filter { it.path == HestiaAlarmPushTokenPath }.map { it.method })
        }
    }

    private fun openAlarm() {
        showHome()
        openAlarmScreen()
    }

    private fun openRefusedMemberAlarm() {
        ackAllSupported = true
        role = "viewer"
        permissions = """["alarm.view","alarm.control"]"""
        alarmStatusCode = 403
        showHome()
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitRequest { requests.count { it.path == HestiaAlarmStatusPath } == 2 && !isChecking() }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
    }

    private fun openAlarmScreen() {
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
    }

    private fun isChecking() = checkNotNull(viewModel.devicePairing).state.value.isChecking

    private fun capabilityChecks() = requests.count { it.path == "/api/me/capabilities" }

    private fun alarmPaths() = requests.map { it.path }.filter { it.startsWith("/api/alarm/") }.toSet()

    private fun assertAlarmHidden() {
        awaitAction("Settings")
        awaitRequest { checkNotNull(viewModel.devicePairing).state.value.alarmKnown }
        compose.onNodeWithContentDescription("Alarm").assertDoesNotExist()
        compose.runOnIdle {
            viewModel.openAlarmFromNotification()
            viewModel.alarm.devices.open()
            push.setEnabled(true)
        }
        compose.onNodeWithText("Mode").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Alarm notifications").assertDoesNotExist()
        compose.runOnIdle { assertTrue(alarmPaths().isEmpty()) }
    }

    private fun enableAlarmNotifications() {
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Alarm notifications")
        compose.runOnIdle {
            assertFalse(push.ui.value.enabled)
            assertFalse(requests.any { it.path == HestiaAlarmPushTokenPath })
        }
        compose.onNodeWithText("Alarm notifications").performScrollTo().performClick()
        awaitRequest { requests.any { it.path == HestiaAlarmPushTokenPath } }
        compose.onNodeWithText("Done").performClick()
    }

    @Test
    fun aRefusedSessionOnThePresenceDevicesExpiresTheLoginAndKeepsTheDeviceToken() {
        devicesReplies += HestiaResponse(401)
        showHome(BudgetToken)
        awaitAction("Alarm")
        awaitRequest { viewModel.devicePairing?.hasPairedDevice() == true }
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("Presence devices")
        compose.onNodeWithText("Presence devices").performClick()
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.SignIn }
        compose.runOnIdle {
            assertTrue(requests.none { it.path == "/api/budget/receipts/device-token/revoke" || it.path == "/api/logout" })
        }
        // The device token outlives the session.
        compose.runOnIdle { viewModel.signIn(Actor, "synthetic-password") }
        awaitRequest { viewModel.devicePairing?.hasPairedDevice() == true }
    }

    private fun presenceCoordinator(
        store: AlarmEnrollmentStore = MemoryAlarmEnrollmentStore(),
        location: () -> Boolean = { true },
        locator: AlarmLocator = AlarmLocator { null },
    ) = AlarmPresenceCoordinator(
        store = store,
        geofence = object : AlarmGeofenceMonitor {
            override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true.also { fences++ }
            override fun clear() {
                fenceClears++
            }
        },
        scheduler = object : AlarmRefreshScheduler {
            override fun ensure() = Unit
            override fun cancel() = Unit
            override fun deliverSoon() = Unit
        },
        locator = locator,
        reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Skipped },
        scope = requestScope,
        locationGranted = location,
    )

    private fun sessionStore(): HestiaInstallationSessionStore {
        val keys = object : HestiaInstallationSessionKeys {
            private var key: SecretKey? = null
            override fun current(): SecretKey? = key
            override fun getOrCreate(): SecretKey = key ?: SecretKeySpec(ByteArray(32), "AES").also { key = it }
            override fun delete() {
                key = null
            }
        }
        return HestiaInstallationSessionStore(files.newFolder(), keys)
    }

    private fun showHome(
        deviceToken: String? = null,
        sessions: HestiaInstallationSessionStore? = null,
        presence: AlarmPresenceCoordinator? = null,
        beforeSignIn: () -> Unit = {},
    ) {
        show(deviceToken, sessions, presence)
        // A session store is read off the main thread before the address can be edited.
        awaitRequest { !viewModel.ui.value.isBusy }
        compose.runOnIdle {
            viewModel.editAddress(origin.address)
            viewModel.connect()
        }
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.runOnIdle {
            beforeSignIn()
            viewModel.signIn(Actor, "synthetic-password")
        }
    }

    private fun show(
        deviceToken: String? = null,
        sessions: HestiaInstallationSessionStore? = null,
        presence: AlarmPresenceCoordinator? = null,
    ) {
        val keys = object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }
        val storage = HestiaDeviceCredentialStore(files.newFolder(), keys)
        if (deviceToken != null) {
            val session = HestiaSession(origin, Actor, "fixture-installation")
            val credential = checkNotNull(
                HestiaDeviceCredential.fromExchange(session, Json.parseToJsonElement(deviceToken) as JsonObject),
            )
            runBlocking { check(storage.save(credential)) }
        }
        val attempts = FileHestiaDevicePairingAttemptStore(files.newFolder())
        val transport = HestiaTransport(::reply)
        val api = HestiaApi(
            transport,
            HestiaEventSource { _, _ -> flow { for (frame in homeFrames) emit(frame) } },
            HestiaAlarmEventSource { _, _ ->
                flow {
                    alarmStreams++
                    try {
                        awaitCancellation()
                    } finally {
                        stoppedAlarmStreams++
                    }
                }
            },
        )
        val messaging = object : AlarmPushMessaging {
            override val configured get() = fcmInBuild
            override val available get() = fcmInBuild
            override suspend fun token(): String = "fixture-fcm-token"
            override suspend fun deleteToken() {
                check(!fcmDeleteFails)
                heldFcmDelete?.await()
                fcmDeletes++
            }
        }
        push = AlarmPushCoordinator(
            pushStore,
            messaging,
            HestiaAlarmPushApi(transport),
            requestScope,
        ) { true }
        viewModel = HestiaConnectionViewModel(api, requestScope, sessions, presence, push) { scope, exchange ->
            HestiaDevicePairingController(
                scope,
                storage,
                attempts,
                exchange,
                presenceIntent = { presence?.reportingIntent == true },
                presenceReady = { presence?.enrollmentReady == true },
                scheduleRevocations = {},
            )
        }
        compose.setContent {
            MaterialTheme { HestiaConnectionScreen(viewModel, onReceipts = {}) }
        }
    }

    private suspend fun reply(request: HestiaRequest): HestiaResponse {
        requests += request
        // A held answer is the one from when it was asked for.
        val granted = permissions
        val capStatus = capabilitiesStatus
        if (request.path == "/api/me/capabilities") heldCapabilities?.await()
        if (request.path == HestiaAlarmPushTokenPath && request.method == "DELETE") heldDelete?.await()
        return when (request.path) {
            "/api/whoami" -> if (request.bearerToken == null || request.bearerToken == RejectedSession) HestiaResponse(401)
            else HestiaResponse(200, """{"user":"$Actor","role":"$role"}""")
            "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Session"}""")
            "/api/discovery" -> discoveryReply
            "/api/control" -> HestiaResponse(controlCode, """{"ok":true,"sent":"7e00"}""")
            "/api/auth/features" -> HestiaResponse(
                featuresStatus,
                if (presenceOnlySupported && request.contractVersion == HestiaPresenceOnlyExchangeContract) {
                    """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"device_token_presence_only":true,"device_token_renewal_retry":true}"""
                } else if (!deviceExchange) {
                    """{"auth_contract":2,"features":["capabilities"],"qr_origin":null,"budget_native_edit":false,"budget_delegated_read":false,"receipt_device_group_detail":false,"receipt_device_evidence":false,"receipt_device_transaction_search":false}"""
                } else if (ackAllSupported && request.contractVersion == HestiaAlarmAckAllContract) {
                    """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_native_edit":false,"budget_delegated_read":false,"receipt_device_group_detail":false,"receipt_device_evidence":$receiptDeviceEvidence,"receipt_device_transaction_search":false}"""
                } else {
                    """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null}"""
                },
            )
            "/api/me/capabilities" -> HestiaResponse(
                capStatus,
                """{"user":"$Actor","installation_permissions":$granted,
                  "own_budget":$ownBudget,
                  "delegated_receipts":null}""",
            )
            "/api/budget/receipts/device-token/revoke" -> HestiaResponse(200, """{"ok":true}""")
            "/api/auth/device-token" -> HestiaResponse(
                200,
                """{"token":"hdt1.${"p".repeat(40)}","token_id":"presence-slot","scope":"receipts","actor":"$Actor",
                    "owner":"$Actor","owner_key":"${"C".repeat(43)}","issued_permissions":["presence.report"],
                    "expires_at":"2099-01-03T00:00:00Z"}""".trimIndent(),
            )
            HestiaAlarmStatusPath -> HestiaResponse(alarmStatusCode, """{"mode":"auto","mode_set_by":null,"mode_set_at":1,
                "effective_armed":false,"household":"occupied","members":[{"username":"$Actor","presence":"home"}],
                "last_event":null}""")
            HestiaAlarmEventsPath -> HestiaResponse(
                200,
                """{"events":[${if (ackAllDone) Acked else Fired}],"next_cursor":null}""",
            )
            HestiaAlarmAckPath -> HestiaResponse(200, """{"ok":true,"event":$Acked}""")
            HestiaAlarmAckAllPath -> {
                ackAllDone = true
                HestiaResponse(200, """{"ok":true,"acknowledged":1}""")
            }
            HestiaAlarmModePath -> HestiaResponse(alarmModeCode, """{"ok":true,"mode":"armed","effective_armed":true,"household":"occupied"}""")
            HestiaAlarmDevicesPath -> devicesReplies.removeFirst()
            HestiaAlarmDevicesUnenrollPath -> HestiaResponse(
                200, """{"ok":true,"device_id":"view-slot","username":"$Actor","effective_armed":true}""",
            )
            HestiaAlarmPushTokenPath -> HestiaResponse(pushTokenCode, """{"ok":true}""")
            "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
            else -> error("Unexpected route ${request.path}")
        }
    }

    /** Requests run on the main looper, which waitUntil does not drain for plain coroutines. */
    private fun awaitRequest(condition: () -> Boolean) {
        repeat(200) {
            compose.waitForIdle()
            if (condition()) return
            settle()
        }
        throw AssertionError("Condition not met")
    }

    /** Advances the main looper, with real time for storage on the IO dispatcher. */
    private fun settle() {
        Thread.sleep(10)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        compose.waitForIdle()
    }

    private fun awaitAction(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitText(label: String, substring: Boolean = false) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(label, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private companion object {
        const val Actor = "fixture-manager"
        const val ManagerPermissions = """["ioc.view","alarm.view","alarm.control","system.manage_users"]"""
        const val NoPermission = "You don’t have permission to use this feature."
        const val PrivacySentence =
            "Your home location stays on this phone. Vesta only tells hestia whether you’re home or away."
        const val Session = "fixture-session"
        const val RejectedSession = "fixture-rejected-session"
        const val Fired = """{"id":"e1","node":1,"kind":"door","occurred_at":1700000000,"state":"fired","acked_by":null,"acked_at":null}"""
        const val Acked = """{"id":"e1","node":1,"kind":"door","occurred_at":1700000000,"state":"fired","acked_by":"fixture-manager","acked_at":1700000100}"""
        const val ThisPhone = """{"device_id":"view-slot","username":"fixture-manager","device_name":"Synthetic Phone",
            "platform":"android","state":"away","last_seen_at":1800000000,"enrolled_at":1799000000,"silent":true}"""
        const val Tablet = """{"device_id":"other-slot","username":"fixture-other","device_name":"Synthetic Tablet",
            "platform":null,"state":null,"last_seen_at":null,"enrolled_at":1799000000,"silent":false}"""
        val BudgetToken = """
            {"token":"hdt1.${"v".repeat(40)}","token_id":"view-slot","scope":"device","actor":"$Actor",
             "owner":"$Actor","owner_key":"${"C".repeat(43)}","issued_permissions":["budget.view"],
             "expires_at":"2099-01-03T00:00:00Z"}
        """.trimIndent()
        val SwitchDiscovery = HestiaResponse(
            200,
            """{"summary":{"total":1,"confirmed":1,"unknown":0},"devices":{"7":{"type":"light","switch":false,"endpoints":null}}}""",
        )
    }
}
