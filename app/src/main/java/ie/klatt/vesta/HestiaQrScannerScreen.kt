package ie.klatt.vesta

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/** One scanner visit. It delivers at most one payload, and nothing once cancelled or left. */
internal class HestiaQrScanSession {
    private var open = true

    /** Closes the session and reports whether it was still open. */
    fun close(): Boolean = open.also { open = false }
}

internal enum class HestiaCameraAccess { Checking, Available, Rationale, Denied, Unavailable }

/** The camera permission as the scanner sees it, so JVM tests can drive every state without a camera. */
internal class HestiaCameraPermission(
    val hasCamera: () -> Boolean,
    val isGranted: () -> Boolean,
    val shouldShowRationale: () -> Boolean,
    val request: () -> Unit,
    val openSettings: () -> Unit,
)

@Composable
internal fun rememberHestiaCameraPermission(onResult: (HestiaCameraAccess) -> Unit): HestiaCameraPermission {
    val context = LocalContext.current
    val shouldShowRationale = {
        context.findActivity()?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true
    }
    // The registry redelivers a result after recreation to this launcher, not to a captured callback.
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onResult(cameraAccessAfterRequest(granted, shouldShowRationale()))
    }
    return remember(context, launcher) {
        HestiaCameraPermission(
            hasCamera = { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) },
            isGranted = {
                context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            },
            shouldShowRationale = shouldShowRationale,
            request = { launcher.launch(Manifest.permission.CAMERA) },
            openSettings = {
                val app = Uri.fromParts("package", context.packageName, null)
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
            },
        )
    }
}

internal fun cameraAccessAfterRequest(granted: Boolean, shouldShowRationale: Boolean): HestiaCameraAccess = when {
    granted -> HestiaCameraAccess.Available
    shouldShowRationale -> HestiaCameraAccess.Rationale
    else -> HestiaCameraAccess.Denied
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaQrScannerScreen(
    onPayload: (String) -> Unit,
    onCancel: () -> Unit,
    cameraPermission: @Composable (onResult: (HestiaCameraAccess) -> Unit) -> HestiaCameraPermission =
        { rememberHestiaCameraPermission(it) },
    scanner: @Composable (onResult: (HestiaQrScanResult) -> Unit) -> Unit = { HestiaCameraQrScanner(it) },
) {
    // A decode can land after Cancel but before this screen leaves composition. Close the session first.
    val session = remember { HestiaQrScanSession() }
    DisposableEffect(session) { onDispose(session::close) }
    val cancel = {
        session.close()
        onCancel()
    }
    BackHandler(onBack = cancel)
    var access by remember { mutableStateOf(HestiaCameraAccess.Checking) }
    var requested by rememberSaveable { mutableStateOf(false) }
    val latestOnPayload by rememberUpdatedState(onPayload)
    val permission = cameraPermission { access = it }

    fun request() {
        requested = true
        access = HestiaCameraAccess.Checking
        permission.request()
    }

    fun evaluate() {
        when {
            !permission.hasCamera() -> access = HestiaCameraAccess.Unavailable
            permission.isGranted() -> access = HestiaCameraAccess.Available
            permission.shouldShowRationale() -> access = HestiaCameraAccess.Rationale
            !requested -> request()
            access != HestiaCameraAccess.Checking -> access = HestiaCameraAccess.Denied
        }
    }

    // Check again on return from Settings, as iOS does when the scene becomes active.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, permission) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { evaluate() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hestia_qr_scan_title)) },
                actions = {
                    TextButton(onClick = cancel) { Text(stringResource(R.string.hestia_pairing_cancel)) }
                },
            )
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.Center) {
            when (access) {
                HestiaCameraAccess.Checking -> CircularProgressIndicator()
                HestiaCameraAccess.Available -> scanner { result ->
                    when (result) {
                        is HestiaQrScanResult.Payload -> if (session.close()) latestOnPayload(result.value)
                        HestiaQrScanResult.Unavailable -> access =
                            if (permission.isGranted()) HestiaCameraAccess.Unavailable else HestiaCameraAccess.Denied
                    }
                }
                HestiaCameraAccess.Rationale -> ScannerNotice(R.string.hestia_qr_camera_rationale) {
                    Button(onClick = ::request) { Text(stringResource(R.string.hestia_qr_scan)) }
                }
                HestiaCameraAccess.Denied -> ScannerNotice(R.string.hestia_qr_camera_denied) {
                    Button(onClick = permission.openSettings) { Text(stringResource(R.string.hestia_qr_open_settings)) }
                }
                HestiaCameraAccess.Unavailable -> ScannerNotice(R.string.hestia_qr_unavailable)
            }
        }
    }
}

@Composable
private fun ScannerNotice(message: Int, action: (@Composable () -> Unit)? = null) {
    Column(
        modifier = Modifier.widthIn(max = 480.dp).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            stringResource(message),
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        action?.invoke()
    }
}
