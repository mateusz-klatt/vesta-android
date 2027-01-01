package ie.klatt.vesta

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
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
import androidx.compose.ui.test.isHeading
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun veryLargeTextPutsAmountsBelowTheirLabels() {
        val scale = mutableFloatStateOf(1f)
        val overview = HestiaBudgetOverview(
            "2030-04", emptyList(), listOf(HestiaBudgetOverviewCategory("sample", "Sample catalog", "USD", BigDecimal("40.25"))),
        )
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.floatValue)) {
                MaterialTheme {
                    HestiaBudgetScreen(
                        HestiaBudgetUi(
                            HestiaBudgetContent.Loaded(sampleBudget()),
                            analytics = HestiaBudgetAnalyticsContent.Loaded(HestiaBudgetAnalytics(overview, emptyList())),
                            catalogStatus = HestiaBudgetCatalogStatus.Loaded,
                        ),
                        {}, {}, {}, {}, {},
                    )
                }
            }
        }
        fun isBelow(amount: String, label: String): Boolean {
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(amount))
            fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
            return bounds(amount).top >= bounds(label).bottom
        }
        assertFalse(isBelow("$40.25", "Sample catalog"))
        scale.floatValue = 2f
        assertTrue(isBelow("$40.25", "Sample catalog"))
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

    @Test
    fun showsTheBalancesBelowTheSummaryByKindAndHolder() {
        val joint = HestiaBudgetAccount(
            id = "fixture-id-1", kind = HestiaBudgetAccountKind.Current, bankName = "Example Bank", product = "Everyday",
            maskedSuffix = "1234", amount = usd("4900"), held = usd("100"), fetchedAt = Instant.parse("2030-04-04T07:15:00Z"),
            holder = HestiaBudgetAccountHolder.Joint,
        )
        val stale = joint.copy(
            id = "fixture-id-2", product = null, maskedSuffix = null, amount = null, held = null, isStale = true,
            holder = HestiaBudgetAccountHolder.Person("Example Person"),
        )
        val card = joint.copy(
            id = "fixture-id-3", kind = HestiaBudgetAccountKind.CreditCard, product = "Card", maskedSuffix = "9999",
            amount = usd("321.09"), held = null, holder = null,
        )
        val cardWithoutLimit = card.copy(id = "fixture-id-5", maskedSuffix = "8888", amount = null, lacksLimit = true)
        val money = HestiaBudgetMoney(listOf(
            HestiaBudgetMoneySection(
                HestiaBudgetAccountKind.Current, listOf(usd("9000")), isIncomplete = true,
                groups = listOf(
                    HestiaBudgetMoneyGroup(HestiaBudgetAccountHolder.Joint, listOf(usd("4900")), listOf(joint)),
                    HestiaBudgetMoneyGroup(stale.holder, listOf(usd("4100")), listOf(stale, stale.copy(id = "fixture-id-4"))),
                ),
            ),
            HestiaBudgetMoneySection(
                HestiaBudgetAccountKind.CreditCard, listOf(usd("321.09")), isIncomplete = false,
                groups = listOf(HestiaBudgetMoneyGroup(null, emptyList(), listOf(card, cardWithoutLimit))),
            ),
        ))
        val monthly = sampleBudget().copy(ledgerAsOf = Instant.parse("2030-04-04T07:15:00Z"))
        val balances = mutableStateOf<HestiaBudgetBalances?>(HestiaBudgetBalances.Loaded(money))
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(
                    HestiaBudgetUi(HestiaBudgetContent.Loaded(monthly), balances = balances.value), {}, {}, {}, {}, {},
                )
            }
        }

        listOf(
            "Where the money is", "Current accounts", "Incomplete", "$9,000.00", "Joint",
            "Example Bank · Everyday …\u20601234", "$4,900.00", "$100.00 blocked", "Example Person", "$4,100.00",
            "Card debt", "Example Bank · Card …\u20609999", "Card limit not set",
        ).forEach { compose.onNodeWithText(it, substring = true).assertIsDisplayed() }
        compose.onAllNodesWithText("Out of date", substring = true).assertCountEquals(2)
        compose.onAllNodesWithText("No balance from the bank", substring = true).assertCountEquals(2)
        compose.onNodeWithText("fixture-id", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Not set").assertDoesNotExist()
        val summary = compose.onNodeWithText("Data as of").getUnclippedBoundsInRoot()
        val heading = compose.onNodeWithText("Where the money is").getUnclippedBoundsInRoot()
        val categories = compose.onNodeWithText("Categories").getUnclippedBoundsInRoot()
        assertTrue(summary.top < heading.top && heading.top < categories.top)

        balances.value = HestiaBudgetBalances.Failed
        compose.onNodeWithText("Account balances could not be loaded.").assertIsDisplayed()
        compose.onNodeWithText("Current accounts").assertDoesNotExist()
        balances.value = null
        compose.onNodeWithText("Where the money is").assertDoesNotExist()
    }

    @Test
    fun putsTheAmountBelowTheAccountWhenTheTextIsVeryLarge() {
        val money = oneAccount(amount = usd("120.50"))
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.floatValue)) {
                MaterialTheme { HestiaBudgetBalancesCard(HestiaBudgetBalances.Loaded(money), Locale.US) }
            }
        }

        assertEquals(bounds("Example Bank").top, bounds("$120.50").top)
        scale.floatValue = 2f
        assertTrue(bounds("$120.50").top >= bounds("Example Bank").bottom)
    }

    /** Beside the name, a long reason would leave no room for it. */
    @Test
    fun putsTheReasonForAMissingAmountBelowTheAccount() {
        compose.setContent {
            MaterialTheme { HestiaBudgetBalancesCard(HestiaBudgetBalances.Loaded(oneAccount(amount = null)), Locale.US) }
        }

        val name = bounds("Example Bank")
        val reason = bounds("No balance from the bank")
        assertEquals(name.left, reason.left)
        assertTrue(reason.top >= name.bottom)
    }

    private fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun oneAccount(amount: HestiaBudgetAmount?) = HestiaBudgetMoney(listOf(HestiaBudgetMoneySection(
        HestiaBudgetAccountKind.Current, emptyList(), isIncomplete = amount == null,
        groups = listOf(HestiaBudgetMoneyGroup(null, emptyList(), listOf(HestiaBudgetAccount(
            id = "fixture-id", kind = HestiaBudgetAccountKind.Current, bankName = "Example Bank", amount = amount,
        )))),
    )))

    @Test
    fun showsWhatIsLeftNowTheForecastAndWhatCanBeMovedToSavings() {
        val state = mutableStateOf(HestiaBudgetUi(HestiaBudgetContent.Loaded(forecastMonth(sampleForecast()))))
        compose.setContent { MaterialTheme { HestiaBudgetScreen(state.value, {}, {}, {}, {}, {}) } }
        fun shows(vararg texts: String) = texts.forEach {
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(it))
            compose.onNodeWithText(it).assertIsDisplayed()
        }

        /** A row reads as one element, so its amount can't be one of another row. */
        fun showsRows(vararg rows: Pair<String, String>) = rows.forEach { (label, amount) ->
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(label) and hasText(amount))
            compose.onNode(hasText(label) and hasText(amount)).assertIsDisplayed()
        }

        compose.onAllNodesWithText("Remaining now").assertCountEquals(2)
        compose.onAllNodesWithText("$47.50").assertCountEquals(2)
        shows("Forecast for the month end", "$32.80", "Within budget")
        showsRows(
            "Expected income" to "$2.50", "Not booked yet" to "-$1.20",
            "Fixed payments still due" to "-$6.00", "Everyday spending at this pace" to "-$10.00",
        )
        shows("Available on accounts now")
        showsRows(
            "$110.00" to "Left, not counting next month's income", "Expected spending" to "$28.00",
            "Forecast for Apr 30 without further income" to "$82.00", "You can move to savings" to "$82.00",
        )
        compose.onAllNodesWithText("$82.00").assertCountEquals(1)
        val tops = listOf("Forecast for the month end", "Available on accounts now", "Categories").map { bounds(it).top }
        assertEquals(tops.sorted(), tops)
        compose.onNodeWithText("Pace").assertDoesNotExist()
        compose.onNodeWithText("Budget runs out on day").assertDoesNotExist()

        compose.runOnIdle {
            state.value = HestiaBudgetUi(HestiaBudgetContent.Loaded(forecastMonth(sampleForecast().copy(
                status = HestiaBudgetForecastStatus.RunsOut,
                expectedIncome = BigDecimal.ZERO,
                unsettled = BigDecimal("0.00"),
                remaining = BigDecimal("-3.21"),
                exhaustionDay = 28,
                savings = null,
            ))))
        }
        shows("-$3.21", "Over budget pace")
        showsRows("Budget runs out on day" to "28")
        // A step of nothing explains nothing.
        listOf("Not booked yet", "Expected income", "Available on accounts now").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }

    @Test
    fun saysWhyThereIsNoForecastAndKeepsThePaceOfAnOlderHestia() {
        val pace = HestiaBudgetPace(HestiaBudgetPaceStatus.WithinBudget)
        val state = mutableStateOf(sampleBudget())
        compose.setContent {
            MaterialTheme { HestiaBudgetScreen(HestiaBudgetUi(HestiaBudgetContent.Loaded(state.value)), {}, {}, {}, {}, {}) }
        }
        fun show(forecast: HestiaBudgetMonthForecast) =
            compose.runOnIdle { state.value = forecastMonth(forecast).copy(pace = pace) }

        show(HestiaBudgetMonthForecast.TooLittleHistory)
        compose.onNodeWithText("Too little history for a forecast").assertIsDisplayed()
        compose.onNodeWithText("Pace").assertDoesNotExist()
        show(HestiaBudgetMonthForecast.None)
        compose.onNodeWithText("Forecast for the month end").assertDoesNotExist()
        compose.onNodeWithText("Pace").assertDoesNotExist()
        show(HestiaBudgetMonthForecast.NotOffered)
        compose.onNodeWithText("Forecast for the month end").assertDoesNotExist()
        compose.onNodeWithText("Pace").assertIsDisplayed()
    }

    /** As on the iPhone: only the amounts that lead to the forecast step back. */
    @Test
    fun labelsAndAmountsHaveTheNormalColourExceptInTheForecast() {
        val isForecast = mutableStateOf(true)
        val formats = BudgetFormats(Locale.US, "USD")
        compose.setContent {
            MaterialTheme {
                if (isForecast.value) {
                    HestiaBudgetForecastCard(sampleForecast().copy(exhaustionDay = 28), BigDecimal("47.50"), formats)
                } else {
                    HestiaBudgetSavingsCard(sampleSavings.copy(outlook = shortfall.outlook), january, formats)
                }
            }
        }
        val secondary = lightColorScheme().onSurfaceVariant
        assertEquals(
            listOf("Within budget", "28", "$47.50", "$2.50", "-$1.20", "-$6.00", "-$10.00"), textsIn(secondary),
        )

        isForecast.value = false
        compose.onNodeWithText("How it adds up").performClick()
        val (note, others) = textsIn(secondary).partition { it.startsWith("What is left") }
        assertEquals(1, note.size)
        assertEquals(
            listOf(
                "Left, not counting next month's income", "You can move to savings",
                "\u2068$115.00\u2069 − \u2068$18.00\u2069", "\u2068-$5.00\u2069 − \u2068$10.00\u2069",
            ),
            others,
        )
    }

    @Test
    fun aForecastBelowZeroIsNotRedAndNeedsNoTransferWithinTheBudget() {
        val savings = mutableStateOf(forecastBelowZero)
        showSavings { savings.value }
        showsRow("$500.00", "Left, not counting next month's income")
        showsRow("Expected spending", "$800.00")
        showsRow("Forecast for Jan 31 without further income", "-$300.00")
        compose.onNodeWithText(noTransfer).assertIsDisplayed()
        assertEquals(emptyList<String>(), redTexts())
        listOf("Incomplete", "You can move to savings").forEach { compose.onNodeWithText(it).assertDoesNotExist() }

        // hestia before 0.141.0 sends the same forecast as the spare, and says nothing about the days until then.
        savings.value = forecastBelowZero.copy(spare = BigDecimal("-300"), outlook = null)
        showsRow("Forecast for Jan 31 without further income", "-$300.00")
        listOf(noTransfer, "short").forEach { compose.onNodeWithText(it, substring = true).assertDoesNotExist() }
        assertEquals(emptyList<String>(), redTexts())
    }

    @Test
    fun aShortfallNamesItsDayAndIsRedUnlessItIsMinor() {
        val savings = mutableStateOf(shortfall)
        showSavings { savings.value }
        val sentence = "On Jan 22 you may be $100.00 short even if you stay within budget."
        showsRow("Forecast for Jan 31 without further income", "-$500.00")
        assertEquals(listOf(sentence), redTexts())
        val tops = listOf("Available on accounts now", "$500.00", "Expected spending", "-$500.00", sentence, "How it adds up")
            .map { bounds(it).top }
        assertEquals(tops.sorted(), tops)

        savings.value = shortfall.copy(outlook = shortfall.outlook?.copy(isMinor = true))
        compose.onNodeWithText(sentence).assertIsDisplayed()
        assertEquals(emptyList<String>(), redTexts())

        for (amount in listOf("0.004", "0.00001")) {
            savings.value = shortfall.copy(spare = BigDecimal("-$amount"))
            compose.onNodeWithText("On Jan 22 you may be $$amount short even if you stay within budget.").assertIsDisplayed()
        }
    }

    @Test
    fun anAmountBelowZeroNowIsRed() {
        showSavings { forecastBelowZero.copy(leftNow = BigDecimal("-12.50")) }
        showsRow("-$12.50", "Left, not counting next month's income")
        assertEquals(listOf("-$12.50"), redTexts())
    }

    @Test
    fun howItAddsUpOpensOnRequest() {
        val savings = mutableStateOf(shortfall)
        showSavings { savings.value }
        fun part(action: SemanticsPropertyKey<*>) =
            compose.onNode(hasText("How it adds up") and SemanticsMatcher.keyIsDefined(action))
        val note = compose.onNodeWithText("What is left is the current accounts minus card debt", substring = true)

        compose.onNodeWithText("Available on accounts now").assert(isHeading())
        note.assertDoesNotExist()
        compose.onNodeWithText("Covered by rent").assertDoesNotExist()
        part(SemanticsActions.Expand).performClick()
        note.assertIsDisplayed()
        showsRow("Lowest projected balance with expected income · Jan 22", "-$100.00")
        showsRow("Expected income", "$450.00")
        showsRow("Covered by rent", "$200.00")
        showsRow("Everyday spending within budget", "$400.00")

        // An income of nothing explains nothing. What the budget leaves for everyday spending can be nothing.
        savings.value = shortfall.copy(outlook = shortfall.outlook?.copy(
            expectedIncome = BigDecimal("0.00"), rentCover = null, everydaySpending = BigDecimal("0"),
        ))
        showsRow("Everyday spending within budget", "$0.00")
        listOf("Expected income", "Covered by rent").forEach { compose.onNodeWithText(it).assertDoesNotExist() }

        // An older hestia has none of it.
        savings.value = shortfall.copy(outlook = null)
        listOf("Lowest projected", "Everyday spending").forEach {
            compose.onNodeWithText(it, substring = true).assertDoesNotExist()
        }
        part(SemanticsActions.Collapse).performClick()
        note.assertDoesNotExist()
    }

    @Test
    fun whoseMoneyItIsNeedsAtLeastOneHolder() {
        val savings = mutableStateOf(sampleSavings)
        showSavings { savings.value }
        compose.onNodeWithText("Joint").assertDoesNotExist()
        compose.onNodeWithText("How it adds up").performClick()
        showsRow("Joint", "$97.00", "\u2068$115.00\u2069 − \u2068$18.00\u2069")
        showsRow("Ben", "-$15.00", "\u2068-$5.00\u2069 − \u2068$10.00\u2069")
        showsRow("Not set", "Incomplete")
        compose.onAllNodesWithText(" − ", substring = true).assertCountEquals(2)
        assertEquals(emptyList<String>(), redTexts())

        // Without any holder there is only the total.
        savings.value = sampleSavings.copy(shares = listOf(share(null, "110", "28", "82")))
        listOf("Not set", "Joint").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }

    /** Beside a name, the two amounts would break it inside a word long before the rows stack. */
    @Test
    fun theTwoAmountsLeaveTheNameItsRoom() {
        val aleksandra = share(HestiaBudgetAccountHolder.Person("Aleksandra"), "14000", "11800", "2200")
        val scale = mutableFloatStateOf(1.3f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.floatValue)) {
                MaterialTheme {
                    Box(Modifier.width(290.dp)) {
                        HestiaBudgetSavingsCard(
                            sampleSavings.copy(shares = listOf(aleksandra)), january, BudgetFormats(Locale.US, "USD"),
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("How it adds up").performClick()
        fun part(text: String) = compose.onNodeWithText(text, substring = true, useUnmergedTree = true)
        fun edges(text: String) = part(text).getUnclippedBoundsInRoot()

        assertEquals(1, part("Aleksandra").fetchSemanticsNode().textLayout().lineCount)
        assertEquals(edges("$2,200.00").right.value, edges(" − ").right.value, 1f)

        scale.floatValue = 2f
        assertEquals(edges("Aleksandra").left.value, edges(" − ").left.value, 1f)
    }

    /** Left to itself, text with Arabic currency letters would put the second amount first. */
    @Test
    fun twoAmountsWithAMinusKeepTheirOrderInArabic() {
        val savings = forecastBelowZero.copy(shares = listOf(share(HestiaBudgetAccountHolder.Joint, "97", "15", "82")))
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme {
                    HestiaBudgetSavingsCard(savings, january, BudgetFormats(Locale.forLanguageTag("ar-EG"), "EGP"))
                }
            }
        }
        compose.onNodeWithText("How it adds up").performClick()
        val layout = compose.onNodeWithText(" − ", substring = true, useUnmergedTree = true).fetchSemanticsNode().textLayout()
        val text = layout.layoutInput.text.text
        fun left(amount: String) = layout.getBoundingBox(text.indexOf(amount)).left
        assertTrue(text, left("٩٧") < left("−") && left("−") < left("١٥"))
    }

    @Test
    fun theForecastNamesTheLastDayOfTheShownMonth() {
        val month = mutableStateOf(january)
        compose.setContent {
            MaterialTheme { HestiaBudgetSavingsCard(forecastBelowZero, month.value, BudgetFormats(Locale.US, "USD")) }
        }
        mapOf("2030-01" to "Jan 31", "2030-04" to "Apr 30", "2030-02" to "Feb 28", "2028-02" to "Feb 29").forEach { (shown, day) ->
            month.value = YearMonth.parse(shown)
            compose.onNodeWithText("Forecast for $day without further income").assertIsDisplayed()
        }
    }

    /** In the order and with the month's name of the language, and always in hestia's calendar. */
    @Test
    fun aDayIsWrittenInTheLanguageOfTheApp() {
        fun day(language: String) = BudgetFormats(Locale.forLanguageTag(language), "PLN").day(LocalDate.of(2030, 1, 31))
        assertEquals("31 sty", day("pl"))
        assertEquals("31 Jan", day("en-GB"))
        assertEquals("۳۱ ژانویه", day("fa"))
    }

    @Test
    fun showsForHowManyMonthsTheSavingsLast() {
        val runway = mutableStateOf(sampleRunway)
        showRunway { runway.value }
        compose.onNodeWithText(runwayTitle).assert(isHeading())
        showsRow("Savings · Jan 2", "$6,000.00")
        showsRow("Average monthly spending (Oct 2029 – Dec 2029)", "$2,000.00")
        val tops = listOf(runwayTitle, "3.0", "$6,000.00", "$2,000.00", runwayNote).map { bounds(it).top }
        assertEquals(tops.sorted(), tops)
        assertEquals("Everything else has the normal colour", listOf(runwayNote), textsIn(lightColorScheme().onSurfaceVariant))
        compose.onNodeWithText("Incomplete").assertDoesNotExist()

        runway.value = sampleRunway.copy(status = HestiaBudgetRunwayStatus.Partial)
        listOf("3.0", "Incomplete", runwayNote).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        assertEquals(emptyList<String>(), redTexts())

        // Nothing stands for a date that hestia doesn't send, or that Vesta can't read.
        runway.value = sampleRunway.copy(balanceDate = null, from = null)
        showsRow("Savings", "$6,000.00")
        listOf(" · ", "Average").forEach { compose.onNodeWithText(it, substring = true).assertDoesNotExist() }
    }

    @Test
    fun savingsWithoutAnEstimateSayWhyAndShowWhatIsKnown() {
        val runway = mutableStateOf(sampleRunway)
        showRunway { runway.value }
        fun shows(status: HestiaBudgetRunwayStatus, reason: String, savings: String?, spending: String?) {
            runway.value = sampleRunway.copy(
                status = status, savings = savings?.toBigDecimal(), monthlySpending = spending?.toBigDecimal(), months = null,
            )
            compose.onNodeWithText(reason).assertIsDisplayed()
            savings?.let { showsRow("Savings · Jan 2", "$$it.00") }
            spending?.let { showsRow("Average monthly spending (Oct 2029 – Dec 2029)", "$$it.00") }
            compose.onAllNodesWithText("$", substring = true).assertCountEquals(listOfNotNull(savings, spending).size)
            listOf("0.0", "Incomplete", runwayNote).forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        }

        // No balance isn't a balance of zero.
        shows(HestiaBudgetRunwayStatus.NoBalance, "No balance from the bank", savings = null, spending = "900")
        shows(
            HestiaBudgetRunwayStatus.NoHistory, "Not enough history: three complete months are needed.",
            savings = "600", spending = null,
        )
        shows(HestiaBudgetRunwayStatus.NoSpending, "No spending was recorded in these months.", savings = "600", spending = "0")
        assertEquals(emptyList<String>(), redTexts())
    }

    @Test
    fun theSavingsStandBelowTheAccountsOrBelowTheForecast() {
        val savings = mutableStateOf<HestiaBudgetSavings?>(sampleSavings)
        compose.setContent {
            // At half the size, everything fits on the screen.
            CompositionLocalProvider(LocalDensity provides Density(0.5f)) {
                MaterialTheme {
                    val month = forecastMonth(sampleForecast().copy(savings = savings.value)).copy(runway = sampleRunway)
                    HestiaBudgetScreen(HestiaBudgetUi(HestiaBudgetContent.Loaded(month)), {}, {}, {}, {}, {})
                }
            }
        }
        fun isInOrder(vararg titles: String) = titles.map { bounds(it).top }.let { assertEquals(it.sorted(), it) }
        isInOrder("Forecast for the month end", "Available on accounts now", runwayTitle, "Categories")

        savings.value = null
        compose.onNodeWithText("Available on accounts now").assertDoesNotExist()
        isInOrder("Forecast for the month end", runwayTitle, "Categories")
    }

    /** hestia has rounded the number, so it stays as it is. */
    @Test
    fun theNumberOfMonthsAndTheirNamesAreWrittenInTheLanguageOfTheApp() {
        fun texts(language: String) = BudgetFormats(Locale.forLanguageTag(language), "PLN").let { formats ->
            listOf("3.0", "12.5").map { formats.oneDecimal.format(BigDecimal(it)) } +
                listOf("2026-11", "2027-01").map { formats.month(YearMonth.parse(it)) }
        }
        assertEquals(listOf("3,0", "12,5", "lis 2026", "sty 2027"), texts("pl"))
        assertEquals(listOf("3.0", "12.5", "Nov 2026", "Jan 2027"), texts("en"))
    }

    @Test
    fun aMonthWithoutABudgetSaysSo() {
        compose.setContent {
            MaterialTheme {
                HestiaBudgetForecastCard(
                    sampleForecast().copy(status = HestiaBudgetForecastStatus.NoBudget), null, BudgetFormats(Locale.US, "USD"),
                )
            }
        }
        compose.onNodeWithText("No budget", substring = true).assertIsDisplayed()
    }

    @Test
    fun anUnknownBalanceIsExplainedInsteadOfAnAmount() {
        val savings = mutableStateOf(
            HestiaBudgetSavings(
                leftNow = null, stillToPay = BigDecimal("28"), atMonthEnd = null, spare = null,
                isIncomplete = true, shares = emptyList(),
            ),
        )
        showSavings { savings.value }
        compose.onNodeWithText("Unknown: an account balance, card limit, or up-to-date transaction list is missing")
            .assertIsDisplayed()
        compose.onNodeWithText("Incomplete").assertIsDisplayed()
        showsRow("Expected spending", "$28.00")
        listOf("Left, not", "Forecast for", "transfer", "short").forEach {
            compose.onNodeWithText(it, substring = true).assertDoesNotExist()
        }

        savings.value = savings.value.copy(stillToPay = null)
        compose.onNodeWithText("$", substring = true).assertDoesNotExist()
    }

    private val january = YearMonth.of(2030, 1)

    private val noTransfer = "No transfer needed if you stay within budget and income arrives on time."

    /** More is spent than the accounts hold, but the budget prevents that. */
    private val forecastBelowZero = HestiaBudgetSavings(
        leftNow = BigDecimal("500"), stillToPay = BigDecimal("800"), atMonthEnd = BigDecimal("-300"),
        spare = BigDecimal("0"), isIncomplete = false, shares = emptyList(),
        outlook = HestiaBudgetAccountsOutlook(BigDecimal("0"), january.atEndOfMonth()),
    )
    private val shortfall = HestiaBudgetSavings(
        leftNow = BigDecimal("500"), stillToPay = BigDecimal("1000"), atMonthEnd = BigDecimal("-500"),
        spare = BigDecimal("-100"), isIncomplete = false, shares = emptyList(),
        outlook = HestiaBudgetAccountsOutlook(
            lowest = BigDecimal("-100"), lowestOn = january.atDay(22),
            expectedIncome = BigDecimal("450"), rentCover = BigDecimal("200"), everydaySpending = BigDecimal("400"),
        ),
    )
    private val sampleSavings = HestiaBudgetSavings(
        leftNow = BigDecimal("110"), stillToPay = BigDecimal("28"), atMonthEnd = BigDecimal("82"), spare = BigDecimal("82"),
        isIncomplete = false,
        shares = listOf(
            share(HestiaBudgetAccountHolder.Joint, "115", "18", "97"),
            share(HestiaBudgetAccountHolder.Person("Ben"), "-5", "10", "-15"),
            share(null, null, "0", null),
        ),
    )

    private val runwayTitle = "Savings cover this many months of spending"

    private val runwayNote = "No income is counted, so no salary, rent or benefit. Loan instalments count in full."

    private val sampleRunway = HestiaBudgetSavingsRunway(
        status = HestiaBudgetRunwayStatus.Available,
        savings = BigDecimal("6000"), balanceDate = january.atDay(2), monthlySpending = BigDecimal("2000"),
        months = BigDecimal("3.0"), from = YearMonth.of(2029, 10), to = YearMonth.of(2029, 12),
    )

    private fun share(holder: HestiaBudgetAccountHolder?, leftNow: String?, stillToPay: String?, spare: String?) =
        HestiaBudgetSavingsShare(holder, leftNow?.toBigDecimal(), stillToPay?.toBigDecimal(), spare?.toBigDecimal())

    private fun showSavings(savings: () -> HestiaBudgetSavings) = compose.setContent {
        MaterialTheme { HestiaBudgetSavingsCard(savings(), january, BudgetFormats(Locale.US, "USD")) }
    }

    private fun showRunway(runway: () -> HestiaBudgetSavingsRunway) = compose.setContent {
        MaterialTheme { HestiaBudgetRunwayCard(runway(), BudgetFormats(Locale.US, "USD")) }
    }

    /** These texts are read as one element. */
    private fun showsRow(vararg texts: String) {
        compose.onNode(texts.map { hasText(it) }.reduce { all, text -> all and text }).assertIsDisplayed()
    }

    private fun SemanticsNode.textLayout(): TextLayoutResult = buildList {
        config[SemanticsActions.GetTextLayoutResult].action?.invoke(this)
    }.single()

    private fun redTexts(): List<String> = textsIn(lightColorScheme().error)

    /** Everything on the screen in this colour, from top to bottom. */
    private fun textsIn(color: Color): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.textLayout().layoutInput }
            .filter { it.style.color == color }.map { it.text.text }

    private fun sampleForecast() = HestiaBudgetForecast(
        status = HestiaBudgetForecastStatus.WithinBudget,
        expectedIncome = BigDecimal("2.50"),
        unsettled = BigDecimal("1.20"),
        fixedPayments = BigDecimal("6"),
        everydaySpending = BigDecimal("10"),
        remaining = BigDecimal("32.80"),
        savings = sampleSavings,
    )

    private fun forecastMonth(forecast: HestiaBudgetForecast) = forecastMonth(HestiaBudgetMonthForecast.Available(forecast))

    private fun forecastMonth(forecast: HestiaBudgetMonthForecast) = sampleBudget().copy(
        summary = HestiaBudgetSummary(BigDecimal("80"), BigDecimal("32.50"), BigDecimal("47.50")),
        currentMonth = period,
        forecast = forecast,
    )

    @Test
    fun ordersCategoriesByTheAmountTheirRowsShow() {
        fun category(name: String, spent: String, basis: String? = null) = HestiaBudgetCategory(
            categoryId = name, name = name, netSpending = BigDecimal(spent),
            limit = basis?.let { HestiaBudgetCategoryLimit(BigDecimal("500"), BigDecimal("10"), false, BigDecimal(it)) },
        )
        val monthly = sampleBudget().copy(
            categories = listOf(category("Least", "-5"), category("Middle", "40"), category("Most", "1", basis = "90")),
        )
        compose.setContent {
            MaterialTheme {
                HestiaBudgetScreen(HestiaBudgetUi(HestiaBudgetContent.Loaded(monthly)), {}, {}, {}, {}, {})
            }
        }

        val tops = listOf("Most", "Middle", "Least").map { compose.onNodeWithText(it).getUnclippedBoundsInRoot().top }
        assertEquals(tops.sorted(), tops)
    }

    private fun usd(value: String) = HestiaBudgetAmount(BigDecimal(value), "USD")

    private fun sampleBudget(currency: String = "USD", currencies: List<String> = listOf(currency)) = HestiaBudgetMonthly(
        period = period,
        currency = currency,
        availableCurrencies = currencies,
        summary = null,
        pace = null,
        categories = emptyList(),
    )
}
