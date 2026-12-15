package ie.klatt.vesta

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptTextReaderTest {
    @Test
    fun readsEightyItemReceiptInNativeStrips() = runTest { assertReadsTiledReceipt(80) }

    @Test
    fun readsOneHundredSixtyItemReceiptInNativeStrips() = runTest { assertReadsTiledReceipt(160) }

    @Test
    fun retriesOnlyAfterAssessingAllStripsAndReturnsTheImprovedPass() = runTest {
        val calls = mutableListOf<Pair<ReceiptOCRStrip?, Boolean>>()
        val reading = readReceiptText(128, 385, { strip, retry ->
            calls += strip to retry
            val crop = checkNotNull(strip)
            listOf(
                Row(if (retry) "APPLES 2 * 1.99 3.98" else "APPLES 2 * 1.98 3.98", 40),
                Row("SUMA PLN 3.98", 350),
            ).mapNotNull { it.fragment(crop, 0.15, 0.5) }
        })
        val strips = ReceiptOCRStrip.plan(128, 385)
        assertEquals(strips.map { it to false } + strips.map { it to true }, calls)
        assertEquals("APPLES 2 * 1.99 3.98\nSUMA PLN 3.98", reading.ordering.toReceiptPageText().text)
    }

    @Test
    fun keepsPrimaryWhenRetryChangesThePrintedTotalOrFails() = runTest {
        val primary = listOf("APPLES 2 * 1.98 3.98", "SUMA PLN 3.98")
        for (alternate in listOf(listOf("APPLES 2 * 1.98 3.96", "SUMA PLN 3.96"), null)) {
            val reading = readReceiptText(400, 600, { strip, retry ->
                assertEquals(null, strip)
                if (!retry) fragments(primary) else fragments(alternate ?: throw IOException("Failed retry"))
            })
            assertEquals(primary.joinToString("\n"), reading.ordering.toReceiptPageText().text)
        }
    }

    @Test
    fun propagatesCancellationFromRetry() = runTest {
        val failure = runCatching {
            readReceiptText(400, 600, { _, retry ->
                if (retry) throw CancellationException("Cancelled retry")
                fragments(listOf("APPLES 2 * 1.98 3.98", "SUMA PLN 3.98"))
            })
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    private suspend fun assertReadsTiledReceipt(count: Int) {
        val products = listOf("APPLES", "BREAD", "YOGURT", "COFFEE", "ORANGES", "BUTTER", "BANANAS", "CHEESE")
        val width = 576
        val height = (count + 1) * 52
        val names = List(count) { products[it % products.size] }
        val prices = List(count) { "${it + 10}.95" }
        val expected = names.zip(prices) { name, price -> "$name $price" }
        val seen = mutableListOf<ReceiptOCRStrip>()
        val reading = readReceiptText(width, height, { strip, retry ->
            assertEquals(false, retry)
            val crop = checkNotNull(strip)
            assertTrue(crop.height <= width * 0.75)
            seen += crop
            names.indices.reversed().flatMap { index ->
                val center = (index + 1) * 52 - 15
                listOfNotNull(Row(prices[index], center).fragment(crop, 0.72, 0.23),
                    Row(names[index], center).fragment(crop, 0.05, 0.35))
            }
        })
        val lines = reading.ordering.lines.map(TextFragment::text)
        val indexes = lines.mapNotNull { expected.indexOf(it).takeIf { index -> index >= 0 } }
        assertEquals(ReceiptOCRStrip.plan(width, height), seen)
        assertTrue(indexes.toSet().size >= (count * 95 + 99) / 100)
        assertEquals(indexes.distinct().sorted(), indexes)
        assertEquals(expected, lines)
    }

    private fun fragments(text: List<String>) = text.mapIndexed { index, line ->
        TextFragment(line, ReceiptTextBox(0.1, 0.9 - index * 0.1, 0.5, 0.03))
    }

    private data class Row(val text: String, val center: Int) {
        fun fragment(crop: ReceiptOCRStrip, x: Double, width: Double): TextFragment? {
            val top = center - 12
            val bottom = center + 12
            if (top < crop.top || bottom > crop.bottom) return null
            return TextFragment(text, ReceiptTextBox(x, (crop.bottom - bottom).toDouble() / crop.height, width, 24.0 / crop.height))
        }
    }
}
