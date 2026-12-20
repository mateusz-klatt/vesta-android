package ie.klatt.vesta

import java.math.BigDecimal
import java.time.Instant
import java.time.YearMonth

internal data class HestiaBudgetMonthly(
    val period: YearMonth,
    val currency: String,
    val availableCurrencies: List<String>,
    val summary: HestiaBudgetSummary?,
    val pace: HestiaBudgetPace?,
    val categories: List<HestiaBudgetCategory>,
    val currentMonth: YearMonth? = null,
    val ledgerAsOf: Instant? = null,
)

internal data class HestiaBudgetSummary(
    val startBudget: BigDecimal,
    val spent: BigDecimal,
    val remaining: BigDecimal,
)

internal enum class HestiaBudgetPaceStatus {
    Historical, NoBudget, AlreadyReached, NoPositivePace, RunsOut, WithinBudget, Unknown,
}

internal data class HestiaBudgetPace(
    val status: HestiaBudgetPaceStatus,
    val projectedMonthSpend: BigDecimal? = null,
    val exhaustionDay: Int? = null,
)

internal data class HestiaBudgetCategory(
    val categoryId: String?,
    val name: String?,
    val netSpending: BigDecimal,
    val limit: HestiaBudgetCategoryLimit? = null,
    val colorHue: Int? = null,
    val isOneOff: Boolean = false,
    val oneOffKey: String? = null,
)

internal data class HestiaBudgetCategoryLimit(
    val monthlyLimit: BigDecimal,
    val percentUsedFloor: BigDecimal,
    val isOver: Boolean,
    val spendingBasis: BigDecimal? = null,
)

/** One currency's totals from `GET /api/budget/analytics/overview`. */
internal data class HestiaBudgetCurrencyTotal(
    val currency: String,
    val netSpending: BigDecimal,
)

/** One category row from `GET /api/budget/analytics/overview`. */
internal data class HestiaBudgetOverviewCategory(
    val categoryId: String?,
    val name: String?,
    val currency: String,
    val netSpending: BigDecimal,
    val archived: Boolean = false,
    val isOneOff: Boolean = false,
    val oneOffKey: String? = null,
) {
    val id: String
        get() = oneOffKey ?: if (isOneOff) {
            "one-off:${categoryId ?: "uncategorised"}:${name.orEmpty()}:$currency"
        } else {
            "${categoryId ?: "uncategorised"}:$currency"
        }
}

internal data class HestiaBudgetOverview(
    val period: String,
    val currencies: List<HestiaBudgetCurrencyTotal>,
    val categories: List<HestiaBudgetOverviewCategory>,
)

/** One category from the `GET /api/budget/analytics/categories` catalog. */
internal data class HestiaBudgetCategoryDefinition(
    val id: String,
    val name: String? = null,
    val displayName: String? = null,
    val parentId: String? = null,
    val colorHue: Int? = null,
    val archived: Boolean = false,
) {
    val title: String? get() = displayName ?: name
}

/** Catalog hues keyed by category id; rows without a valid hue are left out. */
internal fun List<HestiaBudgetCategoryDefinition>.colorHues(): Map<String, Int> =
    mapNotNull { category -> category.colorHue?.let { category.id to it } }.toMap()

/** One month of `GET /api/budget/analytics/monthly-budget/charts` history. */
internal data class HestiaBudgetChartMonth(
    val period: YearMonth,
    val startBudget: BigDecimal,
    val spent: BigDecimal,
)

/** The month-scoped analytics shown below the monthly budget. */
internal data class HestiaBudgetAnalytics(
    val overview: HestiaBudgetOverview,
    val months: List<HestiaBudgetChartMonth>,
)
