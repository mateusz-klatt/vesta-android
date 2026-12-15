package ie.klatt.vesta

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiptMultiPhotoChainTest {
    private val middle = listOf(
        "APPLES 1.10", "BREAD 2.10", "COFFEE 3.10", "DATES 4.10", "EGGS 5.10",
        "FLOUR 6.10", "GRAPES 7.10", "LOYALTY", "ICE 9.10", "JAM 10.10",
    )
    private val tail = listOf("KALE 11.10", "LIME 12.10", "MINT 13.10", "NUTS 14.10", "TOTAL 105.30")

    @Test
    fun geometryAfterTextAlignmentDoesNotRepeatTheConsumedPrefix() = runTest {
        val result = recognizeChain()
        assertEquals((listOf("SHOP") + middle + tail).joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
    }

    @Test
    fun geometryAfterTextAlignmentKeepsAnUnmatchedRowInTheConsumedPrefix() = runTest {
        val added = "SPECIAL PURCHASE 5.55"
        val result = recognizeChain(added)
        assertEquals((listOf("SHOP") + middle + added + middle.takeLast(4) + tail).joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
    }

    private suspend fun recognizeChain(replacement: String? = null): ReceiptPagesText {
        val upper = listOf("SHOP") + middle.take(7)
        val lower = (middle.takeLast(5) + tail).toMutableList()
        if (replacement != null) lower[0] = replacement
        val pages = listOf(fragments(upper, 0), fragments(middle, 0), fragments(lower, 5))
        val heights = listOf(900, 800, 800)
        return recognizeReceiptPhotos(pages.indices.toList(), translator = { grid ->
            // Text matching consumed the middle photo's first seven rows. The next seam overlaps two of them.
            if (grid.upper.size.height == 800 && grid.lower.size.height == 800) ReceiptPhotoShift(0.0, 400.0) else null
        }) { index -> fixturePhoto(pages[index], 144, heights[index]) }
    }

    private fun fragments(rows: List<String>, offset: Int) = rows.mapIndexed { index, text ->
        TextFragment(text, ReceiptTextBox(0.05 + ((index + offset) % 10) * 0.09, 0.93 - index / 10.0, 0.06, 0.03))
    }
}
