package ie.klatt.vesta

import java.io.File
import java.security.KeyStoreException
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HestiaDeviceCredentialStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val otherOrigin = checkNotNull(HestiaOrigin.parse("https://elsewhere.example"))
    private val actor = "fixture-user"
    private val session = HestiaSession(origin, actor, "synthetic-installation-bearer")
    private val expiry = "2030-04-04T09:30:45.123Z"
    private val tokenId = "fixture-slot:ledger/α-v2"
    private val keys = FixtureKeys()
    private val file get() = File(folder.root, "hestia-device-credential.v1")
    private val staging get() = File(folder.root, "hestia-device-credential.v1.tmp")

    @Test
    fun exchangeAcceptsOpaqueDeviceCredentialsAndRejectsSessionBearerOrActorMismatch() {
        val device = credential()
        assertEquals(HestiaDeviceScope.Device, device.scope)
        assertEquals(tokenId, device.tokenId)
        assertEquals(Instant.parse(expiry), device.expiresAt)
        assertTrue(device.issuedPermissions.contains("budget.future"))
        assertFalse(device.toString().contains(device.token))
        assertNull(HestiaDeviceCredential.fromExchange(HestiaSession(origin, "wrong-user", session.bearerToken), reply()))

        val delegatedReply = reply(
            owner = "fixture-owner",
            scope = "receipts",
            permissions = listOf("budget.receipts.add"),
        )
        val delegated = HestiaDeviceCredential.fromExchange(session, delegatedReply)
        assertEquals(HestiaDeviceScope.Receipts, delegated?.scope)
        assertEquals("fixture-owner", delegated?.owner)
        val delegatedDevice = HestiaDeviceCredential.fromExchange(session, reply(owner = "fixture-owner"))
        assertEquals(HestiaDeviceScope.Device, delegatedDevice?.scope)
        assertEquals("fixture-owner", delegatedDevice?.owner)
        assertNull(HestiaDeviceCredential.fromExchange(session, reply(scope = "receipts")))
    }

    @Test
    fun exchangeRejectsMalformedRequiredFields() {
        val invalid = mapOf(
            "token" to JsonPrimitive(session.bearerToken),
            "actor" to JsonPrimitive(" "),
            "owner" to JsonPrimitive(true),
            "owner_key" to JsonPrimitive("noncanonical"),
            "scope" to JsonPrimitive(""),
            "token_id" to JsonPrimitive(" "),
            "expires_at" to JsonPrimitive("2030-04-04"),
            "issued_permissions" to JsonArray(listOf(JsonPrimitive(true))),
        )
        val good = reply()
        invalid.forEach { (field, value) ->
            assertNull(HestiaDeviceCredential.fromExchange(session, JsonObject(good + (field to value))))
            assertNull(HestiaDeviceCredential.fromExchange(session, JsonObject(good - field)))
        }
        listOf("", "bearer\r\nAuthorization", "bearer value", "x".repeat(2_049)).forEach { token ->
            assertNull(HestiaDeviceCredential.fromExchange(session, JsonObject(good + ("token" to JsonPrimitive(token)))))
        }
        val futureScope = HestiaDeviceCredential.fromExchange(
            session,
            JsonObject(good + ("scope" to JsonPrimitive("future_scope"))),
        )
        assertEquals(HestiaDeviceScope.Unknown, futureScope?.scope)
    }

    @Test
    fun encryptedRecordRoundTripsOnlyForMatchingOriginAndActor() = runTest {
        val store = store()
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(origin, actor))
        assertEquals(0, keys.creations)
        val original = credential()
        assertTrue(store.save(original))
        val encrypted = file.readBytes().toString(Charsets.UTF_8)
        assertFalse(encrypted.contains(original.token))
        assertFalse(encrypted.contains(origin.address))
        assertFalse(encrypted.contains(actor))

        val restored = (store().read(origin, actor) as HestiaDeviceCredentialRead.Found).credential
        assertEquals(original.token, restored.token)
        assertEquals(original.origin, restored.origin)
        assertEquals(original.actor, restored.actor)
        assertEquals(original.owner, restored.owner)
        assertEquals(original.ownerKey, restored.ownerKey)
        assertEquals(original.tokenId, restored.tokenId)
        assertEquals(original.expiresAt, restored.expiresAt)
        assertEquals(original.scope, restored.scope)
        assertEquals(original.issuedPermissions, restored.issuedPermissions)
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(otherOrigin, actor))
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(origin, "wrong-user"))
        assertEquals(1, keys.creations)
    }

    @Test
    fun everySaveUsesFreshEncryptionAndInterruptedStagingNeverOverridesTheRecord() = runTest {
        val store = store()
        val original = credential()
        assertTrue(store.save(original))
        val first = file.readBytes()
        assertTrue(store.save(original))
        val second = file.readBytes()
        assertFalse(first.copyOfRange(1, 13).contentEquals(second.copyOfRange(1, 13)))
        staging.writeBytes(first)
        assertEquals(original.token, (store.read(origin, actor) as HestiaDeviceCredentialRead.Found).credential.token)

        val replacement = credential(3)
        assertTrue(store.save(replacement))
        assertEquals(replacement.token, (store.read(origin, actor) as HestiaDeviceCredentialRead.Found).credential.token)
        assertFalse(staging.exists())
        staging.writeBytes(first)
        assertTrue(store.clear())
        assertFalse(file.exists())
        assertFalse(staging.exists())
        assertTrue(store.clear())
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(origin, actor))
    }

    @Test
    fun damageAndKeystoreFailuresRemainDistinctFromAnUnpairedDevice() = runTest {
        val store = store()
        val original = credential()
        assertTrue(store.save(original))
        val saved = file.readBytes()
        file.writeBytes(saved.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        assertEquals(HestiaDeviceCredentialRead.Corrupt, store.read(origin, actor))
        file.writeBytes(saved.copyOf(10))
        assertEquals(HestiaDeviceCredentialRead.Corrupt, store.read(origin, actor))
        file.writeBytes(saved.copyOf().apply { this[0] = 2 })
        assertEquals(HestiaDeviceCredentialRead.Corrupt, store.read(origin, actor))
        file.writeBytes(ByteArray(16 * 1024 + 1))
        assertEquals(HestiaDeviceCredentialRead.Corrupt, store.read(origin, actor))
        file.writeBytes(saved)

        val oversizedReply = reply(permissions = listOf("budget.view", "future".repeat(4_000)))
        val oversized = checkNotNull(HestiaDeviceCredential.fromExchange(session, oversizedReply))
        assertFalse(store.save(oversized))
        assertArrayEquals(saved, file.readBytes())
        keys.unavailable = true
        assertEquals(HestiaDeviceCredentialRead.Unavailable, store.read(origin, actor))
        assertFalse(store.save(credential(3)))
        assertArrayEquals(saved, file.readBytes())
        keys.unavailable = false
        keys.key = null
        assertEquals(HestiaDeviceCredentialRead.Unavailable, store.read(origin, actor))
        assertEquals(1, keys.creations)
    }

    @Test
    fun aStagingFailureLeavesThePreviousRecordAndClearStillRemovesTheActiveFile() = runTest {
        val store = store()
        assertTrue(store.save(credential()))
        val original = file.readBytes()
        assertTrue(staging.mkdir())
        File(staging, "fixture").writeText("forced storage failure")

        assertFalse(store.save(credential(3)))
        assertArrayEquals(original, file.readBytes())
        assertFalse(store.clear())
        assertFalse(file.exists())
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(origin, actor))
    }

    @Test
    fun simultaneousInstancesWriteCompleteRecords() = runTest {
        val first = credential()
        val second = credential(3)
        val writeFirst = async { store().save(first) }
        val writeSecond = async { store().save(second) }
        assertTrue(writeFirst.await())
        assertTrue(writeSecond.await())
        val restored = (store().read(origin, actor) as HestiaDeviceCredentialRead.Found).credential
        assertTrue(restored.token == first.token || restored.token == second.token)
        assertEquals(1, keys.creations)
        assertFalse(staging.exists())
    }

    @Test
    fun lateRevocationDoesNotClearAnotherBindingOrARotatedBearerInTheSameSlot() = runTest {
        val store = store()
        val original = credential()
        val rotated = credential(3)
        assertEquals(original.tokenId, rotated.tokenId)
        assertTrue(store.save(rotated))
        assertEquals(HestiaDeviceCredentialRemoval.DifferentCredential, store().clearIfCurrent(original))
        assertEquals(rotated.token, (store.read(origin, actor) as HestiaDeviceCredentialRead.Found).credential.token)

        val credentialOnAnotherOrigin = checkNotNull(
            HestiaDeviceCredential.fromExchange(HestiaSession(otherOrigin, actor, session.bearerToken), reply()),
        )
        val actorName = "another-fixture-user"
        val anotherActor = HestiaSession(origin, actorName, session.bearerToken)
        val credentialForAnotherActor = checkNotNull(
            HestiaDeviceCredential.fromExchange(
                anotherActor,
                JsonObject(reply() + mapOf("actor" to JsonPrimitive(actorName), "owner" to JsonPrimitive(actorName))),
            ),
        )
        listOf(credentialOnAnotherOrigin, credentialForAnotherActor).forEach { different ->
            assertTrue(store.save(different))
            val saved = file.readBytes()
            assertEquals(HestiaDeviceCredentialRemoval.DifferentCredential, store.clearIfCurrent(original))
            assertArrayEquals(saved, file.readBytes())
            assertEquals(HestiaDeviceCredentialRemoval.Cleared, store.clearIfCurrent(different))
            assertEquals(HestiaDeviceCredentialRemoval.Missing, store.clearIfCurrent(different))
        }
    }

    @Test
    fun compareAndRemovePreservesUnreadableRecords() = runTest {
        val credential = credential()
        val store = store()
        assertTrue(store.save(credential))
        val encrypted = file.readBytes()
        keys.unavailable = true
        assertEquals(HestiaDeviceCredentialRemoval.Unavailable, store.clearIfCurrent(credential))
        assertArrayEquals(encrypted, file.readBytes())
        keys.unavailable = false
        val damaged = encrypted.copyOf(10)
        file.writeBytes(damaged)
        assertEquals(HestiaDeviceCredentialRemoval.Unavailable, store.clearIfCurrent(credential))
        assertArrayEquals(damaged, file.readBytes())
    }

    @Test
    fun initialSaveIsAtomicAcrossBindingsAndAnExactRetryIsIdempotent() = runTest {
        val first = credential()
        val second = checkNotNull(
            HestiaDeviceCredential.fromExchange(HestiaSession(otherOrigin, actor, session.bearerToken), reply()),
        )
        val store = store()
        assertEquals(HestiaDeviceCredentialAvailability.Empty, store.availability())
        val firstWrite = async { store().saveIfEmpty(first) }
        val secondWrite = async { store().saveIfEmpty(second) }
        val results = listOf(firstWrite.await(), secondWrite.await())
        assertEquals(setOf(HestiaDeviceCredentialSave.Saved, HestiaDeviceCredentialSave.DifferentCredential), results.toSet())
        val winner = if (results.first() == HestiaDeviceCredentialSave.Saved) first else second
        val loser = if (winner == first) second else first
        val saved = file.readBytes()
        assertEquals(HestiaDeviceCredentialAvailability.Present, store.availability())
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(loser.origin, actor))
        assertEquals(HestiaDeviceCredentialSave.AlreadyInstalled, store.saveIfEmpty(winner))
        assertEquals(HestiaDeviceCredentialSave.DifferentCredential, store.saveIfEmpty(loser))
        assertArrayEquals(saved, file.readBytes())
    }

    @Test
    fun anUnreadableVaultCannotBeUsedForInitialPairing() = runTest {
        val store = store()
        assertTrue(store.save(credential()))
        val existing = file.readBytes()
        val replacement = credential(3)

        keys.unavailable = true
        assertEquals(HestiaDeviceCredentialAvailability.Unavailable, store.availability())
        assertEquals(HestiaDeviceCredentialSave.Unavailable, store.saveIfEmpty(replacement))
        assertArrayEquals(existing, file.readBytes())
        keys.unavailable = false

        val damaged = existing.copyOf(10)
        file.writeBytes(damaged)
        assertEquals(HestiaDeviceCredentialAvailability.Unavailable, store.availability())
        assertEquals(HestiaDeviceCredentialSave.Unavailable, store.saveIfEmpty(replacement))
        assertArrayEquals(damaged, file.readBytes())
    }

    @Test
    fun emptyPreflightVerifiesTheWriteKeyOnlyWhenAsked() = runTest {
        val store = store()
        keys.unavailable = true
        assertEquals(HestiaDeviceCredentialAvailability.Empty, store.availability())
        assertEquals(HestiaDeviceCredentialAvailability.Unavailable, store.availability(verifyWritable = true))
        assertEquals(0, keys.creations)

        keys.unavailable = false
        assertEquals(HestiaDeviceCredentialAvailability.Empty, store.availability(verifyWritable = true))
        assertEquals(1, keys.creations)
        assertFalse(file.exists())
        assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(credential()))
        assertEquals(1, keys.creations)
    }

    @Test
    fun replaceIfCurrentDistinguishesMissingDifferentAndUnreadableRecords() = runTest {
        val empty = store(folder.newFolder())
        val replacement = credential(4)
        assertEquals(HestiaDeviceCredentialSave.Saved, empty.replaceIfCurrent(credential(3), replacement))
        val stored = empty.read(origin, actor) as HestiaDeviceCredentialRead.Found
        assertEquals(replacement.token, stored.credential.token)
        assertEquals(HestiaDeviceCredentialSave.AlreadyInstalled, empty.replaceIfCurrent(credential(3), replacement))

        val occupiedDir = folder.newFolder()
        val occupied = store(occupiedDir)
        val current = credential(2)
        assertEquals(HestiaDeviceCredentialSave.Saved, occupied.saveIfEmpty(current))
        assertEquals(HestiaDeviceCredentialSave.DifferentCredential, occupied.replaceIfCurrent(credential(3), credential(4)))
        assertEquals(current.token, (occupied.read(origin, actor) as HestiaDeviceCredentialRead.Found).credential.token)

        val credentialFile = File(occupiedDir, "hestia-device-credential.v1")
        credentialFile.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(HestiaDeviceCredentialSave.Unavailable, occupied.replaceIfCurrent(current, credential(4)))
        assertArrayEquals(byteArrayOf(1, 2, 3), credentialFile.readBytes())

        val lockedDir = folder.newFolder()
        assertEquals(HestiaDeviceCredentialSave.Saved, store(lockedDir).saveIfEmpty(credential()))
        val locked = HestiaDeviceCredentialStore(lockedDir, object : HestiaDeviceCredentialKeys {
            override fun current(): SecretKey? = null
            override fun getOrCreate(): SecretKey = SecretKeySpec(ByteArray(32) { 9 }, "AES")
        })
        assertEquals(HestiaDeviceCredentialSave.Unavailable, locked.replaceIfCurrent(credential(), credential(3)))
    }

    @Test
    fun pendingRevocationsKeepEveryEntryThatFitsAndRefuseTheRest() = runTest {
        val queue = store(folder.newFolder())
        val short = (2..7).map { credential(it.toByte()) }
        short.forEach { assertTrue(queue.enqueueRevocation(it)) }
        assertEquals(short.map { it.token }.toSet(), queue.pendingRevocations().map { it.token }.toSet())
        assertTrue(queue.enqueueRevocation(short.first()))
        assertEquals(short.map { it.token }.toSet(), queue.pendingRevocations().map { it.token }.toSet())
        assertTrue(queue.dropRevocation(credential(9)))
        assertEquals(short.map { it.token }.toSet(), queue.pendingRevocations().map { it.token }.toSet())

        val bulk = store(folder.newFolder())
        val kept = mutableListOf<String>()
        var refused: String? = null
        for (index in 0..40) {
            val token = "b".repeat(2_040) + index.toString().padStart(4, '0')
            val credential = checkNotNull(HestiaDeviceCredential.fromExchange(session, JsonObject(reply() + mapOf(
                "token" to JsonPrimitive(token),
                "token_id" to JsonPrimitive("bulk-$index"),
            ))))
            if (bulk.enqueueRevocation(credential)) kept += credential.tokenId else {
                refused = credential.tokenId
                break
            }
        }
        val pending = bulk.pendingRevocations().map { it.tokenId }
        assertEquals(kept, pending)
        assertTrue(kept.size > 5)
        assertFalse(pending.contains(checkNotNull(refused)))
        assertTrue(bulk.dropRevocation(checkNotNull(HestiaDeviceCredential.fromExchange(session, JsonObject(reply() + mapOf(
            "token" to JsonPrimitive("c".repeat(32)),
            "token_id" to JsonPrimitive(refused),
        ))))))
        assertEquals(kept, bulk.pendingRevocations().map { it.tokenId })
    }

    @Test
    fun unreadableRevocationEnvelopesAreNotTreatedAsAnEmptyQueue() = runTest {
        val queue = store()
        assertTrue(queue.save(credential()))
        val revocations = File(folder.root, "hestia-device-revocations.v1")
        val garbage = byteArrayOf(1) + ByteArray(12) + ByteArray(16) { 3 }
        revocations.writeBytes(garbage)
        assertTrue(queue.pendingRevocations().isEmpty())
        assertFalse(queue.enqueueRevocation(credential(3)))
        assertFalse(queue.dropRevocation(credential(3)))
        assertArrayEquals(garbage, revocations.readBytes())

        val key = checkNotNull(keys.key)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD("Vesta Hestia device revocations v1".toByteArray())
        val encrypted = cipher.doFinal("not-json".toByteArray())
        revocations.writeBytes(byteArrayOf(1) + cipher.iv + encrypted)
        assertTrue(queue.pendingRevocations().isEmpty())
        assertFalse(queue.enqueueRevocation(credential(4)))
        assertTrue(revocations.exists())
    }

    private fun store(directory: File = folder.root) = HestiaDeviceCredentialStore(directory, keys)

    private fun credential(tokenByte: Byte = 2): HestiaDeviceCredential =
        checkNotNull(HestiaDeviceCredential.fromExchange(session, reply(tokenByte = tokenByte)))

    private fun reply(
        owner: String = actor,
        scope: String = "device",
        permissions: List<String> = listOf("budget.view", "budget.future"),
        tokenByte: Byte = 2,
    ): JsonObject = buildJsonObject {
        put("token", "future-token/" + fixtureKey(tokenByte) + ".v2=")
        put("token_id", tokenId)
        put("actor", actor)
        put("owner", owner)
        put("owner_key", "_".repeat(43))
        put("scope", scope)
        put("expires_at", expiry)
        put("issued_permissions", JsonArray(permissions.map(::JsonPrimitive)))
    }

    private fun fixtureKey(value: Byte): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { value })

    private class FixtureKeys : HestiaDeviceCredentialKeys {
        var unavailable = false
        var creations = 0
        var key: SecretKey? = null

        override fun current(): SecretKey? {
            if (unavailable) throw KeyStoreException("Synthetic failure")
            return key
        }

        override fun getOrCreate(): SecretKey = current() ?: SecretKeySpec(ByteArray(32) { 4 }, "AES").also {
            creations++
            key = it
        }
    }
}
