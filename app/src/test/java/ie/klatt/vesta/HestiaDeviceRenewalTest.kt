package ie.klatt.vesta

import java.time.Instant
import java.time.YearMonth
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaDeviceRenewalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun supportsRenewalRetryRequires0126BooleanTrue() = runTest {
        suspend fun check(response: () -> HestiaResponse): Boolean {
            var seenContract: String? = null
            val api = HestiaDeviceExchangeApi { request ->
                seenContract = request.contractVersion
                response()
            }
            val result = api.supportsDeviceTokenRenewalRetry(Session) { true }
            assertEquals(HestiaDeviceRenewalContract, seenContract)
            return result
        }

        assertTrue(check { HestiaResponse(200, featuresJson(retry = "true")) })
        assertFalse(check { HestiaResponse(200, featuresJson(retry = "false")) })
        assertFalse(check { HestiaResponse(200, featuresJson(retry = null)) })
        assertFalse(check { HestiaResponse(200, featuresJson(retry = "\"true\"")) })
        assertFalse(check { HestiaResponse(200, featuresJson(retry = "TRUE")) })
        assertFalse(check { HestiaResponse(200, featuresJson(retry = "True")) })
        assertFalse(check { HestiaResponse(200, featuresJson(retry = "null")) })
        assertFalse(check { HestiaResponse(200, """{"auth_contract":1,"features":["capabilities","device_exchange"],"qr_origin":null,"device_token_renewal_retry":true}""") })
        assertFalse(check { HestiaResponse(503) })
        assertFalse(check { throw HestiaFailure(HestiaFailureKind.Network) })
        assertFalse(check { HestiaResponse(200, "not-json") })
        assertFalse(check { throw HestiaDeviceRequestFailure(403) })
        assertFalse(check { HestiaResponse(200, " ".repeat(33 * 1024)) })
        assertFalse(check { HestiaResponse(200, """{"features":["capabilities","device_exchange"],"qr_origin":null,"device_token_renewal_retry":true}""") })
        assertFalse(check { HestiaResponse(200, """{"auth_contract":2,"qr_origin":null,"device_token_renewal_retry":true}""") })
        assertFalse(check { HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null,"device_token_renewal_retry":true}""") })
        var cancelled = false
        try {
            check { throw kotlinx.coroutines.CancellationException("stop") }
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun exchangeAllowsNewTokenIdOnlyForEndedNotUnsettledPrior() = runTest {
        val ended = makeCredential("hdt1.synthetic-ended", tokenId = "slot-old", presence = true).asExpired()
        val unsettled = makeCredential("hdt1.synthetic-unsettled", tokenId = "slot-old", presence = true).asUnsettled()
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaDeviceExchangeApi { request ->
            requests += request
            HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = true))
        }
        val auth = authorization(api)

        val endedResult = api.exchange(auth, "Vesta Android", ended, presenceOptIn = true) { true }
        assertTrue(endedResult is HestiaDeviceExchangeResult.Issued)
        assertEquals(HestiaDeviceRenewalContract, requests.last().contractVersion)
        assertEquals(ended.token, requests.last().body?.jsonBody()?.get("prior_token")?.jsonPrimitive?.content)

        val unsettledResult = api.exchange(auth, "Vesta Android", unsettled, presenceOptIn = true) { true }
        assertTrue(unsettledResult is HestiaDeviceExchangeResult.RejectedIssuance)
        assertEquals(HestiaAlarmPresenceContract, requests.last().contractVersion)

        val wrongOwnerApi = HestiaDeviceExchangeApi {
            HestiaResponse(
                200,
                exchangeReply("hdt1.synthetic-wrong", tokenId = "slot-new", presence = true)
                    .replace(OwnerKey, "B".repeat(43)),
            )
        }
        val wrongOwner = wrongOwnerApi.exchange(auth, "Vesta Android", ended, presenceOptIn = true) { true }
        assertTrue(wrongOwner is HestiaDeviceExchangeResult.RejectedIssuance)
    }

    @Test
    fun credentialStoreKeepsRenewalPriorUntilConfirmedOrCleared() = runTest {
        val store = testStore()
        val prior = makeCredential("hdt1.synthetic-ended", tokenId = "slot-1", presence = true).asExpired()
        val successor = makeCredential("hdt1.synthetic-successor", tokenId = "slot-2", presence = true)
        val other = makeCredential("hdt1.synthetic-other", tokenId = "slot-3", presence = true)

        assertTrue(store.saveRenewalPrior(prior, successor))
        assertEquals(prior.token, store.readRenewalPrior(successor)?.token)
        assertTrue(store.readRenewalPrior(successor)?.expired == true)
        assertNull(store.readRenewalPrior(other))

        store.confirmAccepted(Origin, other.token)
        assertNotNull(store.readRenewalPrior(successor))

        store.confirmAccepted(Origin, successor.token)
        assertNull(store.readRenewalPrior(successor))

        assertTrue(store.saveRenewalPrior(prior, successor))
        assertTrue(store.save(successor))
        assertEquals(HestiaDeviceCredentialRemoval.Cleared, store.clearIfCurrent(successor))
        assertNull(store.readRenewalPrior(successor))
    }

    @Test
    fun transportCapturesUnauthorizedBodyOnReceiptAndBudgetReads() = runBlocking {
        val expired = """{"ok":false,"error":"device_token_expired"}"""
        val client = HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(401)
                .message("Unauthorized")
                .body(expired.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val transport = HttpsHestiaTransport(client)
        val checks = listOf(
            HestiaRequest(Origin, "POST", "/api/budget/receipts/list", "hdt1.synthetic", "{}", contractVersion = "0.74.0"),
            HestiaRequest(Origin, "POST", "/api/budget/receipts/confirm", "hdt1.synthetic", "{}", contractVersion = "0.74.0"),
            HestiaRequest(Origin, "POST", "/api/budget/receipts/confirm", "hdt1.synthetic", "{}", contractVersion = HestiaReceiptTransactionSearchContract.Search.version),
            HestiaRequest(Origin, "GET", MonthlyBudgetPath, "hdt1.synthetic"),
            HestiaRequest(Origin, "GET", "/api/budget/analytics/money", "hdt1.synthetic", contractVersion = "0.110.0"),
            HestiaRequest(Origin, "GET", "/api/budget/analytics/transactions", "hdt1.synthetic", query = mapOf("cursor" to "c"), contractVersion = "0.60.0"),
        )
        checks.forEach { request ->
            val response = transport.execute(request)
            assertEquals(401, response.status)
            assertEquals(expired, response.body)
        }
    }

    @Test
    fun presenceProbeSendsEmptyBodyWhenNoPlaceAndMapsDenials() = runTest {
        val bodies = mutableListOf<String?>()
        val responses = ArrayDeque(
            listOf(
                HestiaResponse(403, """{"ok":false,"error":"alarm_device_forbidden"}"""),
                HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}"""),
            ),
        )
        val api = HestiaAlarmPresenceApi { request ->
            bodies += request.body
            responses.removeFirst()
        }
        val bearer = AlarmReporterCredential(Origin, "hdt1.synthetic-ended", Account)
        assertEquals(AlarmReportResult.Refused, api.probeExpiredToken(bearer, place = null))
        assertEquals(AlarmReportResult.DeviceExpired, api.probeExpiredToken(bearer, place = AlarmPlace.Away))
        assertEquals(listOf("{}", """{"state":"away"}"""), bodies)
    }

    @Test
    fun foregroundRenewalReplacesEndedTokenOnceAndRequestsCurrentPlace() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = true)) },
            ),
            currentPlace = AlarmHome.of(10.0003, 20.0003),
        )
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal {
            !harness.isBusy() && harness.installed()?.expired == false &&
                !harness.controller.hasExpiredDevice() && harness.locatorCalls == 1
        }

        assertEquals(1, harness.exchangeBodies.size)
        val body = harness.exchangeBodies.single()
        assertEquals("hdt1.synthetic-old", body["prior_token"]?.jsonPrimitive?.content)
        assertEquals("true", body["presence_opt_in"]?.jsonPrimitive?.content)
        assertEquals("hdt1.synthetic-new", harness.installed()?.token)
        assertEquals("slot-new", harness.installed()?.tokenId)
        assertFalse(harness.installed()?.expired == true)
        assertEquals("hdt1.synthetic-old", harness.store.readRenewalPrior(checkNotNull(harness.installed()))?.token)
        assertEquals(1, harness.locatorCalls)
        assertEquals(AlarmPlace.Home, harness.enrollmentStore.read().lastPlace)
    }

    @Test
    fun aReceiptOutlivesTheRenewalOfItsTokenButNotARefusedOne() = runTest {
        for (renewed in listOf(true, false)) {
            var duringRenewal: () -> Unit = {}
            val harness = createHarness(
                initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true),
                exchangeResponses = mutableListOf(
                    {
                        duringRenewal()
                        if (renewed) {
                            HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = true))
                        } else {
                            HestiaResponse(403)
                        }
                    },
                ),
            )
            harness.bindReady()
            val login = checkNotNull(harness.controller.receiptSubmissionAccess()).sessionId
            assertTrue(harness.controller.mayAddReceipt(login))
            assertFalse("Another login did not start it", harness.controller.mayAddReceipt(login + 1))

            var asked = false
            duringRenewal = {
                asked = true
                assertNull(harness.controller.receiptSubmissionAccess())
                assertTrue("The renewal keeps it", harness.controller.mayAddReceipt(login))
            }
            harness.store.markExpired(Origin, "hdt1.synthetic-old")
            harness.controller.onCredentialExpired(fromPresenceReport = true)
            harness.awaitIdleRenewal { asked && !harness.isBusy() }

            assertEquals(renewed, harness.controller.receiptSubmissionAccess() != null)
            assertEquals(renewed, harness.controller.mayAddReceipt(login))
        }
    }

    @Test
    fun supersededRefreshInvokesOnCancelledAndNotVerifiedOrUnavailable() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true),
            capabilitiesGate = gate,
            exchangeResponses = mutableListOf(),
        )
        harness.controller.bind(Session)
        var verified = false
        var unavailable = false
        var cancelled = false
        harness.controller.refresh(
            onUnavailable = { unavailable = true },
            onVerified = { verified = true },
            onCancelled = { cancelled = true },
        )
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        gate.complete(Unit)
        harness.awaitIdleRenewal { cancelled && !harness.isBusy() }
        assertTrue(cancelled)
        assertFalse(verified)
        assertFalse(unavailable)
    }

    @Test
    fun onEnrolledDoesNotOverwriteUndeliveredPlace() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-live", tokenId = "slot-live", presence = true),
            exchangeResponses = mutableListOf(),
            currentPlace = AlarmHome.of(10.5000, 20.5000),
        )
        harness.bindReady()
        harness.presence.onPlace(AlarmPlace.Home, listOf("synthetic-home"))
        harness.presence.onEnrolled()
        runCurrent()

        assertEquals(0, harness.locatorCalls)
        assertEquals(AlarmPlace.Home, harness.enrollmentStore.read().lastPlace)
    }

    @Test
    fun backgroundDoesNotRenewAndFailedRenewalWaitsForNextForeground() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(503) },
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-recovered", tokenId = "slot-new", presence = true)) },
            ),
        )
        harness.inForeground = false
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitChecked()
        assertEquals(0, harness.exchangeBodies.size)

        harness.inForeground = true
        harness.controller.onAppForeground()
        harness.awaitIdleRenewal { harness.renewalProbes == 1 && !harness.isBusy() }
        assertEquals(1, harness.exchangeBodies.size)
        assertTrue(harness.controller.hasExpiredDevice())

        // Same foreground does not loop.
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitChecked()
        assertEquals(1, harness.exchangeBodies.size)

        // Next foreground retries once and succeeds.
        harness.controller.onAppForeground()
        harness.awaitIdleRenewal { harness.installed()?.expired == false }
        assertEquals(2, harness.exchangeBodies.size)
        assertEquals("hdt1.synthetic-recovered", harness.installed()?.token)
    }

    @Test
    fun coldStartForegroundOwedRenewsOnceAfterRefreshFindsEndedToken() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = true)) },
            ),
        )
        harness.controller.onAppForeground()
        harness.bindReady()
        harness.awaitIdleRenewal { harness.installed()?.expired == false }
        assertEquals(1, harness.exchangeBodies.size)
        assertEquals("hdt1.synthetic-new", harness.installed()?.token)
    }

    @Test
    fun pre0126ServerDoesNotSendEndedPriorToken() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            retryFlag = null,
            exchangeResponses = mutableListOf(),
        )
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal { harness.renewalProbes == 1 && !harness.isBusy() }
        assertEquals(0, harness.exchangeBodies.size)
        assertTrue(harness.controller.hasExpiredDevice())
    }

    @Test
    fun locallyRemovedPhoneRenewsWithoutOptInAndKeepsRemovedMarker() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                // Even if the server defensively echoed presence.report, the removal stays remembered.
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = true)) },
            ),
        )
        harness.enrollmentStore.update {
            it.copy(refusedToken = alarmAccountKey(Origin, "hdt1.synthetic-old"), enrollAsked = false)
        }
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal { harness.installed()?.expired == false }

        assertEquals(1, harness.exchangeBodies.size)
        assertNull(harness.exchangeBodies.single()["presence_opt_in"])
        assertTrue(harness.presence.removed)
        assertEquals(alarmAccountKey(Origin, "hdt1.synthetic-new"), harness.enrollmentStore.read().refusedToken)
        assertFalse(harness.presence.ui.value.reporting)
    }

    @Test
    fun droppedPresenceInRenewalReplyMarksPhoneRemoved() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = false)) },
            ),
        )
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal {
            !harness.isBusy() && harness.installed()?.expired == false && !harness.controller.hasExpiredDevice()
        }

        assertEquals("true", harness.exchangeBodies.single()["presence_opt_in"]?.jsonPrimitive?.content)
        assertTrue(harness.presence.removed)
        assertEquals(AlarmRepair.PairAgain, harness.presence.ui.value.repair)
        assertEquals(1, harness.exchangeBodies.size)
    }

    @Test
    fun budgetOrReceiptExpiryProbesPresenceFirst() = runTest {
        val refused = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true),
            probeResult = AlarmReportResult.Refused,
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = false)) },
            ),
        )
        refused.bindReady()
        refused.controller.onTokenExpired(checkNotNull(refused.installed()))
        refused.awaitIdleRenewal { refused.installed()?.token == "hdt1.synthetic-new" }
        assertEquals(1, refused.probeCalls)
        assertEquals(1, refused.exchangeBodies.size)
        assertNull(refused.exchangeBodies.single()["presence_opt_in"])
        assertTrue(refused.presence.removed)

        val stillEnrolled = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true),
            probeResult = AlarmReportResult.DeviceExpired,
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = true)) },
            ),
        )
        stillEnrolled.bindReady()
        stillEnrolled.controller.onTokenExpired(checkNotNull(stillEnrolled.installed()))
        stillEnrolled.awaitIdleRenewal { stillEnrolled.installed()?.token == "hdt1.synthetic-new" }
        assertEquals(1, stillEnrolled.probeCalls)
        assertEquals("true", stillEnrolled.exchangeBodies.single()["presence_opt_in"]?.jsonPrimitive?.content)
        assertFalse(stillEnrolled.presence.removed)

        val probeTransient = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true),
            probeResult = AlarmReportResult.Retry,
            exchangeResponses = mutableListOf(),
        )
        probeTransient.bindReady()
        probeTransient.controller.onTokenExpired(checkNotNull(probeTransient.installed()))
        probeTransient.awaitIdleRenewal { probeTransient.probeCalls == 1 && !probeTransient.isBusy() }
        assertEquals(1, probeTransient.probeCalls)
        assertEquals(0, probeTransient.exchangeBodies.size)
    }

    @Test
    fun priorInvalidFallsBackWithoutPriorOrPresenceOptIn() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-fresh", tokenId = "slot-fresh", presence = false)) },
            ),
        )
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal { harness.installed()?.token == "hdt1.synthetic-fresh" }

        assertEquals(2, harness.exchangeBodies.size)
        assertEquals("hdt1.synthetic-old", harness.exchangeBodies[0]["prior_token"]?.jsonPrimitive?.content)
        assertEquals("true", harness.exchangeBodies[0]["presence_opt_in"]?.jsonPrimitive?.content)
        assertNull(harness.exchangeBodies[1]["prior_token"])
        assertNull(harness.exchangeBodies[1]["presence_opt_in"])
        assertEquals("hdt1.synthetic-fresh", harness.installed()?.token)
        assertTrue(harness.presence.removed)
    }

    @Test
    fun forbiddenStopsAutoRenewalWithoutLoop() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""") },
            ),
        )
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal { harness.renewalProbes == 1 && !harness.isBusy() }
        assertEquals(1, harness.exchangeBodies.size)
        assertTrue(harness.controller.hasExpiredDevice())

        harness.controller.onAppForeground()
        harness.awaitChecked()
        assertEquals(1, harness.exchangeBodies.size)
    }

    @Test
    fun invalidUnusedSuccessorRetriesSavedEndedPriorOnceUntilAccepted() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-first", tokenId = "slot-first", presence = true)) },
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-retried", tokenId = "slot-first", presence = true)) },
            ),
        )
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal { harness.installed()?.token == "hdt1.synthetic-first" && !harness.isBusy() }
        val first = checkNotNull(harness.installed())
        assertEquals("hdt1.synthetic-first", first.token)

        harness.controller.onTokenInvalid(first)
        harness.awaitIdleRenewal { harness.installed()?.token == "hdt1.synthetic-retried" }
        assertEquals(2, harness.exchangeBodies.size)
        assertEquals("hdt1.synthetic-old", harness.exchangeBodies[1]["prior_token"]?.jsonPrimitive?.content)
        val retried = checkNotNull(harness.installed())
        assertEquals("hdt1.synthetic-retried", retried.token)

        // Once accepted, the saved ended prior is cleared so a later invalid does not replay it.
        harness.controller.confirmTokenAccepted(Origin, retried.token)
        harness.awaitIdleRenewal { harness.store.readRenewalPrior(retried) == null }
        assertNull(harness.store.readRenewalPrior(retried))
    }

    @Test
    fun budgetAndReceiptStoresForwardTokenDenialAndAcceptance() = runTest {
        val credential = makeCredential("hdt1.synthetic-active", tokenId = "slot-1", presence = false)
        val auth = authorization(HestiaDeviceExchangeApi { HestiaResponse(200) })
        val access = HestiaPairedDeviceAccess(credential, auth, generation = 1)
        val denials = mutableListOf<HestiaDeviceTokenDenial>()
        val accepted = mutableListOf<String>()

        val expiredBody = """{"ok":false,"error":"device_token_expired"}"""
        val invalidBody = """{"ok":false,"error":"device_token_invalid"}"""
        val budgetStore = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi { request ->
                if (request.path == MonthlyBudgetPath) HestiaResponse(401, expiredBody)
                else HestiaResponse(200, """{"ok":true,"categories":[]}""")
            },
            HestiaBudgetTransactionsApi { HestiaResponse(401, invalidBody) },
            currentAccess = { access },
            onDenied = {},
            onTokenDenied = { _, d -> denials += d },
            onTokenAccepted = { accepted += it.token },
        )
        budgetStore.open()
        runCurrent()
        assertEquals(listOf(HestiaDeviceTokenDenial.Expired), denials)

        val txStore = HestiaBudgetTransactionsStore(
            backgroundScope,
            loader = HestiaBudgetTransactionLoader { _, _, _ ->
                throw HestiaBudgetFailure(HestiaBudgetFailureKind.Unauthorized, HestiaDeviceTokenDenial.Invalid)
            },
            isScopeCurrent = { true },
            onDenied = {},
            onTokenDenied = { denials += it },
        )
        txStore.open(HestiaBudgetTransactionQuery(YearMonth.of(2026, 12), "PLN"))
        runCurrent()
        assertEquals(listOf(HestiaDeviceTokenDenial.Expired, HestiaDeviceTokenDenial.Invalid), denials)

        val inboxStore = HestiaReceiptInboxStore(
            backgroundScope,
            HestiaReceiptInboxApi { request ->
                if (request.path == "/api/auth/features") HestiaResponse(200, featuresJson("true"))
                else HestiaResponse(401, expiredBody)
            },
            currentAccess = { access },
            onDenied = {},
            onTokenDenied = { _, d -> denials += d },
            onTokenAccepted = { accepted += it.token },
        )
        inboxStore.open()
        runCurrent()
        assertEquals(
            listOf(
                HestiaDeviceTokenDenial.Expired,
                HestiaDeviceTokenDenial.Invalid,
                HestiaDeviceTokenDenial.Expired,
            ),
            denials,
        )

        val writeDenials = mutableListOf<HestiaDeviceTokenDenial>()
        var writeAccepted = 0
        val submissionStore = HestiaReceiptSubmissionStore(
            HestiaReceiptSubmissionApi(
                auth,
                credential,
                isCurrent = { true },
                transport = { HestiaResponse(401, expiredBody) },
            ),
            backgroundScope,
            initialText = "Synthetic Shop\nTOTAL 10.00 PLN",
            onTokenDenied = { writeDenials += it },
            onTokenAccepted = { writeAccepted++ },
        )
        submissionStore.readText()
        runCurrent()
        assertEquals(listOf(HestiaDeviceTokenDenial.Expired), writeDenials)
        assertEquals(0, writeAccepted)
        assertEquals(0, accepted.size)
    }

    @Test
    fun renewalPriorClearAndBudgetTransactionsAcceptanceAndPresenceEdgeCases() = runTest {
        val store = testStore()
        val prior = makeCredential("hdt1.synthetic-ended", tokenId = "slot-1", presence = true).asExpired()
        val successor = makeCredential("hdt1.synthetic-successor", tokenId = "slot-2", presence = true)
        val other = makeCredential("hdt1.synthetic-other", tokenId = "slot-3", presence = true)

        // Missing file paths
        store.confirmAccepted(Origin, successor.token)
        store.clearRenewalPrior(successor)
        assertNull(store.readRenewalPrior(successor))

        // Selective and unconditional clears
        assertTrue(store.saveRenewalPrior(prior, successor))
        store.clearRenewalPrior(other)
        assertNotNull(store.readRenewalPrior(successor))
        store.clearRenewalPrior(successor)
        assertNull(store.readRenewalPrior(successor))

        assertTrue(store.saveRenewalPrior(prior, successor))
        store.clearRenewalPrior(null)
        assertNull(store.readRenewalPrior(successor))

        // BudgetStore forwards nested transactions 401 expiry and confirms acceptance on 200 monthly budget
        val auth = authorization(HestiaDeviceExchangeApi { HestiaResponse(200) })
        val access = HestiaPairedDeviceAccess(successor, auth, generation = 1)
        val denials = mutableListOf<HestiaDeviceTokenDenial>()
        val accepted = mutableListOf<String>()
        val budgetStore = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi { request ->
                when (request.path) {
                    MonthlyBudgetPath -> HestiaResponse(
                        200,
                        """{"period":"2026-12","current_month":"2026-12","currency":"PLN","available_currencies":["PLN"],"summary":null,"pace":null,"category_spend":[]}""",
                    )
                    else -> HestiaResponse(200, """{"ok":true,"categories":[]}""")
                }
            },
            HestiaBudgetTransactionsApi { HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}""") },
            currentAccess = { access },
            onDenied = {},
            onTokenDenied = { _, d -> denials += d },
            onTokenAccepted = { accepted += it.token },
        )
        budgetStore.open()
        runCurrent()
        assertEquals(listOf(successor.token), accepted)
        assertEquals(listOf(HestiaDeviceTokenDenial.Expired), denials)

        // onEnrolled away classification, null/throwing locator, keepRemoved foreign account, lastKnownPlace
        val awayHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-live", tokenId = "slot-live", presence = true),
            currentPlace = AlarmHome.of(10.1000, 20.1000),
            exchangeResponses = mutableListOf(),
        )
        awayHarness.bindReady()
        awayHarness.presence.keepRemoved(AlarmReporterCredential(Origin, "hdt1.other", "other-account"))
        assertFalse(awayHarness.presence.removed)
        awayHarness.presence.onEnrolled()
        awayHarness.awaitIdleRenewal { awayHarness.enrollmentStore.read().lastPlace == AlarmPlace.Away }
        assertEquals(AlarmPlace.Away, awayHarness.presence.lastKnownPlace())

        val nullLocator = createHarness(
            initial = makeCredential("hdt1.synthetic-live-2", tokenId = "slot-live-2", presence = true),
            currentPlace = null,
            exchangeResponses = mutableListOf(),
        )
        nullLocator.bindReady()
        nullLocator.presence.onEnrolled()
        nullLocator.awaitIdleRenewal { nullLocator.locatorCalls == 1 }
        assertNull(nullLocator.enrollmentStore.read().lastPlace)
    }

    @Test
    fun renewalEdgeOutcomesAndInvalidFallbacks() = runTest {
        // RejectedIssuance / Network failure in renewExpired leave prior untouched
        val rejected = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, """{"token":"hdt1.bad","token_id":"slot-bad","actor":"other","owner":"other","owner_key":"$OwnerKey","scope":"device","expires_at":"2027-03-01T00:00:00Z","issued_permissions":["budget.view"]}""") },
            ),
        )
        rejected.bindReady()
        rejected.controller.onCredentialExpired(fromPresenceReport = true)
        rejected.awaitIdleRenewal { rejected.renewalProbes == 1 && !rejected.isBusy() }
        assertTrue(rejected.controller.hasExpiredDevice())

        val networkFail = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { throw HestiaFailure(HestiaFailureKind.Network) },
            ),
        )
        networkFail.bindReady()
        networkFail.controller.onCredentialExpired(fromPresenceReport = true)
        networkFail.awaitIdleRenewal { networkFail.renewalProbes == 1 && !networkFail.isBusy() }
        assertTrue(networkFail.controller.hasExpiredDevice())

        // 409 prior_invalid whose fresh exchange fails with 503 leaves prior expired
        val fallbackFail = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                { HestiaResponse(503) },
            ),
        )
        fallbackFail.bindReady()
        fallbackFail.controller.onCredentialExpired(fromPresenceReport = true)
        fallbackFail.awaitIdleRenewal { fallbackFail.exchangeBodies.size == 2 && !fallbackFail.isBusy() }
        assertTrue(fallbackFail.controller.hasExpiredDevice())

        // 409 prior_invalid whose fresh exchange throws HestiaFailure leaves prior expired
        val fallbackNet = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                { throw HestiaFailure(HestiaFailureKind.Network) },
            ),
        )
        fallbackNet.bindReady()
        fallbackNet.controller.onCredentialExpired(fromPresenceReport = true)
        fallbackNet.awaitIdleRenewal { fallbackNet.exchangeBodies.size == 2 && !fallbackNet.isBusy() }
        assertTrue(fallbackNet.controller.hasExpiredDevice())

        // onTokenInvalid without saved renewalPrior or in background just refreshes
        val live = createHarness(
            initial = makeCredential("hdt1.synthetic-live", tokenId = "slot-live", presence = true),
            exchangeResponses = mutableListOf(),
        )
        live.bindReady()
        val cred = checkNotNull(live.installed())
        live.inForeground = false
        live.controller.onTokenInvalid(cred)
        live.awaitChecked()
        assertEquals(0, live.exchangeBodies.size)
        live.inForeground = true
        live.controller.onTokenInvalid(cred)
        live.awaitChecked()
        assertEquals(0, live.exchangeBodies.size)
        // Stale credential ignored
        live.controller.onTokenExpired(makeCredential("hdt1.synthetic-stale", tokenId = "slot-s", presence = false))
        live.controller.onTokenInvalid(makeCredential("hdt1.synthetic-stale", tokenId = "slot-s", presence = false))
        live.awaitChecked()
        assertEquals(0, live.exchangeBodies.size)

        // 409 prior_invalid whose fresh exchange returns RejectedIssuance leaves prior expired
        val fallbackRejected = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                { HestiaResponse(200, """{"token":"hdt1.bad","token_id":"slot-bad","actor":"other","owner":"other","owner_key":"$OwnerKey","scope":"device","expires_at":"2027-03-01T00:00:00Z","issued_permissions":["budget.view"]}""") },
            ),
        )
        fallbackRejected.bindReady()
        fallbackRejected.controller.onCredentialExpired(fromPresenceReport = true)
        fallbackRejected.awaitIdleRenewal { fallbackRejected.exchangeBodies.size == 2 && !fallbackRejected.isBusy() }
        assertTrue(fallbackRejected.controller.hasExpiredDevice())

        // Renewal when reporting intent is off rotates away any unexpected presence.report
        val optOutHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-with-p", tokenId = "slot-p", presence = true)) },
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-no-p", tokenId = "slot-p", presence = false)) },
            ),
        )
        optOutHarness.enrollmentStore.update { it.copy(reporting = false) }
        optOutHarness.bindReady()
        optOutHarness.controller.onCredentialExpired(fromPresenceReport = true)
        optOutHarness.awaitIdleRenewal { optOutHarness.installed()?.token == "hdt1.synthetic-no-p" && !optOutHarness.isBusy() }
        assertEquals(2, optOutHarness.exchangeBodies.size)
        assertNull(optOutHarness.exchangeBodies[0]["presence_opt_in"])
        assertNull(optOutHarness.exchangeBodies[1]["presence_opt_in"])

        // onEnrolled handles a throwing locator cleanly
        var throwsOnce = true
        val throwingPresence = AlarmPresenceCoordinator(
            store = optOutHarness.enrollmentStore.apply {
                update { AlarmEnrollment(reporting = true, home = AlarmHome.of(10.0000, 20.0000), homeId = "h-throw", account = Account) }
            },
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean {
                    onSettled(AlarmFenceResult.Registered); return true
                }
                override fun clear() {}
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() {}
                override fun cancel() {}
                override fun deliverSoon() {}
            },
            locator = AlarmLocator { if (throwsOnce) { throwsOnce = false; error("gps off") } else null },
            reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Recorded },
            scope = backgroundScope,
            locationGranted = { true },
        )
        throwingPresence.onAccess(true, AlarmReporterCredential(Origin, "hdt1.tok", Account), paired = true, grantKnown = true, account = Account)
        throwingPresence.onEnrolled()
        runCurrent()
        assertFalse(throwsOnce)
        assertNull(optOutHarness.enrollmentStore.read().lastPlace)
    }

    @Test
    fun fallbackPriorInvalidDuringInvalidRetryKeepsRemovalMarkerOnFailure() = runTest {
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-first", tokenId = "slot-first", presence = true)) },
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                { HestiaResponse(503) },
            ),
        )
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal { harness.installed()?.token == "hdt1.synthetic-first" && !harness.isBusy() }
        val first = checkNotNull(harness.installed())

        harness.controller.onTokenInvalid(first)
        harness.awaitIdleRenewal { harness.exchangeBodies.size == 3 && !harness.isBusy() }

        assertEquals("hdt1.synthetic-first", harness.installed()?.token)
        assertTrue(harness.presence.removed)
        assertEquals(alarmAccountKey(Origin, "hdt1.synthetic-first"), harness.enrollmentStore.read().refusedToken)
        assertEquals("hdt1.synthetic-old", harness.exchangeBodies[1]["prior_token"]?.jsonPrimitive?.content)
        assertNull(harness.exchangeBodies[2]["prior_token"])
        assertNull(harness.exchangeBodies[2]["presence_opt_in"])
    }

    @Test
    fun missingExchangeContractSkipsAutoRenewalAndInvalidRetry() = runTest {
        val expiredHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            delegatedBudgetStatus = 503,
            exchangeResponses = mutableListOf(),
        )
        expiredHarness.bindReady()
        expiredHarness.controller.onCredentialExpired(fromPresenceReport = true)
        expiredHarness.awaitChecked()
        assertEquals(0, expiredHarness.exchangeBodies.size)
        assertFalse(expiredHarness.presence.removed)

        val first = makeCredential("hdt1.synthetic-first", tokenId = "slot-first", presence = true)
        val prior = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired()
        val invalidHarness = createHarness(
            initial = first,
            delegatedBudgetStatus = 503,
            exchangeResponses = mutableListOf(),
        )
        assertTrue(invalidHarness.store.saveRenewalPrior(prior, first))
        invalidHarness.bindReady()
        invalidHarness.controller.onTokenInvalid(first)
        invalidHarness.awaitChecked()
        assertEquals(0, invalidHarness.exchangeBodies.size)
        assertFalse(invalidHarness.presence.removed)
    }

    @Test
    fun rebindMidProbeOrMidExchangeDoesNotMarkRemovedOrLeaveRenewalPrior() = runTest {
        val otherSession = HestiaSession(Origin, "other-user", "session-bearer-other")
        lateinit var probeHarness: Harness
        probeHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true),
            probeResult = AlarmReportResult.Refused,
            onProbe = { probeHarness.controller.bind(otherSession) },
            exchangeResponses = mutableListOf(),
        )
        probeHarness.bindReady()
        probeHarness.controller.onTokenExpired(checkNotNull(probeHarness.installed()))
        probeHarness.awaitIdleRenewal { probeHarness.probeCalls == 1 && !probeHarness.isBusy() }
        assertNull(probeHarness.enrollmentStore.read().refusedToken)
        assertEquals(0, probeHarness.exchangeBodies.size)

        lateinit var exchangeHarness: Harness
        exchangeHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                {
                    exchangeHarness.controller.bind(otherSession)
                    HestiaResponse(200, exchangeReply("hdt1.synthetic-late", tokenId = "slot-late", presence = true))
                },
            ),
        )
        exchangeHarness.bindReady()
        exchangeHarness.controller.onCredentialExpired(fromPresenceReport = true)
        exchangeHarness.awaitIdleRenewal { exchangeHarness.exchangeBodies.size == 1 && !exchangeHarness.isBusy() }
        val late = makeCredential("hdt1.synthetic-late", tokenId = "slot-late", presence = true)
        assertNull(exchangeHarness.store.readRenewalPrior(late))
        assertEquals("hdt1.synthetic-old", exchangeHarness.installed()?.token)
    }

    @Test
    fun onTokenInvalidRespectsNeedsSignInGrantsStaleAndPendingAttempt() = runTest {
        val prior = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired()
        val first = makeCredential("hdt1.synthetic-first", tokenId = "slot-first", presence = true)

        // Pending attempt blocks invalid retry
        val pendingHarness = createHarness(
            initial = first,
            exchangeResponses = mutableListOf(),
        )
        assertTrue(pendingHarness.store.saveRenewalPrior(prior, first))
        assertTrue(pendingHarness.attemptStore.start(Origin, Actor) is HestiaPairingAttemptStart.Started)
        pendingHarness.bindReady()
        pendingHarness.controller.onTokenInvalid(first)
        pendingHarness.awaitIdleRenewal { !pendingHarness.controller.state.value.isChecking && pendingHarness.controller.state.value.ui?.isBusy != true }
        assertEquals(0, pendingHarness.exchangeBodies.size)

        // grantsStale blocks invalid retry
        val staleHarness = createHarness(
            initial = first,
            exchangeResponses = mutableListOf(),
        )
        assertTrue(staleHarness.store.saveRenewalPrior(prior, first))
        staleHarness.bindReady()
        staleHarness.capabilitiesStatus = 403
        staleHarness.controller.refresh()
        staleHarness.awaitIdleRenewal { !staleHarness.controller.state.value.isChecking && staleHarness.controller.state.value.ui?.isBusy != true }
        staleHarness.controller.onTokenInvalid(first)
        staleHarness.awaitIdleRenewal { !staleHarness.controller.state.value.isChecking && staleHarness.controller.state.value.ui?.isBusy != true }
        assertEquals(0, staleHarness.exchangeBodies.size)

        // needsSignIn blocks invalid retry
        val signInHarness = createHarness(
            initial = first,
            exchangeResponses = mutableListOf(),
        )
        assertTrue(signInHarness.store.saveRenewalPrior(prior, first))
        signInHarness.bindReady()
        signInHarness.capabilitiesStatus = 401
        signInHarness.controller.refresh()
        signInHarness.awaitIdleRenewal { !signInHarness.controller.state.value.isChecking && signInHarness.controller.state.value.ui?.isBusy != true }
        signInHarness.controller.onTokenInvalid(first)
        signInHarness.awaitIdleRenewal { !signInHarness.controller.state.value.isChecking && signInHarness.controller.state.value.ui?.isBusy != true }
        assertEquals(0, signInHarness.exchangeBodies.size)
    }

    @Test
    fun presenceUnrecognizedTriggersInvalidRetryAndReadPriorChecksOwnerAndToken() = runTest {
        val store = testStore()
        val first = makeCredential("hdt1.synthetic-first", tokenId = "slot-first", presence = true)
        val sameToken = makeCredential("hdt1.synthetic-first", tokenId = "slot-first", presence = true)
        assertTrue(store.saveRenewalPrior(sameToken, first))
        assertNull(store.readRenewalPrior(first))

        val prior = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired()
        val harness = createHarness(
            initial = prior,
            reportResult = AlarmReportResult.Unrecognized,
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-first", tokenId = "slot-first", presence = true)) },
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-retried", tokenId = "slot-first", presence = true)) },
            ),
        )
        var invalidCalls = 0
        harness.presence.onTokenInvalid = { bearer ->
            invalidCalls++
            harness.controller.onTokenInvalid(bearer)
        }
        harness.bindReady()
        harness.controller.onCredentialExpired(fromPresenceReport = true)
        harness.awaitIdleRenewal { harness.installed()?.token == "hdt1.synthetic-first" && !harness.isBusy() }
        harness.presence.onPlace(AlarmPlace.Home)
        assertTrue(harness.presence.refreshFromWorker())
        assertEquals(
            "expected invalidCalls=1, reportCalls=${harness.reportCalls}, lastPlace=${harness.enrollmentStore.read().lastPlace}, homeId=${harness.enrollmentStore.read().homeId}, expired=${harness.controller.hasExpiredDevice()}",
            1,
            invalidCalls,
        )
        harness.awaitIdleRenewal { harness.installed()?.token == "hdt1.synthetic-retried" }
        assertEquals(2, harness.exchangeBodies.size)
        assertEquals("hdt1.synthetic-old", harness.exchangeBodies[1]["prior_token"]?.jsonPrimitive?.content)
    }

    @Test
    fun expiredProbeAdmissionAndPriorMapAndLate409AndRemovalFailure() = runTest {
        // 1. authorizeExpiredProbe admits only the exact installed expired bearer with matching pre-suspension revision
        val storeDir = folder.newFolder()
        val store = HestiaDeviceCredentialStore(storeDir, TestKeys, guardsTransport = true)
        val live = makeCredential("hdt1.synthetic-probe-live", tokenId = "slot-p", presence = true)
        val second = makeCredential("hdt1.synthetic-probe-second", tokenId = "slot-p", presence = true)
        assertTrue(store.save(live))
        assertTrue(store.markExpired(Origin, live.token))
        val preRevision = store.coordinator.admission.get().revision
        val staleRevisionRequest = HestiaRequest(
            Origin, "POST", HestiaAlarmPresencePath, live.token, "{}",
            allowExpiredPresenceProbe = true, expiredProbeRevision = preRevision - 1,
        )
        var deniedStaleRevision = false
        try {
            HestiaDeviceTransportAdmission.verify(staleRevisionRequest)
        } catch (failure: HestiaFailure) {
            deniedStaleRevision = failure.kind == HestiaFailureKind.Forbidden
        }
        assertTrue(deniedStaleRevision)
        val expiredRequest = HestiaRequest(
            Origin, "POST", HestiaAlarmPresencePath, live.token, "{}",
            allowExpiredPresenceProbe = true, expiredProbeRevision = preRevision,
        )
        val proof = checkNotNull(HestiaDeviceTransportAdmission.verify(expiredRequest))
        assertTrue(proof.current())
        val normalRequest = HestiaRequest(Origin, "POST", HestiaAlarmPresencePath, live.token, "{}")
        var deniedNormal = false
        try {
            HestiaDeviceTransportAdmission.verify(normalRequest)
        } catch (failure: HestiaFailure) {
            deniedNormal = failure.kind == HestiaFailureKind.Forbidden
        }
        assertTrue(deniedNormal)
        store.coordinator.invalidate()
        assertFalse(proof.current())

        // 2. Map-backed renewalPrior preserves active bearer's prior even past FIFO cap
        val prior = makeCredential("hdt1.synthetic-map-prior", tokenId = "slot-0", presence = true).asExpired()
        assertTrue(store.saveRenewalPrior(prior, live))
        assertTrue(store.saveRenewalPrior(prior, second))
        for (i in 1..5) {
            val extra = makeCredential("hdt1.synthetic-extra-$i", tokenId = "slot-e$i", presence = true)
            assertTrue(store.saveRenewalPrior(prior, extra))
        }
        assertEquals(prior.token, store.readRenewalPrior(live)?.token)
        // Corrupting the installed record while the map is full aborts staging without evicting live's prior
        val installDir = java.io.File(storeDir, "hestia-device-installed.v2")
        val recordFile = checkNotNull(installDir.listFiles()?.firstOrNull { it.name.startsWith("record-") })
        val savedBytes = recordFile.readBytes()
        recordFile.writeBytes(byteArrayOf(2, 0, 1, 2))
        assertFalse(store.saveRenewalPrior(prior, makeCredential("hdt1.synthetic-overflow", tokenId = "slot-ov", presence = true)))
        recordFile.writeBytes(savedBytes)
        assertEquals(prior.token, store.readRenewalPrior(live)?.token)
        store.clearRenewalPrior(second)
        assertNull(store.readRenewalPrior(second))

        // 3. Failed marker write after refused probe aborts exchange before sending
        val probeFailHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-old-p", tokenId = "slot-old", presence = true),
            probeResult = AlarmReportResult.Refused,
            exchangeResponses = mutableListOf(),
        )
        probeFailHarness.controller.onPresenceRemoved = { false }
        probeFailHarness.bindReady()
        probeFailHarness.controller.onTokenExpired(checkNotNull(probeFailHarness.installed()))
        probeFailHarness.awaitIdleRenewal { probeFailHarness.probeCalls == 1 && !probeFailHarness.isBusy() }
        assertEquals(0, probeFailHarness.exchangeBodies.size)

        // 3. Late 409 prior_invalid after rebind does not mark removed or send fallback exchange
        val otherSession = HestiaSession(Origin, "other-user", "session-bearer-other")
        lateinit var late409Harness: Harness
        late409Harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                {
                    late409Harness.controller.bind(otherSession)
                    HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""")
                },
            ),
        )
        late409Harness.bindReady()
        late409Harness.controller.onCredentialExpired(fromPresenceReport = true)
        late409Harness.awaitIdleRenewal { late409Harness.exchangeBodies.size == 1 && !late409Harness.isBusy() }
        assertEquals(1, late409Harness.exchangeBodies.size)
        assertNull(late409Harness.enrollmentStore.read().refusedToken)

        // 4. Failed durable removal marker write aborts installing a dropped-presence successor
        val unremovableHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-dropped", tokenId = "slot-new", presence = false)) },
            ),
        )
        unremovableHarness.controller.onPresenceRemoved = { false }
        unremovableHarness.bindReady()
        unremovableHarness.controller.onCredentialExpired(fromPresenceReport = true)
        unremovableHarness.awaitIdleRenewal { unremovableHarness.exchangeBodies.size == 1 && !unremovableHarness.isBusy() }
        assertEquals("hdt1.synthetic-old", unremovableHarness.installed()?.token)
        assertTrue(unremovableHarness.controller.hasExpiredDevice())
        assertNull(unremovableHarness.store.readRenewalPrior(makeCredential("hdt1.synthetic-dropped", tokenId = "slot-new", presence = false)))
    }

    @Test
    fun renewalPriorFaultsAndFreshFallbackAndSwapEdgeCoverage() = runTest {
        // 1. Corrupt renewalPrior file fails closed on save/read, and clearRenewalPrior(null) removes non-empty map
        val dir = folder.newFolder()
        val store = HestiaDeviceCredentialStore(dir, TestKeys)
        val live = makeCredential("hdt1.synthetic-cov-live", tokenId = "slot-c1", presence = true)
        val prior = makeCredential("hdt1.synthetic-cov-prior", tokenId = "slot-c0", presence = true).asExpired()
        assertTrue(store.save(live))
        assertTrue(store.saveRenewalPrior(prior, live))
        store.confirmAccepted(Origin, live.token)
        assertNull(store.readRenewalPrior(live))
        assertTrue(store.saveRenewalPrior(prior, live))
        store.clearRenewalPrior(null)
        assertNull(store.readRenewalPrior(live))
        val priorFile = java.io.File(dir, "hestia-device-renewal-prior.v1")
        priorFile.writeBytes(byteArrayOf(2, 9, 8, 7))
        assertFalse(store.saveRenewalPrior(prior, live))
        assertNull(store.readRenewalPrior(live))

        // 2. authorizeExpiredProbe denies non-expired / wrong-token bearers
        var nonExpiredDenied = false
        try {
            store.authorizeExpiredProbe(Origin, live.token)
        } catch (failure: HestiaFailure) {
            nonExpiredDenied = failure.kind == HestiaFailureKind.Forbidden
        }
        assertTrue(nonExpiredDenied)

        // 3. installAutoRenewed aborts when saveRenewalPrior fails (corrupt renewalPrior file)
        val saveFailDir = folder.newFolder()
        val saveFailStore = HestiaDeviceCredentialStore(saveFailDir, TestKeys)
        val saveFailPrior = makeCredential("hdt1.synthetic-sf-old", tokenId = "slot-sf", presence = true).asExpired()
        assertTrue(saveFailStore.save(saveFailPrior))
        java.io.File(saveFailDir, "hestia-device-renewal-prior.v1").writeBytes(byteArrayOf(2, 1, 2, 3))
        val saveFailHarness = Harness(
            saveFailStore,
            FileHestiaDevicePairingAttemptStore(folder.newFolder()),
            MemoryAlarmEnrollmentStore().apply {
                update { AlarmEnrollment(reporting = true, home = AlarmHome.of(10.0, 20.0), homeId = "h-sf", account = Account) }
            },
            AlarmReportResult.DeviceExpired,
            AlarmReportResult.Recorded,
            null,
            null,
            null,
            "true",
            200,
            mutableListOf({ HestiaResponse(200, exchangeReply("hdt1.synthetic-sf-new", tokenId = "slot-sf2", presence = true)) }),
            this,
        )
        saveFailHarness.bindReady()
        saveFailHarness.controller.onCredentialExpired(fromPresenceReport = true)
        saveFailHarness.awaitIdleRenewal { saveFailHarness.exchangeBodies.size == 1 && !saveFailHarness.isBusy() }
        assertEquals("hdt1.synthetic-sf-old", saveFailHarness.installed()?.token)

        // 4. installAutoRenewed handles !replaceInstalled (swapped token mid-exchange) and restores removal marker
        lateinit var swapHarness: Harness
        val other = makeCredential("hdt1.synthetic-swap-other", tokenId = "slot-other", presence = false)
        swapHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-swap-old", tokenId = "slot-swap", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                {
                    kotlinx.coroutines.runBlocking { swapHarness.store.save(other) }
                    HestiaResponse(200, exchangeReply("hdt1.synthetic-swap-new", tokenId = "slot-swap2", presence = false))
                },
            ),
        )
        swapHarness.enrollmentStore.update {
            it.copy(refusedToken = alarmAccountKey(Origin, "hdt1.synthetic-swap-old"), enrollAsked = false)
        }
        swapHarness.bindReady()
        swapHarness.controller.onCredentialExpired(fromPresenceReport = true)
        swapHarness.awaitIdleRenewal { swapHarness.exchangeBodies.size == 1 && !swapHarness.isBusy() }
        assertEquals("hdt1.synthetic-swap-other", swapHarness.installed()?.token)
        assertNull(swapHarness.store.readRenewalPrior(makeCredential("hdt1.synthetic-swap-new", tokenId = "slot-swap2", presence = false)))

        // 5. renewFreshWithoutPrior: second onPresenceRemoved failure (for fresh) aborts install
        var removeCount = 0
        val removeFailFreshHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-rf-old", tokenId = "slot-rf", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-rf-new", tokenId = "slot-rf2", presence = false)) },
            ),
        )
        removeFailFreshHarness.controller.onPresenceRemoved = {
            removeCount++
            removeCount == 1
        }
        removeFailFreshHarness.bindReady()
        removeFailFreshHarness.controller.onCredentialExpired(fromPresenceReport = true)
        removeFailFreshHarness.awaitIdleRenewal { removeFailFreshHarness.exchangeBodies.size == 2 && !removeFailFreshHarness.isBusy() }
        assertEquals(2, removeCount)
        assertEquals("hdt1.synthetic-rf-old", removeFailFreshHarness.installed()?.token)

        // 6. renewFreshWithoutPrior: !replaceInstalled (swapped token mid-fallback-exchange) restores marker and revokes fresh
        lateinit var freshSwapHarness: Harness
        val freshOther = makeCredential("hdt1.synthetic-fs-other", tokenId = "slot-fs-o", presence = false)
        freshSwapHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-fs-old", tokenId = "slot-fs", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                {
                    kotlinx.coroutines.runBlocking { freshSwapHarness.store.save(freshOther) }
                    HestiaResponse(200, exchangeReply("hdt1.synthetic-fs-new", tokenId = "slot-fs2", presence = false))
                },
            ),
        )
        freshSwapHarness.bindReady()
        freshSwapHarness.controller.onCredentialExpired(fromPresenceReport = true)
        freshSwapHarness.awaitIdleRenewal { freshSwapHarness.exchangeBodies.size == 2 && !freshSwapHarness.isBusy() }
        assertEquals("hdt1.synthetic-fs-other", freshSwapHarness.installed()?.token)

        // 7. renewFreshWithoutPrior: first onPresenceRemoved failure (for replaceTarget) aborts before fallback exchange
        val removeFailFirstHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-rf1-old", tokenId = "slot-rf1", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
            ),
        )
        removeFailFirstHarness.controller.onPresenceRemoved = { false }
        removeFailFirstHarness.bindReady()
        removeFailFirstHarness.controller.onCredentialExpired(fromPresenceReport = true)
        removeFailFirstHarness.awaitIdleRenewal { removeFailFirstHarness.exchangeBodies.size == 1 && !removeFailFirstHarness.isBusy() }
        assertEquals(1, removeFailFirstHarness.exchangeBodies.size)
        assertEquals("hdt1.synthetic-rf1-old", removeFailFirstHarness.installed()?.token)

        // 8. renewFreshWithoutPrior: network failure and HTTP 503 leave prior expired
        val fresh503Harness = createHarness(
            initial = makeCredential("hdt1.synthetic-f503-old", tokenId = "slot-f503", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""") },
                { HestiaResponse(503) },
            ),
        )
        fresh503Harness.bindReady()
        fresh503Harness.controller.onCredentialExpired(fromPresenceReport = true)
        fresh503Harness.awaitIdleRenewal { fresh503Harness.exchangeBodies.size == 2 && !fresh503Harness.isBusy() }
        assertTrue(fresh503Harness.controller.hasExpiredDevice())

        // 9. onAppForeground with null credential/authorization owes renewal until refresh succeeds
        val fgHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-fg-old", tokenId = "slot-fg", presence = true).asExpired(),
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-fg-new", tokenId = "slot-fg2", presence = true)) },
            ),
        )
        fgHarness.capabilitiesStatus = 401
        fgHarness.controller.bind(Session)
        fgHarness.awaitIdleRenewal { !fgHarness.controller.state.value.isChecking && fgHarness.capabilitiesCalls == 1 }
        fgHarness.controller.onAppForeground()
        fgHarness.capabilitiesStatus = 200
        fgHarness.controller.refresh()
        fgHarness.awaitIdleRenewal { fgHarness.installed()?.token == "hdt1.synthetic-fg-new" }
        assertEquals(1, fgHarness.exchangeBodies.size)

        // 10. onTokenInvalid bearer overload ignores mismatched bearer and forwards matching bearer
        val bearerHarness = createHarness(
            initial = makeCredential("hdt1.synthetic-bo-old", tokenId = "slot-bo", presence = true).asExpired(),
            exchangeResponses = mutableListOf(),
        )
        bearerHarness.bindReady()
        bearerHarness.controller.onTokenInvalid(AlarmReporterCredential(Origin, "hdt1.synthetic-mismatch", Account))
        bearerHarness.awaitChecked()
        assertEquals(0, bearerHarness.exchangeBodies.size)
    }

    @Test
    fun onAppForegroundWhileProbeIsActiveOwesRenewal() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val harness = createHarness(
            initial = makeCredential("hdt1.synthetic-old", tokenId = "slot-old", presence = true).asExpired(),
            capabilitiesGate = gate,
            exchangeResponses = mutableListOf(
                { HestiaResponse(200, exchangeReply("hdt1.synthetic-new", tokenId = "slot-new", presence = true)) },
            ),
        )
        harness.controller.bind(Session)
        harness.awaitIdleRenewal { harness.capabilitiesCalls == 1 && harness.installed()?.expired == true }
        harness.controller.onAppForeground()
        gate.complete(Unit)
        harness.awaitIdleRenewal { harness.installed()?.token == "hdt1.synthetic-new" }
        assertEquals(1, harness.exchangeBodies.size)
    }

    private suspend fun TestScope.createHarness(
        initial: HestiaDeviceCredential,
        retryFlag: String? = "true",
        delegatedBudgetStatus: Int = 200,
        probeResult: AlarmReportResult = AlarmReportResult.DeviceExpired,
        reportResult: AlarmReportResult = AlarmReportResult.Recorded,
        onProbe: (() -> Unit)? = null,
        capabilitiesGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        currentPlace: AlarmHome? = null,
        exchangeResponses: MutableList<() -> HestiaResponse>,
    ): Harness {
        val store = testStore()
        val attemptStore = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val enrollmentStore = MemoryAlarmEnrollmentStore().apply {
            update {
                AlarmEnrollment(
                    reporting = true,
                    home = AlarmHome.of(10.0000, 20.0000),
                    homeId = "synthetic-home",
                    account = Account,
                )
            }
        }
        val harness = Harness(
            store, attemptStore, enrollmentStore, probeResult, reportResult, onProbe, capabilitiesGate,
            currentPlace, retryFlag, delegatedBudgetStatus, exchangeResponses, this,
        )
        runTestSave(store, initial)
        return harness
    }

    private suspend fun runTestSave(store: HestiaDeviceCredentialStore, credential: HestiaDeviceCredential) {
        assertTrue(store.save(credential))
    }

    private fun testStore() = HestiaDeviceCredentialStore(folder.newFolder(), TestKeys)

    private fun authorization(api: HestiaDeviceExchangeApi): HestiaDeviceAuthorization =
        HestiaDeviceAuthorization.decode(
            Session,
            Json.parseToJsonElement(CapabilitiesJson).jsonObject,
            budgetReadAdvertised = true,
            budgetDelegatedRead = false,
            exchangeContract = HestiaDelegatedBudgetContract,
            supportsAlarm0103 = true,
            offersExchange = true,
        )

    private fun makeCredential(token: String, tokenId: String, presence: Boolean): HestiaDeviceCredential {
        val permissions = buildList {
            add("budget.view")
            add("budget.receipts.add")
            add("budget.receipts.view")
            add("budget.receipts.edit")
            if (presence) add(HestiaPresenceReportPermission)
        }
        val json = Json.parseToJsonElement(
            """{"token":"$token","token_id":"$tokenId","actor":"$Actor","owner":"$Actor","owner_key":"$OwnerKey","scope":"device","expires_at":"2027-03-01T00:00:00Z","issued_permissions":[${permissions.joinToString(",") { "\"$it\"" }}]}""",
        ).jsonObject
        return checkNotNull(HestiaDeviceCredential.fromExchange(Session, json))
    }

    private inner class Harness(
        val store: HestiaDeviceCredentialStore,
        val attemptStore: FileHestiaDevicePairingAttemptStore,
        val enrollmentStore: MemoryAlarmEnrollmentStore,
        probeResult: AlarmReportResult,
        reportResult: AlarmReportResult,
        onProbe: (() -> Unit)?,
        capabilitiesGate: kotlinx.coroutines.CompletableDeferred<Unit>?,
        currentPlace: AlarmHome?,
        retryFlag: String?,
        delegatedBudgetStatus: Int,
        exchangeResponses: MutableList<() -> HestiaResponse>,
        private val testScope: TestScope,
    ) {
        private val scope: kotlinx.coroutines.CoroutineScope = testScope.backgroundScope
        val exchangeBodies = mutableListOf<JsonObject>()
        var inForeground = true
        var probeCalls = 0
        var renewalProbes = 0
        var capabilitiesCalls = 0
        var capabilitiesStatus = 200
        var locatorCalls = 0
        var reportCalls = 0

        val api = HestiaDeviceExchangeApi { request ->
            when (request.path) {
                "/api/auth/features" -> {
                    val isRenewal = request.contractVersion == HestiaDeviceRenewalContract
                    if (isRenewal) renewalProbes++
                    if (request.contractVersion == HestiaDelegatedBudgetContract && delegatedBudgetStatus != 200) {
                        HestiaResponse(delegatedBudgetStatus)
                    } else {
                        HestiaResponse(200, if (isRenewal) featuresJson(retryFlag) else featuresJson("true"))
                    }
                }
                "/api/me/capabilities" -> {
                    capabilitiesCalls++
                    capabilitiesGate?.await()
                    if (capabilitiesStatus == 200) HestiaResponse(200, CapabilitiesJson)
                    else HestiaResponse(capabilitiesStatus)
                }
                HestiaDeviceExchangePath -> {
                    exchangeBodies += checkNotNull(request.body?.jsonBody())
                    exchangeResponses.removeFirst().invoke()
                }
                else -> HestiaResponse(200, """{"ok":true}""")
            }
        }

        val presence = AlarmPresenceCoordinator(
            store = enrollmentStore,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean {
                    onSettled(AlarmFenceResult.Registered)
                    return true
                }
                override fun clear() {}
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() {}
                override fun cancel() {}
                override fun deliverSoon() {}
            },
            locator = AlarmLocator {
                locatorCalls++
                currentPlace
            },
            reporter = AlarmPresenceReporter { _, _, _ ->
                reportCalls++
                reportResult
            },
            scope = scope,
            locationGranted = { true },
            markCredentialExpired = { store.markExpired(it.origin, it.token) },
        )

        val controller = HestiaDevicePairingController(
            scope = scope,
            store = store,
            attemptStore = attemptStore,
            api = api,
            presenceIntent = { presence.reportingIntent },
            presenceReady = { presence.enrollmentReady },
            scheduleRevocations = {},
        ).also { pairing ->
            pairing.isInForeground = { inForeground }
            pairing.presenceRemoved = { presence.removed }
            pairing.onPresenceRemoved = { presence.keepRemoved(it) }
            pairing.onPresenceTokenInstalled = {
                presence.follow(pairing, pairing.state.value)
                presence.onEnrolled()
            }
            pairing.probeExpiredPresence = { _, _, _ ->
                probeCalls++
                onProbe?.invoke()
                probeResult
            }
        }

        fun isBusy(): Boolean = controller.state.value.let { it.isChecking || it.ui?.isBusy == true }

        suspend fun bindReady() {
            controller.bind(Session)
            awaitIdleRenewal { !controller.state.value.isChecking && controller.state.value.ui != null }
        }

        suspend fun awaitChecked() {
            awaitIdleRenewal { !controller.state.value.isChecking && controller.state.value.ui?.isBusy == false }
        }

        suspend fun awaitIdleRenewal(predicate: suspend () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!predicate()) {
                check(System.nanoTime() < deadline) { "Timed out waiting for renewal state" }
                testScope.runCurrent()
                withContext(Dispatchers.Default) { kotlinx.coroutines.delay(5) }
            }
            testScope.runCurrent()
            presence.follow(controller, controller.state.value)
            testScope.runCurrent()
        }

        suspend fun installed(): HestiaDeviceCredential? =
            (store.readInstalled() as? HestiaDeviceCredentialRead.Found)?.credential
    }

    private companion object {
        val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        const val Actor = "synthetic-user"
        const val OwnerKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val Session = HestiaSession(Origin, Actor, "session-bearer-synthetic")
        val Account = alarmAccountKey(Origin, Actor)
        val CapabilitiesJson = """
            {
              "user": "$Actor",
              "own_budget": {
                "can_view": true,
                "can_use_receipts": true,
                "permissions": ["budget.view","budget.edit","budget.receipts.add","budget.receipts.view","budget.receipts.edit"]
              },
              "delegated_receipts": null,
              "installation_permissions": ["presence.report"]
            }
        """.trimIndent()
        val TestKeys = object : HestiaDeviceCredentialKeys {
            private val key: SecretKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }

        fun featuresJson(retry: String?): String = buildString {
            append("""{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null""")
            if (retry != null) append(""","device_token_renewal_retry":$retry""")
            append("}")
        }

        fun exchangeReply(token: String, tokenId: String, presence: Boolean): String {
            val permissions = buildList {
                add("budget.view")
                add("budget.receipts.add")
                add("budget.receipts.view")
                add("budget.receipts.edit")
                if (presence) add(HestiaPresenceReportPermission)
            }
            return """{"token":"$token","token_id":"$tokenId","actor":"$Actor","owner":"$Actor","owner_key":"$OwnerKey","scope":"device","expires_at":"2027-03-01T00:00:00Z","issued_permissions":[${permissions.joinToString(",") { "\"$it\"" }}]}"""
        }

        fun String.jsonBody(): JsonObject = Json.parseToJsonElement(this).jsonObject
    }
}
