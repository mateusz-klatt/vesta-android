package ie.klatt.vesta

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptOCRAssessmentTest {
    private val clean = listOf(
        "PALIWO 10L * 2,00 20,00 B",
        "ZAPAS 250ml 1szt × 8,99 8,99 A",
        "OPUST ZAPAS 250ml -0,01 A",
        "SUMA PLN 28,98",
        "KAUCJA 2 * 0,50 1,00",
        "DO ZAPŁATY 29,98",
    )

    @Test
    fun testBalancedItemsDiscountAndDepositDoNotTriggerRetry() {
        assertFalse(ReceiptOCRAssessment(lines = clean).needsRetry)
    }

    @Test
    fun testRetryCanRecoverMisreadNumbersWhenPrintedTotalsAgree() {
        val illegible = clean.toMutableList()
        illegible[0] = "10L * 9,02 04,43 B"
        illegible[4] = "KAUCJA 2 * 0.50 11,00"
        val primary = ReceiptOCRAssessment(lines = illegible)
        val alternate = ReceiptOCRAssessment(lines = clean)
        assertTrue(primary.needsRetry)
        assertTrue(alternate.improves(primary))
        assertFalse(primary.improves(alternate))
    }

    @Test
    fun testBetterItemsCannotOverrideADifferentPrintedTotalOrDropADiscount() {
        val illegible = clean.toMutableList()
        illegible[0] = "10L * 9,02 04,43 B"
        val primary = ReceiptOCRAssessment(lines = illegible)

        val changedTotal = clean.toMutableList()
        changedTotal[5] = "DO ZAPŁATY 20,98"
        assertFalse(ReceiptOCRAssessment(lines = changedTotal).improves(primary))

        val lostDiscount = clean.toMutableList().apply { removeAt(2) }
        assertFalse(ReceiptOCRAssessment(lines = lostDiscount).improves(primary))
    }

    @Test
    fun testRetrySeparatesAnItemCalculationJoinedToADiscountLabel() {
        val retained = listOf("SOK 1szt * 4,00 4,00 A", "OPUST SOK 0,35 A")
        val total = "SUMA PLN 10,75"
        val recovered = listOf("BATON 1szt * 7,50 7,50 A", "OPUST BATON -0,40 A", total)
        val alternate = ReceiptOCRAssessment(lines = retained + recovered)
        assertFalse(alternate.needsRetry)

        for (count in listOf("1szt", "Iszt")) {
            val joined = "OPUST BATON $count * 7,50 7,50 A"
            val primary = ReceiptOCRAssessment(lines = retained + listOf(joined, "-0,40 A", total))
            assertTrue(primary.needsRetry)
            assertTrue(alternate.improves(primary))

            val missingDiscount = ReceiptOCRAssessment(lines = listOf(retained[0]) + recovered)
            assertFalse(missingDiscount.improves(primary))
        }
    }

    @Test
    fun testJoinedDiscountLabelTriggersRetryWithNoOtherItemCalculation() {
        val joined = "RABAT BATON Iszt = 7,50 7,50 A"
        assertTrue(ReceiptOCRAssessment(lines = listOf(joined, "SUMA PLN 7,10")).needsRetry)
        assertFalse(ReceiptOCRAssessment(lines = listOf(joined)).needsRetry)
    }

    @Test
    fun testRetryCannotTradeAnAmbiguousItemForAnUnrelatedProductName() {
        val primary = ReceiptOCRAssessment(lines = listOf(
            "1szt * 4,00 4,00 A", "OPUST BATON 1szt * 7,50 7,50 A", "SUMA PLN 11,10",
        ))
        val incomplete = ReceiptOCRAssessment(lines = listOf("SOK 1szt * 4,00 4,00 A", "SUMA PLN 11,10"))
        assertTrue(primary.needsRetry)
        assertFalse(incomplete.improves(primary))
    }

    @Test
    fun testRetryCanSeparateAJoinedCalculationAndSignedAmount() {
        val primary = ReceiptOCRAssessment(lines = listOf("OPUST BATON 1szt * 7,50 7,50 A -0,40 A", "SUMA PLN 7,10"))
        val complete = ReceiptOCRAssessment(lines = listOf("BATON 1szt * 7,50 7,50 A", "OPUST BATON -0,40 A", "SUMA PLN 7,10"))
        assertTrue(primary.needsRetry)
        assertTrue(complete.improves(primary))
    }

    @Test
    fun testRetryPreservesTheExplicitDiscountFromAJoinedLine() {
        val existingItem = "SOK 1szt * 4,00 4,00 A"
        val recoveredItem = "BATON 1szt * 7,50 7,50 A"
        val total = "SUMA PLN 11,10"
        val complete = ReceiptOCRAssessment(lines = listOf(existingItem, recoveredItem, "OPUST BATON -0,40 A", total))
        val reducedPrice = ReceiptOCRAssessment(lines = listOf(existingItem, "BATON 1szt * 7,10 7,10 A", total))
        val splitDiscount = ReceiptOCRAssessment(lines = listOf(
            existingItem, recoveredItem, "OPUST BATON -0,20 A", "OPUST BATON -0,20 A", total,
        ))
        for (suffix in listOf(" -0,40 A", " - 0,40 A", " – 0,40 A", "−0,40A", " — 0,40 PLN A", " | -0,40 A ?")) {
            val primary = ReceiptOCRAssessment(lines = listOf(existingItem, "OPUST $recoveredItem$suffix", total))
            assertTrue(primary.needsRetry)
            assertTrue(complete.improves(primary))
            assertFalse(reducedPrice.improves(primary))
            assertFalse(splitDiscount.improves(primary))
        }
    }

    @Test
    fun testRetryPreservesEitherAnAdjacentSignedAmountOrAnUnsignedSuffix() {
        val item = "BATON 1szt * 7,50 7,50 A"
        val total = "SUMA PLN 7,10"
        val complete = ReceiptOCRAssessment(lines = listOf(item, "OPUST BATON -0,40 A", total))
        val splitDiscount = ReceiptOCRAssessment(lines = listOf(item, "OPUST BATON -0,20 A", "OPUST BATON -0,20 A", total))
        for (mixed in listOf(listOf("OPUST $item", "-0,40 A"), listOf("OPUST $item 0,40 A"))) {
            val primary = ReceiptOCRAssessment(lines = mixed + listOf(total))
            assertTrue(primary.needsRetry)
            assertTrue(complete.improves(primary))
            assertFalse(splitDiscount.improves(primary))
        }
    }

    @Test
    fun testRetryFindsAJoinedCalculationWithoutTruncatingItsMalformedSuffix() {
        val item = "BATON 1szt * 7,50 7,50 A"
        val total = "SUMA PLN 7,50"
        val primary = ReceiptOCRAssessment(lines = listOf("OPUST $item -0,401 A", total))
        val complete = ReceiptOCRAssessment(lines = listOf(item, total))
        assertTrue(primary.needsRetry)
        assertTrue(complete.improves(primary))
    }

    @Test
    fun testRetryCannotCountTheRecoveredItemAsAnotherInconsistentRow() {
        val item = "BATON 1szt * 7,50 7,50 A"
        val total = "SUMA PLN 7,10"
        val primary = ReceiptOCRAssessment(lines = listOf("MLEKO 1szt * 3,00 2,00 A", "OPUST $item -0,40 A", total))
        val incomplete = ReceiptOCRAssessment(lines = listOf(item, "OPUST BATON -0,40 A", total))
        val complete = ReceiptOCRAssessment(lines = listOf("MLEKO 1szt * 0,00 0,00 A", item, "OPUST BATON -0,40 A", total))
        assertFalse(incomplete.improves(primary))
        assertTrue(complete.improves(primary))
    }

    @Test
    fun testRetryPreservesRepeatedAmountsThatMatchTheirCalculation() {
        val existingItem = "SOK 1szt * 4,00 4,00 A"
        val first = "CHLEB 1szt * 4,00 4,00 A"
        val second = "BATON 1szt * 7,50 7,50 A"
        val total = "SUMA PLN 15,50"
        val primary = ReceiptOCRAssessment(lines = listOf(existingItem, "OPUST $first", "OPUST $second", total))
        val complete = ReceiptOCRAssessment(lines = listOf(existingItem, first, second, total))
        val replacedRepeatedAmount = ReceiptOCRAssessment(lines = listOf(
            existingItem, second, "CHLEB 1szt * 3,00 3,00 A", "MLEKO 1szt * 1,00 1,00 A", total,
        ))
        assertTrue(complete.improves(primary))
        assertFalse(replacedRepeatedAmount.improves(primary))
    }

    @Test
    fun testRetryCanCorrectAnAmountWithoutMatchingArithmetic() {
        val primary = ReceiptOCRAssessment(lines = listOf("OPUST BATON 2szt * 4,00 7,50 A -0,40 A", "SUMA PLN 7,60"))
        val complete = ReceiptOCRAssessment(lines = listOf("BATON 2szt * 4,00 8,00 A", "OPUST BATON -0,40 A", "SUMA PLN 7,60"))
        assertTrue(complete.improves(primary))
    }

    @Test
    fun testRetryCannotImproveByDroppingAnItemOrIntroducingADifferentPayableTotal() {
        val primary = ReceiptOCRAssessment(lines = listOf(
            "PALIWO 2L * 5,00 4,00 B",
            "MLEKO 1 * 2,00 2,00 A",
            "SUMA PLN 12,00",
        ))
        val dropped = ReceiptOCRAssessment(lines = listOf("MLEKO 1 * 2,00 2,00 A", "SUMA PLN 12,00"))
        val changed = ReceiptOCRAssessment(lines = listOf(
            "PALIWO 2L * 5,00 10,00 B",
            "MLEKO 1 * 2,00 2,00 A",
            "SUMA PLN 12,00",
            "DO ZAPŁATY 10,00",
        ))
        assertTrue(primary.needsRetry)
        assertFalse(dropped.improves(primary))
        assertFalse(changed.improves(primary))
    }
}
