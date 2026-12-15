package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tan

class ReceiptCurvedRowTest {
    @Test
    fun testCurvedFuelReceiptPairsNamesWithAmounts() = assertFuelRows(1.0)

    @Test
    fun testCurvedFuelReceiptPairsNamesWithAmountsOnOppositeTilt() = assertFuelRows(-1.0)

    @Test
    fun testStraightFuelReceiptKeepsTheSameRows() = assertFuelRows(0.0)

    private fun assertFuelRows(tilt: Double) {
        val fragments = fuelSlip.flatMapIndexed { index, (label, price) ->
            val left = ReceiptTextBox(0.08, 0.89 - index * 0.035, 0.014 * label.length, 0.014)
            val name = TextFragment(label, left)
            if (price == null) return@flatMapIndexed listOf(name)

            val progress = index.toDouble() / (fuelSlip.size - 1)
            val radians = (2 + 2 * progress) * PI / 180
            val priceWidth = price.length * 0.014
            val priceX = 0.91 - priceWidth
            val run = priceX + priceWidth / 2 - left.midX
            val rise = tilt * (tan(radians) * run + 0.0015 * sin(progress * PI))
            val right = ReceiptTextBox(priceX, left.y + rise, priceWidth, left.height)
            listOf(TextFragment(price, right), name)
        }
        assertEquals(pairedReceiptRows(fuelSlip), ReceiptLineOrdering.lines(fragments.asReversed()))
    }
}
