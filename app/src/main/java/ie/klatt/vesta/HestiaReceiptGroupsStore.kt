package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What the receipt review shows of receipt groups once Hestia offers them. */
internal data class HestiaReceiptGroupsUi(
    /** The Receipt groups screen, while it is open. */
    val list: HestiaReceiptGroupList? = null,
    /** One receipt's Group screen, while it is open. */
    val sheet: HestiaReceiptGroupSheet? = null,
)

internal enum class HestiaReceiptGroupListStatus { Loading, Loaded, Unavailable, PageFailed }

internal data class HestiaReceiptGroupList(
    val receipts: List<HestiaReceiptInboxSummary> = emptyList(),
    val status: HestiaReceiptGroupListStatus = HestiaReceiptGroupListStatus.Loading,
    /** Why the list is [HestiaReceiptGroupListStatus.Unavailable]. */
    val failure: HestiaReceiptGroupFailure = HestiaReceiptGroupFailure.Unavailable,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val nextCursor: String? = null,
    /** The listed receipt that is open. */
    val selected: HestiaReceiptInboxSummary? = null,
)

internal data class HestiaReceiptGroupSheet(
    /** The receipt it was opened from, which Done returns to. */
    val receipt: HestiaReceiptInboxSummary,
    /** Null while loading, and after a [failure]. */
    val group: HestiaReceiptGroup? = null,
    val failure: HestiaReceiptGroupFailure? = null,
)

/** Why a group has nothing to show. [retryable] marks the ones another read may get past. */
internal enum class HestiaReceiptGroupFailure(@param:StringRes val message: Int?, val retryable: Boolean = false) {
    NoAccess(R.string.hestia_receipt_group_no_access),
    Empty(R.string.hestia_receipt_group_empty),
    Changed(R.string.hestia_receipt_group_changed),
    Disabled(R.string.hestia_receipt_group_disabled),
    RateLimited(R.string.hestia_receipt_group_rate_limited, retryable = true),
    Unavailable(null, retryable = true),
    ;

    companion object {
        fun of(kind: HestiaReceiptInboxFailureKind): HestiaReceiptGroupFailure = when (kind) {
            HestiaReceiptInboxFailureKind.Forbidden -> NoAccess
            HestiaReceiptInboxFailureKind.Disabled -> Disabled
            HestiaReceiptInboxFailureKind.NotFound, HestiaReceiptInboxFailureKind.ReceiptGone -> Empty
            HestiaReceiptInboxFailureKind.RateLimited -> RateLimited
            else -> Unavailable
        }
    }
}

/** The open receipt review, as its groups see it. */
internal class HestiaReceiptGroupsReview(
    val scope: HestiaReceiptInboxScope,
    val isCurrent: () -> Boolean,
    /** Whether this user may see the linked payment right now. */
    val mayReadPayment: () -> Boolean,
    /** Closes the review when the failure ended this device's access, and says whether it did. */
    val onDenied: (HestiaReceiptInboxFailure) -> Boolean,
)

/**
 * Receipt groups in the receipt review, read-only as on iOS: the Receipt groups list, and the Group screen a grouped
 * receipt opens. Until Hestia advertises them the state stays null and nothing is shown.
 *
 * A reply for a closed screen, another receipt, session or budget changes nothing.
 */
@MainThread
internal class HestiaReceiptGroupsStore(
    private val requests: CoroutineScope,
    private val api: HestiaReceiptGroupsApi,
    /** The groups part of the review's state, null until offered and once the review closes. */
    private val state: () -> HestiaReceiptGroupsUi?,
    private val publish: (HestiaReceiptGroupsUi) -> Unit,
) {
    private var review: HestiaReceiptGroupsReview? = null
    private var probeJob: Job? = null
    private var listJob: Job? = null
    private var groupJob: Job? = null
    private val usedCursors = mutableSetOf<String>()

    fun open(opened: HestiaReceiptGroupsReview) {
        close()
        review = opened
        probeJob = requests.launch {
            if (api.offered(opened.scope, opened.isCurrent)) publish(HestiaReceiptGroupsUi())
        }
    }

    fun close() {
        review = null
        probeJob?.cancel()
        listJob?.cancel()
        groupJob?.cancel()
    }

    fun openList() {
        val shown = state() ?: return
        if (shown.list != null) return
        publish(shown.copy(list = HestiaReceiptGroupList()))
        loadList(null)
    }

    fun refreshList() {
        if (state()?.list != null) loadList(null)
    }

    fun loadMore() {
        val list = state()?.list ?: return
        if (listJob?.isActive == true) return
        list.nextCursor?.let(::loadList)
    }

    fun closeList() {
        listJob?.cancel()
        closeGroup()
        state()?.let { publish(it.copy(list = null)) }
    }

    /** Opens a listed receipt as the list read it. */
    fun selectListed(id: String) {
        updateList { list ->
            val receipt = list.receipts.firstOrNull { it.id == id }
            if (receipt == null || list.refreshing) list else list.copy(selected = receipt)
        }
    }

    fun closeListed() {
        closeGroup()
        updateList { it.copy(selected = null) }
    }

    /** Reads the group of [receipt], which is open, over it. Also Try again. */
    fun openGroup(receipt: HestiaReceiptInboxSummary) {
        val opened = review?.takeIf { it.isCurrent() } ?: return
        val shown = state() ?: return
        val reference = receipt.group ?: return
        groupJob?.cancel()
        publish(shown.copy(sheet = HestiaReceiptGroupSheet(receipt)))
        groupJob = requests.launch {
            val sheet = try {
                when (val read = api.read(opened.scope, reference, receipt.id, opened.isCurrent)) {
                    is HestiaReceiptGroupRead.Loaded ->
                        HestiaReceiptGroupSheet(receipt, read.group.visible(opened.mayReadPayment()))
                    HestiaReceiptGroupRead.Empty ->
                        HestiaReceiptGroupSheet(receipt, failure = HestiaReceiptGroupFailure.Empty)
                    HestiaReceiptGroupRead.Changed ->
                        HestiaReceiptGroupSheet(receipt, failure = HestiaReceiptGroupFailure.Changed)
                }
            } catch (failure: HestiaReceiptInboxFailure) {
                if (endsReview(opened, failure)) return@launch
                val reason = HestiaReceiptGroupFailure.of(failure.kind)
                if (reason in Denials && state()?.list?.selected?.id == receipt.id) return@launch denyList(reason)
                HestiaReceiptGroupSheet(receipt, failure = reason)
            }
            // Only the receipt whose group is still open shows it.
            state()?.takeIf { it.sheet?.receipt?.id == receipt.id }?.let { publish(it.copy(sheet = sheet)) }
        }
    }

    fun closeGroup() {
        groupJob?.cancel()
        state()?.let { if (it.sheet != null) publish(it.copy(sheet = null)) }
    }

    /** Reads the first page without a [cursor], which replaces the list once it arrives. */
    private fun loadList(cursor: String?) {
        val opened = review?.takeIf { it.isCurrent() } ?: return
        listJob?.cancel()
        updateList { it.copy(refreshing = cursor == null, loadingMore = cursor != null) }
        listJob = requests.launch {
            try {
                val page = api.list(opened.scope, cursor, opened.isCurrent)
                showPage(page, cursor)
            } catch (failure: HestiaReceiptInboxFailure) {
                if (endsReview(opened, failure)) return@launch
                // Hestia no longer takes this cursor, so only the first page can be read.
                if (failure.kind == HestiaReceiptInboxFailureKind.CursorExpired) {
                    updateList { it.copy(nextCursor = null) }
                    return@launch loadList(null)
                }
                val reason = listFailure(failure.kind)
                if (reason in Denials) return@launch denyList(reason)
                updateList {
                    val status = if (cursor == null) HestiaReceiptGroupListStatus.Unavailable else HestiaReceiptGroupListStatus.PageFailed
                    it.copy(status = status, failure = reason, refreshing = false, loadingMore = false)
                }
            }
        }
    }

    private fun showPage(page: HestiaReceiptGroupPage, cursor: String?) {
        // A cursor Hestia repeats would never end the list.
        if (cursor == null) usedCursors.clear() else usedCursors.add(cursor)
        updateList { list ->
            val previous = if (cursor == null) emptyList() else list.receipts
            list.copy(
                receipts = (previous + page.receipts).distinctBy { it.id },
                status = HestiaReceiptGroupListStatus.Loaded,
                refreshing = false,
                loadingMore = false,
                nextCursor = page.nextCursor?.takeUnless { it in usedCursors },
            )
        }
    }

    /** Like iOS, a refusal clears the list and closes the receipt opened from it, along with any group being read. */
    private fun denyList(reason: HestiaReceiptGroupFailure) {
        listJob?.cancel()
        groupJob?.cancel()
        val denied = HestiaReceiptGroupList(status = HestiaReceiptGroupListStatus.Unavailable, failure = reason)
        state()?.let { publish(it.copy(list = denied, sheet = null)) }
    }

    /** A refusal of the groups says why in their place; any other lost access ends the whole review. */
    private fun endsReview(opened: HestiaReceiptGroupsReview, failure: HestiaReceiptInboxFailure): Boolean =
        HestiaReceiptGroupFailure.of(failure.kind) !in Denials && opened.onDenied(failure)

    /** A refused list says why. Any other failure of it shows as on iOS, without naming a single group. */
    private fun listFailure(kind: HestiaReceiptInboxFailureKind): HestiaReceiptGroupFailure =
        HestiaReceiptGroupFailure.of(kind).takeIf { it in Denials } ?: HestiaReceiptGroupFailure.Unavailable

    private fun updateList(change: (HestiaReceiptGroupList) -> HestiaReceiptGroupList) {
        val shown = state() ?: return
        shown.list?.let { publish(shown.copy(list = change(it))) }
    }

    private companion object {
        /** Reading again cannot get past these, and nothing already read may stay on screen. */
        val Denials = setOf(HestiaReceiptGroupFailure.NoAccess, HestiaReceiptGroupFailure.Disabled)
    }
}

private fun HestiaReceiptGroup.visible(payment: Boolean): HestiaReceiptGroup =
    if (payment) this else copy(payment = null)
