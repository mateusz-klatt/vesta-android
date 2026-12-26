package ie.klatt.vesta

import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaDeviceExchangeApiTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val otherOrigin = checkNotNull(HestiaOrigin.parse("https://elsewhere.example"))
    private val user = "fixture-user"
    private val session = HestiaSession(origin, user, "synthetic-installation-bearer")
    private val current: (HestiaSession) -> Boolean = { it === session }
    private val tokenId = "future:slot/ledger-17"

    @Test
    fun realHttpRequestsKeepPublicProbeSessionAndDeviceAuthenticationSeparate() = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        val client = HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val payload = when (request.url.encodedPath) {
                "/api/auth/features" -> features().body
                "/api/me/capabilities" -> capabilities().body
                "/api/auth/device-token" -> exchangeReply(bearer = "opaque+device/token-v2=").toString()
                "/api/budget/receipts/device-token/revoke" -> """{"ok":true}"""
                else -> error("Unexpected device API path")
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Set-Cookie", "fixture-cookie=no")
                .body(payload.toResponseBody())
                .build()
        }.build()
        val api = HestiaDeviceExchangeApi(HttpsHestiaTransport(client))
        val authorization = checkNotNull(api.probe(session, current))
        val result = api.exchange(authorization, "Fixture Android", isCurrent = current)
            as HestiaDeviceExchangeResult.Issued
        api.revoke(result.credential)

        assertSame(session, authorization.session)
        assertTrue(authorization.canAddReceipt)
        assertTrue(authorization.allowsBudget(result.credential))
        assertEquals(tokenId, result.credential.tokenId)
        assertEquals("opaque+device/token-v2=", result.credential.token)
        assertEquals(
            listOf(
                "GET /api/auth/features", "GET /api/auth/features", "GET /api/me/capabilities",
                "POST /api/auth/device-token", "POST /api/budget/receipts/device-token/revoke",
            ),
            requests.map { "${it.method} ${it.url.encodedPath}" },
        )
        requests.forEachIndexed { index, request ->
            assertEquals("hestia.example", request.url.host)
            assertEquals("https", request.url.scheme)
            assertNull(request.url.query)
            assertNull(request.header("Cookie"))
            val version = when (index) {
                0 -> HestiaAlarmAckAllContract
                1, 2, 3 -> HestiaDelegatedBudgetContract
                else -> null
            }
            assertEquals(version, request.header("X-Hestia-Contract-Version"))
        }
        assertNull(requests[0].header("Authorization"))
        assertNull(requests[1].header("Authorization"))
        assertEquals("Bearer ${session.bearerToken}", requests[2].header("Authorization"))
        assertEquals("Bearer ${session.bearerToken}", requests[3].header("Authorization"))
        assertEquals("Bearer ${result.credential.token}", requests[4].header("Authorization"))
        assertEquals(Json.parseToJsonElement("""{"device_name":"Fixture Android"}"""), requests[3].jsonBody())
        assertEquals(Json.parseToJsonElement("""{"token_id":"$tokenId"}"""), requests[4].jsonBody())
        assertTrue(requests[3].body!!.isOneShot())
        assertTrue(requests[4].body!!.isOneShot())
    }

    @Test
    fun probeUses0103FeaturesWithoutExtraRequestToGateMemberAlarmAccess() = runTest {
        fun caps(vararg permissions: String) = HestiaResponse(
            200,
            buildJsonObject {
                put("user", user)
                put("installation_permissions", strings(permissions.toList()))
                put("own_budget", JsonNull)
                put("delegated_receipts", JsonNull)
            }.toString(),
        )
        val features0103 = HestiaResponse(
            200,
            """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"budget_native_edit":false,"budget_delegated_read":false,"receipt_device_group_detail":false,"receipt_device_evidence":false,"receipt_device_transaction_search":false}""",
        )
        val featuresOlder = HestiaResponse(
            200,
            """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null}""",
        )

        // Below 0.103.0: member with alarm.view only has no access; admin with manage_users still has access.
        val olderMemberRequests = mutableListOf<HestiaRequest>()
        val olderMember = checkNotNull(
            HestiaDeviceExchangeApi { request ->
                olderMemberRequests += request
                if (request.path == "/api/auth/features") featuresOlder else caps("alarm.view", "alarm.control")
            }.probe(session, current),
        )
        assertFalse(olderMember.supportsAlarm0103)
        assertFalse(olderMember.canViewAlarm)
        assertFalse(olderMember.canControlAlarm)
        assertEquals(listOf("/api/auth/features", "/api/me/capabilities"), olderMemberRequests.map { it.path })
        assertEquals(HestiaAlarmAckAllContract, olderMemberRequests.first().contractVersion)

        val olderAdmin = checkNotNull(
            HestiaDeviceExchangeApi { request ->
                if (request.path == "/api/auth/features") featuresOlder
                else caps("alarm.view", "alarm.control", "system.manage_users")
            }.probe(session, current),
        )
        assertFalse(olderAdmin.supportsAlarm0103)
        assertTrue(olderAdmin.canViewAlarm)
        assertTrue(olderAdmin.canControlAlarm)

        // 0.103.0 or later: member with alarm.view alone has access, without any extra request.
        val modernMemberRequests = mutableListOf<HestiaRequest>()
        val modernMember = checkNotNull(
            HestiaDeviceExchangeApi { request ->
                modernMemberRequests += request
                if (request.path == "/api/auth/features" && request.contractVersion == HestiaAlarmAckAllContract) {
                    features0103
                } else {
                    caps("alarm.view")
                }
            }.probe(session, current),
        )
        assertTrue(modernMember.supportsAlarm0103)
        assertTrue(modernMember.canViewAlarm)
        assertFalse(modernMember.canControlAlarm)
        assertEquals(listOf("/api/auth/features", "/api/me/capabilities"), modernMemberRequests.map { it.path })
    }

    @Test
    fun malformed0103FeaturesKeepTheLegacyAlarmAccessRule() = runTest {
        val valid = """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"budget_native_edit":false,"budget_delegated_read":false,"receipt_device_group_detail":false,"receipt_device_evidence":false,"receipt_device_transaction_search":false}"""
        val malformed = listOf(
            valid.replace(""","budget_native_edit":false""", ""),
            valid.replace(""","qr_origin":null""", ""),
            valid.replace("null", "42"),
            valid.replace(""""budget_delegated_read":false""", """"budget_delegated_read":"invalid""""),
            valid.replace(""""receipt_device_group_detail":false""", """"receipt_device_group_detail":null"""),
            valid.replace(""""receipt_device_evidence":false""", """"receipt_device_evidence":0"""),
            valid.replace(""""receipt_device_transaction_search":false""", """"receipt_device_transaction_search":{}"""),
            """{"auth_contract":2,"features":["capabilities","device_exchange","alarm_ack_all"],"qr_origin":null}""",
            """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"alarm_ack_all":true}""",
        )
        for (body in malformed) {
            for (admin in listOf(false, true)) {
                val permissions = listOf("alarm.view", "alarm.control") + listOfNotNull("system.manage_users".takeIf { admin })
                val api = HestiaDeviceExchangeApi { request ->
                    if (request.path == "/api/auth/features") HestiaResponse(200, body)
                    else HestiaResponse(
                        200,
                        buildJsonObject {
                            put("user", user)
                            put("installation_permissions", strings(permissions))
                            put("own_budget", JsonNull)
                            put("delegated_receipts", JsonNull)
                        }.toString(),
                    )
                }
                val result = checkNotNull(api.probe(session, current))
                assertFalse(body, result.supportsAlarm0103)
                assertEquals(body, admin, result.canViewAlarm)
                assertEquals(body, admin, result.canControlAlarm)
            }
        }
    }

    @Test
    fun presenceOptInUsesTheAlarmContractAndALegacyExchangeOmitsTheField() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
            requests += request
            HestiaResponse(200, exchangeReply().toString())
        })
        val capabilities = jsonObject(capabilities().body)
        val modern = HestiaDeviceAuthorization.decode(
            session, capabilities, budgetReadAdvertised = true, budgetDelegatedRead = true,
        )
        assertFalse(modern.canReportPresence)
        api.exchange(modern, "Fixture Android", presenceOptIn = true, isCurrent = current)
        assertEquals(HestiaAlarmPresenceContract, requests.single().contractVersion)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Fixture Android","presence_opt_in":true}"""),
            Json.parseToJsonElement(checkNotNull(requests.single().body)),
        )
        requests.clear()
        val legacy = HestiaDeviceAuthorization.decode(
            session, capabilities, budgetReadAdvertised = true, budgetDelegatedRead = false, exchangeContract = null,
        )
        api.exchange(legacy, "Fixture Android", presenceOptIn = true, isCurrent = current)
        assertNull(requests.single().contractVersion)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Fixture Android"}"""),
            Json.parseToJsonElement(checkNotNull(requests.single().body)),
        )
    }

    @Test
    fun missingFeaturesStopBeforeTheAuthenticatedCapabilityQuery() = runTest {
        val responses = (listOf(404, 405, 501).map(::HestiaResponse)) + listOf(
            HestiaResponse(200, """{"auth_contract":1,"features":["capabilities","device_exchange"]}"""),
            HestiaResponse(200, """{"auth_contract":2,"features":["future"]}"""),
            HestiaResponse(200, """{"auth_contract":2,"features":["device_exchange"]}"""),
        )
        responses.forEach { legacy ->
            val transport = FixtureTransport(legacy)
            assertNull(HestiaDeviceExchangeApi(transport).probe(session, current))
            val request = transport.requests.single()
            assertEquals("/api/auth/features", request.path)
            assertNull(request.bearerToken)
        }
    }

    @Test
    fun withoutDeviceExchangeOnlyTheAlarmAccessIsRead() = runTest {
        val capabilities = HestiaResponse(
            200,
            """{"user":"$user","installation_permissions":["alarm.view","alarm.control","presence.report"],
              "own_budget":{"can_view":true,"can_use_receipts":true,
                "permissions":["budget.view","budget.edit","budget.receipts.add"]},
              "delegated_receipts":{"can_use":true,"permissions":["budget.receipts.add"]}}""",
        )
        val flags = """"budget_native_edit":false,"budget_delegated_read":false,"receipt_device_group_detail":false,""" +
            """"receipt_device_evidence":false,"receipt_device_transaction_search":false"""
        suspend fun probe(features: String): Pair<HestiaDeviceAuthorization, List<HestiaRequest>> {
            val requests = mutableListOf<HestiaRequest>()
            val api = HestiaDeviceExchangeApi { request ->
                requests += request
                if (request.path == "/api/auth/features") {
                    HestiaResponse(200, """{"auth_contract":2,"features":$features,"qr_origin":null,$flags}""")
                } else {
                    capabilities
                }
            }
            return checkNotNull(api.probe(session, current)) to requests
        }

        for (features in listOf("""["capabilities"]""", """["capabilities","budget_native_read"]""")) {
            val (alarmOnly, requests) = probe(features)
            assertEquals(
                listOf(
                    "/api/auth/features" to HestiaAlarmAckAllContract,
                    "/api/me/capabilities" to HestiaDelegatedBudgetContract,
                    "/api/auth/features" to HestiaPresenceOnlyExchangeContract,
                ),
                requests.map { it.path to it.contractVersion },
            )
            assertFalse(alarmOnly.offersExchange)
            assertTrue(alarmOnly.canViewAlarm)
            assertTrue(alarmOnly.canControlAlarm)
            assertTrue(alarmOnly.alarmResolved)
            assertFalse(alarmOnly.canPairDevice)
            assertFalse(alarmOnly.canAddReceipt)
            assertFalse(alarmOnly.canReadBudget)
            assertFalse(alarmOnly.canReportPresence)
            assertFalse(alarmOnly.presenceResolved)
        }

        val (full, _) = probe("""["capabilities","device_exchange","budget_native_read"]""")
        assertTrue(full.offersExchange)
        assertTrue(full.canPairDevice)
        assertTrue(full.canReadBudget)
        assertTrue(full.canReportPresence)
        assertTrue(full.presenceResolved)
    }

    @Test
    fun featureRefusalsAndServerErrorsLeaveCapabilitiesUnresolved() = runTest {
        for (status in listOf(401, 403, 503)) {
            val transport = FixtureTransport(HestiaResponse(status))
            assertEquals(status, fails<HestiaDeviceRequestFailure> {
                HestiaDeviceExchangeApi(transport).probe(session, current)
            }.status)
            assertEquals(listOf("/api/auth/features"), transport.requests.map { it.path })
        }
    }

    @Test
    fun deniedOrMalformedAdvertisedCapabilitiesDoNotGrantAccess() = runTest {
        for (status in listOf(401, 403, 404, 503)) {
            val transport = FixtureTransport(features(), features(), HestiaResponse(status))
            val error = fails<HestiaDeviceRequestFailure> { HestiaDeviceExchangeApi(transport).probe(session, current) }
            assertEquals(status, error.status)
            assertEquals(3, transport.requests.size)
        }
        val foreign = FixtureTransport(features(), features(), capabilities(actor = "someone-else"))
        val mismatch = fails<HestiaFailure> { HestiaDeviceExchangeApi(foreign).probe(session, current) }
        assertEquals(HestiaFailureKind.Unauthorized, mismatch.kind)
        val invalid = FixtureTransport(
            features(), features(), HestiaResponse(200, """{"user":"$user","own_budget":"admin","delegated_receipts":null}"""),
        )
        assertEquals(
            HestiaFailureKind.InvalidResponse,
            fails<HestiaFailure> { HestiaDeviceExchangeApi(invalid).probe(session, current) }.kind,
        )
    }

    @Test
    fun optionalBudgetAdvertisementAndBothReceiptLedgersStaySeparate() = runTest {
        val transport = FixtureTransport(
            features(budget = false),
            capabilities(own = listOf("budget.view", "budget.receipts.match"), delegated = listOf("budget.receipts.add")),
        )
        val authorization = checkNotNull(HestiaDeviceExchangeApi(transport).probe(session, current))
        assertTrue(authorization.canAddReceipt)
        assertFalse(authorization.canReadBudget)
        val own = credential(reply = exchangeReply(permissions = listOf("budget.view", "budget.receipts.match")))
        val delegatedReply = exchangeReply(owner = "ledger-owner", scope = "receipts", permissions = listOf("budget.receipts.add"))
        val delegated = credential(reply = delegatedReply)
        val wrongOrigin = credential(origin = otherOrigin, reply = delegatedReply)
        val wrongActor = credential(actor = "other", reply = exchangeReply(actor = "other", owner = "other"))
        assertEquals(setOf("budget.receipts.match"), authorization.receiptGrants(own))
        assertEquals(setOf("budget.receipts.add"), authorization.receiptGrants(delegated))
        assertEquals(emptySet<String>(), authorization.receiptGrants(wrongOrigin))
        assertEquals(emptySet<String>(), authorization.receiptGrants(wrongActor))
        assertFalse(authorization.allowsBudget(own))
        assertFalse(authorization.allowsBudget(delegated))
    }

    @Test
    fun firstIssuanceCannotBorrowReceiptGrantsAndRetainsItsVerifiedBearerForRevocation() = runTest {
        val transport = FixtureTransport(
            features(), features(), capabilities(own = listOf("budget.view"), delegated = listOf("budget.receipts.add")),
            HestiaResponse(200, exchangeReply(tokenByte = 3).toString()),
            HestiaResponse(200, """{"ok":true}"""),
            HestiaResponse(200, exchangeReply(permissions = listOf("budget.view")).toString()),
        )
        val api = HestiaDeviceExchangeApi(transport)
        val authorization = checkNotNull(api.probe(session, current))
        val rejected = api.exchange(authorization, "Fixture Android", isCurrent = current)
            as HestiaDeviceExchangeResult.RejectedIssuance
        assertEquals(origin, rejected.credential.origin)
        assertEquals(user, rejected.credential.actor)
        assertEquals(tokenId, rejected.credential.tokenId)
        assertEquals(emptySet<String>(), authorization.receiptGrants(rejected.credential))
        api.revoke(rejected.credential)
        val revoke = transport.requests.last()
        assertEquals(origin, revoke.origin)
        assertEquals(HestiaDeviceSelfRevokePath, revoke.path)
        assertEquals(rejected.credential.token, revoke.bearerToken)
        assertEquals(
            Json.parseToJsonElement("""{"token_id":"$tokenId"}"""),
            Json.parseToJsonElement(checkNotNull(revoke.body)),
        )
        val valid = api.exchange(authorization, "Fixture Android", isCurrent = current) as HestiaDeviceExchangeResult.Issued
        assertTrue(authorization.allowsBudget(valid.credential))
        assertEquals(emptySet<String>(), authorization.receiptGrants(valid.credential))
    }

    @Test
    fun advertisedExchangeWithoutAnyUsableLedgerDoesNotIssueCredentials() = runTest {
        val transport = FixtureTransport(
            features(), features(), HestiaResponse(200, """{"user":"$user","own_budget":null,"delegated_receipts":null}"""),
        )
        val api = HestiaDeviceExchangeApi(transport)
        val authorization = checkNotNull(api.probe(session, current))
        assertFalse(authorization.canAddReceipt)
        assertFalse(authorization.canReadBudget)
        assertEquals(
            HestiaFailureKind.Forbidden,
            fails<HestiaFailure> { api.exchange(authorization, "Fixture Android", isCurrent = current) }.kind,
        )
        assertEquals(3, transport.requests.size)
    }

    @Test
    fun rejectsStaleAndForeignRotationBeforeSendingThenVerifiesTheReplacementSlot() = runTest {
        val transport = FixtureTransport(
            features(), features(), capabilities(),
            HestiaResponse(200, exchangeReply(tokenByte = 3, ownerKeyByte = 4).toString()),
            HestiaResponse(
                200,
                exchangeReply(
                    tokenByte = 3,
                    permissions = listOf("budget.view", "budget.receipts.add", "budget.receipts.match"),
                ).toString(),
            ),
            HestiaResponse(200, exchangeReply(tokenByte = 3).toString()),
        )
        val api = HestiaDeviceExchangeApi(transport)
        val authorization = checkNotNull(api.probe(session, current))
        val replacementSession = HestiaSession(origin, user, session.bearerToken)
        fails<CancellationException> { api.exchange(authorization, "Fixture Android", isCurrent = { it === replacementSession }) }
        val foreignCredentials = listOf(
            credential(origin = otherOrigin),
            credential(actor = "other", reply = exchangeReply(actor = "other", owner = "other")),
        )
        foreignCredentials.forEach { prior ->
            assertEquals(
                HestiaFailureKind.Unauthorized,
                fails<HestiaFailure> { api.exchange(authorization, "Fixture Android", prior, isCurrent = current) }.kind,
            )
        }
        assertEquals(3, transport.requests.size)
        val prior = credential()
        // Another ledger's key, then more than the admitted grants. Hestia has replaced the old token either way, so the
        // caller gets what was issued, and revokes it.
        repeat(2) {
            val rejected = api.exchange(authorization, "Fixture Android", prior, isCurrent = current)
            val issued = (rejected as HestiaDeviceExchangeResult.RejectedIssuance).credential
            assertFalse(prior.token == issued.token)
        }
        val valid = api.exchange(authorization, "Fixture Android", prior, isCurrent = current) as HestiaDeviceExchangeResult.Issued
        assertEquals(prior.tokenId, valid.credential.tokenId)
        assertFalse(prior.token == valid.credential.token)
        assertEquals(
            JsonObject(mapOf("device_name" to JsonPrimitive("Fixture Android"), "prior_token" to JsonPrimitive(prior.token))),
            Json.parseToJsonElement(checkNotNull(transport.requests.last().body)),
        )
        assertEquals(session.bearerToken, transport.requests.last().bearerToken)
    }

    @Test
    fun preservesValidSupersededIssuanceForCleanupAndPropagatesCancellation() = runTest {
        val sent = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<HestiaResponse>()
        val api = HestiaDeviceExchangeApi(HestiaTransport {
            when (it.path) {
                "/api/auth/features" -> features()
                "/api/me/capabilities" -> capabilities()
                else -> {
                    sent.complete(Unit)
                    finish.await()
                }
            }
        })
        var active: HestiaSession? = session
        val authorization = checkNotNull(api.probe(session) { it === active })
        val issuance = async { api.exchange(authorization, "Fixture Android", isCurrent = { it === active }) }
        sent.await()
        active = null
        finish.complete(HestiaResponse(200, exchangeReply().toString()))
        val obsolete = issuance.await() as HestiaDeviceExchangeResult.Superseded
        assertEquals(origin, obsolete.credential.origin)
        assertEquals(user, obsolete.credential.actor)
        assertFalse(obsolete.toString().contains(obsolete.credential.token))

        val started = CompletableDeferred<Unit>()
        val suspendedApi = HestiaDeviceExchangeApi(HestiaTransport {
            started.complete(Unit)
            awaitCancellation()
        })
        val waiting = async { suspendedApi.exchange(authorization, "Fixture Android", isCurrent = current) }
        started.await()
        waiting.cancelAndJoin()
        assertTrue(waiting.isCancelled)
    }

    @Test
    fun staleProbeStopsBeforeCapabilitiesAndInvalidAuthorizationCannotReachTheTransport() = runTest {
        var isCurrent = true
        var calls = 0
        val api = HestiaDeviceExchangeApi(HestiaTransport {
            calls++
            isCurrent = false
            features()
        })
        fails<CancellationException> { api.probe(session) { isCurrent } }
        assertEquals(1, calls)

        val wrongToken = HestiaSession(origin, user, "fixture\r\nAuthorization")
        assertEquals(HestiaFailureKind.Unauthorized, fails<HestiaFailure> { api.probe(wrongToken) { true } }.kind)
        assertEquals(1, calls)
    }

    @Test
    fun preservesFailureStatusAndRejectsOversizeOrMalformedRepliesWithoutRetry() = runTest {
        val transport = FixtureTransport(
            features(), features(), capabilities(), HestiaResponse(409),
            HestiaResponse(200, "x".repeat(32 * 1024 + 1)), HestiaResponse(200, """{"token":"""),
            HestiaResponse(200, exchangeReply(bearer = session.bearerToken).toString()),
            HestiaResponse(200, exchangeReply(bearer = "bad bearer\r\n").toString()),
            HestiaResponse(403),
        )
        val api = HestiaDeviceExchangeApi(transport)
        val authorization = checkNotNull(api.probe(session, current))
        val conflict = fails<HestiaDeviceRequestFailure> {
            api.exchange(authorization, "Fixture Android", isCurrent = current)
        }
        assertEquals(409, conflict.status)
        assertEquals(4, transport.requests.size)
        repeat(4) {
            val malformed = fails<HestiaFailure> { api.exchange(authorization, "Fixture Android", isCurrent = current) }
            assertEquals(HestiaFailureKind.InvalidResponse, malformed.kind)
        }
        assertEquals(403, fails<HestiaDeviceRequestFailure> { api.revoke(credential()) }.status)
        assertEquals(9, transport.requests.size)
    }

    @Test
    fun exchangeConflictCarriesOnlyAWellFormedAuthErrorCode() = runTest {
        val transport = FixtureTransport(
            features(), features(), capabilities(),
            HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}"""),
            HestiaResponse(409, """{"ok":false,"error":"device_token_limit_reached"}"""),
            HestiaResponse(409, """{"error":{"code":7}}"""),
            HestiaResponse(409, "{"),
            HestiaResponse(409),
        )
        val api = HestiaDeviceExchangeApi(transport)
        val authorization = checkNotNull(api.probe(session, current))
        val codes = List(5) {
            fails<HestiaDeviceRequestFailure> { api.exchange(authorization, "Fixture Android", isCurrent = current) }
        }
        assertEquals(List(5) { 409 }, codes.map { it.status })
        assertEquals(listOf(HestiaDeviceExchangeApi.DeviceLimitReached, null, null, null, null), codes.map { it.code })
        assertTrue(authorization.pairsOwnSlot)
    }

    @Test
    fun transportReadsTheRefusalOfANativeExchangeOnly() = runBlocking {
        val body = """{"error":{"code":"synthetic_refusal"}}"""
        val exchange = HestiaRequest(origin, "POST", HestiaDeviceExchangePath, session.bearerToken, "{}")
        suspend fun bodyFor(status: Int, request: HestiaRequest): String {
            val reply = revocationTransport(status, body.toResponseBody(JsonMediaType)).execute(request)
            assertEquals(status, reply.status)
            return reply.body
        }
        // The statuses with which hestia itself refuses, before it changes anything.
        for (status in listOf(400, 401, 403, 404, 409, 413, 415)) assertEquals("$status", body, bodyFor(status, exchange))
        // With these it may have issued a token, whatever the body says.
        for (status in listOf(408, 429, 500, 502, 503)) assertEquals("$status", "", bodyFor(status, exchange))

        val ignored = listOf(
            HestiaRequest(origin, "POST", HestiaDeviceExchangePath, body = "{}"),
            HestiaRequest(origin, "POST", HestiaDeviceExchangePath, session.bearerToken),
            HestiaRequest(origin, "GET", HestiaDeviceExchangePath, session.bearerToken),
            HestiaRequest(origin, "POST", "/api/me/capabilities", session.bearerToken, "{}"),
        )
        for (request in ignored) assertEquals("", bodyFor(409, request))
    }

    @Test
    fun theCallerLearnsWhetherAnExchangeWasSent() = runTest {
        val transport = FixtureTransport(features(), features(), capabilities(), HestiaResponse(502))
        val api = HestiaDeviceExchangeApi(transport)
        val authorization = checkNotNull(api.probe(session, current))
        var sending = 0
        fails<CancellationException> {
            api.exchange(authorization, "Fixture Android", onSending = { sending++ }, isCurrent = { false })
        }
        assertEquals(0, sending)
        assertEquals(3, transport.requests.size)
        val refused = fails<HestiaDeviceRequestFailure> {
            api.exchange(authorization, "Fixture Android", onSending = { sending++ }, isCurrent = current)
        }
        assertEquals(502, refused.status)
        assertEquals(1, sending)
        assertEquals(4, transport.requests.size)
    }

    @Test
    fun expiryIsDistinctFromRevokedAndInvalidAtTheSelfRevokeEndpoint() = runBlocking {
        val device = credential()
        val denied = listOf(
            """{"ok":false,"error":"device_token_expired"}""",
            """{"ok":false,"error":"device_token_revoked"}""",
            """{"ok":false,"error":"device_token_invalid"}""",
            """{"error":{"code":"device_token_invalid"}}""",
        )
        denied.forEachIndexed { index, payload ->
            val transport = revocationTransport(401, payload.toResponseBody(JsonMediaType)) { request ->
                assertEquals("POST", request.method)
                assertEquals("https://hestia.example/api/budget/receipts/device-token/revoke", request.url.toString())
                assertEquals("Bearer ${device.token}", request.header("Authorization"))
                assertNull(request.header("Cookie"))
                assertNull(request.header("X-Hestia-Contract-Version"))
                assertEquals(Json.parseToJsonElement("""{"token_id":"$tokenId"}"""), request.jsonBody())
                request
            }
            val expected = if (index == 0) HestiaDeviceRevocation.Expired else HestiaDeviceRevocation.Done
            assertEquals(expected, HestiaDeviceExchangeApi(transport).revoke(device))
        }
    }

    @Test
    fun httpSuccessWithoutAnAffirmativeRevocationAcknowledgementRemainsAFailure() = runBlocking {
        val unknownReplies = listOf(
            "" to JsonMediaType,
            "<html>Signed out</html>" to "text/html".toMediaType(),
            """{"ok":false}""" to JsonMediaType,
            """{"ok":"true"}""" to JsonMediaType,
            """{"acknowledged":true}""" to JsonMediaType,
            """{"ok":true""" to JsonMediaType,
        )
        unknownReplies.forEach { (payload, type) ->
            val api = HestiaDeviceExchangeApi(revocationTransport(200, payload.toResponseBody(type)))
            assertEquals(
                HestiaFailureKind.InvalidResponse,
                fails<HestiaFailure> { api.revoke(credential()) }.kind,
            )
        }
    }

    @Test
    fun unclassifiedDenialsAndMisframedHttpRepliesKeepTheirFailureStatus() = runBlocking {
        val expired = """{"ok":false,"error":"device_token_expired"}"""
        val ordinary = listOf(
            "" to JsonMediaType,
            expired to "text/html".toMediaType(),
            """{"ok":false,"error":"auth_required"}""" to JsonMediaType,
            """{"ok":true,"error":"device_token_expired"}""" to JsonMediaType,
            """{"error":"device_token_expired"}""" to JsonMediaType,
            """{"error":{"code":"device_token_expired"}""" to JsonMediaType,
        )
        ordinary.forEach { (payload, type) ->
            val api = HestiaDeviceExchangeApi(revocationTransport(401, payload.toResponseBody(type)))
            assertEquals(401, fails<HestiaDeviceRequestFailure> { api.revoke(credential()) }.status)
        }
        val otherOrigin = revocationTransport(401, expired.toResponseBody(JsonMediaType)) {
            it.newBuilder().url("https://elsewhere.example/api/budget/receipts/device-token/revoke").build()
        }
        assertEquals(401, fails<HestiaDeviceRequestFailure> { HestiaDeviceExchangeApi(otherOrigin).revoke(credential()) }.status)
        val forbidden = revocationTransport(403, expired.toResponseBody(JsonMediaType))
        assertEquals(403, fails<HestiaDeviceRequestFailure> { HestiaDeviceExchangeApi(forbidden).revoke(credential()) }.status)

        val oversized = expired + " ".repeat(4 * 1024)
        val chunked = object : ResponseBody() {
            private val bytes = Buffer().writeUtf8(oversized)
            override fun contentType(): MediaType = JsonMediaType
            override fun contentLength(): Long = -1
            override fun source() = bytes
        }
        listOf(oversized.toResponseBody(JsonMediaType), chunked, byteArrayOf(0xff.toByte()).toResponseBody(JsonMediaType))
            .forEach { body ->
                val api = HestiaDeviceExchangeApi(revocationTransport(401, body))
                assertEquals(401, fails<HestiaDeviceRequestFailure> { api.revoke(credential()) }.status)
            }
    }

    @Test
    fun ordinaryUnauthorizedRequestsKeepTheirStatusAndSuppressTheResponseBody() = runBlocking {
        val body = """{"ok":false,"error":"device_token_expired"}"""
        val requests = listOf(
            HestiaRequest(origin, "GET", "/api/me/capabilities", session.bearerToken),
            HestiaRequest(origin, "GET", "/api/me/capabilities", session.bearerToken, captureDeviceRevocationDenial = true),
            HestiaRequest(origin, "POST", HestiaDeviceSelfRevokePath, credential().token),
            HestiaRequest(origin, "POST", HestiaDeviceSelfRevokePath, captureDeviceRevocationDenial = true),
        )
        requests.forEach {
            val transport = revocationTransport(401, body.toResponseBody(JsonMediaType))
            val reply = transport.execute(it)
            assertEquals(401, reply.status)
            assertEquals("", reply.body)
        }
    }

    private fun revocationTransport(
        status: Int,
        payload: ResponseBody,
        responseRequest: (Request) -> Request = { it },
    ): HttpsHestiaTransport {
        val client = HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
            Response.Builder()
                .request(responseRequest(chain.request()))
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Synthetic response")
                .body(payload)
                .build()
        }.build()
        return HttpsHestiaTransport(client)
    }

    private companion object {
        val JsonMediaType = "application/json; charset=utf-8".toMediaType()
    }

    @Test
    fun delegatedBudgetProbeFailuresLeaveTheFlagOffAndANonObjectIsInvalid() = runTest {
        val thrown = probeDelegated(secondFeatures = { throw HestiaDeviceRequestFailure(503) })
        assertFalse(thrown.canReadBudget)
        assertNull(thrown.exchangeContract)
        val unreadable = probeDelegated(secondFeatures = { HestiaResponse(200, "not-json") })
        assertFalse(unreadable.canReadBudget)
        assertNull(unreadable.exchangeContract)
        val olderShape = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":1,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null}""")
        })
        assertFalse(olderShape.canReadBudget)
        assertEquals(HestiaDelegatedBudgetContract, olderShape.exchangeContract)
        val missingFeatures = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2}""")
        })
        assertFalse(missingFeatures.canReadBudget)
        assertNull(missingFeatures.exchangeContract)
        val missingNativeRead = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"budget_delegated_read":true}""")
        })
        assertFalse(missingNativeRead.canReadBudget)
        assertEquals(HestiaDelegatedBudgetContract, missingNativeRead.exchangeContract)
        val mistypedWithoutNativeRead = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"budget_delegated_read":"true"}""")
        })
        assertFalse(mistypedWithoutNativeRead.canReadBudget)
        assertNull(mistypedWithoutNativeRead.exchangeContract)
        val delegated = """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":"https://hestia.example","budget_delegated_read":true"""
        val mistypedGroupDetail = probeDelegated(secondFeatures = {
            HestiaResponse(200, """$delegated,"receipt_device_group_detail":"true"}""")
        })
        assertTrue(mistypedGroupDetail.canReadBudget)
        assertEquals(HestiaDelegatedBudgetContract, mistypedGroupDetail.exchangeContract)
        val mistypedEvidence = probeDelegated(secondFeatures = {
            HestiaResponse(200, """$delegated,"receipt_device_evidence":"yes"}""")
        })
        assertFalse(mistypedEvidence.canReadBudget)
        assertNull(mistypedEvidence.exchangeContract)
        val mistypedSearch = probeDelegated(secondFeatures = {
            HestiaResponse(200, """$delegated,"receipt_device_transaction_search":"true"}""")
        })
        assertFalse(mistypedSearch.canReadBudget)
        assertNull(mistypedSearch.exchangeContract)
        val mistypedOrigin = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":7,"budget_delegated_read":true}""")
        })
        assertFalse(mistypedOrigin.canReadBudget)
        assertNull(mistypedOrigin.exchangeContract)
        val omittedOrigin = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"budget_delegated_read":true}""")
        })
        assertFalse(omittedOrigin.canReadBudget)
        assertNull(omittedOrigin.exchangeContract)
        val nullBudgetFlag = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":null}""")
        })
        assertFalse(nullBudgetFlag.canReadBudget)
        assertEquals(HestiaDelegatedBudgetContract, nullBudgetFlag.exchangeContract)
        val flagOff = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":false}""")
        })
        assertFalse(flagOff.canReadBudget)
        assertEquals(HestiaDelegatedBudgetContract, flagOff.exchangeContract)
        val stringFlag = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":"true"}""")
        })
        assertFalse(stringFlag.canReadBudget)
        assertNull(stringFlag.exchangeContract)
        val numberFlag = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":1}""")
        })
        assertFalse(numberFlag.canReadBudget)
        assertNull(numberFlag.exchangeContract)
        val objectFlag = probeDelegated(secondFeatures = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":{}}""")
        })
        assertFalse(objectFlag.canReadBudget)
        assertNull(objectFlag.exchangeContract)

        val invalid = HestiaDeviceExchangeApi(HestiaTransport { request ->
            when {
                request.path == "/api/auth/features" -> features()
                else -> HestiaResponse(200, """{"user":"$user","own_budget":null,"delegated_budget":7}""")
            }
        })
        assertEquals(HestiaFailureKind.InvalidResponse, fails<HestiaFailure> { invalid.probe(session, current) }.kind)
    }

    @Test
    fun cancellingTheDelegatedBudgetProbePropagates() = runTest {
        val started = CompletableDeferred<Unit>()
        val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
            if (request.contractVersion == HestiaDelegatedBudgetContract) {
                started.complete(Unit)
                awaitCancellation()
            } else {
                features()
            }
        })
        val waiting = async { api.probe(session, current) }
        started.await()
        waiting.cancelAndJoin()
        assertTrue(waiting.isCancelled)
    }

    @Test
    fun grantEdgesFailClosedForAnOwnerUnknownScopeOrCompleteDelegate() = runTest {
        val delegate = HestiaDeviceAuthorization.decode(session, jsonObject(delegateBudget(edit = true)), true, true)
        assertTrue(delegate.canReadBudget)
        assertFalse(delegate.isDelegatedReadOnly)
        assertFalse(delegate.pairsOwnSlot)

        val budgetOnly = HestiaDeviceAuthorization.decode(session, jsonObject(delegateBudget(edit = false)), true, true)
        val unknown = credential(reply = exchangeReply(scope = "future_scope", permissions = listOf("budget.future")))
        val foreign = checkNotNull(HestiaDeviceCredential.fromExchange(
            HestiaSession(origin, "someone-else", session.bearerToken),
            exchangeReply(actor = "someone-else", owner = "fixture-owner", permissions = listOf("budget.view")),
        ))
        val complete = credential(reply = exchangeReply(owner = "fixture-owner", permissions = listOf("budget.view")))
        val extraReceipt = credential(reply = exchangeReply(
            owner = "fixture-owner",
            permissions = listOf("budget.view", "budget.receipts.add"),
        ))
        assertFalse(budgetOnly.admits(unknown))
        assertFalse(budgetOnly.admits(foreign))
        assertTrue(budgetOnly.admits(complete))
        assertTrue(budgetOnly.allowsBudget(complete))
        assertFalse(budgetOnly.admits(extraReceipt))
        assertFalse(budgetOnly.allowsBudget(unknown))

        val ownBudgetBlocksDelegate = HestiaDeviceAuthorization.decode(
            session,
            jsonObject("""{"user":"$user","own_budget":{"can_view":false,"can_use_receipts":false,"permissions":[]},"delegated_receipts":null,"delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}}"""),
            true,
            true,
        )
        assertFalse(ownBudgetBlocksDelegate.canReadBudget)
        assertFalse(ownBudgetBlocksDelegate.isDelegatedReadOnly)
    }

    private suspend fun probeDelegated(secondFeatures: suspend () -> HestiaResponse): HestiaDeviceAuthorization {
        val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
            when {
                request.path == "/api/auth/features" && request.contractVersion == HestiaDelegatedBudgetContract -> secondFeatures()
                request.path == "/api/auth/features" -> features()
                else -> HestiaResponse(200, delegateBudget(edit = false))
            }
        })
        return checkNotNull(api.probe(session, current))
    }

    private fun delegateBudget(edit: Boolean) = buildJsonObject {
        put("user", user)
        put("own_budget", JsonNull)
        put("delegated_receipts", JsonNull)
        put("delegated_budget", buildJsonObject {
            put("can_view", true)
            put("can_use_receipts", false)
            put("permissions", strings(listOf("budget.view") + if (edit) listOf("budget.edit") else emptyList()))
        })
    }.toString()

    private fun jsonObject(source: String) = Json.parseToJsonElement(source) as JsonObject

    private fun features(budget: Boolean = true): HestiaResponse {
        val flags = listOf("capabilities", "device_exchange", "future_flag") + if (budget) listOf("budget_native_read") else emptyList()
        return HestiaResponse(200, buildJsonObject {
            put("auth_contract", 2)
            put("features", strings(flags))
            put("qr_origin", JsonNull)
        }.toString())
    }

    private fun capabilities(
        actor: String = user,
        own: List<String> = listOf("budget.view", "budget.receipts.add"),
        delegated: List<String> = emptyList(),
    ): HestiaResponse = HestiaResponse(200, buildJsonObject {
        put("user", actor)
        put("actor_tag", fixtureKey(1))
        put("installation_permissions", strings(listOf("ioc.view")))
        put("own_budget", buildJsonObject {
            put("can_view", "budget.view" in own)
            put("can_use_receipts", true)
            put("can_manage_devices", true)
            put("permissions", strings(own))
        })
        put("delegated_receipts", if (delegated.isEmpty()) JsonNull else buildJsonObject {
            put("can_use", true)
            put("permissions", strings(delegated))
        })
        put("household_available", false)
    }.toString())

    private fun exchangeReply(
        actor: String = user,
        owner: String = actor,
        scope: String = "device",
        permissions: List<String> = listOf("budget.view", "budget.receipts.add"),
        tokenByte: Byte = 2,
        ownerKeyByte: Byte = 1,
        bearer: String = "hdt1." + fixtureKey(tokenByte),
    ): JsonObject = buildJsonObject {
        put("actor", actor)
        put("owner", owner)
        put("owner_key", fixtureKey(ownerKeyByte))
        put("scope", scope)
        put("issued_permissions", strings(permissions))
        put("token_id", tokenId)
        put("token", bearer)
        put("expires_at", "2030-04-04T09:30:45.123Z")
    }

    private fun credential(
        origin: HestiaOrigin = this.origin,
        actor: String = user,
        reply: JsonObject = exchangeReply(),
    ): HestiaDeviceCredential = checkNotNull(
        HestiaDeviceCredential.fromExchange(HestiaSession(origin, actor, session.bearerToken), reply),
    )

    private fun strings(values: List<String>): JsonArray = JsonArray(values.map(::JsonPrimitive))

    private fun fixtureKey(value: Byte): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { value })

    private fun Request.jsonBody() = Buffer().let {
        checkNotNull(body).writeTo(it)
        Json.parseToJsonElement(it.readUtf8())
    }

    private suspend inline fun <reified T : Throwable> fails(action: suspend () -> Unit): T {
        try {
            action()
        } catch (error: Throwable) {
            if (error is T) return error
            throw error
        }
        error("Expected ${T::class.java.simpleName}")
    }

    private class FixtureTransport(vararg responses: HestiaResponse) : HestiaTransport {
        private val remaining = responses.toMutableList()
        val requests = mutableListOf<HestiaRequest>()

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests.add(request)
            return remaining.removeFirst()
        }
    }
}
