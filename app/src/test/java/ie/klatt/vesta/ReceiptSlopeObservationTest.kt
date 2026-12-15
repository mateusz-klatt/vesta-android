package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.math.PI
import kotlin.math.tan

class ReceiptSlopeObservationTest {
    @Test
    fun testRotatedObservationEdgesKeepPricesOnTheirRows() {
        // The price centers move down by more than one raw row pitch.
        val angle = -4 * PI / 180
        val nameX = 0.17
        val priceX = 0.83
        val baselines = listOf(0.800, 0.772, 0.738, 0.708, 0.674, 0.650, 0.619, 0.594)
        val expected = baselines.indices.map { "ITEM$it ${10 + it},95" }
        val fragments = baselines.flatMapIndexed { index, baseline ->
            fun observation(text: String, x: Double, width: Double, slope: Double?): TextFragment {
                val y = baseline + tan(angle) * (x - 0.5)
                return TextFragment(text, ReceiptTextBox(x - width / 2, y - 0.006, width, 0.012), slope)
            }
            listOf(
                observation("${10 + index},95", priceX, width = 0.08, slope = null),
                observation("ITEM$index", nameX, width = 0.18, slope = tan(angle)),
            )
        }
        val result = ReceiptLineOrdering.ordering(fragments.asReversed())
        assertEquals(expected, result.lines.map(TextFragment::text))
        assertFalse(result.needsReview)
    }

    @Test
    fun testProgressiveFallbackPairsOneHundredTwelveRows() {
        val rowCount = 112
        val aspectRatio = 3.6
        val labelX = 0.08
        val labelWidth = 0.24
        val priceX = 0.77
        val priceWidth = 0.08
        val run = priceX + priceWidth / 2 - labelX - labelWidth / 2
        val height = 0.004 / aspectRatio
        var y = 0.90
        val fragments = mutableListOf<TextFragment>()
        val expected = mutableListOf<String>()
        for (index in 0 until rowCount) {
            val degrees = 2 + 2.0 * index / (rowCount - 1)
            val rise = tan(degrees * PI / 180) * run / aspectRatio
            val name = "ITEM$index"
            val amount = "${10 + index},95 A"
            fragments += TextFragment(name, ReceiptTextBox(labelX, y, labelWidth, height))
            fragments += TextFragment(amount, ReceiptTextBox(priceX, y + rise, priceWidth, height))
            expected += "$name $amount"
            // A single tilt cannot align both ends of the dense column.
            val pitch = rise / 2.5
            y -= pitch * if (index % 2 == 0) 0.84 else 1.16
        }
        val result = ReceiptLineOrdering.ordering(fragments.asReversed(), imageAspectRatio = aspectRatio)
        assertEquals(expected, result.lines.map(TextFragment::text))
        assertFalse(result.needsReview)
    }
}
