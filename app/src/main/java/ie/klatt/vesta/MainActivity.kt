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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
        hestia.onAppForeground()
    }

    override fun onStop() {
        hestia.onAppStopped(isChangingConfigurations)
        super.onStop()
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
            VestaTheme {
                VestaContent(
                    hestia,
                    scan,
                    ReceiptLaunchers(
                        onCamera = ::openCamera,
                        onPhotoPicker = ::openPhotoPicker,
                        onChoosePhotos = ::openStagedPhotoPicker,
                        clipboardText = ::clipboardText,
                    ),
                )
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

    /** The signed-out scan asks nobody. A receipt that is being added needs its login. */
    private fun mayCapture(): Boolean = scan.submissionLogin?.let(hestia::mayAddReceipt) != false

    private fun clipboardText(): String {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        return clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
    }

    private fun openCamera() {
        if (!mayCapture()) return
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

    private fun openStagedPhotoPicker() {
        if (!mayCapture()) return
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
        if (!mayCapture()) return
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

/** What the receipt steps need from the activity. */
internal class ReceiptLaunchers(
    val onCamera: () -> Unit,
    val onPhotoPicker: () -> Unit,
    val onChoosePhotos: () -> Unit,
    val clipboardText: () -> String,
)

/** Home, or in front of it the receipt that is being added or scanned. */
@Composable
internal fun VestaContent(hestia: HestiaConnectionViewModel, scan: ReceiptScanViewModel, launchers: ReceiptLaunchers) {
    var showOfflineScan by rememberSaveable { mutableStateOf(false) }
    val returnToHestia = {
        hestia.leaveReceipt()
        scan.leaveCapture()
        scan.abandonSubmission()
        scan.abandonOfflineStaging()
        showOfflineScan = false
    }
    val login = scan.submissionLogin
    val visit = scan.submissionVisit
    when {
        login != null && visit != null -> ReceiptSteps(login, visit, hestia, scan, launchers, returnToHestia)
        showOfflineScan -> ReceiptPhotoStep(scan, launchers, onPaste = null, returnToHestia)
        else -> HestiaConnectionScreen(
            viewModel = hestia,
            onReceipts = { showOfflineScan = true },
            onAddReceipt = { hestia.receiptLogin()?.let(scan::beginSubmission) },
        )
    }
}

/** Adding a receipt in the steps of Vesta for iOS: photo, text, check and done. It ends with its [login]. */
@Composable
private fun ReceiptSteps(
    login: Long,
    visit: Long,
    hestia: HestiaConnectionViewModel,
    scan: ReceiptScanViewModel,
    launchers: ReceiptLaunchers,
    onLeave: () -> Unit,
) {
    val connection by hestia.ui.collectAsState()
    val pairing = hestia.devicePairing?.state?.collectAsState()?.value
    val opening by hestia.receiptSubmissionOpening.collectAsState()
    val submission = hestia.receiptSubmission.collectAsState().value
    val answer = key(submission) { submission?.store?.ui?.collectAsState()?.value }
    LaunchedEffect(login, connection.page, pairing, opening, submission) {
        if (scan.submissionLogin == login && !hestia.mayAddReceipt(login)) onLeave()
    }

    val sentText = answer?.page as? HestiaReceiptSubmissionPage.Text
    // Hestia did not read the text, or the person came back from the check: the scan kept the text and goes on with it.
    val returnsText = sentText != null && !answer.busy
    LaunchedEffect(submission, returnsText) {
        if (returnsText) {
            scan.resumeText(answer.issue, sentText.corrections)
            hestia.closeReceiptSubmission()
        }
    }

    val checking = opening == HestiaReceiptSubmissionOpening.Checking
    when {
        !hestia.mayAddReceipt(login) -> {
            BackHandler(onBack = onLeave)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
        submission != null && sentText == null -> HestiaReceiptSubmissionScreen(
            submission.store,
            onLeave,
            onPairAgain = {
                onLeave()
                hestia.openDevicePairingScreen()
            },
            notice = scan.ui.overlapNotice(),
        )
        scan.ui.showsText -> ReceiptTextScreen(
            scan.ui,
            checking,
            reading = sentText != null,
            issue = scan.ui.message
                ?: R.string.hestia_network_unavailable.takeIf { opening == HestiaReceiptSubmissionOpening.Unavailable },
            ReceiptTextActions(
                onEdit = { text -> scan.editSubmissionText(login, visit, text) },
                onRead = {
                    scan.submittableSubmission(login, visit)?.let {
                        hestia.readReceiptText(login, it.text, it.source, it.corrections)
                    }
                },
                onStartOver = { if (!hestia.stopReceiptCheck()) scan.startOver() },
                onBack = { if (!hestia.stopReceiptCheck()) scan.back() },
                onCancel = onLeave,
            ),
        )
        else -> ReceiptPhotoStep(scan, launchers, onPaste = { scan.useText(launchers.clipboardText()) }, onLeave)
    }
}

/** The photo step, or without [onPaste] the signed-out scan. */
@Composable
private fun ReceiptPhotoStep(
    scan: ReceiptScanViewModel,
    launchers: ReceiptLaunchers,
    onPaste: (() -> Unit)?,
    onLeave: () -> Unit,
) {
    BackHandler { if (!scan.back()) onLeave() }
    ReceiptScreen(
        state = scan.ui,
        actions = ReceiptScreenActions(
            onCamera = launchers.onCamera,
            onPhotoPicker = launchers.onPhotoPicker,
            onLongReceipt = scan::startStaging,
            onEditText = scan::editText,
            onHestia = onLeave,
            onPaste = onPaste,
            onText = { scan.showText() },
        ),
        staging = ReceiptStagingActions(
            onCamera = launchers.onCamera,
            onChoosePhotos = launchers.onChoosePhotos,
            onMove = scan::moveStagedPhoto,
            onRemove = scan::removeStagedPhoto,
            onDone = scan::recognizeStagedPhotos,
            onStartOver = scan::stopStaging,
            thumbnail = scan::loadThumbnail,
        ),
    )
}

internal class ReceiptScreenActions(
    val onCamera: () -> Unit,
    val onPhotoPicker: () -> Unit,
    val onLongReceipt: () -> Unit,
    val onHestia: () -> Unit,
    val onEditText: (String) -> Unit,
    /** Null on the signed-out scan, which has no steps: it shows the text below the photo buttons. */
    val onPaste: (() -> Unit)?,
    val onText: () -> Unit = {},
)

/** The photo step of a receipt that is being added, or the signed-out scan. */
@Composable
internal fun ReceiptScreen(state: ReceiptScanUi, actions: ReceiptScreenActions, staging: ReceiptStagingActions) {
    if (actions.onPaste == null) {
        Scaffold { insets -> ReceiptCapture(insets, state, actions, staging) }
    } else {
        ReceiptStepScaffold(
            actions = { HestiaTextButton(actions.onHestia) { Text(stringResource(R.string.hestia_pairing_cancel)) } },
        ) { insets -> ReceiptCapture(insets, state, actions, staging) }
    }
}

@Composable
private fun ReceiptCapture(
    insets: PaddingValues,
    state: ReceiptScanUi,
    actions: ReceiptScreenActions,
    staging: ReceiptStagingActions,
) {
    val signedOut = actions.onPaste == null
    Box(
        modifier = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = if (signedOut) 32.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (signedOut) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge)
                Text(stringResource(R.string.scan_on_device), style = MaterialTheme.typography.bodyLarge)
            }
            val stagedPhotos = state.stagedPhotos
            if (stagedPhotos != null) {
                ReceiptPhotoStaging(state, stagedPhotos, staging)
            } else {
                ReceiptCaptureOptions(state, actions)
            }
            if (signedOut) {
                HestiaTextButton(onClick = actions.onHestia) { Text(stringResource(R.string.hestia_open)) }
            } else if (stagedPhotos == null) {
                Text(
                    stringResource(R.string.scan_on_device),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
            state.message?.let { ReceiptIssue(it) }
            if (state.offersCameraSettings) {
                val context = LocalContext.current
                OutlinedButton(onClick = context::openAppSettings) {
                    Text(stringResource(R.string.hestia_qr_open_settings))
                }
            }
            state.text?.takeIf { signedOut && stagedPhotos == null }?.let { text ->
                state.overlapNotice()?.invoke()
                OutlinedTextField(
                    colors = hestiaTextFieldColors(),
                    value = text,
                    onValueChange = actions.onEditText,
                    enabled = !state.isBusy,
                    label = { Text(stringResource(R.string.hestia_submission_text)) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 5,
                    maxLines = 12,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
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
        Text(stringResource(R.string.hestia_submission_scan))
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
        HestiaTextButton(onClick = onPaste, enabled = !state.isBusy) {
            Text(stringResource(R.string.hestia_submission_paste))
        }
    }
    OutlinedButton(onClick = actions.onLongReceipt, enabled = !state.isBusy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.receipt_long_scan))
    }
    // The text of a receipt that is being added waits here after going back to the photos.
    if (onPaste != null && state.text != null) {
        HestiaTextButton(onClick = actions.onText, enabled = !state.isBusy) {
            Text(stringResource(R.string.hestia_submission_back_to_text))
        }
    }
}

/** What to check because photos of a long receipt overlap, or null if there is nothing. */
internal fun ReceiptScanUi.overlapNotice(): (@Composable () -> Unit)? = overlapReview?.let { review ->
    {
        Column(modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(stringResource(review))
            additionalOverlapReview?.let { Text(stringResource(it)) }
            trimmedSeams.forEach { upper ->
                Text(stringResource(R.string.receipt_photos_seam_trimmed, upper, upper + 1))
            }
        }
    }
}
