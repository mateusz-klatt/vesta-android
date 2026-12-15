package ie.klatt.vesta

import kotlin.math.abs

/** A horizontal crop and its owned rows, both measured from the top in source pixels. */
internal data class ReceiptOCRStrip(val top: Int, val bottom: Int, val ownedTop: Double, val ownedBottom: Double) {
    val height: Int get() = bottom - top

    fun map(fragment: TextFragment, imageHeight: Int): TextFragment {
        if (!fragment.hasFiniteBox) return fragment
        val scale = height.toDouble() / imageHeight
        val offset = (imageHeight - bottom).toDouble() / imageHeight
        val box = fragment.box
        return fragment.copy(
            box = box.copy(y = offset + box.y * scale, height = box.height * scale),
            rowSlope = fragment.rowSlope?.times(scale),
        )
    }

    companion object {
        private const val TILING_ASPECT_RATIO = 3.0
        private const val MAX_STRIP_ASPECT_RATIO = 0.75
        // The same cut expressed in two crop coordinate systems can round differently.
        private const val COORDINATE_PRECISION = 1e-12

        fun plan(width: Int, height: Int): List<ReceiptOCRStrip> {
            if (!shouldTile(width, height)) return emptyList()
            val maxHeight = (width * MAX_STRIP_ASPECT_RATIO).toInt().coerceAtLeast(1)
            val overlap = maxHeight / 4
            val halfOverlap = overlap / 2.0
            val count = (height - overlap - 1) / (maxHeight - overlap) + 1
            // Share the leftover rows across the strips, including the last one.
            val rowsWithOverlap = height.toLong() + (count - 1L) * overlap
            val stripHeight = (rowsWithOverlap / count).toInt()
            val extraRows = (rowsWithOverlap % count).toInt()
            return List(count) { index ->
                val top = index * (stripHeight - overlap) + minOf(index, extraRows)
                val bottom = top + stripHeight + if (index < extraRows) 1 else 0
                ReceiptOCRStrip(
                    top, bottom,
                    if (index == 0) 0.0 else top + halfOverlap,
                    if (index == count - 1) height.toDouble() else bottom - halfOverlap,
                )
            }
        }

        fun shouldTile(width: Int, height: Int): Boolean = width > 0 && height.toDouble() / width > TILING_ASPECT_RATIO

        fun orderingScale(aspectRatio: Double): Double =
            if (aspectRatio > TILING_ASPECT_RATIO) MAX_STRIP_ASPECT_RATIO / aspectRatio else 1.0

        /** Observations are already in full-image coordinates. */
        fun merge(
            observations: List<List<TextFragment>>, strips: List<ReceiptOCRStrip>, imageHeight: Int,
        ): List<TextFragment> {
            require(observations.size == strips.size)
            val fragments = observations.map { strip -> strip.filter(TextFragment::hasFiniteBox) }
            fun normalizedY(row: Double) = (imageHeight - row) / imageHeight
            val heights = fragments.flatten().map { it.box.height }.filter { it > 0 }.sorted()
            val halfLine = (heights.getOrNull(heights.size / 2) ?: 0.0) / 2
            val keep = strips.zip(fragments) { strip, samples ->
                val top = normalizedY(strip.ownedTop)
                val bottom = normalizedY(strip.ownedBottom)
                BooleanArray(samples.size) { index ->
                    val center = samples[index].box.midY
                    center <= top + COORDINATE_PRECISION && center > bottom + COORDINATE_PRECISION
                }
            }
            for (upper in 0 until strips.lastIndex) {
                val lower = upper + 1
                val cut = normalizedY(strips[upper].ownedBottom)
                val halfOverlap = (strips[upper].bottom - strips[lower].top) / (2.0 * imageHeight)
                resolveSeam(fragments[upper], fragments[lower], cut, halfOverlap, halfLine, keep[upper], keep[lower])
            }
            return fragments.zip(keep).flatMap { (samples, owned) -> samples.filterIndexed { index, _ -> owned[index] } } +
                observations.flatten().filterNot(TextFragment::hasFiniteBox)
        }

        private data class Candidate(val index: Int, val distance: Double)

        private fun resolveSeam(
            upper: List<TextFragment>, lower: List<TextFragment>, cut: Double, halfOverlap: Double,
            halfLine: Double, keepUpper: BooleanArray, keepLower: BooleanArray,
        ) {
            val halfBand = minOf(halfLine, halfOverlap)
            if (halfBand <= 0) return
            fun candidates(fragments: List<TextFragment>) = fragments.mapIndexedNotNull { index, fragment ->
                val distance = abs(fragment.box.midY - cut)
                val reach = minOf(halfOverlap, halfBand + fragment.box.height / 2)
                Candidate(index, distance).takeIf { distance <= reach + COORDINATE_PRECISION }
            }
            val upperCandidates = candidates(upper)
            val lowerCandidates = candidates(lower)
            val nearCut = halfBand + COORDINATE_PRECISION
            // Keep a lone reading near the cut even when the other strip owns its center.
            upperCandidates.filter { it.distance <= nearCut }.forEach { keepUpper[it.index] = true }
            lowerCandidates.filter { it.distance <= nearCut }.forEach { keepLower[it.index] = true }
            val matches = upperCandidates.flatMap { first ->
                lowerCandidates.mapNotNull { second ->
                    if (minOf(first.distance, second.distance) > nearCut) return@mapNotNull null
                    overlapScore(upper[first.index].box, lower[second.index].box)?.let {
                        ReceiptBoxMatch(first.index, second.index, it)
                    }
                }
            }
            for (match in uniqueReceiptBoxMatches(matches)) {
                val upperY = upper[match.upper].box.midY
                val lowerY = lower[match.lower].box.midY
                val difference = abs(upperY - cut) - abs(lowerY - cut)
                // Prefer the less clipped reading. Same-side ties above the cut belong to the upper strip.
                val preferUpper = difference > COORDINATE_PRECISION ||
                    (abs(difference) <= COORDINATE_PRECISION && minOf(upperY, lowerY) > cut + COORDINATE_PRECISION)
                keepUpper[match.upper] = preferUpper
                keepLower[match.lower] = !preferUpper
            }
        }

        fun overlapScore(upper: ReceiptTextBox, lower: ReceiptTextBox): Double? {
            val shared = upper.intersection(lower) ?: return null
            val horizontal = shared.width / maxOf(upper.width, lower.width)
            val vertical = shared.height / maxOf(upper.height, lower.height)
            return (horizontal * vertical).takeIf { horizontal >= 0.6 && vertical >= 0.55 }
        }
    }
}

internal fun ReceiptTextBox.intersection(other: ReceiptTextBox): ReceiptTextBox? {
    val left = maxOf(x, other.x)
    val bottom = maxOf(y, other.y)
    val width = minOf(maxX, other.maxX) - left
    val height = minOf(maxY, other.maxY) - bottom
    return if (width > 0 && height > 0) ReceiptTextBox(left, bottom, width, height) else null
}

internal data class ReceiptBoxMatch(val upper: Int, val lower: Int, val score: Double)

internal fun uniqueReceiptBoxMatches(matches: List<ReceiptBoxMatch>): List<ReceiptBoxMatch> {
    val upper = mutableSetOf<Int>()
    val lower = mutableSetOf<Int>()
    return matches.sortedByDescending { it.score }.filter { match ->
        if (match.upper in upper || match.lower in lower) return@filter false
        upper += match.upper
        lower += match.lower
        true
    }
}
