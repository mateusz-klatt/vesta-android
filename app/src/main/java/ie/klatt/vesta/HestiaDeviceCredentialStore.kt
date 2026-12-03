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
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.UUID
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
}

/** A credential issued by native device exchange, separate from the installation session. */
internal class HestiaDeviceCredential private constructor(
    val origin: HestiaOrigin,
    val actor: String,
    val owner: String,
    val ownerKey: String,
    val scope: HestiaDeviceScope,
    val tokenId: UUID,
    // The server can extend this issuance-time expiry when the device is used.
    val expiresAt: Instant,
    val issuedPermissions: Set<String>,
    val token: String,
) {
    companion object {
        private const val DeviceTokenPrefix = "hdt1."
        private const val BudgetView = "budget.view"

        fun fromExchange(origin: HestiaOrigin, expectedActor: String, reply: JsonObject): HestiaDeviceCredential? =
            decode(origin, reply)?.takeIf { it.actor == expectedActor }

        internal fun restore(record: JsonObject): HestiaDeviceCredential? {
            val origin = record["origin"].stringValue()?.let(HestiaOrigin::parse) ?: return null
            return decode(origin, record)
        }

        private fun decode(origin: HestiaOrigin, body: JsonObject): HestiaDeviceCredential? {
            val token = body["token"].stringValue() ?: return null
            if (!token.startsWith(DeviceTokenPrefix) || !isCanonicalKey(token.removePrefix(DeviceTokenPrefix))) return null
            val actor = body["actor"].stringValue()?.takeUnless(String::isBlank) ?: return null
            val owner = body["owner"].stringValue()?.takeUnless(String::isBlank) ?: return null
            val ownerKey = body["owner_key"].stringValue()?.takeIf(::isCanonicalKey) ?: return null
            val scope = HestiaDeviceScope.entries.firstOrNull { it.wireValue == body["scope"].stringValue() } ?: return null
            val tokenIdText = body["token_id"].stringValue() ?: return null
            val tokenId = try {
                UUID.fromString(tokenIdText).takeIf { it.toString() == tokenIdText } ?: return null
            } catch (_: IllegalArgumentException) {
                return null
            }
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
            if (issuedPermissions.isEmpty() || (BudgetView in issuedPermissions) != (scope == HestiaDeviceScope.Device)) {
                return null
            }
            if (scope == HestiaDeviceScope.Device && actor != owner) return null
            return HestiaDeviceCredential(origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token)
        }

        private fun isCanonicalKey(value: String): Boolean {
            if (value.length != 43) return false
            return try {
                val bytes = Base64.getUrlDecoder().decode(value)
                bytes.size == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == value
            } catch (_: IllegalArgumentException) {
                false
            }
        }
    }
}

internal sealed interface HestiaDeviceCredentialRead {
    data class Found(val credential: HestiaDeviceCredential) : HestiaDeviceCredentialRead
    data object Missing : HestiaDeviceCredentialRead
    data object Corrupt : HestiaDeviceCredentialRead
    data object Unavailable : HestiaDeviceCredentialRead
}

internal class HestiaDeviceCredentialStore(
    noBackupDirectory: File,
    private val keys: HestiaDeviceCredentialKeys,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, AndroidHestiaDeviceCredentialKeys)

    private val file = File(noBackupDirectory, "hestia-device-credential.v1")
    private val staging = File(noBackupDirectory, "hestia-device-credential.v1.tmp")

    suspend fun read(origin: HestiaOrigin, actor: String): HestiaDeviceCredentialRead =
        storageOperation(HestiaDeviceCredentialRead.Unavailable) {
            val envelope = try {
                Files.newInputStream(file.toPath()).use { it.readNBytes(MaxEnvelopeBytes + 1) }
            } catch (_: NoSuchFileException) {
                return@storageOperation HestiaDeviceCredentialRead.Missing
            }
            if (envelope.size !in (IvBytes + TagBytes + 1)..MaxEnvelopeBytes || envelope[0] != FormatVersion) {
                return@storageOperation HestiaDeviceCredentialRead.Corrupt
            }
            val key = keys.current() ?: return@storageOperation HestiaDeviceCredentialRead.Unavailable
            val cipher = newCipher().apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBytes * 8, envelope, 1, IvBytes))
                updateAAD(AssociatedData)
            }
            val plain = try {
                cipher.doFinal(envelope, IvBytes + 1, envelope.size - IvBytes - 1)
            } catch (_: AEADBadTagException) {
                return@storageOperation HestiaDeviceCredentialRead.Corrupt
            }
            val credential = decodeCredential(plain) ?: return@storageOperation HestiaDeviceCredentialRead.Corrupt
            if (credential.origin != origin || credential.actor != actor) {
                return@storageOperation HestiaDeviceCredentialRead.Missing
            }
            HestiaDeviceCredentialRead.Found(credential)
        }

    suspend fun save(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val cipher = newCipher().apply {
            init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
            updateAAD(AssociatedData)
        }
        val iv = cipher.iv
        val plain = credential.encodeRecord().toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            if (iv.size != IvBytes || plain.size > MaxEnvelopeBytes - IvBytes - TagBytes - 1) {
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
            Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
        true
    }

    suspend fun clear(): Boolean = storageOperation(false) {
        try {
            Files.deleteIfExists(staging.toPath())
        } finally {
            Files.deleteIfExists(file.toPath())
        }
        true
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

private fun HestiaDeviceCredential.encodeRecord(): JsonObject = buildJsonObject {
    put("origin", origin.address)
    put("actor", actor)
    put("owner", owner)
    put("owner_key", ownerKey)
    put("scope", scope.wireValue)
    put("token_id", tokenId.toString())
    put("expires_at", expiresAt.toString())
    put("issued_permissions", JsonArray(issuedPermissions.sorted().map(::JsonPrimitive)))
    put("token", token)
}
