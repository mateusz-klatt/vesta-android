package ie.klatt.vesta

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class ReceiptImageSize(val width: Int, val height: Int) {
    fun scaled(scale: Double) = ReceiptImageSize(
        (width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1),
    )
}

/** Grayscale content, placed at the top left of the registration grid. */
internal class ReceiptGrayImage(val size: ReceiptImageSize, private val pixels: ByteArray) {
    fun pixel(x: Int, y: Int): Int = pixels[y * size.width + x].toInt() and 0xff

    fun resized(target: ReceiptImageSize): ReceiptGrayImage {
        if (target == size) return this
        val result = ByteArray(target.width * target.height)
        for (y in 0 until target.height) {
            val sourceY = ((y + 0.5) * size.height / target.height - 0.5).coerceIn(0.0, size.height - 1.0)
            val top = sourceY.toInt()
            val bottom = minOf(top + 1, size.height - 1)
            val dy = sourceY - top
            for (x in 0 until target.width) {
                val sourceX = ((x + 0.5) * size.width / target.width - 0.5).coerceIn(0.0, size.width - 1.0)
                val left = sourceX.toInt()
                val right = minOf(left + 1, size.width - 1)
                val dx = sourceX - left
                val upper = pixel(left, top) * (1 - dx) + pixel(right, top) * dx
                val lower = pixel(left, bottom) * (1 - dx) + pixel(right, bottom) * dx
                result[y * target.width + x] = (upper * (1 - dy) + lower * dy).roundToInt().toByte()
            }
        }
        return ReceiptGrayImage(target, result)
    }
}

internal class ReceiptPhotoPreview(
    private val sourceSize: ReceiptImageSize,
    private val image: ReceiptGrayImage,
    private val scale: Double = scaleFor(sourceSize),
) {
    fun commonGrid(other: ReceiptPhotoPreview): ReceiptPhotoGrid {
        val scale = minOf(scale, other.scale)
        return ReceiptPhotoGrid(image.resized(sourceSize.scaled(scale)), other.image.resized(other.sourceSize.scaled(scale)))
    }

    companion object {
        fun scaleFor(size: ReceiptImageSize, maxScale: Double = 1.0): Double =
            minOf(maxScale, 640.0 / size.width, 1600.0 / size.height)
    }
}

internal data class ReceiptPhotoGrid(val upper: ReceiptGrayImage, val lower: ReceiptGrayImage) {
    // Padding is implicit. Scoring only the content avoids matching two blank margins.
    val size = ReceiptImageSize(maxOf(upper.size.width, lower.size.width), maxOf(upper.size.height, lower.size.height))
}

/** Horizontal and downward offsets of the lower photo on the common top-left grid. */
internal data class ReceiptPhotoShift(val x: Double, val down: Double)

internal fun interface ReceiptPhotoTranslator {
    suspend fun translate(grid: ReceiptPhotoGrid): ReceiptPhotoShift?
}

/** Finds a translation by matching intensities in the overlapping part of the previews. */
internal object ReceiptPreviewTranslation : ReceiptPhotoTranslator {
    override suspend fun translate(grid: ReceiptPhotoGrid): ReceiptPhotoShift? = withContext(Dispatchers.Default) {
        val (upper, lower) = grid
        val upperRows = rowProfile(upper)
        val lowerRows = rowProfile(lower)
        val upperHeight = upper.size.height
        val lowerHeight = lower.size.height
        val shortWidth = minOf(upper.size.width, lower.size.width)
        val minDown = maxOf(1, upperHeight - floor(0.6 * minOf(upperHeight, lowerHeight)).toInt())
        val maxDown = upperHeight - ceil(0.1 * maxOf(upperHeight, lowerHeight)).toInt()
        val profileScores = (minDown..maxDown).map { down ->
            val correlation = Correlation()
            for (y in down until upperHeight) correlation.add(upperRows[y], lowerRows[y - down])
            Candidate(0, down, correlation.score())
        }
        // Rank distinct vertical peaks before comparing pixels across both axes.
        val peaks = profileScores.filterIndexed { index, candidate ->
            candidate.score > 0 && candidate.score >= (profileScores.getOrNull(index - 1)?.score ?: 0.0) &&
                candidate.score > (profileScores.getOrNull(index + 1)?.score ?: 0.0)
        }.sortedByDescending { it.score }.take(12)
        val maxX = (0.15 * shortWidth).toInt()
        val step = if (shortWidth >= 200) 4 else 2
        val horizontal = ((-maxX..maxX step step).toList() + listOf(0, maxX)).distinct()
        val results = peaks.map { peak ->
            currentCoroutineContext().ensureActive()
            val coarse = horizontal.maxBy { x -> pixelScore(grid, x, peak.down, step = 5) }
            var best = Candidate(coarse, peak.down, pixelScore(grid, coarse, peak.down, step = 3))
            for (down in maxOf(minDown, peak.down - 2)..minOf(maxDown, peak.down + 2)) {
                for (x in maxOf(-maxX, coarse - step)..minOf(maxX, coarse + step)) {
                    val score = pixelScore(grid, x, down, step = 3)
                    if (score > best.score) best = Candidate(x, down, score)
                }
            }
            best
        }
        val best = results.maxByOrNull { it.score } ?: return@withContext null
        if (best.score < 0.65 || results.any { abs(it.down - best.down) > 4 && it.score >= best.score - 0.04 }) {
            return@withContext null
        }
        ReceiptPhotoShift(best.x.toDouble(), best.down.toDouble())
    }

    private data class Candidate(val x: Int, val down: Int, val score: Double)

    private fun rowProfile(image: ReceiptGrayImage): DoubleArray = DoubleArray(image.size.height) { y ->
        var total = 0
        for (x in 0 until image.size.width step 2) total += image.pixel(x, y)
        total.toDouble()
    }

    private fun pixelScore(grid: ReceiptPhotoGrid, x: Int, down: Int, step: Int): Double {
        val (upper, lower) = grid
        val left = maxOf(0, x)
        val right = minOf(upper.size.width, x + lower.size.width)
        val correlation = Correlation()
        for (row in down until upper.size.height step step) {
            for (column in left until right step step) {
                correlation.add(upper.pixel(column, row).toDouble(), lower.pixel(column - x, row - down).toDouble())
            }
        }
        return correlation.score()
    }

    private class Correlation {
        private var samples = 0
        private var sumA = 0.0
        private var sumB = 0.0
        private var squaresA = 0.0
        private var squaresB = 0.0
        private var products = 0.0

        fun add(a: Double, b: Double) {
            samples++
            sumA += a
            sumB += b
            squaresA += a * a
            squaresB += b * b
            products += a * b
        }

        fun score(): Double {
            val varianceA = samples * squaresA - sumA * sumA
            val varianceB = samples * squaresB - sumB * sumB
            if (varianceA <= 0 || varianceB <= 0) return 0.0
            return (samples * products - sumA * sumB) / sqrt(varianceA * varianceB)
        }
    }
}
