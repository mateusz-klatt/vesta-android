package ie.klatt.vesta

import java.security.KeyStoreException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaDevicePairingControllerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun hidesLegacyServersAndTheModernServerWithoutReceiptPermission() = runTest {
        val fixture = Fixture(backgroundScope, features = { HestiaResponse(404) })
        fixture.controller.bind(Session)
        runCurrent()
        fixture.controller.pair()
        runCurrent()
        assertNull(fixture.current.ui)
        assertEquals(listOf(FeaturesPath), fixture.requests.map { it.path })

        val denied = Fixture(backgroundScope, permitsReceipts = false)
        denied.controller.bind(Session)
        runCurrent()
        denied.controller.pair()
        runCurrent()
        assertNull(denied.current.ui)
        assertEquals(listOf(FeaturesPath, CapabilitiesPath), denied.requests.map { it.path })
    }

    @Test
    fun requiresAnExplicitPairTapStoresTheVerifiedTokenAndGatesRotation() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.bindReady()
        fixture.controller.bind(Session)
        runCurrent()
        assertEquals(listOf(FeaturesPath, CapabilitiesPath), fixture.requests.map { it.path })
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        assertTrue(fixture.current.canPair)

        fixture.controller.pair()
        assertTrue(fixture.current.ui?.isBusy == true)
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertEquals(OneDevice, fixture.saved().token)
        assertNull(fixture.current.problem)
        assertFalse(fixture.current.canPair)
        assertFalse(fixture.current.ui!!.canPairAgain)
        fixture.controller.pair()
        runCurrent()

        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
        val exchange = fixture.posts.single()
        assertEquals(Session.bearerToken, exchange.bearerToken)
        assertEquals(Json.parseToJsonElement("""{"device_name":"Vesta Android"}"""), Json.parseToJsonElement(exchange.body!!))
    }

    @Test
    fun redirectAndTransportLossStayVisibleAndNeverRepeatTheMint() = runTest {
        for (redirect in listOf(true, false)) {
            val fixture = Fixture(backgroundScope, exchange = {
                if (redirect) HestiaResponse(302) else throw HestiaFailure(HestiaFailureKind.Network)
            })
            fixture.bindReady()
            fixture.controller.pair()
            fixture.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
            assertEquals(
                if (redirect) R.string.hestia_redirect else R.string.hestia_network_unavailable,
                fixture.current.ui?.message,
            )
            fixture.controller.pair()
            fixture.controller.refresh()
            fixture.await { it.ui != null && !it.canPair }
            fixture.controller.pair()
            runCurrent()
            assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
            assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        }
    }

    @Test
    fun unauthorizedExchangeOffersSignInAndAnAmbiguousConflictStopsWithoutRetry() = runTest {
        val expired = Fixture(backgroundScope, exchange = { HestiaResponse(401) })
        expired.bindReady()
        expired.controller.pair()
        expired.await { it.ui?.needsSignIn == true }
        assertFalse(expired.current.canPair)
        expired.controller.pair()
        runCurrent()
        assertEquals(listOf(ExchangePath), expired.posts.map { it.path })
        assertEquals(HestiaPairingAttemptRead.Missing, expired.attempts.read(Origin, Actor))

        val conflict = Fixture(backgroundScope, exchange = { HestiaResponse(409) })
        conflict.bindReady()
        conflict.controller.pair()
        conflict.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
        conflict.controller.pair()
        runCurrent()
        assertEquals(listOf(ExchangePath), conflict.posts.map { it.path })
        assertFalse(conflict.current.canPair)
    }

    @Test
    fun interruptedMintLeavesAReceiptScopedMarkerUntilTheUserConfirmsAReset() = runTest {
        val entered = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<HestiaResponse>()
        val operationJob = Job(backgroundScope.coroutineContext[Job])
        val originalScope = CoroutineScope(backgroundScope.coroutineContext + operationJob)
        val fixture = Fixture(backgroundScope, exchange = {
            entered.complete(Unit)
            pending.await()
        })
        val original = fixture.newController(originalScope)
        original.bind(Session)
        original.state.first { it.canPair }
        original.pair()
        entered.await()
        operationJob.cancelAndJoin()
        val recreated = fixture.newController(backgroundScope)
        recreated.bind(Session)
        assertTrue(recreated.state.first { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }.canResetAttempt)

        recreated.pair()
        runCurrent()
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })

        recreated.resetUncertainPairingAfterConfirmation()
        recreated.state.first { it.canPair }
        assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
    }

    @Test
    fun aSecondControllerCannotResetAnAttemptWhileAnExchangeIsInFlight() = runTest {
        val entered = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<HestiaResponse>()
        val fixture = Fixture(backgroundScope, exchange = {
            entered.complete(Unit)
            pending.await()
        })
        fixture.bindReady()
        fixture.controller.pair()
        entered.await()

        val second = fixture.newController(backgroundScope)
        second.bind(Session)
        val blocked = second.state.first { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
        assertFalse(blocked.canResetAttempt)
        second.resetUncertainPairingAfterConfirmation()
        second.state.first { it.ui?.isBusy == false }
        assertTrue(fixture.attempts.read(Origin, Actor) is HestiaPairingAttemptRead.Pending)
        second.pair()
        runCurrent()
        assertEquals(1, fixture.posts.size)

        pending.complete(exchangeReply())
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        second.refresh()
        second.state.first { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
    }

    @Test
    fun recoversOnlyAMarkerThatMatchesAnEncryptedInstall() = runTest {
        val fixture = Fixture(backgroundScope)
        val stored = credential(Session)
        assertTrue(fixture.store.save(stored))
        val started = fixture.attempts.start(Origin, Actor) as HestiaPairingAttemptStart.Started
        started.lease.use { assertTrue(it.recordVerifiedSlot("different-server-slot")) }
        fixture.bindReady()
        assertEquals(HestiaDevicePairingProblem.ExchangeUncertain, fixture.current.problem)
        assertFalse(fixture.current.canResetAttempt)
        fixture.controller.resetUncertainPairingAfterConfirmation()
        runCurrent()
        val pending = (fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt
        assertEquals(HestiaPairingAttemptClear.Cleared, fixture.attempts.clearIfIdle(Origin, Actor, pending))
        val installed = fixture.attempts.start(Origin, Actor) as HestiaPairingAttemptStart.Started
        installed.lease.use { assertTrue(it.recordVerifiedSlot(stored.tokenId)) }

        val recreated = fixture.newController(backgroundScope)
        recreated.bind(Session)
        assertNull(recreated.state.first { it.ui?.status == HestiaDevicePairingStatus.Paired }.problem)
        assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
        assertEquals(OneDevice, fixture.saved().token)
        assertTrue(fixture.posts.isEmpty())
    }

    @Test
    fun markerWriteFailurePreventsStartingTheExchange() = runTest {
        val fixture = Fixture(backgroundScope)
        val unavailable = object : HestiaDevicePairingAttemptStore by fixture.attempts {
            override suspend fun start(origin: HestiaOrigin, actor: String) = HestiaPairingAttemptStart.Unavailable
        }
        val controller = fixture.newController(backgroundScope, unavailable)
        controller.bind(Session)
        controller.state.first { it.canPair }
        controller.pair()
        controller.state.first { it.problem == HestiaDevicePairingProblem.Storage }
        assertTrue(fixture.posts.isEmpty())
    }

    @Test
    fun requestTimeoutAndServerErrorKeepTheMarkerForANewController() = runTest {
        for (code in listOf(408, 503)) {
            val fixture = Fixture(backgroundScope, exchange = { HestiaResponse(code) })
            fixture.bindReady()
            fixture.controller.pair()
            fixture.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
            val recreated = fixture.newController(backgroundScope)
            recreated.bind(Session)
            assertFalse(recreated.state.first { it.ui != null }.canPair)
            recreated.pair()
            runCurrent()
            assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
        }
    }

    @Test
    fun failedCompensationKeepsAnUnverifiedMarker() = runTest {
        lateinit var fixture: Fixture
        fixture = Fixture(backgroundScope, exchange = {
            fixture.keys.locked = true
            exchangeReply()
        }, revoke = { HestiaResponse(503) })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
        val pending = fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending
        assertNull(pending.attempt.verifiedSlot)
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
    }

    @Test
    fun preservesAnotherAccountAndDoesNotMintWithAnUnavailableKeystore() = runTest {
        val occupied = Fixture(backgroundScope)
        val other = credential(HestiaSession(OtherOrigin, Actor, "installer-other"))
        assertTrue(occupied.store.save(other))
        occupied.bindReady()
        assertEquals(HestiaDevicePairingProblem.Occupied, occupied.current.problem)
        assertFalse(occupied.current.canPair)
        occupied.controller.pair()
        runCurrent()
        assertTrue(occupied.posts.isEmpty())
        assertEquals(other.token, occupied.saved(OtherOrigin).token)

        val locked = Fixture(backgroundScope)
        locked.bindReady()
        locked.keys.locked = true
        locked.controller.pair()
        locked.await { it.problem == HestiaDevicePairingProblem.Storage }
        assertTrue(locked.posts.isEmpty())
    }

    @Test
    fun compensatesAnUnpersistableMintUsingOnlyItsVerifiedDeviceBearer() = runTest {
        lateinit var fixture: Fixture
        fixture = Fixture(backgroundScope, exchange = {
            fixture.keys.locked = true
            exchangeReply()
        })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage }
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
        assertEquals(Origin, fixture.posts.last().origin)
        assertEquals(OneDevice, fixture.posts.last().bearerToken)
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
    }

    @Test
    fun settlesAStaleVerifiedMintOnlyAtItsOriginalOrigin() = runTest {
        val entered = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<HestiaResponse>()
        val fixture = Fixture(backgroundScope, exchange = {
            entered.complete(Unit)
            pending.await()
        })
        fixture.bindReady()
        fixture.controller.pair()
        entered.await()

        fixture.controller.bind(HestiaSession(OtherOrigin, Actor, "installer-other"))
        fixture.await { it.canPair }
        pending.complete(exchangeReply())
        fixture.revoked.await()
        runCurrent()

        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        assertTrue(fixture.current.canPair)
        assertEquals(Origin, fixture.posts.last().origin)
        assertEquals(OneDevice, fixture.posts.last().bearerToken)
    }

    @Test
    fun anIdempotentlyInstalledBearerRemainsPairedWithoutCompensation() = runTest {
        lateinit var fixture: Fixture
        fixture = Fixture(backgroundScope, exchange = {
            assertTrue(fixture.store.save(credential(Session)))
            exchangeReply()
        })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertEquals(OneDevice, fixture.saved().token)
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
    }

    @Test
    fun competingInstallStaysEncryptedWhileTheUnusedNewCredentialIsRevoked() = runTest {
        lateinit var fixture: Fixture
        val competing = credential(Session, token = "device-competing")
        fixture = Fixture(backgroundScope, exchange = {
            assertTrue(fixture.store.save(competing))
            exchangeReply()
        })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.problem == HestiaDevicePairingProblem.Occupied }

        assertEquals(competing.token, fixture.saved().token)
        assertEquals(OneDevice, fixture.posts.single { it.path == RevokePath }.bearerToken)
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
    }

    @Test
    fun delayedUnpairCannotDeleteANewBearerForTheSameServerSlot() = runTest {
        val entered = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<HestiaResponse>()
        val fixture = Fixture(backgroundScope, revoke = {
            entered.complete(Unit)
            pending.await()
        })
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        fixture.controller.unpair()
        entered.await()

        val replacement = HestiaSession(Origin, Actor, "installer-new")
        val refreshed = credential(replacement, token = "device-replacement")
        fixture.controller.bind(replacement)
        assertNull(fixture.current.ui)
        assertTrue(fixture.store.save(refreshed))
        pending.complete(HestiaResponse(200))
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.isBusy == false }

        assertEquals(refreshed.token, fixture.saved().token)
        assertEquals(listOf(RevokePath), fixture.posts.map { it.path })
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
    }

    @Test
    fun unpairKeepsTheRecordUntilTheServerAcknowledgesTheRevocation() = runTest {
        var revoked = false
        val fixture = Fixture(backgroundScope, revoke = {
            if (revoked) HestiaResponse(200) else HestiaResponse(403)
        })
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        fixture.controller.unpair()
        fixture.await { it.problem == HestiaDevicePairingProblem.RequestRejected }
        assertEquals(OneDevice, fixture.saved().token)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)

        revoked = true
        fixture.controller.unpair()
        fixture.await { it.canPair }
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        assertEquals(listOf(RevokePath, RevokePath), fixture.posts.map { it.path })
    }

    private inner class Fixture(
        scope: CoroutineScope,
        permitsReceipts: Boolean = true,
        features: suspend (HestiaRequest) -> HestiaResponse = { Modern },
        exchange: suspend (HestiaRequest) -> HestiaResponse = { exchangeReply() },
        revoke: suspend (HestiaRequest) -> HestiaResponse = { HestiaResponse(200) },
    ) {
        val keys = Keys()
        private val storage = folder.newFolder()
        val store = HestiaDeviceCredentialStore(storage, keys)
        val attempts = FileHestiaDevicePairingAttemptStore(storage)
        val requests = mutableListOf<HestiaRequest>()
        val revoked = CompletableDeferred<Unit>()
        val posts: List<HestiaRequest> get() = requests.filter { it.method == "POST" }
        private val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
                requests += request
                when (request.path) {
                    FeaturesPath -> features(request)
                    CapabilitiesPath -> capabilities(permitsReceipts)
                    ExchangePath -> exchange(request)
                    RevokePath -> revoke(request).also { revoked.complete(Unit) }
                    else -> error("Unexpected request")
                }
        })
        val controller = newController(scope)
        val current: HestiaDevicePairingState get() = controller.state.value

        fun newController(
            scope: CoroutineScope,
            attemptStore: HestiaDevicePairingAttemptStore = FileHestiaDevicePairingAttemptStore(storage),
        ) = HestiaDevicePairingController(scope, store, attemptStore, api)

        suspend fun bindReady() {
            controller.bind(Session)
            await { it.ui != null }
        }

        suspend fun await(predicate: (HestiaDevicePairingState) -> Boolean) = controller.state.first(predicate)

        suspend fun saved(origin: HestiaOrigin = Origin): HestiaDeviceCredential =
            (store.read(origin, Actor) as HestiaDeviceCredentialRead.Found).credential
    }

    private class Keys : HestiaDeviceCredentialKeys {
        @Volatile var locked = false
        private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun current(): SecretKey? = key.takeUnless { locked }
        override fun getOrCreate(): SecretKey = current() ?: throw KeyStoreException("Synthetic unavailable key")
    }

    private companion object {
        const val Actor = "fixture-user"
        const val OneDevice = "device-synthetic"
        const val FeaturesPath = "/api/auth/features"
        const val CapabilitiesPath = "/api/me/capabilities"
        const val ExchangePath = "/api/auth/device-token"
        const val RevokePath = "/api/budget/receipts/device-token/revoke"
        val Origin = requireNotNull(HestiaOrigin.parse("https://home.example.test"))
        val OtherOrigin = requireNotNull(HestiaOrigin.parse("https://other.example.test"))
        val Session = HestiaSession(Origin, Actor, "installer-synthetic")
        val Modern = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"]}""")

        fun capabilities(receipts: Boolean) = HestiaResponse(200, """
            {"user":"$Actor","own_budget":{"permissions":["budget.receipts.add"],"can_use_receipts":$receipts,
              "can_view":false},"delegated_receipts":null}
        """.trimIndent())

        fun exchangeReply(token: String = OneDevice) = HestiaResponse(200, """
            {"scope":"receipts","token":"$token","token_id":"fixture-slot","actor":"$Actor","owner":"$Actor",
              "owner_key":"${"a".repeat(43)}","expires_at":"2035-01-02T03:04:05Z",
              "issued_permissions":["budget.receipts.add"]}
        """.trimIndent())

        fun credential(session: HestiaSession, token: String = OneDevice): HestiaDeviceCredential {
            val reply = Json.parseToJsonElement(exchangeReply(token).body) as JsonObject
            return requireNotNull(HestiaDeviceCredential.fromExchange(session, reply))
        }
    }
}
