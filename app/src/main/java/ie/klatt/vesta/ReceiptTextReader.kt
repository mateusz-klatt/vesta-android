package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Reads one prepared region of the current photo, with boxes normalized to that region. */
internal fun interface ReceiptTextRecognizing {
    suspend fun recognize(strip: ReceiptOCRStrip?, resampling: Boolean): List<TextFragment>
}

internal suspend fun readReceiptText(
    width: Int, height: Int, recognizer: ReceiptTextRecognizing, allowStrips: Boolean = true,
): ReceiptReading {
    val strips = if (allowStrips) ReceiptOCRStrip.plan(width, height) else emptyList()
    val aspectRatio = if (width > 0 && height > 0) height.toDouble() / width else 1.0

    suspend fun readPass(resampling: Boolean): ReceiptReading {
        currentCoroutineContext().ensureActive()
        val fragments = if (strips.isEmpty()) {
            recognizer.recognize(null, resampling)
        } else {
            val observations = strips.map { strip ->
                currentCoroutineContext().ensureActive()
                recognizer.recognize(strip, resampling).map { strip.map(it, height) }
            }
            ReceiptOCRStrip.merge(observations, strips, height)
        }
        currentCoroutineContext().ensureActive()
        return ReceiptReading(fragments, ReceiptLineOrdering.ordering(fragments, aspectRatio))
    }

    val primary = readPass(resampling = false)
    // Assess the whole page so an item and its printed total can come from different strips.
    val assessment = ReceiptOCRAssessment(primary.ordering.lines.map(TextFragment::text))
    currentCoroutineContext().ensureActive()
    if (!assessment.needsRetry) return primary
    return try {
        val alternate = readPass(resampling = true)
        val alternateAssessment = ReceiptOCRAssessment(alternate.ordering.lines.map(TextFragment::text))
        currentCoroutineContext().ensureActive()
        if (alternateAssessment.improves(on = assessment)) alternate else primary
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        primary
    }
}

internal data class ReceiptReading(val fragments: List<TextFragment>, val ordering: ReceiptLineOrdering.Ordering)
