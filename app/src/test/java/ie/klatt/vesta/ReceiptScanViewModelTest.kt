package ie.klatt.vesta

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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
    fun onlyADenialWithoutARationaleOffersSettingsAndACameraFailureKeepsThePlainMessage() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { ReceiptPagesText("Unused fixture", null) }

        scan.onCameraPermissionDenied(withoutRationale = false)
        assertEquals(R.string.camera_unavailable, scan.ui.message)
        assertFalse(scan.ui.offersCameraSettings)

        scan.onCameraPermissionDenied(withoutRationale = true)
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
    fun aRequestResultPointsToSettingsOnlyWhenDeniedWithoutARationale() {
        assertFalse(isDeniedWithoutRationale(granted = true, shouldShowRationale = false))
        assertFalse(isDeniedWithoutRationale(granted = false, shouldShowRationale = true))
        assertTrue(isDeniedWithoutRationale(granted = false, shouldShowRationale = false))
    }

    @Test
    fun restoredCameraAccessAndANewRequestClearOnlyTheSettingsHint() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { ReceiptPagesText("Unused fixture", null) }
        scan.onTextRecognized("Fixture line")
        scan.onCameraPermissionDenied(withoutRationale = true)
        scan.onCameraAccessRestored()
        assertNull(scan.ui.message)
        assertEquals("Fixture line", scan.ui.text)

        scan.onCameraPermissionDenied(withoutRationale = false)
        scan.onCameraAccessRestored()
        assertEquals("Only the Settings hint is cleared", R.string.camera_unavailable, scan.ui.message)

        scan.onCameraPermissionDenied(withoutRationale = true)
        scan.requestCameraPermission()
        assertNull(scan.ui.message)
        assertEquals("Fixture line", scan.ui.text)
    }

    @Test
    fun singlePhotoShowsTheUnresolvedPricesNoteInTheEditor() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) {
            ReceiptPagesText("MLEKO\n11,00 A", ReceiptOverlapReview.UnresolvedPrices)
        }
        assertTrue(scan.preparePhotoPicker())
        scan.onPhotoPicked(firstPhoto)

        assertEquals("MLEKO\n11,00 A", scan.ui.text)
        assertEquals(R.string.receipt_photos_unresolved_prices, scan.ui.overlapReview)
    }

    @Test
    fun abandonedOcrCannotReplaceALaterAddAttemptOrClearOfflineText() {
        val resumes = mutableMapOf<Uri, Continuation<String>>()
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { uri ->
            // Deliberately ignore cancellation until the model's completion arrives.
            ReceiptPagesText(suspendCoroutine { resumes[uri] = it }, null)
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
            ReceiptPagesText("Current fixture", null)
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
            ReceiptPagesText("Current fixture", null)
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
            ReceiptPagesText("Offline fixture", null)
        }
        assertNull(replacement.submissionLogin)
        assertNull(replacement.ui.text)
        assertTrue("The text never reaches the saved state", state.keys().none { "Private" in state.get<Any>(it).toString() })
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
            ReceiptPagesText("Offline fixture", null)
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

    @Test
    fun aNewPhotoReplacesTheTextOnlyOnceItIsRead() {
        var page: suspend () -> ReceiptPagesText = { ReceiptPagesText(" ", null) }
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { page() }
        scan.beginSubmission(1)
        assertNull(scan.ui.text)
        assertFalse("Nothing to go back to", scan.back())
        scan.useText("Typed text")
        scan.editText("Typed text, corrected")
        assertEquals(HestiaReceiptTextSource.Paste, scan.textSource)
        assertTrue(scan.ui.showsText)
        assertTrue(scan.back())
        assertFalse(scan.ui.showsText)

        fun photo() {
            assertTrue(scan.preparePhotoPicker())
            scan.onPhotoPicked(firstPhoto)
        }
        photo()
        assertEquals(R.string.receipt_no_text, scan.ui.message)
        page = { error("Unreadable fixture") }
        photo()
        assertEquals(R.string.receipt_unreadable, scan.ui.message)
        assertFalse(scan.ui.showsText)
        assertEquals("Typed text, corrected", scan.ui.text)

        // Going back while a photo is read keeps the text too, and the late result changes nothing.
        lateinit var late: Continuation<ReceiptPagesText>
        page = { suspendCoroutine { late = it } }
        photo()
        assertTrue(scan.ui.isReading)
        assertTrue(scan.back())
        late.resume(ReceiptPagesText("Late text", null))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(scan.ui.isReading)
        scan.showText()
        assertTrue(scan.ui.showsText)
        assertEquals("Typed text, corrected", scan.ui.text)
        assertEquals(HestiaReceiptTextSource.Paste, scan.textSource)

        scan.back()
        page = { ReceiptPagesText("Photographed text", ReceiptOverlapReview.UnresolvedPrices) }
        photo()
        assertEquals("Photographed text", scan.ui.text)
        assertTrue(scan.ui.showsText)
        assertEquals(R.string.receipt_photos_unresolved_prices, scan.ui.overlapReview)
        assertEquals(HestiaReceiptTextSource.LocalOcr, scan.textSource)
    }

    @Test
    fun aPhotoOnItsWayKeepsTheStepItBelongsTo() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { ReceiptPagesText("Photographed text", null) }
        scan.beginSubmission(1)
        assertTrue(scan.preparePhotoPicker())
        assertFalse("Without a text there is nothing to keep", scan.back())
        scan.onPhotoPicked(null)
        scan.useText("Typed text")
        scan.back()
        assertTrue(scan.preparePhotoPicker())
        assertTrue(scan.back())
        assertTrue(scan.ui.isWaitingForPhoto)
        scan.useText("Ignored while waiting")
        scan.startOver()
        scan.showText()
        assertFalse(scan.ui.showsText)
        scan.onPhotoPicked(null)
        assertEquals("Typed text", scan.ui.text)
    }

    @Test
    fun pastedTextLosesCardNumbersAtOnceAndIsRefusedWhenItIsFarTooLong() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { error("No photo was taken") }
        scan.useText("Ignored on the signed-out scan")
        assertNull(scan.ui.text)

        scan.beginSubmission(1)
        scan.useText("")
        assertEquals("An empty clipboard opens the empty text step, as on iOS", "", scan.ui.text)
        assertTrue(scan.ui.showsText)
        scan.back()
        // Each of these letters takes two bytes.
        scan.useText("ż".repeat(32 * 1024 + 1))
        assertFalse(scan.ui.showsText)
        assertEquals(R.string.receipt_text_too_long, scan.ui.message)

        scan.useText("SHOP\nCARD 4111 1111 1111 1111")
        assertEquals("SHOP\nCARD [REDACTED]", scan.ui.text)
        assertNull(scan.ui.message)
        scan.back()
        scan.useText(" ")
        assertEquals("An empty clipboard replaces no text", "SHOP\nCARD [REDACTED]", scan.ui.text)
        assertTrue(scan.ui.showsText)

        // Longer than Hestia takes, but short enough to be shortened by hand.
        scan.useText("BREAD 4,99\n".repeat(4 * 1024))
        assertTrue(scan.ui.showsText)
        assertEquals(R.string.receipt_text_too_long, scan.ui.message)
        assertNull(scan.submittableText())
        scan.editText("Short enough")
        scan.showText(R.string.hestia_submission_draft_quota)
        assertEquals(R.string.hestia_submission_draft_quota, scan.ui.message)
        assertEquals("Short enough", scan.submittableText())
        assertNull("A new attempt starts without the old reason", scan.ui.message)

        scan.startOver()
        assertNull(scan.ui.text)
        scan.showText()
        assertFalse(scan.ui.showsText)
    }

    @Test
    fun staleSubmissionActionsCannotReachOfflineOrNewerSubmission() {
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) { error("No photo was taken") }
        scan.onTextRecognized("OFFLINE")

        scan.beginSubmission(1)
        val firstVisit = checkNotNull(scan.submissionVisit)
        scan.useText("FIRST")
        scan.abandonSubmission()
        assertNull(scan.submittableSubmission(1, firstVisit))
        scan.editSubmissionText(1, firstVisit, "BAD")
        assertEquals("OFFLINE", scan.ui.text)

        scan.beginSubmission(1)
        val secondVisit = checkNotNull(scan.submissionVisit)
        scan.useText("SECOND")
        assertNull(scan.submittableSubmission(1, firstVisit))
        scan.editSubmissionText(1, firstVisit, "STALE")
        assertEquals("SECOND", scan.ui.text)
        assertEquals("SECOND", scan.submittableSubmission(1, secondVisit)?.text)
    }

    @Test
    fun lateOcrFailureAfterBackCannotOverwritePasteOrClearANewerRead() {
        val pending = mutableListOf<Continuation<ReceiptPagesText>>()
        val scan = ReceiptScanViewModel(application, SavedStateHandle()) {
            suspendCoroutine { pending += it }
        }
        scan.beginSubmission(1)
        scan.useText("INITIAL")
        scan.back()
        assertTrue(scan.preparePhotoPicker())
        scan.onPhotoPicked(firstPhoto)
        assertTrue(scan.ui.isReading)

        assertTrue(scan.back())
        scan.useText("PASTED")
        pending.removeAt(0).resumeWithException(IllegalStateException("Late failure"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("PASTED", scan.ui.text)
        assertNull(scan.ui.message)
        assertFalse(scan.ui.isReading)

        scan.back()
        assertTrue(scan.preparePhotoPicker())
        scan.onPhotoPicked(firstPhoto)
        assertTrue(scan.back())
        assertTrue(scan.preparePhotoPicker())
        scan.onPhotoPicked(secondPhoto)
        pending.removeAt(0).resumeWithException(IllegalStateException("Late failure"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(scan.ui.isReading)
        assertNull(scan.ui.message)
        pending.removeAt(0).resume(ReceiptPagesText("NEW RESULT", null))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("NEW RESULT", scan.ui.text)
        assertFalse(scan.ui.isReading)
    }

    private fun hasCapture(uri: Uri): Boolean = runCatching {
        application.contentResolver.openInputStream(uri)?.use { true } ?: false
    }.getOrDefault(false)

    private fun copyOf(state: SavedStateHandle): SavedStateHandle =
        SavedStateHandle(state.keys().associateWith { key -> state.get<Any>(key) })
}
