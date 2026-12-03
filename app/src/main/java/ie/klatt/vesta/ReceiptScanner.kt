package ie.klatt.vesta

import android.content.ContentResolver
import android.content.Context
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class ReceiptCaptureProvider : FileProvider()

internal class ReceiptScanner(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val captureAuthority = "${appContext.packageName}.receipt-captures"
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun createCapture(): Uri {
        val directory = File(appContext.cacheDir, "receipt-captures")
        if (!directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create receipt capture directory")
        }

        val capture = File.createTempFile("receipt-", ".jpg", directory)
        try {
            return FileProvider.getUriForFile(appContext, captureAuthority, capture)
        } catch (failure: RuntimeException) {
            capture.delete()
            throw failure
        }
    }

    fun deleteCapture(uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority == captureAuthority)
        appContext.contentResolver.delete(uri, null, null)
    }

    suspend fun recognize(uri: Uri): String = withContext(Dispatchers.IO) {
        val source = ImageDecoder.createSource(appContext.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))

            receiptDownsampleSize(info.size.width, info.size.height)?.let { (width, height) ->
                decoder.setTargetSize(width, height)
            }
        }

        val recognition = try {
            ensureActive()
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
        } catch (failure: RuntimeException) {
            bitmap.recycle()
            throw failure
        }
        // Cancelling the coroutine stops waiting, but the model can still read this bitmap.
        recognition.addOnCompleteListener(DIRECT_EXECUTOR) { bitmap.recycle() }
        recognition.await().text
    }

    override fun close() {
        recognizer.close()
    }

    private companion object {
        val DIRECT_EXECUTOR = Executor { command -> command.run() }
    }
}

private const val MAX_DECODED_EDGE = 4096

internal fun receiptDownsampleSize(width: Int, height: Int): Pair<Int, Int>? {
    val longerEdge = maxOf(width, height)
    if (longerEdge <= MAX_DECODED_EDGE) return null

    val scale = MAX_DECODED_EDGE.toDouble() / longerEdge
    return Pair(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
    )
}
