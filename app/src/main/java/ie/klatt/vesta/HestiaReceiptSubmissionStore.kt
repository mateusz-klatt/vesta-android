package ie.klatt.vesta

import androidx.annotation.StringRes
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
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
    fun confirmation(): HestiaReceiptConfirmation? {
        val receiptDate = date ?: return null
        val receiptKind = kind ?: return null
        val taxId = taxNumber.trim()
        if (taxId.isNotEmpty() && !PANRedactor.validNip(taxId)) return null
        val receiptTime = if (time.isEmpty()) null else {
            if (!Time.matches(time)) return null
            LocalTime.parse(time)
        }
        val amount = total.trim().replace(',', '.')
        if (amount.length > 15 || amount.toBigDecimalOrNull()?.signum() != 1) return null
        return try {
            HestiaReceiptConfirmation(
                receiptKind, receiptDate, amount, currency.trim().uppercase(Locale.ROOT), payment,
                time = receiptTime, shopName = shop.trim(), taxNumber = taxId,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        private val Time = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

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

internal data class HestiaReceiptReviewLine(val name: String, val net: String)

internal sealed interface HestiaReceiptSubmissionPage {
    data class Text(val text: String) : HestiaReceiptSubmissionPage
    data class Review(
        val draft: HestiaReceiptDraft,
        val fields: HestiaReceiptReviewFields,
        val lines: List<HestiaReceiptReviewLine>,
    ) : HestiaReceiptSubmissionPage
    data object Saved : HestiaReceiptSubmissionPage
    data object Stopped : HestiaReceiptSubmissionPage
}

internal data class HestiaReceiptSubmissionUi(
    val page: HestiaReceiptSubmissionPage,
    val busy: Boolean = false,
    @param:StringRes val issue: Int? = null,
)

/** An in-memory editor for one scoped receipt. The host drops it when the live access changes. */
internal class HestiaReceiptSubmissionStore(
    private val api: HestiaReceiptSubmissionApi,
    initialText: String = "",
    private val source: HestiaReceiptTextSource = HestiaReceiptTextSource.Paste,
) {
    private val mutableUi = MutableStateFlow(HestiaReceiptSubmissionUi(HestiaReceiptSubmissionPage.Text(initialText)))
    val ui = mutableUi.asStateFlow()

    private val write = Mutex()
    private var previousText = ""

    fun editText(text: String) {
        val current = ui.value
        if (!current.busy && current.page is HestiaReceiptSubmissionPage.Text) {
            show(HestiaReceiptSubmissionPage.Text(text))
        }
    }

    fun editFields(change: HestiaReceiptReviewFields.() -> HestiaReceiptReviewFields) {
        val current = ui.value
        val review = current.page as? HestiaReceiptSubmissionPage.Review ?: return
        if (!current.busy) show(review.copy(fields = review.fields.change()))
    }

    suspend fun readText() = performWrite { page ->
        val text = (page as? HestiaReceiptSubmissionPage.Text)?.text ?: return@performWrite
        attempt(page) {
            val draft = api.parseText(text, source)
            previousText = text
            val lines = (draft.detail["lines"] as? JsonArray).orEmpty().mapNotNull { item ->
                val line = item as? JsonObject ?: return@mapNotNull null
                val name = line.text("raw_name") ?: return@mapNotNull null
                val net = line.text("net_line_total") ?: return@mapNotNull null
                HestiaReceiptReviewLine(name, net)
            }
            show(HestiaReceiptSubmissionPage.Review(draft, HestiaReceiptReviewFields.fromDraft(draft), lines))
        }
    }

    suspend fun save() = performWrite { page ->
        val review = page as? HestiaReceiptSubmissionPage.Review ?: return@performWrite
        val confirmation = review.fields.confirmation() ?: return@performWrite
        attempt(review, WriteKind.Save) {
            api.confirm(review.draft, confirmation)
            previousText = ""
            show(HestiaReceiptSubmissionPage.Saved)
        }
    }

    suspend fun backToText() = performWrite { page ->
        val review = page as? HestiaReceiptSubmissionPage.Review ?: return@performWrite
        discard(review) {
            show(HestiaReceiptSubmissionPage.Text(previousText))
            previousText = ""
        }
    }

    /** Returns true when the host can close the route. */
    suspend fun close(): Boolean {
        var close = false
        performWrite { page ->
            val review = page as? HestiaReceiptSubmissionPage.Review
            if (review == null) {
                stop()
                close = true
            } else {
                discard(review) {
                    stop()
                    close = true
                }
            }
        }
        return close
    }

    private suspend fun discard(review: HestiaReceiptSubmissionPage.Review, onDiscarded: () -> Unit) {
        attempt(review, WriteKind.Discard) {
            try {
                api.discardDraft(review.draft)
            } catch (failure: HestiaReceiptWriteFailure) {
                if (failure.status != 404) throw failure
            }
            onDiscarded()
        }
    }

    private suspend fun performWrite(action: suspend (HestiaReceiptSubmissionPage) -> Unit) {
        if (!write.tryLock()) return
        try {
            action(ui.value.page)
        } finally {
            write.unlock()
        }
    }

    private suspend fun attempt(
        current: HestiaReceiptSubmissionPage,
        kind: WriteKind = WriteKind.Read,
        action: suspend () -> Unit,
    ) {
        mutableUi.value = HestiaReceiptSubmissionUi(current, busy = true)
        try {
            action()
        } catch (error: CancellationException) {
            stop(R.string.hestia_submission_access)
            throw error
        } catch (error: HestiaReceiptWriteFailure) {
            when {
                error.status == 401 || error.status == 403 -> stop(R.string.hestia_submission_access)
                error.status == 404 && current is HestiaReceiptSubmissionPage.Review -> stop(R.string.hestia_submission_missing)
                kind == WriteKind.Save && error.status !in DefiniteRejections ->
                    stop(R.string.hestia_submission_uncertain)
                kind == WriteKind.Discard && error.status == 409 -> stop(R.string.hestia_submission_changed)
                kind == WriteKind.Discard -> stop(R.string.hestia_submission_rejected)
                else -> show(current, R.string.hestia_submission_rejected)
            }
        } catch (error: HestiaFailure) {
            when (error.kind) {
                HestiaFailureKind.Unauthorized, HestiaFailureKind.Forbidden -> stop(R.string.hestia_submission_access)
                else -> when (kind) {
                    WriteKind.Save -> stop(R.string.hestia_submission_uncertain)
                    WriteKind.Discard -> stop(R.string.hestia_submission_rejected)
                    WriteKind.Read -> show(current, R.string.hestia_submission_rejected)
                }
            }
        } catch (_: IllegalArgumentException) {
            show(current, R.string.hestia_submission_rejected)
        }
    }

    private fun show(page: HestiaReceiptSubmissionPage, @StringRes issue: Int? = null) {
        mutableUi.value = HestiaReceiptSubmissionUi(page, issue = issue)
    }

    private fun stop(@StringRes issue: Int? = null) {
        previousText = ""
        show(HestiaReceiptSubmissionPage.Stopped, issue)
    }

    private enum class WriteKind { Read, Save, Discard }

    private companion object {
        val DefiniteRejections = setOf(400, 411, 413, 415, 429)
    }
}

private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
