package ie.klatt.vesta

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp", application = ReceiptEditorTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptLongScanActivityTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Before
    fun prepareCaptureProvider() {
        // Refresh FileProvider's cached path when Robolectric supplies a new app cache directory.
        Robolectric.setupContentProvider(ReceiptCaptureProvider::class.java)
        // Receipt capture needs the CAMERA permission the QR scanner declares.
        shadowOf(compose.activity).grantPermissions(Manifest.permission.CAMERA)
    }

    @Test
    fun choosesSeveralPhotosAtOnceAndOnlyTheLastOneAlone() {
        compose.onNodeWithText("Scan receipt").performClick()
        val scan = viewModel()
        compose.onNodeWithText("Choose a photo").performClick()
        compose.runOnIdle { assertTrue(scan.ui.isWaitingForPhoto) }
        compose.runOnIdle { scan.onPhotoPicked(null) }
        compose.onNodeWithText("Scan a long receipt").performScrollTo().performClick()
        compose.onNodeWithText("Choose photos").performClick()
        val several = shadowOf(compose.activity).nextStartedActivityForResult
        assertEquals(MediaStore.ACTION_PICK_IMAGES, several.intent.action)
        assertEquals(ReceiptPhotoOrder.MAX_PHOTOS, several.intent.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 0))

        val photos = (1..7).map { Uri.parse("content://fixture.example.test/photo-$it") }
        shadowOf(compose.activity).receiveResult(several.intent, Activity.RESULT_OK, Intent().setData(photos[0]))
        compose.onNodeWithText("Photo 1").assertIsDisplayed()
        compose.onNodeWithText("Add another photo").performClick()
        compose.onNodeWithText("Choose photos").performClick()
        shadowOf(compose.activity).nextStartedActivityForResult
        compose.runOnIdle { scan.onPhotosPicked(photos.drop(1)) }
        compose.onNodeWithText("Photo 7").assertIsDisplayed()
        compose.onNodeWithText("Add another photo").performClick()
        compose.onNodeWithText("Choose photos").performClick()
        val single = shadowOf(compose.activity).nextStartedActivityForResult.intent
        assertEquals(MediaStore.ACTION_PICK_IMAGES, single.action)
        assertEquals(0, single.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 0))
        compose.runOnIdle { assertTrue(scan.ui.isWaitingForPhoto) }

        compose.runOnIdle { scan.onPhotoPicked(null) }
        compose.onNodeWithText("Add another photo").performClick()
        compose.onNodeWithText("Take a photo").performClick()
        compose.runOnIdle {
            assertTrue(scan.ui.isWaitingForPhoto)
            scan.onCameraResult(saved = false)
            assertEquals(photos, scan.ui.stagedPhotos)
            photos.forEach(scan::removeStagedPhoto)
        }
        compose.onNodeWithText("Start over").performClick()
        compose.runOnIdle { assertNull(scan.ui.stagedPhotos) }
        compose.onNodeWithText("Scan a long receipt").assertIsDisplayed()
    }

    @Test
    fun goingBackAbandonsAnOfflineLongReceipt() {
        compose.onNodeWithText("Scan receipt").performClick()
        val scan = viewModel()
        compose.onNodeWithText("Scan a long receipt").performScrollTo().performClick()
        compose.onNodeWithText("Take a photo").performClick()
        val capture = compose.runOnIdle {
            scan.onCameraResult(saved = true)
            checkNotNull(scan.ui.stagedPhotos).single()
        }
        compose.onNodeWithText("Photo 1").assertIsDisplayed()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertNull(scan.ui.stagedPhotos) }
        assertTrue(runCatching { compose.activity.contentResolver.openInputStream(capture)?.close() }.isFailure)
        compose.onNodeWithText("Scan receipt").performClick()
        compose.onNodeWithText("Scan a long receipt").assertIsDisplayed()
    }

    private fun viewModel(): ReceiptScanViewModel {
        val activity = compose.activity
        return compose.runOnIdle { ViewModelProvider(activity)[ReceiptScanViewModel::class.java] }
    }
}
