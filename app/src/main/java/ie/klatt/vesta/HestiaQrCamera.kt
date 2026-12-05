package ie.klatt.vesta

import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface HestiaQrScanResult {
    data class Payload(val value: String) : HestiaQrScanResult
    data object Unavailable : HestiaQrScanResult
}

/** Decodes one camera frame. [onDecoded] runs once, with the first QR value or null. */
internal fun interface HestiaQrFrameReader {
    fun read(frame: ImageProxy, onDecoded: (String?) -> Unit)
}

/** Releases every frame and reports only the first decoded QR value, like the iOS scanner coordinator. */
internal class HestiaQrAnalyzer(
    private val reader: HestiaQrFrameReader,
    private val onPayload: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    private val finished = AtomicBoolean(false)

    override fun analyze(image: ImageProxy) {
        if (finished.get()) {
            image.close()
            return
        }
        reader.read(image) { value ->
            image.close()
            if (!value.isNullOrEmpty() && finished.compareAndSet(false, true)) onPayload(value)
        }
    }
}

private class MlKitQrFrameReader : HestiaQrFrameReader, Closeable {
    // The bundled model reads only QR codes, entirely on the device.
    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build(),
    )

    @OptIn(ExperimentalGetImage::class)
    override fun read(frame: ImageProxy, onDecoded: (String?) -> Unit) {
        val image = frame.image ?: return onDecoded(null)
        scanner.process(InputImage.fromMediaImage(image, frame.imageInfo.rotationDegrees))
            .addOnCompleteListener { task ->
                onDecoded(if (task.isSuccessful) task.result.firstNotNullOfOrNull { it.rawValue } else null)
            }
    }

    override fun close() = scanner.close()
}

/** A CameraX preview whose frames are analyzed off the main thread and unbound when it leaves composition. */
@Composable
internal fun HestiaCameraQrScanner(onResult: (HestiaQrScanResult) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnResult by rememberUpdatedState(onResult)
    val previewView = remember(context) { PreviewView(context) }
    DisposableEffect(context, lifecycleOwner, previewView) {
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val reader = MlKitQrFrameReader()
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        var active = true
        analysis.setAnalyzer(analysisExecutor, HestiaQrAnalyzer(reader) { value ->
            mainExecutor.execute { if (active) latestOnResult(HestiaQrScanResult.Payload(value)) }
        })
        var provider: ProcessCameraProvider? = null
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!active) return@addListener
            try {
                provider = future.get().also {
                    it.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                }
            } catch (_: Exception) {
                // CameraX reports a missing, busy, or disabled camera through several exception types.
                latestOnResult(HestiaQrScanResult.Unavailable)
            }
        }, mainExecutor)
        onDispose {
            active = false
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis)
            analysisExecutor.shutdown()
            reader.close()
        }
    }
    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
}
