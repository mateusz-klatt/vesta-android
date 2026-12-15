package ie.klatt.vesta

import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Why recognized receipt text needs a closer look. */
internal enum class ReceiptOverlapReview(@StringRes val message: Int, @StringRes val additionalMessage: Int? = null) {
    /** A unique run of priced lines was dropped once at a photo seam. */
    TextAlignment(R.string.receipt_photos_overlap_estimated),

    /** The overlap was inconclusive or contained rows with no corresponding reading. */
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
 * @property trimmedSeams the 1-based number of the upper photo at each seam trimmed using text alone.
 * @property unreadablePages the 0-based positions of photos that could not be read or had no text. When
 *   any photo is unreadable, nothing is merged: an incomplete receipt must not look complete.
 */
internal data class ReceiptPagesText(
    val text: String,
    val overlapReview: ReceiptOverlapReview?,
    val trimmedSeams: List<Int> = emptyList(),
    val unreadablePages: List<Int> = emptyList(),
)

/** Text-only callers use the same seam decisions when a preview is unavailable. */
internal suspend fun <T> recognizeReceiptPages(pages: List<T>, readPage: suspend (T) -> ReceiptPageText): ReceiptPagesText =
    recognizeReceiptPhotos(pages) { page ->
        val reading = readPage(page)
        textOnlyPage(reading.text.lines(), reading.needsReview)
    }

/** Read one photo at a time and retain only the last photo's preview and geometry. */
internal suspend fun <T> recognizeReceiptPhotos(
    pages: List<T>, translator: ReceiptPhotoTranslator = ReceiptPreviewTranslation, readPage: suspend (T) -> ReceiptPhotoPage,
): ReceiptPagesText {
    val unreadable = mutableListOf<Int>()
    val merger = ReceiptPageMerger()
    for ((index, page) in pages.withIndex()) {
        currentCoroutineContext().ensureActive()
        val current = try {
            readPage(page)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (current == null || current.lines.all { it.text.isBlank() }) unreadable += index
        if (current != null && unreadable.isEmpty()) merger.add(current, translator)
    }
    currentCoroutineContext().ensureActive()
    if (unreadable.isNotEmpty()) return ReceiptPagesText("", null, unreadablePages = unreadable)
    val merged = merger.result()
    return merged.copy(text = PANRedactor.redact(merged.text))
}

internal class ReceiptPageMerger {
    private var previous: ReceiptPhotoPage? = null
    private var pending = emptyList<Int>()
    private val completed = mutableListOf<String>()
    private var consumedPrefixBottom: Double? = null
    private var pageCount = 0
    private var review: ReceiptOverlapReview? = null
    private var needsPriceReview = false
    private val trimmedSeams = mutableListOf<Int>()

    fun add(lines: List<String>) = add(textOnlyPage(lines), registration = null)

    suspend fun add(current: ReceiptPhotoPage, translator: ReceiptPhotoTranslator) {
        val registration = try {
            previous?.let { ReceiptPhotoRegistration.between(it, current, translator) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        add(current, registration)
    }

    private fun add(current: ReceiptPhotoPage, registration: ReceiptPhotoRegistration?) {
        val last = previous
        if (last == null) {
            pending = current.lines.indices.toList()
        } else {
            val seam = registration?.stitch(last.lines, pending, current.lines, consumedPrefixBottom)
            if (seam != null) {
                completed += seam.completed
                pending = seam.pending
                consumedPrefixBottom = seam.consumedPrefixBottom
                if (seam.keptUnmatchedRows) review = ReceiptOverlapReview.Uncertain
            } else {
                // Compare both complete readings, including rows already emitted at an earlier seam.
                val overlap = alignedOverlap(last.lines, current.lines)
                if (overlap == 0) {
                    review = ReceiptOverlapReview.Uncertain
                } else {
                    trimmedSeams += pageCount
                    if (review == null) review = ReceiptOverlapReview.TextAlignment
                }
                completed += pending.map { last.lines[it].text }
                pending = current.lines.indices.drop(overlap)
                consumedPrefixBottom = current.lines.take(overlap).minOfOrNull { it.box.midY }
            }
        }
        previous = current
        needsPriceReview = needsPriceReview || current.reading.ordering.needsReview
        pageCount++
    }

    fun result(): ReceiptPagesText {
        val last = previous?.lines.orEmpty()
        val text = (completed + pending.map { last[it].text }).joinToString("\n")
        val combinedReview = if (needsPriceReview) {
            when (review) {
                ReceiptOverlapReview.TextAlignment -> ReceiptOverlapReview.TextAlignmentWithUnresolvedPrices
                ReceiptOverlapReview.Uncertain -> ReceiptOverlapReview.UncertainWithUnresolvedPrices
                else -> ReceiptOverlapReview.UnresolvedPrices
            }
        } else {
            review
        }
        return ReceiptPagesText(text, combinedReview, trimmedSeams.toList())
    }
}

private fun textOnlyPage(lines: List<String>, needsReview: Boolean = false): ReceiptPhotoPage {
    val fragments = lines.filter(String::isNotBlank).map { TextFragment(it, ReceiptTextBox.zero) }
    return ReceiptPhotoPage(ReceiptReading(fragments, ReceiptLineOrdering.Ordering(fragments, needsReview)))
}

private fun alignedOverlap(upper: List<TextFragment>, lower: List<TextFragment>): Int {
    val first = upper.map { normalizedLine(it.text) }
    val second = lower.map { normalizedLine(it.text) }
    val maximum = minOf(first.size, second.size)
    for (count in maximum downTo 3) {
        val run = second.take(count)
        val start = first.size - count
        if (first.subList(start, first.size) != run || run.any { it.amount == null }) continue
        // A shorter matching run would repeat lines within this run, which is already refused.
        val repeats = (0 until start).any { first.subList(it, it + count) == run } ||
            (1..second.size - count).any { second.subList(it, it + count) == run }
        return if (run.toSet().size == count && !repeats) count else 0
    }
    return 0
}

/** Case, spacing, minus sign and decimal comma differences do not stop two lines from matching. */
internal data class NormalizedLine(val text: String, val amount: String?)

private const val UNICODE_MINUS = '\u2212'
private val whitespace = Regex("\\p{IsWhite_Space}+")
private val priceTail = Regex("(?:^|\\s)([+-]?[0-9]{1,9}[.,][0-9]{2})(?:\\s*PLN)?(?:\\s*[A-G])?$")

internal fun normalizedLine(line: String): NormalizedLine {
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
