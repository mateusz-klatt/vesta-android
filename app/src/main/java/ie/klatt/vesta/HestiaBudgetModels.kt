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
)
