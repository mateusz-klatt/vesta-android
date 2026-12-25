package ie.klatt.vesta

import androidx.compose.runtime.Composable
import java.time.LocalDate

private const val RedactedBankText = "[usunięto]"

/**
 * Masked bank texts for a suggested transaction, counterparty first.
 * Blank values, server-redacted sentinels, and titles identical to the counterparty are omitted.
 */
internal data class ReceiptCandidateBankTexts(
    val counterparty: String?,
    val title: String?,
) {
    val isEmpty: Boolean get() = counterparty == null && title == null
    val lines: List<String> get() = listOfNotNull(counterparty, title)
}

/** Extracts displayable counterparty and title, matching the web panel's `[usunięto]` and duplicate rules. */
internal fun receiptCandidateBankTexts(candidate: HestiaReceiptCandidate): ReceiptCandidateBankTexts {
    val counterparty = cleanBankText(candidate.counterparty)
    val rawTitle = cleanBankText(candidate.title)
    val title = rawTitle.takeUnless { it == counterparty }
    return ReceiptCandidateBankTexts(counterparty, title)
}

/** Wraps untrusted bank text in Unicode First-Strong Isolate (FSI … PDI), matching HTML `<bdi>`. */
internal fun bidiIsolateBankText(text: String): String = "\u2068$text\u2069"

private fun cleanBankText(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() && it != RedactedBankText }

/**
 * Appends each row's account label only where two or more [keys] collide.
 * [texts] is what the row shows; the key is separate, so a breakdown or a conflict line the owner can
 * already see does not pick up a label. A row without a label stays as it is.
 */
internal fun receiptCandidateRowTexts(
    texts: List<String>,
    accountLabels: List<String?>,
    keys: List<Any>,
): List<String> {
    require(texts.size == accountLabels.size && keys.size == texts.size) {
        "Each candidate row needs its own label slot and collision key"
    }
    val counts = keys.groupingBy { it }.eachCount()
    return texts.mapIndexed { index, text ->
        val label = accountLabels[index]
        if (label != null && (counts[keys[index]] ?: 0) > 1) "$text · $label" else text
    }
}

/** Keys each row by the text it shows, when that text is the whole row. */
internal fun receiptCandidateRowTexts(texts: List<String>, accountLabels: List<String?>): List<String> =
    receiptCandidateRowTexts(texts, accountLabels, texts)

/**
 * The visible headline of each candidate. The account label is appended only when [collision],
 * the bank texts, and that headline are all shared. Review passes the FX breakdown and whether it
 * conflicts; scan passes `!isLinkable`, which is the conflicting-FX line and nothing else.
 */
@Composable
internal fun describeCandidates(
    candidates: List<HestiaReceiptCandidate>,
    day: (HestiaReceiptCandidate) -> LocalDate? = { it.date },
    collision: (HestiaReceiptCandidate) -> Any? = { null },
): List<String> {
    val headlines = candidates.map { describeCandidate(it, day(it)) }
    val bankTexts = candidates.map(::receiptCandidateBankTexts)
    return receiptCandidateRowTexts(
        headlines,
        candidates.map { it.accountLabel },
        headlines.mapIndexed { index, headline -> Triple(headline, collision(candidates[index]), bankTexts[index]) },
    )
}
