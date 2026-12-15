package ie.klatt.vesta

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiptPhotoPreviewTest {
    @Test
    fun usesTheSmallerPreviewScaleAndInterpolatesWithoutStretchingEitherPhoto() {
        val upperSize = ReceiptImageSize(6, 4)
        val upperPixels = ByteArray(24) { index -> (40 * (index / 6) + 20 * (index % 6)).toByte() }
        val upper = ReceiptPhotoPreview(upperSize, ReceiptGrayImage(upperSize, upperPixels))
        val lowerSize = ReceiptImageSize(4, 8)
        val lowerPreviewSize = ReceiptImageSize(2, 4)
        val lowerPixels = ByteArray(8) { (200 + it).toByte() }
        val lower = ReceiptPhotoPreview(lowerSize, ReceiptGrayImage(lowerPreviewSize, lowerPixels), scale = 0.5)

        val grid = upper.commonGrid(lower)

        assertEquals(ReceiptImageSize(3, 4), grid.size)
        assertEquals(ReceiptImageSize(3, 2), grid.upper.size)
        assertEquals(lowerPreviewSize, grid.lower.size)
        assertEquals(listOf(30, 70, 110, 110, 150, 190), List(6) { grid.upper.pixel(it % 3, it / 3) })
        assertEquals((200..207).toList(), List(8) { grid.lower.pixel(it % 2, it / 2) })
    }

    @Test
    fun repeatedBandsCannotIdentifyAUniqueVerticalShift() = runTest {
        val size = ReceiptImageSize(36, 90)
        val pixels = ByteArray(size.width * size.height) { index ->
            val row = index / size.width
            val column = index % size.width
            (30 * (row % 7) + column).toByte()
        }
        val image = ReceiptGrayImage(size, pixels)

        assertNull(ReceiptPreviewTranslation.translate(ReceiptPhotoGrid(image, image)))
    }
}
