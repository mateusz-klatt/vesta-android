package ie.klatt.vesta

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** Declaring CAMERA for the QR scanner means receipt capture must hold it before ACTION_IMAGE_CAPTURE. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp", application = ReceiptEditorTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptCameraPermissionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Before
    fun prepareCaptureProvider() {
        Robolectric.setupContentProvider(ReceiptCaptureProvider::class.java)
    }

    @Test
    fun notYetRequestedAsksFirstAndTakesThePictureOnGrant() {
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()

        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        assertEquals(listOf(Manifest.permission.CAMERA), request.requestedPermissions.toList())
        compose.runOnIdle {
            assertEquals(listOf(RequestPermissions), startedActions())
            assertFalse(scan.ui.isWaitingForPhoto)
        }

        compose.runOnIdle {
            shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED),
            )
        }
        compose.runOnIdle {
            assertEquals(listOf(MediaStore.ACTION_IMAGE_CAPTURE), startedActions())
            assertTrue(scan.ui.isWaitingForPhoto)
        }
    }

    @Test
    fun aDenialTheSystemWillAskAboutAgainKeepsThePlainMessageAndPhotosStillWork() {
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }

        compose.runOnIdle {
            // "Don't allow" once: the system will show the request again on the next tap.
            setRationale(true)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }

        compose.onNodeWithText("Could not open the camera.").assertIsDisplayed()
        compose.onNodeWithText(OpenSettings).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(RequestPermissions), startedActions())
            assertFalse(scan.ui.isWaitingForPhoto)
        }
        compose.onNodeWithText("Choose a photo").performClick()
        compose.runOnIdle {
            assertEquals(listOf(MediaStore.ACTION_PICK_IMAGES), startedActions())
            assertTrue(scan.ui.isWaitingForPhoto)
        }
    }

    @Test
    fun aDenialForGoodPointsToSettingsAndOpensThisAppsSettingsPage() {
        val scan = openScan()
        // A second "Don't allow": the system offered a rationale before the request and no longer does after it.
        compose.runOnIdle { setRationale(true) }
        compose.onNodeWithText("Take a photo").performClick()
        denyCameraRequest()

        compose.onNodeWithText(AccessOff).assertIsDisplayed()
        compose.onNodeWithText("Could not open the camera.").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(RequestPermissions), startedActions())
            assertFalse(scan.ui.isWaitingForPhoto)
        }

        compose.onNodeWithText(OpenSettings).performClick()
        compose.runOnIdle {
            val settings = shadowOf(compose.activity).nextStartedActivity
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.action)
            assertEquals("package:${compose.activity.packageName}", settings.dataString)
        }
    }

    @Test
    fun aDenialForGoodInTheLongReceiptFlowAlsoPointsToSettings() {
        rememberAnEarlierRequest()
        openScan()
        compose.onNodeWithText("Scan a long receipt").performClick()
        compose.onNodeWithText("Take a photo").performClick()
        denyCameraRequest()

        compose.onNodeWithText(AccessOff).assertIsDisplayed()
        compose.onNodeWithText(OpenSettings).performClick()
        compose.runOnIdle {
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        }
    }

    @Test
    fun aFirstEverDismissalIsAOneTimeDenialAndTheNextTapAsksAgain() {
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()
        // Back or a tap outside the first prompt: denied, with the rationale flag false before and after.
        denyCameraRequest()

        compose.onNodeWithText("Could not open the camera.").assertIsDisplayed()
        compose.onNodeWithText(AccessOff).assertDoesNotExist()
        compose.onNodeWithText(OpenSettings).assertDoesNotExist()
        compose.runOnIdle { startedActions() }

        compose.onNodeWithText("Take a photo").performClick()
        compose.runOnIdle {
            assertEquals(listOf(RequestPermissions), startedActions())
            assertFalse(scan.ui.isWaitingForPhoto)
        }
        // The app has now asked before, so the same false-to-false result means the system denied it for good.
        denyCameraRequest()
        compose.onNodeWithText(AccessOff).assertIsDisplayed()
        compose.onNodeWithText(OpenSettings).assertIsDisplayed()
    }

    @Test
    fun aDenialForGoodAfterAnEarlierRequestPointsToSettings() {
        rememberAnEarlierRequest()
        openScan()
        compose.onNodeWithText("Take a photo").performClick()
        denyCameraRequest()

        compose.onNodeWithText(AccessOff).assertIsDisplayed()
        compose.onNodeWithText(OpenSettings).assertIsDisplayed()
    }

    @Test
    fun withoutAnAppSettingsPageOpenSettingsFallsBackToTheSettingsHome() {
        rememberAnEarlierRequest()
        openScan()
        compose.onNodeWithText("Take a photo").performClick()
        denyCameraRequest()
        compose.runOnIdle {
            startedActions()
            shadowOf(compose.activity.application).checkActivities(true)
            val settingsHome = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = "settings.example.test"
                    name = "settings.example.test.Home"
                }
            }
            shadowOf(compose.activity.packageManager).addResolveInfoForIntent(Intent(Settings.ACTION_SETTINGS), settingsHome)
        }

        compose.onNodeWithText(OpenSettings).performClick()
        compose.runOnIdle {
            assertEquals(Settings.ACTION_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        }
    }

    @Test
    fun withNoSettingsAtAllOpenSettingsKeepsTheHintAndDoesNotCrash() {
        rememberAnEarlierRequest()
        openScan()
        compose.onNodeWithText("Take a photo").performClick()
        denyCameraRequest()
        compose.runOnIdle {
            startedActions()
            shadowOf(compose.activity.application).checkActivities(true)
        }

        compose.onNodeWithText(OpenSettings).performClick()
        compose.onNodeWithText(AccessOff).assertIsDisplayed()
        compose.onNodeWithText(OpenSettings).assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String?>(), startedSettings()) }
    }

    @Test
    fun returningWithTheCameraAllowedClearsOnlyTheSettingsHint() {
        rememberAnEarlierRequest()
        val scan = openScan()
        compose.runOnIdle { scan.onTextRecognized("Fixture line") }
        compose.onNodeWithText("Take a photo").performClick()
        denyCameraRequest()
        compose.onNodeWithText(AccessOff).assertIsDisplayed()

        // Returning without a change keeps the hint.
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText(AccessOff).assertIsDisplayed()

        shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText(AccessOff).assertDoesNotExist()
        compose.onNodeWithText(OpenSettings).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(scan.ui.message)
            assertEquals("Fixture line", scan.ui.text)
        }
    }

    @Test
    fun aNewRequestClearsTheSettingsHintWhileTheUserAnswers() {
        rememberAnEarlierRequest()
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()
        denyCameraRequest()
        compose.onNodeWithText(AccessOff).assertIsDisplayed()
        val first = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }

        compose.onNodeWithText("Take a photo").performClick()
        compose.onNodeWithText(AccessOff).assertDoesNotExist()
        compose.onNodeWithText(OpenSettings).assertDoesNotExist()
        compose.runOnIdle {
            assertNull(scan.ui.message)
            assertTrue(first !== shadowOf(compose.activity).lastRequestedPermission)
        }
    }

    @Test
    fun theFirstRequestIsClassifiedByTheRationaleAfterItsResultNotBeforeIt() {
        val scan = openScan()
        // Before any request the rationale flag is false, which alone would look like a denial for good.
        compose.runOnIdle { assertFalse(compose.activity.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) }
        compose.onNodeWithText("Take a photo").performClick()

        compose.onNodeWithText(AccessOff).assertDoesNotExist()
        compose.runOnIdle { assertNull(scan.ui.message) }
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle {
            setRationale(true)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }
        compose.onNodeWithText("Could not open the camera.").assertIsDisplayed()
        compose.onNodeWithText(AccessOff).assertDoesNotExist()
    }

    @Test
    fun grantedTakesThePictureDirectly() {
        shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()

        compose.runOnIdle {
            assertEquals(listOf(MediaStore.ACTION_IMAGE_CAPTURE), startedActions())
            assertNull(shadowOf(compose.activity).lastRequestedPermission)
            assertTrue(scan.ui.isWaitingForPhoto)
        }
    }

    @Test
    fun aGrantAfterActivityRecreationStillTakesThePictureForTheSameScan() {
        openScan()
        compose.onNodeWithText("Take a photo").performClick()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle { startedActions() }

        compose.activityRule.scenario.recreate()
        val scan = compose.runOnIdle { ViewModelProvider(compose.activity)[ReceiptScanViewModel::class.java] }
        compose.runOnIdle {
            shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED),
            )
        }
        compose.runOnIdle {
            assertEquals(listOf(MediaStore.ACTION_IMAGE_CAPTURE), startedActions())
            assertTrue(scan.ui.isWaitingForPhoto)
        }
    }

    @Test
    fun aResultForAnAbandonedScanOpensNoOfflineCamera() {
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle {
            startedActions()
            // Stand in for an authenticated scan that asked and was abandoned before the user answered,
            // leaving the offline scan current.
            scan.beginSubmission(1)
            scan.requestCameraPermission()
            scan.abandonSubmission()
        }

        compose.runOnIdle {
            shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED),
            )
        }
        compose.runOnIdle {
            assertEquals(emptyList<String?>(), startedActions())
            assertFalse(scan.ui.isWaitingForPhoto)
            assertNull(scan.ui.message)
            assertNull(scan.ui.stagedPhotos)
        }
    }

    @Test
    fun aGrantAfterLeavingTheScanOpensNothingEvenIfTheScanWasReopened() {
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle {
            startedActions()
            compose.activity.onBackPressedDispatcher.onBackPressed()
        }
        // The same offline scan object is used again by the next visit.
        compose.onNodeWithText("Scan receipt").performClick()

        compose.runOnIdle {
            shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED),
            )
        }
        compose.runOnIdle {
            assertEquals(emptyList<String?>(), startedActions())
            assertFalse(scan.ui.isWaitingForPhoto)
            assertNull(scan.ui.message)
            assertNull(scan.ui.stagedPhotos)
        }
    }

    private fun setRationale(show: Boolean) {
        shadowOf(compose.activity.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.CAMERA, show)
    }

    private fun rememberAnEarlierRequest() {
        CameraPermissionHistory(ApplicationProvider.getApplicationContext()).markRequested()
    }

    /** Denies the outstanding request with the rationale flag false after it. */
    private fun denyCameraRequest() {
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }
        compose.runOnIdle {
            setRationale(false)
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
            // The system's result dispatch also ends the request, so the activity may ask again.
            ReflectionHelpers.setField(compose.activity, "mHasCurrentPermissionsRequest", false)
        }
    }

    private fun startedSettings(): List<String?> = generateSequence { shadowOf(compose.activity).nextStartedActivity }
        .map { it.action }
        .filter { it == Settings.ACTION_SETTINGS || it == Settings.ACTION_APPLICATION_DETAILS_SETTINGS }
        .toList()

    private fun startedActions(): List<String?> = generateSequence {
        shadowOf(compose.activity).nextStartedActivityForResult
    }.map { it.intent.action }.toList()

    private fun openScan(): ReceiptScanViewModel {
        compose.onNodeWithText("Scan receipt").performClick()
        val activity = compose.activity
        return compose.runOnIdle { ViewModelProvider(activity)[ReceiptScanViewModel::class.java] }
    }

    private companion object {
        const val RequestPermissions = "android.content.pm.action.REQUEST_PERMISSIONS"
        const val AccessOff = "Camera access is off. Allow access in Settings to take a receipt photo."
        const val OpenSettings = "Open Settings"
    }
}
