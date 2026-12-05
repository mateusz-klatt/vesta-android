package ie.klatt.vesta

import java.math.BigDecimal
import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val HestiaReceiptTransactionSearchPath = "/api/budget/receipts/device-token/transaction-search"

/**
 * The device transaction search contract Hestia advertised. [Picker] adds the sort, linked rows and
 * day deltas of the iOS picker; [Search] is the first device search.
 */
internal enum class HestiaReceiptTransactionSearchContract(val version: String) {
    Search("0.71.0"),
    Picker("0.76.0"),
}

internal enum class HestiaReceiptTransactionSort(val wireValue: String) { Date("date"), Amount("amount") }

/** Why a search row cannot be linked: another receipt, a receipt group or a transfer holds it. */
internal enum class HestiaReceiptTransactionHolder { Receipt, Group, Transfer, Unknown }

/** What the owner typed in the picker, with the picker contract's options. */
internal data class HestiaReceiptTransactionQuery(
    val text: String,
    val sort: HestiaReceiptTransactionSort = HestiaReceiptTransactionSort.Date,
    val includeLinked: Boolean = false,
) {
    /** The search body, like iOS: a bare amount searches that amount, anything else searches text at any amount. */
    internal fun encode(
        receiptId: String,
        contract: HestiaReceiptTransactionSearchContract,
        cursor: String?,
    ): JsonObject {
        val query = text.trim()
        return buildJsonObject {
            put("receipt_id", receiptId)
            put("wide", true)
            if (query.encodeToByteArray().size <= MaxAmountBytes && AmountQuery.matches(query)) {
                val amount = query.replace(',', '.')
                put("amount_min", amount)
                put("amount_max", amount)
            } else {
                // A custom amount bound replaces the receipt-relative range so text can find other totals.
                put("amount_min", "0")
                val codePoints = query.codePointCount(0, query.length)
                put("query", if (codePoints <= MaxQueryCodePoints) query else query.substring(0, query.offsetByCodePoints(0, MaxQueryCodePoints)))
            }
            if (contract == HestiaReceiptTransactionSearchContract.Picker) {
                put("sort", sort.wireValue)
                put("include_linked", includeLinked)
            }
            cursor?.let { put("cursor", it) }
        }
    }

    private companion object {
        const val MaxAmountBytes = 80
        const val MaxQueryCodePoints = 128
        val AmountQuery = Regex("[0-9]+(?:[.,][0-9]+)?")
    }
}

/** A booked transaction from Hestia's search. Only an available one in the receipt's currency is linked. */
internal class HestiaReceiptSearchTransaction internal constructor(
    val id: String,
    val date: LocalDate?,
    val amount: BigDecimal,
    val currency: String,
    val accountLabel: String,
    val counterparty: String?,
    val title: String?,
    /** From 0.76.0: the booking date minus the receipt date, in days. */
    val dateDeltaDays: Int?,
    /** From 0.76.0: who holds the transaction, or null when it is available. */
    val holder: HestiaReceiptTransactionHolder?,
    /** FX evidence, decoded like a candidate's when Hestia sends it. */
    val fx: HestiaReceiptCandidateFx?,
) {
    /** Hestia refuses held transactions and conflicting FX evidence, so neither is ever sent. */
    val isLinkable: Boolean get() = holder == null && fx?.conflicting != true

    internal fun encodeLink(): JsonObject = buildJsonObject { put("transaction_id", id) }

    internal companion object {
        // Hestia's own transaction-search identifier: a row ID and the receipt-scoped digest.
        private val Id = Regex("[1-9][0-9]{0,18}\\.[0-9a-f]{64}")
        private val Amount = Regex("[0-9]{1,30}(?:\\.[0-9]{1,30})?")
        private val Currency = Regex("[A-Z]{3}")
        private const val MaxLabel = 512
        private const val MaxRows = 50
        private val Required = listOf(
            "id", "date", "amount", "amount_delta", "includes_fee", "currency", "account_label", "counterparty", "title",
        )

        /** Unknown fields are ignored. A row missing or malforming a field Vesta reads is dropped. */
        fun decodeAll(rows: JsonArray): List<HestiaReceiptSearchTransaction> =
            rows.mapNotNull { (it as? JsonObject)?.let(::decode) }.distinctBy { it.id }.take(MaxRows)

        private fun decode(row: JsonObject): HestiaReceiptSearchTransaction? {
            if (!row.keys.containsAll(Required)) return null
            val id = row.text("id")?.takeIf(Id::matches) ?: return null
            val date = row.optional("date") { value -> value.text()?.let { runCatching { LocalDate.parse(it) }.getOrNull() } }
                ?: return null
            val amount = row.text("amount")?.takeIf(Amount::matches)?.toBigDecimal() ?: return null
            val currency = row.text("currency")?.takeIf(Currency::matches) ?: return null
            val label = row.text("account_label")?.takeIf { it.length <= MaxLabel } ?: return null
            if (row["includes_fee"].jsonBoolean() == null) return null
            if (row.optional("amount_delta") { it.text() } == null) return null
            val counterparty = row.optional("counterparty") { value -> value.text()?.takeIf { it.length <= MaxLabel } }
                ?: return null
            val title = row.optional("title") { value -> value.text()?.takeIf { it.length <= MaxLabel } } ?: return null
            val delta = row.optional("date_delta_days") { (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull }
                ?: return null
            val holder = row.optional("linked_to") { (it as? JsonObject)?.holder() } ?: return null
            // Malformed FX evidence drops the row. Conflicting evidence is shown but never linked.
            val fx = row.optional("fx") { HestiaReceiptCandidateFx.decode(it) } ?: return null
            return HestiaReceiptSearchTransaction(
                id, date.value, amount, currency, label, counterparty.value, title.value, delta.value, holder.value, fx.value,
            )
        }

        private fun JsonObject.holder(): HestiaReceiptTransactionHolder? = when ((this["kind"] as? JsonPrimitive)?.text()) {
            null -> null
            "receipt" -> HestiaReceiptTransactionHolder.Receipt
            "group" -> HestiaReceiptTransactionHolder.Group
            "transfer" -> HestiaReceiptTransactionHolder.Transfer
            else -> HestiaReceiptTransactionHolder.Unknown
        }

        /** A field that may be absent or null. Null means the field is present but malformed. */
        private fun <T> JsonObject.optional(name: String, decode: (JsonElement) -> T?): Field<T>? {
            val value = this[name]
            if (value == null || value == JsonNull) return Field(null)
            return decode(value)?.let { Field(it) }
        }

        private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.text()

        private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private class Field<T>(val value: T?)
}

/** One page of search rows and Hestia's cursor for the next one. */
internal class HestiaReceiptTransactionPage(
    val transactions: List<HestiaReceiptSearchTransaction>,
    val nextCursor: String?,
)
