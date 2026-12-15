package ie.klatt.vesta

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regressions for keeping raw bands when the fit would assign an uncertain price. */
class ReceiptSlopeReviewTest {
    @Test
    fun testFlatUnevenReceiptDoesNotSplitACalculationOrMoveADiscount() {
        val purchase = ReceiptLineOrdering.ordering(splitColumn())
        assertEquals(
            listOf(
                "MLEKO 2 × 3,00 6,00 A",
                "SER 12,00 A",
                "CHLEB 18,00 A",
                "SOK 24,00 A",
                "DRS KAUCJA PUSZKA",
                "OPAKOWANIA ZWROTNE SUMA",
            ),
            purchase.lines.map(TextFragment::text),
        )
        assertFalse(purchase.needsReview)
        val discount = ReceiptLineOrdering.ordering(splitColumn(discount = true))
        assertEquals(
            listOf(
                "MLEKO 2 × 3,00 6,00 A",
                "SER 12,00 A",
                "OPUST CHLEB -18,00 A",
                "SOK 24,00 A",
                "DRS KAUCJA PUSZKA",
                "OPAKOWANIA ZWROTNE SUMA",
            ),
            discount.lines.map(TextFragment::text),
        )
        assertFalse(discount.needsReview)
    }

    @Test
    fun testSplitCalculationIgnoresRecognizedFooterBesideTheLastPrice() {
        val footer = reviewFragment("DZIĘKUJEMY ZA ZAKUPY", 0.08, 0.801, 0.26, 0.01)
        val afterFooter = TextFragment(text = "KAWA", box = ReceiptTextBox(x = 0.08, y = 0.793, width = 0.26, height = 0.01))
        val purchase = ReceiptLineOrdering.ordering(splitColumn() + listOf(footer, afterFooter))
        assertEquals(
            listOf(
                "MLEKO 2 × 3,00 6,00 A", "SER 12,00 A", "CHLEB 18,00 A", "SOK 24,00 A",
                "DZIĘKUJEMY ZA ZAKUPY", "KAWA", "DRS KAUCJA PUSZKA", "OPAKOWANIA ZWROTNE SUMA",
            ),
            purchase.lines.map(TextFragment::text),
        )
        assertFalse(purchase.needsReview)
    }

    @Test
    fun testSteadyTiltKeepsSignedSubtotalOffTheDepositLabel() {
        val fragments = steadyTiltFragments(
            names = listOf(
                "MLEKO" to 0.945, "SER" to 0.870, "CHLEB" to 0.788,
                "SUMA OPUSTÓW" to 0.700, "DRS KAUCJA" to 0.684,
                "OPAKOWANIA ZWROTNE SUMA" to 0.627, "DO ZAPŁATY" to 0.547,
            ),
            prices = listOf(
                "11,00 A" to 0.963, "12,00 A" to 0.888, "18,00 A" to 0.806,
                "-3,00" to 0.696, "1,00" to 0.645, "39,00" to 0.565,
            )
        )
        // The signed amount is in the discount subtotal's raw band. It is
        // closer to the deposit label after projection along the steady tilt.
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(
            listOf(
                "11,00 A", "MLEKO", "12,00 A", "SER", "18,00 A", "CHLEB",
                "SUMA OPUSTÓW -3,00", "DRS KAUCJA", "1,00", "OPAKOWANIA ZWROTNE SUMA", "39,00", "DO ZAPŁATY",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSteadyTiltKeepsSplitCalculationTogether() {
        val fragments = steadyTiltFragments(
            names = listOf("MLEKO" to 0.905, "SER" to 0.890, "CHLEB" to 0.799, "SOK" to 0.709, "WODA" to 0.650, "MASŁO" to 0.553),
            prices = listOf("2 × 3,00" to 0.913, "6,00 A" to 0.910, "18,00 A" to 0.817, "24,00 A" to 0.727,
                     "30,00 A" to 0.668, "42,00 A" to 0.571)
        )
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(
            listOf(
                "MLEKO 2 × 3,00 6,00 A", "SER", "18,00 A", "CHLEB", "24,00 A", "SOK",
                "30,00 A", "WODA", "42,00 A", "MASŁO",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSteadyTiltRefusesNearTieWithAnotherPurchaseLabel() {
        // At the fitted slope of 0.07, the different x positions leave only
        // 0.0016 between the projected first two labels, below the 0.0025 margin.
        val fragments = steadyTiltFragments(
            names = listOf("CHLEB" to 0.799, "SOK" to 0.709, "WODA" to 0.650, "MASŁO" to 0.553),
            prices = listOf(
                "11,00 A" to 0.9322, "12,00 A" to 0.9306, "18,00 A" to 0.8389,
                "24,00 A" to 0.7489, "30,00 A" to 0.6899, "42,00 A" to 0.5929,
            )
        ) + listOf(
            TextFragment(text = "MLEKO", box = ReceiptTextBox(x = 0.24, y = 0.890, width = 0.16, height = 0.02)),
            TextFragment(text = "SER", box = ReceiptTextBox(x = 0.02, y = 0.873, width = 0.16, height = 0.02)),
        )
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(
            listOf(
                "11,00 A 12,00 A", "MLEKO", "SER", "18,00 A", "CHLEB", "24,00 A", "SOK",
                "30,00 A", "WODA", "42,00 A", "MASŁO",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSplitCalculationDoesNotHideAmountBandedWithNeighbour() {
        // CHLEB's amount is absent from the observations. SER's shifted price
        // is the only amount in CHLEB's band, giving it the shape of a purchase.
        val fragments = splitColumn().filter { it.text != "18,00 A" }.map { fragment ->
            if (fragment.text != "12,00 A") fragment else fragment.copy(box = fragment.box.copy(y = 0.833))
        }
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(
            listOf(
                "MLEKO 2 × 3,00 6,00 A", "SER", "CHLEB 12,00 A", "SOK 24,00 A",
                "DRS KAUCJA PUSZKA", "OPAKOWANIA ZWROTNE SUMA",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSplitCalculationDoesNotHideUnpricedTrailingPurchase() {
        val ordering = ReceiptLineOrdering.ordering(splitColumnWithUnpricedTrailingPurchase())
        assertEquals(
            listOf(
                "MLEKO 2 × 3,00 6,00 A", "SER 12,00 A", "CHLEB 24,00 A", "SOK",
                "DRS KAUCJA PUSZKA", "OPAKOWANIA ZWROTNE SUMA",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSplitCalculationChecksPastNonItemsForUnpricedTrailingPurchase() {
        val separators = listOf(
            "OPUST CHLEB", "SUMA OPUSTÓW", "DRS KAUCJA", "OPAKOWANIA ZWROTNE SUMA",
            "SUMA PLN", "OPAKOWANIA ZWROTNE WYDANIA",
        )
        for (name in separators) {
            val separator = TextFragment(text = name, box = ReceiptTextBox(x = 0.08, y = 0.8243, width = 0.26, height = 0.01))
            val ordering = ReceiptLineOrdering.ordering(splitColumnWithUnpricedTrailingPurchase() + listOf(separator))
            assertEquals(
                name,
                listOf(
                    "MLEKO 2 × 3,00 6,00 A", "SER 12,00 A", "CHLEB 24,00 A", name, "SOK",
                    "DRS KAUCJA PUSZKA", "OPAKOWANIA ZWROTNE SUMA",
                ),
                ordering.lines.map(TextFragment::text),
            )
            assertTrue(name, ordering.needsReview)
        }
    }

    @Test
    fun testSplitCalculationChecksPastDiscountForUnpricedLeadingPurchase() {
        val first = TextFragment(text = "MASŁO", box = ReceiptTextBox(x = 0.08, y = 0.895, width = 0.26, height = 0.01))
        val discount = TextFragment(text = "OPUST MASŁO", box = ReceiptTextBox(x = 0.08, y = 0.881, width = 0.26, height = 0.01))
        val ordering = ReceiptLineOrdering.ordering(listOf(first, discount) + splitColumn())
        assertEquals(
            listOf(
                "MASŁO", "OPUST MASŁO", "MLEKO 2 × 3,00 6,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "SOK 24,00 A", "DRS KAUCJA PUSZKA", "OPAKOWANIA ZWROTNE SUMA",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSplitCalculationDoesNotHideUnpricedLeadingPurchase() {
        val first = TextFragment(text = "MASŁO", box = ReceiptTextBox(x = 0.08, y = 0.881, width = 0.26, height = 0.01))
        val ordering = ReceiptLineOrdering.ordering(listOf(first) + splitColumn())
        assertEquals(
            listOf(
                "MASŁO", "MLEKO 2 × 3,00 6,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "SOK 24,00 A", "DRS KAUCJA PUSZKA", "OPAKOWANIA ZWROTNE SUMA",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSteadyFitRefusesToLeaveRequiredDepositUnpriced() {
        val ordering = ReceiptLineOrdering.ordering(depositBesidePurchase(tilt = 0.03))
        assertEquals(
            listOf(
                "11,00 A", "MLEKO", "12,00 A", "SER", "18,00 A", "CHLEB",
                "WODA 0,50", "DRS KAUCJA", "24,00 A", "SOK", "42,00 A", "MASŁO",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testBandedPricesRequestReviewWhenRequiredDepositIsUnpriced() {
        val ordering = ReceiptLineOrdering.ordering(depositBesidePurchase(tilt = 0.0))
        assertEquals(
            listOf(
                "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "WODA 0,50", "DRS KAUCJA", "SOK 24,00 A", "MASŁO 42,00 A",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testBandedDepositCalculationOnPurchaseRequestsReview() {
        val fragments = depositBesidePurchase(tilt = 0.0, amount = "2 * 0,50 1,00")
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(
            listOf(
                "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "WODA 2 * 0,50 1,00", "DRS KAUCJA", "SOK 24,00 A", "MASŁO 42,00 A",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testBandedSplitVATDoesNotHideUnpricedDeposit() {
        val vat = TextFragment(text = "A", box = ReceiptTextBox(x = 0.83, y = 0.698, width = 0.014, height = 0.02))
        val ordering = ReceiptLineOrdering.ordering(depositBesidePurchase(tilt = 0.0) + listOf(vat))
        assertEquals(
            listOf(
                "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "WODA 0,50 A", "DRS KAUCJA", "SOK 24,00 A", "MASŁO 42,00 A",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testBandedBareAmountNearUnpricedSubtotalOrTotalRequestsReview() {
        for (label in listOf("OPAKOWANIA ZWROTNE SUMA", "SUMA PLN", "DO ZAPŁATY")) {
            val fragments = depositBesidePurchase(tilt = 0.0, label = label)
            val ordering = ReceiptLineOrdering.ordering(fragments)
            assertEquals(
                listOf(
                    "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                    "WODA 0,50", label, "SOK 24,00 A", "MASŁO 42,00 A",
                ),
                ordering.lines.map(TextFragment::text),
            )
            assertTrue(label, ordering.needsReview)
        }
    }

    @Test
    fun testBandedSignedAmountNearUnpricedDiscountRequestsReview() {
        for (label in listOf("OPUST WODA", "SUMA OPUSTÓW")) {
            val fragments = depositBesidePurchase(tilt = 0.0, label = label, amount = "-0,50")
            val ordering = ReceiptLineOrdering.ordering(fragments)
            assertEquals(
                listOf(
                    "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                    "WODA -0,50", label, "SOK 24,00 A", "MASŁO 42,00 A",
                ),
                ordering.lines.map(TextFragment::text),
            )
            assertTrue(label, ordering.needsReview)
        }
    }

    @Test
    fun testBandedVATDiscountOnPurchaseRequestsReview() {
        for (label in listOf("OPUST WODA", "SUMA OPUSTÓW")) {
            val ordering = ReceiptLineOrdering.ordering(
                depositBesidePurchase(tilt = 0.0, label = label, amount = "-0,50 A")
            )
            assertEquals(
                listOf(
                    "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                    "WODA -0,50 A", label, "SOK 24,00 A", "MASŁO 42,00 A",
                ),
                ordering.lines.map(TextFragment::text),
            )
            assertTrue(label, ordering.needsReview)
        }
    }

    @Test
    fun testBandedVATDiscountOnItsOwnRowStaysSettled() {
        val fragments = depositBesidePurchase(tilt = 0.0, label = "OPUST WODA", amount = "5,00 A") +
            steadyTiltFragments(names = emptyList(), prices = listOf("-1,23 A" to 0.660))
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(
            listOf(
                "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "WODA 5,00 A", "OPUST WODA -1,23 A", "SOK 24,00 A", "MASŁO 42,00 A",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertFalse(ordering.needsReview)
    }

    @Test
    fun testSmallTaxedPriceRequestsReviewOnlyBesideUnpricedDeposit() {
        val fragments = depositBesidePurchase(tilt = 0.0, amount = "0,50 A")
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(
            listOf(
                "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "WODA 0,50 A", "DRS KAUCJA", "SOK 24,00 A", "MASŁO 42,00 A",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)

        val depositAmount = steadyTiltFragments(names = emptyList(), prices = listOf("1,00" to 0.660))
        val settled = ReceiptLineOrdering.ordering(fragments + depositAmount)
        assertEquals(
            listOf(
                "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "WODA 0,50 A", "DRS KAUCJA 1,00", "SOK 24,00 A", "MASŁO 42,00 A",
            ),
            settled.lines.map(TextFragment::text),
        )
        assertFalse(settled.needsReview)
    }

    @Test
    fun testOrdinaryTaxedBandsRetainLegacyEdgeBehaviour() {
        val ordering = ReceiptLineOrdering.ordering(depositBesidePurchase(tilt = 0.0, label = "KAWA", amount = "0,50 A"))
        assertEquals(
            listOf(
                "MLEKO 11,00 A", "SER 12,00 A", "CHLEB 18,00 A",
                "WODA 0,50 A", "KAWA", "SOK 24,00 A", "MASŁO 42,00 A",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertFalse(ordering.needsReview)
    }

    @Test
    fun testCompetingMonotoneAssignmentInsideTheMarginRefusesTheFit() {
        // The accepted seed is not unique. Moving the top prices onto the
        // neighbouring names stays inside the acceptance margin, and that
        // assignment is not one of the uniform shifts the seeds generate.
        val ordering = ReceiptLineOrdering.ordering(ambiguousColumn())
        assertEquals(
            listOf(
                "MLEKO",
                "DODATEK",
                "SER",
                "11,00 A 12,00 A",
                "BUŁKA",
                "CHLEB 13,00 A",
                "14,00 A",
                "SOK",
                "MASŁO",
            ),
            ordering.lines.map(TextFragment::text),
        )
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testSingleRowAlternativeKeepsBandsAndSurfacesAReviewNote() = runTest {
        // Moving 11,00 A from SER to CHLEB alone adds 0.000631 to its
        // residual under the accepted fit, inside the 0.00125 margin.
        val fragments = fixedWidthFragments(
            listOf(
                "MLEKO" to 0.9051,
                "SER" to 0.8688,
                "CHLEB" to 0.8636,
                "BUŁKA" to 0.8556,
                "SOK" to 0.8367,
                "WODA" to 0.814,
                "MASŁO" to 0.808,
                "11,00 A" to 0.892,
                "12,00 A" to 0.8755,
                "13,00 A" to 0.8163,
                "14,00 A" to 0.8063,
            ),
        )
        val expected = listOf(
            "MLEKO", "11,00 A", "12,00 A", "SER", "CHLEB",
            "BUŁKA", "SOK", "WODA 13,00 A", "MASŁO 14,00 A",
        )
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(expected, ordering.lines.map(TextFragment::text))
        assertTrue(ordering.needsReview)

        val photo = recognizeReceiptPages(listOf(fragments)) { ReceiptLineOrdering.ordering(it).toReceiptPageText() }
        assertEquals(expected.joinToString("\n"), photo.text)
        assertEquals(ReceiptOverlapReview.UnresolvedPrices, photo.overlapReview)
    }

    @Test
    fun testOrphanPriceDoesNotUnpairEligibleRows() {
        val names = listOf("MLEKO", "SER", "CHLEB", "SOK", "WODA", "MASŁO")
        val prices = listOf("11,00 A", "12,00 A", "13,00 A", "14,00 A", "15,00 A", "16,00 A")
        val centers = listOf(0.91, 0.85, 0.755, 0.684, 0.59, 0.525)
        val fragments = columns(
            names = names, nameCenters = centers, prices = prices,
            priceCenters = centers.map { it + 0.026 }, height = 0.020,
        ).toMutableList()
        fragments.add(TextFragment(text = "9,99 A", box = ReceiptTextBox(x = 0.70, y = 0.05, width = 0.12, height = 0.020)))
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(names.zip(prices) { name, price -> "$name $price" } + listOf("9,99 A"), ordering.lines.map(TextFragment::text))
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testNonFiniteGeometryStaysOutOfTheFitAndRequestsReview() {
        val names = listOf("MLEKO", "SER", "CHLEB", "SOK", "WODA", "MASŁO")
        val prices = listOf("11,00 A", "12,00 A", "13,00 A", "14,00 A", "15,00 A", "16,00 A")
        val centers = listOf(0.91, 0.85, 0.755, 0.684, 0.59, 0.525)
        val fragments = columns(
            names = names, nameCenters = centers, prices = prices,
            priceCenters = centers.map { it + 0.026 }, height = 0.020,
        ).toMutableList()
        fragments.add(TextFragment(
            text = "OBRÓT",
            box = ReceiptTextBox(x = 0.02, y = 0.02, width = 0.30, height = 0.020),
            rowSlope = Double.POSITIVE_INFINITY
        ))
        fragments.add(TextFragment(
            text = "SKRĘT",
            box = ReceiptTextBox(x = Double.NaN, y = Double.NaN, width = Double.NaN, height = Double.NaN)
        ))
        val ordering = ReceiptLineOrdering.ordering(fragments)
        assertEquals(names.zip(prices) { name, price -> "$name $price" } + listOf("OBRÓT", "SKRĘT"), ordering.lines.map(TextFragment::text))
        assertTrue(ordering.needsReview)
        assertTrue(ordering.lines.all(TextFragment::hasFiniteBox))
    }

    /** The quantity and line total are separate right-column fragments. */
    private fun splitColumn(discount: Boolean = false): List<TextFragment> = listOf(
        reviewFragment("MLEKO", 0.08, 0.865, 0.26, 0.01),
        reviewFragment("2 × 3,00", 0.51, 0.8638, 0.086, 0.01),
        reviewFragment("6,00 A", 0.75, 0.8637, 0.07, 0.01),
        reviewFragment("SER", 0.08, 0.8482, 0.26, 0.01),
        reviewFragment("12,00 A", 0.75, 0.8514, 0.07, 0.01),
        reviewFragment(if (discount) "OPUST CHLEB" else "CHLEB", 0.08, 0.8309, 0.26, 0.01),
        reviewFragment(if (discount) "-18,00 A" else "18,00 A", 0.75, 0.8297, 0.07, 0.01),
        reviewFragment("SOK", 0.08, 0.817, 0.26, 0.01),
        reviewFragment("24,00 A", 0.75, 0.8173, 0.07, 0.01),
        reviewFragment("OPAKOWANIA ZWROTNE SUMA", 0.08, 0.7732, 0.26, 0.01),
        reviewFragment("DRS KAUCJA PUSZKA", 0.08, 0.7851, 0.26, 0.01),
    )

    private fun splitColumnWithUnpricedTrailingPurchase(): List<TextFragment> =
        splitColumn().filter { it.text != "18,00 A" }.map { fragment ->
            if (fragment.text != "24,00 A") fragment else fragment.copy(box = fragment.box.copy(y = 0.832))
        }

    /** Moving the first two prices produces a competing fit within the 0.00125 margin. */
    private fun ambiguousColumn(): List<TextFragment> = fixedWidthFragments(
        listOf(
            "MLEKO" to 0.9,
            "11,00 A" to 0.8681,
            "DODATEK" to 0.8893,
            "SER" to 0.881,
            "12,00 A" to 0.868,
            "BUŁKA" to 0.858,
            "CHLEB" to 0.8406,
            "13,00 A" to 0.8389,
            "SOK" to 0.8165,
            "14,00 A" to 0.828,
            "MASŁO" to 0.7967,
        ),
    )

    private fun fixedWidthFragments(rows: List<Pair<String, Double>>): List<TextFragment> =
        rows.map { (text, y) ->
            if (',' in text) reviewFragment(text, 0.75, y, 0.07, 0.01)
            else reviewFragment(text, 0.08, y, 0.26, 0.01)
        }

    private fun steadyTiltFragments(
        names: List<Pair<String, Double>>, prices: List<Pair<String, Double>>,
    ): List<TextFragment> =
        names.map { (text, y) -> reviewFragment(text, 0.08, y - 0.01, 0.26, 0.02) } +
            prices.map { (text, y) ->
                if (text == "2 × 3,00") reviewFragment(text, 0.51, y - 0.01, 0.086, 0.02)
                else reviewFragment(text, 0.745, y - 0.01, 0.07, 0.02)
            }

    private fun depositBesidePurchase(
        tilt: Double, label: String = "DRS KAUCJA", amount: String = "0,50",
    ): List<TextFragment> {
        // Only the bare amount lands beside WODA.
        val rise = tilt * 0.57
        return steadyTiltFragments(
            names = listOf(
                "MLEKO" to 0.945, "SER" to 0.870, "CHLEB" to 0.795, "WODA" to 0.700,
                label to 0.660, "SOK" to 0.600, "MASŁO" to 0.530,
            ),
            prices = listOf(
                "11,00 A" to (0.945 + rise), "12,00 A" to (0.870 + rise), "18,00 A" to (0.795 + rise),
                amount to 0.708, "24,00 A" to (0.600 + rise), "42,00 A" to (0.530 + rise),
            ),
        )
    }

    private fun reviewFragment(text: String, x: Double, y: Double, width: Double, height: Double): TextFragment =
        TextFragment(text, ReceiptTextBox(x, y, width, height))
}
