package ie.klatt.vesta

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
    private val scan: ReceiptScanViewModel by viewModels(
        extrasProducer = ::receiptStateCreationExtras,
        factoryProducer = { SavedStateViewModelFactory() },
    )
    private val hestia: HestiaConnectionViewModel by viewModels {
        viewModelFactory {
            initializer {
                val context = checkNotNull(this[APPLICATION_KEY])
                HestiaConnectionViewModel(pairingFactory = { scope, api ->
                    HestiaDevicePairingController(
                        scope,
                        HestiaDeviceCredentialStore(context),
                        FileHestiaDevicePairingAttemptStore(context),
                        api,
                    )
                })
            }
        }
    }
    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) {
        scan.onCameraResult(it)
    }
    private val photoPicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        scan.onPhotoPicked(it)
    }

    // ComponentActivity's defaults include launch extras. Restore this screen from the registry alone.
    internal fun receiptStateCreationExtras(): CreationExtras = MutableCreationExtras().apply {
        this[APPLICATION_KEY] = checkNotNull(application)
        this[SAVED_STATE_REGISTRY_OWNER_KEY] = this@MainActivity
        this[VIEW_MODEL_STORE_OWNER_KEY] = this@MainActivity
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme) {
                var showHestia by rememberSaveable { mutableStateOf(false) }
                if (showHestia) {
                    BackHandler { showHestia = false }
                    HestiaConnectionScreen(viewModel = hestia, onReceipts = { showHestia = false })
                } else {
                    ReceiptScreen(
                        state = scan.ui,
                        onCamera = ::openCamera,
                        onPhotoPicker = ::openPhotoPicker,
                        onEditText = scan::editText,
                        onHestia = { showHestia = true },
                    )
                }
            }
        }
    }

    private fun openCamera() {
        val uri = scan.prepareCamera() ?: return
        try {
            camera.launch(uri)
        } catch (_: RuntimeException) {
            scan.onCameraUnavailable()
        }
    }

    private fun openPhotoPicker() {
        if (!scan.preparePhotoPicker()) return
        try {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: RuntimeException) {
            scan.onPhotoPickerUnavailable()
        }
    }
}

private val LightScheme = lightColorScheme(primary = Color(0xFF245F56))
private val DarkScheme = darkColorScheme(primary = Color(0xFF8FD3C4))

@Composable
private fun ReceiptScreen(
    state: ReceiptScanUi,
    onCamera: () -> Unit,
    onPhotoPicker: () -> Unit,
    onHestia: () -> Unit,
    onEditText: (String) -> Unit,
) {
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
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge)
                Text(stringResource(R.string.scan_on_device), style = MaterialTheme.typography.bodyLarge)
                Button(onClick = onCamera, enabled = !state.isBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.take_receipt_photo))
                }
                OutlinedButton(
                    onClick = onPhotoPicker,
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.pick_receipt_photo))
                }
                TextButton(onClick = onHestia) {
                    Text(stringResource(R.string.hestia_open))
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
                state.text?.let { text ->
                    OutlinedTextField(
                        value = text,
                        onValueChange = onEditText,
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
                }
            }
        }
    }
}
