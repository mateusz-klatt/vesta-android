package ie.klatt.vesta

import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * On-device receipt redaction, matching Vesta iOS's PANRedactor rules.
 * Scans a same-layout copy for full and masked PANs, including OCR corrections
 * and wrapped lines, then removes sensitive terminal fields and card-block IDs.
 * Edits use original UTF-16 offsets so receipt text outside the hits is unchanged.
 */
internal object PANRedactor {
    private const val PLACEHOLDER = "[REDACTED]"
    private const val MIN_PAN_LENGTH = 12
    private const val MAX_PAN_LENGTH = 19
    private const val LABEL_WINDOW = 3
    private const val BLOCK_MIN_DIGITS = 8
    private const val LOOK_ALIKES = "OoIlSsBbZzGg"
    private const val DIGIT_GLYPH = "[0-9$LOOK_ALIKES]"
    private const val SEPARATOR = """(?:[\p{Zs}\t]+|[-–—−/])"""
    private const val LUHN_SEPARATOR = """(?:$SEPARATOR|\.)"""
    private const val BLOCK_SEPARATOR = "(?:$LUHN_SEPARATOR|,)"

    private const val WORD_CHARACTERS = """\p{IsAlphabetic}\p{M}\p{Nd}\p{Pc}"""
    private val boundaryExtenders = try {
        pattern("""\p{Grapheme_Extend}""")
        """\p{Grapheme_Extend}\p{Cf}"""
    } catch (_: PatternSyntaxException) {
        // The JVM exposes mark categories rather than ICU's Grapheme_Extend property.
        """\p{Mn}\p{Me}\p{Cf}\uFF9E\uFF9F"""
    }

    // ICU skips extenders before a word boundary. Consume that context outside
    // all value captures, so the scan needs no variable-length lookbehind.
    private val wordStart = """(?:\A|[^$WORD_CHARACTERS$boundaryExtenders])[$boundaryExtenders]*+"""
    private val wordEnd = "(?![$WORD_CHARACTERS$boundaryExtenders])"

    // Without a terminal label, a checksum-invalid OCR read can look like a
    // receipt ID. Conversely, a Luhn-valid fiscal ID can look like a PAN.
    fun redact(text: String): String {
        val lines = text.split('\n')
        val shadows = lines.map(::DigitShadow)
        val wrappedHits = mutableMapOf<Int, MutableList<Span>>()
        var windowLeft = 0
        return lines.mapIndexed { index, original ->
            val shadow = shadows[index]
            val line = shadow.text
            if (hasMatch(cardLabel, line) && !isLoyaltyCard(line)) windowLeft = LABEL_WINDOW + 2
            val inBlock = windowLeft > 1 || (windowLeft == 1 && hasMatch(terminalReference, line))
            addWrappedPANHits(shadows, index, inBlock, wrappedHits)
            val hits = lineHits(line, inBlock) + wrappedHits.remove(index).orEmpty()
            if (windowLeft > 0) windowLeft--
            if (hits.isEmpty()) {
                original
            } else {
                val result = StringBuilder(original)
                for (hit in merged(hits).asReversed()) {
                    val span = shadow.originalSpan(hit)
                    result.replace(span.start, span.end, PLACEHOLDER)
                }
                result.toString()
            }
        }.joinToString("\n")
    }

    private fun lineHits(line: String, inBlock: Boolean): List<Span> {
        val scan = masked(line, protectedRanges(line))
        val hits = (luhnRanges(line) + maskedPANRanges(scan) + terminalFieldRanges(line)).toMutableList()
        if (inBlock) {
            hits += maskedPANRanges(line, cardField = true)
            val protected = protectedRanges(line, inBlock = true) + spans(fiscalReference, line, group = 1)
            hits += blockDigitRanges(masked(line, protected))
            hits += spans(hexToken, scan).filter { scan.substring(it).any(Char::isLetter) }
        }
        return hits
    }

    private class DigitShadow(original: String) {
        val text: String
        private val offsets: IntArray?

        init {
            val shadow = StringBuilder(original.length)
            val boundaries = IntArray(original.length + 1)
            var offset = 0
            var followsDigit = false
            while (offset < original.length) {
                val scalar = original.codePointAt(offset)
                val width = Character.charCount(scalar)
                offset += width
                if (followsDigit && isMark(scalar)) {
                    boundaries[shadow.length] = offset
                    continue
                }
                followsDigit = Character.isDigit(scalar)
                if (followsDigit && scalar > 127) {
                    shadow.append('0' + Character.digit(scalar, 10))
                } else {
                    shadow.appendCodePoint(scalar)
                    if (width == 2) boundaries[shadow.length - 1] = offset - 1
                }
                boundaries[shadow.length] = offset
            }
            text = shadow.toString()
            offsets = boundaries.takeIf { shadow.length != original.length }
        }

        fun originalSpan(span: Span): Span = offsets?.let { Span(it[span.start], it[span.end]) } ?: span
    }

    private fun isMark(scalar: Int): Boolean = when (Character.getType(scalar)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        -> true
        else -> false
    }

    // Dates, times, valid labelled NIPs, and money columns survive fallback matching.
    private val money = pattern("""(?<![\d,.])\d{1,9}[,.]\d{2,4}(?![\d,.])""")
    private val protectedPatterns = listOf(
        pattern("""(?<!\d)\d{4}-\d{2}-\d{2}(?!\d)"""),
        pattern("""(?<!\d)\d{2}[-./]\d{2}[-./]\d{4}(?!\d)"""),
        pattern("""(?<!\d)(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d)?(?!\d)"""),
    )
    private val nipPattern = pattern(
        """(?i)${wordStart}NIP$wordEnd(?:[ \t]+(?:nabywcy|sprzedawcy)$wordEnd)?[ \t:.]*((?:\d[ \t-]?){9}\d)(?!-?\d)""",
    )

    private fun protectedRanges(line: String, inBlock: Boolean = false): List<Span> {
        val ranges = protectedPatterns.flatMap { spans(it, line) }.toMutableList()
        // Longer punctuation-joined values can be card numbers in a terminal block.
        ranges += spans(money, line).filter { !inBlock || it.length <= BLOCK_MIN_DIGITS }
        ranges += spans(nipPattern, line, group = 1).filter { validNip(line.substring(it).filter(::isAsciiDigit)) }
        return ranges
    }

    private val dateOrPostalColumn = pattern(
        """(?<![\d./-])(?:(?:19|20)\d{2}-\d{2}-\d{2}|\d{2}[-./]\d{2}[-./](?:19|20)\d{2}|\d{2}-\d{3})(?![\d./-])""",
    )
    private val columnGap = pattern("""\h{2,}|\h*\t\h*""")

    private fun separateFiscalColumns(line: String): String {
        val gaps = spans(columnGap, line)
        if (gaps.isEmpty()) return line
        val fields = spans(dateOrPostalColumn, line) + spans(money, line).filter { it.length <= BLOCK_MIN_DIGITS }
        if (fields.isEmpty()) return line
        val starts = fields.mapTo(mutableSetOf(), Span::start)
        val ends = fields.mapTo(mutableSetOf(), Span::end)
        return masked(line, gaps.filter { it.start in ends || it.end in starts })
    }

    private fun masked(line: String, hiding: List<Span>): String {
        if (hiding.isEmpty()) return line
        val result = line.toCharArray()
        for (span in hiding) result.fill('_', span.start, span.end)
        return result.concatToString()
    }

    // Long runs are scanned by a rolling Luhn sum. A run can start at a
    // real digit glued to a word, or at an OCR glyph just after MASTERCARD.
    private val groupRun = pattern(
        """(?:(?<![\p{L}\d])$DIGIT_GLYPH+|(?<=(?i:MASTERCARD))$DIGIT_GLYPH+""" +
            """|(?<!\d)[0-9]$DIGIT_GLYPH*)(?:$LUHN_SEPARATOR$DIGIT_GLYPH+)*+""",
    )
    private val digitGroup = pattern("$DIGIT_GLYPH+")
    private const val MASK_GLYPHS = "*xX•#·"
    private const val BAND_GLYPH = "[0-9$LOOK_ALIKES$MASK_GLYPHS]"
    private const val BAND_FRAGMENT = "$BAND_GLYPH+(?:$LUHN_SEPARATOR$BAND_GLYPH+)*+"
    private val leadingBand = pattern("""\A\h*($BAND_FRAGMENT)""")
    private val trailingBand = pattern("""(?<![\p{L}\p{M}\d,.])($BAND_FRAGMENT)\h*\r?\z""")

    private fun leadingBandSpan(line: String): Span? {
        val band = firstSpan(leadingBand, line, group = 1) ?: return null
        // Find the same longest permitted end without a recursive regex retry per group.
        for (end in band.end downTo band.start + 1) {
            val last = line[end - 1]
            if (!isAsciiDigit(last) && last !in LOOK_ALIKES && last !in MASK_GLYPHS) continue
            if (end < line.length) {
                val next = line.codePointAt(end)
                if (Character.isLetterOrDigit(next) || isMark(next)) continue
                if (line[end] in ",." && end + 1 < line.length && Character.isDigit(line.codePointAt(end + 1))) continue
            }
            return Span(band.start, end)
        }
        return null
    }

    private data class Band(val source: Span, val joined: Span)

    // Scan adjacent fragments together and project crossing hits back to each line.
    private fun addWrappedPANHits(
        lines: List<DigitShadow>,
        index: Int,
        inBlock: Boolean,
        hits: MutableMap<Int, MutableList<Span>>,
    ) {
        if (index + 1 == lines.size) return
        val next = leadingBandSpan(lines[index + 1].text) ?: return
        val first = firstSpan(trailingBand, lines[index].text, group = 1) ?: return
        val joined = StringBuilder(lines[index].text.substring(first))
        if (!inBlock && joined.count(::isAsciiDigit) < 4 && joined.none { it in MASK_GLYPHS }) return

        val bands = mutableListOf(Band(first, Span(0, first.length)))
        for (offset in 1..minOf(LABEL_WINDOW, lines.lastIndex - index)) {
            val line = lines[index + offset].text
            val source = if (offset == 1) next else leadingBandSpan(line) ?: break
            // A wrapped line is a wide gap, preventing joins across fiscal columns.
            joined.append("  ")
            val start = joined.length
            joined.append(line, source.start, source.end)
            bands += Band(source, Span(start, joined.length))
            if (line.substring(source.end).isNotBlank()) break
        }

        val text = joined.toString()
        val candidates = luhnRanges(text) + maskedPANRanges(masked(text, protectedRanges(text)))
        for (hit in candidates) {
            if (hit.start >= first.length || hit.end <= first.length + 2) continue
            for ((offset, band) in bands.withIndex()) {
                val start = maxOf(hit.start, band.joined.start)
                val end = minOf(hit.end, band.joined.end)
                if (start >= end) continue
                val shift = band.source.start - band.joined.start
                hits.getOrPut(index + offset, ::mutableListOf).add(Span(start + shift, end + shift))
            }
        }
    }

    private data class ScanDigit(
        val value: Int,
        val offset: Int,
        val isReal: Boolean,
        val group: Span,
        val allowsTrim: Boolean,
    )

    private val eanField = pattern("""(?i)${wordStart}EAN(?:-13)?\h*:?\h*([0-9]{13})(?!\d)""")

    private fun luhnRanges(source: String): List<Span> {
        val line = separateFiscalColumns(source)
        val eans = spans(eanField, line, group = 1).toSet()
        val hits = mutableListOf<Span>()
        for (run in spans(groupRun, line)) {
            if (run.length < MIN_PAN_LENGTH) continue
            val digits = mutableListOf<ScanDigit>()
            val groups = digitGroup.matcher(line).region(run.start, run.end)
            while (groups.find()) {
                var token = groups.group()
                var visibleLength = token.length
                if (groups.end() < line.length) {
                    val next = line.codePointAt(groups.end())
                    if (isMark(next)) {
                        // Preserve the base and combining mark of a glued letter.
                        token = token.dropLast(1)
                        visibleLength = token.length
                    } else if (Character.isLetter(next)) {
                        // Check OCR substitutions in the token without consuming glued words.
                        visibleLength = token.indexOfLast(::isAsciiDigit) + 1
                    }
                }
                if (token.length == 1 && token[0] in "OoIl") continue
                if (visibleLength == 0 || (token.length == 1 && !isAsciiDigit(token[0]))) {
                    appendLuhnHits(digits, hits)
                    digits.clear()
                    continue
                }
                val span = Span(groups.start(), groups.start() + visibleLength)
                val allowsTrim = token.length > 4 && !(span in eans && validEan13(token))
                for ((offset, char) in token.withIndex()) {
                    digits += ScanDigit(ocrDigit(char), span.start + offset, isAsciiDigit(char), span, allowsTrim)
                }
            }
            appendLuhnHits(digits, hits)
        }
        return hits
    }

    private fun appendLuhnHits(digits: List<ScanDigit>, hits: MutableList<Span>) {
        for (start in 0..(digits.size - MIN_PAN_LENGTH)) {
            val first = digits[start]
            var sum = 0
            var flippedSum = 0
            var hasRealDigit = false
            for (end in start until minOf(start + MAX_PAN_LENGTH, digits.size)) {
                val last = digits[end]
                // Appending a digit flips the weight of each previous digit.
                val previous = sum
                sum = flippedSum + last.value
                flippedSum = previous + doubled(last.value)
                hasRealDigit = hasRealDigit || last.isReal
                if (end - start + 1 < MIN_PAN_LENGTH || !hasRealDigit || sum % 10 != 0) continue
                val startsGroup = first.offset == first.group.start
                val endsGroup = last.offset + 1 >= last.group.end
                // Trimming a short group can join a date or product field to a card.
                if ((!startsGroup && !first.allowsTrim) || (!endsGroup && !last.allowsTrim)) continue
                val wholeGroups = startsGroup && endsGroup
                val longGroup = first.group.length > MAX_PAN_LENGTH || last.group.length > MAX_PAN_LENGTH
                if (!wholeGroups && !longGroup && first.value !in 2..7) continue
                hits += Span(first.group.start, maxOf(last.offset + 1, last.group.end))
            }
        }
    }

    private fun doubled(digit: Int): Int = digit * 2 - if (digit >= 5) 9 else 0

    private fun isAsciiDigit(char: Char): Boolean = char in '0'..'9'

    private fun ocrDigit(char: Char): Int = when (char) {
        'O', 'o' -> 0
        'I', 'l' -> 1
        'S', 's' -> 5
        'B', 'b' -> 8
        'Z', 'z' -> 2
        'G', 'g' -> 6
        else -> char - '0'
    }

    internal fun luhnValid(digits: String): Boolean {
        if (digits.isEmpty() || !digits.all(::isAsciiDigit)) return false
        var sum = 0
        var double = false
        for (char in digits.reversed()) {
            val value = char - '0'
            sum += if (double) doubled(value) else value
            double = !double
        }
        return sum % 10 == 0
    }

    // A labelled, valid EAN-13 cannot turn into a PAN solely by trimming it.
    private fun validEan13(token: String): Boolean =
        token.withIndex().sumOf { (index, char) -> ocrDigit(char) * if (index % 2 == 0) 1 else 3 } % 10 == 0

    private val nipWeights = intArrayOf(6, 5, 7, 2, 3, 4, 5, 6, 7)

    internal fun validNip(digits: String): Boolean {
        if (digits.length != 10 || !digits.all(::isAsciiDigit)) return false
        val checksum = nipWeights.indices.sumOf { (digits[it] - '0') * nipWeights[it] } % 11
        return checksum == digits.last() - '0'
    }

    private fun maskRuns(minimum: Int): String = listOf("\\*", "[xX]", "•", "#", "·").joinToString("|") {
        "(?:$it$SEPARATOR?){$minimum,}+"
    }

    private val maskPrefix = """(?<!\d)(?:(?:$DIGIT_GLYPH$SEPARATOR?){1,6}(?:${maskRuns(2)})""" +
        """|${maskRuns(4)}|[0-9]{4,6}\.{4,})"""
    private const val MASK_TAIL_END = """(?![\p{L}\p{M}\d%]|[,.]\d)"""
    private val maskedPAN = pattern("$maskPrefix($DIGIT_GLYPH(?:$SEPARATOR?$DIGIT_GLYPH){3})$MASK_TAIL_END")
    private val maskedCardField = pattern(
        """(?i)\A\h*(?:(?:NR\h*KARTY|KARTA|CARD|PAN)(?:\h*:\h*|\h+))?""" +
            """($maskPrefix($DIGIT_GLYPH{2}[.,]$DIGIT_GLYPH{2}))\h*\r?\z""",
    )
    private val cardNumberLabel = pattern("""(?i)\A\h*NR\h*KARTY$wordEnd""")

    private fun maskedPANRanges(line: String, cardField: Boolean = false): List<Span> {
        val matcher = (if (cardField) maskedCardField else maskedPAN).matcher(line)
        val hits = mutableListOf<Span>()
        while (matcher.find()) {
            val tail = matcher.group(if (cardField) 2 else 1)
            if (tail.count(::isAsciiDigit) < 2) continue
            // A comma can indicate a price. Require an explicit card-number field.
            if (',' in tail && !hasMatch(cardNumberLabel, line)) continue
            hits += matcher.span(if (cardField) 1 else 0)
        }
        return hits
    }

    private val cardLabel = pattern(
        """(?i)$wordStart(?:NR[\p{Z}\t\x0B\f\r\n\u0085]*KARTY|KART[AYĄĘ]|KARCIE|(?:PŁATNOŚĆ|PLATNOSC)\h+KART[AEYĄĘ]?""" +
            """|CARD|VISA|MASTERCARD|MAESTRO|AMEX|VPAY|JCB|DINERS|UNIONPAY|POLCARD|ESERVICE""" +
            """|PAN|AID|ARQC|TVR|ATC|TID|MID|NR\h+TERMINALA)$wordEnd""",
    )
    private val terminalReference = pattern("""(?i)\A\h*NR\h*:""")
    private val loyaltyCard = pattern(
        """(?i)\A\h*(?:KARTA\h+(?:LOJALNOŚCIOWA|MOJA\h+BIEDRONKA)|NR\h+KARTY\h+LOJALNOŚCIOWEJ)\h*:\h*([0-9]{8,19})\h*\r?\z""",
    )
    private val fiscalReference = pattern(
        """(?i)${wordStart}NR\h+(?:PARAGONU|TRANSAKCJI)$wordEnd[\h:.]*([0-9]{8,11})(?!\d|$BLOCK_SEPARATOR\d)""",
    )
    private val terminalField = pattern(
        """
        (?ix)$wordStart(?:
            (?:AID|ARQC|TVR|TSI|ATC)$wordEnd (?:\h*:\h*|\h+) ([A-F0-9]{2,32})
          | (?:NR\h+TERMINALA|TID|MID|KOD\h+(?:AUTORYZACJI|BLIK))$wordEnd
              (?:\h*:\h*|\h+) ([A-Z0-9]{4,16})
          | (?:WAŻNA\h+DO|EXP)$wordEnd (?:\h*:\h*|\h+) ((?:0[1-9]|1[0-2])[-/.][0-9]{2})
          | NR\h*KARTY$wordEnd (?:\h*:\h*|\h+) ([0-9]{4})
        )(?=$|\h|\r)
        """.trimIndent().trim(),
    )
    private const val BLOCK_EDGE = """[\p{L}\p{M}\d]"""
    private const val BLOCK_GROUP = "$DIGIT_GLYPH+(?!$BLOCK_EDGE)"
    private val blockRun = pattern("(?<!$BLOCK_EDGE)$BLOCK_GROUP(?:$BLOCK_SEPARATOR$BLOCK_GROUP)*+")
    private val hexToken = pattern("""(?i)(?<![\p{L}\d])[a-f0-9]{10,32}(?![\p{L}\d])""")

    private fun terminalFieldRanges(line: String): List<Span> {
        val matcher = terminalField.matcher(line)
        val hits = mutableListOf<Span>()
        while (matcher.find()) {
            for (group in 1..matcher.groupCount()) {
                if (matcher.start(group) >= 0) hits += matcher.span(group)
            }
        }
        return hits
    }

    private fun isLoyaltyCard(line: String): Boolean {
        val loyalty = firstSpan(loyaltyCard, line, group = 1) ?: return false
        // Only a complete, checksum-invalid loyalty ID skips the terminal block.
        return !luhnValid(line.substring(loyalty))
    }

    private fun blockDigitRanges(line: String): List<Span> = spans(blockRun, line).filter { span ->
        val value = line.substring(span)
        value.any(::isAsciiDigit) && value.count { isAsciiDigit(it) || it in LOOK_ALIKES } >= BLOCK_MIN_DIGITS
    }

    private data class Span(val start: Int, val end: Int) {
        val length: Int get() = end - start
    }

    private fun String.substring(span: Span): String = substring(span.start, span.end)

    private fun Matcher.span(group: Int): Span = Span(start(group), end(group))

    private fun pattern(expression: String): Pattern = Pattern.compile(expression, Pattern.UNICODE_CASE)

    private fun hasMatch(pattern: Pattern, line: String): Boolean = pattern.matcher(line).find()

    private fun firstSpan(pattern: Pattern, line: String, group: Int): Span? {
        val matcher = pattern.matcher(line)
        return if (matcher.find()) matcher.span(group) else null
    }

    private fun spans(pattern: Pattern, line: String, group: Int = 0): List<Span> {
        val matcher = pattern.matcher(line)
        return buildList {
            while (matcher.find()) add(matcher.span(group))
        }
    }

    private fun merged(hits: List<Span>): List<Span> {
        val merged = mutableListOf<Span>()
        for (span in hits.sortedBy(Span::start)) {
            val last = merged.lastOrNull()
            if (last != null && span.start <= last.end) {
                merged[merged.lastIndex] = Span(last.start, maxOf(last.end, span.end))
            } else {
                merged += span
            }
        }
        return merged
    }
}
