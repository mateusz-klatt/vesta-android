package ie.klatt.vesta

import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal enum class HestiaReceiptInboxStatus {
    Imported, NeedsReview, Draft, Confirmed, Unknown;

    val requiresWebReview: Boolean get() = this == NeedsReview || this == Draft
}

internal enum class HestiaReceiptInboxGatewayStatus(val wireValue: String) {
    Registered("registered"),
    Paid("paid"),
}

/** What Hestia tells about the bank transaction a receipt is linked to. Each part can be missing. */
internal data class HestiaReceiptLinkedTransaction(
    val bookingDate: String? = null,
    val amount: String? = null,
    val currency: String? = null,
) {
    /** The date and the amount as iOS writes them, or null when Hestia sent neither. */
    val details: String?
        get() = listOfNotNull(bookingDate, listOfNotNull(amount, currency).joinToString(" "))
            .filter(String::isNotEmpty)
            .joinToString(" · ")
            .takeUnless(String::isEmpty)
}

internal data class HestiaReceiptInboxSummary(
    val id: String,
    val status: HestiaReceiptInboxStatus,
    val displayShopName: String? = null,
    val rawShopName: String? = null,
    val chainKey: String? = null,
    val rawNip: String? = null,
    val receiptDate: String? = null,
    val dueDate: String? = null,
    val totalAmount: String? = null,
    val currency: String? = null,
    val invoiceNumber: String? = null,
    val gatewayStatus: HestiaReceiptInboxGatewayStatus? = null,
    val hasDocument: Boolean? = null,
    val payeeHost: String? = null,
    val linked: Boolean = false,
    val version: Int? = null,
    val receiptKind: String? = null,
    val paymentMethod: String? = null,
    val receiptTime: String? = null,
    val documentKind: String? = null,
    val linkedTransaction: HestiaReceiptLinkedTransaction? = null,
    /** The receipt group it is in, when it is one this app can open. */
    val group: HestiaReceiptGroupReference? = null,
    /** Whether every review enum Hestia sent is one Vesta knows. Unknown values rule out a preselected match. */
    val knownReviewMetadata: Boolean = false,
) {
    val shopName: String? get() = preferredShopName ?: normalizedRawShopName
    val date: String? get() = receiptDate ?: dueDate
    val kind: HestiaReceiptKind? get() = HestiaReceiptKind.entries.firstOrNull { it.wireValue == receiptKind }
    val payment: HestiaReceiptPayment
        get() = HestiaReceiptPayment.entries.firstOrNull { it.wireValue == paymentMethod } ?: HestiaReceiptPayment.Unknown

    /** Hestia can send the flag, the transaction or both. */
    val hasBankLink: Boolean get() = linked || linkedTransaction != null

    /** Like iOS, a linked receipt read without its transaction shows the one the list had for the same version. */
    fun withTransactionFrom(listed: HestiaReceiptInboxSummary): HestiaReceiptInboxSummary =
        if (linked && linkedTransaction == null && version != null && version == listed.version) {
            copy(linkedTransaction = listed.linkedTransaction)
        } else {
            this
        }

    /** Draft and needs-review receipts need the web editor and its bank-link controls. */
    val isEditableInReview: Boolean
        get() = status == HestiaReceiptInboxStatus.Imported && !hasBankLink && version != null

    internal val preferredShopName: String? get() = displayShopName?.takeUnless(String::isBlank)
    internal val normalizedRawShopName: String? get() = rawShopName
        ?.let { Normalizer.normalize(it, Normalizer.Form.NFC) }
        ?.replace(ShopWhitespace, " ")
        ?.trim()
        ?.takeUnless(String::isEmpty)

    private companion object {
        val ShopWhitespace = Regex("[\\p{javaWhitespace}\\p{Z}\\u0085]+")
    }
}

private val IsoDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val CurrencyCode = Regex("[A-Z]{3}")
private val ReceiptTime = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

internal enum class HestiaReceiptInboxContract(val version: String) { Legacy("0.60.0"), Fx("0.70.0") }

internal data class HestiaReceiptInboxDetail(
    val summary: HestiaReceiptInboxSummary,
    val fx: HestiaReceiptInboxFx? = null,
    /** The stored lines, or null when Hestia did not send a readable list. */
    val lines: List<HestiaReceiptStoredLine>? = null,
    /** Bank transactions on offer, read only with the match grant. */
    val candidates: List<HestiaReceiptCandidate> = emptyList(),
    /** The contract this detail was read with. Confirm uses the same one. */
    val contract: HestiaReceiptInboxContract = HestiaReceiptInboxContract.Legacy,
    /** The one confirmed receipt Hestia suggests this one is payment evidence for, read on contract 0.74.0. */
    val evidenceTarget: HestiaReceiptEvidenceTarget? = null,
) {
    /** What a plain Save would send, or why it cannot be sent. */
    val confirmPlan: HestiaReceiptInboxConfirmPlan by lazy(::planConfirmation)

    /** The confirm fields for [plan], or null when a stored field cannot be confirmed as it is. */
    fun confirmation(plan: HestiaReceiptInboxConfirmPlan.Ready, linking: Boolean): HestiaReceiptConfirmation? {
        val kind = summary.kind ?: return null
        val date = summary.receiptDate?.takeIf(IsoDate::matches)
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return null
        val currency = summary.currency?.takeIf(CurrencyCode::matches) ?: return null
        val time = summary.receiptTime?.takeUnless(String::isEmpty)?.let {
            if (!ReceiptTime.matches(it)) return null
            LocalTime.parse(it)
        }
        if (linking && !summary.payment.canLink) return null
        return try {
            HestiaReceiptConfirmation(kind, date, plan.total, currency, summary.payment, time, lines = plan.lines)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun planConfirmation(): HestiaReceiptInboxConfirmPlan {
        if (summary.kind == null) return HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.InvalidForm)
        return planReceiptConfirm(
            summary.documentKind, lines, summary.invoiceNumber, summary.rawShopName, summary.totalAmount,
        )
    }
}

/** What confirming [lines] with [total] would send, for a stored receipt and for a new one. */
internal fun planReceiptConfirm(
    documentKind: String?,
    lines: List<HestiaReceiptStoredLine>?,
    invoiceNumber: String?,
    shopName: String?,
    total: String?,
): HestiaReceiptInboxConfirmPlan {
    val amount = total?.let(HestiaReceiptConfirmLines::normalizeTotal)
        ?: return HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.InvalidTotal)
    val stored = lines ?: return HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.InvalidForm)
    return try {
        val plan = HestiaReceiptConfirmLines.plan(documentKind, stored, amount)
        val sent = HestiaReceiptConfirmLines.linesForRequest(plan, documentKind, stored, invoiceNumber, shopName, amount)
        HestiaReceiptInboxConfirmPlan.Ready(amount, sent, plan.adjustment)
    } catch (failure: HestiaReceiptConfirmLineFailure) {
        HestiaReceiptInboxConfirmPlan.Blocked(failure.error)
    }
}

internal sealed interface HestiaReceiptInboxConfirmPlan {
    data class Ready(
        val total: String,
        val lines: List<HestiaReceiptLineEdit>?,
        val adjustment: HestiaReceiptTotalAdjustment?,
    ) : HestiaReceiptInboxConfirmPlan {
        /** What the line that [adjustment] adds is worth. */
        val adjustmentAmount: String? get() = adjustment?.let { lines?.lastOrNull()?.net }
    }

    data class Blocked(val error: HestiaReceiptConfirmLineError) : HestiaReceiptInboxConfirmPlan
}

internal data class HestiaReceiptInboxFx(
    val receiptAmount: String,
    val receiptCurrency: String,
    val bookedAmount: String,
    val bookedCurrency: String,
    val quote: HestiaReceiptInboxFxQuote? = null,
)

internal data class HestiaReceiptInboxFxQuote(
    val rate: String,
    val unitCurrency: String,
    val publicationDate: String,
)

internal data class HestiaReceiptInboxMerchantGroup(
    val title: String?,
    val receipts: List<HestiaReceiptInboxSummary>,
)

internal fun groupHestiaReceiptInbox(receipts: List<HestiaReceiptInboxSummary>): List<HestiaReceiptInboxMerchantGroup> =
    receipts.groupBy { receipt ->
        val chain = receipt.chainKey?.trim()?.takeUnless(String::isEmpty)
        val nip = receipt.rawNip?.takeIf(PANRedactor::validNip)
        val shop = receipt.normalizedRawShopName
        when {
            chain != null -> "chain:$chain"
            nip != null -> "nip:$nip"
            shop != null -> "shop:${shop.lowercase(Locale.ROOT)}"
            else -> "unknown"
        }
    }.values.map { group ->
        HestiaReceiptInboxMerchantGroup(
            title = group.firstNotNullOfOrNull { it.preferredShopName } ?: group.first().normalizedRawShopName,
            receipts = group,
        )
    }

private val SourceKinds = setOf("live_text", "local_ocr", "cloud_ai", "paste", "photo", "email", "attachment")
private val DocumentKinds = setOf("receipt", "invoice", "payment_confirmation")
private val GatewayStatuses = setOf("registered", "paid")

/** Whether a stored receipt's source, document, gateway and evidence values are all ones Vesta knows. */
internal fun JsonObject.hasKnownReviewMetadata(): Boolean =
    textValue("source_kind") in SourceKinds && optionalIn("document_kind", DocumentKinds) &&
        optionalIn("gateway_status", GatewayStatuses) &&
        (get("payment_evidence") as? JsonArray).orEmpty().all {
            (it as? JsonObject)?.optionalIn("gateway_status", GatewayStatuses) == true
        }

private fun JsonObject.optionalIn(name: String, known: Set<String>): Boolean =
    get(name).let { it == null || it == JsonNull || textValue(name) in known }

private fun JsonObject.textValue(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
