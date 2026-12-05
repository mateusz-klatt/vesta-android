package ie.klatt.vesta

import androidx.compose.runtime.Composable
import java.time.LocalDate

/**
 * Appends each row's account label only where two or more rows would otherwise read the same,
 * so a label never changes a row the owner can already tell apart. A row without a label stays as it is.
 */
internal fun receiptCandidateRowTexts(texts: List<String>, accountLabels: List<String?>): List<String> {
    require(texts.size == accountLabels.size) { "Each candidate row needs its own label slot" }
    val counts = texts.groupingBy { it }.eachCount()
    return texts.mapIndexed { index, text ->
        val label = accountLabels[index]
        if (label != null && (counts[text] ?: 0) > 1) "$text · $label" else text
    }
}

/** The visible text of each candidate row in [candidates], told apart by account where they would collide. */
@Composable
internal fun describeCandidates(
    candidates: List<HestiaReceiptCandidate>,
    day: (HestiaReceiptCandidate) -> LocalDate? = { it.date },
): List<String> = receiptCandidateRowTexts(
    candidates.map { describeCandidate(it, day(it)) },
    candidates.map { it.accountLabel },
)
