package ie.klatt.vesta

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

internal data class HestiaBudgetMonthly(
    val period: YearMonth,
    val currency: String,
    val availableCurrencies: List<String>,
    val summary: HestiaBudgetSummary?,
    val pace: HestiaBudgetPace?,
    val categories: List<HestiaBudgetCategory>,
    val currentMonth: YearMonth? = null,
    val ledgerAsOf: Instant? = null,
    val forecast: HestiaBudgetMonthForecast = HestiaBudgetMonthForecast.NotOffered,
    /** Null before 0.142.0, for another month than the current one, and without a savings account in this currency. */
    val runway: HestiaBudgetSavingsRunway? = null,
) {
    val isCurrentMonth: Boolean get() = period == currentMonth
}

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
) {
    /** The amount its row shows. */
    val displayedSpending: BigDecimal get() = limit?.spendingBasis ?: netSpending
}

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

/** What the month's answer says about its forecast. */
internal sealed interface HestiaBudgetMonthForecast {
    /** hestia is older than 0.111.0 and sends its earlier pace only. */
    data object NotOffered : HestiaBudgetMonthForecast

    /** An earlier month, or one without a budget. */
    data object None : HestiaBudgetMonthForecast
    data object TooLittleHistory : HestiaBudgetMonthForecast
    data class Available(val forecast: HestiaBudgetForecast) : HestiaBudgetMonthForecast
}

/** [Other] is something hestia added later. The figures still say it all. */
internal enum class HestiaBudgetForecastStatus { WithinBudget, RunsOut, AlreadyReached, NoBudget, Other }

/**
 * The rest of the month at the present pace, and the money on the accounts now.
 * Every figure is hestia's, so the web and both apps show the same ones. Vesta only works out
 * [HestiaBudgetSavings.atMonthEnd], and only for an older hestia that doesn't send it.
 */
internal data class HestiaBudgetForecast(
    val status: HestiaBudgetForecastStatus,
    /** Still expected this month. hestia counts it in the forecast, and "remaining now" doesn't have it yet. */
    val expectedIncome: BigDecimal,
    /** Paid already, but not booked by the bank yet. */
    val unsettled: BigDecimal,
    val fixedPayments: BigDecimal,
    val everydaySpending: BigDecimal,
    /** Left at the month end. Below zero, so much is missing. */
    val remaining: BigDecimal,
    /** The day of this month on which the budget runs out. */
    val exhaustionDay: Int? = null,
    val savings: HestiaBudgetSavings? = null,
)

/** One holder's part of [HestiaBudgetSavings]. */
internal data class HestiaBudgetSavingsShare(
    val holder: HestiaBudgetAccountHolder?,
    val leftNow: BigDecimal?,
    val stillToPay: BigDecimal?,
    val spare: BigDecimal?,
)

/** The money on the current accounts now, and what the rest of the month leaves of it. */
internal data class HestiaBudgetSavings(
    /** After card debt, and without income for the next month. Null while a balance or a card limit isn't known. */
    val leftNow: BigDecimal?,
    /** Everyday spending and fixed payments that still leave the accounts this month. */
    val stillToPay: BigDecimal?,
    /** On the last day of the month without further income. Only a forecast: below zero, nothing is missing yet. */
    val atMonthEnd: BigDecimal?,
    /** Above zero, so much can go to savings. */
    val spare: BigDecimal?,
    /** A balance is old, or an amount isn't known. */
    val isIncomplete: Boolean,
    val shares: List<HestiaBudgetSavingsShare>,
    val outlook: HestiaBudgetAccountsOutlook? = null,
) {
    /** Without any holder there is only the total. */
    val showsShares: Boolean get() = shares.any { it.holder != null }
}

/**
 * The accounts on every day until the month ends, with the expected income and with everyday spending within the budget.
 * hestia sends it from 0.141.0 on, once it knows the balances. Only with it is a spare below zero really missing.
 */
internal data class HestiaBudgetAccountsOutlook(
    val lowest: BigDecimal,
    /** The first day with the lowest balance. */
    val lowestOn: LocalDate,
    /** Less is missing than one day of everyday spending. */
    val isMinor: Boolean = false,
    val expectedIncome: BigDecimal? = null,
    /** What expected rent pays of a mortgage. */
    val rentCover: BigDecimal? = null,
    val everydaySpending: BigDecimal? = null,
)

/** For how many months the savings would pay for the usual spending if no income came in. Every figure is hestia's. */
internal data class HestiaBudgetSavingsRunway(
    val status: HestiaBudgetRunwayStatus,
    /** Null while no balance is known, which isn't the same as no savings. */
    val savings: BigDecimal?,
    /** The day of the oldest balance in [savings]. */
    val balanceDate: LocalDate?,
    /** The average of the complete months [from] to [to]. */
    val monthlySpending: BigDecimal?,
    /** With one decimal, and rounded down. Null without an estimate. */
    val months: BigDecimal?,
    val from: YearMonth?,
    val to: YearMonth?,
)

/** Only the first two have an estimate. A partial one can be wrong, because a balance or a transaction isn't up to date. */
internal enum class HestiaBudgetRunwayStatus { Available, Partial, NoBalance, NoHistory, NoSpending }

/** The money on the selected accounts now. Every amount comes from hestia: Vesta never adds accounts up. */
internal data class HestiaBudgetMoney(val sections: List<HestiaBudgetMoneySection>)

/** In the order in which Vesta shows them. */
internal enum class HestiaBudgetAccountKind { Current, CreditCard, Savings, Other }

internal data class HestiaBudgetAmount(val value: BigDecimal, val currency: String)

/** Whose account it is. hestia may add kinds later, so an unknown one keeps its own words. */
internal sealed interface HestiaBudgetAccountHolder {
    /** hestia adds up people whose names differ only in case, so they share a group here too. */
    val key: String

    data object Joint : HestiaBudgetAccountHolder {
        override val key = "joint"
    }

    data class Person(val name: String) : HestiaBudgetAccountHolder {
        override val key get() = "person ${name.lowercase(Locale.ROOT)}"
    }

    data class Other(val name: String) : HestiaBudgetAccountHolder {
        override val key get() = "other $name"
    }
}

internal data class HestiaBudgetAccount(
    /** hestia's own id. It never reaches the screen. */
    val id: String,
    val kind: HestiaBudgetAccountKind,
    val bankName: String,
    val product: String? = null,
    val maskedSuffix: String? = null,
    /** What is available, or what is owed on a credit card. Null when hestia can't tell. */
    val amount: HestiaBudgetAmount? = null,
    /** The bank gave this card's balance, but no limit is set in its currency, so hestia can't tell what is owed. */
    val lacksLimit: Boolean = false,
    /** Blocked by the bank, but not booked yet. */
    val held: HestiaBudgetAmount? = null,
    val fetchedAt: Instant? = null,
    val isStale: Boolean = false,
    val holder: HestiaBudgetAccountHolder? = null,
) {
    val title: String
        get() = listOfNotNull(
            listOfNotNull(bankName, product).filter { it.isNotEmpty() }.joinToString(" · "),
            maskedSuffix?.let { "…\u2060$it" }, // The word joiner keeps the digits on the line of the "…".
        ).joinToString(" ")
}

/** The accounts of one holder within a section, with hestia's subtotal for each currency. */
internal data class HestiaBudgetMoneyGroup(
    val holder: HestiaBudgetAccountHolder?,
    val totals: List<HestiaBudgetAmount>,
    val accounts: List<HestiaBudgetAccount>,
)

internal data class HestiaBudgetMoneySection(
    val kind: HestiaBudgetAccountKind,
    val totals: List<HestiaBudgetAmount>,
    /** An account here has no amount, so the totals leave it out. */
    val isIncomplete: Boolean,
    val groups: List<HestiaBudgetMoneyGroup>,
) {
    /** Without any holder there is nothing to tell the accounts apart by. */
    val showsHolders: Boolean get() = groups.any { it.holder != null }

    /** A subtotal of the only group, or of one account, would repeat the amount next to it. */
    fun showsSubtotal(group: HestiaBudgetMoneyGroup): Boolean = groups.size > 1 && group.accounts.size > 1
}
