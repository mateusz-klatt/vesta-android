package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@MainThread
internal class HestiaReceiptInboxStore(
    private val requests: CoroutineScope,
    private val api: HestiaReceiptInboxApi,
    private val currentAccess: () -> HestiaPairedDeviceAccess?,
    private val onDenied: () -> Unit,
) {
    private val mutableUi = MutableStateFlow<HestiaReceiptInboxUi?>(null)
    val ui = mutableUi.asStateFlow()

    private var active: Active? = null
    private var listJob: Job? = null
    private var detailJob: Job? = null
    private var saveJob: Job? = null
    private var featuresJob: Job? = null
    private var searchJob: Job? = null
    private var searchGeneration = 0L
    private var searchCursor: String? = null
    private val searchCursors = mutableSetOf<String>()

    fun bind() {
        if (active != null && !hasCurrentScope()) close()
    }

    fun hasCurrentScope(): Boolean = active?.let(::isCurrent) == true

    fun open() {
        val access = currentAccess() ?: return
        // A refresh waits for the Save in flight, as its outcome updates the queue.
        if (isSaving() && hasCurrentScope()) return
        close()
        val scope = HestiaReceiptInboxScope(access.credential, access.grants)
        active = Active(access, scope)
        mutableUi.value = HestiaReceiptInboxUi(showsMatching = scope.canMatch)
        loadQueue()
        loadTransactionSearch()
    }

    fun close() {
        active = null
        listJob?.cancel()
        detailJob?.cancel()
        saveJob?.cancel()
        featuresJob?.cancel()
        cancelSearch()
        mutableUi.value = null
    }

    private fun loadTransactionSearch() {
        val opened = active ?: return
        if (!opened.scope.canMatch) return
        featuresJob = requests.launch {
            val contract = api.transactionSearch(opened.scope) { isCurrent(opened) }
            update(opened) { it.copy(transactionSearch = contract) }
        }
    }

    private fun loadQueue() {
        val opened = active ?: return
        listJob = requests.launch {
            try {
                val receipts = loadAll(opened)
                update(opened) { it.copy(content = HestiaReceiptInboxContent.Loaded(receipts)) }
            } catch (failure: HestiaReceiptInboxFailure) {
                if (!handleDenial(opened, failure)) update(opened) { it.copy(content = failure.kind.toUi()) }
            }
        }
    }

    private suspend fun loadAll(opened: Active): List<HestiaReceiptInboxSummary> {
        val receipts = LinkedHashMap<String, HestiaReceiptInboxSummary>()
        val cursors = mutableSetOf<String>()
        var cursor: HestiaReceiptInboxCursor? = null
        do {
            if (cursors.size >= MaxPages) throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.InvalidResponse)
            val page = api.list(opened.scope, cursor, opened.filter) { isCurrent(opened) }
            opened.filter = page.filter
            for (receipt in page.receipts) {
                receipts.putIfAbsent(receipt.id, receipt)
            }
            cursor = page.nextCursor?.takeIf { cursors.add(it.value) }
        } while (cursor != null)
        return receipts.values.toList()
    }

    fun select(id: String) {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val list = state.content as? HestiaReceiptInboxContent.Loaded ?: return
        if (state.isRefreshing || isSaving()) return
        val summary = list.receipts.firstOrNull { it.id == id } ?: return
        detailJob?.cancel()
        cancelSearch()
        mutableUi.value = state.copy(selection = HestiaReceiptInboxSelection(summary), notice = null, picker = null)
        detailJob = requests.launch {
            try {
                val detail = api.detail(opened.scope, id) { isCurrent(opened) && selected(id) }
                val canMatch = canMatch(opened)
                update(opened) { it.copy(showsMatching = canMatch) }
                updateSelection(opened, id) { it.withDetail(detail, canMatch) }
            } catch (failure: HestiaReceiptInboxFailure) {
                if (!handleDenial(opened, failure)) updateSelection(opened, id) { it.copy(failure = failure.kind.toUi()) }
            }
        }
    }

    fun backToInbox() {
        detailJob?.cancel()
        cancelSearch()
        mutableUi.value = mutableUi.value?.copy(selection = null, picker = null)
    }

    /** Chooses the transaction to link, or none with a null [candidate]. */
    fun selectCandidate(candidate: HestiaReceiptCandidate?) {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        // A reload replaces the choices, so none is taken until its outcome is shown.
        val selected = state.selection?.takeIf { !it.saving && !it.reloading && it.canEdit } ?: return
        if (!canMatch(opened)) return revokeMatching(state, selected)
        if (candidate != null && !selected.canSelect(candidate, canMatch = true)) return
        mutableUi.value = state.copy(selection = selected.copy(chosen = candidate, hasLinkChoice = true))
    }

    /** Opens the transaction search over the selected receipt, as iOS's Find another transaction. */
    fun openPicker() {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val selected = state.selection?.takeIf { it.canPickTransaction } ?: return
        val contract = state.transactionSearch ?: return
        if (!canMatch(opened)) return revokeMatching(state, selected)
        cancelSearch()
        val picker = HestiaReceiptPickerUi(
            showsOptions = contract == HestiaReceiptTransactionSearchContract.Picker,
            receiptCurrency = selected.detail?.summary?.currency,
        )
        mutableUi.value = state.copy(picker = picker)
    }

    fun closePicker() {
        if (mutableUi.value?.picker?.confirming == true) return
        cancelSearch()
        mutableUi.value = mutableUi.value?.copy(picker = null)
    }

    /** Searches again for [query] after a pause, cancelling the search in flight. */
    fun searchTransactions(query: HestiaReceiptTransactionQuery) {
        val state = mutableUi.value ?: return
        val picker = state.picker?.takeIf { !it.confirming } ?: return
        val shown = if (picker.showsOptions) query else query.copy(sort = HestiaReceiptTransactionSort.Date, includeLinked = false)
        cancelSearch()
        val pending = if (shown.text.isBlank()) HestiaReceiptPickerResults.Idle else HestiaReceiptPickerResults.Loading
        // A new search drops the old one's pages, cursor and page failure.
        val reset = picker.copy(
            query = shown, results = pending, loadingMore = false, pageFailure = null, canLoadMore = false, restartsSearch = false,
        )
        mutableUi.value = state.copy(picker = reset)
        if (pending == HestiaReceiptPickerResults.Loading) runSearch(debounced = true)
    }

    /** Reads the next page of the current search. */
    fun loadMoreTransactions() {
        val state = mutableUi.value ?: return
        val picker = state.picker?.takeIf { it.canLoadMore && !it.loadingMore && !it.confirming } ?: return
        if (picker.results !is HestiaReceiptPickerResults.Loaded || searchJob?.isActive == true) return
        mutableUi.value = state.copy(picker = picker.copy(loadingMore = true, pageFailure = null, restartsSearch = false))
        runSearch(debounced = false)
    }

    /** Retries the failed page with its cursor, or starts the search over once Hestia refused the cursor. */
    fun retrySearch() {
        val picker = mutableUi.value?.picker ?: return
        if (picker.pageFailure != null && !picker.restartsSearch) loadMoreTransactions() else searchTransactions(picker.query)
    }

    /**
     * Like iOS, a tap links the searched transaction and saves the receipt at once, with the same
     * fields a plain Save sends. Only one confirm is in flight.
     */
    fun pickTransaction(transaction: HestiaReceiptSearchTransaction) {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val picker = state.picker ?: return
        val selected = state.selection?.takeIf { it.canPickTransaction } ?: return
        if (!picker.canPick(transaction) || isSaving()) return
        if (!canMatch(opened)) return revokeMatching(state, selected)
        val detail = requireNotNull(selected.detail)
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val fields = detail.confirmation(plan, linking = true)
        val id = selected.summary.id
        if (fields == null) return refuseSave(opened, id, HestiaReceiptInboxFailureKind.Rejected)
        mutableUi.value = state.copy(
            selection = selected.copy(saving = true, issue = null),
            picker = picker.copy(confirming = true, refusal = null),
        )
        saveJob = requests.launch {
            try {
                api.confirm(opened.scope, detail, fields, transaction) { isCurrent(opened) }
                leaveQueue(opened, id, notice = null)
            } catch (failure: HestiaReceiptInboxFailure) {
                when {
                    failure.kind == HestiaReceiptInboxFailureKind.AlreadySubmitted -> leaveQueue(opened, id, notice = null)
                    handleDenial(opened, failure) -> Unit
                    failure.kind in LinkRefusals -> refuseLink(opened, id, failure.kind, transaction)
                    // Hestia sends the same not-found code for a deleted receipt and a gone transaction.
                    failure.kind == HestiaReceiptInboxFailureKind.ReceiptGone -> recheckReceipt(
                        opened, id,
                        present = { refuseLink(opened, id, HestiaReceiptInboxFailureKind.LinkStale, transaction) },
                        unknown = { keepForReload(opened, id, it) },
                    )
                    else -> refuseSave(opened, id, failure.kind)
                }
            } catch (_: IllegalArgumentException) {
                refuseSave(opened, id, HestiaReceiptInboxFailureKind.Rejected)
            }
        }
    }

    /** Hestia saved nothing: the picker stays open without that row, as the owner can tap another. */
    private fun refuseLink(
        opened: Active,
        id: String,
        kind: HestiaReceiptInboxFailureKind,
        transaction: HestiaReceiptSearchTransaction,
    ) = update(opened) { state ->
        val selected = state.selection?.takeIf { it.summary.id == id } ?: return@update state
        val picker = state.picker ?: return@update state.copy(selection = selected.copy(saving = false))
        val results = (picker.results as? HestiaReceiptPickerResults.Loaded)
            ?.let { loaded -> loaded.copy(transactions = loaded.transactions.filterNot { it === transaction }) }
            ?: picker.results
        state.copy(
            selection = selected.copy(saving = false),
            picker = picker.copy(confirming = false, results = results, refusal = HestiaReceiptPickerRefusal.of(kind)),
        )
    }

    private fun runSearch(debounced: Boolean) {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val picker = state.picker ?: return
        val id = state.selection?.summary?.id ?: return
        val generation = ++searchGeneration
        var cursor = searchCursor.takeIf { !debounced }
        val current = { isCurrent(opened) && selected(id) && generation == searchGeneration }
        searchJob = requests.launch {
            if (debounced) delay(SearchDebounceMillis)
            var contract = mutableUi.value?.transactionSearch ?: return@launch
            try {
                val page = try {
                    api.searchTransactions(opened.scope, id, picker.query, contract, cursor, current)
                } catch (failure: HestiaReceiptInboxFailure) {
                    if (failure.kind != HestiaReceiptInboxFailureKind.UnsupportedContract ||
                        contract != HestiaReceiptTransactionSearchContract.Picker
                    ) {
                        throw failure
                    }
                    // Start over on the older search rather than carrying picker results or cursors into it.
                    contract = HestiaReceiptTransactionSearchContract.Search
                    update(opened) { it.copy(transactionSearch = contract) }
                    searchCursors.clear()
                    cursor = null
                    updatePicker { it.copy(showsOptions = false, results = HestiaReceiptPickerResults.Loading, loadingMore = false) }
                    val legacy = picker.query.copy(sort = HestiaReceiptTransactionSort.Date, includeLinked = false)
                    updatePicker { it.copy(query = legacy) }
                    api.searchTransactions(opened.scope, id, legacy, contract, null, current)
                }
                if (!current()) return@launch
                if (canMatch(opened)) showPage(page, contract, cursor) else revokeMatching()
            } catch (failure: HestiaReceiptInboxFailure) {
                // Like iOS, a search refusal stays in the picker; only a lost session closes the review.
                if (failure.kind != HestiaReceiptInboxFailureKind.Forbidden && handleDenial(opened, failure)) return@launch
                if (!current()) return@launch
                val shown = { showSearchFailure(failure.kind, paging = cursor != null) }
                if (failure.kind == HestiaReceiptInboxFailureKind.ReceiptGone) {
                    recheckReceipt(opened, id, present = shown, unknown = { if (current()) shown() })
                } else {
                    shown()
                }
            }
        }
    }

    private fun showSearchFailure(kind: HestiaReceiptInboxFailureKind, paging: Boolean) {
        val message = kind.toUi().message
        updatePicker {
            if (paging) {
                it.copy(loadingMore = false, pageFailure = message, restartsSearch = kind == HestiaReceiptInboxFailureKind.CursorExpired)
            } else {
                it.copy(results = HestiaReceiptPickerResults.Failed(message))
            }
        }
    }

    /**
     * Reads the receipt again after Hestia's not-found code: a receipt that is gone leaves the queue
     * with a notice, as a reload does. One that changed replaces what is shown, as a reload does, so
     * nothing is confirmed against the old version. One that is unchanged runs [present].
     */
    private suspend fun recheckReceipt(
        opened: Active,
        id: String,
        present: () -> Unit,
        unknown: (HestiaReceiptInboxFailureKind) -> Unit,
    ) {
        try {
            val fresh = api.detail(opened.scope, id) { isCurrent(opened) && selected(id) }
            val shown = mutableUi.value?.selection?.detail?.summary
            if (shown != null && fresh.summary.version == shown.version &&
                fresh.summary.isEditableInReview == shown.isEditableInReview
            ) {
                present()
            } else {
                replaceDetail(opened, id, fresh)
            }
        } catch (failure: HestiaReceiptInboxFailure) {
            when {
                handleDenial(opened, failure) -> Unit
                failure.kind == HestiaReceiptInboxFailureKind.ReceiptGone ->
                    leaveQueue(opened, id, notice = failure.kind.toUi().message)
                else -> unknown(failure.kind)
            }
        }
    }

    /** Shows a receipt Hestia changed, closing the picker, as a reload after a conflict would. */
    private fun replaceDetail(opened: Active, id: String, fresh: HestiaReceiptInboxDetail) {
        cancelSearch()
        val canMatch = canMatch(opened)
        update(opened) { it.copy(showsMatching = canMatch, picker = null) }
        updateSelection(opened, id) {
            HestiaReceiptInboxSelection(it.summary).withDetail(fresh, canMatch)
                .copy(issue = HestiaReceiptInboxIssue(R.string.hestia_submission_changed))
        }
    }

    /**
     * Hestia saved nothing, but whether the receipt is still there is unknown. The receipt stays, and
     * Try again reads it again without another write.
     */
    private fun keepForReload(opened: Active, id: String, kind: HestiaReceiptInboxFailureKind) = update(opened) { state ->
        val selected = state.selection?.takeIf { it.summary.id == id } ?: return@update state
        val issue = HestiaReceiptInboxIssue(kind.toUi().message, reopens = true)
        state.copy(selection = selected.copy(saving = false, issue = issue), picker = null)
    }

    private fun showPage(
        page: HestiaReceiptTransactionPage,
        contract: HestiaReceiptTransactionSearchContract,
        cursor: String?,
    ) {
        cursor?.let(searchCursors::add)
        updatePicker { picker ->
            val previous = (picker.results as? HestiaReceiptPickerResults.Loaded)?.transactions.takeIf { cursor != null }
                .orEmpty()
            val showsLinked = contract == HestiaReceiptTransactionSearchContract.Picker && picker.query.includeLinked
            val seen = previous.mapTo(mutableSetOf()) { it.id }
            val added = page.transactions.filter { (showsLinked || it.holder == null) && seen.add(it.id) }
            val rows = (previous + added).take(MaxSearchRows)
            searchCursor = page.nextCursor?.takeIf { it !in searchCursors && rows.size < MaxSearchRows }
            picker.copy(
                results = HestiaReceiptPickerResults.Loaded(rows),
                loadingMore = false,
                pageFailure = null,
                canLoadMore = searchCursor != null,
            )
        }
    }

    private fun updatePicker(change: (HestiaReceiptPickerUi) -> HestiaReceiptPickerUi) {
        val state = mutableUi.value ?: return
        val picker = state.picker ?: return
        mutableUi.value = state.copy(picker = change(picker))
    }

    private fun cancelSearch() {
        searchGeneration++
        searchJob?.cancel()
        searchJob = null
        searchCursor = null
        searchCursors.clear()
    }

    /**
     * Reads the receipt again after a refused Save. What is shown stays until the read succeeds, so a
     * failed read never blocks a Save that was still possible.
     */
    fun reload() {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val selected = state.selection?.takeIf { it.issue?.reopens == true && !it.saving && !it.reloading } ?: return
        val id = selected.summary.id
        detailJob?.cancel()
        cancelSearch()
        mutableUi.value = state.copy(selection = selected.copy(reloading = true), picker = null)
        detailJob = requests.launch {
            try {
                val detail = api.detail(opened.scope, id) { isCurrent(opened) && selected(id) }
                val canMatch = canMatch(opened)
                update(opened) { it.copy(showsMatching = canMatch) }
                updateSelection(opened, id) { HestiaReceiptInboxSelection(it.summary).withDetail(detail, canMatch) }
            } catch (failure: HestiaReceiptInboxFailure) {
                when {
                    handleDenial(opened, failure) -> Unit
                    // Only Hestia's own not-found code removes it; a bare proxy 404 keeps it for a retry.
                    failure.kind == HestiaReceiptInboxFailureKind.ReceiptGone ->
                        leaveQueue(opened, id, notice = failure.kind.toUi().message)
                    else -> updateSelection(opened, id) {
                        it.copy(reloading = false, issue = it.issue?.copy(message = failure.kind.toUi().message))
                    }
                }
            }
        }
    }

    /** Saves the selected imported receipt as stored, with the chosen link or none. */
    fun save() {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val selected = state.selection ?: return
        val detail = selected.saveable ?: return
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val link = selected.chosen
        if (link != null && !canMatch(opened)) return revokeMatching(state, selected)
        val fields = detail.confirmation(plan, linking = link != null)
        if (fields == null) {
            val issue = HestiaReceiptInboxIssue(R.string.hestia_submission_rejected)
            mutableUi.value = state.copy(selection = selected.copy(issue = issue))
            return
        }
        val id = selected.summary.id
        cancelSearch()
        mutableUi.value = state.copy(selection = selected.copy(saving = true, issue = null), picker = null)
        saveJob = requests.launch {
            try {
                api.confirm(opened.scope, detail, fields, link) { isCurrent(opened) }
                leaveQueue(opened, id, notice = null)
            } catch (failure: HestiaReceiptInboxFailure) {
                when {
                    failure.kind == HestiaReceiptInboxFailureKind.AlreadySubmitted -> leaveQueue(opened, id, notice = null)
                    handleDenial(opened, failure) -> Unit
                    else -> refuseSave(opened, id, failure.kind, link)
                }
            } catch (_: IllegalArgumentException) {
                refuseSave(opened, id, HestiaReceiptInboxFailureKind.Rejected, link)
            }
        }
    }

    /** Whether a Save is in flight. A refresh then waits, as the Save's outcome updates the queue. */
    fun isSaving(): Boolean = saveJob?.isActive == true

    /** The refusal stays on the receipt, or shows over the queue when the owner already went back. */
    private fun refuseSave(
        opened: Active,
        id: String,
        kind: HestiaReceiptInboxFailureKind,
        link: HestiaReceiptCandidate? = null,
    ) = update(opened) { state ->
        val selected = state.selection
        if (selected?.summary?.id == id) {
            // A refusal of a searched link closes the picker, so the issue shows on the receipt.
            state.copy(selection = selected.afterRefusal(kind, link), picker = null)
        } else {
            state.copy(notice = refusalIssue(kind).message)
        }
    }

    /**
     * Like iOS, a saved receipt leaves the queue and its detail closes without another read; so does
     * one Hestia no longer has, with [notice]. No other receipt opens while saving, and opening one
     * cancels a reload, so the only selection is this one.
     */
    private fun leaveQueue(opened: Active, id: String, @StringRes notice: Int?) = update(opened) { state ->
        val list = state.content as? HestiaReceiptInboxContent.Loaded
        state.copy(
            content = list?.copy(receipts = list.receipts.filterNot { it.id == id }) ?: state.content,
            selection = null,
            picker = null,
            notice = notice,
        )
    }

    private fun revokeMatching() {
        val state = mutableUi.value ?: return
        state.selection?.let { revokeMatching(state, it) }
    }

    /** Without the live match grant, no transaction is offered or linked. */
    private fun revokeMatching(state: HestiaReceiptInboxUi, selected: HestiaReceiptInboxSelection) {
        cancelSearch()
        val unlinked = selected.copy(candidates = emptyList(), chosen = null, hasLinkChoice = false)
        mutableUi.value = state.copy(showsMatching = false, selection = unlinked, picker = null)
    }

    private fun canMatch(opened: Active): Boolean =
        opened.scope.canMatch && ReceiptMatch in currentAccess()?.grants.orEmpty()

    private fun handleDenial(opened: Active, failure: HestiaReceiptInboxFailure): Boolean {
        if (failure.kind !in AccessDenials || !isCurrent(opened)) return false
        close()
        onDenied()
        return true
    }

    private fun selected(id: String): Boolean = mutableUi.value?.selection?.summary?.id == id

    private fun updateSelection(
        opened: Active,
        id: String,
        change: (HestiaReceiptInboxSelection) -> HestiaReceiptInboxSelection,
    ) = update(opened) { state ->
        val selected = state.selection
        if (selected?.summary?.id == id) state.copy(selection = change(selected)) else state
    }

    private fun update(opened: Active, change: (HestiaReceiptInboxUi) -> HestiaReceiptInboxUi) {
        if (isCurrent(opened)) mutableUi.value = mutableUi.value?.let(change)
    }

    private fun isCurrent(opened: Active): Boolean {
        val latest = currentAccess() ?: return false
        return active === opened && latest.generation == opened.access.generation &&
            latest.credential === opened.access.credential
    }

    private class Active(val access: HestiaPairedDeviceAccess, val scope: HestiaReceiptInboxScope) {
        var filter = HestiaReceiptInboxFilter.NeedsAction
    }

    private companion object {
        const val MaxPages = 100
        const val SearchDebounceMillis = 350L
        val LinkRefusals = setOf(HestiaReceiptInboxFailureKind.LinkTaken, HestiaReceiptInboxFailureKind.LinkStale)
        const val MaxSearchRows = 200
        const val ReceiptMatch = "budget.receipts.match"
        val AccessDenials = setOf(
            HestiaReceiptInboxFailureKind.Unauthorized,
            HestiaReceiptInboxFailureKind.DeviceExpired,
            HestiaReceiptInboxFailureKind.DeviceRevoked,
            HestiaReceiptInboxFailureKind.DeviceInvalid,
            HestiaReceiptInboxFailureKind.Forbidden,
            HestiaReceiptInboxFailureKind.Disabled,
        )
    }
}

private fun HestiaReceiptInboxFailureKind.toUi(): HestiaReceiptInboxContent.Failed = when (this) {
    HestiaReceiptInboxFailureKind.NotFound, HestiaReceiptInboxFailureKind.ReceiptGone ->
        HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_rejected, retryable = false)
    HestiaReceiptInboxFailureKind.Unavailable ->
        HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_unavailable)
    HestiaReceiptInboxFailureKind.Redirect -> HestiaReceiptInboxContent.Failed(R.string.hestia_redirect)
    HestiaReceiptInboxFailureKind.Network -> HestiaReceiptInboxContent.Failed(R.string.hestia_network_unavailable)
    else -> HestiaReceiptInboxContent.Failed(R.string.hestia_invalid_response)
}

private fun HestiaReceiptInboxSelection.withDetail(
    loaded: HestiaReceiptInboxDetail,
    canMatch: Boolean,
): HestiaReceiptInboxSelection {
    val selection = copy(detail = loaded, failure = null)
    if (!selection.canEdit) return selection
    // The FX header also exposes match rules this screen does not present.
    val offered = if (canMatch && loaded.summary.payment.canLink) {
        loaded.candidates.filter { if (it.fx != null) loaded.contract == HestiaReceiptInboxContract.Fx else !it.hasMatchRule }
    } else {
        emptyList()
    }
    val known = summary.knownReviewMetadata && loaded.summary.knownReviewMetadata && !selection.hasUnknownKind
    val preselected = if (known) preselectedCandidate(offered) else null
    return selection.copy(candidates = offered, chosen = preselected, hasLinkChoice = preselected != null)
}

private val PreselectedStrengths = setOf("id", "nip", "distinctive")
private const val FxOnlyStrength = "strong"

/** Only one unambiguous match is chosen up front. A strong match qualifies only with FX evidence. */
private fun preselectedCandidate(candidates: List<HestiaReceiptCandidate>): HestiaReceiptCandidate? {
    val candidate = candidates.singleOrNull() ?: return null
    val fx = candidate.fx
    if (!candidate.hasDirection || !candidate.isLinkable || fx?.knownSource == false) return null
    return candidate.takeIf { it.strength in PreselectedStrengths || (it.strength == FxOnlyStrength && fx != null) }
}

/** A stale version needs a fresh read of the receipt before Save can send anything. */
private fun refusalIssue(kind: HestiaReceiptInboxFailureKind): HestiaReceiptInboxIssue = when (kind) {
    // The bank evidence changed, not the receipt: another transaction or no link can still be saved.
    HestiaReceiptInboxFailureKind.LinkTaken ->
        HestiaReceiptInboxIssue(R.string.hestia_submission_link_rejected, reopens = true)
    HestiaReceiptInboxFailureKind.LinkStale ->
        HestiaReceiptInboxIssue(R.string.hestia_receipt_inbox_match_changed, reopens = true)
    HestiaReceiptInboxFailureKind.Conflict ->
        HestiaReceiptInboxIssue(R.string.hestia_submission_changed, reopens = true, blocksSave = true)
    HestiaReceiptInboxFailureKind.Rejected -> HestiaReceiptInboxIssue(R.string.hestia_submission_rejected)
    else -> HestiaReceiptInboxIssue(kind.toUi().message)
}

private fun HestiaReceiptInboxSelection.afterRefusal(
    kind: HestiaReceiptInboxFailureKind,
    link: HestiaReceiptCandidate?,
): HestiaReceiptInboxSelection {
    val saved = copy(saving = false)
    val issue = refusalIssue(kind)
    // Hestia saved nothing, so the owner can pick another transaction or save without one.
    val refused = link != null && (kind == HestiaReceiptInboxFailureKind.LinkTaken || kind == HestiaReceiptInboxFailureKind.LinkStale)
    if (!refused) return saved.copy(issue = issue)
    return saved.copy(candidates = candidates.filterNot { it === link }, chosen = null, hasLinkChoice = false, issue = issue)
}
