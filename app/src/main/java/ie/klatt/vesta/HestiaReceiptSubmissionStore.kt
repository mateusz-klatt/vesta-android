package ie.klatt.vesta

import androidx.annotation.StringRes
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class HestiaReceiptReviewFields(
    val shop: String,
    val taxNumber: String,
    val date: LocalDate?,
    val time: String,
    val kind: HestiaReceiptKind?,
    val payment: HestiaReceiptPayment,
    val total: String,
    val currency: String,
) {
    val taxNumberValid: Boolean get() = taxNumber.trim().let { it.isEmpty() || PANRedactor.validNip(it) }

    val timeValid: Boolean get() = time.isEmpty() || Time.matches(time)

    val currencyValid: Boolean get() = Currency.matches(currency.trim().uppercase(Locale.ROOT))

    val totalValid: Boolean get() = HestiaReceiptConfirmLines.normalizeTotal(total) != null

    /** The confirm fields, or null while one of them is missing or invalid. [lines] replace the stored ones. */
    fun confirmation(lines: List<HestiaReceiptLineEdit>? = null): HestiaReceiptConfirmation? {
        val receiptDate = date ?: return null
        val receiptKind = kind ?: return null
        if (!taxNumberValid || !timeValid) return null
        val taxId = taxNumber.trim()
        val receiptTime = time.takeUnless(String::isEmpty)?.let(LocalTime::parse)
        val amount = HestiaReceiptConfirmLines.normalizeTotal(total) ?: return null
        return try {
            HestiaReceiptConfirmation(
                receiptKind, receiptDate, amount, currency.trim().uppercase(Locale.ROOT), payment,
                time = receiptTime, shopName = receiptShopNameFromInput(shop), taxNumber = taxId, lines = lines,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        private val Time = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
        private val Currency = Regex("[A-Z]{3}")

        fun fromDraft(draft: HestiaReceiptDraft): HestiaReceiptReviewFields {
            val detail = draft.detail
            val day = detail.text("receipt_date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                ?.takeIf { it.year in 1..9999 }
            return HestiaReceiptReviewFields(
                detail.text("raw_shop_name").orEmpty(),
                detail.text("raw_nip").orEmpty(),
                day,
                detail.text("receipt_time").orEmpty(),
                HestiaReceiptKind.entries.firstOrNull { it.wireValue == detail.text("receipt_kind") },
                HestiaReceiptPayment.entries.firstOrNull { it.wireValue == detail.text("payment_method") }
                    ?: HestiaReceiptPayment.Unknown,
                detail.text("total_amount").orEmpty(),
                detail.text("currency") ?: "PLN",
            )
        }
    }
}

/** What the person corrected after Hestia had read [text]. It comes back when the same text is read again. */
internal class HestiaReceiptCorrections(
    val text: String,
    private val read: HestiaReceiptReviewFields,
    private val corrected: HestiaReceiptReviewFields,
    /** Whether the person explicitly chose not to link the bank transaction that Hestia offered. */
    val declinedLink: Boolean = false,
) {
    /** [fields] as Hestia read them now, except for those that the person had changed. */
    fun applyTo(fields: HestiaReceiptReviewFields) = HestiaReceiptReviewFields(
        shop = merge(fields, HestiaReceiptReviewFields::shop),
        taxNumber = merge(fields, HestiaReceiptReviewFields::taxNumber),
        date = merge(fields, HestiaReceiptReviewFields::date),
        time = merge(fields, HestiaReceiptReviewFields::time),
        kind = merge(fields, HestiaReceiptReviewFields::kind),
        payment = merge(fields, HestiaReceiptReviewFields::payment),
        total = merge(fields, HestiaReceiptReviewFields::total),
        currency = merge(fields, HestiaReceiptReviewFields::currency),
    )

    private fun <T> merge(fields: HestiaReceiptReviewFields, field: (HestiaReceiptReviewFields) -> T): T =
        field(if (field(corrected) == field(read)) fields else corrected)
}

internal data class HestiaReceiptReviewLine(
    val name: String,
    val net: String,
    val quantity: String? = null,
    val unitPrice: String? = null,
)

internal sealed interface HestiaReceiptSubmissionPage {
    data class Text(val text: String, val corrections: HestiaReceiptCorrections? = null) : HestiaReceiptSubmissionPage
    data class Review(
        val draft: HestiaReceiptDraft,
        val fields: HestiaReceiptReviewFields,
        val lines: List<HestiaReceiptReviewLine>,
        /** The draft's candidates still on offer: one Hestia refused to link is removed. */
        val candidates: List<HestiaReceiptCandidate>,
        /** The chosen bank transaction. Null saves the receipt unlinked. */
        val candidate: HestiaReceiptCandidate?,
        /** Keeps an explicit Don't link when the same text is read again. */
        val declinedLink: Boolean = false,
    ) : HestiaReceiptSubmissionPage {
        private val parsed = HestiaReceiptReviewFields.fromDraft(draft)

        /** Items that don't add up are saved with the total, as in receipt review and on iOS. */
        val confirmPlan: HestiaReceiptInboxConfirmPlan by lazy {
            if (fields.kind == null) {
                HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.InvalidForm)
            } else {
                planReceiptConfirm(
                    draft.detail.text("document_kind"), (draft.detail["lines"] as? JsonArray)?.storedLines(),
                    draft.detail.text("invoice_number"), fields.shop, fields.total,
                )
            }
        }

        /** What Save sends, or null while the receipt can't be saved as it is. */
        val confirmation: HestiaReceiptConfirmation? by lazy {
            (confirmPlan as? HestiaReceiptInboxConfirmPlan.Ready)?.let { fields.confirmation(it.lines) }
        }

        fun withoutChosenCandidate(): Review = copy(candidates = candidates.filterNot { it === candidate }, candidate = null)

        val canLink: Boolean get() = fields.payment.canLink

        val showsBankTransaction: Boolean get() = draft.canMatch && fields.kind != null && canLink

        /** Candidate tokens are bound to the parsed shop and NIP, so editing either makes every match stale. */
        val matchFieldsEdited: Boolean get() =
            receiptShopNameFromInput(fields.shop) != receiptShopNameFromInput(parsed.shop) ||
                fields.taxNumber.trim() != parsed.taxNumber

        /** Hestia refuses a match unless the receipt still has the total, currency and type it was found with. */
        val amountEdited: Boolean get() =
            HestiaReceiptConfirmLines.normalizeTotal(fields.total) != HestiaReceiptConfirmLines.normalizeTotal(parsed.total) ||
                fields.currency.trim().uppercase(Locale.ROOT) != parsed.currency || fields.kind != parsed.kind

        val dateEdited: Boolean get() = fields.date != parsed.date

        /** The matches that can still be chosen. The chosen one comes back when an edit is undone. */
        val offered: List<HestiaReceiptCandidate> get() = if (amountEdited) emptyList() else candidates

        val link: HestiaReceiptCandidate? get() = candidate.takeIf { canLink && !matchFieldsEdited && !amountEdited }
    }
    /** [linked] is Hestia's own answer; null when the reply did not say. */
    data class Saved(val linked: Boolean?) : HestiaReceiptSubmissionPage
    data object Stopped : HestiaReceiptSubmissionPage
}

internal data class HestiaReceiptSubmissionUi(
    val page: HestiaReceiptSubmissionPage,
    val busy: Boolean = false,
    @param:StringRes val issue: Int? = null,
    val closed: Boolean = false,
    /** Hestia no longer accepts this device's credential, so the device must be paired again (iOS requiresPairing). */
    val requiresPairing: Boolean = false,
)

/**
 * The drafts at Hestia that nobody wants any more. Like `ReceiptDraftJanitor` on iOS it outlives one receipt, so that a
 * draft is not forgotten when its deletion failed, or when the person left before it was known.
 */
internal class HestiaReceiptDraftCleanup {
    private class PendingParse(val account: HestiaReceiptAccount, val done: CompletableDeferred<Unit>)

    private val lock = Any()
    private val drafts = linkedSetOf<HestiaDiscardedReceiptDraft>()
    private val pendingParses = mutableSetOf<PendingParse>()
    private val pass = Mutex()

    fun add(draft: HestiaDiscardedReceiptDraft) {
        synchronized(lock) { drafts += draft }
    }

    /**
     * Marks a parse request as in flight for [api]'s account, so a later [settle] waits for its reply (and deletes any
     * unclaimed draft it produces) before starting the next parse.
     */
    fun beginParse(api: HestiaReceiptSubmissionApi): () -> Unit {
        val entry = PendingParse(api.account, CompletableDeferred())
        synchronized(lock) { pendingParses += entry }
        return {
            synchronized(lock) { pendingParses.remove(entry) }
            entry.done.complete(Unit)
        }
    }

    /**
     * Waits for cancelled parse requests of [api]'s account, then deletes its discarded drafts, failing with the first
     * one that can't be deleted. A draft stays here for the next try unless Hestia's answer is final, above all a 409,
     * or [onForbidden] freshly confirms receipt-add access after a 403.
     */
    suspend fun settle(
        api: HestiaReceiptSubmissionApi,
        onForbidden: (suspend () -> Boolean)? = null,
    ) = settle(api, told = true, onForbidden = onForbidden)

    /** The same when nobody can be told. So a draft with a final answer stays as well, and [settle] reports it. */
    suspend fun settleUnseen(api: HestiaReceiptSubmissionApi) {
        try {
            settle(api, told = false, onForbidden = null)
        } catch (_: HestiaReceiptWriteFailure) {
            // It stays here and goes before the next text is read.
        } catch (_: HestiaFailure) {
            // Likewise.
        }
    }

    private suspend fun settle(
        api: HestiaReceiptSubmissionApi,
        told: Boolean,
        onForbidden: (suspend () -> Boolean)?,
    ) = pass.withLock {
        if (told) {
            val inFlight = synchronized(lock) { pendingParses.filter { api.owns(it.account) }.map { it.done } }
            inFlight.forEach { it.await() }
        }
        val queued = synchronized(lock) { drafts.filter(api::owns) }
        for (draft in queued) {
            try {
                api.discardDraft(draft) { synchronized(lock) { drafts -= draft } }
            } catch (failure: HestiaReceiptWriteFailure) {
                if (failure.status == 403 && told && onForbidden != null && onForbidden()) {
                    synchronized(lock) { drafts -= draft }
                    throw HestiaReceiptDraftRefusedException(failure)
                }
                if (failure.draftMissing || told && failure.deleteIsFinal) {
                    synchronized(lock) { drafts -= draft }
                }
                if (!failure.draftMissing) throw failure
            }
        }
    }
}

private class HestiaReceiptDraftRefusedException(val failure: HestiaReceiptWriteFailure) : Exception(failure)

/**
 * One receipt at Hestia, in memory: its text is read, checked and saved. The host drops it when the live access
 * changes, and once it is back at its text, which the scan keeps and edits.
 */
internal class HestiaReceiptSubmissionStore(
    private val api: HestiaReceiptSubmissionApi,
    private val requests: CoroutineScope,
    initialText: String = "",
    private val source: HestiaReceiptTextSource = HestiaReceiptTextSource.Paste,
    private val onTokenDenied: (HestiaDeviceTokenDenial) -> Unit = {},
    private val onTokenAccepted: () -> Unit = {},
    corrections: HestiaReceiptCorrections? = null,
    private val cleanup: HestiaReceiptDraftCleanup = HestiaReceiptDraftCleanup(),
    /** Gets a draft that Hestia made after the person left. It has to be deleted. */
    private val onUnclaimed: (HestiaDiscardedReceiptDraft) -> Unit = cleanup::add,
    /** Confirms with Hestia that this phone may still add receipts after a 403 on deleting a discarded draft. */
    private val stillAllowsReceiptAdd: suspend () -> Boolean = { false },
) {
    private val mutableUi =
        MutableStateFlow(HestiaReceiptSubmissionUi(HestiaReceiptSubmissionPage.Text(initialText, corrections)))
    val ui = mutableUi.asStateFlow()

    private val write = Mutex()
    private var previousText = ""

    /** The draft of an open check, unless it is being saved or deleted: nobody else will delete it. */
    val openDraft: HestiaDiscardedReceiptDraft?
        get() = (ui.value.page as? HestiaReceiptSubmissionPage.Review)?.takeUnless { ui.value.busy }
            ?.let { api.discarded(it.draft) }

    fun editFields(change: HestiaReceiptReviewFields.() -> HestiaReceiptReviewFields) {
        val current = ui.value
        val review = current.page as? HestiaReceiptSubmissionPage.Review ?: return
        if (!current.busy) show(review.copy(fields = review.fields.change()))
    }

    fun selectCandidate(candidate: HestiaReceiptCandidate?) {
        val current = ui.value
        val review = current.page as? HestiaReceiptSubmissionPage.Review ?: return
        if (current.busy || candidate != null && (!candidate.isLinkable || review.offered.none { it === candidate })) return
        val declined = candidate == null && (review.candidate != null || review.declinedLink)
        show(review.copy(candidate = candidate, declinedLink = declined))
    }

    fun readText() = performWrite { page ->
        val start = page as? HestiaReceiptSubmissionPage.Text ?: return@performWrite
        // A discarded draft (or one still being parsed after Cancel) goes first, or the receipt could end up there twice.
        if (!attempt(start, WriteKind.Settle) { cleanup.settle(api, stillAllowsReceiptAdd) }) return@performWrite
        attempt(start) {
            val finishedParse = cleanup.beginParse(api)
            try {
                val draft = api.parseText(start.text, source, onUnclaimed)
                onTokenAccepted()
                previousText = start.text
                val lines = try {
                    reviewLines(draft)
                } catch (failure: HestiaFailure) {
                    cleanup.add(api.discarded(draft))
                    throw failure
                }
                val read = HestiaReceiptReviewFields.fromDraft(draft)
                val fields = start.corrections?.applyTo(read) ?: read
                val declined = start.corrections?.declinedLink == true
                val selected = if (declined) null else preselected(draft, fields)
                show(HestiaReceiptSubmissionPage.Review(draft, fields, lines, draft.candidates, selected, declined))
            } finally {
                finishedParse()
            }
        }
    }

    fun save() = performWrite { page ->
        val review = page as? HestiaReceiptSubmissionPage.Review ?: return@performWrite
        val confirmation = review.confirmation ?: return@performWrite
        attempt(review, WriteKind.Save) {
            val receipt = try {
                api.confirm(review.draft, confirmation, review.link)
            } catch (failure: HestiaReceiptWriteFailure) {
                if (failure.linkSuspected) {
                    // The match stays on offer: it fits again once the date is corrected.
                    show(review, R.string.hestia_submission_link_suspected)
                    return@attempt
                }
                if (!failure.linkRejected) throw failure
                // Hestia saved nothing, so the owner can pick another transaction or save unlinked.
                show(review.withoutChosenCandidate(), R.string.hestia_submission_link_rejected)
                return@attempt
            }
            onTokenAccepted()
            previousText = ""
            val linked = receipt["linked"].jsonBoolean()
            show(HestiaReceiptSubmissionPage.Saved(linked))
        }
    }

    fun backToText() = performWrite { page ->
        val review = page as? HestiaReceiptSubmissionPage.Review ?: return@performWrite
        discard(review, WriteKind.BackToText) { showText(review) }
    }

    private fun showText(review: HestiaReceiptSubmissionPage.Review, @StringRes issue: Int? = null) {
        val read = HestiaReceiptReviewFields.fromDraft(review.draft)
        val corrections = HestiaReceiptCorrections(previousText, read, review.fields, review.declinedLink)
            .takeIf { review.fields != read || review.declinedLink }
        show(HestiaReceiptSubmissionPage.Text(previousText, corrections), issue)
        previousText = ""
    }

    fun close() = performWrite { page ->
        val review = page as? HestiaReceiptSubmissionPage.Review
        if (review == null) {
            finishClose()
        } else {
            discard(review, WriteKind.Close, ::finishClose)
        }
    }

    private suspend fun discard(review: HestiaReceiptSubmissionPage.Review, kind: WriteKind, onDiscarded: () -> Unit) {
        cleanup.add(api.discarded(review.draft))
        attempt(review, kind) {
            cleanup.settle(api, stillAllowsReceiptAdd)
            onDiscarded()
        }
    }

    /** Starts at once, so that a second tap and the host already find it busy. */
    private fun performWrite(
        action: suspend (HestiaReceiptSubmissionPage) -> Unit,
    ) = requests.launch(start = CoroutineStart.UNDISPATCHED) {
        if (ui.value.closed || !write.tryLock()) return@launch
        try {
            action(ui.value.page)
        } finally {
            write.unlock()
        }
    }

    /** @return whether [action] succeeded. Otherwise the page says what went wrong. */
    private suspend fun attempt(
        current: HestiaReceiptSubmissionPage,
        kind: WriteKind = WriteKind.Read,
        action: suspend () -> Unit,
    ): Boolean {
        mutableUi.value = HestiaReceiptSubmissionUi(current, busy = true)
        try {
            action()
            return true
        } catch (error: CancellationException) {
            stop(R.string.hestia_submission_access)
            throw error
        } catch (_: HestiaReceiptDraftRefusedException) {
            // Fresh access check confirmed receipt-add is still granted, so the 403 belongs to this draft.
            showUnclear(current, kind, R.string.hestia_submission_changed)
        } catch (error: HestiaReceiptWriteFailure) {
            when {
                error.status == 401 || error.status == 403 -> {
                    stop(R.string.hestia_submission_access, requiresPairing = error.requiresPairing)
                    when (error.code) {
                        HestiaReceiptWriteCode.DeviceTokenExpired -> onTokenDenied(HestiaDeviceTokenDenial.Expired)
                        HestiaReceiptWriteCode.DeviceTokenInvalid -> onTokenDenied(HestiaDeviceTokenDenial.Invalid)
                        else -> Unit
                    }
                }
                kind.deletes && error.status == 409 -> showUnclear(current, kind, R.string.hestia_submission_changed)
                // The check is left in any case, as on iOS. Its draft waits in [cleanup], which the message says.
                kind.leavesCheck -> showUnclear(current, kind)
                error.status == 429 -> show(current, R.string.hestia_submission_rate_limited)
                error.receiptsDisabled -> show(current, R.string.hestia_receipt_group_disabled)
                kind.deletes -> showUnclear(current, kind)
                error.code == HestiaReceiptWriteCode.DraftQuota -> show(current, R.string.hestia_submission_draft_quota)
                error.status == 413 -> show(current, R.string.hestia_submission_too_large)
                error.draftMissing && kind == WriteKind.Save -> show(current, R.string.hestia_submission_draft_expired)
                error.status !in DefiniteRejections -> showUnclear(current, kind)
                else -> show(current, R.string.hestia_submission_rejected)
            }
        } catch (error: HestiaFailure) {
            when (error.kind) {
                HestiaFailureKind.Unauthorized, HestiaFailureKind.Forbidden -> stop(R.string.hestia_submission_access)
                else -> showUnclear(current, kind)
            }
        } catch (_: IllegalArgumentException) {
            val issue = if (kind == WriteKind.Read && current is HestiaReceiptSubmissionPage.Text && current.text.isNotBlank()) {
                R.string.hestia_submission_too_large
            } else {
                R.string.hestia_submission_rejected
            }
            show(current, issue)
        }
        return false
    }

    /**
     * Hestia may have done what it was asked, or not. As on iOS, the text survives that: it is shown with a
     * warning, and only the person decides whether to have it read again.
     */
    private fun showUnclear(
        current: HestiaReceiptSubmissionPage,
        kind: WriteKind,
        @StringRes issue: Int = R.string.hestia_submission_draft_uncertain,
    ) = when {
        kind == WriteKind.BackToText && current is HestiaReceiptSubmissionPage.Review -> showText(current, issue)
        kind == WriteKind.Read || kind == WriteKind.Settle -> show(current, issue)
        kind == WriteKind.Save -> stop(R.string.hestia_submission_uncertain)
        else -> stop(issue)
    }

    private fun show(page: HestiaReceiptSubmissionPage, @StringRes issue: Int? = null) {
        mutableUi.value = HestiaReceiptSubmissionUi(page, issue = issue)
    }

    private fun stop(@StringRes issue: Int? = null, requiresPairing: Boolean = false) {
        previousText = ""
        mutableUi.value = HestiaReceiptSubmissionUi(
            HestiaReceiptSubmissionPage.Stopped,
            issue = issue,
            requiresPairing = requiresPairing,
        )
    }

    private fun finishClose() {
        previousText = ""
        mutableUi.value = HestiaReceiptSubmissionUi(HestiaReceiptSubmissionPage.Stopped, closed = true)
    }

    private enum class WriteKind(val deletes: Boolean = false) {
        /** Deletes what earlier receipts left at Hestia, before the text is read. */
        Settle(true),
        Read, Save, BackToText(true), Close(true);

        val leavesCheck: Boolean get() = this == BackToText || this == Close
    }

    private companion object {
        val DefiniteRejections = setOf(400, 411, 413, 415, 429)
        val PreselectPayments = setOf(HestiaReceiptPayment.Card, HestiaReceiptPayment.Blik)

        fun reviewLines(draft: HestiaReceiptDraft): List<HestiaReceiptReviewLine> {
            val stored = draft.detail["lines"] as? JsonArray ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
            return stored.map { item ->
                val line = item as? JsonObject ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
                val name = line.text("raw_name") ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
                val net = line.text("net_line_total")?.takeIf(String::isReceiptDecimal)
                    ?: throw HestiaFailure(HestiaFailureKind.InvalidResponse)
                HestiaReceiptReviewLine(name, net, line.text("quantity"), line.text("unit_price_raw"))
            }
        }

        /** Only an unambiguous match is chosen up front: one known-strength candidate on a card or BLIK payment. */
        fun preselected(draft: HestiaReceiptDraft, fields: HestiaReceiptReviewFields): HestiaReceiptCandidate? =
            draft.candidates.singleOrNull()?.takeIf {
                it.knownStrength && it.isLinkable && fields.payment in PreselectPayments &&
                    draft.detail.hasKnownReviewMetadata()
            }
    }
}

private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
