package ie.klatt.vesta

import java.io.File
import java.time.YearMonth
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        assertFalse(missingKey.hasDelegatedBudgetGrant)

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
        assertFalse(owner.hasDelegatedBudgetGrant)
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
        assertTrue(pairing.state.value.budgetNeedsPairing)
        pairing.pair()
        pairing.state.first { it.canReadNativeBudget && !it.budgetNeedsPairing }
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
        assertEquals(
            listOf(HestiaAlarmAckAllContract, HestiaDelegatedBudgetContract),
            requests.filter { it.path == FeaturesPath }.map { it.contractVersion },
        )
        assertEquals(HestiaDelegatedBudgetContract, requests.single { it.path == CapabilitiesPath }.contractVersion)

        var denials = 0
        val budgetRequests = mutableListOf<HestiaRequest>()
        val store = budgetStore(backgroundScope, budgetRequests, onDenied = { denials++ }) {
            pairing.nativeBudgetAccess()
        }
        store.open()
        val loaded = store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        assertTrue(loaded?.sharedReadOnly == true)
        assertEquals(YearMonth.of(2030, 7), (loaded?.content as HestiaBudgetContent.Loaded).monthly.period)
        assertTrue(budgetRequests.isNotEmpty())
        assertTrue(budgetRequests.all { it.bearerToken == access.credential.token })
        assertTrue("The same requests as the owner's", budgetRequests.none { it.contractVersion == HestiaDelegatedBudgetContract })
        assertEquals(0, denials)
    }

    @Test
    fun aNarrowTokenShowsThePairAgainNoticeAndSettingsWithoutAnExchange() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        assertTrue(vault.save(credential(deviceToken(
            tokenId = "narrow-slot",
            scope = "receipts",
            permissions = listOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit"),
        ))))
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val state = pairing.state.first { !it.isChecking && it.ui != null }
        assertTrue(state.budgetNeedsPairing)
        assertFalse(state.canReadNativeBudget)
        assertEquals(HestiaDevicePairingStatus.Paired, state.ui?.status)
        assertEquals(0, requests.count { it.path == ExchangePath })
        assertEquals("narrow-slot", (vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found).credential.tokenId)

        val actions = homeToolbarItems(
            canReviewReceipts = state.canReviewReceipts,
            canReadBudget = state.canReadNativeBudget,
            canAddReceipt = false,
            calendarAvailable = false,
            onReviewReceipts = {},
            onBudget = {},
            onAddReceipt = {},
            onCalendar = {},
            onSettings = {},
        ).map { it.action }
        assertFalse(actions.contains(HomeAction.Budget))
        assertTrue(actions.contains(HomeAction.Settings))
    }

    @Test
    fun unpairingANarrowTokenThenPairingInstallsBudgetViewAndOpensBudget() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        assertTrue(vault.save(credential(deviceToken(
            tokenId = "narrow-slot",
            scope = "receipts",
            permissions = listOf("budget.receipts.add", "budget.receipts.view", "budget.receipts.edit"),
        ))))
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                ExchangePath -> {
                    assertFalse(requireNotNull(request.body).contains("prior_token"))
                    HestiaResponse(200, deviceToken(tokenId = "fresh-slot", permissions = listOf(BudgetView)))
                }
                RevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val narrow = pairing.state.first { !it.isChecking && it.budgetNeedsPairing && it.ui != null }
        assertTrue(narrow.budgetNeedsUnpair)
        assertEquals(HestiaDevicePairingStatus.Paired, narrow.ui?.status)
        assertFalse(narrow.canPair)
        assertFalse(narrow.ui?.canPairAgain == true)
        assertFalse(narrow.canReadNativeBudget)
        pairing.unpair()
        pairing.state.first { !it.isChecking && it.ui?.status == HestiaDevicePairingStatus.NotPaired && it.canPair }
        pairing.pair()
        pairing.state.first { it.canReadNativeBudget && !it.budgetNeedsPairing && !it.isChecking }
        val access = requireNotNull(pairing.nativeBudgetAccess())
        assertTrue(BudgetView in access.credential.issuedPermissions)
        assertEquals("fresh-slot", access.credential.tokenId)
        assertEquals(1, requests.count { it.path == ExchangePath })
        assertEquals(1, requests.count { it.path == RevokePath })

        val store = budgetStore(backgroundScope, mutableListOf()) { pairing.nativeBudgetAccess() }
        store.open()
        val loaded = store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        assertTrue(loaded?.content is HestiaBudgetContent.Loaded)
    }

    @Test
    fun aReceiptGrantDoesNotOfferScanWhenTheBoundTokenLacksReceiptAdd() = runTest {
        val vault = credentialStore()
        assertTrue(vault.save(credential(deviceToken(permissions = listOf(BudgetView)))))
        val pairing = pairing(backgroundScope, mutableListOf(), vault) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedWithReceipts())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val state = pairing.state.first { !it.isChecking && it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertEquals(false, state.ui?.budgetOnly)
        assertFalse(state.canSubmitReceipt)
        assertFalse(state.canReviewReceipts)
        assertNull(pairing.receiptSubmissionAccess())
        assertNull(pairing.receiptInboxAccess())
        val actions = homeToolbarItems(
            canReviewReceipts = state.canReviewReceipts,
            canReadBudget = state.canReadNativeBudget,
            canAddReceipt = state.canSubmitReceipt,
            canPairDevice = state.denial != null || state.ui?.status != HestiaDevicePairingStatus.Paired,
            calendarAvailable = false,
            onReviewReceipts = {},
            onBudget = {},
            onAddReceipt = {},
            onCalendar = {},
            onSettings = {},
        ).map { it.action }
        assertFalse(actions.contains(HomeAction.AddReceipt))
        assertFalse(actions.contains(HomeAction.ReviewReceipts))
        assertFalse(actions.contains(HomeAction.PairDevice))
        assertEquals(HestiaDevicePairingStatus.Paired, state.ui?.status)
    }

    @Test
    fun anUnpairedBudgetDelegateReachesPairingWithoutAnExchange() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val pairing = pairing(backgroundScope, requests) { request ->
            when (request.path) {
                FeaturesPath -> features(request.contractVersion == HestiaDelegatedBudgetContract)
                CapabilitiesPath -> HestiaResponse(200, delegatedBudget())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        val state = pairing.state.first { !it.isChecking && it.canPair }
        assertTrue(state.budgetNeedsPairing)
        assertFalse(state.budgetNeedsUnpair)
        assertEquals(true, state.ui?.budgetOnly)
        assertEquals(HestiaDevicePairingStatus.NotPaired, state.ui?.status)
        assertEquals(0, requests.count { it.path == ExchangePath })
    }

    @Test
    fun fenceChangesCloseBudgetAndAHeldReadIsDiscarded() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<HestiaResponse>()
        var current: HestiaPairedDeviceAccess? = pairedAccess()
        val held = budgetStore(backgroundScope, mutableListOf(), parkMonthly = { started to release }) { current }
        held.open()
        started.await()
        current = pairedAccess(tokenId = "rotated-slot")
        assertFalse(held.hasCurrentScope())
        held.bind()
        assertNull(held.ui.value)
        assertNull(held.transactions.ui.value)
        assertNull(held.categoryTransactions.ui.value)
        release.complete(HestiaResponse(200, monthly("2030-07")))
        runCurrent()
        assertNull(held.ui.value)

        assertCloses(pairedAccess()) { pairedAccess(capabilities = delegatedBudget(canView = false)) }
        assertCloses(pairedAccess()) {
            pairedAccess(capabilities = delegatedBudget(permissions = listOf(BudgetView)))
        }
        assertCloses(pairedAccess(sessionId = 4)) { pairedAccess(sessionId = 5) }
        assertCloses(pairedAccess(ownerKey = OwnerKey)) { pairedAccess(ownerKey = "e".repeat(43)) }
        assertCloses(pairedAccess()) {
            pairedAccess(capabilities = delegatedBudget(permissions = listOf(BudgetView, "budget.edit")))
        }

        var steady: HestiaPairedDeviceAccess? = pairedAccess(generation = 1)
        val store = budgetStore(backgroundScope, mutableListOf()) { steady }
        store.open()
        store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        steady = pairedAccess(generation = 9)
        assertTrue(store.hasCurrentScope())
        store.bind()
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
        steady = null
        assertFalse(store.hasCurrentScope())
        store.bind()
        assertNull(store.ui.value)
    }

    @Test
    fun anUnrelatedFeatureFlagKeepsAnOpenOwnerBudgetOnTheNextMonth() = runTest {
        var extra = false
        val pairingRequests = mutableListOf<HestiaRequest>()
        val budgetRequests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        assertTrue(vault.save(credential(ownerDeviceToken(), OwnerSession)))
        val pairing = pairing(backgroundScope, pairingRequests, vault) { request ->
            when (request.path) {
                FeaturesPath -> HestiaResponse(
                    200,
                    featureDocument(delegated = false, extraFeature = if (extra) "future_flag" else null),
                )
                CapabilitiesPath -> HestiaResponse(200, ownerBudget())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(OwnerSession)
        pairing.state.first { it.canReadNativeBudget && !it.budgetNeedsPairing }
        val store = budgetStore(backgroundScope, budgetRequests) { pairing.nativeBudgetAccess() }
        store.open()
        store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        extra = true
        pairing.refresh()
        pairing.state.first { !it.isChecking && it.canReadNativeBudget }
        store.bind()
        assertTrue(store.hasCurrentScope())
        assertFalse(store.ui.value?.sharedReadOnly == true)
        store.previousMonth()
        val next = store.ui.first {
            (it?.content as? HestiaBudgetContent.Loaded)?.monthly?.period == YearMonth.of(2030, 6)
        }
        assertTrue(next?.content is HestiaBudgetContent.Loaded)
        assertEquals("2030-06", budgetRequests.last { it.path.endsWith("monthly-budget") }.query["period"])
        assertEquals(0, pairingRequests.count { it.path == ExchangePath })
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

        val ownerWhenProbeThrows = HestiaDeviceExchangeApi(HestiaTransport { request ->
            when {
                request.path == FeaturesPath && request.contractVersion == HestiaDelegatedBudgetContract ->
                    throw HestiaFailure(HestiaFailureKind.Network)
                request.path == FeaturesPath -> HestiaResponse(200, featureDocument(delegated = false))
                else -> HestiaResponse(200, ownerBudget())
            }
        }).probe(OwnerSession) { true }
        val thrown = requireNotNull(ownerWhenProbeThrows)
        assertTrue(thrown.canReadBudget)
        assertNull(thrown.exchangeContract)
    }

    @Test
    fun aHeldRefreshKeepsAnOpenOwnerBudgetWhenTheCompletedFenceIsUnchanged() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdProbe = false
        val vault = credentialStore()
        assertTrue(vault.save(credential(ownerDeviceToken(), OwnerSession)))
        val pairing = pairing(backgroundScope, mutableListOf(), vault) { request ->
            if (holdProbe && request.path == FeaturesPath && request.contractVersion == HestiaAlarmAckAllContract) {
                started.complete(Unit)
                release.await()
            }
            when (request.path) {
                FeaturesPath -> HestiaResponse(200, featureDocument(delegated = false))
                CapabilitiesPath -> HestiaResponse(200, ownerBudget())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(OwnerSession)
        pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        val store = budgetStore(backgroundScope, mutableListOf()) { pairing.nativeBudgetAccess() }
        store.open()
        store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        holdProbe = true
        pairing.refresh()
        started.await()
        store.bind()
        assertTrue(store.hasCurrentScope())
        assertNotNull(pairing.nativeBudgetAccess())
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
        release.complete(Unit)
        pairing.state.first { !it.isChecking && it.canReadNativeBudget }
        store.bind()
        assertTrue(store.hasCurrentScope())
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
    }

    @Test
    fun aHeldCredentialReadKeepsAnOpenOwnerBudgetAndAMonthLoadSucceeds() = runTest {
        val release = CompletableDeferred<Unit>()
        val vault = GatedCredentialStore(folder.newFolder())
        assertTrue(vault.save(credential(ownerDeviceToken(), OwnerSession)))
        val pairing = pairing(backgroundScope, mutableListOf(), vault) { request ->
            when (request.path) {
                FeaturesPath -> HestiaResponse(200, featureDocument(delegated = false))
                CapabilitiesPath -> HestiaResponse(200, ownerBudget())
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(OwnerSession)
        pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        val months = mutableListOf<HestiaRequest>()
        val store = budgetStore(backgroundScope, months) { pairing.nativeBudgetAccess() }
        store.open()
        store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        pairing.observeBudget(store)
        vault.hold(release)
        pairing.refresh()
        vault.entered.await()
        store.bind()
        assertTrue(store.hasCurrentScope())
        assertNotNull(pairing.nativeBudgetAccess())
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
        store.previousMonth()
        store.ui.first {
            (it?.content as? HestiaBudgetContent.Loaded)?.monthly?.period == YearMonth.parse("2030-06")
        }
        assertEquals("2030-06", months.last { it.path.endsWith("monthly-budget") }.query["period"])
        assertTrue(store.hasCurrentScope())
        release.complete(Unit)
        pairing.state.first { !it.isChecking && it.canReadNativeBudget }
        store.bind()
        assertTrue(store.hasCurrentScope())
        val loaded = store.ui.value?.content as HestiaBudgetContent.Loaded
        assertEquals(YearMonth.parse("2030-06"), loaded.monthly.period)
    }

    @Test
    fun aHeldCredentialReadClosesBudgetWhenCapabilitiesLoseBudgetView() = runTest {
        val storageRelease = CompletableDeferred<Unit>()
        val openStarted = CompletableDeferred<Unit>()
        val openBody = CompletableDeferred<HestiaResponse>()
        val monthStarted = CompletableDeferred<Unit>()
        val monthBody = CompletableDeferred<HestiaResponse>()
        var parkedMonths = 0
        var withoutView = false
        val requests = mutableListOf<HestiaRequest>()
        val vault = GatedCredentialStore(folder.newFolder())
        assertTrue(vault.save(credential(ownerDeviceToken(), OwnerSession)))
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> HestiaResponse(200, featureDocument(delegated = false))
                CapabilitiesPath -> HestiaResponse(
                    200,
                    if (withoutView) {
                        """{"user":"$Owner","own_budget":{"can_view":false,"can_use_receipts":false,"permissions":[]},"delegated_receipts":null}"""
                    } else {
                        ownerBudget(listOf(BudgetView, "budget.edit"))
                    },
                )
                RevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(OwnerSession)
        pairing.state.first { it.canReadNativeBudget && !it.isChecking }
        val store = budgetStore(backgroundScope, mutableListOf(), parkMonthly = {
            if (++parkedMonths == 1) {
                openStarted.complete(Unit)
                openStarted to openBody
            } else {
                monthStarted.complete(Unit)
                monthStarted to monthBody
            }
        }) { pairing.nativeBudgetAccess() }
        pairing.observeBudget(store)
        store.open()
        openStarted.await()
        openBody.complete(HestiaResponse(200, monthly("2030-07")))
        store.ui.first { it?.content is HestiaBudgetContent.Loaded }
        runCurrent()
        store.previousMonth()
        monthStarted.await()
        vault.hold(storageRelease)
        withoutView = true
        pairing.refresh()
        vault.entered.await()
        assertTrue(pairing.state.value.isChecking)
        assertFalse(pairing.state.value.canReadNativeBudget)
        assertNull(store.ui.value)
        assertNull(store.transactions.ui.value)
        assertFalse(store.hasCurrentScope())
        pairing.unpair()
        assertEquals(0, requests.count { it.path == RevokePath })
        monthBody.complete(HestiaResponse(200, monthly("2030-06")))
        runCurrent()
        assertNull(store.ui.value)
        storageRelease.complete(Unit)
        pairing.state.first { !it.isChecking }
        assertFalse(pairing.state.value.canReadNativeBudget)
        assertEquals(HestiaDevicePairingStatus.Paired, pairing.state.value.ui?.status)
        assertNull(store.ui.value)
        assertEquals(0, requests.count { it.path == RevokePath })
    }

    @Test
    fun aSameSlotBearerRotationClosesBudget() = runTest {
        val opened = ownerPairedAccess(listOf(BudgetView, "budget.edit"))
        val rotated = ownerPairedAccess(listOf(BudgetView, "budget.edit"), token = "hdt1.${"r".repeat(40)}")
        assertEquals(opened.credential.tokenId, rotated.credential.tokenId)
        assertEquals(opened.credential.ownerKey, rotated.credential.ownerKey)
        assertFalse(opened.credential.token == rotated.credential.token)
        assertCloses(opened) { rotated }
    }

    @Test
    fun anOwnerLosingBudgetEditClosesBudgetWithoutChangingTheCredential() = runTest {
        val opened = ownerPairedAccess(listOf(BudgetView, "budget.edit"))
        val viewOnly = ownerPairedAccess(listOf(BudgetView))
        assertEquals(opened.credential.token, viewOnly.credential.token)
        assertEquals(opened.credential.tokenId, viewOnly.credential.tokenId)
        assertEquals(opened.credential.ownerKey, viewOnly.credential.ownerKey)
        assertCloses(opened) { viewOnly }
    }

    @Test
    fun aFailedDelegatedProbeInstallsALegacyReceiptToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> if (request.contractVersion == HestiaDelegatedBudgetContract) {
                    HestiaResponse(500)
                } else {
                    HestiaResponse(200, featureDocument(delegated = false))
                }
                CapabilitiesPath -> {
                    assertNull(request.contractVersion)
                    HestiaResponse(200, receiptsOnly())
                }
                ExchangePath -> if (request.contractVersion == null) {
                    HestiaResponse(200, deviceToken(scope = "receipts", permissions = listOf("budget.receipts.add")))
                } else {
                    HestiaResponse(200, deviceToken(permissions = listOf(BudgetView, "budget.receipts.add")))
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canPair && !it.isChecking }
        assertFalse(pairing.state.value.canReadNativeBudget)
        pairing.pair()
        pairing.state.first { !it.isChecking && it.ui?.let { ui -> ui.status == HestiaDevicePairingStatus.Paired && !ui.isBusy } == true }
        val saved = vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found
        assertEquals(HestiaDeviceScope.Receipts, saved.credential.scope)
        assertFalse(BudgetView in saved.credential.issuedPermissions)
        assertFalse(pairing.state.value.canReadNativeBudget)
        assertEquals(0, requests.count { it.path == HestiaDeviceSelfRevokePath })
        assertNull(requests.single { it.path == ExchangePath }.contractVersion)
        assertNull(requests.single { it.path == CapabilitiesPath }.contractVersion)
        assertEquals(
            listOf(HestiaAlarmAckAllContract, HestiaDelegatedBudgetContract),
            requests.filter { it.path == FeaturesPath }.map { it.contractVersion },
        )
    }

    @Test
    fun aMalformedDelegatedProbeInstallsALegacyReceiptToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> if (request.contractVersion == HestiaDelegatedBudgetContract) {
                    HestiaResponse(200, """{"auth_contract":"nope"}""")
                } else {
                    HestiaResponse(200, featureDocument(delegated = false))
                }
                CapabilitiesPath -> {
                    assertNull(request.contractVersion)
                    HestiaResponse(200, receiptsOnly())
                }
                ExchangePath -> if (request.contractVersion == null) {
                    HestiaResponse(200, deviceToken(scope = "receipts", permissions = listOf("budget.receipts.add")))
                } else {
                    HestiaResponse(200, deviceToken(permissions = listOf(BudgetView, "budget.receipts.add")))
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canPair && !it.isChecking }
        assertFalse(pairing.state.value.canReadNativeBudget)
        pairing.pair()
        pairing.state.first { !it.isChecking && it.ui?.let { ui -> ui.status == HestiaDevicePairingStatus.Paired && !ui.isBusy } == true }
        val saved = vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found
        assertEquals(HestiaDeviceScope.Receipts, saved.credential.scope)
        assertFalse(BudgetView in saved.credential.issuedPermissions)
        assertFalse(pairing.state.value.canReadNativeBudget)
        assertEquals(0, requests.count { it.path == HestiaDeviceSelfRevokePath })
        assertNull(requests.single { it.path == ExchangePath }.contractVersion)
        assertNull(requests.single { it.path == CapabilitiesPath }.contractVersion)
        assertEquals(
            listOf(HestiaAlarmAckAllContract, HestiaDelegatedBudgetContract),
            requests.filter { it.path == FeaturesPath }.map { it.contractVersion },
        )
    }

    @Test
    fun aMistypedDelegatedFlagInstallsALegacyReceiptToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> if (request.contractVersion == HestiaDelegatedBudgetContract) {
                    HestiaResponse(
                        200,
                        """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,"budget_delegated_read":"true"}""",
                    )
                } else {
                    HestiaResponse(200, featureDocument(delegated = false))
                }
                CapabilitiesPath -> {
                    assertNull(request.contractVersion)
                    HestiaResponse(200, receiptsOnly())
                }
                ExchangePath -> if (request.contractVersion == null) {
                    HestiaResponse(200, deviceToken(scope = "receipts", permissions = listOf("budget.receipts.add")))
                } else {
                    HestiaResponse(200, deviceToken(permissions = listOf(BudgetView, "budget.receipts.add")))
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canPair && !it.isChecking }
        assertFalse(pairing.state.value.canReadNativeBudget)
        pairing.pair()
        pairing.state.first { !it.isChecking && it.ui?.let { ui -> ui.status == HestiaDevicePairingStatus.Paired && !ui.isBusy } == true }
        val saved = vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found
        assertEquals(HestiaDeviceScope.Receipts, saved.credential.scope)
        assertFalse(BudgetView in saved.credential.issuedPermissions)
        assertFalse(pairing.state.value.canReadNativeBudget)
        assertEquals(0, requests.count { it.path == HestiaDeviceSelfRevokePath })
        assertNull(requests.single { it.path == ExchangePath }.contractVersion)
        assertNull(requests.single { it.path == CapabilitiesPath }.contractVersion)
    }

    @Test
    fun aVersionedProbeThatOmitsNativeReadAndMistypesTheFlagInstallsALegacyReceiptToken() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val vault = credentialStore()
        val pairing = pairing(backgroundScope, requests, vault) { request ->
            when (request.path) {
                FeaturesPath -> if (request.contractVersion == HestiaDelegatedBudgetContract) {
                    HestiaResponse(
                        200,
                        """{"auth_contract":2,"features":["capabilities","device_exchange"],"qr_origin":null,"budget_delegated_read":"true"}""",
                    )
                } else {
                    HestiaResponse(200, featureDocument(delegated = false))
                }
                CapabilitiesPath -> {
                    assertNull(request.contractVersion)
                    HestiaResponse(200, receiptsOnly())
                }
                ExchangePath -> if (request.contractVersion == null) {
                    HestiaResponse(200, deviceToken(scope = "receipts", permissions = listOf("budget.receipts.add")))
                } else {
                    HestiaResponse(200, deviceToken(permissions = listOf(BudgetView, "budget.receipts.add")))
                }
                HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected ${request.path}")
            }
        }
        pairing.bind(DelegateSession)
        pairing.state.first { it.canPair && !it.isChecking }
        assertFalse(pairing.state.value.canReadNativeBudget)
        pairing.pair()
        pairing.state.first { !it.isChecking && it.ui?.let { ui -> ui.status == HestiaDevicePairingStatus.Paired && !ui.isBusy } == true }
        val saved = vault.read(Origin, Delegate) as HestiaDeviceCredentialRead.Found
        assertEquals(HestiaDeviceScope.Receipts, saved.credential.scope)
        assertFalse(BudgetView in saved.credential.issuedPermissions)
        assertFalse(pairing.state.value.canReadNativeBudget)
        assertEquals(0, requests.count { it.path == HestiaDeviceSelfRevokePath })
        assertNull(requests.single { it.path == ExchangePath }.contractVersion)
        assertNull(requests.single { it.path == CapabilitiesPath }.contractVersion)
    }

    private fun TestScope.assertCloses(
        opened: HestiaPairedDeviceAccess,
        next: () -> HestiaPairedDeviceAccess,
    ) {
        var current: HestiaPairedDeviceAccess? = opened
        val store = budgetStore(backgroundScope, mutableListOf()) { current }
        store.open()
        runCurrent()
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
        current = next()
        assertFalse(store.hasCurrentScope())
        store.bind()
        assertNull(store.ui.value)
        assertNull(store.transactions.ui.value)
    }

    private fun pairing(
        scope: kotlinx.coroutines.CoroutineScope,
        requests: MutableList<HestiaRequest>,
        vault: HestiaDeviceCredentialStore = credentialStore(),
        reply: suspend (HestiaRequest) -> HestiaResponse,
    ): HestiaDevicePairingController {
        return HestiaDevicePairingController(
            scope,
            vault,
            FileHestiaDevicePairingAttemptStore(folder.newFolder()),
            HestiaDeviceExchangeApi(HestiaTransport { request ->
                requests += request
                reply(request)
            }),
            scheduleRevocations = {},
        )
    }

    private fun budgetStore(
        scope: kotlinx.coroutines.CoroutineScope,
        requests: MutableList<HestiaRequest>,
        parkMonthly: (() -> Pair<CompletableDeferred<Unit>, CompletableDeferred<HestiaResponse>>)? = null,
        onDenied: () -> Unit = {},
        access: () -> HestiaPairedDeviceAccess?,
    ): HestiaBudgetStore = HestiaBudgetStore(
        scope,
        HestiaBudgetApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/budget/analytics/categories" -> HestiaResponse(200, """{"categories":[]}""")
                "/api/budget/analytics/monthly-budget" -> {
                    val gate = parkMonthly?.invoke()
                    if (gate != null) {
                        gate.first.complete(Unit)
                        gate.second.await()
                    } else {
                        HestiaResponse(200, monthly(request.query["period"] ?: "2030-07"))
                    }
                }
                else -> HestiaResponse(503)
            }
        }),
        HestiaBudgetTransactionsApi(HestiaTransport {
            HestiaResponse(200, """{"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}""")
        }),
        access,
        onDenied,
    )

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
                    val negotiated = if (delegatedProbeStatus == 200) HestiaDelegatedBudgetContract else null
                    assertEquals(negotiated, request.contractVersion)
                    assertEquals(actor, session.user)
                    HestiaResponse(200, capabilities)
                }
                else -> error("Unexpected ${request.path}")
            }
        })
        val authorization = requireNotNull(api.probe(session) { true })
        val negotiated = if (delegatedProbeStatus == 200) HestiaDelegatedBudgetContract else null
        assertEquals(negotiated, authorization.exchangeContract)
        return authorization
    }

    private class GatedCredentialStore(directory: File) : HestiaDeviceCredentialStore(directory, FixtureKeys()) {
        val entered = CompletableDeferred<Unit>()
        private var release: CompletableDeferred<Unit>? = null

        fun hold(release: CompletableDeferred<Unit>) {
            this.release = release
        }

        override suspend fun readWithAdmission(origin: HestiaOrigin, actor: String): AdmittedRead {
            release?.let { waiting ->
                release = null
                entered.complete(Unit)
                waiting.await()
            }
            return super.readWithAdmission(origin, actor)
        }
    }

    private fun credentialStore() = HestiaDeviceCredentialStore(folder.newFolder(), FixtureKeys())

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
        const val RevokePath = "/api/budget/receipts/device-token/revoke"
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

        fun json(source: String) = Json.parseToJsonElement(source.trim()) as JsonObject

        fun monthly(period: String) = """
            {"period":"$period","current_month":"2030-07","currency":"EUR","available_currencies":["EUR"],
             "summary":null,"pace":null,"category_spend":[]}
        """.trimIndent()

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

        fun ownerBudget(permissions: List<String> = listOf(BudgetView)) = """
            {"user":"$Owner","own_budget":{"can_view":true,"can_use_receipts":false,"permissions":${permissions.toJson()}},
             "delegated_receipts":null}
        """.trim()

        fun ownerPairedAccess(
            permissions: List<String>,
            token: String = "hdt1.${"o".repeat(40)}",
        ): HestiaPairedDeviceAccess {
            val authorization = HestiaDeviceAuthorization.decode(
                OwnerSession,
                json(ownerBudget(permissions)),
                budgetReadAdvertised = true,
                budgetDelegatedRead = false,
            )
            return HestiaPairedDeviceAccess(
                credential(ownerDeviceToken(token), OwnerSession),
                authorization,
                generation = 1,
                sessionId = 4,
            )
        }

        fun deviceToken(
            token: String = "hdt1.${"d".repeat(40)}",
            tokenId: String = "delegate-slot",
            scope: String = "device",
            permissions: List<String> = listOf(BudgetView),
            actor: String = Delegate,
            owner: String = "owner",
            ownerKey: String = OwnerKey,
        ) = """
            {"token":"$token","token_id":"$tokenId","scope":"$scope","actor":"$actor","owner":"$owner",
             "owner_key":"$ownerKey","issued_permissions":${permissions.toJson()},"expires_at":"2099-01-03T00:00:00Z"}
        """.trim()

        fun ownerDeviceToken(token: String = "hdt1.${"o".repeat(40)}") = deviceToken(
            token = token,
            tokenId = "owner-slot",
            permissions = listOf(BudgetView),
            actor = Owner,
            owner = Owner,
        )

        fun credential(document: String, session: HestiaSession = DelegateSession) = requireNotNull(
            HestiaDeviceCredential.fromExchange(session, json(document)),
        )

        fun pairedAccess(
            tokenId: String = "delegate-slot",
            permissions: List<String> = listOf(BudgetView, "budget.receipts.match"),
            capabilities: String = delegatedWithReceipts(),
            sessionId: Long = 4,
            generation: Long = 1,
            ownerKey: String = OwnerKey,
        ): HestiaPairedDeviceAccess {
            val authorization = HestiaDeviceAuthorization.decode(
                DelegateSession,
                json(capabilities),
                budgetReadAdvertised = true,
                budgetDelegatedRead = true,
            )
            return HestiaPairedDeviceAccess(
                credential(deviceToken(tokenId = tokenId, permissions = permissions, ownerKey = ownerKey)),
                authorization,
                generation,
                sessionId,
            )
        }

        fun List<String>.toJson() = joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
    }
}
