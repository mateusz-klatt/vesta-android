package ie.klatt.vesta

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class ReceiptScanUi(
    val isWaitingForPhoto: Boolean = false,
    val isReading: Boolean = false,
    val text: String? = null,
    @StringRes val message: Int? = null,
    val cameraAvailable: Boolean = true,
    val photoPickerAvailable: Boolean = true,
    /** Photos of a long receipt, in reading order, or null outside the long-receipt flow. */
    val stagedPhotos: List<Uri>? = null,
    @StringRes val overlapReview: Int? = null,
    /** Staged photos that could not be read. They must be removed or replaced before reading. */
    val unreadablePhotos: Set<Uri> = emptySet(),
    /** The 1-based upper photo of each seam trimmed using text alone. */
    val trimmedSeams: List<Int> = emptyList(),
    @StringRes val additionalOverlapReview: Int? = null,
    /** Whether a receipt that is being added is at its text step. The signed-out scan has no steps. */
    val showsText: Boolean = false,
) {
    val isBusy: Boolean get() = isWaitingForPhoto || isReading
    val offersCameraSettings: Boolean get() = message == R.string.receipt_camera_access_off
    val isStagingFull: Boolean get() = stagedPhotos?.let { ReceiptPhotoOrder(it).isFull } == true
}

internal data class SubmittableReceiptText(
    val text: String,
    val source: HestiaReceiptTextSource,
    val corrections: HestiaReceiptCorrections?,
)

internal class ReceiptScanViewModel(
    application: Application,
    private val savedState: SavedStateHandle,
    recognizePages: (suspend (List<Uri>) -> ReceiptPagesText)? = null,
    recognize: (suspend (Uri) -> ReceiptPagesText)?,
) : AndroidViewModel(application) {
    constructor(application: Application, savedState: SavedStateHandle) : this(application, savedState, null, null)

    private val scanner = ReceiptScanner(application)
    private val recognizePhoto = recognize ?: scanner::recognize
    private val recognizePhotos = recognizePages ?: scanner::recognizePages
    private val offline = Scan()
    private var nextVisit = 0L
    private var submission by mutableStateOf<Scan?>(null)
    private val active: Scan get() = submission ?: offline
    /** The login that the receipt is being added with, or null for the signed-out scan. */
    val submissionLogin: Long? get() = submission?.login
    /** Unique per [beginSubmission], so stale buttons cannot reach the offline scan or a newer submission. */
    val submissionVisit: Long? get() = submission?.visitId
    val textSource: HestiaReceiptTextSource get() = active.source

    // Each ActivityResult launcher can have one outstanding result, even after its scan closes.
    private var camera by mutableStateOf<PendingCamera?>(null)
    private var picker by mutableStateOf<PendingPicker?>(null)
    private var multiPicker by mutableStateOf<PendingPicker?>(null)

    // The scan whose camera permission request is outstanding, for the current capture visit only.
    // Only the offline scan's request survives a new process, and only until the visit ends.
    private var cameraPermissionFor: Scan? = null

    val ui: ReceiptScanUi
        get() {
            val scan = active
            val staged = scan.staged
            return scan.ui.copy(
                isWaitingForPhoto = camera?.scan === scan || picker?.scan === scan || multiPicker?.scan === scan,
                cameraAvailable = camera == null,
                // A long receipt with room for several photos uses the multi-photo picker.
                photoPickerAvailable = if (staged != null && usesMultiPicker(staged)) multiPicker == null else picker == null,
                stagedPhotos = staged,
                unreadablePhotos = scan.unreadable,
            )
        }

    init {
        if (savedState.contains(CameraUri)) {
            camera = PendingCamera(
                localCameraUri(savedState.get<Any>(CameraUri)),
                offline.takeUnless { savedState.get<Any>(DiscardCameraInNewProcess) == true },
                staging = savedState.get<Any>(CameraStaging) == true,
            )
        }
        if (savedState.get<Any>(PhotoPicker) == true) {
            picker = PendingPicker(
                offline.takeUnless { savedState.get<Any>(DiscardPickerInNewProcess) == true },
                staging = savedState.get<Any>(PhotoPickerStaging) == true,
            )
        }
        if (savedState.get<Any>(MultiPhotoPicker) == true) {
            multiPicker = PendingPicker(
                offline.takeUnless { savedState.get<Any>(DiscardMultiPickerInNewProcess) == true },
                staging = true,
            )
        }
        if (savedState.get<Any>(CameraPermissionOffline) == true) cameraPermissionFor = offline
        // Only the offline scan's photos survive a new process, like its pending camera capture.
        restoreStagedPhotos()
        scanner.removeAbandonedCaptures(camera?.uri, offline.staged.orEmpty())
    }

    fun beginSubmission(login: Long) {
        abandonSubmission()
        submission = Scan(login, ++nextVisit)
    }

    fun abandonSubmission() {
        val scan = submission ?: return
        submission = null
        if (camera?.scan === scan) camera = camera?.copy(scan = null)
        if (picker?.scan === scan) picker = PendingPicker(null)
        if (multiPicker?.scan === scan) multiPicker = PendingPicker(null, staging = true)
        cancelOcr(scan)
        scan.ui = ReceiptScanUi()
        scan.staged?.forEach(::deleteIfCapture)
        scan.staged = null
        dropSetAside(scan)
    }

    /** Opens the text step with pasted text. Card numbers are gone before it is shown here; keyboard paste is redacted before sending. */
    fun useText(pasted: String) {
        val scan = submission ?: return
        when {
            ui.isBusy -> Unit
            pasted.encodeToByteArray().size > MaxPastedBytes ->
                scan.ui = scan.ui.copy(message = R.string.receipt_text_too_long)
            // An empty clipboard must not replace a text that waits for the person.
            pasted.isBlank() && !scan.ui.text.isNullOrBlank() -> showText()
            else -> {
                scan.source = HestiaReceiptTextSource.Paste
                scan.ui = textStep(PANRedactor.redact(pasted))
            }
        }
    }

    /** What the person corrected on the check when Hestia read this same text before. */
    val textCorrections: HestiaReceiptCorrections?
        get() = submission?.let { scan -> scan.corrections?.takeIf { it.text == scan.ui.text } }

    /** The text is back from Hestia, which could not read it for the reason in [issue], or from the check. */
    fun resumeText(@StringRes issue: Int?, corrections: HestiaReceiptCorrections?) {
        submission?.corrections = corrections
        showText(issue)
    }

    /** Opens the text step again, with the reason if something is wrong with the text. */
    fun showText(@StringRes issue: Int? = null) {
        val scan = submission ?: return
        val text = scan.ui.text ?: return
        if (!ui.isBusy) scan.ui = scan.ui.copy(showsText = true, message = issue ?: tooLongMessage(text))
    }

    /** Leaves the text step without the text, like Start over on iOS. */
    fun startOver() {
        val scan = submission ?: return
        if (ui.isBusy) return
        scan.ui = ReceiptScanUi()
        scan.corrections = null
        dropSetAside(scan)
    }

    /**
     * Goes one step back in a receipt that is being added. What was typed or photographed stays for
     * [showText] and [startStaging].
     *
     * @return false on the first step, where going back leaves.
     */
    fun back(): Boolean {
        val scan = submission ?: return false
        val staged = scan.staged
        when {
            scan.ui.showsText -> scan.ui = scan.ui.copy(showsText = false, message = null)
            // A photo is on its way to what this step already has.
            ui.isWaitingForPhoto && (staged != null || scan.ui.text != null) -> Unit
            staged != null -> {
                cancelOcr(scan)
                scan.setAside = SetAsidePhotos(staged, scan.unreadable)
                updateStaged(scan, null)
                scan.ui = scan.ui.copy(isReading = false, message = null)
            }
            scan.ui.isReading && scan.ui.text != null -> {
                cancelOcr(scan)
                scan.ui = scan.ui.copy(isReading = false)
            }
            else -> return false
        }
        return true
    }

    fun prepareCamera(): Uri? {
        if (ui.isBusy || camera != null || ui.isStagingFull) return null
        val scan = active
        val staging = scan.staged != null
        val uri = try {
            scanner.createCapture()
        } catch (_: Exception) {
            scan.ui = scan.ui.copy(message = R.string.camera_unavailable)
            return null
        }
        camera = PendingCamera(uri, scan, staging)
        savedState[CameraUri] = uri.toString()
        savedState[DiscardCameraInNewProcess] = scan !== offline
        savedState[CameraStaging] = staging
        scan.ui = scan.ui.copy(message = null)
        return uri
    }

    /**
     * Binds the camera permission request about to be launched to the scan that asked for it. A new request
     * replaces an earlier Settings hint while the user answers.
     */
    fun requestCameraPermission() {
        cameraPermissionFor = active
        savedState[CameraPermissionOffline] = active === offline
        clearCameraSettingsHint(active)
    }

    /** Camera access came back, for example from Settings: no scan still needs to point there. */
    fun onCameraAccessRestored() {
        clearCameraSettingsHint(offline)
        submission?.let(::clearCameraSettingsHint)
    }

    private fun clearCameraSettingsHint(scan: Scan) {
        if (scan.ui.offersCameraSettings) scan.ui = scan.ui.copy(message = null)
    }

    /**
     * Ends this capture visit. A permission result that arrives later belongs to no capture, even if the user
     * comes back to the same offline scan before answering.
     */
    fun leaveCapture() {
        cameraPermissionFor = null
        savedState.remove<Boolean>(CameraPermissionOffline)
    }

    /**
     * Consumes the pending permission request. True only if the scan that asked for it is still the current scan:
     * a result for an abandoned scan, or for an authenticated scan lost with its process, opens no camera.
     */
    fun takeCameraPermissionRequest(): Boolean {
        val requester = cameraPermissionFor
        cameraPermissionFor = null
        savedState.remove<Boolean>(CameraPermissionOffline)
        return requester != null && requester === active
    }

    /**
     * A denial the system will ask about again keeps the plain failure message. One without a rationale, which may
     * be permanent or a dismissed prompt, points to Settings. Either way the next tap requests the permission again.
     */
    fun onCameraPermissionDenied(withoutRationale: Boolean) {
        if (ui.isBusy || camera != null) return
        val message = if (withoutRationale) R.string.receipt_camera_access_off else R.string.camera_unavailable
        active.ui = active.ui.copy(message = message)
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
        if (saved && uri != null && scan != null && pending.staging) {
            // A camera file that is gone stays as an unreadable row, so Done waits until it is removed.
            stage(scan, listOf(uri), unreadable = setOfNotNull(uri.takeUnless(scanner::hasLocalCapture)))
        } else if (saved && uri != null && scan != null) {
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
        val pending = removePicker() ?: return
        val scan = pending.scan ?: return
        when {
            uri == null -> Unit
            pending.staging -> stage(scan, listOf(uri))
            else -> read(scan, uri, deleteAfterReading = false)
        }
    }

    /** Starts the long-receipt flow, which collects photos before reading them in order. */
    fun startStaging() {
        val scan = active
        if (ui.isBusy || scan.staged != null) return
        val before = scan.setAside
        scan.setAside = null
        updateStaged(scan, before?.photos.orEmpty(), before?.unreadable.orEmpty())
        scan.ui = scan.ui.copy(message = null)
    }

    /** Leaves an empty long-receipt flow. Staged photos must be removed first. */
    fun stopStaging() {
        val scan = active
        if (ui.isBusy || scan.staged?.isEmpty() != true) return
        updateStaged(scan, null)
        scan.ui = scan.ui.copy(message = null)
    }

    fun moveStagedPhoto(photo: Uri, offset: Int) {
        val scan = active
        val staged = scan.staged ?: return
        if (!ui.isBusy) updateStaged(scan, ReceiptPhotoOrder(staged).moving(photo, offset).photos)
    }

    fun removeStagedPhoto(photo: Uri) {
        val scan = active
        val staged = scan.staged ?: return
        if (ui.isBusy || photo !in staged) return
        updateStaged(scan, ReceiptPhotoOrder(staged).removing(photo).photos)
        deleteIfCapture(photo)
        scan.ui = scan.ui.copy(message = null)
    }

    /**
     * Reserves the picker for more long-receipt photos and returns how many may be chosen.
     * More than one uses the multi-photo picker; one uses the single-photo picker.
     */
    fun prepareStagedPhotoPicker(): Int? {
        val scan = active
        val staged = scan.staged ?: return null
        if (ui.isBusy || !ui.photoPickerAvailable || ui.isStagingFull) return null
        val pending = PendingPicker(scan, staging = true)
        if (usesMultiPicker(staged)) {
            multiPicker = pending
            savedState[MultiPhotoPicker] = true
            savedState[DiscardMultiPickerInNewProcess] = scan !== offline
        } else {
            picker = pending
            savedState[PhotoPicker] = true
            savedState[DiscardPickerInNewProcess] = scan !== offline
            savedState[PhotoPickerStaging] = true
        }
        scan.ui = scan.ui.copy(message = null)
        return ReceiptPhotoOrder(staged).remainingSlots
    }

    fun onMultiPhotoPickerUnavailable() {
        removeMultiPicker()?.scan?.let { it.ui = it.ui.copy(message = R.string.photo_picker_unavailable) }
    }

    fun onPhotosPicked(uris: List<Uri>) {
        val scan = removeMultiPicker()?.scan ?: return
        stage(scan, uris)
    }

    /** Reads the staged photos in order, merges their overlaps and continues as one receipt. */
    fun recognizeStagedPhotos() {
        val scan = active
        val pages = scan.staged?.takeIf { it.isNotEmpty() } ?: return
        if (ui.isBusy || scan.unreadable.isNotEmpty()) return
        scan.ui = scan.ui.copy(isReading = true, message = null)
        val runId = ++scan.ocrRun
        scan.ocr = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = recognizePhotos(pages)
                // Abandoning or backing out cancels this run, so only the active job may update the scan.
                currentCoroutineContext().ensureActive()
                if (!isCurrentOcr(scan, runId, currentCoroutineContext().isActive)) return@launch
                if (result.unreadablePages.isNotEmpty()) {
                    // Keep every photo: reading on without one would make an incomplete receipt look complete.
                    updateStaged(scan, pages, result.unreadablePages.map(pages::get).toSet())
                    scan.ui = scan.ui.copy(isReading = false, message = R.string.receipt_unreadable)
                    return@launch
                }
                if (result.text.isBlank() && scan !== offline) {
                    // As on iOS, the photos of a receipt that is being added stay, so a better one can join them.
                    scan.ui = scan.ui.copy(isReading = false, message = R.string.receipt_no_text)
                    return@launch
                }
                updateStaged(scan, null)
                pages.forEach(::deleteIfCapture)
                scan.ui = recognizedText(scan, kept(scan), result.text, result.overlapReview, result.trimmedSeams)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the photos so a bad one can be removed before trying again.
                if (isCurrentOcr(scan, runId, currentCoroutineContext().isActive)) {
                    scan.ui = scan.ui.copy(isReading = false, message = R.string.receipt_unreadable)
                }
            }
        }
    }

    fun editText(text: String) = edit(active, text)

    /** Edits the text step only while [login] and [visitId] still identify the open submission. */
    fun editSubmissionText(login: Long, visitId: Long, text: String) {
        val scan = submission?.takeIf { it.login == login && it.visitId == visitId && it.ui.showsText } ?: return
        edit(scan, text)
    }

    private fun edit(scan: Scan, text: String) {
        if (scan.ui.text == null || ui.isBusy) return
        val message = if (exceedsSubmissionLimits(text)) {
            R.string.receipt_text_too_long
        } else {
            scan.ui.message.takeUnless { it == R.string.receipt_text_too_long }
        }
        scan.ui = scan.ui.copy(text = text, message = message)
    }

    /** The text when Hestia can accept it, or null after explaining why it cannot. */
    fun submittableText(): String? {
        val scan = active
        val text = scan.ui.text ?: return null
        val message = tooLongMessage(text)
        scan.ui = scan.ui.copy(message = message)
        return text.takeIf { message == null }
    }

    /** The text, source and corrections of [login] and [visitId], or null if that submission step is no longer open. */
    fun submittableSubmission(login: Long, visitId: Long): SubmittableReceiptText? {
        val scan = submission?.takeIf { it.login == login && it.visitId == visitId && it.ui.showsText } ?: return null
        if (ui.isBusy) return null
        val text = scan.ui.text ?: return null
        val message = tooLongMessage(text)
        scan.ui = scan.ui.copy(message = message)
        if (message != null) return null
        return SubmittableReceiptText(text, scan.source, scan.corrections?.takeIf { it.text == text })
    }

    /** Leaving the scanner abandons an offline long receipt: its reading stops and its camera files go. */
    fun abandonOfflineStaging() {
        val scan = offline
        val staged = scan.staged ?: return
        // Keep each reservation so a late result is drained, and drop it in a new process too.
        // While staging, every pending request of this scan belongs to the long receipt.
        camera?.takeIf { it.scan === scan }?.let {
            camera = it.copy(scan = null)
            savedState[DiscardCameraInNewProcess] = true
        }
        if (picker?.scan === scan) {
            picker = PendingPicker(null, staging = true)
            savedState[DiscardPickerInNewProcess] = true
        }
        if (multiPicker?.scan === scan) {
            multiPicker = PendingPicker(null, staging = true)
            savedState[DiscardMultiPickerInNewProcess] = true
        }
        cancelOcr(scan)
        scan.ui = scan.ui.copy(isReading = false, message = null)
        updateStaged(scan, null)
        staged.forEach(::deleteIfCapture)
    }

    fun onTextRecognized(text: String) {
        val scan = active
        scan.ui = recognizedText(scan, kept(scan), text)
    }

    /** A small preview of a staged photo, or null when it can no longer be read. */
    suspend fun loadThumbnail(photo: Uri): ImageBitmap? = try {
        scanner.loadThumbnail(photo).asImageBitmap()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    override fun onCleared() {
        removeCamera()?.uri?.let(::deleteCapture)
        listOfNotNull(offline, submission).forEach { scan ->
            scan.staged?.forEach(::deleteIfCapture)
            dropSetAside(scan)
        }
        scanner.close()
    }

    private fun removeCamera(): PendingCamera? = camera.also {
        camera = null
        savedState.remove<Any>(CameraUri)
        savedState.remove<Any>(DiscardCameraInNewProcess)
        savedState.remove<Any>(CameraStaging)
    }

    private fun removePicker(): PendingPicker? = picker.also {
        picker = null
        savedState.remove<Any>(PhotoPicker)
        savedState.remove<Any>(DiscardPickerInNewProcess)
        savedState.remove<Any>(PhotoPickerStaging)
    }

    private fun removeMultiPicker(): PendingPicker? = multiPicker.also {
        multiPicker = null
        savedState.remove<Any>(MultiPhotoPicker)
        savedState.remove<Any>(DiscardMultiPickerInNewProcess)
    }

    private fun usesMultiPicker(staged: List<Uri>): Boolean = ReceiptPhotoOrder(staged).remainingSlots > 1

    private fun stage(scan: Scan, uris: List<Uri>, unreadable: Set<Uri> = emptySet()) {
        val staged = scan.staged
        if (staged == null) {
            uris.forEach(::deleteIfCapture)
            return
        }
        val added = ReceiptPhotoOrder(staged).adding(uris)
        added.rejected.forEach(::deleteIfCapture)
        updateStaged(scan, added.order.photos, scan.unreadable + unreadable)
    }

    private fun updateStaged(scan: Scan, photos: List<Uri>?, unreadable: Set<Uri> = scan.unreadable) {
        scan.staged = photos
        scan.unreadable = photos.orEmpty().filterTo(mutableSetOf()) { it in unreadable }
        if (scan !== offline) return
        if (photos == null) {
            savedState.remove<Any>(StagedPhotos)
            savedState.remove<Any>(UnreadablePhotos)
        } else {
            savedState[StagedPhotos] = ArrayList(photos.map(Uri::toString))
            savedState[UnreadablePhotos] = ArrayList(scan.unreadable.map(Uri::toString))
        }
    }

    private fun restoreStagedPhotos() {
        val photos = savedUris(StagedPhotos)?.take(ReceiptPhotoOrder.MAX_PHOTOS) ?: return
        // A camera file that disappeared stays as a row to remove, so no page goes missing silently.
        val missing = photos.filter { scanner.isCapture(it) && !scanner.hasLocalCapture(it) }
        updateStaged(offline, photos, savedUris(UnreadablePhotos).orEmpty().toSet() + missing)
    }

    private fun savedUris(key: String): List<Uri>? =
        (savedState.get<Any>(key) as? List<*>)?.filterIsInstance<String>()?.map(Uri::parse)

    private fun exceedsSubmissionLimits(text: String): Boolean =
        text.isNotBlank() && HestiaReceiptSubmissionApi.preparedText(text) == null

    private fun tooLongMessage(text: String): Int? = R.string.receipt_text_too_long.takeIf { exceedsSubmissionLimits(text) }

    private fun isCurrent(scan: Scan): Boolean = scan === offline || scan === submission

    private fun isCurrentOcr(scan: Scan, runId: Long, isActive: Boolean): Boolean =
        isActive && isCurrent(scan) && scan.ocrRun == runId

    private fun cancelOcr(scan: Scan) {
        scan.ocrRun++
        scan.ocr?.cancel()
        scan.ocr = null
    }

    private fun deleteIfCapture(uri: Uri) {
        if (scanner.isCapture(uri)) deleteCapture(uri)
    }

    private fun localCameraUri(value: Any?): Uri? {
        val raw = value as? String ?: return null
        // Keep a capture whose file is gone, so its result can still be accounted for.
        return Uri.parse(raw).takeIf(scanner::isCapture)
    }

    private fun deleteCapture(uri: Uri) {
        runCatching { scanner.deleteCapture(uri) }
    }

    /** A receipt that is being added keeps its text until a new one is there. The signed-out scan shows one at a time. */
    private fun kept(scan: Scan): ReceiptScanUi = if (scan === offline) ReceiptScanUi() else scan.ui.copy(message = null)

    private fun dropSetAside(scan: Scan) {
        scan.setAside?.photos?.forEach(::deleteIfCapture)
        scan.setAside = null
    }

    private fun read(scan: Scan, uri: Uri, deleteAfterReading: Boolean) {
        val before = kept(scan)
        scan.ui = before.copy(isReading = true)
        val runId = ++scan.ocrRun
        // Take ownership of the capture before suspension so cancellation also reclaims it.
        scan.ocr = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = recognizePhoto(uri)
                currentCoroutineContext().ensureActive()
                if (isCurrentOcr(scan, runId, currentCoroutineContext().isActive)) {
                    scan.ui = recognizedText(scan, before, result.text, result.overlapReview)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrentOcr(scan, runId, currentCoroutineContext().isActive)) {
                    scan.ui = before.copy(message = R.string.receipt_unreadable)
                }
            } finally {
                if (deleteAfterReading) deleteCapture(uri)
            }
        }
    }

    /** What [scan] shows once a photo is read. Without readable text it stays as it was [before]. */
    private fun recognizedText(
        scan: Scan,
        before: ReceiptScanUi,
        text: String,
        overlapReview: ReceiptOverlapReview? = null,
        trimmedSeams: List<Int> = emptyList(),
    ): ReceiptScanUi {
        if (text.isBlank()) return before.copy(isReading = false, message = R.string.receipt_no_text)
        scan.source = HestiaReceiptTextSource.LocalOcr
        return textStep(text).copy(
            overlapReview = overlapReview?.message,
            trimmedSeams = trimmedSeams,
            additionalOverlapReview = overlapReview?.additionalMessage,
            showsText = scan !== offline,
        )
    }

    private fun textStep(text: String) = ReceiptScanUi(text = text, message = tooLongMessage(text), showsText = true)

    private class Scan(val login: Long? = null, val visitId: Long = 0L) {
        var ui by mutableStateOf(ReceiptScanUi())
        var staged by mutableStateOf<List<Uri>?>(null)
        var unreadable by mutableStateOf<Set<Uri>>(emptySet())
        var ocr: Job? = null
        var ocrRun = 0L
        var source = HestiaReceiptTextSource.LocalOcr
        var corrections: HestiaReceiptCorrections? = null

        /** Photos of a long receipt that wait while another step is open. */
        var setAside: SetAsidePhotos? = null
    }

    private class SetAsidePhotos(val photos: List<Uri>, val unreadable: Set<Uri>)

    private data class PendingCamera(val uri: Uri?, val scan: Scan?, val staging: Boolean = false)
    private class PendingPicker(val scan: Scan?, val staging: Boolean = false)

    private companion object {
        /** Twice what Hestia takes, as on iOS: there is no reason to search a longer text for card numbers. */
        const val MaxPastedBytes = 64 * 1024
        const val CameraUri = "receiptCameraUri"
        const val CameraPermissionOffline = "receiptCameraPermissionOffline"
        const val PhotoPicker = "receiptPhotoPicker"
        const val DiscardCameraInNewProcess = "receiptDiscardCameraInNewProcess"
        const val DiscardPickerInNewProcess = "receiptDiscardPickerInNewProcess"
        const val CameraStaging = "receiptCameraStaging"
        const val PhotoPickerStaging = "receiptPhotoPickerStaging"
        const val MultiPhotoPicker = "receiptMultiPhotoPicker"
        const val DiscardMultiPickerInNewProcess = "receiptDiscardMultiPickerInNewProcess"
        const val StagedPhotos = "receiptStagedPhotos"
        const val UnreadablePhotos = "receiptUnreadablePhotos"
    }
}
