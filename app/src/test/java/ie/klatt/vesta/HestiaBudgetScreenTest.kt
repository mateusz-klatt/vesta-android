package ie.klatt.vesta

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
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
                    netSpending = BigDecimal("15"),
                    limit = HestiaBudgetCategoryLimit(
                        BigDecimal("60"), BigDecimal("125.75"), isOver = true, spendingBasis = BigDecimal("75"),
                    ),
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
        compose.onNodeWithText("$15.00").assertDoesNotExist()
        compose.onNodeWithContentDescription("Currency").assertDoesNotExist()
        compose.onNodeWithText("Viewing a shared budget (read-only)").assertDoesNotExist()
    }

    @Test
    fun plnAmountsSeparateCodeFromDigitsAndOneOffRowsDoNotOpen() {
        val groceries = HestiaBudgetCategory(
            categoryId = "groceries",
            name = "Groceries",
            netSpending = BigDecimal("49.99"),
            limit = HestiaBudgetCategoryLimit(
                BigDecimal("200"), BigDecimal("24"), isOver = false, spendingBasis = BigDecimal("49.99"),
            ),
        )
        val oneOff = HestiaBudgetCategory(
            categoryId = null,
            name = "One-off repair",
            netSpending = BigDecimal("12.50"),
            isOneOff = true,
        )
        val opened = mutableListOf<HestiaBudgetCategory>()
        val monthly = sampleBudget(currency = "PLN").copy(
            summary = HestiaBudgetSummary(BigDecimal("200"), BigDecimal("49.99"), BigDecimal("150.01")),
            categories = listOf(groceries, oneOff),
        )
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(
                    HestiaBudgetUi(HestiaBudgetContent.Loaded(monthly)),
                    {}, {}, {}, {}, {}, onCategory = { opened += it },
                )
            }
        }
        compose.onAllNodesWithText("PLN\u00A049.99").assertCountEquals(2)
        compose.onNodeWithText("/ PLN\u00A0200.00").assertIsDisplayed()
        compose.onNodeWithText("PLN49.99", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Groceries").performClick()
        compose.onNodeWithText("One-off repair").performClick()
        compose.runOnIdle { assertEquals(listOf(groceries), opened) }
    }

    @Test
    fun showsRefundsAgainstTheLimitAndLabelsOlderLimitAmountsSeparately() {
        val monthly = sampleBudget().copy(categories = listOf(
            HestiaBudgetCategory(
                categoryId = "refunds",
                name = "Refunds",
                netSpending = BigDecimal("-5.00"),
                limit = HestiaBudgetCategoryLimit(
                    BigDecimal("100"), BigDecimal.ZERO, isOver = false, spendingBasis = BigDecimal("-25.50"),
                ),
            ),
            HestiaBudgetCategory(
                categoryId = "older",
                name = "Older category",
                netSpending = BigDecimal("40.00"),
                limit = HestiaBudgetCategoryLimit(BigDecimal("300"), BigDecimal("13"), isOver = false),
            ),
        ))
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(HestiaBudgetUi(HestiaBudgetContent.Loaded(monthly)), {}, {}, {}, {}, {})
            }
        }

        listOf("-$25.50", "/ $100.00", "Spent", "$40.00", "$300.00", "13%").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("/ $300.00").assertDoesNotExist()
    }

    @Test
    fun doneIsAtTheStartAndACategoryOpensFromItsRow() {
        val food = HestiaBudgetCategory(categoryId = "sample-food", name = "Sample food", netSpending = BigDecimal("75"))
        val opened = mutableListOf<HestiaBudgetCategory>()
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(
                    HestiaBudgetUi(HestiaBudgetContent.Loaded(sampleBudget().copy(categories = listOf(food)))),
                    {}, {}, {}, {}, {}, onCategory = { opened += it },
                )
            }
        }
        val done = compose.onNodeWithText("Done").fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithText("Budget").fetchSemanticsNode().boundsInRoot
        assertTrue(done.right <= title.left)
        compose.onNodeWithText("Sample food").performClick()
        compose.runOnIdle { assertEquals(listOf(food), opened) }
    }

    @Test
    fun delegatedReadOnlyBudgetShowsTheSharedBannerAndNoOwnerIdentity() {
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(
                    HestiaBudgetUi(HestiaBudgetContent.Loaded(sampleBudget()), sharedReadOnly = true),
                    {}, {}, {}, {}, {},
                )
            }
        }
        compose.onNodeWithText("Viewing a shared budget (read-only)").assertIsDisplayed()
        compose.onNodeWithText("April 2030").assertIsDisplayed()
        compose.onNodeWithText("fixture-owner", substring = true).assertDoesNotExist()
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
    fun showsTheTotalCardWithMonthlyBarsAndTheCatalogCardBelowTheBudgetCategories() {
        val overview = HestiaBudgetOverview(
            period = "2030-04",
            currencies = listOf(
                HestiaBudgetCurrencyTotal("USD", BigDecimal("42.50")),
                HestiaBudgetCurrencyTotal("EUR", BigDecimal("7")),
            ),
            categories = listOf(
                HestiaBudgetOverviewCategory("sample-food", "Sample food", "USD", BigDecimal("40.25")),
                HestiaBudgetOverviewCategory(null, null, "USD", BigDecimal("2.25")),
            ),
        )
        val catalog = listOf(
            HestiaBudgetCategoryDefinition("sample-food", "sample-food-internal", "Sample food label", colorHue = 120),
            HestiaBudgetCategoryDefinition("sample-idle", "Sample idle", archived = true),
            HestiaBudgetCategoryDefinition("sample-idle", "Sample duplicate"),
        )
        val months = listOf(
            HestiaBudgetChartMonth(YearMonth.of(2030, 3), BigDecimal("100"), BigDecimal("80")),
            HestiaBudgetChartMonth(YearMonth.of(2030, 4), BigDecimal("100"), BigDecimal("20.5")),
        )
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(
                    HestiaBudgetUi(
                        HestiaBudgetContent.Loaded(sampleBudget()),
                        analytics = HestiaBudgetAnalyticsContent.Loaded(HestiaBudgetAnalytics(overview, months)),
                        catalog = catalog,
                        catalogStatus = HestiaBudgetCatalogStatus.Loaded,
                    ),
                    {}, {}, {}, {}, {},
                )
            }
        }

        compose.onAllNodesWithText("Categories").assertCountEquals(2)
        listOf("Total", "2030-04", "USD", "$42.50", "EUR", "€7.00").forEach {
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(it))
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithContentDescription("2030-03 $80.00").assertIsDisplayed()
        compose.onNodeWithContentDescription("2030-04 $20.50").assertIsDisplayed()
        listOf("Sample food", "$40.25", "Uncategorised", "$2.25", "Sample idle").forEach {
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(it))
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("Sample food label").assertDoesNotExist()
        compose.onNodeWithText("Sample duplicate").assertDoesNotExist()
        compose.onNodeWithText("No categories").assertIsDisplayed()
    }

    @Test
    fun omitsBarsWithoutHistoryAndRetriesFailedAnalyticsThroughRefresh() {
        val state = mutableStateOf(
            HestiaBudgetUi(
                HestiaBudgetContent.Loaded(sampleBudget()),
                analytics = HestiaBudgetAnalyticsContent.Loaded(
                    HestiaBudgetAnalytics(HestiaBudgetOverview("2030-04", emptyList(), emptyList()), emptyList()),
                ),
                catalogStatus = HestiaBudgetCatalogStatus.Loaded,
            ),
        )
        var refresh = 0
        compose.setContent {
            MaterialTheme { HestiaBudgetScreen(state.value, {}, {}, {}, { refresh++ }, {}) }
        }
        compose.onNodeWithText("Total").assertIsDisplayed()
        compose.onNodeWithText("Spent").assertDoesNotExist()
        compose.onNode(hasContentDescription("2030-04", substring = true)).assertDoesNotExist()
        compose.onAllNodesWithText("No categories").assertCountEquals(2)

        compose.runOnIdle { state.value = state.value.copy(analytics = HestiaBudgetAnalyticsContent.Loading) }
        compose.onNodeWithText("Total").assertDoesNotExist()

        compose.runOnIdle {
            state.value = state.value.copy(
                analytics = HestiaBudgetAnalyticsContent.Failed(HestiaBudgetContent.Failed(R.string.hestia_network_unavailable)),
            )
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Try again"))
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { assertEquals(1, refresh) }
    }

    @Test
    fun aFailedOrLoadingCatalogIsNotShownAsCompleteCategoryData() {
        val analytics = HestiaBudgetAnalytics(
            HestiaBudgetOverview(
                "2030-04",
                listOf(HestiaBudgetCurrencyTotal("USD", BigDecimal("5"))),
                listOf(HestiaBudgetOverviewCategory("sample-food", "Sample food", "USD", BigDecimal("5"))),
            ),
            emptyList(),
        )
        val state = mutableStateOf(
            HestiaBudgetUi(
                HestiaBudgetContent.Loaded(sampleBudget()),
                analytics = HestiaBudgetAnalyticsContent.Loaded(analytics),
                catalog = listOf(HestiaBudgetCategoryDefinition("sample-stale", "Sample stale")),
                catalogStatus = HestiaBudgetCatalogStatus.Failed(HestiaBudgetContent.Failed(R.string.hestia_network_unavailable)),
            ),
        )
        var refresh = 0
        compose.setContent {
            MaterialTheme { HestiaBudgetScreen(state.value, {}, {}, {}, { refresh++ }, {}) }
        }
        compose.onNodeWithText("Total").assertIsDisplayed()
        compose.onAllNodesWithText("Categories").assertCountEquals(2)
        compose.onNodeWithText("Sample stale").assertDoesNotExist()
        compose.onNodeWithText("Sample food").assertDoesNotExist()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Try again"))
        compose.onNodeWithText("Could not reach Hestia over HTTPS. Check the address and network connection.").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle {
            assertEquals(1, refresh)
            state.value = state.value.copy(catalogStatus = HestiaBudgetCatalogStatus.Loading)
        }
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Sample stale").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(catalogStatus = HestiaBudgetCatalogStatus.Loaded) }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Sample stale"))
        compose.onNodeWithText("Sample stale").assertIsDisplayed()
    }

    @Test
    fun analyticsFinishingKeepsTheTransactionsAnchorInPlace() {
        val state = mutableStateOf(
            HestiaBudgetUi(
                HestiaBudgetContent.Loaded(sampleBudget()),
                analytics = HestiaBudgetAnalyticsContent.Loading,
                catalogStatus = HestiaBudgetCatalogStatus.Loaded,
            ),
        )
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(
                    state = state.value,
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectCurrency = {},
                    onRefresh = {},
                    onClose = {},
                    transactions = { Box(Modifier.fillMaxWidth().height(3000.dp).testTag("transactions")) },
                )
            }
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("transactions"))
        compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        val before = compose.onNodeWithTag("transactions").getUnclippedBoundsInRoot().top
        compose.onNodeWithText("Total").assertDoesNotExist()

        compose.runOnIdle {
            state.value = state.value.copy(
                analytics = HestiaBudgetAnalyticsContent.Loaded(
                    HestiaBudgetAnalytics(HestiaBudgetOverview("2030-04", emptyList(), emptyList()), emptyList()),
                ),
            )
        }
        compose.waitForIdle()
        assertEquals(before, compose.onNodeWithTag("transactions").getUnclippedBoundsInRoot().top)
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
