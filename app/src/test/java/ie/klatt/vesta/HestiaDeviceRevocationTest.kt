package ie.klatt.vesta

import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.security.SecureRandom
import java.security.Security
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The one queue of automatic device revokes: what it costs hestia, and what survives a crash or a storage fault. */
class HestiaDeviceRevocationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun aStalledRevokeHoldsBackOnlyOtherRevokes() = runTest {
        val phone = Phone()
        val first = phone.install("first")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        phone.reply = { token ->
            if (token == "first") {
                entered.complete(Unit)
                release.await()
            }
            HestiaResponse(404)
        }
        assertTrue(phone.store.cachedAdmission(first))
        assertTrue(phone.store.queueRevocation(first))
        assertFalse(phone.store.cachedAdmission(first))
        val drain = async { phone.drain() }
        entered.await()

        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
        val second = phone.install("second")
        assertTrue(phone.store.cachedAdmission(second))
        phone.store.authorize(Origin, "second")
        assertFailure(HestiaFailureKind.Forbidden) { phone.store.authorize(Origin, "first") }
        // A duplicate and another sign-out are stored while the request is on the wire, and the second sender yields.
        assertTrue(phone.store.queueRevocation(first))
        assertTrue(phone.store.queueRevocation(credential("third")))
        assertTrue(phone.drain().waiting)
        assertEquals(listOf("first"), phone.sent)

        release.complete(Unit)
        drain.await()
        assertEquals(listOf("first", "third"), phone.sent)
        assertEquals(mapOf("first" to 1, "third" to 1), phone.charges())
        assertEquals("second", phone.installedToken())
    }

    @Test
    fun aResetAskedForDuringTheLastRequestAppliesOnceItSettles() = runTest {
        val phone = Phone()
        assertTrue(phone.store.queueRevocation(credential("first")))
        repeat(7) { phone.drain() }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        phone.reply = {
            entered.complete(Unit)
            release.await()
            HestiaResponse(404)
        }
        val drain = async { phone.drain() }
        entered.await()
        phone.store.requestForegroundReset()
        assertEquals(mapOf("first" to 8), phone.charges())
        release.complete(Unit)
        drain.await()
        phone.reply = { HestiaResponse(404) }
        repeat(12) { phone.drain() }
        assertEquals(16, phone.sent.size)
    }

    @Test
    fun aCancelledSenderStillStoresTheReplyItWaitedFor() = runTest {
        val phone = Phone()
        assertTrue(phone.store.queueRevocation(credential("first")))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        phone.reply = {
            entered.complete(Unit)
            release.await()
            Revoked
        }
        val drain = launch { phone.drain() }
        entered.await()
        val cancelled = launch { drain.cancelAndJoin() }
        testScheduler.runCurrent()
        assertTrue(phone.drain().waiting)
        release.complete(Unit)
        cancelled.join()
        assertTrue(phone.charges().isEmpty())
        assertEquals(1, phone.sent.size)
    }

    @Test
    fun aLateReplyCannotChangeAnEntryItDoesNotAnswer() = runTest {
        val phone = Phone()
        assertTrue(phone.store.queueRevocation(credential("first")))
        val key = phone.store.reconcileRevocations().entries.keys.single()
        val stale = checkNotNull(phone.store.reserveRevocation(key))
        assertNull(phone.store.reserveRevocation(key))
        phone.store.completeRevocation(stale, HestiaRevocationOutcome.Charged)
        val live = checkNotNull(phone.store.reserveRevocation(key))
        phone.store.completeRevocation(stale, HestiaRevocationOutcome.Terminal(HestiaDeviceRevocation.Done))
        assertEquals(mapOf("first" to 2), phone.charges())
        phone.store.completeRevocation(live, HestiaRevocationOutcome.Refund)
        assertEquals(mapOf("first" to 1), phone.charges())
    }

    @Test
    fun onlyATransientAnswerGivesTheAttemptBack() = runTest {
        suspend fun chargeFor(reply: () -> HestiaResponse): Int {
            val phone = Phone()
            phone.reply = { reply() }
            assertTrue(phone.store.queueRevocation(credential("first")))
            phone.drain()
            assertEquals(1, phone.sent.size)
            return phone.charges().getValue("first")
        }
        for (status in listOf(408, 429, 500, 503)) assertEquals("$status", 0, chargeFor { HestiaResponse(status) })
        assertEquals(0, chargeFor { throw HestiaUnsentRequestFailure() })
        for (status in listOf(101, 103, 201, 204, 301, 302, 400, 401, 403, 404)) {
            assertEquals("$status", 1, chargeFor { HestiaResponse(status) })
        }
        assertEquals(1, chargeFor { HestiaResponse(200, "not json") })
        assertEquals(1, chargeFor { HestiaResponse(200, """{"ok":false}""") })
        assertEquals(1, chargeFor { throw HestiaFailure(HestiaFailureKind.Network) })
        assertEquals(1, chargeFor { throw kotlinx.coroutines.CancellationException("Synthetic") })
    }

    @Test
    fun aCrashOrAnUncertainWriteAroundTheReservationNeverCostsMoreThanTheBudget() = runTest {
        for (fault in DiskFault.entries) {
            val phone = Phone()
            assertTrue(phone.store.queueRevocation(credential("first")))
            phone.disk.once(fault, DiskStep.Write) { it.extension == "revoke" }
            try {
                phone.drain()
            } catch (_: ProcessDeath) {
                phone.restart()
            }
            // Nothing is sent on a reservation that is not certain to be on disk.
            assertEquals(fault.name, 0, phone.sent.size)
            val spent = if (fault == DiskFault.Unconfirmed || fault == DiskFault.DiesAfter) 1 else 0
            repeat(12) { phone.drain() }
            assertEquals(fault.name, 8 - spent, phone.sent.size)
        }
    }

    @Test
    fun aCrashAroundTheFinalAnswerFinishesTheCleanupWithoutAnotherRequest() = runTest {
        for (fault in listOf(DiskFault.DiesBefore, DiskFault.DiesAfter)) {
            val phone = Phone()
            phone.reply = { Revoked }
            assertTrue(phone.store.queueRevocation(phone.install("first")))
            // The reservation is the first write of the drain, and the answer the second.
            var writes = 0
            phone.disk.fault = { step, file -> fault.takeIf { step == DiskStep.Write && file.extension == "revoke" && ++writes == 2 } }
            assertThrows(ProcessDeath::class.java) { runBlocking { phone.drain() } }
            phone.disk.heal()
            phone.restart()
            assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
            assertTrue(phone.drain().settled)
            assertEquals(fault.name, if (fault == DiskFault.DiesAfter) 1 else 2, phone.sent.size)
            assertTrue(phone.queue().isEmpty())
            assertFalse(installedRecord(phone.directory).exists())
        }
    }

    @Test
    fun aRefundThatCannotBeStoredKeepsTheKeyUnsettled() = runTest {
        for (restart in listOf(false, true)) {
            val phone = Phone()
            assertTrue(phone.store.queueRevocation(credential("first")))
            repeat(7) { phone.drain() }
            phone.reply = {
                phone.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
                HestiaResponse(503)
            }
            val pass = phone.drain()
            assertTrue(pass.retry)
            assertFalse(pass.settled)
            phone.store.requestForegroundReset()
            repeat(3) { phone.drain() }
            assertEquals(8, phone.sent.size)
            phone.disk.heal()
            phone.reply = { HestiaResponse(404) }
            // The next process only knows that the eighth attempt was reserved.
            if (restart) phone.restart()
            repeat(3) { phone.drain() }
            assertEquals(if (restart) 8 else 9, phone.sent.size)
        }
    }

    @Test
    fun anUnconfirmedResetIsReadAgainBeforeAnythingIsSent() = runTest {
        for (fault in DiskFault.entries) {
            val phone = Phone()
            assertTrue(phone.store.queueRevocation(credential("first")))
            repeat(9) { phone.drain() }
            assertEquals(8, phone.sent.size)
            phone.disk.once(fault, DiskStep.Write) { it.extension == "revoke" }
            try {
                phone.store.requestForegroundReset()
            } catch (_: ProcessDeath) {
                phone.restart()
            }
            assertEquals(8, phone.sent.size)
            repeat(12) { phone.drain() }
            // A reset that died with its process waits for the person to come back once more.
            assertEquals(fault.name, if (fault == DiskFault.DiesBefore) 8 else 16, phone.sent.size)
        }
    }

    @Test
    fun anExhaustedRevokeStillRemovesItsOwnInstall() = runTest {
        val phone = Phone()
        assertTrue(phone.store.queueRevocation(phone.install("first")))
        val record = installedRecord(phone.directory)
        phone.disk.refuse(DiskStep.Remove) { it.name == "active-ref" }
        repeat(8) { phone.drain() }
        assertTrue(record.exists())
        assertTrue(phone.drain().runnable)
        phone.disk.heal()
        assertTrue(phone.drain().settled)
        assertFalse(record.exists())
        assertEquals(8, phone.sent.size)
        assertEquals(mapOf("first" to 8), phone.charges())
    }

    @Test
    fun aFailedFirstWriteSendsNothingAndKeepsTheBearerInHand() = runTest {
        val phone = Phone()
        val installed = phone.install("first")
        val handoff = HestiaRevocationHandoff(installed)
        phone.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
        assertFalse(phone.store.handoff(handoff))
        // Out of use at once, though only this process knows.
        assertFalse(phone.store.cachedAdmission(installed))
        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
        assertTrue(phone.drain().retry)
        assertTrue(phone.sent.isEmpty())
        assertTrue(installedRecord(phone.directory).exists())

        phone.disk.heal()
        phone.drain()
        assertEquals(listOf("first"), phone.sent)
    }

    @Test
    fun anInstallIsReplacedOnlyOnceItsRevokeIsOnDisk() = runTest {
        for (step in listOf(DiskStep.Write, DiskStep.Read)) {
            val phone = Phone()
            phone.reply = { Revoked }
            val handoff = HestiaRevocationHandoff(phone.install("first"))
            phone.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
            assertFalse(phone.store.handoff(handoff))
            phone.disk.refuse(step) { it.extension == "revoke" }
            assertEquals(HestiaDeviceCredentialAvailability.Unavailable, phone.store.availability())
            assertEquals(HestiaDeviceCredentialSave.Unavailable, phone.store.saveIfEmpty(credential("second")))

            // The process dies: the record is still the one copy of that bearer.
            phone.disk.heal()
            phone.restart()
            assertEquals("first", phone.installedToken())

            // A token that this process gave up makes room as soon as its entry can be stored.
            phone.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
            assertFalse(phone.store.handoff(HestiaRevocationHandoff(credential("first"))))
            phone.disk.heal()
            assertEquals(HestiaDeviceCredentialSave.Saved, phone.store.saveIfEmpty(credential("second")))
            phone.restart()
            assertEquals("second", phone.installedToken())
            assertTrue(phone.drain().settled)
            assertEquals(listOf("first"), phone.sent)
        }
    }

    @Test
    fun aReplacedInstallLeavesOnDiskAllThatWasKnownAboutTheTokenGivenUp() = runTest {
        for (answer in listOf(null, HestiaDeviceRevocation.Done)) {
            val phone = Phone()
            phone.reply = { Revoked }
            val attempts = FileHestiaDevicePairingAttemptStore(phone.directory)
            (attempts.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease.close()
            val marker = (attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt
            val installed = phone.install("first")
            phone.disk.refuse(DiskStep.Write) { it.extension == "revoke" }
            assertFalse(phone.store.handoff(HestiaRevocationHandoff(installed, LinkedPairingAttempt(Actor, marker), answer)))
            phone.disk.heal()
            assertEquals(HestiaDeviceCredentialSave.Saved, phone.store.saveIfEmpty(credential("second")))

            // The process dies before anything else looks at the queue.
            phone.restart()
            assertTrue(phone.drain().settled)
            assertEquals(HestiaPairingAttemptRead.Missing, attempts.read(Origin, Actor))
            // Hestia is not asked again about a token that it has already revoked.
            assertEquals("$answer", if (answer == null) listOf("first") else emptyList(), phone.sent)
            assertEquals("second", phone.installedToken())
        }
    }

    @Test
    fun aHandoffWhoseWriteWasUnconfirmedIsNotQueuedAgainAfterTheWorkerFinished() = runTest {
        val phone = Phone()
        phone.reply = { Revoked }
        val handoff = HestiaRevocationHandoff(credential("first"))
        phone.disk.once(DiskFault.Unconfirmed, DiskStep.Write) { it.extension == "revoke" }
        assertFalse(phone.store.handoff(handoff))
        assertTrue(phone.drain().settled)
        assertTrue(phone.store.handoff(handoff))
        assertTrue(phone.drain().settled)
        assertEquals(listOf("first"), phone.sent)
        assertTrue(phone.queue().isEmpty())
    }

    @Test
    fun aConfirmedRevokeClearsItsExactMarkerOnceThePairingHasEnded() = runTest {
        val phone = Phone()
        phone.reply = { Revoked }
        val attempts = FileHestiaDevicePairingAttemptStore(phone.directory)
        val started = attempts.start(Origin, Actor) as HestiaPairingAttemptStart.Started
        assertTrue(started.lease.recordVerifiedSlot("first-slot"))
        assertTrue(started.lease.requireManualRecovery())
        val marker = (attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt
        assertTrue(phone.store.handoff(HestiaRevocationHandoff(credential("first"), LinkedPairingAttempt(Actor, marker))))
        started.lease.use {
            assertTrue(phone.drain().retry)
            assertTrue(attempts.read(Origin, Actor) is HestiaPairingAttemptRead.Pending)
        }
        assertTrue(phone.drain().settled)
        assertEquals(HestiaPairingAttemptRead.Missing, attempts.read(Origin, Actor))
        assertEquals(listOf("first"), phone.sent)

        // A later attempt's marker is not this revoke's to clear.
        val later = attempts.start(Origin, Actor) as HestiaPairingAttemptStart.Started
        later.lease.close()
        assertTrue(phone.store.handoff(HestiaRevocationHandoff(credential("second"), LinkedPairingAttempt(Actor, marker))))
        assertTrue(phone.drain().settled)
        assertTrue(attempts.read(Origin, Actor) is HestiaPairingAttemptRead.Pending)
    }

    @Test
    fun anExpiredTokenKeepsItsMarkerAndItsSlotHoweverOftenTheSlotFailsToStore() = runTest {
        val phone = Phone()
        phone.reply = { HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}""") }
        val attempts = FileHestiaDevicePairingAttemptStore(phone.directory)
        (attempts.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease.close()
        val marker = (attempts.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt
        val installed = phone.install("first")
        assertTrue(phone.store.handoff(HestiaRevocationHandoff(installed, LinkedPairingAttempt(Actor, marker))))
        phone.disk.refuse(DiskStep.Write) { it.extension == "slot" }
        repeat(2) { assertTrue(phone.drain().runnable) }
        phone.restart()
        assertTrue(phone.drain().runnable)
        assertTrue(installedRecord(phone.directory).exists())

        phone.disk.heal()
        assertTrue(phone.drain().settled)
        assertEquals("first-slot", phone.store.readExpiredSlots().single().tokenId)
        assertEquals(HestiaPairingAttemptRead.Pending(marker), attempts.read(Origin, Actor))
        assertFalse(installedRecord(phone.directory).exists())
        assertEquals(listOf("first"), phone.sent)
    }

    @Test
    fun onlyTheBearerThatWasMaskedOrACheckOnDiskEndsUnreadable() {
        val coordinator = HestiaDeviceRevocationCoordinator()
        fun unreadable() = coordinator.admission.get().unreadable
        fun admit(key: String) = coordinator.admission.set(HestiaDeviceRevocationCoordinator.Admission(key = key))

        admit("a")
        coordinator.invalidate("b", unreadable = true)
        assertEquals("a", coordinator.admission.get().key)
        coordinator.invalidate("a", unreadable = true)
        coordinator.invalidate("b")
        assertTrue(unreadable())
        coordinator.invalidate(unreadable = true)
        coordinator.invalidate("a")
        assertFalse(unreadable())
        // Given up already, so a disk that can't tell changes nothing.
        coordinator.invalidate("a", unreadable = true)
        coordinator.invalidate("b", unreadable = true)
        coordinator.invalidate(unreadable = true)
        assertFalse(unreadable())

        admit("a")
        coordinator.invalidate(unreadable = true)
        assertTrue(unreadable())
        coordinator.invalidate()
        assertFalse(unreadable())
    }

    @Test
    fun anotherBearerGivenUpLeavesTheInstalledOneUnreadable() = runTest {
        val phone = Phone()
        val installed = phone.install("first")
        phone.disk.refuse(DiskStep.List) { it.name == "hestia-device-revocations.v1" }
        // No read of the installed token follows here, as when the app only sends the revokes that are left.
        assertTrue(phone.store.reconcileRevocations().retry)
        assertFalse(phone.store.cachedAdmission(installed))
        assertTrue(phone.store.installUnreadable())

        phone.store.handoff(HestiaRevocationHandoff(credential("second")))
        assertTrue(phone.store.installUnreadable())
        phone.store.handoff(HestiaRevocationHandoff(installed))
        assertFalse(phone.store.installUnreadable())
        assertTrue(phone.store.reconcileRevocations().retry)
        assertFalse(phone.store.installUnreadable())
    }

    @Test
    fun anInstallThatFailsLeavesTheOldTokenUnreadableAndNotGivenUp() = runTest {
        for ((fault, left) in listOf(DiskFault.Refused to "first", DiskFault.Unconfirmed to "second")) {
            val phone = Phone()
            val installed = phone.install("first")
            phone.disk.fault = { step, file ->
                if (step == DiskStep.Write && file.name == "active-ref") {
                    // Neither while it is written, nor because another token is given up meanwhile.
                    assertTrue(phone.store.installUnreadable())
                    phone.store.coordinator.invalidate("another bearer")
                    fault
                } else {
                    null
                }
            }
            assertFalse(phone.store.save(credential("second")))
            assertFalse(phone.store.cachedAdmission(installed))
            assertTrue(phone.store.installUnreadable())

            phone.disk.heal()
            assertEquals(left, phone.installedToken())
            assertFalse(phone.store.installUnreadable())
            assertEquals(left == "first", phone.store.cachedAdmission(installed))
        }
    }

    @Test
    fun anExpiredTokenIsNotUnreadable() = runTest {
        for (fault in listOf(null, DiskFault.Unconfirmed)) {
            val phone = Phone()
            val installed = phone.install("first")
            phone.disk.fault = { step, file -> fault.takeIf { step == DiskStep.Write && file.name == "active-ref" } }
            assertEquals(fault == null, phone.store.markExpired(Origin, "first"))
            assertEquals(fault != null, phone.store.installUnreadable())

            phone.disk.heal()
            phone.store.readInstalled()
            assertFalse(phone.store.installUnreadable())
            assertFalse(phone.store.cachedAdmission(installed))
        }
    }

    @Test
    fun aTokenFoundGivenUpIsNoLongerUnreadable() = runTest {
        for (queueReadable in listOf(true, false)) {
            val phone = Phone()
            assertTrue(phone.store.queueRevocation(phone.install("first")))
            // As after a check that could not read what is installed.
            phone.store.coordinator.admission.set(HestiaDeviceRevocationCoordinator.Admission(unreadable = true))
            if (!queueReadable) phone.disk.refuse(DiskStep.Read, DiskStep.Write) { it.extension == "revoke" }
            phone.store.readInstalled()
            assertFalse(phone.store.installUnreadable())
        }
    }

    @Test
    fun aQueueEntryThatCannotBeReadIsStillOneGivenUp() = runTest {
        for (queued in listOf(true, false)) {
            val phone = Phone()
            val installed = phone.install("first")
            val admitted = phone.store.coordinator.admission.get()
            if (queued) {
                assertTrue(phone.store.queueRevocation(installed))
                // As if the entry on disk were the only sign.
                phone.store.coordinator.admission.set(admitted)
            }
            phone.disk.refuse(DiskStep.Read) { it.extension == "revoke" }
            assertTrue(phone.store.reconcileRevocations().retry)
            assertFalse(phone.store.cachedAdmission(installed))
            assertEquals(!queued, phone.store.installUnreadable())
        }
    }

    @Test
    fun aQueueThatCannotBeListedSendsNothingAndBlocksEveryBearer() = runTest {
        val phone = Phone()
        val installed = phone.install("first")
        assertTrue(phone.store.queueRevocation(credential("second")))
        phone.disk.refuse(DiskStep.List) { it.name == "hestia-device-revocations.v1" }
        assertTrue(phone.drain().retry)
        assertTrue(phone.sent.isEmpty())
        assertFalse(phone.store.cachedAdmission(installed))
        assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
        assertFailure(HestiaFailureKind.Network) { phone.store.authorize(Origin, "first") }
        assertEquals(HestiaDeviceCredentialAvailability.Unavailable, phone.store.availability())
        assertEquals(HestiaDeviceCredentialSave.Unavailable, phone.store.saveIfEmpty(credential("third")))

        phone.disk.heal()
        assertEquals("first", phone.installedToken())
        assertTrue(phone.store.cachedAdmission(installed))
        phone.drain()
        assertEquals(listOf("second"), phone.sent)
    }

    @Test
    fun aLostQueueIsRebuiltFromAnInstallMarkedForRevocation() = runTest {
        val phone = Phone()
        assertTrue(phone.drain().settled)
        assertTrue(phone.store.queueRevocation(phone.install("first")))
        assertTrue(File(phone.directory, "hestia-device-revocations.v1").deleteRecursively())
        phone.restart()
        phone.reply = { Revoked }
        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
        assertTrue(phone.drain().settled)
        assertEquals(listOf("first"), phone.sent)
        assertFalse(installedRecord(phone.directory).exists())
    }

    @Test
    fun unreadableEntriesAndJournalsAreSetAsideUnderNamesOfTheirOwn() = runTest {
        val phone = Phone()
        val bearer = credential("first")
        assertTrue(phone.store.leaseRetirement(bearer))
        phone.store.releaseRetirement(bearer)
        val journal = phone.queue().single()
        val entry = File(journal.parentFile, journal.nameWithoutExtension + ".revoke")
        repeat(2) { round ->
            entry.writeBytes(byteArrayOf(2, round.toByte()))
            journal.writeBytes(byteArrayOf(3, round.toByte()))
            val pass = phone.drain()
            assertTrue(pass.quarantined)
            assertFalse(pass.runnable)
            assertFalse(pass.settled)
        }
        val names = phone.queue().map { it.name }
        assertEquals(2, names.count { it.endsWith(".queue.corrupt") })
        assertEquals(2, names.count { it.endsWith(".retire.corrupt") })
        assertEquals(setOf(listOf<Byte>(2, 0), listOf<Byte>(2, 1)), phone.queue().filter { it.name.endsWith(".queue.corrupt") }
            .map { it.readBytes().toList() }.toSet())
        assertTrue(phone.sent.isEmpty())
        // The archive alone still keeps that bearer out of use.
        assertEquals(HestiaDeviceCredentialSave.Unavailable, phone.store.saveIfEmpty(bearer))
        var scheduled = 0
        resumeHestiaDeviceRevocations(phone.store) { scheduled++ }
        assertEquals(0, scheduled)
    }

    @Test
    fun anEntryThatHoldsAnotherBearerIsSetAside() = runTest {
        val phone = Phone()
        assertTrue(phone.store.queueRevocation(credential("first")))
        val entry = phone.queue().single()
        val other = File(entry.parentFile, "0".repeat(64) + ".revoke")
        entry.copyTo(other)
        phone.drain()
        assertEquals(listOf("first"), phone.sent)
        assertFalse(other.exists())
    }

    @Test
    fun anInterruptedMoveAsideIsFinishedWithoutASend() = runTest {
        for (fault in DiskFault.entries) {
            val phone = Phone()
            assertTrue(phone.store.queueRevocation(credential("first")))
            phone.queue().single().writeBytes(ByteArray(40) { 2 })
            phone.disk.once(fault, DiskStep.MoveAside) { true }
            try {
                phone.drain()
            } catch (_: ProcessDeath) {
                phone.restart()
            }
            assertTrue(phone.drain().quarantined)
            assertEquals(fault.name, listOf(true), phone.queue().map { it.name.endsWith(".queue.corrupt") })
            assertTrue(phone.sent.isEmpty())
        }
    }

    @Test
    fun anInstallWhoseEntryWasSetAsideIsRetiredWithoutASendUntilThePersonIsBack() = runTest {
        val phone = Phone()
        val installed = phone.install("first")
        val journalled = phone.store.leaseRetirement(installed)
        assertTrue(journalled)
        phone.store.releaseRetirement(installed)
        val journal = phone.queue().single()
        // Version 2.2 set an unreadable entry aside under this name.
        assertTrue(journal.renameTo(File(journal.parentFile, journal.nameWithoutExtension + ".corrupt")))
        phone.restart()
        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
        repeat(3) { phone.drain() }
        assertTrue(phone.sent.isEmpty())
        assertEquals(mapOf("first" to 8), phone.charges())
        assertFalse(installedRecord(phone.directory).exists())

        phone.store.requestForegroundReset()
        repeat(12) { phone.drain() }
        assertEquals(8, phone.sent.size)
    }

    @Test
    fun countsKeptBesideAnEntryAreTakenOverAndOrphansSwept() = runTest {
        val bytes = mapOf(
            ByteArray(3) to 3,
            byteArrayOf(0, 1) to 2,
            ByteArray(20) to 8,
            byteArrayOf(0, 7) to 8,
        )
        for ((stored, charged) in bytes) {
            val phone = Phone()
            assertTrue(phone.store.queueRevocation(credential("first")))
            val entry = phone.queue().single()
            val count = File(entry.parentFile, entry.nameWithoutExtension + ".refused").apply { writeBytes(stored) }
            // A crash in between never loses or doubles the count.
            phone.disk.once(DiskFault.DiesBefore, DiskStep.Remove) { it == count }
            assertThrows(ProcessDeath::class.java) { runBlocking { phone.store.reconcileRevocations() } }
            phone.restart()
            assertEquals(mapOf("first" to charged), phone.charges())
            assertFalse(count.exists())
            repeat(12) { phone.drain() }
            assertEquals(8 - charged, phone.sent.size)
        }
        val phone = Phone()
        val installed = phone.install("first")
        assertTrue(phone.store.leaseRetirement(installed))
        phone.store.releaseRetirement(installed)
        val journal = phone.queue().single()
        val orphan = File(journal.parentFile, journal.nameWithoutExtension + ".refused").apply { writeBytes(ByteArray(2)) }
        assertTrue(phone.drain().settled)
        assertFalse(orphan.exists())
        assertEquals("first", phone.installedToken())
    }

    @Test
    fun aJournalWaitsWhileWhatIsInstalledCannotBeRead() = runTest {
        val phone = Phone()
        val old = phone.install("first")
        assertTrue(phone.store.leaseRetirement(old))
        assertTrue(phone.store.replaceIfCurrent(old, credential("second")))
        phone.restart()
        phone.disk.refuse(DiskStep.Read) { it.name == "active-ref" }
        assertTrue(phone.drain().retry)
        assertTrue(phone.sent.isEmpty())
        assertEquals(1, phone.queue().count { it.extension == "retire" })
        phone.disk.heal()
        phone.drain()
        assertEquals(listOf("first"), phone.sent)
        assertEquals("second", phone.installedToken())
    }

    @Test
    fun aCorruptInstallIsRemovedOnlyForTheAccountItBelongedTo() = runTest {
        val faults = listOf(DiskFault.Refused, DiskFault.Unconfirmed, DiskFault.DiesBefore, DiskFault.DiesAfter)
        for (fault in faults) for (target in listOf("active-ref", "record-")) {
            val phone = Phone()
            val first = phone.install("first")
            val record = installedRecord(phone.directory)
            record.writeBytes(ByteArray(40) { 2 })
            phone.disk.once(fault, DiskStep.Remove) { it.name.startsWith(target) }
            try {
                phone.store.queueRevocation(first)
                phone.drain()
            } catch (_: ProcessDeath) {
                phone.restart()
            }
            phone.drain()
            assertFalse("$fault $target", record.exists())
            assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())

            // The next account's install corrupts as well. The first one's revoke has no say over it.
            val second = phone.install("second")
            val later = installedRecord(phone.directory)
            later.writeBytes(ByteArray(40) { 2 })
            repeat(2) { phone.drain() }
            assertTrue(later.exists())
            assertEquals(HestiaDeviceCredentialRead.Corrupt, phone.store.readInstalled())
            assertTrue(phone.store.queueRevocation(second))
            assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
            assertTrue("second" in phone.charges())
        }
    }

    @Test
    fun aRecordThatCannotBeReadNowIsNotTakenForCorrupt() = runTest {
        val phone = Phone()
        val first = phone.install("first")
        val record = installedRecord(phone.directory)
        val bytes = ByteArray(40) { 2 }
        record.writeBytes(bytes)
        // The obligation is stored, but the process ends before the removal.
        phone.disk.once(DiskFault.DiesBefore, DiskStep.Remove) { it.name == "active-ref" }
        assertThrows(ProcessDeath::class.java) {
            runBlocking {
                phone.store.queueRevocation(first)
                phone.drain()
            }
        }
        phone.restart()
        phone.disk.refuse(DiskStep.Read) { it == record }
        assertTrue(phone.drain().retry)
        assertArrayEquals(bytes, record.readBytes())
        phone.disk.heal()
        // Other bytes are judged afresh: still unreadable, and still the first account's install.
        record.writeBytes(ByteArray(50) { 2 })
        phone.drain()
        assertFalse(record.exists())
    }

    @Test
    fun aDanglingReferenceIsDroppedAndAnUnreadableOneProvesNothing() = runTest {
        val phone = Phone()
        phone.install("first")
        assertTrue(installedRecord(phone.directory).delete())
        phone.restart()
        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
        assertEquals(HestiaDeviceCredentialAvailability.Empty, phone.store.availability())

        phone.install("second")
        val record = installedRecord(phone.directory)
        val reference = File(record.parentFile, "active-ref")
        reference.writeText("not a generation")
        assertEquals(HestiaDeviceCredentialRead.Corrupt, phone.store.readInstalled())
        assertFalse(phone.store.discardCorrupt())
        assertTrue(record.exists())
        assertTrue(reference.delete())
        assertTrue(reference.mkdir())
        assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
    }

    @Test
    fun anInterruptedMoveOfTheOlderRecordNeverBringsItBackAfterAClear() = runTest {
        val source = Phone()
        source.install("first")
        val older = installedRecord(source.directory).readBytes()
        val steps = listOf(
            DiskStep.Write to "record-", DiskStep.Write to "active-ref",
            DiskStep.Remove to "hestia-device-credential.v1", DiskStep.Write to "migration-complete",
        )
        for ((step, target) in steps) for (fault in DiskFault.entries) {
            val phone = Phone()
            val legacy = File(phone.directory, "hestia-device-credential.v1").apply { writeBytes(older) }
            phone.disk.once(fault, step) { it.name.startsWith(target) && !it.name.endsWith(".tmp") }
            try {
                // Not handed out before the older record is gone for good.
                assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
            } catch (_: ProcessDeath) {
                phone.restart()
            }
            assertEquals("$step $target $fault", "first", phone.installedToken())
            assertFalse(legacy.exists())
            assertEquals(HestiaDeviceCredentialRemoval.Cleared, phone.store.clearIfCurrent(credential("first")))
            phone.restart()
            assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
            // Nor do bytes that a restored backup left there.
            legacy.writeBytes(older)
            phone.restart()
            assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
        }
    }

    @Test
    fun everyRequestChecksItsBearerOnDiskFirst() = runTest {
        val phone = Phone(guardsTransport = true)
        val calls = mutableListOf<String>()
        val transport = HttpsHestiaTransport(Call.Factory { request ->
            calls += request.url.encodedPath
            throw IllegalStateException("Synthetic dispatch")
        })
        suspend fun send(token: String, path: String = HestiaAlarmPresencePath) =
            transport.execute(HestiaRequest(Origin, "POST", path, token, "{}"))
        val first = phone.install("first-guarded")
        assertThrows(IllegalStateException::class.java) { runBlocking { send("first-guarded") } }
        assertEquals(1, calls.size)

        val proof = checkNotNull(HestiaDeviceTransportAdmission.verify(HestiaRequest(Origin, "GET", "/synthetic", "first-guarded")))
        assertTrue(proof.current())
        // Another bearer's retirement is none of its business.
        assertTrue(phone.store.queueRevocation(credential("second-guarded")))
        assertTrue(proof.current())

        phone.disk.refuse(DiskStep.List) { it.name == "hestia-device-revocations.v1" }
        assertFailure(HestiaFailureKind.Network) { send("first-guarded") }
        phone.disk.heal()
        assertTrue(phone.store.queueRevocation(first))
        assertFalse(proof.current())
        assertFailure(HestiaFailureKind.Forbidden) { send("first-guarded") }
        assertEquals(1, calls.size)
        // Its own revoke still goes, and so does anything this store never installed.
        assertThrows(IllegalStateException::class.java) { runBlocking { send("first-guarded", HestiaDeviceSelfRevokePath) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { send("installer-synthetic") } }
        assertEquals(3, calls.size)
    }

    @Test
    fun anEntryWithAnyFieldOutOfShapeIsSetAsideRatherThanGuessedAt() = runTest {
        val phone = Phone()
        val link = LinkedPairingAttempt(Actor, HestiaPairingAttempt(UUID.randomUUID(), "b".repeat(64)))
        assertTrue(phone.store.handoff(HestiaRevocationHandoff(credential("first"), link)))
        val file = phone.queue().single()
        val good = Json.parseToJsonElement(unseal(file.readBytes())).jsonObject
        val id = JsonPrimitive(UUID.randomUUID().toString())
        val digest = JsonPrimitive("c".repeat(64))
        fun obj(vararg fields: Pair<String, JsonElement>) = JsonObject(mapOf(*fields))
        fun one(value: JsonElement) = JsonArray(listOf(value))
        val text = JsonPrimitive("x")
        val linked = good.getValue("pairing").jsonArray.single().jsonObject
        val invalid = listOf(
            "credential" to text,
            "credential" to obj(),
            "credential" to JsonObject(good.getValue("credential").jsonObject + ("token" to JsonPrimitive("second"))),
            "generation" to null, "generation" to text, "generation" to JsonPrimitive(1),
            "charged" to null, "charged" to JsonPrimitive("1"), "charged" to JsonPrimitive(1.5), "charged" to JsonPrimitive(-1),
            "charged" to JsonPrimitive(9), "charged" to JsonArray(emptyList()),
            "reservation" to text, "reservation" to JsonPrimitive(1),
            // A reservation without a charge.
            "reservation" to id,
            "terminal" to text, "terminal" to JsonPrimitive(1),
            "installs" to null, "installs" to text, "installs" to one(text), "installs" to one(JsonPrimitive(1)),
            "corrupt_targets" to null, "corrupt_targets" to text, "corrupt_targets" to one(text),
            "corrupt_targets" to one(obj("digest" to digest)),
            "corrupt_targets" to one(obj("generation" to text, "digest" to digest)),
            "corrupt_targets" to one(obj("generation" to id)),
            "corrupt_targets" to one(obj("generation" to id, "digest" to text)),
            "pairing" to null, "pairing" to text, "pairing" to one(text),
            "pairing" to one(JsonObject(linked - "actor")),
            "pairing" to one(JsonObject(linked + ("actor" to text))),
            "pairing" to one(JsonObject(linked + ("id" to text))),
            "pairing" to one(JsonObject(linked + ("slot" to text))),
            "pairing" to one(JsonObject(linked + ("slot" to JsonPrimitive(1)))),
        ).map { (field, value) -> if (value == null) good - field else good + (field to value) }
            .map { JsonObject(it).toString().encodeToByteArray() } +
            JsonObject(good + ("charged" to JsonPrimitive(1)) + ("reservation" to id) + ("terminal" to JsonPrimitive("Done")))
                .toString().encodeToByteArray() +
            // An entry as 2.2 wrote it, but under another bearer's name.
            JsonObject(good.getValue("credential").jsonObject + ("token" to JsonPrimitive("second"))).toString().encodeToByteArray() +
            listOf("{}", "[]", "not json").map(String::encodeToByteArray) + byteArrayOf(0xC3.toByte(), 0x28)
        for (plain in invalid) {
            val case = plain.decodeToString()
            val bytes = seal(plain)
            file.writeBytes(bytes)
            val known = phone.queue().toSet() - file
            val pass = phone.drain()
            assertTrue(case, pass.quarantined)
            assertFalse(case, file.exists())
            assertArrayEquals(case, bytes, (phone.queue().toSet() - known).single().readBytes())
        }
        assertTrue(phone.sent.isEmpty())

        // The same file sealed here unchanged is an entry, so the cases above failed for their own reason.
        val control = Phone()
        File(control.directory, "hestia-device-revocations.v1").mkdirs()
        File(control.directory, "hestia-device-revocations.v1/${file.name}").writeBytes(seal(good.toString().encodeToByteArray()))
        control.drain()
        assertEquals(listOf("first"), control.sent)
    }

    @Test
    fun aReplySettlesAgainstWhateverIsLeftOfItsEntry() = runTest {
        for (archived in listOf(false, true)) {
            val phone = Phone()
            assertTrue(phone.store.queueRevocation(credential("first")))
            val entry = phone.queue().single()
            phone.reply = {
                if (archived) entry.writeBytes(ByteArray(40) { 2 }) else assertTrue(entry.delete())
                HestiaResponse(404)
            }
            phone.drain()
            // This process knew what the entry had cost.
            assertEquals(mapOf("first" to 1), phone.charges())
            assertEquals(archived, phone.queue().any { it.name.endsWith(".queue.corrupt") })
            assertEquals(1, phone.sent.size)
        }

        val phone = Phone()
        assertTrue(phone.store.queueRevocation(credential("first")))
        phone.reply = {
            phone.disk.refuse(DiskStep.Read) { it.extension == "revoke" }
            Revoked
        }
        assertTrue(phone.drain().retry)
        assertTrue(phone.drain().retry)
        phone.disk.heal()
        assertTrue(phone.drain().settled)
        assertEquals(listOf("first"), phone.sent)
        assertTrue(phone.queue().isEmpty())
    }

    @Test
    fun aJournalIsReadOnlyUnderItsOwnBearersNameAndOnlyWhenItCanBe() = runTest {
        val phone = Phone()
        val bearer = credential("first")
        assertTrue(phone.store.leaseRetirement(bearer))
        phone.store.releaseRetirement(bearer)
        val journal = phone.queue().single()
        val other = journal.copyTo(File(journal.parentFile, "0".repeat(64) + ".retire"))
        phone.disk.refuse(DiskStep.Read) { it == journal }
        assertTrue(phone.drain().retry)
        assertTrue(phone.sent.isEmpty())
        assertFalse(other.exists())
        assertTrue(phone.queue().any { it.name.endsWith(".retire.corrupt") })

        phone.disk.heal()
        phone.drain()
        assertEquals(listOf("first"), phone.sent)
        assertFalse(journal.exists())
    }

    @Test
    fun aReplacementNeedsItsJournalAndHoldsItAlone() = runTest {
        val phone = Phone()
        val bearer = credential("first")
        phone.disk.refuse(DiskStep.Write) { it.extension == "retire" }
        assertFalse(phone.store.leaseRetirement(bearer))
        phone.disk.heal()
        // The refused attempt left no lease behind, and a granted one is not shared.
        assertTrue(phone.store.leaseRetirement(bearer))
        assertFalse(phone.store.leaseRetirement(bearer))
        assertTrue(phone.drain().waiting)
        assertTrue(phone.sent.isEmpty())
        phone.store.releaseRetirement(bearer)
        phone.drain()
        assertEquals(listOf("first"), phone.sent)
    }

    @Test
    fun aRevokeWaitsUntilTheRotationOfItsBearerHasEnded() = runTest {
        val phone = Phone()
        phone.reply = { Revoked }
        val old = phone.install("first")
        assertTrue(phone.store.beginRotation(old))
        // The person leaves while hestia may still answer with the replacement.
        assertTrue(phone.store.queueRevocation(old))
        assertTrue(phone.drain().waiting)
        assertTrue(phone.sent.isEmpty())

        assertTrue(phone.store.finishRotation(old, HestiaRotationEnd.Unanswered))
        phone.disk.refuse(DiskStep.Read) { it.extension == "rotate" }
        assertTrue(phone.drain().retry)
        assertTrue(phone.sent.isEmpty())
        phone.disk.heal()
        assertTrue(phone.drain().settled)
        assertEquals(listOf("first"), phone.sent)
        assertTrue(phone.queue().isEmpty())
        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
    }

    @Test
    fun anUnreadableInstallHoldsBackTheCleanupButNotTheRevoke() = runTest {
        val phone = Phone()
        phone.reply = { Revoked }
        assertTrue(phone.store.queueRevocation(phone.install("first")))
        val record = installedRecord(phone.directory)
        phone.disk.refuse(DiskStep.Read) { it.name == "active-ref" }
        assertTrue(phone.drain().retry)
        assertEquals(listOf("first"), phone.sent)
        assertTrue(record.exists())
        assertEquals(1, phone.queue().size)

        phone.disk.heal()
        assertTrue(phone.drain().settled)
        assertFalse(record.exists())
        assertEquals(listOf("first"), phone.sent)
    }

    @Test
    fun anUndecidedMoveOfTheOlderRecordHandsNothingOut() = runTest {
        val source = Phone()
        source.install("first")
        val older = installedRecord(source.directory).readBytes()
        val phone = Phone()
        val legacy = File(phone.directory, "hestia-device-credential.v1").apply { writeBytes(older) }
        phone.disk.once(DiskFault.DiesBefore, DiskStep.Remove) { it.name.startsWith("hestia-device-credential.v1") }
        assertThrows(ProcessDeath::class.java) { runBlocking { phone.store.readInstalled() } }
        val record = installedRecord(phone.directory)
        val reference = File(record.parentFile, "active-ref")
        val published = reference.readBytes()
        suspend fun assertUndecided() {
            phone.restart()
            assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
            assertEquals(HestiaDeviceCredentialSave.Unavailable, phone.store.saveIfEmpty(credential("second")))
            assertTrue(legacy.exists())
        }
        reference.writeText("not a generation")
        assertUndecided()
        reference.writeBytes(published)
        phone.disk.refuse(DiskStep.Read) { it == reference }
        assertUndecided()
        phone.disk.refuse(DiskStep.Read) { it == record }
        assertUndecided()
        // Neither copy can be read: that proves nothing about which one counts.
        phone.disk.heal()
        val sealed = record.readBytes()
        record.writeBytes(ByteArray(40) { 2 })
        legacy.writeBytes(ByteArray(40) { 2 })
        assertUndecided()

        record.writeBytes(sealed)
        phone.restart()
        assertEquals("first", phone.installedToken())
        assertFalse(legacy.exists())

        // Nor is a damaged or unreadable note of the finished move taken for either answer.
        val complete = File(record.parentFile, "migration-complete")
        val note = complete.readBytes()
        complete.writeText("part")
        phone.restart()
        assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
        complete.writeBytes(note)
        phone.disk.refuse(DiskStep.Read) { it == complete }
        assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
        phone.disk.heal()
        assertEquals("first", phone.installedToken())
    }

    @Test
    fun aRefusalAboutAnotherBearerNeverMarksTheInstalledOne() = runTest {
        val phone = Phone()
        assertTrue(phone.store.markExpired(Origin, "first"))
        phone.install("first")
        val elsewhere = checkNotNull(HestiaOrigin.parse("https://other.example.test"))
        for ((origin, token) in listOf(elsewhere to "first", Origin to "second")) {
            assertTrue(phone.store.markExpired(origin, token))
            assertFailure(HestiaFailureKind.Forbidden) { phone.store.authorize(origin, token) }
            phone.store.authorize(Origin, "first")
        }
        assertTrue(phone.store.markExpired(Origin, "first"))
        assertTrue((phone.store.readInstalled() as HestiaDeviceCredentialRead.Found).credential.expired)
        assertFailure(HestiaFailureKind.Forbidden) { phone.store.authorize(Origin, "first") }

        // An expired token gives way to the next pairing, and its slot stays known to the owner.
        phone.install("second")
        assertEquals("first-slot", phone.store.readExpiredSlots().single().tokenId)
        // A queued one is no longer anyone's to mark.
        assertTrue(phone.store.queueRevocation(credential("second")))
        assertTrue(phone.store.markExpired(Origin, "second"))
        phone.reply = { Revoked }
        assertTrue(phone.drain().settled)
        assertEquals(1, phone.store.readExpiredSlots().size)
    }

    @Test
    fun theWakeUpRetriesUntilTheWorkerIsScheduled() = runTest {
        val phone = Phone()
        assertTrue(phone.store.queueRevocation(credential("first")))
        val calls = AtomicInteger()
        val scheduled = CompletableDeferred<Unit>()
        val schedule: suspend () -> Unit = {
            if (calls.incrementAndGet() < 2) error("Synthetic enqueue failure")
            scheduled.complete(Unit)
        }
        // A second request joins the first one's wait.
        repeat(2) { phone.store.coordinator.wake(phone.store, schedule) }
        withContext(Dispatchers.IO) { withTimeout(30.seconds) { scheduled.await() } }
        assertEquals(2, calls.get())
        assertTrue(phone.sent.isEmpty())
    }

    @Test
    fun aRequestThatQueuedBehindOthersIsStoppedWhenItsBearerRetiresMeanwhile() {
        val release = CountDownLatch(1)
        val bearers = CopyOnWriteArrayList<String>()
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                while (true) {
                    val socket = try {
                        server.accept()
                    } catch (_: IOException) {
                        return@thread
                    }
                    thread(isDaemon = true) {
                        socket.use {
                            val input = it.getInputStream().bufferedReader()
                            generateSequence { input.readLine()?.ifEmpty { null } }
                                .filter { line -> line.startsWith("Authorization:", ignoreCase = true) }
                                .forEach { line -> bearers += line.substringAfterLast(' ') }
                            release.await(20, TimeUnit.SECONDS)
                            it.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".encodeToByteArray())
                                flush()
                            }
                        }
                    }
                }
            }
            val origin = checkNotNull(HestiaOrigin.parse("http://127.0.0.1:${server.localPort}", allowLoopbackHttp = true))
            val phone = Phone(guardsTransport = true)
            val transport = HttpsHestiaTransport()
            val dispatcher = HttpsHestiaTransport.defaultClient.dispatcher
            suspend fun get(token: String) = transport.execute(HestiaRequest(origin, "GET", "/synthetic", token))
            runBlocking(Dispatchers.IO) {
                withTimeout(30.seconds) {
                    val retiring = credential("retiring-queued", origin)
                    assertEquals(HestiaDeviceCredentialSave.Saved, phone.store.saveIfEmpty(retiring))
                    // As many as one server may have at once, all held open.
                    val running = List(dispatcher.maxRequestsPerHost) { async { get("installer-$it") } }
                    while (bearers.size < running.size) delay(5)
                    val queued = async { runCatching { get("retiring-queued") } }
                    while (dispatcher.queuedCallsCount() == 0) delay(5)
                    assertTrue(phone.store.queueRevocation(retiring))
                    release.countDown()
                    assertEquals(HestiaFailureKind.Network, (queued.await().exceptionOrNull() as HestiaFailure).kind)
                    running.forEach { assertEquals(200, it.await().status) }
                }
            }
        }
        assertFalse("retiring-queued" in bearers)
    }

    @Test
    fun anUnreachableHestiaIsToldApartFromALostReply() {
        val closed = ServerSocket(0).use { it.localPort }
        assertThrows(HestiaUnsentRequestFailure::class.java) { runBlocking { revokeAt(closed) } }

        fun serve(reply: String): Pair<Int, () -> Int> {
            val server = ServerSocket(0)
            var accepted = 0
            thread(isDaemon = true) {
                server.use {
                    while (true) {
                        val socket = it.accept()
                        accepted++
                        socket.use { connection ->
                            val input = connection.getInputStream().bufferedReader()
                            while (!input.readLine().isNullOrEmpty()) Unit
                            connection.getOutputStream().apply { write(reply.encodeToByteArray()); flush() }
                        }
                    }
                }
            }
            return server.localPort to { accepted }
        }
        val (silent, silentCalls) = serve("")
        assertFailure(HestiaFailureKind.Network) { revokeAt(silent) }
        assertEquals(1, silentCalls())
        val (moved, movedCalls) = serve("HTTP/1.1 307 Moved\r\nLocation: /elsewhere\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        assertEquals(307, runBlocking { revokeAt(moved) }.status)
        assertEquals(1, movedCalls())
    }

    @Test
    fun aCallThatTimesOutIsUnsentOnlyWhenItNeverReachedTheRequest() {
        // Robolectric leaves Conscrypt installed, and the JDK can't set up its own TLS with it.
        val conscrypt = Security.getProviders().indexOfFirst { it.name == "Conscrypt" }
        val provider = Security.getProviders().getOrNull(conscrypt)
        provider?.let { Security.removeProvider(it.name) }
        try {
            assertOnlyTheCallThatNeverReachedTheRequestIsUnsent()
        } finally {
            provider?.let { Security.insertProviderAt(it, conscrypt + 1) }
        }
    }

    private fun assertOnlyTheCallThatNeverReachedTheRequestIsUnsent() {
        ServerSocket(0).use { handshake ->
            ServerSocket(0).use { silent ->
                thread(isDaemon = true) {
                    try {
                        val output = handshake.accept().getOutputStream()
                        // A TLS record that never ends: no single read times out, only the call as a whole.
                        output.write(byteArrayOf(0x16, 3, 3, 0x40, 0))
                        while (true) {
                            output.write(0)
                            output.flush()
                            Thread.sleep(200)
                        }
                    } catch (_: IOException) {
                        // The phone gave up.
                    }
                }
                // Connected by the backlog and never answered.
                val (unsent, sent) = runBlocking(Dispatchers.IO) {
                    val unsent = async { runCatching { revokeAt(handshake.localPort, scheme = "https") }.exceptionOrNull() }
                    val sent = async { runCatching { revokeAt(silent.localPort) }.exceptionOrNull() }
                    unsent.await() to sent.await()
                }
                assertTrue("$unsent", unsent is HestiaUnsentRequestFailure)
                assertEquals(HestiaFailureKind.Network, (sent as HestiaFailure).kind)
            }
        }
    }

    @Test
    fun schedulingNeverWaitsForStorage() {
        val phone = Phone()
        val coordinator = phone.store.coordinator
        synchronized(coordinator.lock) {
            val caller = thread(isDaemon = true) {
                coordinator.wake(phone.store) {}
                coordinator.scheduled()
            }
            caller.join(5_000)
            assertFalse(caller.isAlive)
        }
    }

    @Test
    fun aConcurrentAdmissionBetweenHandoffMasksIsClearedAgain() = runTest {
        val phone = Phone()
        val installed = phone.install("first")
        val admitted = phone.store.coordinator.admission.get()
        val beforeRevision = admitted.revision
        assertTrue(phone.store.cachedAdmission(installed))
        phone.disk.refuse(DiskStep.Write) { it.extension == "revoke" }

        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        var handoffResult = true
        val caller = thread(isDaemon = true) {
            started.countDown()
            handoffResult = runBlocking { phone.store.handoff(HestiaRevocationHandoff(installed)) }
            released.countDown()
        }
        synchronized(phone.store.coordinator.lock) {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (phone.store.coordinator.admission.get().revision == beforeRevision && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertTrue(phone.store.coordinator.admission.get().revision > beforeRevision)
            // Simulate a concurrent check admitting the token after the outer mask and before handoffs[...] is recorded.
            phone.store.coordinator.admission.set(admitted)
        }
        assertTrue(released.await(5, TimeUnit.SECONDS))
        caller.join(5_000)
        assertFalse(handoffResult)
        assertFalse(phone.store.cachedAdmission(installed))
        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
    }

    @Test
    fun aFailedCompareAndSetInMaskUnreadableKeepsAGivenUpBearerCleared() = runTest {
        val phone = Phone()
        val installed = phone.install("first")
        val key = checkNotNull(phone.store.coordinator.admission.get().key)
        phone.disk.fault = { step, file ->
            if (step == DiskStep.List && file.name == "hestia-device-revocations.v1") {
                phone.store.coordinator.invalidate(key, unreadable = false)
                DiskFault.Refused
            } else {
                null
            }
        }
        assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
        assertFalse(phone.store.cachedAdmission(installed))
        assertFalse(phone.store.installUnreadable())

        // When another bearer's revision change causes the CAS failure, the installed token still marks unreadable.
        val otherPhone = Phone()
        val admittedAgain = otherPhone.install("first")
        assertTrue(otherPhone.store.cachedAdmission(admittedAgain))
        otherPhone.disk.fault = { step, file ->
            if (step == DiskStep.List && file.name == "hestia-device-revocations.v1") {
                otherPhone.store.coordinator.invalidate("other-synthetic-key")
                DiskFault.Refused
            } else {
                null
            }
        }
        assertEquals(HestiaDeviceCredentialRead.Unavailable, otherPhone.store.readInstalled())
        assertFalse(otherPhone.store.cachedAdmission(admittedAgain))
        assertTrue(otherPhone.store.installUnreadable())
    }

    @Test
    fun aRevokingCredentialWhoseMergeThrowsIsUnavailable() = runTest {
        val phone = Phone()
        assertTrue(phone.store.save(credential("first").asRevoking()))
        phone.disk.refuse(DiskStep.Read) { it.name.endsWith(".refused") }
        assertEquals(HestiaDeviceCredentialRead.Unavailable, phone.store.readInstalled())
        assertFalse(phone.store.installUnreadable())

        phone.disk.heal()
        assertEquals(HestiaDeviceCredentialRead.Missing, phone.store.readInstalled())
        phone.reply = { Revoked }
        assertTrue(phone.drain().settled)
        assertEquals(listOf("first"), phone.sent)
    }

    private suspend fun revokeAt(port: Int, scheme: String = "http"): HestiaResponse = HttpsHestiaTransport().execute(
        HestiaRequest(
            checkNotNull(HestiaOrigin.parse("$scheme://127.0.0.1:$port", allowLoopbackHttp = true)), "POST",
            HestiaDeviceSelfRevokePath, "synthetic-loopback-token", "{}", automaticDeviceRevoke = true,
        ),
    )

    private fun assertFailure(kind: HestiaFailureKind, block: suspend () -> Unit) {
        assertEquals(kind, assertThrows(HestiaFailure::class.java) { runBlocking { block() } }.kind)
    }

    private inner class Phone(private val guardsTransport: Boolean = false) {
        val directory: File = folder.newFolder()
        val disk = FaultyDisk()
        val sent = mutableListOf<String>()
        var reply: suspend (token: String) -> HestiaResponse = { HestiaResponse(404) }
        var store = open()
            private set
        private val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
            assertTrue(request.automaticDeviceRevoke)
            val token = checkNotNull(request.bearerToken)
            sent += token
            reply(token)
        })

        private fun open() =
            HestiaDeviceCredentialStore(directory, Keys, disk, HestiaDeviceRevocationCoordinator(), guardsTransport)

        /** The next process finds only what is on disk. */
        fun restart() {
            store = open()
        }

        suspend fun drain(): HestiaRevocationPass = store.coordinator.drain(store, api)

        suspend fun install(token: String): HestiaDeviceCredential {
            assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(credential(token)))
            return (store.readInstalled() as HestiaDeviceCredentialRead.Found).credential
        }

        suspend fun installedToken() = (store.readInstalled() as HestiaDeviceCredentialRead.Found).credential.token

        fun queue(): List<File> = File(directory, "hestia-device-revocations.v1").listFiles().orEmpty().toList()

        /** What each bearer's entry has cost, as the next process would read it. */
        suspend fun charges(): Map<String, Int> =
            open().reconcileRevocations().entries.values.associate { it.credential.token to it.charged }
    }

    private object Keys : HestiaDeviceCredentialKeys {
        private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        override fun current(): SecretKey = key
        override fun getOrCreate(): SecretKey = key
    }

    private companion object {
        const val Actor = "fixture-user"
        val Origin = checkNotNull(HestiaOrigin.parse("https://home.example.test"))
        val Revoked = HestiaResponse(200, """{"ok":true}""")

        private val AssociatedData = "Vesta Hestia device credential v1".encodeToByteArray()

        private fun cipher(mode: Int, iv: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, Keys.current(), GCMParameterSpec(128, iv))
            updateAAD(AssociatedData)
        }

        /** An envelope as the store writes it. */
        fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            return byteArrayOf(2) + iv + cipher(Cipher.ENCRYPT_MODE, iv).doFinal(plain)
        }

        fun unseal(sealed: ByteArray): String =
            cipher(Cipher.DECRYPT_MODE, sealed.copyOfRange(1, 13)).doFinal(sealed, 13, sealed.size - 13).decodeToString()

        fun credential(token: String, origin: HestiaOrigin = Origin): HestiaDeviceCredential = checkNotNull(
            HestiaDeviceCredential.fromExchange(
                HestiaSession(origin, Actor, "installer-synthetic"),
                buildJsonObject {
                    put("scope", "receipts")
                    put("token", token)
                    put("token_id", "$token-slot")
                    put("actor", Actor)
                    put("owner", Actor)
                    put("owner_key", "a".repeat(43))
                    put("expires_at", "2035-01-02T03:04:05Z")
                    put("issued_permissions", JsonArray(listOf(JsonPrimitive("budget.receipts.add"))))
                },
            ),
        )
    }
}
