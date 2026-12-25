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
    /** The pairing's evidence-detail cooldowns for the 0.114.0 read and its older fallbacks, which outlive this screen; none gates nothing. */
    private val evidenceCooldown: () -> HestiaReceiptEvidenceDetailCooldown? = { null },
    /** Reads receipt groups. Null offers none. */
    groupsApi: HestiaReceiptGroupsApi? = null,
    private val onTokenDenied: (HestiaDeviceCredential, HestiaDeviceTokenDenial) -> Unit = { _, _ -> },
    private val onTokenAccepted: (HestiaDeviceCredential) -> Unit = {},
) {
    private val mutableUi = MutableStateFlow<HestiaReceiptInboxUi?>(null)
    val ui = mutableUi.asStateFlow()

    /** The receipt groups of the open review, shown as part of [ui]. */
    val groups = groupsApi?.let { groups ->
        HestiaReceiptGroupsStore(
            requests,
            groups,
            state = { mutableUi.value?.groups },
            publish = { shown -> mutableUi.value = mutableUi.value?.copy(groups = shown) },
        )
    }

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
        val scope = HestiaReceiptInboxScope(access.credential, access.grants, access.sessionId)
        val opened = Active(access, scope)
        active = opened
        mutableUi.value = HestiaReceiptInboxUi(showsMatching = scope.canMatch)
        loadQueue()
        loadTransactionSearch()
        groups?.open(groupsReview(opened))
    }

    private fun groupsReview(opened: Active) = HestiaReceiptGroupsReview(
        opened.scope,
        isCurrent = { isCurrent(opened) },
        mayReadPayment = {
            // As iOS decides: the match grant, and reading the budget this device is paired with.
            canMatch(opened) && currentAccess()?.let { it.authorization.allowsBudget(it.credential) } == true
        },
        onDenied = { handleDenial(opened, it) },
    )

    fun close() {
        active = null
        listJob?.cancel()
        detailJob?.cancel()
        saveJob?.cancel()
        featuresJob?.cancel()
        groups?.close()
        cancelSearch()
        mutableUi.value = null
    }

    private fun loadTransactionSearch() {
        val opened = active ?: return
        if (!opened.scope.canMatch) return
        featuresJob = requests.launch {
            val features = api.features(opened.scope) { isCurrent(opened) }
            update(opened) { it.copy(transactionSearch = features.transactionSearch, offersEvidence = features.evidence) }
        }
    }

    private fun loadQueue() {
        val opened = active ?: return
        listJob = requests.launch {
            try {
                val receipts = loadAll(opened)
                if (isCurrent(opened)) onTokenAccepted(opened.access.credential)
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
        mutableUi.value = state.copy(
            selection = HestiaReceiptInboxSelection(summary), notice = null, picker = null, evidence = null,
        )
        detailJob = requests.launch {
            try {
                val read = readSelection(opened, summary)
                val canMatch = canMatch(opened)
                update(opened) { it.copy(showsMatching = canMatch, evidence = read.evidence) }
                updateSelection(opened, id) {
                    it.withDetail(read.detail, canMatch).copy(evidenceSuggestion = read.suggestion)
                }
            } catch (failure: HestiaReceiptInboxFailure) {
                if (!handleDenial(opened, failure)) updateSelection(opened, id) { it.copy(failure = failure.kind.toUi()) }
            }
        }
    }

    fun backToInbox() {
        detailJob?.cancel()
        groups?.closeGroup()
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
                    recheckReceipt(opened, id, present = shown, unknown = { kind ->
                        // A rate-limited re-check says so, and the picker's Try again searches again.
                        when {
                            !current() -> Unit
                            // The picker closes: the receipt's Try again reads it again, and Save waits for that.
                            kind == HestiaReceiptInboxFailureKind.RateLimited -> keepForReload(opened, id, kind)
                            else -> shown()
                        }
                    })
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
     * nothing is confirmed against the old version. One that is unchanged still takes the fresh
     * candidates and evidence, as another receipt can become its evidence target without changing its
     * version, then runs [present].
     */
    private suspend fun recheckReceipt(
        opened: Active,
        id: String,
        present: () -> Unit,
        unknown: (HestiaReceiptInboxFailureKind) -> Unit,
    ) {
        val listed = mutableUi.value?.selection?.summary?.takeIf { it.id == id } ?: return
        try {
            // The re-check reads the contract the receipt was opened with, so no suppressed candidate returns.
            val fresh = readSelection(opened, listed)
            val shown = mutableUi.value?.selection?.detail?.summary
            if (shown != null && fresh.detail.summary.version == shown.version &&
                fresh.detail.summary.isEditableInReview == shown.isEditableInReview
            ) {
                refreshChoices(opened, id, fresh)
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

    /**
     * Takes the fresh read's candidates and evidence for an unchanged receipt. The owner's choice stays
     * while the fresh read still offers it.
     */
    private fun refreshChoices(opened: Active, id: String, fresh: SelectionRead) {
        val canMatch = canMatch(opened)
        update(opened) { it.copy(showsMatching = canMatch, evidence = fresh.freshEvidence(it.evidence)) }
        updateSelection(opened, id) { shown ->
            val renewed = HestiaReceiptInboxSelection(shown.summary).withDetail(fresh.detail, canMatch)
            val kept = shown.chosen?.let { chosen ->
                renewed.candidates.firstOrNull { it.accountId == chosen.accountId && it.entryReference == chosen.entryReference }
            }
            val choice = when {
                kept != null -> renewed.copy(chosen = kept, hasLinkChoice = true)
                shown.hasLinkChoice && shown.chosen == null -> renewed.copy(chosen = null, hasLinkChoice = true)
                else -> renewed
            }
            choice.copy(saving = shown.saving, issue = shown.issue, evidenceSuggestion = fresh.suggestion)
        }
    }

    /** Shows a receipt Hestia changed, closing the picker, as a reload after a conflict would. */
    private fun replaceDetail(opened: Active, id: String, fresh: SelectionRead) {
        cancelSearch()
        val canMatch = canMatch(opened)
        update(opened) { it.copy(showsMatching = canMatch, picker = null, evidence = fresh.freshEvidence(it.evidence)) }
        updateSelection(opened, id) {
            HestiaReceiptInboxSelection(it.summary).withDetail(fresh.detail, canMatch)
                .copy(issue = HestiaReceiptInboxIssue(R.string.hestia_submission_changed), evidenceSuggestion = fresh.suggestion)
        }
    }

    /**
     * Hestia saved nothing, but whether the receipt is still there is unknown. The receipt stays, and
     * Try again reads it again without another write.
     */
    private fun keepForReload(opened: Active, id: String, kind: HestiaReceiptInboxFailureKind) = update(opened) { state ->
        val selected = state.selection?.takeIf { it.summary.id == id } ?: return@update state
        // A rate-limited re-check may have missed candidates the evidence contract suppresses: Save waits.
        val issue = HestiaReceiptInboxIssue(kind.toUi().message, reopens = true, blocksSave = kind == HestiaReceiptInboxFailureKind.RateLimited)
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
                val read = readSelection(opened, selected.summary)
                val canMatch = canMatch(opened)
                update(opened) { it.copy(showsMatching = canMatch, evidence = read.evidence) }
                updateSelection(opened, id) {
                    HestiaReceiptInboxSelection(it.summary).withDetail(read.detail, canMatch)
                        .copy(evidenceSuggestion = read.suggestion)
                }
            } catch (failure: HestiaReceiptInboxFailure) {
                when {
                    handleDenial(opened, failure) -> Unit
                    // Only Hestia's own not-found code removes it; a bare proxy 404 keeps it for a retry.
                    failure.kind == HestiaReceiptInboxFailureKind.ReceiptGone ->
                        leaveQueue(opened, id, notice = failure.kind.toUi().message)
                    else -> updateSelection(opened, id) {
                        it.copy(reloading = false, issue = it.issue?.let { issue ->
                            val limited = failure.kind == HestiaReceiptInboxFailureKind.RateLimited
                            issue.copy(message = failure.kind.toUi().message, blocksSave = issue.blocksSave || limited)
                        })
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

    /** Asks the owner to confirm Attach as evidence, as iOS's alert does. */
    fun requestEvidence() {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val selected = state.selection?.takeIf { it.canAttachEvidence } ?: return
        if (!canUseEvidence(opened)) return revokeEvidence(state, selected)
        mutableUi.value = state.copy(selection = selected.copy(confirmingEvidence = true))
    }

    fun dismissEvidence() {
        val state = mutableUi.value ?: return
        val selected = state.selection ?: return
        mutableUi.value = state.copy(selection = selected.copy(confirmingEvidence = false))
    }

    /**
     * Attaches the selected receipt as the confirmed payment evidence. Like iOS, nothing else runs until
     * the queue, and a receipt Hestia found changed, are read again.
     */
    fun attachEvidence() {
        val opened = active?.takeIf(::isCurrent) ?: return
        val state = mutableUi.value ?: return
        val selected = state.selection?.takeIf { it.confirmingEvidence && it.canAttachEvidence } ?: return
        if (isSaving()) return
        if (!canUseEvidence(opened)) return revokeEvidence(state, selected)
        val suggestion = requireNotNull(selected.offeredEvidence)
        val source = requireNotNull(selected.detail).summary
        val id = selected.summary.id
        cancelSearch()
        mutableUi.value = state.copy(
            selection = selected.copy(saving = true, confirmingEvidence = false),
            picker = null,
            evidence = HestiaReceiptEvidenceState.Attaching,
        )
        saveJob = requests.launch {
            val refreshes = try {
                val attached = api.attachEvidence(opened.scope, source, suggestion.target) { isCurrent(opened) }
                if (canUseEvidence(opened)) showAttached(opened, id, attached)
                false
            } catch (failure: HestiaReceiptInboxFailure) {
                if (failure.kind != HestiaReceiptInboxFailureKind.Forbidden && handleDenial(opened, failure)) return@launch
                val refusal = failure.kind.evidenceRefusal(failure.kind.toUi().message)
                // Like a refused Save, a refusal after Back shows over the queue.
                update(opened) {
                    if (it.selection?.summary?.id == id) it.copy(evidence = refusal.state)
                    else it.copy(evidence = refusal.state, notice = refusal.state.message)
                }
                updateSelection(opened, id) {
                    val withdrawn = refusal.withdraws || refusal.refreshes
                    it.copy(evidenceSuggestion = it.evidenceSuggestion.takeUnless { withdrawn }, reloading = refusal.refreshes)
                }
                refusal.refreshes
            }
            if (!reloadQueue(opened)) return@launch
            if (refreshes) refreshAfterEvidence(opened, id)
            // Like iOS, an attachment whose outcome was not shown leaves no status behind.
            update(opened) { it.copy(evidence = it.evidence.takeUnless { evidence -> evidence == HestiaReceiptEvidenceState.Attaching }) }
            updateSelection(opened, id) { it.copy(saving = false) }
        }
    }

    private fun showAttached(opened: Active, id: String, attached: HestiaReceiptInboxDetail) = update(opened) { state ->
        val list = state.content as? HestiaReceiptInboxContent.Loaded
        val selected = state.selection?.takeIf { it.summary.id == id }
        state.copy(
            content = list?.copy(receipts = list.receipts.filterNot { it.id == id }) ?: state.content,
            evidence = HestiaReceiptEvidenceState.Attached,
            selection = selected?.copy(
                detail = attached, candidates = emptyList(), chosen = null, hasLinkChoice = false, evidenceSuggestion = null,
            ) ?: state.selection,
        )
    }

    /** Like iOS, the queue is read again after an attachment, whichever way it went. */
    private suspend fun reloadQueue(opened: Active): Boolean {
        try {
            val receipts = loadAll(opened)
            update(opened) { it.copy(content = HestiaReceiptInboxContent.Loaded(receipts)) }
        } catch (failure: HestiaReceiptInboxFailure) {
            if (handleDenial(opened, failure)) return false
            update(opened) { it.copy(content = failure.kind.toUi()) }
        }
        return true
    }

    /**
     * The receipt Hestia found changed is read again on the contract it was opened with, so Save waits
     * for its version and no candidate the evidence contract suppressed comes back.
     */
    private suspend fun refreshAfterEvidence(opened: Active, id: String) {
        val listed = mutableUi.value?.selection?.summary?.takeIf { it.id == id } ?: return
        try {
            val fresh = readSelection(opened, listed)
            val canMatch = canMatch(opened)
            update(opened) { it.copy(showsMatching = canMatch) }
            updateSelection(opened, id) {
                HestiaReceiptInboxSelection(it.summary).withDetail(fresh.detail, canMatch).copy(evidenceSuggestion = fresh.suggestion)
            }
        } catch (failure: HestiaReceiptInboxFailure) {
            when {
                handleDenial(opened, failure) -> Unit
                failure.kind == HestiaReceiptInboxFailureKind.ReceiptGone ->
                    leaveQueue(opened, id, notice = failure.kind.toUi().message)
                else -> updateSelection(opened, id) {
                    val issue = HestiaReceiptInboxIssue(failure.kind.toUi().message, reopens = true, blocksSave = true)
                    it.copy(saving = false, reloading = false, issue = issue)
                }
            }
        }
    }

    private fun revokeEvidence(state: HestiaReceiptInboxUi, selected: HestiaReceiptInboxSelection) {
        mutableUi.value = state.copy(
            selection = selected.copy(evidenceSuggestion = null, confirmingEvidence = false),
            evidence = null,
        )
    }

    /**
     * Reads the selected receipt, on the evidence contract when Hestia offers it, like iOS. It waits for
     * the features probe, as iOS knows Hestia's features before a receipt opens. Only a refused contract
     * falls back to the ordinary read for good. A 403 falls back without candidates, as Hestia refuses
     * the evidence read only without the match grant. A 429 never falls back: the older read would
     * bypass the shared device limit and could offer a candidate the evidence contract replaced.
     */
    private suspend fun readSelection(opened: Active, listed: HestiaReceiptInboxSummary): SelectionRead {
        // Only a receipt evidence could apply to waits for the probe; any other is read at once.
        if (listed.isEditableInReview && mayUseEvidence(opened)) featuresJob?.join()
        val current = { isCurrent(opened) && selected(listed.id) }
        if (listed.isEditableInReview && canUseEvidence(opened)) {
            try {
                // Before Hestia's Retry-After deadline nothing is sent, and nothing falls back to an older contract.
                val cooldown = evidenceCooldown()
                if (cooldown?.remainingSeconds(opened.scope.cooldownKey) != null) {
                    throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.RateLimited)
                }
                val detail = api.evidenceDetail(opened.scope, listed.id, cooldown, current)
                if (canUseEvidence(opened)) return offerEvidence(opened, listed, detail)
            } catch (failure: HestiaReceiptInboxFailure) {
                when (failure.kind) {
                    HestiaReceiptInboxFailureKind.UnsupportedContract -> opened.evidenceSupported = false
                    HestiaReceiptInboxFailureKind.Forbidden ->
                        return SelectionRead(api.detail(opened.scope, listed.id, current).copy(candidates = emptyList()))
                    else -> throw failure
                }
            }
        }
        return SelectionRead(api.detail(opened.scope, listed.id, current))
    }

    /**
     * Like iOS, the suggestion names the target's total from its own read. A target that changed is
     * not offered; one that cannot be read is offered without its total.
     */
    private suspend fun offerEvidence(
        opened: Active,
        listed: HestiaReceiptInboxSummary,
        detail: HestiaReceiptInboxDetail,
    ): SelectionRead {
        val source = detail.summary
        val target = detail.evidenceTarget
        val sourceVersion = source.version
        if (target == null || sourceVersion == null || target.receiptId == source.id || detail.candidates.isNotEmpty() ||
            !listed.isEditableInReview || !source.isEditableInReview
        ) {
            return SelectionRead(detail)
        }
        val suggestion = HestiaReceiptEvidenceSuggestion(source.id, sourceVersion, target)
        val summary = try {
            api.evidenceTargetSummary(opened.scope, target) { isCurrent(opened) && selected(listed.id) }
        } catch (failure: HestiaReceiptInboxFailure) {
            if (handleDenial(opened, failure)) throw failure
            if (!canUseEvidence(opened)) return SelectionRead(detail)
            return when (failure.kind) {
                HestiaReceiptInboxFailureKind.NotFound, HestiaReceiptInboxFailureKind.ReceiptGone ->
                    SelectionRead(detail, evidence = HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_gone, retries = true))
                // Like iOS, a rate-limited target keeps the receipt shown and only the evidence fails with Try
                // again; it is never offered without its total.
                HestiaReceiptInboxFailureKind.RateLimited ->
                    SelectionRead(detail, evidence = HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_rate_limited, retries = true))
                else -> SelectionRead(detail, suggestion)
            }
        }
        if (!canUseEvidence(opened)) return SelectionRead(detail)
        if (summary.id != target.receiptId || summary.version != target.version ||
            summary.status != HestiaReceiptInboxStatus.Confirmed || !(summary.linked || summary.hasLinkedTransaction)
        ) {
            return SelectionRead(detail, evidence = HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_changed, retries = true))
        }
        return SelectionRead(detail, suggestion.copy(receiptAmount = summary.totalAmount, receiptCurrency = summary.currency))
    }

    /** Like iOS: Hestia's evidence flag, the owner's own ledger with live match and edit grants, and the contract. */
    private fun canUseEvidence(opened: Active): Boolean = mayUseEvidence(opened) && mutableUi.value?.offersEvidence == true

    /** Everything evidence needs but Hestia's advertisement. */
    private fun mayUseEvidence(opened: Active): Boolean {
        val grants = currentAccess()?.grants.orEmpty()
        return opened.evidenceSupported && opened.scope.canAttachEvidence && canMatch(opened) && ReceiptEdit in grants
    }

    private class SelectionRead(
        val detail: HestiaReceiptInboxDetail,
        val suggestion: HestiaReceiptEvidenceSuggestion? = null,
        val evidence: HestiaReceiptEvidenceState? = null,
    ) {
        /** A fresh read replaces an older evidence error; any other status stays. */
        fun freshEvidence(shown: HestiaReceiptEvidenceState?): HestiaReceiptEvidenceState? =
            evidence ?: shown.takeUnless { it is HestiaReceiptEvidenceState.Failed }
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
            evidence = null,
        )
    }

    private fun revokeMatching() {
        val state = mutableUi.value ?: return
        state.selection?.let { revokeMatching(state, it) }
    }

    /** Without the live match grant, no transaction is offered or linked, and no evidence attached. */
    private fun revokeMatching(state: HestiaReceiptInboxUi, selected: HestiaReceiptInboxSelection) {
        cancelSearch()
        val unlinked = selected.copy(
            candidates = emptyList(), chosen = null, hasLinkChoice = false, evidenceSuggestion = null, confirmingEvidence = false,
        )
        mutableUi.value = state.copy(showsMatching = false, selection = unlinked, picker = null, evidence = null)
    }

    private fun canMatch(opened: Active): Boolean =
        opened.scope.canMatch && ReceiptMatch in currentAccess()?.grants.orEmpty()

    private fun handleDenial(opened: Active, failure: HestiaReceiptInboxFailure): Boolean {
        if (failure.kind !in AccessDenials || !isCurrent(opened)) return false
        val tokenDenial = when (failure.kind) {
            HestiaReceiptInboxFailureKind.DeviceExpired -> HestiaDeviceTokenDenial.Expired
            HestiaReceiptInboxFailureKind.DeviceInvalid -> HestiaDeviceTokenDenial.Invalid
            else -> null
        }
        close()
        if (tokenDenial != null) onTokenDenied(opened.access.credential, tokenDenial) else onDenied()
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

        /** Like iOS, a server that refused the evidence contract is not asked again in this review. */
        var evidenceSupported = true
    }

    private companion object {
        const val MaxPages = 100
        const val SearchDebounceMillis = 350L
        val LinkRefusals = setOf(HestiaReceiptInboxFailureKind.LinkTaken, HestiaReceiptInboxFailureKind.LinkStale)
        const val MaxSearchRows = 200
        const val ReceiptMatch = "budget.receipts.match"
        const val ReceiptEdit = "budget.receipts.edit"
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
    // iOS's fixed text: Hestia's device limit is per minute.
    HestiaReceiptInboxFailureKind.RateLimited -> HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_rate_limited)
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
