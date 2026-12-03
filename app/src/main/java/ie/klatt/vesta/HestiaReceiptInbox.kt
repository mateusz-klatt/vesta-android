package ie.klatt.vesta

import java.text.Normalizer
import java.util.Locale

internal enum class HestiaReceiptInboxStatus {
    Imported, NeedsReview, Draft, Confirmed, Unknown;

    val requiresWebReview: Boolean get() = this == NeedsReview || this == Draft
}

internal enum class HestiaReceiptInboxGatewayStatus(val wireValue: String) {
    Registered("registered"),
    Paid("paid"),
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
    val linkedTransaction: HestiaReceiptInboxTransaction? = null,
) {
    val shopName: String? get() = preferredShopName ?: normalizedRawShopName
    val date: String? get() = receiptDate ?: dueDate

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

internal data class HestiaReceiptInboxTransaction(
    val bookingDate: String? = null,
    val amount: String? = null,
    val currency: String? = null,
)

internal data class HestiaReceiptInboxDetail(
    val summary: HestiaReceiptInboxSummary,
    val fx: HestiaReceiptInboxFx? = null,
)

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
