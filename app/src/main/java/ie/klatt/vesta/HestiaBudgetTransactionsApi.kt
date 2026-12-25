package ie.klatt.vesta

import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal enum class HestiaBudgetTransactionDirection { Credit, Debit, Unknown }

internal enum class HestiaBudgetTransactionReceiptStatus { Confirmed, NeedsReview }

internal data class HestiaBudgetTransactionReceipt(
    val shopName: String?,
    val total: BigDecimal?,
    val currency: String?,
    val status: HestiaBudgetTransactionReceiptStatus,
)

internal data class HestiaBudgetTransaction(
    val accountId: String,
    val entryReference: String,
    val amount: BigDecimal,
    val currency: String,
    val direction: HestiaBudgetTransactionDirection,
    val bookingDate: LocalDate?,
    val payee: String?,
    val details: String?,
    val categoryId: String?,
    val kind: String,
    val receipt: HestiaBudgetTransactionReceipt?,
) {
    val id: String get() = "$accountId\u001f$entryReference"
}

internal data class HestiaBudgetTransactionPage(
    val transactions: List<HestiaBudgetTransaction>,
    val nextCursor: HestiaBudgetTransactionsCursor?,
    val filteredTotal: Int,
)

internal class HestiaBudgetTransactionsCursor(
    private val value: String,
    private val access: HestiaBudgetAccess,
    private val filters: Map<String, String>,
) {
    internal fun forRequest(access: HestiaBudgetAccess, filters: Map<String, String>): String {
        if (access !== this.access) throw CancellationException("Budget transaction access changed")
        if (filters != this.filters || !value.isTransactionCursor()) {
            throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidRequest)
        }
        return value
    }
}

internal class HestiaBudgetTransactionsStaleCursor : Exception("Budget transactions changed")

internal class HestiaBudgetTransactionsApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun transactions(
        access: HestiaBudgetAccess,
        period: YearMonth,
        currency: String? = null,
        categoryId: String? = null,
        cursor: HestiaBudgetTransactionsCursor? = null,
        limit: Int = 50,
        isCurrent: () -> Boolean,
    ): HestiaBudgetTransactionPage {
        requireCurrentTransactions(isCurrent)
        if (period.year !in 1900..9999 || limit !in 1..200 ||
            (currency != null && !TransactionCurrency.matches(currency)) ||
            (categoryId != null && categoryId.length !in 1..128)
        ) {
            throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidRequest)
        }
        val filters = buildMap {
            put("period", period.toString())
            put("limit", limit.toString())
            currency?.let { put("currency", it) }
            categoryId?.let { put("category_id", it) }
        }
        val continuation = cursor?.forRequest(access, filters)
        val credential = access.credential
        val request = HestiaRequest(
            origin = credential.origin,
            method = "GET",
            path = TransactionsPath,
            bearerToken = credential.token,
            query = if (continuation == null) filters else filters + ("cursor" to continuation),
            contractVersion = TransactionReceiptContract,
        )
        return try {
            val response = transport.execute(request)
            requireCurrentTransactions(isCurrent)
            if (continuation != null && response.isRejectedBudgetCursor()) {
                throw HestiaBudgetTransactionsStaleCursor()
            }
            if (response.status != 200) throw response.transactionFailure()
            val page = response.json().transactionPage(
                access, filters, period, limit, continuation,
                includeReceipt = access.canViewReceiptLinks,
            )
            requireCurrentTransactions(isCurrent)
            page
        } catch (failure: HestiaFailure) {
            requireCurrentTransactions(isCurrent)
            throw failure.transactionFailure()
        }
    }
}

private const val TransactionsPath = "/api/budget/analytics/transactions"
private const val TransactionReceiptContract = "0.60.0"
private const val TransactionCursorMaxLength = 8_192
private const val TransactionErrorMaxLength = 4_096
private const val TransactionMoneyMaxLength = 192
private val TransactionCurrency = Regex("[A-Z]{3}")
private val TransactionDecimal = Regex("-?[0-9]+(?:\\.[0-9]+)?")
private val TransactionReceiptId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

private suspend fun requireCurrentTransactions(isCurrent: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    if (!isCurrent()) throw CancellationException("Budget transaction access changed")
}

private fun JsonObject.transactionPage(
    access: HestiaBudgetAccess,
    filters: Map<String, String>,
    period: YearMonth,
    limit: Int,
    continuation: String?,
    includeReceipt: Boolean,
): HestiaBudgetTransactionPage {
    if (transactionText("period") != period.toString()) invalidTransactions()
    val rows = this["transactions"] as? JsonArray ?: invalidTransactions()
    val total = (this["filtered_total"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        ?: invalidTransactions()
    if (rows.size > limit || total < rows.size) invalidTransactions()
    val next = when (val encoded = this["next_cursor"]) {
        JsonNull -> null
        else -> encoded.transactionString()?.takeIf {
            it.isTransactionCursor() && it != continuation && rows.size == limit && total > rows.size
        } ?: invalidTransactions()
    }
    val transactions = rows.map { (it as? JsonObject)?.budgetTransaction(includeReceipt) ?: invalidTransactions() }
    return HestiaBudgetTransactionPage(
        transactions = transactions,
        nextCursor = next?.let { HestiaBudgetTransactionsCursor(it, access, filters) },
        filteredTotal = total,
    )
}

private fun JsonObject.budgetTransaction(includeReceipt: Boolean): HestiaBudgetTransaction {
    val accountId = transactionText("account_id")?.takeUnless { it.isBlank() } ?: invalidTransactions()
    val entryReference = transactionText("entry_reference")?.takeUnless { it.isBlank() } ?: invalidTransactions()
    val amount = transactionText("amount")?.transactionMoney()?.takeIf { it.signum() >= 0 }
        ?: invalidTransactions()
    val currency = transactionText("currency")?.takeIf(TransactionCurrency::matches) ?: invalidTransactions()
    val direction = when (transactionText("credit_debit_indicator") ?: invalidTransactions()) {
        "CRDT" -> HestiaBudgetTransactionDirection.Credit
        "DBIT" -> HestiaBudgetTransactionDirection.Debit
        else -> HestiaBudgetTransactionDirection.Unknown
    }
    val metadata = this["metadata"] as? JsonObject
    val payee = when (direction) {
        HestiaBudgetTransactionDirection.Credit -> metadata?.transactionText("debtor_name")
        HestiaBudgetTransactionDirection.Debit -> metadata?.transactionText("creditor_name")
        HestiaBudgetTransactionDirection.Unknown -> metadata?.transactionText("creditor_name")
            ?: metadata?.transactionText("debtor_name")
    }
    val bookingDate = listOf("booking_date", "value_date", "transaction_date")
        .firstNotNullOfOrNull { transactionText(it)?.transactionDate() }
    val remittance = this["remittance_information"] as? JsonArray
    val details = remittance?.mapNotNull { it.transactionString()?.takeIf(String::isNotEmpty) }
        ?.joinToString(" · ")?.takeIf(String::isNotEmpty)
    val effective = this["effective"] as? JsonObject ?: invalidTransactions()
    return HestiaBudgetTransaction(
        accountId = accountId,
        entryReference = entryReference,
        amount = amount,
        currency = currency,
        direction = direction,
        bookingDate = bookingDate,
        payee = payee,
        details = details,
        categoryId = effective.transactionText("category_id"),
        kind = effective.transactionText("kind")?.takeUnless { it.isBlank() } ?: invalidTransactions(),
        receipt = if (includeReceipt) (this["receipt"] as? JsonObject)?.transactionReceipt() else null,
    )
}

private fun JsonObject.transactionReceipt(): HestiaBudgetTransactionReceipt? {
    if (transactionText("receipt_id")?.let(TransactionReceiptId::matches) != true) return null
    val status = when (transactionText("status")) {
        "confirmed" -> HestiaBudgetTransactionReceiptStatus.Confirmed
        "needs_review" -> HestiaBudgetTransactionReceiptStatus.NeedsReview
        else -> return null
    }
    return HestiaBudgetTransactionReceipt(
        shopName = transactionText("shop_name"),
        total = transactionText("total")?.transactionMoney(),
        currency = transactionText("currency")?.takeIf(TransactionCurrency::matches),
        status = status,
    )
}

private fun String.isTransactionCursor(): Boolean =
    length in 1..TransactionCursorMaxLength && all { it in '!'..'~' }

private fun String.transactionMoney(): BigDecimal? =
    takeIf { it.length <= TransactionMoneyMaxLength && TransactionDecimal.matches(it) }?.toBigDecimal()

private fun String.transactionDate(): LocalDate? = try {
    LocalDate.parse(this)
} catch (_: DateTimeParseException) {
    null
}

private fun JsonObject.transactionText(field: String): String? = this[field].transactionString()

private fun JsonElement?.transactionString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun HestiaResponse.isRejectedBudgetCursor(): Boolean {
    // Hestia reports an expired cursor as an invalid request.
    val expectedError = when (status) {
        400 -> "budget_analytics_invalid_request"
        409 -> "budget_analytics_stale_cursor"
        else -> return false
    }
    if (body.length !in 1..TransactionErrorMaxLength || body.any { it.code > 127 }) return false
    val envelope = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        null
    }
    return envelope?.get("ok") == JsonPrimitive(false) &&
        envelope.transactionText("error") == expectedError
}

private fun HestiaResponse.transactionFailure(): HestiaBudgetFailure {
    val tokenDenial = when (deviceDenialCode()) {
        HestiaDeviceTokenExpired -> HestiaDeviceTokenDenial.Expired
        "device_token_invalid" -> HestiaDeviceTokenDenial.Invalid
        else -> null
    }
    return status.transactionFailure(tokenDenial)
}

private fun Int.transactionFailure(tokenDenial: HestiaDeviceTokenDenial? = null): HestiaBudgetFailure = HestiaBudgetFailure(when (this) {
    400 -> HestiaBudgetFailureKind.InvalidRequest
    401 -> HestiaBudgetFailureKind.Unauthorized
    403 -> HestiaBudgetFailureKind.Forbidden
    404, 409, 413, 503 -> HestiaBudgetFailureKind.Unavailable
    in 300..399 -> HestiaBudgetFailureKind.Redirect
    else -> HestiaBudgetFailureKind.InvalidResponse
}, tokenDenial)

private fun HestiaFailure.transactionFailure(): HestiaBudgetFailure = HestiaBudgetFailure(when (kind) {
    HestiaFailureKind.Unauthorized -> HestiaBudgetFailureKind.Unauthorized
    HestiaFailureKind.Forbidden -> HestiaBudgetFailureKind.Forbidden
    HestiaFailureKind.Redirect -> HestiaBudgetFailureKind.Redirect
    HestiaFailureKind.Network -> HestiaBudgetFailureKind.Network
    HestiaFailureKind.InvalidResponse, HestiaFailureKind.CommandRefused ->
        HestiaBudgetFailureKind.InvalidResponse
    HestiaFailureKind.DeviceUnavailable -> HestiaBudgetFailureKind.Unavailable
})

private fun invalidTransactions(): Nothing =
    throw HestiaBudgetFailure(HestiaBudgetFailureKind.InvalidResponse)
