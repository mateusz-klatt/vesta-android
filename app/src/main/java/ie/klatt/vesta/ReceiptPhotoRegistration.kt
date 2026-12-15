package ie.klatt.vesta

import kotlin.math.abs

internal data class ReceiptPhotoPage(val reading: ReceiptReading, val preview: ReceiptPhotoPreview? = null) {
    val lines: List<TextFragment> get() = reading.ordering.lines
}

/** Maps the lower photo into the upper photo's normalized, bottom-left coordinates. */
internal class ReceiptPhotoRegistration private constructor(
    private val scaleX: Double, private val scaleY: Double, private val offsetX: Double, private val offsetY: Double,
) {
    private fun map(box: ReceiptTextBox) = ReceiptTextBox(
        offsetX + box.x * scaleX, offsetY + box.y * scaleY, box.width * scaleX, box.height * scaleY,
    )

    private val visible = pageBox.intersection(map(pageBox))

    data class Seam(
        val completed: List<String>, val pending: List<Int>, val consumedPrefixBottom: Double?,
        val keptUnmatchedRows: Boolean,
    )

    fun stitch(
        upper: List<TextFragment>, pendingUpper: List<Int>, lower: List<TextFragment>, consumedPrefixBottom: Double?,
    ): Seam? {
        val overlap = checkNotNull(visible)
        val mapped = lower.map { map(it.box) }
        val upperText = upper.map { normalizedLine(it.text) }
        val lowerText = lower.map { normalizedLine(it.text) }
        fun intersectsBand(box: ReceiptTextBox) = box.y < overlap.maxY && box.maxY > overlap.y
        val upperInOverlap = upper.indices.filter { intersectsBand(upper[it].box) }
        val lowerInOverlap = lower.indices.filter { intersectsBand(mapped[it]) }
        // A duplicate must have both the same text and an unambiguous corresponding box.
        val candidates = upperInOverlap.associateWith { first ->
            lowerInOverlap.filter { second ->
                upperText[first] == lowerText[second] && rowsOverlap(upper[first].box, mapped[second])
            }
        }
        val lowerCounts = candidates.values.flatten().groupingBy { it }.eachCount()
        val matches = candidates.mapNotNull { (first, choices) ->
            choices.singleOrNull()?.takeIf { lowerCounts[it] == 1 }?.let { first to it }
        }
        val matchedUpper = matches.map { it.first }.toSet()
        val matchedLower = matches.map { it.second }.toSet()
        val unmatchedUpper = upperInOverlap.any { it !in matchedUpper }
        val unmatchedLower = lowerInOverlap.filterNot(matchedLower::contains)
        if (consumedPrefixBottom != null && unmatchedLower.any { mapped[it].midY - consumedPrefixBottom > PRECISION }) {
            // An earlier seam emitted this part of the upper photo. Let the fallback retain the new row.
            return null
        }

        val keptUpper = pendingUpper.toMutableSet()
        val keptLower = lower.indices.toMutableSet()
        for ((first, second) in matches) {
            if (first in keptUpper && upper[first].box.midY < overlap.midY) keptUpper.remove(first)
            else keptLower.remove(second)
        }
        val remainingUpper = pendingUpper.filter(keptUpper::contains)
        val remainingLower = lower.indices.filter(keptLower::contains)
        val completed = mutableListOf<String>()
        var first = 0
        var second = 0
        // Interleave the overlap while preserving the ordered rows within each photo.
        while (first < remainingUpper.size && second < remainingLower.size) {
            val upperLine = upper[remainingUpper[first]]
            if (mapped[remainingLower[second]].midY - upperLine.box.midY <= PRECISION) {
                completed += upperLine.text
                first++
            } else {
                completed += lower[remainingLower[second++]].text
            }
        }
        completed += remainingUpper.drop(first).map { upper[it].text }
        val stillPending = remainingLower.drop(second)
        val pendingSet = stillPending.toSet()
        val settledBottom = lower.indices.filterNot(pendingSet::contains).minOfOrNull { lower[it].box.midY }
        return Seam(completed, stillPending, settledBottom, unmatchedUpper || unmatchedLower.isNotEmpty())
    }

    private fun agreement(upper: List<ReceiptTextBox>, lower: List<ReceiptTextBox>): Agreement? {
        val overlap = visible ?: return null
        // Crop-edge boxes may be clipped, so only use boxes fully inside the overlap as evidence.
        fun contains(box: ReceiptTextBox) = box.x >= overlap.x && box.maxX <= overlap.maxX &&
            box.y >= overlap.y && box.maxY <= overlap.maxY
        val upperBoxes = upper.filter(::contains)
        val lowerBoxes = lower.map(::map).filter(::contains)
        val matches = uniqueReceiptBoxMatches(upperBoxes.flatMapIndexed { first, upperBox ->
            lowerBoxes.mapIndexedNotNull { second, lowerBox ->
                ReceiptOCRStrip.overlapScore(upperBox, lowerBox)?.let { ReceiptBoxMatch(first, second, it) }
            }
        })
        val heights = matches.map { match ->
            val a = upperBoxes[match.upper].height
            val b = lowerBoxes[match.lower].height
            minOf(a, b) / maxOf(a, b)
        }
        val relativeHeight = median(heights) ?: return null
        val sampleCount = maxOf(upperBoxes.size, lowerBoxes.size)
        return Agreement(matches.sumOf { it.score } / sampleCount, matches.size, sampleCount, relativeHeight)
    }

    private fun hasSimilarNeighbor(upper: List<TextFragment>, lower: List<ReceiptTextBox>, score: Double): Boolean {
        val pitch = receiptRowPitch(upper) ?: return true
        val upperBoxes = upper.map(TextFragment::box)
        return listOf(-3, -2, -1, 1, 2, 3).any { step ->
            // An alternative outside the allowed overlap can still explain the geometry.
            val neighbor = ReceiptPhotoRegistration(scaleX, scaleY, offsetX, offsetY + step * pitch)
            val agreement = neighbor.agreement(upperBoxes, lower)
            agreement != null && agreement.matches >= 2 && agreement.score >= score - 0.04
        }
    }

    private data class Agreement(val score: Double, val matches: Int, val samples: Int, val relativeHeight: Double) {
        val supportsRegistration: Boolean get() = matches >= 3 && matches * 10 >= samples * 7 && relativeHeight >= 0.85
    }

    companion object {
        private const val PRECISION = 1e-12
        private val pageBox = ReceiptTextBox(0.0, 0.0, 1.0, 1.0)

        suspend fun between(
            upper: ReceiptPhotoPage, lower: ReceiptPhotoPage, translator: ReceiptPhotoTranslator,
        ): ReceiptPhotoRegistration? {
            val first = upper.preview ?: return null
            val second = lower.preview ?: return null
            if (upper.lines.size < 3 || lower.lines.size < 3) return null
            val grid = first.commonGrid(second)
            val shift = translator.translate(grid) ?: return null
            val (width, height) = grid.upper.size
            val (lowerWidth, lowerHeight) = grid.lower.size
            if (!shift.x.isFinite() || !shift.down.isFinite() || shift.down <= 0 || shift.down + lowerHeight <= height ||
                abs(shift.x) > 0.15 * minOf(width, lowerWidth)
            ) return null
            val registration = ReceiptPhotoRegistration(
                lowerWidth.toDouble() / width, lowerHeight.toDouble() / height,
                shift.x / width, (height - shift.down - lowerHeight) / height,
            )
            val overlap = registration.visible?.height ?: return null
            if (overlap !in 0.1..0.6 || overlap / registration.scaleY !in 0.1..0.6) return null
            val lowerLines = lower.lines.map(TextFragment::box)
            val rows = registration.agreement(upper.lines.map(TextFragment::box), lowerLines) ?: return null
            if (!rows.supportsRegistration) return null
            val fragments = registration.agreement(finiteBoxes(upper), finiteBoxes(lower)) ?: return null
            if (!fragments.supportsRegistration || registration.hasSimilarNeighbor(upper.lines, lowerLines, rows.score)) {
                return null
            }
            return registration
        }

        private fun finiteBoxes(page: ReceiptPhotoPage) = page.reading.fragments
            .filter(TextFragment::hasFiniteBox).map(TextFragment::box)

        private fun rowsOverlap(first: ReceiptTextBox, second: ReceiptTextBox): Boolean {
            val shared = first.intersection(second) ?: return false
            return shared.width >= 0.6 * minOf(first.width, second.width) &&
                shared.height >= 0.55 * maxOf(first.height, second.height)
        }
    }
}

internal fun receiptRowPitch(lines: List<TextFragment>): Double? {
    val boxes = lines.map(TextFragment::box).filter { it.height > 0 }
    val lineHeight = median(boxes.map(ReceiptTextBox::height)) ?: return null
    val centers = boxes.map(ReceiptTextBox::midY).sortedDescending()
    var last = centers.first()
    val gaps = mutableListOf<Double>()
    for (center in centers.drop(1)) {
        val gap = last - center
        if (gap < lineHeight * 0.9) continue
        gaps += gap
        last = center
    }
    return median(gaps)
}

private fun median(values: List<Double>): Double? = values.sorted().getOrNull(values.size / 2)
