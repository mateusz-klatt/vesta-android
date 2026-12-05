package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal sealed interface HestiaReceiptPickerResults {
    data object Idle : HestiaReceiptPickerResults
    data object Loading : HestiaReceiptPickerResults
    data class Loaded(val transactions: List<HestiaReceiptSearchTransaction>) : HestiaReceiptPickerResults
    data class Failed(@param:StringRes val message: Int) : HestiaReceiptPickerResults
}

/** The transaction picker: the owner's search, its results and the next page. */
internal data class HestiaReceiptPickerUi(
    val query: HestiaReceiptTransactionQuery = HestiaReceiptTransactionQuery(""),
    /** Whether Hestia's picker contract offers the sort and linked-row options. */
    val showsOptions: Boolean = false,
    val receiptCurrency: String? = null,
    val results: HestiaReceiptPickerResults = HestiaReceiptPickerResults.Idle,
    val loadingMore: Boolean = false,
    @param:StringRes val pageFailure: Int? = null,
    val canLoadMore: Boolean = false,
    /** Whether Hestia refused the next page's cursor, so a retry starts the search over. */
    val restartsSearch: Boolean = false,
    /** Whether a tapped transaction is being linked and the receipt saved. */
    val confirming: Boolean = false,
    /** Why Hestia refused the last tapped transaction. */
    val refusal: HestiaReceiptPickerRefusal? = null,
    /** The receipt's issue that blocks every link until Try again reads the receipt, shown over the rows. */
    @param:StringRes val blockedBy: Int? = null,
) {
    fun currencyMatches(transaction: HestiaReceiptSearchTransaction): Boolean = transaction.currency == receiptCurrency

    /** Like iOS, only an available row in the receipt's currency from the shown results is linked. */
    fun canPick(transaction: HestiaReceiptSearchTransaction): Boolean =
        blockedBy == null && !loadingMore && !confirming && transaction.isLinkable && currencyMatches(transaction) &&
            (results as? HestiaReceiptPickerResults.Loaded)?.transactions?.any { it === transaction } == true
}

/** Hestia's refusal of a tapped transaction, shown as iOS does: a title, why, and the wire code. */
internal data class HestiaReceiptPickerRefusal(
    @param:StringRes val title: Int,
    @param:StringRes val message: Int?,
    val code: String,
) {
    internal companion object {
        fun of(kind: HestiaReceiptInboxFailureKind): HestiaReceiptPickerRefusal = when (kind) {
            HestiaReceiptInboxFailureKind.LinkTaken -> HestiaReceiptPickerRefusal(
                R.string.hestia_receipt_picker_already_linked, R.string.hestia_submission_link_rejected,
                HestiaReceiptWriteCode.LinkTaken.wireValue,
            )
            else -> HestiaReceiptPickerRefusal(
                R.string.hestia_receipt_picker_stale, R.string.hestia_receipt_inbox_match_changed,
                HestiaReceiptWriteCode.LinkStale.wireValue,
            )
        }
    }
}

/** The transaction picker's actions. */
internal class HestiaReceiptPickerActions(
    val onOpen: () -> Unit = {},
    val onClose: () -> Unit = {},
    val onSearch: (HestiaReceiptTransactionQuery) -> Unit = {},
    val onLoadMore: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onPick: (HestiaReceiptSearchTransaction) -> Unit = {},
) {
    internal companion object {
        fun of(store: HestiaReceiptInboxStore) = HestiaReceiptPickerActions(
            onOpen = store::openPicker,
            onClose = store::closePicker,
            onSearch = store::searchTransactions,
            onLoadMore = store::loadMoreTransactions,
            onRetry = store::retrySearch,
            onPick = store::pickTransaction,
        )
    }
}

@Composable
internal fun HestiaReceiptTransactionPicker(
    picker: HestiaReceiptPickerUi,
    actions: HestiaReceiptPickerActions,
    modifier: Modifier = Modifier,
) {
    val query = picker.query
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OutlinedTextField(
                value = query.text,
                onValueChange = { actions.onSearch(query.copy(text = it)) },
                label = { Text(stringResource(R.string.hestia_receipt_picker_search)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (picker.showsOptions) item { PickerOptions(query, actions.onSearch) }
        if (picker.confirming) item { PickerProgress(R.string.hestia_receipt_picker_linking) }
        picker.refusal?.let { item { PickerRefusal(it) } }
        picker.blockedBy?.let { blocked ->
            item {
                Text(
                    stringResource(blocked),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        pickerResults(picker, actions)
    }
}

@Composable
private fun PickerOptions(query: HestiaReceiptTransactionQuery, onSearch: (HestiaReceiptTransactionQuery) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PickerCaption(stringResource(R.string.hestia_receipt_picker_sort))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((sort, label) in listOf(
                HestiaReceiptTransactionSort.Date to R.string.hestia_receipt_picker_closest_date,
                HestiaReceiptTransactionSort.Amount to R.string.hestia_receipt_picker_closest_amount,
            )) {
                FilterChip(
                    selected = query.sort == sort,
                    onClick = { if (query.sort != sort) onSearch(query.copy(sort = sort)) },
                    label = { Text(stringResource(label)) },
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Switch) { onSearch(query.copy(includeLinked = !query.includeLinked)) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.hestia_receipt_picker_show_linked), Modifier.weight(1f))
            Switch(checked = query.includeLinked, onCheckedChange = null)
        }
    }
}

private fun LazyListScope.pickerResults(picker: HestiaReceiptPickerUi, actions: HestiaReceiptPickerActions) {
    when (val results = picker.results) {
        HestiaReceiptPickerResults.Idle -> Unit
        HestiaReceiptPickerResults.Loading -> item { PickerProgress() }
        is HestiaReceiptPickerResults.Failed -> item { PickerFailure(results.message, actions.onRetry) }
        is HestiaReceiptPickerResults.Loaded -> {
            if (results.transactions.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.hestia_receipt_picker_empty),
                        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                        textAlign = TextAlign.Center,
                    )
                }
            }
            items(results.transactions, key = { it.id }) { transaction ->
                PickerRow(transaction, picker) { actions.onPick(transaction) }
            }
            picker.pageFailure?.let { failure -> item { PickerFailure(failure, onRetry = null) } }
            if (results.transactions.any { it.holder == null }) {
                item { PickerCaption(stringResource(R.string.hestia_receipt_picker_footer)) }
            }
            if (picker.canLoadMore) {
                item {
                    if (picker.loadingMore) {
                        PickerProgress()
                    } else {
                        val title = if (picker.pageFailure == null) {
                            R.string.hestia_receipt_picker_load_more
                        } else {
                            R.string.hestia_receipt_inbox_retry
                        }
                        val retry = if (picker.pageFailure == null) actions.onLoadMore else actions.onRetry
                        TextButton(onClick = retry) { Text(stringResource(title)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerRow(transaction: HestiaReceiptSearchTransaction, picker: HestiaReceiptPickerUi, onPick: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val name = transaction.counterparty ?: transaction.title ?: stringResource(R.string.hestia_receipt_inbox_unknown)
    val details = listOfNotNull(
        transaction.date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)) ?: "—",
        transaction.dateDeltaDays?.let { days ->
            val number = NumberFormat.getIntegerInstance(locale).format(days)
            stringResource(R.string.hestia_receipt_picker_day_delta, if (days > 0) "+$number" else number)
        },
        transaction.accountLabel,
    ).joinToString(" · ")
    Column(
        Modifier.fillMaxWidth()
            .clickable(enabled = picker.canPick(transaction), role = Role.Button, onClick = onPick)
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, Modifier.weight(1f))
            Text(formatHestiaTransactionMoney(transaction.amount, transaction.currency, locale))
        }
        PickerCaption(details)
        transaction.holder?.let { PickerCaption(stringResource(it.label)) }
        if (!picker.currencyMatches(transaction)) {
            PickerCaption(stringResource(R.string.hestia_receipt_picker_currency_differs))
        }
        if (transaction.fx?.conflicting == true) ReceiptFxConflict()
    }
}

private val HestiaReceiptTransactionHolder.label: Int
    get() = when (this) {
        HestiaReceiptTransactionHolder.Receipt -> R.string.hestia_receipt_picker_linked_receipt
        HestiaReceiptTransactionHolder.Group -> R.string.hestia_receipt_picker_reserved_group
        HestiaReceiptTransactionHolder.Transfer -> R.string.hestia_receipt_picker_transfer
        HestiaReceiptTransactionHolder.Unknown -> R.string.hestia_receipt_inbox_linked_transaction
    }

@Composable
private fun PickerRefusal(refusal: HestiaReceiptPickerRefusal) {
    Column(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(refusal.title), color = MaterialTheme.colorScheme.error)
        refusal.message?.let { PickerCaption(stringResource(it)) }
        PickerCaption(refusal.code)
    }
}

@Composable
private fun PickerProgress(@StringRes label: Int = R.string.hestia_receipt_picker_searching) {
    Row(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(24.dp))
        Text(stringResource(label))
    }
}

@Composable
private fun PickerFailure(@StringRes message: Int, onRetry: (() -> Unit)?) {
    Column(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(R.string.hestia_receipt_picker_failed), color = MaterialTheme.colorScheme.error)
        PickerCaption(stringResource(message))
        onRetry?.let { TextButton(onClick = it) { Text(stringResource(R.string.hestia_receipt_inbox_retry)) } }
    }
}

@Composable
private fun PickerCaption(content: String) {
    Text(content, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
