package ie.klatt.vesta

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
        assertEquals(listOf(FeaturesPath), legacy.requests.map { it.path })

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
        var checks = 0
        val gates = mutableMapOf<Int, CompletableDeferred<HestiaResponse>>()
        // As Main.immediate: cancelling a check runs its completion before cancel returns.
        val fixture = Fixture(backgroundScope + UnconfinedTestDispatcher(testScheduler), features = {
            checks++
            gates[checks]?.await() ?: Modern
        })
        fixture.bindReady()
        assertEquals(1, checks)
        for (check in 2..4) gates[check] = CompletableDeferred()
        fixture.controller.refresh()
        fixture.controller.onAlarmRefused()
        fixture.controller.recheckAlarm()
        assertEquals(2, checks)

        fixture.controller.refresh()
        runCurrent()
        assertEquals(3, checks)
        // Answers of the replaced check, and of one that must not have started, would say that an update is needed.
        gates.getValue(2).complete(HestiaResponse(404))
        gates.getValue(4).complete(HestiaResponse(404))
        runCurrent()
        assertTrue(fixture.current.isChecking)
        gates.getValue(3).complete(Modern)
        fixture.await { !it.isChecking }
        runCurrent()
        assertFalse(fixture.current.requiresUpdate)
        assertEquals(HestiaDevicePairingStatus.NotPaired, fixture.current.ui?.status)
        assertEquals(3, checks)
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
            assertTrue(fixture.posts.isEmpty())
            assertEquals(OneDevice, fixture.saved().token)

            fixture.controller.pair()
            runCurrent()
            assertTrue(fixture.posts.isEmpty())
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
            fixture.controller.onSignedOut = { signedOut++ }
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
        fun sync() = presence.onAccess(
            fixture.current.canReportPresence,
            fixture.controller.presenceCredential(),
            fixture.controller.hasPairedDevice(),
            grantKnown = fixture.current.presenceKnown,
        )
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
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui?.isBusy == false }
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
        val fresh = credential(Session, token = "device-synthetic-fresh")
        // Died after the swap: the journal queues the old token.
        assertTrue(fixture.store.save(old))
        assertTrue(fixture.store.journalRetirement(old))
        assertTrue(fixture.store.save(fresh))
        assertTrue(fixture.store.readRevocations().credentials.isEmpty())
        fixture.store.settleRetirements()
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertTrue(fixture.journalFiles().isEmpty())
        assertTrue(fixture.store.dropRevocation(old))

        // Died before it: the old token is still in use and stays.
        assertTrue(fixture.store.save(old))
        assertTrue(fixture.store.journalRetirement(old))
        fixture.store.settleRetirements()
        assertTrue(fixture.store.readRevocations().credentials.isEmpty())
        assertTrue(fixture.journalFiles().isEmpty())
        assertEquals(OneDevice, fixture.saved().token)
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
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui?.isBusy == false }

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
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui?.isBusy == false }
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
        assertTrue(record.exists())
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
        fixture.credentialFile().writeBytes(ByteArray(10))

        fixture.controller.beginSignOut()
        fixture.controller.bind(null)
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertFalse(fixture.credentialFile().exists())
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
    fun aVaultReadFailureBeforeASession401DoesNotLoseTheChangeServerFallback() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }

        fixture.keys.locked = true
        fixture.controller.refresh()
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage && !it.isChecking }
        fixture.controller.bind(null)
        fixture.credentialFile().writeBytes(ByteArray(10))
        fixture.keys.locked = false

        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
    }

    @Test
    fun aReloginAfterASession401KeepsTheChangeServerFallbackIfTheRecordIsCorrupt() = runTest {
        val fixture = Fixture(backgroundScope)
        assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        fixture.controller.bind(Session)
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired }

        assertTrue(fixture.controller.bind(null))
        fixture.credentialFile().writeBytes(ByteArray(10))
        assertTrue(fixture.controller.bind(HestiaSession(Origin, Actor, "installer-relogin")))
        fixture.await { it.problem == HestiaDevicePairingProblem.Storage && !it.isChecking }

        fixture.controller.beginSignOut()
        assertTrue(fixture.controller.queueSignOutRevocation())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
    }

    @Test
    fun aDifferentAccountQueuesThePreviousPresenceTokenIfTheRecordIsCorrupt() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        fixture.failSchedule = true
        fixture.switchAccountWithCorruptInstalledCredential()
        assertEquals(HestiaDevicePairingProblem.Storage, fixture.await { !it.isChecking }.problem)

        val reopened = fixture.reopenStore()
        val queued = reopened.readRevocations().credentials.single()
        assertEquals(OneDevice, queued.token)
        assertEquals(Origin, queued.origin)
        assertEquals(HestiaDeviceCredentialRead.Corrupt, reopened.readInstalled())
        assertTrue(fixture.posts.isEmpty())

        fixture.failSchedule = false
        fixture.controller.refresh()
        fixture.await { !it.isChecking }
        assertTrue(fixture.current.canPair)
        assertEquals(HestiaDeviceCredentialRead.Missing, reopened.readInstalled())
        assertEquals(1, fixture.scheduledRevocations)
        assertTrue(fixture.drainRevocations(reopened))
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
        assertEquals(Origin, fixture.posts.single().origin)
        assertTrue(reopened.readRevocations().credentials.isEmpty())
    }

    @Test
    fun aCorruptCredentialIsDiscardedOnRefreshAfterSchedulingSucceeded() = runTest {
        val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
        val installed = fixture.credentialFile().toPath()
        val saved = installed.resolveSibling("saved-installed")
        fixture.onSchedule = {
            Files.move(installed, saved)
            Files.createDirectory(installed)
        }
        fixture.switchAccountWithCorruptInstalledCredential()
        assertEquals(HestiaDevicePairingProblem.Storage, fixture.await { !it.isChecking }.problem)
        assertEquals(1, fixture.scheduledRevocations)
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })

        Files.delete(installed)
        Files.move(saved, installed)
        fixture.onSchedule = {}
        fixture.controller.refresh()
        assertTrue(fixture.await { !it.isChecking }.canPair)
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.readInstalled())
        assertTrue(fixture.drainRevocations())
        assertEquals(OneDevice, fixture.posts.single().bearerToken)
    }

    @Test
    fun aQueuedRevokeLetsEitherTheWorkerOrTheControllerDiscardCorruptionAfterRestart() = runTest {
        for (workerFirst in listOf(false, true)) {
            val fixture = Fixture(backgroundScope, capabilitiesReply = { presenceCapabilities(true) })
            fixture.failSchedule = true
            val next = fixture.switchAccountWithCorruptInstalledCredential()
            assertEquals(HestiaDevicePairingProblem.Storage, fixture.await { !it.isChecking }.problem)

            val reopened = fixture.reopenStore()
            assertEquals(HestiaDeviceCredentialRead.Corrupt, reopened.readInstalled())
            assertEquals(listOf(OneDevice), reopened.readRevocations().credentials.map { it.token })
            fixture.failSchedule = false
            if (workerFirst) assertTrue(fixture.drainRevocations(reopened))

            val controller = fixture.newController(backgroundScope, vault = reopened)
            assertTrue(controller.bind(next))
            assertTrue(controller.state.first { !it.isChecking }.canPair)
            assertEquals(HestiaDeviceCredentialRead.Missing, reopened.readInstalled())
            assertTrue(fixture.drainRevocations(reopened))
            assertEquals(OneDevice, fixture.posts.single().bearerToken)
            assertTrue(reopened.readRevocations().credentials.isEmpty())
        }
    }

    private suspend fun Fixture.switchAccountWithCorruptInstalledCredential(): HestiaSession {
        assertTrue(store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
        controller.bind(Session)
        await { it.ui?.status == HestiaDevicePairingStatus.Paired }

        assertTrue(controller.bind(null))
        credentialFile().writeBytes(ByteArray(10))
        val next = HestiaSession(OtherOrigin, "synthetic-next", "installer-next")
        capabilitiesReply = { capabilities(receipts = true, permissions = listOf(ReceiptAdd), user = next.user) }
        assertTrue(controller.bind(next))
        return next
    }

    @Test
    fun aRefusedRevokeStopsAtEightRequestsButAnUnavailableServerIsRetried() = runTest {
        for (refusal in listOf(404, 302, 403)) {
            val fixture = Fixture(backgroundScope, revoke = { HestiaResponse(refusal) })
            assertTrue(fixture.store.queueRevocation(credential(Session)))
            repeat(7) { assertFalse(fixture.drainRevocations()) }
            assertTrue(fixture.drainRevocations())
            // WorkManager may already have queued a successor when the eighth refusal arrives.
            assertTrue(fixture.drainRevocations(fixture.reopenStore()))
            assertEquals(8, fixture.posts.size)
            assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        }
        for (transient in listOf(408, 429, 503)) {
            val fixture = Fixture(backgroundScope, revoke = { HestiaResponse(transient) })
            assertTrue(fixture.store.queueRevocation(credential(Session)))
            repeat(10) { assertFalse(fixture.drainRevocations()) }
        }
    }

    @Test
    fun aRevokeWithUnwritableRefusalBookkeepingIsLeftQueued() = runTest {
        var reply = HestiaResponse(404)
        val fixture = Fixture(backgroundScope, revoke = { reply })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        val queued = fixture.pendingFiles().single()
        val counter = queued.resolveSibling(queued.nameWithoutExtension + ".refused")
        Files.createSymbolicLink(counter.toPath(), queued.resolveSibling("missing/count").toPath())

        repeat(12) {
            assertFalse(fixture.drainRevocations(fixture.reopenStore()))
        }
        assertTrue(fixture.posts.isEmpty())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        Files.delete(counter.toPath())

        // An interrupted replacement can leave the queued bearer in both records.
        assertTrue(fixture.store.save(credential(Session).asRevoking()))
        assertFalse(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(OneDevice, fixture.posts.single().bearerToken)

        reply = Revoked
        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(2, fixture.posts.size)
        assertTrue(fixture.store.readRevocations().credentials.isEmpty())
    }

    @Test
    fun aFailedEighthConfirmationDoesNotPermitAnotherAutomaticRequest() = runTest {
        lateinit var counter: Path
        var refusals = 0
        val fixture = Fixture(backgroundScope, revoke = {
            if (++refusals == 8) hideRefusalCounter(counter)
            HestiaResponse(404)
        })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        val queued = fixture.pendingFiles().single()
        counter = queued.resolveSibling(queued.nameWithoutExtension + ".refused").toPath()

        repeat(8) { assertFalse(fixture.drainRevocations()) }
        assertEquals(8, fixture.posts.size)
        assertFalse(fixture.drainRevocations(fixture.reopenStore()))
        restoreRefusalCounter(counter)

        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(8, fixture.posts.size)
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })

        fixture.retryRevocationsOnForeground(backgroundScope)
        assertFalse(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(9, fixture.posts.size)
    }

    @Test
    fun repeatedConfirmationFailuresConsumeTheAutomaticRequestBudget() = runTest {
        lateinit var counter: Path
        val fixture = Fixture(backgroundScope, revoke = {
            hideRefusalCounter(counter)
            HestiaResponse(404)
        })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        val queued = fixture.pendingFiles().single()
        counter = queued.resolveSibling(queued.nameWithoutExtension + ".refused").toPath()

        repeat(8) {
            assertFalse(fixture.drainRevocations(fixture.reopenStore()))
            restoreRefusalCounter(counter)
        }
        repeat(4) {
            val settled = fixture.drainRevocations(fixture.reopenStore())
            if (Files.isDirectory(counter)) restoreRefusalCounter(counter)
            assertEquals(8, fixture.posts.size)
            assertTrue(settled)
        }
    }

    private fun hideRefusalCounter(counter: Path) {
        Files.move(counter, counter.resolveSibling("saved-counter"))
        Files.createDirectory(counter)
    }

    private fun restoreRefusalCounter(counter: Path) {
        Files.delete(counter)
        Files.move(counter.resolveSibling("saved-counter"), counter)
    }

    @Test
    fun aFailedEighthRefundAfterATransientResponseLeavesTheDrainUnsettled() = runTest {
        assertFailedEighthRefundUsesLastAttempt(backgroundScope, HestiaResponse(503))
    }

    @Test
    fun aFailedEighthRefundAfterIncompleteLocalCleanupLeavesTheDrainUnsettled() = runTest {
        assertFailedEighthRefundUsesLastAttempt(backgroundScope, Revoked, blockCleanup = true)
    }

    private suspend fun assertFailedEighthRefundUsesLastAttempt(
        scope: CoroutineScope,
        eighthReply: HestiaResponse,
        blockCleanup: Boolean = false,
    ) {
        lateinit var counter: Path
        lateinit var keys: Keys
        var requests = 0
        val fixture = Fixture(scope, revoke = {
            when (++requests) {
                in 1..7 -> HestiaResponse(404)
                8 -> {
                    hideRefusalCounter(counter)
                    if (blockCleanup) keys.locked = true
                    eighthReply
                }
                else -> Revoked
            }
        })
        keys = fixture.keys
        val device = credential(Session)
        assertTrue(fixture.store.queueRevocation(device))
        assertTrue(fixture.store.save(device.asRevoking()))
        val queued = fixture.pendingFiles().single()
        counter = queued.resolveSibling(queued.nameWithoutExtension + ".refused").toPath()

        repeat(7) { assertFalse(fixture.drainRevocations()) }
        assertFalse(fixture.drainRevocations())
        assertEquals(8, fixture.posts.size)
        assertEquals(8L, Files.size(counter.resolveSibling("saved-counter")))

        restoreRefusalCounter(counter)
        keys.locked = false
        assertEquals(listOf(OneDevice, OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(8, fixture.posts.size)

        fixture.retryRevocationsOnForeground(scope)
        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        assertEquals(9, fixture.posts.size)
        assertTrue(fixture.store.readRevocations().credentials.isEmpty())
    }

    private suspend fun Fixture.retryRevocationsOnForeground(scope: CoroutineScope) {
        val scheduled = CompletableDeferred<Unit>()
        HestiaDevicePairingController(
            scope, store, attempts, scheduleRevocations = { scheduled.complete(Unit) },
        ).retryPendingRevokes()
        scheduled.await()
    }

    @Test
    fun cancellingARevokeReturnsItsReservation() = runTest {
        val started = CompletableDeferred<Unit>()
        var replyAvailable = false
        val fixture = Fixture(backgroundScope, revoke = {
            if (!replyAvailable) {
                started.complete(Unit)
                awaitCancellation()
            }
            Revoked
        })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        val queued = fixture.pendingFiles().single()
        val counter = queued.resolveSibling(queued.nameWithoutExtension + ".refused")

        val drain = async { fixture.drainRevocations() }
        started.await()
        assertEquals(1L, counter.length())
        drain.cancelAndJoin()
        assertEquals(0L, counter.length())
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })

        replyAvailable = true
        assertTrue(fixture.drainRevocations(fixture.reopenStore()))
        assertTrue(fixture.store.readRevocations().credentials.isEmpty())
    }

    @Test
    fun anUnexpectedRevokeErrorPropagatesAndReturnsItsReservation() = runTest {
        val failure = IllegalStateException("Synthetic transport failure")
        val fixture = Fixture(backgroundScope, revoke = { throw failure })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        val queued = fixture.pendingFiles().single()
        val counter = queued.resolveSibling(queued.nameWithoutExtension + ".refused")

        assertEquals(failure, runCatching { fixture.drainRevocations() }.exceptionOrNull())
        assertEquals(0L, Files.size(counter.toPath()))
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
    }

    @Test
    fun aRefusedRevokeStaysExhaustedAcrossWorkersUntilTheNextForeground() = runTest {
        val busy = "device-busy"
        var busyReply = HestiaResponse(503)
        val fixture = Fixture(backgroundScope, revoke = { if (it.bearerToken == busy) busyReply else HestiaResponse(404) })
        assertTrue(fixture.store.queueRevocation(credential(Session)))
        assertTrue(fixture.store.queueRevocation(credential(Session, token = busy)))
        fun sent(token: String) = fixture.posts.count { it.bearerToken == token }

        // Each retry may be a new process.
        repeat(12) { assertFalse(fixture.drainRevocations(fixture.reopenStore())) }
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

        // The other one goes through, which ends this worker. Its successor still sees the exhausted budget.
        busyReply = Revoked
        assertTrue(fixture.drainRevocations())
        assertEquals(16, sent(OneDevice))
        assertEquals(listOf(OneDevice), fixture.store.readRevocations().credentials.map { it.token })
        assertTrue(fixture.drainRevocations())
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
        assertTrue(fixture.saved(OtherOrigin).expired)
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
        fixture.controller.onSignedOut = { signedOut++ }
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
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui?.isBusy == false }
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
                exchange = { exchangeReply(token = "device-synthetic-rotated", permissions = kept) },
            )
            fixture.intent = intent
            assertTrue(fixture.store.save(credential(Session, permissions = listOf(ReceiptAdd, HestiaPresenceReportPermission))))
            fixture.bindReady()
            assertTrue(fixture.controller.presenceCredential() != null)
            assertTrue(fixture.controller.rotatePresence())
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
        fixture.await { it.ui?.status == HestiaDevicePairingStatus.Paired && it.ui?.isBusy == false }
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

    private fun TestScope.wiredPresence(fixture: Fixture, place: (AlarmPlace) -> Unit = {}): Pair<AlarmPresenceCoordinator, MemoryAlarmEnrollmentStore> {
        val store = MemoryAlarmEnrollmentStore()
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

    private fun AlarmPresenceCoordinator.sync(fixture: Fixture) = onAccess(
        fixture.current.canReportPresence,
        fixture.controller.presenceCredential(),
        fixture.controller.hasPairedDevice(),
        grantKnown = fixture.current.presenceKnown,
        account = fixture.controller.accountKey(),
        credentialMissing = fixture.controller.credentialMissing(),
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
        fixture.failSchedule = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        assertEquals(AlarmEnrollOutcome.Installed, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertEquals(1, fixture.journalFiles().size)
        // The next start queues it from there.
        fixture.failSchedule = false
        resumeHestiaDeviceRevocations(fixture.reopenStore()) {}
        assertTrue(fixture.journalFiles().isEmpty())
        assertTrue(OneDevice in fixture.reopenStore().readRevocations().credentials.map { it.token })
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
        fixture.failSchedule = true
        assertTrue(fixture.store.save(credential(Session)))
        fixture.bindReady()
        assertEquals(AlarmEnrollOutcome.Unknown, fixture.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertEquals(OneDevice, fixture.saved().token)
        // Once the revoke can go on disk, the same refusal settles.
        fixture.failSchedule = false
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
        fixture.await { it.ui?.message == R.string.hestia_control_forbidden && it.ui?.isBusy == false }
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
    fun aSavedStaleCredentialCanBeExplicitlyUnpairedAfterFailedCompensationAndRestart() = runTest {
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

        assertEquals(OneDevice, fixture.saved().token)
        val marker = fixture.attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending
        assertFalse(marker.inFlight)
        assertNull(marker.attempt.verifiedSlot)

        fixture.permitsReceipts = false
        failRevoke = false
        val recreated = fixture.newController(backgroundScope)
        recreated.bind(HestiaSession(Origin, Actor, "installer-restarted"))
        val paired = recreated.state.first { it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertEquals(HestiaDevicePairingProblem.ExchangeUncertain, paired.problem)
        assertFalse(paired.canPair)
        assertEquals(listOf(ExchangePath, RevokePath), fixture.posts.map { it.path })

        recreated.unpair()
        recreated.state.first { it.ui == null }
        assertEquals(HestiaDeviceCredentialRead.Missing, fixture.store.read(Origin, Actor))
        assertEquals(marker, fixture.attempts.read(Origin, Actor))
        assertEquals(listOf(ExchangePath, RevokePath, RevokePath), fixture.posts.map { it.path })
        assertTrue(fixture.posts.drop(1).all { it.origin == Origin && it.bearerToken == OneDevice })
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

    private inner class Fixture(
        scope: CoroutineScope,
        var permitsReceipts: Boolean = true,
        var receiptPermissions: List<String> = listOf(ReceiptAdd),
        var permitsBudget: Boolean = false,
        var delegatedReceipts: List<String> = emptyList(),
        var capabilitiesReply: (() -> HestiaResponse)? = null,
        features: suspend (HestiaRequest) -> HestiaResponse = { Modern },
        exchange: suspend (HestiaRequest) -> HestiaResponse = { exchangeReply() },
        revoke: suspend (HestiaRequest) -> HestiaResponse = { Revoked },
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
                    CapabilitiesPath -> capabilitiesReply?.invoke()
                        ?: capabilities(permitsReceipts, receiptPermissions, permitsBudget, delegatedReceipts)
                    ExchangePath -> exchange(request)
                    RevokePath -> revoke(request).also { revoked.complete(Unit) }
                    else -> error("Unexpected request")
                }
        })
        var scheduledRevocations = 0
        var failSchedule = false
        var onSchedule: () -> Unit = {}

        fun reopenStore() = HestiaDeviceCredentialStore(storage, keys)

        fun pendingFiles() = storage.walkTopDown().filter { it.extension == "revoke" }

        fun journalFiles() = storage.walkTopDown().filter { it.extension == "retire" }.toList()

        fun credentialFile() = java.io.File(storage, "hestia-device-credential.v1")

        suspend fun drainRevocations(vault: HestiaDeviceCredentialStore = store): Boolean =
            drainHestiaDeviceRevocations(vault, api)

        val controller = newController(scope)
        val current: HestiaDevicePairingState get() = controller.state.value

        fun newController(
            scope: CoroutineScope,
            attemptStore: HestiaDevicePairingAttemptStore = FileHestiaDevicePairingAttemptStore(storage),
            vault: HestiaDeviceCredentialStore = store,
        ) = HestiaDevicePairingController(
            scope, vault, attemptStore, api,
            presenceIntent = { intentSource() },
            presenceReady = { readySource() },
            scheduleRevocations = {
                if (failSchedule) error("Synthetic enqueue failure")
                onSchedule()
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
            user: String = Actor,
        ): HestiaResponse {
            val delegatedReceipts = if (delegated.isEmpty()) "null" else
                "{\"can_use\":true,\"permissions\":${delegated.toJsonArray()}}"
            return HestiaResponse(200, """
                {"user":"$user","own_budget":{"permissions":${(if (budget) permissions + BudgetView else permissions).toJsonArray()},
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
        ): HestiaDeviceCredential {
            val reply = Json.parseToJsonElement(exchangeReply(token, permissions).body) as JsonObject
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
