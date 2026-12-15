package ie.klatt.vesta

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.SavedStateViewModelFactory
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        hestia.onAppForeground(resetRevokeBudget = (application as VestaApplication).isReturningToForeground())
    }

    private val scan: ReceiptScanViewModel by viewModels(
        extrasProducer = ::receiptStateCreationExtras,
        factoryProducer = { SavedStateViewModelFactory() },
    )
    private val hestia: HestiaConnectionViewModel by viewModels {
        viewModelFactory {
            initializer {
                val context = checkNotNull(this[APPLICATION_KEY])
                val presence = (context.applicationContext as? AlarmPresenceHost)?.alarm
                HestiaConnectionViewModel(
                    installationSessions = HestiaInstallationSessionStore(context),
                    pairingFactory = { scope, api ->
                        HestiaDevicePairingController(
                            scope,
                            HestiaDeviceCredentialStore(context),
                            FileHestiaDevicePairingAttemptStore(context),
                            api,
                            presenceIntent = { presence?.reportingIntent == true },
                            presenceReady = { presence?.enrollmentReady == true },
                            scheduleRevocations = { scheduleHestiaDeviceRevocations(context) },
                        )
                    },
                    alarmPresence = presence,
                    alarmPush = (context.applicationContext as? AlarmPushHost)?.alarmPush,
                )
            }
        }
    }
    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) {
        scan.onCameraResult(it)
    }

    // A declared CAMERA permission must be granted before ACTION_IMAGE_CAPTURE may be launched.
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Only the capture that asked may continue; a result for an abandoned scan opens nothing.
        if (!scan.takeCameraPermissionRequest()) return@registerForActivityResult
        if (granted) {
            openCamera()
        } else {
            // Asked only after a denied result: before any request the rationale flag is false as well.
            val rationale = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
            scan.onCameraPermissionDenied(isDeniedWithoutRationale(granted = false, shouldShowRationale = rationale))
        }
    }
    private val photoPicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        scan.onPhotoPicked(it)
    }
    private val multiPhotoPicker = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(ReceiptPhotoOrder.MAX_PHOTOS),
    ) {
        scan.onPhotosPicked(it)
    }

    // ComponentActivity's defaults include launch extras. Restore this screen from the registry alone.
    internal fun receiptStateCreationExtras(): CreationExtras = MutableCreationExtras().apply {
        this[APPLICATION_KEY] = checkNotNull(application)
        this[SAVED_STATE_REGISTRY_OWNER_KEY] = this@MainActivity
        this[VIEW_MODEL_STORE_OWNER_KEY] = this@MainActivity
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        routeAlarmNotification(intent)
    }

    /** A tap on an alarm notification opens the alarm screen, once; a recreation does not open it again. */
    private fun routeAlarmNotification(launch: Intent?) {
        if (launch == null) return
        if (!isAlarmNotificationLaunch(launch.action, launch.extras?.keySet().orEmpty())) return
        setIntent(Intent(this, MainActivity::class.java))
        hestia.openAlarmFromNotification()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) routeAlarmNotification(intent)
        setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme) {
                var showOfflineScan by rememberSaveable { mutableStateOf(false) }
                val connection by hestia.ui.collectAsState()
                val pairing = hestia.devicePairing?.state?.collectAsState()?.value
                val submission by hestia.receiptSubmission.collectAsState()
                val opening by hestia.receiptSubmissionOpening.collectAsState()
                val capture = scan.submissionGeneration
                val returnToHestia = {
                    hestia.closeReceiptSubmission()
                    scan.leaveCapture()
                    scan.abandonSubmission()
                    scan.abandonOfflineStaging()
                    showOfflineScan = false
                }
                val current = currentReceiptSubmission()
                val checking = isCheckingReceiptSubmission()
                val canCapture = canCaptureReceiptForSubmission()
                LaunchedEffect(connection.page, pairing, submission, opening, capture) {
                    if (capture != null && scan.submissionGeneration == capture &&
                        currentReceiptSubmission() == null && !isCheckingReceiptSubmission() &&
                        !canCaptureReceiptForSubmission()
                    ) {
                        returnToHestia()
                    }
                }
                when {
                    capture != null && current != null -> HestiaReceiptSubmissionScreen(
                        current.store,
                        returnToHestia,
                        onPairAgain = {
                            returnToHestia()
                            hestia.openDevicePairingScreen()
                        },
                    )
                    capture != null && (checking || !canCapture) -> {
                        BackHandler(onBack = returnToHestia)
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    }
                    capture != null || showOfflineScan -> {
                        BackHandler(onBack = returnToHestia)
                        ReceiptScreen(
                            state = scan.ui,
                            actions = ReceiptScreenActions(
                                onCamera = ::openCamera,
                                onPhotoPicker = ::openPhotoPicker,
                                onLongReceipt = ::startLongReceipt,
                                onEditText = scan::editText,
                                onHestia = returnToHestia,
                                onPaste = if (capture != null) ::pasteReceiptText else null,
                                onReview = if (capture != null) ::reviewScannedText else null,
                            ),
                            staging = stagingActions,
                        )
                    }
                    else -> HestiaConnectionScreen(
                        viewModel = hestia,
                        onReceipts = { showOfflineScan = true },
                        onAddReceipt = { currentReceiptCaptureGeneration()?.let(scan::beginSubmission) },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from Settings with the camera allowed: the hint that pointed there no longer applies.
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            scan.onCameraAccessRestored()
        }
    }

    private fun currentReceiptCaptureGeneration(): Long? =
        if (hestia.ui.value.page is HestiaConnectionPage.Home) {
            hestia.devicePairing?.receiptSubmissionAccess()?.generation
        } else {
            null
        }

    private fun currentReceiptSubmission(): HestiaReceiptSubmissionSession? =
        hestia.receiptSubmission.value?.takeIf(hestia::isCurrentReceiptSubmission)

    private fun isCheckingReceiptSubmission(): Boolean =
        hestia.ui.value.page is HestiaConnectionPage.Home &&
            hestia.receiptSubmissionOpening.value == HestiaReceiptSubmissionOpening.Checking

    private fun canCaptureReceiptForSubmission(): Boolean =
        hestia.receiptSubmissionOpening.value != HestiaReceiptSubmissionOpening.Rejected &&
            scan.submissionGeneration?.let { it == currentReceiptCaptureGeneration() } == true

    private fun pasteReceiptText() {
        if (!canCaptureReceiptForSubmission()) return
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
        hestia.openReceiptSubmission(text?.toString().orEmpty(), HestiaReceiptTextSource.Paste)
    }

    private fun reviewScannedText() {
        if (!canCaptureReceiptForSubmission()) return
        val text = scan.submittableText() ?: return
        hestia.openReceiptSubmission(text, HestiaReceiptTextSource.LocalOcr)
    }

    private fun openCamera() {
        if (scan.submissionGeneration != null && !canCaptureReceiptForSubmission()) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            scan.requestCameraPermission()
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        val uri = scan.prepareCamera() ?: return
        try {
            camera.launch(uri)
        } catch (_: RuntimeException) {
            scan.onCameraUnavailable()
        }
    }

    private val stagingActions by lazy {
        ReceiptStagingActions(
            onCamera = ::openCamera,
            onChoosePhotos = ::openStagedPhotoPicker,
            onMove = scan::moveStagedPhoto,
            onRemove = scan::removeStagedPhoto,
            onDone = scan::recognizeStagedPhotos,
            onStartOver = scan::stopStaging,
            thumbnail = scan::loadThumbnail,
        )
    }

    private fun startLongReceipt() {
        if (scan.submissionGeneration != null && !canCaptureReceiptForSubmission()) return
        scan.startStaging()
    }

    private fun openStagedPhotoPicker() {
        if (scan.submissionGeneration != null && !canCaptureReceiptForSubmission()) return
        val slots = scan.prepareStagedPhotoPicker() ?: return
        if (slots > 1) {
            val request = PickVisualMediaRequest.Builder()
                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly)
                .setMaxItems(slots)
                .setOrderedSelection(true)
                .build()
            try {
                multiPhotoPicker.launch(request)
            } catch (_: RuntimeException) {
                scan.onMultiPhotoPickerUnavailable()
            }
        } else {
            launchPhotoPicker()
        }
    }

    private fun openPhotoPicker() {
        if (scan.submissionGeneration != null && !canCaptureReceiptForSubmission()) return
        if (!scan.preparePhotoPicker()) return
        launchPhotoPicker()
    }

    private fun launchPhotoPicker() {
        try {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: RuntimeException) {
            scan.onPhotoPickerUnavailable()
        }
    }
}

private val LightScheme = lightColorScheme(primary = Color(0xFF245F56))
private val DarkScheme = darkColorScheme(primary = Color(0xFF8FD3C4))

internal class ReceiptScreenActions(
    val onCamera: () -> Unit,
    val onPhotoPicker: () -> Unit,
    val onLongReceipt: () -> Unit,
    val onHestia: () -> Unit,
    val onEditText: (String) -> Unit,
    val onPaste: (() -> Unit)?,
    val onReview: (() -> Unit)?,
)

@Composable
internal fun ReceiptScreen(state: ReceiptScanUi, actions: ReceiptScreenActions, staging: ReceiptStagingActions) {
    val onPaste = actions.onPaste
    Scaffold { insets ->
        Box(
            modifier = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val title = if (onPaste == null) R.string.app_name else R.string.hestia_submission_title
                Text(stringResource(title), style = MaterialTheme.typography.headlineLarge)
                Text(stringResource(R.string.scan_on_device), style = MaterialTheme.typography.bodyLarge)
                val stagedPhotos = state.stagedPhotos
                if (stagedPhotos != null) {
                    ReceiptPhotoStaging(state, stagedPhotos, staging)
                } else {
                    ReceiptCaptureOptions(state, actions)
                }
                TextButton(onClick = actions.onHestia) {
                    val label = if (onPaste == null) R.string.hestia_open else R.string.hestia_pairing_cancel
                    Text(stringResource(label))
                }

                if (state.isReading) {
                    Row(
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.reading_receipt))
                    }
                }
                state.message?.let { message ->
                    Text(
                        text = stringResource(message),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (state.offersCameraSettings) {
                    val context = LocalContext.current
                    OutlinedButton(onClick = context::openAppSettings) {
                        Text(stringResource(R.string.hestia_qr_open_settings))
                    }
                }
                state.text?.takeIf { stagedPhotos == null }?.let { text ->
                    ReceiptOverlapNotice(state)
                    OutlinedTextField(
                        value = text,
                        onValueChange = actions.onEditText,
                        enabled = !state.isBusy,
                        label = { Text(stringResource(R.string.recognized_text)) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 5,
                        maxLines = 12,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                        ),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    )
                    val onReview = actions.onReview
                    if (onReview != null) {
                        Button(onClick = onReview, enabled = !state.isBusy && text.isNotBlank()) {
                            Text(stringResource(R.string.hestia_submission_text))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReceiptCaptureOptions(state: ReceiptScanUi, actions: ReceiptScreenActions) {
    Button(
        onClick = actions.onCamera,
        enabled = !state.isBusy && state.cameraAvailable,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.take_receipt_photo))
    }
    OutlinedButton(
        onClick = actions.onPhotoPicker,
        enabled = !state.isBusy && state.photoPickerAvailable,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.pick_receipt_photo))
    }
    val onPaste = actions.onPaste
    if (onPaste != null) {
        TextButton(onClick = onPaste, enabled = !state.isBusy) {
            Text(stringResource(R.string.hestia_submission_paste))
        }
    }
    OutlinedButton(onClick = actions.onLongReceipt, enabled = !state.isBusy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.receipt_long_scan))
    }
}

@Composable
private fun ReceiptOverlapNotice(state: ReceiptScanUi) {
    val review = state.overlapReview ?: return
    Column(modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        Text(stringResource(review))
        state.additionalOverlapReview?.let { Text(stringResource(it)) }
        state.trimmedSeams.forEach { upper ->
            Text(stringResource(R.string.receipt_photos_seam_trimmed, upper, upper + 1))
        }
    }
}
