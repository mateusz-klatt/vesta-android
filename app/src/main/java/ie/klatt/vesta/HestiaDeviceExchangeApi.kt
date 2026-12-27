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

/** Contract that negotiates delegated budget reads. Older servers omit the new fields. */
internal const val HestiaDelegatedBudgetContract = "0.87.0"

/** Contract that retries a lost ended-token renewal answer in place instead of issuing an unenrolled device. */
internal const val HestiaDeviceRenewalContract = "0.126.0"

/** Contract that issues, rotates, and renews self-bound presence.report-only tokens without a budget target. */
internal const val HestiaPresenceOnlyExchangeContract = "0.133.0"

/** Outcome of the 0.133.0 `device_token_presence_only` probe for an account without receipts or budget. */
internal enum class HestiaPresenceOnlySupport { Unsupported, Failed, Supported }

internal data class HestiaPresenceOnlyNegotiation(
    val support: HestiaPresenceOnlySupport,
    val renewalRetry: Boolean = false,
)

/** The ledger BudgetAccess compares. A permission-only change, such as losing `budget.edit`, is a new value. */
internal enum class HestiaBudgetRole { Owner, Delegate }

internal data class HestiaResolvedBudgetAccess(
    val role: HestiaBudgetRole,
    val canView: Boolean,
    val canEdit: Boolean,
    val canUseReceipts: Boolean,
    val canMatchReceipts: Boolean,
    val permissions: Set<String>,
)

internal class HestiaDeviceAuthorization private constructor(
    internal val session: HestiaSession,
    private val ownReceiptGrants: Set<String>,
    private val delegatedReceiptGrants: Set<String>,
    private val ownPermissions: Set<String>,
    private val ownBudgetView: Boolean,
    private val ownBudgetPresent: Boolean,
    private val delegatedBudgetView: Boolean,
    private val delegatedBudgetEdit: Boolean,
    private val delegatedBudgetPermissions: Set<String>,
    private val delegatedBudgetCanUseReceipts: Boolean,
    private val budgetReadAdvertised: Boolean,
    private val budgetDelegatedRead: Boolean,
    /** Null when the optional 0.87.0 probe failed and this authorization must use the legacy contract. */
    internal val exchangeContract: String?,
    /** Installation grant for away-alarm reports. Absent on an older server, which hides the section. */
    internal val canReportPresence: Boolean,
    /** Whether [canReportPresence] is hestia's answer rather than a reply that could not be read. */
    internal val presenceResolved: Boolean = true,
    /** `alarm.view` (plus `system.manage_users` on servers below 0.103.0) allows reading the alarm and alerts. */
    internal val canViewAlarm: Boolean = false,
    /** Whether the capability and features replies settle alarm view access. */
    internal val alarmResolved: Boolean,
    internal val alarmViewLost: Boolean = false,
    /** `alarm.control` on top of [canViewAlarm]. */
    internal val canControlAlarm: Boolean = false,
    internal val canManageUsers: Boolean = false,
    /** Server confirmed contract 0.103.0 or later via `/api/auth/features`. */
    internal val supportsAlarm0103: Boolean = false,
    /** Whether [supportsAlarm0103] is hestia's answer rather than flags that could not be read. */
    internal val alarmVersionKnown: Boolean = false,
    /** The shared `/api/events` stream requires `ioc.view`. */
    internal val canReadEvents: Boolean = false,
    /** Hestia advertises `device_exchange` (for receipts/budget, or at 0.133.0 for presence-only). */
    internal val offersExchange: Boolean = true,
    /** Presence-only account (`presence.report`, no receipts or budget) on a server advertising 0.133.0 support. */
    internal val isPresenceOnly: Boolean = false,
    /** Whether this account has `presence.report` and can use neither receipts nor any budget. */
    internal val isPresenceOnlyCandidate: Boolean = false,
    /** `device_token_renewal_retry` from the same 0.133.0 features reply that enabled [isPresenceOnly]. */
    internal val supportsPresenceOnlyRenewalRetry: Boolean = false,
    /** Server answered cleanly that presence-only pairing is unsupported (not a temporary probe failure). */
    internal val presenceUnsupported: Boolean = false,
) {
    val canAddReceipt: Boolean get() = ReceiptAdd in ownReceiptGrants || ReceiptAdd in delegatedReceiptGrants

    /**
     * The actor's own ledger. A second ledger that can also be viewed fails closed, as ADR #416 decides
     * when there is no sole budget target.
     */
    private val ownerCanReadBudget: Boolean
        get() = budgetReadAdvertised && ownBudgetView && !delegatedBudgetView

    /**
     * A delegate's read of the sole other ledger. It needs the 0.87.0 feature and no own-budget object.
     * `budget.edit` stays off the delegate in this contract, so the native budget is read-only.
     */
    private val delegateCanReadBudget: Boolean
        get() = budgetReadAdvertised && budgetDelegatedRead && !ownBudgetPresent && delegatedBudgetView

    val canReadBudget: Boolean get() = ownerCanReadBudget || delegateCanReadBudget

    /** The sole delegated ledger can be viewed. The device token may still be missing `budget.view`. */
    val hasDelegatedBudgetGrant: Boolean get() = delegateCanReadBudget
    val isDelegatedReadOnly: Boolean get() = delegateCanReadBudget && !delegatedBudgetEdit
    val canPairDevice: Boolean get() = canAddReceipt || canReadBudget || isPresenceOnly

    /**
     * Owner or delegate ledger, in the same shape as iOS BudgetAccess. Null when neither ledger can be read.
     * Feature flags outside this value must not decide whether Budget stays open.
     */
    fun resolvedBudgetAccess(): HestiaResolvedBudgetAccess? = when {
        ownerCanReadBudget -> HestiaResolvedBudgetAccess(
            role = HestiaBudgetRole.Owner,
            canView = true,
            canEdit = BudgetEdit in ownPermissions,
            canUseReceipts = ReceiptAdd in ownReceiptGrants,
            canMatchReceipts = ReceiptMatch in ownReceiptGrants,
            permissions = ownPermissions,
        )
        delegateCanReadBudget -> HestiaResolvedBudgetAccess(
            role = HestiaBudgetRole.Delegate,
            canView = true,
            canEdit = delegatedBudgetEdit,
            canUseReceipts = delegatedBudgetCanUseReceipts && ReceiptAdd in delegatedBudgetPermissions,
            canMatchReceipts = delegatedBudgetCanUseReceipts && ReceiptMatch in delegatedBudgetPermissions,
            permissions = delegatedBudgetPermissions,
        )
        else -> null
    }

    /** Whether a new device slot counts against this user's own list, as iOS decides for the limit notice. */
    val pairsOwnSlot: Boolean get() = isPresenceOnly || ReceiptAdd in ownReceiptGrants || (ownerCanReadBudget && !canAddReceipt)

    fun receiptGrants(credential: HestiaDeviceCredential): Set<String> =
        if (matches(credential)) receiptGrantsFor(credential).intersect(credential.issuedPermissions) else emptySet()

    fun allowsBudget(credential: HestiaDeviceCredential): Boolean {
        if (!matches(credential) || credential.scope != HestiaDeviceScope.Device ||
            BudgetView !in credential.issuedPermissions || credential.owner.isEmpty()
        ) {
            return false
        }
        return if (credential.owner == session.user) ownerCanReadBudget else delegateCanReadBudget
    }

    internal fun admits(credential: HestiaDeviceCredential): Boolean {
        if (!matches(credential) || credential.scope == HestiaDeviceScope.Unknown) return false
        if (credential.isPresenceOnly) {
            return canReportPresence &&
                credential.scope == HestiaDeviceScope.Receipts &&
                credential.owner == session.user
        }
        val issued = credential.issuedPermissions.intersect(DevicePermissionNames)
        return issued.isNotEmpty() && liveDeviceGrants(credential).containsAll(issued)
    }

    private fun matches(credential: HestiaDeviceCredential): Boolean =
        credential.origin == session.origin && credential.actor == session.user

    private fun receiptGrantsFor(credential: HestiaDeviceCredential): Set<String> =
        if (credential.owner == session.user) ownReceiptGrants else delegatedReceiptGrants

    private fun liveDeviceGrants(credential: HestiaDeviceCredential): Set<String> {
        val budget = when {
            credential.owner == session.user && ownerCanReadBudget -> setOf(BudgetView)
            credential.owner != session.user && delegateCanReadBudget -> setOf(BudgetView)
            else -> emptySet()
        }
        return receiptGrantsFor(credential) + budget
    }

    companion object {
        private const val BudgetView = "budget.view"
        private const val BudgetEdit = "budget.edit"
        private const val ReceiptAdd = "budget.receipts.add"
        private const val ReceiptMatch = "budget.receipts.match"
        private val ReceiptPermissionNames = setOf(
            ReceiptAdd, "budget.receipts.view", "budget.receipts.edit", "budget.receipts.match",
        )
        private val DevicePermissionNames = ReceiptPermissionNames + BudgetView

        internal fun decode(
            session: HestiaSession,
            capabilities: JsonObject,
            budgetReadAdvertised: Boolean,
            budgetDelegatedRead: Boolean = false,
            exchangeContract: String? = HestiaDelegatedBudgetContract,
            supportsAlarm0103: Boolean? = null,
            offersExchange: Boolean = true,
            presenceOnlySupport: HestiaPresenceOnlySupport = HestiaPresenceOnlySupport.Unsupported,
            presenceOnlyRenewalRetry: Boolean = false,
        ): HestiaDeviceAuthorization {
            if (capabilities["user"].stringValue() != session.user) {
                throw HestiaFailure(HestiaFailureKind.Unauthorized)
            }
            val own = capabilities.nullableObject("own_budget")
            val delegated = capabilities.nullableObject("delegated_receipts")
            // Omitted on a server older than 0.87.0. A present object is still validated.
            val delegatedBudget = capabilities.optionalObject("delegated_budget")
            val ownPermissions = own?.requireStringSet("permissions").orEmpty()
            val delegatedPermissions = delegated?.requireStringSet("permissions").orEmpty()
            val delegatedBudgetPermissions = delegatedBudget?.requireStringSet("permissions").orEmpty()
            val delegatedBudgetCanUseReceipts = delegatedBudget?.requireBoolean("can_use_receipts") == true
            val installationField = capabilities["installation_permissions"]
            val installationPermissions = installationField.stringSet()
            val installation = installationPermissions.orEmpty()
            val hasPresenceGrant = HestiaPresenceReportPermission in installation
            val canManageUsers = HestiaAlarmManagePermission in installation
            val alarmViewGranted = HestiaAlarmViewPermission in installation
            // Below 0.103.0 (or when the server version is unknown), hestia gates every alarm route on system.manage_users too.
            val canViewAlarm = alarmViewGranted && (supportsAlarm0103 == true || canManageUsers)
            val ownReceiptGrants = if (own?.requireBoolean("can_use_receipts") == true) {
                ownPermissions.intersect(ReceiptPermissionNames)
            } else {
                emptySet()
            }
            val delegatedReceiptGrants = buildSet {
                if (delegated?.requireBoolean("can_use") == true) addAll(delegatedPermissions.intersect(ReceiptPermissionNames))
                if (delegatedBudget?.requireBoolean("can_use_receipts") == true) {
                    addAll(delegatedBudgetPermissions.intersect(ReceiptPermissionNames))
                }
            }
            // Receipts and the native budget require the pre-0.133.0 exchange (budget/receipts HTTP enabled).
            val offersBudgetExchange = offersExchange
            fun grants(names: Set<String>) = if (offersBudgetExchange) names else emptySet()
            val effectiveOwnReceiptGrants = grants(ownReceiptGrants)
            val effectiveDelegatedReceiptGrants = grants(delegatedReceiptGrants)
            val ownCanViewBudget = own?.requireBoolean("can_view") == true
            val ownBudgetView = ownCanViewBudget && BudgetView in ownPermissions
            val ownBudgetPresent = own != null
            val delegatedCanViewBudget = delegatedBudget?.requireBoolean("can_view") == true
            val delegatedBudgetView = delegatedCanViewBudget && BudgetView in delegatedBudgetPermissions
            val effectiveBudgetRead = offersBudgetExchange && budgetReadAdvertised
            // Judge presence-only from the account's own capability grants, not from whether the server advertises exchange.
            val hasReceiptOrBudget = ownReceiptGrants.isNotEmpty() || delegatedReceiptGrants.isNotEmpty() ||
                ownCanViewBudget || delegatedCanViewBudget
            // If the 0.87.0 probe failed while native budget was advertised, capabilities omitted delegated_budget,
            // so we cannot assume this account lacks a delegated budget.
            val delegatedBudgetUnknown = offersBudgetExchange && budgetReadAdvertised && exchangeContract == null
            val isPresenceOnlyCandidate = hasPresenceGrant && !hasReceiptOrBudget && !delegatedBudgetUnknown
            val isPresenceOnly = isPresenceOnlyCandidate &&
                presenceOnlySupport == HestiaPresenceOnlySupport.Supported
            val effectiveOffersExchange = offersBudgetExchange || isPresenceOnly
            // Presence-only candidates require 0.133.0 support; all other accounts keep master's behaviour.
            val canReportPresence = if (isPresenceOnlyCandidate) isPresenceOnly else offersBudgetExchange && hasPresenceGrant
            val presenceResolved = if (isPresenceOnlyCandidate) {
                isPresenceOnly
            } else {
                (offersBudgetExchange && (installationField == null || installationPermissions != null)) ||
                    (installationPermissions != null && !hasPresenceGrant)
            }
            val presenceUnsupported = isPresenceOnlyCandidate &&
                presenceOnlySupport == HestiaPresenceOnlySupport.Unsupported
            return HestiaDeviceAuthorization(
                session = session,
                ownReceiptGrants = effectiveOwnReceiptGrants,
                delegatedReceiptGrants = effectiveDelegatedReceiptGrants,
                ownPermissions = ownPermissions,
                ownBudgetView = ownBudgetView,
                ownBudgetPresent = ownBudgetPresent,
                delegatedBudgetView = delegatedBudgetView,
                delegatedBudgetEdit = BudgetEdit in delegatedBudgetPermissions,
                delegatedBudgetPermissions = delegatedBudgetPermissions,
                delegatedBudgetCanUseReceipts = delegatedBudgetCanUseReceipts,
                budgetReadAdvertised = effectiveBudgetRead,
                budgetDelegatedRead = budgetDelegatedRead,
                exchangeContract = if (isPresenceOnly) HestiaPresenceOnlyExchangeContract else exchangeContract,
                canReportPresence = canReportPresence,
                presenceResolved = presenceResolved,
                canViewAlarm = canViewAlarm,
                alarmResolved = installationPermissions != null &&
                    (!alarmViewGranted || canViewAlarm || supportsAlarm0103 == false),
                alarmViewLost = installationPermissions != null && !alarmViewGranted,
                canControlAlarm = canViewAlarm && HestiaAlarmControlPermission in installation,
                canManageUsers = canManageUsers,
                supportsAlarm0103 = supportsAlarm0103 == true,
                alarmVersionKnown = supportsAlarm0103 != null,
                canReadEvents = "ioc.view" in installation,
                offersExchange = effectiveOffersExchange,
                isPresenceOnly = isPresenceOnly,
                isPresenceOnlyCandidate = isPresenceOnlyCandidate,
                supportsPresenceOnlyRenewalRetry = isPresenceOnly && presenceOnlyRenewalRetry,
                presenceUnsupported = presenceUnsupported,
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
    /** Whether the failed request carried the session bearer. */
    val authenticated: Boolean = false,
) : Exception("Hestia device request failed (HTTP $status)")

internal class HestiaDeviceExchangeApi(private val transport: HestiaTransport = HttpsHestiaTransport()) {
    suspend fun probe(
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaDeviceAuthorization? = probe(session, negotiatesBudget = true, isCurrent)

    /** [probe] for a caller that uses only the alarm fields, so the budget contract is not negotiated. */
    suspend fun probeAlarm(
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaDeviceAuthorization? = probe(session, negotiatesBudget = false, isCurrent)

    private suspend fun probe(
        session: HestiaSession,
        negotiatesBudget: Boolean,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaDeviceAuthorization? {
        val installationBearer = session.installationBearer()
        // Ask for contract 0.103.0 on the existing features probe: older servers drop the unknown version to unversioned
        // and still answer 200 with the base features, while 0.103.0+ includes its versioned flags in the same reply.
        val features = executeProbe(
            HestiaRequest(session.origin, "GET", "/api/auth/features", contractVersion = HestiaAlarmAckAllContract),
            session,
            isCurrent,
        )
        if (features.status in MissingFeaturesStatuses) return null
        val advertised = features.readObject()
        val authContract = advertised["auth_contract"].unquoted()?.intOrNull ?: invalidReply()
        val names = advertised.requireStringSet("features")
        if (authContract < 2 || CapabilitiesFeature !in names) return null
        // Hestia advertises the exchange only with native receipts on, but the alarm works with the session alone.
        val offersExchange = names.containsAll(ModernFeatures)
        val alarm0103Support = advertised.alarm0103Support()
        // The 0.87.0 flag is a separate probe. A refusal leaves native budget as it is today, and the
        // capabilities query and the later exchange use the legacy contract so a receipt token is not
        // minted with budget.view and then rejected.
        val negotiation = if (negotiatesBudget && offersExchange && "budget_native_read" in names) {
            negotiateDelegatedBudget(session, isCurrent)
        } else {
            DelegatedBudgetNegotiation(enabled = false, contract = HestiaDelegatedBudgetContract)
        }

        val permissions = executeProbe(
            HestiaRequest(
                session.origin,
                "GET",
                "/api/me/capabilities",
                installationBearer,
                contractVersion = negotiation.contract,
            ),
            session,
            isCurrent,
        ).readObject(authenticated = true)
        val initial = HestiaDeviceAuthorization.decode(
            session,
            permissions,
            "budget_native_read" in names,
            negotiation.enabled,
            negotiation.contract,
            supportsAlarm0103 = alarm0103Support,
            offersExchange = offersExchange,
        )
        if (!negotiatesBudget || !initial.isPresenceOnlyCandidate) {
            return initial
        }
        val presenceOnly = negotiatePresenceOnly(session, isCurrent)
        return HestiaDeviceAuthorization.decode(
            session,
            permissions,
            "budget_native_read" in names,
            negotiation.enabled,
            negotiation.contract,
            supportsAlarm0103 = alarm0103Support,
            offersExchange = offersExchange,
            presenceOnlySupport = presenceOnly.support,
            presenceOnlyRenewalRetry = presenceOnly.renewalRetry,
        )
    }

    /**
     * Probes `device_token_presence_only` and `device_token_renewal_retry` at 0.133.0. Used only by [probe]
     * for presence-only candidates and by ended-token opt-out cleanup when a marked ended token outlives a
     * permission change.
     */
    internal suspend fun probePresenceOnlySupport(
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaPresenceOnlyNegotiation = negotiatePresenceOnly(session, isCurrent)

    /**
     * Sends the single 0.133.0 opt-out drop (`prior_token` with `presence_opt_in` off) for an ended
     * presence-only credential. Returns a credential if hestia answered 200 (for instance after the account
     * gained receipts or a budget) so the caller can revoke it before clearing.
     */
    internal suspend fun dropEndedPresenceOnly(
        session: HestiaSession,
        deviceName: String,
        prior: HestiaDeviceCredential,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaDeviceCredential {
        requireCurrent(session, isCurrent)
        if (prior.origin != session.origin || prior.actor != session.user) {
            throw HestiaFailure(HestiaFailureKind.Unauthorized)
        }
        require(deviceName.isNotBlank() && deviceName.codePointCount(0, deviceName.length) <= 64 &&
            deviceName.none(Char::isISOControl)) { "Invalid device name" }
        val body = buildJsonObject {
            put("device_name", deviceName)
            put("prior_token", prior.token)
        }.toString()
        val request = HestiaRequest(
            session.origin,
            "POST",
            HestiaDeviceExchangePath,
            session.installationBearer(),
            body,
            contractVersion = HestiaPresenceOnlyExchangeContract,
        )
        val response = transport.execute(request)
        currentCoroutineContext().ensureActive()
        if (response.status != HttpURLConnection.HTTP_OK) {
            throw HestiaDeviceRequestFailure(response.status, response.authErrorCode())
        }
        return HestiaDeviceCredential.fromExchange(session, response.readObject()) ?: invalidReply()
    }

    /**
     * Checks whether renewal retry is supported for [authorization]. A presence-only account uses
     * `device_token_renewal_retry` from the same 0.133.0 features reply that authorized it; all other
     * accounts run the existing 0.126.0 probe.
     */
    suspend fun supportsDeviceTokenRenewalRetry(
        authorization: HestiaDeviceAuthorization,
        isCurrent: (HestiaSession) -> Boolean,
    ): Boolean = if (authorization.isPresenceOnly) {
        requireCurrent(authorization.session, isCurrent)
        authorization.supportsPresenceOnlyRenewalRetry
    } else {
        supportsDeviceTokenRenewalRetry(authorization.session, isCurrent)
    }

    /**
     * Checks `device_token_renewal_retry` at 0.126.0 before sending an ended `prior_token`. Fails closed to false
     * on older servers or malformed replies so an older server never receives `0.126.0` or an ended `prior_token`.
     */
    suspend fun supportsDeviceTokenRenewalRetry(
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): Boolean {
        val response = try {
            executeProbe(
                HestiaRequest(
                    session.origin,
                    "GET",
                    "/api/auth/features",
                    contractVersion = HestiaDeviceRenewalContract,
                ),
                session,
                isCurrent,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HestiaFailure) {
            return false
        } catch (_: HestiaDeviceRequestFailure) {
            return false
        }
        if (response.status != HttpURLConnection.HTTP_OK) return false
        val advertised = try {
            response.readObject()
        } catch (_: HestiaFailure) {
            return false
        } catch (_: HestiaDeviceRequestFailure) {
            return false
        }
        val authContract = advertised["auth_contract"].unquoted()?.intOrNull ?: return false
        val names = advertised["features"].stringSet() ?: return false
        if (advertised.malformedFeatureDocument() || authContract < 2 || !names.containsAll(ModernFeatures)) {
            return false
        }
        return advertised["device_token_renewal_retry"] == JsonPrimitive(true)
    }

    /** @param onSending runs right before the request leaves this phone. After any failure without it, hestia got nothing. */
    suspend fun exchange(
        authorization: HestiaDeviceAuthorization,
        deviceName: String,
        prior: HestiaDeviceCredential? = null,
        presenceOptIn: Boolean = false,
        onSending: () -> Unit = {},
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
        // presence_opt_in is rejected below 0.90.0, and omitting it on a later rotation withdraws the grant.
        // A legacy exchange (no negotiated contract) must not send the field. Rotation cannot add it later.
        // An ended (not unsettled) prior_token renews under 0.126.0, where hestia issues a new token_id unless
        // retrying a lost renewal answer whose unused successor is still live and enrolled.
        val endedRenewal = prior != null && prior.expired && !prior.unsettled
        val optIn = presenceOptIn && authorization.exchangeContract != null
        val body = buildJsonObject {
            put("device_name", deviceName)
            prior?.let { put("prior_token", it.token) }
            if (optIn) put("presence_opt_in", true)
        }.toString()
        val request = HestiaRequest(
            session.origin,
            "POST",
            HestiaDeviceExchangePath,
            session.installationBearer(),
            body,
            contractVersion = when {
                authorization.isPresenceOnly -> HestiaPresenceOnlyExchangeContract
                endedRenewal -> HestiaDeviceRenewalContract
                optIn -> HestiaAlarmPresenceContract
                else -> authorization.exchangeContract
            },
        )
        onSending()
        val response = transport.execute(request)
        currentCoroutineContext().ensureActive()
        if (response.status != HttpURLConnection.HTTP_OK) {
            throw HestiaDeviceRequestFailure(response.status, response.authErrorCode())
        }
        val credential = HestiaDeviceCredential.fromExchange(session, response.readObject())
            ?: invalidReply()
        // Hestia has issued it either way, and for a rotation it has replaced the old bearer, so the caller revokes it.
        // Rotating or renewing a former delegated token after losing budget grants re-binds it to self-bound presence-only.
        val rebindsToSelf = authorization.isPresenceOnly &&
            prior != null && prior.owner != session.user &&
            credential.isPresenceOnly && credential.owner == session.user
        val otherSlot = prior != null && (
            (!endedRenewal && credential.tokenId != prior.tokenId) ||
                (!rebindsToSelf && (credential.owner != prior.owner || credential.ownerKey != prior.ownerKey))
            )
        if (otherSlot || !authorization.admits(credential)) {
            return HestiaDeviceExchangeResult.RejectedIssuance(credential)
        }

        return if (isCurrent(session)) {
            HestiaDeviceExchangeResult.Issued(credential)
        } else {
            HestiaDeviceExchangeResult.Superseded(credential)
        }
    }

    suspend fun revoke(credential: HestiaDeviceCredential, automatic: Boolean = false): HestiaDeviceRevocation {
        currentCoroutineContext().ensureActive()
        val body = buildJsonObject { put("token_id", credential.tokenId) }.toString()
        val response = transport.execute(
            HestiaRequest(
                credential.origin, "POST", HestiaDeviceSelfRevokePath, credential.token, body,
                captureDeviceRevocationDenial = true,
                automaticDeviceRevoke = automatic,
            ),
        )
        currentCoroutineContext().ensureActive()
        if (response.status == HttpURLConnection.HTTP_OK) {
            if (response.readObject()["ok"].unquoted()?.booleanOrNull != true) invalidReply()
            return HestiaDeviceRevocation.Done
        }
        return when (response.deviceDenialCode()) {
            HestiaDeviceTokenExpired -> HestiaDeviceRevocation.Expired
            "device_token_revoked", "device_token_invalid" -> HestiaDeviceRevocation.Done
            else -> throw HestiaDeviceRequestFailure(response.status)
        }
    }

    /**
     * Reads `budget_delegated_read` at 0.87.0. A transport failure, a non-200, an unreadable body, or a
     * missing required field selects the legacy contract before capabilities are queried. The same
     * failure is a features field iOS rejects while decoding: `auth_contract`, `features`, `qr_origin`,
     * and a present optional boolean that is neither a JSON boolean nor null. That check runs before
     * eligibility, so a mistyped flag still fails when `budget_native_read` is absent.
     * `receipt_device_group_detail` is the field iOS decodes with `try?`: a wrong type counts as false
     * and the probe continues. A document that decodes keeps 0.87.0, including an older shape or a
     * missing native-read feature, and only a boolean `budget_delegated_read` follows the body.
     */
    private suspend fun negotiateDelegatedBudget(
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): DelegatedBudgetNegotiation {
        val response = try {
            executeProbe(
                HestiaRequest(
                    session.origin,
                    "GET",
                    "/api/auth/features",
                    contractVersion = HestiaDelegatedBudgetContract,
                ),
                session,
                isCurrent,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HestiaFailure) {
            return DelegatedBudgetNegotiation(enabled = false, contract = null)
        } catch (_: HestiaDeviceRequestFailure) {
            return DelegatedBudgetNegotiation(enabled = false, contract = null)
        }
        if (response.status != HttpURLConnection.HTTP_OK) {
            return DelegatedBudgetNegotiation(enabled = false, contract = null)
        }
        val advertised = try {
            response.readObject()
        } catch (_: HestiaFailure) {
            return DelegatedBudgetNegotiation(enabled = false, contract = null)
        } catch (_: HestiaDeviceRequestFailure) {
            return DelegatedBudgetNegotiation(enabled = false, contract = null)
        }
        val authContract = advertised["auth_contract"].unquoted()?.intOrNull ?: return legacyContract()
        val names = advertised["features"].stringSet() ?: return legacyContract()
        // iOS fails this decode before it checks budget_native_read. receipt_device_group_detail is
        // the one optional flag a wrong type does not reject: it counts as false.
        if (advertised.malformedFeatureDocument()) return legacyContract()
        if (authContract < 2 || !names.containsAll(ModernFeatures) || "budget_native_read" !in names) {
            return negotiated(false)
        }
        val flag = advertised["budget_delegated_read"]
        return negotiated(flag.isJsonBoolean() && (flag as JsonPrimitive).booleanOrNull == true)
    }

    /**
     * Field by field with the iOS features decode. Generated optional booleans use `decodeIfPresent`:
     * a missing key or JSON null is false, and any other non-boolean fails. `qr_origin` is required
     * in the features middleware (`String?`). `receipt_device_group_detail` is not in this check.
     */
    private fun JsonObject.malformedFeatureDocument(): Boolean {
        val origin = this["qr_origin"]
        if (!(origin == JsonNull || origin.isJsonString())) return true
        return StrictOptionalBooleans.any { name ->
            val value = this[name] ?: return@any false
            value != JsonNull && !value.isJsonBoolean()
        }
    }

    private fun JsonElement?.isJsonBoolean(): Boolean =
        this is JsonPrimitive && !isString && booleanOrNull != null

    private fun JsonElement?.isJsonString(): Boolean = this is JsonPrimitive && isString

    /**
     * Checks `device_token_presence_only` and `device_token_renewal_retry` at 0.133.0 for an account with
     * `presence.report` and neither receipts nor budget. Fails closed on missing, malformed, or failed replies.
     */
    private suspend fun negotiatePresenceOnly(
        session: HestiaSession,
        isCurrent: (HestiaSession) -> Boolean,
    ): HestiaPresenceOnlyNegotiation {
        val response = try {
            executeProbe(
                HestiaRequest(
                    session.origin,
                    "GET",
                    "/api/auth/features",
                    contractVersion = HestiaPresenceOnlyExchangeContract,
                ),
                session,
                isCurrent,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HestiaFailure) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Failed)
        } catch (_: HestiaDeviceRequestFailure) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Failed)
        }
        if (response.status in MissingFeaturesStatuses) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Unsupported)
        }
        if (response.status != HttpURLConnection.HTTP_OK) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Failed)
        }
        val advertised = try {
            response.readObject()
        } catch (_: HestiaFailure) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Unsupported)
        } catch (_: HestiaDeviceRequestFailure) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Failed)
        }
        val authContract = advertised["auth_contract"].unquoted()?.intOrNull
            ?: return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Unsupported)
        val names = advertised["features"].stringSet()
            ?: return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Unsupported)
        if (advertised.malformedFeatureDocument() || authContract < 2 || !names.containsAll(ModernFeatures)) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Unsupported)
        }
        if (advertised["device_token_presence_only"] != JsonPrimitive(true)) {
            return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Unsupported)
        }
        val renewalRetry = advertised["device_token_renewal_retry"] == JsonPrimitive(true)
        return HestiaPresenceOnlyNegotiation(HestiaPresenceOnlySupport.Supported, renewalRetry = renewalRetry)
    }

    private fun negotiated(enabled: Boolean) =
        DelegatedBudgetNegotiation(enabled = enabled, contract = HestiaDelegatedBudgetContract)

    private fun legacyContract() = DelegatedBudgetNegotiation(enabled = false, contract = null)

    private data class DelegatedBudgetNegotiation(val enabled: Boolean, val contract: String?)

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
        internal const val BudgetForbidden = "budget_forbidden"
        internal const val DeviceLimitReached = "device_token_limit_reached"
        internal const val PriorTokenInvalid = "device_token_prior_invalid"
        private const val CapabilitiesFeature = "capabilities"
        private val ModernFeatures = setOf(CapabilitiesFeature, "device_exchange")
        private val StrictOptionalBooleans = listOf(
            "budget_delegated_read",
            "receipt_device_evidence",
            "receipt_device_transaction_search",
        )
        private val MissingFeaturesStatuses = setOf(404, 405, 501)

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

        private fun HestiaResponse.readObject(authenticated: Boolean = false): JsonObject {
            if (status != HttpURLConnection.HTTP_OK) {
                throw HestiaDeviceRequestFailure(status, authenticated = authenticated)
            }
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

/** Like [nullableObject], but a missing key is absent rather than a malformed reply. */
private fun JsonObject.optionalObject(field: String): JsonObject? = when (val value = this[field]) {
    null, JsonNull -> null
    is JsonObject -> value
    else -> invalidReply()
}

private fun JsonObject.requireBoolean(field: String): Boolean = this[field].unquoted()?.booleanOrNull ?: invalidReply()
private fun JsonObject.requireStringSet(field: String): Set<String> = this[field].stringSet() ?: invalidReply()
private fun invalidReply(): Nothing = throw HestiaFailure(HestiaFailureKind.InvalidResponse)

internal enum class HestiaDeviceRevocation { Done, Expired }

internal const val HestiaDeviceTokenExpired = "device_token_expired"

internal fun HestiaResponse.deviceDenialCode(): String? =
    if (status == HttpURLConnection.HTTP_UNAUTHORIZED) errorCode() else null

/** The code in a hestia error body, or null when the reply does not carry one. */
internal fun HestiaResponse.errorCode(): String? {
    if (body.length > HestiaDeviceRevocationDenialMaxBytes) return null
    val reply = try {
        Json.parseToJsonElement(body) as? JsonObject ?: return null
    } catch (_: SerializationException) {
        return null
    }
    val error = reply["error"]
    val ok = reply["ok"]
    return when {
        error is JsonObject && (ok == null || ok == JsonPrimitive(false)) -> error["code"].stringValue()
        ok == JsonPrimitive(false) -> error.stringValue()
        else -> null
    }
}
