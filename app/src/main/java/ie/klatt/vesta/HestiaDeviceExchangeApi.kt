package ie.klatt.vesta

import java.net.HttpURLConnection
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class HestiaDeviceAuthorization private constructor(
    internal val session: HestiaSession,
    private val ownReceiptGrants: Set<String>,
    private val delegatedReceiptGrants: Set<String>,
    private val ownBudgetView: Boolean,
    private val budgetReadAdvertised: Boolean,
) {
    val canAddReceipt: Boolean get() = ReceiptAdd in ownReceiptGrants || ReceiptAdd in delegatedReceiptGrants
    val canReadBudget: Boolean get() = budgetReadAdvertised && ownBudgetView
    val canPairDevice: Boolean get() = canAddReceipt || canReadBudget

    /** Whether a new device slot counts against this user's own budget, as iOS decides for the limit notice. */
    val pairsOwnSlot: Boolean get() = ReceiptAdd in ownReceiptGrants || (canReadBudget && !canAddReceipt)

    fun receiptGrants(credential: HestiaDeviceCredential): Set<String> =
        if (matches(credential)) receiptGrantsFor(credential).intersect(credential.issuedPermissions) else emptySet()

    fun allowsBudget(credential: HestiaDeviceCredential): Boolean =
        canReadBudget && matches(credential) && credential.owner == session.user &&
            credential.scope == HestiaDeviceScope.Device && BudgetView in credential.issuedPermissions

    internal fun admits(credential: HestiaDeviceCredential): Boolean {
        if (!matches(credential)) return false
        val issued = credential.issuedPermissions.intersect(DevicePermissionNames)
        val live = receiptGrantsFor(credential)
        val liveForOwner = if (credential.owner == session.user && ownBudgetView) live + BudgetView else live
        return issued.isNotEmpty() && liveForOwner.containsAll(issued)
    }

    private fun matches(credential: HestiaDeviceCredential): Boolean =
        credential.origin == session.origin && credential.actor == session.user

    private fun receiptGrantsFor(credential: HestiaDeviceCredential): Set<String> =
        if (credential.owner == session.user) ownReceiptGrants else delegatedReceiptGrants

    companion object {
        private const val BudgetView = "budget.view"
        private const val ReceiptAdd = "budget.receipts.add"
        private val ReceiptPermissionNames = setOf(
            ReceiptAdd, "budget.receipts.view", "budget.receipts.edit", "budget.receipts.match",
        )
        private val DevicePermissionNames = ReceiptPermissionNames + BudgetView

        internal fun decode(
            session: HestiaSession,
            capabilities: JsonObject,
            budgetReadAdvertised: Boolean,
        ): HestiaDeviceAuthorization {
            if (capabilities["user"].stringValue() != session.user) {
                throw HestiaFailure(HestiaFailureKind.Unauthorized)
            }
            val own = capabilities.nullableObject("own_budget")
            val delegated = capabilities.nullableObject("delegated_receipts")
            val ownPermissions = own?.requireStringSet("permissions").orEmpty()
            val delegatedPermissions = delegated?.requireStringSet("permissions").orEmpty()
            val ownReceiptGrants = if (own?.requireBoolean("can_use_receipts") == true) {
                ownPermissions.intersect(ReceiptPermissionNames)
            } else {
                emptySet()
            }
            val delegatedReceiptGrants = if (delegated?.requireBoolean("can_use") == true) {
                delegatedPermissions.intersect(ReceiptPermissionNames)
            } else {
                emptySet()
            }
            return HestiaDeviceAuthorization(
                session = session,
                ownReceiptGrants = ownReceiptGrants,
                delegatedReceiptGrants = delegatedReceiptGrants,
                ownBudgetView = own?.requireBoolean("can_view") == true && BudgetView in ownPermissions,
                budgetReadAdvertised = budgetReadAdvertised,
            )
        }
    }
}

internal sealed interface HestiaDeviceExchangeResult {
    data class Issued(val credential: HestiaDeviceCredential) : HestiaDeviceExchangeResult

    /** The caller can settle this server-side issuance against the original session. */
    data class Superseded(val credential: HestiaDeviceCredential) : HestiaDeviceExchangeResult

    /** A verified first issuance exceeded the admitted grants and needs revocation. */
    data class RejectedIssuance(val credential: HestiaDeviceCredential) : HestiaDeviceExchangeResult
}

internal class HestiaDeviceRequestFailure(
    val status: Int,
    /** Hestia's error code, read only where the transport captures that error body. */
    val code: String? = null,
) : Exception("Hestia device request failed (HTTP $status)")

internal class HestiaDeviceExchangeApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun probe(
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaDeviceAuthorization? {
        val installationBearer = session.installationBearer()
        val features = executeProbe(
            HestiaRequest(session.origin, "GET", "/api/auth/features"),
            session,
            isCurrent,
        )
        // Legacy installations can protect an unknown route with the old auth middleware.
        if (features.status in MissingFeaturesStatuses) return null
        val advertised = features.readObject()
        val authContract = advertised["auth_contract"].unquoted()?.intOrNull ?: invalidReply()
        val names = advertised.requireStringSet("features")
        if (authContract < 2 || !names.containsAll(ModernFeatures)) return null

        val permissions = executeProbe(
            HestiaRequest(session.origin, "GET", "/api/me/capabilities", installationBearer),
            session,
            isCurrent,
        ).readObject()
        return HestiaDeviceAuthorization.decode(session, permissions, "budget_native_read" in names)
    }

    suspend fun exchange(
        authorization: HestiaDeviceAuthorization,
        deviceName: String,
        prior: HestiaDeviceCredential? = null,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaDeviceExchangeResult {
        val session = authorization.session
        requireCurrent(session, isCurrent)
        if (!authorization.canPairDevice) {
            throw HestiaFailure(HestiaFailureKind.Forbidden)
        }
        if (prior != null && (prior.origin != session.origin || prior.actor != session.user)) {
            throw HestiaFailure(HestiaFailureKind.Unauthorized)
        }
        require(deviceName.isNotBlank() && deviceName.codePointCount(0, deviceName.length) <= 64 &&
            deviceName.none(Char::isISOControl)) { "Invalid device name" }
        val body = buildJsonObject {
            put("device_name", deviceName)
            prior?.let { put("prior_token", it.token) }
        }.toString()
        val response = transport.execute(
            HestiaRequest(session.origin, "POST", HestiaDeviceExchangePath, session.installationBearer(), body),
        )
        currentCoroutineContext().ensureActive()
        if (response.status != HttpURLConnection.HTTP_OK) {
            throw HestiaDeviceRequestFailure(response.status, response.authErrorCode())
        }
        val credential = HestiaDeviceCredential.fromExchange(session, response.readObject())
            ?: invalidReply()
        if (prior != null && (credential.tokenId != prior.tokenId || credential.owner != prior.owner ||
                credential.ownerKey != prior.ownerKey)) {
            invalidReply()
        }
        if (!authorization.admits(credential)) {
            if (prior != null) invalidReply()
            return HestiaDeviceExchangeResult.RejectedIssuance(credential)
        }

        return if (isCurrent(session)) {
            HestiaDeviceExchangeResult.Issued(credential)
        } else {
            HestiaDeviceExchangeResult.Superseded(credential)
        }
    }

    suspend fun revoke(credential: HestiaDeviceCredential) {
        currentCoroutineContext().ensureActive()
        val body = buildJsonObject { put("token_id", credential.tokenId) }.toString()
        val response = transport.execute(
            HestiaRequest(
                credential.origin, "POST", HestiaDeviceSelfRevokePath, credential.token, body,
                captureDeviceRevocationDenial = true,
            ),
        )
        currentCoroutineContext().ensureActive()
        // A successful acknowledgment or an explicit denial of this device bearer settles revocation.
        if (response.status == HttpURLConnection.HTTP_OK) {
            if (response.readObject()["ok"].unquoted()?.booleanOrNull != true) invalidReply()
        } else if (!response.isTerminalRevocationDenial()) {
            throw HestiaDeviceRequestFailure(response.status)
        }
    }

    private suspend fun executeProbe(
        request: HestiaRequest,
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaResponse {
        requireCurrent(session, isCurrent)
        val response = try {
            transport.execute(request)
        } catch (error: HestiaFailure) {
            requireCurrent(session, isCurrent)
            throw error
        }
        requireCurrent(session, isCurrent)
        return response
    }

    companion object {
        private const val MaxResponseBytes = 32 * 1024
        internal const val DeviceLimitReached = "device_token_limit_reached"
        private val ModernFeatures = setOf("capabilities", "device_exchange")
        private val MissingFeaturesStatuses = setOf(401, 403, 404, 405, 501)
        private val TerminalRevocationCodes = setOf("device_token_expired", "device_token_revoked", "device_token_invalid")

        private suspend fun requireCurrent(session: HestiaSession, isCurrent: (HestiaSession) -> Boolean) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent(session)) throw CancellationException("Hestia authorization changed")
        }

        private fun HestiaSession.installationBearer(): String {
            if (user.isBlank() || !bearerToken.isHestiaBearerValue()) {
                throw HestiaFailure(HestiaFailureKind.Unauthorized)
            }
            return bearerToken
        }

        private fun HestiaResponse.readObject(): JsonObject {
            if (status != HttpURLConnection.HTTP_OK) throw HestiaDeviceRequestFailure(status)
            if (body.length > MaxResponseBytes || body.encodeToByteArray().size > MaxResponseBytes) invalidReply()
            return try {
                Json.parseToJsonElement(body) as? JsonObject ?: invalidReply()
            } catch (_: SerializationException) {
                invalidReply()
            }
        }

        /** The `error.code` of an AuthError body, or null for an empty, oversized, or differently shaped body. */
        private fun HestiaResponse.authErrorCode(): String? {
            if (body.isEmpty() || body.length > HestiaDeviceRevocationDenialMaxBytes) return null
            val reply = try {
                Json.parseToJsonElement(body) as? JsonObject ?: return null
            } catch (_: SerializationException) {
                return null
            }
            return ((reply["error"] as? JsonObject)?.get("code")).stringValue()
        }

        private fun HestiaResponse.isTerminalRevocationDenial(): Boolean {
            if (status != HttpURLConnection.HTTP_UNAUTHORIZED || body.length > HestiaDeviceRevocationDenialMaxBytes) {
                return false
            }
            val reply = try {
                Json.parseToJsonElement(body) as? JsonObject ?: return false
            } catch (_: SerializationException) {
                return false
            }
            val error = reply["error"]
            val ok = reply["ok"]
            val code = if (error is JsonObject && (ok == null || ok == JsonPrimitive(false))) {
                error["code"].stringValue()
            } else if (ok == JsonPrimitive(false)) {
                error.stringValue()
            } else {
                null
            }
            return code in TerminalRevocationCodes
        }
    }
}

private fun JsonElement?.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.unquoted(): JsonPrimitive? = (this as? JsonPrimitive)?.takeUnless { it.isString }

private fun JsonElement?.stringSet(): Set<String>? {
    val items = this as? JsonArray ?: return null
    return items.map { it.stringValue()?.takeUnless(String::isBlank) ?: return null }.toSet()
}

private fun JsonObject.nullableObject(field: String): JsonObject? = when (val value = this[field]) {
    JsonNull -> null
    is JsonObject -> value
    else -> invalidReply()
}

private fun JsonObject.requireBoolean(field: String): Boolean = this[field].unquoted()?.booleanOrNull ?: invalidReply()
private fun JsonObject.requireStringSet(field: String): Set<String> = this[field].stringSet() ?: invalidReply()
private fun invalidReply(): Nothing = throw HestiaFailure(HestiaFailureKind.InvalidResponse)
