package ie.klatt.vesta

import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaPresenceOnlyPairingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun presenceOnlyProbeNegotiates0133WithOrWithoutBudgetHttpAndUsesSameRenewalFlag() = runTest {
        for (budgetHttpEnabled in listOf(true, false)) {
            for (renewalRetry in listOf(true, false)) {
                val requests = mutableListOf<HestiaRequest>()
                val api = HestiaDeviceExchangeApi { request ->
                    requests += request
                    when {
                        request.path == FeaturesPath && request.contractVersion == HestiaPresenceOnlyExchangeContract ->
                            features0133(presenceOnly = "true", renewalRetry = renewalRetry.toString())
                        request.path == FeaturesPath ->
                            features0103(budgetHttp = budgetHttpEnabled)
                        request.path == CapabilitiesPath ->
                            presenceOnlyCapabilities()
                        else -> error("Unexpected ${request.path}")
                    }
                }
                val auth = requireNotNull(api.probe(Session) { true })
                assertTrue("budgetHttp=$budgetHttpEnabled", auth.isPresenceOnly)
                assertTrue(auth.canPairDevice)
                assertTrue(auth.canReportPresence)
                assertTrue(auth.presenceResolved)
                assertFalse(auth.presenceUnsupported)
                assertTrue(auth.offersExchange)
                assertTrue(auth.pairsOwnSlot)
                assertFalse(auth.canAddReceipt)
                assertFalse(auth.canReadBudget)
                assertFalse(auth.hasDelegatedBudgetGrant)
                assertNull(auth.resolvedBudgetAccess())
                assertEquals(HestiaPresenceOnlyExchangeContract, auth.exchangeContract)
                assertEquals(renewalRetry, auth.supportsPresenceOnlyRenewalRetry)

                // Renewal retry check for presence-only uses the same 0.133.0 answer without a 0.126.0 probe.
                val countBeforeRenewalCheck = requests.size
                assertEquals(renewalRetry, api.supportsDeviceTokenRenewalRetry(auth) { true })
                assertEquals(countBeforeRenewalCheck, requests.size)
                assertTrue(requests.none { it.contractVersion == HestiaDeviceRenewalContract })
            }
        }
    }

    @Test
    fun olderServerAndMalformedFlagsFailClosedAndHidePresenceToggleWithoutErasingOptIn() = runTest {
        val unsupported0133Replies = listOf(
            // Older server omits device_token_presence_only.
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null}"""),
            // Explicit false.
            features0133(presenceOnly = "false", renewalRetry = "true"),
            // Malformed flag values.
            features0133(presenceOnly = "\"true\"", renewalRetry = "true"),
            features0133(presenceOnly = "1", renewalRetry = "true"),
            features0133(presenceOnly = "null", renewalRetry = "true"),
            features0133(presenceOnly = "{}", renewalRetry = "true"),
            features0133(presenceOnly = "[]", renewalRetry = "true"),
            // auth_contract < 2 or missing device_exchange / capabilities.
            HestiaResponse(200, """{"auth_contract":1,"features":["capabilities","device_exchange"],"qr_origin":null,"device_token_presence_only":true}"""),
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null,"device_token_presence_only":true}"""),
            HestiaResponse(200, """{"auth_contract":2,"features":["device_exchange"],"qr_origin":null,"device_token_presence_only":true}"""),
            // Malformed feature document fields.
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":7,"device_token_presence_only":true}"""),
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"budget_delegated_read":"true","device_token_presence_only":true}"""),
            HestiaResponse(200, "not-json"),
            HestiaResponse(404),
        )
        for ((index, reply) in unsupported0133Replies.withIndex()) {
            val api = HestiaDeviceExchangeApi { request ->
                when {
                    request.path == FeaturesPath && request.contractVersion == HestiaPresenceOnlyExchangeContract -> reply
                    request.path == FeaturesPath -> features0103(budgetHttp = false)
                    request.path == CapabilitiesPath -> presenceOnlyCapabilities()
                    else -> error("Unexpected ${request.path}")
                }
            }
            val auth = requireNotNull(api.probe(Session) { true })
            assertFalse("case $index", auth.isPresenceOnly)
            assertFalse("case $index", auth.canPairDevice)
            assertFalse("case $index", auth.canReportPresence)
            assertFalse("case $index", auth.presenceResolved)
            assertTrue("case $index", auth.presenceUnsupported)

            // Verify AlarmPresenceCoordinator hides the toggle without erasing an existing saved opt-in.
            val harness = createHarness(
                budgetHttpEnabled = false,
                features0133Reply = { reply },
            )
            harness.enrollmentStore.update {
                AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
            }
            harness.controller.bind(Session)
            harness.awaitState { !it.isChecking }
            harness.sync()
            assertFalse("case $index toggle hidden", harness.presence.ui.value.visible)
            assertFalse("case $index no requiresUpdate dead end", harness.controller.state.value.requiresUpdate)
            assertNull("case $index no pairing UI", harness.controller.state.value.ui)
            assertTrue("case $index opt-in preserved", harness.enrollmentStore.read().reporting)
            assertEquals("case $index home preserved", Home, harness.enrollmentStore.read().home)
        }
    }

    @Test
    fun temporaryProbeFailureDoesNotEraseSavedOptInRevokeTokenOrUnenrol() = runTest {
        var fail0133: (() -> HestiaResponse)? = null
        val harness = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-live", "slot-live"),
            budgetHttpEnabled = false,
            features0133Reply = { fail0133?.invoke() ?: features0133("true", "true") },
        )
        harness.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        harness.bindSettled()
        assertTrue(harness.presence.ui.value.visible)
        assertTrue(harness.presence.reportingIntent)
        assertEquals(1, harness.geofenceRegistrations)
        assertEquals(0, harness.geofenceClears)

        for (fault in listOf<() -> HestiaResponse>({ HestiaResponse(503) }, { throw HestiaFailure(HestiaFailureKind.Network) })) {
            fail0133 = fault
            harness.controller.refresh()
            harness.awaitState { !it.isChecking }
            harness.sync()
            assertTrue(harness.enrollmentStore.read().reporting)
            assertEquals(Home, harness.enrollmentStore.read().home)
            assertEquals("hdt1.synthetic-live", harness.installed()?.token)
            assertEquals(0, harness.revokeRequests.size)
            assertEquals(0, harness.geofenceClears)
            assertFalse(harness.controller.state.value.canPair)
            assertFalse(harness.controller.state.value.ui?.canPairAgain == true)
        }
    }

    @Test
    fun unchangedRequestsForReceiptOwnBudgetAndDelegatedBudgetAccounts() = runTest {
        data class AccountCase(
            val name: String,
            val capabilities: String,
            val replyOwner: String,
            val replyScope: String,
            val replyPermissions: List<String>,
            val expects087Probe: Boolean,
        )
        val cases = listOf(
            AccountCase(
                name = "receipt-only",
                capabilities = """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":null,"delegated_receipts":{"can_use":true,"permissions":["budget.receipts.add"]}}""",
                replyOwner = "ledger-owner",
                replyScope = "receipts",
                replyPermissions = listOf("budget.receipts.add"),
                expects087Probe = true,
            ),
            AccountCase(
                name = "own-budget",
                capabilities = """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":true,"can_use_receipts":true,"permissions":["budget.view","budget.receipts.add"]},"delegated_receipts":null}""",
                replyOwner = Actor,
                replyScope = "device",
                replyPermissions = listOf("budget.view", "budget.receipts.add"),
                expects087Probe = true,
            ),
            AccountCase(
                name = "delegated-budget",
                capabilities = """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":null,"delegated_receipts":null,"delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}}""",
                replyOwner = "ledger-owner",
                replyScope = "device",
                replyPermissions = listOf("budget.view"),
                expects087Probe = true,
            ),
        )
        for (case in cases) {
            val requests = mutableListOf<HestiaRequest>()
            val api = HestiaDeviceExchangeApi { request ->
                requests += request
                when (request.path) {
                    FeaturesPath -> HestiaResponse(
                        200,
                        """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":true,"device_token_renewal_retry":true}""",
                    )
                    CapabilitiesPath -> HestiaResponse(200, case.capabilities)
                    ExchangePath -> {
                        val optIn = request.body?.contains("presence_opt_in") == true
                        val perms = if (optIn) case.replyPermissions + HestiaPresenceReportPermission else case.replyPermissions
                        exchangeReply(
                            token = "hdt1.synthetic-${requests.size}",
                            tokenId = "slot-${requests.size}",
                            owner = case.replyOwner,
                            scope = case.replyScope,
                            permissions = perms,
                        )
                    }
                    else -> error("Unexpected ${request.path}")
                }
            }
            val auth = requireNotNull(api.probe(Session) { true })
            assertFalse(case.name, auth.isPresenceOnly)
            assertTrue(case.name, auth.canPairDevice)
            assertTrue(case.name, requests.none { it.contractVersion == HestiaPresenceOnlyExchangeContract })
            val expectedProbe = buildList {
                add(FeaturesPath to HestiaAlarmAckAllContract)
                if (case.expects087Probe) add(FeaturesPath to HestiaDelegatedBudgetContract)
                add(CapabilitiesPath to HestiaDelegatedBudgetContract)
            }
            assertEquals(case.name, expectedProbe, requests.map { it.path to it.contractVersion })

            // Exchange without opt-in -> 0.87.0; with opt-in -> 0.90.0; ended renewal -> 0.126.0.
            requests.clear()
            val plain = api.exchange(auth, "Vesta Android", presenceOptIn = false) { true } as HestiaDeviceExchangeResult.Issued
            assertEquals(case.name, HestiaDelegatedBudgetContract, requests.last().contractVersion)
            assertEquals(Json.parseToJsonElement("""{"device_name":"Vesta Android"}"""), Json.parseToJsonElement(requests.last().body!!))

            val optedIn = api.exchange(auth, "Vesta Android", presenceOptIn = true) { true } as HestiaDeviceExchangeResult.Issued
            assertEquals(case.name, HestiaAlarmPresenceContract, requests.last().contractVersion)
            assertEquals(Json.parseToJsonElement("""{"device_name":"Vesta Android","presence_opt_in":true}"""), Json.parseToJsonElement(requests.last().body!!))

            assertTrue(case.name, api.supportsDeviceTokenRenewalRetry(auth) { true })
            assertEquals(case.name, HestiaDeviceRenewalContract, requests.last().contractVersion)

            api.exchange(auth, "Vesta Android", prior = optedIn.credential.asExpired(), presenceOptIn = true) { true }
            assertEquals(case.name, HestiaDeviceRenewalContract, requests.last().contractVersion)
            assertNotNull(plain.credential.token)
            assertTrue(case.name, requests.none { it.contractVersion == HestiaPresenceOnlyExchangeContract })
        }

        // Failed 0.87.0 probe must not misclassify a delegated-budget account with presence.report as presence-only.
        val failed087Requests = mutableListOf<HestiaRequest>()
        val failed087Api = HestiaDeviceExchangeApi { request ->
            failed087Requests += request
            when {
                request.path == FeaturesPath && request.contractVersion == HestiaDelegatedBudgetContract -> HestiaResponse(503)
                request.path == FeaturesPath -> features0103(budgetHttp = true)
                // Without 0.87.0, hestia omits delegated_budget.
                request.path == CapabilitiesPath -> presenceOnlyCapabilities()
                else -> error("Unexpected ${request.path}")
            }
        }
        val failed087Auth = requireNotNull(failed087Api.probe(Session) { true })
        assertFalse(failed087Auth.isPresenceOnly)
        assertTrue(failed087Requests.none { it.contractVersion == HestiaPresenceOnlyExchangeContract })
    }

    @Test
    fun presenceOnlyTokenAdmissionRefusesExtraPermissionsForeignOwnerAndWrongScope() = runTest {
        val api = HestiaDeviceExchangeApi { request ->
            when {
                request.path == FeaturesPath && request.contractVersion == HestiaPresenceOnlyExchangeContract ->
                    features0133("true", "true")
                request.path == FeaturesPath -> features0103(budgetHttp = false)
                request.path == CapabilitiesPath -> presenceOnlyCapabilities()
                else -> error("Unexpected ${request.path}")
            }
        }
        val auth = requireNotNull(api.probe(Session) { true })
        assertTrue(auth.isPresenceOnly)

        val valid = presenceOnlyCredential("hdt1.synthetic-ok", "slot-ok")
        assertTrue(auth.admits(valid))
        assertEquals(emptySet<String>(), auth.receiptGrants(valid))
        assertFalse(auth.allowsBudget(valid))
        assertNotNull(storedPresenceCredential(HestiaDeviceCredentialRead.Found(valid)))

        val foreignOwner = credentialFromReply(
            owner = "other-owner",
            scope = "receipts",
            permissions = listOf(HestiaPresenceReportPermission),
        )
        assertFalse(auth.admits(foreignOwner))
        assertNull(storedPresenceCredential(HestiaDeviceCredentialRead.Found(foreignOwner)))

        val foreignActor = checkNotNull(
            HestiaDeviceCredential.fromExchange(
                HestiaSession(Origin, "other-user", "other-session"),
                Json.parseToJsonElement(
                    exchangeReply(
                        actor = "other-user",
                        owner = "other-user",
                        scope = "receipts",
                        permissions = listOf(HestiaPresenceReportPermission),
                    ).body,
                ).jsonObject,
            ),
        )
        assertFalse(auth.admits(foreignActor))

        val tooManyPerms = listOf(
            credentialFromReply(scope = "receipts", permissions = listOf(HestiaPresenceReportPermission, "budget.receipts.add")),
            credentialFromReply(scope = "device", permissions = listOf(HestiaPresenceReportPermission, "budget.view")),
            credentialFromReply(scope = "receipts", permissions = listOf(HestiaPresenceReportPermission, "budget.edit")),
            credentialFromReply(scope = "receipts", permissions = listOf(HestiaPresenceReportPermission, "household.view")),
            credentialFromReply(scope = "future", permissions = listOf(HestiaPresenceReportPermission)),
        )
        for (bad in tooManyPerms) {
            assertFalse("must reject ${bad.scope} ${bad.issuedPermissions}", auth.admits(bad))
        }

        // Exchange itself returns RejectedIssuance when server returns extra permissions or foreign owner.
        val badReplies = listOf(
            exchangeReply(owner = "foreign-owner", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission)),
            exchangeReply(owner = Actor, scope = "receipts", permissions = listOf(HestiaPresenceReportPermission, "budget.receipts.add")),
            exchangeReply(owner = Actor, scope = "receipts", permissions = listOf(HestiaPresenceReportPermission, "household.view")),
        )
        for (badReply in badReplies) {
            val rejectingApi = HestiaDeviceExchangeApi { badReply }
            val result = rejectingApi.exchange(auth, "Vesta Android", presenceOptIn = true) { true }
            assertTrue(result is HestiaDeviceExchangeResult.RejectedIssuance)
        }

        // Account without presence.report must not admit a presence-only token, while a budget/receipts token that
        // also carries presence.report stays admitted for budget/receipts as on master.
        val noPresenceAuth = HestiaDeviceAuthorization.decode(
            Session,
            Json.parseToJsonElement(
                """{"user":"$Actor","installation_permissions":[],"own_budget":{"can_view":true,"can_use_receipts":true,"permissions":["budget.view","budget.receipts.add"]},"delegated_receipts":null}""",
            ).jsonObject,
            budgetReadAdvertised = true,
        )
        assertFalse(noPresenceAuth.admits(valid))
        assertTrue(
            noPresenceAuth.admits(
                credentialFromReply(scope = "device", permissions = listOf("budget.view", HestiaPresenceReportPermission)),
            ),
        )
        assertTrue(
            noPresenceAuth.admits(
                credentialFromReply(scope = "receipts", permissions = listOf("budget.receipts.add", HestiaPresenceReportPermission)),
            ),
        )
        // A receipts/budget token without presence stays judged as today.
        assertTrue(
            noPresenceAuth.admits(
                credentialFromReply(scope = "device", permissions = listOf("budget.view", "budget.edit")),
            ),
        )
    }

    @Test
    fun presenceOnlyPairReportLiveRotationAndUnpair() = runTest {
        var exchangeCount = 0
        val harness = createHarness(
            budgetHttpEnabled = false,
            exchangeReply = { request ->
                when (++exchangeCount) {
                    1 -> exchangeReply("hdt1.synthetic-1", "slot-1", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
                    2 -> exchangeReply("hdt1.synthetic-2", "slot-1", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
                    else -> exchangeReply("hdt1.synthetic-3", "slot-2", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
                }
            },
        )
        harness.bindSettled()
        // Before turning reporting on: toggle is visible, pairing is hidden and blocked, no receipt/budget access.
        assertTrue(harness.presence.ui.value.visible)
        assertFalse(harness.presence.ui.value.optedIn)
        assertNull(harness.controller.state.value.ui)
        assertFalse(harness.controller.state.value.canPair)
        assertFalse(harness.controller.pair())
        assertTrue(harness.exchangeRequests.isEmpty())

        // Turn reporting on and set home: pairing appears under Away alarm, still no receipt/budget/scan/notice.
        harness.presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        harness.presence.setHomeHere()
        runCurrent()
        harness.controller.onPresenceStateChanged()
        val readyState = harness.controller.state.value
        assertNotNull(readyState.ui)
        val readyUi = requireNotNull(readyState.ui)
        assertTrue(readyUi.presenceOnly)
        assertFalse(readyUi.budgetOnly)
        assertFalse(readyUi.includesBudget)
        assertTrue(readyState.canPair)
        assertFalse(readyState.canReviewReceipts)
        assertFalse(readyState.canSubmitReceipt)
        assertFalse(readyState.canReadNativeBudget)
        assertFalse(readyState.budgetNeedsPairing)

        // Pair at 0.133.0 with presence_opt_in: true.
        assertTrue(harness.controller.pair())
        harness.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        harness.sync()
        val firstExchange = harness.exchangeRequests.single()
        assertEquals(HestiaPresenceOnlyExchangeContract, firstExchange.contractVersion)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","presence_opt_in":true}"""),
            Json.parseToJsonElement(firstExchange.body!!),
        )
        assertEquals("hdt1.synthetic-1", harness.installed()?.token)
        assertFalse(harness.controller.state.value.canReviewReceipts)
        assertFalse(harness.controller.state.value.canSubmitReceipt)
        assertFalse(harness.controller.state.value.canReadNativeBudget)
        assertNull(harness.controller.receiptInboxAccess())
        assertNull(harness.controller.receiptSubmissionAccess())
        assertNull(harness.controller.nativeBudgetAccess())

        // Report away with the presence-only token.
        harness.presence.onPlace(AlarmPlace.Away, listOf(checkNotNull(harness.enrollmentStore.read().homeId)))
        assertTrue(harness.presence.refreshFromWorker())
        assertEquals(listOf("hdt1.synthetic-1" to AlarmPlace.Away), harness.reportedPlaces)

        // Live rotation ("Pair again") keeps token_id and uses 0.133.0 with presence_opt_in: true.
        assertTrue(harness.controller.state.value.ui?.canPairAgain == true)
        assertTrue(harness.controller.pair())
        harness.awaitState { it.ui?.isBusy == false && it.ui.pairSucceeded == 2L }
        harness.sync()
        val secondExchange = harness.exchangeRequests.last()
        assertEquals(HestiaPresenceOnlyExchangeContract, secondExchange.contractVersion)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"hdt1.synthetic-1","presence_opt_in":true}"""),
            Json.parseToJsonElement(secondExchange.body!!),
        )
        assertEquals("hdt1.synthetic-2", harness.installed()?.token)
        assertEquals("slot-1", harness.installed()?.tokenId)

        // Unpair self-revokes even when budget HTTP is off, keeps reporting intent, and allows pairing again.
        harness.controller.unpair()
        harness.awaitState { it.ui?.status == HestiaDevicePairingStatus.NotPaired && it.canPair && !it.ui.isBusy }
        harness.sync()
        assertEquals(listOf("hdt1.synthetic-2"), harness.revokeRequests.map { it.bearerToken })
        assertNull(harness.installed())
        assertTrue(harness.presence.reportingIntent)
    }

    @Test
    fun presenceOnlyEndedRenewalAndLostRenewalAnswerRetry() = runTest {
        val ended = presenceOnlyCredential("hdt1.synthetic-ended", "slot-old").asExpired()
        val replies = ArrayDeque(
            listOf(
                exchangeReply("hdt1.synthetic-new-1", "slot-new", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission)),
                exchangeReply("hdt1.synthetic-new-2", "slot-new", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission)),
            ),
        )
        val harness = createHarness(
            initial = ended,
            budgetHttpEnabled = false,
            exchangeReply = { replies.removeFirst() },
        )
        harness.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        harness.bindSettled()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.pairSucceeded == 1L && !it.ui.isBusy }
        harness.sync()

        assertEquals(1, harness.exchangeRequests.size)
        assertEquals(HestiaPresenceOnlyExchangeContract, harness.exchangeRequests[0].contractVersion)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"hdt1.synthetic-ended","presence_opt_in":true}"""),
            Json.parseToJsonElement(harness.exchangeRequests[0].body!!),
        )
        assertEquals("slot-new", harness.installed()?.tokenId)
        assertNotEquals("slot-old", harness.installed()?.tokenId)
        assertTrue(harness.requests.none { it.contractVersion == HestiaDeviceRenewalContract })

        // Lost renewal answer retry on device_token_invalid reuses ended prior_token and keeps the same new token_id.
        val firstSuccessor = checkNotNull(harness.installed())
        assertEquals("hdt1.synthetic-ended", harness.store.readRenewalPrior(firstSuccessor)?.token)
        harness.controller.onTokenInvalid(firstSuccessor)
        harness.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.pairSucceeded == 2L && !it.ui.isBusy }
        harness.sync()

        assertEquals(2, harness.exchangeRequests.size)
        assertEquals(HestiaPresenceOnlyExchangeContract, harness.exchangeRequests[1].contractVersion)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"hdt1.synthetic-ended","presence_opt_in":true}"""),
            Json.parseToJsonElement(harness.exchangeRequests[1].body!!),
        )
        val retried = checkNotNull(harness.installed())
        assertEquals("slot-new", retried.tokenId)
        harness.store.confirmAccepted(Origin, retried.token)
        assertNull(harness.store.readRenewalPrior(retried))

        // When 0.133.0 reports device_token_renewal_retry = false, ended prior_token is NOT sent.
        val noRetryHarness = createHarness(
            initial = ended,
            budgetHttpEnabled = false,
            features0133Reply = { features0133("true", "false") },
        )
        noRetryHarness.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        noRetryHarness.bindSettled()
        noRetryHarness.controller.onCredentialExpired(fromPresenceReport = true)
        noRetryHarness.awaitState { !it.isChecking && it.ui?.isBusy != true }
        assertTrue(noRetryHarness.exchangeRequests.isEmpty())
        assertTrue(noRetryHarness.controller.hasExpiredDevice())
    }

    @Test
    fun presenceOnlyOptOutRevokesOnlineAndRetriesWhenOffline() = runTest {
        // 1. Online opt-out revokes directly (never sends 403 rotation).
        val online = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-live", "slot-live"),
            budgetHttpEnabled = false,
        )
        online.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        online.bindSettled()
        online.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        online.awaitWithdrawals(1)
        online.awaitState { it.ui == null && !it.isChecking }
        online.sync()

        assertTrue(online.exchangeRequests.isEmpty())
        assertEquals(listOf("hdt1.synthetic-live"), online.revokeRequests.map { it.bearerToken })
        assertNull(online.installed())
        assertFalse(online.presence.reportingIntent)
        assertFalse(online.enrollmentStore.read().withdrawPending)
        assertNull(online.enrollmentStore.read().home)
        assertTrue(online.store.readRevocations().credentials.isEmpty())

        // 2. Offline opt-out queues durable revoke and retries when back online.
        var offlineNow = true
        val offline = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-offline", "slot-offline"),
            budgetHttpEnabled = false,
            revokeReply = { if (offlineNow) throw HestiaUnsentRequestFailure() else HestiaResponse(200, """{"ok":true}""") },
        )
        offline.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        offline.bindSettled()
        offline.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        offline.awaitWithdrawals(1)
        offline.awaitState { it.ui == null && !it.isChecking }
        offline.sync()

        assertTrue(offline.exchangeRequests.isEmpty())
        assertNull(offline.installed())
        assertFalse(offline.presence.reportingIntent)
        assertEquals(listOf("hdt1.synthetic-offline"), offline.store.readRevocations().credentials.map { it.token })
        assertTrue(offline.scheduledRevocations > 0)

        // Back online: worker / foreground drain completes the revoke.
        offlineNow = false
        val pass = offline.store.coordinator.drain(offline.store, offline.api)
        assertTrue(pass.settled)
        assertTrue(offline.store.readRevocations().credentials.isEmpty())
        assertEquals(2, offline.revokeRequests.size)
    }

    @Test
    fun presenceOnlyOptOutWithEndedTokenClearsStoredTokenWithoutRenewalOr403Loop() = runTest {
        // 1. Online opt-out with ended token: server drops unused successor and answers 403 budget_forbidden.
        val online = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-ended", "slot-ended").asExpired(),
            budgetHttpEnabled = false,
            exchangeReply = { HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""") },
        )
        online.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        online.bindSettled()
        assertTrue(online.controller.hasExpiredDevice())

        online.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        online.awaitWithdrawals(1)
        online.awaitState { it.ui == null && !it.isChecking }
        online.sync()

        assertFalse(online.presence.reportingIntent)
        assertFalse(online.enrollmentStore.read().withdrawPending)
        assertNull(online.installed())
        assertFalse(online.controller.hasExpiredDevice())
        // Sent at most one opt-out drop without presence_opt_in, never enrolled.
        assertEquals(1, online.exchangeRequests.size)
        assertEquals(HestiaPresenceOnlyExchangeContract, online.exchangeRequests.single().contractVersion)
        assertNull(online.exchangeRequests.single().body?.jsonBody()?.get("presence_opt_in"))

        // Subsequent foreground and refresh never retry on 403 or enroll.
        online.controller.onAppForeground()
        online.controller.refresh()
        online.awaitState { !it.isChecking }
        assertEquals(1, online.exchangeRequests.size)
        assertNull(online.installed())

        // 2. Offline opt-out with ended token: keeps it durably marked opted out, does not loop in one foreground,
        //    and settles on the next foreground when the server answers 409 device_token_prior_invalid.
        var offlineDrop = true
        val offline = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-ended-off", "slot-ended-off").asExpired(),
            budgetHttpEnabled = false,
            exchangeReply = {
                if (offlineDrop) {
                    throw HestiaFailure(HestiaFailureKind.Network)
                } else {
                    HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""")
                }
            },
        )
        offline.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        offline.bindSettled()
        offline.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        offline.awaitWithdrawals(1)
        offline.awaitState { !it.isChecking && it.ui == null }
        offline.sync()
        // Stays stored and durably marked opted out; no loop within the same foreground.
        assertEquals("hdt1.synthetic-ended-off", offline.installed()?.token)
        assertTrue(offline.installed()?.presenceOptedOut == true)
        assertFalse(offline.presence.reportingIntent)
        assertTrue(offline.enrollmentStore.read().withdrawPending)
        assertEquals(1, offline.exchangeRequests.size)

        // Retrying access within the same foreground does not loop.
        offline.sync()
        assertEquals(1, offline.exchangeRequests.size)

        // Next foreground retries once; 409 device_token_prior_invalid settles and clears the stored ended token.
        offlineDrop = false
        offline.controller.onAppForeground()
        offline.awaitState { !it.isChecking && !it.hasExpiredDevice }
        offline.sync()
        assertNull(offline.installed())
        assertFalse(offline.controller.hasExpiredDevice())
        assertFalse(offline.enrollmentStore.read().withdrawPending)
        assertEquals(2, offline.exchangeRequests.size)
        assertTrue(offline.exchangeRequests.all { it.body?.jsonBody()?.get("presence_opt_in") == null })

        // 3. Cold foreground when already opted out with an ended presence-only token clears it without enrolling.
        val coldDropDone = CompletableDeferred<Unit>()
        val cold = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-ended-cold", "slot-ended-cold").asExpired(),
            budgetHttpEnabled = false,
            exchangeReply = {
                coldDropDone.complete(Unit)
                HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""")
            },
        )
        cold.enrollmentStore.update { AlarmEnrollment(reporting = false, account = Account) }
        cold.controller.onAppForeground()
        cold.bindSettled()
        realTimeout { coldDropDone.await() }
        cold.awaitState { it.ui == null && !it.isChecking && !it.hasExpiredDevice }
        assertFalse(cold.controller.hasExpiredDevice())
        assertNull(cold.installed())
        assertTrue(cold.exchangeRequests.all { it.body?.jsonBody()?.get("presence_opt_in") == null })
    }

    @Test
    fun permissionChangesHandleGainingBudgetOrReceiptsLosingPresenceAndManagerRemoval() = runTest {
        // 1. Presence-only account later gains delegated budget: cannot rotate in place, unpair + fresh pair succeeds without loop.
        var caps = presenceOnlyCapabilities()
        val upgrade = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-presence", "slot-presence"),
            budgetHttpEnabled = true,
            capabilitiesReply = { caps },
            exchangeReply = {
                exchangeReply(
                    token = "hdt1.synthetic-delegated",
                    tokenId = "slot-delegated",
                    owner = "ledger-owner",
                    scope = "device",
                    permissions = listOf("budget.view", HestiaPresenceReportPermission),
                )
            },
        )
        upgrade.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        upgrade.bindSettled()
        assertTrue(upgrade.controller.state.value.ui?.presenceOnly == true)
        assertTrue(upgrade.controller.state.value.ui?.canPairAgain == true)

        // Now gains delegated budget.
        caps = HestiaResponse(
            200,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":null,"delegated_receipts":null,"delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}}""",
        )
        upgrade.controller.refresh()
        upgrade.awaitState { !it.isChecking && it.budgetNeedsPairing }
        assertTrue(upgrade.controller.state.value.budgetNeedsUnpair)
        assertFalse(upgrade.controller.state.value.ui?.canPairAgain == true)
        assertFalse(upgrade.controller.pair())
        assertTrue(upgrade.exchangeRequests.isEmpty())

        upgrade.controller.unpair()
        upgrade.awaitState { it.ui?.status == HestiaDevicePairingStatus.NotPaired && it.canPair && !it.ui.isBusy }
        assertTrue(upgrade.controller.pair())
        upgrade.awaitState { it.canReadNativeBudget && !it.budgetNeedsPairing && it.ui?.isBusy != true }
        assertEquals(HestiaAlarmPresenceContract, upgrade.exchangeRequests.single().contractVersion)
        assertEquals("hdt1.synthetic-delegated", upgrade.installed()?.token)

        // 1b. Presence-only account later gains own receipts: cannot rotate in place, unpair + fresh pair succeeds without loop.
        var receiptCaps = presenceOnlyCapabilities()
        val receiptUpgrade = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-presence-r", "slot-presence-r"),
            budgetHttpEnabled = true,
            capabilitiesReply = { receiptCaps },
            exchangeReply = {
                exchangeReply(
                    token = "hdt1.synthetic-receipts",
                    tokenId = "slot-receipts",
                    owner = Actor,
                    scope = "receipts",
                    permissions = listOf("budget.receipts.add", HestiaPresenceReportPermission),
                )
            },
        )
        receiptUpgrade.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        receiptUpgrade.bindSettled()
        assertTrue(receiptUpgrade.controller.state.value.ui?.canPairAgain == true)
        receiptCaps = HestiaResponse(
            200,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":false,"can_use_receipts":true,"permissions":["budget.receipts.add"]},"delegated_receipts":null}""",
        )
        receiptUpgrade.controller.refresh()
        receiptUpgrade.awaitState { !it.isChecking && it.ui?.presenceOnly == false }
        assertFalse(receiptUpgrade.controller.state.value.ui?.canPairAgain == true)
        assertFalse(receiptUpgrade.controller.pair())
        receiptUpgrade.controller.unpair()
        receiptUpgrade.awaitState { it.ui?.status == HestiaDevicePairingStatus.NotPaired && it.canPair && !it.ui.isBusy }
        assertTrue(receiptUpgrade.controller.pair())
        receiptUpgrade.awaitState { it.canSubmitReceipt && it.ui?.isBusy != true }
        assertEquals(HestiaAlarmPresenceContract, receiptUpgrade.exchangeRequests.single().contractVersion)
        assertEquals("hdt1.synthetic-receipts", receiptUpgrade.installed()?.token)

        // 2. Presence-only account loses presence.report (even with budget HTTP off): token no longer admitted, enrollment cleared.
        caps = presenceOnlyCapabilities()
        val loss = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-p", "slot-p"),
            budgetHttpEnabled = false,
            capabilitiesReply = { caps },
        )
        loss.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        loss.bindSettled()
        assertTrue(loss.presence.ui.value.visible)
        caps = HestiaResponse(200, """{"user":"$Actor","installation_permissions":[],"own_budget":null,"delegated_receipts":null}""")
        loss.controller.refresh()
        loss.awaitState { !it.isChecking && !it.canReportPresence && it.presenceKnown }
        loss.sync()
        assertFalse(loss.presence.ui.value.visible)
        assertFalse(loss.presence.reportingIntent)
        assertNull(loss.enrollmentStore.read().home)

        // 3. Removed from the alarm by a manager: expired renewal must not enrol again by itself.
        val removed = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-removed", "slot-removed").asExpired(),
            budgetHttpEnabled = false,
            exchangeReply = { error("Must not auto-enroll a manager-removed presence-only phone") },
        )
        removed.enrollmentStore.update {
            AlarmEnrollment(
                reporting = true,
                home = Home,
                homeId = "home-1",
                account = Account,
                refusedToken = alarmAccountKey(Origin, "hdt1.synthetic-removed"),
                enrollAsked = false,
            )
        }
        removed.bindSettled()
        removed.controller.onCredentialExpired(fromPresenceReport = true)
        removed.awaitState { !it.isChecking && it.ui?.isBusy != true }
        assertTrue(removed.exchangeRequests.isEmpty())
        assertTrue(removed.presence.removed)

        // 4. Former delegate loses delegated budget and live-rotates into self-bound presence-only.
        val formerDelegate = credentialFromReply(
            token = "hdt1.synthetic-former-delegate",
            tokenId = "slot-rebind",
            owner = "former-owner",
            ownerKey = "B".repeat(43),
            scope = "device",
            permissions = listOf("budget.view", HestiaPresenceReportPermission),
        )
        val rebind = createHarness(
            initial = formerDelegate,
            budgetHttpEnabled = false,
            exchangeReply = {
                exchangeReply(
                    token = "hdt1.synthetic-rebound",
                    tokenId = "slot-rebind",
                    owner = Actor,
                    ownerKey = OwnerKey,
                    scope = "receipts",
                    permissions = listOf(HestiaPresenceReportPermission),
                )
            },
        )
        rebind.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        rebind.bindSettled()
        assertTrue(rebind.controller.state.value.ui?.presenceOnly == true)
        assertTrue(rebind.controller.pair())
        rebind.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.pairSucceeded == 1L && !it.ui.isBusy }
        assertEquals("hdt1.synthetic-rebound", rebind.installed()?.token)
        assertEquals(Actor, rebind.installed()?.owner)
        assertEquals(setOf(HestiaPresenceReportPermission), rebind.installed()?.issuedPermissions)
    }

    @Test
    fun signOutAndAccountSwitchDuring0133ProbeAndExchangeInstallNothingAndRevokeLateToken() = runTest {
        val otherSession = HestiaSession(Origin, "other-member", "synthetic-session-other")

        // 1. Sign-out and account switch during 0.133.0 probe.
        for (replacement in listOf(null, otherSession)) {
            val probeEntered = CompletableDeferred<Unit>()
            val probeRelease = CompletableDeferred<Unit>()
            val harness = createHarness(
                budgetHttpEnabled = false,
                features0133Reply = {
                    if (!probeEntered.isCompleted) {
                        probeEntered.complete(Unit)
                        probeRelease.await()
                    }
                    features0133("true", "true")
                },
                capabilitiesReply = { request ->
                    val user = if (request.bearerToken == otherSession.bearerToken) otherSession.user else Actor
                    HestiaResponse(200, """{"user":"$user","installation_permissions":[],"own_budget":null,"delegated_receipts":null}""")
                },
            )
            // First user has presence.report; second user has none.
            var firstCapabilities = true
            val api = HestiaDeviceExchangeApi { request ->
                when {
                    request.path == FeaturesPath && request.contractVersion == HestiaPresenceOnlyExchangeContract -> {
                        if (!probeEntered.isCompleted) {
                            probeEntered.complete(Unit)
                            probeRelease.await()
                        }
                        features0133("true", "true")
                    }
                    request.path == FeaturesPath -> features0103(budgetHttp = false)
                    request.path == CapabilitiesPath -> {
                        if (firstCapabilities) {
                            firstCapabilities = false
                            presenceOnlyCapabilities()
                        } else {
                            HestiaResponse(200, """{"user":"${otherSession.user}","installation_permissions":[],"own_budget":null,"delegated_receipts":null}""")
                        }
                    }
                    else -> error("Unexpected ${request.path}")
                }
            }
            val controller = HestiaDevicePairingController(
                backgroundScope,
                harness.store,
                harness.attemptStore,
                api,
                presenceIntent = { true },
                scheduleRevocations = {},
            )
            controller.bind(Session)
            realTimeout { probeEntered.await() }
            controller.bind(replacement)
            probeRelease.complete(Unit)
            realTimeout { controller.state.first { !it.isChecking } }
            assertFalse(controller.state.value.canPair)
            assertFalse(controller.state.value.canReportPresence)
            assertNull(controller.state.value.ui)
        }

        // 2. Sign-out and account switch during 0.133.0 exchange: late token is not installed and is revoked.
        for (replacement in listOf(null, otherSession)) {
            val exchangeEntered = CompletableDeferred<Unit>()
            val exchangeRelease = CompletableDeferred<Unit>()
            val lateRevoked = CompletableDeferred<String>()
            val harness = createHarness(
                budgetHttpEnabled = false,
                capabilitiesReply = { request ->
                    if (request.bearerToken == otherSession.bearerToken) {
                        HestiaResponse(200, """{"user":"${otherSession.user}","installation_permissions":[],"own_budget":null,"delegated_receipts":null}""")
                    } else {
                        presenceOnlyCapabilities()
                    }
                },
                exchangeReply = {
                    exchangeEntered.complete(Unit)
                    exchangeRelease.await()
                    exchangeReply("hdt1.synthetic-late", "slot-late", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
                },
                revokeReply = { request ->
                    request.bearerToken?.let { lateRevoked.complete(it) }
                    HestiaResponse(200, """{"ok":true}""")
                },
            )
            harness.enrollmentStore.update {
                AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
            }
            harness.bindSettled()
            assertTrue(harness.controller.pair())
            realTimeout { exchangeEntered.await() }
            if (replacement == null) harness.controller.beginSignOut()
            harness.controller.bind(replacement)
            exchangeRelease.complete(Unit)
            assertEquals("hdt1.synthetic-late", realTimeout { lateRevoked.await() })
            assertNull(harness.installed())
            assertEquals(listOf("hdt1.synthetic-late"), harness.revokeRequests.map { it.bearerToken })
            assertFalse(harness.controller.hasPairedDevice())
        }

        // 3. Opt-out while 0.133.0 exchange is in flight: late token is revoked, not rotated into 403.
        val optOutEntered = CompletableDeferred<Unit>()
        val optOutRelease = CompletableDeferred<Unit>()
        val optOutRevoked = CompletableDeferred<String>()
        val inFlightOptOut = createHarness(
            budgetHttpEnabled = false,
            exchangeReply = {
                optOutEntered.complete(Unit)
                optOutRelease.await()
                exchangeReply("hdt1.synthetic-opted-out", "slot-opted-out", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
            },
            revokeReply = { request ->
                request.bearerToken?.let { optOutRevoked.complete(it) }
                HestiaResponse(200, """{"ok":true}""")
            },
        )
        inFlightOptOut.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        inFlightOptOut.bindSettled()
        assertTrue(inFlightOptOut.controller.pair())
        realTimeout { optOutEntered.await() }
        inFlightOptOut.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        optOutRelease.complete(Unit)
        assertEquals("hdt1.synthetic-opted-out", realTimeout { optOutRevoked.await() })
        inFlightOptOut.awaitState { it.ui == null && !it.isChecking }
        assertNull(inFlightOptOut.installed())
        assertEquals(1, inFlightOptOut.exchangeRequests.size)
        assertEquals(listOf("hdt1.synthetic-opted-out"), inFlightOptOut.revokeRequests.map { it.bearerToken })
    }

    @Test
    fun losingOnlyPresenceKeepsReceiptsAndBudgetAdmittedWhileStoppingReportsAndNonPresenceOnlyMatchesMaster() = runTest {
        // P2-1a: Account with budget + receipts + presence token loses ONLY presence.report ->
        // token remains admitted for budget and receipts, while presence reporting stops and enrollment clears.
        var caps = HestiaResponse(
            200,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":true,"can_use_receipts":true,"permissions":["budget.view","budget.receipts.add"]},"delegated_receipts":null}""",
        )
        val combined = credentialFromReply(
            token = "hdt1.synthetic-combined",
            tokenId = "slot-combined",
            owner = Actor,
            scope = "device",
            permissions = listOf("budget.view", "budget.receipts.add", HestiaPresenceReportPermission),
        )
        val harness = createHarness(
            initial = combined,
            budgetHttpEnabled = true,
            capabilitiesReply = { caps },
        )
        harness.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        harness.bindSettled()
        assertTrue(harness.controller.state.value.canReadNativeBudget)
        assertTrue(harness.controller.state.value.canSubmitReceipt)
        assertTrue(harness.presence.ui.value.visible)

        // Lose only presence.report.
        caps = HestiaResponse(
            200,
            """{"user":"$Actor","installation_permissions":[],"own_budget":{"can_view":true,"can_use_receipts":true,"permissions":["budget.view","budget.receipts.add"]},"delegated_receipts":null}""",
        )
        harness.controller.refresh()
        harness.awaitState { !it.isChecking && !it.canReportPresence && it.presenceKnown }
        harness.sync()
        assertTrue(harness.controller.state.value.canReadNativeBudget)
        assertTrue(harness.controller.state.value.canSubmitReceipt)
        assertNotNull(harness.controller.nativeBudgetAccess())
        assertNotNull(harness.controller.receiptSubmissionAccess())
        assertFalse(harness.presence.ui.value.visible)
        assertFalse(harness.presence.reportingIntent)
        assertNull(harness.enrollmentStore.read().home)
        // Attempting to report after grant loss sends nothing.
        harness.presence.onPlace(AlarmPlace.Away, listOf("home-1"))
        assertTrue(harness.presence.refreshFromWorker())
        assertTrue(harness.reportedPlaces.isEmpty())

        // P2-1b: Non-presence-only accounts match master's canReportPresence & presenceResolved (no 0.133.0 probe).
        // Case 1: Ambiguous own + delegated viewable budgets (no receipts, has presence.report) keeps toggle visible.
        val ambiguousRequests = mutableListOf<HestiaRequest>()
        val ambiguousApi = HestiaDeviceExchangeApi { request ->
            ambiguousRequests += request
            when (request.path) {
                FeaturesPath -> HestiaResponse(
                    200,
                    """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":true}""",
                )
                CapabilitiesPath -> HestiaResponse(
                    200,
                    """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]},"delegated_receipts":null,"delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}}""",
                )
                else -> error("Unexpected ${request.path}")
            }
        }
        val ambiguous = requireNotNull(ambiguousApi.probe(Session) { true })
        assertFalse(ambiguous.isPresenceOnly)
        assertFalse(ambiguous.isPresenceOnlyCandidate)
        assertFalse(ambiguous.canPairDevice)
        assertTrue(ambiguous.canReportPresence)
        assertTrue(ambiguous.presenceResolved)
        assertFalse(ambiguous.presenceUnsupported)
        assertTrue(ambiguousRequests.none { it.contractVersion == HestiaPresenceOnlyExchangeContract })

        // Case 2: Own viewable budget with budget_native_read off, receipts view without add, and failed 0.87.0 probe.
        val noBudgetRead = HestiaDeviceAuthorization.decode(
            Session,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]},"delegated_receipts":null}""".jsonBody(),
            budgetReadAdvertised = false,
        )
        assertTrue(noBudgetRead.canReportPresence)
        assertTrue(noBudgetRead.presenceResolved)

        val receiptViewOnly = HestiaDeviceAuthorization.decode(
            Session,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":false,"can_use_receipts":true,"permissions":["budget.receipts.view"]},"delegated_receipts":null}""".jsonBody(),
            budgetReadAdvertised = false,
        )
        assertTrue(receiptViewOnly.canReportPresence)
        assertTrue(receiptViewOnly.presenceResolved)

        val failed087 = HestiaDeviceAuthorization.decode(
            Session,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":null,"delegated_receipts":null}""".jsonBody(),
            budgetReadAdvertised = true,
            exchangeContract = null,
        )
        assertTrue(failed087.canReportPresence)
        assertTrue(failed087.presenceResolved)
    }

    @Test
    fun freshPresenceOnlyPairRequiresReadinessWhileLiveRotationAndEndedRenewalNeedOnlyIntent() = runTest {
        // P2-2a: Fresh presence-only pair with intent on but no home (not ready) must NOT send exchange.
        var locationOk = true
        val noHome = createHarness(
            budgetHttpEnabled = false,
            locationGranted = { locationOk },
        )
        noHome.enrollmentStore.update { AlarmEnrollment(reporting = true, home = null, homeId = null, account = Account) }
        noHome.bindSettled()
        assertTrue(noHome.presence.reportingIntent)
        assertFalse(noHome.presence.enrollmentReady)
        assertNull(noHome.controller.state.value.ui)
        assertFalse(noHome.controller.state.value.canPair)
        assertFalse(noHome.controller.pair())
        assertTrue(noHome.exchangeRequests.isEmpty())

        // Even if called directly through a controller whose presenceReady is false while presenceIntent is true,
        // pairFresh refuses to enroll a silent phone.
        val directStore = HestiaDeviceCredentialStore(folder.newFolder(), TestKeys)
        val directAttempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val directExchanges = mutableListOf<HestiaRequest>()
        val directApi = HestiaDeviceExchangeApi { request ->
            when {
                request.path == FeaturesPath && request.contractVersion == HestiaPresenceOnlyExchangeContract ->
                    features0133("true", "true")
                request.path == FeaturesPath -> features0103(budgetHttp = false)
                request.path == CapabilitiesPath -> presenceOnlyCapabilities()
                request.path == ExchangePath -> {
                    directExchanges += request
                    exchangeReply("hdt1.synthetic-silent", "slot-silent")
                }
                else -> error("Unexpected ${request.path}")
            }
        }
        var readyFlag = true
        val directController = HestiaDevicePairingController(
            backgroundScope, directStore, directAttempts, directApi,
            presenceIntent = { true },
            presenceReady = { readyFlag },
            scheduleRevocations = {},
        )
        directController.bind(Session)
        realTimeout { directController.state.first { !it.isChecking && it.canPair } }
        // Readiness drops before pairFresh executes.
        readyFlag = false
        directController.pair()
        realTimeout { directController.state.first { it.ui == null || !it.ui.isBusy } }
        advanceUntilIdle()
        assertTrue(directExchanges.isEmpty())
        assertEquals(HestiaDeviceCredentialRead.Missing, directStore.readInstalled())

        // P2-2b: Live rotation of an existing presence-only token succeeds with intent on even when not ready (no location).
        locationOk = false
        val liveRotate = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-live", "slot-live"),
            budgetHttpEnabled = false,
            locationGranted = { locationOk },
            exchangeReply = {
                exchangeReply("hdt1.synthetic-live-2", "slot-live", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
            },
        )
        liveRotate.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        liveRotate.bindSettled()
        assertTrue(liveRotate.presence.reportingIntent)
        assertFalse(liveRotate.presence.enrollmentReady)
        assertTrue(liveRotate.controller.state.value.ui?.status == HestiaDevicePairingStatus.Paired)
        assertTrue(liveRotate.controller.state.value.ui?.canPairAgain == true)
        assertTrue(liveRotate.controller.pair())
        liveRotate.awaitState { it.ui?.isBusy == false && it.ui.pairSucceeded == 1L }
        assertEquals("hdt1.synthetic-live-2", liveRotate.installed()?.token)
        assertEquals("slot-live", liveRotate.installed()?.tokenId)

        // P2-2c: Renewal of an ended presence-only token succeeds with intent on even when not ready (no location).
        val endedRenew = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-ended", "slot-ended").asExpired(),
            budgetHttpEnabled = false,
            locationGranted = { false },
            exchangeReply = {
                exchangeReply("hdt1.synthetic-renewed", "slot-renewed", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
            },
        )
        endedRenew.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        endedRenew.bindSettled()
        assertTrue(endedRenew.presence.reportingIntent)
        assertFalse(endedRenew.presence.enrollmentReady)
        endedRenew.controller.onCredentialExpired(fromPresenceReport = true)
        endedRenew.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.pairSucceeded == 1L && !it.ui.isBusy }
        assertEquals("hdt1.synthetic-renewed", endedRenew.installed()?.token)
        assertEquals("slot-renewed", endedRenew.installed()?.tokenId)
    }

    @Test
    fun presenceOnlyOffersPairingOnlyWhenReadyRepublishesOnHomeAndPermissionAndKeepsUnpairWithToken() = runTest {
        // P2-3a: Without a token, intent on + location granted + no home hides section, canPair, and canResetAttempt;
        // setting home automatically republishes pairing (including canResetAttempt for an uncertain attempt).
        var locationOk = true
        val homeHarness = createHarness(
            budgetHttpEnabled = false,
            locationGranted = { locationOk },
        )
        // Seed an idle uncertain pairing attempt marker.
        val started = homeHarness.attemptStore.start(Origin, Actor) as HestiaPairingAttemptStart.Started
        started.lease.use { check(it.requireManualRecovery()) }

        homeHarness.bindSettled()
        homeHarness.presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        runCurrent()
        assertTrue(homeHarness.presence.reportingIntent)
        assertFalse(homeHarness.presence.enrollmentReady)
        assertNull(homeHarness.controller.state.value.ui)
        assertFalse(homeHarness.controller.state.value.canPair)
        assertFalse(homeHarness.controller.state.value.canResetAttempt)

        homeHarness.presence.setHomeHere()
        homeHarness.awaitState { it.ui != null && it.canResetAttempt }
        assertTrue(homeHarness.presence.enrollmentReady)
        assertNotNull(homeHarness.controller.state.value.ui)
        assertTrue(homeHarness.controller.state.value.ui?.presenceOnly == true)
        assertTrue(homeHarness.controller.state.value.canResetAttempt)

        // Resetting the uncertain attempt makes canPair true.
        homeHarness.controller.resetUncertainPairingAfterConfirmation()
        homeHarness.awaitState { it.canPair && !it.canResetAttempt }

        // P2-3b: Without a token, intent on + home saved + no location permission hides pairing;
        // granting permission and refreshing permissions automatically republishes pairing.
        locationOk = false
        val permHarness = createHarness(
            budgetHttpEnabled = false,
            locationGranted = { locationOk },
        )
        permHarness.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        permHarness.bindSettled()
        assertTrue(permHarness.presence.reportingIntent)
        assertFalse(permHarness.presence.enrollmentReady)
        assertNull(permHarness.controller.state.value.ui)
        assertFalse(permHarness.controller.state.value.canPair)
        assertFalse(permHarness.controller.state.value.canResetAttempt)

        locationOk = true
        permHarness.presence.refreshPermissions(fineGranted = true, backgroundGranted = true)
        permHarness.awaitState { it.ui != null && it.canPair }
        assertTrue(permHarness.presence.enrollmentReady)
        assertTrue(permHarness.controller.state.value.ui?.presenceOnly == true)

        // P2-3c: With a live token, losing readiness (location revoked) keeps Paired UI so Unpair stays available.
        locationOk = false
        val tokenHarness = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-paired", "slot-paired"),
            budgetHttpEnabled = false,
            locationGranted = { locationOk },
        )
        tokenHarness.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        tokenHarness.bindSettled()
        assertFalse(tokenHarness.presence.enrollmentReady)
        assertEquals(HestiaDevicePairingStatus.Paired, tokenHarness.controller.state.value.ui?.status)
        assertTrue(tokenHarness.controller.state.value.ui?.presenceOnly == true)
        tokenHarness.controller.unpair()
        tokenHarness.awaitState { it.ui == null && !it.isChecking }
        assertEquals(listOf("hdt1.synthetic-paired"), tokenHarness.revokeRequests.map { it.bearerToken })
    }

    @Test
    fun endedPresenceOnlyOfflineOptOutSurvivesRestartRetriesOnNextForegroundClearsOnUnsupportedAndNeverRenewsOnReEnable() = runTest {
        // P2-4a: Old stored credential JSON without "presence_opted_out" decodes cleanly with presenceOptedOut = false.
        val legacyRecord = buildJsonObject {
            put("origin", Origin.address)
            put("actor", Actor)
            put("owner", Actor)
            put("owner_key", OwnerKey)
            put("scope", "receipts")
            put("token_id", "slot-legacy")
            put("expires_at", "2035-01-02T03:04:05Z")
            put("issued_permissions", JsonArray(listOf(JsonPrimitive(HestiaPresenceReportPermission))))
            put("token", "hdt1.synthetic-legacy")
            put("expired", true)
        }
        val decodedLegacy = requireNotNull(HestiaDeviceCredential.restore(legacyRecord))
        assertTrue(decodedLegacy.expired)
        assertFalse(decodedLegacy.presenceOptedOut)

        // P2-4b: Offline opt-out durably marks the ended token, survives restart, never loops in one foreground,
        // and clears on restart once server answers 403 budget_forbidden (not on transient 503 or non-budget_forbidden 403).
        val sharedStoreDir = folder.newFolder()
        val sharedAttemptsDir = folder.newFolder()
        val firstStore = HestiaDeviceCredentialStore(sharedStoreDir, TestKeys)
        assertTrue(firstStore.save(presenceOnlyCredential("hdt1.synthetic-ended-restart", "slot-restart").asExpired()))
        val first = Harness(
            this,
            firstStore,
            FileHestiaDevicePairingAttemptStore(sharedAttemptsDir),
            budgetHttpEnabled = false,
            features0133Reply = { features0133("true", "true") },
            capabilitiesReply = { presenceOnlyCapabilities() },
            exchangeReply = { throw HestiaFailure(HestiaFailureKind.Network) },
            revokeReply = { HestiaResponse(200, """{"ok":true}""") },
        )
        first.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        first.bindSettled()
        first.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        first.awaitWithdrawals(1)
        first.awaitState { !it.isChecking && it.ui == null }
        first.sync()
        assertEquals(1, first.exchangeRequests.size)
        assertTrue(first.installed()?.presenceOptedOut == true)

        // App restart: new store and controller read the durable presenceOptedOut mark.
        var restartReply: HestiaResponse = HestiaResponse(503)
        val secondStore = HestiaDeviceCredentialStore(sharedStoreDir, TestKeys)
        val readAfterRestart = (secondStore.readInstalled() as? HestiaDeviceCredentialRead.Found)?.credential
        assertEquals("hdt1.synthetic-ended-restart", readAfterRestart?.token)
        assertTrue(readAfterRestart?.expired == true)
        assertTrue(readAfterRestart?.presenceOptedOut == true)

        val second = Harness(
            this,
            secondStore,
            FileHestiaDevicePairingAttemptStore(sharedAttemptsDir),
            budgetHttpEnabled = false,
            features0133Reply = { features0133("true", "true") },
            capabilitiesReply = { presenceOnlyCapabilities() },
            exchangeReply = { restartReply },
            revokeReply = { HestiaResponse(200, """{"ok":true}""") },
        )
        second.enrollmentStore.update { AlarmEnrollment(reporting = false, withdrawPending = true, account = Account) }
        second.bindSettled()
        // 503 does not clear the marked token and does not loop within this foreground.
        second.awaitExchanges(1)
        second.awaitState { !it.isChecking && it.hasExpiredDevice && it.ui?.isBusy != true }
        assertEquals(1, second.exchangeRequests.size)
        assertEquals("hdt1.synthetic-ended-restart", second.installed()?.token)
        assertTrue(second.installed()?.presenceOptedOut == true)
        second.sync()
        assertEquals(1, second.exchangeRequests.size)

        // Next foreground with 403 of a non-budget_forbidden code still does not clear,
        // and calling both controller.onAppForeground() and presence.onForeground() sends only one request.
        restartReply = HestiaResponse(403, """{"error":{"code":"other_forbidden"}}""")
        second.controller.onAppForeground()
        second.presence.onForeground()
        second.awaitExchanges(2)
        second.awaitState { !it.isChecking && it.hasExpiredDevice && it.ui?.isBusy != true }
        assertEquals(2, second.exchangeRequests.size)
        assertTrue(second.installed()?.presenceOptedOut == true)

        // Next foreground with 403 budget_forbidden settles and clears the ended token.
        restartReply = HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""")
        second.controller.onAppForeground()
        second.awaitExchanges(3)
        second.awaitState { !it.isChecking && !it.hasExpiredDevice }
        second.sync()
        assertEquals(3, second.exchangeRequests.size)
        assertNull(second.installed())
        assertFalse(second.enrollmentStore.read().withdrawPending)
        assertTrue(second.exchangeRequests.all {
            it.contractVersion == HestiaPresenceOnlyExchangeContract &&
                it.body?.jsonBody()?.get("presence_opt_in") == null
        })

        // P2-4c: Clearing at once when probe says unsupported OR no renewal retry; NOT clearing on temporary probe failure.
        for (reply in listOf(features0133("false", "true"), features0133("true", "false"))) {
            val clearNow = createHarness(
                initial = presenceOnlyCredential("hdt1.synthetic-clear-now", "slot-clear").asPresenceOptedOut(),
                budgetHttpEnabled = false,
                features0133Reply = { reply },
                exchangeReply = { error("Must not send exchange when unsupported or no renewal retry") },
            )
            clearNow.enrollmentStore.update { AlarmEnrollment(reporting = false, withdrawPending = true, account = Account) }
            clearNow.bindSettled()
            clearNow.awaitState { !it.isChecking && !it.hasExpiredDevice }
            clearNow.sync()
            assertNull(clearNow.installed())
            assertTrue(clearNow.exchangeRequests.isEmpty())
            assertFalse(clearNow.enrollmentStore.read().withdrawPending)
        }

        // Temporary 0.133.0 probe failure keeps the marked ended token until the probe succeeds on a later foreground.
        var probe503 = true
        val probeRetry = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-probe-retry", "slot-probe-retry").asPresenceOptedOut(),
            budgetHttpEnabled = false,
            features0133Reply = { if (probe503) HestiaResponse(503) else features0133("true", "true") },
            exchangeReply = { HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""") },
        )
        probeRetry.enrollmentStore.update { AlarmEnrollment(reporting = false, withdrawPending = true, account = Account) }
        probeRetry.bindSettled()
        assertEquals("hdt1.synthetic-probe-retry", probeRetry.installed()?.token)
        assertTrue(probeRetry.exchangeRequests.isEmpty())

        probe503 = false
        probeRetry.controller.onAppForeground()
        probeRetry.awaitState { !it.isChecking && !it.hasExpiredDevice }
        probeRetry.sync()
        assertEquals(1, probeRetry.exchangeRequests.size)
        assertNull(probeRetry.installed())

        // P2-4d: Turning reporting ON again while marked never renews the marked token with opt-in;
        // pairing runs a fresh pair (no prior_token).
        var reEnableDropOffline = true
        val reEnable = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-marked", "slot-marked").asExpired(),
            budgetHttpEnabled = false,
            exchangeReply = { request ->
                val body = request.body!!.jsonBody()
                if (body["prior_token"] != null) {
                    assertNull("Marked token must never be renewed with presence_opt_in", body["presence_opt_in"])
                    if (reEnableDropOffline) throw HestiaFailure(HestiaFailureKind.Network)
                    HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""")
                } else {
                    assertEquals(JsonPrimitive(true), body["presence_opt_in"])
                    exchangeReply("hdt1.synthetic-fresh-after-mark", "slot-fresh", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
                }
            },
        )
        reEnable.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        reEnable.bindSettled()
        reEnable.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        reEnable.awaitWithdrawals(1)
        reEnable.awaitState { !it.isChecking && it.ui == null }
        assertTrue(reEnable.installed()?.presenceOptedOut == true)

        // Turn reporting ON again and set home while still marked; foreground must NOT renew with presence_opt_in: true.
        reEnable.presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        reEnable.presence.setHomeHere()
        reEnable.awaitState { it.ui != null && it.canPair }
        reEnable.controller.onAppForeground()
        reEnable.awaitExchanges(2)
        reEnable.awaitState { !it.isChecking && it.ui?.isBusy != true }
        assertTrue(reEnable.installed()?.presenceOptedOut == true)
        assertTrue(reEnable.exchangeRequests.all { it.body?.jsonBody()?.get("presence_opt_in") == null })

        // While the drop still fails offline, a manual pair retries the drop (ignoring the once-per-foreground gate),
        // keeps the mark, and does not send a fresh pair yet.
        assertTrue(reEnable.controller.pair())
        reEnable.awaitExchanges(3)
        reEnable.awaitState { it.ui?.isBusy != true && it.canPair }
        assertTrue(reEnable.installed()?.presenceOptedOut == true)
        assertEquals(3, reEnable.exchangeRequests.size)
        assertTrue(reEnable.exchangeRequests.all { it.body?.jsonBody()?.get("prior_token") != null })

        // Once the server is reachable, tapping Pair phone again in the same foreground settles the drop (403)
        // and immediately proceeds to a fresh pair (no prior_token, presence_opt_in: true).
        reEnableDropOffline = false
        assertTrue(reEnable.controller.pair())
        reEnable.awaitExchanges(5)
        reEnable.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        assertEquals(5, reEnable.exchangeRequests.size)
        val dropRequest = reEnable.exchangeRequests[3]
        assertEquals(HestiaPresenceOnlyExchangeContract, dropRequest.contractVersion)
        assertEquals(JsonPrimitive("hdt1.synthetic-marked"), dropRequest.body?.jsonBody()?.get("prior_token"))
        assertNull(dropRequest.body?.jsonBody()?.get("presence_opt_in"))
        val freshRequest = reEnable.exchangeRequests[4]
        assertEquals(HestiaPresenceOnlyExchangeContract, freshRequest.contractVersion)
        assertNull(freshRequest.body?.jsonBody()?.get("prior_token"))
        assertEquals(JsonPrimitive(true), freshRequest.body?.jsonBody()?.get("presence_opt_in"))
        assertEquals("hdt1.synthetic-fresh-after-mark", reEnable.installed()?.token)
        assertFalse(reEnable.installed()?.presenceOptedOut == true)
    }

    @Test
    fun freshPairFinishesMarkedEndedOptOutDropFirstFor409AndNoRenewalRetryAndBlocksWhileDropFails() = runTest {
        // 1. 409 device_token_prior_invalid settles the drop and lets manual pair proceed in the same foreground.
        var dropFails = true
        val via409 = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-mark-409", "slot-409").asExpired(),
            budgetHttpEnabled = false,
            exchangeReply = { request ->
                val body = request.body!!.jsonBody()
                if (body["prior_token"] != null) {
                    assertNull(body["presence_opt_in"])
                    if (dropFails) HestiaResponse(503) else HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""")
                } else {
                    exchangeReply("hdt1.synthetic-fresh-409", "slot-fresh-409")
                }
            },
        )
        via409.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        via409.bindSettled()
        via409.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        via409.awaitWithdrawals(1)
        via409.awaitState { !it.isChecking && it.ui == null }
        assertTrue(via409.installed()?.presenceOptedOut == true)

        // Turn reporting back on in the same foreground without calling onAppForeground(); manual pair still tries drop.
        via409.presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        via409.presence.setHomeHere()
        via409.awaitState { it.ui != null && it.canPair }
        assertTrue(via409.controller.pair())
        via409.awaitExchanges(2)
        via409.awaitState { it.ui?.isBusy != true && it.canPair }
        assertTrue(via409.installed()?.presenceOptedOut == true)
        assertTrue(via409.exchangeRequests.all { it.body?.jsonBody()?.get("prior_token") != null })

        dropFails = false
        assertTrue(via409.controller.pair())
        via409.awaitExchanges(4)
        via409.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        assertEquals("hdt1.synthetic-fresh-409", via409.installed()?.token)
        assertEquals(
            listOf("hdt1.synthetic-mark-409", "hdt1.synthetic-mark-409", "hdt1.synthetic-mark-409", null),
            via409.exchangeRequests.map { it.body?.jsonBody()?.get("prior_token")?.let { el -> (el as JsonPrimitive).content } },
        )

        // 2. Server with device_token_renewal_retry = false clears the marked token locally and pairs fresh directly.
        val noRetry = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-mark-noretry", "slot-noretry").asPresenceOptedOut(),
            budgetHttpEnabled = false,
            features0133Reply = { features0133("true", "false") },
            exchangeReply = { request ->
                assertNull(request.body?.jsonBody()?.get("prior_token"))
                exchangeReply("hdt1.synthetic-fresh-noretry", "slot-fresh-noretry")
            },
        )
        noRetry.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        noRetry.bindSettled()
        noRetry.awaitState { !it.isChecking && !it.hasExpiredDevice && it.canPair }
        assertNull(noRetry.installed())
        assertTrue(noRetry.exchangeRequests.isEmpty())
        assertTrue(noRetry.controller.pair())
        noRetry.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        assertEquals("hdt1.synthetic-fresh-noretry", noRetry.installed()?.token)
    }

    @Test
    fun gainingBudgetOrReceiptsWhileEndedTokenMarkedProbes0133DropsSuccessorAndRevokes200Token() = runTest {
        val ownBudgetCaps = HestiaResponse(
            200,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":true,"can_use_receipts":true,"permissions":["budget.view","budget.receipts.add"]},"delegated_receipts":null}""",
        )

        // 1. Account gains budget/receipts while ended token is marked: probes 0.133.0, sends 0.133.0 drop (no opt-in),
        //    and clears on 403 budget_forbidden.
        val drop403 = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-upgraded-403", "slot-up-403").asPresenceOptedOut(),
            budgetHttpEnabled = true,
            capabilitiesReply = { ownBudgetCaps },
            exchangeReply = { HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""") },
        )
        drop403.enrollmentStore.update { AlarmEnrollment(reporting = false, withdrawPending = true, account = Account) }
        drop403.bindSettled()
        drop403.awaitExchanges(1)
        drop403.awaitState { !it.isChecking && !it.hasExpiredDevice }
        drop403.sync()
        assertNull(drop403.installed())
        assertFalse(drop403.enrollmentStore.read().withdrawPending)
        assertEquals(1, drop403.requests.count { it.path == FeaturesPath && it.contractVersion == HestiaPresenceOnlyExchangeContract })
        val req403 = drop403.exchangeRequests.single()
        assertEquals(HestiaPresenceOnlyExchangeContract, req403.contractVersion)
        assertEquals(JsonPrimitive("hdt1.synthetic-upgraded-403"), req403.body?.jsonBody()?.get("prior_token"))
        assertNull(req403.body?.jsonBody()?.get("presence_opt_in"))

        // 2. Server answers 200 with a newly issued budget token to the 0.133.0 drop: revokes it, then clears marked token.
        val drop200 = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-upgraded-200", "slot-up-200").asPresenceOptedOut(),
            budgetHttpEnabled = true,
            capabilitiesReply = { ownBudgetCaps },
            exchangeReply = {
                exchangeReply(
                    token = "hdt1.synthetic-unwanted-budget",
                    tokenId = "slot-unwanted",
                    owner = Actor,
                    scope = "device",
                    permissions = listOf("budget.view", "budget.receipts.add"),
                )
            },
        )
        drop200.enrollmentStore.update { AlarmEnrollment(reporting = false, withdrawPending = true, account = Account) }
        drop200.bindSettled()
        drop200.awaitExchanges(1)
        drop200.awaitState { !it.isChecking && !it.hasExpiredDevice }
        drop200.sync()
        assertNull(drop200.installed())
        assertEquals(listOf("hdt1.synthetic-unwanted-budget"), drop200.revokeRequests.map { it.bearerToken })
        assertTrue(drop200.store.readRevocations().credentials.isEmpty())
        assertEquals(HestiaPresenceOnlyExchangeContract, drop200.exchangeRequests.single().contractVersion)
        assertNull(drop200.exchangeRequests.single().body?.jsonBody()?.get("presence_opt_in"))

        // 3. If the 0.133.0 probe fails while the account has budget/receipts: keeps the mark, blocks fresh pair,
        //    does not loop in one foreground, and settles + pairs once the probe recovers on manual pair.
        var fail0133Probe = true
        val probeFail = createHarness(
            initial = presenceOnlyCredential("hdt1.synthetic-upgraded-fail", "slot-up-fail").asPresenceOptedOut(),
            budgetHttpEnabled = true,
            features0133Reply = { if (fail0133Probe) HestiaResponse(503) else features0133("true", "true") },
            capabilitiesReply = { ownBudgetCaps },
            exchangeReply = { request ->
                if (request.body?.jsonBody()?.get("prior_token") != null) {
                    HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""")
                } else {
                    exchangeReply(
                        token = "hdt1.synthetic-budget-paired",
                        tokenId = "slot-budget-paired",
                        owner = Actor,
                        scope = "device",
                        permissions = listOf("budget.view", "budget.receipts.add"),
                    )
                }
            },
        )
        probeFail.enrollmentStore.update { AlarmEnrollment(reporting = false, withdrawPending = true, account = Account) }
        probeFail.bindSettled()
        probeFail.awaitFeatures0133(1)
        probeFail.awaitState { !it.isChecking && it.hasExpiredDevice && it.ui?.isBusy != true }
        assertTrue(probeFail.installed()?.presenceOptedOut == true)
        assertTrue(probeFail.exchangeRequests.isEmpty())
        val probesAfterBind = probeFail.requests.count {
            it.path == FeaturesPath && it.contractVersion == HestiaPresenceOnlyExchangeContract
        }
        assertEquals(1, probesAfterBind)
        probeFail.sync()
        assertEquals(1, probeFail.requests.count {
            it.path == FeaturesPath && it.contractVersion == HestiaPresenceOnlyExchangeContract
        })

        // Manual pair while 0.133.0 probe still fails retries the probe, keeps the mark, and does not pair yet.
        assertTrue(probeFail.controller.pair())
        probeFail.awaitFeatures0133(2)
        probeFail.awaitState { it.ui?.isBusy != true && it.hasExpiredDevice }
        assertTrue(probeFail.installed()?.presenceOptedOut == true)
        assertTrue(probeFail.exchangeRequests.isEmpty())
        assertEquals(2, probeFail.requests.count {
            it.path == FeaturesPath && it.contractVersion == HestiaPresenceOnlyExchangeContract
        })

        // Probe recovers: manual pair in the same foreground drops the marked token at 0.133.0, then pairs budget normally.
        fail0133Probe = false
        assertTrue(probeFail.controller.pair())
        probeFail.awaitExchanges(2)
        probeFail.awaitState { it.canReadNativeBudget && it.ui?.isBusy != true }
        assertEquals(2, probeFail.exchangeRequests.size)
        assertEquals(HestiaPresenceOnlyExchangeContract, probeFail.exchangeRequests[0].contractVersion)
        assertEquals(JsonPrimitive("hdt1.synthetic-upgraded-fail"), probeFail.exchangeRequests[0].body?.jsonBody()?.get("prior_token"))
        assertEquals(HestiaDelegatedBudgetContract, probeFail.exchangeRequests[1].contractVersion)
        assertNull(probeFail.exchangeRequests[1].body?.jsonBody()?.get("prior_token"))
        assertEquals("hdt1.synthetic-budget-paired", probeFail.installed()?.token)

        // 4. Normal budget account with an unmarked ended budget token NEVER triggers a 0.133.0 probe.
        val normalBudget = createHarness(
            initial = credentialFromReply(
                token = "hdt1.synthetic-normal-ended",
                tokenId = "slot-normal",
                owner = Actor,
                scope = "device",
                permissions = listOf("budget.view"),
            ).asExpired(),
            budgetHttpEnabled = true,
            capabilitiesReply = { ownBudgetCaps },
        )
        normalBudget.bindSettled()
        assertTrue(normalBudget.requests.none { it.contractVersion == HestiaPresenceOnlyExchangeContract })
    }

    @Test
    fun managerRemovalOfUnusedPresenceOnlyRenewalSuccessor403RetiresTokenWithoutRepeatingAcrossForegrounds() = runTest {
        for (removalReply in listOf(
            HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}"""),
            HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}"""),
        )) {
            val harness = createHarness(
                initial = presenceOnlyCredential("hdt1.synthetic-ended-removed", "slot-rem").asExpired(),
                budgetHttpEnabled = false,
                exchangeReply = { request ->
                    if (request.body?.jsonBody()?.get("prior_token") != null) {
                        removalReply
                    } else {
                        exchangeReply("hdt1.synthetic-fresh-after-removal", "slot-fresh-rem")
                    }
                },
            )
            harness.enrollmentStore.update {
                AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
            }
            harness.bindSettled()

            // Foreground #1: sends the renewal once, receives 403 budget_forbidden / 409 prior_invalid,
            // marks removed and clears the ended token.
            harness.controller.onAppForeground()
            harness.awaitExchanges(1)
            harness.awaitState { !it.isChecking && !it.hasExpiredDevice && it.ui?.isBusy != true }
            harness.sync()
            assertEquals(1, harness.exchangeRequests.size)
            assertEquals(HestiaPresenceOnlyExchangeContract, harness.exchangeRequests.single().contractVersion)
            assertNull(harness.installed())
            assertFalse(harness.controller.hasExpiredDevice())
            assertTrue(harness.presence.removed)
            assertFalse(harness.presence.ui.value.reporting)

            // Foreground #2 (plus refresh): zero additional requests — two foregrounds, one request.
            harness.controller.onAppForeground()
            harness.presence.onForeground()
            harness.controller.refresh()
            harness.awaitState { !it.isChecking }
            harness.sync()
            assertEquals(1, harness.exchangeRequests.size)
            assertTrue(harness.presence.removed)

            // The person can turn reporting on again and pair afresh.
            harness.presence.onToggle(false, fineGranted = true, backgroundGranted = true)
            harness.presence.onToggle(true, fineGranted = true, backgroundGranted = true)
            harness.presence.setHomeHere()
            harness.awaitState { it.ui != null && it.canPair }
            assertFalse(harness.presence.removed)
            assertTrue(harness.controller.pair())
            harness.awaitExchanges(2)
            harness.awaitState { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
            harness.sync()
            assertEquals("hdt1.synthetic-fresh-after-removal", harness.installed()?.token)
            assertNull(harness.exchangeRequests[1].body?.jsonBody()?.get("prior_token"))
            assertEquals(JsonPrimitive(true), harness.exchangeRequests[1].body?.jsonBody()?.get("presence_opt_in"))
            assertTrue(harness.presence.ui.value.reporting)
        }
    }

    @Test
    fun formerDelegateRotationRebindingToMemberAnsweredAfterSignOutOrAccountSwitchRevokesNewToken() = runTest {
        val otherSession = HestiaSession(Origin, "other-member", "synthetic-session-other")
        for (replacement in listOf(null, otherSession)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val revokedLate = CompletableDeferred<String>()
            val formerDelegate = credentialFromReply(
                token = "hdt1.synthetic-former-delegate-late",
                tokenId = "slot-rebind-late",
                owner = "former-owner",
                ownerKey = "B".repeat(43),
                scope = "device",
                permissions = listOf("budget.view", HestiaPresenceReportPermission),
            )
            val harness = createHarness(
                initial = formerDelegate,
                budgetHttpEnabled = false,
                capabilitiesReply = { request ->
                    if (request.bearerToken == otherSession.bearerToken) {
                        HestiaResponse(200, """{"user":"${otherSession.user}","installation_permissions":[],"own_budget":null,"delegated_receipts":null}""")
                    } else {
                        presenceOnlyCapabilities()
                    }
                },
                exchangeReply = {
                    entered.complete(Unit)
                    release.await()
                    exchangeReply(
                        token = "hdt1.synthetic-rebound-late",
                        tokenId = "slot-rebind-late",
                        owner = Actor,
                        ownerKey = OwnerKey,
                        scope = "receipts",
                        permissions = listOf(HestiaPresenceReportPermission),
                    )
                },
                revokeReply = { request ->
                    if (request.bearerToken == "hdt1.synthetic-rebound-late") {
                        revokedLate.complete(request.bearerToken)
                    }
                    HestiaResponse(200, """{"ok":true}""")
                },
            )
            harness.enrollmentStore.update {
                AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
            }
            harness.bindSettled()
            assertTrue(harness.controller.pair())
            realTimeout { entered.await() }
            if (replacement == null) harness.controller.beginSignOut()
            harness.controller.bind(replacement)
            release.complete(Unit)

            assertEquals("hdt1.synthetic-rebound-late", realTimeout { revokedLate.await() })
            assertTrue("hdt1.synthetic-rebound-late" in harness.revokeRequests.map { it.bearerToken })
            assertNotEquals("hdt1.synthetic-rebound-late", harness.installed()?.token)
            assertFalse(harness.controller.hasPairedDevice())
        }
    }

    @Test
    fun budgetAndReceiptsAccountsWithMixedTokenKeepReportingAndSendNo0133ProbeWhenDeviceExchangeIsOff() = runTest {
        data class MixedCase(
            val name: String,
            val capabilities: String,
            val token: HestiaDeviceCredential,
        )
        val cases = listOf(
            MixedCase(
                name = "budget",
                capabilities = """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]},"delegated_receipts":null}""",
                token = credentialFromReply(
                    token = "hdt1.synthetic-mixed-budget",
                    tokenId = "slot-mixed-budget",
                    owner = Actor,
                    scope = "device",
                    permissions = listOf("budget.view", HestiaPresenceReportPermission),
                ),
            ),
            MixedCase(
                name = "receipts",
                capabilities = """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":false,"can_use_receipts":true,"permissions":["budget.receipts.add"]},"delegated_receipts":null}""",
                token = credentialFromReply(
                    token = "hdt1.synthetic-mixed-receipts",
                    tokenId = "slot-mixed-receipts",
                    owner = Actor,
                    scope = "receipts",
                    permissions = listOf("budget.receipts.add", HestiaPresenceReportPermission),
                ),
            ),
        )
        for (case in cases) {
            var baseOffersExchange = true
            val harness = createHarness(
                initial = case.token,
                budgetHttpEnabled = { baseOffersExchange },
                // Even if an older server omits device_token_presence_only, no 0.133.0 probe should run.
                features0133Reply = { HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null}""") },
                capabilitiesReply = { HestiaResponse(200, case.capabilities) },
            )
            harness.enrollmentStore.update {
                AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
            }
            harness.bindSettled()
            assertEquals(case.name, 1, harness.geofenceRegistrations)
            assertEquals(case.name, 0, harness.geofenceClears)

            // Base features answer now lacks device_exchange (budget/receipts HTTP off).
            baseOffersExchange = false
            harness.controller.refresh()
            harness.awaitState { !it.isChecking }
            harness.sync()

            assertTrue(
                "${case.name} must not send 0.133.0 probe",
                harness.requests.none { it.contractVersion == HestiaPresenceOnlyExchangeContract },
            )
            assertFalse(case.name, harness.controller.state.value.canReportPresence)
            assertFalse(case.name, harness.controller.state.value.presenceKnown)
            assertFalse(case.name, harness.controller.state.value.presenceUnsupported)
            assertEquals(case.name, case.token.token, harness.installed()?.token)
            assertEquals(case.name, 0, harness.geofenceClears)
            assertTrue(case.name, harness.presence.reportingIntent)

            // Away transition is still reported once with the stored mixed token.
            harness.presence.onPlace(AlarmPlace.Away, listOf(checkNotNull(harness.enrollmentStore.read().homeId)))
            assertTrue(case.name, harness.presence.refreshFromWorker())
            assertEquals(case.name, listOf(case.token.token to AlarmPlace.Away), harness.reportedPlaces)
        }
    }

    @Test
    fun accountThatLostReceiptsAndBudgetWithStoredMixedTokenStillReportsOnServerOlderThan0133() = runTest {
        val mixed = credentialFromReply(
            token = "hdt1.synthetic-lost-budget-mixed",
            tokenId = "slot-lost-budget",
            owner = Actor,
            scope = "device",
            permissions = listOf("budget.view", "budget.receipts.add", HestiaPresenceReportPermission),
        )
        val olderFeatures = HestiaResponse(
            200,
            """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null}""",
        )
        var caps = HestiaResponse(
            200,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":{"can_view":true,"can_use_receipts":true,"permissions":["budget.view","budget.receipts.add"]},"delegated_receipts":null}""",
        )
        val harness = createHarness(
            initial = mixed,
            budgetHttpEnabled = { true },
            features0133Reply = { olderFeatures },
            capabilitiesReply = { caps },
        )
        harness.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        harness.bindSettled()
        assertEquals(1, harness.geofenceRegistrations)
        assertEquals(0, harness.geofenceClears)

        // Account loses both receipts and budget on a server older than 0.133.0.
        caps = presenceOnlyCapabilities()
        harness.controller.refresh()
        harness.awaitState { !it.isChecking && it.presenceUnsupported }
        harness.sync()

        assertEquals(mixed.token, harness.installed()?.token)
        assertEquals(0, harness.geofenceClears)
        assertTrue(harness.presence.reportingIntent)
        harness.presence.onPlace(AlarmPlace.Away, listOf(checkNotNull(harness.enrollmentStore.read().homeId)))
        assertTrue(harness.presence.refreshFromWorker())
        assertEquals(listOf(mixed.token to AlarmPlace.Away), harness.reportedPlaces)

        // Cold start in the same state (already lost receipts and budget, stored mixed token, older server): still reports.
        val cold = createHarness(
            initial = mixed,
            budgetHttpEnabled = { true },
            features0133Reply = { olderFeatures },
            capabilitiesReply = { presenceOnlyCapabilities() },
        )
        cold.enrollmentStore.update {
            AlarmEnrollment(reporting = true, home = Home, homeId = "home-1", account = Account)
        }
        cold.bindSettled()
        assertTrue(cold.controller.state.value.presenceUnsupported)
        assertTrue(cold.presence.recoverGeofence(replace = false))
        assertEquals(1, cold.geofenceRegistrations)
        assertEquals(0, cold.geofenceClears)
        cold.presence.onPlace(AlarmPlace.Away, listOf(checkNotNull(cold.enrollmentStore.read().homeId)))
        assertTrue(cold.presence.refreshFromWorker())
        assertEquals(listOf(mixed.token to AlarmPlace.Away), cold.reportedPlaces)
    }

    private suspend fun TestScope.createHarness(
        initial: HestiaDeviceCredential? = null,
        budgetHttpEnabled: Boolean = false,
        locationGranted: () -> Boolean = { true },
        features0133Reply: suspend () -> HestiaResponse = { features0133("true", "true") },
        capabilitiesReply: suspend (HestiaRequest) -> HestiaResponse = { presenceOnlyCapabilities() },
        exchangeReply: suspend (HestiaRequest) -> HestiaResponse = {
            exchangeReply("hdt1.synthetic-issued", "slot-issued", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
        },
        revokeReply: suspend (HestiaRequest) -> HestiaResponse = { HestiaResponse(200, """{"ok":true}""") },
    ): Harness = createHarness(
        initial = initial,
        budgetHttpEnabled = { budgetHttpEnabled },
        locationGranted = locationGranted,
        features0133Reply = features0133Reply,
        capabilitiesReply = capabilitiesReply,
        exchangeReply = exchangeReply,
        revokeReply = revokeReply,
    )

    private suspend fun TestScope.createHarness(
        initial: HestiaDeviceCredential? = null,
        budgetHttpEnabled: () -> Boolean,
        locationGranted: () -> Boolean = { true },
        features0133Reply: suspend () -> HestiaResponse = { features0133("true", "true") },
        capabilitiesReply: suspend (HestiaRequest) -> HestiaResponse = { presenceOnlyCapabilities() },
        exchangeReply: suspend (HestiaRequest) -> HestiaResponse = {
            exchangeReply("hdt1.synthetic-issued", "slot-issued", scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))
        },
        revokeReply: suspend (HestiaRequest) -> HestiaResponse = { HestiaResponse(200, """{"ok":true}""") },
    ): Harness {
        val dir = folder.newFolder()
        val store = HestiaDeviceCredentialStore(dir, TestKeys)
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        if (initial != null) assertTrue(store.save(initial))
        return Harness(
            this, store, attempts, budgetHttpEnabled, features0133Reply, capabilitiesReply, exchangeReply, revokeReply,
            locationGranted,
        )
    }

    private class Harness(
        private val testScope: TestScope,
        val store: HestiaDeviceCredentialStore,
        val attemptStore: HestiaDevicePairingAttemptStore,
        budgetHttpEnabled: () -> Boolean,
        features0133Reply: suspend () -> HestiaResponse,
        capabilitiesReply: suspend (HestiaRequest) -> HestiaResponse,
        exchangeReply: suspend (HestiaRequest) -> HestiaResponse,
        revokeReply: suspend (HestiaRequest) -> HestiaResponse,
        locationGranted: () -> Boolean = { true },
    ) {
        constructor(
            testScope: TestScope,
            store: HestiaDeviceCredentialStore,
            attemptStore: HestiaDevicePairingAttemptStore,
            budgetHttpEnabled: Boolean,
            features0133Reply: suspend () -> HestiaResponse,
            capabilitiesReply: suspend (HestiaRequest) -> HestiaResponse,
            exchangeReply: suspend (HestiaRequest) -> HestiaResponse,
            revokeReply: suspend (HestiaRequest) -> HestiaResponse,
            locationGranted: () -> Boolean = { true },
        ) : this(
            testScope, store, attemptStore, { budgetHttpEnabled },
            features0133Reply, capabilitiesReply, exchangeReply, revokeReply, locationGranted,
        )
        val requests = mutableListOf<HestiaRequest>()
        val exchangeRequests = mutableListOf<HestiaRequest>()
        val revokeRequests = mutableListOf<HestiaRequest>()
        val reportedPlaces = mutableListOf<Pair<String, AlarmPlace>>()
        val enrollmentStore = MemoryAlarmEnrollmentStore()
        var geofenceRegistrations = 0
        var geofenceClears = 0
        var scheduledRevocations = 0
        val withdrawCompletions = MutableStateFlow(0)
        val exchangeCompletions = MutableStateFlow(0)
        val features0133Completions = MutableStateFlow(0)

        val api = HestiaDeviceExchangeApi { request ->
            requests += request
            when (request.path) {
                FeaturesPath -> when (request.contractVersion) {
                    HestiaPresenceOnlyExchangeContract -> try {
                        features0133Reply()
                    } finally {
                        features0133Completions.value++
                    }
                    HestiaDelegatedBudgetContract -> HestiaResponse(
                        200,
                        """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":true}""",
                    )
                    else -> features0103(budgetHttp = budgetHttpEnabled())
                }
                CapabilitiesPath -> capabilitiesReply(request)
                ExchangePath -> {
                    exchangeRequests += request
                    try {
                        exchangeReply(request)
                    } finally {
                        exchangeCompletions.value++
                    }
                }
                RevokePath -> {
                    revokeRequests += request
                    revokeReply(request)
                }
                else -> error("Unexpected ${request.path}")
            }
        }

        val presence = AlarmPresenceCoordinator(
            store = enrollmentStore,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean {
                    geofenceRegistrations++
                    onSettled(AlarmFenceResult.Registered)
                    return true
                }

                override fun clear() {
                    geofenceClears++
                }
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() {}
                override fun cancel() {}
                override fun deliverSoon() {}
            },
            locator = AlarmLocator { Home },
            reporter = AlarmPresenceReporter { cred, place, _ ->
                reportedPlaces += cred.token to place
                AlarmReportResult.Recorded
            },
            scope = testScope.backgroundScope,
            headlessCredential = { storedPresenceCredential(store.readInstalled()) },
            locationGranted = locationGranted,
            markCredentialExpired = { store.markExpired(it.origin, it.token) },
        )

        val controller = HestiaDevicePairingController(
            scope = testScope.backgroundScope,
            store = store,
            attemptStore = attemptStore,
            api = api,
            presenceIntent = { presence.reportingIntent },
            presenceReady = { presence.enrollmentReady },
            scheduleRevocations = { scheduledRevocations++ },
        ).also { pairing ->
            pairing.onUnpairing = { presence.onUnpairing() }
            pairing.onUnpairAbandoned = { presence.onUnpairAbandoned() }
            pairing.onUnpaired = { presence.onUnpaired() }
            pairing.onSignedOut = { presence.clearEnrollment() }
            pairing.presenceNeedsUnpair = { presence.ui.value.repair == AlarmRepair.PairAgain }
            pairing.presenceRemoved = { presence.removed }
            pairing.onPresenceRemoved = { presence.keepRemoved(it) }
            pairing.onPresenceTokenInstalled = {
                presence.follow(pairing, pairing.state.value)
                presence.onEnrolled()
            }
            presence.onPresenceReadinessChanged = { pairing.onPresenceStateChanged() }
            presence.withdrawPresence = {
                pairing.rotatePresence().also {
                    presence.follow(pairing, pairing.state.value)
                    withdrawCompletions.value++
                }
            }
            presence.enrollPresence = { begin -> pairing.enrollPresence(begin) }
        }

        suspend fun bindSettled() {
            controller.bind(Session)
            awaitState { !it.isChecking }
            sync()
        }

        fun sync() {
            presence.follow(controller, controller.state.value)
            testScope.runCurrent()
        }

        suspend fun awaitState(predicate: (HestiaDevicePairingState) -> Boolean) {
            realTimeout { controller.state.first(predicate) }
            testScope.advanceUntilIdle()
        }

        suspend fun awaitWithdrawals(count: Int) {
            realTimeout { withdrawCompletions.first { it >= count } }
            testScope.advanceUntilIdle()
        }

        suspend fun awaitExchanges(count: Int) {
            realTimeout { exchangeCompletions.first { it >= count } }
            testScope.advanceUntilIdle()
        }

        suspend fun awaitFeatures0133(count: Int) {
            realTimeout { features0133Completions.first { it >= count } }
            testScope.advanceUntilIdle()
        }

        suspend fun installed(): HestiaDeviceCredential? =
            (store.readInstalled() as? HestiaDeviceCredentialRead.Found)?.credential
    }

    private companion object {
        val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        const val Actor = "synthetic-member"
        val OwnerKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
        val Session = HestiaSession(Origin, Actor, "synthetic-installation-bearer")
        val Account = alarmAccountKey(Origin, Actor)
        val Home = requireNotNull(AlarmHome.of(10.0, 20.0))
        const val FeaturesPath = "/api/auth/features"
        const val CapabilitiesPath = "/api/me/capabilities"
        const val ExchangePath = "/api/auth/device-token"
        const val RevokePath = "/api/budget/receipts/device-token/revoke"

        val TestKeys = object : HestiaDeviceCredentialKeys {
            private val key: SecretKey = SecretKeySpec(ByteArray(32) { 9 }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }

        fun features0103(budgetHttp: Boolean): HestiaResponse {
            val features = if (budgetHttp) {
                """["capabilities","device_exchange","budget_native_read"]"""
            } else {
                """["capabilities"]"""
            }
            return HestiaResponse(
                200,
                """{"auth_contract":2,"features":$features,"qr_origin":null,"budget_native_edit":false,"budget_delegated_read":$budgetHttp,"receipt_device_group_detail":false,"receipt_device_evidence":false,"receipt_device_transaction_search":false}""",
            )
        }

        fun features0133(presenceOnly: String?, renewalRetry: String?): HestiaResponse = HestiaResponse(
            200,
            buildString {
                append("""{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null""")
                if (presenceOnly != null) append(""","device_token_presence_only":$presenceOnly""")
                if (renewalRetry != null) append(""","device_token_renewal_retry":$renewalRetry""")
                append("}")
            },
        )

        fun presenceOnlyCapabilities(): HestiaResponse = HestiaResponse(
            200,
            """{"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],"own_budget":null,"delegated_receipts":null}""",
        )

        fun exchangeReply(
            token: String = "hdt1.synthetic-token",
            tokenId: String = "slot-1",
            actor: String = Actor,
            owner: String = actor,
            ownerKey: String = OwnerKey,
            scope: String = "receipts",
            permissions: List<String> = listOf(HestiaPresenceReportPermission),
        ): HestiaResponse = HestiaResponse(
            200,
            buildJsonObject {
                put("token", token)
                put("token_id", tokenId)
                put("actor", actor)
                put("owner", owner)
                put("owner_key", ownerKey)
                put("scope", scope)
                put("issued_permissions", JsonArray(permissions.map(::JsonPrimitive)))
                put("expires_at", "2035-01-02T03:04:05Z")
            }.toString(),
        )

        fun credentialFromReply(
            token: String = "hdt1.synthetic-token",
            tokenId: String = "slot-1",
            owner: String = Actor,
            ownerKey: String = OwnerKey,
            scope: String = "receipts",
            permissions: List<String> = listOf(HestiaPresenceReportPermission),
        ): HestiaDeviceCredential = requireNotNull(
            HestiaDeviceCredential.fromExchange(
                Session,
                Json.parseToJsonElement(
                    exchangeReply(token, tokenId, Actor, owner, ownerKey, scope, permissions).body,
                ).jsonObject,
            ),
        )

        fun presenceOnlyCredential(token: String, tokenId: String): HestiaDeviceCredential =
            credentialFromReply(token = token, tokenId = tokenId, owner = Actor, scope = "receipts", permissions = listOf(HestiaPresenceReportPermission))

        fun String.jsonBody(): JsonObject = Json.parseToJsonElement(this).jsonObject

        suspend fun <T> realTimeout(block: suspend () -> T): T =
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5.seconds) { block() }
            }
    }
}
