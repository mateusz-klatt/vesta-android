package ie.klatt.vesta

import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Why recognized receipt text needs a closer look. */
internal enum class ReceiptOverlapReview(@StringRes val message: Int, @StringRes val additionalMessage: Int? = null) {
    /** A unique run of priced lines was dropped once at a photo seam. */
    TextAlignment(R.string.receipt_photos_overlap_estimated),

    /** No safe overlap was found, so every line of a seam was kept. */
    Uncertain(R.string.receipt_photos_overlap_uncertain),

    UnresolvedPrices(R.string.receipt_photos_unresolved_prices),
    TextAlignmentWithUnresolvedPrices(R.string.receipt_photos_overlap_estimated, UnresolvedPrices.message),
    UncertainWithUnresolvedPrices(R.string.receipt_photos_overlap_uncertain, UnresolvedPrices.message),
}

internal data class ReceiptPageText(val text: String, val needsReview: Boolean = false)

internal fun ReceiptLineOrdering.Ordering.toReceiptPageText(): ReceiptPageText =
    ReceiptPageText(lines.joinToString("\n", transform = TextFragment::text), needsReview)

/**
 * The merged, redacted text of a long receipt.
 *
 * @property trimmedSeams the 1-based number of the upper photo at each seam where repeated lines were removed.
 * @property unreadablePages the 0-based positions of photos that could not be read or had no text. When
 *   any photo is unreadable, nothing is merged: an incomplete receipt must not look complete.
 */
internal data class ReceiptPagesText(
    val text: String,
    val overlapReview: ReceiptOverlapReview?,
    val trimmedSeams: List<Int> = emptyList(),
    val unreadablePages: List<Int> = emptyList(),
)

/** Read each page before loading the next, then merge the photo seams and redact card data. */
internal suspend fun <T> recognizeReceiptPages(pages: List<T>, readPage: suspend (T) -> ReceiptPageText): ReceiptPagesText {
    val recognized = pages.map { page ->
        currentCoroutineContext().ensureActive()
        try {
            readPage(page)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ReceiptPageText("")
        }
    }
    currentCoroutineContext().ensureActive()
    val unreadable = recognized.indices.filter { recognized[it].text.isBlank() }
    if (unreadable.isNotEmpty()) return ReceiptPagesText("", null, unreadablePages = unreadable)
    val merger = ReceiptPageMerger()
    recognized.forEach { merger.add(it.text.lines()) }
    val merged = merger.result()
    val review = if (recognized.any(ReceiptPageText::needsReview)) {
        when (merged.overlapReview) {
            ReceiptOverlapReview.TextAlignment -> ReceiptOverlapReview.TextAlignmentWithUnresolvedPrices
            ReceiptOverlapReview.Uncertain -> ReceiptOverlapReview.UncertainWithUnresolvedPrices
            else -> ReceiptOverlapReview.UnresolvedPrices
        }
    } else {
        merged.overlapReview
    }
    return merged.copy(text = PANRedactor.redact(merged.text), overlapReview = review)
}

/**
 * Joins the recognised lines of consecutive photos, top to bottom. A seam drops
 * lines only when the end of one photo and the start of the next share a unique
 * run of at least [MIN_ALIGNED_LINES] priced lines that appears nowhere else in
 * either photo. Otherwise every line is kept and the result asks for review.
 */
internal class ReceiptPageMerger {
    private var previous: List<String> = emptyList()
    private var pending: List<String> = emptyList()
    private val completed = mutableListOf<String>()
    private var pageCount = 0
    private var review: ReceiptOverlapReview? = null
    private val trimmedSeams = mutableListOf<Int>()

    fun add(lines: List<String>) {
        val current = lines.filter(String::isNotBlank)
        if (pageCount > 0) {
            val overlap = alignedOverlap(previous, current)
            if (overlap == 0) {
                review = ReceiptOverlapReview.Uncertain
            } else {
                // Identical purchases at a seam cannot be told apart from the overlap, so say where lines went.
                trimmedSeams += pageCount
                if (review == null) review = ReceiptOverlapReview.TextAlignment
            }
            completed += pending
            pending = current.drop(overlap)
        } else {
            pending = current
        }
        previous = current
        pageCount++
    }

    fun result(): ReceiptPagesText =
        ReceiptPagesText((completed + pending).joinToString("\n"), review, trimmedSeams.toList())

    private companion object {
        const val MIN_ALIGNED_LINES = 3

        fun alignedOverlap(upper: List<String>, lower: List<String>): Int {
            val maximum = minOf(upper.size, lower.size)
            if (maximum < MIN_ALIGNED_LINES) return 0
            val first = upper.map(::normalizedLine)
            val second = lower.map(::normalizedLine)
            for (count in maximum downTo MIN_ALIGNED_LINES) {
                val run = second.subList(0, count)
                if (first.subList(first.size - count, first.size) != run || run.any { it.amount == null }) continue
                // The longest matching run decides. A shorter run cannot match as well:
                // that would repeat a line inside this run, which is already refused.
                return if (run.toSet().size != count || repeats(first, second, run)) 0 else count
            }
            return 0
        }

        private fun repeats(first: List<NormalizedLine>, second: List<NormalizedLine>, run: List<NormalizedLine>): Boolean {
            val count = run.size
            val inUpper = (0 until first.size - count).any { first.subList(it, it + count) == run }
            val inLower = (1 until second.size - count + 1).any { second.subList(it, it + count) == run }
            return inUpper || inLower
        }
    }
}

/** Case, spacing, minus sign and decimal comma differences do not stop two lines from matching. */
private data class NormalizedLine(val text: String, val amount: String?)

private const val UNICODE_MINUS = '\u2212'
private val whitespace = Regex("\\p{IsWhite_Space}+")
private val priceTail = Regex("(?:^|\\s)([+-]?[0-9]{1,9}[.,][0-9]{2})(?:\\s*PLN)?(?:\\s*[A-G])?$")

private fun normalizedLine(line: String): NormalizedLine {
    val normalized = line.uppercase().replace(UNICODE_MINUS, '-')
        .trim().split(whitespace).joinToString(" ")
    val price = priceTail.find(normalized)?.groups?.get(1) ?: return NormalizedLine(normalized, null)
    val canonical = price.value.replace(',', '.')
    return NormalizedLine(normalized.replaceRange(price.range, canonical), canonical)
}

/** Photos staged for one long receipt, in reading order. */
internal data class ReceiptPhotoOrder<T>(val photos: List<T> = emptyList()) {
    val remainingSlots: Int get() = MAX_PHOTOS - photos.size
    val isFull: Boolean get() = remainingSlots <= 0

    /** Appends new photos up to the cap. Duplicates are ignored; the rest are returned as [Added.rejected]. */
    fun adding(added: List<T>): Added<T> {
        val fresh = added.distinct().filterNot(photos::contains)
        val accepted = fresh.take(remainingSlots.coerceAtLeast(0))
        return Added(ReceiptPhotoOrder(photos + accepted), fresh.drop(accepted.size))
    }

    fun removing(photo: T): ReceiptPhotoOrder<T> = ReceiptPhotoOrder(photos - photo)

    fun moving(photo: T, offset: Int): ReceiptPhotoOrder<T> {
        val index = photos.indexOf(photo)
        val target = index + offset
        if (index < 0 || target !in photos.indices) return this
        val reordered = photos.toMutableList()
        reordered.add(target, reordered.removeAt(index))
        return ReceiptPhotoOrder(reordered)
    }

    data class Added<T>(val order: ReceiptPhotoOrder<T>, val rejected: List<T>)

    companion object {
        const val MAX_PHOTOS = 8
    }
}
