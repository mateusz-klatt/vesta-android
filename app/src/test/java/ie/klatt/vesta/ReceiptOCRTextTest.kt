package ie.klatt.vesta

import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptOCRTextTest {
    @Test
    fun caseInsensitivePatternsMatchMixedCasePolishLetters() {
        val footer = receiptRegex("""^DZI[ĘE]KUJEMY\b""", ignoreCase = true)
        val total = receiptRegex("""^D[O0]\s+ZAP[L1IŁ]ATY$""", ignoreCase = true)
        val amount = receiptRegex("""^[0-9]+,[0-9]{2}\s+P[L1IŁ]N$""", ignoreCase = true)

        assertTrue(footer.containsMatchIn("Dziękujemy za zakupy"))
        assertTrue(total.matches("Do zapłaty"))
        assertTrue(amount.matches("10,00 Płn"))
    }
}
