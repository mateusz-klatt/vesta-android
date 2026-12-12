package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.security.KeyStoreException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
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
    @get:Rule val compose = createComposeRule()
    @get:Rule val files = TemporaryFolder()

    private lateinit var requestScope: CoroutineScope
    private val requests = mutableListOf<HestiaRequest>()
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private var permissions = """["alarm.view","alarm.control","system.manage_users"]"""
    private var ownBudget = """{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}"""
    private lateinit var viewModel: HestiaConnectionViewModel
    private lateinit var push: AlarmPushCoordinator
    private lateinit var devices: HestiaDeviceCredentialStore
    private lateinit var deviceDirectory: java.io.File
    private val otherServer = checkNotNull(HestiaOrigin.parse("https://other.example.test"))
    private var otherServerStatus = 200
    private var unreachable: HestiaOrigin? = null
    private var deviceVaultLocked = false
    private var deviceVaultHeld: java.util.concurrent.CountDownLatch? = null
    private val pushStore = MemoryAlarmPushPreferences("0b7c2f7e-1d2a-4b4e-9c55-3a1f0e2d4c6b")
    private var fcmDeletes = 0
    private var fcmDeleteFails = false
    private var capabilitiesStatus = 200
    private var featuresStatus = 200
    private var heldCapabilities: CompletableDeferred<Unit>? = null
    private var heldDelete: CompletableDeferred<Unit>? = null
    private var alarmStatusCode = 200
    private var alarmModeCode = 200
    private val devicesReplies = ArrayDeque<HestiaResponse>()
    private var fences = 0
    private var fenceClears = 0
    private var heldFcmDelete: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        HestiaSignIns.account = null
    }

    @After
    fun tearDown() {
        requestScope.cancel()
    }

    @Test
    fun theAlarmActionOpensStatusEventsAndAcknowledgesOnce() {
        showHome()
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
    fun withoutAlarmControlTheScreenIsReadOnly() {
        permissions = """["alarm.view","system.manage_users"]"""
        showHome()
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("You can view the alarm but not change it.")
        compose.onNodeWithText("Acknowledge").assertDoesNotExist()
        compose.onNodeWithText("Presence devices").assertDoesNotExist()
        compose.onNodeWithText("Armed").performClick()
        compose.onNodeWithText("Arm the alarm?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, requests.count { it.path == HestiaAlarmModePath }) }
    }

    @Test
    fun withoutAlarmViewOrOnAnOlderServerTheAlarmIsHidden() {
        // alarm.view alone is not enough: hestia also requires system.manage_users.
        permissions = """["ioc.view","alarm.view","alarm.control"]"""
        showHome()
        awaitAction("Settings")
        awaitRequest { checkNotNull(viewModel.devicePairing).state.value.alarmKnown }
        compose.onNodeWithContentDescription("Alarm").assertDoesNotExist()
        compose.runOnIdle { viewModel.openAlarmFromNotification() }
        compose.onNodeWithText("Mode").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Alarm notifications").assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.none { it.path.startsWith("/api/alarm/") }) }

        // The tap is dropped: a later grant shows the toggle but does not open the screen unasked.
        permissions = """["alarm.view","system.manage_users"]"""
        compose.runOnIdle { checkNotNull(viewModel.devicePairing).refresh() }
        awaitText("Alarm notifications")
        compose.onNodeWithText("Mode").assertDoesNotExist()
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
        compose.onNodeWithText("Unpair device").performScrollTo().performClick()
        compose.onNode(hasText("Unpair device") and hasAnyAncestor(isDialog())).performClick()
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
    fun aSignOutResumedInANewProcessSendsTheOwedDeleteBeforeTheLogout() {
        val sessions = sessionStore()
        runBlocking {
            check(sessions.save(HestiaSession(origin, Actor, Session)))
            check(sessions.beginSignOut(HestiaSignOutDestination.SignIn))
        }
        pushStore.unregisterOwed = alarmAccountKey(origin, Actor)
        show(sessions = sessions)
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

    private fun enrolledAt(owner: HestiaOrigin) = MemoryAlarmEnrollmentStore().apply {
        update {
            AlarmEnrollment(
                reporting = true, home = AlarmHome.of(10.0, 20.0), lastPlace = AlarmPlace.Away, homeId = "synthetic-home",
                account = alarmAccountKey(owner, Actor),
            )
        }
    }

    private fun turnAlertsOnAt(owner: HestiaOrigin) {
        pushStore.enabled = true
        pushStore.account = alarmAccountKey(owner, Actor)
        pushStore.origin = owner.address
        pushStore.registeredFingerprint = "fixture-fingerprint"
    }

    private fun savedLoginAt(owner: HestiaOrigin) = sessionStore().also {
        runBlocking { check(it.save(HestiaSession(owner, Actor, Session))) }
    }

    /** A phone whose login the server rejected: the device token, away reports and alerts outlive it. */
    private fun showAddressAfterARejectedLogin(
        sessions: HestiaInstallationSessionStore? = null,
        owner: HestiaOrigin = origin,
    ): MemoryAlarmEnrollmentStore {
        val enrollment = enrolledAt(owner)
        turnAlertsOnAt(owner)
        show(PresenceToken, sessions, presenceCoordinator(enrollment), deviceOrigin = owner)
        awaitRequest { viewModel.ui.value.page == HestiaConnectionPage.Address && !viewModel.ui.value.isBusy }
        return enrollment
    }

    private fun connect(server: HestiaOrigin) = compose.runOnIdle {
        viewModel.editAddress(server.address)
        viewModel.connect()
    }

    @Test
    fun connectingToAnotherServerEndsWhatThePreviousOneKnows() {
        val enrollment = showAddressAfterARejectedLogin()
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && !viewModel.ui.value.isBusy }
        awaitRequest { fcmDeletes == 1 }
        compose.runOnIdle {
            assertEquals(otherServer, (viewModel.ui.value.page as HestiaConnectionPage.Home).origin)
            assertEquals(otherServer.address, viewModel.ui.value.address)
            assertFalse(enrollment.read().reporting)
            assertNull(enrollment.read().home)
            assertNull(enrollment.read().lastPlace)
            assertTrue(fenceClears > 0)
            assertFalse(pushStore.enabled)
            assertNull(pushStore.registeredFingerprint)
            assertTrue(requests.none { it.origin == otherServer && it.bearerToken != null })
        }
        // The device token is owed a revoke at its own server.
        runBlocking {
            assertEquals(HestiaDeviceCredentialRead.Missing, devices.readInstalled())
            assertEquals(listOf(origin), devices.readRevocations().credentials.map { it.origin })
        }
    }

    @Test
    fun connectingToTheSameServerOrAnUnreachableOneKeepsEverything() {
        val enrollment = showAddressAfterARejectedLogin()
        val before = enrollment.read()
        otherServerStatus = 503
        connect(otherServer)
        awaitRequest { requests.any { it.origin == otherServer } && !viewModel.ui.value.isBusy }
        compose.runOnIdle { assertEquals(HestiaConnectionPage.Address, viewModel.ui.value.page) }
        connect(origin)
        awaitRequest { viewModel.ui.value.page == HestiaConnectionPage.SignIn(origin) && !viewModel.ui.value.isBusy }
        repeat(5) { settle() }
        compose.runOnIdle {
            assertEquals(before, enrollment.read())
            assertEquals(0, fenceClears)
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
        }
        runBlocking { assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found) }
    }

    @Test
    fun alertsOfThePreviousServerAloneEndWhenConnectingToAnother() {
        pushStore.enabled = true
        pushStore.origin = origin.address
        show()
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && fcmDeletes == 1 }
        compose.runOnIdle { assertFalse(pushStore.enabled) }
    }

    @Test
    fun connectingToAnotherServerSignsOutASavedLoginThatCouldNotBeRestored() {
        val sessions = sessionStore()
        runBlocking { check(sessions.save(HestiaSession(origin, Actor, Session))) }
        unreachable = origin
        showAddressAfterARejectedLogin(sessions)
        compose.runOnIdle { assertTrue(viewModel.ui.value.canRetryRestore) }
        unreachable = null
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && !viewModel.ui.value.isBusy }
        awaitRequest { requests.any { it.path == "/api/logout" } }
        compose.runOnIdle {
            assertEquals(otherServer.address, viewModel.ui.value.address)
            val delete = requests.indexOfFirst { it.path == HestiaAlarmPushTokenPath && it.method == "DELETE" }
            val logout = requests.indexOfFirst { it.path == "/api/logout" }
            assertTrue(delete in 0 until logout)
            assertEquals(origin to Session, requests[logout].let { it.origin to it.bearerToken })
            assertTrue(requests.none { it.origin == otherServer && it.bearerToken != null })
        }
        runBlocking { assertEquals(HestiaInstallationSessionRead.Missing, sessions.read()) }
    }

    @Test
    fun connectingKeepsWhatTheNewServerKnowsAndSignsOutOnlyThePreviousLogin() {
        val sessions = savedLoginAt(origin)
        unreachable = origin
        // A sign-in at the other server that could not be saved: all but the login on disk is its own.
        val enrollment = showAddressAfterARejectedLogin(sessions, owner = otherServer)
        val before = enrollment.read()
        unreachable = null
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && requests.any { it.path == "/api/logout" } }
        repeat(5) { settle() }
        compose.runOnIdle {
            assertEquals(origin to Session, requests.single { it.path == "/api/logout" }.let { it.origin to it.bearerToken })
            assertEquals(before, enrollment.read())
            assertEquals(0, fenceClears)
            assertTrue(pushStore.enabled)
            assertEquals(0, fcmDeletes)
            assertTrue(requests.none { it.path == HestiaAlarmPushTokenPath })
        }
        runBlocking {
            assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())
            assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
            assertTrue(devices.readRevocations().credentials.isEmpty())
        }
    }

    @Test
    fun connectingKeepsTheNewServersLoginAndEndsTheRestOfThePreviousOne() {
        val sessions = savedLoginAt(otherServer)
        unreachable = otherServer
        val enrollment = showAddressAfterARejectedLogin(sessions)
        unreachable = null
        compose.runOnIdle {
            // Not the spelling that offers the retry of the saved login.
            viewModel.editAddress(otherServer.address + "/")
            viewModel.connect()
        }
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && fcmDeletes == 1 }
        compose.runOnIdle {
            assertEquals(AlarmEnrollment(), enrollment.read())
            assertFalse(pushStore.enabled)
            assertTrue(requests.none { it.path == "/api/logout" })
        }
        runBlocking {
            assertEquals(otherServer, (sessions.read() as HestiaInstallationSessionRead.Found).session.origin)
            assertEquals(HestiaDeviceCredentialRead.Missing, devices.readInstalled())
            assertEquals(listOf(origin), devices.readRevocations().credentials.map { it.origin })
        }
    }

    @Test
    fun aSavedLoginAloneEndsWhenConnectingToAnotherServer() {
        val sessions = savedLoginAt(origin)
        unreachable = origin
        show(sessions = sessions)
        awaitRequest { viewModel.ui.value.canRetryRestore && !viewModel.ui.value.isBusy }
        unreachable = null
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && requests.any { it.path == "/api/logout" } }
        runBlocking { assertEquals(HestiaInstallationSessionRead.Missing, sessions.read()) }
    }

    @Test
    fun aPresenceTokenAloneEndsWhenConnectingToAnotherServer() {
        show(PresenceToken)
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && !viewModel.ui.value.isBusy }
        runBlocking {
            assertEquals(HestiaDeviceCredentialRead.Missing, devices.readInstalled())
            assertEquals(listOf(origin), devices.readRevocations().credentials.map { it.origin })
        }
    }

    @Test
    fun theIntentAndHomeOfAnExpiredTokenEndLocallyWhenConnectingToAnotherServer() {
        val enrollment = enrolledAt(origin)
        show(PresenceToken, presence = presenceCoordinator(enrollment), deviceExpired = true)
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && !viewModel.ui.value.isBusy }
        compose.runOnIdle {
            assertEquals(AlarmEnrollment(), enrollment.read())
            assertTrue(fenceClears > 0)
        }
        runBlocking { assertTrue(devices.readRevocations().credentials.isEmpty()) }
    }

    @Test
    fun aProcessThatDiesBeforeTheSignOutIsStoredHasClearedNothing() {
        val sessions = sessionStore()
        val enrollment = enrolledAt(origin)
        permissions = """["alarm.view","system.manage_users","presence.report"]"""
        runBlocking { check(sessions.save(HestiaSession(origin, Actor, Session))) }
        turnAlertsOnAt(origin)
        show(PresenceToken, sessions, presenceCoordinator(enrollment))
        awaitRequest { viewModel.devicePairing?.presenceCredential() != null && !isChecking() }
        val before = enrollment.read()
        val stored = java.util.concurrent.CountDownLatch(1)
        sessions.beforeOperation = { stored.await() }
        try {
            compose.runOnIdle { viewModel.signOut() }
            repeat(5) { settle() }
            compose.runOnIdle {
                assertEquals(before, enrollment.read())
                assertEquals(0, fenceClears)
                assertTrue(pushStore.enabled)
                assertFalse(pushStore.invalidationPending)
                // Held in memory meanwhile.
                assertFalse(checkNotNull(viewModel.alarmPresence).reportingIntent)
            }
            runBlocking { assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found) }
        } finally {
            stored.countDown()
        }
        awaitRequest { requests.any { it.path == "/api/logout" } }
        compose.runOnIdle {
            assertEquals(AlarmEnrollment(), enrollment.read())
            assertFalse(pushStore.enabled)
        }
        runBlocking { assertEquals(1, devices.readRevocations().credentials.size) }
    }

    @Test
    fun aSignOutThatCannotBeRecordedClearsNothingAndAnExplicitRetryStillEndsTheLogin() {
        val sessions = savedLoginAt(origin)
        val enrollment = enrolledAt(origin)
        // The alarm record cannot be written either, only the small flag beside it.
        var recordLocked = false
        val record = object : AlarmEnrollmentStore {
            override fun read() = enrollment.read()
            override fun update(block: (AlarmEnrollment) -> AlarmEnrollment) = !recordLocked && enrollment.update(block)
        }
        val gate = MemoryAlarmClearGate()
        permissions = """["alarm.view","system.manage_users","presence.report"]"""
        turnAlertsOnAt(origin)
        show(PresenceToken, sessions, presenceCoordinator(record, gate))
        awaitRequest { viewModel.devicePairing?.presenceCredential() != null && !isChecking() }
        // Nothing can be staged while a directory stands in its place.
        val blocker = java.io.File(deviceDirectory, "hestia-sign-out-owed.v1.tmp/blocked").apply { assertTrue(mkdirs()) }
        deviceVaultLocked = true
        compose.runOnIdle { viewModel.signOut() }
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.SigningOut && !viewModel.ui.value.isBusy }
        compose.runOnIdle {
            assertTrue(enrollment.read().reporting)
            assertEquals(0, fenceClears)
            assertTrue(pushStore.enabled)
            assertTrue(requests.none { it.path == "/api/logout" })
            recordLocked = true
            viewModel.retrySignOut()
        }
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.SignIn && !viewModel.ui.value.isBusy }
        awaitRequest { requests.any { it.path == "/api/logout" } }
        // Its token is neither revoked nor owed, and the person is told so. Nothing is reported without them.
        compose.onNodeWithText("Sign-out hasn’t finished. Try again.").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(fenceClears > 0)
            assertFalse(checkNotNull(viewModel.alarmPresence).reportingIntent)
            // Nor by the next process, which still finds the old record.
            assertTrue(enrollment.read().reporting)
            assertFalse(presenceCoordinator(record, gate).reportingIntent)
        }
        assertTrue(blocker.exists())
    }

    @Test
    fun aVaultLockedDuringConnectDoesNotHoldItUpAndLosesNothing() {
        val sessions = savedLoginAt(origin)
        unreachable = origin
        val enrollment = enrolledAt(origin)
        show(PresenceToken, sessions, presenceCoordinator(enrollment))
        awaitRequest { viewModel.ui.value.canRetryRestore && !viewModel.ui.value.isBusy }
        unreachable = null
        deviceVaultLocked = true
        connect(otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && requests.any { it.path == "/api/logout" } }
        // The saved login names the account, so its home goes at once.
        compose.runOnIdle { assertEquals(AlarmEnrollment(), enrollment.read()) }
        deviceVaultLocked = false
        runBlocking { assertEquals(listOf(origin), devices.readRevocations().credentials.map { it.origin }) }
    }

    @Test
    fun aNewProcessFinishesASignOutThatHadOnlyBeenStored() {
        val sessions = savedLoginAt(origin)
        runBlocking { check(sessions.beginSignOut(HestiaSignOutDestination.SignIn)) }
        val enrollment = enrolledAt(origin)
        turnAlertsOnAt(origin)
        show(PresenceToken, sessions, presenceCoordinator(enrollment))
        awaitRequest { requests.any { it.path == "/api/logout" } }
        compose.runOnIdle {
            assertEquals(HestiaConnectionPage.SignIn(origin), viewModel.ui.value.page)
            assertEquals(AlarmEnrollment(), enrollment.read())
            assertFalse(pushStore.enabled)
            val delete = requests.indexOfFirst { it.path == HestiaAlarmPushTokenPath && it.method == "DELETE" }
            assertTrue(delete in 0 until requests.indexOfFirst { it.path == "/api/logout" })
        }
        runBlocking {
            assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())
            assertEquals(listOf(origin), devices.readRevocations().credentials.map { it.origin })
        }
    }

    @Test
    fun aNewProcessFinishesAConnectWithoutTouchingTheServerItReached() {
        val sessions = savedLoginAt(origin)
        runBlocking { check(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = otherServer)) }
        val enrollment = showAddressAfterARejectedLogin(sessions, owner = otherServer)
        awaitRequest { requests.any { it.path == "/api/logout" } }
        compose.runOnIdle {
            assertEquals(otherServer.address, viewModel.ui.value.address)
            assertTrue(enrollment.read().reporting)
            assertTrue(pushStore.enabled)
        }
        runBlocking {
            assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())
            assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
        }
    }

    private enum class Settling { Succeeds, Fails, TimesOut }

    @Test
    fun aRestoredLoginKeepsItsAlertsWhenTheOlderRecordIsSettled() = restoreBesideAnOlderRecord(Settling.Succeeds)

    @Test
    fun aRestoredLoginKeepsItsAlertsWhenTheOlderRecordCannotBeSettled() = restoreBesideAnOlderRecord(Settling.Fails)

    @Test
    fun aRestoredLoginKeepsItsAlertsWhenSettlingTheOlderRecordTakesTooLong() = restoreBesideAnOlderRecord(Settling.TimesOut)

    /**
     * The process died after the login was saved over the one that a Connect had kept, and before what that Connect
     * owed was settled. A recovery has read the old record, and goes on only once the login has turned alerts on.
     */
    private fun restoreBesideAnOlderRecord(settling: Settling) {
        val sessions = savedLoginAt(origin)
        val enrollment = enrolledAt(otherServer)
        enrollment.update { it.copy(account = alarmAccountKey(origin, "fixture-left")) }
        permissions = """["alarm.view","system.manage_users","presence.report"]"""
        unreachable = origin
        show(PresenceToken, sessions, presenceCoordinator(enrollment), deviceOrigin = otherServer)
        awaitRequest { viewModel.ui.value.canRetryRestore && !viewModel.ui.value.isBusy }
        val presence = checkNotNull(viewModel.alarmPresence)
        runBlocking { check(devices.recordSignOut(otherServer, setOf(alarmAccountKey(origin, "fixture-left")))) }
        val main = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        fun next() = checkNotNull(main.poll(20, java.util.concurrent.TimeUnit.SECONDS))
        val recovery = CoroutineScope(object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                main.add(block)
            }
        }).async { devices.endOwedSignOut(presence, push) }
        next().run()
        val resumed = next()
        val blocker = java.io.File(deviceDirectory, "hestia-sign-out-owed.v1.tmp/blocked")
        if (settling == Settling.Fails) {
            // The token is locked, so the record stays and has to be rewritten, which it cannot be.
            runBlocking { check(devices.recordSignOut(otherServer, setOf(alarmAccountKey(origin, "fixture-left")))) }
            assertTrue(blocker.mkdirs())
            deviceVaultLocked = true
        }
        if (settling == Settling.TimesOut) {
            runBlocking { check(devices.recordSignOut(otherServer, setOf(alarmAccountKey(origin, "fixture-left")))) }
            deviceVaultHeld = java.util.concurrent.CountDownLatch(1)
        }

        unreachable = null
        compose.runOnIdle { viewModel.connect() }
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home }
        val before = devices.peekOwedSignOut()
        assertEquals(settling != Settling.Succeeds, before?.local == true)
        compose.runOnIdle {
            turnAlertsOnAt(origin)
            enrollment.update { enrolledAt(origin).read() }
            resumed.run()
        }
        deviceVaultHeld?.countDown()
        repeat(500) { if (!recovery.isCompleted) main.poll(10, java.util.concurrent.TimeUnit.MILLISECONDS)?.run() }
        assertTrue(recovery.isCompleted)
        assertTrue(pushStore.enabled)
        assertTrue(enrollment.read().reporting)
        assertFalse(signOutEndsAlerts(sessions, devices, pushStore))

        // Nor does the next start end them, which knows the login only from disk.
        HestiaSignIns.account = null
        val again = CoroutineScope(Dispatchers.IO).async { recoverHestiaSignOut(sessions, devices, { presence }, { push }) }
        awaitRequest { again.isCompleted }
        assertTrue(pushStore.enabled)
        assertTrue(enrollment.read().reporting)
    }

    /** A login elsewhere that could not be saved paired this phone after the Connect. */
    @Test
    fun aNewProcessSettlesOnlyTheLoginOnceTheRestIsRecorded() {
        val sessions = savedLoginAt(origin)
        runBlocking {
            check(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = origin))
            check(sessions.leaveOnlyLogin())
        }
        // Once its login is back, this server has the phone pair afresh. Until then nothing may touch the pairing.
        unreachable = origin
        show(PresenceToken, sessions, deviceOrigin = otherServer)
        awaitRequest { viewModel.ui.value.canRetryRestore && !viewModel.ui.value.isBusy }
        runBlocking {
            assertEquals(origin, (sessions.read() as HestiaInstallationSessionRead.Found).session.origin)
            assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
            assertTrue(devices.readRevocations().credentials.isEmpty())
        }
    }

    @Test
    fun aNewProcessRestoresTheLoginThatAnInterruptedConnectKept() {
        val sessions = savedLoginAt(origin)
        runBlocking { check(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = origin)) }
        turnAlertsOnAt(otherServer)
        show(PresenceToken, sessions, deviceOrigin = otherServer)
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.Home && fcmDeletes == 1 }
        compose.runOnIdle { assertTrue(requests.none { it.path == "/api/logout" }) }
        runBlocking {
            assertTrue(sessions.read() is HestiaInstallationSessionRead.Found)
            assertEquals(listOf(otherServer), devices.readRevocations().credentials.map { it.origin })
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
    fun aPresenceOnlyAccountStillHasThePresenceToggle() {
        ownBudget = """{"can_view":false,"can_use_receipts":false,"permissions":[]}"""
        permissions = """["presence.report"]"""
        showHome(presence = presenceCoordinator())
        awaitAction("Settings")
        compose.onNodeWithContentDescription("Settings").performClick()
        awaitText("Report when I’m away")
        compose.onNodeWithText("Alarm notifications").assertDoesNotExist()
    }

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
        compose.onNodeWithText("Done").performClick()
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
        compose.onNodeWithText("Done").performClick()
        awaitText("Mode")
        compose.onNodeWithText("Presence devices").performClick()
        awaitText("Your server doesn’t support this yet.")
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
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

        permissions = """["alarm.view","system.manage_users"]"""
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
        permissions = """["ioc.view"]"""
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
    fun aRefusedSessionStillHidesTheAlarmWhenTheCheckFails() {
        alarmModeCode = 401
        openAlarm()
        capabilitiesStatus = 500
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { viewModel.alarm.ui.value == null && !isChecking() }
        compose.onNodeWithText("Rooms").assertIsDisplayed()
        compose.onNodeWithContentDescription("Alarm").assertDoesNotExist()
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
        openAlarm()
        alarmStatusCode = 403
        capabilitiesStatus = 500
        val checks = capabilityChecks()
        compose.runOnIdle { viewModel.alarm.refresh() }
        awaitRequest { capabilityChecks() > checks && !isChecking() }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
        compose.onNodeWithText("Mode").assertDoesNotExist()

        alarmStatusCode = 200
        capabilitiesStatus = 200
        compose.onNodeWithText("Try again").performClick()
        awaitRequest { viewModel.alarm.ui.value?.status != null }
        compose.onNodeWithText("The alarm is not armed").assertIsDisplayed()
        compose.onNodeWithText("Presence devices").assertIsDisplayed()
        compose.onNodeWithText(NoPermission).assertDoesNotExist()
    }

    @Test
    fun aRefusedCapabilityCheckClosesTheAlarmAndHomeSaysWhy() {
        alarmModeCode = 403
        openAlarm()
        capabilitiesStatus = 403
        compose.onNodeWithText("Armed").performClick()
        compose.onNode(hasText("Arm") and hasAnyAncestor(isDialog())).performClick()
        awaitRequest { viewModel.alarm.ui.value == null }
        compose.onNodeWithText(NoPermission).assertIsDisplayed()
    }

    private fun openAlarm() {
        showHome()
        awaitAction("Alarm")
        compose.onNodeWithContentDescription("Alarm").performClick()
        awaitText("The alarm is not armed")
    }

    private fun isChecking() = checkNotNull(viewModel.devicePairing).state.value.isChecking

    private fun capabilityChecks() = requests.count { it.path == "/api/me/capabilities" }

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
        clearGate: AlarmClearGate = MemoryAlarmClearGate(),
    ) = AlarmPresenceCoordinator(
        clearGate = clearGate,
        store = store,
        geofence = object : AlarmGeofenceMonitor {
            override fun replace(home: AlarmHome, requestId: String, onFailed: () -> Unit) = true.also { fences++ }
            override fun clear() {
                fenceClears++
            }
        },
        scheduler = object : AlarmRefreshScheduler {
            override fun ensure() = Unit
            override fun cancel() = Unit
            override fun deliverSoon() = Unit
        },
        locator = AlarmLocator { null },
        reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Skipped },
        scope = requestScope,
        locationGranted = { true },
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
        awaitRequest { viewModel.ui.value.page is HestiaConnectionPage.SignIn }
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.runOnIdle {
            beforeSignIn()
            viewModel.signIn(Actor, "synthetic-password")
        }
        compose.awaitHome(viewModel)
    }

    private fun show(
        deviceToken: String? = null,
        sessions: HestiaInstallationSessionStore? = null,
        presence: AlarmPresenceCoordinator? = null,
        deviceOrigin: HestiaOrigin = origin,
        deviceExpired: Boolean = false,
    ) {
        val keys = object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            override fun current(): SecretKey? {
                deviceVaultHeld?.await()
                return key.takeUnless { deviceVaultLocked }
            }
            override fun getOrCreate(): SecretKey = current() ?: throw KeyStoreException("Synthetic locked key")
        }
        deviceDirectory = files.newFolder()
        val storage = HestiaDeviceCredentialStore(deviceDirectory, keys)
        devices = storage
        if (deviceToken != null) {
            val session = HestiaSession(deviceOrigin, Actor, "fixture-installation")
            val credential = checkNotNull(
                HestiaDeviceCredential.fromExchange(session, Json.parseToJsonElement(deviceToken) as JsonObject),
            )
            runBlocking {
                check(storage.save(credential))
                if (deviceExpired) check(storage.markExpired(deviceOrigin, credential.token))
            }
        }
        val attempts = FileHestiaDevicePairingAttemptStore(files.newFolder())
        val transport = HestiaTransport(::reply)
        val api = HestiaApi(
            transport,
            HestiaEventSource { _, _ -> flow { awaitCancellation() } },
            HestiaAlarmEventSource { _, _ -> flow { awaitCancellation() } },
        )
        val messaging = object : AlarmPushMessaging {
            override val available = true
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
            HestiaDevicePairingController(scope, storage, attempts, exchange, scheduleRevocations = {})
        }
        compose.setContent {
            MaterialTheme { HestiaConnectionScreen(viewModel, onReceipts = {}) }
        }
    }

    private suspend fun reply(request: HestiaRequest): HestiaResponse {
        requests += request
        if (request.origin == unreachable) throw HestiaFailure(HestiaFailureKind.Network)
        // The other server runs without authentication.
        if (request.origin == otherServer) {
            return when (request.path) {
                "/api/whoami" -> HestiaResponse(otherServerStatus, """{"user":null,"role":null}""")
                "/api/discovery" -> HestiaResponse(200, """{"summary":{"total":0,"confirmed":0,"unknown":0}}""")
                "/api/auth/features" -> HestiaResponse(404)
                else -> error("Unexpected route ${request.path}")
            }
        }
        // A held answer is the one from when it was asked for.
        val granted = permissions
        if (request.path == "/api/me/capabilities") heldCapabilities?.await()
        if (request.path == HestiaAlarmPushTokenPath && request.method == "DELETE") heldDelete?.await()
        return when (request.path) {
            "/api/whoami" -> if (request.bearerToken == null || request.bearerToken == RejectedSession) HestiaResponse(401)
            else HestiaResponse(200, """{"user":"$Actor","role":"admin"}""")
            "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Session"}""")
            "/api/discovery" -> HestiaResponse(403)
            "/api/auth/features" -> HestiaResponse(
                featuresStatus,
                """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null}""",
            )
            "/api/me/capabilities" -> HestiaResponse(
                capabilitiesStatus,
                """{"user":"$Actor","installation_permissions":$granted,
                  "own_budget":$ownBudget,
                  "delegated_receipts":null}""",
            )
            "/api/budget/receipts/device-token/revoke" -> HestiaResponse(200, """{"ok":true}""")
            HestiaAlarmStatusPath -> HestiaResponse(alarmStatusCode, """{"mode":"auto","mode_set_by":null,"mode_set_at":1,
                "effective_armed":false,"household":"occupied","members":[{"username":"$Actor","presence":"home"}],
                "last_event":null}""")
            HestiaAlarmEventsPath -> HestiaResponse(200, """{"events":[$Fired],"next_cursor":null}""")
            HestiaAlarmAckPath -> HestiaResponse(200, """{"ok":true,"event":$Acked}""")
            HestiaAlarmModePath -> HestiaResponse(alarmModeCode, """{"ok":true,"mode":"armed","effective_armed":true,"household":"occupied"}""")
            HestiaAlarmDevicesPath -> devicesReplies.removeFirst()
            HestiaAlarmDevicesUnenrollPath -> HestiaResponse(
                200, """{"ok":true,"device_id":"view-slot","username":"$Actor","effective_armed":true}""",
            )
            HestiaAlarmPushTokenPath -> HestiaResponse(200, """{"ok":true}""")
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
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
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
        const val NoPermission = "You don’t have permission to use this feature."
        const val Session = "fixture-session"
        const val RejectedSession = "fixture-rejected-session"
        const val Fired = """{"id":"e1","node":1,"kind":"door","occurred_at":1700000000,"state":"fired","acked_by":null,"acked_at":null}"""
        const val Acked = """{"id":"e1","node":1,"kind":"door","occurred_at":1700000000,"state":"fired","acked_by":"fixture-manager","acked_at":1700000100}"""
        const val ThisPhone = """{"device_id":"view-slot","username":"fixture-manager","device_name":"Synthetic Phone",
            "platform":"android","state":"away","last_seen_at":1800000000,"enrolled_at":1799000000,"silent":true}"""
        const val Tablet = """{"device_id":"other-slot","username":"fixture-other","device_name":"Synthetic Tablet",
            "platform":null,"state":null,"last_seen_at":null,"enrolled_at":1799000000,"silent":false}"""
        val PresenceToken get() = BudgetToken.replace("[\"budget.view\"]", "[\"budget.view\",\"presence.report\"]")
        val BudgetToken = """
            {"token":"hdt1.${"v".repeat(40)}","token_id":"view-slot","scope":"device","actor":"$Actor",
             "owner":"$Actor","owner_key":"${"C".repeat(43)}","issued_permissions":["budget.view"],
             "expires_at":"2099-01-03T00:00:00Z"}
        """.trimIndent()
    }
}
