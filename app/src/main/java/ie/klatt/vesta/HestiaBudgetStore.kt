package ie.klatt.vesta

import androidx.annotation.MainThread
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@MainThread
internal class HestiaBudgetStore(
    private val requests: CoroutineScope,
    private val api: HestiaBudgetApi,
    private val currentAccess: () -> HestiaPairedDeviceAccess?,
    private val onDenied: () -> Unit,
) {
    private val mutableUi = MutableStateFlow<HestiaBudgetUi?>(null)
    val ui = mutableUi.asStateFlow()

    private var active: Active? = null
    private var request: Job? = null
    private var catalogRequest: Job? = null

    fun open() {
        val access = currentAccess() ?: return
        val apiAccess = HestiaBudgetAccess.from(access.credential, access.authorization) ?: return
        close()
        val opened = Active(access, apiAccess)
        active = opened
        load(opened, period = null, currency = null)
        loadCategoryHues(opened)
    }

    fun bind() {
        if (active != null && !hasCurrentScope()) close()
    }

    fun hasCurrentScope(): Boolean = active?.let(::isCurrent) == true

    fun close() {
        active = null
        request?.cancel()
        catalogRequest?.cancel()
        mutableUi.value = null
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
        val opened = active?.takeIf(::isCurrent) ?: return
        if (request?.isActive == true) return
        load(opened, opened.period, opened.currency, keepPrevious = true)
        loadCategoryHues(opened)
    }

    private fun load(opened: Active, period: YearMonth?, currency: String?, keepPrevious: Boolean = false) {
        opened.period = period
        opened.currency = currency
        val previous = mutableUi.value?.takeIf { keepPrevious && it.content is HestiaBudgetContent.Loaded }
        mutableUi.value = previous?.copy(isRefreshing = true) ?: HestiaBudgetUi()
        request = requests.launch {
            try {
                val result = api.monthlyBudget(opened.apiAccess, period, currency) { isCurrent(opened) }
                if (!isCurrent(opened)) return@launch
                opened.period = result.period
                opened.currency = result.currency
                opened.latestMonth = result
                val currentMonth = result.currentMonth ?: YearMonth.now(BudgetZone)
                mutableUi.value = HestiaBudgetUi(
                    content = HestiaBudgetContent.Loaded(result.withCatalogHues(opened.hues)),
                    canGoNext = result.period < currentMonth,
                )
            } catch (failure: HestiaBudgetFailure) {
                if (!isCurrent(opened)) return@launch
                if (!handleDenial(failure)) {
                    mutableUi.value = HestiaBudgetUi(content = failure.budgetUi())
                }
            }
        }
    }

    private fun loadCategoryHues(opened: Active) {
        catalogRequest?.cancel()
        catalogRequest = requests.launch {
            try {
                val hues = api.categoryHues(opened.apiAccess) { isCurrent(opened) }
                if (!isCurrent(opened)) return@launch
                opened.hues = hues
                val latest = opened.latestMonth ?: return@launch
                val screen = mutableUi.value ?: return@launch
                if (screen.content is HestiaBudgetContent.Loaded) {
                    mutableUi.value = screen.copy(content = HestiaBudgetContent.Loaded(latest.withCatalogHues(hues)))
                }
            } catch (failure: HestiaBudgetFailure) {
                if (isCurrent(opened)) handleDenial(failure)
            }
        }
    }

    private fun handleDenial(failure: HestiaBudgetFailure): Boolean {
        if (failure.kind != HestiaBudgetFailureKind.Unauthorized && failure.kind != HestiaBudgetFailureKind.Forbidden) {
            return false
        }
        close()
        onDenied()
        return true
    }

    private fun monthly(): HestiaBudgetMonthly? =
        (mutableUi.value?.content as? HestiaBudgetContent.Loaded)?.monthly

    private fun isCurrent(opened: Active): Boolean {
        val latest = currentAccess() ?: return false
        return active === opened && latest.generation == opened.access.generation &&
            latest.credential === opened.access.credential
    }

    private class Active(val access: HestiaPairedDeviceAccess, val apiAccess: HestiaBudgetAccess) {
        var period: YearMonth? = null
        var currency: String? = null
        var hues = emptyMap<String, Int>()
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
