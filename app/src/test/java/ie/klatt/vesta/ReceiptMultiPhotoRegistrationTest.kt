package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiptMultiPhotoRegistrationTest {
    @Test
    fun registersThreeOverlappingPhotosAndKeepsBothDrinks() = runTest {
        val drink = "DRINK 9.95"
        val rows = sampleRows(40).toMutableList().apply {
            this[13] = drink
            this[14] = drink
        }
        val result = recognizeFixtureCrops(rows, listOf(0, 12, 24))
        assertEquals(rows, result.text.lines())
        assertNull(result.overlapReview)
    }

    @Test
    fun translationFailureUsesTextAlignment() = runTest {
        val rows = sampleRows(16)
        val fragments = listOf(geometricRows(rows, 0, 10), geometricRows(rows, 6, 16))

        val result = readFragments(fragments) { error("Fixture translator failure") }

        assertEquals(rows, result.text.lines())
        assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
        assertEquals(listOf(1), result.trimmedSeams)
    }

    @Test
    fun translationCancellationPropagates() = runTest {
        val rows = sampleRows(16)
        val fragments = listOf(geometricRows(rows, 0, 10), geometricRows(rows, 6, 16))
        val cancelled = CancellationException("Fixture translator cancelled")

        val failure = runCatching { readFragments(fragments) { throw cancelled } }.exceptionOrNull()

        assertEquals(cancelled, failure)
    }

    @Test
    fun impossibleTranslationsUseTextAlignment() = runTest {
        val rows = sampleRows(16)
        val fragments = listOf(geometricRows(rows, 0, 10), geometricRows(rows, 6, 16))
        val shifts = listOf(
            ReceiptPhotoShift(Double.NaN, 600.0),
            ReceiptPhotoShift(0.0, Double.POSITIVE_INFINITY),
            ReceiptPhotoShift(0.0, -600.0),
            ReceiptPhotoShift(46.0, 600.0),
        )

        for (shift in shifts) {
            val result = readFragments(fragments) { shift }

            assertEquals(rows, result.text.lines())
            assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
            assertEquals(listOf(1), result.trimmedSeams)
        }
    }

    @Test
    fun registeredSeamPreservesRowMissedByItsOwningPhoto() = runTest {
        val rows = sampleRows(26).toMutableList().apply { this[15] = "OATS 35.95" }
        val result = recognizeFixtureCrops(rows, listOf(0, 10), skipSecondPageRow = 5)
        assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
        assertEquals(rows, result.text.lines())
    }

    @Test
    fun periodicAliasesOutsideEitherOverlapLimitAreEvaluated() = runTest {
        val cases = listOf(Alias(0.61, 0.06, -1, 10), Alias(0.08, 0.04, 1, 3))
        for ((overlap, pitch, offset, count) in cases) {
            val upper = List(count) { index ->
                fragment("FIRST $index", y = 0.02 + index * pitch, x = 0.1 + index * 0.04, width = 0.18, height = 0.02)
            }
            val lower = upper.map {
                TextFragment(it.text.replace("FIRST", "SECOND"), it.box.copy(y = it.box.y + 1 - overlap))
            }.filter { it.box.maxY <= 1 } + if (overlap < 0.1) {
                listOf(fragment("SECOND EXTRA", y = 0.90, x = 0.06, width = 0.18, height = 0.02))
            } else {
                emptyList()
            }
            var calls = 0
            val result = readFragments(listOf(upper, lower), translator = {
                calls++
                ReceiptPhotoShift(0.0, (1 - overlap - offset * pitch) * 1000)
            })
            assertEquals(1, calls)
            assertEquals(upper.sortedByDescending { it.box.midY }.map(TextFragment::text) +
                lower.sortedByDescending { it.box.midY }.map(TextFragment::text), result.text.lines())
            assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
        }
    }

    @Test
    fun pitchUsesWholeRowGapsWhenNameAndPriceSplit() {
        val lines = listOf(0.8, 0.74, 0.68, 0.62).flatMap { y ->
            listOf(fragment("NAME", y, height = 0.03), fragment("PRICE", y - 0.02, height = 0.03))
        }
        assertEquals(0.06, checkNotNull(receiptRowPitch(lines)), 0.0001)
    }

    @Test
    fun pitchIncludesGapsBetweenSlightlyOverlappingRows() {
        val lines = listOf(0.8, 0.76, 0.72, 0.68).map { fragment("ITEM", it, height = 0.042) }
        assertEquals(0.04, checkNotNull(receiptRowPitch(lines)), 0.0001)
    }

    @Test
    fun registeredSeamKeepsDifferentTextWithTheSameBoxInOrder() = runTest {
        val rows = sampleRows(16)
        val upper = geometricRows(rows, 0, 10)
        val lower = geometricRows(rows, 6, 16).toMutableList()
        lower[2] = lower[2].copy(text = "DIFFERENT PURCHASE 4.99")
        val result = readFragments(listOf(upper, lower)) { ReceiptPhotoShift(0.0, 600.0) }
        assertEquals(rows.toMutableList().apply { add(9, lower[2].text) }, result.text.lines())
        assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
    }

    @Test
    fun unequalHeightPreviewsUseOneGridAndKeepTheExactRows() = runTest {
        val rows = sampleRows(19)
        val upper = geometricRows(rows, 0, 10)
        val lower = geometricRows(rows, 6, 19, pageHeight = 1300)
        val result = readFragments(listOf(upper, lower), heights = listOf(1000, 1300)) { grid ->
            assertEquals(ReceiptImageSize(300, 1300), grid.size)
            assertEquals(ReceiptImageSize(300, 1000), grid.upper.size)
            assertEquals(grid.size, grid.lower.size)
            ReceiptPhotoShift(0.0, 600.0)
        }
        assertEquals(rows, result.text.lines())
        assertNull(result.overlapReview)
    }

    @Test
    fun closerPhotoRefusesRegistrationAndUsesTextReview() = runTest {
        val rows = sampleRows(16)
        val upper = geometricRows(rows, 0, 10)
        val lower = geometricRows(rows, 6, 16).map { row ->
            val box = row.box
            row.copy(box = box.copy(y = box.y - box.height * 0.15, height = box.height * 1.30))
        }
        var calls = 0
        val result = readFragments(listOf(upper, lower)) {
            calls++
            ReceiptPhotoShift(0.0, 600.0)
        }
        assertEquals(1, calls)
        assertEquals(rows, result.text.lines())
        assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
    }

    @Test
    fun stripPriceReviewCanAccompanyAnUncertainSeam() = runTest {
        val misplaced = TextFragment("PRICE", ReceiptTextBox(Double.NaN, 0.0, 0.0, 0.0))
        val reading = readReceiptText(300, 1000, { strip, _ ->
            if (checkNotNull(strip).top == 0) listOf(misplaced) else emptyList()
        })
        val pages = listOf(ReceiptPhotoPage(reading), fixturePhoto(listOf(fragment("TOTAL", 0.5, height = 0.04)), 300, 1000))
        val result = recognizeReceiptPhotos(pages) { it }
        assertEquals(listOf("PRICE", "TOTAL"), result.text.lines())
        assertEquals(ReceiptOverlapReview.UncertainWithUnresolvedPrices, result.overlapReview)
    }

    @Test
    fun priceReviewSurvivesARegisteredSeam() = runTest {
        val rows = sampleRows(16)
        val misplaced = TextFragment("PRICE", ReceiptTextBox(Double.NaN, 0.0, 0.0, 0.0))
        val upper = geometricRows(rows, 0, 10)
        val lower = geometricRows(rows, 6, 16) + misplaced

        val result = readFragments(listOf(upper, lower)) { ReceiptPhotoShift(0.0, 600.0) }

        assertEquals(rows + misplaced.text, result.text.lines())
        assertEquals(ReceiptOverlapReview.UnresolvedPrices, result.overlapReview)
    }

    private suspend fun recognizeFixtureCrops(
        rows: List<String>, starts: List<Int>, skipSecondPageRow: Int? = null,
    ): ReceiptPagesText = recognizeReceiptPhotos(starts.indices.toList()) { page ->
        val width = 576
        val height = 16 * 52
        val cropped = rows.subList(starts[page], starts[page] + 16)
        val pixels = ByteArray(width * height) { 0xff.toByte() }
        val fragments = cropped.mapIndexed { index, row ->
            val name = row.substringBeforeLast(' ')
            val price = row.substringAfterLast(' ')
            val top = index * 52 + 13
            ink(pixels, width, name, 28, top)
            ink(pixels, width, price, width - 28 - 21 * price.length, top)
            fragment(row, y = 1 - (top + 13.0) / height, x = 28.0 / width,
                width = name.length * 21.0 / width, height = 26.0 / height)
        }.filterIndexed { index, _ -> page != 1 || index != skipSecondPageRow }
        fixturePhoto(fragments, width, height, pixels)
    }

    // Draw the two text columns as distinct synthetic pixel patterns for the preview matcher.
    private fun ink(pixels: ByteArray, width: Int, text: String, x: Int, y: Int) {
        for ((index, char) in text.withIndex()) {
            if (char == ' ') continue
            for (dy in 0 until 26) {
                for (dx in 0 until 16) {
                    if (char.code and (1 shl ((dx / 4 + dy / 6) % 7)) != 0) {
                        pixels[(y + dy) * width + x + index * 21 + dx] = 0
                    }
                }
            }
        }
    }

    private suspend fun readFragments(
        fragments: List<List<TextFragment>>, heights: List<Int> = listOf(1000, 1000), translator: ReceiptPhotoTranslator,
    ) = recognizeReceiptPhotos(fragments.indices.toList(), translator) { index ->
        fixturePhoto(fragments[index], 300, heights[index])
    }

    private fun geometricRows(rows: List<String>, start: Int, end: Int, pageHeight: Int = 1000) =
        rows.subList(start, end).mapIndexed { index, row ->
            fragment(row, 1 - (index * 100 + 50.0) / pageHeight, 0.1 + ((start + index) % 4) * 0.09,
                width = 0.15, height = 25.0 / pageHeight)
        }

    private fun fragment(text: String, y: Double, x: Double = 0.1, width: Double = 0.2, height: Double) =
        TextFragment(text, ReceiptTextBox(x, y - height / 2, width, height))

    private data class Alias(val overlap: Double, val pitch: Double, val offset: Int, val count: Int)
}

internal fun sampleRows(count: Int): List<String> {
    val names = listOf("APPLES", "HAM", "WATERMELON", "MILK", "OAT BISCUITS", "BREAD", "BUTTER", "RICE", "COFFEE")
    return List(count) { "${names[it % names.size]} ${it + 20}.95" }
}

internal fun fixturePhoto(fragments: List<TextFragment>, width: Int, height: Int, pixels: ByteArray? = null): ReceiptPhotoPage {
    val size = ReceiptImageSize(width, height)
    val preview = ReceiptPhotoPreview(size, ReceiptGrayImage(size, pixels ?: ByteArray(width * height)))
    val ordering = ReceiptLineOrdering.ordering(fragments, height.toDouble() / width)
    return ReceiptPhotoPage(ReceiptReading(fragments, ordering), preview)
}
