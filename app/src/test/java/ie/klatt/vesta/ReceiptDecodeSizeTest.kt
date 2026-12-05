package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiptDecodeSizeTest {
    @Test
    fun keepsSmallImagesAtTheirOriginalSize() {
        assertNull(receiptDownsampleSize(640, 480))
        assertNull(receiptDownsampleSize(900, 4096))
    }

    @Test
    fun scalesBothAxesOfALongReceipt() {
        assertEquals(410 to 4096, receiptDownsampleSize(1000, 10000))
        assertEquals(4096 to 410, receiptDownsampleSize(10000, 1000))
    }

    @Test
    fun clampsTheShortEdgeToAtLeastOnePixel() {
        assertEquals(1 to 4096, receiptDownsampleSize(1, 20000))
        assertEquals(4096 to 1, receiptDownsampleSize(20000, 1))
    }

    @Test
    fun scalesThumbnailsToTheirLongerEdge() {
        assertNull(receiptThumbnailSize(100, 144))
        assertEquals(72 to 144, receiptThumbnailSize(400, 800))
        assertEquals(144 to 1, receiptThumbnailSize(20000, 1))
    }
}
