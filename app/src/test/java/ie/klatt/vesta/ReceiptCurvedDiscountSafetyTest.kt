package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiptCurvedDiscountSafetyTest {
    @Test
    fun testCurvedPairingRefusesTwoSignedAmountsForSameDiscount() {
        val fragments = discountConflict(itemY = 0.6595, signedY = 0.6455) + listOf(
            fragment("-0,50 A", x = 0.767, y = 0.6385, width = 0.06),
            fragment("DODATEK", x = 0.19, y = 0.636, width = 0.30),
        )
        assertLegacyBands(fragments, listOf("BATON", "OPUST BATON 1szt * 7,89 7,89 A", "DODATEK", "-1,23 A", "-0,50 A"))
    }

    @Test
    fun testCurvedPairingRefusesWhenSecondDiscountLabelFits() {
        val fragments = discountConflict(itemY = 0.6605, signedY = 0.6405) +
            fragment("OPUST CHLEB", x = 0.32, y = 0.6385, width = 0.12, slope = 0.04)
        assertLegacyBands(fragments, listOf("BATON", "OPUST BATON 1szt * 7,89 7,89 A", "OPUST CHLEB", "-1,23 A"))
    }

    @Test
    fun testCurvedPairingDoesNotCrossExistingPrice() {
        val fragments = discountConflict(itemY = 0.6595, signedY = 0.6395) + listOf(
            fragment("9,50 B", x = 0.75, y = 0.6737, width = 0.06),
            fragment("DODATEK", x = 0.19, y = 0.67, width = 0.30),
        )
        assertLegacyBands(fragments, listOf("DODATEK", "BATON 9,50 B", "OPUST BATON 1szt * 7,89 7,89 A", "-1,23 A"))
    }

    private fun discountConflict(itemY: Double, signedY: Double): List<TextFragment> = listOf(
        fragment("BATON", x = 0.19, y = 0.6625, width = 0.30, slope = 0.04),
        fragment("1szt * 7,89 7,89 A", x = 0.71, y = itemY, width = 0.10),
        fragment("OPUST BATON", x = 0.18, y = 0.6455, width = 0.32, slope = 0.04),
        fragment("-1,23 A", x = 0.75, y = signedY, width = 0.06),
    )

    private data class Row(val name: String, val amount: String, val y: Double, val rise: Double)

    private fun assertLegacyBands(fragments: List<TextFragment>, conflict: List<String>) {
        // Give the fit evidence on both sides of the conflict.
        val rows = listOf(
            Row("WODA", "2,00 B", 0.86, -0.007), Row("SOK", "4,00 B", 0.80, -0.00665),
            Row("CHLEB", "5,00 B", 0.50, -0.00665), Row("MLEKO", "6,00 B", 0.44, -0.007),
        )
        val surrounding = rows.flatMap { (name, amount, y, rise) ->
            listOf(fragment(name, 0.19, y, 0.30), fragment(amount, 0.75, y + rise, 0.06))
        }
        assertEquals(
            listOf("WODA 2,00 B", "SOK 4,00 B") + conflict + listOf("CHLEB 5,00 B", "MLEKO 6,00 B"),
            ReceiptLineOrdering.lines(surrounding + fragments),
        )
    }

    private fun fragment(text: String, x: Double, y: Double, width: Double, slope: Double? = null) =
        TextFragment(text, ReceiptTextBox(x, y, width, 0.015), slope)
}
