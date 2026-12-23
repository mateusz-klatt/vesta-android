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
    fun aRotationWithoutAnAnswerLeavesItsTokenToTheNextRotationOnly() = runTest {
        val old = credential(2)
        val fresh = credential(3)
        val first = store()
        assertTrue(first.save(old))
        assertTrue(first.beginRotation(old))
        // One at a time. While this process waits for the answer, nothing is known against the token.
        assertFalse(first.beginRotation(old))
        assertFalse(found(first.read(origin, actor)).expired)

        // The process dies before the answer.
        val next = restarted()
        val unsettled = found(next.read(origin, actor))
        assertEquals(old.token, unsettled.token)
        assertTrue(unsettled.unsettled)
        assertTrue(unsettled.expired)
        assertFalse(next.cachedAdmission(unsettled))
        assertEquals(HestiaDeviceCredentialAvailability.Present, next.availability(verifyWritable = true))
        assertEquals(HestiaDeviceCredentialSave.Unavailable, next.saveIfEmpty(fresh))
        assertTrue(next.readRevocations().complete)
        assertEquals(1, rotationJournals().size)
        assertTrue(next.readExpiredSlots().isEmpty())

        // A caller that still takes it for usable has missed all that.
        assertFalse(next.beginRotation(old))
        assertTrue(next.beginRotation(unsettled))
        // A refusal says nothing about the earlier request.
        assertTrue(next.finishRotation(unsettled, HestiaRotationEnd.Unchanged))
        assertTrue(found(next.read(origin, actor)).unsettled)

        assertTrue(next.beginRotation(unsettled))
        assertTrue(next.replaceIfCurrent(unsettled, fresh))
        assertTrue(next.finishRotation(unsettled, HestiaRotationEnd.Ended))
        val replaced = found(next.read(origin, actor))
        assertEquals(fresh.token, replaced.token)
        assertFalse(replaced.expired)
        assertTrue(rotationJournals().isEmpty())
        assertTrue(next.readExpiredSlots().isEmpty())
    }

    @Test
    fun aRefusedRotationKeepsItsTokenAndOneThatEndedKeepsOnlyTheSlot() = runTest {
        val store = store()
        assertTrue(store.save(credential()))
        val installed = found(store.read(origin, actor))
        assertTrue(store.beginRotation(installed))
        assertTrue(store.finishRotation(installed, HestiaRotationEnd.Unchanged))
        assertTrue(store.cachedAdmission(installed))
        assertTrue(rotationJournals().isEmpty())
        assertFalse(found(restarted().read(origin, actor)).expired)

        assertTrue(store.beginRotation(installed))
        assertTrue(store.finishRotation(installed, HestiaRotationEnd.Ended))
        assertFalse(store.cachedAdmission(installed))
        assertTrue(rotationJournals().isEmpty())
        val ended = found(restarted().read(origin, actor))
        assertTrue(ended.expired)
        assertFalse(ended.unsettled)
        assertEquals(tokenId, store.readExpiredSlots().single().tokenId)
        assertEquals(HestiaDeviceCredentialAvailability.Empty, store.availability(verifyWritable = true))
    }

    @Test
    fun aRotationStartsOnlyForTheInstalledTokenAndWithItsJournal() = runTest {
        val old = credential(2)
        val store = store()
        assertFalse(store.beginRotation(old))
        assertTrue(store.save(credential(3)))
        assertFalse(store.beginRotation(old))

        assertTrue(store.save(old))
        disk.refuse(DiskStep.Write) { it.extension == "rotate" }
        assertFalse(store.beginRotation(old))
        disk.heal()
        // The refused try left nothing behind.
        assertTrue(rotationJournals().isEmpty())
        assertTrue(store.beginRotation(old))
        assertTrue(store.finishRotation(old, HestiaRotationEnd.Unchanged))

        assertTrue(store.queueRevocation(old))
        assertFalse(store.beginRotation(old))
        assertTrue(rotationJournals().isEmpty())
    }

    @Test
    fun aProcessThatDiesDuringARotationNeverTakesAnEndedTokenForUsable() = runTest {
        val old = credential(2)
        val fresh = credential(3)
        val replaced: suspend (HestiaDeviceCredentialStore) -> Unit = {
            it.replaceIfCurrent(old, fresh)
            it.finishRotation(old, HestiaRotationEnd.Ended)
        }
        val notKept: suspend (HestiaDeviceCredentialStore) -> Unit = { it.finishRotation(old, HestiaRotationEnd.Ended) }
        for (answered in listOf(replaced, notKept)) {
            diesAtEachChange(answered, prepare = { assertTrue(it.save(old) && it.beginRotation(old)) }) { name, left ->
                assertTrue(name, left.token == fresh.token || left.expired)
            }
        }
    }

    @Test
    fun aProcessThatDiesDuringARotationNeverGivesUpATokenThatHestiaKept() = runTest {
        val old = credential(2)
        val refused: suspend (HestiaDeviceCredentialStore) -> Unit = {
            it.beginRotation(old)
            it.finishRotation(old, HestiaRotationEnd.Unchanged)
        }
        diesAtEachChange(refused, prepare = { assertTrue(it.save(old)) }) { name, left ->
            assertEquals(name, old.token, left.token)
            assertTrue(name, left.unsettled || !left.expired)
        }
    }

    /** Runs [flow] with the process dying before and after each change it makes to a file, and once to its end. */
    private suspend fun diesAtEachChange(
        flow: suspend (HestiaDeviceCredentialStore) -> Unit,
        prepare: suspend (HestiaDeviceCredentialStore) -> Unit,
        verify: (name: String, left: HestiaDeviceCredential) -> Unit,
    ) {
        for (fault in listOf(DiskFault.DiesBefore, DiskFault.DiesAfter)) {
            var change = 0
            do {
                val directory = folder.newFolder()
                fun process() = HestiaDeviceCredentialStore(directory, keys, disk, HestiaDeviceRevocationCoordinator())
                val first = process().also { prepare(it) }
                var seen = 0
                disk.fault = { step, _ -> fault.takeIf { step in Changes && seen++ == change } }
                val died = try {
                    flow(first)
                    false
                } catch (_: ProcessDeath) {
                    true
                }
                disk.heal()
                val next = process()
                val left = found(next.readInstalled())
                verify("$fault at change $change", left)
                // Only a token that is still in question keeps its journal.
                assertTrue(next.readRevocations().complete)
                assertEquals(left.unsettled, directory.walkTopDown().any { it.extension == "rotate" })
                change++
            } while (died)
            assertTrue("$fault never happened", change > 1)
        }
    }

    @Test
    fun aRotationJournalIsSettledByWhatIsInstalledNow() = runTest {
        val old = credential(2)
        val first = store()
        assertTrue(first.save(old))
        assertTrue(first.beginRotation(old))
        // Another slot took over, so hestia may still list the old one.
        assertTrue(first.save(credential(3, slot = "fixture-other-slot")))
        val next = restarted()
        assertTrue(next.readRevocations().complete)
        assertTrue(rotationJournals().isEmpty())
        assertEquals(old.tokenId, next.readExpiredSlots().single().tokenId)
        assertFalse(found(next.read(origin, actor)).expired)

        // Hestia replaced this one with a token that the phone could not keep, and whose revoke is still owed.
        val rotated = found(next.read(origin, actor))
        assertTrue(next.beginRotation(rotated))
        assertTrue(next.queueRevocation(credential(4, slot = "fixture-other-slot")))
        val last = restarted()
        assertEquals(HestiaDeviceCredentialRead.Missing, last.read(origin, actor))
        assertTrue(rotationJournals().isEmpty())
        assertEquals(old.tokenId, last.readExpiredSlots().single().tokenId)
    }

    @Test
    fun aRotationJournalCountsByItsNameWhenItCannotBeRead() = runTest {
        val first = store()
        assertTrue(first.save(credential(2)))
        assertTrue(first.beginRotation(credential(2)))
        val next = restarted()
        for (unreadable in listOf<(File) -> Boolean>({ it.extension == "rotate" }, { it.name == "active-ref" })) {
            disk.refuse(DiskStep.Read, matches = unreadable)
            assertFalse(next.readRevocations().complete)
            disk.heal()
        }
        disk.refuse(DiskStep.Read) { it.extension == "rotate" }
        assertTrue(found(next.read(origin, actor)).unsettled)
        disk.heal()

        val journal = rotationJournals().single()
        journal.writeBytes(journal.readBytes().copyOf(10))
        disk.refuse(DiskStep.Read) { it.name == "active-ref" }
        assertFalse(next.readRevocations().complete)
        disk.heal()
        assertTrue(found(next.read(origin, actor)).unsettled)
        assertTrue(next.readRevocations().complete)
        assertEquals(listOf(journal), rotationJournals())

        // For any other token it no longer matters.
        assertTrue(next.save(credential(3)))
        assertTrue(next.readRevocations().complete)
        assertTrue(rotationJournals().isEmpty())
        assertEquals(1, checkNotNull(journal.parentFile?.list()).count { it.endsWith(".rotate.corrupt") })
        assertFalse(found(next.read(origin, actor)).expired)
    }

    private fun rotationJournals(): List<File> =
        File(folder.root, "hestia-device-revocations.v1").listFiles().orEmpty().filter { it.extension == "rotate" }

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

    private fun credential(tokenByte: Byte = 2, slot: String = tokenId): HestiaDeviceCredential =
        checkNotNull(HestiaDeviceCredential.fromExchange(session, reply(tokenByte = tokenByte, slot = slot)))

    private fun reply(
        owner: String = actor,
        scope: String = "device",
        permissions: List<String> = listOf("budget.view", "budget.future"),
        tokenByte: Byte = 2,
        slot: String = tokenId,
    ): JsonObject = buildJsonObject {
        put("token", "future-token/" + fixtureKey(tokenByte) + ".v2=")
        put("token_id", slot)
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

/** The steps that change what is on disk. */
private val Changes = setOf(DiskStep.Write, DiskStep.Remove, DiskStep.MoveAside)

/** Synthetic format 1 record: version, 12-byte IV, then AES-256-GCM under a key of 32 bytes of 9. */
private const val OLDER_RECORD =
    "AQABAgMEBQYHCAkKC5Fz9LBVKEOLvWwO96S3tUfpWqDK+GNIzR4gVY4npI+3P+815ryqLE3DaJOmPfakdC3IDTDkuLsCZzNUyO+Y" +
    "lgXYSVAeG05EawBniKTSsXPdr8WgeAjy39ONWkSTOAf40nAdFUBKtEgoDk4dbCCotJe66hB6n0SpX6XqhZ10suFU/PZ8G4XzqdL6" +
    "q43033iydiehPiswAuyQOc63Y3sJ9l7MGAoCaXcbBMObbePcTrx09nr0/Gd/sSaywNvJJcXFCSunMtomLfhe4xcuoTTBbs1VyO3C" +
    "aeLPCpAncCZuItzrH/n535QrrGd0QfD3so9Gcg1PPW9M5//DGj3O7CGFA2f6bvmMzEfyx0lz+Di90V7vA1jVCh7/d7tjyp3znTSe" +
    "It3ixvLq/vIeO5qlhyuAUI64Uwt1kYus2vz8csynbAZxKH13trQdldit0EB6XHW+XXU="
