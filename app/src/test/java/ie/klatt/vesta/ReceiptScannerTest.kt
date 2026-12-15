package ie.klatt.vesta

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect
import android.media.Image
import com.google.android.gms.common.Feature
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.odml.image.MlImage
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.TextRecognizerOptionsInterface
import java.io.File
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [37],
    application = ReceiptEditorTestApplication::class,
    shadows = [ReceiptTextRecognitionShadow::class],
    instrumentedPackages = ["com.google.mlkit.vision.text"],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptScannerTest {
    @get:Rule val folder = TemporaryFolder()

    @After
    fun clearRecognizer() {
        ReceiptTextRecognitionShadow.read = null
    }

    @Test
    fun dispatchesTallStripsAndReadsTheOverlappingRowOnce() = runTest {
        val size = ReceiptImageSize(96, 384)
        val strips = ReceiptOCRStrip.plan(size.width, size.height)
        val seam = strips.first().ownedBottom.toInt()
        val uri = writeReceiptTestImage(folder, size) { _, y ->
            when (y) {
                in 18..22 -> Color.RED
                in seam - 2..seam + 2 -> Color.GREEN
                in 358..362 -> Color.BLUE
                else -> Color.WHITE
            }
        }
        val calls = mutableListOf<ReceiptImageSize>()
        var seamReadings = 0
        val bitmaps = mutableListOf<Bitmap>()
        ReceiptTextRecognitionShadow.read = { bitmap ->
            bitmaps += bitmap
            calls += ReceiptImageSize(bitmap.width, bitmap.height)
            val markers = listOf(Color.RED to "STORE", Color.GREEN to "BREAD 2.50", Color.BLUE to "4111111111111111")
            recognized(markers.mapNotNull { (color, text) ->
                (0 until bitmap.height).firstOrNull { bitmap.getPixel(0, it) == color }?.let { top ->
                    if (color == Color.GREEN) seamReadings++
                    line(text, Rect(8, top, 70, top + 5))
                }
            })
        }

        val result = ReceiptScanner(RuntimeEnvironment.getApplication()).use { it.recognize(uri) }

        assertEquals(strips.map { ReceiptImageSize(size.width, it.height) }, calls)
        assertEquals(2, seamReadings)
        assertEquals(ReceiptPagesText("STORE\nBREAD 2.50\n[REDACTED]", null), result)
        assertTrue(bitmaps.all(Bitmap::isRecycled))
    }

    @Test
    fun registersTwoPhotosWithMatchingPixelsAndGeometry() = runTest {
        val result = scanOverlappingPhotos(removeFirstBeforePreview = false)

        assertNull(result.overlapReview)
        assertEquals(emptyList<Int>(), result.trimmedSeams)
    }

    @Test
    fun retainsRecognizedTextWhenThePhotoDisappearsBeforePreview() = runTest {
        val result = scanOverlappingPhotos(removeFirstBeforePreview = true)

        assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
        assertEquals(listOf(1), result.trimmedSeams)
    }

    @Test
    fun usesWholeImageFallbackAndReportsAnUnreadablePage() = runTest {
        val tallSize = ReceiptImageSize(125, 5120)
        val blankSize = ReceiptImageSize(96, 96)
        val tall = writeReceiptTestImage(folder, tallSize, "gif") { _, _ -> Color.WHITE }
        val blank = writeReceiptTestImage(folder, blankSize) { _, _ -> Color.WHITE }
        val calls = mutableListOf<ReceiptImageSize>()
        ReceiptTextRecognitionShadow.read = { bitmap ->
            val size = ReceiptImageSize(bitmap.width, bitmap.height)
            calls += size
            recognized(if (size == blankSize) emptyList() else listOf(line("STORE", Rect(8, 10, 70, 15))))
        }

        val result = ReceiptScanner(RuntimeEnvironment.getApplication()).use { it.recognizePages(listOf(tall, blank)) }

        assertEquals(listOf(ReceiptImageSize(100, 4096), blankSize), calls)
        assertEquals(ReceiptPagesText("", null, unreadablePages = listOf(1)), result)
    }

    private suspend fun scanOverlappingPhotos(removeFirstBeforePreview: Boolean): ReceiptPagesText {
        val size = ReceiptImageSize(160, 160)
        val starts = listOf(0, 100)
        val random = Random(112)
        // The photos share a crop of the same pixels, with a different intensity profile on each row.
        val pixels = Array(starts.last() + size.height) {
            val shade = random.nextInt(256)
            IntArray(size.width) {
                val value = (shade * 2 + random.nextInt(256)) / 3
                Color.rgb(value, value, value)
            }
        }
        val photos = starts.map { start -> writeReceiptTestImage(folder, size) { x, y -> pixels[start + y][x] } }
        val rowPositions = listOf(20, 45, 70, 90, 108, 121, 139, 151, 175, 205, 230, 245)
        val rows = sampleRows(rowPositions.size)
        val calls = mutableListOf<Int>()
        ReceiptTextRecognitionShadow.read = { bitmap ->
            assertEquals(size, ReceiptImageSize(bitmap.width, bitmap.height))
            val start = starts.single { pixels[it][0] == bitmap.getPixel(0, 0) }
            calls += start
            if (start == 0 && removeFirstBeforePreview) {
                assertTrue(File(checkNotNull(photos.first().path)).delete())
            }
            recognized(rowPositions.mapIndexedNotNull { index, y ->
                val top = y - start
                val left = 8 + (index % 4) * 28
                if (top in 0 until size.height) line(rows[index], Rect(left, top, left + 24, top + 5)) else null
            })
        }

        val result = ReceiptScanner(RuntimeEnvironment.getApplication()).use { it.recognizePages(photos) }

        assertEquals(starts, calls)
        assertEquals(rows, result.text.lines())
        assertEquals(emptyList<Int>(), result.unreadablePages)
        return result
    }

    private fun line(text: String, bounds: Rect) =
        Text.Line(text, bounds, emptyList<Point>(), "pl", null, emptyList<Text.Element>(), 1f, 0f)

    private fun recognized(lines: List<Text.Line>): Text =
        Text("", listOf(Text.TextBlock("", Rect(), emptyList<Point>(), "pl", null, lines)))
}

@Implements(TextRecognition::class, isInAndroidSdk = false)
class ReceiptTextRecognitionShadow {
    companion object {
        var read: ((Bitmap) -> Text)? = null

        @Implementation
        @JvmStatic
        fun getClient(options: TextRecognizerOptionsInterface): TextRecognizer = object : TextRecognizer {
            override fun process(image: InputImage): Task<Text> {
                assertEquals(0, image.rotationDegrees)
                return Tasks.forResult(checkNotNull(read)(checkNotNull(image.bitmapInternal)))
            }

            override fun close() = Unit
            override fun getDetectorType(): Int = TextRecognizer.TYPE_TEXT_RECOGNITION
            override fun getOptionalFeatures(): Array<Feature> = emptyArray()
            override fun process(image: MlImage) = error("Expected InputImage")
            override fun process(bitmap: Bitmap, rotation: Int) = error("Expected InputImage")
            override fun process(image: Image, rotation: Int) = error("Expected InputImage")
            override fun process(image: Image, rotation: Int, matrix: Matrix) = error("Expected InputImage")
            override fun process(data: ByteBuffer, width: Int, height: Int, rotation: Int, format: Int) =
                error("Expected InputImage")
        }
    }
}
