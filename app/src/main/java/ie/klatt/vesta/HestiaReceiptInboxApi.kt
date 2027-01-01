package ie.klatt.vesta

import java.net.HttpURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** The owner-scoped intersection of verified live permissions and the device's issued permissions. */
internal class HestiaReceiptInboxScope(
    credential: HestiaDeviceCredential,
    receiptGrants: Set<String>,
    /** The login this access was granted under, so a cooldown it records is never another login's. */
    sessionId: Long = 0,
) {
    internal val origin = credential.origin
    internal val cooldownKey = HestiaReceiptEvidenceDetailCooldown.Key(
        credential.origin, credential.actor, credential.ownerKey, credential.tokenId, sessionId,
    )
    internal val deviceBearer = credential.token
    private val grants = receiptGrants.intersect(credential.issuedPermissions)
    internal val canReview = grants.containsAll(ReceiptReviewPermissions)
    internal val canMatch = "budget.receipts.match" in grants

    /** Like iOS, payment evidence is attached only on the owner's own ledger, with the match and edit grants. */
    internal val canAttachEvidence = canMatch && ReceiptEdit in grants && credential.owner == credential.actor
}

/** What Hestia's `/api/auth/features` advertised for the receipt review. */
internal data class HestiaReceiptInboxFeatures(
    /** The device transaction search on offer, or null when it offers none. */
    val transactionSearch: HestiaReceiptTransactionSearchContract? = null,
    /** Whether device evidence suggestions and Attach as evidence are on offer, from contract 0.74.0. */
    val evidence: Boolean = false,
)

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

    /** Hestia says the receipt no longer exists: `budget_receipt_not_found`. */
    ReceiptGone,

    /** The receipt changed since it was read: `budget_receipt_conflict`. */
    Conflict,

    /** An earlier confirm already saved the receipt: `already_submitted`. */
    AlreadySubmitted,

    /** Another receipt holds the chosen transaction. Hestia saved nothing. */
    LinkTaken,

    /** The chosen transaction or its evidence changed since the read. Hestia saved nothing. */
    LinkStale,

    /** Hestia refused the confirm request itself. */
    Rejected,

    /** Hestia refused a search cursor, as it does once the cursor expires: the search must start over. */
    CursorExpired,

    /** Hestia refused an evidence attachment with another conflict: the receipt must be read again. */
    EvidenceConflict,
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
                return detail(scope, receiptId, HestiaReceiptInboxContract.Fx, isCurrent)
            } catch (failure: HestiaReceiptInboxFailure) {
                if (failure.kind != HestiaReceiptInboxFailureKind.UnsupportedContract) throw failure
            }
        }
        return detail(scope, receiptId, HestiaReceiptInboxContract.Legacy, isCurrent)
    }

    /**
     * Confirms an imported receipt as its [detail] stored it, linking [link] when given.
     * The link must be one of the detail's own candidates and needs the live match grant.
     * Returns the saved receipt's summary.
     */
    suspend fun confirm(
        scope: HestiaReceiptInboxScope,
        detail: HestiaReceiptInboxDetail,
        fields: HestiaReceiptConfirmation,
        link: HestiaReceiptCandidate?,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxSummary {
        requireCurrent(isCurrent)
        require(link == null || (scope.canMatch && detail.candidates.any { it === link })) {
            "Candidate belongs to another receipt"
        }
        require(link?.isLinkable != false) { "Conflicting FX evidence cannot be linked" }
        val receipt = detail.summary
        val version = requireNotNull(receipt.version) { "Receipt has no stored version" }
        val body = confirmBody(fields, receipt.id, version, link?.encode())
        // Confirm always offers the current contract first, whichever contract the detail was read on.
        val document = try {
            confirm(scope, body, HestiaReceiptInboxContract.Fx.version, link != null, isCurrent)
        } catch (failure: HestiaReceiptInboxFailure) {
            if (failure.kind != HestiaReceiptInboxFailureKind.UnsupportedContract) throw failure
            // An older contract cannot consume a token issued for FX evidence.
            if (link?.fx != null) throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.LinkStale)
            confirm(scope, body, HestiaReceiptInboxContract.Legacy.version, link != null, isCurrent)
        }
        return savedSummary(document, receipt.id, version)
    }

    /**
     * Confirms an imported receipt as its [detail] stored it, linking a [transaction] the owner picked
     * from the transaction search. Like iOS, a manual link is sent on the search contract 0.71.0 only.
     */
    suspend fun confirm(
        scope: HestiaReceiptInboxScope,
        detail: HestiaReceiptInboxDetail,
        fields: HestiaReceiptConfirmation,
        transaction: HestiaReceiptSearchTransaction,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxSummary {
        requireCurrent(isCurrent)
        require(scope.canMatch && transaction.isLinkable && fields.payment.canLink) { "This transaction cannot be linked" }
        val receipt = detail.summary
        val version = requireNotNull(receipt.version) { "Receipt has no stored version" }
        val body = confirmBody(fields, receipt.id, version, transaction.encodeLink())
        val document = confirm(scope, body, HestiaReceiptTransactionSearchContract.Search.version, true, isCurrent)
        return savedSummary(document, receipt.id, version)
    }

    /**
     * Asks Hestia which device transaction search and evidence it offers, newest contract first, like
     * iOS. A failed or missing advertisement offers neither.
     */
    suspend fun features(
        scope: HestiaReceiptInboxScope,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxFeatures {
        val none = HestiaReceiptInboxFeatures()
        if (!scope.canReview || !scope.canMatch) return none
        for (probe in FeatureProbes) {
            val document = featureDocument(scope, probe.version, isCurrent) ?: return none
            // Hestia omits both flags for a contract it does not know. False is definitive.
            val search = document["receipt_device_transaction_search"]
            val evidence = document["receipt_device_evidence"]
            if (search == null && evidence == null) continue
            return HestiaReceiptInboxFeatures(
                transactionSearch = probe.search.takeIf { search == JsonPrimitive(true) },
                evidence = probe.evidence && evidence == JsonPrimitive(true),
            )
        }
        return none
    }

    /** What Hestia advertises for [version], or null when it cannot be read. */
    internal suspend fun featureDocument(
        scope: HestiaReceiptInboxScope,
        version: String,
        isCurrent: () -> Boolean,
    ): JsonObject? {
        requireCurrent(isCurrent)
        val response = try {
            transport.execute(HestiaRequest(scope.origin, "GET", FeaturesPath, contractVersion = version))
        } catch (_: HestiaFailure) {
            null
        }
        requireCurrent(isCurrent)
        return try {
            response?.json()
        } catch (_: HestiaFailure) {
            null
        }
    }

    /**
     * Reads the receipt for payment evidence, like iOS, so Hestia can name the one confirmed receipt this one
     * may be evidence for. Candidate bank texts are asked at 0.114.0 first; a Hestia that rejects that contract
     * falls back to account labels at 0.82.0, then 0.74.0, and only then does the caller's older chain continue.
     * A 429 never downgrades: it records Hestia's `Retry-After` in [cooldown] under the scope's own key as soon
     * as it arrives, on any attempt, even when the read is no longer current or was cancelled. With a [cooldown],
     * leaving the receipt lets the request finish (within the transport's timeout) before it ends.
     */
    suspend fun evidenceDetail(
        scope: HestiaReceiptInboxScope,
        receiptId: String,
        cooldown: HestiaReceiptEvidenceDetailCooldown? = null,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxDetail {
        requireCurrent(isCurrent)
        if (!ReceiptId.matches(receiptId)) invalidReceiptResponse()
        if (!scope.canAttachEvidence) throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.Forbidden)
        val received = cooldown?.let { gate ->
            { response: HestiaResponse ->
                if (response.status == HttpTooManyRequests) gate.record(response.retryAfter, scope.cooldownKey)
            }
        }
        // Candidate texts first, then account labels, then plain 0.74.0 evidence. A 429 is recorded above and
        // is not an older contract; only UnsupportedContract walks to the next tier.
        val tiers = listOf(CandidateTextContract, AccountLabelContract, EvidenceContract)
        for ((index, version) in tiers.withIndex()) {
            try {
                return detail(
                    scope, receiptId, HestiaReceiptInboxContract.Fx, isCurrent, evidence = true,
                    evidenceVersion = version, received = received,
                )
            } catch (failure: HestiaReceiptInboxFailure) {
                if (failure.kind != HestiaReceiptInboxFailureKind.UnsupportedContract || index + 1 == tiers.size) {
                    throw failure
                }
                requireCurrent(isCurrent)
            }
        }
        error("Evidence contract fallback tiers must not be empty")
    }

    /** The suggested receipt's own summary, read on the legacy contract like iOS, for its total. */
    suspend fun evidenceTargetSummary(
        scope: HestiaReceiptInboxScope,
        target: HestiaReceiptEvidenceTarget,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxSummary {
        requireCurrent(isCurrent)
        return detail(scope, target.receiptId, HestiaReceiptInboxContract.Legacy, isCurrent).summary
    }

    /**
     * Attaches the [source] receipt as payment evidence for the [target] Hestia suggested, on the
     * versions both were read at. Returns the saved source receipt.
     */
    suspend fun attachEvidence(
        scope: HestiaReceiptInboxScope,
        source: HestiaReceiptInboxSummary,
        target: HestiaReceiptEvidenceTarget,
        isCurrent: () -> Boolean,
    ): HestiaReceiptInboxDetail {
        requireCurrent(isCurrent)
        if (!scope.canAttachEvidence) throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.Forbidden)
        val version = requireNotNull(source.version) { "Receipt has no stored version" }
        val body = buildJsonObject {
            put("receipt_id", source.id)
            put("expected_version", version)
            put("target_receipt_id", target.receiptId)
            put("target_expected_version", target.version)
        }
        val document = execute(
            scope,
            HestiaRequest(
                origin = scope.origin,
                method = "POST",
                path = HestiaReceiptAttachEvidencePath,
                bearerToken = scope.deviceBearer,
                body = body.toString(),
                contractVersion = EvidenceContract,
            ),
            isCurrent,
        ) { evidenceFailure() }
        val receipt = document["receipt"] as? JsonObject
        if (document["ok"] != JsonPrimitive(true) || receipt == null) invalidReceiptResponse()
        val saved = receipt.receiptSummary()
        // Like iOS, a reply for another write reads as a changed receipt, which is read again.
        if (saved.id != source.id || saved.status != HestiaReceiptInboxStatus.Confirmed ||
            (saved.version ?: 0) <= version || receipt.text("evidence_for_receipt_id") != target.receiptId
        ) {
            throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.Conflict)
        }
        return HestiaReceiptInboxDetail(saved, lines = (receipt["lines"] as? JsonArray)?.storedLines())
    }

    /** One page of the device transaction search for [receiptId]. */
    suspend fun searchTransactions(
        scope: HestiaReceiptInboxScope,
        receiptId: String,
        query: HestiaReceiptTransactionQuery,
        contract: HestiaReceiptTransactionSearchContract,
        cursor: String?,
        isCurrent: () -> Boolean,
    ): HestiaReceiptTransactionPage {
        requireCurrent(isCurrent)
        if (!scope.canMatch) throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.Forbidden)
        if (!ReceiptId.matches(receiptId)) invalidReceiptResponse()
        val document = execute(
            scope,
            HestiaRequest(
                origin = scope.origin,
                method = "POST",
                path = HestiaReceiptTransactionSearchPath,
                bearerToken = scope.deviceBearer,
                body = query.encode(receiptId, contract, cursor).toString(),
                contractVersion = contract.version,
            ),
            isCurrent,
        ) { searchFailure(cursor != null) }
        val rows = document["items"] as? JsonArray ?: invalidReceiptResponse()
        val next = when (val value = document["next_cursor"]) {
            JsonNull -> null
            is JsonPrimitive -> {
                if (!value.isString || value.content.length > MaxCursorLength) invalidReceiptResponse()
                value.content.takeIf { it.isNotEmpty() && it != cursor }
            }
            else -> invalidReceiptResponse()
        }
        return HestiaReceiptTransactionPage(HestiaReceiptSearchTransaction.decodeAll(rows), next)
    }

    private fun confirmBody(fields: HestiaReceiptConfirmation, receiptId: String, version: Int, link: JsonObject?): String {
        val body = fields.encode(receiptId, version, link).toString()
        require(body.encodeToByteArray().size <= HestiaReceiptSubmissionApi.MaxConfirmBodyBytes) {
            "Receipt request exceeds the byte limit"
        }
        return body
    }

    private fun savedSummary(document: JsonObject, receiptId: String, version: Int): HestiaReceiptInboxSummary {
        val saved = (document["receipt"] as? JsonObject)?.receiptSummary()
        if (document["ok"] != JsonPrimitive(true) || saved == null || saved.id != receiptId ||
            (saved.version ?: 0) <= version
        ) {
            throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.InvalidResponse)
        }
        return saved
    }

    private suspend fun confirm(
        scope: HestiaReceiptInboxScope,
        body: String,
        contractVersion: String,
        linking: Boolean,
        isCurrent: () -> Boolean,
    ): JsonObject = execute(
        scope,
        HestiaRequest(
            origin = scope.origin,
            method = "POST",
            path = ReceiptConfirmPath,
            bearerToken = scope.deviceBearer,
            body = body,
            contractVersion = contractVersion,
        ),
        isCurrent,
    ) { confirmFailure(linking) }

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
                contractVersion = if (filter == HestiaReceiptInboxFilter.NeedsAction) {
                    MultiStatusContract
                } else {
                    HestiaReceiptInboxContract.Legacy.version
                },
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
        contract: HestiaReceiptInboxContract,
        isCurrent: () -> Boolean,
        evidence: Boolean = false,
        evidenceVersion: String = EvidenceContract,
        received: ((HestiaResponse) -> Unit)? = null,
    ): HestiaReceiptInboxDetail {
        val document = execute(
            scope,
            HestiaRequest(
                origin = scope.origin,
                method = "GET",
                path = ReceiptDetailPath,
                bearerToken = scope.deviceBearer,
                query = mapOf("receipt_id" to receiptId),
                contractVersion = if (evidence) evidenceVersion else contract.version,
            ),
            isCurrent,
            received = received,
        )
        val receipt = document["receipt"] as? JsonObject ?: invalidReceiptResponse()
        val summary = receipt.receiptSummary()
        if (summary.id != receiptId) invalidReceiptResponse()
        val fx = if (contract == HestiaReceiptInboxContract.Fx) (receipt["fx_link"] as? JsonObject)?.receiptFx() else null
        return HestiaReceiptInboxDetail(
            summary,
            fx,
            lines = (receipt["lines"] as? JsonArray)?.storedLines(),
            // Hestia adds similar-amount guesses from 0.75.0 only when nothing else matches. Like iOS, review never
            // offers them, and dropping them here keeps the evidence suggestion that 0.74.0 offered in their place.
            candidates = if (scope.canMatch) {
                HestiaReceiptCandidate.decodeAll(document).filterNot { it.isSimilarAmount }
            } else {
                emptyList()
            },
            contract = contract,
            evidenceTarget = if (evidence) document["evidence_target"]?.evidenceTarget() else null,
        )
    }

    internal suspend fun execute(
        scope: HestiaReceiptInboxScope,
        request: HestiaRequest,
        isCurrent: () -> Boolean,
        received: ((HestiaResponse) -> Unit)? = null,
        failure: HestiaResponse.() -> HestiaReceiptInboxFailure = { inboxFailure() },
    ): JsonObject {
        requireCurrent(isCurrent)
        if (!scope.canReview) throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.Forbidden)
        return try {
            val response = if (received == null) {
                transport.execute(request)
            } else {
                // Leaving the receipt cancels the read, but its reply is still received and observed, so a late
                // Retry-After counts. The cancellation then surfaces below and the stale reply is never applied.
                withContext(NonCancellable) { transport.execute(request).also(received) }
            }
            requireCurrent(isCurrent)
            if (response.status != 200) throw response.failure()
            response.json()
        } catch (failure: HestiaFailure) {
            requireCurrent(isCurrent)
            val kind = when (failure.kind) {
                HestiaFailureKind.Unauthorized -> HestiaReceiptInboxFailureKind.Unauthorized
                HestiaFailureKind.Forbidden -> HestiaReceiptInboxFailureKind.Forbidden
                HestiaFailureKind.Redirect -> HestiaReceiptInboxFailureKind.Redirect
                HestiaFailureKind.Network -> HestiaReceiptInboxFailureKind.Network
                HestiaFailureKind.DeviceUnavailable -> HestiaReceiptInboxFailureKind.Unavailable
                HestiaFailureKind.InvalidResponse, HestiaFailureKind.CommandRefused ->
                    HestiaReceiptInboxFailureKind.InvalidResponse
            }
            throw HestiaReceiptInboxFailure(kind)
        }
    }
}

private const val ReceiptListPath = "/api/budget/receipts/list"
private const val ReceiptDetailPath = "/api/budget/receipts/detail"
private const val ReceiptConfirmPath = "/api/budget/receipts/confirm"
private const val FeaturesPath = "/api/auth/features"
internal const val HestiaReceiptAttachEvidencePath = "/api/budget/receipts/attach-evidence"
private const val EvidenceContract = "0.74.0"
private const val HttpTooManyRequests = 429
// The evidence read also carries each candidate's masked account_label from 0.82.0,
// and masked counterparty/title texts from 0.114.0.
private const val AccountLabelContract = "0.82.0"
private const val CandidateTextContract = "0.114.0"
private const val ReceiptEdit = "budget.receipts.edit"

private class FeatureProbe(
    val version: String,
    val search: HestiaReceiptTransactionSearchContract,
    val evidence: Boolean,
)

/** Like iOS: the picker contract, then evidence, then the first device search. */
private val FeatureProbes = listOf(
    FeatureProbe(HestiaReceiptTransactionSearchContract.Picker.version, HestiaReceiptTransactionSearchContract.Picker, true),
    FeatureProbe(EvidenceContract, HestiaReceiptTransactionSearchContract.Search, true),
    FeatureProbe(HestiaReceiptTransactionSearchContract.Search.version, HestiaReceiptTransactionSearchContract.Search, false),
)
private const val MultiStatusContract = "0.65.0"
private const val ContractInvalid = "budget_receipt_contract_version_invalid"
private const val VersionConflict = "budget_receipt_conflict"
private const val AlreadySubmitted = "already_submitted"
private const val InvalidRequest = "budget_receipt_invalid_request"
private val ConfirmRejections = setOf(400, 411, 413, 415)
private const val MaxCursorLength = 8_192
private val NeedsActionStatuses = listOf("imported", "needs_review", "draft")
private val ReceiptId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val CurrencyCode = Regex("[A-Z]{3}")
private val ReceiptReviewPermissions = setOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit")

private suspend fun requireCurrent(isCurrent: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    if (!isCurrent()) throw CancellationException("Receipt review scope changed")
}

/** A receipt another reader can skip when it cannot be read. */
internal fun JsonObject.receiptSummaryOrNull(): HestiaReceiptInboxSummary? = try {
    receiptSummary()
} catch (_: HestiaReceiptInboxFailure) {
    null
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
        linked = this["linked"] == JsonPrimitive(true),
        version = (this["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 },
        receiptKind = text("receipt_kind"),
        paymentMethod = text("payment_method"),
        receiptTime = text("receipt_time"),
        documentKind = text("document_kind"),
        linkedTransaction = (this["linked_transaction"] as? JsonObject)?.let {
            HestiaReceiptLinkedTransaction(it.text("booking_date"), it.text("amount"), it.text("currency"))
        },
        group = this["link_group"].receiptGroupReference(),
        knownReviewMetadata = status != HestiaReceiptInboxStatus.Unknown && hasKnownReviewMetadata(),
    )
}

/** A list with anything but line objects cannot be confirmed, so it reads as no list. */
internal fun JsonArray.storedLines(): List<HestiaReceiptStoredLine>? =
    map { (it as? JsonObject)?.storedLine() ?: return null }

private fun JsonObject.storedLine() = HestiaReceiptStoredLine(
    kind = text("line_kind"),
    name = text("raw_name"),
    quantity = text("quantity"),
    gross = text("gross_line_total"),
    discount = text("discount_amount"),
    net = text("net_line_total"),
    ptu = text("ptu_code"),
    unit = text("raw_unit"),
    unitPrice = text("unit_price_raw"),
)

internal fun JsonObject.receiptFx(): HestiaReceiptInboxFx? {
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
        400 -> if (code == ContractInvalid) HestiaReceiptInboxFailureKind.UnsupportedContract
            else HestiaReceiptInboxFailureKind.InvalidResponse
        401 -> when (code) {
            "device_token_expired" -> HestiaReceiptInboxFailureKind.DeviceExpired
            "device_token_revoked" -> HestiaReceiptInboxFailureKind.DeviceRevoked
            "device_token_invalid" -> HestiaReceiptInboxFailureKind.DeviceInvalid
            else -> HestiaReceiptInboxFailureKind.Unauthorized
        }
        403 -> HestiaReceiptInboxFailureKind.Forbidden
        404 -> when (code) {
            "budget_receipts_disabled", "budget_disabled" -> HestiaReceiptInboxFailureKind.Disabled
            "budget_receipt_not_found" -> HestiaReceiptInboxFailureKind.ReceiptGone
            else -> HestiaReceiptInboxFailureKind.NotFound
        }
        429 -> HestiaReceiptInboxFailureKind.RateLimited
        in 300..399 -> HestiaReceiptInboxFailureKind.Redirect
        in 500..599 -> HestiaReceiptInboxFailureKind.Unavailable
        else -> HestiaReceiptInboxFailureKind.InvalidResponse
    }
    return HestiaReceiptInboxFailure(kind)
}

/** Hestia expires search cursors after 15 minutes and refuses them as an invalid request. */
internal fun HestiaResponse.searchFailure(paging: Boolean): HestiaReceiptInboxFailure =
    if (paging && status == HttpURLConnection.HTTP_BAD_REQUEST && receiptErrorCode(body) == InvalidRequest) {
        HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.CursorExpired)
    } else {
        inboxFailure()
    }

/** Hestia's attach-evidence refusals, which iOS tells apart. */
private fun HestiaResponse.evidenceFailure(): HestiaReceiptInboxFailure {
    val code = receiptErrorCode(body)
    val kind = when {
        status == HttpURLConnection.HTTP_CONFLICT -> when (code) {
            VersionConflict -> HestiaReceiptInboxFailureKind.Conflict
            HestiaReceiptWriteCode.LinkStale.wireValue -> HestiaReceiptInboxFailureKind.LinkStale
            AlreadySubmitted -> HestiaReceiptInboxFailureKind.AlreadySubmitted
            HestiaReceiptWriteCode.LinkTaken.wireValue -> HestiaReceiptInboxFailureKind.LinkTaken
            else -> HestiaReceiptInboxFailureKind.EvidenceConflict
        }
        status in ConfirmRejections && code != ContractInvalid -> HestiaReceiptInboxFailureKind.Rejected
        else -> return inboxFailure()
    }
    return HestiaReceiptInboxFailure(kind)
}

/** The evidence target is strict: anything but a well-formed target fails the read, as on iOS. */
private fun JsonElement.evidenceTarget(): HestiaReceiptEvidenceTarget? {
    if (this == JsonNull) return null
    val target = this as? JsonObject ?: invalidReceiptResponse()
    val id = target.text("receipt_id")?.takeIf(ReceiptId::matches) ?: invalidReceiptResponse()
    val version = (target["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
        ?: invalidReceiptResponse()
    val date = target.text("receipt_date") ?: invalidReceiptResponse()
    val shop = when (val name = target["raw_shop_name"]) {
        null, JsonNull -> null
        else -> (name as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidReceiptResponse()
    }
    return HestiaReceiptEvidenceTarget(id, version, shop, date)
}

/** Link refusals count only for a request that carried a link. */
private fun HestiaResponse.confirmFailure(linking: Boolean): HestiaReceiptInboxFailure {
    val code = receiptErrorCode(body)
    val kind = when {
        status == HttpURLConnection.HTTP_CONFLICT -> conflictKind(code, linking)
        status in ConfirmRejections && code != ContractInvalid -> HestiaReceiptInboxFailureKind.Rejected
        else -> return inboxFailure()
    }
    return HestiaReceiptInboxFailure(kind)
}

private fun conflictKind(code: String?, linking: Boolean): HestiaReceiptInboxFailureKind = when {
    code == VersionConflict -> HestiaReceiptInboxFailureKind.Conflict
    code == AlreadySubmitted -> HestiaReceiptInboxFailureKind.AlreadySubmitted
    linking && code == HestiaReceiptWriteCode.LinkTaken.wireValue -> HestiaReceiptInboxFailureKind.LinkTaken
    linking && code == HestiaReceiptWriteCode.LinkStale.wireValue -> HestiaReceiptInboxFailureKind.LinkStale
    else -> HestiaReceiptInboxFailureKind.Rejected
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
