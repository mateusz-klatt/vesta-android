package ie.klatt.vesta

import androidx.annotation.MainThread
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@MainThread
internal class HestiaBudgetStore(
    private val requests: CoroutineScope,
    private val api: HestiaBudgetApi,
    transactionApi: HestiaBudgetTransactionsApi,
    private val currentAccess: () -> HestiaPairedDeviceAccess?,
    private val onDenied: () -> Unit,
    private val onTokenDenied: (HestiaDeviceCredential, HestiaDeviceTokenDenial) -> Unit = { _, _ -> },
    private val onTokenAccepted: (HestiaDeviceCredential) -> Unit = {},
) {
    private val mutableUi = MutableStateFlow<HestiaBudgetUi?>(null)
    val ui = mutableUi.asStateFlow()

    private var active: Active? = null
    private var request: Job? = null
    private var catalogRequest: Job? = null
    private var analyticsRequest: Job? = null
    private var balancesRequest: Job? = null
    val transactions = transactionStore(transactionApi)
    val categoryTransactions = transactionStore(transactionApi)

    fun open() {
        val access = currentAccess() ?: return
        val apiAccess = HestiaBudgetAccess.from(access.credential, access.authorization) ?: return
        val resolved = access.authorization.resolvedBudgetAccess() ?: return
        close()
        val opened = Active(access, apiAccess, resolved, access.authorization.isDelegatedReadOnly)
        active = opened
        load(opened, period = null, currency = null)
        loadCategoryCatalog(opened)
    }

    fun bind() {
        if (active != null && !hasCurrentScope()) close()
    }

    fun hasCurrentScope(): Boolean = active?.let(::isCurrent) == true

    fun close() {
        active = null
        request?.cancel()
        catalogRequest?.cancel()
        analyticsRequest?.cancel()
        balancesRequest?.cancel()
        transactions.close()
        categoryTransactions.close()
        mutableUi.value = null
    }

    fun openCategory(category: HestiaBudgetCategory) {
        val monthly = monthly() ?: return
        if (category.isOneOff || !hasCurrentScope() || category !in monthly.categories) return
        categoryTransactions.open(
            HestiaBudgetTransactionQuery(
                monthly.period,
                monthly.currency,
                HestiaBudgetTransactionCategory(category.categoryId, category.name),
            ),
        )
    }

    fun previousMonth() = moveMonth(-1)

    fun nextMonth() = moveMonth(1)

    private fun moveMonth(offset: Long) {
        val opened = active?.takeIf(::isCurrent) ?: return
        val monthly = monthly() ?: return
        if (request?.isActive == true || (offset > 0 && mutableUi.value?.canGoNext != true)) return
        val next = monthly.period.plusMonths(offset)
        if (next.year in 1900..9999) load(opened, next, monthly.currency)
    }

    fun selectCurrency(currency: String) {
        val opened = active?.takeIf(::isCurrent) ?: return
        val monthly = monthly() ?: return
        if (request?.isActive == true || currency == monthly.currency || currency !in monthly.availableCurrencies) return
        load(opened, monthly.period, currency)
    }

    fun refresh() {
        refreshSummary()
        transactions.refresh()
    }

    private fun refreshSummary() {
        val opened = active?.takeIf(::isCurrent) ?: return
        if (request?.isActive == true) return
        load(opened, opened.period, opened.currency, keepPrevious = true)
        loadCategoryCatalog(opened)
    }

    private fun load(opened: Active, period: YearMonth?, currency: String?, keepPrevious: Boolean = false) {
        opened.period = period
        opened.currency = currency
        if (!keepPrevious) {
            transactions.close()
            categoryTransactions.close()
        }
        val previous = mutableUi.value?.takeIf { keepPrevious && it.content is HestiaBudgetContent.Loaded }
        val previousMonth = (previous?.content as? HestiaBudgetContent.Loaded)?.monthly
        analyticsRequest?.cancel()
        balancesRequest?.cancel()
        mutableUi.value = previous?.copy(isRefreshing = true)
            ?: HestiaBudgetUi(
                catalog = opened.catalog,
                catalogStatus = opened.catalogStatus,
                sharedReadOnly = opened.sharedReadOnly,
            )
        request = requests.launch {
            try {
                val result = api.monthlyBudget(opened.apiAccess, period, currency) { isCurrent(opened) }
                if (!isCurrent(opened)) return@launch
                onTokenAccepted(opened.access.credential)
                opened.period = result.period
                opened.currency = result.currency
                opened.latestMonth = result
                val currentMonth = result.currentMonth ?: YearMonth.now(BudgetZone)
                val keptAnalytics = previous?.analytics?.takeIf {
                    it is HestiaBudgetAnalyticsContent.Loaded &&
                        previousMonth != null && previousMonth.period == result.period &&
                        previousMonth.currency == result.currency
                }
                mutableUi.value = HestiaBudgetUi(
                    content = HestiaBudgetContent.Loaded(result.withCatalogHues(opened.catalog.colorHues())),
                    canGoNext = result.period < currentMonth,
                    analytics = keptAnalytics ?: HestiaBudgetAnalyticsContent.Loading,
                    balances = when {
                        result.period != currentMonth -> null
                        previousMonth?.period == result.period -> previous.balances
                        else -> HestiaBudgetBalances.Loading
                    },
                    catalog = opened.catalog,
                    catalogStatus = opened.catalogStatus,
                    sharedReadOnly = opened.sharedReadOnly,
                )
                loadAnalytics(opened, result.period, result.currency)
                if (result.period == currentMonth) loadBalances(opened)
                val query = HestiaBudgetTransactionQuery(result.period, result.currency)
                if (transactions.ui.value?.query != query) transactions.open(query)
            } catch (failure: HestiaBudgetFailure) {
                if (!isCurrent(opened)) return@launch
                if (!handleDenial(failure)) {
                    mutableUi.value = HestiaBudgetUi(
                        content = failure.budgetUi(),
                        sharedReadOnly = opened.sharedReadOnly,
                    )
                }
            }
        }
    }

    /**
     * Loads the category catalog and publishes Loading until it settles. An earlier catalog stays only as
     * stale data for hues, so the screen never presents a pending or failed catalog as complete. A request
     * already in flight is kept rather than restarted.
     */
    private fun loadCategoryCatalog(opened: Active) {
        if (catalogRequest?.isActive == true) return
        opened.catalogStatus = HestiaBudgetCatalogStatus.Loading
        showCatalog(opened)
        catalogRequest = requests.launch {
            try {
                val catalog = api.categoryCatalog(opened.apiAccess) { isCurrent(opened) }
                if (!isCurrent(opened)) return@launch
                opened.catalog = catalog
                opened.catalogStatus = HestiaBudgetCatalogStatus.Loaded
            } catch (failure: HestiaBudgetFailure) {
                if (!isCurrent(opened) || handleDenial(failure)) return@launch
                opened.catalogStatus = HestiaBudgetCatalogStatus.Failed(failure.budgetUi())
            }
            showCatalog(opened)
        }
    }

    private fun showCatalog(opened: Active) {
        val screen = mutableUi.value ?: return
        val latest = opened.latestMonth
        val content = if (latest != null && screen.content is HestiaBudgetContent.Loaded) {
            HestiaBudgetContent.Loaded(latest.withCatalogHues(opened.catalog.colorHues()))
        } else {
            screen.content
        }
        mutableUi.value = screen.copy(content = content, catalog = opened.catalog, catalogStatus = opened.catalogStatus)
    }

    /**
     * Loads the overview totals and monthly chart history for the month and currency on screen. Each
     * endpoint settles on its own, so a 401/403 from either closes Budget as soon as it arrives instead
     * of being cancelled or masked by the other endpoint's ordinary failure.
     */
    private fun loadAnalytics(opened: Active, period: YearMonth, currency: String) {
        analyticsRequest?.cancel()
        analyticsRequest = requests.launch {
            val overview = async {
                readAnalytics(opened) { api.overview(opened.apiAccess, period, currency) { isCurrent(opened) } }
            }
            val months = async {
                readAnalytics(opened) { api.monthlyCharts(opened.apiAccess, period, currency) { isCurrent(opened) } }
            }
            val overviewResult = overview.await()
            val monthsResult = months.await()
            if (!isCurrent(opened)) return@launch
            val failure = overviewResult.exceptionOrNull() ?: monthsResult.exceptionOrNull()
            val analytics = if (failure is HestiaBudgetFailure) {
                HestiaBudgetAnalyticsContent.Failed(failure.budgetUi())
            } else {
                HestiaBudgetAnalyticsContent.Loaded(HestiaBudgetAnalytics(overviewResult.getOrThrow(), monthsResult.getOrThrow()))
            }
            showAnalytics(opened, period, currency, analytics)
        }
    }

    /** The balances describe now, so only the current month has them. Without them the rest of the budget stays. */
    private fun loadBalances(opened: Active) {
        balancesRequest = requests.launch {
            val balances = try {
                val money = api.money(opened.apiAccess) { isCurrent(opened) }
                money?.takeIf { it.sections.isNotEmpty() }?.let(HestiaBudgetBalances::Loaded)
            } catch (failure: HestiaBudgetFailure) {
                if (!isCurrent(opened) || handleDenial(failure)) return@launch
                HestiaBudgetBalances.Failed
            }
            if (isCurrent(opened)) mutableUi.value = mutableUi.value?.copy(balances = balances)
        }
    }

    private suspend fun <T> readAnalytics(opened: Active, read: suspend () -> T): Result<T> = try {
        Result.success(read())
    } catch (failure: HestiaBudgetFailure) {
        if (isCurrent(opened)) handleDenial(failure)
        Result.failure(failure)
    }

    private fun showAnalytics(opened: Active, period: YearMonth, currency: String, analytics: HestiaBudgetAnalyticsContent) {
        if (!isCurrent(opened)) return
        val screen = mutableUi.value ?: return
        val monthly = (screen.content as? HestiaBudgetContent.Loaded)?.monthly ?: return
        if (monthly.period == period && monthly.currency == currency) {
            mutableUi.value = screen.copy(analytics = analytics)
        }
    }

    private fun handleDenial(failure: HestiaBudgetFailure): Boolean {
        if (failure.kind != HestiaBudgetFailureKind.Unauthorized && failure.kind != HestiaBudgetFailureKind.Forbidden) {
            return false
        }
        val credential = active?.access?.credential
        val tokenDenial = failure.tokenDenial
        close()
        if (credential != null && tokenDenial != null) onTokenDenied(credential, tokenDenial) else onDenied()
        return true
    }

    private fun monthly(): HestiaBudgetMonthly? =
        (mutableUi.value?.content as? HestiaBudgetContent.Loaded)?.monthly

    private fun transactionStore(api: HestiaBudgetTransactionsApi) = HestiaBudgetTransactionsStore(
        requests,
        loader = HestiaBudgetTransactionLoader { query, cursor, current ->
            val opened = active ?: throw CancellationException("Budget view closed")
            api.transactions(opened.apiAccess, query.period, query.currency, query.category?.wireId, cursor) {
                isCurrent(opened) && current()
            }
        },
        isScopeCurrent = ::hasCurrentScope,
        onDenied = {
            close()
            onDenied()
        },
        onLedgerChanged = ::reloadLedger,
        onTokenDenied = { denial ->
            val credential = active?.access?.credential
            close()
            if (credential != null) onTokenDenied(credential, denial) else onDenied()
        },
    )

    private fun reloadLedger(query: HestiaBudgetTransactionQuery) {
        refreshSummary()
        val sibling = if (query.category == null) categoryTransactions else transactions
        sibling.ui.value?.query?.let(sibling::open)
    }

    /**
     * Session, the full resolved budget access, and the installed credential, including its bearer.
     * A probe that leaves those alone must not close Budget. A new bearer in the same slot closes
     * it, as does losing `budget.edit`. The sheet is dropped rather than rebound.
     */
    private fun isCurrent(opened: Active): Boolean {
        if (active !== opened) return false
        val latest = currentAccess() ?: return false
        val budget = HestiaBudgetAccess.from(latest.credential, latest.authorization) ?: return false
        return latest.sessionId == opened.access.sessionId &&
            latest.credential.tokenId == opened.access.credential.tokenId &&
            latest.credential.ownerKey == opened.access.credential.ownerKey &&
            latest.credential.token == opened.access.credential.token &&
            latest.authorization.resolvedBudgetAccess() == opened.resolved &&
            budget.canViewReceiptLinks == opened.apiAccess.canViewReceiptLinks
    }

    private class Active(
        val access: HestiaPairedDeviceAccess,
        val apiAccess: HestiaBudgetAccess,
        val resolved: HestiaResolvedBudgetAccess,
        val sharedReadOnly: Boolean,
    ) {
        var period: YearMonth? = null
        var currency: String? = null
        var catalog = emptyList<HestiaBudgetCategoryDefinition>()
        var catalogStatus: HestiaBudgetCatalogStatus = HestiaBudgetCatalogStatus.Loading
        var latestMonth: HestiaBudgetMonthly? = null
    }

    private companion object {
        val BudgetZone = ZoneId.of("Europe/Warsaw")
    }
}

private fun HestiaBudgetMonthly.withCatalogHues(hues: Map<String, Int>): HestiaBudgetMonthly = copy(
    categories = categories.map { category ->
        category.copy(colorHue = hues[category.categoryId] ?: category.colorHue)
    },
)

private fun HestiaBudgetFailure.budgetUi(): HestiaBudgetContent.Failed = when (kind) {
    HestiaBudgetFailureKind.Unavailable -> HestiaBudgetContent.Failed(
        R.string.hestia_budget_unavailable,
        R.string.hestia_budget_unavailable_message,
    )
    HestiaBudgetFailureKind.Redirect -> HestiaBudgetContent.Failed(R.string.hestia_redirect)
    HestiaBudgetFailureKind.Network -> HestiaBudgetContent.Failed(R.string.hestia_network_unavailable)
    else -> HestiaBudgetContent.Failed(R.string.hestia_invalid_response)
}
