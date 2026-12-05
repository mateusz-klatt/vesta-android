package ie.klatt.vesta

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Synthetic Hestia receipt-review replies shared by the review store and screen tests. */
internal object ReceiptReviewFixtures {
    class Routes(
        private val detail: HestiaResponse,
        private val confirm: MutableList<HestiaResponse> = mutableListOf(),
        private val confirmFailure: HestiaFailure? = null,
        private var detailFirst: HestiaResponse? = null,
        private val listed: JsonObject = receiptJson(),
        private val listFailure: HestiaResponse? = null,
        private val features: (String?) -> HestiaResponse = { HestiaResponse(404) },
        val search: MutableList<HestiaResponse> = mutableListOf(),
    ) : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when (request.path) {
                ListPath -> listFailure ?: HestiaResponse(200, """{"receipts":[$listed],"next_cursor":null}""")
                DetailPath -> detailFirst?.also { detailFirst = null } ?: detail
                FeaturesPath -> features(request.contractVersion)
                HestiaReceiptTransactionSearchPath -> search.removeAt(0)
                else -> {
                    confirmFailure?.let { throw it }
                    confirm.removeAt(0)
                }
            }
        }
    }

    val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    val Session = HestiaSession(Origin, "fixture-owner", "synthetic-installation-bearer")
    const val DeviceBearer = "fixture-device-token"
    const val FirstId = "00000000-0000-0000-0000-000000000001"
    const val SecondId = "00000000-0000-0000-0000-000000000002"
    const val ListPath = "/api/budget/receipts/list"
    const val DetailPath = "/api/budget/receipts/detail"
    const val ConfirmPath = "/api/budget/receipts/confirm"
    const val FeaturesPath = "/api/auth/features"
    val EntryA = "a".repeat(64)
    val EntryB = "b".repeat(64)
    val ReviewPermissions = setOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit")
    val Unsupported = HestiaResponse(400, """{"error":"budget_receipt_contract_version_invalid"}""")
    val Fx = json("""
        {"source":"bank_original","receipt_amount":"10.00","receipt_currency":"EUR","booked_amount":"43.12",
         "booked_currency":"PLN","implied_rate":"4.312","quote":null,"stated_rate":null,"explicit_fee":null,
         "conflicting":false}
    """.trimIndent()) as JsonObject
    val ConflictingFx = JsonObject(Fx + ("conflicting" to JsonPrimitive(true)))
    val UnknownSourceFx = JsonObject(Fx + ("source" to JsonPrimitive("future")))
    val Candidates = listOf(candidate(EntryA, "token-A_1", "id"), candidate(EntryB, "token-B_2", "generic"))
    val InvalidCandidates = listOf(
        candidate("A".repeat(64)),
        candidate(EntryA.dropLast(1) + "c", token = "token with space"),
        JsonObject(candidate(EntryA.dropLast(1) + "d") + ("merchant_token_hit" to JsonPrimitive("true"))),
        candidate(EntryA),
    )

    fun scope(canMatch: Boolean = true) = HestiaReceiptInboxScope(
        requireNotNull(HestiaDeviceCredential.fromExchange(Session, exchange())),
        if (canMatch) ReviewPermissions + "budget.receipts.match" else ReviewPermissions,
    )

    fun exchange() = buildJsonObject {
        put("token", DeviceBearer)
        put("token_id", "fixture-slot")
        put("owner", Session.user)
        put("actor", Session.user)
        put("owner_key", "a".repeat(43))
        put("scope", "receipts")
        put("expires_at", "2099-01-03T00:00:00Z")
        put("issued_permissions", JsonArray((ReviewPermissions + "budget.receipts.match").map(::JsonPrimitive)))
    }

    /** The live paired-device access, whose match grant follows [canMatch]. */
    fun access(available: () -> Boolean = { true }, canMatch: () -> Boolean): () -> HestiaPairedDeviceAccess? {
        val credential = requireNotNull(HestiaDeviceCredential.fromExchange(Session, exchange()))
        val withMatch = authorization(match = true)
        val withoutMatch = authorization(match = false)
        return {
            if (available()) HestiaPairedDeviceAccess(credential, if (canMatch()) withMatch else withoutMatch, 1) else null
        }
    }

    private fun authorization(match: Boolean): HestiaDeviceAuthorization {
        val permissions = (if (match) ReviewPermissions + "budget.receipts.match" else ReviewPermissions)
            .joinToString(",") { "\"$it\"" }
        return HestiaDeviceAuthorization.decode(
            Session,
            json("""
                {"user":"${Session.user}","own_budget":{"can_view":false,"can_use_receipts":true,
                 "permissions":[$permissions]},"delegated_receipts":null}
            """.trimIndent()) as JsonObject,
            budgetReadAdvertised = false,
        )
    }

    fun receiptJson(
        id: String = FirstId,
        status: String = "imported",
        version: Int = 3,
        extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject = JsonObject(buildJsonObject {
        put("receipt_id", id)
        put("status", status)
        put("version", version)
        put("receipt_kind", "purchase")
        put("receipt_date", "2030-04-04")
        put("receipt_time", "12:30")
        put("total_amount", "14.50")
        put("currency", "PLN")
        put("payment_method", "card")
        put("source_kind", "email")
        put("raw_shop_name", "Fixture shop")
        put("linked", false)
        put("linked_transaction", JsonNull)
        put("lines", JsonArray(listOf(buildJsonObject {
            put("line_kind", "item")
            put("raw_name", "Fixture item")
            put("quantity", "1")
            put("gross_line_total", "14.50")
            put("discount_amount", "0")
            put("net_line_total", "14.50")
            put("ptu_code", "A")
            put("raw_unit", JsonNull)
            put("unit_price_raw", JsonNull)
            put("line_no", 1)
        })))
    } + extra)

    fun candidate(
        entry: String,
        token: String = "token-${entry.first()}",
        strength: String = "generic",
        direction: String? = "DBIT",
        fx: JsonElement? = null,
        rule: String? = null,
        booking: String = "2030-04-05",
    ) = buildJsonObject {
        put("account_id", "fixture-account")
        put("entry_reference", entry)
        put("candidate_token", token)
        put("amount", "-14.50")
        put("currency", "PLN")
        direction?.let { put("credit_debit_indicator", it) }
        put("transaction_date", "2030-04-04")
        put("booking_date", booking)
        put("value_date", JsonNull)
        put("merchant_token_hit", true)
        put("match_strength", strength)
        put("date_distance", 0)
        fx?.let { put("fx", it) }
        rule?.let { put("match_rule", it) }
    }

    fun detailReply(receipt: JsonObject = receiptJson(), candidates: List<JsonObject> = Candidates) =
        HestiaResponse(200, buildJsonObject {
            put("receipt", receipt)
            put("candidates", JsonArray(candidates))
        }.toString())

    fun saved() = HestiaResponse(200, """{"ok":true,"receipt":${receiptJson(status = "confirmed", version = 4)}}""")

    fun json(source: String): JsonElement = Json.parseToJsonElement(source)
}
