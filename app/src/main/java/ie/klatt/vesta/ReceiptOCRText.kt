package ie.klatt.vesta

import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale
import java.util.regex.Pattern

private const val RECEIPT_REGEX_SPACE = """[\p{Z}\t-\r\u0085]"""
private const val RECEIPT_REGEX_WORD = """[\p{L}\p{Nl}\p{M}\p{Nd}\p{Pc}\u200C\u200D]"""
// Swift Regex uses UAX #29 boundaries, which can include punctuation inside a word.
private const val RECEIPT_REGEX_BOUNDARY =
    "(?:(?<=$RECEIPT_REGEX_WORD)(?!$RECEIPT_REGEX_WORD)|(?<!$RECEIPT_REGEX_WORD)(?=$RECEIPT_REGEX_WORD))"

// Use explicit Unicode classes so the same patterns work with Android's ICU
// engine and the JVM, which have different defaults for whitespace and boundaries.
internal fun receiptRegex(pattern: String, ignoreCase: Boolean = false): Regex {
    val unicodePattern = pattern.replace("""\s""", RECEIPT_REGEX_SPACE).replace("""\b""", RECEIPT_REGEX_BOUNDARY)
    val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
    return Pattern.compile(unicodePattern, flags).toRegex()
}

// Foundation's .whitespaces includes horizontal separators and tab.
internal fun String.trimReceiptWhitespace(): String =
    trim { it == '\t' || Character.getType(it) == Character.SPACE_SEPARATOR.toInt() }

// Swift Character.isLetter also accepts alphabetic letter numbers and some marks.
private val receiptLetter = Regex("""\p{L}""")
private val receiptDiacritics = Regex("""\p{M}""")

internal fun String.hasReceiptLetter(): Boolean = receiptLetter.containsMatchIn(this)

internal fun String.stripReceiptDiacritics(): String {
    val decomposed = Normalizer.normalize(this, Normalizer.Form.NFD)
    return Normalizer.normalize(decomposed.replace(receiptDiacritics, ""), Normalizer.Form.NFC)
}

// POSIX comparison without case or diacritics. JVM lowercasing retains
// sharp s and final sigma, which Unicode case folding maps to ss and sigma.
internal fun String.foldReceiptName(): String =
    stripReceiptDiacritics().lowercase(Locale.ROOT).replace("ß", "ss").replace('ς', 'σ')

// Swift Decimal equality ignores scale. Canonicalizing parsed values makes
// BigDecimal equality and map keys agree for e.g. 4.00 and 4.0000.
internal fun String.receiptDecimal(): BigDecimal? =
    replace(',', '.').toBigDecimalOrNull()?.stripTrailingZeros()
