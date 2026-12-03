package ie.klatt.vesta

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class ReceiptScanUi(
    val isWaitingForPhoto: Boolean = false,
    val isReading: Boolean = false,
    val text: String? = null,
    @StringRes val message: Int? = null,
    val cameraAvailable: Boolean = true,
    val photoPickerAvailable: Boolean = true,
) {
    val isBusy: Boolean get() = isWaitingForPhoto || isReading
}

internal class ReceiptScanViewModel(
    application: Application,
    private val savedState: SavedStateHandle,
    recognize: (suspend (Uri) -> String)?,
) : AndroidViewModel(application) {
    constructor(application: Application, savedState: SavedStateHandle) : this(application, savedState, null)

    private val scanner = ReceiptScanner(application)
    private val recognizePhoto = recognize ?: scanner::recognize
    private val offline = Scan()
    private var submission by mutableStateOf<Scan?>(null)
    private val active: Scan get() = submission ?: offline
    val submissionGeneration: Long? get() = submission?.authorizationGeneration

    // Each ActivityResult launcher can have one outstanding result, even after its scan closes.
    private var camera by mutableStateOf<PendingCamera?>(null)
    private var picker by mutableStateOf<PendingPicker?>(null)

    val ui: ReceiptScanUi
        get() {
            val scan = active
            return scan.ui.copy(
                isWaitingForPhoto = camera?.scan === scan || picker?.scan === scan,
                cameraAvailable = camera == null,
                photoPickerAvailable = picker == null,
            )
        }

    init {
        if (savedState.contains(CameraUri)) {
            camera = PendingCamera(
                localCameraUri(savedState.get<Any>(CameraUri)),
                offline.takeUnless { savedState.get<Any>(DiscardCameraInNewProcess) == true },
            )
        }
        if (savedState.get<Any>(PhotoPicker) == true) {
            picker = PendingPicker(offline.takeUnless { savedState.get<Any>(DiscardPickerInNewProcess) == true })
        }
        scanner.removeAbandonedCaptures(camera?.uri)
    }

    fun beginSubmission(generation: Long) {
        abandonSubmission()
        submission = Scan(generation)
    }

    fun abandonSubmission() {
        val scan = submission ?: return
        submission = null
        if (camera?.scan === scan) camera = camera?.copy(scan = null)
        if (picker?.scan === scan) picker = PendingPicker(null)
        scan.ocr?.cancel()
        scan.ui = ReceiptScanUi()
    }

    fun prepareCamera(): Uri? {
        if (ui.isBusy || camera != null) return null
        val scan = active
        val uri = try {
            scanner.createCapture()
        } catch (_: Exception) {
            scan.ui = scan.ui.copy(message = R.string.camera_unavailable)
            return null
        }
        camera = PendingCamera(uri, scan)
        savedState[CameraUri] = uri.toString()
        savedState[DiscardCameraInNewProcess] = scan !== offline
        scan.ui = scan.ui.copy(message = null)
        return uri
    }

    fun onCameraUnavailable() {
        val pending = removeCamera() ?: return
        pending.uri?.let(::deleteCapture)
        pending.scan?.let { it.ui = it.ui.copy(message = R.string.camera_unavailable) }
    }

    fun onCameraResult(saved: Boolean) {
        val pending = removeCamera() ?: return
        val uri = pending.uri
        val scan = pending.scan
        if (saved && uri != null && scan != null) {
            read(scan, uri, deleteAfterReading = true)
        } else {
            uri?.let(::deleteCapture)
            scan?.let { it.ui = it.ui.copy(message = R.string.receipt_unreadable.takeIf { saved }) }
        }
    }

    fun preparePhotoPicker(): Boolean {
        if (ui.isBusy || picker != null) return false
        val scan = active
        picker = PendingPicker(scan)
        savedState[PhotoPicker] = true
        savedState[DiscardPickerInNewProcess] = scan !== offline
        scan.ui = scan.ui.copy(message = null)
        return true
    }

    fun onPhotoPickerUnavailable() {
        removePicker()?.scan?.let { it.ui = it.ui.copy(message = R.string.photo_picker_unavailable) }
    }

    fun onPhotoPicked(uri: Uri?) {
        val scan = removePicker()?.scan ?: return
        if (uri != null) read(scan, uri, deleteAfterReading = false)
    }

    fun editText(text: String) {
        val scan = active
        if (scan.ui.text != null && !ui.isBusy) scan.ui = scan.ui.copy(text = text)
    }

    fun onTextRecognized(text: String) {
        active.ui = recognizedText(text)
    }

    override fun onCleared() {
        removeCamera()?.uri?.let(::deleteCapture)
        scanner.close()
    }

    private fun removeCamera(): PendingCamera? = camera.also {
        camera = null
        savedState.remove<Any>(CameraUri)
        savedState.remove<Any>(DiscardCameraInNewProcess)
    }

    private fun removePicker(): PendingPicker? = picker.also {
        picker = null
        savedState.remove<Any>(PhotoPicker)
        savedState.remove<Any>(DiscardPickerInNewProcess)
    }

    private fun localCameraUri(value: Any?): Uri? {
        val raw = value as? String ?: return null
        return Uri.parse(raw).takeIf(scanner::hasLocalCapture)
    }

    private fun deleteCapture(uri: Uri) {
        runCatching { scanner.deleteCapture(uri) }
    }

    private fun read(scan: Scan, uri: Uri, deleteAfterReading: Boolean) {
        scan.ui = ReceiptScanUi(isReading = true)
        // Take ownership of the capture before suspension so cancellation also reclaims it.
        scan.ocr = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val text = recognizePhoto(uri)
                currentCoroutineContext().ensureActive()
                if (scan === offline || scan === submission) scan.ui = recognizedText(text)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (scan === offline || scan === submission) scan.ui = ReceiptScanUi(message = R.string.receipt_unreadable)
            } finally {
                if (deleteAfterReading) deleteCapture(uri)
            }
        }
    }

    private fun recognizedText(text: String): ReceiptScanUi = if (text.isBlank()) {
        ReceiptScanUi(message = R.string.receipt_no_text)
    } else {
        ReceiptScanUi(text = text)
    }

    private class Scan(val authorizationGeneration: Long? = null) {
        var ui by mutableStateOf(ReceiptScanUi())
        var ocr: Job? = null
    }

    private data class PendingCamera(val uri: Uri?, val scan: Scan?)
    private class PendingPicker(val scan: Scan?)

    private companion object {
        const val CameraUri = "receiptCameraUri"
        const val PhotoPicker = "receiptPhotoPicker"
        const val DiscardCameraInNewProcess = "receiptDiscardCameraInNewProcess"
        const val DiscardPickerInNewProcess = "receiptDiscardPickerInNewProcess"
    }
}
