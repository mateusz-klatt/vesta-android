package ie.klatt.vesta

import java.math.BigDecimal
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
import kotlinx.serialization.json.JsonElement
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
    Card("card"), Blik("blik"), Cash("cash"), Mixed("mixed"), Unknown("unknown");

    /** Hestia rejects a bank-transaction link on a cash or mixed payment. */
    val canLink: Boolean get() = this != Cash && this != Mixed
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
        receiptShopNameForConfirm(it).also { name ->
            require(name.codePointCount(0, name.length) <= MaxShopNameCodePoints) { "Receipt shop name is too long" }
        }
    }

    init {
        require(date.year in 1..9999 && totalAmount.isReceiptDecimal() && Currency.matches(currency)) {
            "Invalid receipt confirmation fields"
        }
        require(taxNumber == null || TaxNumber.matches(taxNumber)) { "Invalid receipt tax number" }
    }

    /** The confirm body for one stored receipt version. A null [link] saves the receipt without one. */
    internal fun encode(receiptId: String, expectedVersion: Int, link: HestiaReceiptCandidate?): JsonObject =
        encode(receiptId, expectedVersion, link?.encode())

    /** The confirm body with an encoded [link], a candidate's or a picked transaction's. */
    internal fun encode(receiptId: String, expectedVersion: Int, link: JsonObject?): JsonObject =
        buildJsonObject {
            put("receipt_id", receiptId)
            put("expected_version", expectedVersion)
            put("receipt_kind", kind.wireValue)
            put("receipt_date", date.toString())
            put("receipt_time", time?.format(ReceiptTime))
            put("total_amount", totalAmount)
            put("currency", currency)
            put("payment_method", payment.wireValue)
            put("link", link ?: JsonNull)
            shopName?.let { put("raw_shop_name", it) }
            taxNumber?.let { put("raw_nip", it) }
            lines?.let { put("lines", JsonArray(it.map(HestiaReceiptLineEdit::encode))) }
        }

    private companion object {
        val Currency = Regex("[A-Z]{3}")
        val TaxNumber = Regex("(?:[0-9]{10})?")
    }
}

private val ReceiptTime: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private const val MaxShopNameCodePoints = 128
private val ShopControls = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F\\p{Cf}\\p{Cs}]")
private val ShopWhitespace = Regex("[\\p{javaWhitespace}\\p{Z}\\u0085]+")
private val ShopKeptCategories = setOf(
    Character.UPPERCASE_LETTER.toInt(),
    Character.LOWERCASE_LETTER.toInt(),
    Character.TITLECASE_LETTER.toInt(),
    Character.MODIFIER_LETTER.toInt(),
    Character.OTHER_LETTER.toInt(),
    Character.CONNECTOR_PUNCTUATION.toInt(),
    Character.DASH_PUNCTUATION.toInt(),
    Character.START_PUNCTUATION.toInt(),
    Character.END_PUNCTUATION.toInt(),
    Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
    Character.FINAL_QUOTE_PUNCTUATION.toInt(),
    Character.OTHER_PUNCTUATION.toInt(),
    Character.MATH_SYMBOL.toInt(),
    Character.CURRENCY_SYMBOL.toInt(),
    Character.MODIFIER_SYMBOL.toInt(),
    Character.OTHER_SYMBOL.toInt(),
)

/** The shop name as confirm sends it and as Hestia binds candidate tokens to it: NFC, collapsed whitespace, redacted. */
internal fun receiptShopNameForConfirm(raw: String): String =
    PANRedactor.redact(Normalizer.normalize(raw, Normalizer.Form.NFC).replace(ShopWhitespace, " ").trim())

/** Matches Hestia's `_normalize_receipt_text` for a single-line shop name: NFKC, then [L, P, S, Nd -> ASCII, ' ']. */
private fun normalizeReceiptShopCharacters(raw: String): String {
    val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
    val kept = buildString(nfkc.length) {
        nfkc.codePoints().forEach { point ->
            when {
                point == ' '.code || point in '0'.code..'9'.code -> appendCodePoint(point)
                Character.getType(point) in ShopKeptCategories -> appendCodePoint(point)
                point >= 128 && Character.getType(point) == Character.DECIMAL_DIGIT_NUMBER.toInt() -> {
                    val digit = Character.getNumericValue(point)
                    if (digit in 0..9) append('0' + digit)
                }
            }
        }
    }
    return kept.replace(ShopWhitespace, " ").trim()
}

/** A typed shop name that Hestia accepts: NFKC-filtered like `_clean_text`, redacted, and shortened to 128 code points. */
internal fun receiptShopNameFromInput(typed: String): String {
    var name = typed.replace(ShopControls, "")
    // A cut, expansion, or character drop can reveal text that looks like a card number, and redacting that can make the
    // name longer again. What is returned stays the same when confirm redacts it once more.
    while (true) {
        val redacted = normalizeReceiptShopCharacters(receiptShopNameForConfirm(name))
        val length = minOf(MaxShopNameCodePoints, redacted.codePointCount(0, redacted.length))
        val next = normalizeReceiptShopCharacters(
            receiptShopNameForConfirm(redacted.substring(0, redacted.offsetByCodePoints(0, length))),
        )
        if (next == name) return name
        name = next
    }
}

/** A bank transaction Hestia offered for linking. Its token is bound to the parsed shop name and NIP. */
internal class HestiaReceiptCandidate internal constructor(
    val accountId: String,
    val entryReference: String,
    private val candidateToken: String,
    val amount: BigDecimal,
    val currency: String,
    val date: LocalDate?,
    val merchantTokenHit: Boolean,
    val knownStrength: Boolean,
    /** The booking date, falling back to the transaction date, as receipt review shows it. */
    val bookingDate: LocalDate?,
    /** Whether Hestia said the transaction is a debit or a credit. */
    val hasDirection: Boolean,
    /** Hestia's match strength, or null when absent or unknown. */
    val strength: String?,
    /** Hestia's FX evidence for a cross-currency transaction, from contract 0.70.0. */
    val fx: HestiaReceiptCandidateFx?,
    /** Whether Hestia offered this as a round-up or a similar amount rather than an exact match. */
    val hasMatchRule: Boolean,
    /** Whether Hestia offered this as a weak similar-amount guess, from contract 0.75.0. */
    val isSimilarAmount: Boolean = false,
    /** Hestia's masked account suffix such as "•• 1234", from contract 0.82.0; null when absent or malformed. */
    val accountLabel: String? = null,
    /** Masked counterparty name from the bank, from contract 0.114.0; null when absent or malformed. */
    val counterparty: String? = null,
    /** Masked payment title from the bank, from contract 0.114.0; null when absent or malformed. */
    val title: String? = null,
) {
    /** Hestia refuses to link a transaction whose FX evidence conflicts, as its web review does. */
    val isLinkable: Boolean get() = fx?.conflicting != true

    internal fun encode(): JsonObject = buildJsonObject {
        put("account_id", accountId)
        put("candidate_token", candidateToken)
        put("entry_reference", entryReference)
    }

    internal companion object {
        // Hestia's own MAX_CANDIDATES for a parse preview.
        private const val MaxCount = 100
        private const val MaxAccountId = 128
        private const val MaxToken = 4096
        // Hestia offers the SHA-256 of the provider reference and accepts nothing else back.
        private val EntryReference = Regex("[0-9a-f]{64}")
        // Hestia refuses a token with a line break; no control character belongs in one.
        // Hestia issues and accepts only unpadded base64url candidate tokens.
        private val TokenAlphabet = Regex("[A-Za-z0-9_-]+")
        private val Amount = Regex("[+\\-\u2212]?[0-9]{1,15}(?:\\.[0-9]{1,4})?")
        private val Currency = Regex("[A-Z]{3}")
        private val Directions = setOf("DBIT", "CRDT")
        private const val SimilarAmountRule = "similar_amount"
        // Hestia only ever sends a masked four-digit suffix; anything else is treated as absent.
        private val AccountLabel = Regex("\u2022\u2022 [0-9]{4}")
        private val Strengths = setOf("id", "nip", "distinctive", "generic", "none", "medium", "strong", "weak", "ambiguous")
        private const val TransactionDate = "transaction_date"
        private const val BookingDate = "booking_date"
        private val DateFields = listOf(TransactionDate, BookingDate, "value_date")

        /** Unknown fields are ignored; a candidate missing or malforming a field Vesta needs is dropped. */
        fun decodeAll(reply: JsonObject): List<HestiaReceiptCandidate> = (reply["candidates"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::decode) }
            .distinctBy { it.accountId to it.entryReference }
            .take(MaxCount)

        private fun decode(item: JsonObject): HestiaReceiptCandidate? {
            val accountId = item.boundedText("account_id", MaxAccountId) ?: return null
            val entryReference = item.stringField("entry_reference")?.takeIf(EntryReference::matches) ?: return null
            val token = item.boundedText("candidate_token", MaxToken)?.takeIf(TokenAlphabet::matches) ?: return null
            val amount = item.stringField("amount")?.takeIf(Amount::matches) ?: return null
            val currency = item.stringField("currency")?.takeIf(Currency::matches) ?: return null
            val merchantHit = item["merchant_token_hit"].jsonBoolean() ?: return null
            // Each date is optional, but one that is present must be a calendar date.
            val dates = DateFields.associateWith { item[it]?.takeUnless { value -> value == JsonNull } }
                .mapValues { (_, value) -> value?.let { (it as? JsonPrimitive)?.calendarDate() ?: return null } }
            val signed = amount.replace('\u2212', '-').toBigDecimal()
            // Without a known direction the sign means nothing, so it is not shown.
            val hasDirection = item.stringField("credit_debit_indicator") in Directions
            val shown = if (hasDirection) signed else signed.abs()
            // Malformed FX evidence drops the candidate. Conflicting evidence is shown but never linked.
            val fx = item["fx"]?.takeUnless { it == JsonNull }?.let { HestiaReceiptCandidateFx.decode(it) ?: return null }
            val strength = item["match_strength"]
            val knownStrength = strength == null || strength == JsonNull || item.stringField("match_strength") in Strengths
            return HestiaReceiptCandidate(
                accountId, entryReference, token, shown, currency, dates.values.firstNotNullOfOrNull { it },
                merchantHit, knownStrength,
                bookingDate = dates[BookingDate] ?: dates[TransactionDate],
                hasDirection = hasDirection,
                strength = item.stringField("match_strength")?.takeIf { it in Strengths },
                fx = fx,
                hasMatchRule = item["match_rule"].let { it != null && it != JsonNull },
                isSimilarAmount = item.stringField("match_rule") == SimilarAmountRule,
                accountLabel = item.stringField("account_label")?.takeIf(AccountLabel::matches),
                counterparty = item.stringField("counterparty"),
                title = item.stringField("title"),
            )
        }

        private fun JsonPrimitive.calendarDate(): LocalDate? =
            takeIf { it.isString }?.let { runCatching { LocalDate.parse(it.content) }.getOrNull() }

        private fun JsonObject.boundedText(name: String, max: Int): String? =
            stringField(name)?.takeIf { it.isNotEmpty() && it.length <= max }

        private fun JsonObject.stringField(name: String): String? =
            (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/** A candidate's FX evidence. Hestia refuses to link a candidate whose evidence is [conflicting]. */
internal data class HestiaReceiptCandidateFx(
    val breakdown: HestiaReceiptInboxFx,
    val conflicting: Boolean,
    val knownSource: Boolean,
) {
    internal companion object {
        private val Sources = setOf("bank_original", "bank_remittance", "receipt_charged", "nbp")
        private val StatedSources = setOf("bank_original", "bank_remittance", "receipt_charged")
        private val CurrencyCode = Regex("[A-Z]{3}")

        // The nullable parts are required keys too: each is null or a complete object.
        private val Parts: Map<String, (JsonObject) -> Boolean> = mapOf(
            "quote" to ::validQuote,
            "stated_rate" to ::validStatedRate,
            "explicit_fee" to ::validFee,
        )

        /** Null when any field Hestia requires is missing or malformed, which drops the candidate. */
        fun decode(value: JsonElement): HestiaReceiptCandidateFx? {
            val fx = value as? JsonObject ?: return null
            val conflicting = fx["conflicting"].jsonBoolean() ?: return null
            val source = fx.text("source") ?: return null
            val partsValid = Parts.all { (key, valid) -> fx[key] == JsonNull || (fx[key] as? JsonObject)?.let(valid) == true }
            if (!fx.isDecimal("implied_rate") || !partsValid) return null
            val breakdown = fx.receiptFx() ?: return null
            return HestiaReceiptCandidateFx(breakdown, conflicting, source in Sources)
        }

        private fun validQuote(quote: JsonObject): Boolean =
            quote.isDecimal("rate") && quote.isCurrency("unit_currency") && quote.isDate("publication_date") &&
                quote.text("table_number") != null && quote.isDecimal("estimated_amount") && quote.isDecimal("difference")

        private fun validStatedRate(rate: JsonObject): Boolean =
            rate.text("source") in StatedSources && rate.isDecimal("rate") &&
                rate.isCurrency("unit_currency") && rate.isCurrency("counter_currency")

        private fun validFee(fee: JsonObject): Boolean = fee.isDecimal("amount") && fee.isCurrency("currency")

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.isDecimal(key: String): Boolean = text(key)?.toBigDecimalOrNull() != null

        private fun JsonObject.isCurrency(key: String): Boolean = text(key)?.let(CurrencyCode::matches) == true

        private fun JsonObject.isDate(key: String): Boolean =
            text(key)?.let { runCatching { LocalDate.parse(it) }.isSuccess } == true
    }
}

internal class HestiaReceiptDraft internal constructor(
    val id: String,
    val version: Int,
    val detail: JsonObject,
    internal val binding: Any,
    /** Whether the live grants allowed matching when the draft was read. Without it, no candidates are kept. */
    val canMatch: Boolean,
    val candidates: List<HestiaReceiptCandidate>,
)

internal data class HestiaReceiptAccount(
    val origin: HestiaOrigin,
    val actor: String,
    val ownerKey: String,
)

/**
 * A draft that nobody wants any more: what Hestia needs to delete it, and for whom it was read. It can outlive the
 * receipt's screens, so nothing of its contents is kept.
 */
internal data class HestiaDiscardedReceiptDraft(
    val id: String,
    val version: Int,
    val origin: HestiaOrigin,
    val actor: String,
    val ownerKey: String,
) {
    val account: HestiaReceiptAccount get() = HestiaReceiptAccount(origin, actor, ownerKey)
}

internal enum class HestiaReceiptWriteCode(val status: Int, val wireValue: String) {
    /** The draft expired or was deleted. */
    ReceiptNotFound(HttpURLConnection.HTTP_NOT_FOUND, "budget_receipt_not_found"),

    /** The server owner has turned receipts, or the whole budget module, off. Hestia did nothing with the request. */
    ReceiptsDisabled(HttpURLConnection.HTTP_NOT_FOUND, "budget_receipts_disabled"),
    BudgetDisabled(HttpURLConnection.HTTP_NOT_FOUND, "budget_disabled"),

    /** Another receipt holds the transaction. Hestia rolled the confirmation back. */
    LinkTaken(HttpURLConnection.HTTP_CONFLICT, "budget_receipt_tx_already_linked"),

    /** The transaction or its evidence changed since the preview. Hestia rolled the confirmation back. */
    LinkStale(HttpURLConnection.HTTP_CONFLICT, "budget_receipt_stale_source"),

    /** Hestia's general refusal. It is also the answer when the receipt date is too far from the linked transaction. */
    InvalidRequest(HttpURLConnection.HTTP_BAD_REQUEST, "budget_receipt_invalid_request"),

    /** Hestia no longer accepts this device credential; only pairing again can restore access. */
    DeviceTokenExpired(HttpURLConnection.HTTP_UNAUTHORIZED, "device_token_expired"),
    DeviceTokenRevoked(HttpURLConnection.HTTP_UNAUTHORIZED, "device_token_revoked"),
    DeviceTokenInvalid(HttpURLConnection.HTTP_UNAUTHORIZED, "device_token_invalid"),

    /** The account has reached its open receipt draft limit (e.g. 20 for a non-owner actor). */
    DraftQuota(HttpURLConnection.HTTP_ENTITY_TOO_LARGE, "budget_receipt_quota_exceeded"),
}

internal class HestiaReceiptWriteFailure(
    val status: Int,
    val code: HestiaReceiptWriteCode? = null,
) : Exception("Hestia receipt request failed (HTTP $status)") {
    val draftMissing: Boolean get() = code == HestiaReceiptWriteCode.ReceiptNotFound

    /** Nothing was saved, and nothing will be until the server owner turns receipts on. */
    val receiptsDisabled: Boolean get() =
        code == HestiaReceiptWriteCode.ReceiptsDisabled || code == HestiaReceiptWriteCode.BudgetDisabled

    /**
     * No other try can delete the draft either: it was changed elsewhere, or Hestia refuses the request. A 404 without
     * Hestia's own code may come from a proxy, so the draft can still be there.
     */
    val deleteIsFinal: Boolean get() = status in FinalDeleteAnswers

    /** The draft is still unsaved: only the requested link was refused. */
    val linkRejected: Boolean get() = code == HestiaReceiptWriteCode.LinkTaken || code == HestiaReceiptWriteCode.LinkStale

    /** The requested link may be the reason, but Hestia doesn't say so. Only read for a request that carried a link. */
    val linkSuspected: Boolean get() = code == HestiaReceiptWriteCode.InvalidRequest

    /** Like iOS ReceiptError.requiresPairing: only an explicit device-token denial, never a bare 401. */
    val requiresPairing: Boolean get() = code == HestiaReceiptWriteCode.DeviceTokenExpired ||
        code == HestiaReceiptWriteCode.DeviceTokenRevoked || code == HestiaReceiptWriteCode.DeviceTokenInvalid

    private companion object {
        val FinalDeleteAnswers = setOf(400, 409, 411, 413, 415)
    }
}

/** A write flow bound to one live installation session and one scoped receipt credential. */
internal class HestiaReceiptSubmissionApi(
    private val authorization: HestiaDeviceAuthorization,
    private val credential: HestiaDeviceCredential,
    private val isCurrent: () -> Boolean,
    private val transport: HestiaTransport = HttpsHestiaTransport(),
) {
    private val binding = Any()

    /**
     * Has Hestia read [text] into a draft.
     *
     * @param onUnclaimed gets a draft that Hestia made although this flow ended before the answer came.
     */
    suspend fun parseText(
        text: String,
        source: HestiaReceiptTextSource,
        onUnclaimed: (HestiaDiscardedReceiptDraft) -> Unit = {},
    ): HestiaReceiptDraft {
        val prepared = requireNotNull(preparedText(text)) { "Invalid receipt text" }
        val body = buildJsonObject {
            put("text", prepared)
            put("source_kind", source.wireValue)
        }
        val response = write("parse-text", body, MaxParseBodyBytes, QuotaCodes) { late ->
            val detail = late.draftDetail()
            onUnclaimed(discarded(detail.receiptId(), detail.receiptVersion()))
        }
        val detail = response.draftDetail()
        val canMatch = ReceiptMatch in authorization.receiptGrants(credential)
        val candidates = if (canMatch) HestiaReceiptCandidate.decodeAll(response) else emptyList()
        return HestiaReceiptDraft(detail.receiptId(), detail.receiptVersion(), detail, binding, canMatch, candidates)
    }

    /** Confirms the draft, linking [link] when given. It must be one of the draft's own candidates. */
    suspend fun confirm(
        draft: HestiaReceiptDraft,
        fields: HestiaReceiptConfirmation,
        link: HestiaReceiptCandidate? = null,
    ): JsonObject {
        require(draft.binding === binding) { "Draft belongs to another submission flow" }
        require(link == null || draft.candidates.any { it === link }) { "Candidate belongs to another draft" }
        require(link?.isLinkable != false) { "Conflicting FX evidence cannot be linked" }
        require(link == null || fields.payment.canLink) { "This payment method cannot be linked" }
        val lines = fields.lines
        require(lines == null || lines.size <= MaxLineItems) { "Too many receipt lines" }
        // Only a request that carried a link can be refused for it.
        val codes = if (link == null) DraftCodes else DraftCodes + LinkCodes
        val response = write("confirm", fields.encode(draft.id, draft.version, link), MaxConfirmBodyBytes, codes)
        val receipt = response["receipt"] as? JsonObject ?: invalidReceiptReply()
        if (response["ok"] != JsonPrimitive(true) || receipt.receiptId() != draft.id ||
            receipt.receiptVersion() <= draft.version || receipt["status"] != JsonPrimitive("confirmed")) {
            invalidReceiptReply()
        }
        return receipt
    }

    /** What it takes to delete [draft], now or in a later flow. */
    fun discarded(draft: HestiaReceiptDraft): HestiaDiscardedReceiptDraft {
        require(draft.binding === binding) { "Draft belongs to another submission flow" }
        return discarded(draft.id, draft.version)
    }

    private fun discarded(id: String, version: Int) =
        HestiaDiscardedReceiptDraft(id, version, credential.origin, credential.actor, credential.ownerKey)

    val account: HestiaReceiptAccount get() = HestiaReceiptAccount(credential.origin, credential.actor, credential.ownerKey)

    /** Whether [account] matches the origin, actor and owner that this flow writes for. */
    fun owns(account: HestiaReceiptAccount): Boolean = this.account == account

    /** Whether [draft] was read for the account and the owner that this flow writes for. */
    fun owns(draft: HestiaDiscardedReceiptDraft): Boolean = owns(draft.account)

    /** @param onDeleted is called once Hestia deleted [draft], also when this flow ended before the answer came. */
    suspend fun discardDraft(draft: HestiaDiscardedReceiptDraft, onDeleted: () -> Unit = {}) {
        require(owns(draft)) { "Draft belongs to another account" }
        val body = buildJsonObject {
            put("receipt_id", draft.id)
            put("expected_version", draft.version)
        }
        val onReply = { reply: JsonObject ->
            if (reply["ok"] != JsonPrimitive(true) || reply["deleted"] != JsonPrimitive(true)) invalidReceiptReply()
            onDeleted()
        }
        onReply(write("delete", body, MaxDeleteBodyBytes, DraftCodes, onReply))
    }

    private suspend fun write(
        operation: String,
        body: JsonObject,
        maxBytes: Int,
        codes: Set<HestiaReceiptWriteCode> = emptySet(),
        onLateReply: (JsonObject) -> Unit = {},
    ): JsonObject {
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
        if (!isCurrent() && response.status == HttpURLConnection.HTTP_OK) {
            // Hestia did it, although nobody waits for the answer any more.
            try {
                onLateReply(response.json())
            } catch (_: HestiaFailure) {
                // Not an answer that says what Hestia did.
            }
        }
        requireCurrent()
        // Confirm uses the server's receipt ID and expected version. A 409 may
        // mean an earlier attempt succeeded or the draft changed elsewhere.
        if (response.status != HttpURLConnection.HTTP_OK) {
            throw HestiaReceiptWriteFailure(response.status, response.readErrorCode(codes + CommonCodes))
        }
        return response.json()
    }

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw CancellationException("Hestia receipt authorization changed")
    }

    companion object {
        /** The redacted text Hestia accepts, or null when it is empty or over the line or byte limit. */
        internal fun preparedText(text: String): String? {
            if (text.length > MaxTextBytes || text.encodeToByteArray().size > MaxTextBytes) return null
            val normalized = text.lineSequence().joinToString("\n") { it.trim() }.trim()
            val prepared = PANRedactor.redact(normalized)
            return prepared.takeIf {
                it.isNotEmpty() && it.count { char -> char == '\n' } < MaxLines && it.encodeToByteArray().size <= MaxTextBytes
            }
        }

        private const val ReceiptAdd = "budget.receipts.add"
        private const val ReceiptMatch = "budget.receipts.match"
        private const val MaxTextBytes = 32 * 1024
        private const val MaxLines = 500
        internal const val MaxLineItems = 300
        private const val MaxParseBodyBytes = 48 * 1024
        internal const val MaxConfirmBodyBytes = 128 * 1024
        private const val MaxDeleteBodyBytes = 16 * 1024
        private const val MaxErrorBytes = 4 * 1024
        /** A request for a stored draft can find it gone. */
        private val DraftCodes = setOf(HestiaReceiptWriteCode.ReceiptNotFound)

        /** Any receipt request can be refused with these. */
        private val CommonCodes = setOf(
            HestiaReceiptWriteCode.DeviceTokenExpired,
            HestiaReceiptWriteCode.DeviceTokenRevoked,
            HestiaReceiptWriteCode.DeviceTokenInvalid,
            HestiaReceiptWriteCode.ReceiptsDisabled,
            HestiaReceiptWriteCode.BudgetDisabled,
        )
        private val QuotaCodes = setOf(HestiaReceiptWriteCode.DraftQuota)
        private val LinkCodes = setOf(
            HestiaReceiptWriteCode.LinkTaken,
            HestiaReceiptWriteCode.LinkStale,
            HestiaReceiptWriteCode.InvalidRequest,
        )
        private val ReceiptId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        /** The draft in a parse reply. Anything else, above all a saved receipt, must never be taken for one. */
        private fun JsonObject.draftDetail(): JsonObject {
            val detail = get("draft") as? JsonObject ?: invalidReceiptReply()
            if (detail.receiptId() != receiptId() || detail.receiptVersion() != receiptVersion() ||
                detail["status"] != JsonPrimitive("draft")) {
                invalidReceiptReply()
            }
            return detail
        }

        private fun JsonObject.receiptId(): String = (get("receipt_id") as? JsonPrimitive)
            ?.takeIf { it.isString && ReceiptId.matches(it.content) }?.content ?: invalidReceiptReply()

        private fun JsonObject.receiptVersion(): Int = (get("version") as? JsonPrimitive)
            ?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 } ?: invalidReceiptReply()

        private fun HestiaResponse.readErrorCode(codes: Set<HestiaReceiptWriteCode>): HestiaReceiptWriteCode? {
            val expected = codes.filter { it.status == status }
            if (expected.isEmpty() || body.length !in 1..MaxErrorBytes ||
                body.encodeToByteArray().size > MaxErrorBytes) return null
            val error = try {
                Json.parseToJsonElement(body) as? JsonObject ?: return null
            } catch (_: SerializationException) {
                return null
            }
            if (error["ok"] != JsonPrimitive(false)) return null
            return expected.firstOrNull { error["error"] == JsonPrimitive(it.wireValue) }
        }

        private fun invalidReceiptReply(): Nothing = throw HestiaFailure(HestiaFailureKind.InvalidResponse)
    }
}

private val ReceiptDecimal = Regex("-?[0-9]{1,9}(?:\\.[0-9]{1,4})?")
internal fun String.isReceiptDecimal(): Boolean = ReceiptDecimal.matches(this)

/** A JSON `true` or `false` literal; anything else, including lenient spellings such as `TRUE`, is `null`. */
internal fun JsonElement?.jsonBoolean(): Boolean? = when (this) {
    JsonPrimitive(true) -> true
    JsonPrimitive(false) -> false
    else -> null
}
