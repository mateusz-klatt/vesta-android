package ie.klatt.vesta

import java.io.File
import java.security.KeyStoreException
import java.security.ProviderException
import java.time.Instant
import java.util.Base64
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
    private val disk = FaultyDisk()
    /** The installed record, and the single one of earlier versions. */
    private val file get() = installedRecord(folder.root)
    private val olderFile get() = File(folder.root, "hestia-device-credential.v1")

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
        val installed = checkNotNull(file.parentFile)
        val staging = File(installed, file.name + ".tmp")
        staging.writeBytes(first)
        File(installed, "active-ref.tmp").writeText("synthetic interrupted reference")
        assertEquals(original.token, found(restarted().read(origin, actor)).token)

        val replacement = credential(3)
        assertTrue(store.save(replacement))
        assertEquals(replacement.token, found(store.read(origin, actor)).token)
        assertFalse(staging.exists())
        // Only the current install is left, whatever an interrupted one staged.
        File(installed, file.name + ".tmp").writeBytes(first)
        assertEquals(HestiaDeviceCredentialRemoval.Cleared, store.clearIfCurrent(replacement))
        assertEquals(HestiaDeviceCredentialRemoval.Missing, store.clearIfCurrent(replacement))
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(origin, actor))
        assertEquals(listOf("migration-complete"), installed.list().orEmpty().toList())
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
        file.writeBytes(saved.copyOf().apply { this[0] = 3 })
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
    fun aFailedWriteLeavesThePreviousInstallAndAnInterruptedClearIsFinishedLater() = runTest {
        val store = store()
        val original = credential()
        assertTrue(store.save(original))
        for (target in listOf("record-", "active-ref")) {
            disk.refuse(DiskStep.Write) { it.name.startsWith(target) }
            assertFalse(store.save(credential(3)))
            assertEquals(original.token, found(store.readInstalled()).token)
            disk.heal()
            assertEquals(original.token, found(restarted().readInstalled()).token)
        }

        // The reference goes first, so what is left of the install is never read again.
        val record = file
        disk.refuse(DiskStep.Remove) { it == record }
        assertEquals(HestiaDeviceCredentialRemoval.Unavailable, store.clearIfCurrent(original))
        assertTrue(record.exists())
        disk.heal()
        assertEquals(HestiaDeviceCredentialRead.Missing, restarted().readInstalled())
        assertFalse(record.exists())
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
        assertEquals(1, checkNotNull(file.parentFile).list().orEmpty().count { it.startsWith("record-") })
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
    fun oneCorruptRevocationIsSetAsideAndTheReadableOnesStillGo() = runTest {
        val store = store()
        val first = credential(5)
        val second = credential(6)
        val queue = File(folder.root, "hestia-device-revocations.v1")
        assertTrue(store.queueRevocation(first))
        val damaged = checkNotNull(queue.listFiles()).single()
        assertTrue(store.queueRevocation(second))
        damaged.writeBytes(damaged.readBytes().copyOf(10))

        val pending = store.readRevocations()
        assertTrue(pending.complete)
        assertEquals(listOf(second.token), pending.credentials.map { it.token })
        // The damaged entry is quarantined, so later runs neither read nor retry it.
        assertFalse(damaged.exists())
        assertEquals(1, checkNotNull(queue.listFiles()).count { it.name.endsWith(".corrupt") })
        assertEquals(listOf(second.token), store.readRevocations().credentials.map { it.token })

        keys.unavailable = true
        assertFalse(store.readRevocations().complete)
    }

    @Test
    fun anExpiredRecordFreesTheSlotAndAFreshPairKeepsItsIdentityForTheOwner() = runTest {
        val store = store()
        val expired = credential(2)
        assertTrue(store.save(expired))
        assertEquals(HestiaDeviceCredentialAvailability.Present, store.availability())
        assertTrue(store.markExpired(origin, expired.token))
        assertEquals(HestiaDeviceCredentialAvailability.Empty, store.availability(verifyWritable = true))

        val replacement = credential(3)
        assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(replacement))
        val installed = (store.read(origin, actor) as HestiaDeviceCredentialRead.Found).credential
        assertEquals(replacement.token, installed.token)
        assertFalse(installed.expired)
        val retired = store.readExpiredSlots().single()
        assertEquals(expired.tokenId, retired.tokenId)
        assertTrue(retired.expired)
        assertEquals(HestiaDeviceCredentialAvailability.Present, store.availability())
    }

    @Test
    fun aRecordQueuedForRevocationIsNoLongerUsedAndCanBeReplaced() = runTest {
        val store = store()
        val leaving = credential(2)
        assertTrue(store.save(leaving))
        assertTrue(store.queueRevocation(leaving))
        assertEquals(HestiaDeviceCredentialRead.Missing, store.read(origin, actor))
        assertEquals(HestiaDeviceCredentialRead.Missing, store.readInstalled())
        assertEquals(HestiaDeviceCredentialAvailability.Empty, store.availability())

        val next = credential(3)
        assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(next))
        assertEquals(next.token, (store.readInstalled() as HestiaDeviceCredentialRead.Found).credential.token)
        // The worker's confirmation for the old bearer cannot remove its successor.
        assertEquals(HestiaDeviceCredentialRemoval.DifferentCredential, store.clearIfCurrent(leaving))
    }

    @Test
    fun theSignedOutTokenStaysHiddenAndQueuedWhateverHappensToOtherQueueFiles() = runTest {
        val store = store()
        val leaving = credential(2)
        val stranded = credential(3)
        val queue = File(folder.root, "hestia-device-revocations.v1")
        assertTrue(store.queueRevocation(stranded))
        val damaged = checkNotNull(queue.listFiles()).single()
        assertTrue(store.save(leaving))
        assertTrue(store.queueRevocation(leaving))
        damaged.writeBytes(ByteArray(10))

        // The installed record is its own queue entry, so a lost queue file can neither revive nor forget it.
        repeat(2) {
            val pending = store.readRevocations()
            assertEquals(listOf(leaving.token), pending.credentials.map { it.token })
            assertEquals(HestiaDeviceCredentialRead.Missing, store.readInstalled())
        }
        assertTrue(queue.deleteRecursively())
        assertEquals(HestiaDeviceCredentialRead.Missing, store().readInstalled())
        assertEquals(listOf(leaving.token), store().readRevocations().credentials.map { it.token })
        // A rotation that settles late cannot bring it back either.
        assertFalse(store.replaceIfCurrent(leaving, credential(4)))

        assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(credential(5)))
        assertEquals(listOf(leaving.token), store.readRevocations().credentials.map { it.token })
    }

    @Test
    fun anUnreadableQueueEntryLeavesTheRestToDrainAndTheQueueIncomplete() = runTest {
        val store = store()
        val queued = credential(2)
        assertTrue(store.queueRevocation(queued))
        val queue = File(folder.root, "hestia-device-revocations.v1")
        // Opening a directory as a record is a deterministic IOException.
        val unreadable = File(queue, "0".repeat(64) + ".revoke")
        assertTrue(unreadable.mkdir())

        val pending = store.readRevocations()
        assertEquals(listOf(queued.token), pending.credentials.map { it.token })
        assertFalse(pending.complete)
        assertTrue(unreadable.exists())

        assertTrue(unreadable.delete())
        assertTrue(store.readRevocations().complete)
        assertTrue(queue.deleteRecursively())
        assertTrue(queue.createNewFile())
        assertFalse(store.readRevocations().complete)
    }

    @Test
    fun everyExpiredSlotIsKeptByOriginOwnerAndSlot() = runTest {
        val store = store()
        val elsewhere = checkNotNull(
            HestiaDeviceCredential.fromExchange(HestiaSession(otherOrigin, actor, session.bearerToken), reply()),
        )
        val here = credential(3)
        val nowhere = checkNotNull(
            HestiaDeviceCredential.fromExchange(session, JsonObject(reply() + ("token_id" to JsonPrimitive("slot-two")))),
        )
        // Two replacements in a row keep both slots.
        for (expiring in listOf(elsewhere, here)) {
            assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(expiring))
            assertTrue(store.expire(expiring))
        }
        assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(credential(5)))
        // One that is not the installed record is kept as well.
        assertTrue(store.expire(nowhere))
        assertTrue(store.expire(nowhere))
        val slots = store.readExpiredSlots()
        assertEquals(
            setOf(otherOrigin to tokenId, origin to tokenId, origin to "slot-two"),
            slots.map { it.origin to it.tokenId }.toSet(),
        )
        assertEquals(3, slots.size)
        assertTrue(slots.all { it.expired })
        assertTrue(store.readInstalled() is HestiaDeviceCredentialRead.Found)

        keys.unavailable = true
        assertFalse(store.expire(here))
    }

    @Test
    fun aCorruptRecordIsDiscardedButAReadableOrLockedOneIsKept() = runTest {
        val store = store()
        assertTrue(store.discardCorrupt())
        assertTrue(store.save(credential()))
        assertFalse(store.discardCorrupt())
        assertTrue(file.exists())

        keys.unavailable = true
        assertFalse(store.discardCorrupt())
        assertTrue(file.exists())
        keys.unavailable = false

        val record = file
        record.writeBytes(record.readBytes().copyOf(10))
        assertTrue(store.discardCorrupt())
        assertFalse(record.exists())
        assertEquals(HestiaDeviceCredentialRead.Missing, store.readInstalled())
    }

    @Test
    fun aCorruptRecordOfAnEarlierVersionIsNeverDeletedWithoutAnInstallToCompare() = runTest {
        olderFile.writeBytes(ByteArray(10))
        // Without a key nothing is proven about the bytes.
        assertEquals(HestiaDeviceCredentialRead.Unavailable, store().readInstalled())
        keys.getOrCreate()
        assertEquals(HestiaDeviceCredentialRead.Corrupt, store().readInstalled())
        assertFalse(store().discardCorrupt())
        assertTrue(olderFile.exists())
        assertEquals(HestiaDeviceCredentialAvailability.Unavailable, store().availability())
    }

    @Test
    fun olderRecordMovesToTheCurrentKeyAtAnUnlockedReadAndThenOpensWhileLocked() = runTest {
        val original = credential()
        writeOlderRecord(original)
        keys.lockedWith = KeyStoreException("Synthetic locked device")
        assertEquals(HestiaDeviceCredentialRead.Unavailable, store().readInstalled())
        assertFalse(store().discardCorrupt())
        assertEquals(1.toByte(), olderFile.readBytes()[0])

        keys.lockedWith = null
        assertEquals(original.token, found(store().readInstalled()).token)
        assertEquals(2.toByte(), file.readBytes()[0])
        assertFalse(olderFile.exists())

        keys.lockedWith = KeyStoreException("Synthetic locked device")
        val restored = found(store().read(origin, actor))
        assertEquals(original.token, restored.token)
        assertEquals(original.tokenId, restored.tokenId)
        assertEquals(original.issuedPermissions, restored.issuedPermissions)
        assertFalse(restored.revoking)
        assertFalse(restored.expired)
    }

    @Test
    fun olderRecordIsKeptAsItIsUntilItCanBeMovedCompletely() = runTest {
        val original = credential()
        writeOlderRecord(original)
        val older = olderFile.readBytes()
        for (failure in listOf(KeyStoreException("Synthetic failure"), ProviderException("Synthetic failure"))) {
            keys.creationFailure = failure
            assertEquals(HestiaDeviceCredentialRead.Unavailable, store().readInstalled())
            assertArrayEquals(older, olderFile.readBytes())
        }
        keys.creationFailure = null
        disk.refuse(DiskStep.Write) { it.name.startsWith("record-") }
        assertEquals(HestiaDeviceCredentialRead.Unavailable, store().readInstalled())
        // By now sealed with the newer key, in place.
        assertTrue(olderFile.exists())

        disk.heal()
        assertEquals(original.token, found(store().readInstalled()).token)
        assertEquals(2.toByte(), file.readBytes()[0])
    }

    @Test
    fun olderRecordWithoutItsKeyIsUnavailableRatherThanDiscarded() = runTest {
        writeOlderRecord(credential())
        val older = olderFile.readBytes()
        val store = HestiaDeviceCredentialStore(folder.root, object : HestiaDeviceCredentialKeys {
            override fun current(): SecretKey? = keys.current()
            override fun getOrCreate(): SecretKey = keys.getOrCreate()
        })
        assertEquals(HestiaDeviceCredentialRead.Unavailable, store.readInstalled())
        assertFalse(store.discardCorrupt())
        assertArrayEquals(older, olderFile.readBytes())
    }

    @Test
    fun olderRecordQueuedForRevocationKeepsItsMarkWhenMoved() = runTest {
        val original = credential()
        writeOlderRecord(original.asRevoking())
        assertEquals(original.token, store().readRevocations().credentials.single().token)
        assertEquals(2.toByte(), file.readBytes()[0])

        keys.lockedWith = KeyStoreException("Synthetic locked device")
        assertEquals(HestiaDeviceCredentialRead.Missing, store().readInstalled())
        assertEquals(original.token, store().readRevocations().credentials.single().token)
    }

    @Test
    fun aLockedOlderEntryDoesNotHoldBackTheRevokesThatCanBeRead() = runTest {
        val older = credential(3)
        val newer = credential(4)
        assertTrue(store().queueRevocation(older))
        val olderEntry = File(folder.root, "hestia-device-revocations.v1").listFiles().orEmpty().single()
        writeOlderRecord(older, olderEntry)
        assertTrue(store().queueRevocation(newer))

        for (refusal in listOf(KeyStoreException("Synthetic locked device"), ProviderException("Synthetic locked device"))) {
            keys.lockedWith = refusal
            val pending = store().readRevocations()
            assertEquals(listOf(newer.token), pending.credentials.map { it.token })
            assertFalse(pending.complete)
        }

        keys.lockedWith = null
        val pending = store().readRevocations()
        assertEquals(setOf(older.token, newer.token), pending.credentials.map { it.token }.toSet())
        assertTrue(pending.complete)
        assertEquals(2.toByte(), olderEntry.readBytes()[0])
    }

    @Test
    fun olderExpiredSlotsAndRetirementsMoveToo() = runTest {
        val expired = credential(3)
        assertTrue(store().expire(expired))
        val slot = File(folder.root, "hestia-device-expired-slots.v1").listFiles().orEmpty().single()
        writeOlderRecord(expired.asExpired(), slot)
        val retired = credential(4)
        assertTrue(store().leaseRetirement(retired))
        store().releaseRetirement(retired)
        val entry = File(folder.root, "hestia-device-revocations.v1").listFiles().orEmpty().single()
        writeOlderRecord(retired, entry)

        assertEquals(expired.token, store().readExpiredSlots().single().token)
        store().reconcileRevocations()
        keys.lockedWith = KeyStoreException("Synthetic locked device")
        assertTrue(store().readExpiredSlots().single().expired)
        assertEquals(listOf(retired.token), store().readRevocations().credentials.map { it.token })
    }

    /** Bytes made outside this app, so that a change to how records are written cannot hide one in how old ones are read. */
    @Test
    fun aRecordFromAnEarlierVersionIsRead() = runTest {
        olderFile.writeBytes(Base64.getDecoder().decode(OLDER_RECORD))
        val restored = found(store().read(origin, actor))
        assertEquals("future-token/older.v1=", restored.token)
        assertEquals(tokenId, restored.tokenId)
        assertEquals(Instant.parse(expiry), restored.expiresAt)
        assertEquals(2.toByte(), file.readBytes()[0])
    }

    @Test
    fun unfinishedInPlaceRotationJournalRetiresTheOldBearerUnlessReplacedOrQueued() = runTest {
        val queue = File(folder.root, "hestia-device-revocations.v1")
        val initial = store()
        val old = credential(2)
        val rotated = credential(3)
        assertTrue(initial.save(old))
        assertTrue(initial.beginRotation(old))
        assertFalse(initial.beginRotation(old))
        assertEquals(1, queue.listFiles().orEmpty().count { it.name.endsWith(".rotate") })

        // Crash mid-request: the next process settles the old bearer as expired and frees the slot for a fresh pair.
        val afterCrash = restarted()
        val settled = found(afterCrash.read(origin, actor))
        assertEquals(old.token, settled.token)
        assertTrue(settled.expired)
        assertEquals(HestiaDeviceCredentialAvailability.Empty, afterCrash.availability(verifyWritable = true))
        assertEquals(old.tokenId, afterCrash.readExpiredSlots().single().tokenId)
        assertEquals(0, queue.listFiles().orEmpty().count { it.name.endsWith(".rotate") })

        // Successful in-place replacement removes the rotation journal without recording an expired slot.
        val cleanFolder = folder.newFolder()
        val cleanProcess = HestiaDeviceRevocationCoordinator()
        val cleanStore = HestiaDeviceCredentialStore(cleanFolder, keys, disk, cleanProcess)
        assertTrue(cleanStore.save(old))
        assertTrue(cleanStore.beginRotation(old))
        assertTrue(cleanStore.replaceIfCurrent(old, rotated))
        assertTrue(cleanStore.finishRotation(old))
        val active = found(cleanStore.read(origin, actor))
        assertEquals(rotated.token, active.token)
        assertFalse(active.expired)
        assertTrue(cleanStore.readExpiredSlots().isEmpty())

        // Even a truncated .rotate journal still retires the matching installed bearer before quarantining the journal.
        assertTrue(cleanStore.beginRotation(rotated))
        val journal = File(cleanFolder, "hestia-device-revocations.v1").listFiles().orEmpty()
            .single { it.name.endsWith(".rotate") }
        journal.writeBytes(journal.readBytes().copyOf(10))
        val recovered = HestiaDeviceCredentialStore(cleanFolder, keys, disk, HestiaDeviceRevocationCoordinator())
        assertTrue(found(recovered.read(origin, actor)).expired)
        assertEquals(rotated.tokenId, recovered.readExpiredSlots().single().tokenId)
        assertEquals(
            1,
            File(cleanFolder, "hestia-device-revocations.v1").listFiles().orEmpty()
                .count { it.name.endsWith(".rotate.corrupt") },
        )
    }

    private fun found(read: HestiaDeviceCredentialRead) = (read as HestiaDeviceCredentialRead.Found).credential

    /** Version 1 differs from the current format in its first byte and in its key. */
    private suspend fun writeOlderRecord(credential: HestiaDeviceCredential, destination: File = olderFile) {
        val older = object : HestiaDeviceCredentialKeys {
            override fun current(): SecretKey = keys.older
            override fun getOrCreate(): SecretKey = keys.older
        }
        val directory = folder.newFolder()
        assertTrue(HestiaDeviceCredentialStore(directory, older).save(credential))
        destination.writeBytes(installedRecord(directory).readBytes().also { it[0] = 1 })
    }

    private val process = HestiaDeviceRevocationCoordinator()

    /** Another instance in the same process. */
    private fun store() = HestiaDeviceCredentialStore(folder.root, keys, disk, process)

    /** The next process. */
    private fun restarted() = HestiaDeviceCredentialStore(folder.root, keys, disk, HestiaDeviceRevocationCoordinator())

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

        /** Android refuses the older key, and only that one, while the screen is locked. */
        var lockedWith: Exception? = null
        var creationFailure: Exception? = null
        val older: SecretKey = SecretKeySpec(ByteArray(32) { 9 }, "AES")

        override fun unlockedOnly(): SecretKey {
            lockedWith?.let { throw it }
            return older
        }

        override fun current(): SecretKey? {
            if (unavailable) throw KeyStoreException("Synthetic failure")
            return key
        }

        override fun getOrCreate(): SecretKey = creationFailure?.let { throw it } ?: current() ?: SecretKeySpec(ByteArray(32) { 4 }, "AES").also {
            creations++
            key = it
        }
    }
}

/** Synthetic format 1 record: version, 12-byte IV, then AES-256-GCM under a key of 32 bytes of 9. */
private const val OLDER_RECORD =
    "AQABAgMEBQYHCAkKC5Fz9LBVKEOLvWwO96S3tUfpWqDK+GNIzR4gVY4npI+3P+815ryqLE3DaJOmPfakdC3IDTDkuLsCZzNUyO+Y" +
    "lgXYSVAeG05EawBniKTSsXPdr8WgeAjy39ONWkSTOAf40nAdFUBKtEgoDk4dbCCotJe66hB6n0SpX6XqhZ10suFU/PZ8G4XzqdL6" +
    "q43033iydiehPiswAuyQOc63Y3sJ9l7MGAoCaXcbBMObbePcTrx09nr0/Gd/sSaywNvJJcXFCSunMtomLfhe4xcuoTTBbs1VyO3C" +
    "aeLPCpAncCZuItzrH/n535QrrGd0QfD3so9Gcg1PPW9M5//DGj3O7CGFA2f6bvmMzEfyx0lz+Di90V7vA1jVCh7/d7tjyp3znTSe" +
    "It3ixvLq/vIeO5qlhyuAUI64Uwt1kYus2vz8csynbAZxKH13trQdldit0EB6XHW+XXU="
