package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tan

internal val fuelSlip = listOf(
    "PARAGON FISKALNY" to null,
    "FUEL95 ACT. Pompa # 3" to "10,00L * 6,00 60,00 B",
    "WASHER FLUID 3.5L EKO, szt" to "1szt * 30,00 30,00 A",
    "DRINK XY 250ml, sz" to "1szt * 9,00 9,00 A",
    "OPUST DRINK XY 250ml, sz" to "-1,50 A",
    "DRINK XY 250ml, sz" to "1szt * 9,00 9,00 A",
    "OPUST DRINK XY 250ml, sz" to "-1,50 A",
    "Suma Opustów" to "-3,00",
    "SUMA PLN" to "105,00",
    "OPAKOWANIA ZWROTNE WYDANIA" to null,
    "DRS KAUCJA PUSZKA" to "2 * 0,50 1,00",
    "OPAKOWANIA ZWROTNE SUMA" to "1,00",
    "DO ZAPŁATY" to "106,00",
)

internal val fuelSlipPitches = listOf(
    0.022, 0.022, 0.022, 0.022, 0.022, 0.022, 0.022, 0.018, 0.017, 0.016, 0.015, 0.014,
)

internal fun pairedReceiptRows(rows: List<Pair<String, String?>>): List<String> =
    rows.map { (name, amount) -> listOfNotNull(name, amount).joinToString(" ") }

class ReceiptSlopePairingTest {
    @Test
    fun testProgressiveSlopeKeepsEachPriceWithItsName() = assertPaired(1.0)

    @Test
    fun testNegativeProgressiveSlopeKeepsEachPriceWithItsName() = assertPaired(-1.0)

    @Test
    fun testLevelReceiptKeepsPricesOnTheirPrintedRows() = assertPaired(0.0)

    @Test
    fun testShortReceiptFallsBackToRawBands() {
        val lines = ReceiptLineOrdering.lines(fragments(fuelSlip.take(4), tilt = 1.0))
        assertEquals(
            listOf(
                "PARAGON FISKALNY 10,00L * 6,00 60,00 B",
                "1szt * 30,00 30,00 A",
                "FUEL95 ACT. Pompa # 3 1szt * 9,00 9,00 A",
                "WASHER FLUID 3.5L EKO, szt",
                "DRINK XY 250ml, sz",
            ),
            lines,
        )
    }

    @Test
    fun testPriceWithNoNameAlongTheSlopeStaysUnpaired() {
        val orphan = TextFragment("8,88 B", ReceiptTextBox(0.826, 0.556, 0.084, 0.010))
        val lines = ReceiptLineOrdering.lines(fragments(fuelSlip, tilt = 1.0) + orphan)
        assertEquals(pairedReceiptRows(fuelSlip) + "8,88 B", lines)
        assertFalse(lines.any { it != "8,88 B" && it.contains("8,88") })
    }

    private fun assertPaired(tilt: Double) {
        val lines = ReceiptLineOrdering.lines(fragments(fuelSlip, tilt))
        assertEquals(pairedReceiptRows(fuelSlip), lines)
        assertEquals(2, lines.count { it.startsWith("DRINK XY 250ml, sz 1szt") })
        assertEquals(2, lines.count { it.startsWith("OPUST DRINK XY") })
        assertTrue("DRS KAUCJA PUSZKA 2 * 0,50 1,00" in lines)
        assertTrue("OPAKOWANIA ZWROTNE SUMA 1,00" in lines)
        assertTrue("SUMA PLN 105,00" in lines)
    }

    private fun fragments(rows: List<Pair<String, String?>>, tilt: Double): List<TextFragment> = buildList {
        val height = 0.010
        var minY = 0.92
        for ((index, row) in rows.withIndex()) {
            val (name, price) = row
            val nameWidth = 0.014 * name.length
            val nameBox = ReceiptTextBox(0.08, minY, nameWidth, height)
            val nameSlope = if (nameWidth > 0.10) 0.0 else null
            if (price != null) {
                val progress = if (rows.size > 1) index.toDouble() / (rows.size - 1) else 0.0
                val radians = (2 + 2 * progress) * PI / 180
                val priceWidth = 0.014 * price.length
                val priceX = 0.91 - priceWidth
                val run = priceX + priceWidth / 2 - nameBox.midX
                val rise = tilt * (tan(radians) * run + 0.0015 * sin(progress * PI))
                val priceBox = ReceiptTextBox(priceX, nameBox.y + rise, priceWidth, height)
                val priceSlope = if (priceWidth > 0.10) 0.0 else null
                add(TextFragment(price, priceBox, priceSlope))
            }
            add(TextFragment(name, nameBox, nameSlope))
            if (index < fuelSlipPitches.size) minY -= fuelSlipPitches[index]
        }
    }.asReversed()
}
