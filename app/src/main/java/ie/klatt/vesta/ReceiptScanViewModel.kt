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

    var ui by mutableStateOf(
        ReceiptScanUi(isWaitingForPhoto = savedState.contains(CameraUri) || savedState.contains(PhotoPicker)),
    )
        private set

    init {
        scanner.removeAbandonedCaptures(savedState.get<String>(CameraUri)?.let(Uri::parse))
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
        val uri = removePendingCapture() ?: return
        if (saved) {
            read(uri, deleteAfterReading = true)
        } else {
            runCatching { scanner.deleteCapture(uri) }
            ui = ui.copy(isWaitingForPhoto = false)
        }
    }

    fun preparePhotoPicker(): Boolean {
        if (ui.isBusy) return false
        savedState[PhotoPicker] = true
        ui = ui.copy(isWaitingForPhoto = true, message = null)
        return true
    }

    fun onPhotoPickerUnavailable() {
        savedState.remove<Boolean>(PhotoPicker)
        ui = ui.copy(isWaitingForPhoto = false, message = R.string.photo_picker_unavailable)
    }

    fun onPhotoPicked(uri: Uri?) {
        if (savedState.remove<Boolean>(PhotoPicker) != true) return
        if (uri == null) {
            ui = ui.copy(isWaitingForPhoto = false)
        } else {
            read(uri, deleteAfterReading = false)
        }
    }

    override fun onCleared() {
        removePendingCapture()?.let { uri -> runCatching { scanner.deleteCapture(uri) } }
        scanner.close()
    }

    private fun removePendingCapture(): Uri? = savedState.remove<String>(CameraUri)?.let(Uri::parse)

    private fun read(uri: Uri, deleteAfterReading: Boolean) {
        ui = ReceiptScanUi(isReading = true)
        // The file belongs to this coroutine from the moment capture was accepted.
        viewModelScope.launch {
            try {
                val text = scanner.recognize(uri)
                ui = if (text.isBlank()) {
                    ReceiptScanUi(message = R.string.receipt_no_text)
                } else {
                    ReceiptScanUi(text = text)
                }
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
