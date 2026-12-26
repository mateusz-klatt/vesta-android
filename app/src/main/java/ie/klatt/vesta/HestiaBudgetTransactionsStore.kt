package ie.klatt.vesta

import androidx.annotation.MainThread
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** A null category means all transactions. The uncategorised row is a real filter. */
internal data class HestiaBudgetTransactionCategory(val id: String?, val name: String?) {
    val wireId: String get() = id ?: "uncategorised"
}

internal data class HestiaBudgetTransactionQuery(
    val period: YearMonth,
    val currency: String,
    val category: HestiaBudgetTransactionCategory? = null,
)

internal enum class HestiaBudgetTransactionLoad { FirstPage, Refresh, NextPage }

internal data class HestiaBudgetTransactionsUi(
    val query: HestiaBudgetTransactionQuery,
    val transactions: List<HestiaBudgetTransaction> = emptyList(),
    val filteredTotal: Int? = null,
    val loading: HestiaBudgetTransactionLoad? = HestiaBudgetTransactionLoad.FirstPage,
    val failure: HestiaBudgetFailureKind? = null,
    val hasNextPage: Boolean = false,
)

internal fun interface HestiaBudgetTransactionLoader {
    suspend fun load(
        query: HestiaBudgetTransactionQuery,
        cursor: HestiaBudgetTransactionsCursor?,
        isCurrent: () -> Boolean,
    ): HestiaBudgetTransactionPage
}

/** The host supplies one loader and access predicate for the current paired Budget session. */
@MainThread
internal class HestiaBudgetTransactionsStore(
    private val requests: CoroutineScope,
    private val loader: HestiaBudgetTransactionLoader,
    private val isScopeCurrent: () -> Boolean,
    private val onDenied: () -> Unit,
    private val onLedgerChanged: (HestiaBudgetTransactionQuery) -> Unit = {},
    private val onTokenDenied: (HestiaDeviceTokenDenial) -> Unit = {},
) {
    private val mutableUi = MutableStateFlow<HestiaBudgetTransactionsUi?>(null)
    val ui = mutableUi.asStateFlow()

    private var active: Active? = null
    private var request: Job? = null

    fun open(query: HestiaBudgetTransactionQuery) {
        close()
        if (!isScopeCurrent()) return
        val opened = Active(query)
        active = opened
        mutableUi.value = HestiaBudgetTransactionsUi(query)
        load(opened, HestiaBudgetTransactionLoad.FirstPage)
    }

    fun bind() {
        if (!isScopeCurrent()) close()
    }

    fun close() {
        active = null
        request?.cancel()
        request = null
        mutableUi.value = null
    }

    fun refresh() {
        val opened = ready() ?: return
        opened.cursor = null
        load(opened, HestiaBudgetTransactionLoad.Refresh)
    }

    fun loadMore() {
        val opened = ready() ?: return
        if (opened.cursor != null && ui.value?.failure == null) load(opened, HestiaBudgetTransactionLoad.NextPage)
    }

    fun retry() {
        val opened = ready() ?: return
        if (ui.value?.failure == null) return
        val mode = if (opened.cursor == null) HestiaBudgetTransactionLoad.Refresh else HestiaBudgetTransactionLoad.NextPage
        load(opened, mode)
    }

    private fun ready(): Active? {
        bind()
        return active?.takeIf { ui.value?.loading == null }
    }

    private fun load(opened: Active, mode: HestiaBudgetTransactionLoad) {
        val cursor = opened.cursor.takeIf { mode == HestiaBudgetTransactionLoad.NextPage }
        val before = checkNotNull(ui.value)
        mutableUi.value = before.copy(loading = mode, failure = null, hasNextPage = cursor != null)
        val job = requests.launch(start = CoroutineStart.LAZY) {
            try {
                var append = cursor != null
                val page = try {
                    loader.load(opened.query, cursor) { isCurrent(opened) }
                } catch (_: HestiaBudgetTransactionsStaleCursor) {
                    if (!isCurrent(opened)) return@launch
                    if (cursor == null) throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidResponse)
                    opened.cursor = null
                    append = false
                    mutableUi.value = before.copy(
                        loading = HestiaBudgetTransactionLoad.Refresh, failure = null, hasNextPage = false,
                    )
                    onLedgerChanged(opened.query)
                    if (!isCurrent(opened)) return@launch
                    loader.load(opened.query, null) { isCurrent(opened) }
                }
                if (!isCurrent(opened)) return@launch
                opened.cursor = page.nextCursor
                val rows = if (append) before.transactions + page.transactions else page.transactions
                mutableUi.value = HestiaBudgetTransactionsUi(
                    query = opened.query,
                    transactions = rows.distinctBy { it.id },
                    filteredTotal = page.filteredTotal,
                    loading = null,
                    hasNextPage = opened.cursor != null,
                )
            } catch (cancelled: CancellationException) {
                if (active === opened && !isScopeCurrent()) close()
                throw cancelled
            } catch (failure: HestiaBudgetFailure) {
                fail(opened, failure.kind, failure.tokenDenial)
            } catch (_: HestiaBudgetTransactionsStaleCursor) {
                fail(opened, HestiaBudgetFailureKind.InvalidResponse)
            }
        }
        request = job
        job.start()
    }

    private fun fail(
        opened: Active,
        failure: HestiaBudgetFailureKind,
        tokenDenial: HestiaDeviceTokenDenial? = null,
    ) {
        if (!isCurrent(opened)) return
        when (failure) {
            HestiaBudgetFailureKind.Unauthorized, HestiaBudgetFailureKind.Forbidden -> {
                close()
                if (tokenDenial != null) onTokenDenied(tokenDenial) else onDenied()
            }
            else -> {
                val previous = checkNotNull(mutableUi.value)
                mutableUi.value = previous.copy(loading = null, failure = failure, hasNextPage = false)
            }
        }
    }

    private fun isCurrent(opened: Active): Boolean = active === opened && isScopeCurrent()

    private class Active(val query: HestiaBudgetTransactionQuery) {
        var cursor: HestiaBudgetTransactionsCursor? = null
    }
}
