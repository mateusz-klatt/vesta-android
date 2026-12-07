package ie.klatt.vesta

import java.io.File
import java.time.YearMonth
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
    fun cancelDuringParkedWidenRevokesTheMintedToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val exchange = ParkedCall(HestiaResponse(500))
        val orphan = deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "orphaned-slot", permissions = Receipts + BudgetView)
        val pairing = pairing(backgroundScope, requests, vault, attempts) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> exchange.await()
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val continuation = exchange.parked.await()
        assertFalse(exchange.cancelled)
        pairing.refresh()
        pumpUntil { !pairing.state.value.isChecking }
        assertFalse(exchange.cancelled)
        assertEquals(1, requests.count { it.path == ExchangePath })
        continuation.resume(HestiaResponse(200, orphan))
        pumpUntil("orphaned revoke") { requests.count { it.path == HestiaDeviceSelfRevokePath } == 1 }
        runCurrent()

        val revokedBodies = requests.filter { it.path == HestiaDeviceSelfRevokePath }.map { it.body }
        assertEquals(listOf("""{"token_id":"orphaned-slot"}"""), revokedBodies)
        val revoked = requests.single { it.path == HestiaDeviceSelfRevokePath }
        assertTrue(requireNotNull(revoked.body).contains("orphaned-slot"))
        assertEquals("hdt1.${"w".repeat(40)}", revoked.bearerToken)
        assertFalse(exchange.cancelled)
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
        assertTrue(vault.pendingRevocations().isEmpty())
        assertEquals(HestiaPairingAttemptRead.Missing, attempts.read(Origin, Delegate))
        assertTrue(pairing.state.value.canReviewReceipts)
        assertNull(pairing.state.value.problem)
    }

    @Test
    fun staleGenerationRevokesTheUnusedToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val exchange = ParkedCall(HestiaResponse(500))
        val orphan = deviceToken(token = "hdt1.${"s".repeat(40)}", tokenId = "stale-slot", permissions = Receipts + BudgetView)
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> exchange.await()
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val continuation = exchange.parked.await()
        pairing.refresh()
        pumpUntil { !pairing.state.value.isChecking }
        assertFalse(exchange.cancelled)
        continuation.resume(HestiaResponse(200, orphan))
        pumpUntil("stale revoke") {
            !pairing.state.value.isChecking && requests.count { it.path == HestiaDeviceSelfRevokePath } == 1
        }
        runCurrent()

        val revoked = requests.single { it.path == HestiaDeviceSelfRevokePath }
        assertTrue(requireNotNull(revoked.body).contains("stale-slot"))
        assertEquals("hdt1.${"s".repeat(40)}", revoked.bearerToken)
        assertEquals(1, requests.count { it.path == ExchangePath })
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
        assertTrue(pairing.state.value.canReviewReceipts)
        assertNull(pairing.state.value.problem)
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
        assertTrue(vault.enqueueRevocation(widened))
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
        assertTrue(requests.none { it.bearerToken == widened.token })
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
        assertNull(limited.deviceLimit?.tokenId)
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
    fun widenNetworkFailureKeepsReceiptsAndAllowsAnotherWiden() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        var failed = false
        val widened = deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView)
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> if (!failed) {
                    failed = true
                    throw HestiaFailure(HestiaFailureKind.Network)
                } else {
                    HestiaResponse(200, widened)
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val stalled = pairing.state.first { !it.isChecking && it.canReviewReceipts }
        assertTrue(stalled.canResetAttempt)
        assertNull(stalled.problem)
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
        pairing.resetUncertainPairingAfterConfirmation()
        pairing.state.first { !it.canResetAttempt && it.ui?.isBusy != true }
        pairing.refresh()
        pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        assertEquals(2, requests.count { it.path == ExchangePath })
        assertEquals("widened-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
    }

    @Test
    fun cancelBeforeTheReplyKeepsReceiptsAndAllowsAnotherWiden() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val exchange = ParkedCall(HestiaResponse(500))
        var exchanges = 0
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> {
                    exchanges++
                    if (exchanges == 1) {
                        exchange.await()
                    } else {
                        HestiaResponse(
                            200,
                            deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView),
                        )
                    }
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        exchange.parked.await()
        pairing.refresh()
        pumpUntil { !pairing.state.value.isChecking }
        assertFalse(exchange.cancelled)
        assertTrue(pairing.state.value.canReviewReceipts)
        advanceTimeBy(10_000)
        runCurrent()
        pumpUntil("timeout reset") {
            exchange.cancelled && pairing.state.value.canResetAttempt && pairing.state.value.canReviewReceipts
        }
        assertTrue(exchange.cancelled)
        val afterTimeout = pairing.state.value
        assertTrue(afterTimeout.canReviewReceipts)
        assertTrue(afterTimeout.canResetAttempt)
        assertNull(afterTimeout.problem)
        pairing.refresh()
        pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        assertEquals(2, requests.count { it.path == ExchangePath })
        assertEquals("widened-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
    }

    @Test
    fun definiteWidenRefusalsClearTheMarkerAndAServerErrorDoesNot() = runTest {
        val refused = widenThen(HestiaResponse(400, """{"error":{"code":"invalid_scope"}}"""))
        assertTrue(refused.state.canReviewReceipts)
        assertNull(refused.state.problem)
        assertEquals(HestiaPairingAttemptRead.Missing, refused.attempts.read(Origin, Delegate))
        refused.pairing.refresh()
        refused.pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        assertEquals(2, refused.requests.count { it.path == ExchangePath })

        val uncertain = widenThen(HestiaResponse(503))
        assertTrue(uncertain.state.canReviewReceipts)
        assertNull(uncertain.state.problem)
        assertTrue(uncertain.attempts.read(Origin, Delegate) is HestiaPairingAttemptRead.Pending)
        uncertain.pairing.refresh()
        uncertain.pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        assertEquals(2, uncertain.requests.count { it.path == ExchangePath })
    }

    @Test
    fun staleDeviceLimitClearsTheMarkerWithoutNamingTheInstalledSlot() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val exchange = ParkedCall(HestiaResponse(500))
        val pairing = pairing(backgroundScope, requests, vault, attempts) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> exchange.await()
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val continuation = exchange.parked.await()
        pairing.refresh()
        pumpUntil { !pairing.state.value.isChecking }
        continuation.resume(HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}"""))
        val limited = pairing.state.first { it.deviceLimit != null && !it.isChecking }
        assertNull(limited.deviceLimit?.tokenId)
        assertEquals(false, limited.deviceLimit?.isOwner)
        assertTrue(limited.canReviewReceipts)
        assertEquals(HestiaPairingAttemptRead.Missing, attempts.read(Origin, Delegate))
        val exchanges = requests.count { it.path == ExchangePath }
        pairing.refresh()
        pairing.state.first { !it.isChecking && it.deviceLimit != null }
        assertEquals(exchanges, requests.count { it.path == ExchangePath })
    }

    @Test
    fun rejectedWidenIsRevokedAndNotRetried() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        val vault = credentialStore()
        assertTrue(vault.save(narrow))
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> HestiaResponse(
                    200,
                    deviceToken(token = "hdt1.${"u".repeat(40)}", tokenId = "unknown-slot", scope = "future_scope", permissions = listOf("budget.future")),
                )
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { !it.isChecking && it.canReviewReceipts }
        val revoked = requests.single { it.path == HestiaDeviceSelfRevokePath }
        assertTrue(requireNotNull(revoked.body).contains("unknown-slot"))
        val exchanges = requests.count { it.path == ExchangePath }
        pairing.refresh()
        pairing.state.first { !it.isChecking && it.canReviewReceipts }
        assertEquals(exchanges, requests.count { it.path == ExchangePath })
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
    }

    @Test
    fun widenRevokeNetworkFailureStaysQueuedUntilTheNextRefresh() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val narrowBearer = "hdt1.${"n".repeat(40)}"
        val vault = credentialStore()
        assertTrue(vault.save(credential(narrowReceipts(narrowBearer, "narrow-slot"))))
        var revokes = 0
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> HestiaResponse(
                    200,
                    deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView),
                )
                HestiaDeviceSelfRevokePath -> {
                    revokes++
                    if (revokes == 1) throw HestiaFailure(HestiaFailureKind.Network) else HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        assertEquals(listOf("narrow-slot"), vault.pendingRevocations().map { it.tokenId })
        pairing.refresh()
        pairing.state.first { !it.isChecking && vault.pendingRevocations().isEmpty() }
        assertEquals(narrowBearer, requests.last { it.path == HestiaDeviceSelfRevokePath }.bearerToken)
    }

    @Test
    fun aCorruptCredentialFileSkipsPendingRevokes() = runTest {
        val root = folder.newFolder()
        val vault = HestiaDeviceCredentialStore(root, FixtureKeys())
        val orphan = credential(narrowReceipts("hdt1.${"o".repeat(40)}", "orphan-slot"))
        assertTrue(vault.save(credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))))
        assertTrue(vault.enqueueRevocation(orphan))
        File(root, "hestia-device-credential.v1").writeBytes(byteArrayOf(1, 2, 3))
        val requests = mutableListOf<HestiaRequest>()
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val stored = pairing.state.first { !it.isChecking }
        assertEquals(HestiaDevicePairingProblem.Storage, stored.problem)
        assertTrue(requests.none { it.path == HestiaDeviceSelfRevokePath })
        assertEquals(listOf("orphan-slot"), vault.pendingRevocations().map { it.tokenId })
    }

    @Test
    fun anIdOnlyMarkerClearsOnceItsOrphanIsRevoked() = runTest {
        val installed = credential(
            deviceToken(token = "hdt1.${"n".repeat(40)}", tokenId = "installed-slot", permissions = Receipts + BudgetView),
        )
        val orphan = credential(narrowReceipts("hdt1.${"o".repeat(40)}", "orphan-slot"))
        val vault = credentialStore()
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        assertTrue(vault.save(installed))
        assertTrue(vault.enqueueRevocation(orphan))
        val started = attempts.start(Origin, Delegate) as HestiaPairingAttemptStart.Started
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
        val restored = pairing.state.first { !it.isChecking && it.canReviewReceipts }
        assertNull(restored.problem)
        assertTrue(requests.single { it.path == HestiaDeviceSelfRevokePath }.body.orEmpty().contains("orphan-slot"))
        assertEquals(HestiaPairingAttemptRead.Missing, attempts.read(Origin, Delegate))
        assertTrue(vault.pendingRevocations().isEmpty())
    }

    @Test
    fun cancelBeforeTheWidenPostClearsTheMarker() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        assertTrue(vault.save(credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))))
        val attempts = ParkingAttemptStore(FileHestiaDevicePairingAttemptStore(folder.newFolder()))
        val pairing = pairing(backgroundScope, requests, vault, attempts) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> error("Exchange started after cancellation")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val continuation = attempts.parked.await()
        pairing.refresh()
        pumpUntil("refresh during start") { !pairing.state.value.isChecking }
        continuation.resume(Unit)
        pumpUntil("cleared marker") { !pairing.state.value.isChecking && pairing.state.value.canReviewReceipts }
        val settled = pairing.state.value
        runCurrent()
        assertNull(settled.problem)
        assertEquals(0, requests.count { it.path == ExchangePath })
        assertTrue(pairing.state.value.canReviewReceipts)
    }

    @Test
    fun widenInstallFollowsTheCredentialThatIsActuallyStored() = runTest {
        val root = folder.newFolder()
        val keys = FixtureKeys()
        val vault = HestiaDeviceCredentialStore(root, keys)
        val narrow = credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))
        assertTrue(vault.save(narrow))
        val exchange = ParkedCall(HestiaResponse(500))
        val widened = deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView)
        val third = credential(deviceToken(token = "hdt1.${"t".repeat(40)}", tokenId = "third-slot", permissions = Receipts + BudgetView))
        val requests = mutableListOf<HestiaRequest>()
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> exchange.await()
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val replaced = exchange.parked.await()
        // Saving suspends. Doing that on the test coroutine would let the scheduler skip the parked timeout.
        val saved = java.util.concurrent.atomic.AtomicBoolean(false)
        val writer = Thread { saved.set(runBlocking { vault.save(third) }) }
        writer.isDaemon = true
        writer.start()
        writer.join(5_000)
        assertFalse(writer.isAlive)
        assertTrue(saved.get())
        replaced.resume(HestiaResponse(200, widened))
        pumpUntil("replaced credential revokes") {
            !pairing.state.value.isChecking && requests.count { it.path == HestiaDeviceSelfRevokePath } == 2
        }
        runCurrent()
        val revokedBodies = requests.filter { it.path == HestiaDeviceSelfRevokePath }.map { it.body.orEmpty() }
        assertEquals(2, revokedBodies.size)
        assertTrue(revokedBodies.any { it.contains("narrow-slot") })
        assertTrue(revokedBodies.any { it.contains("widened-slot") })
        assertEquals("third-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)

        val missingRoot = folder.newFolder()
        val missingVault = HestiaDeviceCredentialStore(missingRoot, FixtureKeys())
        assertTrue(missingVault.save(narrow))
        val missingExchange = ParkedCall(HestiaResponse(500))
        val missingRequests = mutableListOf<HestiaRequest>()
        val missingPairing = pairing(backgroundScope, missingRequests, missingVault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> missingExchange.await()
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        missingPairing.bind(DelegateSession)
        val deleted = missingExchange.parked.await()
        assertTrue(File(missingRoot, "hestia-device-credential.v1").delete())
        deleted.resume(HestiaResponse(200, widened))
        pumpUntil("missing credential install") {
            missingPairing.state.value.canReadNativeBudget && !missingPairing.state.value.isChecking
        }
        assertEquals("widened-slot", (missingVault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
        assertTrue(missingRequests.single { it.path == HestiaDeviceSelfRevokePath }.body.orEmpty().contains("narrow-slot"))

        val corruptRoot = folder.newFolder()
        val corruptVault = HestiaDeviceCredentialStore(corruptRoot, FixtureKeys())
        assertTrue(corruptVault.save(narrow))
        val corruptExchange = ParkedCall(HestiaResponse(500))
        val corruptRequests = mutableListOf<HestiaRequest>()
        val corruptPairing = pairing(backgroundScope, corruptRequests, corruptVault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> corruptExchange.await()
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        corruptPairing.bind(DelegateSession)
        val damaged = corruptExchange.parked.await()
        File(corruptRoot, "hestia-device-credential.v1").writeBytes(byteArrayOf(9, 9, 9))
        damaged.resume(HestiaResponse(200, widened))
        pumpUntil("corrupt credential revoke") {
            !corruptPairing.state.value.isChecking && corruptRequests.any { it.path == HestiaDeviceSelfRevokePath }
        }
        runCurrent()
        val revokedIds = corruptRequests.filter { it.path == HestiaDeviceSelfRevokePath }.map { it.body.orEmpty() }
        assertTrue(revokedIds.single().contains("widened-slot"))
        assertTrue(corruptVault.pendingRevocations().isEmpty())

        val blockedKeys = FixtureKeys()
        val blockedVault = HestiaDeviceCredentialStore(folder.newFolder(), blockedKeys)
        assertTrue(blockedVault.save(narrow))
        val blockedExchange = ParkedCall(HestiaResponse(500))
        val blockedRequests = mutableListOf<HestiaRequest>()
        val blockedPairing = pairing(backgroundScope, blockedRequests, blockedVault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> blockedExchange.await()
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        blockedPairing.bind(DelegateSession)
        val blocked = blockedExchange.parked.await()
        blockedKeys.hideKey = true
        blocked.resume(HestiaResponse(200, widened))
        pumpUntil("blocked key") {
            !blockedPairing.state.value.isChecking &&
                blockedPairing.state.value.problem == HestiaDevicePairingProblem.Storage
        }
        val stored = blockedPairing.state.value
        assertTrue(stored.canReviewReceipts)
        // The queue cannot be read while the key is hidden, so the orphan stays queued and is not revoked.
        assertTrue(blockedRequests.none { it.path == HestiaDeviceSelfRevokePath })
        blockedKeys.hideKey = false
        assertEquals("narrow-slot", (blockedVault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)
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

    private suspend fun kotlinx.coroutines.test.TestScope.widenThen(firstExchange: HestiaResponse): WidenAttempt {
        val requests = mutableListOf<HestiaRequest>()
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val vault = credentialStore()
        assertTrue(vault.save(credential(narrowReceipts("hdt1.${"n".repeat(40)}", "narrow-slot"))))
        var exchanges = 0
        val pairing = pairing(backgroundScope, requests, vault, attempts) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> {
                    exchanges++
                    if (exchanges == 1) {
                        firstExchange
                    } else {
                        HestiaResponse(
                            200,
                            deviceToken(token = "hdt1.${"w".repeat(40)}", tokenId = "widened-slot", permissions = Receipts + BudgetView),
                        )
                    }
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val state = pairing.state.first { !it.isChecking && it.canReviewReceipts }
        return WidenAttempt(pairing, requests, attempts, state)
    }

    private class WidenAttempt(
        val pairing: HestiaDevicePairingController,
        val requests: List<HestiaRequest>,
        val attempts: HestiaDevicePairingAttemptStore,
        val state: HestiaDevicePairingState,
    )

    private class ParkedCall<T>(private val fallback: T) {
        val parked = CompletableDeferred<CancellableContinuation<T>>()
        var cancelled = false

        suspend fun await(): T = suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancelled = true }
            if (!parked.complete(continuation)) continuation.resume(fallback)
        }
    }

    /**
     * A parked widen is bounded by a 10s call timeout on this test scheduler. Suspending the test
     * while that timer is queued makes runTest skip the 10s and cancel the call. Pump only the
     * tasks already due, and leave virtual time alone, so Dispatchers.IO can finish.
     */
    private fun TestScope.pumpUntil(label: String = "pairing state", ready: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!ready()) {
            runCurrent()
            if (ready()) return
            check(System.nanoTime() < deadline) {
                "Timed out waiting for $label at virtual time ${testScheduler.currentTime}"
            }
            Thread.sleep(10)
        }
    }

    private class ParkingAttemptStore(private val inner: HestiaDevicePairingAttemptStore) : HestiaDevicePairingAttemptStore {
        val parked = CompletableDeferred<CancellableContinuation<Unit>>()
        private var parks = 0

        override suspend fun read(origin: HestiaOrigin, actor: String) = inner.read(origin, actor)

        override suspend fun start(origin: HestiaOrigin, actor: String): HestiaPairingAttemptStart {
            val started = inner.start(origin, actor)
            if (parks++ == 0) suspendCancellableCoroutine { parked.complete(it) }
            return started
        }

        override suspend fun clearIfIdle(
            origin: HestiaOrigin,
            actor: String,
            expected: HestiaPairingAttempt,
        ) = inner.clearIfIdle(origin, actor, expected)
    }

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
        var hideKey = false
        override fun current(): SecretKey? = if (hideKey) null else key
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
