package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.util.logging.Logger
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
) {
    companion object {
        private const val BudgetView = "budget.view"
        private val OwnerKeyPattern = Regex("[A-Za-z0-9_-]{43}")

        fun fromExchange(session: HestiaSession, reply: JsonObject): HestiaDeviceCredential? =
            decode(session.origin, reply)?.takeIf { it.actor == session.user && it.token != session.bearerToken }

        internal fun restore(record: JsonObject): HestiaDeviceCredential? {
            val origin = record["origin"].stringValue()?.let(HestiaOrigin::parse) ?: return null
            return decode(origin, record)
        }

        private fun decode(origin: HestiaOrigin, body: JsonObject): HestiaDeviceCredential? {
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
            return HestiaDeviceCredential(origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token)
        }
    }
}

internal sealed interface HestiaDeviceCredentialRead {
    data class Found(val credential: HestiaDeviceCredential) : HestiaDeviceCredentialRead
    data object Missing : HestiaDeviceCredentialRead
    data object Corrupt : HestiaDeviceCredentialRead
    data object Unavailable : HestiaDeviceCredentialRead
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

internal class HestiaDeviceCredentialStore(
    noBackupDirectory: File,
    private val keys: HestiaDeviceCredentialKeys,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, AndroidHestiaDeviceCredentialKeys)

    private val file = File(noBackupDirectory, "hestia-device-credential.v1")
    private val staging = File(noBackupDirectory, "hestia-device-credential.v1.tmp")
    private val revocations = File(noBackupDirectory, "hestia-device-revocations.v1")
    private val revocationStaging = File(noBackupDirectory, "hestia-device-revocations.v1.tmp")

    suspend fun read(origin: HestiaOrigin, actor: String): HestiaDeviceCredentialRead =
        storageOperation(HestiaDeviceCredentialRead.Unavailable) {
            val stored = readRecord()
            if (stored is HestiaDeviceCredentialRead.Found && (stored.credential.origin != origin ||
                    stored.credential.actor != actor)) {
                HestiaDeviceCredentialRead.Missing
            } else {
                stored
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

    suspend fun availability(verifyWritable: Boolean = false): HestiaDeviceCredentialAvailability =
        storageOperation(HestiaDeviceCredentialAvailability.Unavailable) {
            when (readRecord()) {
                HestiaDeviceCredentialRead.Missing -> {
                    if (verifyWritable && (!Files.isWritable(file.toPath().parent) || encryptionCipher().iv.size != IvBytes)) {
                        HestiaDeviceCredentialAvailability.Unavailable
                    } else {
                        HestiaDeviceCredentialAvailability.Empty
                    }
                }
                is HestiaDeviceCredentialRead.Found -> HestiaDeviceCredentialAvailability.Present
                HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                    HestiaDeviceCredentialAvailability.Unavailable
            }
        }

    /**
     * Replaces [expected] with [replacement] only while [expected] is still the stored bearer.
     * A delegated widen uses this so a fresh token can take the slot the narrower one held.
     */
    suspend fun replaceIfCurrent(
        expected: HestiaDeviceCredential,
        replacement: HestiaDeviceCredential,
    ): HestiaDeviceCredentialSave = storageOperation(HestiaDeviceCredentialSave.Unavailable) {
        when (val stored = readRecord()) {
            HestiaDeviceCredentialRead.Missing ->
                if (writeRecord(replacement)) HestiaDeviceCredentialSave.Saved else HestiaDeviceCredentialSave.Unavailable
            is HestiaDeviceCredentialRead.Found -> when {
                stored.credential.matchesBearer(replacement) -> HestiaDeviceCredentialSave.AlreadyInstalled
                stored.credential.matchesBearer(expected) ->
                    if (writeRecord(replacement)) HestiaDeviceCredentialSave.Saved else HestiaDeviceCredentialSave.Unavailable
                else -> HestiaDeviceCredentialSave.DifferentCredential
            }
            HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                HestiaDeviceCredentialSave.Unavailable
        }
    }

    suspend fun saveIfEmpty(credential: HestiaDeviceCredential): HestiaDeviceCredentialSave =
        storageOperation(HestiaDeviceCredentialSave.Unavailable) {
            when (val stored = readRecord()) {
                HestiaDeviceCredentialRead.Missing -> {
                    if (writeRecord(credential)) HestiaDeviceCredentialSave.Saved else HestiaDeviceCredentialSave.Unavailable
                }
                is HestiaDeviceCredentialRead.Found -> {
                    if (stored.credential.matchesBearer(credential)) {
                        HestiaDeviceCredentialSave.AlreadyInstalled
                    } else {
                        HestiaDeviceCredentialSave.DifferentCredential
                    }
                }
                HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                    HestiaDeviceCredentialSave.Unavailable
            }
        }

    suspend fun save(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        writeRecord(credential)
    }

    /** Remember a bearer that must be revoked even if this process dies before the request finishes. */
    suspend fun enqueueRevocation(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val queued = readRevocations() ?: return@storageOperation false
        writeRevocations(queued.filterNot { it.matchesBearer(credential) } + credential)
    }

    suspend fun pendingRevocations(): List<HestiaDeviceCredential> = storageOperation(emptyList()) {
        readRevocations().orEmpty()
    }

    suspend fun dropRevocation(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val queued = readRevocations() ?: return@storageOperation false
        val remaining = queued.filterNot { it.matchesBearer(credential) }
        if (remaining.size == queued.size) true else writeRevocations(remaining)
    }

    suspend fun clear(): Boolean = storageOperation(false) {
        deleteFiles()
        true
    }

    private fun writeRecord(credential: HestiaDeviceCredential): Boolean {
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
            Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
        return true
    }

    private fun encryptionCipher(): Cipher = newCipher().apply {
        init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        updateAAD(AssociatedData)
    }

    private fun deleteFiles() {
        try {
            Files.deleteIfExists(staging.toPath())
        } finally {
            Files.deleteIfExists(file.toPath())
        }
    }

    private fun readRecord(): HestiaDeviceCredentialRead {
        val envelope = try {
            Files.newInputStream(file.toPath()).use { it.readNBytes(MaxEnvelopeBytes + 1) }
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

    private fun readRevocations(): List<HestiaDeviceCredential>? {
        val envelope = try {
            Files.newInputStream(revocations.toPath()).use { it.readNBytes(MaxEnvelopeBytes + 1) }
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        if (envelope.size !in (IvBytes + TagBytes + 1)..MaxEnvelopeBytes || envelope[0] != FormatVersion) return null
        val key = keys.current() ?: return null
        val cipher = newCipher().apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBytes * 8, envelope, 1, IvBytes))
            updateAAD(RevocationAssociatedData)
        }
        val plain = try {
            cipher.doFinal(envelope, IvBytes + 1, envelope.size - IvBytes - 1)
        } catch (_: AEADBadTagException) {
            return null
        }
        return try {
            val entries = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)) as? JsonArray ?: return null
            entries.map { entry ->
                HestiaDeviceCredential.restore(entry as? JsonObject ?: return null) ?: return null
            }
        } catch (_: SerializationException) {
            null
        } finally {
            plain.fill(0)
        }
    }

    private fun writeRevocations(credentials: List<HestiaDeviceCredential>): Boolean {
        if (credentials.isEmpty()) {
            deleteRevocationFiles()
            return true
        }
        val cipher = newCipher().apply {
            init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
            updateAAD(RevocationAssociatedData)
        }
        val iv = cipher.iv
        val plain = JsonArray(credentials.map { it.encodeRecord() }).toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            if (iv.size != IvBytes || plain.size > MaxEnvelopeBytes - IvBytes - TagBytes - 1) {
                revocationLog.warning(
                    "Refused a pending-revocation write of ${credentials.size} entries; the existing queue was left unchanged",
                )
                return false
            }
            cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        try {
            FileOutputStream(revocationStaging).use { output ->
                output.write(FormatVersion.toInt())
                output.write(iv)
                output.write(encrypted)
                output.fd.sync()
            }
            Files.move(revocationStaging.toPath(), revocations.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(revocationStaging.toPath())
        }
        return true
    }

    private fun deleteRevocationFiles() {
        try {
            Files.deleteIfExists(revocationStaging.toPath())
        } finally {
            Files.deleteIfExists(revocations.toPath())
        }
    }

    private fun decodeCredential(plain: ByteArray): HestiaDeviceCredential? = try {
        val record = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)) as? JsonObject
        record?.let(HestiaDeviceCredential::restore)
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
        private const val FormatVersion: Byte = 1
        private const val IvBytes = 12
        private const val TagBytes = 16
        private const val MaxEnvelopeBytes = 16 * 1024
        private val revocationLog = Logger.getLogger(HestiaDeviceCredentialStore::class.java.name)
        private val AssociatedData = "Vesta Hestia device credential v1".toByteArray(Charsets.UTF_8)
        private val RevocationAssociatedData = "Vesta Hestia device revocations v1".toByteArray(Charsets.UTF_8)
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

internal fun HestiaDeviceCredential.matchesBearer(other: HestiaDeviceCredential): Boolean =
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
}

private val HestiaBearerPattern = Regex("[A-Za-z0-9._~+/-]+=*")

internal fun String.isHestiaBearerValue(): Boolean = length <= 2_048 && HestiaBearerPattern.matches(this)
