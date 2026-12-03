package ie.klatt.vesta

import java.net.HttpURLConnection
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class HestiaReceiptTextSource(val wireValue: String) {
    Paste("paste"), LocalOcr("local_ocr"),
}

internal enum class HestiaReceiptKind(val wireValue: String) {
    Purchase("purchase"), Refund("refund"),
}

internal enum class HestiaReceiptPayment(val wireValue: String) {
    Card("card"), Blik("blik"), Cash("cash"), Mixed("mixed"), Unknown("unknown"),
}

internal enum class HestiaReceiptLineKind(val wireValue: String) {
    Item("item"), Deposit("deposit"), BasketDiscount("basket_discount"), Other("other"),
}

internal class HestiaReceiptLineEdit(
    val kind: HestiaReceiptLineKind,
    val name: String,
    val quantity: String,
    val gross: String,
    val discount: String,
    val net: String,
    val ptu: String? = null,
    val unit: String? = null,
    val unitPrice: String? = null,
) {
    init {
        require(listOfNotNull(quantity, gross, discount, net, unitPrice).all(String::isReceiptDecimal)) {
            "Invalid receipt line amount"
        }
        require(ptu == null || ptu in PtuCodes) { "Invalid receipt tax code" }
    }

    internal fun encode(): JsonObject = buildJsonObject {
        put("line_kind", kind.wireValue)
        put("raw_name", PANRedactor.redact(name))
        put("quantity", quantity)
        put("gross_line_total", gross)
        put("discount_amount", discount)
        put("net_line_total", net)
        put("ptu_code", ptu)
        put("raw_unit", unit?.let(PANRedactor::redact))
        put("unit_price_raw", unitPrice)
    }

    private companion object {
        val PtuCodes = setOf("A", "B", "C", "D", "E", "F", "G")
    }
}

internal class HestiaReceiptConfirmation(
    val kind: HestiaReceiptKind,
    val date: LocalDate,
    val totalAmount: String,
    val currency: String,
    val payment: HestiaReceiptPayment,
    val time: LocalTime? = null,
    // Null leaves the parsed field unchanged. An empty value clears it.
    shopName: String? = null,
    val taxNumber: String? = null,
    val lines: List<HestiaReceiptLineEdit>? = null,
) {
    val shopName: String? = shopName?.let {
        require(!ShopControls.containsMatchIn(it)) { "Invalid receipt shop name" }
        val normalized = Normalizer.normalize(it, Normalizer.Form.NFC).replace(ShopWhitespace, " ").trim()
        PANRedactor.redact(normalized).also { name ->
            require(name.codePointCount(0, name.length) <= MaxShopNameCodePoints) { "Receipt shop name is too long" }
        }
    }

    init {
        require(date.year in 1..9999 && totalAmount.isReceiptDecimal() && Currency.matches(currency)) {
            "Invalid receipt confirmation fields"
        }
        require(taxNumber == null || TaxNumber.matches(taxNumber)) { "Invalid receipt tax number" }
    }

    private companion object {
        const val MaxShopNameCodePoints = 128
        val ShopWhitespace = Regex("[\\p{javaWhitespace}\\p{Z}\\u0085]+")
        val ShopControls = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F\\p{Cf}\\p{Cs}]")
        val Currency = Regex("[A-Z]{3}")
        val TaxNumber = Regex("(?:[0-9]{10})?")
    }
}

internal class HestiaReceiptDraft internal constructor(
    val id: String,
    val version: Int,
    val detail: JsonObject,
    internal val binding: Any,
)

internal enum class HestiaReceiptWriteCode { ReceiptNotFound }

internal class HestiaReceiptWriteFailure(
    val status: Int,
    val code: HestiaReceiptWriteCode? = null,
) : Exception("Hestia receipt request failed (HTTP $status)") {
    val draftMissing: Boolean get() = status == HttpURLConnection.HTTP_NOT_FOUND && code == HestiaReceiptWriteCode.ReceiptNotFound
}

/** A write flow bound to one live installation session and one scoped receipt credential. */
internal class HestiaReceiptSubmissionApi(
    private val authorization: HestiaDeviceAuthorization,
    private val credential: HestiaDeviceCredential,
    private val isCurrent: () -> Boolean,
    private val transport: HestiaTransport = HttpsHestiaTransport(),
) {
    private val binding = Any()

    suspend fun parseText(text: String, source: HestiaReceiptTextSource): HestiaReceiptDraft {
        require(text.length <= MaxTextBytes && text.encodeToByteArray().size <= MaxTextBytes) {
            "Receipt text exceeds the byte limit"
        }
        val normalized = text.lineSequence().joinToString("\n") { it.trim() }.trim()
        val prepared = PANRedactor.redact(normalized)
        require(prepared.isNotEmpty() && prepared.count { it == '\n' } < MaxLines &&
            prepared.encodeToByteArray().size <= MaxTextBytes) { "Invalid receipt text" }
        val body = buildJsonObject {
            put("text", prepared)
            put("source_kind", source.wireValue)
        }
        val response = write("parse-text", body, MaxParseBodyBytes)
        val id = response.receiptId()
        val version = response.receiptVersion()
        val detail = response["draft"] as? JsonObject ?: invalidReceiptReply()
        if (detail.receiptId() != id || detail.receiptVersion() != version || detail["status"] != JsonPrimitive("draft")) {
            invalidReceiptReply()
        }
        return HestiaReceiptDraft(id, version, detail, binding)
    }

    suspend fun confirm(draft: HestiaReceiptDraft, fields: HestiaReceiptConfirmation): JsonObject {
        require(draft.binding === binding) { "Draft belongs to another submission flow" }
        val lines = fields.lines
        require(lines == null || lines.size <= MaxLineItems) { "Too many receipt lines" }
        val body = buildJsonObject {
            put("receipt_id", draft.id)
            put("expected_version", draft.version)
            put("receipt_kind", fields.kind.wireValue)
            put("receipt_date", fields.date.toString())
            put("receipt_time", fields.time?.format(ReceiptTime))
            put("total_amount", fields.totalAmount)
            put("currency", fields.currency)
            put("payment_method", fields.payment.wireValue)
            put("link", JsonNull)
            fields.shopName?.let { put("raw_shop_name", it) }
            fields.taxNumber?.let { put("raw_nip", it) }
            lines?.let { put("lines", JsonArray(it.map(HestiaReceiptLineEdit::encode))) }
        }
        val response = write("confirm", body, MaxConfirmBodyBytes)
        val receipt = response["receipt"] as? JsonObject ?: invalidReceiptReply()
        if (response["ok"] != JsonPrimitive(true) || receipt.receiptId() != draft.id ||
            receipt.receiptVersion() <= draft.version || receipt["status"] != JsonPrimitive("confirmed")) {
            invalidReceiptReply()
        }
        return receipt
    }

    suspend fun discardDraft(draft: HestiaReceiptDraft) {
        require(draft.binding === binding) { "Draft belongs to another submission flow" }
        val body = buildJsonObject {
            put("receipt_id", draft.id)
            put("expected_version", draft.version)
        }
        val response = write("delete", body, MaxDeleteBodyBytes)
        if (response["ok"] != JsonPrimitive(true) || response["deleted"] != JsonPrimitive(true)) invalidReceiptReply()
    }

    private suspend fun write(operation: String, body: JsonObject, maxBytes: Int): JsonObject {
        requireCurrent()
        if (ReceiptAdd !in authorization.receiptGrants(credential)) throw HestiaFailure(HestiaFailureKind.Forbidden)
        val payload = body.toString()
        require(payload.encodeToByteArray().size <= maxBytes) { "Receipt request exceeds the byte limit" }
        val response = try {
            transport.execute(
                HestiaRequest(credential.origin, "POST", "/api/budget/receipts/$operation", credential.token, payload),
            )
        } catch (failure: HestiaFailure) {
            requireCurrent()
            throw failure
        }
        requireCurrent()
        // Confirm uses the server's receipt ID and expected version. A 409 may
        // mean an earlier attempt succeeded or the draft changed elsewhere.
        if (response.status != HttpURLConnection.HTTP_OK) {
            val code = if (operation == "delete") response.readDeletionCode() else null
            throw HestiaReceiptWriteFailure(response.status, code)
        }
        return response.json()
    }

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw CancellationException("Hestia receipt authorization changed")
    }

    companion object {
        private const val ReceiptAdd = "budget.receipts.add"
        private const val MaxTextBytes = 32 * 1024
        private const val MaxLines = 500
        private const val MaxLineItems = 300
        private const val MaxParseBodyBytes = 48 * 1024
        private const val MaxConfirmBodyBytes = 128 * 1024
        private const val MaxDeleteBodyBytes = 16 * 1024
        private const val MaxDeleteErrorBytes = 4 * 1024
        private val ReceiptTime = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
        private val ReceiptId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        private fun JsonObject.receiptId(): String = (get("receipt_id") as? JsonPrimitive)
            ?.takeIf { it.isString && ReceiptId.matches(it.content) }?.content ?: invalidReceiptReply()

        private fun JsonObject.receiptVersion(): Int = (get("version") as? JsonPrimitive)
            ?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 } ?: invalidReceiptReply()

        private fun HestiaResponse.readDeletionCode(): HestiaReceiptWriteCode? {
            if (status != HttpURLConnection.HTTP_NOT_FOUND || body.length !in 1..MaxDeleteErrorBytes ||
                body.encodeToByteArray().size > MaxDeleteErrorBytes) return null
            val error = try {
                Json.parseToJsonElement(body) as? JsonObject ?: return null
            } catch (_: SerializationException) {
                return null
            }
            return HestiaReceiptWriteCode.ReceiptNotFound.takeIf {
                error["ok"] == JsonPrimitive(false) && error["error"] == JsonPrimitive("budget_receipt_not_found")
            }
        }

        private fun invalidReceiptReply(): Nothing = throw HestiaFailure(HestiaFailureKind.InvalidResponse)
    }
}

private val ReceiptDecimal = Regex("-?[0-9]{1,9}(?:\\.[0-9]{1,4})?")
internal fun String.isReceiptDecimal(): Boolean = ReceiptDecimal.matches(this)
