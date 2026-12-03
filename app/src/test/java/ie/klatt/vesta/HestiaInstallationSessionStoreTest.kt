package ie.klatt.vesta

import java.io.File
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(HestiaInstallationSessionRead.Unavailable, store.read())
        assertEquals(HestiaInstallationSessionRemoval.Unavailable, store.clearIfCurrent(session()))
        keys.key = originalKey
        keys.locked = true
        assertEquals(HestiaInstallationSessionRead.Unavailable, store.read())
        assertFalse(store.save(session(bearer = ReplacementBearer)))
        assertArrayEquals(envelope, file.readBytes())
        assertEquals(1, keys.creations)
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

    private fun store() = HestiaInstallationSessionStore(folder.root, keys)

    private suspend fun HestiaInstallationSessionStore.restored(): HestiaSession =
        (read() as HestiaInstallationSessionRead.Found).session

    private fun assertSession(expected: HestiaSession, actual: HestiaSession) {
        assertEquals(expected.origin, actual.origin)
        assertEquals(expected.user, actual.user)
        assertEquals(expected.bearerToken, actual.bearerToken)
    }

    private class FixtureKeys(var key: SecretKey? = null) : HestiaInstallationSessionKeys, HestiaDeviceCredentialKeys {
        var creations = 0
        var locked = false

        override fun current(): SecretKey? {
            if (locked) throw KeyStoreException("Synthetic unavailable key")
            return key
        }

        override fun getOrCreate(): SecretKey = current() ?: SecretKeySpec(ByteArray(32) { 0x11 }, "AES").also {
            key = it
            creations++
        }

        companion object {
            val secondKey: SecretKey = SecretKeySpec(ByteArray(32) { 0x22 }, "AES")
        }
    }

    private companion object {
        val Origin = checkNotNull(HestiaOrigin.parse("https://session.example.test"))
        val EquivalentOrigin = checkNotNull(HestiaOrigin.parse("HTTPS://SESSION.EXAMPLE.TEST:443/"))
        val OtherOrigin = checkNotNull(HestiaOrigin.parse("https://session.example.test:8443"))
        const val Actor = "synthetic-user"
        const val Bearer = "synthetic-installation-bearer/1+2="
        const val ReplacementBearer = "replacement-synthetic-bearer"

        fun session(origin: HestiaOrigin = Origin, actor: String = Actor, bearer: String = Bearer) =
            HestiaSession(origin, actor, bearer)
    }
}
