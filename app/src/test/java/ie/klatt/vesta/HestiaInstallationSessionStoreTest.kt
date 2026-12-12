package ie.klatt.vesta

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HestiaInstallationSessionStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val keys = FixtureKeys()
    private val file get() = File(folder.root, "hestia-installation-session.v1")
    private val staging get() = File(folder.root, "hestia-installation-session.v1.tmp")
    private val revocations get() = File(folder.root, "hestia-installation-revocations.v1")

    @Test
    fun aSaveSupersededBeforeTheAtomicWriteLeavesNothingRestorable() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        // Supersede the save once the staged record is synced, right before it would replace the current one.
        val failure = runCatching {
            store.save(session(actor = "superseded-account"), isCurrent = { !staging.exists() })
        }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertFalse(staging.exists())
        assertEquals(Actor, store.restored().user)

        store.clearIfCurrent(session())
        assertTrue(runCatching { store.save(session(), isCurrent = { false }) }.exceptionOrNull() is CancellationException)
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
    }

    @Test
    fun aSaveMadeStaleBeforeTheCommitLockNeverWrites() = runTest {
        val store = store()
        var current = true
        // The hook runs after the staged record is synced and before the commit lock is taken.
        store.beforeCommit = { current = false }

        val failure = runCatching { store.save(session(), { current }, "synthetic-write") }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertFalse(staging.exists())
        checkNotNull(store.supersede("synthetic-write")).join()
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
    }

    @Test
    fun aSupersessionDuringTheCommitReturnsAtOnceAndThenRemovesTheRecord() = runTest {
        val store = store()
        var current = true
        var supersession: Job? = null
        // The hook runs while the save holds the commit lock, just after the atomic replace.
        store.afterCommit = {
            current = false
            val caller = Thread { supersession = store.supersede("synthetic-write") }.also { it.start() }
            caller.join(5_000)
            if (caller.isAlive) throw AssertionError("supersede waited for the commit lock")
            if (checkNotNull(supersession).isCompleted) throw AssertionError("supersede ran without the commit lock")
        }

        assertTrue(store.save(session(), { current }, "synthetic-write"))
        checkNotNull(supersession).join()

        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        // A supersession that names another write, or none, leaves a committed record alone.
        store.afterCommit = {}
        assertTrue(store.save(session(), writeId = "newer-write"))
        checkNotNull(store.supersede("synthetic-write")).join()
        assertNull(store.supersede(null))
        assertEquals(Actor, store.restored().user)
    }

    @Test
    fun aSupersededRecordThatCannotBeRemovedIsNeverRestored() = runTest {
        val store = store()
        assertTrue(store.save(session(), writeId = "synthetic-write"))
        var attempts = 0
        store.unlink = {
            attempts++
            throw IOException("Synthetic unlink failure")
        }

        checkNotNull(store.supersede("synthetic-write")).join()

        assertEquals(2, attempts)
        assertTrue(file.exists())
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        // A new process only has the marker on disk.
        store.forgetProcessState()
        assertEquals(HestiaInstallationSessionRead.Missing, store().read())
        // A later sign-in replaces the record and restores normally.
        assertTrue(store.save(session(), writeId = "newer-write"))
        assertSession(session(), store().restored())
    }

    @Test
    fun aSupersessionThatCanNeitherUnlinkNorMarkFailsAfterAFewAttemptsAndCanBeRetried() = runTest {
        val store = store()
        assertTrue(store.save(session(), writeId = "synthetic-write"))
        var attempts = 0
        store.unlink = {
            attempts++
            throw IOException("Synthetic unlink failure")
        }
        // The marker folder cannot be created while a file stands in its place.
        val blocker = File(folder.root, "hestia-installation-session.v1.superseded").apply { writeBytes(ByteArray(0)) }

        val supersession = checkNotNull(store.supersede("synthetic-write"))
        assertFalse(withContext(Dispatchers.IO) { withTimeout(10_000) { supersession.await() } })
        // Five attempts of an unlink and its retry, then the result is reported instead of retrying forever.
        assertEquals(10, attempts)

        assertTrue(blocker.delete())
        assertTrue(checkNotNull(store.supersede("synthetic-write")).await())
        assertTrue(file.exists())
        // A new process only has the marker on disk, and it never restores the cancelled sign-in.
        store.forgetProcessState()
        assertEquals(HestiaInstallationSessionRead.Missing, store().read())
    }

    @Test
    fun theLastResortReportsWhetherTheHeldBearerEndedUpQueued() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        // The readable record's bearer is the held one, so it is queued once, by whichever step succeeds.
        assertEquals(HestiaSignOutDiscard.DiscardedQueued, store.discardForSignOut(session()))
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
        assertTrue(store.dropRevocation(session()))

        // An unreadable record and a queue that cannot be written leave the held bearer unqueued.
        file.writeBytes(byteArrayOf(0))
        val queue = File(folder.root, RevocationQueue).apply { assertTrue(mkdir()) }
        assertEquals(HestiaSignOutDiscard.Discarded, store.discardForSignOut(session()))
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertTrue(queue.delete())
    }

    @Test
    fun queuingABearerThatIsAlreadyQueuedSucceedsWithoutRewritingTheQueue() = runTest {
        val sealing = object : HestiaInstallationSessionKeys by keys {
            var writable = true
            override fun getOrCreate(): SecretKey =
                if (writable) keys.getOrCreate() else throw KeyStoreException("Synthetic sealing failure")
        }
        val store = HestiaInstallationSessionStore(folder.root, sealing)
        assertTrue(store.queueRevocation(session()))
        val queue = revocations.readBytes()
        sealing.writable = false

        assertTrue(store.queueRevocation(session()))
        assertArrayEquals(queue, revocations.readBytes())
        // Another origin with the same bearer is another session, and it still needs a write.
        assertFalse(store.queueRevocation(session(origin = OtherOrigin)))
    }

    @Test
    fun eachUnlinkAndPublishSyncsItsFolderAndAFailedSyncIsTolerated() = runTest {
        val store = store()
        // The real flush works on a folder of this platform.
        store.forceDirectory(folder.root)
        val synced = mutableListOf<File>()
        store.forceDirectory = {
            synced += it
            throw IOException("Synthetic directory sync failure")
        }
        suspend fun syncs(operation: suspend () -> Boolean): List<File> {
            synced.clear()
            assertTrue(operation())
            return synced.toList()
        }

        assertEquals(listOf(folder.root), syncs { store.save(session(), writeId = "synthetic-write") })
        assertEquals(listOf(folder.root), syncs { store.queueRevocation(session(bearer = ReplacementBearer)) })
        assertEquals(listOf(folder.root), syncs { store.dropRevocation(session(bearer = ReplacementBearer)) })
        assertEquals(listOf(folder.root), syncs { store.beginSignOut(HestiaSignOutDestination.SignIn) })
        // The record goes, then the marker.
        assertEquals(listOf(folder.root, folder.root), syncs { store.finishSignOut(session()) })
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())

        assertTrue(store.save(session(), writeId = "superseded-write"))
        synced.clear()
        checkNotNull(store.supersede("superseded-write")).join()
        assertEquals(folder.root, synced.first())
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())

        // A record that cannot be unlinked is marked instead: the marker folder and its parent are synced.
        assertTrue(store.save(session(), writeId = "marked-write"))
        store.unlink = { throw IOException("Synthetic unlink failure") }
        synced.clear()
        assertTrue(checkNotNull(store.supersede("marked-write")).await())
        val markers = File(folder.root, "hestia-installation-session.v1.superseded")
        assertEquals(listOf(folder.root, markers), synced)
    }

    @Test
    fun movingAndClearingALegacySignOutIntentSyncsTheLegacyFolder() = runTest {
        val legacy = folder.newFolder("legacy")
        File(legacy, SignOutMarker).writeBytes(byteArrayOf(1))
        val store = HestiaInstallationSessionStore(folder.root, keys, legacySignOutDirectory = legacy)
        val synced = mutableListOf<File>()
        store.forceDirectory = {
            synced += it
            throw IOException("Synthetic directory sync failure")
        }

        // The intent is published in no-backup storage before the legacy marker goes.
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
        assertEquals(listOf(folder.root, legacy), synced)
        synced.clear()
        assertTrue(store.finishSignOut(null))
        // The record folder, the no-backup marker and the legacy marker.
        assertEquals(listOf(folder.root, folder.root, legacy), synced)
    }

    @Test
    fun clearingARecordWhoseBearerIsStillValidQueuesItFirstOrKeepsTheRecord() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val queue = File(folder.root, RevocationQueue).apply { assertTrue(mkdir()) }

        assertEquals(HestiaInstallationSessionRemoval.Unavailable, store.clearIfCurrent(session(), revoke = true))
        assertSession(session(), store.restored())

        assertTrue(queue.delete())
        store.queuedBeforeUnlink()
        assertEquals(HestiaInstallationSessionRemoval.Cleared, store.clearIfCurrent(session(), revoke = true))
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun anUnreadableSupersededMarkerFailsClosedWithoutDeletingAnything() = runTest {
        val store = store()
        assertTrue(store.save(session(), writeId = "synthetic-write"))
        val record = file.readBytes()
        // Marker lookups fail with an I/O error other than "no such file" while the folder cannot be searched.
        val markers = File(folder.root, "hestia-installation-session.v1.superseded").apply { mkdir() }
        assertTrue(markers.setExecutable(false, false) && markers.setReadable(false, false))

        assertEquals(HestiaInstallationSessionRead.Unavailable, store.read())
        assertEquals(HestiaInstallationSessionRemoval.Unavailable, store.clearIfWritten("synthetic-write"))
        assertFalse(store.holdsBearer(Bearer))
        assertArrayEquals(record, file.readBytes())

        // A later launch whose marker lookup works restores the record.
        assertTrue(markers.setExecutable(true) && markers.setReadable(true))
        assertSession(session(), store().restored())
    }

    @Test
    fun aWriteIdThatCannotNameAMarkerIsRejected() = runTest {
        store().save(session())
        file.writeBytes(sealRecord(record(write = JsonPrimitive("../synthetic"))))
        assertEquals(HestiaInstallationSessionRead.Corrupt, store().read())
    }

    @Test
    fun rollbackRemovesOnlyTheRecordItsOwnWriteProduced() = runTest {
        val store = store()
        assertEquals(HestiaInstallationSessionRemoval.Missing, store.clearIfWritten("cancelled-write"))
        assertTrue(store.save(session(), writeId = "cancelled-write"))
        // A newer sign-in for the same account received the same bearer and replaced the record.
        assertTrue(store.save(session(), writeId = "newer-write"))

        assertEquals(HestiaInstallationSessionRemoval.DifferentSession, store.clearIfWritten("cancelled-write"))
        assertSession(session(), store.restored())

        assertEquals(HestiaInstallationSessionRemoval.Cleared, store.clearIfWritten("newer-write"))
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())

        // Records written before write ids still restore, but no rollback can claim them.
        file.writeBytes(sealRecord(record()))
        assertSession(session(), store.restored())
        assertEquals(HestiaInstallationSessionRemoval.DifferentSession, store.clearIfWritten("cancelled-write"))
        file.writeBytes(sealRecord("[]".encodeToByteArray()))
        assertEquals(HestiaInstallationSessionRemoval.Unavailable, store.clearIfWritten("cancelled-write"))
    }

    @Test
    fun theStoredRecordReportsWhetherItHoldsABearer() = runTest {
        val store = store()
        assertFalse(store.holdsBearer(Bearer))
        assertTrue(store.save(session()))

        assertTrue(store.holdsBearer(Bearer))
        assertFalse(store.holdsBearer(Bearer.dropLast(1) + "x"))
        assertFalse(store.holdsBearer(Bearer + "x"))
        file.writeBytes(sealRecord("[]".encodeToByteArray()))
        assertFalse(store.holdsBearer(Bearer))
    }

    @Test
    fun restoresTheEncryptedBindingAfterStoreRecreation() = runTest {
        val store = store()
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(0, keys.creations)

        assertTrue(store.save(session(EquivalentOrigin)))
        val encrypted = file.readBytes().toString(Charsets.UTF_8)
        assertFalse(encrypted.contains(Origin.address))
        assertFalse(encrypted.contains(Actor))
        assertFalse(encrypted.contains(Bearer))
        assertFalse(staging.exists())

        val restored = HestiaInstallationSessionStore(folder.root, FixtureKeys(keys.key)).restored()
        assertSession(session(), restored)
        assertEquals("https://session.example.test", restored.origin.address)
        assertEquals(1, keys.creations)
    }

    @Test
    fun compareAndClearRequiresExactOriginActorAndBearerAcrossInstances() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val original = file.readBytes()
        for (different in listOf(
            session(origin = OtherOrigin),
            session(actor = "other-fixture-actor"),
            session(bearer = ReplacementBearer),
        )) {
            assertEquals(HestiaInstallationSessionRemoval.DifferentSession, store().clearIfCurrent(different))
            assertArrayEquals(original, file.readBytes())
        }

        val replacement = session(bearer = ReplacementBearer)
        assertTrue(store().save(replacement))
        assertEquals(HestiaInstallationSessionRemoval.DifferentSession, store.clearIfCurrent(session()))
        assertSession(replacement, store.restored())

        assertEquals(
            HestiaInstallationSessionRemoval.Cleared,
            store().clearIfCurrent(session(EquivalentOrigin, bearer = ReplacementBearer)),
        )
        assertEquals(HestiaInstallationSessionRemoval.Missing, store.clearIfCurrent(replacement))
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
    }

    @Test
    fun unreadableRecordsStayIntactAndReportTheCause() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val envelope = file.readBytes()
        val originalKey = keys.key

        val corrupt = listOf(
            envelope.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() },
            envelope.copyOf(10),
            envelope.copyOf().apply { this[0] = 2 },
            ByteArray(64 * 1024),
        )
        for (damaged in corrupt) {
            file.writeBytes(damaged)
            assertEquals(HestiaInstallationSessionRead.Corrupt, store.read())
            assertEquals(HestiaInstallationSessionRemoval.Unavailable, store.clearIfCurrent(session()))
            assertArrayEquals(damaged, file.readBytes())
        }

        file.writeBytes(envelope)
        keys.key = FixtureKeys.secondKey
        assertEquals(HestiaInstallationSessionRead.Corrupt, store.read())
        assertEquals(HestiaInstallationSessionRemoval.Unavailable, store.clearIfCurrent(session()))
        keys.key = null
        assertEquals(HestiaInstallationSessionRead.Corrupt, store.read())
        assertEquals(HestiaInstallationSessionRemoval.Unavailable, store.clearIfCurrent(session()))
        keys.key = originalKey
        keys.locked = true
        assertEquals(HestiaInstallationSessionRead.Unavailable, store.read())
        assertFalse(store.save(session(bearer = ReplacementBearer)))
        assertArrayEquals(envelope, file.readBytes())
        assertEquals(1, keys.creations)
    }

    @Test
    fun explicitSignOutCanDiscardCorruptCiphertext() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))

        val reopened = store()
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), reopened.read())
        assertEquals(HestiaInstallationSessionRead.Corrupt, reopened.readForSignOut())
        assertEquals(HestiaInstallationSessionRemoval.Unavailable, reopened.clearIfCurrent(session()))
        assertTrue(reopened.finishSignOut(null))
        assertEquals(HestiaInstallationSessionRead.Missing, reopened.read())
        assertEquals(0, keys.deletions)
    }

    @Test
    fun explicitSignOutCanDiscardARecordWhoseAliasIsMissingOrPermanentlyUnusable() = runTest {
        val original = store()
        assertTrue(original.save(session()))
        val envelope = file.readBytes()
        keys.key = null
        val unusableKeys = object : HestiaInstallationSessionKeys by keys {
            override fun current(): SecretKey? = throw UnrecoverableKeyException("Synthetic permanent invalidation")
        }

        for (candidateKeys in listOf(keys, unusableKeys)) {
            file.writeBytes(envelope)
            val reopened = HestiaInstallationSessionStore(folder.root, candidateKeys)
            assertTrue(reopened.beginSignOut(HestiaSignOutDestination.Address))
            assertEquals(HestiaInstallationSessionRead.Corrupt, reopened.readForSignOut())
            assertTrue(reopened.finishSignOut(null))
            assertEquals(HestiaInstallationSessionRead.Missing, reopened.read())
        }
    }

    @Test
    fun aLegacySignOutIntentMovesToNoBackupStorage() = runTest {
        for ((flag, destination) in listOf(1 to HestiaSignOutDestination.SignIn, 2 to HestiaSignOutDestination.Address)) {
            val noBackup = folder.newFolder()
            val legacy = folder.newFolder()
            val original = HestiaInstallationSessionStore(noBackup, keys)
            assertTrue(original.save(session()))
            File(legacy, SignOutMarker).writeBytes(byteArrayOf(flag.toByte()))

            val store = HestiaInstallationSessionStore(noBackup, keys, legacySignOutDirectory = legacy)
            assertEquals(HestiaInstallationSessionRead.PendingSignOut(destination), store.read())
            assertFalse(File(legacy, SignOutMarker).exists())
            assertArrayEquals(byteArrayOf(flag.toByte()), File(noBackup, SignOutMarker).readBytes())
            // The intent still blocks a restore and a new save until the sign-out finishes.
            assertFalse(store.save(session(bearer = ReplacementBearer)))
            assertTrue(store.finishSignOut(session()))
            assertEquals(HestiaInstallationSessionRead.Missing, store.read())
            assertFalse(File(noBackup, SignOutMarker).exists())
        }
    }

    @Test
    fun aNewerNoBackupIntentWinsOverALegacyOne() = runTest {
        val legacy = folder.newFolder()
        File(legacy, SignOutMarker).writeBytes(byteArrayOf(1))
        assertTrue(store().beginSignOut(HestiaSignOutDestination.Address))

        val store = HestiaInstallationSessionStore(folder.root, keys, legacySignOutDirectory = legacy)
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.Address), store.read())
        assertFalse(File(legacy, SignOutMarker).exists())
    }

    @Test
    fun aValidLegacyIntentSurvivesARestartAfterAnInterruptedMove() = runTest {
        // An interrupted earlier move may leave an empty or partial marker, and its staging file, in no-backup storage.
        for ((partial, legacyFlag) in listOf(ByteArray(0) to 2, byteArrayOf(7) to 1, byteArrayOf(2, 0) to 1)) {
            val noBackup = folder.newFolder()
            val legacy = folder.newFolder()
            assertTrue(HestiaInstallationSessionStore(noBackup, keys).save(session()))
            File(noBackup, SignOutMarker).writeBytes(partial)
            File(noBackup, "$SignOutMarker.tmp").writeBytes(byteArrayOf(9, 9))
            File(legacy, SignOutMarker).writeBytes(byteArrayOf(legacyFlag.toByte()))

            val store = HestiaInstallationSessionStore(noBackup, keys, legacySignOutDirectory = legacy)
            val destination = if (legacyFlag == 2) HestiaSignOutDestination.Address else HestiaSignOutDestination.SignIn
            assertEquals(HestiaInstallationSessionRead.PendingSignOut(destination), store.read())
            assertArrayEquals(byteArrayOf(legacyFlag.toByte()), File(noBackup, SignOutMarker).readBytes())
            assertFalse(File(noBackup, "$SignOutMarker.tmp").exists())
            assertFalse(File(legacy, SignOutMarker).exists())
            assertTrue(store.readForSignOut() is HestiaInstallationSessionRead.Found)
        }
    }

    @Test
    fun aLegacyIntentThatCannotBeRepublishedStillSignsOutAndIsRepairedLater() = runTest {
        val legacy = folder.newFolder()
        assertTrue(store().save(session()))
        File(folder.root, SignOutMarker).writeBytes(ByteArray(0))
        File(legacy, SignOutMarker).writeBytes(byteArrayOf(2))
        // The repair cannot stage the marker while a non-empty folder stands in its staging file's place.
        val blocked = File(folder.root, "$SignOutMarker.tmp").apply { assertTrue(mkdir()) }
        File(blocked, "synthetic").writeBytes(ByteArray(0))

        val store = HestiaInstallationSessionStore(folder.root, keys, legacySignOutDirectory = legacy)
        val record = file.readBytes()
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.Address), store.read())
        // The repair never removes a record itself; the legacy intent still blocks a restore and a save.
        assertArrayEquals(record, file.readBytes())
        assertTrue(File(legacy, SignOutMarker).exists())
        assertFalse(store.save(session(bearer = ReplacementBearer)))
        assertArrayEquals(record, file.readBytes())

        assertTrue(blocked.deleteRecursively())
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.Address), store.read())
        assertArrayEquals(byteArrayOf(2), File(folder.root, SignOutMarker).readBytes())
        assertFalse(File(legacy, SignOutMarker).exists())
        store.queuedBeforeUnlink()
        assertTrue(store.finishSignOut(null))
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun finishingASignOutWhoseLegacyIntentCannotMoveClearsBothMarkersOnlyAfterTheRecord() = runTest {
        val legacy = folder.newFolder()
        assertTrue(store().save(session()))
        File(legacy, SignOutMarker).writeBytes(byteArrayOf(1))
        val blocked = File(folder.root, "$SignOutMarker.tmp").apply { assertTrue(mkdir()) }
        File(blocked, "synthetic").writeBytes(ByteArray(0))

        val store = HestiaInstallationSessionStore(folder.root, keys, legacySignOutDirectory = legacy)
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
        assertTrue(file.exists())
        assertTrue(store.finishSignOut(null))
        assertFalse(file.exists())
        assertFalse(File(legacy, SignOutMarker).exists())
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun anIntentThatKeepsAServerLeavesOnlyThatServersRecord() = runTest {
        val kept = session().origin
        val elsewhere = checkNotNull(HestiaOrigin.parse("https://other.example.test"))
        assertTrue(store().save(session()))
        assertTrue(store().beginSignOut(HestiaSignOutDestination.Address, kept))
        assertEquals(
            HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.Address, kept), store().read(),
        )
        assertTrue(store().finishSignOut(null, kept))
        assertTrue(store().read() is HestiaInstallationSessionRead.Found)

        assertTrue(store().beginSignOut(HestiaSignOutDestination.Address, elsewhere))
        assertTrue(store().finishSignOut(null, elsewhere))
        assertEquals(HestiaInstallationSessionRead.Missing, store().read())
        assertEquals(listOf(Bearer), store().pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun aScopedLastResortKeepsARecordItCannotRead() = runTest {
        val kept = session().origin
        val store = store()
        assertTrue(store.save(session()))
        assertTrue(store.beginSignOut(HestiaSignOutDestination.Address, kept))
        keys.locked = true
        assertEquals(HestiaSignOutDiscard.Kept, store.discardForSignOut(keep = kept))
        keys.locked = false
        assertTrue(store.readForSignOut() is HestiaInstallationSessionRead.Found)
        assertTrue(store.pendingRevocations().isEmpty())

        // A sign-in at the kept server settles the intent.
        assertTrue(store.save(session(bearer = ReplacementBearer)))
        assertEquals(ReplacementBearer, (store.read() as HestiaInstallationSessionRead.Found).session.bearerToken)
        assertTrue(store.pendingRevocations().isEmpty())
    }

    @Test
    fun aSignInAtAThirdServerReplacesTheLoginThatAnEarlierConnectKept() = runTest {
        val kept = session().origin
        val third = checkNotNull(HestiaOrigin.parse("https://third.example.test"))
        val store = store()
        assertTrue(store.save(session()))
        assertTrue(store.beginSignOut(HestiaSignOutDestination.Address, kept))
        // It cannot be saved over a login that cannot be read, which then stays for the next start.
        keys.locked = true
        assertFalse(store.save(HestiaSession(third, "fixture-account", ReplacementBearer)))
        assertTrue(store.leaveOnlyLogin())
        val left = HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.Address, kept, loginOnly = true)
        assertEquals(left, store.read())
        assertTrue(store.leaveOnlyLogin())
        assertEquals(left, store().read())
        keys.locked = false

        assertTrue(store.save(HestiaSession(third, "fixture-account", ReplacementBearer)))
        assertEquals(third, (store.read() as HestiaInstallationSessionRead.Found).session.origin)
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })

        // A sign-out of everything is not narrowed.
        assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))
        assertTrue(store.leaveOnlyLogin())
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
    }

    @Test
    fun aSignInThatIsSupersededBeforeItsCommitLeavesTheKeptLogin() = runTest {
        val third = checkNotNull(HestiaOrigin.parse("https://third.example.test"))
        val store = store()
        assertTrue(store.save(session()))
        assertTrue(store.beginSignOut(HestiaSignOutDestination.Address, session().origin))
        var current = true
        store.beforeCommit = { current = false }
        val save = runCatching {
            store.save(HestiaSession(third, "fixture-account", ReplacementBearer), isCurrent = { current })
        }
        assertTrue(save.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(session().origin, (store.read() as HestiaInstallationSessionRead.Found).session.origin)
        assertTrue(store.pendingRevocations().isEmpty())
    }

    /**
     * Kills the process after each durable write of a sign-in at a third server, and has the next start finish what
     * it finds. There is always one login, and the one that is not it is never forgotten.
     */
    @Test
    fun aKillAfterAnyWriteOfATakeoverLosesNeitherLogin() = runTest {
        val kept = session().origin
        val left = checkNotNull(HestiaOrigin.parse("https://left.example.test"))
        val third = checkNotNull(HestiaOrigin.parse("https://third.example.test"))
        // The saved login is the one that Connect kept, or the one it left.
        for (saved in listOf(kept, left)) {
            val seen = mutableListOf<Any>()
            var kill = 0
            while (true) {
                kill++
                val directory = folder.newFolder()
                val before = HestiaInstallationSessionStore(directory, keys)
                assertTrue(before.save(HestiaSession(saved, "fixture-account", Bearer)))
                assertTrue(before.beginSignOut(HestiaSignOutDestination.Address, kept))
                // Every durable write ends by flushing its directory.
                var writes = 0
                before.forceDirectory = { if (++writes >= kill) throw KilledProcess() }
                val killed = try {
                    assertTrue(before.save(HestiaSession(third, "fixture-account", ReplacementBearer)))
                    false
                } catch (_: KilledProcess) {
                    true
                }

                val next = HestiaInstallationSessionStore(directory, keys)
                next.forgetProcessState()
                (next.read() as? HestiaInstallationSessionRead.PendingSignOut)?.let {
                    assertEquals(kept, it.keep)
                    assertTrue(next.finishSignOut(null, it.keep))
                }
                val login = (next.read() as? HestiaInstallationSessionRead.Found)?.session
                val queued = next.pendingRevocations().map { it.origin }
                val context = "saved $saved, killed after write $kill"
                when (login?.origin) {
                    third -> assertEquals(context, listOf(saved), queued)
                    // Still the saved login. A queued bearer that the record holds is not revoked.
                    kept -> assertEquals(context, kept, saved)
                    // Connect had left this one already, so without the new login there is none.
                    null -> {
                        assertEquals(context, left, saved)
                        assertEquals(context, listOf(left), queued)
                    }
                    else -> throw AssertionError(context)
                }
                seen += login?.origin ?: "none"
                if (!killed) break
            }
            assertEquals(third, seen.last())
            assertEquals(if (saved == kept) kept else "none", seen.first())
            assertTrue("$seen", kill >= 4)
        }
    }

    @Test
    fun aSignInAtTheKeptServerQueuesTheLoginOfTheOneLeftBeforeReplacingIt() = runTest {
        val elsewhere = checkNotNull(HestiaOrigin.parse("https://other.example.test"))
        val store = store()
        assertTrue(store.save(session()))
        assertTrue(store.beginSignOut(HestiaSignOutDestination.Address, elsewhere))
        keys.locked = true
        assertEquals(HestiaSignOutDiscard.Kept, store.discardForSignOut(keep = elsewhere))
        assertFalse(store.save(HestiaSession(elsewhere, "fixture-account", ReplacementBearer)))
        keys.locked = false
        assertTrue(store.save(HestiaSession(elsewhere, "fixture-account", ReplacementBearer)))
        assertEquals(elsewhere, (store.read() as HestiaInstallationSessionRead.Found).session.origin)
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun anInvalidIntentInBothLocationsBecomesAPendingSignOut() = runTest {
        val legacy = folder.newFolder()
        assertTrue(store().save(session()))
        File(folder.root, SignOutMarker).writeBytes(ByteArray(0))
        File(legacy, SignOutMarker).writeBytes(byteArrayOf(1, 1))

        val store = HestiaInstallationSessionStore(folder.root, keys, legacySignOutDirectory = legacy)
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
        assertArrayEquals(byteArrayOf(1), File(folder.root, SignOutMarker).readBytes())
        assertFalse(File(legacy, SignOutMarker).exists())
        assertTrue(file.exists())
        assertTrue(store.finishSignOut(null))
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun beginningASignOutPublishesTheCompleteMarker() = runTest {
        assertTrue(store().beginSignOut(HestiaSignOutDestination.Address))
        assertArrayEquals(byteArrayOf(2), File(folder.root, SignOutMarker).readBytes())
        assertFalse(File(folder.root, "$SignOutMarker.tmp").exists())
        // An existing intent is kept.
        assertTrue(store().beginSignOut(HestiaSignOutDestination.SignIn))
        assertArrayEquals(byteArrayOf(2), File(folder.root, SignOutMarker).readBytes())
    }

    @Test
    fun aLegacyIntentThatCannotBeReadOrVerifiedBecomesASignOutThatQueuesTheBearerFirst() = runTest {
        val unreadable: (File) -> Unit = { assertTrue(it.setReadable(false, false)) }
        for (damage in listOf<(File) -> Unit>(
            { it.writeBytes(ByteArray(0)) },
            { it.writeBytes(byteArrayOf(7)) },
            // A known destination followed by trailing data is not a marker this app wrote.
            { it.writeBytes(byteArrayOf(1, 0)) },
            { it.writeBytes(byteArrayOf(2, 2)) },
            {
                it.writeBytes(byteArrayOf(1))
                unreadable(it)
            },
        )) {
            val noBackup = folder.newFolder()
            val legacy = folder.newFolder()
            assertTrue(HestiaInstallationSessionStore(noBackup, keys).save(session()))
            damage(File(legacy, SignOutMarker))

            val store = HestiaInstallationSessionStore(noBackup, keys, legacySignOutDirectory = legacy)
            val record = File(noBackup, "hestia-installation-session.v1")
            // The repair keeps the record and leaves it to the sign-out, which never restores it.
            assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
            assertTrue(record.exists())
            assertArrayEquals(byteArrayOf(1), File(noBackup, SignOutMarker).readBytes())
            assertFalse(File(legacy, SignOutMarker).exists())
            assertFalse(store.save(session(bearer = ReplacementBearer)))
            // The sign-out queues the record's bearer before it deletes the record.
            store.queuedBeforeUnlink(File(noBackup, RevocationQueue))
            assertTrue(store.finishSignOut(null))
            assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
            assertFalse(record.exists())
            assertFalse(File(noBackup, SignOutMarker).exists())
            // Signed out for good: a later sign-in saves and restores normally.
            assertTrue(store.save(session(bearer = ReplacementBearer)))
            assertSession(session(bearer = ReplacementBearer), store.restored())
        }
    }

    @Test
    fun aLegacyIntentThatCannotBeRemovedKeepsTheStoreUnavailableAndNeverRestores() = runTest {
        val legacy = folder.newFolder()
        assertTrue(store().save(session()))
        File(legacy, SignOutMarker).writeBytes(ByteArray(0))
        assertTrue(legacy.setWritable(false, false))
        try {
            val store = HestiaInstallationSessionStore(folder.root, keys, legacySignOutDirectory = legacy)
            assertEquals(HestiaInstallationSessionRead.Unavailable, store.read())
            assertTrue(file.exists())
            assertFalse(store.save(session(bearer = ReplacementBearer)))
        } finally {
            legacy.setWritable(true, false)
        }
        // The intent was published before the legacy marker could go, so the record still never restores.
        val store = HestiaInstallationSessionStore(folder.root, keys, legacySignOutDirectory = legacy)
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
        assertFalse(File(legacy, SignOutMarker).exists())
        assertTrue(store.finishSignOut(null))
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun signOutKeepsThePendingIntentAndCiphertextUntilTheKeyRecovers() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val envelope = file.readBytes()
        val destination = HestiaSignOutDestination.SignIn
        assertTrue(store.beginSignOut(destination))
        keys.locked = true

        val reopened = store()
        assertEquals(HestiaInstallationSessionRead.Unavailable, reopened.readForSignOut())
        assertFalse(reopened.finishSignOut(session()))
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(destination), reopened.read())
        assertArrayEquals(envelope, file.readBytes())

        keys.locked = false
        assertTrue(reopened.finishSignOut(session()))
        assertEquals(HestiaInstallationSessionRead.Missing, reopened.read())
        // The caller has already queued or revoked the bearer of the session it signs out.
        assertTrue(reopened.pendingRevocations().isEmpty())
    }

    @Test
    fun anExplicitSignOutCanDiscardARecordBehindAnUnclassifiedKeystoreError() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val key = keys.key
        val failing = object : HestiaInstallationSessionKeys by keys {
            override fun current(): SecretKey? = throw KeyStoreException("Synthetic unclassified failure")
        }
        val stuck = HestiaInstallationSessionStore(folder.root, failing)
        assertTrue(stuck.beginSignOut(HestiaSignOutDestination.SignIn))
        assertEquals(HestiaInstallationSessionRead.Unavailable, stuck.readForSignOut())
        assertFalse(stuck.finishSignOut(session()))

        assertEquals(HestiaSignOutDiscard.Discarded, stuck.discardForSignOut())
        assertFalse(file.exists())
        assertEquals(HestiaInstallationSessionRead.Missing, stuck.read())
        assertEquals(HestiaInstallationSessionRead.Missing, store().read())
        // The key stays, so a later sign-in saves normally.
        assertEquals(key, keys.key)
        assertEquals(0, keys.deletions)
        assertTrue(store.save(session()))
    }

    @Test
    fun aSignOutLeavesNoRecordBehindEvenOfADifferentSessionAndQueuesItsBearer() = runTest {
        val store = store()
        val left = session(bearer = ReplacementBearer)
        assertTrue(store.save(left))
        assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))

        assertTrue(store.finishSignOut(session()))
        assertFalse(file.exists())
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(listOf(ReplacementBearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun aMarkerIsKeptWhileARecordOfAnySessionCannotBeDeleted() = runTest {
        val records = folder.newFolder()
        val markers = folder.newFolder()
        assertTrue(HestiaInstallationSessionStore(records, keys, markers).save(session()))
        val store = HestiaInstallationSessionStore(records, keys, markers)
        assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))
        assertTrue(records.setWritable(false, false))
        try {
            // A sign-out of another session, as of one held only in memory, cannot delete the record.
            assertFalse(store.finishSignOut(session(bearer = ReplacementBearer)))
            assertEquals(HestiaSignOutDiscard.Kept, store.discardForSignOut())
            assertTrue(File(markers, SignOutMarker).exists())
            assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
        } finally {
            records.setWritable(true, false)
        }
        assertTrue(store.finishSignOut(session(bearer = ReplacementBearer)))
        assertFalse(File(records, "hestia-installation-session.v1").exists())
        assertFalse(File(markers, SignOutMarker).exists())
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun aDifferentRecordWhoseBearerCannotBeQueuedIsKeptWithItsIntent() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))
        val record = file.readBytes()
        // The queue cannot be read or replaced while a non-empty folder stands in its place.
        val blocked = revocations.apply { assertTrue(mkdir()) }
        File(blocked, "synthetic").writeBytes(ByteArray(0))

        assertFalse(store.finishSignOut(session(bearer = ReplacementBearer)))
        assertEquals(HestiaSignOutDiscard.Kept, store.discardForSignOut())
        assertArrayEquals(record, file.readBytes())
        assertTrue(File(folder.root, SignOutMarker).exists())
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), store.read())
        assertFalse(store.save(session(bearer = ReplacementBearer)))

        assertTrue(blocked.deleteRecursively())
        store.queuedBeforeUnlink()
        assertTrue(store.finishSignOut(session(bearer = ReplacementBearer)))
        assertFalse(file.exists())
        assertFalse(File(folder.root, SignOutMarker).exists())
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        assertEquals(listOf(Bearer), store.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun aFailedRepairAndAFailedDeletionKeepTheIntentUntilStorageRecovers() = runTest {
        val records = folder.newFolder()
        val markers = folder.newFolder()
        val legacy = folder.newFolder()
        assertTrue(HestiaInstallationSessionStore(records, keys, markers).save(session()))
        File(legacy, SignOutMarker).writeBytes(byteArrayOf(1))
        // The repair cannot stage the marker, and the record cannot be deleted.
        val blocked = File(markers, "$SignOutMarker.tmp").apply { assertTrue(mkdir()) }
        File(blocked, "synthetic").writeBytes(ByteArray(0))
        assertTrue(records.setWritable(false, false))
        try {
            val store = HestiaInstallationSessionStore(records, keys, markers, legacy)
            // The legacy intent still counts where it is.
            val pending = HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn)
            assertEquals(pending, store.read())
            assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))
            // A sign-out of a different session can neither queue its bearer nor clear either marker.
            assertFalse(store.finishSignOut(session(bearer = ReplacementBearer)))
            assertEquals(HestiaSignOutDiscard.Kept, store.discardForSignOut())
            assertTrue(File(legacy, SignOutMarker).exists())
            assertTrue(File(records, "hestia-installation-session.v1").exists())
            // A restart cannot restore it either, and the drain still sees its bearer as live.
            assertEquals(pending, HestiaInstallationSessionStore(records, keys, markers, legacy).read())
            assertTrue(HestiaInstallationSessionStore(records, keys, markers, legacy).holdsBearer(Bearer))
        } finally {
            records.setWritable(true, false)
        }

        assertTrue(blocked.deleteRecursively())
        val recovered = HestiaInstallationSessionStore(records, keys, markers, legacy)
        assertEquals(HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), recovered.read())
        recovered.queuedBeforeUnlink(File(records, RevocationQueue))
        assertTrue(recovered.finishSignOut(session(bearer = ReplacementBearer)))
        assertFalse(File(records, "hestia-installation-session.v1").exists())
        assertFalse(File(legacy, SignOutMarker).exists())
        assertFalse(File(markers, SignOutMarker).exists())
        assertEquals(HestiaInstallationSessionRead.Missing, recovered.read())
        assertEquals(listOf(Bearer), recovered.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun savingRepairsAnAliasWhoseKeyCannotInitializeEncryption() = runTest {
        keys.key = SecretKeySpec(ByteArray(9), "AES")
        val store = store()

        assertTrue(store.save(session()))
        assertEquals(1, keys.deletions)
        assertEquals(1, keys.creations)
        assertSession(session(), store().restored())
    }

    @Test
    fun savingMakesOnlyOneRepairAttemptWhenReplacementIsAlsoUnusable() = runTest {
        val badKey = SecretKeySpec(ByteArray(9), "AES")
        var attempts = 0
        val unusableKeys = object : HestiaInstallationSessionKeys by keys {
            override fun getOrCreate(): SecretKey {
                attempts++
                return badKey
            }
        }
        val store = HestiaInstallationSessionStore(folder.root, unusableKeys)

        assertFalse(store.save(session()))
        assertEquals(2, attempts)
        assertEquals(1, keys.deletions)
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
    }

    @Test
    fun authenticatedMalformedRecordsAreRejectedWithoutClearingThem() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val malformed = mapOf(
            "invalid UTF-8" to byteArrayOf(0xc3.toByte(), 0x28),
            "invalid JSON" to "{".encodeToByteArray(),
            "non-object JSON" to "[]".encodeToByteArray(),
            "missing field" to "{}".encodeToByteArray(),
            "nested origin" to record(origin = JsonArray(emptyList())),
            "numeric actor" to record(actor = JsonPrimitive(123)),
            "boolean bearer" to record(token = JsonPrimitive(true)),
            "insecure origin" to record(origin = JsonPrimitive("http://hestia.example")),
            "noncanonical origin" to record(origin = JsonPrimitive("HTTPS://HESTIA.EXAMPLE:443/")),
            "oversized origin" to record(origin = JsonPrimitive("https://${"synthetic.".repeat(205)}hestia.example")),
            "oversized actor" to record(actor = JsonPrimitive("x".repeat(1_025))),
            "control character in actor" to record(actor = JsonPrimitive("synthetic\u0000actor")),
            "invalid bearer" to record(token = JsonPrimitive("invalid synthetic bearer")),
            "numeric write id" to record(write = JsonPrimitive(7)),
            "unknown field" to record(write = JsonPrimitive("synthetic-write"), extra = "synthetic"),
        )
        for ((description, plain) in malformed) {
            val envelope = sealRecord(plain)
            file.writeBytes(envelope)

            assertEquals(description, HestiaInstallationSessionRead.Corrupt, store.read())
            assertEquals(description, HestiaInstallationSessionRemoval.Unavailable, store.clearIfCurrent(session()))
            assertArrayEquals(description, envelope, file.readBytes())
        }
    }

    @Test
    fun keystoreProviderFailuresLeaveTheSessionAvailableAfterRecovery() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val saved = file.readBytes()

        val denied = KeyStoreException("Synthetic temporary failure")
        for (failure in listOf(
            ProviderException("Synthetic provider failure"),
            SecurityException("Synthetic denial"),
            InvalidKeyException("Synthetic wrapped denial", denied),
            UnrecoverableKeyException("Synthetic provider denial").apply { initCause(denied) },
        )) {
            val unavailableKeys = object : HestiaInstallationSessionKeys {
                override fun current(): SecretKey? = throw failure

                override fun getOrCreate(): SecretKey = throw failure

                override fun delete() = error("An unavailable key must stay in the store")
            }
            val unavailableStore = HestiaInstallationSessionStore(folder.root, unavailableKeys)
            assertEquals(HestiaInstallationSessionRead.Unavailable, unavailableStore.read())
            assertEquals(HestiaInstallationSessionRemoval.Unavailable, unavailableStore.clearIfCurrent(session()))
            assertFalse(unavailableStore.save(session(bearer = ReplacementBearer)))
            assertArrayEquals(saved, file.readBytes())
        }
        assertSession(session(), store().restored())
    }

    @Test
    fun interruptedOrFailedStagingPreservesTheCurrentRecord() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val first = file.readBytes()
        val replacement = session(bearer = ReplacementBearer)
        assertTrue(store.save(replacement))
        val latest = file.readBytes()
        assertFalse(first.copyOfRange(1, 13).contentEquals(latest.copyOfRange(1, 13)))

        staging.writeBytes(first)
        assertSession(replacement, store().restored())
        assertTrue(staging.delete())
        assertTrue(staging.mkdir())
        File(staging, "fixture").writeText("Synthetic obstruction")
        assertFalse(store().save(session(bearer = "third-synthetic-bearer")))
        assertArrayEquals(latest, file.readBytes())
        assertSession(replacement, store.restored())
    }

    @Test
    fun invalidInstallationBearerCannotReplaceTheVerifiedRecord() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val saved = file.readBytes()
        for (bearer in listOf("", "bearer with blanks", "bearer\r\nAuthorization", "x".repeat(2_049))) {
            assertFalse(store.save(session(bearer = bearer)))
            assertArrayEquals(saved, file.readBytes())
        }
        assertFalse(store.save(session(actor = " ")))
        assertArrayEquals(saved, file.readBytes())
        assertSession(session(), store.restored())
    }

    @Test
    fun concurrentStoresPublishACompleteBinding() = runTest {
        val old = session()
        val replacement = session(OtherOrigin, "second-fixture-actor", ReplacementBearer)
        val firstWrite = async { store().save(old) }
        val secondWrite = async { store().save(replacement) }
        assertTrue(firstWrite.await())
        assertTrue(secondWrite.await())

        val restored = store().restored()
        val expected = if (restored.bearerToken == old.bearerToken) old else replacement
        assertSession(expected, restored)
        assertEquals(1, keys.creations)
        assertFalse(staging.exists())
    }

    @Test
    fun canceledReplacementLeavesThePreviousSessionIntact() = runTest {
        assertTrue(store().save(session()))
        val saved = file.readBytes()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayedKeys = object : HestiaInstallationSessionKeys by keys {
            override fun getOrCreate(): SecretKey {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return keys.getOrCreate()
            }
        }
        val replacing = launch {
            HestiaInstallationSessionStore(folder.root, delayedKeys).save(session(bearer = ReplacementBearer))
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) })
            replacing.cancel()
        } finally {
            release.countDown()
        }
        replacing.join()

        assertTrue(replacing.isCancelled)
        assertArrayEquals(saved, file.readBytes())
        assertFalse(staging.exists())
        assertSession(session(), store().restored())
    }

    @Test
    fun installationAndReceiptDeviceEnvelopesAreSeparatedEvenWithTheSameTestKey() = runTest {
        val installation = store()
        val deviceStore = HestiaDeviceCredentialStore(folder.root, keys)
        val device = checkNotNull(HestiaDeviceCredential.fromExchange(session(), buildJsonObject {
            put("token", "synthetic-paired-device-bearer")
            put("actor", Actor)
            put("owner", Actor)
            put("owner_key", "b".repeat(43))
            put("scope", "receipts")
            put("token_id", "synthetic-pairing-slot")
            put("expires_at", "2035-01-02T03:04:05Z")
            put("issued_permissions", JsonArray(listOf(JsonPrimitive("budget.receipts.add"))))
        }))
        val deviceFile = File(folder.root, "hestia-device-credential.v1")

        assertTrue(installation.save(session()))
        assertTrue(deviceStore.save(device))
        val savedInstallation = file.readBytes()
        val savedDevice = deviceFile.readBytes()
        val deviceCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, checkNotNull(keys.key), GCMParameterSpec(128, savedInstallation, 1, 12))
            updateAAD("Vesta Hestia device credential v1".toByteArray(Charsets.UTF_8))
        }
        assertThrows(AEADBadTagException::class.java) {
            deviceCipher.doFinal(savedInstallation, 13, savedInstallation.size - 13)
        }
        assertSession(session(), installation.restored())
        assertEquals(device.token, (deviceStore.read(Origin, Actor) as HestiaDeviceCredentialRead.Found).credential.token)

        file.writeBytes(savedDevice)
        deviceFile.writeBytes(savedInstallation)
        assertEquals(HestiaInstallationSessionRead.Corrupt, installation.read())
        assertEquals(HestiaDeviceCredentialRead.Corrupt, deviceStore.read(Origin, Actor))
        file.writeBytes(savedInstallation)
        deviceFile.writeBytes(savedDevice)

        assertEquals(HestiaInstallationSessionRemoval.Cleared, installation.clearIfCurrent(session()))
        assertArrayEquals(savedDevice, deviceFile.readBytes())
        assertEquals(device.token, (deviceStore.read(Origin, Actor) as HestiaDeviceCredentialRead.Found).credential.token)
    }

    @Test
    fun queuedRevocationsAreSealedPersistedAndDroppedOneByOne() = runTest {
        val store = store()
        val other = session(origin = OtherOrigin, bearer = ReplacementBearer)
        assertTrue(store.queueRevocation(session()))
        assertTrue(store.queueRevocation(other))
        // Queuing the same session again keeps its one entry where it is, without rewriting the queue.
        val queue = revocations.readBytes()
        assertTrue(store.queueRevocation(session()))
        assertArrayEquals(queue, revocations.readBytes())

        val sealed = revocations.readBytes().decodeToString(throwOnInvalidSequence = false)
        assertFalse(sealed.contains(Bearer))
        assertFalse(sealed.contains(ReplacementBearer))
        val pending = store().pendingRevocations()
        assertEquals(2, pending.size)
        assertSession(session(), pending[0])
        assertSession(other, pending[1])

        assertTrue(store.dropRevocation(other))
        assertSession(session(), store().pendingRevocations().single())
        assertTrue(store.dropRevocation(session()))
        assertFalse(revocations.exists())
        assertTrue(store.pendingRevocations().isEmpty())
        // Revocations never touch the session record.
        assertEquals(HestiaInstallationSessionRead.Missing, store.read())
    }

    @Test
    fun theRevocationQueueKeepsOnlyTheNewestBearers() = runTest {
        val store = store()
        val sessions = (0..HestiaInstallationSessionStore.MaxRevocations).map { session(bearer = "synthetic-bearer-$it") }
        for (queued in sessions) assertTrue(store.queueRevocation(queued))

        val pending = store.pendingRevocations()
        assertEquals(HestiaInstallationSessionStore.MaxRevocations, pending.size)
        assertEquals(sessions.drop(1).map { it.bearerToken }, pending.map { it.bearerToken })
        assertFalse(store.queueRevocation(session(bearer = "invalid synthetic bearer")))
    }

    @Test
    fun aFullQueueEvictsTheOldestBearerThatIsNotLive() = runTest {
        val store = store()
        val stored = session(bearer = "synthetic-bearer-0")
        assertTrue(store.save(stored))
        val sessions = (0 until HestiaInstallationSessionStore.MaxRevocations).map { session(bearer = "synthetic-bearer-$it") }
        for (queued in sessions) assertTrue(store.queueRevocation(queued))

        // The stored record holds bearer 0 and the caller names bearer 1 live, so bearer 2 goes first.
        assertTrue(store.queueRevocation(session(bearer = "synthetic-bearer-new"), live = listOf("synthetic-bearer-1")))
        val pending = store.pendingRevocations().map { it.bearerToken }
        assertEquals(HestiaInstallationSessionStore.MaxRevocations, pending.size)
        assertFalse(pending.contains("synthetic-bearer-2"))
        assertTrue(pending.containsAll(listOf("synthetic-bearer-0", "synthetic-bearer-1", "synthetic-bearer-new")))
    }

    @Test
    fun aRevocationQueueThatCannotBeDecryptedIsDiscardedButAnUnavailableKeyKeepsIt() = runTest {
        val store = store()
        assertTrue(store.save(session()))
        val record = file.readBytes()
        assertTrue(store.queueRevocation(session()))
        val sealed = revocations.readBytes()

        keys.locked = true
        assertTrue(store.pendingRevocations().isEmpty())
        assertFalse(store.queueRevocation(session(bearer = ReplacementBearer)))
        assertFalse(store.dropRevocation(session()))
        assertArrayEquals(sealed, revocations.readBytes())
        keys.locked = false

        for (damaged in listOf(sealed.copyOf(10), sealed.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })) {
            revocations.writeBytes(damaged)
            assertTrue(store.pendingRevocations().isEmpty())
            assertFalse(revocations.exists())
        }
        revocations.writeBytes(sealRecord(record(), "Vesta Hestia installation revocations v1"))
        assertTrue(store.pendingRevocations().isEmpty())
        // A queue sealed for revocations is not a session record, and the record stays intact.
        file.writeBytes(sealed)
        assertEquals(HestiaInstallationSessionRead.Corrupt, store.read())
        file.writeBytes(record)
        assertSession(session(), store.restored())
    }

    private fun store() = HestiaInstallationSessionStore(folder.root, keys)

    /** Lets the record go only once the revocation [queue] holds a sealed bearer. */
    private fun HestiaInstallationSessionStore.queuedBeforeUnlink(queue: File = revocations) {
        unlink = {
            assertTrue("The bearer is queued before its record goes", queue.length() > 0)
            Files.deleteIfExists(it.toPath())
        }
    }

    private fun record(
        origin: JsonElement = JsonPrimitive(Origin.address),
        actor: JsonElement = JsonPrimitive(Actor),
        token: JsonElement = JsonPrimitive(Bearer),
        write: JsonElement? = null,
        extra: String? = null,
    ): ByteArray = buildJsonObject {
        put("origin", origin)
        put("actor", actor)
        put("token", token)
        if (write != null) put("write", write)
        if (extra != null) put(extra, JsonPrimitive("synthetic"))
    }.toString().encodeToByteArray()

    private fun sealRecord(plain: ByteArray, data: String = "Vesta Hestia installation session v1"): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, checkNotNull(keys.key))
            updateAAD(data.encodeToByteArray())
        }
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
    }

    private suspend fun HestiaInstallationSessionStore.restored(): HestiaSession =
        (read() as HestiaInstallationSessionRead.Found).session

    private fun assertSession(expected: HestiaSession, actual: HestiaSession) {
        assertEquals(expected.origin, actual.origin)
        assertEquals(expected.user, actual.user)
        assertEquals(expected.bearerToken, actual.bearerToken)
    }

    private class FixtureKeys(var key: SecretKey? = null) : HestiaInstallationSessionKeys, HestiaDeviceCredentialKeys {
        var creations = 0
        var deletions = 0
        var locked = false

        override fun current(): SecretKey? {
            if (locked) throw KeyStoreException("Synthetic unavailable key")
            return key
        }

        override fun getOrCreate(): SecretKey = current() ?: SecretKeySpec(ByteArray(32) { 0x11 }, "AES").also {
            key = it
            creations++
        }

        override fun delete() {
            key = null
            deletions++
        }

        companion object {
            val secondKey: SecretKey = SecretKeySpec(ByteArray(32) { 0x22 }, "AES")
        }
    }

    private companion object {
        const val SignOutMarker = "hestia-installation-sign-out.v1"
        const val RevocationQueue = "hestia-installation-revocations.v1"
        val Origin = checkNotNull(HestiaOrigin.parse("https://session.example.test"))
        val EquivalentOrigin = checkNotNull(HestiaOrigin.parse("HTTPS://SESSION.EXAMPLE.TEST:443/"))
        val OtherOrigin = checkNotNull(HestiaOrigin.parse("https://session.example.test:8443"))
        const val Actor = "synthetic-user"
        const val Bearer = "synthetic-installation-bearer/1+2="
        const val ReplacementBearer = "replacement-synthetic-bearer"

        fun session(origin: HestiaOrigin = Origin, actor: String = Actor, bearer: String = Bearer) =
            HestiaSession(origin, actor, bearer)
    }

    /** Not an Exception, so that nothing on the way out handles it. */
    private class KilledProcess : Error("Synthetic process death")
}
