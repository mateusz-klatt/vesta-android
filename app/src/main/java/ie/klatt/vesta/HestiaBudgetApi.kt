package ie.klatt.vesta

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** An installed device credential admitted for the actor's own budget or a delegated read-only budget. */
internal class HestiaBudgetAccess private constructor(
    internal val credential: HestiaDeviceCredential,
    internal val canViewReceiptLinks: Boolean,
) {
    companion object {
        fun from(credential: HestiaDeviceCredential, authorization: HestiaDeviceAuthorization): HestiaBudgetAccess? =
            if (authorization.allowsBudget(credential) && credential.token != authorization.session.bearerToken) {
                HestiaBudgetAccess(credential, "budget.receipts.match" in authorization.receiptGrants(credential))
            } else {
                null
            }
    }
}

internal enum class HestiaDeviceTokenDenial { Expired, Invalid }

internal enum class HestiaBudgetFailureKind {
    Unauthorized, Forbidden, Unavailable, InvalidRequest, Redirect, Network, InvalidResponse,
}

internal class HestiaBudgetFailure(
    val kind: HestiaBudgetFailureKind,
    val tokenDenial: HestiaDeviceTokenDenial? = null,
) : Exception(kind.name)

internal class HestiaBudgetApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun monthlyBudget(
        access: HestiaBudgetAccess,
        period: YearMonth? = null,
        currency: String? = null,
        isCurrent: () -> Boolean,
    ): HestiaBudgetMonthly {
        if ((period != null && period.year !in 1900..9999) ||
            (currency != null && !BudgetCurrency.matches(currency))
        ) {
            requireCurrentBudget(isCurrent)
            throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidRequest)
        }
        val query = buildMap {
            period?.let { put("period", it.toString()) }
            currency?.let { put("currency", it) }
        }
        return month(access, query, BudgetOutlookContract, isCurrent)
            ?: month(access, query, BudgetForecastContract, isCurrent)
            // hestia is older than the forecast. It still has the month without one.
            ?: month(access, query, contractVersion = null, isCurrent)
            ?: throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidRequest)
    }

    /** Null when hestia refuses the contract version. */
    private suspend fun month(
        access: HestiaBudgetAccess,
        query: Map<String, String>,
        contractVersion: String?,
        isCurrent: () -> Boolean,
    ): HestiaBudgetMonthly? = requestBudget(access, MonthlyBudgetPath, isCurrent, query, contractVersion) { response ->
        when {
            response.status == 200 -> response.json().budgetMonthly()
            response.status == 400 && response.errorCode() == "budget_analytics_contract_version_invalid" -> null
            else -> throw response.budgetFailure()
        }
    }

    suspend fun categoryCatalog(access: HestiaBudgetAccess, isCurrent: () -> Boolean): List<HestiaBudgetCategoryDefinition> =
        readBudget(access, BudgetCategoriesPath, isCurrent, decode = JsonObject::budgetCategoryCatalog)

    suspend fun overview(
        access: HestiaBudgetAccess,
        period: YearMonth,
        currency: String,
        isCurrent: () -> Boolean,
    ): HestiaBudgetOverview {
        requireValidAnalyticsQuery(period, currency, isCurrent)
        val query = mapOf("period" to period.toString(), "currency" to currency)
        return readBudget(access, BudgetOverviewPath, isCurrent, query) { it.budgetOverview(period, currency) }
    }

    suspend fun monthlyCharts(
        access: HestiaBudgetAccess,
        period: YearMonth,
        currency: String,
        history: Int = BudgetChartHistory,
        isCurrent: () -> Boolean,
    ): List<HestiaBudgetChartMonth> {
        requireValidAnalyticsQuery(period, currency, isCurrent)
        if (history != 6 && history != 12) {
            requireCurrentBudget(isCurrent)
            throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidRequest)
        }
        val query = mapOf("period" to period.toString(), "currency" to currency, "history" to history.toString())
        return readBudget(access, BudgetChartsPath, isCurrent, query) { it.budgetChartMonths(period, currency) }
    }

    /** Null when this hestia doesn't offer the balances. */
    suspend fun money(access: HestiaBudgetAccess, isCurrent: () -> Boolean): HestiaBudgetMoney? =
        requestBudget(access, BudgetMoneyPath, isCurrent, contractVersion = BudgetMoneyContract) { response ->
            when (response.status) {
                200 -> response.json().budgetMoneyOnAccounts()
                // Before 0.109.0 hestia refuses the route it doesn't know with the same 403 as a withdrawn permission,
                // so here that status says nothing about access. The other budget reads still do.
                403, 404 -> null
                else -> throw response.budgetFailure()
            }
        }

    private suspend fun requireValidAnalyticsQuery(period: YearMonth, currency: String, isCurrent: () -> Boolean) {
        if (period.year !in 1900..9999 || !BudgetCurrency.matches(currency)) {
            requireCurrentBudget(isCurrent)
            throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidRequest)
        }
    }

    private suspend fun <T> readBudget(
        access: HestiaBudgetAccess,
        path: String,
        isCurrent: () -> Boolean,
        query: Map<String, String> = emptyMap(),
        decode: (JsonObject) -> T,
    ): T = requestBudget(access, path, isCurrent, query) { response ->
        if (response.status != 200) throw response.budgetFailure()
        decode(response.json())
    }

    private suspend fun <T> requestBudget(
        access: HestiaBudgetAccess,
        path: String,
        isCurrent: () -> Boolean,
        query: Map<String, String> = emptyMap(),
        contractVersion: String? = null,
        read: (HestiaResponse) -> T,
    ): T {
        requireCurrentBudget(isCurrent)
        val credential = access.credential
        val request = HestiaRequest(
            origin = credential.origin,
            method = "GET",
            path = path,
            bearerToken = credential.token,
            query = query,
            contractVersion = contractVersion,
        )
        return try {
            val response = transport.execute(request)
            requireCurrentBudget(isCurrent)
            val result = read(response)
            requireCurrentBudget(isCurrent)
            result
        } catch (failure: HestiaFailure) {
            requireCurrentBudget(isCurrent)
            throw failure.budgetFailure()
        }
    }
}

internal const val MonthlyBudgetPath = "/api/budget/analytics/monthly-budget"

/** The first version that says what the accounts lack and when. An older hestia refuses a request that names it. */
private const val BudgetOutlookContract = "0.141.0"

/** The first version with the month's forecast. Older ones refuse it in the same way. */
private const val BudgetForecastContract = "0.111.0"
private const val BudgetCategoriesPath = "/api/budget/analytics/categories"
private const val BudgetOverviewPath = "/api/budget/analytics/overview"
private const val BudgetChartsPath = "/api/budget/analytics/monthly-budget/charts"
private const val BudgetMoneyPath = "/api/budget/analytics/money"

/** The first version that says whose account it is. */
private const val BudgetMoneyContract = "0.110.0"
internal const val BudgetChartHistory = 6
private const val BudgetMoneyMaxLength = 192
private val BudgetCurrency = Regex("[A-Z]{3}")
private val BudgetPeriod = Regex("[0-9]{4}-[0-9]{2}")
private val BudgetOverviewPeriod = Regex("[0-9]{4}(?:-[0-9]{2})?")
private val BudgetMoney = Regex("-?[0-9]+(?:\\.[0-9]+)?")
private val BudgetPositiveInteger = Regex("[1-9][0-9]*")

private suspend fun requireCurrentBudget(isCurrent: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    if (!isCurrent()) throw CancellationException("Budget access changed")
}

private fun JsonObject.budgetMonthly(): HestiaBudgetMonthly {
    val period = budgetText("period")?.let(::parseBudgetPeriod) ?: invalidBudget()
    val currentMonth = budgetText("current_month")?.let(::parseBudgetPeriod)
    val currency = budgetText("currency")?.takeIf(BudgetCurrency::matches) ?: invalidBudget()
    val currencies = (this["available_currencies"] as? JsonArray)?.map {
        it.budgetString()?.takeIf(BudgetCurrency::matches) ?: invalidBudget()
    } ?: invalidBudget()
    val rows = this["category_spend"] as? JsonArray ?: invalidBudget()
    val summary = budgetObject("summary")?.budgetSummary()
    return HestiaBudgetMonthly(
        period = period,
        currency = currency,
        availableCurrencies = currencies,
        summary = summary,
        pace = budgetObject("pace")?.budgetPace(),
        categories = rows.map { (it as? JsonObject)?.budgetCategory() ?: invalidBudget() },
        currentMonth = currentMonth,
        ledgerAsOf = budgetObject("coverage")?.budgetTimestamp("ledger_as_of"),
        forecast = when {
            "forecast" !in this -> HestiaBudgetMonthForecast.NotOffered
            this["forecast"] !is JsonNull ->
                HestiaBudgetMonthForecast.Available(requiredBudgetObject("forecast").budgetForecast())
            period == currentMonth && summary != null -> HestiaBudgetMonthForecast.TooLittleHistory
            else -> HestiaBudgetMonthForecast.None
        },
        runway = budgetObject("savings_runway")?.budgetSavingsRunway(),
    )
}

private fun JsonObject.budgetForecast(): HestiaBudgetForecast = HestiaBudgetForecast(
    status = when (budgetText("status")) {
        "within_budget" -> HestiaBudgetForecastStatus.WithinBudget
        "runs_out" -> HestiaBudgetForecastStatus.RunsOut
        "already_reached" -> HestiaBudgetForecastStatus.AlreadyReached
        "no_budget" -> HestiaBudgetForecastStatus.NoBudget
        else -> HestiaBudgetForecastStatus.Other
    },
    expectedIncome = budgetMoney("expected_income"),
    unsettled = requiredBudgetObject("unsettled").budgetMoney("amount"),
    fixedPayments = requiredBudgetObject("fixed").budgetMoney("budget_amount"),
    everydaySpending = requiredBudgetObject("everyday").budgetMoney("expected"),
    remaining = requiredBudgetObject("month_end").budgetMoney("remaining"),
    // A date of this month, as 2026-12-28.
    exhaustionDay = budgetText("runs_out_on")?.takeLast(2)?.toIntOrNull(),
    savings = budgetObject("savings")?.budgetSavings(),
)

private fun JsonObject.budgetSavings(): HestiaBudgetSavings {
    val leftNow = nullableBudgetMoney("left_now")
    val stillToPay = nullableBudgetMoney("still_to_pay")
    val spare = nullableBudgetMoney("spare")
    return HestiaBudgetSavings(
        leftNow = leftNow,
        stillToPay = stillToPay,
        atMonthEnd = when {
            "at_pace" in this -> nullableBudgetMoney("at_pace")
            // hestia before 0.141.0 has no field for it.
            leftNow == null || stillToPay == null -> null
            else -> leftNow - stillToPay
        },
        spare = spare,
        isIncomplete = budgetText("status") == "partial" || leftNow == null || spare == null,
        shares = budgetObjects("holders").map {
            HestiaBudgetSavingsShare(
                holder = it.budgetObject("holder")?.budgetHolder(),
                leftNow = it.nullableBudgetMoney("left_now"),
                stillToPay = it.nullableBudgetMoney("still_to_pay"),
                spare = it.nullableBudgetMoney("spare"),
            )
        },
        // Before 0.141.0 the spare is a forecast itself, so nothing may say that money is missing.
        outlook = if ("at_pace" in this) budgetAccountsOutlook() else null,
    )
}

/** Null while a balance isn't known. */
private fun JsonObject.budgetAccountsOutlook(): HestiaBudgetAccountsOutlook? {
    val lowest = nullableBudgetMoney("in_budget")
    val lowestOn = budgetDate("lowest_on", LocalDate::parse)
    val expectedIncome = nullableBudgetMoney("expected_income")
    val rentCover = nullableBudgetMoney("rent_cover")
    val everydaySpending = nullableBudgetMoney("everyday_in_budget")
    if (lowest == null || lowestOn == null) return null
    return HestiaBudgetAccountsOutlook(
        lowest = lowest,
        lowestOn = lowestOn,
        isMinor = budgetFlag("shortfall_is_minor"),
        expectedIncome = expectedIncome,
        rentCover = rentCover,
        everydaySpending = everydaySpending,
    )
}

private fun JsonObject.budgetSavingsRunway(): HestiaBudgetSavingsRunway? {
    val savings = nullableBudgetMoney("savings")
    val monthlySpending = nullableBudgetMoney("monthly_spending")
    val months = nullableBudgetMoney("months")
    return HestiaBudgetSavingsRunway(
        status = when (budgetText("status")) {
            "available" -> HestiaBudgetRunwayStatus.Available
            "partial" -> HestiaBudgetRunwayStatus.Partial
            "no_balance" -> HestiaBudgetRunwayStatus.NoBalance
            "no_history" -> HestiaBudgetRunwayStatus.NoHistory
            "no_spending" -> HestiaBudgetRunwayStatus.NoSpending
            // A state from a later hestia. Without a number there is nothing that Vesta could say about it.
            else -> if (months == null) return null else HestiaBudgetRunwayStatus.Partial
        },
        savings = savings,
        balanceDate = budgetDate("balance_date", LocalDate::parse),
        monthlySpending = monthlySpending,
        months = months,
        from = budgetDate("from", YearMonth::parse),
        to = budgetDate("to", YearMonth::parse),
    )
}

/** Null without a date, or with one that Vesta can't read. */
private fun <T> JsonObject.budgetDate(field: String, parse: (String) -> T): T? =
    budgetText(field)?.let { runCatching { parse(it) }.getOrNull() }

/** Null when hestia doesn't know the amount or doesn't send it. A bad one is still an error. */
private fun JsonObject.nullableBudgetMoney(field: String): BigDecimal? =
    if (this[field] == null || this[field] is JsonNull) null else budgetMoney(field)

private fun JsonObject.requiredBudgetObject(field: String): JsonObject = budgetObject(field) ?: invalidBudget()

/** A row without a usable id fails the whole catalog; unknown fields and unusable optional hues are tolerated. */
private fun JsonObject.budgetCategoryCatalog(): List<HestiaBudgetCategoryDefinition> {
    val categories = this["categories"] as? JsonArray ?: invalidBudget()
    return categories.map { row ->
        val category = row as? JsonObject ?: invalidBudget()
        val id = category.budgetText("id")?.takeUnless { it.isBlank() } ?: invalidBudget()
        val hue = (category["color_hue"] as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.intOrNull
            ?.takeIf { it in 0..359 }
        HestiaBudgetCategoryDefinition(
            id = id,
            name = category.budgetText("name"),
            displayName = category.budgetText("display_name"),
            parentId = category.budgetText("parent_id"),
            colorHue = hue,
            archived = category.budgetFlag("archived"),
        )
    }
}

/** Decodes the overview and rejects a reply scoped to another month or currency than the one requested. */
private fun JsonObject.budgetOverview(requestedPeriod: YearMonth, requestedCurrency: String): HestiaBudgetOverview {
    val period = budgetText("period")?.takeIf(BudgetOverviewPeriod::matches) ?: invalidBudget()
    if (period != requestedPeriod.toString()) invalidBudget()
    val currencies = this["currencies"] as? JsonArray ?: invalidBudget()
    val categories = this["categories"] as? JsonArray ?: invalidBudget()
    val overview = HestiaBudgetOverview(
        period = period,
        currencies = currencies.map { row ->
            val total = row as? JsonObject ?: invalidBudget()
            HestiaBudgetCurrencyTotal(total.budgetCurrency("currency"), total.budgetMoney("net_spending"))
        },
        categories = categories.map { (it as? JsonObject)?.budgetOverviewCategory() ?: invalidBudget() },
    )
    if (overview.currencies.any { it.currency != requestedCurrency } ||
        overview.categories.any { it.currency != requestedCurrency }
    ) {
        invalidBudget()
    }
    return overview
}

private fun JsonObject.budgetOverviewCategory(): HestiaBudgetOverviewCategory {
    val oneOffKey = budgetText("one_off_key")
    return HestiaBudgetOverviewCategory(
        categoryId = budgetText("category_id"),
        name = budgetText("display_label") ?: budgetText("display_name") ?: budgetText("name"),
        currency = budgetCurrency("currency"),
        netSpending = budgetMoney("net_spending"),
        archived = budgetFlag("archived"),
        isOneOff = budgetFlag("one_off") || oneOffKey != null,
        oneOffKey = oneOffKey,
    )
}

/** Decodes the chart history and rejects a reply whose `budget` is scoped to another month or currency. */
private fun JsonObject.budgetChartMonths(requestedPeriod: YearMonth, requestedCurrency: String): List<HestiaBudgetChartMonth> {
    val budget = budgetObject("budget") ?: invalidBudget()
    val budgetPeriod = budget.budgetText("period")?.let(::parseBudgetPeriod) ?: invalidBudget()
    if (budgetPeriod != requestedPeriod || budget.budgetCurrency("currency") != requestedCurrency) invalidBudget()
    val series = budgetObject("series") ?: return emptyList()
    val months = series["months"] as? JsonArray ?: invalidBudget()
    return months.map { row ->
        val month = row as? JsonObject ?: invalidBudget()
        HestiaBudgetChartMonth(
            period = month.budgetText("period")?.let(::parseBudgetPeriod) ?: invalidBudget(),
            startBudget = month.budgetMoney("start_budget"),
            spent = month.budgetMoney("spent"),
        )
    }
}

private fun JsonObject.budgetMoneyOnAccounts(): HestiaBudgetMoney {
    val accounts = budgetObjects("accounts").map { it.budgetAccount() }
    val totals = budgetObjects("totals")
    // In hestia's order. There are none before 0.110.0, or while no account has a holder.
    val holders = if (this["holders"] == null) {
        emptyList()
    } else {
        budgetObjects("holders").map { it.budgetObject("holder")?.budgetHolder() to it.budgetObjects("totals") }
    }
    return HestiaBudgetMoney(
        HestiaBudgetAccountKind.entries.mapNotNull { kind ->
            val members = accounts.filter { it.kind == kind }
            if (members.isEmpty()) return@mapNotNull null
            HestiaBudgetMoneySection(
                kind = kind,
                totals = totals.budgetTotals(kind, members),
                isIncomplete = members.any { it.amount == null },
                groups = (holders.map { it.first } + members.map { it.holder }).distinctBy { it?.key }.mapNotNull { holder ->
                    val own = members.filter { it.holder?.key == holder?.key }.ifEmpty { return@mapNotNull null }
                    val subtotals = holders.firstOrNull { it.first?.key == holder?.key }?.second.orEmpty()
                    HestiaBudgetMoneyGroup(holder, subtotals.budgetTotals(kind, own), own)
                },
            )
        },
    )
}

/** hestia sends every currency for every kind of account. Only those that these accounts use belong here. */
private fun List<JsonObject>.budgetTotals(
    kind: HestiaBudgetAccountKind,
    accounts: List<HestiaBudgetAccount>,
): List<HestiaBudgetAmount> {
    val currencies = accounts.mapNotNull { it.amount?.currency }.toSet()
    val field = when (kind) {
        HestiaBudgetAccountKind.Current -> "current"
        HestiaBudgetAccountKind.CreditCard -> "card_debt"
        HestiaBudgetAccountKind.Savings -> "savings"
        HestiaBudgetAccountKind.Other -> "other"
    }
    return filter { it.budgetCurrency("currency") in currencies }
        .map { HestiaBudgetAmount(it.budgetMoney(field), it.budgetCurrency("currency")) }
}

private fun JsonObject.budgetAccount(): HestiaBudgetAccount {
    val kind = when (budgetText("kind") ?: invalidBudget()) {
        "current" -> HestiaBudgetAccountKind.Current
        "credit_card" -> HestiaBudgetAccountKind.CreditCard
        "savings" -> HestiaBudgetAccountKind.Savings
        else -> HestiaBudgetAccountKind.Other
    }
    val currency = budgetText("currency")?.let { it.takeIf(BudgetCurrency::matches) ?: invalidBudget() }
    fun amount(field: String): HestiaBudgetAmount? = budgetText(field)?.let { _ ->
        currency?.let { HestiaBudgetAmount(budgetMoney(field), it) }
    }
    return HestiaBudgetAccount(
        id = budgetText("account_id") ?: invalidBudget(),
        kind = kind,
        bankName = budgetText("bank_name") ?: invalidBudget(),
        product = budgetText("product"),
        maskedSuffix = budgetText("masked_suffix"),
        amount = amount(if (kind == HestiaBudgetAccountKind.CreditCard) "debt" else "available"),
        lacksLimit = kind == HestiaBudgetAccountKind.CreditCard &&
            budgetText("debt") == null && budgetText("available") != null,
        held = amount("held")?.takeUnless { it.value.signum() == 0 },
        fetchedAt = budgetTimestamp("fetched_at"),
        isStale = budgetText("status") == "stale",
        holder = budgetObject("holder")?.budgetHolder(),
    )
}

private fun JsonObject.budgetHolder(): HestiaBudgetAccountHolder {
    val kind = budgetText("kind") ?: invalidBudget()
    val name = budgetText("name")
    return when (kind) {
        "joint" -> HestiaBudgetAccountHolder.Joint
        "person" -> HestiaBudgetAccountHolder.Person(name.orEmpty())
        else -> HestiaBudgetAccountHolder.Other(name ?: kind)
    }
}

private fun JsonObject.budgetObjects(field: String): List<JsonObject> =
    (this[field] as? JsonArray ?: invalidBudget()).map { it as? JsonObject ?: invalidBudget() }

private fun JsonObject.budgetCurrency(field: String): String =
    budgetText(field)?.takeIf(BudgetCurrency::matches) ?: invalidBudget()

private fun JsonObject.budgetFlag(field: String): Boolean =
    (this[field] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

private fun JsonObject.budgetSummary(): HestiaBudgetSummary = HestiaBudgetSummary(
    startBudget = budgetMoney("start_budget"),
    spent = budgetMoney("spent"),
    remaining = budgetMoney("remaining"),
)

private fun JsonObject.budgetPace(): HestiaBudgetPace {
    val status = when (budgetText("status") ?: invalidBudget()) {
        "historical" -> HestiaBudgetPaceStatus.Historical
        "no_budget" -> HestiaBudgetPaceStatus.NoBudget
        "already_reached" -> HestiaBudgetPaceStatus.AlreadyReached
        "no_positive_pace" -> HestiaBudgetPaceStatus.NoPositivePace
        "runs_out" -> HestiaBudgetPaceStatus.RunsOut
        "within_budget" -> HestiaBudgetPaceStatus.WithinBudget
        else -> HestiaBudgetPaceStatus.Unknown
    }
    val exhaustionDay = budgetNumber("exhaustion_day")?.intOrNull?.takeIf { it in 1..31 }
    return HestiaBudgetPace(status, budgetObject("projected_month_spend")?.budgetRatio(), exhaustionDay)
}

private fun JsonObject.budgetCategory(): HestiaBudgetCategory {
    val oneOffKey = budgetText("one_off_key")
    val oneOff = (this["one_off"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
    return HestiaBudgetCategory(
        categoryId = budgetText("category_id"),
        name = budgetText("display_label") ?: budgetText("display_name") ?: budgetText("name"),
        netSpending = budgetMoney("net_spending"),
        limit = budgetObject("limit")?.budgetCategoryLimit(),
        colorHue = budgetNumber("color_hue")?.intOrNull?.takeIf { it in 0..359 },
        isOneOff = oneOff || oneOffKey != null,
        oneOffKey = oneOffKey,
    )
}

private fun JsonObject.budgetCategoryLimit(): HestiaBudgetCategoryLimit {
    val monthlyLimit = budgetMoney("monthly_limit")
    val remaining = optionalBudgetMoney("remaining")
    val overBy = optionalBudgetMoney("over_by")
    return HestiaBudgetCategoryLimit(
        monthlyLimit = monthlyLimit,
        percentUsedFloor = budgetMoney("percent_used_floor"),
        isOver = (budgetText("status") ?: invalidBudget()) == "exceeded",
        spendingBasis = if (remaining != null && overBy != null) monthlyLimit - remaining + overBy else null,
    )
}

private fun JsonObject.budgetRatio(): BigDecimal {
    val denominator = budgetNumber("denominator")?.content?.takeIf {
        it.length <= BudgetMoneyMaxLength && BudgetPositiveInteger.matches(it)
    }?.toBigDecimal() ?: invalidBudget()
    return budgetMoney("numerator").divide(denominator, MathContext.DECIMAL128)
}

private fun JsonObject.budgetMoney(field: String): BigDecimal = optionalBudgetMoney(field) ?: invalidBudget()

private fun JsonObject.optionalBudgetMoney(field: String): BigDecimal? = budgetText(field)?.takeIf {
    it.length <= BudgetMoneyMaxLength && BudgetMoney.matches(it)
}?.toBigDecimal()

private fun JsonObject.budgetTimestamp(field: String): Instant? {
    val value = budgetNumber(field) ?: return null
    val time = value.content.toBigDecimalOrNull()
        ?.takeIf { it.precision() <= 32 && it.scale() in -32..32 } ?: invalidBudget()
    return try {
        val seconds = time.setScale(0, RoundingMode.FLOOR).longValueExact()
        val nanos = time.subtract(BigDecimal.valueOf(seconds)).movePointRight(9).toLong()
        Instant.ofEpochSecond(seconds, nanos)
    } catch (_: DateTimeException) {
        invalidBudget()
    } catch (_: ArithmeticException) {
        invalidBudget()
    }
}

private fun parseBudgetPeriod(raw: String): YearMonth {
    if (!BudgetPeriod.matches(raw)) invalidBudget()
    return try {
        YearMonth.parse(raw).takeIf { it.year >= 1900 } ?: invalidBudget()
    } catch (_: DateTimeException) {
        invalidBudget()
    }
}

private fun JsonObject.budgetObject(field: String): JsonObject? = when (val value = this[field]) {
    null, JsonNull -> null
    is JsonObject -> value
    else -> invalidBudget()
}

private fun JsonObject.budgetText(field: String): String? = this[field].budgetString()

private fun JsonElement?.budgetString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.budgetNumber(field: String): JsonPrimitive? = when (val value = this[field]) {
    null, JsonNull -> null
    is JsonPrimitive -> value.takeUnless { it.isString } ?: invalidBudget()
    else -> invalidBudget()
}

private fun HestiaResponse.budgetFailure(): HestiaBudgetFailure {
    val tokenDenial = when (deviceDenialCode()) {
        HestiaDeviceTokenExpired -> HestiaDeviceTokenDenial.Expired
        "device_token_invalid" -> HestiaDeviceTokenDenial.Invalid
        else -> null
    }
    return status.budgetFailure(tokenDenial)
}

private fun Int.budgetFailure(tokenDenial: HestiaDeviceTokenDenial? = null): HestiaBudgetFailure = HestiaBudgetFailure(when (this) {
    400 -> HestiaBudgetFailureKind.InvalidRequest
    401 -> HestiaBudgetFailureKind.Unauthorized
    403 -> HestiaBudgetFailureKind.Forbidden
    404, 409, 413, 503 -> HestiaBudgetFailureKind.Unavailable
    in 300..399 -> HestiaBudgetFailureKind.Redirect
    else -> HestiaBudgetFailureKind.InvalidResponse
}, tokenDenial)

private fun HestiaFailure.budgetFailure(): HestiaBudgetFailure = HestiaBudgetFailure(when (kind) {
    HestiaFailureKind.Unauthorized -> HestiaBudgetFailureKind.Unauthorized
    HestiaFailureKind.Forbidden -> HestiaBudgetFailureKind.Forbidden
    HestiaFailureKind.Redirect -> HestiaBudgetFailureKind.Redirect
    HestiaFailureKind.Network -> HestiaBudgetFailureKind.Network
    HestiaFailureKind.InvalidResponse, HestiaFailureKind.CommandRefused ->
        HestiaBudgetFailureKind.InvalidResponse
    HestiaFailureKind.DeviceUnavailable -> HestiaBudgetFailureKind.Unavailable
})

private fun invalidBudget(): Nothing = throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidResponse)
