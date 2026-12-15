package ie.klatt.vesta

import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import java.awt.image.BufferedImage
import java.io.IOException
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptPhotoDecoderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun wideTallPngDecodesWithinTheStripBudget() {
        val size = ReceiptImageSize(4100, 12400)
        val uri = writeImage(size, "png")
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        ReceiptPhotoDecoder(resolver, uri).use { decoder ->
            assertEquals(size, decoder.size)
            assertTrue(decoder.canReadStrips)
            val strip = ReceiptOCRStrip.plan(size.width, size.height).last()
            val bitmap = decoder.decode(strip, resampling = false)
            try {
                assertTrue("Decoded ${bitmap.width}×${bitmap.height}", maxOf(bitmap.width, bitmap.height) <= 4096)
                assertEquals(strip.height.toDouble() / size.width, bitmap.height.toDouble() / bitmap.width, 0.001)
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun tallGifWithoutRegionDecodingKeepsResolutionBelowTheCap() {
        val size = ReceiptImageSize(200, 900)
        val uri = writeImage(size, "gif")
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        ReceiptPhotoDecoder(resolver, uri).use { decoder ->
            assertEquals(size, decoder.size)
            assertFalse(decoder.canReadStrips)
            val bitmap = decoder.decode(strip = null, resampling = false)
            try {
                assertEquals(size, ReceiptImageSize(bitmap.width, bitmap.height))
            } finally {
                bitmap.recycle()
            }
            val retry = decoder.decode(strip = null, resampling = true)
            try {
                assertEquals(ReceiptImageSize(270, 1215), ReceiptImageSize(retry.width, retry.height))
            } finally {
                retry.recycle()
            }
            val preview = decoder.preview()
            assertEquals(ReceiptImageSize(100, 450), preview.commonGrid(preview).size)
        }
    }

    @Test
    fun tallGifDownsamplesTheFullImageAndResamplesForARetry() {
        val size = ReceiptImageSize(125, 5120)
        val uri = writeReceiptTestImage(folder, size, "gif") { _, y ->
            if (y < size.height / 2) Color.BLACK else Color.WHITE
        }
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        ReceiptPhotoDecoder(resolver, uri).use { decoder ->
            assertEquals(size, decoder.size)
            assertFalse(decoder.canReadStrips)
            for ((resampling, expected) in listOf(
                false to ReceiptImageSize(100, 4096),
                true to ReceiptImageSize(39, 1600),
            )) {
                val bitmap = decoder.decode(null, resampling)
                try {
                    assertEquals(expected, ReceiptImageSize(bitmap.width, bitmap.height))
                    assertEquals(Color.BLACK, bitmap.getPixel(bitmap.width / 2, bitmap.height / 4))
                    assertEquals(Color.WHITE, bitmap.getPixel(bitmap.width / 2, bitmap.height * 3 / 4))
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    @Test
    fun exifStripDecodingCropsAndOrientsTheCorrectEdge() {
        val orientedSize = ReceiptImageSize(72, 288)
        val edges = mapOf(
            ExifInterface.ORIENTATION_NORMAL to (Color.RED to Color.GREEN),
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL to (Color.GREEN to Color.RED),
            ExifInterface.ORIENTATION_ROTATE_180 to (Color.YELLOW to Color.BLUE),
            ExifInterface.ORIENTATION_FLIP_VERTICAL to (Color.BLUE to Color.YELLOW),
            ExifInterface.ORIENTATION_TRANSPOSE to (Color.RED to Color.BLUE),
            ExifInterface.ORIENTATION_ROTATE_90 to (Color.BLUE to Color.RED),
            ExifInterface.ORIENTATION_TRANSVERSE to (Color.YELLOW to Color.GREEN),
            ExifInterface.ORIENTATION_ROTATE_270 to (Color.GREEN to Color.YELLOW),
        )
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        for ((orientation, colors) in edges) {
            val rawSize = if (orientation < ExifInterface.ORIENTATION_TRANSPOSE) orientedSize
                else ReceiptImageSize(orientedSize.height, orientedSize.width)
            val uri = writeReceiptTestImage(folder, rawSize, "jpeg") { x, y ->
                if (y < rawSize.height / 2) {
                    if (x < rawSize.width / 2) Color.RED else Color.GREEN
                } else {
                    if (x < rawSize.width / 2) Color.BLUE else Color.YELLOW
                }
            }
            ExifInterface(checkNotNull(uri.path)).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }

            ReceiptPhotoDecoder(resolver, uri).use { decoder ->
                assertEquals("EXIF orientation $orientation", orientedSize, decoder.size)
                assertTrue(decoder.canReadStrips)
                val strip = ReceiptOCRStrip.plan(orientedSize.width, orientedSize.height)[1]
                val resampling = orientation == ExifInterface.ORIENTATION_ROTATE_90
                val expected = ReceiptImageSize(orientedSize.width, strip.height).scaled(if (resampling) 1.5 else 1.0)
                val bitmap = decoder.decode(strip, resampling)
                try {
                    assertEquals(expected, ReceiptImageSize(bitmap.width, bitmap.height))
                    assertJpegColor(orientation, colors.first, bitmap.getPixel(bitmap.width / 4, bitmap.height / 2))
                    assertJpegColor(orientation, colors.second, bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height / 2))
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    @Test
    fun previewConvertsColorToLuminanceAndCompositesTransparencyOverWhite() {
        val size = ReceiptImageSize(4, 1)
        val colors = listOf(Color.RED, Color.GREEN, Color.TRANSPARENT, Color.argb(128, 0, 0, 255))
        val uri = writeReceiptTestImage(folder, size) { x, _ -> colors[x] }
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        ReceiptPhotoDecoder(resolver, uri).use { decoder ->
            val preview = decoder.preview()
            val image = preview.commonGrid(preview).upper
            assertEquals(size, image.size)
            assertEquals(listOf(53, 182, 255, 136), List(size.width) { image.pixel(it, 0) })
        }
    }

    @Test
    fun rejectsAnEmptyPhotoBeforeAttemptingRecognition() {
        val uri = Uri.fromFile(folder.newFile())
        val resolver = RuntimeEnvironment.getApplication().contentResolver

        val error = assertThrows(IOException::class.java) { ReceiptPhotoDecoder(resolver, uri) }

        assertEquals("Could not read receipt image dimensions", error.message)
    }

    private fun assertJpegColor(orientation: Int, expected: Int, actual: Int) {
        for (channel in listOf(Color::red, Color::green, Color::blue)) {
            assertEquals("EXIF orientation $orientation", channel(expected).toDouble(), channel(actual).toDouble(), 4.0)
        }
    }

    private fun writeImage(size: ReceiptImageSize, format: String): Uri {
        val source = folder.newFile("receipt.$format")
        val image = BufferedImage(size.width, size.height, BufferedImage.TYPE_BYTE_BINARY)
        check(ImageIO.write(image, format, source))
        return Uri.fromFile(source)
    }
}

internal fun writeReceiptTestImage(
    folder: TemporaryFolder, size: ReceiptImageSize, format: String = "png", pixel: (Int, Int) -> Int,
): Uri {
    val source = folder.newFile()
    val type = if (format == "jpeg") BufferedImage.TYPE_INT_RGB else BufferedImage.TYPE_INT_ARGB
    val image = BufferedImage(size.width, size.height, type)
    for (y in 0 until size.height) {
        for (x in 0 until size.width) image.setRGB(x, y, pixel(x, y))
    }
    check(ImageIO.write(image, format, source))
    return Uri.fromFile(source)
}
