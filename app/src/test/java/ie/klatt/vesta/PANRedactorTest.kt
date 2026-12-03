package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PANRedactorTest {
    @Test
    fun validatesTestPanAndSyntheticTaxIdentifierChecksums() {
        assertTrue(PANRedactor.luhnValid("4111111111111111"))
        assertTrue(PANRedactor.luhnValid("5555555555554444"))
        assertFalse(PANRedactor.luhnValid("4111111111111112"))
        assertFalse(PANRedactor.luhnValid("4l11111111111111"))
        assertFalse(PANRedactor.luhnValid(""))

        assertTrue(PANRedactor.validNip("0001234562"))
        assertFalse(PANRedactor.validNip("0001234563"))
        assertFalse(PANRedactor.validNip("000123456"))
        assertFalse(PANRedactor.validNip("000123456Z"))
    }

    @Test
    fun redactsFullPanAcrossOcrSeparators() {
        for (separator in listOf(" ", "   ", "\t", "-", "–", "—", "−", "/", ".", "\u00A0", "\u2009")) {
            val groupedPan = listOf("4111", "1111", "1111", "1111").joinToString(separator)
            assertRedaction("NR KARTY: $groupedPan", "NR KARTY: $REDACTED")
        }
        assertRedaction("x 4111111111111111 y", "x $REDACTED y")
        assertRedaction("2026-11-23 4111 1111 1111 1111", "2026-11-23 $REDACTED")
        assertRedaction("CARD: 4111-11-11 1111 1111", "CARD: $REDACTED")
    }

    @Test
    fun handlesOcrLookalikesAndGluedText() {
        val candidates = listOf(
            "4l11 1111 1111 1111",
            "4111 llll 1111 1111",
            "5555 5s55 5555 4444",
            "37b2 b22463 10005",
            "g011 1111 1111 1117",
        )
        for (pan in candidates) {
            assertRedaction(pan, REDACTED)
        }
        assertRedaction("VISA: 4000 00O0 0000 000z", "VISA: $REDACTED")
        assertRedaction("VISA4111111111111111", "VISA$REDACTED")
        assertRedaction("MASTERCARDS555555555554444", "MASTERCARD$REDACTED")
        assertRedaction("NR KARTY: 411111111111111lONLINE", "NR KARTY: ${REDACTED}ONLINE")
        assertRedaction("014111 1111 1111 1111", REDACTED)
        assertRedaction("1111 4111 1111 1111 1111", REDACTED)
    }

    @Test
    fun masksPartialCardNumbersButKeepsReceiptAmounts() {
        val candidates = listOf(
            "****1234",
            "5351********1234",
            "XXXX XXXX XXXX 1234",
            "4111 11** **** 1111",
            "411111......1111",
            "···· ···· ···· 1234",
            "**** 123O",
        )
        for (pan in candidates) {
            assertRedaction(pan, REDACTED)
        }
        assertRedaction("KARTA: **** 12 34", "KARTA: $REDACTED")
        assertRedaction("KARTA: ****12.34", "KARTA: $REDACTED")
        assertRedaction("NR KARTY ****12,34", "NR KARTY $REDACTED")
        assertUnchanged("KARTA: ****12,34")
        assertUnchanged("SUMA PLN ****45,99")
        assertUnchanged("**** 20% ****")
    }

    @Test
    fun redactsWrappedPanAndMasksWhileKeepingSourceLines() {
        assertRedaction("4111 1111\n1111 1111 PLN", "$REDACTED\n$REDACTED PLN")
        assertRedaction("SPRZEDAŻ 4111 1111\n1111 1111", "SPRZEDAŻ $REDACTED\n$REDACTED")
        assertRedaction(
            "KARTA VISA\nNR: 4111 11\n11 1111\n1111",
            "KARTA VISA\nNR: $REDACTED\n$REDACTED\n$REDACTED",
        )
        assertRedaction("KARTA: 4111 11**\n**** 1111", "KARTA: $REDACTED\n$REDACTED")
        assertRedaction("\nNR KARTY:\n**** **** ****\n1234\n\n", "\nNR KARTY:\n$REDACTED\n$REDACTED\n\n")
    }

    @Test
    fun foldsUnicodeDecimalsAndMapsOnlyRedactedSpansBackToSource() {
        assertRedaction("NR KARTY: ４１１１ １１１１ １１１１ １１１１", "NR KARTY: $REDACTED")
        assertRedaction("4111111111111111１", REDACTED)
        assertRedaction(
            "🧾 \uD835\uDFDC111 1111 1111 1111 🧾 NIP ０００１２３４５６２",
            "🧾 $REDACTED 🧾 NIP ０００１２３４５６２",
        )
        assertRedaction("NR KARTY: 4111 111\u03071 1111 1111", "NR KARTY: $REDACTED")
        assertRedaction("NR KARTY: 4111111111111111Z\u0307ABKA", "NR KARTY: ${REDACTED}Z\u0307ABKA")
    }

    @Test
    fun usesCardContextForLuhnInvalidValuesAndShortTerminalFields() {
        assertRedaction("nr karty:53511234", "nr karty:$REDACTED")
        assertRedaction("PŁATNOŚĆ KARTĄ: 422222222.2222", "PŁATNOŚĆ KARTĄ: $REDACTED")
        assertRedaction("KARTA\n4222,22222,2222", "KARTA\n$REDACTED")
        assertRedaction("aid a0000000041010", "aid $REDACTED")
        assertRedaction("ARQC 9f3c2b1a0d4e5f60", "ARQC $REDACTED")
        assertRedaction("EXP: 12/34", "EXP: $REDACTED")
        val labels = listOf(
            "KARCIE", "KARTĘ", "PLATNOSC KARTA", "VPAY", "JCB", "DINERS", "UNIONPAY", "POLCARD", "ESERVICE",
        )
        for (label in labels) {
            assertRedaction("$label\nT: 12345678", "$label\nT: $REDACTED")
        }
        assertUnchanged("NR SYS 4111111111111112")
        assertUnchanged("VISAŃ\nT: 12345678")
    }

    @Test
    fun recognizesCardLabelsAfterPunctuationAndGraphemeExtenders() {
        val prefixes = listOf(".\u0301", "🧾\uFE0F", "\u0301\u0308", "-\u200D", "." + "\u0301".repeat(16_000))
        for (prefix in prefixes) {
            assertRedaction("${prefix}CARD\nT: 12345678", "${prefix}CARD\nT: $REDACTED")
        }
        assertRedaction(".\u0301TID: A1B2", ".\u0301TID: $REDACTED")
        assertUnchanged("CARD\n.\u0301NR PARAGONU 00015824")
    }

    @Test
    fun rejectsCardLabelBoundariesInsideWordsAndBeforeExtenders() {
        for (label in listOf("A\u0301CARD", "A\u200DCARD", "CARD\u0301", "CARD\u200D", ".\u0903CARD")) {
            assertUnchanged("$label\nT: 12345678")
        }
    }

    @Test
    fun resetsTerminalWindowAndRecognizesFourthLineReference() {
        assertRedaction(
            "KARTA VISA\nZBLIŻENIOWO\nSPRZEDAŻ\nNR TERMINALA: 12345678\nNR: 4222,22222,2222",
            "KARTA VISA\nZBLIŻENIOWO\nSPRZEDAŻ\nNR TERMINALA: $REDACTED\nNR: $REDACTED",
        )
        assertRedaction(
            "KARTA VISA\nSPRZEDAŻ ZBLIŻENIOWA\nKWOTA: 45,99 PLN\nDATA: 23.11.2026 18:04\nNR: 53511234",
            "KARTA VISA\nSPRZEDAŻ ZBLIŻENIOWA\nKWOTA: 45,99 PLN\nDATA: 23.11.2026 18:04\nNR: $REDACTED",
        )
        assertUnchanged("CARD\na\nb\nc\nd\nZBN 12345678")
    }

    @Test
    fun preservesFiscalFieldsAndLoyaltyIdsNearCardData() {
        val narrowNoBreakSpace = "\u202F"
        assertUnchanged(
            """
            eService VISA
            NIP nabywcy: 000-123-45-62
            KWOTA PLN 1${narrowNoBreakSpace}250,30
            DATA 23/11/2026 17:08
            Karta lojalnościowa: 2900000002079
            NR PARAGONU 00015824
            """.trimIndent(),
        )
        assertUnchanged("KARTA VISA\nNR TRANSAKCJI 00015824")
        assertUnchanged("EAN 2900000000070\nJabłka PLU 4015  1.250  4.99  6.24")
        assertUnchanged("Mąka ........ 2 SZT\nLICZBA POZYCJI ............ 12")
        assertUnchanged("23.11.2026  004214\n00-950\t22 123 45 66")
        assertUnchanged("KARTA\n23-11-2026 1234")
    }

    @Test
    fun keepsDccAmountsAndRateWhileRedactingTheCard() {
        val financialFields = "DCC  EUR 100,00   KURS 4,3215   PLN 432,15\nKWOTA: 100,00   4,3215   432,15 PLN"
        assertRedaction(
            "KARTA VISA: ************1234\n$financialFields\nDATA: 23.11.2026 18:04",
            "KARTA VISA: $REDACTED\n$financialFields\nDATA: 23.11.2026 18:04",
        )
    }

    @Test
    fun handlesLongRunsOfShortDigitGroups() {
        val groups = "1 ".repeat(16_000)
        assertUnchanged(groups)
        assertRedaction("KARTA\n$groups", "KARTA\n$REDACTED ")
        assertUnchanged("$groups\n1111")
        assertRedaction("KARTA\n${"*".repeat(16_000)}1234", "KARTA\n$REDACTED")
    }

    private fun assertUnchanged(text: String) = assertRedaction(text, text)

    private fun assertRedaction(input: String, expected: String) {
        val actual = PANRedactor.redact(input)
        assertEquals(expected, actual)
        assertEquals(expected, PANRedactor.redact(actual))
    }

    private companion object {
        const val REDACTED = "[REDACTED]"
    }
}
