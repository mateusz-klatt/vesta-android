package ie.klatt.vesta

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.text.NumberFormat

internal class HestiaReceiptGroupsActions(
    val onOpenList: () -> Unit = {},
    val onCloseList: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onLoadMore: () -> Unit = {},
    val onSelect: (String) -> Unit = {},
    val onCloseReceipt: () -> Unit = {},
    val onOpenGroup: (HestiaReceiptInboxSummary) -> Unit = {},
    val onCloseGroup: () -> Unit = {},
) {
    internal companion object {
        fun of(store: HestiaReceiptGroupsStore?): HestiaReceiptGroupsActions {
            if (store == null) return HestiaReceiptGroupsActions()
            return HestiaReceiptGroupsActions(
                onOpenList = store::openList,
                onCloseList = store::closeList,
                onRefresh = store::refreshList,
                onLoadMore = store::loadMore,
                onSelect = store::selectListed,
                onCloseReceipt = store::closeListed,
                onOpenGroup = store::openGroup,
                onCloseGroup = store::closeGroup,
            )
        }
    }
}

/** The group screen that covers the review, if any. [receiptId] is the receipt open in the review itself. */
@Composable
internal fun receiptGroupsOverlay(
    state: HestiaReceiptGroupsUi,
    receiptId: String?,
    actions: HestiaReceiptGroupsActions,
): Boolean {
    val list = state.list
    val shown = if (list == null) receiptId else list.selected?.id
    val sheet = state.sheet?.takeIf { it.receipt.id == shown }
    val selected = list?.selected
    when {
        sheet != null -> HestiaReceiptGroupScreen(sheet, actions)
        selected != null -> ListedReceiptScreen(selected, actions)
        list != null -> HestiaReceiptGroupListScreen(list, actions)
        else -> return false
    }
    return true
}

/** iOS's Receipt groups entry over the review queue. */
@Composable
internal fun HestiaReceiptGroupsEntry(enabled: Boolean, onOpen: () -> Unit) {
    HestiaTextButton(onClick = onOpen, enabled = enabled) {
        Icon(
            painterResource(R.drawable.ic_receipt_group),
            contentDescription = null,
            Modifier.size(20.dp),
            tint = if (enabled) MaterialTheme.colorScheme.primary else LocalContentColor.current,
        )
        Text(stringResource(R.string.hestia_receipt_groups), Modifier.padding(start = 8.dp))
    }
}

/** Marks a grouped receipt with the number of receipts in its group. */
@Composable
internal fun HestiaReceiptGroupBadge(group: HestiaReceiptGroupReference) {
    val count = NumberFormat.getIntegerInstance(LocalLocale.current.platformLocale).format(group.memberCount)
    val receipts = stringResource(R.string.hestia_receipt_inbox_receipts)
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_receipt_group), contentDescription = null, Modifier.size(16.dp))
            Text(stringResource(R.string.hestia_receipt_group_badge), style = MaterialTheme.typography.labelSmall)
            Icon(painterResource(R.drawable.ic_receipt_group_count), contentDescription = null, Modifier.size(16.dp))
            Text(
                count,
                Modifier.clearAndSetSemantics { contentDescription = "$receipts: $count" },
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** The badge on an open receipt, which opens its group. */
internal fun LazyListScope.receiptGroupButton(
    receipt: HestiaReceiptInboxSummary,
    enabled: Boolean,
    onOpen: (HestiaReceiptInboxSummary) -> Unit,
) {
    val group = receipt.group ?: return
    item {
        HestiaTextButton(onClick = { onOpen(receipt) }, enabled = enabled, contentPadding = PaddingValues()) {
            HestiaReceiptGroupBadge(group)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GroupScaffold(title: String, onDone: () -> Unit, content: @Composable (Modifier) -> Unit) {
    BackHandler(onBack = onDone)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = { HestiaTextButton(onClick = onDone) { Text(stringResource(R.string.display_settings_done)) } },
            )
        },
    ) { insets -> content(Modifier.fillMaxSize().padding(insets)) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HestiaReceiptGroupListScreen(list: HestiaReceiptGroupList, actions: HestiaReceiptGroupsActions) {
    GroupScaffold(stringResource(R.string.hestia_receipt_groups), actions.onCloseList) { modifier ->
        PullToRefreshBox(isRefreshing = list.refreshing, onRefresh = actions.onRefresh, modifier = modifier) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (list.status == HestiaReceiptGroupListStatus.Unavailable && !list.refreshing) {
                    item { GroupFailure(list.failure, actions.onRefresh) }
                }
                val complete = list.status == HestiaReceiptGroupListStatus.Loaded && list.nextCursor == null && !list.refreshing
                if (complete && list.receipts.isEmpty()) {
                    item { GroupNotice(stringResource(R.string.hestia_receipt_groups_empty)) }
                }
                items(list.receipts, key = { it.id }) { receipt ->
                    ReceiptInboxRow(receipt, !list.refreshing, showsShop = true, group = receipt.group, actions.onSelect)
                }
                if (list.nextCursor != null && !list.refreshing) item { GroupListPage(list, actions.onLoadMore) }
            }
        }
    }
}

@Composable
private fun GroupListPage(list: HestiaReceiptGroupList, onLoadMore: () -> Unit) {
    when {
        list.loadingMore -> CircularProgressIndicator(Modifier.size(24.dp))
        list.status == HestiaReceiptGroupListStatus.PageFailed -> GroupFailure(HestiaReceiptGroupFailure.Unavailable, onLoadMore)
        else -> HestiaTextButton(onClick = onLoadMore) { Text(stringResource(R.string.hestia_receipt_picker_load_more)) }
    }
}

/** A saved receipt opened from the list. Nothing on it can be changed. */
@Composable
private fun ListedReceiptScreen(receipt: HestiaReceiptInboxSummary, actions: HestiaReceiptGroupsActions) {
    val title = receipt.shopName ?: stringResource(R.string.hestia_receipt_inbox_receipt)
    GroupScaffold(title, actions.onCloseReceipt) { modifier ->
        Box(modifier) {
            ReceiptInboxDetail(
                HestiaReceiptInboxSelection(receipt),
                HestiaReceiptInboxDetail(receipt),
                HestiaReceiptInboxUi(groups = HestiaReceiptGroupsUi()),
                HestiaReceiptInboxReviewActions({}, {}, {}, groups = actions),
            )
        }
    }
}

/** One group: its receipts, its payment evidence and, when Hestia shares it, the bank transaction. Done returns to the receipt. */
@Composable
private fun HestiaReceiptGroupScreen(sheet: HestiaReceiptGroupSheet, actions: HestiaReceiptGroupsActions) {
    GroupScaffold(stringResource(R.string.hestia_receipt_group), actions.onCloseGroup) { modifier ->
        val group = sheet.group
        val failure = sheet.failure
        Box(modifier, contentAlignment = Alignment.Center) {
            when {
                group != null -> GroupContents(group)
                failure != null -> GroupFailure(failure) { actions.onOpenGroup(sheet.receipt) }
                else -> CircularProgressIndicator()
            }
        }
    }
}

@Composable
private fun GroupContents(group: HestiaReceiptGroup) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { GroupHeading(stringResource(R.string.hestia_receipt_inbox_receipts)) }
        group.total?.let { (amount, currency) ->
            item { ReceiptInboxValue(R.string.hestia_receipt_inbox_total, groupMoney(amount, currency)) }
        }
        items(group.members, key = { it.id }) { GroupMember(it) }
        group.evidence?.let { evidence ->
            item { GroupHeading(stringResource(R.string.hestia_receipt_group_evidence)) }
            item { GroupMember(evidence) }
        }
        group.payment?.let { payment ->
            item { GroupHeading(stringResource(R.string.hestia_receipt_picker_title)) }
            item { GroupPayment(payment) }
        }
    }
}

@Composable
private fun GroupHeading(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
}

@Composable
private fun GroupMember(member: HestiaReceiptGroupMember) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(member.shopName ?: stringResource(R.string.hestia_receipt_inbox_unknown_merchant))
            member.date?.let { ReceiptInboxCaption(it) }
        }
        member.amount?.let { amount ->
            Text(groupMoney(amount, member.currency), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
        }
    }
}

@Composable
private fun GroupPayment(payment: HestiaReceiptGroupPayment) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(payment.accountLabel)
        payment.bookingDate?.let { ReceiptInboxValue(R.string.hestia_receipt_inbox_date, it) }
        payment.amount?.let { amount ->
            val booked = listOfNotNull(amount, payment.currency).joinToString(" ")
            ReceiptInboxValue(R.string.hestia_receipt_inbox_booked_amount, booked)
        }
    }
}

@Composable
private fun GroupNotice(message: String) {
    Text(
        message,
        modifier = Modifier.fillMaxWidth().padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun GroupFailure(failure: HestiaReceiptGroupFailure, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.hestia_receipt_group_unavailable), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        failure.message?.let { Text(stringResource(it), textAlign = TextAlign.Center) }
        if (failure.retryable) HestiaTextButton(onClick = onRetry) { Text(stringResource(R.string.hestia_receipt_inbox_retry)) }
    }
}

@Composable
private fun groupMoney(amount: BigDecimal, currency: String?): String {
    val locale = LocalLocale.current.platformLocale
    return if (currency == null) {
        NumberFormat.getNumberInstance(locale).format(amount)
    } else {
        formatHestiaTransactionMoney(amount, currency, locale)
    }
}
