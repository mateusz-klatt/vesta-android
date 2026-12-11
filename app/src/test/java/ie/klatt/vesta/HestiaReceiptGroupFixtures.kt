package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.ReviewPermissions
import ie.klatt.vesta.ReceiptReviewFixtures.SecondId
import ie.klatt.vesta.ReceiptReviewFixtures.Session
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/** Synthetic Hestia receipt-group replies. */
internal object ReceiptGroupFixtures {
    const val GroupId = "00000000-0000-4000-8000-0000000000aa"
    const val EvidenceId = "00000000-0000-0000-0000-000000000003"
    const val Offered = """{"receipt_device_group_detail":true}"""
    const val Payment =
        """{"account_label":"Fixture bank •••• 1234","booking_date":"2030-04-06","amount":"-20.50","currency":"PLN"}"""
    val Reference = HestiaReceiptGroupReference(GroupId, 3, 2)

    fun groupRef(members: Int = 2, version: Int = 3, id: String = GroupId): JsonElement = ReceiptReviewFixtures.json(
        """{"group_id":"$id","group_status":"confirmed","group_version":$version,"member_count":$members,
            "fee_amount":null,"evidence_receipt_id":null}""",
    )

    fun member(id: String, shop: String? = "Fixture shop", amount: String = "14.50", kind: String = "purchase", currency: String = "PLN") =
        """{"receipt_id":"$id","raw_shop_name":${shop?.let { "\"$it\"" }},"display_shop_name":null,
            "receipt_date":"2030-04-04","due_date":null,"total_amount":"$amount","currency":"$currency",
            "receipt_kind":"$kind","document_kind":"receipt"}"""

    val Members = listOf(member(FirstId), member(SecondId, shop = null, amount = "6.00"))

    fun detail(
        members: List<String> = Members,
        evidence: String? = null,
        payment: String? = Payment,
        group: Any = groupRef(members.size),
    ) = HestiaResponse(
        200,
        """{"group":$group,"members":$members,"evidence":$evidence${payment?.let { ""","linked_transaction":$it""" }.orEmpty()}}""",
    )

    fun grouped(id: String = FirstId, status: String = "confirmed", members: Int = 2) =
        receiptJson(id, status = status, extra = mapOf("linked" to JsonPrimitive(true), "link_group" to groupRef(members)))

    fun page(vararg receipts: JsonObject, next: String? = null) =
        HestiaResponse(200, """{"receipts":${receipts.toList()},"next_cursor":${next?.let { "\"$it\"" }}}""")

    /** Live access whose owner may also read the budget, and so a linked payment. */
    fun access(available: () -> Boolean, generation: () -> Long, budget: () -> Boolean): () -> HestiaPairedDeviceAccess? {
        val issued = ReviewPermissions + "budget.receipts.match" + "budget.view"
        val exchange = JsonObject(
            ReceiptReviewFixtures.exchange() + mapOf(
                "scope" to JsonPrimitive("device"),
                "issued_permissions" to JsonArray(issued.map(::JsonPrimitive)),
            ),
        )
        val credential = requireNotNull(HestiaDeviceCredential.fromExchange(Session, exchange))
        fun authorization(view: Boolean) = HestiaDeviceAuthorization.decode(
            Session,
            ReceiptReviewFixtures.json(
                """{"user":"${Session.user}","own_budget":{"can_view":$view,"can_use_receipts":true,
                    "permissions":[${issued.joinToString { "\"$it\"" }}]},"delegated_receipts":null}""",
            ) as JsonObject,
            budgetReadAdvertised = true,
        )
        return { if (available()) HestiaPairedDeviceAccess(credential, authorization(budget()), generation()) else null }
    }

    /** Hestia's routes. Confirmed-receipt lists and group reads answer from the settable replies. */
    class Routes(
        private val queue: JsonObject = grouped(status = "needs_review"),
        var features: HestiaResponse = HestiaResponse(200, Offered),
    ) : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()
        var detail: HestiaResponse = ReceiptGroupFixtures.detail()
        var pages = mutableListOf(page(grouped(), grouped(SecondId)))
        /** Holds the next group list or group read until completed. */
        var gate: CompletableDeferred<Unit>? = null

        val groupRequests get() = requests.filter { it.contractVersion == HestiaReceiptGroupContract || it.listsGroups }

        private val HestiaRequest.listsGroups get() = body.orEmpty().contains("\"linked\":true")

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when {
                request.path == ReceiptReviewFixtures.FeaturesPath ->
                    if (request.contractVersion == HestiaReceiptGroupContract) features else HestiaResponse(404)
                request.path == HestiaReceiptGroupDetailPath -> detail.also { gate?.await() }
                request.path == ReceiptReviewFixtures.DetailPath -> ReceiptReviewFixtures.detailReply(queue, emptyList())
                request.listsGroups -> pages.removeAt(0).also { gate?.await() }
                else -> page(queue)
            }
        }
    }

    /** [routes] behind the production transport, which decides which error bodies the app gets to read. */
    fun overHttp(routes: Routes): HestiaTransport = HttpsHestiaTransport(
        HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val sent = HestiaRequest(
                ReceiptReviewFixtures.Origin,
                request.method,
                request.url.encodedPath,
                request.header("Authorization")?.removePrefix("Bearer "),
                request.body?.let { body -> Buffer().also(body::writeTo).readUtf8() },
                contractVersion = request.header("X-Hestia-Contract-Version"),
            )
            val reply = runBlocking { routes.execute(sent) }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(reply.status).message("Synthetic response")
                .body(reply.body.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )
}
