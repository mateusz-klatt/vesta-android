package ie.klatt.vesta

import java.io.File
import java.net.ServerSocket
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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

    private suspend fun revokeAt(port: Int): HestiaResponse = HttpsHestiaTransport().execute(
        HestiaRequest(
            checkNotNull(HestiaOrigin.parse("http://127.0.0.1:$port", allowLoopbackHttp = true)), "POST",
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

        fun credential(token: String): HestiaDeviceCredential = checkNotNull(
            HestiaDeviceCredential.fromExchange(
                HestiaSession(Origin, Actor, "installer-synthetic"),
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
