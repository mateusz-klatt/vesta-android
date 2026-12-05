package ie.klatt.vesta

import java.math.BigDecimal
import java.text.Normalizer

/** One stored receipt line as Hestia's detail returns it. Every field is the raw wire value. */
internal data class HestiaReceiptStoredLine(
    val kind: String?,
    val name: String?,
    val quantity: String?,
    val gross: String?,
    val discount: String?,
    val net: String?,
    val ptu: String?,
    val unit: String?,
    val unitPrice: String?,
)

internal enum class HestiaReceiptTotalAdjustment { Remainder, Summary }

internal enum class HestiaReceiptConfirmLineError { InvalidForm, InvalidTotal, TotalMismatch }

/** The lines a review confirm sends. Null lines keep the stored lines, which Hestia re-checks against the total. */
internal data class HestiaReceiptConfirmLinePlan(
    val lines: List<HestiaReceiptLineEdit>?,
    val adjustment: HestiaReceiptTotalAdjustment?,
)

internal class HestiaReceiptConfirmLineFailure(val error: HestiaReceiptConfirmLineError) : Exception(error.name)

/**
 * Vesta iOS's ReceiptConfirmLines for review, where the stored lines are confirmed unedited.
 * A receipt whose items do not add up is confirmed with its total, as the web review does.
 */
internal object HestiaReceiptConfirmLines {
    private const val MaxLines = 300
    private const val MaxNameLength = 128
    private const val MaxUnitLength = 16
    private const val MaxInputLength = 80
    private const val MaxWholeDigits = 9
    private const val MaxFractionDigits = 4
    private const val MaxMoneyDigits = 11
    private const val SplitIdentifierDigits = 12
    private const val ChecksumModulus = 10
    private const val Delete = 127
    private const val Tab = 9
    private const val LineFeed = 10
    private const val CarriageReturn = 13
    private const val Space = 32
    private const val DocumentFallback = "Document"
    private const val Invoice = "invoice"

    // Hestia's own line names, as the web review writes them.
    private const val SummaryName = "Tylko suma"
    private const val RemainderName = "Pozostałe / nierozpoznane pozycje"
    private const val RedactedValue = "[usunięto]"
    private const val RedactedPlaceholder = "[REDACTED]"

    private val ChecksumWeights = intArrayOf(1, 3, 7, 9, 1, 3, 7, 9, 1, 3)
    private val PtuCodes = setOf("A", "B", "C", "D", "E", "F", "G")
    private val Decimal = Regex("(-?)([0-9]+)(?:\\.([0-9]+))?")
    private val BlockedDocumentKinds = setOf("payment_confirmation")
    private val KnownDocumentKinds = setOf("receipt", "invoice", "payment_confirmation")

    // The web input's trim and whitespace collapse, including non-breaking spaces.
    private val Whitespace = (
        "\u0009\u000A\u000B\u000C\u000D\u0020\u00A0\u1680\u2000\u2001\u2002\u2003" +
            "\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF"
        ).toSet()

    /** The positive total a confirm sends, or null when the stored total cannot be confirmed. */
    fun normalizeTotal(raw: String): String? =
        normalizeMoney(raw)?.takeUnless { it == "0" || it.startsWith("-") }

    fun plan(documentKind: String?, lines: List<HestiaReceiptStoredLine>, total: String): HestiaReceiptConfirmLinePlan {
        val allowsFallback = documentKind == null || (documentKind in KnownDocumentKinds && documentKind !in BlockedDocumentKinds)
        val summary = HestiaReceiptConfirmLinePlan(
            listOf(totalLine(SummaryName, total, HestiaReceiptLineKind.Other)),
            HestiaReceiptTotalAdjustment.Summary,
        )
        val clean = try {
            if (lines.size > MaxLines) throw invalidForm()
            lines.map(::cleanLine)
        } catch (failure: HestiaReceiptConfirmLineFailure) {
            if (allowsFallback) return summary
            throw failure
        }
        if (documentKind == Invoice && lines.isEmpty()) return HestiaReceiptConfirmLinePlan(null, null)
        val delta = clean.fold(BigDecimal.ZERO) { sum, line -> sum + line.net.toBigDecimal() } - total.toBigDecimal()
        if (delta.signum() == 0) return HestiaReceiptConfirmLinePlan(null, null)
        if (!allowsFallback) throw HestiaReceiptConfirmLineFailure(HestiaReceiptConfirmLineError.TotalMismatch)
        val remainder = delta.negate().takeIf { it.signum() > 0 }?.stripTrailingZeros()?.toPlainString()?.let(::normalizeMoney)
        if (remainder == null || lines.any(::isRedacted) || clean.size >= MaxLines) return summary
        return HestiaReceiptConfirmLinePlan(
            clean + totalLine(RemainderName, remainder, HestiaReceiptLineKind.Item),
            HestiaReceiptTotalAdjustment.Remainder,
        )
    }

    /** An empty invoice still needs one line for Hestia's sum check, without an adjustment note. */
    fun linesForRequest(
        plan: HestiaReceiptConfirmLinePlan,
        documentKind: String?,
        lines: List<HestiaReceiptStoredLine>,
        invoiceNumber: String?,
        shopName: String?,
        total: String,
    ): List<HestiaReceiptLineEdit>? {
        if (plan.lines != null || documentKind != Invoice || lines.isNotEmpty()) return plan.lines
        val name = listOfNotNull(invoiceNumber, shopName).firstNotNullOfOrNull { usableName(PANRedactor.redact(it)) }
            ?: DocumentFallback
        return listOf(totalLine(name, total, HestiaReceiptLineKind.Other))
    }

    private fun cleanLine(line: HestiaReceiptStoredLine): HestiaReceiptLineEdit {
        val kind = HestiaReceiptLineKind.entries.firstOrNull { it.wireValue == line.kind } ?: throw invalidForm()
        if (line.ptu != null && line.ptu !in PtuCodes) throw invalidForm()
        val rawName = line.name ?: throw invalidForm()
        val name = cleanText(rawName)
        val unit = line.unit?.let(::cleanText)?.takeUnless(String::isEmpty)
        val unitPrice = line.unitPrice?.let { normalizeMoney(it) ?: throw invalidForm() }
        val quantity = normalizeMoney(line.quantity.orEmpty())
        if (!validName(name) || !validText(rawName) || (unit?.codePointCount() ?: 0) > MaxUnitLength ||
            line.unit?.let(::validText) == false || quantity == null
        ) {
            throw invalidForm()
        }
        // Hestia redacts either field on its own and rejects identifiers split across both.
        val nameDigits = countDigits(name)
        val unitDigits = unit?.let(::countDigits) ?: 0
        if (nameDigits < SplitIdentifierDigits && unitDigits < SplitIdentifierDigits &&
            nameDigits + unitDigits >= SplitIdentifierDigits
        ) {
            throw invalidForm()
        }
        val gross = normalizeMoney(line.gross.orEmpty()) ?: throw invalidForm()
        val discount = normalizeMoney(line.discount.orEmpty()) ?: throw invalidForm()
        val net = normalizeMoney(line.net.orEmpty()) ?: throw invalidForm()
        if (!validAmounts(kind, gross.toBigDecimal(), discount.toBigDecimal(), net.toBigDecimal())) {
            throw HestiaReceiptConfirmLineFailure(HestiaReceiptConfirmLineError.TotalMismatch)
        }
        return HestiaReceiptLineEdit(kind, name, quantity, gross, discount, net, line.ptu, unit, unitPrice)
    }

    private fun validAmounts(kind: HestiaReceiptLineKind, gross: BigDecimal, discount: BigDecimal, net: BigDecimal): Boolean {
        if ((gross - discount).compareTo(net) != 0) return false
        return when (kind) {
            HestiaReceiptLineKind.Item -> gross.signum() >= 0 && discount.signum() >= 0 && net.signum() >= 0
            HestiaReceiptLineKind.Deposit -> gross.signum() != 0 && discount.signum() == 0
            HestiaReceiptLineKind.BasketDiscount -> gross.signum() < 0 && discount.signum() == 0
            HestiaReceiptLineKind.Other -> discount.signum() == 0
        }
    }

    private fun totalLine(name: String, amount: String, kind: HestiaReceiptLineKind) =
        HestiaReceiptLineEdit(kind, name, "1", amount, "0", amount)

    internal fun normalizeDecimal(raw: String): String? {
        val normalized = trim(raw).replace(',', '.')
        if (normalized.length > MaxInputLength) return null
        val match = Decimal.matchEntire(normalized) ?: return null
        val (sign, digits, decimals) = match.destructured
        val whole = digits.trimStart('0')
        val fraction = decimals.trimEnd('0')
        if (whole.length > MaxWholeDigits || decimals.length > MaxFractionDigits) return null
        if (whole.isEmpty() && fraction.isEmpty()) return "0"
        return sign + whole.ifEmpty { "0" } + (if (fraction.isEmpty()) "" else ".$fraction")
    }

    /** Hestia redacts an 11-digit amount with a valid PESEL checksum, so it cannot be confirmed. */
    internal fun normalizeMoney(raw: String): String? {
        val amount = normalizeDecimal(raw) ?: return null
        val digits = amount.filter(Char::isDigit).map(Char::digitToInt)
        if (digits.size > MaxMoneyDigits) return null
        if (digits.size == MaxMoneyDigits) {
            val checksum = ChecksumWeights.indices.sumOf { digits[it] * ChecksumWeights[it] }
            if ((ChecksumModulus - checksum % ChecksumModulus) % ChecksumModulus == digits.last()) return null
        }
        return amount
    }

    private fun isRedacted(line: HestiaReceiptStoredLine): Boolean =
        listOfNotNull(line.name, line.unit).any { isRedactedValue(Normalizer.normalize(trim(it), Normalizer.Form.NFC)) }

    private fun isRedactedValue(text: String): Boolean = text == RedactedValue || text == RedactedPlaceholder

    private fun usableName(text: String): String? {
        val name = cleanText(text)
        return name.takeIf { !isRedactedValue(it) && validText(text) && validName(it) }
    }

    private fun validText(text: String): Boolean = text.codePoints().allMatch { point ->
        val type = Character.getType(point)
        type != Character.FORMAT.toInt() && type != Character.SURROGATE.toInt() && point != Delete &&
            (point >= Space || point == Tab || point == LineFeed || point == CarriageReturn)
    }

    private fun validName(name: String): Boolean {
        if (name.codePointCount() > MaxNameLength) return false
        val key = trim(
            buildString {
                Normalizer.normalize(name, Normalizer.Form.NFD).codePoints().forEach {
                    if (Character.getType(it) != Character.NON_SPACING_MARK.toInt()) appendCodePoint(it)
                }
            },
        )
        return key.isNotEmpty() && key.codePointCount() <= MaxNameLength
    }

    private fun cleanText(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).split(*Whitespace.toCharArray()).filter(String::isNotEmpty)
            .joinToString(" ")

    private fun trim(text: String): String = text.trim { it in Whitespace }

    private fun countDigits(text: String): Int =
        Normalizer.normalize(text, Normalizer.Form.NFKC).codePoints()
            .filter { Character.getType(it) == Character.DECIMAL_DIGIT_NUMBER.toInt() }.count().toInt()

    private fun String.codePointCount(): Int = codePointCount(0, length)

    private fun invalidForm() = HestiaReceiptConfirmLineFailure(HestiaReceiptConfirmLineError.InvalidForm)
}
