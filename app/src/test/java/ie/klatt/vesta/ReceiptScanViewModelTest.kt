package ie.klatt.vesta

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = ReceiptEditorTestApplication::class)
class ReceiptScanViewModelTest {
    private val application: Application = ApplicationProvider.getApplicationContext()
    private val firstPhoto = Uri.parse("content://fixture.example.test/first")
    private val secondPhoto = Uri.parse("content://fixture.example.test/second")

    @Before
    fun prepareCaptureProvider() {
        // Refresh FileProvider's cached path when Robolectric supplies a new app cache directory.
        Robolectric.setupContentProvider(ReceiptCaptureProvider::class.java)
    }

    @Test
    fun onlyADenialForGoodOffersSettingsAndACameraFailureKeepsThePlainMessage() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { "Unused fixture" }

        scan.onCameraPermissionDenied(forGood = false)
        assertEquals(R.string.camera_unavailable, scan.ui.message)
        assertFalse(scan.ui.offersCameraSettings)

        scan.onCameraPermissionDenied(forGood = true)
        assertEquals(R.string.receipt_camera_access_off, scan.ui.message)
        assertTrue(scan.ui.offersCameraSettings)

        // A camera that fails after the permission was granted is not a Settings problem.
        assertNotNull(scan.prepareCamera())
        assertNull(scan.ui.message)
        scan.onCameraUnavailable()
        assertEquals(R.string.camera_unavailable, scan.ui.message)
        assertFalse(scan.ui.offersCameraSettings)
    }

    @Test
    fun aRequestResultIsDeniedForGoodOnlyWithEvidenceThatTheSystemWillNotAskAgain() {
        fun forGood(granted: Boolean, before: Boolean, after: Boolean, requested: Boolean) =
            isDeniedForGood(granted, rationaleBefore = before, rationaleAfter = after, requestedBefore = requested)

        assertFalse(forGood(granted = true, before = true, after = false, requested = true))
        assertFalse("A first \"Don't allow\"", forGood(granted = false, before = false, after = true, requested = false))
        assertFalse("A dismissal that keeps the rationale", forGood(granted = false, before = true, after = true, requested = true))
        assertFalse("A first-ever dismissal", forGood(granted = false, before = false, after = false, requested = false))
        assertTrue("A second \"Don't allow\"", forGood(granted = false, before = true, after = false, requested = true))
        assertTrue("No prompt after an earlier request", forGood(granted = false, before = false, after = false, requested = true))
    }

    @Test
    fun restoredCameraAccessAndANewRequestClearOnlyTheSettingsHint() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { "Unused fixture" }
        scan.onTextRecognized("Fixture line")
        scan.onCameraPermissionDenied(forGood = true)
        scan.onCameraAccessRestored()
        assertNull(scan.ui.message)
        assertEquals("Fixture line", scan.ui.text)

        scan.onCameraPermissionDenied(forGood = false)
        scan.onCameraAccessRestored()
        assertEquals("Only the Settings hint is cleared", R.string.camera_unavailable, scan.ui.message)

        scan.onCameraPermissionDenied(forGood = true)
        scan.requestCameraPermission(rationaleBefore = true)
        assertNull(scan.ui.message)
        assertTrue(scan.cameraRationaleBeforeRequest)
        assertTrue(scan.takeCameraPermissionRequest())
        assertFalse(scan.cameraRationaleBeforeRequest)
    }

    @Test
    fun theRationaleAtLaunchSurvivesANewProcessWithTheOfflineRequest() {
        val saved = SavedStateHandle()
        ReceiptScanViewModel(application, saved) { "Unused fixture" }.requestCameraPermission(rationaleBefore = true)
        val restored = ReceiptScanViewModel(application, saved) { "Unused fixture" }
        assertTrue(restored.cameraRationaleBeforeRequest)
        restored.leaveCapture()
        assertFalse(restored.cameraRationaleBeforeRequest)
        assertFalse(ReceiptScanViewModel(application, saved) { "Unused fixture" }.cameraRationaleBeforeRequest)
    }

    @Test
    fun abandonedOcrCannotReplaceALaterAddAttemptOrClearOfflineText() {
        val resumes = mutableMapOf<Uri, Continuation<String>>()
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { uri ->
            // Deliberately ignore cancellation until the model's completion arrives.
            suspendCoroutine { resumes[uri] = it }
        }
        scan.onTextRecognized("Offline fixture")
        scan.beginSubmission(1)
        assertTrue(scan.preparePhotoPicker())
        scan.onPhotoPicked(firstPhoto)
        assertTrue(scan.ui.isReading)

        scan.abandonSubmission()
        assertEquals("Offline fixture", scan.ui.text)
        scan.beginSubmission(2)
        assertTrue(scan.preparePhotoPicker())
        scan.onPhotoPicked(secondPhoto)
        resumes.getValue(secondPhoto).resume("Current result")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Current result", scan.ui.text)

        resumes.getValue(firstPhoto).resume("Abandoned result")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Current result", scan.ui.text)
        scan.abandonSubmission()
        assertEquals("Offline fixture", scan.ui.text)
    }

    @Test
    fun abandonedCameraResultIsDrainedBeforeThatLauncherCanBeReused() {
        val recognized = mutableListOf<Uri>()
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { uri ->
            recognized += uri
            "Current fixture"
        }
        scan.beginSubmission(3)
        val abandoned = checkNotNull(scan.prepareCamera())
        scan.abandonSubmission()
        scan.beginSubmission(4)
        assertFalse(scan.ui.cameraAvailable)
        assertNull(scan.prepareCamera())
        assertTrue(scan.preparePhotoPicker())

        scan.onCameraResult(saved = true)
        assertTrue(scan.ui.cameraAvailable)
        assertTrue(scan.ui.isWaitingForPhoto)
        assertTrue(recognized.isEmpty())
        assertFalse(hasCapture(abandoned))
        scan.onPhotoPicked(null)

        val current = checkNotNull(scan.prepareCamera())
        scan.onCameraResult(saved = true)
        assertEquals(listOf(current), recognized)
        assertEquals("Current fixture", scan.ui.text)
        assertFalse(hasCapture(current))
    }

    @Test
    fun discardsTheOldPickerWithoutConsumingANewCameraResult() {
        val recognized = mutableListOf<Uri>()
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { uri ->
            recognized += uri
            "Current fixture"
        }
        scan.beginSubmission(5)
        assertTrue(scan.preparePhotoPicker())
        scan.abandonSubmission()
        scan.beginSubmission(6)
        assertFalse(scan.ui.photoPickerAvailable)
        assertFalse(scan.preparePhotoPicker())
        val current = checkNotNull(scan.prepareCamera())

        scan.onPhotoPicked(firstPhoto)
        assertTrue(scan.ui.photoPickerAvailable)
        assertTrue(scan.ui.isWaitingForPhoto)
        assertTrue(recognized.isEmpty())
        scan.onCameraResult(saved = true)
        assertEquals(listOf(current), recognized)
    }

    @Test
    fun processRestorationDrainsAddCaptureWithoutRestoringItsFileIntoAnOfflineScan() {
        val state = SavedStateHandle()
        val firstProcess = ReceiptScanViewModel(application, state) { error("No result was delivered") }
        firstProcess.beginSubmission(7)
        firstProcess.onTextRecognized("Private fixture")
        val pending = checkNotNull(firstProcess.prepareCamera())

        val recognized = mutableListOf<Uri>()
        val replacement = ReceiptScanViewModel(application, copyOf(state)) { uri ->
            recognized += uri
            "Offline fixture"
        }
        assertNull(replacement.submissionGeneration)
        assertNull(replacement.ui.text)
        assertFalse(replacement.ui.isBusy)
        assertFalse(replacement.ui.cameraAvailable)
        replacement.onCameraResult(saved = true)
        assertTrue(recognized.isEmpty())
        assertFalse(hasCapture(pending))
        assertTrue(replacement.preparePhotoPicker())
        replacement.onPhotoPicked(secondPhoto)
        assertEquals(listOf(secondPhoto), recognized)
        assertEquals("Offline fixture", replacement.ui.text)
    }

    @Test
    fun restoresTheExpectedOfflineCameraResult() {
        val state = SavedStateHandle()
        val firstProcess = ReceiptScanViewModel(application, state) { error("No result was delivered") }
        val pending = checkNotNull(firstProcess.prepareCamera())
        val recognized = mutableListOf<Uri>()
        val replacement = ReceiptScanViewModel(application, copyOf(state)) { uri ->
            recognized += uri
            "Offline fixture"
        }
        assertTrue(replacement.ui.isWaitingForPhoto)
        replacement.onCameraResult(saved = true)
        assertEquals(listOf(pending), recognized)
        assertEquals("Offline fixture", replacement.ui.text)
        assertFalse(hasCapture(pending))
    }

    @Test
    fun aCameraPermissionResultOpensTheCameraOnlyForTheScanThatAskedForIt() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { error("No photo was taken") }
        assertFalse("No request is pending", scan.takeCameraPermissionRequest())

        scan.beginSubmission(1)
        scan.requestCameraPermission()
        scan.abandonSubmission()
        assertFalse("The authenticated scan was abandoned", scan.takeCameraPermissionRequest())

        scan.beginSubmission(1)
        scan.requestCameraPermission()
        scan.beginSubmission(1)
        assertFalse("A new scan with the same generation is another capture", scan.takeCameraPermissionRequest())

        scan.requestCameraPermission()
        assertTrue(scan.takeCameraPermissionRequest())
        assertFalse("Each request is consumed once", scan.takeCameraPermissionRequest())

        scan.requestCameraPermission()
        scan.leaveCapture()
        assertFalse("The capture visit ended", scan.takeCameraPermissionRequest())
    }

    @Test
    fun onlyAnOfflineCameraPermissionRequestSurvivesANewProcess() {
        val authenticated = SavedStateHandle()
        ReceiptScanViewModel(application, authenticated) { error("No photo was taken") }.apply {
            beginSubmission(1)
            requestCameraPermission()
        }
        val lostSubmission = ReceiptScanViewModel(application, copyOf(authenticated)) { error("No photo was taken") }
        assertFalse(lostSubmission.takeCameraPermissionRequest())
        assertNull(lostSubmission.ui.message)

        val offline = SavedStateHandle()
        ReceiptScanViewModel(application, offline) { error("No photo was taken") }.requestCameraPermission()
        val restored = ReceiptScanViewModel(application, copyOf(offline)) { error("No photo was taken") }
        assertTrue(restored.takeCameraPermissionRequest())

        val left = SavedStateHandle()
        ReceiptScanViewModel(application, left) { error("No photo was taken") }.apply {
            requestCameraPermission()
            leaveCapture()
        }
        val afterLeaving = ReceiptScanViewModel(application, copyOf(left)) { error("No photo was taken") }
        assertFalse(afterLeaving.takeCameraPermissionRequest())
        assertFalse("Each request is consumed once", restored.takeCameraPermissionRequest())
    }

    private fun hasCapture(uri: Uri): Boolean = runCatching {
        application.contentResolver.openInputStream(uri)?.use { true } ?: false
    }.getOrDefault(false)

    private fun copyOf(state: SavedStateHandle): SavedStateHandle =
        SavedStateHandle(state.keys().associateWith { key -> state.get<Any>(key) })
}
