package ie.klatt.vesta

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HestiaDevicePairingAttemptStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun canonicalScopedRecordsSurviveRecreationWithoutPlainAccountOrTokenIdentifiers() = runTest {
        val directory = folder.newFolder()
        val store = FileHestiaDevicePairingAttemptStore(directory)
        val lease = (store.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease
        lease.use { assertTrue(it.recordVerifiedSlot("synthetic-slot")) }

        val restored = FileHestiaDevicePairingAttemptStore(directory)
        val attempt = (restored.read(EquivalentOrigin, Actor) as HestiaPairingAttemptRead.Pending).attempt
        assertTrue(attempt.matches("synthetic-slot"))
        assertFalse(attempt.matches("second-slot"))
        assertEquals(HestiaPairingAttemptRead.Missing, restored.read(OtherOrigin, Actor))
        assertEquals(HestiaPairingAttemptRead.Missing, restored.read(Origin, "second-account"))
        directory.listFiles()!!.forEach {
            assertFalse(it.name.contains(Actor))
            assertFalse(it.name.contains("server.example.test"))
            assertFalse(it.readText().contains("synthetic-slot"))
        }
    }

    @Test
    fun leaseBlocksIdleClearAndAnOldNonceCannotClearASecondAttempt() = runTest {
        val directory = folder.newFolder()
        val store = FileHestiaDevicePairingAttemptStore(directory)
        val observer = FileHestiaDevicePairingAttemptStore(directory)
        val firstLease = (store.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease
        val first = firstLease.use {
            val pending = (observer.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt
            assertEquals(HestiaPairingAttemptStart.Pending, observer.start(Origin, Actor))
            assertEquals(HestiaPairingAttemptClear.Busy, observer.clearIfIdle(Origin, Actor, pending))
            assertEquals(HestiaPairingAttemptClear.Cleared, it.clear())
            pending
        }
        val secondLease = (store.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease
        secondLease.close()

        val second = (observer.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt
        assertNotEquals(first.id, second.id)
        assertEquals(HestiaPairingAttemptClear.NotCurrent, observer.clearIfIdle(Origin, Actor, first))
        assertEquals(HestiaPairingAttemptRead.Pending(second), observer.read(Origin, Actor))
        assertEquals(HestiaPairingAttemptClear.Cleared, observer.clearIfIdle(Origin, Actor, second))
        assertEquals(HestiaPairingAttemptRead.Missing, observer.read(Origin, Actor))
    }

    @Test
    fun damagedMarkersCannotBeOverwrittenOrReset() = runTest {
        val directory = folder.newFolder()
        val store = FileHestiaDevicePairingAttemptStore(directory)
        val lease = (store.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease
        lease.close()
        val expected = (store.read(Origin, Actor) as HestiaPairingAttemptRead.Pending).attempt
        val file = directory.listFiles()!!.single { !it.name.endsWith(".lock") }

        for (contents in listOf("invalid-id", "${expected.id}\ninvalid-digest", "x".repeat(102))) {
            file.writeText(contents)
            assertEquals(HestiaPairingAttemptRead.Unavailable, store.read(Origin, Actor))
            assertEquals(HestiaPairingAttemptStart.Unavailable, store.start(Origin, Actor))
            assertEquals(HestiaPairingAttemptClear.Unavailable, store.clearIfIdle(Origin, Actor, expected))
            assertEquals(contents, file.readText())
        }
    }

    @Test
    fun aVerifiedSlotCanBeRecordedAgainButCannotBeReplacedWithAnother() = runTest {
        val store = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val lease = (store.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease
        lease.use {
            assertTrue(it.recordVerifiedSlot("first-slot"))
            assertTrue(it.recordVerifiedSlot("first-slot"))
            assertFalse(it.recordVerifiedSlot("second-slot"))
            val known = store.read(Origin, Actor) as HestiaPairingAttemptRead.Pending
            assertTrue(known.attempt.matches("first-slot"))
            assertTrue(it.requireManualRecovery())
            val uncertain = store.read(Origin, Actor) as HestiaPairingAttemptRead.Pending
            assertFalse(uncertain.attempt.matches("first-slot"))
        }
        assertEquals(HestiaPairingAttemptClear.NotCurrent, lease.clear())
    }

    private companion object {
        const val Actor = "synthetic-account"
        val Origin = requireNotNull(HestiaOrigin.parse("https://server.example.test"))
        val EquivalentOrigin = requireNotNull(HestiaOrigin.parse("HTTPS://SERVER.EXAMPLE.TEST:443/"))
        val OtherOrigin = requireNotNull(HestiaOrigin.parse("https://other.example.test"))
    }
}
