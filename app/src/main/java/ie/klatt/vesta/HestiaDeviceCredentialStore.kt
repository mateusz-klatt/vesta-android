package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.ProviderException
import java.time.Instant
import java.time.format.DateTimeParseException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class HestiaDeviceScope(val wireValue: String) {
    Receipts("receipts"),
    Device("device"),
    /** A future server scope. It is stored only long enough for the gate to refuse it. */
    Unknown("unknown"),
}

/** A credential issued by native device exchange, separate from the installation session. */
internal class HestiaDeviceCredential private constructor(
    val origin: HestiaOrigin,
    val actor: String,
    val owner: String,
    val ownerKey: String,
    val scope: HestiaDeviceScope,
    val tokenId: String,
    // The server can extend this issuance-time expiry when the device is used.
    val expiresAt: Instant,
    val issuedPermissions: Set<String>,
    val token: String,
    /** Set only after the server explicitly rejects this bearer as expired. */
    val expired: Boolean,
    /** Set once this installed bearer is queued for revocation; it is no longer used. */
    val revoking: Boolean,
) {
    /** An expired bearer has nothing left to revoke. */
    fun asExpired(): HestiaDeviceCredential = marked(expired = true, revoking = false)

    fun asRevoking(): HestiaDeviceCredential = marked(expired, revoking = true)

    private fun marked(expired: Boolean, revoking: Boolean) = HestiaDeviceCredential(
        origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token, expired, revoking,
    )

    companion object {
        private const val BudgetView = "budget.view"
        private val OwnerKeyPattern = Regex("[A-Za-z0-9_-]{43}")

        fun fromExchange(session: HestiaSession, reply: JsonObject): HestiaDeviceCredential? =
            decode(session.origin, reply, expired = false)?.takeIf { it.actor == session.user && it.token != session.bearerToken }

        internal fun restore(record: JsonObject): HestiaDeviceCredential? {
            val origin = record["origin"].stringValue()?.let(HestiaOrigin::parse) ?: return null
            return decode(
                origin,
                record,
                expired = record["expired"] == JsonPrimitive(true),
                revoking = record["revoking"] == JsonPrimitive(true),
            )
        }

        private fun decode(
            origin: HestiaOrigin,
            body: JsonObject,
            expired: Boolean,
            revoking: Boolean = false,
        ): HestiaDeviceCredential? {
            val token = body["token"].stringValue()?.takeIf(String::isHestiaBearerValue) ?: return null
            val actor = body["actor"].stringValue()?.takeUnless(String::isBlank) ?: return null
            val owner = body["owner"].stringValue()?.takeUnless(String::isBlank) ?: return null
            val ownerKey = body["owner_key"].stringValue()?.takeIf(OwnerKeyPattern::matches) ?: return null
            val scopeText = body["scope"].stringValue()?.takeUnless(String::isBlank) ?: return null
            val scope = when (scopeText) {
                HestiaDeviceScope.Receipts.wireValue -> HestiaDeviceScope.Receipts
                HestiaDeviceScope.Device.wireValue -> HestiaDeviceScope.Device
                else -> HestiaDeviceScope.Unknown
            }
            val tokenId = body["token_id"].stringValue()?.takeIf {
                it.length <= 1_024 && it.isNotBlank() && it.none(Char::isISOControl)
            } ?: return null
            val expiryText = body["expires_at"].stringValue() ?: return null
            val expiresAt = try {
                Instant.parse(expiryText)
            } catch (_: DateTimeParseException) {
                return null
            }
            val permissions = body["issued_permissions"] as? JsonArray ?: return null
            val issuedPermissions = permissions.map {
                it.stringValue()?.takeUnless(String::isBlank) ?: return null
            }.toSet()
            // A future scope still decodes. Known scopes keep today's shape: budget.view belongs only to
            // a device token, including one whose owner is the ledger the actor was delegated.
            if (scope != HestiaDeviceScope.Unknown &&
                (issuedPermissions.isEmpty() || (BudgetView in issuedPermissions) != (scope == HestiaDeviceScope.Device))
            ) {
                return null
            }
            return HestiaDeviceCredential(origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token, expired, revoking)
        }
    }
}

internal sealed interface HestiaDeviceCredentialRead {
    data class Found(
        val credential: HestiaDeviceCredential,
        val discardCorruptInstalled: Boolean = false,
    ) : HestiaDeviceCredentialRead
    data object Missing : HestiaDeviceCredentialRead
    data object Corrupt : HestiaDeviceCredentialRead
    data object Unavailable : HestiaDeviceCredentialRead
}

/** @param complete false when an entry or the queue could not be read, so another run is needed. */
internal class HestiaDeviceRevocations(val credentials: List<HestiaDeviceCredential>, val complete: Boolean)

internal sealed interface HestiaDeviceRevocationReservation {
    data class Reserved(val attempt: Int) : HestiaDeviceRevocationReservation
    data object Exhausted : HestiaDeviceRevocationReservation
    data object Unavailable : HestiaDeviceRevocationReservation
}

internal enum class HestiaDeviceCredentialRemoval {
    Cleared, Missing, DifferentCredential, Unavailable,
}

internal enum class HestiaDeviceCredentialAvailability {
    Empty, Present, Unavailable,
}

internal enum class HestiaDeviceCredentialSave {
    Saved, AlreadyInstalled, DifferentCredential, Unavailable,
}

/** Held from a replacement's journal entry until it settles, so start-up recovery leaves that entry alone. */
internal val HestiaDeviceReplacementLock = kotlinx.coroutines.sync.Mutex()

internal open class HestiaDeviceCredentialStore(
    noBackupDirectory: File,
    private val keys: HestiaDeviceCredentialKeys,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, AndroidHestiaDeviceCredentialKeys)

    private val file = File(noBackupDirectory, "hestia-device-credential.v1")
    private val pendingRevocations = File(noBackupDirectory, "hestia-device-revocations.v1")
    /** Expired slots this installation no longer holds, which only their owner can still remove on the server. */
    private val expiredSlots = File(noBackupDirectory, "hestia-device-expired-slots.v1")

    open suspend fun read(origin: HestiaOrigin, actor: String): HestiaDeviceCredentialRead =
        storageOperation(HestiaDeviceCredentialRead.Unavailable) {
            val stored = readActive()
            if (stored is HestiaDeviceCredentialRead.Found && (stored.credential.origin != origin ||
                    stored.credential.actor != actor)) {
                HestiaDeviceCredentialRead.Missing
            } else {
                stored
            }
        }

    /** The installed credential whatever session is signed in; for background away-alarm reports only. */
    open suspend fun readInstalled(): HestiaDeviceCredentialRead =
        storageOperation(HestiaDeviceCredentialRead.Unavailable) { readActive() }

    /** Expired slots kept until their owner can remove them; hestia has no such call for this app yet. */
    suspend fun readExpiredSlots(): List<HestiaDeviceCredential> = storageOperation(emptyList()) {
        expiredSlots.listFiles { _, name -> name.endsWith(SlotSuffix) }.orEmpty()
            .mapNotNull { (readEntry(it) as? HestiaDeviceCredentialRead.Found)?.credential }
    }

    /**
     * Deletes an installed record that cannot be decrypted or decoded. It holds no bearer this app can send,
     * so there is nothing to revoke. A record that has since become readable, or a locked key, is left alone.
     * When [requireQueuedRecovery] is set, the encrypted queue must record the outstanding cleanup.
     */
    suspend fun discardCorrupt(requireQueuedRecovery: Boolean = false): Boolean = storageOperation(false) {
        when (readRecord()) {
            HestiaDeviceCredentialRead.Corrupt -> {
                if (requireQueuedRecovery && revocationEntries().orEmpty().none { it.discardsCorruptInstalled() }) {
                    return@storageOperation false
                }
                deleteFiles()
                true
            }
            HestiaDeviceCredentialRead.Missing -> true
            is HestiaDeviceCredentialRead.Found, HestiaDeviceCredentialRead.Unavailable -> false
        }
    }

    suspend fun clearIfCurrent(expected: HestiaDeviceCredential): HestiaDeviceCredentialRemoval =
        storageOperation(HestiaDeviceCredentialRemoval.Unavailable) {
            when (val stored = readRecord()) {
                HestiaDeviceCredentialRead.Missing -> HestiaDeviceCredentialRemoval.Missing
                HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                    HestiaDeviceCredentialRemoval.Unavailable
                is HestiaDeviceCredentialRead.Found -> {
                    if (stored.credential.matchesBearer(expected)) {
                        deleteFiles()
                        HestiaDeviceCredentialRemoval.Cleared
                    } else {
                        HestiaDeviceCredentialRemoval.DifferentCredential
                    }
                }
            }
        }

    /** An expired record, or one queued for revocation, no longer holds the slot: a fresh pair may replace it. */
    suspend fun availability(verifyWritable: Boolean = false): HestiaDeviceCredentialAvailability =
        storageOperation(HestiaDeviceCredentialAvailability.Unavailable) {
            when (val stored = readActive()) {
                HestiaDeviceCredentialRead.Missing -> emptyAvailability(verifyWritable)
                is HestiaDeviceCredentialRead.Found -> if (stored.credential.expired) {
                    emptyAvailability(verifyWritable)
                } else {
                    HestiaDeviceCredentialAvailability.Present
                }
                HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                    HestiaDeviceCredentialAvailability.Unavailable
            }
        }

    private fun emptyAvailability(verifyWritable: Boolean): HestiaDeviceCredentialAvailability =
        if (verifyWritable && (!Files.isWritable(file.toPath().parent) || encryptionCipher().iv.size != IvBytes)) {
            HestiaDeviceCredentialAvailability.Unavailable
        } else {
            HestiaDeviceCredentialAvailability.Empty
        }

    /**
     * Installs [credential] in an empty slot. An expired record is replaced, and its slot identity is kept in a
     * separate record for owner cleanup. A record already queued for revocation first moves to its own queue entry.
     */
    suspend fun saveIfEmpty(credential: HestiaDeviceCredential): HestiaDeviceCredentialSave =
        storageOperation(HestiaDeviceCredentialSave.Unavailable) {
            when (val stored = readRecord()) {
                HestiaDeviceCredentialRead.Missing -> saved(writeRecord(credential))
                is HestiaDeviceCredentialRead.Found -> {
                    val current = stored.credential
                    when {
                        current.matchesBearer(credential) -> HestiaDeviceCredentialSave.AlreadyInstalled
                        current.revoking -> saved(writeRevocation(current) && writeRecord(credential))
                        current.expired -> saved(writeExpiredSlot(current) && writeRecord(credential))
                        else -> HestiaDeviceCredentialSave.DifferentCredential
                    }
                }
                HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                    HestiaDeviceCredentialSave.Unavailable
            }
        }

    /** Compare-and-swap: writes [replacement] only while the store still holds [expected]. */
    suspend fun replaceIfCurrent(expected: HestiaDeviceCredential, replacement: HestiaDeviceCredential): Boolean =
        storageOperation(false) {
            val stored = readRecord()
            stored is HestiaDeviceCredentialRead.Found && !stored.credential.revoking &&
                stored.credential.matchesBearer(expected) && writeRecord(replacement)
        }

    /** Records that hestia reported [credential] expired, keeping its slot identity whether or not it is installed. */
    suspend fun expire(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        when (val stored = readRecord()) {
            HestiaDeviceCredentialRead.Unavailable -> false
            HestiaDeviceCredentialRead.Missing, HestiaDeviceCredentialRead.Corrupt ->
                writeExpiredSlot(credential.asExpired())
            is HestiaDeviceCredentialRead.Found -> if (stored.credential.matchesBearer(credential)) {
                writeRecord(stored.credential.asExpired())
            } else {
                writeExpiredSlot(credential.asExpired())
            }
        }
    }

    private fun writeExpiredSlot(credential: HestiaDeviceCredential): Boolean {
        Files.createDirectories(expiredSlots.toPath())
        val name = digest("${credential.origin.address}\n${credential.ownerKey}\n${credential.tokenId}") + SlotSuffix
        return writeRecord(credential, File(expiredSlots, name))
    }

    /** Retains the slot identity for owner-side cleanup. A delayed denial cannot mark a replacement. */
    suspend fun markExpired(origin: HestiaOrigin, token: String): Boolean = storageOperation(false) {
        when (val stored = readRecord()) {
            HestiaDeviceCredentialRead.Missing -> true
            HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable -> false
            is HestiaDeviceCredentialRead.Found -> {
                val current = stored.credential
                current.origin != origin || current.token != token || current.expired || writeRecord(current.asExpired())
            }
        }
    }

    /**
     * Commits a bearer to the revoke queue. The installed record is flagged in place, in one atomic write: it is then
     * both the queue entry and hidden from use, so neither can be lost without the other. Any other bearer gets
     * its own record. [discardCorruptInstalled] records cleanup owed when the bearer came from memory.
     */
    suspend fun queueRevocation(
        credential: HestiaDeviceCredential,
        discardCorruptInstalled: Boolean = false,
    ): Boolean = storageOperation(false) {
        val stored = readRecord()
        if (stored is HestiaDeviceCredentialRead.Found && stored.credential.matchesBearer(credential)) {
            stored.credential.revoking || writeRecord(stored.credential.asRevoking())
        } else {
            writeRevocation(credential, discardCorruptInstalled && stored == HestiaDeviceCredentialRead.Corrupt)
        }
    }

    private fun writeRevocation(credential: HestiaDeviceCredential, discardCorruptInstalled: Boolean = false): Boolean {
        Files.createDirectories(pendingRevocations.toPath())
        val queued = revocationFile(credential)
        return writeRecord(credential, queued, discardCorruptInstalled || queued.discardsCorruptInstalled())
    }

    private fun File.discardsCorruptInstalled(): Boolean =
        (readEntry(this) as? HestiaDeviceCredentialRead.Found)?.discardCorruptInstalled == true

    private fun revocationEntries(): Array<File>? = pendingRevocations.listFiles { _, name -> name.endsWith(RevocationSuffix) }

    /**
     * Every bearer still to revoke. An entry that cannot be read now leaves the queue incomplete, so the worker
     * drains the others and retries. One that cannot be decrypted or decoded holds no bearer: it is set aside.
     * The drain can also finish recorded cleanup of a corrupt installed record before sending its revoke.
     */
    suspend fun readRevocations(recoverCorruptInstalled: Boolean = false): HestiaDeviceRevocations =
        storageOperation(HestiaDeviceRevocations(emptyList(), complete = false)) {
            val credentials = mutableListOf<HestiaDeviceCredential>()
            var complete = true
            val installed = readEntry(file)
            var recover = recoverCorruptInstalled && installed == HestiaDeviceCredentialRead.Corrupt
            when (installed) {
                is HestiaDeviceCredentialRead.Found -> if (installed.credential.revoking) credentials += installed.credential
                HestiaDeviceCredentialRead.Unavailable -> complete = false
                HestiaDeviceCredentialRead.Missing, HestiaDeviceCredentialRead.Corrupt -> Unit
            }
            val files = revocationEntries()
            if (files == null && Files.exists(pendingRevocations.toPath())) complete = false
            for (pending in files.orEmpty().sortedBy { it.name }) {
                when (val entry = readEntry(pending)) {
                    is HestiaDeviceCredentialRead.Found -> {
                        if (recover && entry.discardCorruptInstalled) {
                            try {
                                deleteFiles()
                                recover = false
                            } catch (_: IOException) {
                                complete = false
                                continue
                            }
                        }
                        credentials += entry.credential
                    }
                    HestiaDeviceCredentialRead.Unavailable -> complete = false
                    HestiaDeviceCredentialRead.Corrupt -> quarantine(pending)
                    HestiaDeviceCredentialRead.Missing -> Unit
                }
            }
            HestiaDeviceRevocations(credentials, complete)
        }

    /** One of several records. The key of an older one may be refused while the others can be read. */
    private fun readEntry(source: File): HestiaDeviceCredentialRead = try {
        readRecord(source)
    } catch (_: IOException) {
        HestiaDeviceCredentialRead.Unavailable
    } catch (_: GeneralSecurityException) {
        HestiaDeviceCredentialRead.Unavailable
    } catch (_: ProviderException) {
        HestiaDeviceCredentialRead.Unavailable
    }

    private fun quarantine(pending: File) {
        try {
            val aside = File(pending.parentFile, pending.name.removeSuffix(RevocationSuffix) + QuarantineSuffix)
            Files.move(pending.toPath(), aside.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: IOException) {
            // Left in place: it is skipped again on the next run.
        }
    }

    /**
     * Records [credential], about to be replaced, so that it is revoked even if the process dies after the swap.
     * The revoke worker ignores it until [settleRetirements].
     */
    suspend fun journalRetirement(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        Files.createDirectories(pendingRevocations.toPath())
        writeRecord(credential, revocationFile(credential, RetirementSuffix))
    }

    suspend fun dropRetirement(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        Files.deleteIfExists(revocationFile(credential, RetirementSuffix).toPath())
        true
    }

    /** A journalled token still installed was never replaced; any other is queued for revocation. */
    suspend fun settleRetirements() = storageOperation(Unit) {
        val installed = readRecord()
        if (installed == HestiaDeviceCredentialRead.Unavailable) return@storageOperation
        for (entry in pendingRevocations.listFiles { _, name -> name.endsWith(RetirementSuffix) }.orEmpty()) {
            val retired = (readEntry(entry) as? HestiaDeviceCredentialRead.Found)?.credential ?: continue
            if (installed is HestiaDeviceCredentialRead.Found && installed.credential.matchesBearer(retired)) {
                Files.deleteIfExists(entry.toPath())
            } else {
                val queued = File(entry.parentFile, entry.name.removeSuffix(RetirementSuffix) + RevocationSuffix)
                if (queued.discardsCorruptInstalled()) {
                    Files.deleteIfExists(entry.toPath())
                } else {
                    Files.move(entry.toPath(), queued.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                }
            }
        }
    }

    suspend fun dropRevocation(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val queued = revocationFile(credential)
        // A recovery obligation can be added while the worker is waiting for the server.
        if (queued.discardsCorruptInstalled()) {
            when (readRecord()) {
                HestiaDeviceCredentialRead.Corrupt -> deleteFiles()
                HestiaDeviceCredentialRead.Unavailable -> return@storageOperation false
                HestiaDeviceCredentialRead.Missing, is HestiaDeviceCredentialRead.Found -> Unit
            }
        }
        Files.deleteIfExists(queued.toPath())
        Files.deleteIfExists(revocationFile(credential, RefusalSuffix).toPath())
        true
    }

    /** Reserves a possible refusal. A provisional byte still counts if the prior attempt could not settle it. */
    suspend fun reserveRevocationAttempt(
        credential: HestiaDeviceCredential,
        limit: Int,
    ): HestiaDeviceRevocationReservation =
        storageOperation(HestiaDeviceRevocationReservation.Unavailable) {
            val count = revocationFile(credential, RefusalSuffix)
            Files.createDirectories(pendingRevocations.toPath())
            RandomAccessFile(count, "rw").use { file ->
                val usedAttempts = file.length()
                if (usedAttempts >= limit) return@storageOperation HestiaDeviceRevocationReservation.Exhausted
                file.seek(usedAttempts)
                file.write(ProvisionalRefusal)
                file.fd.sync()
                HestiaDeviceRevocationReservation.Reserved(usedAttempts.toInt() + 1)
            }
        }

    /** Confirms the reservation after a permanent refusal. */
    suspend fun confirmRevocationRefusal(credential: HestiaDeviceCredential, attempt: Int): Boolean =
        storageOperation(false) {
            FileChannel.open(revocationFile(credential, RefusalSuffix).toPath(), WRITE).use {
                if (it.write(ByteBuffer.wrap(byteArrayOf(ConfirmedRefusal)), attempt.toLong() - 1) != 1) {
                    return@storageOperation false
                }
                it.force(true)
                true
            }
        }

    /** Returns the reservation after a non-refusal when the counter is writable. */
    suspend fun refundRevocationAttempt(credential: HestiaDeviceCredential, attempt: Int) = storageOperation(Unit) {
        FileChannel.open(revocationFile(credential, RefusalSuffix).toPath(), WRITE).use {
            it.truncate(attempt.toLong() - 1)
            it.force(true)
        }
    }

    suspend fun resetRefusals() = storageOperation(Unit) {
        pendingRevocations.listFiles { _, name -> name.endsWith(RefusalSuffix) }.orEmpty()
            .forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun revocationFile(credential: HestiaDeviceCredential, suffix: String = RevocationSuffix): File {
        return File(pendingRevocations, digest("${credential.origin.address}\n${credential.token}") + suffix)
    }

    private fun digest(key: String): String = MessageDigest.getInstance("SHA-256")
        .digest(key.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * The installed record as the app may use it. One queued for revocation (sign-out) is already given up,
     * so it is ignored while the revoke worker has yet to run.
     */
    private fun readActive(): HestiaDeviceCredentialRead {
        val stored = readRecord()
        return if (stored is HestiaDeviceCredentialRead.Found && stored.credential.revoking) {
            HestiaDeviceCredentialRead.Missing
        } else {
            stored
        }
    }

    private fun saved(written: Boolean): HestiaDeviceCredentialSave =
        if (written) HestiaDeviceCredentialSave.Saved else HestiaDeviceCredentialSave.Unavailable

    suspend fun save(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        writeRecord(credential)
    }

    suspend fun clear(): Boolean = storageOperation(false) {
        deleteFiles()
        true
    }

    private fun writeRecord(
        credential: HestiaDeviceCredential,
        destination: File = file,
        discardCorruptInstalled: Boolean = false,
    ): Boolean {
        val staging = stagingFor(destination)
        val cipher = encryptionCipher()
        val iv = cipher.iv
        val plain = credential.encodeRecord(discardCorruptInstalled).toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            if (iv.size != IvBytes || plain.size > MaxEnvelopeBytes - IvBytes - TagBytes - 1) {
                return false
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
            Files.move(staging.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
        return true
    }

    private fun encryptionCipher(): Cipher = newCipher().apply {
        init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        updateAAD(AssociatedData)
    }

    private fun stagingFor(destination: File): File = File(destination.parentFile, "${destination.name}.tmp")

    private fun deleteFiles() {
        try {
            Files.deleteIfExists(stagingFor(file).toPath())
        } finally {
            Files.deleteIfExists(file.toPath())
        }
    }

    /** Reads [source]. A record still under the older key is moved to the current one while that key can be used. */
    private fun readRecord(source: File = file): HestiaDeviceCredentialRead {
        val envelope = try {
            Files.newInputStream(source.toPath()).use { it.readNBytes(MaxEnvelopeBytes + 1) }
        } catch (_: NoSuchFileException) {
            return HestiaDeviceCredentialRead.Missing
        }
        if (envelope.size !in (IvBytes + TagBytes + 1)..MaxEnvelopeBytes || envelope[0] !in ReadableVersions) {
            return HestiaDeviceCredentialRead.Corrupt
        }
        val unlockedOnly = envelope[0] == UnlockedOnlyFormatVersion
        val key = (if (unlockedOnly) keys.unlockedOnly() else keys.current()) ?: return HestiaDeviceCredentialRead.Unavailable
        val cipher = newCipher().apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBytes * 8, envelope, 1, IvBytes))
            updateAAD(AssociatedData)
        }
        val plain = try {
            cipher.doFinal(envelope, IvBytes + 1, envelope.size - IvBytes - 1)
        } catch (_: AEADBadTagException) {
            return HestiaDeviceCredentialRead.Corrupt
        }
        val decoded = decodeRecord(plain) ?: return HestiaDeviceCredentialRead.Corrupt
        if (unlockedOnly) moveToCurrentKey(decoded, source)
        return decoded
    }

    /** The older record stays in place, and readable while unlocked, unless the new one is written completely. */
    private fun moveToCurrentKey(record: HestiaDeviceCredentialRead.Found, source: File) {
        try {
            writeRecord(record.credential, source, record.discardCorruptInstalled)
        } catch (_: IOException) {
            // The next unlocked read tries again.
        } catch (_: GeneralSecurityException) {
            // As above.
        } catch (_: ProviderException) {
            // As above.
        }
    }

    private fun decodeRecord(plain: ByteArray): HestiaDeviceCredentialRead.Found? = try {
        (Json.parseToJsonElement(plain.toString(Charsets.UTF_8)) as? JsonObject)?.let { record ->
            HestiaDeviceCredential.restore(record)?.let { credential ->
                HestiaDeviceCredentialRead.Found(
                    credential,
                    discardCorruptInstalled = record[DiscardCorruptInstalledField] == JsonPrimitive(true),
                )
            }
        }
    } catch (_: SerializationException) {
        null
    } finally {
        plain.fill(0)
    }

    private suspend fun <T> storageOperation(unavailable: T, operation: () -> T): T = withContext(Dispatchers.IO) {
        try {
            // Separate instances in the app share the same active record and staging filename.
            synchronized(RecordLock, operation)
        } catch (_: IOException) {
            unavailable
        } catch (_: GeneralSecurityException) {
            unavailable
        } catch (_: ProviderException) {
            unavailable
        } catch (_: SecurityException) {
            unavailable
        }
    }

    companion object {
        /** Written up to 2.1.0, under a key that Android refuses while the screen is locked. */
        private const val UnlockedOnlyFormatVersion: Byte = 1
        private const val FormatVersion: Byte = 2
        private val ReadableVersions = setOf(UnlockedOnlyFormatVersion, FormatVersion)
        private const val IvBytes = 12
        private const val TagBytes = 16
        private const val MaxEnvelopeBytes = 16 * 1024
        private const val RevocationSuffix = ".revoke"
        private const val RefusalSuffix = ".refused"
        // Existing counters already use zero bytes for confirmed refusals.
        private const val ConfirmedRefusal: Byte = 0
        private const val ProvisionalRefusal = 1
        private const val RetirementSuffix = ".retire"
        private const val SlotSuffix = ".slot"
        private const val QuarantineSuffix = ".corrupt"
        private val AssociatedData = "Vesta Hestia device credential v1".toByteArray(Charsets.UTF_8)
        private val RecordLock = Any()

        private fun newCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    }
}

internal interface HestiaDeviceCredentialKeys {
    fun current(): SecretKey?
    fun getOrCreate(): SecretKey

    /** The key of records written up to 2.1.0, usable only while the device is unlocked. It is never created. */
    fun unlockedOnly(): SecretKey? = null
}

/**
 * A geofence can wake a stopped app while the phone is locked in a pocket, and the away alarm then needs the device
 * token. So this key works on a locked phone. The files stay in credential-encrypted storage, which is closed until
 * the first unlock after a boot, and the key can't leave the device.
 */
private object AndroidHestiaDeviceCredentialKeys : HestiaDeviceCredentialKeys {
    private const val Provider = "AndroidKeyStore"
    private const val UnlockedOnlyAlias = "vesta.hestia.device-credential.v1"
    private const val Alias = "vesta.hestia.device-credential.v2"

    override fun current(): SecretKey? = find(Alias)

    override fun unlockedOnly(): SecretKey? = find(UnlockedOnlyAlias)

    private fun find(alias: String): SecretKey? {
        val store = KeyStore.getInstance(Provider).apply { load(null) }
        val key = store.getKey(alias, null) ?: return null
        return key as? SecretKey ?: throw KeyStoreException("Device credential key type is invalid")
    }

    override fun getOrCreate(): SecretKey = current() ?: KeyGenerator
        .getInstance(KeyProperties.KEY_ALGORITHM_AES, Provider)
        .apply {
            init(
                KeyGenParameterSpec.Builder(Alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }
        .generateKey()
}

private fun JsonElement?.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun HestiaDeviceCredential.matchesBearer(other: HestiaDeviceCredential): Boolean =
    origin == other.origin && actor == other.actor && owner == other.owner && ownerKey == other.ownerKey &&
        tokenId == other.tokenId && token == other.token

private const val DiscardCorruptInstalledField = "discard_corrupt_installed"

private fun HestiaDeviceCredential.encodeRecord(discardCorruptInstalled: Boolean): JsonObject = buildJsonObject {
    put("origin", origin.address)
    put("actor", actor)
    put("owner", owner)
    put("owner_key", ownerKey)
    put("scope", scope.wireValue)
    put("token_id", tokenId)
    put("expires_at", expiresAt.toString())
    put("issued_permissions", JsonArray(issuedPermissions.sorted().map(::JsonPrimitive)))
    put("token", token)
    if (expired) put("expired", true)
    if (revoking) put("revoking", true)
    if (discardCorruptInstalled) put(DiscardCorruptInstalledField, true)
}

private val HestiaBearerPattern = Regex("[A-Za-z0-9._~+/-]+=*")

internal fun String.isHestiaBearerValue(): Boolean = length <= 2_048 && HestiaBearerPattern.matches(this)
