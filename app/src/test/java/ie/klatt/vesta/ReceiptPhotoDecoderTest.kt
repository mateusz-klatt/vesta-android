package ie.klatt.vesta

import android.net.Uri
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val size = ReceiptImageSize(200, 800)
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
        }
    }

    private fun writeImage(size: ReceiptImageSize, format: String): Uri {
        val source = folder.newFile("receipt.$format")
        val image = BufferedImage(size.width, size.height, BufferedImage.TYPE_BYTE_BINARY)
        check(ImageIO.write(image, format, source))
        return Uri.fromFile(source)
    }
}
