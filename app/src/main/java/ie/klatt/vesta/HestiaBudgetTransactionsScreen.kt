package ie.klatt.vesta

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/** Monthly Budget's inline transactions card. The category route below shares its rows and paging. */
@Composable
internal fun HestiaBudgetTransactionsCard(
    state: HestiaBudgetTransactionsUi,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BudgetTransactionsTitle(state.filteredTotal)
            state.transactions.forEachIndexed { index, transaction ->
                if (index > 0) HorizontalDivider()
                BudgetTransactionRow(transaction)
            }
            BudgetTransactionFooter(state, onLoadMore, onRetry)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaBudgetTransactionsScreen(
    state: HestiaBudgetTransactionsUi,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    Scaffold(topBar = {
        TopAppBar(
            title = {
                val category = state.query.category
                val title = if (category == null) stringResource(R.string.hestia_budget_transactions_title)
                else category.name ?: stringResource(R.string.hestia_budget_uncategorised)
                Text(title)
            },
            actions = {
                TextButton(onClick = onClose) { Text(stringResource(R.string.display_settings_done)) }
            },
        )
    }) { insets ->
        PullToRefreshBox(
            isRefreshing = state.loading == HestiaBudgetTransactionLoad.Refresh,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize().padding(insets),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { BudgetBookingDateCaption() }
                itemsIndexed(state.transactions, key = { _, row -> row.id }) { index, transaction ->
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (index > 0) HorizontalDivider()
                        BudgetTransactionRow(transaction)
                    }
                }
                item { BudgetTransactionFooter(state, onLoadMore, onRetry) }
            }
        }
    }
}

@Composable
private fun BudgetTransactionsTitle(filteredTotal: Int?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.hestia_budget_transactions_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            BudgetBookingDateCaption()
        }
        if (filteredTotal != null) {
            val locale = LocalLocale.current.platformLocale
            val total = remember(locale, filteredTotal) { NumberFormat.getIntegerInstance(locale).format(filteredTotal) }
            Text(total, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun BudgetBookingDateCaption() {
    BudgetTransactionCaption(stringResource(R.string.hestia_budget_transactions_booking_date))
}

@Composable
private fun BudgetTransactionFooter(state: HestiaBudgetTransactionsUi, onLoadMore: () -> Unit, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        val issue = state.failure
        when {
            issue != null -> {
                Text(
                    stringResource(issue.transactionErrorResource()),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                TextButton(onClick = onRetry) { Text(stringResource(R.string.hestia_budget_retry)) }
            }
            state.loading == HestiaBudgetTransactionLoad.FirstPage -> CircularProgressIndicator()
            state.hasNextPage -> TextButton(enabled = state.loading == null, onClick = onLoadMore) {
                if (state.loading == HestiaBudgetTransactionLoad.NextPage) {
                    CircularProgressIndicator(Modifier.size(20.dp))
                } else {
                    Text(stringResource(R.string.hestia_budget_transactions_next_page))
                }
            }
            state.transactions.isEmpty() && state.loading == null -> Text(
                stringResource(R.string.hestia_budget_transactions_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun HestiaBudgetFailureKind.transactionErrorResource(): Int = when (this) {
    HestiaBudgetFailureKind.Unavailable -> R.string.hestia_budget_unavailable_message
    HestiaBudgetFailureKind.Redirect -> R.string.hestia_redirect
    HestiaBudgetFailureKind.Network -> R.string.hestia_network_unavailable
    else -> R.string.hestia_invalid_response
}

@Composable
private fun BudgetTransactionRow(transaction: HestiaBudgetTransaction) {
    val locale = LocalLocale.current.platformLocale
    val amount = remember(locale, transaction.amount, transaction.currency, transaction.direction) {
        val signed = when (transaction.direction) {
            HestiaBudgetTransactionDirection.Credit -> transaction.amount
            HestiaBudgetTransactionDirection.Debit -> transaction.amount.negate()
            HestiaBudgetTransactionDirection.Unknown -> transaction.amount.abs()
        }
        val formatted = formatHestiaTransactionMoney(signed, transaction.currency, locale)
        if (transaction.direction == HestiaBudgetTransactionDirection.Credit) "+$formatted" else formatted
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(transaction.payee ?: transaction.details ?: stringResource(R.string.hestia_budget_transactions_row))
            if (transaction.payee != null) transaction.details?.let { BudgetTransactionCaption(it) }
            transaction.bookingDate?.let { BudgetTransactionCaption(it.toString()) }
            transaction.receipt?.let { BudgetTransactionReceiptChip(it, locale) }
        }
        Text(
            amount,
            textAlign = TextAlign.End,
            style = MaterialTheme.typography.titleSmall,
            color = if (transaction.direction == HestiaBudgetTransactionDirection.Credit) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun BudgetTransactionCaption(value: String) {
    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun BudgetTransactionReceiptChip(receipt: HestiaBudgetTransactionReceipt, locale: Locale) {
    val accessibilityLabel = stringResource(R.string.hestia_receipt_inbox_receipt)
    val needsReview = receipt.status == HestiaBudgetTransactionReceiptStatus.NeedsReview
    val reviewLabel = if (needsReview) stringResource(R.string.hestia_receipt_inbox_needs_review) else null
    val details = remember(locale, receipt) {
        val amount = if (receipt.total != null && receipt.currency != null) {
            formatHestiaTransactionMoney(receipt.total, receipt.currency, locale)
        } else {
            null
        }
        listOfNotNull(receipt.shopName?.takeUnless(String::isBlank), amount)
    }
    val summary = details.joinToString(" · ")
    Surface(
        shape = CircleShape,
        color = if (needsReview) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = accessibilityLabel
            (details + listOfNotNull(reviewLabel)).joinToString(" · ").takeUnless(String::isEmpty)?.let {
                stateDescription = it
            }
        },
    ) {
        Text(
            if (summary.isEmpty()) "🧾" else "🧾 $summary",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

internal fun formatHestiaTransactionMoney(amount: BigDecimal, code: String, locale: Locale): String = try {
    val currency = Currency.getInstance(code)
    val digits = currency.defaultFractionDigits
    if (digits < 0) "$amount $code" else NumberFormat.getCurrencyInstance(locale).apply {
        this.currency = currency
        maximumFractionDigits = digits
        minimumFractionDigits = digits
    }.format(amount)
} catch (_: IllegalArgumentException) {
    "${amount.toPlainString()} $code"
}
