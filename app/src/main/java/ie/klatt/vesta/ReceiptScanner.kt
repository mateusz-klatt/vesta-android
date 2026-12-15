package ie.klatt.vesta

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class ReceiptCaptureProvider : FileProvider()

internal class ReceiptScanner(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val captureAuthority = "${appContext.packageName}.receipt-captures"
    private val captureDirectory = File(appContext.cacheDir, "receipt-captures")
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun createCapture(): Uri {
        val capture = captureStore.createCapture(captureDirectory)
        try {
            return FileProvider.getUriForFile(appContext, captureAuthority, capture)
        } catch (failure: RuntimeException) {
            capture.delete()
            throw failure
        }
    }

    fun removeAbandonedCaptures(pendingCapture: Uri?, stagedCaptures: Collection<Uri> = emptyList()) {
        captureStore.removeAbandonedCaptures(
            captureDirectory,
            pendingCapture?.let(::localCaptureName),
            stagedCaptures.mapNotNull(::localCaptureName),
        )
    }

    fun deleteCapture(uri: Uri) {
        require(localCaptureName(uri) != null)
        appContext.contentResolver.delete(uri, null, null)
    }

    fun isCapture(uri: Uri): Boolean = localCaptureName(uri) != null

    fun hasLocalCapture(uri: Uri): Boolean {
        val name = localCaptureName(uri) ?: return false
        return try {
            Files.isDirectory(captureDirectory.toPath(), NOFOLLOW_LINKS) &&
                Files.isRegularFile(File(captureDirectory, name).toPath(), NOFOLLOW_LINKS)
        } catch (_: SecurityException) {
            false
        }
    }

    private fun localCaptureName(uri: Uri): String? {
        val name = uri.lastPathSegment?.takeIf { ReceiptCaptureStore.isCaptureName(it) } ?: return null
        val expected = Uri.Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority(captureAuthority)
            .appendPath("receipt_captures")
            .appendPath(name)
            .build()
        return name.takeIf { uri == expected }
    }

    suspend fun recognize(uri: Uri): ReceiptPagesText = withContext(Dispatchers.IO) {
        val page = readPhoto(uri, register = false).reading.ordering.toReceiptPageText()
        val review = ReceiptOverlapReview.UnresolvedPrices.takeIf { page.needsReview }
        ReceiptPagesText(PANRedactor.redact(page.text), review)
    }

    /** OCR the photos one at a time, in order, then merge and redact the receipt text. */
    suspend fun recognizePages(uris: List<Uri>): ReceiptPagesText = withContext(Dispatchers.IO) {
        recognizeReceiptPhotos(uris) { uri -> readPhoto(uri, register = uris.size > 1) }
    }

    suspend fun loadThumbnail(uri: Uri): Bitmap = withContext(Dispatchers.IO) {
        val source = ImageDecoder.createSource(appContext.contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            receiptThumbnailSize(info.size.width, info.size.height)?.let { (width, height) ->
                decoder.setTargetSize(width, height)
            }
        }
    }

    private suspend fun readPhoto(uri: Uri, register: Boolean): ReceiptPhotoPage {
        ReceiptPhotoDecoder(appContext.contentResolver, uri).use { decoder ->
            val (width, height) = decoder.size
            val reading = readReceiptText(width, height, { strip, resampling ->
                ocrQueue.read { startReading(decoder.decode(strip, resampling)) }
            }, allowStrips = decoder.canReadStrips)
            val preview = if (register && reading.ordering.lines.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                try {
                    decoder.preview()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            return ReceiptPhotoPage(reading, preview)
        }
    }

    private fun startReading(bitmap: Bitmap): Deferred<List<TextFragment>> {
        val width = bitmap.width
        val height = bitmap.height
        val recognition = try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
        } catch (failure: RuntimeException) {
            bitmap.recycle()
            throw failure
        }
        return recognition.completeReceiptRead(releaseBitmap = bitmap::recycle) { recognized ->
            recognized.receiptFragments(width, height)
        }
    }

    override fun close() {
        recognizer.close()
    }

    private companion object {
        val captureStore = ReceiptCaptureStore()
        val ocrQueue = ReceiptOcrQueue()
    }
}

private val receiptCompletionExecutor = Executor { command -> command.run() }

internal fun <T, R> Task<T>.completeReceiptRead(
    releaseBitmap: () -> Unit,
    readResult: (T) -> R,
): Deferred<R> {
    // Cancelling the caller can leave ML Kit still reading the bitmap.
    val result = CompletableDeferred<R>()
    addOnCompleteListener(receiptCompletionExecutor) { task ->
        try {
            releaseBitmap()
            if (task.isSuccessful) {
                result.complete(readResult(task.result))
            } else {
                result.completeExceptionally(task.exception ?: IOException("Text recognition failed"))
            }
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
        }
    }
    return result
}

private const val MAX_DECODED_EDGE = 4096
private const val MAX_THUMBNAIL_EDGE = 144

internal fun receiptDownsampleSize(width: Int, height: Int): Pair<Int, Int>? =
    downsampleSize(width, height, MAX_DECODED_EDGE)

internal fun receiptStripSampleSize(longEdge: Int): Int {
    var sampleSize = 1
    while (longEdge > MAX_DECODED_EDGE.toLong() * sampleSize) sampleSize *= 2
    return sampleSize
}

internal fun receiptThumbnailSize(width: Int, height: Int): Pair<Int, Int>? =
    downsampleSize(width, height, MAX_THUMBNAIL_EDGE)

private fun downsampleSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int>? {
    val longerEdge = maxOf(width, height)
    if (longerEdge <= maxEdge) return null

    val scale = maxEdge.toDouble() / longerEdge
    return Pair(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
    )
}
