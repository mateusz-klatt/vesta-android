package ie.klatt.vesta

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaCameraPermissionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun deviceHasACamera() {
        shadowOf(compose.activity.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
    }

    @Test
    fun aDeniedSystemRequestShowsSettingsAndStaysDeniedOnReturn() {
        show()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        assertEquals(listOf(Manifest.permission.CAMERA), request.requestedPermissions.toList())

        compose.runOnIdle {
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }
        node(R.string.hestia_qr_camera_denied).assertIsDisplayed()
        node(R.string.hestia_qr_open_settings).performClick()
        val settings = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.action)
        assertEquals("package:${compose.activity.packageName}", settings.dataString)

        // Returning from Settings without a grant keeps the denied state and does not ask again.
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        node(R.string.hestia_qr_camera_denied).assertIsDisplayed()
        compose.runOnIdle { assertEquals(request, shadowOf(compose.activity).lastRequestedPermission) }

        // A grant made in Settings opens the scanner on return.
        shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText(Scanner).assertIsDisplayed()
    }

    @Test
    fun aDismissedPromptShowsSettingsAndTheNextScannerVisitAsksAgain() {
        var visit by mutableIntStateOf(0)
        compose.setContent {
            MaterialTheme {
                key(visit) { HestiaQrScannerScreen(onPayload = {}, onCancel = {}, scanner = { Text(Scanner) }) }
            }
        }
        val first = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle {
            compose.activity.onRequestPermissionsResult(
                first.requestCode, first.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
            ReflectionHelpers.setField(compose.activity, "mHasCurrentPermissionsRequest", false)
        }
        node(R.string.hestia_qr_camera_denied).assertIsDisplayed()

        compose.runOnIdle { visit++ }
        compose.runOnIdle { assertTrue(first !== shadowOf(compose.activity).lastRequestedPermission) }
    }

    @Test
    fun withoutAnAppSettingsPageOpenSettingsFallsBackToTheSettingsHome() {
        showDenied()
        shadowOf(compose.activity.application).checkActivities(true)
        val settingsHome = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "settings.example.test"
                name = "settings.example.test.Home"
            }
        }
        shadowOf(compose.activity.packageManager).addResolveInfoForIntent(Intent(Settings.ACTION_SETTINGS), settingsHome)

        node(R.string.hestia_qr_open_settings).performClick()
        compose.runOnIdle {
            assertEquals(Settings.ACTION_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        }
    }

    @Test
    fun withNoSettingsAtAllOpenSettingsKeepsTheNoticeAndDoesNotCrash() {
        showDenied()
        shadowOf(compose.activity.application).checkActivities(true)

        node(R.string.hestia_qr_open_settings).performClick()
        node(R.string.hestia_qr_camera_denied).assertIsDisplayed()
        compose.runOnIdle {
            val started = generateSequence { shadowOf(compose.activity).nextStartedActivity }.map { it.action }.toList()
            assertFalse(Settings.ACTION_SETTINGS in started)
            assertFalse(Settings.ACTION_APPLICATION_DETAILS_SETTINGS in started)
        }
    }

    @Test
    fun aDenialThatAllowsAnotherAskShowsTheRationale() {
        show()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle {
            shadowOf(compose.activity.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.CAMERA, true)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }
        node(R.string.hestia_qr_camera_rationale).assertIsDisplayed()
    }

    private fun showDenied() {
        show()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle {
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }
        node(R.string.hestia_qr_camera_denied).assertIsDisplayed()
    }

    private fun show() {
        compose.setContent {
            MaterialTheme { HestiaQrScannerScreen(onPayload = {}, onCancel = {}, scanner = { Text(Scanner) }) }
        }
    }

    private fun node(res: Int) = compose.onNodeWithText(compose.activity.getString(res))

    private companion object {
        const val Scanner = "Fixture scanner"
    }
}
