package ie.klatt.vesta

import java.math.BigDecimal
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HestiaMoneyFormatTest {
    private fun format(locale: Locale, code: String, amount: String) =
        hestiaMoneyFormat(locale, code)?.invoke(BigDecimal(amount))?.replace(' ', ' ')

    @Test
    fun aCurrencyCodeIsSeparatedFromTheDigits() {
        assertEquals("PLN 49.99", format(Locale.US, "PLN", "49.99"))
        assertEquals("$49.99", format(Locale.US, "USD", "49.99"))
        assertEquals("49,99 zł", format(Locale.forLanguageTag("pl"), "PLN", "49.99"))
    }

    @Test
    fun theCurrencyDecidesTheFractionDigits() {
        assertEquals("¥50", format(Locale.US, "JPY", "50"))
        assertEquals("12.5 XXX", format(Locale.US, "XXX", "12.5"))
    }

    @Test
    fun numeralsThatAreNotDecimalDigitsKeepTheCurrencyAndItsPrecision() {
        for (tag in listOf("en-US-u-nu-roman", "zh-Hant-TW-u-nu-hantfin")) {
            val text = checkNotNull(format(Locale.forLanguageTag(tag), "PLN", "49.99"))
            assertTrue(text, "PLN" in text && text.length > "PLN ".length)
        }
    }

    @Test
    fun anExactAmountIsNotRounded() {
        fun exact(code: String, amount: String) =
            hestiaMoneyFormat(Locale.US, code, ReceiptMoneyDecimals)?.invoke(BigDecimal(amount))?.replace('\u00a0', ' ')

        assertEquals("PLN 0.004", exact("PLN", "0.004"))
        assertEquals("PLN 5.50", exact("PLN", "5.5"))
        assertEquals("¥1.5", exact("JPY", "1.5"))
        assertEquals("¥50", exact("JPY", "50"))
    }

    @Test
    fun anUnknownCodeHasNoFormat() {
        assertNull(hestiaMoneyFormat(Locale.US, "ZZZ"))
    }

    @Test
    fun amountsUseTransactionCurrencyAndKeepUnknownCurrencyCodes() {
        assertEquals("¥25", formatHestiaTransactionMoney(BigDecimal("25"), "JPY", Locale.US))
        assertEquals("4.50 XQQ", formatHestiaTransactionMoney(BigDecimal("4.50"), "XQQ", Locale.US))
    }
}
