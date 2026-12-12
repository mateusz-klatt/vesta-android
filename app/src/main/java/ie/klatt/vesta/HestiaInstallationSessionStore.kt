package ie.klatt.vesta

import android.content.Context
import android.security.KeyStoreException as AndroidKeyStoreException
import android.security.keystore.KeyExpiredException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.VisibleForTesting
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface HestiaInstallationSessionRead {
    data class Found(val session: HestiaSession) : HestiaInstallationSessionRead
    /**
     * @param keep the server Connect had reached, whose own records stay.
     * @param loginOnly the rest is recorded as owed, so only the login is still to be settled.
     */
    data class PendingSignOut(
        val destination: HestiaSignOutDestination,
        val keep: HestiaOrigin? = null,
        val loginOnly: Boolean = false,
    ) : HestiaInstallationSessionRead
    data object Missing : HestiaInstallationSessionRead
    data object Corrupt : HestiaInstallationSessionRead
    data object Unavailable : HestiaInstallationSessionRead
}

internal enum class HestiaInstallationSessionRemoval {
    Cleared, Missing, DifferentSession, Unavailable,
}

internal enum class HestiaSignOutDestination { SignIn, Address }

/** The last-resort sign-out discard: [Kept] leaves the record and intent; otherwise whether the held bearer is queued. */
internal enum class HestiaSignOutDiscard { Kept, Discarded, DiscardedQueued }

/**
 * Stores one verified installation login and restores it as a candidate for server verification. The record and
 * the sign-out intent live in no-backup storage, so neither a backup nor a device transfer carries them.
 */
internal class HestiaInstallationSessionStore(
    noBackupDirectory: File,
    private val keys: HestiaInstallationSessionKeys,
    signOutDirectory: File = noBackupDirectory,
    legacySignOutDirectory: File? = null,
) {
    // Earlier versions kept the sign-out intent in filesDir, which is eligible for device-to-device transfer.
    constructor(context: Context) : this(
        context.noBackupFilesDir, AndroidHestiaInstallationSessionKeys(), legacySignOutDirectory = context.filesDir,
    )

    private val file = File(noBackupDirectory, "hestia-installation-session.v1")
    private val staging = File(noBackupDirectory, "hestia-installation-session.v1.tmp")
    // One empty marker per superseded write id whose record could not be removed.
    private val superseded = File(noBackupDirectory, "hestia-installation-session.v1.superseded")

    /** Test hook: removes the committed record file, for a supersession and for [discardRecord]. */
    @VisibleForTesting internal var unlink: (File) -> Unit = { Files.deleteIfExists(it.toPath()) }

    /** Test hook: flushes a directory's entries, so an unlink or a rename in it survives a power loss. */
    @VisibleForTesting internal var forceDirectory: (File) -> Unit = { directory ->
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }
    private val signOut = File(signOutDirectory, "hestia-installation-sign-out.v1")
    private val signOutStaging = File(signOutDirectory, "hestia-installation-sign-out.v1.tmp")
    private val legacySignOut = legacySignOutDirectory?.let { File(it, signOut.name) }

    // Bearers of finished sign-outs that the server has not confirmed revoking yet. Sealed like the record.
    private val revocations = File(noBackupDirectory, "hestia-installation-revocations.v1")
    private val revocationStaging = File(noBackupDirectory, "hestia-installation-revocations.v1.tmp")

    suspend fun read(): HestiaInstallationSessionRead =
        storageOperation(HestiaInstallationSessionRead.Unavailable) {
            signOutIntent()?.pending() ?: readRecord()
        }

    /** Test hook: runs at the start of every storage operation, under the record lock. */
    @VisibleForTesting internal var beforeOperation: () -> Unit = {}

    /** Test hooks around the commit point of [save]: before its final check, and just after the atomic replace. */
    @VisibleForTesting internal var beforeCommit: () -> Unit = {}

    @VisibleForTesting internal var afterCommit: () -> Unit = {}

    /**
     * [isCurrent] is checked under the commit lock together with the atomic replace. A caller that supersedes the
     * save through [supersede] therefore either prevents the write or removes it before it can be restored.
     * [writeId] names this write, so a later rollback removes only the record this save produced.
     */
    suspend fun save(
        session: HestiaSession,
        isCurrent: () -> Boolean = { true },
        writeId: String = newWriteId(),
    ): Boolean =
        storageOperation(false) { ensureActive ->
            val checkCurrent = {
                ensureActive()
                if (!isCurrent()) throw CancellationException("Superseded installation save")
            }
            if (!session.canPersist()) return@storageOperation false
            signOutIntent()?.let { intent ->
                if (intent.keep == null) return@storageOperation false
                // Connect went on past a record it could not read. It can now, or this save fails. This ends as
                // Connect meant it to, whatever becomes of this sign-in: the login of the server it kept stays.
                clearSignOutIntent(null, checkCurrent, intent.keep)
            }
            val cipher = encryptionCipher(checkCurrent)
            val iv = cipher.iv
            val plain = session.encodeRecord(writeId).toString().toByteArray(Charsets.UTF_8)
            val encrypted = try {
                if (iv.size != IvBytes || plain.size > MaxEnvelopeBytes - HeaderBytes - TagBytes) {
                    return@storageOperation false
                }
                cipher.doFinal(plain)
            } finally {
                plain.fill(0)
            }
            try {
                FileOutputStream(staging).use { output ->
                    output.write(FormatVersion.toInt())
                    output.write(iv)
                    output.write(encrypted)
                    output.fd.sync()
                }
                beforeCommit()
                synchronized(CommitLock) {
                    checkCurrent()
                    queueReplaced(session.origin)
                    Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    committedWrites[file.path] = writeId
                    afterCommit()
                }
                syncDirectory(file)
            } finally {
                Files.deleteIfExists(staging.toPath())
            }
            true
        }

    /**
     * A login at [origin] is about to replace another server's. That one's bearer is queued first, as nothing else
     * will hold it. Until the replacement is there the record still does, and no queued bearer is revoked while the
     * record holds it, so a process that dies in between restores that login.
     */
    private fun queueReplaced(origin: HestiaOrigin) {
        val replaced = (readRecord() as? HestiaInstallationSessionRead.Found)?.session
        if (replaced != null && replaced.origin != origin) enqueueRevocation(replaced)
    }

    /**
     * Removes the record of the save named [writeId] if it already committed, after the caller made that save
     * stale. Returns at once: the commit lock and unlink run in order on a background thread, after any commit in
     * progress. A record that cannot be unlinked is marked superseded, so it is never restored.
     *
     * The result tells whether that holds on disk. While neither the unlink nor the marker succeeds, only the
     * in-memory mark protects the record, which a new process would not have. A few attempts are made over a short
     * window; after that the result is false and the caller must not acknowledge the action that superseded the
     * save, but may call this again to retry.
     */
    fun supersede(writeId: String?): Deferred<Boolean>? {
        if (writeId == null) return null
        return Supersession.async {
            var retryDelay = SupersessionRetryMillis
            repeat(SupersessionAttempts - 1) {
                if (removeSuperseded(writeId)) return@async true
                delay(retryDelay)
                retryDelay *= 2
            }
            removeSuperseded(writeId)
        }
    }

    /** Whether the record of [writeId] is gone, durably marked, or no longer the committed one. */
    private fun removeSuperseded(writeId: String): Boolean {
        val removed = synchronized(CommitLock) {
            if (committedWrites[file.path] != writeId) return true
            supersededWrites += writeId
            val removed = runCatching { unlink(file) }.recoverCatching { unlink(file) }.isSuccess
            if (removed) {
                committedWrites.remove(file.path)
                supersededWrites -= writeId
                true
            } else {
                runCatching {
                    Files.createDirectories(superseded.toPath())
                    Files.write(supersededMarker(writeId), ByteArray(0))
                }.isSuccess
            }
        }
        if (removed) {
            // The record's folder also holds the marker folder; the marker folder holds the marker.
            syncDirectory(file)
            syncDirectory(supersededMarker(writeId).toFile())
        }
        return removed
    }

    /** Test hook: forgets what this process knows about committed and superseded writes, as a new process would. */
    @VisibleForTesting internal fun forgetProcessState() = synchronized(CommitLock) {
        committedWrites.clear()
        supersededWrites.clear()
    }

    private fun supersededMarker(writeId: String) = superseded.toPath().resolve(writeId)

    /**
     * Fails closed: only a marker that definitely does not exist lets the record restore. Any other I/O error
     * propagates, so this launch reports the session unavailable and deletes nothing, and a later launch retries.
     */
    private fun isSuperseded(writeId: String): Boolean = writeId in supersededWrites || try {
        Files.readAttributes(supersededMarker(writeId), BasicFileAttributes::class.java)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    /** Whether the stored record holds [bearer], compared in constant time. An unreadable record holds none. */
    suspend fun holdsBearer(bearer: String): Boolean = storageOperation(false) {
        (readRecord() as? HestiaInstallationSessionRead.Found)?.session?.bearerToken?.let { sameBearer(it, bearer) } == true
    }

    /** Removes the record only if the save named [writeId] produced it. */
    suspend fun clearIfWritten(writeId: String): HestiaInstallationSessionRemoval =
        storageOperation(HestiaInstallationSessionRemoval.Unavailable) { checkCurrent ->
            when (val stored = readStoredRecord()) {
                is StoredRecord.Valid -> if (stored.writeId == writeId) {
                    discardRecord(HestiaInstallationSessionRead.Found(stored.session), stored.session, checkCurrent)
                } else {
                    HestiaInstallationSessionRemoval.DifferentSession
                }
                is StoredRecord.Invalid -> if (stored.read == HestiaInstallationSessionRead.Missing) {
                    HestiaInstallationSessionRemoval.Missing
                } else {
                    HestiaInstallationSessionRemoval.Unavailable
                }
            }
        }

    /**
     * Removes the record only if it holds [expected]. With [revoke], its bearer is still valid as far as the caller
     * knows, so it is queued for revocation first, and a bearer that cannot be queued keeps its record.
     */
    suspend fun clearIfCurrent(expected: HestiaSession, revoke: Boolean = false): HestiaInstallationSessionRemoval =
        storageOperation(HestiaInstallationSessionRemoval.Unavailable) { checkCurrent ->
            removeRecord(expected, checkCurrent, revoke)
        }

    // Keep the intent independently of the key and encrypted record so either can recover later.
    suspend fun beginSignOut(destination: HestiaSignOutDestination, keep: HestiaOrigin? = null): Boolean =
        storageOperation(false) {
            // One that keeps a server may be left from an earlier Connect; the sign-out now under way decides.
            val earlier = signOutIntent()
            if (earlier == null || earlier.keep != null) publishMarker(SignOutIntent(destination, keep))
            true
        }

    /**
     * Somebody has signed in, and the login could not be saved over one that an earlier Connect could not read. That
     * one is left to the next start as before, but whatever else that Connect owed is recorded ([recordPendingSignOut])
     * and is not looked for again: what this phone holds from now on is the new login's.
     */
    suspend fun leaveOnlyLogin(): Boolean = storageOperation(false) {
        val intent = signOutIntent()
        if (intent?.keep != null && !intent.loginOnly) {
            publishMarker(SignOutIntent(intent.destination, intent.keep, loginOnly = true))
        }
        true
    }

    /** The pending sign-out, if any, without waiting for a storage operation under way. Markers are whole files. */
    fun peekSignOut(): HestiaInstallationSessionRead.PendingSignOut? = signOutIntent()?.pending()

    /** The saved login, if any, likewise. Throws if it cannot be read now. */
    fun peekLogin(): HestiaSession? = (readRecord() as? HestiaInstallationSessionRead.Found)?.session

    /**
     * Has [record] store what the sign-out pending now, if any, owes. No sign-in can settle or change the intent
     * meanwhile. The login is null when it cannot be read now; the rest needs no key.
     *
     * @return false when that has to be tried again.
     */
    suspend fun recordPendingSignOut(record: (keep: HestiaOrigin?, saved: HestiaSession?) -> Boolean): Boolean =
        storageOperation(false) {
            val intent = signOutIntent()?.takeUnless { it.loginOnly } ?: return@storageOperation true
            val saved = try {
                (readRecord() as? HestiaInstallationSessionRead.Found)?.session
            } catch (_: Exception) {
                null
            }
            record(intent.keep, saved)
        }

    suspend fun readForSignOut(): HestiaInstallationSessionRead =
        storageOperation(HestiaInstallationSessionRead.Unavailable) { readRecord() }

    /**
     * Finishes a sign-out of [expected], whose bearer the caller has already queued or revoked. Any other record,
     * such as one an earlier sign-out left behind, goes the way [discardRecord] removes every record, unless it is
     * of the server to [keep].
     */
    suspend fun finishSignOut(expected: HestiaSession?, keep: HestiaOrigin? = null): Boolean =
        storageOperation(false) { checkCurrent ->
            clearSignOutIntent(expected, checkCurrent, keep)
            true
        }

    /**
     * Hard invariant: a sign-out marker, in no-backup or legacy storage, is cleared only once no session record
     * file is left on disk, whichever session is being signed out. A record that cannot be queued or deleted keeps
     * both markers, so the operation fails and the sign-out stays pending.
     *
     * With a server to [keep], only a record known to be another's goes. One that cannot be read now may be that
     * server's, so even the last resort keeps it, and the markers. One that never can holds no login: it stays, and
     * the markers go.
     */
    private fun clearSignOutIntent(
        accounted: HestiaSession?,
        checkCurrent: () -> Unit,
        keep: HestiaOrigin?,
        lastResort: Boolean = false,
    ) {
        // Read once: whose it is and what is queued for revocation are then about the same record.
        val stored = try {
            readRecord()
        } catch (failure: Exception) {
            if (!lastResort || keep != null) throw failure
            HestiaInstallationSessionRead.Corrupt
        }
        if (keep == null || stored is HestiaInstallationSessionRead.Found && stored.session.origin != keep) {
            discardRecord(stored, accounted, checkCurrent)
            // Fails closed: a record whose absence cannot be confirmed keeps the markers.
            if (!Files.notExists(file.toPath())) throw IOException("Session record still present")
        }
        deleteMarkers()
    }

    private fun deleteMarkers() {
        Files.deleteIfExists(signOut.toPath())
        syncDirectory(signOut)
        legacySignOut?.let {
            Files.deleteIfExists(it.toPath())
            syncDirectory(it)
        }
    }

    /**
     * Keeps [session]'s bearer, sealed with the installation key, until the server confirms its logout. Never
     * repairs the key, so a queued revocation cannot make the stored record unreadable.
     *
     * At most [MaxRevocations] bearers are kept. Past the bound, the oldest bearer that is not live is evicted
     * first: live means the stored record or [live] holds it, and a live bearer is revoked later through its own
     * sign-out. Residual: with more than [MaxRevocations] bearers that are not live, the oldest one is dropped
     * without a logout and stays valid on the server until it expires.
     */
    suspend fun queueRevocation(session: HestiaSession, live: Collection<String> = emptyList()): Boolean =
        storageOperation(false) {
            if (!session.canPersist()) return@storageOperation false
            enqueueRevocation(session, live)
            true
        }

    private fun enqueueRevocation(session: HestiaSession, live: Collection<String> = emptyList()) {
        val existing = readRevocations()
        // Already queued: a queue that can be read but not written still holds the bearer.
        if (existing.any { it.matches(session) }) return
        val queued = (existing + session).toMutableList()
        if (queued.size > MaxRevocations) {
            // An unreadable record protects nothing; the bound still holds.
            val stored = try {
                (readRecord() as? HestiaInstallationSessionRead.Found)?.session?.bearerToken
            } catch (_: Exception) {
                null
            }
            val keep = live + listOfNotNull(stored)
            while (queued.size > MaxRevocations) {
                val victim = queued.indexOfFirst { entry -> keep.none { sameBearer(it, entry.bearerToken) } }
                queued.removeAt(victim.coerceAtLeast(0))
            }
        }
        writeRevocations(queued)
    }

    /** Bearers still to revoke. A queue that can no longer be decrypted is discarded, as its bearers are lost. */
    suspend fun pendingRevocations(): List<HestiaSession> = storageOperation(emptyList()) { readRevocations() }

    /** Forgets a bearer that the server revoked or already rejected. */
    suspend fun dropRevocation(session: HestiaSession): Boolean = storageOperation(false) {
        val remaining = readRevocations().filterNot { it.matches(session) }
        if (remaining.isEmpty()) {
            Files.deleteIfExists(revocations.toPath())
            syncDirectory(revocations)
        } else {
            writeRevocations(remaining)
        }
        true
    }

    private fun readRevocations(): List<HestiaSession> {
        val envelope = try {
            Files.newInputStream(revocations.toPath()).use { it.readNBytes(MaxRevocationEnvelopeBytes + 1) }
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        val sessions = openRevocations(envelope)
        if (sessions == null) Files.deleteIfExists(revocations.toPath())
        return sessions.orEmpty()
    }

    private fun openRevocations(envelope: ByteArray): List<HestiaSession>? {
        if (envelope.size !in (HeaderBytes + TagBytes)..MaxRevocationEnvelopeBytes || envelope[0] != FormatVersion) {
            return null
        }
        val plain = try {
            val key = keys.current() ?: return null
            newCipher().apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBytes * 8, envelope, 1, IvBytes))
                updateAAD(RevocationData)
            }.doFinal(envelope, HeaderBytes, envelope.size - HeaderBytes)
        } catch (_: AEADBadTagException) {
            return null
        } catch (failure: Exception) {
            if (!failure.isUnusableInstallationKey()) throw failure
            return null
        }
        return try {
            val entries = (Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)) as? JsonObject)
                ?.takeIf { it.keys == setOf("revoke") }?.get("revoke") as? JsonArray ?: return null
            entries.map { entry ->
                val record = entry as? JsonObject ?: return null
                if (record.keys != setOf("origin", "actor", "token")) return null
                record.toInstallationSession()?.first ?: return null
            }
        } catch (_: SerializationException) {
            null
        } catch (_: CharacterCodingException) {
            null
        } finally {
            plain.fill(0)
        }
    }

    private fun writeRevocations(sessions: List<HestiaSession>) {
        val cipher = newCipher().apply {
            init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
            updateAAD(RevocationData)
        }
        val plain = buildJsonObject {
            put("revoke", JsonArray(sessions.map { it.encodeRevocation() }))
        }.toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        if (cipher.iv.size != IvBytes || HeaderBytes + encrypted.size > MaxRevocationEnvelopeBytes) {
            throw IOException("Revocation queue does not fit its envelope")
        }
        try {
            FileOutputStream(revocationStaging).use { output ->
                output.write(FormatVersion.toInt())
                output.write(cipher.iv)
                output.write(encrypted)
                output.fd.sync()
            }
            Files.move(revocationStaging.toPath(), revocations.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory(revocations)
        } finally {
            Files.deleteIfExists(revocationStaging.toPath())
        }
    }

    /**
     * Last resort for an explicit sign-out that cannot finish: removes the record, queuing its bearer first if it
     * is readable, and then the pending intent. The key itself is kept.
     *
     * [held], the session the caller still holds in memory, is queued first if possible, since an unreadable
     * record cannot give its bearer up. The result tells whether [held] ended up queued, by either step, so the
     * caller logs it out directly only if it did not.
     */
    suspend fun discardForSignOut(
        held: HestiaSession? = null,
        live: Collection<String> = emptyList(),
        keep: HestiaOrigin? = null,
    ): HestiaSignOutDiscard = storageOperation(HestiaSignOutDiscard.Kept) { checkCurrent ->
        if (held != null && held.canPersist()) {
            try {
                enqueueRevocation(held, live)
            } catch (_: Exception) {
                // Best effort: the record still goes, and the result tells the caller the bearer is not queued.
            }
        }
        clearSignOutIntent(null, checkCurrent, keep, lastResort = true)
        val queued = held != null && try {
            readRevocations().any { it.matches(held) }
        } catch (_: Exception) {
            false
        }
        if (queued) HestiaSignOutDiscard.DiscardedQueued else HestiaSignOutDiscard.Discarded
    }

    private class SignOutIntent(
        val destination: HestiaSignOutDestination,
        val keep: HestiaOrigin? = null,
        val loginOnly: Boolean = false,
    ) {
        fun pending() = HestiaInstallationSessionRead.PendingSignOut(destination, keep, loginOnly)

        /** The destination's flag, and for a server to keep, which only Connect names, its address. */
        fun encode(): ByteArray {
            val flag = when {
                loginOnly -> LoginOnlyFlag
                destination == HestiaSignOutDestination.Address -> ChangeServerFlag
                else -> SignOutFlag
            }
            return byteArrayOf(flag.toByte()) + keep?.address.orEmpty().encodeToByteArray()
        }

        companion object {
            /** Null for any other content. */
            fun decode(content: ByteArray): SignOutIntent? {
                val flag = content.firstOrNull()?.toInt()
                val destination = when (flag) {
                    SignOutFlag -> HestiaSignOutDestination.SignIn
                    ChangeServerFlag, LoginOnlyFlag -> HestiaSignOutDestination.Address
                    else -> return null
                }
                if (content.size == 1) return SignOutIntent(destination).takeUnless { flag == LoginOnlyFlag }
                if (destination != HestiaSignOutDestination.Address || content.size > MaxMarkerBytes) return null
                return HestiaOrigin.parse(content.decodeToString(startIndex = 1))
                    ?.let { SignOutIntent(destination, it, loginOnly = flag == LoginOnlyFlag) }
            }
        }
    }

    /**
     * A valid marker names its destination. Otherwise a legacy intent that could not be moved yet still counts,
     * and any other marker content fails closed as a pending sign-out.
     */
    private fun signOutIntent(): SignOutIntent? {
        val stored = try {
            readMarkerBytes(signOut)
        } catch (_: NoSuchFileException) {
            null
        }
        val intent = stored?.let(SignOutIntent::decode)
            ?: legacySignOut?.let {
                try {
                    readMarker(it)
                } catch (_: NoSuchFileException) {
                    null
                }
            }
        return intent ?: stored?.let { SignOutIntent(HestiaSignOutDestination.SignIn) }
    }

    /**
     * Moves a sign-out intent from its legacy location before any other operation. It never removes a record: the
     * sign-out that the intent leaves pending does, through [discardRecord]. Precedence, failing closed:
     * - A valid marker in no-backup storage is newer and wins over any legacy one.
     * - Otherwise a valid legacy marker replaces a missing, empty or invalid marker in no-backup storage, which an
     *   interrupted write may have left. The replacement is published atomically before the legacy marker goes.
     *   If it cannot be published, the legacy marker stays and still counts.
     * - A legacy marker that cannot be read, or is not a valid intent, becomes a sign-out to
     *   the sign-in page. Until that is published it does not count, so the store reports itself unavailable.
     * Any other I/O error leaves the legacy marker in place and the operation reports the store unavailable.
     */
    private fun migrateLegacySignOut() {
        val legacy = legacySignOut ?: return
        val intent = try {
            readMarker(legacy)
        } catch (_: NoSuchFileException) {
            return
        } catch (_: IOException) {
            null
        }
        if (!hasValidMarker()) {
            try {
                publishMarker(intent ?: SignOutIntent(HestiaSignOutDestination.SignIn))
            } catch (failure: IOException) {
                if (intent == null) throw failure
                return
            }
        }
        Files.delete(legacy.toPath())
        syncDirectory(legacy)
    }

    private fun hasValidMarker(): Boolean = try {
        readMarker(signOut) != null
    } catch (_: IOException) {
        false
    }

    private fun readMarker(marker: File): SignOutIntent? = SignOutIntent.decode(readMarkerBytes(marker))

    private fun readMarkerBytes(marker: File): ByteArray =
        Files.newInputStream(marker.toPath()).use { it.readNBytes(MaxMarkerBytes + 1) }

    /** Writes the complete marker beside its destination, syncs it, and only then moves it into place. */
    private fun publishMarker(intent: SignOutIntent) {
        try {
            FileOutputStream(signOutStaging).use { output ->
                output.write(intent.encode())
                output.fd.sync()
            }
            Files.move(signOutStaging.toPath(), signOut.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory(signOut)
        } finally {
            Files.deleteIfExists(signOutStaging.toPath())
        }
    }

    private fun removeRecord(
        expected: HestiaSession,
        checkCurrent: () -> Unit,
        revoke: Boolean,
    ): HestiaInstallationSessionRemoval = when (val stored = readRecord()) {
        HestiaInstallationSessionRead.Missing -> HestiaInstallationSessionRemoval.Missing
        is HestiaInstallationSessionRead.Found -> when {
            !stored.session.matches(expected) -> HestiaInstallationSessionRemoval.DifferentSession
            else -> discardRecord(stored, expected.takeUnless { revoke }, checkCurrent)
        }
        else -> HestiaInstallationSessionRemoval.Unavailable
    }

    /**
     * The only way a record is removed. A readable record's bearer is durably queued for revocation first, unless
     * it is [accounted]: the session whose bearer the caller has already queued or revoked. If it cannot be queued,
     * this throws and the record stays. An unreadable record, whose bearer cannot be recovered, is removed as it
     * is, and so is a superseded one, whose bearer its sign-in's rollback queues.
     */
    private fun discardRecord(
        read: HestiaInstallationSessionRead,
        accounted: HestiaSession?,
        checkCurrent: () -> Unit,
    ): HestiaInstallationSessionRemoval {
        val stored = (read as? HestiaInstallationSessionRead.Found)?.session
        if (stored != null && (accounted == null || !stored.matches(accounted))) enqueueRevocation(stored)
        checkCurrent()
        Files.deleteIfExists(staging.toPath())
        synchronized(CommitLock) {
            unlink(file)
            committedWrites.remove(file.path)
        }
        syncDirectory(file)
        return HestiaInstallationSessionRemoval.Cleared
    }

    /**
     * Makes the removal or publication of [entry] durable by flushing the directory that holds it. Best effort:
     * the change itself has happened, so a failure is neither reported nor logged.
     */
    private fun syncDirectory(entry: File) {
        val directory = entry.parentFile ?: return
        try {
            forceDirectory(directory)
        } catch (_: Exception) {
            // Some file systems cannot open or flush a directory; the entry is still changed.
        }
    }

    private fun encryptionCipher(checkCurrent: () -> Unit): Cipher = try {
        initializeEncryptionCipher()
    } catch (failure: Exception) {
        if (!failure.isUnusableInstallationKey()) throw failure
        checkCurrent()
        keys.delete()
        initializeEncryptionCipher()
    }

    private fun initializeEncryptionCipher(): Cipher = newCipher().apply {
        init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        updateAAD(AssociatedData)
    }

    private sealed interface StoredRecord {
        data class Valid(val session: HestiaSession, val writeId: String?) : StoredRecord
        data class Invalid(val read: HestiaInstallationSessionRead) : StoredRecord
    }

    private fun readRecord(): HestiaInstallationSessionRead = when (val stored = readStoredRecord()) {
        is StoredRecord.Valid -> HestiaInstallationSessionRead.Found(stored.session)
        is StoredRecord.Invalid -> stored.read
    }

    private fun readStoredRecord(): StoredRecord {
        val corrupt = StoredRecord.Invalid(HestiaInstallationSessionRead.Corrupt)
        val envelope = try {
            Files.newInputStream(file.toPath()).use { it.readNBytes(MaxEnvelopeBytes + 1) }
        } catch (_: NoSuchFileException) {
            return StoredRecord.Invalid(HestiaInstallationSessionRead.Missing)
        }
        if (envelope.size !in (HeaderBytes + TagBytes)..MaxEnvelopeBytes || envelope[0] != FormatVersion) {
            return corrupt
        }
        val plain = try {
            val key = keys.current() ?: return corrupt
            val cipher = newCipher().apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBytes * 8, envelope, 1, IvBytes))
                updateAAD(AssociatedData)
            }
            cipher.doFinal(envelope, HeaderBytes, envelope.size - HeaderBytes)
        } catch (_: AEADBadTagException) {
            return corrupt
        } catch (failure: Exception) {
            if (!failure.isUnusableInstallationKey()) throw failure
            return corrupt
        }
        val stored = decodeRecord(plain) ?: return corrupt
        // A superseded sign-in whose record could not be removed is never restored.
        return if (stored.writeId?.let(::isSuperseded) == true) {
            StoredRecord.Invalid(HestiaInstallationSessionRead.Missing)
        } else {
            stored
        }
    }

    private fun decodeRecord(plain: ByteArray): StoredRecord.Valid? = try {
        (Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)) as? JsonObject)
            ?.toInstallationSession()?.let { (session, writeId) -> StoredRecord.Valid(session, writeId) }
    } catch (_: SerializationException) {
        null
    } catch (_: CharacterCodingException) {
        null
    } finally {
        plain.fill(0)
    }

    private suspend fun <T> storageOperation(unavailable: T, operation: (() -> Unit) -> T): T =
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            try {
                synchronized(RecordLock) {
                    context.ensureActive()
                    beforeOperation()
                    migrateLegacySignOut()
                    operation(context::ensureActive)
                }
            } catch (_: IOException) {
                unavailable
            } catch (_: GeneralSecurityException) {
                unavailable
            } catch (_: AndroidKeyStoreException) {
                unavailable
            } catch (_: ProviderException) {
                unavailable
            } catch (_: SecurityException) {
                unavailable
            }
        }

    companion object {
        private const val FormatVersion: Byte = 1
        private const val SignOutFlag = 1
        private const val ChangeServerFlag = 2
        private const val LoginOnlyFlag = 3
        private const val MaxMarkerBytes = 4 * 1024
        private const val IvBytes = 12
        private const val TagBytes = 16
        private const val HeaderBytes = 1 + IvBytes
        private const val MaxEnvelopeBytes = 16 * 1024
        private val AssociatedData = "Vesta Hestia installation session v1".toByteArray(Charsets.UTF_8)
        private val RevocationData = "Vesta Hestia installation revocations v1".toByteArray(Charsets.UTF_8)
        const val MaxRevocations = 8
        private const val MaxRevocationEnvelopeBytes = 64 * 1024
        private val RecordLock = Any()

        // Guards only the commit point (check plus rename) and unlinks, never cryptography or fsync, except for the
        // rare sign-in that replaces another server's login. The main thread never takes it.
        private val CommitLock = Any()
        private val committedWrites = mutableMapOf<String, String>()
        private val supersededWrites: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val Supersession = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        // Five attempts, 1.5 seconds apart in total.
        private const val SupersessionAttempts = 5
        private const val SupersessionRetryMillis = 100L

        fun newWriteId(): String = UUID.randomUUID().toString()

        private fun newCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    }
}

internal interface HestiaInstallationSessionKeys {
    fun current(): SecretKey?
    fun getOrCreate(): SecretKey
    fun delete()
}

internal class AndroidHestiaInstallationSessionKeys(
    private val alias: String = "vesta.hestia.installation-session.v1",
) : HestiaInstallationSessionKeys {
    override fun current(): SecretKey? {
        val key = openKeyStore().getKey(alias, null) ?: return null
        if (key !is SecretKey || !key.algorithm.equals(KeyProperties.KEY_ALGORITHM_AES, ignoreCase = true)) {
            throw InvalidKeyException("Installation session key type is invalid")
        }
        return key
    }

    override fun delete() = openKeyStore().deleteEntry(alias)

    override fun getOrCreate(): SecretKey = current() ?: KeyGenerator
        .getInstance(KeyProperties.KEY_ALGORITHM_AES, Provider)
        .apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUnlockedDeviceRequired(true)
                    .build(),
            )
        }
        .generateKey()

    private fun openKeyStore(): KeyStore = KeyStore.getInstance(Provider).apply { load(null) }

    private companion object {
        const val Provider = "AndroidKeyStore"
    }
}

private fun Throwable.isUnusableInstallationKey(): Boolean = when (this) {
    is KeyPermanentlyInvalidatedException, is KeyExpiredException -> true
    is AndroidKeyStoreException -> when (numericErrorCode) {
        AndroidKeyStoreException.ERROR_KEY_DOES_NOT_EXIST,
        AndroidKeyStoreException.ERROR_KEY_CORRUPTED,
        AndroidKeyStoreException.ERROR_INCORRECT_USAGE -> true
        else -> false
    }
    // Android Keystore may report a locked device as an InvalidKeyException subclass,
    // or wrap the underlying platform error in an InvalidKeyException or a ProviderException.
    is InvalidKeyException -> javaClass == InvalidKeyException::class.java &&
        (cause?.isUnusableInstallationKey() ?: true)
    // AndroidKeyStoreSpi wraps the permanent invalidation without a cause.
    is UnrecoverableKeyException -> when (val reason = cause) {
        null, is IllegalArgumentException -> true
        else -> reason.isUnusableInstallationKey()
    }
    is KeyStoreException, is ProviderException -> cause?.isUnusableInstallationKey() == true
    else -> false
}

private fun HestiaSession.canPersist(): Boolean =
    origin.address.length <= 2_048 && user.length <= 1_024 &&
        user.isNotBlank() && user.none(Char::isISOControl) && bearerToken.isHestiaBearerValue()

/** Compares bearers in constant time for equal lengths, without logging or keeping either. */
internal fun sameBearer(first: String, second: String): Boolean =
    MessageDigest.isEqual(first.toByteArray(Charsets.UTF_8), second.toByteArray(Charsets.UTF_8))

/** The same session: origin, actor and, compared in constant time, bearer. */
internal fun HestiaSession.matches(expected: HestiaSession): Boolean =
    origin == expected.origin && user == expected.user && sameBearer(bearerToken, expected.bearerToken)

private fun HestiaSession.encodeRevocation(): JsonObject = buildJsonObject {
    put("origin", origin.address)
    put("actor", user)
    put("token", bearerToken)
}

private fun HestiaSession.encodeRecord(writeId: String): JsonObject = buildJsonObject {
    put("origin", origin.address)
    put("actor", user)
    put("token", bearerToken)
    put("write", writeId)
}

/** Returns the session and the id of the write that stored it; records from before write ids have none. */
private fun JsonObject.toInstallationSession(): Pair<HestiaSession, String?>? {
    if (keys != setOf("origin", "actor", "token") && keys != setOf("origin", "actor", "token", "write")) return null
    // The write id names a marker file, so it is limited to the characters of a UUID.
    val writeId = if ("write" in keys) recordString("write")?.takeIf(WriteIdPattern::matches) ?: return null else null
    val address = recordString("origin") ?: return null
    val origin = HestiaOrigin.parse(address)?.takeIf { it.address == address } ?: return null
    val actor = recordString("actor") ?: return null
    val token = recordString("token") ?: return null
    return HestiaSession(origin, actor, token).takeIf { it.canPersist() }?.let { it to writeId }
}

private fun JsonObject.recordString(field: String): String? =
    (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content

private val WriteIdPattern = Regex("[A-Za-z0-9-]{1,64}")
