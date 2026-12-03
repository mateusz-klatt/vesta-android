package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The owner-scoped intersection of verified live permissions and the device's issued permissions. */
internal class HestiaReceiptInboxScope(
    internal val origin: HestiaOrigin,
    internal val deviceBearer: String,
    receiptGrants: Set<String>,
) {
    internal val canReview = receiptGrants.containsAll(ReceiptReviewPermissions)
    internal val canMatch = "budget.receipts.match" in receiptGrants
}

internal enum class HestiaReceiptInboxFilter { NeedsAction, Imported }

internal class HestiaReceiptInboxCursor internal constructor(
    internal val value: String,
    internal val filter: HestiaReceiptInboxFilter,
    internal val scope: HestiaReceiptInboxScope,
)

internal data class HestiaReceiptInboxPage(
    val receipts: List<HestiaReceiptInboxSummary>,
    val nextCursor: HestiaReceiptInboxCursor?,
    val filter: HestiaReceiptInboxFilter,
)

internal enum class HestiaReceiptInboxFailureKind {
    Unauthorized, DeviceExpired, DeviceRevoked, DeviceInvalid, Forbidden, NotFound, Disabled,
    RateLimited, Unavailable, UnsupportedContract, Redirect, Network, InvalidResponse,
}

internal class HestiaReceiptInboxFailure(val kind: HestiaReceiptInboxFailureKind) : Exception(kind.name)

internal class HestiaReceiptInboxApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun list(
        scope: HestiaReceiptInboxScope,
        cursor: HestiaReceiptInboxCursor? = null,
        firstPageFilter: HestiaReceiptInboxFilter = HestiaReceiptInboxFilter.NeedsAction,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxPage {
        requireCurrent(isCurrent)
        if (cursor != null && cursor.scope !== scope) throw CancellationException("Receipt review scope changed")
        val filter = cursor?.filter ?: firstPageFilter
        return try {
            listPage(scope, cursor, filter, isCurrent)
        } catch (failure: HestiaReceiptInboxFailure) {
            if (cursor != null || filter != HestiaReceiptInboxFilter.NeedsAction ||
                failure.kind != HestiaReceiptInboxFailureKind.UnsupportedContract
            ) {
                throw failure
            }
            listPage(scope, null, HestiaReceiptInboxFilter.Imported, isCurrent)
        }
    }

    suspend fun detail(
        scope: HestiaReceiptInboxScope,
        receiptId: String,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxDetail {
        requireCurrent(isCurrent)
        if (!ReceiptId.matches(receiptId)) invalidReceiptResponse()
        if (scope.canMatch) {
            try {
                return detail(scope, receiptId, FxContract, isCurrent)
            } catch (failure: HestiaReceiptInboxFailure) {
                if (failure.kind != HestiaReceiptInboxFailureKind.UnsupportedContract) throw failure
            }
        }
        return detail(scope, receiptId, LegacyContract, isCurrent)
    }

    private suspend fun listPage(
        scope: HestiaReceiptInboxScope,
        cursor: HestiaReceiptInboxCursor?,
        filter: HestiaReceiptInboxFilter,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxPage {
        val body = buildJsonObject {
            when (filter) {
                HestiaReceiptInboxFilter.NeedsAction -> put("statuses", JsonArray(NeedsActionStatuses.map(::JsonPrimitive)))
                HestiaReceiptInboxFilter.Imported -> put("status", "imported")
            }
            cursor?.let { put("cursor", it.value) }
        }
        val document = execute(
            scope,
            HestiaRequest(
                origin = scope.origin,
                method = "POST",
                path = ReceiptListPath,
                bearerToken = scope.deviceBearer,
                body = body.toString(),
                contractVersion = if (filter == HestiaReceiptInboxFilter.NeedsAction) MultiStatusContract else LegacyContract,
            ),
            isCurrent,
        )
        val rows = document["receipts"] as? JsonArray ?: invalidReceiptResponse()
        val receipts = rows.map { (it as? JsonObject)?.receiptSummary() ?: invalidReceiptResponse() }
            .filter { it.status != HestiaReceiptInboxStatus.Confirmed }
            .distinctBy { it.id }
        val next = when (val value = document["next_cursor"]) {
            JsonNull -> null
            is JsonPrimitive -> {
                if (!value.isString || value.content.length > MaxCursorLength) invalidReceiptResponse()
                value.content.takeIf { it.isNotEmpty() && it != cursor?.value }
            }
            else -> invalidReceiptResponse()
        }
        return HestiaReceiptInboxPage(receipts, next?.let { HestiaReceiptInboxCursor(it, filter, scope) }, filter)
    }

    private suspend fun detail(
        scope: HestiaReceiptInboxScope,
        receiptId: String,
        version: String,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxDetail {
        val document = execute(
            scope,
            HestiaRequest(
                origin = scope.origin,
                method = "GET",
                path = ReceiptDetailPath,
                bearerToken = scope.deviceBearer,
                query = mapOf("receipt_id" to receiptId),
                contractVersion = version,
            ),
            isCurrent,
        )
        val receipt = document["receipt"] as? JsonObject ?: invalidReceiptResponse()
        val summary = receipt.receiptSummary()
        if (summary.id != receiptId) invalidReceiptResponse()
        val fx = if (version == FxContract) (receipt["fx_link"] as? JsonObject)?.receiptFx() else null
        return HestiaReceiptInboxDetail(summary, fx)
    }

    private suspend fun execute(
        scope: HestiaReceiptInboxScope,
        request: HestiaRequest,
        isCurrent: () -> Boolean,
    ): JsonObject {
        requireCurrent(isCurrent)
        if (!scope.canReview) throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.Forbidden)
        if (!ExchangeDeviceBearer.matches(scope.deviceBearer)) {
            throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.DeviceInvalid)
        }
        return try {
            val response = transport.execute(request)
            requireCurrent(isCurrent)
            if (response.status != 200) throw response.inboxFailure()
            response.json()
        } catch (failure: HestiaFailure) {
            requireCurrent(isCurrent)
            val kind = when (failure.kind) {
                HestiaFailureKind.Unauthorized -> HestiaReceiptInboxFailureKind.Unauthorized
                HestiaFailureKind.Forbidden -> HestiaReceiptInboxFailureKind.Forbidden
                HestiaFailureKind.Redirect -> HestiaReceiptInboxFailureKind.Redirect
                HestiaFailureKind.Network -> HestiaReceiptInboxFailureKind.Network
                HestiaFailureKind.DeviceUnavailable -> HestiaReceiptInboxFailureKind.Unavailable
                HestiaFailureKind.InvalidResponse -> HestiaReceiptInboxFailureKind.InvalidResponse
            }
            throw HestiaReceiptInboxFailure(kind)
        }
    }
}

private const val ReceiptListPath = "/api/budget/receipts/list"
private const val ReceiptDetailPath = "/api/budget/receipts/detail"
private const val LegacyContract = "0.60.0"
private const val MultiStatusContract = "0.65.0"
private const val FxContract = "0.70.0"
private const val MaxCursorLength = 8_192
private val NeedsActionStatuses = listOf("imported", "needs_review", "draft")
private val ReceiptId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val ExchangeDeviceBearer = Regex("hdt1\\.[A-Za-z0-9_-]{43}")
private val CurrencyCode = Regex("[A-Z]{3}")
private val ReceiptReviewPermissions = setOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit")

private suspend fun requireCurrent(isCurrent: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    if (!isCurrent()) throw CancellationException("Receipt review scope changed")
}

private fun JsonObject.receiptSummary(): HestiaReceiptInboxSummary {
    val id = text("receipt_id")?.takeIf(ReceiptId::matches) ?: invalidReceiptResponse()
    val status = when (text("status") ?: invalidReceiptResponse()) {
        "imported" -> HestiaReceiptInboxStatus.Imported
        "needs_review" -> HestiaReceiptInboxStatus.NeedsReview
        "draft" -> HestiaReceiptInboxStatus.Draft
        "confirmed" -> HestiaReceiptInboxStatus.Confirmed
        else -> HestiaReceiptInboxStatus.Unknown
    }
    val gateway = text("gateway_status")
    val linkedTransaction = (this["linked_transaction"] as? JsonObject)?.let {
        HestiaReceiptInboxTransaction(it.text("booking_date"), it.text("amount"), it.text("currency"))
    }
    return HestiaReceiptInboxSummary(
        id = id,
        status = status,
        displayShopName = text("display_shop_name"),
        rawShopName = text("raw_shop_name"),
        chainKey = text("chain_key"),
        rawNip = text("raw_nip"),
        receiptDate = text("receipt_date"),
        dueDate = text("due_date"),
        totalAmount = text("total_amount"),
        currency = text("currency"),
        invoiceNumber = text("invoice_number"),
        gatewayStatus = HestiaReceiptInboxGatewayStatus.entries.firstOrNull { it.wireValue == gateway },
        hasDocument = (this["has_document"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull,
        payeeHost = text("payee_host"),
        linkedTransaction = linkedTransaction,
    )
}

private fun JsonObject.receiptFx(): HestiaReceiptInboxFx? {
    val receiptAmount = decimal("receipt_amount") ?: return null
    val receiptCurrency = currency("receipt_currency") ?: return null
    val bookedAmount = decimal("booked_amount") ?: return null
    val bookedCurrency = currency("booked_currency") ?: return null
    val quote = (this["quote"] as? JsonObject)?.receiptFxQuote()
    return HestiaReceiptInboxFx(receiptAmount, receiptCurrency, bookedAmount, bookedCurrency, quote)
}

private fun JsonObject.receiptFxQuote(): HestiaReceiptInboxFxQuote? {
    val rate = decimal("rate") ?: return null
    val unit = currency("unit_currency") ?: return null
    val date = text("publication_date") ?: return null
    return HestiaReceiptInboxFxQuote(rate, unit, date)
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.decimal(key: String): String? = text(key)?.takeIf { it.toBigDecimalOrNull() != null }

private fun JsonObject.currency(key: String): String? = text(key)?.takeIf(CurrencyCode::matches)

private fun HestiaResponse.inboxFailure(): HestiaReceiptInboxFailure {
    val code = receiptErrorCode(body)
    val kind = when (status) {
        400 -> if (code == "budget_receipt_contract_version_invalid") HestiaReceiptInboxFailureKind.UnsupportedContract
            else HestiaReceiptInboxFailureKind.InvalidResponse
        401 -> when (code) {
            "device_token_expired" -> HestiaReceiptInboxFailureKind.DeviceExpired
            "device_token_revoked" -> HestiaReceiptInboxFailureKind.DeviceRevoked
            "device_token_invalid" -> HestiaReceiptInboxFailureKind.DeviceInvalid
            else -> HestiaReceiptInboxFailureKind.Unauthorized
        }
        403 -> HestiaReceiptInboxFailureKind.Forbidden
        404 -> if (code == "budget_receipts_disabled" || code == "budget_disabled") HestiaReceiptInboxFailureKind.Disabled
            else HestiaReceiptInboxFailureKind.NotFound
        429 -> HestiaReceiptInboxFailureKind.RateLimited
        in 300..399 -> HestiaReceiptInboxFailureKind.Redirect
        in 500..599 -> HestiaReceiptInboxFailureKind.Unavailable
        else -> HestiaReceiptInboxFailureKind.InvalidResponse
    }
    return HestiaReceiptInboxFailure(kind)
}

private fun receiptErrorCode(body: String): String? {
    if (body.isEmpty()) return null
    val document = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return null
    return document.text("error") ?: (document["error"] as? JsonObject)?.text("code")
}

private fun invalidReceiptResponse(): Nothing =
    throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.InvalidResponse)
