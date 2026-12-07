package ie.klatt.vesta

import java.time.YearMonth
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaDelegatedBudgetTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun capabilityAbsentKeepsTodaysReceiptsOnlyBehavior() = runTest {
        val missingKey = probe(delegatedFlag = true, capabilities = receiptsOnly(includeDelegatedBudgetKey = false))
        assertFalse(missingKey.canReadBudget)
        assertTrue(missingKey.canAddReceipt)
        assertFalse(missingKey.isDelegatedReadOnly)

        val explicitNull = HestiaDeviceAuthorization.decode(
            DelegateSession,
            json(receiptsOnly(includeDelegatedBudgetKey = true)),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        assertFalse(explicitNull.canReadBudget)

        val cannotView = HestiaDeviceAuthorization.decode(
            DelegateSession,
            json(delegatedBudget(canView = false, permissions = listOf(BudgetView))),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        assertFalse(cannotView.canReadBudget)

        val missingPermission = HestiaDeviceAuthorization.decode(
            DelegateSession,
            json(delegatedBudget(canView = true, permissions = listOf("budget.receipts.match"))),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        assertFalse(missingPermission.canReadBudget)

        val withoutFlag = probe(delegatedFlag = false, capabilities = delegatedBudget())
        assertFalse(withoutFlag.canReadBudget)

        val dualGrant = HestiaDeviceAuthorization.decode(
            DelegateSession,
            json(
                """{"user":"$Delegate","own_budget":{"can_view":true,"can_use_receipts":false,"permissions":["$BudgetView"]},
                "delegated_receipts":null,"delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["$BudgetView"]}}""",
            ),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        assertFalse(dualGrant.canReadBudget)

        val ownObjectBlocksDelegate = HestiaDeviceAuthorization.decode(
            DelegateSession,
            json(
                """{"user":"$Delegate","own_budget":{"can_view":false,"can_use_receipts":false,"permissions":[]},
                "delegated_receipts":null,"delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["$BudgetView"]}}""",
            ),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        assertFalse(ownObjectBlocksDelegate.canReadBudget)

        val owner = probe(delegatedFlag = false, capabilities = ownerBudget(), actor = Owner, session = OwnerSession)
        assertTrue(owner.canReadBudget)
        assertFalse(owner.isDelegatedReadOnly)
        assertTrue(owner.pairsOwnSlot)
    }

    @Test
    fun presentReadOnlyUsesTheOwnerScreensWithoutAPriorTokenOrOwnerName() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val pairing = pairing(backgroundScope, requests) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedBudget())
                ExchangePath -> HestiaResponse(200, deviceToken())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canPair }
        assertEquals(true, pairing.state.value.ui?.budgetOnly)
        pairing.pair()
        pairing.state.first { it.canReadNativeBudget }
        val access = requireNotNull(pairing.nativeBudgetAccess())
        assertTrue(access.authorization.isDelegatedReadOnly)
        assertFalse(access.authorization.pairsOwnSlot)
        assertEquals("owner", access.credential.owner)
        assertEquals(Delegate, access.credential.actor)
        assertNull(pairing.receiptInboxAccess())
        assertNull(pairing.receiptSubmissionAccess())

        val exchange = requests.single { it.path == ExchangePath }
        assertEquals(HestiaDelegatedBudgetContract, exchange.contractVersion)
        assertFalse(requireNotNull(exchange.body).contains("prior_token"))
        assertEquals(listOf(null, HestiaDelegatedBudgetContract), requests.filter { it.path == FeaturesPath }.map { it.contractVersion })
        assertEquals(HestiaDelegatedBudgetContract, requests.single { it.path == CapabilitiesPath }.contractVersion)

        var denials = 0
        val budgetRequests = mutableListOf<HestiaRequest>()
        val store = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi(HestiaTransport { request ->
                budgetRequests += request
                when (request.path) {
                    "/api/budget/analytics/monthly-budget" -> HestiaResponse(200, Monthly)
                    "/api/budget/analytics/categories" -> HestiaResponse(200, """{"categories":[]}""")
                    else -> HestiaResponse(503)
                }
            }),
            HestiaBudgetTransactionsApi(HestiaTransport {
                HestiaResponse(200, """{"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}""")
            }),
            { pairing.nativeBudgetAccess() },
            { denials++ },
        )
        store.open()
        val loaded = store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        assertTrue(loaded?.sharedReadOnly == true)
        assertEquals(YearMonth.of(2030, 7), (loaded?.content as HestiaBudgetContent.Loaded).monthly.period)
        assertTrue(budgetRequests.isNotEmpty())
        assertTrue(budgetRequests.all { it.contractVersion == null && it.bearerToken == access.credential.token })
        assertEquals(0, denials)
    }

    @Test
    fun revokedMidSessionClosesOnlyBudget() = runTest {
        var granted = true
        val store = credentialStore()
        assertTrue(store.save(credential(deviceToken(permissions = Receipts + BudgetView))))
        val pairing = pairing(backgroundScope, mutableListOf(), store) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, if (granted) delegatedWithReceipts() else receiptsKeepingReview())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canReadNativeBudget && it.canReviewReceipts }
        val budget = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi(HestiaTransport { request ->
                if (request.path == "/api/budget/analytics/categories") HestiaResponse(200, """{"categories":[]}""")
                else HestiaResponse(200, Monthly)
            }),
            HestiaBudgetTransactionsApi(HestiaTransport {
                HestiaResponse(200, """{"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}""")
            }),
            { pairing.nativeBudgetAccess() },
            {},
        )
        budget.open()
        budget.ui.first { it?.content is HestiaBudgetContent.Loaded }

        granted = false
        pairing.refresh()
        pairing.state.first { !it.isChecking && !it.canReadNativeBudget && it.canReviewReceipts }
        assertNull(pairing.nativeBudgetAccess())
        assertTrue(requireNotNull(pairing.receiptInboxAccess()).grants.containsAll(ReceiptReview))
        budget.bind()
        assertNull(budget.ui.value)
        assertEquals(HestiaDevicePairingStatus.Paired, pairing.state.value.ui?.status)
    }

    @Test
    fun staleBudgetResponseAfterRevokeDoesNotApply() = runTest {
        for (lateStatus in listOf(200, 403)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<HestiaResponse>()
            val opened = delegatedAccess(generation = 1)
            var generation = opened.generation
            var denials = 0
            val store = HestiaBudgetStore(
                backgroundScope,
                HestiaBudgetApi(HestiaTransport { request ->
                    if (request.path == "/api/budget/analytics/monthly-budget") {
                        started.complete(Unit)
                        release.await()
                    } else {
                        HestiaResponse(200, """{"categories":[]}""")
                    }
                }),
                HestiaBudgetTransactionsApi(HestiaTransport {
                    HestiaResponse(200, """{"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}""")
                }),
                { opened.takeIf { it.generation == generation } },
                { denials++ },
            )
            store.open()
            started.await()
            generation = 2
            release.complete(
                HestiaResponse(
                    lateStatus,
                    if (lateStatus == 200) Monthly else """{"error":{"code":"budget_forbidden"}}""",
                ),
            )
            runCurrent()
            assertFalse(store.ui.value?.content is HestiaBudgetContent.Loaded)
            assertEquals(0, denials)
            store.bind()
            assertNull(store.ui.value)
        }
    }

    @Test
    fun olderServerAndUnsupportedVersionFallBack() = runTest {
        val ownerWhenProbeFails = probe(
            delegatedFlag = true,
            capabilities = ownerBudget(),
            actor = Owner,
            session = OwnerSession,
            delegatedProbeStatus = 500,
        )
        assertTrue(ownerWhenProbeFails.canReadBudget)
        assertFalse(ownerWhenProbeFails.isDelegatedReadOnly)

        val delegateWhenProbeFails = probe(
            delegatedFlag = true,
            capabilities = delegatedWithReceipts(),
            delegatedProbeStatus = 500,
        )
        assertFalse(delegateWhenProbeFails.canReadBudget)
        assertTrue(delegateWhenProbeFails.canAddReceipt)

        val delegateWhenProbeOmitsFlag = probe(delegatedFlag = false, capabilities = delegatedWithReceipts())
        assertFalse(delegateWhenProbeOmitsFlag.canReadBudget)
        assertTrue(delegateWhenProbeOmitsFlag.canAddReceipt)

        val delegateWhenProbeThrows = HestiaDeviceExchangeApi(HestiaTransport { request ->
            when {
                request.path == FeaturesPath && request.contractVersion == HestiaDelegatedBudgetContract ->
                    throw HestiaFailure(HestiaFailureKind.Network)
                request.path == FeaturesPath -> HestiaResponse(200, featureDocument(delegated = false))
                else -> HestiaResponse(200, ownerBudget())
            }
        }).probe(OwnerSession) { true }
        assertTrue(requireNotNull(delegateWhenProbeThrows).canReadBudget)
    }

    @Test
    fun delegatedWidenExchangesAFreshTokenAndRevokesTheNarrowOne() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(
            deviceToken(
                token = "hdt1.${"n".repeat(40)}",
                tokenId = "narrow-slot",
                scope = "receipts",
                permissions = listOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit"),
            ),
        )
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> HestiaResponse(
                    200,
                    deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView),
                )
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canReadNativeBudget && it.canReviewReceipts }
        val saved = (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential
        assertEquals("widened-slot", saved.tokenId)
        assertEquals(HestiaDeviceScope.Device, saved.scope)
        val exchange = requests.single { it.path == ExchangePath }
        assertEquals(HestiaDelegatedBudgetContract, exchange.contractVersion)
        assertFalse(requireNotNull(exchange.body).contains("prior_token"))
        val revoked = requests.single { it.path == HestiaDeviceSelfRevokePath }
        assertTrue(requireNotNull(revoked.body).contains("narrow-slot"))
        assertEquals(narrow.token, revoked.bearerToken)

        val exchanges = requests.count { it.path == ExchangePath }
        pairing.refresh()
        pairing.state.first { !it.isChecking && it.canReadNativeBudget }
        assertEquals(exchanges, requests.count { it.path == ExchangePath })
    }

    @Test
    fun cancelAfterDelegatedExchangeRevokesTheNewToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val controllerJob = Job(backgroundScope.coroutineContext[Job])
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<HestiaResponse>()
        val orphan = deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "orphaned-slot", permissions = Receipts + BudgetView)
        val pairing = pairing(
            CoroutineScope(backgroundScope.coroutineContext + controllerJob),
            requests,
            vault,
            attempts,
        ) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> {
                    entered.complete(Unit)
                    val response = release.await()
                    controllerJob.cancel()
                    response
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        entered.await()
        assertTrue(attempts.read(Origin, Delegate) is HestiaPairingAttemptRead.Pending)
        release.complete(HestiaResponse(200, orphan))
        controllerJob.children.toList().joinAll()

        val revoked = requests.single { it.path == HestiaDeviceSelfRevokePath }
        assertTrue(requireNotNull(revoked.body).contains("orphaned-slot"))
        assertEquals("hdt1.${"w".repeat(40)}", revoked.bearerToken)
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
        assertTrue(vault.pendingRevocations().isEmpty())
        assertEquals(HestiaPairingAttemptRead.Missing, attempts.read(Origin, Delegate))
    }

    @Test
    fun staleGenerationRevokesTheUnusedToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<HestiaResponse>()
        var controllerRef: HestiaDevicePairingController? = null
        var widened = false
        val orphan = deviceToken(token = "hdt1.${"s".repeat(40)}", tokenId = "stale-slot", permissions = Receipts + BudgetView)
        controllerRef = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> if (!widened) {
                    widened = true
                    entered.complete(Unit)
                    val response = release.await()
                    controllerRef?.refresh()
                    response
                } else {
                    HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}""")
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        val controller = requireNotNull(controllerRef)
        controller.bind(DelegateSession)
        entered.await()
        release.complete(HestiaResponse(200, orphan))
        controller.state.first {
            !it.isChecking && requests.any { it.path == HestiaDeviceSelfRevokePath && it.body?.contains("stale-slot") == true }
        }

        val revoked = requests.filter { it.path == HestiaDeviceSelfRevokePath && it.body?.contains("stale-slot") == true }
        assertTrue(revoked.isNotEmpty())
        assertTrue(revoked.all { it.bearerToken == "hdt1.${"s".repeat(40)}" })
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
    }

    @Test
    fun failedRevokeIsRetriedFromDurableState() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrowBearer = "hdt1.${"n".repeat(40)}"
        val narrow = credential(narrowReceipts(narrowBearer, "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        var revokeStatus = 503
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> HestiaResponse(
                    200,
                    deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView),
                )
                HestiaDeviceSelfRevokePath -> HestiaResponse(revokeStatus, if (revokeStatus == 200) """{"ok":true}""" else "")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        assertEquals("widened-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
        assertEquals(listOf("narrow-slot"), vault.pendingRevocations().map { it.tokenId })
        val exchanges = requests.count { it.path == ExchangePath }

        revokeStatus = 200
        pairing.refresh()
        pairing.state.first { !it.isChecking && vault.pendingRevocations().isEmpty() }
        val retried = requests.last { it.path == HestiaDeviceSelfRevokePath }
        assertEquals(narrowBearer, retried.bearerToken)
        assertTrue(requireNotNull(retried.body).contains("narrow-slot"))
        assertEquals(exchanges, requests.count { it.path == ExchangePath })
        assertTrue(pairing.state.value.canReadNativeBudget)
    }

    @Test
    fun restartMidSwapRevokesThePreviousToken() = runTest {
        val narrowBearer = "hdt1.${"n".repeat(40)}"
        val narrow = credential(narrowReceipts(narrowBearer, "narrow-slot"))
        val widened = credential(deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView))
        val vault = credentialStore()
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        assertTrue(vault.save(widened))
        assertTrue(vault.enqueueRevocation(narrow))
        val started = attempts.start(Origin, Delegate) as HestiaPairingAttemptStart.Started
        assertTrue(started.lease.recordVerifiedSlot(widened.tokenId))
        started.lease.close()

        val requests = mutableListOf<HestiaRequest>()
        val pairing = pairing(backgroundScope, requests, vault, attempts) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val restored = pairing.state.first { it.canReadNativeBudget && !it.isChecking && it.canReviewReceipts }
        assertNull(restored.problem)
        val revoked = requests.single { it.path == HestiaDeviceSelfRevokePath }
        assertEquals(narrowBearer, revoked.bearerToken)
        assertTrue(requireNotNull(revoked.body).contains("narrow-slot"))
        assertEquals("widened-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
        assertTrue(vault.pendingRevocations().isEmpty())
        assertEquals(HestiaPairingAttemptRead.Missing, attempts.read(Origin, Delegate))
        assertEquals(0, requests.count { it.path == ExchangePath })
    }

    @Test
    fun widenDeviceLimitIsRememberedAndUsesTheDelegateNotice() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val limited = pairing.state.first { it.deviceLimit != null && !it.isChecking }
        assertEquals(false, limited.deviceLimit?.isOwner)
        assertEquals("narrow-slot", limited.deviceLimit?.tokenId)
        assertEquals(R.string.hestia_pairing_device_limit_delegate, limited.displayMessage())
        assertEquals(HestiaDevicePairingStatus.Paired, limited.ui?.status)
        assertTrue(limited.canReviewReceipts)
        val exchanges = requests.count { it.path == ExchangePath }
        assertEquals(1, exchanges)

        pairing.refresh()
        pairing.state.first { !it.isChecking && it.deviceLimit != null }
        assertEquals(exchanges, requests.count { it.path == ExchangePath })
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
    }

    @Test
    fun readOnlyDelegateDeviceLimitDoesNotUseTheOwnerNotice() = runTest {
        val pairing = pairing(backgroundScope, mutableListOf()) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedBudget())
                ExchangePath -> HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canPair }
        pairing.pair()
        val limit = pairing.state.first { it.deviceLimit != null }.deviceLimit
        assertEquals(false, limit?.isOwner)
    }

    @Test
    fun unknownEnumsAndOptionalFieldsDegrade() = runTest {
        val future = credential(deviceToken(scope = "future_scope"))
        assertEquals(HestiaDeviceScope.Unknown, future.scope)
        val authorization = HestiaDeviceAuthorization.decode(
            DelegateSession,
            json(delegatedBudget(permissions = listOf(BudgetView, "budget.future.admin"))),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        assertFalse(authorization.allowsBudget(future))
        assertTrue(authorization.canReadBudget)
        assertTrue(authorization.isDelegatedReadOnly)
        assertFalse(authorization.allowsBudget(credential(deviceToken(scope = "receipts", permissions = listOf("budget.receipts.add")))))

        val probed = probe(
            delegatedFlag = true,
            capabilities = delegatedBudget(permissions = listOf(BudgetView, "budget.future.admin")),
            extraFeature = "future_feature",
        )
        assertTrue(probed.canReadBudget)
        assertTrue(probed.isDelegatedReadOnly)

        val omitted = HestiaDeviceAuthorization.decode(
            DelegateSession,
            json(receiptsOnly(includeDelegatedBudgetKey = false)),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        assertFalse(omitted.canReadBudget)
        assertTrue(omitted.canAddReceipt)
    }

    private fun credentialStore() = HestiaDeviceCredentialStore(folder.newFolder(), FixtureKeys())

    private fun pairing(
        scope: kotlinx.coroutines.CoroutineScope,
        requests: MutableList<HestiaRequest>,
        vault: HestiaDeviceCredentialStore = credentialStore(),
        attempts: HestiaDevicePairingAttemptStore = FileHestiaDevicePairingAttemptStore(folder.newFolder()),
        reply: suspend (HestiaRequest) -> HestiaResponse,
    ): HestiaDevicePairingController {
        return HestiaDevicePairingController(
            scope,
            vault,
            attempts,
            HestiaDeviceExchangeApi(HestiaTransport { request ->
                requests += request
                reply(request)
            }),
        )
    }

    private suspend fun probe(
        delegatedFlag: Boolean,
        capabilities: String,
        actor: String = Delegate,
        session: HestiaSession = DelegateSession,
        delegatedProbeStatus: Int = 200,
        extraFeature: String? = null,
    ): HestiaDeviceAuthorization {
        val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
            when (request.path) {
                FeaturesPath -> if (request.contractVersion == HestiaDelegatedBudgetContract) {
                    if (delegatedProbeStatus != 200) HestiaResponse(delegatedProbeStatus)
                    else HestiaResponse(200, featureDocument(delegatedFlag, extraFeature))
                } else {
                    HestiaResponse(200, featureDocument(delegated = false, extraFeature))
                }
                CapabilitiesPath -> {
                    assertEquals(HestiaDelegatedBudgetContract, request.contractVersion)
                    assertEquals(actor, session.user)
                    HestiaResponse(200, capabilities)
                }
                else -> error("Unexpected ${request.path}")
            }
        })
        return requireNotNull(api.probe(session) { true })
    }

    private class FixtureKeys : HestiaDeviceCredentialKeys {
        private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        override fun current(): SecretKey = key
        override fun getOrCreate(): SecretKey = key
    }

    private companion object {
        const val Delegate = "delegate"
        const val Owner = "fixture-owner"
        const val BudgetView = "budget.view"
        const val FeaturesPath = "/api/auth/features"
        const val CapabilitiesPath = "/api/me/capabilities"
        const val ExchangePath = "/api/auth/device-token"
        val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val DelegateSession = HestiaSession(Origin, Delegate, "synthetic-installation-bearer")
        val OwnerSession = HestiaSession(Origin, Owner, "synthetic-installation-bearer")
        val OwnerKey = "d".repeat(43)
        val Receipts = listOf(
            "budget.receipts.add",
            "budget.receipts.view",
            "budget.receipts.edit",
            "budget.receipts.match",
        )
        val ReceiptReview = setOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit")
        const val Monthly = """
            {"period":"2030-07","current_month":"2030-07","currency":"EUR","available_currencies":["EUR"],
             "summary":null,"pace":null,"category_spend":[]}
        """

        fun json(source: String) = Json.parseToJsonElement(source.trim()) as JsonObject

        fun featureDocument(delegated: Boolean, extraFeature: String? = null): String {
            val names = listOf("capabilities", "device_exchange", "budget_native_read") + listOfNotNull(extraFeature)
            return buildJsonObject {
                put("auth_contract", 2)
                put("features", kotlinx.serialization.json.JsonArray(names.map(::JsonPrimitive)))
                put("qr_origin", kotlinx.serialization.json.JsonNull)
                if (delegated) put("budget_delegated_read", true)
            }.toString()
        }

        fun features(delegated: Boolean) = HestiaResponse(200, featureDocument(delegated))

        fun receiptsKeepingReview() = """
            {"user":"$Delegate","own_budget":null,"delegated_receipts":{"can_use":true,"permissions":${Receipts.toJson()}}}
        """.trim()

        fun receiptsOnly(includeDelegatedBudgetKey: Boolean = true) = buildString {
            append("""{"user":"$Delegate","own_budget":null,"delegated_receipts":{"can_use":true,"permissions":["budget.receipts.add"]}""")
            if (includeDelegatedBudgetKey) append(""","delegated_budget":null""")
            append("}")
        }

        fun delegatedBudget(
            canView: Boolean = true,
            permissions: List<String> = listOf(BudgetView),
        ) = """
            {"user":"$Delegate","own_budget":null,"delegated_receipts":null,
             "delegated_budget":{"can_view":$canView,"can_use_receipts":false,"permissions":${permissions.toJson()}}}
        """.trim()

        fun delegatedWithReceipts() = """
            {"user":"$Delegate","own_budget":null,
             "delegated_receipts":{"can_use":true,"permissions":${Receipts.toJson()}},
             "delegated_budget":{"can_view":true,"can_use_receipts":true,"permissions":${(Receipts + BudgetView).toJson()}}}
        """.trim()

        fun ownerBudget() = """
            {"user":"$Owner","own_budget":{"can_view":true,"can_use_receipts":false,"permissions":["$BudgetView"]},
             "delegated_receipts":null}
        """.trim()

        fun narrowReceipts(token: String, tokenId: String) = deviceToken(
            token = token,
            tokenId = tokenId,
            scope = "receipts",
            permissions = listOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit"),
        )

        fun deviceToken(
            token: String = "hdt1.${"d".repeat(40)}",
            tokenId: String = "delegate-slot",
            scope: String = "device",
            permissions: List<String> = listOf(BudgetView),
            actor: String = Delegate,
        ) = """
            {"token":"$token","token_id":"$tokenId","scope":"$scope","actor":"$actor","owner":"owner",
             "owner_key":"$OwnerKey","issued_permissions":${permissions.toJson()},"expires_at":"2099-01-03T00:00:00Z"}
        """.trim()

        fun credential(document: String) = requireNotNull(
            HestiaDeviceCredential.fromExchange(DelegateSession, json(document)),
        )

        fun delegatedAccess(generation: Long): HestiaPairedDeviceAccess {
            val authorization = HestiaDeviceAuthorization.decode(
                DelegateSession,
                json(delegatedBudget()),
                budgetReadAdvertised = true,
                budgetDelegatedRead = true,
            )
            return HestiaPairedDeviceAccess(credential(deviceToken()), authorization, generation)
        }

        fun List<String>.toJson() = joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
    }
}
