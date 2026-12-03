package ie.klatt.vesta

import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@MainThread
internal class HestiaReceiptInboxStore(
    private val requests: CoroutineScope,
    private val api: HestiaReceiptInboxApi,
    private val currentAccess: () -> HestiaReceiptDeviceAccess?,
    private val onDenied: () -> Unit,
) {
    private val mutableUi = MutableStateFlow<HestiaReceiptInboxUi?>(null)
    val ui = mutableUi.asStateFlow()

    private var active: Active? = null
    private var listJob: Job? = null
    private var detailJob: Job? = null

    fun bind() {
        if (active != null && !hasCurrentScope()) close()
    }

    fun hasCurrentScope(): Boolean = active?.let(::isCurrent) == true

    fun open() {
        val access = currentAccess() ?: return
        close()
        val scope = HestiaReceiptInboxScope(access.credential, access.grants)
        active = Active(access, scope)
        mutableUi.value = HestiaReceiptInboxUi(showsMatching = scope.canMatch)
        loadQueue()
    }

    fun close() {
        active = null
        listJob?.cancel()
        detailJob?.cancel()
        mutableUi.value = null
    }

    private fun loadQueue() {
        val opened = active ?: return
        listJob = requests.launch {
            try {
                val receipts = loadAll(opened)
                update(opened) { it.copy(content = HestiaReceiptInboxContent.Loaded(receipts)) }
            } catch (failure: HestiaReceiptInboxFailure) {
                if (!handleDenial(opened, failure)) update(opened) { it.copy(content = failure.toUi()) }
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
        if (state.isRefreshing) return
        val summary = list.receipts.firstOrNull { it.id == id } ?: return
        detailJob?.cancel()
        mutableUi.value = state.copy(selection = HestiaReceiptInboxSelection(summary))
        detailJob = requests.launch {
            try {
                val detail = api.detail(opened.scope, id) { isCurrent(opened) && selected(id) }
                updateSelection(opened, id) { it.copy(detail = detail) }
            } catch (failure: HestiaReceiptInboxFailure) {
                if (!handleDenial(opened, failure)) updateSelection(opened, id) { it.copy(failure = failure.toUi()) }
            }
        }
    }

    fun backToInbox() {
        detailJob?.cancel()
        mutableUi.value = mutableUi.value?.copy(selection = null)
    }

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

    private class Active(val access: HestiaReceiptDeviceAccess, val scope: HestiaReceiptInboxScope) {
        var filter = HestiaReceiptInboxFilter.NeedsAction
    }

    private companion object {
        const val MaxPages = 100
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

private fun HestiaReceiptInboxFailure.toUi(): HestiaReceiptInboxContent.Failed = when (kind) {
    HestiaReceiptInboxFailureKind.NotFound ->
        HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_rejected, retryable = false)
    HestiaReceiptInboxFailureKind.Unavailable ->
        HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_unavailable)
    HestiaReceiptInboxFailureKind.Redirect -> HestiaReceiptInboxContent.Failed(R.string.hestia_redirect)
    HestiaReceiptInboxFailureKind.Network -> HestiaReceiptInboxContent.Failed(R.string.hestia_network_unavailable)
    else -> HestiaReceiptInboxContent.Failed(R.string.hestia_invalid_response)
}
