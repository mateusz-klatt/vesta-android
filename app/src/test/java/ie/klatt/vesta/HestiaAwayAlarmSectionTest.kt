package ie.klatt.vesta

import android.Manifest
import android.app.Application
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS")
class HestiaAwayAlarmSectionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun theSectionStaysHiddenUntilPresenceIsAllowedAndExplainsBackgroundLocation() {
        val coordinator = coordinator()
        show(coordinator)
        compose.onNodeWithText("Away alarm").assertDoesNotExist()

        compose.runOnIdle { coordinator.onAccess(allowed = true, credential = null, paired = false) }
        compose.onNodeWithText("Away alarm").assertIsDisplayed()
        compose.onNodeWithText("Report when I’m away").performClick()
        compose.onNodeWithText("Allow location all the time", substring = true).assertDoesNotExist()
        compose.onNodeWithText("The coordinates stay on this phone.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Not now").performClick()
        compose.onNodeWithText("Not now").assertDoesNotExist()
    }

    @Test
    fun anOptInWithoutAPresenceTokenAsksToUnpairAndPairAgain() {
        // Pair again is offered only once location access and home are there.
        grantLocation()
        val coordinator = coordinator(home)
        show(coordinator)
        compose.runOnIdle {
            coordinator.onAccess(allowed = true, credential = null, paired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.setHomeHere()
        }
        compose.onNodeWithText("Unpair this phone and pair it again", substring = true).assertIsDisplayed()
        compose.runOnIdle { coordinator.onAccess(allowed = true, credential = null, paired = false) }
        compose.onNodeWithText("Pair this phone so it can report presence.").assertIsDisplayed()
        compose.runOnIdle {
            coordinator.onAccess(
                allowed = true,
                credential = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example")), "hdt1.synthetic"),
                paired = true,
            )
        }
        compose.onNodeWithText("pair it again", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Pair this phone", substring = true).assertDoesNotExist()
    }

    @Test
    fun anInvalidTokenExplainsTheRefusalAndAsksToPairAgain() {
        grantLocation()
        var response = HestiaResponse(401, """{"ok":false,"error":"device_token_invalid"}""")
        val coordinator = coordinator(home, reporter = HestiaAlarmPresenceApi(HestiaTransport { response }))
        val token = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example.test")), "hdt1.synthetic")
        show(coordinator)
        compose.runOnIdle {
            coordinator.onAccess(true, token, paired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.setHomeHere()
            coordinator.onPlace(AlarmPlace.Away)
            coordinator.onForeground()
        }
        val refusal = compose.onNodeWithText("The server refused this phone’s presence report.")
        val repair = compose.onNodeWithText("Unpair this phone and pair it again", substring = true)
        refusal.assertIsDisplayed()
        repair.assertIsDisplayed()
        compose.runOnIdle {
            response = HestiaResponse(200, """{"ok":true,"device_id":"synthetic","state":"away","reported_at":1,"effective_armed":false}""")
            coordinator.onForeground()
        }
        refusal.assertDoesNotExist()
        repair.assertDoesNotExist()
    }

    @Test
    fun aRejectedReportIsExplainedWithoutAskingToPairAgain() {
        grantLocation()
        val coordinator = coordinator(home, reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Rejected })
        val token = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example.test")), "hdt1.synthetic")
        show(coordinator)
        compose.runOnIdle {
            coordinator.onAccess(true, token, paired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.setHomeHere()
            coordinator.onPlace(AlarmPlace.Away)
            coordinator.onForeground()
        }
        // Only a second refusal counts, and that one comes a second later.
        val refused = compose.onAllNodesWithText("The server refused this phone’s presence report.")
        compose.waitUntil(10_000) { refused.fetchSemanticsNodes().isNotEmpty() }
        refused.onFirst().assertIsDisplayed()
        compose.onNodeWithText("pair it again", substring = true).assertDoesNotExist()
    }

    @Test
    fun aPairingThatCannotBeReadIsExplainedUntilItCan() {
        grantLocation()
        val coordinator = coordinator(home)
        val token = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example")), "hdt1.synthetic")
        show(coordinator)
        compose.runOnIdle {
            coordinator.onAccess(allowed = true, credential = token, paired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.setHomeHere()
        }
        val paused = compose.onNodeWithText("This phone can’t read its pairing right now", substring = true)
        paused.assertDoesNotExist()
        compose.runOnIdle {
            coordinator.onAccess(allowed = true, credential = null, paired = false, credentialUnreadable = true)
        }
        paused.assertExists()
        compose.onNodeWithText("Pair this phone", substring = true).assertDoesNotExist()
        compose.runOnIdle { coordinator.onAccess(allowed = true, credential = token, paired = true) }
        paused.assertDoesNotExist()
    }

    @Test
    fun aRemovedPhoneAsksToPairAgainAndItsOptInCanBeTurnedOff() {
        // Pair again is offered only once location access and home are there.
        grantLocation()
        val coordinator = coordinator(home)
        val token = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example")), "hdt1.synthetic")
        var rotations = 0
        show(coordinator)
        compose.runOnIdle {
            coordinator.withdrawPresence = { rotations++; true }
            coordinator.onAccess(allowed = true, credential = token, paired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.setHomeHere()
            coordinator.onReportingWithdrawn(token)
            rotations = 0
        }
        compose.onNodeWithText("Unpair this phone and pair it again", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Report when I’m away").performClick()
        compose.onNodeWithText("Unpair this phone and pair it again", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(false, coordinator.reportingIntent)
            // The device token, which may still serve the budget, is left alone.
            assertEquals(0, rotations)
        }
    }

    @Test
    fun aHomeThatPlayServicesDoesNotWatchOpensThePhonesLocationSettings() {
        grantLocation()
        val coordinator = coordinator(home, AlarmFenceResult.AccuracyOff)
        show(coordinator)
        compose.runOnIdle {
            coordinator.onAccess(
                allowed = true,
                credential = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example")), "hdt1.synthetic"),
                paired = true,
            )
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.setHomeHere()
        }
        compose.onNodeWithText("Vesta can’t notice when you leave home.").assertIsDisplayed()
        compose.onNodeWithText("Turn on Location Accuracy", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Location settings").performClick()
        val opened = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Settings.ACTION_LOCATION_SOURCE_SETTINGS, opened.action)
    }

    @Test
    fun aRemovedPhoneCanSetHomeToReportAgain() {
        grantLocation()
        val coordinator = coordinator(home)
        val token = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example")), "hdt1.synthetic")
        var begun = 0
        show(coordinator)
        compose.runOnIdle {
            coordinator.onAccess(allowed = true, credential = token, paired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
            coordinator.onReportingWithdrawn(token)
            coordinator.enrollPresence = { begin -> if (begin.allows(token) && begin.commit(token)) begun++; AlarmEnrollOutcome.Refused }
        }
        compose.onNodeWithText("Set home here").performClick()
        compose.runOnIdle { assertEquals(1, begun) }
    }

    @Test
    fun anExpiredTokenOffersPairAgainWhereverPairingCanBeOpened() {
        val coordinator = coordinator()
        var opened = 0
        var pairing by androidx.compose.runtime.mutableStateOf<(() -> Unit)?>(null)
        compose.setContent { MaterialTheme { HestiaAwayAlarmSection(coordinator, onPair = pairing) } }
        compose.runOnIdle {
            coordinator.onAccess(allowed = true, credential = null, paired = true, deviceExpired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        }
        // Without anything to open, the text alone explains what is wrong.
        compose.onNodeWithText("Pair again").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(0, opened) }

        compose.runOnIdle { pairing = { opened++ } }
        compose.onNodeWithText("Pair again").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test
    fun aRemovedPhoneWhoseTokenExpiredIsToldThatItDoesNotReport() {
        val coordinator = coordinator()
        val token = AlarmReporterCredential(checkNotNull(HestiaOrigin.parse("https://hestia.example")), "hdt1.synthetic")
        show(coordinator)
        compose.runOnIdle {
            coordinator.onAccess(allowed = true, credential = null, paired = false, deviceExpired = true)
            coordinator.onToggle(true, fineGranted = true, backgroundGranted = true)
        }
        compose.onNodeWithText("Pair this phone so it can report presence.").assertDoesNotExist()
        compose.runOnIdle { coordinator.onReportingWithdrawn(token) }
        compose.onNodeWithText("Pair this phone so it can report presence.").assertIsDisplayed()
        compose.onNodeWithText("Pair again").assertIsDisplayed()
    }

    @Test
    fun withLocationAllowedHomeCanBeSetAndADenialPointsToSettings() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        val coordinator = coordinator()
        show(coordinator)
        compose.runOnIdle { coordinator.onAccess(allowed = true, credential = null, paired = false) }
        compose.onNodeWithText("Report when I’m away").performClick()
        compose.onNodeWithText("Set home here").performClick()
        compose.onNodeWithText("Current location is unavailable. Try again in a moment.").assertIsDisplayed()
        compose.runOnIdle { coordinator.onBackgroundResult(false) }
        compose.onNodeWithText("Location access is off", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Location settings").performClick()
        compose.onNodeWithText("Report when I’m away").performClick()
        compose.onNodeWithText("Set home here").assertDoesNotExist()
    }

    @Test
    fun aFineGrantMovesOnToTheBackgroundRationale() = requestForegroundLocation(fine = true)

    @Test
    fun anApproximateOnlyGrantCountsAsDenied() = requestForegroundLocation(fine = false)

    private fun requestForegroundLocation(fine: Boolean) {
        run {
            val launched = mutableListOf<Any?>()
            val registry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    launched += input
                    val result = mapOf(
                        Manifest.permission.ACCESS_FINE_LOCATION to fine,
                        Manifest.permission.ACCESS_COARSE_LOCATION to true,
                    )
                    // The background request is left unanswered; only the foreground answer matters here.
                    if (input is Array<*>) dispatchResult(requestCode, result)
                }
            }
            val owner = object : ActivityResultRegistryOwner {
                override val activityResultRegistry = registry
            }
            val coordinator = coordinator()
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    MaterialTheme { HestiaAwayAlarmSection(coordinator) }
                }
            }
            compose.runOnIdle { coordinator.onAccess(allowed = true, credential = null, paired = false) }
            compose.onNodeWithText("Report when I’m away").performClick()
            compose.onNodeWithText("Continue").performClick()
            compose.waitForIdle()
            val request = launched.first() as Array<*>
            assertEquals(
                setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                request.toSet(),
            )
            if (fine) {
                compose.onNodeWithText("Allow location all the time", substring = true).assertIsDisplayed()
            } else {
                compose.onNodeWithText("Location access is off", substring = true).assertIsDisplayed()
            }
        }
        assertTrue(fineLocationGranted(mapOf(Manifest.permission.ACCESS_FINE_LOCATION to true)))
        assertFalse(fineLocationGranted(mapOf(Manifest.permission.ACCESS_COARSE_LOCATION to true)))
    }

    private fun show(coordinator: AlarmPresenceCoordinator) {
        compose.setContent {
            MaterialTheme { HestiaAwayAlarmSection(coordinator) }
        }
    }

    private val home = AlarmHome.of(10.0, 20.0)

    private fun grantLocation() = shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_BACKGROUND_LOCATION,
    )

    private fun coordinator(
        home: AlarmHome? = null,
        fence: AlarmFenceResult = AlarmFenceResult.Registered,
        reporter: AlarmPresenceReporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Skipped },
    ): AlarmPresenceCoordinator = AlarmPresenceCoordinator(
        store = MemoryAlarmEnrollmentStore(),
        geofence = object : AlarmGeofenceMonitor {
            override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean {
                onSettled(fence)
                return true
            }

            override fun clear() = Unit
        },
        scheduler = object : AlarmRefreshScheduler {
            override fun ensure() = Unit
            override fun cancel() = Unit
            override fun deliverSoon() = Unit
        },
        locator = AlarmLocator { home },
        reporter = reporter,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        locationGranted = { true },
    )
}
