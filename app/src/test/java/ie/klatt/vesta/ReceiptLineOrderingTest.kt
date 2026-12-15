package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiptLineOrderingTest {
    private fun frag(
        text: String, x: Double, y: Double, w: Double = 0.2, h: Double = 0.02, slope: Double? = null,
    ) = TextFragment(text, ReceiptTextBox(x, y, w, h), slope)

    @Test
    fun testTopToBottomLeftToRight() {
        // The fragments are shuffled across rows and within a row.
        val fragments = listOf(
            frag("3,49 A", x = 0.7, y = 0.80),
            frag("SKLEP", x = 0.1, y = 0.90),
            frag("MLEKO", x = 0.1, y = 0.80),
            frag("SUMA PLN 3,49", x = 0.1, y = 0.70),
        )
        assertEquals(listOf("SKLEP", "MLEKO 3,49 A", "SUMA PLN 3,49"), ReceiptLineOrdering.lines(fragments))
    }

    @Test
    fun testSlightlySkewedFragmentsStayOnOneLine() {
        val fragments = listOf(frag("CHLEB", x = 0.1, y = 0.500), frag("4,99", x = 0.7, y = 0.507))
        assertEquals(listOf("CHLEB 4,99"), ReceiptLineOrdering.lines(fragments))
    }

    @Test
    fun testTiledBandFloorKeepsCloselySpacedRowsSeparate() {
        val fragments = listOf(
            frag("FIRST", x = 0.1, y = 0.8000, h = 0.001),
            frag("SECOND", x = 0.1, y = 0.7986, h = 0.001),
        )
        val ordinary = ReceiptLineOrdering.lines(fragments)
        assertEquals(1, ordinary.size)
        assertEquals(ordinary, ReceiptLineOrdering.lines(fragments, imageAspectRatio = 3.0))
        assertEquals(listOf("FIRST", "SECOND"), ReceiptLineOrdering.lines(fragments, imageAspectRatio = 10.0))
    }

    @Test
    fun testTiledSlopeAlignmentUsesNearbySmallSlopes() {
        val fragments = listOf(
            frag("FIRST", x = 0.1, y = 0.800, w = 0.22, h = 0.001, slope = 0.004),
            frag("TAG ONE", x = 0.75, y = 0.80236, w = 0.10, h = 0.001),
            frag("SECOND", x = 0.1, y = 0.797, w = 0.22, h = 0.001, slope = 0.004),
            frag("TAG TWO", x = 0.75, y = 0.79936, w = 0.10, h = 0.001),
            // A differently tilted part of the paper lies within the old
            // full-height neighborhood and outside the tiled neighborhood.
            frag("HEADING", x = 0.1, y = 0.768, w = 0.28, h = 0.001, slope = -0.009),
            frag("FOOTER", x = 0.1, y = 0.765, w = 0.28, h = 0.001, slope = -0.009),
        )
        assertEquals(
            listOf(
                "FIRST TAG ONE", "SECOND TAG TWO", "HEADING", "FOOTER",
            ),
            ReceiptLineOrdering.lines(fragments, imageAspectRatio = 10.0),
        )
    }

    @Test
    fun testTiltedItemAmountsStayWithTheirRowsAboveAFlatFooter() {
        val fragments = listOf(
            frag("30,00 B", x = 0.67, y = 0.666),
            frag("PŁYN", x = 0.1, y = 0.671, w = 0.24, slope = -0.06),
            frag("40,00", x = 0.67, y = 0.51),
            frag("PALIWO", x = 0.1, y = 0.70, w = 0.24, slope = -0.06),
            frag("10,00 A", x = 0.67, y = 0.637),
            frag("SUMA PLN", x = 0.1, y = 0.51, slope = 0.0),
        )
        assertEquals(listOf("PALIWO 30,00 B", "PŁYN 10,00 A", "SUMA PLN 40,00"), ReceiptLineOrdering.lines(fragments))
    }

    @Test
    fun testSingleTiltedHeadingDoesNotShiftLevelItemRows() {
        val fragments = listOf(
            frag("SKLEP", x = 0.2, y = 0.75, w = 0.42, slope = -0.10),
            frag("MLEKO", x = 0.1, y = 0.70),
            frag("4,00 A", x = 0.7, y = 0.70),
            frag("CHLEB", x = 0.1, y = 0.67),
            frag("5,00 A", x = 0.7, y = 0.67),
        )
        assertEquals(listOf("SKLEP", "MLEKO 4,00 A", "CHLEB 5,00 A"), ReceiptLineOrdering.lines(fragments))
    }

    private val discountConflict = listOf(
        frag("BATON", x = 0.19, y = 0.6625, w = 0.30, h = 0.015, slope = 0.04),
        frag("1szt * 7,89 7,89 A", x = 0.71, y = 0.6625, w = 0.10, h = 0.015),
        frag("OPUST BATON", x = 0.18, y = 0.6455, w = 0.32, h = 0.015, slope = 0.04),
        frag("-1,23 A", x = 0.75, y = 0.6455, w = 0.06, h = 0.015),
    )

    @Test
    fun testCurledReceiptKeepsItemCalculationAndSignedDiscountOnTheirOwnRows() {
        val fragments = discountConflict.reversed()
        assertEquals(
            listOf(
                "BATON 1szt * 7,89 7,89 A", "OPUST BATON -1,23 A",
            ),
            ReceiptLineOrdering.lines(fragments),
        )
    }

    @Test
    fun testTiltedDiscountAlreadyAlignedWithItsPriceIsPreserved() {
        val fragments = discountConflict.toMutableList()
        fragments[1] = frag("1szt * 7,89 7,89 A", x = 0.71, y = 0.6793, w = 0.10, h = 0.015)
        fragments[3] = frag("-1,23 A", x = 0.75, y = 0.6631, w = 0.06, h = 0.015)
        assertEquals(
            listOf(
                "BATON 1szt * 7,89 7,89 A", "OPUST BATON -1,23 A",
            ),
            ReceiptLineOrdering.lines(fragments),
        )
    }

    @Test
    fun testDiscountIsNotAssignedWhenTwoSignedAmountsFitTheSameRow() {
        val other = frag("-0,50 A", x = 0.767, y = 0.6385, w = 0.06, h = 0.015)
        val lines = ReceiptLineOrdering.lines(discountConflict + other)
        assertEquals(listOf("BATON", "OPUST BATON 1szt * 7,89 7,89 A", "-1,23 A", "-0,50 A"), lines)
    }

    @Test
    fun testDiscountIsNotAssignedWhenAnotherLabelFitsTheSignedAmount() {
        val other = frag("OPUST CHLEB", x = 0.32, y = 0.6385, w = 0.12, h = 0.015, slope = 0.04)
        assertEquals(
            listOf(
                "BATON", "OPUST BATON 1szt * 7,89 7,89 A", "OPUST CHLEB", "-1,23 A",
            ),
            ReceiptLineOrdering.lines(discountConflict + other),
        )
    }

    @Test
    fun testDiscountIsNotAssignedToAConflictWhenAnIsolatedLabelIsCloser() {
        val fragments = discountConflict.toMutableList()
        fragments[3] = frag("-1,23 A", x = 0.75, y = 0.6410, w = 0.06, h = 0.015)
        val other = frag("OPUST CHLEB", x = 0.44, y = 0.6385, w = 0.12, h = 0.015, slope = 0.04)
        assertEquals(
            listOf(
                "BATON", "OPUST BATON 1szt * 7,89 7,89 A", "OPUST CHLEB", "-1,23 A",
            ),
            ReceiptLineOrdering.lines(fragments + other),
        )
    }

    @Test
    fun testDiscountDoesNotTakeASignedAmountFromAnotherRow() {
        val other = frag("OPUST CHLEB", x = 0.19, y = 0.6279, w = 0.30, h = 0.015, slope = 0.04)
        assertEquals(
            listOf(
                "BATON", "OPUST BATON 1szt * 7,89 7,89 A", "OPUST CHLEB -1,23 A",
            ),
            ReceiptLineOrdering.lines(discountConflict + other),
        )
    }

    @Test
    fun testDiscountRepairDoesNotCrossAnExistingPriceInTheSameColumn() {
        val other = frag("9,50 B", x = 0.75, y = 0.6737, w = 0.06, h = 0.015)
        assertEquals(
            listOf(
                "BATON 9,50 B", "OPUST BATON 1szt * 7,89 7,89 A", "-1,23 A",
            ),
            ReceiptLineOrdering.lines(discountConflict + other),
        )
    }

    @Test
    fun testDropsBlankFragments() {
        assertEquals(emptyList<String>(), ReceiptLineOrdering.lines(listOf(frag("  ", x = 0.0, y = 0.5))))
        assertEquals(emptyList<String>(), ReceiptLineOrdering.lines(emptyList()))
    }
}
