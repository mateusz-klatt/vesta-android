package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import java.math.BigDecimal
import java.time.Instant
import java.time.YearMonth
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaBudgetScreenTest {
    @get:Rule val compose = createComposeRule()

    private val period = YearMonth.of(2030, 4)

    @Test
    fun showsMonthlyAmountsOptionalPaceAndReadOnlyCategoryLimits() {
        val monthly = sampleBudget().copy(
            summary = HestiaBudgetSummary(BigDecimal("100"), BigDecimal("105.25"), BigDecimal("-5.25")),
            pace = HestiaBudgetPace(HestiaBudgetPaceStatus.RunsOut, BigDecimal("122"), 23),
            categories = listOf(
                HestiaBudgetCategory(
                    categoryId = "sample-category",
                    name = "Sample category",
                    netSpending = BigDecimal("75"),
                    limit = HestiaBudgetCategoryLimit(BigDecimal("60"), BigDecimal("125.75"), isOver = true),
                    colorHue = 187,
                ),
                HestiaBudgetCategory(categoryId = null, name = null, netSpending = BigDecimal("30.25")),
            ),
            ledgerAsOf = Instant.parse("2030-04-04T07:15:00Z"),
        )
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(HestiaBudgetUi(HestiaBudgetContent.Loaded(monthly)), {}, {}, {}, {}, {})
            }
        }

        listOf(
            "April 2030", "Spent", "$105.25", "$100.00", "Remaining", "-$5.25", "Pace", "Over budget pace",
            "Projected month spend", "$122.00", "Budget runs out on day", "23", "Categories", "Sample category",
            "$75.00", "/ $60.00", "125%", "Uncategorised", "$30.25", "No limit", "Data as of",
        ).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithContentDescription("Budget used")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(1f, 0f..1f)))
        compose.onNodeWithContentDescription("Currency").assertDoesNotExist()
    }

    @Test
    fun navigatesAllowedMonthsCurrencyRefreshAndClose() {
        val state = mutableStateOf(HestiaBudgetUi(HestiaBudgetContent.Loaded(sampleBudget(currencies = listOf("USD", "EUR")))))
        var previous = 0
        var next = 0
        var refresh = 0
        var closed = false
        val currencies = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(
                    state = state.value,
                    onPreviousMonth = { previous++ },
                    onNextMonth = { next++ },
                    onSelectCurrency = { currency ->
                        currencies += currency
                        state.value = state.value.copy(
                            content = HestiaBudgetContent.Loaded(sampleBudget(currency, listOf("USD", "EUR"))),
                        )
                    },
                    onRefresh = { refresh++ },
                    onClose = { closed = true },
                )
            }
        }

        compose.onNodeWithContentDescription("Next month").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous month").performClick()
        compose.runOnIdle { state.value = state.value.copy(canGoNext = true) }
        compose.onNodeWithContentDescription("Next month").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Currency").performClick()
        compose.onNode(hasText("USD") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).assertIsSelected()
        compose.onNodeWithText("EUR").performClick()
        compose.onNodeWithContentDescription("Currency").performClick()
        compose.onNode(hasText("EUR") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).assertIsSelected()
        compose.onNodeWithText("USD").performClick()
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.onNodeWithText("No budget configured for this month.").assertIsDisplayed()
        compose.onNodeWithText("No categories").assertIsDisplayed()
        compose.onNodeWithText("Pace").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            assertEquals(1, previous)
            assertEquals(1, next)
            assertEquals(1, refresh)
            assertEquals(listOf("EUR", "USD"), currencies)
            assertTrue(closed)
        }
    }

    @Test
    fun retriesTemporaryFailuresAndOmitsRetryForPermissionDenial() {
        val state = mutableStateOf(HestiaBudgetUi())
        var retry = 0
        compose.setContent {
            MaterialTheme { HestiaBudgetScreen(state.value, {}, {}, {}, { retry++ }, {}) }
        }
        compose.onNodeWithText("Categories").assertDoesNotExist()
        compose.runOnIdle {
            state.value = HestiaBudgetUi(
                HestiaBudgetContent.Failed(R.string.hestia_budget_unavailable, R.string.hestia_budget_unavailable_message),
            )
        }
        compose.onNodeWithText("Budget unavailable").assertIsDisplayed()
        compose.onNodeWithText("The server’s budget module is not available right now.").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle {
            assertEquals(1, retry)
            state.value = HestiaBudgetUi(
                HestiaBudgetContent.Failed(R.string.hestia_budget_forbidden, retryable = false),
            )
        }
        compose.onNodeWithText("Not allowed").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
    }

    @Test
    fun monthLabelUsesWarsawGregorianCalendarWithLocalizedMonth() {
        assertEquals("April 2030", formatHestiaBudgetMonth(period, Locale.US))
        val thai = formatHestiaBudgetMonth(period, Locale.forLanguageTag("th-TH-u-nu-latn"))
        assertTrue(thai, thai.contains("2030") && thai.contains("เมษายน"))
    }

    private fun sampleBudget(currency: String = "USD", currencies: List<String> = listOf(currency)) = HestiaBudgetMonthly(
        period = period,
        currency = currency,
        availableCurrencies = currencies,
        summary = null,
        pace = null,
        categories = emptyList(),
    )
}
