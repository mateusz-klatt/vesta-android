package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptCurvedFitSafetyTest {
    @Test
    fun testStraightTallFragmentsKeepTheirExistingPricePairs() {
        val names = listOf("MLEKO", "SER", "CHLEB", "SOK", "WODA")
        val prices = listOf("11,00 A", "12,00 A", "13,00 A", "14,00 A", "15,00 A")
        val centers = listOf(0.90, 0.86, 0.82, 0.78, 0.74)
        val observedPriceCenters = centers.toMutableList()
        // OCR jitter exceeds the former fit cap and still belongs to this band.
        observedPriceCenters[2] += 0.013
        val fragments = columns(names, centers, prices, observedPriceCenters, height = 0.032)
        assertEquals(pairedReceiptRows(names.zip(prices)), ReceiptLineOrdering.lines(fragments))
    }

    @Test
    fun testFormerFitCapCannotShiftTheEntirePriceColumn() {
        val names = listOf(
            "MLEKO", "SER", "CHLEB", "RYŻ", "SOK", "WODA", "MASŁO", "MĄKA", "MAKARON", "SÓL", "CUKIER", "KAWA",
            "DZIĘKUJEMY",
        )
        val prices = (11..22).map { "$it,00 A" }
        val centers = listOf(0.92, 0.865, 0.81, 0.755, 0.714, 0.659, 0.604, 0.549, 0.4975, 0.4495, 0.405, 0.364, 0.3265)
        // The shifted price column has a perfect fit. RYŻ's true residual is
        // 0.014, within the band tolerance and above the former cap.
        val fragments = columns(names, centers, prices, centers.drop(1).map { it + 0.055 }, height = 0.030)

        val fallback = pairedReceiptRows(names.zip(prices)).take(11) + listOf("22,00 A", "KAWA", "DZIĘKUJEMY")
        val result = ReceiptLineOrdering.ordering(fragments)
        assertEquals(fallback, result.lines.map(TextFragment::text))
        assertTrue(result.needsReview)
    }

    @Test
    fun testOutlierPriceLeavesTheLegacyBandsInPlace() {
        val names = listOf("MLEKO", "SER", "CHLEB", "SOK", "WODA", "MASŁO")
        val prices = listOf("11,00 A", "12,00 A", "13,00 A", "14,00 A", "15,00 A", "16,00 A")
        val centers = listOf(0.91, 0.85, 0.755, 0.684, 0.59, 0.525)
        val priceCenters = centers.map { it + 0.026 }.toMutableList()
        val tilted = columns(names, centers, prices, priceCenters, height = 0.020)
        assertEquals(pairedReceiptRows(names.zip(prices)), ReceiptLineOrdering.lines(tilted))

        priceCenters[2] += 0.026
        val outlier = columns(names, centers, prices, priceCenters, height = 0.020)
        assertEquals(prices.zip(names).flatMap { (price, name) -> listOf(price, name) }, ReceiptLineOrdering.lines(outlier))
    }
}

internal fun columns(
    names: List<String>, nameCenters: List<Double>, prices: List<String>, priceCenters: List<Double>, height: Double,
): List<TextFragment> {
    val left = names.zip(nameCenters) { text, y ->
        TextFragment(text, ReceiptTextBox(0.08, y - height / 2, 0.30, height))
    }
    val right = prices.zip(priceCenters) { text, y ->
        TextFragment(text, ReceiptTextBox(0.70, y - height / 2, 0.12, height))
    }
    return right.asReversed() + left
}
