package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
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

    /** Still enrolls this phone in its server's household quorum, so leaving that server has to revoke it. */
    val needsPresenceRevocation: Boolean
        get() = !expired && HestiaPresenceReportPermission in issuedPermissions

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
    data class Found(val credential: HestiaDeviceCredential) : HestiaDeviceCredentialRead
    data object Missing : HestiaDeviceCredentialRead
    data object Corrupt : HestiaDeviceCredentialRead
    data object Unavailable : HestiaDeviceCredentialRead
}

/** @param complete false when an entry or the queue could not be read, so another run is needed. */
internal class HestiaDeviceRevocations(val credentials: List<HestiaDeviceCredential>, val complete: Boolean)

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
    private val owedSignOut = File(noBackupDirectory, "hestia-sign-out-owed.v1")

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

    /** The accounts ([alarmAccountKey]) on servers other than [origin] that this phone holds, or still has to revoke, a token of. */
    suspend fun accountsElsewhere(origin: HestiaOrigin): Set<String> =
        storageOperation(emptySet()) { elsewhere(origin) }

    private fun elsewhere(origin: HestiaOrigin): Set<String> {
        val installed = (readActive() as? HestiaDeviceCredentialRead.Found)?.credential
        return (listOfNotNull(installed) + queuedRevocations().credentials)
            .filter { it.origin != origin }
            .mapTo(mutableSetOf()) { alarmAccountKey(it.origin, it.actor) }
    }

    /**
     * Records what a sign-out owes, before anything goes. The installed token is named by its sealed record, so a
     * locked vault is no obstacle: whoever first reads the vault once it opens finds that token queued for its revoke.
     *
     * @param keep the server Connect has reached, whose own records stay.
     */
    suspend fun recordSignOut(keep: HestiaOrigin?, accounts: Set<String>): Boolean =
        withContext(Dispatchers.IO) { recordNow(keep, accounts) }

    /** [recordSignOut] of one left pending, with every account known to be left. [saved] is its login. Blocks. */
    fun recordPendingSignOut(keep: HestiaOrigin?, saved: HestiaSession?): Boolean {
        if (keep == null) return recordNow(null, emptySet())
        val login = saved?.takeIf { it.origin != keep }?.let { alarmAccountKey(it.origin, it.user) }
        return recordNow(keep, locked(emptySet()) { elsewhere(keep) } + listOfNotNull(login))
    }

    private fun recordNow(keep: HestiaOrigin?, accounts: Set<String>): Boolean =
        locked(false, settle = false) {
            val earlier = readOwed()
            val device = envelopeDigest()
            // An earlier sign-out may already owe this same token, whichever server is kept now.
            val sameDevice = device != null && earlier?.device == device && earlier.deviceKeep != keep
            writeOwed(
                HestiaOwedSignOut(
                    device = device,
                    deviceKeep = keep.takeUnless { sameDevice },
                    local = true,
                    keep = keep.takeUnless { earlier != null && earlier.local && earlier.keep == null },
                    accounts = accounts + earlier?.takeIf { it.local }?.accounts.orEmpty(),
                ),
            )
            true
        }

    suspend fun owedSignOut(): HestiaOwedSignOut? = storageOperation(null, settle = false) {
        try {
            settleOwedDevice()
        } catch (_: GeneralSecurityException) {
            // Still locked: the token stays owed.
        } catch (_: ProviderException) {
            // Likewise.
        }
        readOwed()
    }

    /** [owedSignOut] as it was last written, without waiting for an operation under way. */
    fun peekOwedSignOut(): HestiaOwedSignOut? = readOwed()

    /**
     * The away intent and alerts that [applied] names are gone. A record that has changed since stays, for another
     * run, and so does one whose locked token may still name an owner, unless it goes [entirely]: a login ends what
     * is another account's itself.
     */
    suspend fun settleLocalSignOut(applied: HestiaOwedSignOut, entirely: Boolean = false): Boolean =
        storageOperation(false, settle = false) {
            if (readOwed() != applied) return@storageOperation false
            if (entirely || applied.keep == null || applied.device == null) writeOwed(applied.copy(local = false))
            true
        }

    /** Somebody has signed in: whatever is here from now on is theirs. */
    suspend fun endLocalSignOut(): Boolean = storageOperation(false, settle = false) {
        readOwed()?.let { writeOwed(it.copy(local = false)) }
        true
    }

    /** Takes [endLocalSignOut] back, for a sign-in that was superseded after it. [earlier] is the record before it. */
    suspend fun reopenLocalSignOut(earlier: HestiaOwedSignOut): Boolean = storageOperation(false, settle = false) {
        // The token and the server it is spared for stay as they are now, together.
        val now = readOwed() ?: earlier.copy(device = null, deviceKeep = null)
        writeOwed(now.copy(local = true, keep = earlier.keep, accounts = earlier.accounts + now.accounts))
        true
    }

    /** Queues the token that a sign-out left owed, once its record can be read. */
    private fun settleOwedDevice() {
        val owed = readOwed() ?: return
        val device = owed.device ?: return
        if (envelopeDigest() == device) {
            val stored = readRecord()
            if (stored == HestiaDeviceCredentialRead.Unavailable) return
            val credential = (stored as? HestiaDeviceCredentialRead.Found)?.credential
            if (credential != null && credential.origin != owed.deviceKeep) {
                // First, as the rewritten record no longer matches.
                writeOwed(owed.copy(accounts = owed.accounts + alarmAccountKey(credential.origin, credential.actor)))
                if (credential.needsPresenceRevocation && !credential.revoking &&
                    !writeRecord(credential.asRevoking())
                ) {
                    throw IOException("Device revoke not queued")
                }
            }
        }
        readOwed()?.let { writeOwed(it.copy(device = null)) }
    }

    private fun envelopeDigest(): String? = try {
        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()))
            .joinToString("") { "%02x".format(it) }
    } catch (_: NoSuchFileException) {
        null
    }

    private fun readOwed(): HestiaOwedSignOut? {
        val content = try {
            Files.readAllBytes(owedSignOut.toPath()).decodeToString()
        } catch (_: NoSuchFileException) {
            return null
        }
        val record = try {
            Json.parseToJsonElement(content) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return null
        return HestiaOwedSignOut(
            device = record["device"].stringValue(),
            deviceKeep = record["device_keep"].stringValue()?.let { HestiaOrigin.parse(it) },
            local = record["local"].stringValue() == "true",
            keep = record["keep"].stringValue()?.let { HestiaOrigin.parse(it) },
            accounts = record["accounts"].stringValue().orEmpty().split(' ').filterTo(mutableSetOf(), String::isNotEmpty),
        )
    }

    /** Durable before it returns. Nothing left to owe deletes the record. */
    private fun writeOwed(owed: HestiaOwedSignOut) {
        if (owed.device == null && !owed.local) {
            Files.deleteIfExists(owedSignOut.toPath())
        } else {
            val record = buildJsonObject {
                owed.device?.let { put("device", it) }
                owed.deviceKeep?.let { put("device_keep", it.address) }
                put("local", owed.local.toString())
                owed.keep?.let { put("keep", it.address) }
                put("accounts", owed.accounts.joinToString(" "))
            }
            val staging = stagingFor(owedSignOut)
            try {
                FileOutputStream(staging).use {
                    it.write(record.toString().encodeToByteArray())
                    it.fd.sync()
                }
                Files.move(staging.toPath(), owedSignOut.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(staging.toPath())
            }
        }
        try {
            FileChannel.open(owedSignOut.toPath().parent, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            // Some file systems cannot flush a directory; the entry is still changed.
        }
    }

    /** Expired slots kept until their owner can remove them; hestia has no such call for this app yet. */
    suspend fun readExpiredSlots(): List<HestiaDeviceCredential> = storageOperation(emptyList()) {
        expiredSlots.listFiles { _, name -> name.endsWith(SlotSuffix) }.orEmpty()
            .mapNotNull { (readEntry(it) as? HestiaDeviceCredentialRead.Found)?.credential }
    }

    /**
     * Deletes an installed record that cannot be decrypted or decoded. It holds no bearer this app can send,
     * so there is nothing to revoke. A record that has since become readable, or a locked key, is left alone.
     */
    suspend fun discardCorrupt(): Boolean = storageOperation(false) {
        when (readRecord()) {
            HestiaDeviceCredentialRead.Corrupt -> {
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
     * its own record.
     */
    suspend fun queueRevocation(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val stored = readRecord()
        if (stored is HestiaDeviceCredentialRead.Found && stored.credential.matchesBearer(credential)) {
            stored.credential.revoking || writeRecord(stored.credential.asRevoking())
        } else {
            writeRevocation(credential)
        }
    }

    private fun writeRevocation(credential: HestiaDeviceCredential): Boolean {
        Files.createDirectories(pendingRevocations.toPath())
        return writeRecord(credential, revocationFile(credential))
    }

    /**
     * Every bearer still to revoke. An entry that cannot be read now leaves the queue incomplete, so the worker
     * drains the others and retries. One that cannot be decrypted or decoded holds no bearer: it is set aside.
     */
    suspend fun readRevocations(): HestiaDeviceRevocations =
        storageOperation(HestiaDeviceRevocations(emptyList(), complete = false)) { queuedRevocations() }

    private fun queuedRevocations(): HestiaDeviceRevocations {
        val credentials = mutableListOf<HestiaDeviceCredential>()
        var complete = true
        when (val installed = readEntry(file)) {
            is HestiaDeviceCredentialRead.Found -> if (installed.credential.revoking) credentials += installed.credential
            HestiaDeviceCredentialRead.Unavailable -> complete = false
            HestiaDeviceCredentialRead.Missing, HestiaDeviceCredentialRead.Corrupt -> Unit
        }
        val files = pendingRevocations.listFiles { _, name -> name.endsWith(RevocationSuffix) }
        if (files == null && Files.exists(pendingRevocations.toPath())) complete = false
        for (pending in files.orEmpty().sortedBy { it.name }) {
            when (val entry = readEntry(pending)) {
                is HestiaDeviceCredentialRead.Found -> credentials += entry.credential
                HestiaDeviceCredentialRead.Unavailable -> complete = false
                HestiaDeviceCredentialRead.Corrupt -> quarantine(pending)
                HestiaDeviceCredentialRead.Missing -> Unit
            }
        }
        return HestiaDeviceRevocations(credentials, complete)
    }

    private fun readEntry(source: File): HestiaDeviceCredentialRead = try {
        readRecord(source)
    } catch (_: IOException) {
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
                Files.move(entry.toPath(), queued.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }
        }
    }

    suspend fun dropRevocation(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        Files.deleteIfExists(revocationFile(credential).toPath())
        Files.deleteIfExists(revocationFile(credential, RefusalSuffix).toPath())
        true
    }

    /** How often hestia has refused to revoke [credential] since [resetRefusals]. */
    suspend fun refusals(credential: HestiaDeviceCredential): Int = storageOperation(0) {
        revocationFile(credential, RefusalSuffix).length().toInt()
    }

    /** The count is the length of a file, so that it outlives the process. @return the new count, or 0 if unrecorded. */
    suspend fun recordRefusal(credential: HestiaDeviceCredential): Int = storageOperation(0) {
        val count = revocationFile(credential, RefusalSuffix)
        Files.createDirectories(pendingRevocations.toPath())
        Files.write(count.toPath(), byteArrayOf(0), CREATE, APPEND)
        count.length().toInt()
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

    private fun writeRecord(credential: HestiaDeviceCredential, destination: File = file): Boolean {
        val staging = stagingFor(destination)
        val cipher = encryptionCipher()
        val iv = cipher.iv
        val plain = credential.encodeRecord().toString().toByteArray(Charsets.UTF_8)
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

    private fun readRecord(source: File = file): HestiaDeviceCredentialRead {
        val envelope = try {
            Files.newInputStream(source.toPath()).use { it.readNBytes(MaxEnvelopeBytes + 1) }
        } catch (_: NoSuchFileException) {
            return HestiaDeviceCredentialRead.Missing
        }
        if (envelope.size !in (IvBytes + TagBytes + 1)..MaxEnvelopeBytes || envelope[0] != FormatVersion) {
            return HestiaDeviceCredentialRead.Corrupt
        }
        val key = keys.current() ?: return HestiaDeviceCredentialRead.Unavailable
        val cipher = newCipher().apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBytes * 8, envelope, 1, IvBytes))
            updateAAD(AssociatedData)
        }
        val plain = try {
            cipher.doFinal(envelope, IvBytes + 1, envelope.size - IvBytes - 1)
        } catch (_: AEADBadTagException) {
            return HestiaDeviceCredentialRead.Corrupt
        }
        val credential = decodeCredential(plain) ?: return HestiaDeviceCredentialRead.Corrupt
        return HestiaDeviceCredentialRead.Found(credential)
    }

    private fun decodeCredential(plain: ByteArray): HestiaDeviceCredential? = try {
        val record = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)) as? JsonObject
        record?.let(HestiaDeviceCredential::restore)
    } catch (_: SerializationException) {
        null
    } finally {
        plain.fill(0)
    }

    private suspend fun <T> storageOperation(
        unavailable: T,
        settle: Boolean = true,
        operation: () -> T,
    ): T = withContext(Dispatchers.IO) { locked(unavailable, settle, operation) }

    private fun <T> locked(unavailable: T, settle: Boolean = true, operation: () -> T): T = try {
        // Separate instances in the app share the same active record and staging filename.
        synchronized(RecordLock) {
            // Nobody uses a token that a sign-out has given up.
            if (settle) settleOwedDevice()
            operation()
        }
    } catch (_: IOException) {
        unavailable
    } catch (_: GeneralSecurityException) {
        unavailable
    } catch (_: ProviderException) {
        unavailable
    } catch (_: SecurityException) {
        unavailable
    }

    companion object {
        private const val FormatVersion: Byte = 1
        private const val IvBytes = 12
        private const val TagBytes = 16
        private const val MaxEnvelopeBytes = 16 * 1024
        private const val RevocationSuffix = ".revoke"
        private const val RefusalSuffix = ".refused"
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
}

private object AndroidHestiaDeviceCredentialKeys : HestiaDeviceCredentialKeys {
    private const val Provider = "AndroidKeyStore"
    private const val Alias = "vesta.hestia.device-credential.v1"

    override fun current(): SecretKey? {
        val store = KeyStore.getInstance(Provider).apply { load(null) }
        val key = store.getKey(Alias, null) ?: return null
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
                    .setUnlockedDeviceRequired(true)
                    .build(),
            )
        }
        .generateKey()
}

private fun JsonElement?.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun HestiaDeviceCredential.matchesBearer(other: HestiaDeviceCredential): Boolean =
    origin == other.origin && actor == other.actor && owner == other.owner && ownerKey == other.ownerKey &&
        tokenId == other.tokenId && token == other.token

private fun HestiaDeviceCredential.encodeRecord(): JsonObject = buildJsonObject {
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
}

private val HestiaBearerPattern = Regex("[A-Za-z0-9._~+/-]+=*")

internal fun String.isHestiaBearerValue(): Boolean = length <= 2_048 && HestiaBearerPattern.matches(this)
