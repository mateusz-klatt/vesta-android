package ie.klatt.vesta

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tan

class ReceiptSlopeRoleTest {
    private val slip = listOf(
        "PARAGON FISKALNY" to null,
        "PALIWO" to "10,00L * 6,00 60,00 B",
        "PŁYN DO SPRYSKIWACZY" to "1szt * 30,00 30,00 A",
        "NAPÓJ" to "1szt * 9,00 9,00 A",
        "OPUST NAPÓJ" to "-1,50 A",
        "NAPÓJ" to "1szt * 9,00 9,00 A",
        "RABAT NAPÓJ" to "-1,50 A",
        "SUMA OPUSTÓW" to "-3,00",
        "SUMA PLN" to "105,00",
        "OPAKOWANIA ZWROTNE WYDANIA" to null,
        "DRS KAUCJA PUSZKA" to "2 * 0,50 1,00",
        "OPAKOWANIA ZWROTNE SUMA" to "1,00",
        "DO ZAPŁATY" to "106,00",
    )

    @Test
    fun testDetachedBareDepositAndSubtotalStayInDepositSection() {
        val rows = slip.toMutableList()
        rows[10] = rows[10].first to "0,50"
        rows[11] = rows[11].first to "0,50"
        rows[12] = rows[12].first to "105,50"
        assertPaired(rows)
    }

    @Test
    fun testNoisyRoleWordsAndUpustKeepTheirAmounts() {
        val rows = slip.toMutableList()
        rows[4] = "0PU5T NAPÓJ" to "-1,50 P1N"
        rows[6] = "UPU5T NAPÓJ" to rows[6].second
        rows[7] = "5UMA 0PU5TÓW" to rows[7].second
        rows[8] = "5UMA P1N" to "105,00 P1N"
        rows[10] = "DR5 KAUCJA PUSZKA" to rows[10].second
        rows[11] = "OPAKOWANIA ZWROTNE 5UMA" to rows[11].second
        rows[12] = "D0 ZAP1ATY" to "106,00"
        assertPaired(rows)
    }

    @Test
    fun testMixedCasePurchaseNamesAndFiscalHeaderInTurkishLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("piwo", "PIWO".foldReceiptName())
            val rows = slip.toMutableList()
            rows[0] = "Paragon fiskalny" to null
            rows[3] = "PIWO" to rows[3].second
            rows[4] = "Opust piwo" to rows[4].second
            assertPaired(rows)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun testSecondDiscountCanFollowTheSamePurchase() {
        val rows = slip.toMutableList()
        rows[5] = "OPUST NAPÓJ" to "-1,00 A"
        rows[6] = "CHLEB" to "1szt * 9,00 9,00 A"
        rows[7] = rows[7].first to "-2,50"
        rows[8] = rows[8].first to "105,50"
        rows[12] = rows[12].first to "106,50"
        assertPaired(rows)
    }

    @Test
    fun testDetachedVATLetterMovesWithTheAmount() = assertPaired(slip, splitVATAt = 2)

    @Test
    fun testPriceBeforeFinalLineBreakDoesNotExcludeLabelFromPairing() {
        for (ending in listOf("\n", "\r\n")) {
            val rows = slip.toMutableList()
            rows[1] = "PALIWO 4,50$ending" to rows[1].second
            assertPaired(rows)
        }
    }

    @Test
    fun testUnbalancedIsolatedDepositKeepsItsBandsWhilePurchasesAreRepaired() {
        val purchases = listOf(
            "MLEKO" to 0.91, "SER" to 0.85, "CHLEB" to 0.755, "SOK" to 0.684, "WODA" to 0.59, "MASŁO" to 0.525,
        )
        val deposits = listOf(
            Triple("DRS KAUCJA", "0,50", 0.30),
            Triple("OPAKOWANIA ZWROTNE SUMA", "1,00", 0.24),
            Triple("DO ZAPŁATY", "82,00", 0.18),
        )
        fun fragments(name: String, price: String, y: Double, rise: Double): List<TextFragment> = listOf(
            TextFragment(name, ReceiptTextBox(0.08, y, 0.30, 0.02)),
            TextFragment(price, ReceiptTextBox(0.70, y + rise, 0.12, 0.02)),
        )
        val purchasePrices = purchases.indices.map { "${11 + it},00 A" }
        val purchaseFragments = purchases.zip(purchasePrices).flatMap { (purchase, price) ->
            fragments(purchase.first, price, purchase.second, rise = 0.026)
        }
        val depositFragments = deposits.flatMap { (name, price, y) -> fragments(name, price, y, rise = 0.0) }
        val result = ReceiptLineOrdering.ordering(purchaseFragments + depositFragments)
        assertEquals(
            purchases.zip(purchasePrices) { (name, _), price -> "$name $price" } +
                deposits.map { (name, price, _) -> "$name $price" },
            result.lines.map(TextFragment::text),
        )
        assertTrue(result.needsReview)
    }

    private fun assertPaired(rows: List<Pair<String, String?>>, splitVATAt: Int? = null) {
        val boxHeight = 0.010
        var y = 0.92
        val fragments = buildList {
            for ((index, row) in rows.withIndex()) {
                val (label, amount) = row
                val labelBox = ReceiptTextBox(0.08, y, 0.014 * label.length, boxHeight)
                add(TextFragment(label, labelBox))
                if (amount != null) {
                    val width = 0.014 * amount.length
                    val priceX = 0.91 - width
                    val progress = index.toDouble() / (rows.size - 1)
                    val radians = (2 + 2 * progress) * PI / 180
                    val rise = tan(radians) * (priceX + width / 2 - labelBox.midX) + 0.0015 * sin(progress * PI)
                    val priceBox = ReceiptTextBox(priceX, y + rise, width, boxHeight)
                    if (index == splitVATAt) {
                        val letterBox = ReceiptTextBox(priceBox.maxX - 0.014, priceBox.y, 0.014, boxHeight)
                        val numericBox = ReceiptTextBox(priceX, priceBox.y, width - 0.028, boxHeight)
                        add(TextFragment(amount.dropLast(2), numericBox))
                        add(TextFragment(amount.takeLast(1), letterBox))
                    } else {
                        add(TextFragment(amount, priceBox))
                    }
                }
                if (index < fuelSlipPitches.size) y -= fuelSlipPitches[index]
            }
        }
        val result = ReceiptLineOrdering.ordering(fragments.asReversed())
        assertEquals(pairedReceiptRows(rows), result.lines.map(TextFragment::text))
        assertFalse(result.needsReview)
    }
}
