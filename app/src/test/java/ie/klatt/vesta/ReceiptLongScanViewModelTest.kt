package ie.klatt.vesta

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = ReceiptEditorTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptLongScanViewModelTest {
    private val application: Application = ApplicationProvider.getApplicationContext()
    private val picked = (1..9).map { Uri.parse("content://fixture.example.test/photo-$it") }

    @Before
    fun prepareCaptureProvider() {
        Robolectric.setupContentProvider(ReceiptCaptureProvider::class.java)
    }

    @Test
    fun readsStagedCameraAndLibraryPhotosInTheirFinalOrder() {
        val read = mutableListOf<List<Uri>>()
        val scan = viewModel { pages ->
            read += pages
            ReceiptPagesText("SHOP\nTOTAL 1.00", ReceiptOverlapReview.TextAlignment)
        }
        assertNull(scan.ui.stagedPhotos)
        scan.startStaging()
        assertEquals(emptyList<Uri>(), scan.ui.stagedPhotos)

        val capture = checkNotNull(scan.prepareCamera())
        assertTrue(scan.ui.isWaitingForPhoto)
        scan.onCameraResult(saved = true)
        assertEquals(7, scan.prepareStagedPhotoPicker())
        assertFalse(scan.ui.photoPickerAvailable)
        assertTrue(scan.ui.isWaitingForPhoto)
        scan.onPhotosPicked(picked.take(2))
        assertEquals(listOf(capture) + picked.take(2), scan.ui.stagedPhotos)
        assertTrue(hasCapture(capture))

        scan.moveStagedPhoto(picked[1], -2)
        scan.moveStagedPhoto(capture, 1)
        scan.recognizeStagedPhotos()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(listOf(picked[1], picked[0], capture)), read)
        assertEquals("SHOP\nTOTAL 1.00", scan.ui.text)
        assertEquals(R.string.receipt_photos_overlap_estimated, scan.ui.overlapReview)
        assertNull(scan.ui.stagedPhotos)
        assertFalse(hasCapture(capture))
        scan.editText("SHOP\nTOTAL 2.00")
        assertEquals(R.string.receipt_photos_overlap_estimated, scan.ui.overlapReview)
    }

    @Test
    fun capsAStagedReceiptAtEightPhotos() {
        val scan = viewModel { error("Not read") }
        scan.startStaging()
        assertEquals(8, scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(picked.take(7))
        // One remaining slot uses the single-photo picker.
        assertEquals(1, scan.prepareStagedPhotoPicker())
        assertFalse(scan.ui.photoPickerAvailable)
        scan.onPhotoPicked(picked[7])
        assertEquals(picked.take(8), scan.ui.stagedPhotos)
        assertTrue(scan.ui.isStagingFull)
        assertNull(scan.prepareCamera())
        assertNull(scan.prepareStagedPhotoPicker())

        scan.removeStagedPhoto(picked[0])
        assertEquals(1, scan.prepareStagedPhotoPicker())
        scan.onPhotoPicked(null)
        assertEquals(1, scan.prepareStagedPhotoPicker())
        scan.onPhotoPickerUnavailable()
        assertEquals(R.string.photo_picker_unavailable, scan.ui.message)
        scan.removeStagedPhoto(picked[1])
        assertNull(scan.ui.message)

        assertEquals(2, scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(picked.drop(1).reversed())
        assertEquals(picked.drop(2).take(6) + picked[8] + picked[1], scan.ui.stagedPhotos)
    }

    @Test
    fun keepsPhotosWhenReadingFailsSoOneCanBeRemoved() {
        var fail = true
        val scan = viewModel {
            if (fail) throw IOException("Unreadable fixture")
            ReceiptPagesText(" ", null)
        }
        scan.startStaging()
        scan.recognizeStagedPhotos()
        assertFalse(scan.ui.isReading)
        val capture = checkNotNull(scan.prepareCamera())
        scan.onCameraResult(saved = true)
        assertEquals(7, scan.prepareStagedPhotoPicker())
        scan.onMultiPhotoPickerUnavailable()
        assertEquals(R.string.photo_picker_unavailable, scan.ui.message)
        assertTrue(scan.ui.photoPickerAvailable)
        assertEquals(7, scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(listOf(picked[0]))

        scan.recognizeStagedPhotos()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(R.string.receipt_unreadable, scan.ui.message)
        assertEquals(listOf(capture, picked[0]), scan.ui.stagedPhotos)
        assertTrue(hasCapture(capture))

        scan.stopStaging()
        assertNotNull(scan.ui.stagedPhotos)
        scan.removeStagedPhoto(capture)
        scan.removeStagedPhoto(capture)
        assertFalse(hasCapture(capture))
        fail = false
        scan.recognizeStagedPhotos()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(R.string.receipt_no_text, scan.ui.message)
        assertNull(scan.ui.stagedPhotos)

        scan.startStaging()
        scan.startStaging()
        scan.stopStaging()
        assertNull(scan.ui.stagedPhotos)
        scan.moveStagedPhoto(picked[0], 1)
        scan.removeStagedPhoto(picked[0])
        assertNull(scan.prepareStagedPhotoPicker())
    }

    @Test
    fun restoresOfflineStagingAndItsPendingRequestsInANewProcess() {
        val first = SavedStateHandle()
        val firstProcess = viewModel(first) { error("No result was delivered") }
        firstProcess.startStaging()
        val capture = checkNotNull(firstProcess.prepareCamera())
        firstProcess.onCameraResult(saved = true)
        assertEquals(7, firstProcess.prepareStagedPhotoPicker())

        val second = copyOf(first)
        val secondProcess = viewModel(second) { error("No result was delivered") }
        assertEquals(listOf(capture), secondProcess.ui.stagedPhotos)
        assertTrue(secondProcess.ui.isWaitingForPhoto)
        secondProcess.onPhotosPicked(listOf(picked[0]))
        val pendingCapture = checkNotNull(secondProcess.prepareCamera())

        val third = copyOf(second)
        val thirdProcess = viewModel(third) { ReceiptPagesText("SHOP", ReceiptOverlapReview.Uncertain) }
        assertEquals(listOf(capture, picked[0]), thirdProcess.ui.stagedPhotos)
        thirdProcess.onCameraResult(saved = true)
        assertEquals(listOf(capture, picked[0], pendingCapture), thirdProcess.ui.stagedPhotos)
        thirdProcess.recognizeStagedPhotos()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(R.string.receipt_photos_overlap_uncertain, thirdProcess.ui.overlapReview)
        assertNull(viewModel(copyOf(third)) { error("Not read") }.ui.stagedPhotos)

        // A capture that no longer exists stays as a row marked unreadable, so no page goes missing silently.
        val staleState = SavedStateHandle(mapOf("receiptStagedPhotos" to arrayListOf(capture.toString(), "")))
        val stale = viewModel(staleState) { error("Not read") }
        assertEquals(listOf(capture, Uri.EMPTY), stale.ui.stagedPhotos)
        assertEquals(setOf(capture), stale.ui.unreadablePhotos)
        stale.recognizeStagedPhotos()
        assertFalse(stale.ui.isReading)
        assertEquals(setOf(capture), viewModel(copyOf(staleState)) { error("Not read") }.ui.unreadablePhotos)
        stale.removeStagedPhoto(capture)
        assertEquals(emptySet<Uri>(), stale.ui.unreadablePhotos)
        assertEquals(arrayListOf<String>(), staleState.get<List<String>>("receiptUnreadablePhotos"))
    }

    @Test
    fun aBlankPhotoBetweenReadableOnesIsKeptAndMarkedUntilRemoved() {
        val texts = mapOf(picked[0] to "SHOP\nRICE 2.00", picked[1] to " \n ", picked[2] to "TOTAL 2.00")
        val scan = viewModel { pages ->
            recognizeReceiptPages(pages) { ReceiptPageText(texts[it] ?: throw IOException("Missing")) }
        }
        scan.startStaging()
        val capture = checkNotNull(scan.prepareCamera())
        scan.onCameraResult(saved = true)
        assertEquals(7, scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(picked.take(3))

        scan.recognizeStagedPhotos()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(capture) + picked.take(3), scan.ui.stagedPhotos)
        assertEquals(setOf(capture, picked[1]), scan.ui.unreadablePhotos)
        assertEquals(R.string.receipt_unreadable, scan.ui.message)
        assertNull(scan.ui.text)
        assertTrue(hasCapture(capture))

        scan.removeStagedPhoto(capture)
        scan.recognizeStagedPhotos()
        assertFalse(scan.ui.isReading)
        scan.removeStagedPhoto(picked[1])
        assertEquals(emptySet<Uri>(), scan.ui.unreadablePhotos)
        scan.recognizeStagedPhotos()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("SHOP\nRICE 2.00\nTOTAL 2.00", scan.ui.text)
        assertNull(scan.ui.stagedPhotos)
    }

    @Test
    fun leavingTheScannerAbandonsOfflineStagingAndItsFiles() {
        val readings = mutableListOf<Continuation<ReceiptPagesText>>()
        val state = SavedStateHandle()
        val scan = viewModel(state) { suspendCoroutine { readings += it } }
        scan.abandonOfflineStaging()
        scan.startStaging()
        val capture = checkNotNull(scan.prepareCamera())
        scan.onCameraResult(saved = true)
        scan.recognizeStagedPhotos()
        assertTrue(scan.ui.isReading)

        scan.abandonOfflineStaging()
        assertFalse(scan.ui.isReading)
        assertNull(scan.ui.stagedPhotos)
        assertFalse(hasCapture(capture))
        assertNull(viewModel(copyOf(state)) { error("Not read") }.ui.stagedPhotos)
        readings.single().resume(ReceiptPagesText("Late fixture", null))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(scan.ui.text)

        // A camera or picker still open for the abandoned receipt is drained without adding to a new one.
        scan.startStaging()
        val pending = checkNotNull(scan.prepareCamera())
        scan.abandonOfflineStaging()
        scan.startStaging()
        scan.onCameraResult(saved = true)
        assertFalse(hasCapture(pending))
        assertEquals(8, scan.prepareStagedPhotoPicker())
        scan.abandonOfflineStaging()
        scan.startStaging()
        scan.onPhotosPicked(listOf(picked[0]))
        assertEquals(emptyList<Uri>(), scan.ui.stagedPhotos)
        assertEquals(8, scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(picked.take(7))
        assertEquals(1, scan.prepareStagedPhotoPicker())
        scan.abandonOfflineStaging()
        scan.startStaging()
        scan.onPhotoPicked(picked[0])
        assertEquals(emptyList<Uri>(), scan.ui.stagedPhotos)
    }

    @Test
    fun launchersAbandonedWithAnOfflineReceiptAreDroppedAfterRestoration() {
        val requests = listOf<(ReceiptScanViewModel) -> Unit>(
            { checkNotNull(it.prepareCamera()) },
            { assertEquals(8, it.prepareStagedPhotoPicker()) },
            {
                assertEquals(8, it.prepareStagedPhotoPicker())
                it.onPhotosPicked(picked.take(7))
                assertEquals(1, it.prepareStagedPhotoPicker())
            },
        )
        for (request in requests) {
            val state = SavedStateHandle()
            val firstProcess = viewModel(state) { error("No result was delivered") }
            firstProcess.startStaging()
            request(firstProcess)
            val pendingCapture = state.get<String>("receiptCameraUri")?.let(Uri::parse)
            firstProcess.abandonOfflineStaging()

            val replacement = viewModel(copyOf(state)) { error("Not read") }
            replacement.startStaging()
            assertFalse(replacement.ui.isBusy)
            replacement.onCameraResult(saved = true)
            replacement.onPhotosPicked(listOf(picked[8]))
            replacement.onPhotoPicked(picked[8])
            assertEquals(emptyList<Uri>(), replacement.ui.stagedPhotos)
            pendingCapture?.let { assertFalse(hasCapture(it)) }
        }
    }

    @Test
    fun aCameraResultWhoseFileIsGoneStaysAsAnUnreadableRow() {
        val state = SavedStateHandle()
        val firstProcess = viewModel(state) { error("No result was delivered") }
        firstProcess.startStaging()
        val restored = checkNotNull(firstProcess.prepareCamera())
        application.contentResolver.delete(restored, null, null)

        val replacement = viewModel(copyOf(state)) { error("Not read") }
        assertTrue(replacement.ui.isWaitingForPhoto)
        replacement.onCameraResult(saved = true)
        assertEquals(listOf(restored), replacement.ui.stagedPhotos)
        assertEquals(setOf(restored), replacement.ui.unreadablePhotos)
        replacement.recognizeStagedPhotos()
        assertFalse(replacement.ui.isReading)

        val current = checkNotNull(replacement.prepareCamera())
        application.contentResolver.delete(current, null, null)
        replacement.onCameraResult(saved = true)
        assertEquals(setOf(restored, current), replacement.ui.unreadablePhotos)
        replacement.removeStagedPhoto(restored)
        assertEquals(setOf(current), replacement.ui.unreadablePhotos)
        // A saved camera address outside the capture folder is never read or deleted.
        val foreign = SavedStateHandle(mapOf("receiptCameraUri" to picked[0].toString()))
        val stranger = viewModel(foreign) { error("Not read") }
        stranger.onCameraResult(saved = true)
        assertEquals(R.string.receipt_unreadable, stranger.ui.message)
    }

    @Test
    fun aReceiptOverTheSubmissionLimitsExplainsHowToFixIt() {
        val longest = List(500) { "ITEM $it 1.00" }.joinToString("\n")
        val tooLong = "$longest\nTOTAL 500.00"
        val scan = viewModel { ReceiptPagesText(tooLong, ReceiptOverlapReview.TextAlignment, listOf(1)) }
        scan.startStaging()
        assertEquals(8, scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(picked.take(2))
        scan.recognizeStagedPhotos()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(tooLong, scan.ui.text)
        assertEquals(R.string.receipt_text_too_long, scan.ui.message)
        assertEquals(listOf(1), scan.ui.trimmedSeams)
        assertNull(scan.submittableText())

        scan.editText(longest)
        assertNull(scan.ui.message)
        assertEquals(longest, scan.submittableText())
        scan.editText("x".repeat(32 * 1024 + 1))
        assertEquals(R.string.receipt_text_too_long, scan.ui.message)
        scan.editText("x".repeat(32 * 1024))
        assertNull(scan.ui.message)
        scan.onTextRecognized("SHOP")
        assertEquals("SHOP", scan.submittableText())
        scan.editText(" ")
        assertEquals(" ", scan.submittableText())
    }

    @Test
    fun anUnrelatedMessageSurvivesAnEditAndNoTextMeansNothingToSubmit() {
        val scan = viewModel { error("Not read") }
        assertNull(scan.submittableText())
        scan.onTextRecognized("SHOP")
        scan.startStaging()
        assertEquals(8, scan.prepareStagedPhotoPicker())
        scan.onMultiPhotoPickerUnavailable()
        scan.editText("SHOP 2")
        assertEquals(R.string.photo_picker_unavailable, scan.ui.message)
    }

    @Test
    fun restoresASinglePickerRequestForTheLastSlot() {
        val state = SavedStateHandle()
        val firstProcess = viewModel(state) { error("No result was delivered") }
        firstProcess.startStaging()
        assertEquals(8, firstProcess.prepareStagedPhotoPicker())
        firstProcess.onPhotosPicked(picked.take(7))
        assertEquals(1, firstProcess.prepareStagedPhotoPicker())

        val replacement = viewModel(copyOf(state)) { error("Not read") }
        replacement.onPhotoPicked(picked[7])
        assertEquals(picked.take(8), replacement.ui.stagedPhotos)
    }

    @Test
    fun discardsAStagedCaptureWhenItsReceiptWasNotRestored() {
        val state = SavedStateHandle()
        val firstProcess = viewModel(state) { error("No result was delivered") }
        firstProcess.startStaging()
        val pending = checkNotNull(firstProcess.prepareCamera())
        state.remove<Any>("receiptStagedPhotos")

        val replacement = viewModel(copyOf(state)) { error("Not read") }
        replacement.onCameraResult(saved = true)
        assertNull(replacement.ui.stagedPhotos)
        assertFalse(hasCapture(pending))
    }

    @Test
    fun abandoningAnAddRouteDeletesItsCapturesAndDrainsItsPicker() {
        val scan = viewModel { error("Not read") }
        scan.beginSubmission(1)
        scan.startStaging()
        val capture = checkNotNull(scan.prepareCamera())
        scan.onCameraResult(saved = true)
        assertEquals(7, scan.prepareStagedPhotoPicker())
        scan.abandonSubmission()
        assertFalse(hasCapture(capture))
        assertNull(scan.ui.stagedPhotos)

        scan.beginSubmission(2)
        scan.startStaging()
        assertFalse(scan.ui.photoPickerAvailable)
        assertFalse(scan.ui.isWaitingForPhoto)
        assertNull(scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(listOf(picked[0]))
        assertEquals(emptyList<Uri>(), scan.ui.stagedPhotos)
        assertTrue(scan.ui.photoPickerAvailable)
    }

    @Test
    fun goingBackSetsThePhotosOfALongReceiptAsideAndLeavingDeletesThem() {
        var page: suspend () -> ReceiptPagesText = { ReceiptPagesText(" ", null) }
        val scan = viewModel { page() }
        fun stagedCapture(): Uri {
            val capture = checkNotNull(scan.prepareCamera())
            scan.onCameraResult(saved = true)
            return capture
        }
        scan.beginSubmission(1)
        scan.startStaging()
        val capture = stagedCapture()
        assertEquals(7, scan.prepareStagedPhotoPicker())
        assertTrue("The photos on their way belong here", scan.back())
        scan.onPhotosPicked(listOf(picked[0]))
        val photos = listOf(capture, picked[0])
        assertEquals(photos, scan.ui.stagedPhotos)

        // As on iOS, photos without a text stay, so that a better one can join them.
        scan.recognizeStagedPhotos()
        assertEquals(R.string.receipt_no_text, scan.ui.message)
        assertEquals(photos, scan.ui.stagedPhotos)

        lateinit var late: Continuation<ReceiptPagesText>
        page = { suspendCoroutine { late = it } }
        scan.recognizeStagedPhotos()
        assertTrue(scan.back())
        late.resume(ReceiptPagesText("Late text", null))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(scan.ui.stagedPhotos)
        assertNull(scan.ui.text)
        assertFalse(scan.ui.isReading)
        assertTrue(hasCapture(capture))

        // An unreadable photo is still marked when the photos come back.
        scan.startStaging()
        page = { ReceiptPagesText("", null, unreadablePages = listOf(1)) }
        scan.recognizeStagedPhotos()
        scan.back()
        scan.startStaging()
        assertEquals(photos, scan.ui.stagedPhotos)
        assertEquals(setOf(picked[0]), scan.ui.unreadablePhotos)
        scan.back()
        scan.abandonSubmission()
        assertFalse(hasCapture(capture))

        scan.beginSubmission(2)
        scan.startStaging()
        assertEquals(emptyList<Uri>(), scan.ui.stagedPhotos)
        val second = stagedCapture()
        scan.back()
        scan.useText("Typed text")
        scan.startOver()
        assertFalse("Starting over forgets the photos too", hasCapture(second))
    }

    @Test
    fun abandonedReadingCannotReplaceALaterRoute() {
        val readings = mutableListOf<Continuation<ReceiptPagesText>>()
        val scan = viewModel { suspendCoroutine { readings += it } }
        for (generation in 3L..4L) {
            scan.beginSubmission(generation)
            scan.startStaging()
            assertEquals(8, scan.prepareStagedPhotoPicker())
            scan.onPhotosPicked(listOf(picked[0]))
            scan.recognizeStagedPhotos()
            assertTrue(scan.ui.isReading)
            scan.abandonSubmission()
        }
        readings[0].resume(ReceiptPagesText("Abandoned fixture", null))
        readings[1].resumeWithException(IOException("Abandoned failure"))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(scan.ui.text)
        assertNull(scan.ui.message)
        assertNull(scan.ui.stagedPhotos)
    }

    @Test
    fun aBusyScannerIgnoresStagingChangesAndExtraPhotosAreDropped() {
        val scan = viewModel { error("Not read") }
        scan.onPhotoPicked(null)
        scan.onMultiPhotoPickerUnavailable()
        assertNull(scan.ui.message)
        checkNotNull(scan.prepareCamera())
        scan.startStaging()
        assertNull(scan.ui.stagedPhotos)
        scan.onCameraResult(saved = false)
        scan.startStaging()
        assertEquals(8, scan.prepareStagedPhotoPicker())
        scan.stopStaging()
        assertEquals(emptyList<Uri>(), scan.ui.stagedPhotos)
        scan.onPhotosPicked(picked)
        assertEquals(picked.take(8), scan.ui.stagedPhotos)
        scan.removeStagedPhoto(picked[7])
        scan.removeStagedPhoto(picked[6])

        checkNotNull(scan.prepareCamera())
        assertNull(scan.prepareCamera())
        assertNull(scan.prepareStagedPhotoPicker())
        scan.moveStagedPhoto(picked[1], -1)
        scan.removeStagedPhoto(picked[0])
        scan.recognizeStagedPhotos()
        assertFalse(scan.ui.isReading)
        assertEquals(picked.take(6), scan.ui.stagedPhotos)
        scan.onCameraUnavailable()

        // A reserved picker makes the scanner busy, so it cannot be reserved twice.
        assertEquals(2, scan.prepareStagedPhotoPicker())
        assertNull(scan.prepareStagedPhotoPicker())
        picked.take(6).forEach(scan::removeStagedPhoto)
        scan.stopStaging()
        assertEquals(picked.take(6), scan.ui.stagedPhotos)
        scan.onPhotosPicked(emptyList())
        picked.take(6).forEach(scan::removeStagedPhoto)
        scan.stopStaging()
        assertNull(scan.ui.stagedPhotos)
    }

    @Test
    fun anAddRouteDrainsItsPickersInANewProcessWithoutRestoringPhotos() {
        val multi = SavedStateHandle()
        val multiProcess = viewModel(multi) { error("No result was delivered") }
        multiProcess.beginSubmission(5)
        multiProcess.startStaging()
        assertEquals(8, multiProcess.prepareStagedPhotoPicker())
        val multiReplacement = viewModel(copyOf(multi)) { error("Not read") }
        assertNull(multiReplacement.ui.stagedPhotos)
        assertFalse(multiReplacement.ui.isWaitingForPhoto)
        multiReplacement.onPhotosPicked(listOf(picked[0]))
        assertNull(multiReplacement.ui.stagedPhotos)

        val single = SavedStateHandle()
        val singleProcess = viewModel(single) { error("No result was delivered") }
        singleProcess.beginSubmission(6)
        singleProcess.startStaging()
        assertEquals(8, singleProcess.prepareStagedPhotoPicker())
        singleProcess.onPhotosPicked(picked.take(7))
        assertEquals(1, singleProcess.prepareStagedPhotoPicker())
        val singleReplacement = viewModel(copyOf(single)) { error("Not read") }
        singleReplacement.onPhotoPicked(picked[7])
        assertNull(singleReplacement.ui.stagedPhotos)
        assertNull(singleReplacement.ui.text)
    }

    @Test
    fun thumbnailLoadingStopsWithItsCaller() = runBlocking {
        val scan = viewModel { error("Not read") }
        val loading = async {
            cancel()
            scan.loadThumbnail(picked[0])
        }
        assertTrue(runCatching { loading.await() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun clearingTheScannerDeletesStagedCaptures() {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                viewModel { error("Not read") } as T
        }
        val scan = ViewModelProvider.create(store, factory)[ReceiptScanViewModel::class]
        scan.startStaging()
        val capture = checkNotNull(scan.prepareCamera())
        scan.onCameraResult(saved = true)
        store.clear()
        assertFalse(hasCapture(capture))
    }

    @Test
    fun loadsASmallThumbnailOrNothingForAnUnreadablePhoto() = runBlocking {
        val scan = viewModel { error("Not read") }
        val capture = checkNotNull(scan.prepareCamera())
        val bitmap = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        checkNotNull(application.contentResolver.openOutputStream(capture)).use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
        }
        val thumbnail = checkNotNull(scan.loadThumbnail(capture))
        assertEquals(72 to 144, thumbnail.width to thumbnail.height)
        assertNull(scan.loadThumbnail(picked[0]))
        scan.onCameraUnavailable()
    }

    @Test
    fun lateLongReceiptFailureAfterBackCannotClearANewerRead() {
        val pending = mutableListOf<Continuation<ReceiptPagesText>>()
        val scan = viewModel { suspendCoroutine { pending += it } }
        scan.beginSubmission(1)
        scan.startStaging()
        assertNotNull(scan.prepareStagedPhotoPicker())
        scan.onPhotosPicked(listOf(picked[0]))
        scan.recognizeStagedPhotos()
        assertTrue(scan.ui.isReading)

        assertTrue(scan.back())
        scan.startStaging()
        scan.recognizeStagedPhotos()
        assertTrue(scan.ui.isReading)
        pending.removeAt(0).resumeWithException(IllegalStateException("Late failure"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(scan.ui.isReading)
        assertNull(scan.ui.message)
        pending.removeAt(0).resume(ReceiptPagesText("MERGED TEXT", null))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("MERGED TEXT", scan.ui.text)
        assertFalse(scan.ui.isReading)
    }

    private fun viewModel(
        state: SavedStateHandle = SavedStateHandle(),
        recognizePages: suspend (List<Uri>) -> ReceiptPagesText,
    ) = ReceiptScanViewModel(application, state, recognizePages) { error("Single photos are not read") }

    private fun hasCapture(uri: Uri): Boolean = runCatching {
        application.contentResolver.openInputStream(uri)?.use { true } ?: false
    }.getOrDefault(false)

    private fun copyOf(state: SavedStateHandle): SavedStateHandle =
        SavedStateHandle(state.keys().associateWith { key -> state.get<Any>(key) })
}
