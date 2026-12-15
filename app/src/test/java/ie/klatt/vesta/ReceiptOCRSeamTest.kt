package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiptOCRSeamTest {
    private val imageHeight = 385

    @Test
    fun testCoalescesStraddlingCopiesAtStripCut() {
        val merged = merge(listOf("FIRST READ" to -2), listOf("SECOND READ" to 1))
        assertEquals(listOf("FIRST READ"), merged.map(TextFragment::text))
    }

    @Test
    fun testRecoversCopiesOnWrongSidesOfStripCut() {
        val merged = merge(listOf("FIRST READ" to 1), listOf("SECOND READ" to -2))
        assertEquals(listOf("SECOND READ"), merged.map(TextFragment::text))
    }

    @Test
    fun testKeepsAdjacentIdenticalPurchasesAtStripCut() {
        val drink = "DRINK XY 250ml 9,00"
        val merged = merge(listOf(drink to 4), listOf(drink to -4), lineHeight = 8.0)
        assertEquals(2, merged.size)
        assertEquals(listOf(drink, drink), ReceiptLineOrdering.lines(merged))
    }

    @Test
    fun testMatchesCopyJustOutsideStripCutBand() {
        val merged = merge(listOf("FIRST READ" to -7), listOf("SECOND READ" to -4))
        assertEquals(listOf("FIRST READ"), merged.map(TextFragment::text))
    }

    @Test
    fun testPlansSixAbuttingStripsJustAboveTilingThreshold() {
        val strips = ReceiptOCRStrip.plan(128, imageHeight)
        assertEquals(6, strips.size)
        assertEquals(0.0, strips.first().ownedTop, 0.0)
        assertEquals(imageHeight, strips.last().bottom)
        assertEquals(imageHeight.toDouble(), strips.last().ownedBottom, 0.0)
        for ((upper, lower) in strips.zipWithNext()) {
            assertEquals(24, upper.bottom - lower.top)
            assertEquals(upper.ownedBottom, lower.ownedTop, 0.0)
            assertEquals((upper.bottom + lower.top) / 2.0, upper.ownedBottom, 0.0)
        }
        assertEquals(emptyList<ReceiptOCRStrip>(), ReceiptOCRStrip.plan(128, 384))
    }

    private fun merge(
        upper: List<Pair<String, Int>>, lower: List<Pair<String, Int>>, lineHeight: Double = 12.0,
    ): List<TextFragment> {
        val strips = ReceiptOCRStrip.plan(128, imageHeight)
        val cut = strips.first().ownedBottom
        val observations = strips.mapIndexed { index, strip ->
            listOf(upper, lower).getOrElse(index) { emptyList() }.map { (text, offset) ->
                val localY = (strip.bottom - cut - offset - lineHeight / 2) / strip.height
                val fragment = TextFragment(text, ReceiptTextBox(0.15, localY, 0.5, lineHeight / strip.height))
                strip.map(fragment, imageHeight)
            }
        }
        return ReceiptOCRStrip.merge(observations, strips, imageHeight)
    }
}
