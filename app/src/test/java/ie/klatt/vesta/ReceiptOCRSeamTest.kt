package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiptOCRSeamTest {
    @Test
    fun testKeepsAdjacentIdenticalPurchasesAtStripCut() {
        val drink = "DRINK XY 250ml 9,00"
        val imageHeight = 385.0
        val cut = 73.0
        val lineHeight = 8.0
        // Use the two whole-image boxes the iOS strip fixture hands to ordering.
        val fragments = listOf(4.0, -4.0).map { offset ->
            val y = (imageHeight - cut - offset - lineHeight / 2) / imageHeight
            TextFragment(drink, ReceiptTextBox(0.15, y, 0.5, lineHeight / imageHeight))
        }
        assertEquals(listOf(drink, drink), ReceiptLineOrdering.lines(fragments))
    }
}
