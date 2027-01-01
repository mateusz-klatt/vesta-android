package ie.klatt.vesta

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

internal sealed interface HestiaReceiptInboxContent {
    data object Loading : HestiaReceiptInboxContent
    data class Loaded(val receipts: List<HestiaReceiptInboxSummary>) : HestiaReceiptInboxContent
    data class Failed(@StringRes val message: Int, val retryable: Boolean = true) : HestiaReceiptInboxContent
}

internal data class HestiaReceiptInboxSelection(
    val summary: HestiaReceiptInboxSummary,
    val detail: HestiaReceiptInboxDetail? = null,
    val failure: HestiaReceiptInboxContent.Failed? = null,
    /** The detail's candidates still on offer: one Hestia refused to link is removed. */
    val candidates: List<HestiaReceiptCandidate> = emptyList(),
    /** The chosen bank transaction. Null saves the receipt without one. */
    val chosen: HestiaReceiptCandidate? = null,
    /** Whether a link or Don't link was chosen, by the owner or by an unambiguous match. */
    val hasLinkChoice: Boolean = false,
    val saving: Boolean = false,
    val issue: HestiaReceiptInboxIssue? = null,
    /** Whether the receipt is being read again after an issue, keeping what is shown until it succeeds. */
    val reloading: Boolean = false,
    /** The payment evidence Hestia suggested for this receipt, from contract 0.74.0. */
    val evidenceSuggestion: HestiaReceiptEvidenceSuggestion? = null,
    /** Whether Attach as evidence waits for the owner to confirm it, as iOS's alert does. */
    val confirmingEvidence: Boolean = false,
) {
    private val currentDetail: HestiaReceiptInboxDetail? get() = detail?.takeIf { it.summary.id == summary.id }

    /** Only an imported receipt without a bank link, listed and read as such, is saved here. */
    val canEdit: Boolean get() = summary.isEditableInReview && currentDetail?.summary?.isEditableInReview == true

    val hasUnknownKind: Boolean get() = summary.kind == null || currentDetail?.summary?.kind == null

    /** The detail a Save would confirm, or null while Save is not possible. */
    val saveable: HestiaReceiptInboxDetail?
        get() = currentDetail?.takeIf {
            !saving && !reloading && issue?.blocksSave != true && canEdit && !hasUnknownKind && (candidates.isEmpty() || hasLinkChoice) &&
                it.confirmPlan is HestiaReceiptInboxConfirmPlan.Ready
        }

    val canSave: Boolean get() = saveable != null

    /**
     * Like iOS, only a purchase paid by card or transfer, ready to save, can link a searched transaction.
     * A stale receipt version waits for a reload, as Save does.
     */
    val canPickTransaction: Boolean
        get() = offersTransactionSearch && !saving && !reloading && issue?.blocksSave != true

    /** Whether Find another transaction… is shown; it is enabled only while [canPickTransaction]. */
    val offersTransactionSearch: Boolean
        get() = currentDetail?.takeIf {
            canEdit && !hasUnknownKind && it.summary.kind == HestiaReceiptKind.Purchase &&
                it.summary.payment.canLink && it.confirmPlan is HestiaReceiptInboxConfirmPlan.Ready
        } != null

    /** Like iOS, the suggestion shows only while no bank transaction is on offer for an editable receipt. */
    val offeredEvidence: HestiaReceiptEvidenceSuggestion?
        get() = evidenceSuggestion?.takeIf { canEdit && candidates.isEmpty() && it.sourceId == summary.id }

    /** Nothing else runs while evidence is attached, and a stale receipt version waits for a reload. */
    val canAttachEvidence: Boolean
        get() = offeredEvidence != null && !saving && !reloading && issue?.blocksSave != true

    fun canSelect(candidate: HestiaReceiptCandidate, canMatch: Boolean): Boolean =
        !saving && !reloading && canEdit && canMatch && candidates.any { it === candidate } && candidate.isLinkable
}

/**
 * A Save that did not go through. [reopens] offers to read the receipt again. With [blocksSave],
 * the receipt's version is stale, so Save waits until that read succeeds.
 */
internal data class HestiaReceiptInboxIssue(
    @param:StringRes val message: Int,
    val reopens: Boolean = false,
    val blocksSave: Boolean = false,
)

internal data class HestiaReceiptInboxUi(
    val content: HestiaReceiptInboxContent = HestiaReceiptInboxContent.Loading,
    val selection: HestiaReceiptInboxSelection? = null,
    val isRefreshing: Boolean = false,
    val showsMatching: Boolean = false,
    /** The device transaction search Hestia advertised, or null when it offers none. */
    val transactionSearch: HestiaReceiptTransactionSearchContract? = null,
    /** Whether Hestia advertised device evidence, from contract 0.74.0. */
    val offersEvidence: Boolean = false,
    /** iOS's evidence status, kept until another receipt opens. */
    val evidence: HestiaReceiptEvidenceState? = null,
    /** The transaction picker over the selected receipt. */
    val picker: HestiaReceiptPickerUi? = null,
    /** Receipt groups, or null while Hestia offers none. */
    val groups: HestiaReceiptGroupsUi? = null,
    /** The outcome of a Save that failed after its receipt was closed. */
    @param:StringRes val notice: Int? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaReceiptInboxScreen(
    state: HestiaReceiptInboxUi,
    onSelect: (String) -> Unit,
    onRefresh: () -> Unit,
    onRetryDetail: (String) -> Unit,
    onBackToInbox: () -> Unit,
    onClose: () -> Unit,
    review: HestiaReceiptInboxReviewActions,
) {
    val selected = state.selection
    val detail = selected?.detail?.takeIf { it.summary.id == selected.summary.id }
    if (state.groups != null && receiptGroupsOverlay(state.groups, detail?.summary?.id, review.groups)) return
    val picker = state.picker?.takeIf { detail != null }
    val onDismiss = when {
        picker != null -> review.picker.onClose
        selected == null -> onClose
        else -> onBackToInbox
    }
    BackHandler(onBack = onDismiss)
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val title = if (picker != null) {
                        stringResource(R.string.hestia_receipt_picker_title)
                    } else if (selected == null) {
                        stringResource(R.string.hestia_receipt_inbox_receipts)
                    } else {
                        detail?.summary?.shopName ?: selected.summary.shopName
                            ?: stringResource(R.string.hestia_receipt_inbox_receipt)
                    }
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                actions = {
                    if (selected?.saving == true) CircularProgressIndicator(Modifier.size(24.dp))
                    val dismiss = if (picker != null) R.string.hestia_receipt_picker_cancel else R.string.display_settings_done
                    HestiaTextButton(onClick = onDismiss, enabled = picker?.confirming != true) { Text(stringResource(dismiss)) }
                },
            )
        },
    ) { insets ->
        val contentModifier = Modifier.fillMaxSize().padding(insets)
        if (selected == null) {
            ReceiptInboxQueue(state, onSelect, onRefresh, review.groups.onOpenList, contentModifier)
        } else if (picker != null) {
            HestiaReceiptTransactionPicker(picker, review.picker, contentModifier)
        } else {
            Box(contentModifier, contentAlignment = Alignment.Center) {
                when {
                    detail != null -> ReceiptInboxDetail(selected, detail, state, review)
                    selected.failure != null -> ReceiptInboxFailure(selected.failure) { onRetryDetail(selected.summary.id) }
                    else -> CircularProgressIndicator()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReceiptInboxQueue(
    state: HestiaReceiptInboxUi,
    onSelect: (String) -> Unit,
    onRefresh: () -> Unit,
    onGroups: () -> Unit,
    modifier: Modifier,
) {
    val receipts = (state.content as? HestiaReceiptInboxContent.Loaded)?.receipts.orEmpty()
    val groups = remember(receipts) { groupHestiaReceiptInbox(receipts) }
    PullToRefreshBox(isRefreshing = state.isRefreshing, onRefresh = onRefresh, modifier = modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.groups != null) item { HestiaReceiptGroupsEntry(!state.isRefreshing, onGroups) }
            if (state.evidence == HestiaReceiptEvidenceState.Attached) item { HestiaReceiptEvidenceAttached() }
            state.notice?.let { notice ->
                item {
                    Text(
                        stringResource(notice),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            groups.forEach { group ->
                item {
                    Text(
                        group.title ?: stringResource(R.string.hestia_receipt_inbox_unknown_merchant),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                items(group.receipts) { receipt ->
                    val badge = receipt.group.takeIf { state.groups != null }
                    ReceiptInboxRow(receipt, !state.isRefreshing, showsShop = false, group = badge, onSelect)
                }
            }
        }
        Box(Modifier.align(Alignment.Center), contentAlignment = Alignment.Center) {
            when (val content = state.content) {
                HestiaReceiptInboxContent.Loading -> CircularProgressIndicator()
                is HestiaReceiptInboxContent.Failed -> ReceiptInboxFailure(content, onRefresh)
                is HestiaReceiptInboxContent.Loaded -> {
                    if (receipts.isEmpty()) {
                        Text(
                            stringResource(R.string.hestia_receipt_inbox_empty),
                            modifier = Modifier.padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReceiptInboxRow(
    receipt: HestiaReceiptInboxSummary,
    enabled: Boolean,
    showsShop: Boolean,
    group: HestiaReceiptGroupReference?,
    onSelect: (String) -> Unit,
) {
    val amount = receipt.localizedTotal()
    Row(
        modifier = Modifier.fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button) { onSelect(receipt.id) }
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showsShop) Text(receipt.shopName ?: stringResource(R.string.hestia_receipt_inbox_unknown_merchant))
            ReceiptInboxBadge(receipt.status)
            group?.let { HestiaReceiptGroupBadge(it) }
            receipt.date?.let { ReceiptInboxCaption(it) }
            receipt.invoiceNumber?.let { ReceiptInboxCaption(it) }
            ReceiptInboxHints(receipt)
            if (receipt.hasBankLink) ReceiptInboxLinked(receipt.linkedTransaction)
        }
        if (amount != null) {
            Text(amount, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
        }
    }
}

/** The receipt review's Transaction choices and Save. */
internal class HestiaReceiptInboxReviewActions(
    val onSelectCandidate: (HestiaReceiptCandidate?) -> Unit,
    val onSave: () -> Unit,
    val onReload: () -> Unit,
    val picker: HestiaReceiptPickerActions = HestiaReceiptPickerActions(),
    val evidence: HestiaReceiptEvidenceActions = HestiaReceiptEvidenceActions(),
    val groups: HestiaReceiptGroupsActions = HestiaReceiptGroupsActions(),
)

@Composable
internal fun ReceiptInboxDetail(
    selection: HestiaReceiptInboxSelection,
    detail: HestiaReceiptInboxDetail,
    state: HestiaReceiptInboxUi,
    review: HestiaReceiptInboxReviewActions,
) {
    val showsMatching = state.showsMatching
    val listed = selection.summary
    val receipt = detail.summary
    val finishOnWeb = !selection.canEdit && (receipt.status.requiresWebReview ||
        (listed.status.requiresWebReview && receipt.status == HestiaReceiptInboxStatus.Imported))
    // The items after the issue: Finish on the web and the evidence status, which is one item when shown.
    val afterIssue = (if (finishOnWeb) 1 else 0) + (if (state.evidence != null) 1 else 0)
    val list = rememberLazyListState()
    // A blocking issue can arrive while the picker covers the receipt, whose list then starts at the top.
    val blocking = selection.issue?.takeIf { it.blocksSave }
    // The issue's index follows the list's current structure: a row added before it, such as Find another
    // transaction… after a late feature probe, retargets a pending reveal.
    val total by remember(list) { derivedStateOf { list.layoutInfo.totalItemsCount } }
    val issueIndex = total - 1 - afterIssue
    // A reveal that completed for this issue is not repeated when the index changes later.
    var revealed by remember(blocking) { mutableStateOf(false) }
    var inspectedCandidate by remember(listed.id) { mutableStateOf<Pair<HestiaReceiptCandidate, String>?>(null) }
    LaunchedEffect(blocking, issueIndex) {
        if (blocking != null && !revealed && issueIndex >= 0) {
            list.revealIssue(issueIndex)
            revealed = true
        }
    }
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                stringResource(R.string.hestia_receipt_inbox_receipt),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
        }
        item { ReceiptInboxBadge(receipt.status) }
        receipt.shopName?.let { item { ReceiptInboxValue(R.string.hestia_receipt_inbox_shop, it) } }
        receipt.date?.let { item { ReceiptInboxValue(R.string.hestia_receipt_inbox_date, it) } }
        receipt.totalAmount?.let {
            item { ReceiptInboxValue(R.string.hestia_receipt_inbox_total, amountWithCurrency(it, receipt.currency)) }
        }
        receipt.invoiceNumber?.let { item { ReceiptInboxValue(R.string.hestia_receipt_inbox_receipt, it) } }
        if (receipt.gatewayStatus != null || receipt.payeeHost != null) item { ReceiptInboxHints(receipt) }
        if (receipt.hasBankLink) item { ReceiptInboxLinked(receipt.withTransactionFrom(listed).linkedTransaction) }
        if (showsMatching) {
            detail.fx?.let { fx -> item { ReceiptInboxFx(fx) } }
        }
        if (state.groups != null) {
            receiptGroupButton(receipt, !selection.saving && !selection.reloading, review.groups.onOpenGroup)
        }
        if (selection.canEdit) {
            val canSearch = showsMatching && state.transactionSearch != null
            receiptTransaction(selection, showsMatching, review.onSelectCandidate) { candidate, label ->
                inspectedCandidate = candidate to label
            }
            if (canSearch) receiptFindTransaction(selection, review.picker.onOpen)
            receiptEvidenceSuggestion(selection, review.evidence)
            receiptSave(selection, detail.confirmPlan, detail.summary.currency, review.onSave)
        }
        // Its own item after Save, so scrolling to it shows the message first; a read-only receipt still explains why.
        selection.issue?.let { issue -> item(key = ReceiptIssueKey) { Column { ReceiptInboxIssue(issue, selection, review.onReload) } } }
        if (finishOnWeb) {
            item { ReceiptInboxCaption(stringResource(R.string.hestia_receipt_inbox_finish_on_web)) }
        }
        val queued = (state.content as? HestiaReceiptInboxContent.Loaded)?.receipts.orEmpty().any { it.id == listed.id }
        receiptEvidenceStatus(state.evidence, selection, queued, review.evidence)
    }
    inspectedCandidate?.takeIf { (candidate, _) -> selection.candidates.contains(candidate) }?.let { (candidate, label) ->
        ReceiptCandidateDetailDialog(candidate, label) { inspectedCandidate = null }
    }
    HestiaReceiptEvidenceConfirmation(selection, review.evidence)
}

private fun LazyListScope.receiptTransaction(
    selection: HestiaReceiptInboxSelection,
    showsMatching: Boolean,
    onSelect: (HestiaReceiptCandidate?) -> Unit,
    onInspect: (HestiaReceiptCandidate, String) -> Unit,
) {
    item {
        Text(
            stringResource(R.string.hestia_receipt_inbox_transaction),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
    }
    item {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showsMatching) {
                val labels = describeCandidates(selection.candidates, day = { it.bookingDate }) { candidate ->
                    candidate.fx?.breakdown to candidate.fx?.conflicting
                }
                selection.candidates.forEachIndexed { index, candidate ->
                    ReceiptInboxCandidate(candidate, labels[index], selection, onSelect) {
                        onInspect(candidate, labels[index])
                    }
                }
            } else {
                ReceiptInboxCaption(stringResource(R.string.hestia_submission_no_matches))
            }
            val unlinked = selection.chosen == null && (selection.hasLinkChoice || selection.candidates.isEmpty())
            ReceiptCandidateOption(
                stringResource(R.string.hestia_submission_dont_link), unlinked,
                !selection.saving && !selection.reloading && showsMatching,
            ) { onSelect(null) }
        }
    }
}

/** iOS's way to search any bank transaction when the candidates are wrong. */
private fun LazyListScope.receiptFindTransaction(selection: HestiaReceiptInboxSelection, onOpen: () -> Unit) {
    if (selection.offersTransactionSearch) {
        item {
            HestiaTextButton(onClick = onOpen, enabled = selection.canPickTransaction) {
                Text(stringResource(R.string.hestia_receipt_picker_open))
            }
        }
    }
}

@Composable
private fun ReceiptInboxCandidate(
    candidate: HestiaReceiptCandidate,
    label: String,
    selection: HestiaReceiptInboxSelection,
    onSelect: (HestiaReceiptCandidate?) -> Unit,
    onInspect: () -> Unit,
) {
    val bankTexts = receiptCandidateBankTexts(candidate)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            ReceiptCandidateOption(
                label,
                selection.chosen === candidate,
                selection.canSelect(candidate, canMatch = true),
            ) { onSelect(candidate) }
        }
        if (!bankTexts.isEmpty) {
            IconButton(onClick = onInspect) {
                Icon(
                    painter = painterResource(R.drawable.ic_info),
                    contentDescription = stringResource(R.string.hestia_receipt_inbox_transaction),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
    if (candidate.fx != null || !bankTexts.isEmpty) {
        Column(Modifier.padding(start = 48.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            candidate.fx?.let { fx ->
                ReceiptInboxFx(fx.breakdown)
                if (fx.conflicting) ReceiptFxConflict()
            }
            bankTexts.lines.forEach { line ->
                Text(
                    bidiIsolateBankText(line),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ReceiptCandidateDetailDialog(
    candidate: HestiaReceiptCandidate,
    label: String,
    onDismiss: () -> Unit,
) {
    val bankTexts = receiptCandidateBankTexts(candidate)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.hestia_receipt_inbox_transaction)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                        candidate.fx?.let { fx ->
                            ReceiptInboxFx(fx.breakdown)
                            if (fx.conflicting) ReceiptFxConflict()
                        }
                        bankTexts.lines.forEach { line ->
                            Text(
                                bidiIsolateBankText(line),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.display_settings_done))
            }
        },
    )
}

private fun LazyListScope.receiptSave(
    selection: HestiaReceiptInboxSelection,
    plan: HestiaReceiptInboxConfirmPlan,
    currency: String?,
    onSave: () -> Unit,
) {
    item {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (selection.hasUnknownKind) {
                ReceiptInboxValue(R.string.hestia_submission_kind, stringResource(R.string.hestia_receipt_inbox_unknown))
            } else {
                ReceiptInboxPlanNote(plan, currency)
            }
            Button(onClick = onSave, enabled = selection.canSave, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.hestia_submission_save))
            }
        }
    }
}

/** The receipt list item that shows its issue and Try again. */
private const val ReceiptIssueKey = "receipt-issue"

/** Once the list has a visible height, scrolls once to the issue at [index], unless it is already whole on screen. */
private suspend fun LazyListState.revealIssue(index: Int) {
    snapshotFlow { layoutInfo.viewportSize.height > 0 }.first { it }
    val info = layoutInfo
    info.visibleItemsInfo.firstOrNull { it.key == ReceiptIssueKey }?.let { item ->
        if (item.offset >= info.viewportStartOffset && item.offset + item.size <= info.viewportEndOffset) return
    }
    animateScrollToItem(index)
}

@Composable
private fun ReceiptInboxIssue(
    issue: HestiaReceiptInboxIssue,
    selection: HestiaReceiptInboxSelection,
    onReopen: () -> Unit,
) {
    Text(
        stringResource(issue.message),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (issue.reopens) {
        HestiaTextButton(onClick = onReopen, enabled = !selection.saving && !selection.reloading) {
            Text(stringResource(R.string.hestia_receipt_inbox_retry))
        }
    }
}

@Composable
internal fun ReceiptInboxPlanNote(plan: HestiaReceiptInboxConfirmPlan, currency: String?) {
    val (title, message) = when (plan) {
        is HestiaReceiptInboxConfirmPlan.Blocked -> when (plan.error) {
            HestiaReceiptConfirmLineError.InvalidForm ->
                R.string.hestia_receipt_inbox_rejected to R.string.hestia_submission_rejected
            HestiaReceiptConfirmLineError.InvalidTotal ->
                R.string.hestia_receipt_inbox_total to R.string.hestia_receipt_inbox_invalid_total
            HestiaReceiptConfirmLineError.TotalMismatch ->
                R.string.hestia_receipt_inbox_totals_mismatch to R.string.hestia_submission_items_mismatch
        }
        is HestiaReceiptInboxConfirmPlan.Ready -> when (plan.adjustment) {
            HestiaReceiptTotalAdjustment.Remainder -> null to R.string.hestia_receipt_inbox_partial_items
            HestiaReceiptTotalAdjustment.Summary -> null to R.string.hestia_receipt_inbox_unusable_items
            null -> return
        }
    }
    title?.let { Text(stringResource(it)) }
    val added = (plan as? HestiaReceiptInboxConfirmPlan.Ready)?.adjustmentAmount
    ReceiptInboxCaption(
        if (added == null) stringResource(message) else stringResource(message, localizedAmount(added, currency, exact = true)),
    )
}

@Composable
private fun ReceiptInboxFx(fx: HestiaReceiptInboxFx) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ReceiptInboxValue(
            R.string.hestia_receipt_inbox_receipt_amount,
            amountWithCurrency(fx.receiptAmount, fx.receiptCurrency),
        )
        ReceiptInboxValue(
            R.string.hestia_receipt_inbox_booked_amount,
            amountWithCurrency(fx.bookedAmount, fx.bookedCurrency),
        )
        fx.quote?.let {
            ReceiptInboxValue(
                R.string.hestia_receipt_inbox_nbp_rate,
                "${it.rate} PLN / ${it.unitCurrency} · ${it.publicationDate}",
            )
        }
    }
}

@Composable
private fun ReceiptInboxBadge(status: HestiaReceiptInboxStatus) {
    val title = when (status) {
        HestiaReceiptInboxStatus.Imported -> R.string.hestia_receipt_inbox_imported
        HestiaReceiptInboxStatus.NeedsReview -> R.string.hestia_receipt_inbox_needs_review
        HestiaReceiptInboxStatus.Draft -> R.string.hestia_receipt_inbox_draft
        HestiaReceiptInboxStatus.Confirmed -> R.string.hestia_receipt_inbox_confirmed
        HestiaReceiptInboxStatus.Unknown -> R.string.hestia_receipt_inbox_unknown
    }
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceVariant) {
        Text(stringResource(title), Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ReceiptInboxHints(receipt: HestiaReceiptInboxSummary) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        receipt.gatewayStatus?.let { ReceiptInboxValue(R.string.hestia_receipt_inbox_payment, it.wireValue) }
        receipt.payeeHost?.let { payee ->
            val label = if (receipt.hasDocument == false) {
                stringResource(R.string.hestia_receipt_inbox_payment_without_document, payee)
            } else {
                payee
            }
            ReceiptInboxCaption(label)
        }
    }
}

/** U+1F3E6, a bank. */
private const val BankSymbol = "\uD83C\uDFE6"

/** The bank symbol with the booking date and the amount, as on iOS. A screen reader gets words for the symbol. */
@Composable
private fun ReceiptInboxLinked(transaction: HestiaReceiptLinkedTransaction?) {
    val name = stringResource(R.string.hestia_receipt_inbox_linked_transaction)
    val details = transaction?.details
    ReceiptInboxCaption(
        listOfNotNull(BankSymbol, details).joinToString(" "),
        Modifier.semantics { contentDescription = listOfNotNull(name, details).joinToString(", ") },
    )
}

@Composable
internal fun ReceiptInboxCaption(content: String, modifier: Modifier = Modifier) {
    Text(content, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ReceiptInboxValue(@StringRes label: Int, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        ReceiptInboxCaption(stringResource(label))
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End)
    }
}

@Composable
private fun ReceiptInboxFailure(failure: HestiaReceiptInboxContent.Failed, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(failure.message), textAlign = TextAlign.Center)
        if (failure.retryable) {
            HestiaTextButton(onClick = onRetry) { Text(stringResource(R.string.hestia_receipt_inbox_retry)) }
        }
    }
}

@Composable
private fun HestiaReceiptInboxSummary.localizedTotal(): String? = totalAmount?.let { localizedAmount(it, currency) }

@Composable
private fun localizedAmount(amount: String, currency: String?, exact: Boolean = false): String {
    val currencyCode = currency ?: return amount
    val decimal = amount.toBigDecimalOrNull() ?: return amountWithCurrency(amount, currencyCode)
    val locale = LocalLocale.current.platformLocale
    val decimals = if (exact) ReceiptMoneyDecimals else 0
    return hestiaMoneyFormat(locale, currencyCode, decimals)?.invoke(decimal) ?: amountWithCurrency(amount, currencyCode)
}

private fun amountWithCurrency(amount: String?, currency: String?): String =
    listOfNotNull(amount, currency).joinToString(" ")
