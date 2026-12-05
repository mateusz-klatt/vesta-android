package ie.klatt.vesta

import android.Manifest
import android.content.pm.PackageManager
import android.provider.MediaStore
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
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
    fun deniedShowsAMessageWithoutLaunchingAndPhotosStillWork() {
        val scan = openScan()
        compose.onNodeWithText("Take a photo").performClick()
        val request = compose.runOnIdle { shadowOf(compose.activity).lastRequestedPermission }

        compose.runOnIdle {
            compose.activity.onRequestPermissionsResult(
                request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
            )
        }

        compose.onNodeWithText("Could not open the camera.").assertIsDisplayed()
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
    }
}
