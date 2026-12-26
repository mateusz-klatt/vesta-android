package ie.klatt.vesta

import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
        val differentOrigin = credential(HestiaSession(OtherOrigin, Actor, "installer-other"))
        assertTrue(denied.store.save(differentOrigin))
        denied.controller.bind(Session)
        runCurrent()
        denied.controller.pair()
        denied.controller.unpair()
        runCurrent()
        assertNull(denied.current.ui)
        assertEquals(listOf(FeaturesPath, CapabilitiesPath), denied.requests.map { it.path })
        assertEquals(differentOrigin.token, denied.saved(OtherOrigin).token)
    }

    @Test
    fun onlyAnAnsweringServerWithoutDeviceExchangeAsksForAnUpdate() = runTest {
        val legacy = Fixture(backgroundScope, features = {
            HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"]}""")
        })
        legacy.controller.bind(Session)
        assertTrue(legacy.current.isChecking)
        legacy.await { it.requiresUpdate }
        assertNull(legacy.current.ui)
        assertFalse(legacy.current.isChecking)
        assertFalse(legacy.current.canPair)
        assertEquals(listOf(FeaturesPath, CapabilitiesPath), legacy.requests.map { it.path })

        val unreachable = Fixture(backgroundScope, features = { throw HestiaFailure(HestiaFailureKind.Network) })
        unreachable.controller.bind(Session)
        unreachable.await { !it.isChecking }
        assertFalse(unreachable.current.requiresUpdate)
        assertNull(unreachable.current.ui)

        val modern = Fixture(backgroundScope)
        modern.bindReady()
        assertFalse(modern.current.requiresUpdate)
        assertFalse(modern.current.isChecking)
    }

    @Test
    fun aRefreshReplacesTheRunningCheckAndTheOneQueuedBehindIt() = runTest {
        val executor = Executors.newSingleThreadExecutor()
        val mainThread = CompletableDeferred<Thread>()
        executor.execute { mainThread.complete(Thread.currentThread()) }
        val ownerThread = realTimeout { mainThread.await() }
        // As Main.immediate: stays on one thread across Dispatchers.IO, yet runs cancel completion before cancel returns.
        val mainImmediate = object : CoroutineDispatcher() {
            override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() != ownerThread
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                executor.execute(block)
            }
        }
        suspend fun <T> onMain(block: () -> T): T = realTimeout { withContext(mainImmediate) { block() } }
        val scope = CoroutineScope(SupervisorJob() + mainImmediate)
        try {
            var checks = 0
            val entered = (1..4).associateWith { CompletableDeferred<Unit>() }
            val gates = (2..4).associateWith { CompletableDeferred<HestiaResponse>() }
            val cancelled2 = CompletableDeferred<Unit>()
            val fixture = Fixture(scope, features = {
                val number = ++checks
                entered[number]?.complete(Unit)
                try {
                    gates[number]?.await() ?: Modern
                } catch (cancelled: CancellationException) {
                    if (number == 2) cancelled2.complete(Unit)
                    throw cancelled
                }
            })

            onMain { fixture.controller.bind(Session) }
            realTimeout { entered.getValue(1).await() }
            realTimeout { fixture.await { it.ui != null } }

            onMain {
                assertEquals(1, checks)
                fixture.controller.refresh()
            }
            realTimeout { entered.getValue(2).await() }

            val verified3 = CompletableDeferred<Unit>()
            onMain {
                fixture.controller.onAlarmRefused()
                fixture.controller.recheckAlarm()
                assertFalse(cancelled2.isCompleted)
                assertEquals(2, checks)

                fixture.controller.refresh(onVerified = { verified3.complete(Unit) })
                assertTrue(cancelled2.isCompleted)
                assertEquals(3, checks)
            }
            realTimeout { entered.getValue(3).await() }

            // Answers of the replaced check, and of one that must not have started, would say that an update is needed.
            gates.getValue(2).complete(HestiaResponse(404))
            gates.getValue(4).complete(HestiaResponse(404))
            onMain {
                assertTrue(fixture.current.isChecking)
                assertEquals(3, checks)
            }

            gates.getValue(3).complete(Modern)
            realTimeout { verified3.await() }
            onMain {
                assertFalse(fixture.current.isChecking)
                assertFalse(fixture.current.requiresUpdate)
                assertEquals(HestiaDevicePairingStatus.NotPaired, fixture.current.ui?.status)
                assertEquals(3, checks)
            }
        } finally {
            scope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun deviceLimitConflictShowsTheRefusedDeviceAndAllowsARetryThatClearsIt() = runTest {
        var limited = true
        val fixture = Fixture(backgroundScope, exchange = {
            if (limited) HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}""") else exchangeReply()
        })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.deviceLimit != null && it.ui?.isBusy == false }
        assertEquals(HestiaDeviceLimit("Vesta Android", null, isOwner = true), fixture.current.deviceLimit)
        assertNull(fixture.current.problem)
        assertTrue(fixture.current.canPair)
        assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        assertEquals(R.string.hestia_pairing_device_limit_owner, fixture.current.displayMessage())

        limited = false
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertNull(fixture.current.deviceLimit)
        assertNull(fixture.current.displayMessage())
        assertEquals(listOf(ExchangePath, ExchangePath), fixture.posts.map { it.path })
    }

    @Test
    fun delegatedDeviceLimitAsksTheLedgerOwnerAndOtherConflictsStayUncertain() = runTest {
        val delegated = Fixture(
            backgroundScope,
            permitsReceipts = false,
            delegatedReceipts = listOf(ReceiptAdd),
            exchange = { HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}""") },
        )
        delegated.bindReady()
        delegated.controller.pair()
        delegated.await { it.deviceLimit != null && it.ui?.isBusy == false }
        assertFalse(delegated.current.deviceLimit!!.isOwner)
        assertEquals(R.string.hestia_pairing_device_limit_delegate, delegated.current.displayMessage())

        for (body in listOf("""{"error":{"code":"device_token_prior_invalid"}}""", """{"ok":false,"error":"device_token_limit_reached"}""")) {
            val conflict = Fixture(backgroundScope, exchange = { HestiaResponse(409, body) })
            conflict.bindReady()
            conflict.controller.pair()
            conflict.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
            assertNull(conflict.current.deviceLimit)
            assertFalse(conflict.current.canPair)
        }
    }

    @Test
    fun refreshedNarrowedOrRemovedReceiptGrantsStillAllowExplicitUnpair() = runTest {
        val issued = listOf(ReceiptAdd, ReceiptView)
        for (remaining in listOf(listOf(ReceiptAdd), emptyList())) {
            val fixture = Fixture(backgroundScope, receiptPermissions = issued)
            assertTrue(fixture.store.save(credential(Session, permissions = issued)))
            fixture.bindReady()
            assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)

            fixture.permitsReceipts = remaining.isNotEmpty()
            fixture.receiptPermissions = remaining
            fixture.controller.refresh()
            fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
            assertFalse(fixture.current.canPair)
            assertEquals(remaining.isNotEmpty(), fixture.current.ui?.canPairAgain)
            assertTrue(fixture.posts.isEmpty())
            assertEquals(OneDevice, fixture.saved().token)

            if (remaining.isEmpty()) {
                fixture.controller.pair()
                runCurrent()
                assertTrue(fixture.posts.isEmpty())
            }
            fixture.controller.unpair()
            fixture.await { if (remaining.isEmpty()) it.ui == null else it.canPair }

            val revoke = fixture.posts.single()
            assertEquals(RevokePath, revoke.path)
            assertEquals(Origin, revoke.origin)
            assertEquals(OneDevice, revoke.bearerToken)
            assertEquals(
                Json.parseToJsonElement("""{"token_id":"fixture-slot"}"""),
                Json.parseToJsonElement(requireNotNull(revoke.body)),
            )
            assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
            assertEquals(2, fixture.requests.count { it.path == CapabilitiesPath })
        }
    }

    @Test
    fun requiresAnExplicitPairTapStoresTheVerifiedTokenAndRotatesWhenPairedAgain() = runTest {
        var exchanges = 0
        val rotatedToken = "device-rotated-synthetic"
        val fixture = Fixture(backgroundScope, exchange = {
            if (++exchanges == 1) exchangeReply(OneDevice) else exchangeReply(rotatedToken)
        })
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
        assertTrue(fixture.current.ui!!.canPairAgain)
        val generationBefore = fixture.current.ui!!.accessGeneration

        fixture.controller.pair()
        fixture.await { it.ui?.isBusy == false && it.ui.accessGeneration != generationBefore }
        assertEquals(rotatedToken, fixture.saved().token)
        assertNull(fixture.current.problem)
        assertTrue(fixture.current.ui!!.canPairAgain)
        assertTrue(fixture.store.readExpiredSlots().isEmpty())

        assertEquals(listOf(ExchangePath, ExchangePath), fixture.posts.map { it.path })
        val first = fixture.posts[0]
        assertEquals(Session.bearerToken, first.bearerToken)
        assertEquals(Json.parseToJsonElement("""{"device_name":"Vesta Android"}"""), Json.parseToJsonElement(first.body!!))
        val second = fixture.posts[1]
        assertEquals(Session.bearerToken, second.bearerToken)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"$OneDevice"}"""),
            Json.parseToJsonElement(second.body!!),
        )
    }

    @Test
    fun pairAgainIsHiddenWhilePairedWhenPresenceOptInLacksGrantOrRequiresRepair() = runTest {
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd))))
        fixture.bindReady()
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
        assertFalse(fixture.current.ui!!.canPairAgain)
        fixture.controller.pair()
        runCurrent()
        assertTrue(fixture.posts.isEmpty())

        val repairFixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
        )
        repairFixture.intent = true
        assertTrue(
            repairFixture.store.save(
                credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission)),
            ),
        )
        repairFixture.controller.presenceNeedsUnpair = { true }
        repairFixture.bindReady()
        assertEquals(HestiaDevicePairingStatus.Paired, repairFixture.current.ui?.status)
        assertFalse(repairFixture.current.ui!!.canPairAgain)
        repairFixture.controller.pair()
        runCurrent()
        assertTrue(repairFixture.posts.isEmpty())
    }

    @Test
    fun aFreshPairAsksForPresenceOnlyWithTheIntentAndTheGrant() = runTest {
        for ((presence, intent) in listOf(true to true, true to false, false to true)) {
            val optIn = presence && intent
            val permissions = if (optIn) listOf(ReceiptAdd, HestiaPresenceReportPermission) else listOf(ReceiptAdd)
            val fixture = Fixture(
                backgroundScope,
                capabilitiesReply = { presenceCapabilities(presence) },
                exchange = { exchangeReply(permissions = permissions) },
            )
            fixture.intent = intent
            fixture.bindReady()
            assertEquals(presence, fixture.current.canReportPresence)
            assertTrue(fixture.current.presenceKnown)
            assertNull(fixture.controller.presenceCredential())
            fixture.controller.pair()
            fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
            val exchange = fixture.posts.single()
            val expected = if (optIn) """{"device_name":"Vesta Android","presence_opt_in":true}""" else
                """{"device_name":"Vesta Android"}"""
            assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(exchange.body!!))
            assertEquals(if (optIn) HestiaAlarmPresenceContract else HestiaDelegatedBudgetContract, exchange.contractVersion)
            assertTrue(fixture.controller.hasPairedDevice())
            assertEquals(optIn, fixture.controller.presenceCredential() != null)

            var unpaired = 0
            var signedOut = 0
            fixture.controller.onUnpaired = { unpaired++ }
            fixture.controller.onSignedOut = { signedOut++; true }
            fixture.controller.unpair()
            fixture.await { it.canPair }
            assertEquals(1 to 0, unpaired to signedOut)
            assertNull(fixture.controller.presenceCredential())
            // Losing the session is not a sign-out.
            fixture.controller.bind(null)
            assertEquals(1 to 0, unpaired to signedOut)
            fixture.controller.beginSignOut()
            assertEquals(1 to 1, unpaired to signedOut)
        }
    }

    @Test
    fun atTheDeviceLimitUnpairThenPairNeedsOnlyOneSlot() = runTest {
        var exchanges = 0
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = {
                // A full device list: the replacement that would need a second slot is refused.
                if (++exchanges == 1) {
                    HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}""")
                } else {
                    exchangeReply(permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
                }
            },
        )
        assertTrue(fixture.store.save(credential(Session)))
        val reports = mutableListOf<AlarmPlace>()
        val presence = AlarmPresenceCoordinator(
            store = MemoryAlarmEnrollmentStore(),
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true
                override fun clear() = Unit
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() = Unit
                override fun cancel() = Unit
                override fun deliverSoon() = Unit
            },
            locator = AlarmLocator { AlarmHome.of(10.0, 20.0) },
            reporter = AlarmPresenceReporter { _, place, _ -> reports += place; AlarmReportResult.Recorded },
            scope = backgroundScope,
            locationGranted = { true },
        )
        // The same wiring as HestiaConnectionViewModel, with the real readiness.
        fixture.intentSource = { presence.reportingIntent }
        fixture.readySource = { presence.enrollmentReady }
        fixture.controller.onUnpairing = { presence.onUnpairing() }
        fixture.controller.onUnpaired = { presence.onUnpaired() }
        presence.enrollPresence = { begin -> fixture.controller.enrollPresence(begin) }
        fun sync() = presence.follow(fixture.controller, fixture.current)
        fixture.bindReady()
        sync()
        presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        presence.setHomeHere()
        fixture.await { exchanges == 1 && it.ui?.isBusy == false }
        runCurrent()
        assertEquals(OneDevice, fixture.saved().token)
        assertEquals(AlarmRepair.PairAgain, presence.ui.value.repair)

        fixture.controller.unpair()
        fixture.await { it.canPair }
        sync()
        assertTrue(presence.reportingIntent)
        assertTrue(presence.enrollmentReady)
        assertEquals(AlarmRepair.Pair, presence.ui.value.repair)

        // The freed slot goes to a token that reports: Home was kept, so nothing else is needed.
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        assertEquals(2, exchanges)
        val exchange = fixture.posts.last { it.path == ExchangePath }
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","presence_opt_in":true}"""),
            Json.parseToJsonElement(exchange.body!!),
        )
        sync()
        assertEquals(AlarmRepair.None, presence.ui.value.repair)
        presence.onPlace(AlarmPlace.Away)
        assertTrue(presence.refreshFromWorker())
        assertEquals(listOf(AlarmPlace.Away), reports)
        assertEquals(2, exchanges)
    }

    @Test
    fun followReadsAdmissionOncePerAccessUpdate() = runTest {
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { exchangeReply(OneDevice, listOf(ReceiptAdd, HestiaPresenceReportPermission)) },
        )
        val presence = AlarmPresenceCoordinator(
            store = MemoryAlarmEnrollmentStore(),
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true
                override fun clear() = Unit
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() = Unit
                override fun cancel() = Unit
                override fun deliverSoon() = Unit
            },
            locator = AlarmLocator { AlarmHome.of(10.0, 20.0) },
            reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Recorded },
            scope = backgroundScope,
            locationGranted = { true },
        )
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.intentSource = { presence.reportingIntent }
        fixture.readySource = { presence.enrollmentReady }
        presence.enrollPresence = { begin -> fixture.controller.enrollPresence(begin) }
        fixture.bindReady()
        presence.follow(fixture.controller, fixture.current)
        presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        presence.setHomeHere()
        runCurrent()
        presence.follow(fixture.controller, fixture.current)
        assertEquals(AlarmRepair.None, presence.ui.value.repair)

        val admitted = fixture.store.coordinator.admission.get()
        val key = checkNotNull(admitted.key)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val flips = java.util.concurrent.atomic.AtomicInteger(0)
        val flipper = kotlin.concurrent.thread(isDaemon = true) {
            var markUnreadable = true
            while (running.get()) {
                if (markUnreadable) {
                    fixture.store.coordinator.invalidate(key, unreadable = true)
                } else {
                    fixture.store.coordinator.admission.set(admitted)
                }
                markUnreadable = !markUnreadable
                flips.incrementAndGet()
            }
        }
        try {
            repeat(2_000) {
                presence.follow(fixture.controller, fixture.current)
                assertEquals(AlarmRepair.None, presence.ui.value.repair)
            }
        } finally {
            running.set(false)
            flipper.join(5_000)
            fixture.store.coordinator.admission.set(admitted)
            presence.follow(fixture.controller, fixture.current)
        }
        assertTrue(flips.get() > 0)
        assertEquals(AlarmRepair.None, presence.ui.value.repair)
    }

    @Test
    fun unpairStoresTheAlarmsPartBeforeItRevokes() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        var allow = false
        val order = mutableListOf<String>()
        fixture.controller.onUnpairing = { order += "alarm"; allow }
        fixture.controller.onUnpaired = { order += "unpaired" }
        fixture.controller.unpair()
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage && it.ui?.isBusy == false }
        assertTrue(fixture.posts.isEmpty())
        assertEquals(OneDevice, fixture.saved().token)

        allow = true
        fixture.controller.refresh()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.isChecking }
        fixture.controller.unpair()
        fixture.await { it.canPair }
        assertEquals(listOf("alarm", "alarm", "unpaired"), order)
        assertEquals(listOf(RevokePath), fixture.posts.map { it.path })
    }

    @Test
    fun aReplacedTokenIsJournalledUntilItIsQueuedForRevocation() = runTest {
        val fixture = Fixture(backgroundScope)
        val old = credential(Session)
        val fresh = credential(Session, token = "device-synthetic-fresh", slot = "fixture-fresh-slot")
        // Died after the swap: the journal queues the old token.
        assertTrue(fixture.store.save(old))
        assertTrue(fixture.store.leaseRetirement(old))
        assertTrue(fixture.store.save(fresh))
        assertTrue(fixture.store.readRevocations().credentials.isEmpty())
        val next = fixture.restartStore()
        assertEquals(listOf(OneDevice), next.readRevocations().credentials.map { it.token })
        assertTrue(fixture.journalFiles().isEmpty())
        assertTrue(fixture.drainRevocations(next))

        // Died before it: the old token is still in use and stays.
        assertTrue(next.save(old))
        assertTrue(next.leaseRetirement(old))
        assertTrue(fixture.restartStore().readRevocations().credentials.isEmpty())
        assertTrue(fixture.journalFiles().isEmpty())
        assertEquals(OneDevice, fixture.saved().token)

        // Hestia put the new token in the old one's slot, which retired that one.
        val rotated = credential(Session, token = "device-synthetic-rotated")
        val last = fixture.restartStore()
        assertTrue(last.leaseRetirement(old))
        assertTrue(last.save(rotated))
        assertTrue(fixture.restartStore().readRevocations().credentials.isEmpty())
        assertTrue(fixture.journalFiles().isEmpty())
    }

    @Test
    fun selfRevokeExpiryKeepsTheSlotAndDisablesPresence() = runTest {
        val fixture = Fixture(backgroundScope, revoke = {
            HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}""")
        })
        val session = HestiaSession(checkNotNull(HestiaOrigin.parse("https://hestia.example")), Actor, "installer-synthetic")
        val installed = credential(session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
        assertTrue(fixture.store.save(installed))
        var unpaired = false
        fixture.controller.onUnpaired = { unpaired = true }
        fixture.controller.bind(session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }

        fixture.controller.unpair()
        fixture.await { it.ui?.message == R.string.hestia_pairing_pair_again }

        val retained = fixture.saved(session.origin)
        assertEquals(installed.tokenId, retained.tokenId)
        assertTrue(retained.expired)
        assertNull(fixture.controller.presenceCredential())
        // It can still be enrolled, so a manager who removes it here removes this phone.
        assertEquals(installed.token, fixture.controller.presenceCredential(installed.tokenId)?.token)
        assertNull(fixture.controller.presenceCredential("other-slot"))
        assertNull(storedPresenceCredential(HestiaDeviceCredentialRead.Found(retained)))
        // The expired slot is no longer paired: Pair replaces it rather than leaving the user stuck.
        assertEquals(HestiaDevicePairingStatus.NotPaired, fixture.current.ui?.status)
        assertTrue(fixture.current.canPair)
        assertFalse(unpaired)
    }

    @Test
    fun anExpiredTokenIsReplacedByPairAndItsSlotKeptForTheOwner() = runTest {
        val fixture = Fixture(backgroundScope, exchange = { exchangeReply(token = "device-synthetic-fresh") })
        val expired = credential(Session)
        assertTrue(fixture.store.save(expired))
        assertTrue(fixture.store.markExpired(Origin, expired.token))
        fixture.controller.bind(Session)
        fixture.await { it.canPair }
        assertEquals(R.string.hestia_pairing_pair_again, fixture.current.ui?.message)

        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }

        val installed = fixture.saved()
        assertEquals("device-synthetic-fresh", installed.token)
        assertFalse(installed.expired)
        assertTrue(fixture.current.canSubmitReceipt)
        val retired = fixture.store.readExpiredSlots().single()
        assertEquals(expired.token, retired.token)
        assertTrue(retired.expired)
        assertEquals(1, fixture.posts.count { it.path == ExchangePath })
        assertTrue(fixture.posts.none { it.path == RevokePath })
    }

    @Test
    fun anExpiredTokenLeftBySignOutDoesNotBlockTheNextAccount() = runTest {
        val fixture = Fixture(backgroundScope)
        val expired = credential(HestiaSession(OtherOrigin, Actor, "installer-other"))
        assertTrue(fixture.store.save(expired))
        assertTrue(fixture.store.markExpired(OtherOrigin, expired.token))
        fixture.controller.beginSignOut()
        // An expired token holds no presence enrollment worth revoking, so sign-out leaves it.
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(0, fixture.scheduledRevocations)

        fixture.controller.bind(Session)
        fixture.await { it.canPair }
        assertNull(fixture.current.problem)
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        assertEquals(Origin, fixture.saved().origin)
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(OtherOrigin, Actor))
        assertEquals(expired.tokenId, fixture.store.readExpiredSlots().single().tokenId)
    }

    @Test
    fun anExpiryTheReporterRecordedIsPickedUpByRefreshAndOffersPair() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        val installed = credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
        assertTrue(fixture.store.save(installed))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertTrue(fixture.controller.presenceCredential() != null)

        // The alarm reporter marks the token expired in the store; the coordinator then asks for a refresh.
        assertTrue(fixture.store.markExpired(Origin, installed.token))
        fixture.controller.refresh()
        fixture.await { it.canPair }
        assertTrue(fixture.controller.hasExpiredDevice())
        assertNull(fixture.controller.presenceCredential())
        assertEquals(HestiaDevicePairingStatus.NotPaired, fixture.current.ui?.status)
    }

    @Test
    fun aCorruptCredentialHasNothingToRevokeAndDoesNotBlockSignOut() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        val record = fixture.credentialFile()
        record.writeBytes(record.readBytes().copyOf(10))

        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertFalse(record.exists())
        assertEquals(0, fixture.scheduledRevocations)
        assertTrue(fixture.posts.isEmpty())

        // A locked key is not corruption: the record stays and sign-out reports that it could not queue.
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.keys.locked = true
        assertFalse(fixture.controller.queueSignOutRevocation())
        assertTrue(fixture.credentialFile().exists())
    }

    @Test
    fun aRevokeCommittedBeforeItsScheduleFailedIsScheduledByARetryOrTheNextStart() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.failSchedule = true
        assertFalse(fixture.controller.queueSignOutRevocation())
        assertEquals(1, fixture.store.readRevocations().credentials.size)
        // The token is hidden now, yet a retry must not mistake that for nothing to revoke.
        assertFalse(fixture.controller.queueSignOutRevocation())

        fixture.failSchedule = false
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(1, fixture.scheduledRevocations)

        // A process that died before its enqueue is healed when the next one starts.
        val scheduled = CompletableDeferred<Unit>()
        val restarted = HestiaDevicePairingController(
            backgroundScope, fixture.reopenStore(), fixture.attempts, scheduleRevocations = { scheduled.complete(Unit) },
        )
        restarted.retryPendingRevokes()
        scheduled.await()
    }

    @Test
    fun aCorruptRecordAtSignOutStillRevokesTheTokenHeldInMemory() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        val record = fixture.credentialFile().apply { writeBytes(ByteArray(10)) }

        fixture.controller.beginSignOut()
        fixture.controller.bind(null)
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertFalse(record.exists())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertEquals(1, fixture.scheduledRevocations)
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
    }

    @Test
    fun aRecordThatCorruptsAfterASession401StillRevokesItsTokenOnChangeServer() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        // The 401 unbinds without a sign-out; the record corrupts before Change server.
        fixture.controller.bind(null)
        fixture.credentialFile().writeBytes(ByteArray(10))

        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertEquals(1, fixture.scheduledRevocations)
    }

    @Test
    fun aLockedKeyThen401ThenCorruptRecordStillRevokesTheHeldTokenAtSignOut() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }

        fixture.keys.locked = true
        fixture.controller.refresh()
        fixture.await { !it.isChecking && it.problem == HestiaDevicePairingProblem.Storage }
        fixture.controller.bind(null)
        fixture.keys.locked = false
        val record = fixture.credentialFile().apply { writeBytes(ByteArray(10)) }

        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertFalse(record.exists())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertEquals(1, fixture.scheduledRevocations)
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
    }

    @Test
    fun aNewLoginAfterA401WithACorruptRecordStillRevokesTheEarlierTokenAtSignOut() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        fixture.controller.bind(null)
        val record = fixture.credentialFile().apply { writeBytes(ByteArray(10)) }

        val freshLogin = HestiaSession(Origin, Actor, "installer-synthetic-fresh")
        fixture.controller.bind(freshLogin)
        fixture.await { !it.isChecking && it.problem == HestiaDevicePairingProblem.Storage }
        assertFalse(fixture.controller.hasPairedDevice())
        assertEquals(0, fixture.scheduledRevocations)
        assertTrue(record.exists())

        fixture.controller.beginSignOut()
        fixture.controller.bind(null)
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertFalse(record.exists())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertEquals(1, fixture.scheduledRevocations)
    }

    @Test
    fun anotherAccountWithACorruptRecordRevokesTheEarlierTokenAtOnce() = runTest {
        var user = Actor
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = {
                HestiaResponse(
                    200,
                    """{"user":"$user","installation_permissions":[],"own_budget":{"permissions":["$ReceiptAdd"],
                      "can_use_receipts":true,"can_view":false},"delegated_receipts":null}""",
                )
            },
        )
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        fixture.controller.bind(null)
        val record = fixture.credentialFile().apply { writeBytes(ByteArray(10)) }

        user = "fixture-other-user"
        val otherAccount = HestiaSession(Origin, user, "installer-synthetic-other")
        fixture.controller.bind(otherAccount)
        fixture.await { !it.isChecking }
        assertEquals(1, fixture.scheduledRevocations)
        assertFalse(fixture.controller.hasPairedDevice())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertFalse(record.exists())
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
    }

    @Test
    fun aRefusedRevokeStopsAtEightRequestsButAnUnavailableServerIsRetried() = runTest {
        for (refusal in listOf(404, 302, 403)) {
            val fixture = Fixture(backgroundScope, revoke = { HestiaResponse(refusal) })
            assertTrue(fixture.store.queueRevocation(credential(Session)))
            repeat(7) { assertFalse(fixture.drainRevocations()) }
            assertTrue(fixture.drainRevocations())
            assertEquals(8, fixture.posts.size)
        }
        for (transient in listOf(408, 429, 503)) {
            val fixture = Fixture(backgroundScope, revoke = { HestiaResponse(transient) })
            assertTrue(fixture.store.queueRevocation(credential(Session)))
            repeat(10) { assertFalse(fixture.drainRevocations()) }
        }
    }

    @Test
    fun anExhaustedQueueSurvivesSettledDrainsAndStartupWithoutScheduling() = runTest {
        val fixture = Fixture(backgroundScope, revoke = { HestiaResponse(404) })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        repeat(8) { fixture.drainRevocations(fixture.restartStore()) }
        assertEquals(8, fixture.posts.size)
        var scheduled = 0
        resumeHestiaDeviceRevocations(fixture.restartStore()) { scheduled++ }
        fixture.drainRevocations(fixture.restartStore())
        assertEquals(0, scheduled)
        assertEquals(8, fixture.posts.size)
    }

    @Test
    fun aLostReplyConsumesTheDurableBudgetAcrossReopenedStores() = runTest {
        val fixture = Fixture(backgroundScope, revoke = { throw HestiaFailure(HestiaFailureKind.InvalidResponse) })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        repeat(12) { fixture.drainRevocations(fixture.restartStore()) }
        assertEquals(8, fixture.posts.size)
    }

    @Test
    fun anInFlightRevokeLeavesOtherInstallsFreeButNoSecondSender() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = Fixture(backgroundScope, revoke = {
            if (it.bearerToken == OneDevice) {
                started.complete(Unit)
                release.await()
            }
            HestiaResponse(404)
        })
        val retired = credential(Session)
        val replacement = credential(Session, token = "synthetic-replacement")
        assertTrue(fixture.store.save(retired))
        assertTrue(fixture.store.queueRevocation(retired))
        val firstDrain = async { fixture.drainRevocations() }
        started.await()
        try {
            assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
            assertEquals(HestiaDeviceCredentialSave.Saved, fixture.store.saveIfEmpty(replacement))
            assertTrue(fixture.store.queueRevocation(replacement))
            assertFalse(fixture.drainRevocations(fixture.reopenStore()))
            assertEquals(listOf(OneDevice), fixture.posts.map { it.bearerToken })
        } finally {
            release.complete(Unit)
        }
        firstDrain.await()
    }

    @Test
    fun anUncommittedHandoffDoesNotSendAndItsLateCallbackCannotReinsertIt() = runTest {
        val fixture = Fixture(backgroundScope)
        val bearer = credential(Session)
        val transfer = HestiaRevocationHandoff(bearer, null)
        val queue = fixture.revocationDirectory()
        queue.writeText("synthetic storage obstruction")
        assertFalse(fixture.store.handoff(transfer))
        assertFalse(fixture.drainRevocations())
        assertTrue(fixture.posts.isEmpty())

        assertTrue(queue.delete())
        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(1, fixture.posts.size)
        assertTrue(fixture.store.handoff(transfer))
        assertTrue(fixture.drainRevocations())
        assertEquals(1, fixture.posts.size)
    }

    @Test
    fun anUnavailableLegacyCounterBlocksOnlyItsOwnSendUntilStorageRecovers() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        val queued = fixture.pendingFiles().single()
        val counter = queued.resolveSibling(queued.nameWithoutExtension + ".refused")
        assertTrue(counter.mkdir())
        assertTrue(fixture.store.queueRevocation(credential(Session, token = "synthetic-independent")))
        assertFalse(fixture.drainRevocations())
        assertEquals(listOf("synthetic-independent"), fixture.posts.map { it.bearerToken })

        assertTrue(counter.delete())
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, fixture.posts.last().bearerToken)
    }

    @Test
    fun anUnleasedJournalSettlesWhileAnotherReplacementHoldsItsJournal() = runTest {
        val fixture = Fixture(backgroundScope)
        val held = credential(Session)
        val retired = credential(Session, token = "synthetic-retired-journal", slot = "fixture-retired-slot")
        assertTrue(fixture.store.save(held))
        assertTrue(fixture.store.leaseRetirement(held))
        assertTrue(fixture.store.leaseRetirement(retired))
        fixture.store.releaseRetirement(retired)
        assertFalse(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(listOf(retired.token), fixture.posts.map { it.bearerToken })
        assertEquals(1, fixture.journalFiles().size)

        fixture.store.releaseRetirement(held)
        assertTrue(fixture.drainRevocations())
        assertTrue(fixture.journalFiles().isEmpty())
        assertEquals(listOf(retired.token), fixture.posts.map { it.bearerToken })
    }

    @Test
    fun credentialUnreadableStaysTrueUnderRevokingUnknownAndReloadsAfterWorkerRead() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session)))
        val queue = fixture.revocationDirectory()
        queue.writeText("synthetic queue obstruction")

        fixture.controller.bind(Session)
        fixture.await { !it.isChecking }
        assertTrue(fixture.controller.credentialUnreadable())
        assertFalse(fixture.controller.reloadIfVaultRecovered())

        // While ownedCredential is still null, a worker read keeps credentialUnreadable() true until sync reloads it.
        assertTrue(queue.delete())
        val workerRead = fixture.store.read(Session.origin, Session.user)
        assertTrue(workerRead is HestiaDeviceCredentialRead.Found)
        assertTrue(fixture.controller.credentialUnreadable())

        // Syncing after the worker read reloads the recovered token from disk instead of dropping it.
        assertTrue(fixture.controller.reloadIfVaultRecovered())
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.isChecking }
        assertFalse(fixture.controller.credentialUnreadable())
        assertTrue(fixture.controller.hasPairedDevice())
        assertFalse(fixture.controller.reloadIfVaultRecovered())

        // A revoking credential under an unreadable revocation queue returns Unavailable and stays unreadable in controller.
        val revoking = credential(Session).asRevoking()
        assertTrue(fixture.store.save(revoking))
        queue.writeText("synthetic queue obstruction")
        assertEquals(HestiaDeviceCredentialRead.Unavailable, fixture.store.read(Session.origin, Session.user))
        fixture.controller.refresh()
        fixture.await { !it.isChecking && it.problem == HestiaDevicePairingProblem.Storage }
        assertTrue(fixture.controller.credentialUnreadable())
        assertFalse(fixture.store.installUnreadable())
        assertFalse(fixture.controller.reloadIfVaultRecovered())
    }

    @Test
    fun aVaultThatRecoversWhileTheControllerStillReadsIsReloaded() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session)))
        val queue = fixture.revocationDirectory()
        queue.writeText("synthetic queue obstruction")
        fixture.afterRead = {
            assertTrue(queue.delete())
            val worker = fixture.reopenStore().readInstalled()
            assertTrue(worker is HestiaDeviceCredentialRead.Found)
        }

        // Nothing else asks for the reload: the check itself has to notice once it is done.
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.isChecking }
        assertFalse(fixture.controller.credentialUnreadable())
        assertTrue(fixture.controller.hasPairedDevice())
    }

    @Test
    fun aRefusedCheckDoesNotReloadARecoveredVault() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session)))
        val queue = fixture.revocationDirectory()
        queue.writeText("synthetic queue obstruction")
        fixture.controller.bind(Session)
        fixture.await { !it.isChecking }
        assertTrue(fixture.controller.credentialUnreadable())

        fixture.capabilitiesReply = {
            assertTrue(queue.delete())
            assertTrue(fixture.reopenStore().readInstalled() is HestiaDeviceCredentialRead.Found)
            HestiaResponse(401)
        }
        fixture.controller.refresh()
        fixture.await { it.denial == HestiaDevicePairingDenial.SignInRequired }
        runCurrent()
        // This starts one only if the refused check has not started it already.
        assertTrue(fixture.controller.reloadIfVaultRecovered())
    }

    @Test
    fun aClosedScopeEndsTheVaultRechecks() = runTest {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val fixture = Fixture(scope)
        assertTrue(fixture.store.save(credential(Session)))
        val queue = fixture.revocationDirectory()
        queue.writeText("synthetic queue obstruction")
        fixture.controller.bind(Session)
        fixture.await { !it.isChecking }
        assertTrue(fixture.controller.credentialUnreadable())

        val closed = CompletableDeferred<Unit>()
        fixture.afterRead = {
            assertTrue(queue.delete())
            assertTrue(fixture.reopenStore().readInstalled() is HestiaDeviceCredentialRead.Found)
            scope.cancel()
            closed.complete(Unit)
        }
        fixture.controller.refresh()
        closed.await()
        // Every job has to end, and none may start another one.
        requireNotNull(scope.coroutineContext[Job]).join()
        assertFalse(fixture.controller.reloadIfVaultRecovered())
        assertTrue(fixture.controller.credentialUnreadable())
    }

    @Test
    fun reloadIfVaultRecoveredGuardsAgainstDoubleStartAndConcurrentRefresh() = runTest {
        val fixture = Fixture(backgroundScope)
        assertFalse(fixture.controller.reloadIfVaultRecovered())

        assertTrue(fixture.store.save(credential(Session)))
        val queue = fixture.revocationDirectory()
        queue.writeText("synthetic queue obstruction")
        fixture.controller.bind(Session)
        fixture.await { !it.isChecking }
        assertTrue(fixture.controller.credentialUnreadable())
        assertFalse(fixture.controller.reloadIfVaultRecovered())

        assertTrue(queue.delete())
        assertTrue(fixture.store.read(Session.origin, Session.user) is HestiaDeviceCredentialRead.Found)
        assertTrue(fixture.controller.reloadIfVaultRecovered())
        // A second call while vaultReload is active is ignored.
        assertFalse(fixture.controller.reloadIfVaultRecovered())
        // Passing an unreadable admission snapshot is ignored when a reload isn't active.
        fixture.controller.refresh()
        assertFalse(fixture.controller.reloadIfVaultRecovered())
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.isChecking }
        assertFalse(fixture.controller.credentialUnreadable())

        // Passing a synthetic admission before any unreadable snapshot returns false cleanly.
        assertFalse(
            fixture.controller.reloadIfVaultRecovered(
                HestiaDeviceRevocationCoordinator.Admission(revision = 999, unreadable = true),
            ),
        )
    }

    @Test
    fun aQuarantinedKeyImportsAHealthyJournalAtEightUntilForegroundReset() = runTest {
        val fixture = Fixture(backgroundScope)
        val bearer = credential(Session)
        assertTrue(fixture.store.queueRevocation(bearer))
        fixture.pendingFiles().single().writeBytes(byteArrayOf(2, 0))
        assertTrue(fixture.store.leaseRetirement(bearer))
        fixture.store.releaseRetirement(bearer)

        assertFalse(fixture.drainRevocations())
        assertTrue(fixture.posts.isEmpty())
        assertTrue(fixture.journalFiles().isEmpty())
        assertEquals(listOf(bearer.token), fixture.store.readRevocations().credentials.map { it.token })
        assertEquals(1, fixture.revocationDirectory().listFiles().orEmpty().count { it.name.endsWith(".queue.corrupt") })
        var scheduled = 0
        resumeHestiaDeviceRevocations(fixture.reopenStore()) { scheduled++ }
        assertEquals(0, scheduled)

        fixture.store.requestForegroundReset()
        assertFalse(fixture.drainRevocations())
        assertEquals(listOf(bearer.token), fixture.posts.map { it.bearerToken })
    }

    @Test
    fun aRefusedRevokeIsNotSentAgainForAnotherOnesRetriesUntilTheNextForeground() = runTest {
        val busy = "device-busy"
        var busyReply = HestiaResponse(503)
        val fixture = Fixture(backgroundScope, revoke = { if (it.bearerToken == busy) busyReply else HestiaResponse(404) })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        assertTrue(fixture.store.queueRevocation(credential(Session, token = busy)))
        fun sent(token: String) = fixture.posts.count { it.bearerToken == token }

        // Each retry may be a new process.
        repeat(12) { assertFalse(fixture.drainRevocations(fixture.restartStore())) }
        assertEquals(8, sent(OneDevice))
        assertEquals(12, sent(busy))

        // The foreground lets it try again, though the other revoke keeps the same worker going.
        val scheduled = CompletableDeferred<Unit>()
        HestiaDevicePairingController(
            backgroundScope, fixture.store, fixture.attempts, scheduleRevocations = { scheduled.complete(Unit) },
        ).retryPendingRevokes()
        scheduled.await()
        repeat(12) { assertFalse(fixture.drainRevocations()) }
        assertEquals(16, sent(OneDevice))

        // The other one goes through, which ends this worker. A later process starts with the budget as it was left.
        busyReply = Revoked
        assertTrue(fixture.drainRevocations())
        assertEquals(16, sent(OneDevice))
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertTrue(fixture.drainRevocations(fixture.restartStore()))
        assertEquals(16, sent(OneDevice))
    }

    @Test
    fun theWorkerDrainsReadableRevokesRetriesForTheRestAndKeepsAnExpiredSlot() = runTest {
        val fixture = Fixture(backgroundScope, revoke = {
            HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}""")
        })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        val unreadable = java.io.File(fixture.pendingFiles().single().parentFile, "0.revoke")
        assertTrue(unreadable.mkdir())

        // The expired slot outlives its queue entry although no installed record holds it.
        assertFalse(fixture.drainRevocations())
        assertEquals(1, fixture.posts.size)
        assertEquals("fixture-slot", fixture.store.readExpiredSlots().single().tokenId)
        assertTrue(fixture.store.readRevocations().credentials.isEmpty())

        assertTrue(unreadable.delete())
        assertTrue(fixture.drainRevocations())
        assertEquals(1, fixture.posts.size)
    }

    @Test
    fun anotherAccountsExpiredPresenceTokenIsRecordedAndFreesTheSlot() = runTest {
        val fixture = Fixture(backgroundScope, revoke = {
            HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}""")
        })
        val foreign = HestiaSession(OtherOrigin, Actor, "installer-other")
        assertTrue(fixture.store.save(credential(foreign, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.canPair }
        assertTrue(fixture.drainRevocations())
        assertEquals(OtherOrigin, fixture.posts.single().origin)
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
        assertEquals(OtherOrigin, fixture.store.readExpiredSlots().single().origin)
    }

    @Test
    fun aReturningAccountNeverGetsATokenWhoseRevokeIsStillOwed() = runTest {
        var offline = true
        val fixture = Fixture(
            backgroundScope,
            exchange = { exchangeReply(token = "device-synthetic-fresh") },
            revoke = { if (offline) HestiaResponse(503) else Revoked },
        )
        val first = HestiaSession(OtherOrigin, Actor, "installer-other")
        assertTrue(fixture.store.save(credential(first, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(first)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }

        // The first account's session expires, another signs in, and the revoke it triggers fails.
        fixture.controller.bind(null)
        fixture.controller.bind(Session)
        fixture.await { it.canPair }
        assertFalse(fixture.drainRevocations())

        // The first account signs in again: its old token is already given up, so it pairs afresh.
        fixture.controller.bind(null)
        fixture.controller.bind(first)
        fixture.await { it.canPair }
        assertFalse(fixture.controller.hasPairedDevice())
        assertNull(fixture.controller.presenceCredential())
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.isBusy == false }

        // Retrying the revoke ends the old token alone and leaves the one in use.
        offline = false
        fixture.controller.retryPendingRevokes()
        runCurrent()
        assertTrue(fixture.drainRevocations())
        assertTrue(fixture.posts.filter { it.path == RevokePath }.all { it.bearerToken == OneDevice })
        assertEquals("device-synthetic-fresh", fixture.saved(OtherOrigin).token)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
    }

    @Test
    fun aPairSupersededBySignOutSettlesItsTokenBeforeSignOutFinishes() = runTest {
        suspend fun supersede(revokeReply: HestiaResponse): Fixture {
            val sent = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fixture = Fixture(
                backgroundScope,
                capabilitiesReply = { presenceCapabilities(true) },
                exchange = {
                    sent.complete(Unit)
                    release.await()
                    exchangeReply(permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
                },
                revoke = { revokeReply },
            )
            fixture.intent = true
            fixture.controller.bind(Session)
            fixture.await { it.canPair }
            fixture.controller.pair()
            sent.await()
            fixture.controller.beginSignOut()
            fixture.controller.bind(null)
            release.complete(Unit)
            assertTrue(fixture.controller.queueSignOutRevocation())
            assertEquals(RevokePath, fixture.posts.last().path)
            assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
            return fixture
        }
        val expired = supersede(HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}"""))
        assertEquals("fixture-slot", expired.store.readExpiredSlots().single().tokenId)
        assertTrue(expired.store.readRevocations().credentials.isEmpty())

        val offline = supersede(HestiaResponse(503))
        assertEquals(listOf(OneDevice), offline.store.readRevocations().credentials.map { it.token })
        assertTrue(offline.scheduledRevocations > 0)
    }

    @Test
    fun anExpiryReportedDuringUnpairIsPickedUpOnceItEnds() = runTest {
        val sent = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = Fixture(backgroundScope, revoke = {
            sent.complete(Unit)
            release.await()
            HestiaResponse(503)
        })
        val installed = credential(Session)
        assertTrue(fixture.store.save(installed))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        fixture.controller.unpair()
        sent.await()

        assertTrue(fixture.store.markExpired(Origin, installed.token))
        fixture.controller.onCredentialExpired()
        assertFalse(fixture.controller.hasExpiredDevice())
        release.complete(Unit)
        fixture.await { it.canPair }
        assertTrue(fixture.controller.hasExpiredDevice())
        // Outside a change it takes effect at once, and without a session it does nothing.
        fixture.controller.onCredentialExpired()
        assertTrue(fixture.current.isChecking)
        fixture.controller.bind(null)
        fixture.controller.onCredentialExpired()
        assertNull(fixture.current.ui)
    }

    @Test
    fun aTokenQueuedBySignOutIsNoLongerUsedBeforeTheWorkerRuns() = runTest {
        val fixture = Fixture(backgroundScope, revoke = { HestiaResponse(503) })
        val installed = credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
        assertTrue(fixture.store.save(installed))
        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())

        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
        assertNull(storedPresenceCredential(fixture.store.readInstalled()))
        fixture.controller.bind(Session)
        fixture.await { it.canPair }
        assertFalse(fixture.controller.hasPairedDevice())
    }

    @Test
    fun pairingWaitsForTheRevokeThatSignOutCouldNotStore() = runTest {
        val fixture = Fixture(backgroundScope)
        val old = credential(Session, token = "device-old", permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
        assertTrue(fixture.store.save(old))
        fixture.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
        fixture.controller.beginSignOut()
        assertFalse(fixture.controller.queueSignOutRevocation())

        fixture.controller.bind(Session)
        // The person is told at once, rather than offered a pairing that cannot go through.
        val blocked = fixture.await { it.problem == HestiaDevicePairingProblem.Storage }
        assertFalse(blocked.canPair)
        assertFalse(checkNotNull(blocked.ui).isBusy)
        fixture.controller.pair()
        assertTrue(fixture.posts.none { it.path == ExchangePath })
        // The next process would find the old token and nothing of its revoke: no other copy of it may go.
        val next = fixture.restartStore().readInstalled() as HestiaDeviceCredentialRead.Found
        assertEquals(old.token, next.credential.token)

        // Once storage works again, the next check queues the revoke and offers the pairing.
        fixture.disk.heal()
        fixture.controller.refresh()
        fixture.await { it.canPair }
        assertEquals(listOf(old.token), fixture.restartStore().readRevocations().credentials.map { it.token })
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        assertFalse(fixture.saved().token == old.token)
    }

    @Test
    fun offlineSignOutPersistsTheRevokeForAWorkerInANewProcess() = runTest {
        var offline = true
        val fixture = Fixture(backgroundScope, revoke = {
            if (offline) HestiaResponse(503) else Revoked
        })
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
        val session = HestiaSession(origin, Actor, "installer-synthetic")
        val installed = credential(session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
        assertTrue(fixture.store.save(installed))

        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(1, fixture.scheduledRevocations)
        assertTrue(fixture.posts.isEmpty())
        val restarted = fixture.reopenStore()
        val persisted = restarted.readRevocations().credentials.single()
        assertEquals(origin, persisted.origin)
        assertEquals(installed.tokenId, persisted.tokenId)
        assertTrue(fixture.pendingFiles().none { it.readBytes().decodeToString().contains(installed.token) })

        assertFalse(fixture.drainRevocations(restarted))
        // Queued for revocation, the token is no longer used, though its record stays until hestia confirms.
        assertEquals(HestiaDeviceCredentialRead.Missing, restarted.readInstalled())
        assertTrue(fixture.credentialFile().exists())
        assertEquals(1, restarted.readRevocations().credentials.size)

        offline = false
        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(HestiaDeviceCredentialRead.Missing, restarted.readInstalled())
        assertTrue(restarted.readRevocations().credentials.isEmpty())
        assertTrue(fixture.drainRevocations(restarted))
        val revokes = fixture.posts.filter { it.path == RevokePath }
        assertEquals(listOf(origin, origin), revokes.map { it.origin })
        assertTrue(revokes.all { it.bearerToken == installed.token })
    }

    @Test
    fun signOutWaitsForAnInFlightPresenceRotationToQueueItsReplacement() = runTest {
        val sent = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission)
        val replacement = "device-synthetic-rotated"
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = {
                sent.complete(Unit)
                release.await()
                exchangeReply(token = replacement, permissions = permissions)
            },
        )
        val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
        val session = HestiaSession(origin, Actor, "installer-synthetic")
        assertTrue(fixture.store.save(credential(session, permissions = permissions)))
        fixture.intent = true
        fixture.controller.bind(session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }

        val rotation = async { fixture.controller.rotatePresence() }
        sent.await()
        fixture.controller.beginSignOut()
        fixture.controller.bind(null)
        val logout = async { fixture.controller.queueSignOutRevocation() }
        runCurrent()
        assertFalse(logout.isCompleted)
        release.complete(Unit)

        assertFalse(rotation.await())
        assertTrue(logout.await())
        val pending = fixture.reopenStore().readRevocations().credentials
        assertEquals(setOf(OneDevice, replacement), pending.map { it.token }.toSet())
        assertTrue(pending.all { it.origin == origin })
        assertEquals(2, fixture.scheduledRevocations)
    }

    @Test
    fun aSignOutBeforeAnyCredentialIsLoadedRevokesTheStoredPresenceToken() = runTest {
        val revoked = CompletableDeferred<String?>()
        val fixture = Fixture(backgroundScope, revoke = { request -> revoked.complete(request.bearerToken); Revoked })
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        var signedOut = 0
        fixture.controller.onSignedOut = { signedOut++; true }
        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, revoked.await())
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
        assertEquals(1, signedOut)
    }

    @Test
    fun aSession401ThenChangeServerStillRevokesThePresenceToken() = runTest {
        val revoked = CompletableDeferred<String?>()
        val fixture = Fixture(backgroundScope, revoke = { request -> revoked.complete(request.bearerToken); Revoked })
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.bindReady()
        // clearHomeAccess unbinds on a session 401 without signing out...
        fixture.controller.bind(null)
        runCurrent()
        assertEquals(OneDevice, fixture.saved().token)
        // ...and Change server then leaves the installation.
        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, revoked.await())
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
    }

    @Test
    fun anotherAccountsStrandedPresenceTokenIsRevokedWhenADifferentUserSignsIn() = runTest {
        val revoked = CompletableDeferred<String?>()
        val fixture = Fixture(backgroundScope, revoke = { request -> revoked.complete(request.bearerToken); Revoked })
        val previous = HestiaSession(Origin, "synthetic-previous", "installer-previous")
        val reply = Json.parseToJsonElement("""
            {"scope":"receipts","token":"device-synthetic-previous","token_id":"previous-slot","actor":"synthetic-previous",
              "owner":"synthetic-previous","owner_key":"${"b".repeat(43)}","expires_at":"2035-01-02T03:04:05Z",
              "issued_permissions":["$ReceiptAdd","$HestiaPresenceReportPermission"]}
        """.trimIndent()) as JsonObject
        assertTrue(fixture.store.save(checkNotNull(HestiaDeviceCredential.fromExchange(previous, reply))))
        fixture.controller.bind(Session)
        fixture.await { it.canPair }
        // The slot is given up before anything is sent; the worker then revokes it.
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(previous.origin, previous.user))
        assertEquals(1, fixture.scheduledRevocations)
        assertTrue(fixture.drainRevocations())
        assertEquals("device-synthetic-previous", realTimeout { revoked.await() })
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
    }

    @Test
    fun anotherAccountsTokenWithoutPresenceIsLeftAlone() = runTest {
        val fixture = Fixture(backgroundScope)
        val other = HestiaSession(OtherOrigin, Actor, "installer-other")
        assertTrue(fixture.store.save(credential(other)))
        fixture.bindReady()
        assertEquals(HestiaDevicePairingProblem.Occupied, fixture.current.problem)
        assertTrue(fixture.posts.none { it.path == RevokePath })
    }

    @Test
    fun aSignOutWithoutAPresenceTokenRevokesNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        fixture.controller.beginSignOut()
        fixture.controller.bind(null)
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(0, fixture.scheduledRevocations)
        runCurrent()
        assertTrue(fixture.posts.none { it.path == RevokePath })
        assertEquals(OneDevice, fixture.saved().token)
    }

    @Test
    fun aSignOutWiredLikeTheAppStillRevokesALateRotationReplacement() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val replacementRevoked = CompletableDeferred<Unit>()
        val fixture = Fixture(
            backgroundScope,
            exchange = {
                entered.complete(Unit)
                release.await()
                exchangeReply(token = "device-synthetic-rotated", permissions = listOf(ReceiptAdd))
            },
            revoke = { request ->
                if (request.bearerToken == "device-synthetic-rotated") replacementRevoked.complete(Unit)
                Revoked
            },
        )
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        val presence = AlarmPresenceCoordinator(
            store = MemoryAlarmEnrollmentStore(),
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true
                override fun clear() = Unit
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() = Unit
                override fun cancel() = Unit
                override fun deliverSoon() = Unit
            },
            locator = AlarmLocator { null },
            reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Recorded },
            scope = backgroundScope,
            locationGranted = { true },
        )
        // The same wiring as HestiaConnectionViewModel.
        fixture.intentSource = { presence.reportingIntent }
        fixture.controller.onSignedOut = { presence.clearEnrollment() }
        presence.withdrawPresence = { fixture.controller.rotatePresence() }
        fixture.bindReady()
        presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        presence.onAccess(true, fixture.controller.presenceCredential(), paired = true, account = fixture.controller.accountKey())

        presence.onToggle(false, fineGranted = true, backgroundGranted = true)
        realTimeout { entered.await() }
        fixture.controller.beginSignOut()
        fixture.controller.bind(null)
        release.complete(Unit)
        realTimeout { replacementRevoked.await() }
    }

    @Test
    fun aRotationNeverOverwritesACredentialInstalledMeanwhile() = runTest {
        lateinit var fixture: Fixture
        fixture = Fixture(backgroundScope, exchange = {
            assertTrue(fixture.store.save(credential(Session, token = "device-synthetic-other")))
            exchangeReply(token = "device-synthetic-rotated", permissions = listOf(ReceiptAdd))
        })
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.bindReady()
        assertFalse(fixture.controller.rotatePresence())
        assertEquals("device-synthetic-other", fixture.saved().token)
        assertEquals("device-synthetic-rotated", fixture.posts.single { it.path == RevokePath }.bearerToken)
    }

    @Test
    fun aSignOutDuringRotationRevokesTheReplacementToken() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = Fixture(backgroundScope, exchange = {
            entered.complete(Unit)
            release.await()
            exchangeReply(token = "device-synthetic-rotated", permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
        })
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.bindReady()
        val rotation = async { fixture.controller.rotatePresence() }
        realTimeout { entered.await() }
        fixture.controller.bind(null)
        release.complete(Unit)
        assertFalse(realTimeout { rotation.await() })
        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        val revoke = fixture.posts.single { it.path == RevokePath }
        assertEquals("device-synthetic-rotated", revoke.bearerToken)
    }

    @Test
    fun anOptOutDuringAPairRotatesThePresenceTokenAway() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = {
                calls++
                if (calls == 1) {
                    entered.complete(Unit)
                    release.await()
                    exchangeReply(permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
                } else {
                    exchangeReply(token = "device-synthetic-rotated", permissions = listOf(ReceiptAdd))
                }
            },
        )
        fixture.intent = true
        fixture.bindReady()
        fixture.controller.pair()
        realTimeout { entered.await() }
        fixture.intent = false
        release.complete(Unit)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        val exchanges = fixture.posts.filter { it.path == ExchangePath }
        assertEquals(2, exchanges.size)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","presence_opt_in":true}"""),
            Json.parseToJsonElement(exchanges[0].body!!),
        )
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"$OneDevice"}"""),
            Json.parseToJsonElement(exchanges[1].body!!),
        )
        assertEquals("device-synthetic-rotated", fixture.saved().token)
        assertNull(fixture.controller.presenceCredential())
        assertEquals(alarmAccountKey(Origin, Actor), fixture.controller.accountKey())
    }

    @Test
    fun rotationDropsPresenceWithTheIntentOffAndKeepsItWithTheIntentOn() = runTest {
        for (intent in listOf(false, true)) {
            val kept = if (intent) listOf(ReceiptAdd, HestiaPresenceReportPermission) else listOf(ReceiptAdd)
            val fixture = Fixture(
                backgroundScope,
                capabilitiesReply = { presenceCapabilities(true) },
                exchange = { exchangeReply(token = "device-synthetic-rotated", permissions = kept) },
            )
            fixture.intent = intent
            assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
            fixture.bindReady()
            assertTrue(fixture.controller.presenceCredential() != null)
            assertEquals(!intent, fixture.controller.rotatePresence())
            val rotation = fixture.posts.single()
            val optIn = if (intent) ""","presence_opt_in":true""" else ""
            assertEquals(
                Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"$OneDevice"$optIn}"""),
                Json.parseToJsonElement(rotation.body!!),
            )
            assertEquals(if (intent) HestiaAlarmPresenceContract else HestiaDelegatedBudgetContract, rotation.contractVersion)
            assertEquals("device-synthetic-rotated", fixture.saved().token)
            assertEquals(intent, fixture.controller.presenceCredential() != null)
        }
        val failing = Fixture(backgroundScope, exchange = { HestiaResponse(503) })
        assertTrue(failing.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        failing.bindReady()
        assertFalse(failing.controller.rotatePresence())
        assertEquals(OneDevice, failing.saved().token)
        val unpaired = Fixture(backgroundScope)
        unpaired.bindReady()
        assertFalse(unpaired.controller.rotatePresence())
        assertFalse(Fixture(backgroundScope).controller.rotatePresence())
    }

    @Test
    fun aPairWithTheIntentButNotYetReadySendsNoOptIn() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        fixture.intent = true
        fixture.ready = false
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        val exchange = fixture.posts.single { it.path == ExchangePath }
        assertEquals(Json.parseToJsonElement("{\"device_name\":\"Vesta Android\"}"), Json.parseToJsonElement(exchange.body!!))
    }

    private fun freshReply(permissions: List<String>) = exchangeReply(token = "device-synthetic-fresh", permissions = permissions)
        .let { HestiaResponse(it.status, it.body.replace("fixture-slot", "fixture-fresh-slot")) }

    @Test
    fun enrollingReplacesATokenThatCannotReportAndRevokesIt() = runTest {
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { freshReply(listOf(ReceiptAdd, HestiaPresenceReportPermission)) },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        assertEquals(AlarmEnrollOutcome.NotStarted, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> false }))
        assertTrue(fixture.posts.isEmpty())

        val before = fixture.current.ui?.accessGeneration
        assertEquals(AlarmEnrollOutcome.Installed, fixture.controller.enrollPresence(AlarmEnrollmentGate { bearer, _ -> bearer.token == OneDevice }))
        val exchange = fixture.posts.single()
        assertEquals(
            Json.parseToJsonElement("{\"device_name\":\"Vesta Android\",\"presence_opt_in\":true}"),
            Json.parseToJsonElement(exchange.body!!),
        )
        assertEquals("device-synthetic-fresh", fixture.saved().token)
        assertEquals("device-synthetic-fresh", fixture.controller.presenceCredential()?.token)
        assertTrue(before != fixture.current.ui?.accessGeneration)
        assertTrue(fixture.journalFiles().isEmpty())
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, fixture.posts.single { it.path == RevokePath }.bearerToken)
        assertEquals("device-synthetic-fresh", fixture.saved().token)
    }

    @Test
    fun enrollingKeepsTheOldTokenWhenHestiaRefuses() = runTest {
        val replies = listOf<Pair<AlarmEnrollOutcome, () -> HestiaResponse>>(
            AlarmEnrollOutcome.Refused to { HestiaResponse(409, "{\"error\":{\"code\":\"device_token_limit_reached\"}}") },
            // A lost reply, or any other refusal, may follow an insert.
            AlarmEnrollOutcome.Unknown to { throw HestiaFailure(HestiaFailureKind.Network) },
            AlarmEnrollOutcome.Unknown to { HestiaResponse(503) },
        )
        for ((expected, reply) in replies) {
            val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) }, exchange = { reply() })
            fixture.intent = true
            assertTrue(fixture.store.save(credential(Session)))
            fixture.bindReady()
            assertEquals(expected, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
            assertEquals(OneDevice, fixture.saved().token)
            assertTrue(fixture.journalFiles().isEmpty())
            assertTrue(fixture.current.canSubmitReceipt)
            assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
        }
    }

    @Test
    fun enrollingRevokesAFreshTokenNobodyCanUse() = runTest {
        val reports = listOf(ReceiptAdd, HestiaPresenceReportPermission)
        // Hestia left the grant out, the person opted out meanwhile, or another token was installed.
        for (case in listOf("narrow", "optOut", "replaced")) {
            lateinit var fixture: Fixture
            fixture = Fixture(
                backgroundScope,
                capabilitiesReply = { presenceCapabilities(true) },
                exchange = {
                    if (case == "optOut") fixture.intent = false
                    if (case == "replaced") fixture.store.save(credential(Session, token = "device-synthetic-other"))
                    freshReply(if (case == "narrow") listOf(ReceiptAdd) else reports)
                },
            )
            fixture.intent = true
            assertTrue(fixture.store.save(credential(Session)))
            fixture.bindReady()
            assertEquals(AlarmEnrollOutcome.Refused, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
            assertTrue(fixture.drainRevocations())
            assertEquals(listOf("device-synthetic-fresh"), fixture.posts.filter { it.path == RevokePath }.map { it.bearerToken })
            assertEquals(if (case == "replaced") "device-synthetic-other" else OneDevice, fixture.saved().token)
        }
    }

    @Test
    fun enrollingNeedsAPairedPhoneAndTheGrant() = runTest {
        val unpaired = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        assertEquals(AlarmEnrollOutcome.NotStarted, unpaired.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        unpaired.bindReady()
        assertEquals(AlarmEnrollOutcome.NotStarted, unpaired.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        val ungranted = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(false) })
        assertTrue(ungranted.store.save(credential(Session)))
        ungranted.bindReady()
        assertEquals(AlarmEnrollOutcome.NotStarted, ungranted.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertTrue(unpaired.posts.isEmpty() && ungranted.posts.isEmpty())
    }

    private fun <S : AlarmEnrollmentStore> TestScope.wiredPresence(
        fixture: Fixture,
        store: S,
        place: (AlarmPlace) -> Unit = {},
    ): Pair<AlarmPresenceCoordinator, S> {
        val presence = AlarmPresenceCoordinator(
            store = store,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true
                override fun clear() = Unit
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() = Unit
                override fun cancel() = Unit
                override fun deliverSoon() = Unit
            },
            locator = AlarmLocator { AlarmHome.of(10.0, 20.0) },
            reporter = AlarmPresenceReporter { _, sent, _ -> place(sent); AlarmReportResult.Recorded },
            scope = backgroundScope,
            locationGranted = { true },
        )
        fixture.intentSource = { presence.reportingIntent }
        fixture.readySource = { presence.enrollmentReady }
        fixture.controller.onUnpairing = { presence.onUnpairing() }
        fixture.controller.onUnpairAbandoned = { presence.onUnpairAbandoned() }
        fixture.controller.onUnpaired = { presence.onUnpaired() }
        presence.enrollPresence = { begin -> fixture.controller.enrollPresence(begin) }
        return presence to store
    }

    private fun TestScope.wiredPresence(fixture: Fixture, place: (AlarmPlace) -> Unit = {}) =
        wiredPresence(fixture, MemoryAlarmEnrollmentStore(), place)

    private fun AlarmPresenceCoordinator.sync(fixture: Fixture) = onAccess(
        fixture.current.canReportPresence,
        fixture.controller.presenceCredential(),
        fixture.controller.hasPairedDevice(),
        grantKnown = fixture.current.presenceKnown,
        account = fixture.controller.accountKey(),
        credentialMissing = fixture.controller.credentialMissing(),
        credentialUnreadable = fixture.controller.credentialUnreadable(),
    )

    @Test
    fun aLostMintReplyIsNeverFollowedByAnotherMint() = runTest {
        var exchanges = 0
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { exchanges++; throw HestiaFailure(HestiaFailureKind.Network) },
        )
        assertTrue(fixture.store.save(credential(Session)))
        val (presence, store) = wiredPresence(fixture)
        fixture.bindReady()
        presence.sync(fixture)
        presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        presence.setHomeHere()
        fixture.await { exchanges == 1 && it.ui?.isBusy == false }
        runCurrent()
        assertTrue(store.read().enrollUnsettled)

        // The person asks again, twice.
        presence.setHomeHere()
        presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        presence.sync(fixture)
        runCurrent()
        fixture.await { it.ui?.isBusy == false }
        assertEquals(1, exchanges)
        assertEquals(AlarmRepair.PairAgain, presence.ui.value.repair)
        assertEquals(OneDevice, fixture.saved().token)
    }

    @Test
    fun readinessIsAskedAgainAfterTheJournalAndBeforeTheSend() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        var journalled = false
        val outcome = fixture.controller.enrollPresence(AlarmEnrollmentGate { _, commit ->
            if (commit) journalled = fixture.journalFiles().isNotEmpty() && fixture.posts.isEmpty()
            // Reporting was turned off while the journal was written.
            !commit
        })
        assertEquals(AlarmEnrollOutcome.NotStarted, outcome)
        assertTrue(journalled)
        assertTrue(fixture.posts.isEmpty())
        assertTrue(fixture.journalFiles().isEmpty())
    }

    @Test
    fun startUpRecoveryLeavesTheJournalOfAReplacementInFlight() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = {
                entered.complete(Unit)
                release.await()
                freshReply(listOf(ReceiptAdd, HestiaPresenceReportPermission))
            },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        val enrollment = async { fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }) }
        realTimeout { entered.await() }
        // The old token is still installed, so an unguarded settlement would delete the entry.
        val kept = try {
            resumeHestiaDeviceRevocations(fixture.reopenStore()) {}
            fixture.journalFiles().size
        } finally {
            release.complete(Unit)
        }
        assertEquals(1, kept)
        assertEquals(AlarmEnrollOutcome.Installed, realTimeout { enrollment.await() })
        assertTrue(fixture.journalFiles().isEmpty())
    }

    @Test
    fun theJournalStaysWhenTheOldTokensRevokeIsNeitherQueuedNorDone() = runTest {
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { freshReply(listOf(ReceiptAdd, HestiaPresenceReportPermission)) },
            revoke = { HestiaResponse(503) },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        fixture.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
        assertEquals(AlarmEnrollOutcome.Installed, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertEquals(1, fixture.journalFiles().size)
        assertTrue(fixture.posts.none { it.path == RevokePath })
        // The next start queues it from there.
        fixture.disk.heal()
        val next = fixture.restartStore()
        resumeHestiaDeviceRevocations(next) {}
        assertTrue(fixture.journalFiles().isEmpty())
        assertEquals(listOf(OneDevice), next.readRevocations().credentials.map { it.token })
        assertEquals("device-synthetic-fresh", fixture.saved().token)
    }

    @Test
    fun aTransitionDuringTheUnpairRevokeIsNotKeptForTheNextPairing() = runTest {
        lateinit var presence: AlarmPresenceCoordinator
        lateinit var store: MemoryAlarmEnrollmentStore
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            revoke = {
                // Play services delivers ENTER while the revoke is on the wire.
                presence.onTransition(AlarmPlace.Home, listOfNotNull("synthetic-home", store.read().homeId))
                Revoked
            },
        )
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        wiredPresence(fixture).let { presence = it.first; store = it.second }
        store.update { AlarmEnrollment(true, AlarmHome.of(10.0, 20.0), AlarmPlace.Away, homeId = "synthetic-home") }
        // The process dies right after the revoke, before onUnpaired.
        fixture.controller.onUnpaired = {}
        fixture.bindReady()
        presence.sync(fixture)
        fixture.controller.unpair()
        fixture.await { it.canPair }
        assertNull(store.read().lastPlace)
        assertTrue(store.read().unpairing)

        // The next pairing finds no place, and Home is kept for it.
        assertEquals(AlarmHome.of(10.0, 20.0), store.read().home)
    }

    @Test
    fun aFreshTokenNobodyUsesStaysUnsettledUntilItsRevokeIsOnDiskOrDone() = runTest {
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            // Issued without presence.report, so this phone does not take it.
            exchange = { freshReply(listOf(ReceiptAdd)) },
            revoke = { HestiaResponse(503) },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        fixture.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
        assertEquals(AlarmEnrollOutcome.Unknown, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertEquals(OneDevice, fixture.saved().token)
        // Once the revoke can go on disk, the same refusal settles.
        fixture.disk.heal()
        assertEquals(AlarmEnrollOutcome.Refused, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertTrue(fixture.reopenStore().readRevocations().credentials.isNotEmpty())
    }

    @Test
    fun anUnreadableVaultDoesNotFinishAnInterruptedUnpair() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        val (presence, store) = wiredPresence(fixture)
        store.update {
            AlarmEnrollment(true, AlarmHome.of(10.0, 20.0), homeId = "synthetic-home", account = fixture.controller.accountKey(), unpairing = true)
        }
        fixture.keys.locked = true
        fixture.bindReady()
        assertFalse(fixture.controller.hasPairedDevice())
        presence.sync(fixture)
        assertTrue(store.read().unpairing)

        val gone = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        val (after, record) = wiredPresence(gone)
        gone.bindReady()
        record.update {
            AlarmEnrollment(true, AlarmHome.of(10.0, 20.0), homeId = "synthetic-home", account = gone.controller.accountKey(), unpairing = true)
        }
        after.sync(gone)
        assertFalse(record.read().unpairing)
        assertEquals(AlarmHome.of(10.0, 20.0), record.read().home)
    }

    @Test
    fun aMalformedInstallationGrantIsNotALostGrant() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = {
            HestiaResponse(200, """{"user":"$Actor","installation_permissions":"nope",
              "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
        })
        fixture.bindReady()
        assertFalse(fixture.current.presenceKnown)
        val absent = Fixture(backgroundScope, capabilitiesReply = {
            HestiaResponse(200, """{"user":"$Actor",
              "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
        })
        absent.bindReady()
        assertTrue(absent.current.presenceKnown)
        assertFalse(absent.current.canReportPresence)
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
        // A bare 401 does not prove that nothing was minted, so its marker stays for a confirmed reset.
        assertTrue(expired.attempts.read(Origin, Actor) is HestiaPairingAttemptRead.Pending)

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
    fun genericClientErrorsKeepTheMarkerBecauseTheirProvenanceIsUnknown() = runTest {
        for (status in listOf(400, 404, 413)) {
            val fixture = Fixture(backgroundScope, exchange = { HestiaResponse(status) })
            fixture.bindReady()
            fixture.controller.pair()
            fixture.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain && it.ui?.isBusy == false }
            assertTrue(fixture.attempts.read(Origin, Actor) is HestiaPairingAttemptRead.Pending)
            assertFalse(fixture.current.canPair)
            assertTrue(fixture.current.canResetAttempt)
            fixture.controller.pair()
            runCurrent()
            assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
        }
    }

    @Test
    fun deniedExchangeSendsNothingAgainUntilAFreshCapabilityCheckSucceeds() = runTest {
        var forbidden = true
        val fixture = Fixture(backgroundScope, exchange = {
            if (forbidden) HestiaResponse(403, """{"error":{"code":"budget_forbidden"}}""") else exchangeReply()
        })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.ui?.message == R.string.hestia_control_forbidden && !it.ui.isBusy }
        assertTrue(fixture.attempts.read(Origin, Actor) is HestiaPairingAttemptRead.Pending)
        assertFalse(fixture.current.canPair)
        assertFalse(fixture.current.canResetAttempt)

        // A confirmed reset and another tap must not reuse the grants Hestia just refused.
        fixture.controller.resetUncertainPairingAfterConfirmation()
        fixture.controller.pair()
        runCurrent()
        assertTrue(fixture.attempts.read(Origin, Actor) is HestiaPairingAttemptRead.Pending)
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
        assertEquals(1, fixture.requests.count { it.path == CapabilitiesPath })

        // A failed re-check keeps pairing disabled as well.
        fixture.capabilitiesReply = { HestiaResponse(503) }
        fixture.controller.refresh()
        fixture.await { !it.isChecking }
        fixture.controller.pair()
        runCurrent()
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })

        fixture.capabilitiesReply = null
        forbidden = false
        fixture.controller.refresh()
        val rechecked = fixture.await { it.canResetAttempt }
        assertFalse(rechecked.canPair)
        assertEquals(3, fixture.requests.count { it.path == CapabilitiesPath })
        fixture.controller.resetUncertainPairingAfterConfirmation()
        fixture.await { it.canPair }
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertEquals(listOf(ExchangePath, ExchangePath), fixture.posts.map { it.path })
    }

    @Test
    fun lostReplyAfterTheServerMintedKeepsTheMarkerAcrossRefreshAndRestart() = runTest {
        var minted = 0
        val fixture = Fixture(backgroundScope, exchange = {
            // Hestia committed a new slot, but the reply never reached this device.
            minted++
            throw HestiaFailure(HestiaFailureKind.Network)
        })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain && it.ui?.isBusy == false }
        assertEquals(1, minted)
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        val marker = (fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt

        fixture.controller.refresh()
        fixture.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
        val restarted = fixture.newController(backgroundScope)
        restarted.bind(Session)
        val state = restarted.state.first { it.problem == HestiaDevicePairingProblem.ExchangeUncertain }
        assertFalse(state.canPair)
        restarted.pair()
        runCurrent()
        assertEquals(1, minted)
        assertEquals(marker, (fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt)

        // Only the user's confirmation that the leftover slot was removed or kept drops the marker.
        restarted.resetUncertainPairingAfterConfirmation()
        restarted.state.first { it.canPair }
        assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
    }

    @Test
    fun capabilityDenialIsReportedInsteadOfLookingUnavailable() = runTest {
        for ((status, denial) in listOf(
            401 to HestiaDevicePairingDenial.SignInRequired,
            403 to HestiaDevicePairingDenial.Forbidden,
        )) {
            val fixture = Fixture(backgroundScope, capabilitiesReply = { HestiaResponse(status) })
            fixture.controller.bind(Session)
            fixture.await { !it.isChecking }
            assertEquals(denial, fixture.current.denial)
            assertNull(fixture.current.ui)
            assertFalse(fixture.current.canPair)
            assertFalse(fixture.current.requiresUpdate)
            fixture.controller.pair()
            runCurrent()
            assertTrue(fixture.posts.isEmpty())
        }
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
            fixture.disk.refuse(DiskStep.Write) { it.name.startsWith("record-") }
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
    fun structurallyVerifiedOutOfGrantIssuanceIsRevokedWithoutInstallingIt() = runTest {
        for (revocation in listOf(Revoked, HestiaResponse(503))) {
            val fixture = Fixture(backgroundScope, exchange = {
                exchangeReply(permissions = listOf(ReceiptAdd, ReceiptView))
            }, revoke = { revocation })
            fixture.bindReady()
            fixture.controller.pair()
            val problem = if (revocation == Revoked) HestiaDevicePairingProblem.RequestRejected
                else HestiaDevicePairingProblem.ExchangeUncertain
            fixture.await { it.problem == problem }
            assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
            assertEquals(HestiaDevicePairingStatus.NotPaired, fixture.current.ui?.status)

            val revoke = fixture.posts.last()
            assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
            assertEquals(Origin, revoke.origin)
            assertEquals(OneDevice, revoke.bearerToken)
            assertEquals(
                Json.parseToJsonElement("""{"token_id":"fixture-slot"}"""),
                Json.parseToJsonElement(requireNotNull(revoke.body)),
            )
            val marker = fixture.attempts.read(Origin, Actor)
            if (revocation == Revoked) {
                assertEquals(HestiaPairingAttemptRead.Missing, marker)
            } else {
                assertNull((marker as HestiaPairingAttemptRead.Pending).attempt.verifiedSlot)
            }
            fixture.controller.pair()
            runCurrent()
            assertEquals(2, fixture.posts.size)
            if (revocation != Revoked) {
                assertTrue(fixture.current.canResetAttempt)
                fixture.controller.resetUncertainPairingAfterConfirmation()
                fixture.await { it.canPair }
                assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
                assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
            }
        }
    }

    @Test
    fun aCredentialSavedAfterItsLoginEndedIsNeverUsedAndIsRevokedByTheNextProcess() = runTest {
        val saving = CompletableDeferred<Unit>()
        val releaseSave = CountDownLatch(1)
        val job = Job(backgroundScope.coroutineContext[Job])
        val originalScope = CoroutineScope(backgroundScope.coroutineContext + job)
        var failRevoke = true
        lateinit var fixture: Fixture
        fixture = Fixture(originalScope, exchange = {
            fixture.keys.onCreate = {
                fixture.keys.onCreate = null
                saving.complete(Unit)
                check(releaseSave.await(10, TimeUnit.SECONDS))
            }
            exchangeReply()
        }, revoke = { if (failRevoke) HestiaResponse(503) else Revoked })
        fixture.bindReady()
        fixture.controller.pair()
        try {
            saving.await()
            fixture.controller.bind(null)
        } finally {
            releaseSave.countDown()
        }
        fixture.revoked.await()
        job.children.toList().joinAll()

        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        val marker = fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending
        assertFalse(marker.inFlight)
        assertNull(marker.attempt.verifiedSlot)
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })

        failRevoke = false
        assertTrue(fixture.drainRevocations(fixture.restartStore()))
        assertEquals(listOf(ExchangePath, RevokePath, RevokePath), fixture.posts.map { it.path })
        assertTrue(fixture.posts.drop(1).all { it.origin == Origin && it.bearerToken == OneDevice })
        val recreated = fixture.newController(backgroundScope)
        recreated.bind(HestiaSession(Origin, Actor, "installer-restarted"))
        assertNull(recreated.state.first { it.canPair }.problem)
        assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
    }

    @Test
    fun explicitUnpairLeavesAConcurrentLivePairingAttemptAlone() = runTest {
        val fixture = Fixture(backgroundScope, permitsReceipts = false)
        assertTrue(fixture.store.save(credential(Session)))
        val started = fixture.attempts.start(Origin, Actor) as HestiaPairingAttemptStart.Started
        started.lease.use {
            fixture.bindReady()
            assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
            fixture.controller.unpair()
            fixture.await { it.ui?.isBusy == false }
            assertTrue(fixture.posts.isEmpty())
            assertEquals(OneDevice, fixture.saved().token)
            assertTrue((fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).inFlight)
        }
    }

    @Test
    fun aVaultThatCannotBeReadIsNotAMissingPairing() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.bindReady()
        assertTrue(fixture.controller.credentialMissing())
        assertFalse(fixture.controller.credentialUnreadable())

        assertTrue(fixture.store.save(credential(Session)))
        fixture.controller.refresh()
        fixture.await { fixture.controller.hasPairedDevice() && !it.isChecking }
        assertFalse(fixture.controller.credentialUnreadable())

        fixture.keys.locked = true
        fixture.controller.refresh()
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage && !it.isChecking }
        assertTrue(fixture.controller.credentialUnreadable())
        assertFalse(fixture.controller.credentialMissing())
        assertFalse(fixture.controller.hasPairedDevice())

        fixture.keys.locked = false
        fixture.controller.refresh()
        fixture.await { fixture.controller.hasPairedDevice() && !it.isChecking }
        assertFalse(fixture.controller.credentialUnreadable())
    }

    @Test
    fun aTokenGivenUpWhoseRevokeCannotBeStoredIsNotAnUnreadableVault() = runTest {
        val fixture = Fixture(backgroundScope)
        val token = credential(Session)
        assertTrue(fixture.store.save(token))
        fixture.bindReady()
        fixture.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
        assertFalse(fixture.store.queueRevocation(token))
        fixture.controller.refresh()
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage && !it.isChecking }
        assertFalse(fixture.controller.hasPairedDevice())
        assertFalse(fixture.controller.credentialUnreadable())
        // Its slot is not free yet either.
        assertFalse(fixture.controller.credentialMissing())
    }

    @Test
    fun pairingAgainKeepsPresenceWhileTheAlarmsRecordCannotBeRead() = runTest {
        val permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission)
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { exchangeReply(token = "device-synthetic-renewed", permissions = permissions) },
        )
        assertTrue(fixture.store.save(credential(Session, permissions = permissions)))
        var readable = true
        val record = MemoryAlarmEnrollmentStore()
        val (presence, _) = wiredPresence(fixture, store = object : AlarmEnrollmentStore by record {
            override fun readOrNull() = if (readable) record.read() else null
        })
        fixture.bindReady()
        presence.sync(fixture)
        presence.onToggle(true, fineGranted = true, backgroundGranted = true)
        presence.setHomeHere()
        runCurrent()

        readable = false
        assertTrue(fixture.controller.pair())
        fixture.await { it.ui?.isBusy == false && fixture.posts.isNotEmpty() }
        assertEquals("device-synthetic-renewed", fixture.saved().token)
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android","prior_token":"$OneDevice","presence_opt_in":true}"""),
            Json.parseToJsonElement(fixture.posts.single().body!!),
        )

        // Had the person opted out before, the app would find that out once it can read the record.
        record.update { it.copy(reporting = false) }
        var withdrawals = 0
        presence.withdrawPresence = { withdrawals++; false }
        presence.sync(fixture)
        readable = true
        presence.onForeground()
        runCurrent()
        assertEquals(1, withdrawals)
    }

    @Test
    fun aCorruptCredentialIsNotAnUnreadableVault() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session)))
        fixture.credentialFile().let { it.writeBytes(it.readBytes().copyOf(10)) }
        fixture.bindReady()
        assertFalse(fixture.controller.hasPairedDevice())
        assertFalse(fixture.controller.credentialUnreadable())
        assertFalse(fixture.controller.credentialMissing())
    }

    /** Whether a request or the refresh itself is the first to find the vault, or its revoke queue, unreadable. */
    @Test
    fun anUnreadableVaultLeavesTheFenceAndTheJobsOfAPairedPhone() = runTest {
        for ((foundByARequest, queueOnly) in listOf(true to false, false to false, true to true)) {
            var offline = false
            val fixture = Fixture(
                backgroundScope,
                capabilitiesReply = { presenceCapabilities(true) },
                features = { if (offline) throw HestiaFailure(HestiaFailureKind.Network) else Modern },
            )
            val token = credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))
            assertTrue(fixture.store.save(token))
            var fence: String? = null
            var cancelled = 0
            val presence = AlarmPresenceCoordinator(
                store = MemoryAlarmEnrollmentStore(),
                geofence = object : AlarmGeofenceMonitor {
                    override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean {
                        fence = requestId
                        return true
                    }
                    override fun clear() { fence = null }
                },
                scheduler = object : AlarmRefreshScheduler {
                    override fun ensure() = Unit
                    override fun cancel() { cancelled++ }
                    override fun deliverSoon() = Unit
                },
                locator = AlarmLocator { AlarmHome.of(10.0, 20.0) },
                reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Recorded },
                scope = backgroundScope,
                locationGranted = { true },
            )
            fixture.bindReady()
            presence.follow(fixture.controller, fixture.current)
            presence.onToggle(true, fineGranted = true, backgroundGranted = true)
            presence.setHomeHere()
            runCurrent()
            val watched = requireNotNull(fence)
            val before = cancelled
            val key = requireNotNull(fixture.store.coordinator.admission.get().key)

            val admission = fixture.controller.admission()

            if (queueOnly) {
                fixture.disk.refuse(DiskStep.List) { it.name == "hestia-device-revocations.v1" }
            } else {
                fixture.keys.locked = true
            }
            if (foundByARequest) {
                offline = true
                val refusal = runCatching { fixture.store.authorize(Origin, token.token) }.exceptionOrNull()
                assertEquals(HestiaFailureKind.Network, (refusal as HestiaFailure).kind)
                assertFalse(fixture.controller.hasPairedDevice())
                // Answers that share an admission agree, whatever another thread finds in between.
                assertTrue(fixture.controller.hasPairedDevice(admission))
                assertFalse(fixture.controller.credentialUnreadable(admission))
            }
            fixture.controller.refresh()
            presence.follow(fixture.controller, fixture.current)
            fixture.await { !it.isChecking }
            assertTrue(fixture.controller.credentialUnreadable())
            presence.follow(fixture.controller, fixture.current)
            assertEquals(watched, fence)
            assertEquals(before, cancelled)

            // A token given up counts as gone, whatever was unreadable before.
            fixture.store.coordinator.invalidate(key)
            assertFalse(foundByARequest && fixture.controller.credentialUnreadable())
        }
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
            fixture.disk.refuse(DiskStep.Write) { it.name.startsWith("record-") }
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
    fun aMintWhoseRevokeCannotBeStoredIsNotSentUntilItCanBe() = runTest {
        lateinit var fixture: Fixture
        fixture = Fixture(backgroundScope, exchange = {
            fixture.keys.locked = true
            exchangeReply()
        })
        fixture.bindReady()
        fixture.controller.pair()
        // The token exists at hestia, so its marker decides what is shown, not the storage that failed.
        fixture.await { it.problem == HestiaDevicePairingProblem.ExchangeUncertain && it.ui?.isBusy == false }
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
        assertTrue(fixture.scheduledRevocations > 0)
        assertNull((fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt.verifiedSlot)

        // The same process still holds the bearer, and the marker goes once hestia confirms.
        fixture.keys.locked = false
        assertTrue(fixture.drainRevocations())
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
        assertEquals(OneDevice, fixture.posts.last().bearerToken)
        assertEquals(HestiaPairingAttemptRead.Missing, fixture.attempts.read(Origin, Actor))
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
        pending.complete(Revoked)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.isBusy == false }

        assertEquals(refreshed.token, fixture.saved().token)
        assertEquals(listOf(RevokePath), fixture.posts.map { it.path })
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
    }

    @Test
    fun unpairKeepsTheRecordUntilTheServerAcknowledgesTheRevocation() = runTest {
        var revoked = false
        val fixture = Fixture(backgroundScope, revoke = {
            if (revoked) Revoked else HestiaResponse(403)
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

    @Test
    fun evidenceCooldownsFollowTheLoginAndTheDetachedCredential() = runTest {
        val required = listOf(ReceiptAdd, ReceiptView, "budget.receipts.edit")
        var revoked = false
        val fixture = Fixture(backgroundScope, receiptPermissions = required, revoke = {
            if (revoked) Revoked else HestiaResponse(403)
        })
        assertTrue(fixture.store.save(credential(Session, permissions = required)))
        fixture.bindReady()
        fixture.await { it.canReviewReceipts }
        val cooldown = fixture.controller.evidenceDetailCooldown
        val first = requireNotNull(fixture.controller.receiptInboxAccess())
        fixture.controller.refresh()
        fixture.await { it.canReviewReceipts }
        // A refresh keeps the login's session id; only a new binding changes it.
        assertEquals(first.sessionId, requireNotNull(fixture.controller.receiptInboxAccess()).sessionId)
        val key = HestiaReceiptInboxScope(first.credential, first.grants, first.sessionId).cooldownKey

        // An unpair the server refuses leaves the credential installed, and its cooldown with it.
        cooldown.record(null, key)
        fixture.controller.unpair()
        fixture.await { it.problem == HestiaDevicePairingProblem.RequestRejected }
        assertEquals(1, cooldown.entries())
        revoked = true
        fixture.controller.unpair()
        fixture.await { it.canPair }
        assertEquals(0, cooldown.entries())

        // Signing out and a new login each start without the old cooldowns.
        cooldown.record(null, key)
        fixture.controller.bind(null)
        assertEquals(0, cooldown.entries())
        assertTrue(fixture.store.save(credential(Session, permissions = required)))
        fixture.controller.bind(Session)
        fixture.await { it.canReviewReceipts }
        val firstLogin = requireNotNull(fixture.controller.receiptInboxAccess())
        cooldown.record(null, key)
        fixture.controller.bind(HestiaSession(Origin, Actor, "installer-relogin"))
        assertEquals(0, cooldown.entries())
        fixture.await { it.canReviewReceipts }
        assertTrue(firstLogin.sessionId != requireNotNull(fixture.controller.receiptInboxAccess()).sessionId)
    }

    @Test
    fun receiptReviewRequiresTheSameLiveAndIssuedGrants() = runTest {
        val required = listOf(ReceiptAdd, ReceiptView, "budget.receipts.edit")
        val fixture = Fixture(backgroundScope, receiptPermissions = required)
        assertTrue(fixture.store.save(credential(Session, permissions = required)))
        fixture.bindReady()
        assertTrue(fixture.current.canReviewReceipts)
        val original = requireNotNull(fixture.controller.receiptInboxAccess())
        assertEquals(OneDevice, original.credential.token)
        assertEquals(required.toSet(), original.grants)

        fixture.receiptPermissions = listOf(ReceiptAdd, ReceiptView)
        fixture.controller.refresh()
        assertNull(fixture.controller.receiptInboxAccess())
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertFalse(fixture.current.canReviewReceipts)
        assertNull(fixture.controller.receiptInboxAccess())

        fixture.receiptPermissions = required
        fixture.controller.refresh()
        fixture.await { it.canReviewReceipts }
        val refreshed = requireNotNull(fixture.controller.receiptInboxAccess())
        assertTrue(original.generation != refreshed.generation)
        fixture.controller.bind(null)
        assertNull(fixture.controller.receiptInboxAccess())
        assertTrue(fixture.posts.isEmpty())

        val narrowToken = Fixture(backgroundScope, receiptPermissions = required)
        assertTrue(narrowToken.store.save(credential(Session)))
        narrowToken.bindReady()
        assertFalse(narrowToken.current.canReviewReceipts)
        assertNull(narrowToken.controller.receiptInboxAccess())
    }

    @Test
    fun budgetOwnerWithoutReceiptsCanPairAndReadOnlyBudget() = runTest {
        val fixture = Fixture(
            backgroundScope,
            permitsReceipts = false,
            receiptPermissions = emptyList(),
            permitsBudget = true,
            features = {
                HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null}""")
            },
            exchange = { exchangeReply(permissions = listOf(BudgetView), scope = "device") },
        )
        fixture.bindReady()
        assertTrue(fixture.current.canPair)
        assertTrue(fixture.current.ui?.budgetOnly == true)
        fixture.controller.pair()
        fixture.await { it.canReadNativeBudget }
        val proof = requireNotNull(fixture.controller.nativeBudgetAccess())
        assertEquals(HestiaDeviceScope.Device, proof.credential.scope)
        assertEquals(setOf(BudgetView), proof.credential.issuedPermissions)
        assertNull(fixture.controller.receiptSubmissionAccess())
        assertNull(fixture.controller.receiptInboxAccess())
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })

        fixture.permitsBudget = false
        fixture.controller.refresh()
        fixture.await { !it.isChecking && it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertNull(fixture.controller.nativeBudgetAccess())
        assertFalse(fixture.current.canReadNativeBudget)
        assertNull(fixture.controller.nativeBudgetAccess())
        fixture.controller.unpair()
        fixture.await { it.ui == null }
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
    }

    @Test
    fun aTokenNobodyInstalledCostsHestiaAtMostEightRequestsWhoeverSendsThem() = runTest {
        for (pairing in listOf(true, false)) {
            lateinit var fixture: Fixture
            fixture = Fixture(
                backgroundScope,
                exchange = {
                    // Occupied meanwhile: the new token is neither installed nor wanted.
                    fixture.store.save(credential(Session, token = "device-synthetic-other"))
                    exchangeReply(token = "device-synthetic-fresh")
                },
                revoke = { HestiaResponse(404) },
            )
            // Every sender works without WorkManager.
            fixture.failSchedule = true
            if (!pairing) assertTrue(fixture.store.save(credential(Session)))
            fixture.bindReady()
            if (pairing) {
                fixture.controller.pair()
                fixture.await { it.ui?.isBusy == false && fixture.posts.any { post -> post.path == RevokePath } }
            } else {
                assertFalse(fixture.controller.rotatePresence())
            }
            repeat(4) { fixture.drainRevocations() }
            repeat(8) { fixture.drainRevocations(fixture.restartStore()) }
            val revokes = fixture.posts.filter { it.path == RevokePath }
            assertEquals(List(8) { "device-synthetic-fresh" }, revokes.map { it.bearerToken })
            assertEquals("device-synthetic-other", fixture.saved().token)
        }
    }

    @Test
    fun aFailedEnqueueIsTriedAgainWithoutTheAppComingBack() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.failSchedule = true
        assertFalse(fixture.controller.queueSignOutRevocation())
        fixture.failSchedule = false
        realTimeout { while (fixture.scheduledRevocations == 0) kotlinx.coroutines.delay(20) }
        assertTrue(fixture.posts.isEmpty())
    }

    @Test
    fun aTokenRetiredElsewhereIsRefusedByEveryCachedAccess() = runTest {
        val permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission)
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        assertTrue(fixture.store.save(credential(Session, permissions = permissions)))
        fixture.bindReady()
        assertTrue(fixture.controller.hasPairedDevice())
        assertTrue(fixture.controller.presenceCredential() != null)
        assertTrue(fixture.controller.receiptSubmissionAccess() != null)

        // Through another instance, as the worker or a sign-out would.
        assertTrue(fixture.reopenStore().queueRevocation(fixture.saved()))
        assertFalse(fixture.controller.hasPairedDevice())
        assertNull(fixture.controller.presenceCredential())
        assertNull(fixture.controller.receiptSubmissionAccess())
        assertNull(storedPresenceCredential(fixture.store.readInstalled()))
    }

    @Test
    fun aTokenWhoseRecordCorruptsDuringARefreshIsStillRevokedAtSignOut() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.bindReady()
        val record = fixture.credentialFile().apply { writeBytes(ByteArray(10)) }
        // This refresh takes the unreadable token out of use.
        fixture.controller.refresh()
        fixture.await { !it.isChecking && it.problem == HestiaDevicePairingProblem.Storage }
        assertFalse(fixture.controller.hasPairedDevice())

        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertFalse(record.exists())
    }

    @Test
    fun signOutQueuesBothTheHeldTokenAndTheOneInstalledSince() = runTest {
        val permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission)
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = permissions)))
        fixture.bindReady()
        fixture.controller.bind(null)
        assertTrue(fixture.store.save(credential(Session, token = "device-synthetic-later", permissions = permissions)))
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(
            setOf(OneDevice, "device-synthetic-later"),
            fixture.restartStore().readRevocations().credentials.map { it.token }.toSet(),
        )
    }

    @Test
    fun anUnpairWhoseRecordCannotBeRemovedRetiresTheTokenWithoutAskingHestiaAgain() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        val record = fixture.credentialFile()
        fixture.disk.refuse(DiskStep.Remove) { it.name == "active-ref" }
        fixture.controller.unpair()
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage && it.ui?.isBusy == false }
        assertFalse(fixture.controller.hasPairedDevice())
        assertTrue(record.exists())
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())

        fixture.disk.heal()
        assertTrue(fixture.drainRevocations(fixture.restartStore()))
        assertFalse(record.exists())
        assertEquals(listOf(RevokePath), fixture.posts.map { it.path })
    }

    @Test
    fun aReplacementWhoseInstallIsUnconfirmedIsFoundAgainInsteadOfBeingRevoked() = runTest {
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { freshReply(listOf(ReceiptAdd, HestiaPresenceReportPermission)) },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        fixture.disk.once(DiskFault.Unconfirmed, DiskStep.Write) { it.name == "active-ref" }
        assertEquals(AlarmEnrollOutcome.Installed, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertEquals("device-synthetic-fresh", fixture.saved().token)
        assertTrue(fixture.drainRevocations())
        assertEquals(listOf(OneDevice), fixture.posts.filter { it.path == RevokePath }.map { it.bearerToken })
    }

    @Test
    fun aMintWhoseMarkerWasLostMeanwhileIsStillRevoked() = runTest {
        lateinit var fixture: Fixture
        fixture = Fixture(backgroundScope, exchange = {
            fixture.markerFiles().forEach { assertTrue(it.delete()) }
            exchangeReply()
        })
        fixture.bindReady()
        fixture.controller.pair()
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage && it.ui?.isBusy == false }
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })
        assertEquals(OneDevice, fixture.posts.last().bearerToken)
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
    }

    @Test
    fun withoutWorkManagerTheAppSendsTheRevokesItOwesWhenThePersonReturns() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        fixture.failSchedule = true
        fixture.controller.retryPendingRevokes()
        realTimeout { fixture.revoked.await() }
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
        assertEquals(0, fixture.scheduledRevocations)
    }

    @Test
    fun aReplacementThatCannotBeJournalledIsNeverRequested() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        fixture.disk.refuse(DiskStep.Write) { it.extension == "retire" }
        assertEquals(AlarmEnrollOutcome.NotStarted, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertTrue(fixture.posts.isEmpty())
        assertEquals(OneDevice, fixture.saved().token)
    }

    @Test
    fun aReplacementInTheSameSlotRevokesNothing() = runTest {
        val permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission)
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { exchangeReply(token = "device-synthetic-fresh", permissions = permissions) },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        assertEquals(AlarmEnrollOutcome.Installed, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertTrue(fixture.drainRevocations())
        // Hestia retired the old token itself, and a revoke by slot would hit the new one.
        assertEquals(listOf(ExchangePath), fixture.posts.map { it.path })
        assertTrue(fixture.journalFiles().isEmpty())
        assertEquals("device-synthetic-fresh", fixture.saved().token)
    }

    @Test
    fun aReplacementBeyondTheAdmittedGrantsIsRevokedAndTheOldTokenStays() = runTest {
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = { freshReply(listOf(ReceiptAdd, HestiaPresenceReportPermission, ReceiptView)) },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        assertEquals(AlarmEnrollOutcome.Refused, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertTrue(fixture.drainRevocations())
        assertEquals(listOf("device-synthetic-fresh"), fixture.posts.filter { it.path == RevokePath }.map { it.bearerToken })
        assertEquals(OneDevice, fixture.saved().token)
    }

    @Test
    fun onlyADecodedGrantListWithoutAlarmViewCountsAsALostAlarm() = runTest {
        var grants = """["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"]"""
        var featuresStatus = 200
        var capabilitiesStatus = 200
        val fixture = Fixture(
            backgroundScope,
            features = { if (featuresStatus == 200) Modern else HestiaResponse(featuresStatus) },
            capabilitiesReply = {
                HestiaResponse(capabilitiesStatus, """{"user":"$Actor","installation_permissions":$grants,
                  "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
            },
        )
        fixture.bindReady()
        assertTrue(fixture.current.canViewAlarm)
        suspend fun recheck(): HestiaDevicePairingState {
            fixture.controller.refresh()
            return fixture.await { !it.isChecking }
        }
        for (status in listOf(401, 403, 500, 503)) {
            featuresStatus = status
            assertFalse("$status", recheck().alarmViewLost)
            featuresStatus = 200
            capabilitiesStatus = status
            assertFalse("$status", recheck().alarmViewLost)
            capabilitiesStatus = 200
        }
        for (unclear in listOf("\"nope\"", "[1]", "null", """["$HestiaAlarmViewPermission"]""")) {
            grants = unclear
            assertFalse(unclear, recheck().alarmViewLost)
        }
        grants = """["$HestiaAlarmManagePermission"]"""
        val lost = recheck()
        assertTrue(lost.alarmViewLost)
        assertTrue(lost.alarmKnown)
    }

    @Test
    fun aPairedPhoneKeepsItsCredentialWhileDeviceExchangeIsGone() = runTest {
        var features = Modern
        val fixture = Fixture(backgroundScope, features = { features })
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        assertTrue(fixture.current.canSubmitReceipt)

        features = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"]}""")
        fixture.controller.refresh()
        fixture.await { !it.isChecking }
        assertFalse(fixture.current.canSubmitReceipt)
        assertFalse(fixture.current.canPair)
        assertTrue(fixture.current.requiresUpdate)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
        assertFalse(fixture.current.ui!!.canPairAgain)
        assertEquals(R.string.hestia_pairing_update_required, fixture.current.displayMessage())
        assertEquals(OneDevice, fixture.saved().token)
        assertTrue(fixture.pendingFiles().none())

        features = Modern
        fixture.controller.refresh()
        fixture.await { !it.isChecking }
        assertTrue(fixture.current.canSubmitReceipt)
        assertFalse(fixture.current.requiresUpdate)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
        assertTrue(fixture.current.ui!!.canPairAgain)
        assertNull(fixture.current.displayMessage())
        assertTrue(fixture.posts.isEmpty())
    }

    @Test
    fun aPairedPhoneWithoutDeviceExchangeExplainsUpdateBlocksUnpairAndKeepsToken() = runTest {
        val hestiaOrigin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val session = HestiaSession(hestiaOrigin, Actor, "installer-synthetic")
        var features = Modern
        var unpairingCalled = 0
        val fixture = Fixture(
            backgroundScope,
            features = { features },
            capabilitiesReply = {
                HestiaResponse(200, """{"user":"$Actor","installation_permissions":["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"],
                  "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
            },
            revoke = { HestiaResponse(404) },
        )
        fixture.controller.onUnpairing = { unpairingCalled++; true }
        assertTrue(fixture.store.save(credential(session)))
        fixture.controller.bind(session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertTrue(fixture.current.canSubmitReceipt)
        assertTrue(fixture.current.canViewAlarm)

        features = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"]}""")
        fixture.controller.refresh()
        fixture.await { !it.isChecking }
        assertTrue(fixture.current.requiresUpdate)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
        assertFalse(fixture.current.ui!!.canPairAgain)
        assertEquals(R.string.hestia_pairing_update_required, fixture.current.displayMessage())
        assertFalse(fixture.current.canPair)
        assertFalse(fixture.current.canSubmitReceipt)
        assertTrue(fixture.current.canViewAlarm)

        fixture.controller.unpair()
        runCurrent()
        assertEquals(0, unpairingCalled)
        assertTrue(fixture.posts.isEmpty())
        assertTrue(fixture.current.requiresUpdate)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
        assertEquals(R.string.hestia_pairing_update_required, fixture.current.displayMessage())
        assertNull(fixture.current.problem)
        assertEquals(OneDevice, fixture.saved(hestiaOrigin).token)
        assertTrue(fixture.pendingFiles().none())

        features = Modern
        fixture.controller.refresh()
        fixture.await { !it.isChecking }
        assertFalse(fixture.current.requiresUpdate)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)
        assertTrue(fixture.current.ui!!.canPairAgain)
        assertNull(fixture.current.displayMessage())
        assertTrue(fixture.current.canSubmitReceipt)
        assertTrue(fixture.posts.isEmpty())
    }

    @Test
    fun aQuietAlarmCheckAppliesOnlyAResolvedAnswer() = runTest {
        var grants = """["$HestiaAlarmViewPermission","alarm.control","$HestiaAlarmManagePermission"]"""
        var featuresReply: () -> HestiaResponse = { Modern }
        var capabilitiesStatus = 200
        val fixture = Fixture(
            backgroundScope,
            features = { featuresReply() },
            capabilitiesReply = {
                HestiaResponse(capabilitiesStatus, """{"user":"$Actor","installation_permissions":$grants,
                  "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
            },
        )
        fixture.bindReady()
        val open = fixture.current
        assertTrue(open.canViewAlarm && open.canControlAlarm)

        for (status in listOf(401, 403, 404, 500, 503)) {
            featuresReply = { HestiaResponse(status) }
            fixture.controller.verifyAlarm()
            assertEquals("features $status", open, fixture.current)
            featuresReply = { Modern }
            capabilitiesStatus = status
            fixture.controller.verifyAlarm()
            assertEquals("capabilities $status", open, fixture.current)
            capabilitiesStatus = 200
        }
        featuresReply = { throw HestiaFailure(HestiaFailureKind.Network) }
        fixture.controller.verifyAlarm()
        assertEquals(open, fixture.current)
        featuresReply = { Modern }
        val granted = grants
        for (unclear in listOf("\"nope\"", "[1]", "null")) {
            grants = unclear
            fixture.controller.verifyAlarm()
            assertEquals(unclear, open, fixture.current)
        }

        // Control can go and come back while the alarm stays open.
        grants = """["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"]"""
        fixture.controller.verifyAlarm()
        assertFalse(fixture.current.canControlAlarm)
        grants = granted
        fixture.controller.verifyAlarm()
        assertEquals(open, fixture.current)

        // Losing control leaves the rest, and a change of the pairing doesn't bring the old answer back.
        grants = """["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"]"""
        fixture.controller.verifyAlarm()
        assertEquals(open.copy(canControlAlarm = false), fixture.current)
        fixture.controller.pair()
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.ui.isBusy }
        assertTrue(fixture.current.canViewAlarm)
        assertFalse(fixture.current.canControlAlarm)

        grants = """["$HestiaAlarmManagePermission"]"""
        fixture.controller.verifyAlarm()
        assertFalse(fixture.current.canViewAlarm)
        assertTrue(fixture.current.alarmViewLost)
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)

        // A full check replaces the quiet answer.
        grants = granted
        fixture.controller.refresh()
        fixture.await { !it.isChecking }
        assertTrue(fixture.current.canControlAlarm)
    }

    @Test
    fun aQuietAlarmCheckKeepsTheKnownVersionAndSkipsTheBudgetContract() = runTest {
        val flags = """"budget_delegated_read":false,"receipt_device_evidence":false,"budget_native_edit":false,
            "receipt_device_group_detail":false,"receipt_device_transaction_search":false"""
        val known = """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null,$flags}"""
        var features = known
        var grants = """["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"]"""
        val fixture = Fixture(
            backgroundScope,
            features = { HestiaResponse(200, features) },
            capabilitiesReply = {
                HestiaResponse(200, """{"user":"$Actor","installation_permissions":$grants,
                  "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
            },
        )
        fixture.bindReady()
        val open = fixture.current
        assertTrue(open.supportsAlarm0103)

        val before = fixture.requests.size
        fixture.controller.verifyAlarm()
        assertEquals(listOf(FeaturesPath, CapabilitiesPath), fixture.requests.drop(before).map { it.path })
        assertEquals(open, fixture.current)

        // Flags that cannot be read don't take "Acknowledge all" away.
        features = known.replace(""""budget_delegated_read":false""", """"budget_delegated_read":"invalid"""")
        fixture.controller.verifyAlarm()
        assertEquals(open, fixture.current)

        // A permission that is gone still counts.
        grants = """["$HestiaAlarmManagePermission"]"""
        fixture.controller.verifyAlarm()
        assertFalse(fixture.current.canViewAlarm)
        assertTrue(fixture.current.alarmViewLost)
    }

    @Test
    fun aQuietAlarmCheckYieldsToAFullCheckAndToARefusal() = runTest {
        val held = CompletableDeferred<Unit>()
        var hold = false
        var grants = """["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"]"""
        val fixture = Fixture(
            backgroundScope,
            features = {
                if (hold) held.await()
                Modern
            },
            capabilitiesReply = {
                HestiaResponse(200, """{"user":"$Actor","installation_permissions":$grants,
                  "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
            },
        )
        fixture.controller.verifyAlarm()
        assertTrue(fixture.requests.isEmpty())
        fixture.bindReady()

        // Only one at a time, and a refusal meanwhile makes its answer too old to use.
        hold = true
        val quiet = launch { fixture.controller.verifyAlarm() }
        runCurrent()
        val sent = fixture.requests.size
        fixture.controller.verifyAlarm()
        assertEquals(sent, fixture.requests.size)
        fixture.controller.onAlarmRefused()
        grants = "[]"
        hold = false
        held.complete(Unit)
        quiet.join()
        assertTrue(fixture.current.canViewAlarm)

        // After a refusal the full check decides.
        val before = fixture.requests.size
        fixture.controller.verifyAlarm()
        assertEquals(before, fixture.requests.size)
        fixture.controller.recheckAlarm()
        fixture.await { !it.isChecking && it.alarmViewLost }
        assertFalse(fixture.current.canViewAlarm)
    }

    @Test
    fun aQuietAlarmCheckNeverReplacesTheAnswerOfAFullCheck() = runTest {
        val viewOnly = """["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"]"""
        val control = """["$HestiaAlarmViewPermission","alarm.control","$HestiaAlarmManagePermission"]"""
        var gate: CompletableDeferred<Unit>? = null
        var grants = viewOnly
        val fixture = Fixture(
            backgroundScope,
            features = {
                // Only the first request waits.
                val held = gate
                gate = null
                held?.await()
                Modern
            },
            capabilitiesReply = {
                HestiaResponse(200, """{"user":"$Actor","installation_permissions":$grants,
                  "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""")
            },
        )
        fixture.bindReady()

        // A full check starts and ends while the quiet one waits. The late answer would close the alarm.
        val quietReply = CompletableDeferred<Unit>()
        gate = quietReply
        val quiet = launch { fixture.controller.verifyAlarm() }
        runCurrent()
        grants = control
        fixture.controller.refresh()
        fixture.await { !it.isChecking && it.canControlAlarm }
        val full = fixture.current
        grants = "[]"
        quietReply.complete(Unit)
        quiet.join()
        assertEquals(full, fixture.current)

        // While a full check runs, the quiet one asks nothing.
        val fullReply = CompletableDeferred<Unit>()
        gate = fullReply
        grants = viewOnly
        fixture.controller.refresh()
        runCurrent()
        val sent = fixture.requests.size
        fixture.controller.verifyAlarm()
        assertEquals(sent, fixture.requests.size)
        fullReply.complete(Unit)
        fixture.await { !it.isChecking && !it.canControlAlarm }
        assertTrue(fixture.current.canViewAlarm)
    }

    @Test
    fun aQuietAlarmCheckReports401OnlyForTheBoundSession() = runTest {
        var featuresStatus = 200
        var capabilitiesStatus = 200
        var userField = "\"$Actor\""
        var holdCapabilities: CompletableDeferred<Unit>? = null
        val fixture = Fixture(
            backgroundScope,
            features = { if (featuresStatus == 200) Modern else HestiaResponse(featuresStatus) },
            capabilitiesReply = {
                val status = capabilitiesStatus
                val actor = userField
                val held = holdCapabilities
                holdCapabilities = null
                held?.await()
                HestiaResponse(
                    status,
                    """{"user":$actor,"installation_permissions":["$HestiaAlarmViewPermission","$HestiaAlarmManagePermission"],
                      "own_budget":{"permissions":["$ReceiptAdd"],"can_use_receipts":true,"can_view":false},"delegated_receipts":null}""",
                )
            },
        )
        fixture.bindReady()
        val open = fixture.current

        // An unauthenticated 401 on /api/auth/features is not a refused session.
        featuresStatus = 401
        assertEquals(HestiaAlarmVerification.Checked, fixture.controller.verifyAlarm())
        assertEquals(open, fixture.current)
        featuresStatus = 200

        // 403 and 503 leave the session and state alone.
        for (status in listOf(403, 503)) {
            capabilitiesStatus = status
            assertEquals(HestiaAlarmVerification.Checked, fixture.controller.verifyAlarm())
            assertEquals(open, fixture.current)
        }

        // 401 on /api/me/capabilities reports unauthorized without turning off alarm state.
        capabilitiesStatus = 401
        assertEquals(HestiaAlarmVerification.Unauthorized, fixture.controller.verifyAlarm())
        assertEquals(open, fixture.current)

        // A 200 capability reply with a different or null user is an unclear check, never an expired login.
        capabilitiesStatus = 200
        for (strangeUser in listOf("\"someone-else\"", "null")) {
            userField = strangeUser
            assertEquals(HestiaAlarmVerification.Checked, fixture.controller.verifyAlarm())
            assertEquals(open, fixture.current)
        }
        userField = "\"$Actor\""

        // A 401 that finishes after a newer login bound never reports unauthorized.
        val late = CompletableDeferred<Unit>()
        holdCapabilities = late
        capabilitiesStatus = 401
        var outcome: HestiaAlarmVerification? = null
        val quiet = launch { outcome = fixture.controller.verifyAlarm() }
        runCurrent()

        capabilitiesStatus = 200
        val newer = HestiaSession(Origin, Actor, "installer-synthetic-newer")
        fixture.controller.bind(newer)
        fixture.await { !it.isChecking && it.canViewAlarm }
        late.complete(Unit)
        quiet.join()
        assertEquals(HestiaAlarmVerification.Checked, outcome)
        assertEquals(newer, fixture.controller.boundSession())
        assertTrue(fixture.current.canViewAlarm)
    }

    @Test
    fun anUnansweredReplacementOffersPairAgainWithoutResetAndReplacesInPlace() = runTest {
        var failNext = true
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = {
                if (failNext) {
                    failNext = false
                    throw HestiaFailure(HestiaFailureKind.Network)
                }
                exchangeReply(
                    token = "device-synthetic-replaced",
                    permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission),
                )
            },
        )
        fixture.intent = true
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.bindReady()
        assertEquals(HestiaDevicePairingStatus.Paired, fixture.current.ui?.status)

        assertTrue(fixture.controller.pair())
        fixture.await { it.ui?.isBusy == false && it.ui.attemptEnded == 1L }
        assertEquals(HestiaDevicePairingStatus.PairAgain, fixture.current.ui?.status)
        assertNull(fixture.current.problem)
        assertEquals(R.string.hestia_network_unavailable, fixture.current.ui?.message)
        assertTrue(fixture.current.canPair)
        assertFalse(fixture.current.canResetAttempt)

        assertTrue(fixture.controller.pair())
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.pairSucceeded == 1L }
        val expected = Json.parseToJsonElement(
            """{"device_name":"Vesta Android","prior_token":"$OneDevice","presence_opt_in":true}""",
        )
        assertEquals(listOf(expected, expected), fixture.posts.filter { it.path == ExchangePath }.map { Json.parseToJsonElement(it.body!!) })
        assertEquals("device-synthetic-replaced", fixture.saved().token)
    }

    @Test
    fun aRemovedPhoneStaysOutOfPresenceIfFreshPairAfterPriorInvalidFails() = runTest {
        var step = 0
        val fixture = Fixture(
            backgroundScope,
            capabilitiesReply = { presenceCapabilities(true) },
            exchange = {
                step++
                when (step) {
                    1 -> HestiaResponse(409, """{"error":{"code":"device_token_prior_invalid"}}""")
                    2 -> HestiaResponse(409, """{"error":{"code":"device_token_limit_reached"}}""")
                    else -> exchangeReply(token = "device-synthetic-after-retry", permissions = listOf(ReceiptAdd))
                }
            },
        )
        fixture.intent = true
        fixture.controller.presenceRemoved = { true }
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.bindReady()

        assertTrue(fixture.controller.pair())
        fixture.await { it.ui?.isBusy == false && it.ui.attemptEnded == 1L }
        assertTrue(fixture.current.canPair)

        assertTrue(fixture.controller.pair())
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui.pairSucceeded == 1L }
        val lastExchange = fixture.posts.last { it.path == ExchangePath }
        assertEquals(
            Json.parseToJsonElement("""{"device_name":"Vesta Android"}"""),
            Json.parseToJsonElement(lastExchange.body!!),
        )
    }

    @Test
    fun anUnpairWhoseLocalRemovalFailsStillStopsAlarmPush() = runTest {
        var stopPushCalls = 0
        var unpairedCalls = 0
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        fixture.controller.onUnpairStopPush = { stopPushCalls++ }
        fixture.controller.onUnpaired = { unpairedCalls++ }
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.bindReady()

        fixture.disk.refuse(DiskStep.Remove) { it.name == "active-ref" }
        fixture.controller.unpair()
        fixture.await { it.ui?.isBusy == false && it.problem == HestiaDevicePairingProblem.Storage }
        assertEquals(1, stopPushCalls)
        assertEquals(0, unpairedCalls)
    }

    private inner class Fixture(
        scope: CoroutineScope,
        var permitsReceipts: Boolean = true,
        var receiptPermissions: List<String> = listOf(ReceiptAdd),
        var permitsBudget: Boolean = false,
        var delegatedReceipts: List<String> = emptyList(),
        var capabilitiesReply: (suspend () -> HestiaResponse)? = null,
        features: suspend (HestiaRequest) -> HestiaResponse = { Modern },
        exchange: suspend (HestiaRequest) -> HestiaResponse = { exchangeReply() },
        revoke: suspend (HestiaRequest) -> HestiaResponse = { Revoked },
    ) {
        val keys = Keys()
        private val storage = folder.newFolder()
        val disk = FaultyDisk()

        /** Runs once, after the next read by account has let go of the vault and before its caller sees the result. */
        var afterRead: (suspend () -> Unit)? = null
        val store: HestiaDeviceCredentialStore = object : HestiaDeviceCredentialStore(storage, keys, disk) {
            override suspend fun readWithAdmission(origin: HestiaOrigin, actor: String): AdmittedRead {
                val result = super.readWithAdmission(origin, actor)
                afterRead?.let {
                    afterRead = null
                    it()
                }
                return result
            }
        }
        val attempts = FileHestiaDevicePairingAttemptStore(storage)
        val requests = mutableListOf<HestiaRequest>()
        val revoked = CompletableDeferred<Unit>()
        val posts: List<HestiaRequest> get() = requests.filter { it.method == "POST" }
        private val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
                requests += request
                when (request.path) {
                    FeaturesPath -> features(request)
                    CapabilitiesPath -> capabilitiesReply?.invoke()
                        ?: capabilities(permitsReceipts, receiptPermissions, permitsBudget, delegatedReceipts)
                    ExchangePath -> exchange(request)
                    RevokePath -> revoke(request).also { revoked.complete(Unit) }
                    else -> error("Unexpected request")
                }
        })
        var scheduledRevocations = 0
        var failSchedule = false

        /** Another instance in the same process, as the worker has. */
        fun reopenStore() = HestiaDeviceCredentialStore(storage, keys, disk)

        /** The store of the next process, which finds only what is on disk. */
        fun restartStore() = HestiaDeviceCredentialStore(storage, keys, disk, HestiaDeviceRevocationCoordinator())

        fun pendingFiles() = storage.walkTopDown().filter { it.extension == "revoke" }

        fun revocationDirectory() = java.io.File(storage, "hestia-device-revocations.v1")

        fun journalFiles() = storage.walkTopDown().filter { it.extension == "retire" }.toList()

        fun credentialFile() = installedRecord(storage)

        fun markerFiles() = storage.listFiles().orEmpty()
            .filter { it.name.startsWith("hestia-device-pairing-v1-") && it.extension != "lock" }

        suspend fun drainRevocations(vault: HestiaDeviceCredentialStore = store): Boolean =
            vault.coordinator.drain(vault, api).settled

        val controller = newController(scope)
        val current: HestiaDevicePairingState get() = controller.state.value

        fun newController(
            scope: CoroutineScope,
            attemptStore: HestiaDevicePairingAttemptStore = FileHestiaDevicePairingAttemptStore(storage),
        ) = HestiaDevicePairingController(
            scope, store, attemptStore, api,
            presenceIntent = { intentSource() },
            presenceReady = { readySource() },
            scheduleRevocations = {
                if (failSchedule) error("Synthetic enqueue failure")
                scheduledRevocations++
            },
        )

        var intent = false
        var ready: Boolean? = null
        var readySource: () -> Boolean = { ready ?: intentSource() }
        var intentSource: () -> Boolean = { intent }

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
        @Volatile var onCreate: (() -> Unit)? = null
        private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun current(): SecretKey? = key.takeUnless { locked }
        override fun getOrCreate(): SecretKey {
            onCreate?.invoke()
            return current() ?: throw KeyStoreException("Synthetic unavailable key")
        }
    }

    private companion object {
        const val Actor = "fixture-user"
        const val OneDevice = "device-synthetic"
        const val ReceiptAdd = "budget.receipts.add"
        const val ReceiptView = "budget.receipts.view"
        const val BudgetView = "budget.view"
        const val FeaturesPath = "/api/auth/features"
        const val CapabilitiesPath = "/api/me/capabilities"
        const val ExchangePath = "/api/auth/device-token"
        const val RevokePath = "/api/budget/receipts/device-token/revoke"
        val Origin = requireNotNull(HestiaOrigin.parse("https://home.example.test"))
        val OtherOrigin = requireNotNull(HestiaOrigin.parse("https://other.example.test"))
        val Session = HestiaSession(Origin, Actor, "installer-synthetic")
        val Modern = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"]}""")
        val Revoked = HestiaResponse(200, """{"ok":true}""")

        fun capabilities(
            receipts: Boolean,
            permissions: List<String>,
            budget: Boolean = false,
            delegated: List<String> = emptyList(),
        ): HestiaResponse {
            val delegatedReceipts = if (delegated.isEmpty()) "null" else
                "{\"can_use\":true,\"permissions\":${delegated.toJsonArray()}}"
            return HestiaResponse(200, """
                {"user":"$Actor","own_budget":{"permissions":${(if (budget) permissions + BudgetView else permissions).toJsonArray()},
                  "can_use_receipts":$receipts,"can_view":$budget},"delegated_receipts":$delegatedReceipts}
            """.trimIndent())
        }

        fun exchangeReply(
            token: String = OneDevice,
            permissions: List<String> = listOf(ReceiptAdd),
            scope: String = "receipts",
        ) = HestiaResponse(200, """
            {"scope":"$scope","token":"$token","token_id":"fixture-slot","actor":"$Actor","owner":"$Actor",
              "owner_key":"${"a".repeat(43)}","expires_at":"2035-01-02T03:04:05Z",
              "issued_permissions":${permissions.toJsonArray()}}
        """.trimIndent())

        fun credential(
            session: HestiaSession,
            token: String = OneDevice,
            permissions: List<String> = listOf(ReceiptAdd),
            slot: String = "fixture-slot",
        ): HestiaDeviceCredential {
            val body = exchangeReply(token, permissions).body.replace("fixture-slot", slot)
            val reply = Json.parseToJsonElement(body) as JsonObject
            return requireNotNull(HestiaDeviceCredential.fromExchange(session, reply))
        }

        /** A bounded wait in wall-clock time: pairing touches real I/O dispatchers that virtual time skips past. */
        suspend fun <T> realTimeout(block: suspend () -> T): T =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5.seconds) { block() }
            }

        fun presenceCapabilities(presence: Boolean) = HestiaResponse(200, """
            {"user":"$Actor","installation_permissions":${(if (presence) listOf(HestiaPresenceReportPermission) else emptyList()).toJsonArray()},
              "own_budget":{"permissions":${listOf(ReceiptAdd).toJsonArray()},"can_use_receipts":true,"can_view":false},
              "delegated_receipts":null}
        """.trimIndent())

        fun List<String>.toJsonArray() = joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
    }
}
