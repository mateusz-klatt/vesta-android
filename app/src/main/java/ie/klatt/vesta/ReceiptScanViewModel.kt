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
import kotlinx.coroutines.launch

internal data class ReceiptScanUi(
    val isWaitingForPhoto: Boolean = false,
    val isReading: Boolean = false,
    val text: String? = null,
    @StringRes val message: Int? = null,
) {
    val isBusy: Boolean get() = isWaitingForPhoto || isReading
}

internal class ReceiptScanViewModel(
    application: Application,
    private val savedState: SavedStateHandle,
) : AndroidViewModel(application) {
    private val scanner = ReceiptScanner(application)

    var ui by mutableStateOf(ReceiptScanUi())
        private set

    init {
        val pendingCapture = localCameraUri(savedState.get<Any>(CameraUri))
        val pendingPicker = pendingCapture == null && (savedState.get<Any>(PhotoPicker) as? Boolean) == true
        if (pendingCapture == null) savedState.remove<Any>(CameraUri)
        if (!pendingPicker) savedState.remove<Any>(PhotoPicker)
        scanner.removeAbandonedCaptures(pendingCapture)
        ui = ReceiptScanUi(isWaitingForPhoto = pendingCapture != null || pendingPicker)
    }

    fun prepareCamera(): Uri? {
        if (ui.isBusy) return null
        val uri = try {
            scanner.createCapture()
        } catch (_: Exception) {
            ui = ui.copy(message = R.string.camera_unavailable)
            return null
        }
        savedState[CameraUri] = uri.toString()
        ui = ui.copy(isWaitingForPhoto = true, message = null)
        return uri
    }

    fun onCameraUnavailable() {
        removePendingCapture()?.let { uri -> runCatching { scanner.deleteCapture(uri) } }
        ui = ui.copy(isWaitingForPhoto = false, message = R.string.camera_unavailable)
    }

    fun onCameraResult(saved: Boolean) {
        val pending = savedState.remove<Any>(CameraUri) ?: return
        val uri = localCameraUri(pending)
        if (saved && uri != null) {
            read(uri, deleteAfterReading = true)
        } else {
            uri?.let { runCatching { scanner.deleteCapture(it) } }
            ui = ui.copy(
                isWaitingForPhoto = false,
                message = if (saved) R.string.receipt_unreadable else null,
            )
        }
    }

    fun preparePhotoPicker(): Boolean {
        if (ui.isBusy) return false
        savedState[PhotoPicker] = true
        ui = ui.copy(isWaitingForPhoto = true, message = null)
        return true
    }

    fun onPhotoPickerUnavailable() {
        savedState.remove<Any>(PhotoPicker)
        ui = ui.copy(isWaitingForPhoto = false, message = R.string.photo_picker_unavailable)
    }

    fun onPhotoPicked(uri: Uri?) {
        if ((savedState.remove<Any>(PhotoPicker) as? Boolean) != true) return
        if (uri == null) {
            ui = ui.copy(isWaitingForPhoto = false)
        } else {
            read(uri, deleteAfterReading = false)
        }
    }

    fun clearText() {
        if (!ui.isBusy) ui = ReceiptScanUi()
    }

    fun editText(text: String) {
        if (ui.text != null && !ui.isBusy) ui = ui.copy(text = text)
    }

    fun onTextRecognized(text: String) {
        ui = if (text.isBlank()) {
            ReceiptScanUi(message = R.string.receipt_no_text)
        } else {
            ReceiptScanUi(text = text)
        }
    }

    override fun onCleared() {
        removePendingCapture()?.let { uri -> runCatching { scanner.deleteCapture(uri) } }
        scanner.close()
    }

    private fun removePendingCapture(): Uri? = localCameraUri(savedState.remove<Any>(CameraUri))

    private fun localCameraUri(value: Any?): Uri? {
        val raw = value as? String ?: return null
        return Uri.parse(raw).takeIf(scanner::hasLocalCapture)
    }

    private fun read(uri: Uri, deleteAfterReading: Boolean) {
        ui = ReceiptScanUi(isReading = true)
        // The file belongs to this coroutine from the moment capture was accepted.
        viewModelScope.launch {
            try {
                onTextRecognized(scanner.recognize(uri))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ui = ReceiptScanUi(message = R.string.receipt_unreadable)
            } finally {
                if (deleteAfterReading) runCatching { scanner.deleteCapture(uri) }
            }
        }
    }

    private companion object {
        const val CameraUri = "receiptCameraUri"
        const val PhotoPicker = "receiptPhotoPicker"
    }
}
