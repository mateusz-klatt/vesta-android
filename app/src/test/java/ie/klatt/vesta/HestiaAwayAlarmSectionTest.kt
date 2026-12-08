package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

    private fun show(coordinator: AlarmPresenceCoordinator) {
        compose.setContent {
            MaterialTheme { HestiaAwayAlarmSection(coordinator) }
        }
    }

    private fun coordinator(): AlarmPresenceCoordinator = AlarmPresenceCoordinator(
        store = MemoryAlarmEnrollmentStore(),
        geofence = object : AlarmGeofenceMonitor {
            override fun replace(home: AlarmHome) = Unit
            override fun clear() = Unit
        },
        scheduler = object : AlarmRefreshScheduler {
            override fun ensure() = Unit
            override fun cancel() = Unit
        },
        locator = AlarmLocator { null },
        reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Skipped },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    )
}
