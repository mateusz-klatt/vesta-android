package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal interface AlarmHomeCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(sealed: ByteArray): ByteArray?
}

/** AES-GCM via Android Keystore. A failure leaves the home unset rather than writing it in the clear. */
internal class KeystoreAlarmHomeCipher(
    private val key: () -> SecretKey = ::androidKeystoreAlarmHomeKey,
) : AlarmHomeCipher {
    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        return byteArrayOf(iv.size.toByte()) + iv + body
    }

    override fun decrypt(sealed: ByteArray): ByteArray? {
        if (sealed.size < 2) return null
        val ivLength = sealed[0].toInt() and 0xff
        if (ivLength !in 12..16 || sealed.size <= 1 + ivLength) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(128, sealed.copyOfRange(1, 1 + ivLength)),
            )
            cipher.doFinal(sealed.copyOfRange(1 + ivLength, sealed.size))
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

private const val AlarmHomeKeyAlias = "vesta-alarm-home"

private fun androidKeystoreAlarmHomeKey(): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(AlarmHomeKeyAlias, null) as? SecretKey)?.let { return it }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
        KeyGenParameterSpec.Builder(AlarmHomeKeyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build(),
    )
    return generator.generateKey()
}

internal fun encodeAlarmEnrollment(enrollment: AlarmEnrollment): String = buildJsonObject {
    put("reporting", enrollment.reporting)
    enrollment.home?.let { home ->
        put("latitude", home.latitude)
        put("longitude", home.longitude)
    }
    enrollment.lastPlace?.let { put("last", it.wire) }
    if (enrollment.withdrawPending) put("withdraw", true)
    enrollment.homeId?.let { put("home_id", it) }
    enrollment.account?.let { put("account", it) }
    enrollment.fenceBoot?.let { put("fence_boot", it) }
    enrollment.refusedToken?.let { put("refused", it) }
    enrollment.replacedToken?.let { put("replaced", it) }
    if (enrollment.enrollUnsettled) put("enroll_unsettled", true)
    if (enrollment.undelivered) put("undelivered", true)
    if (enrollment.unpairing) put("unpairing", true)
    if (enrollment.enrollAsked) put("enroll_asked", true)
}.toString()

internal fun decodeAlarmEnrollment(body: String): AlarmEnrollment? {
    val root = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        return null
    } ?: return null
    val reporting = (root["reporting"] as? JsonPrimitive)?.booleanOrNull ?: return null
    val latitude = root["latitude"].strictFinite()
    val longitude = root["longitude"].strictFinite()
    val home = if (latitude == null && longitude == null) {
        null
    } else {
        AlarmHome.of(latitude ?: return null, longitude ?: return null)
    }
    val last = when (val wire = (root["last"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
        null -> null
        else -> AlarmPlace.entries.firstOrNull { it.wire == wire }
    }
    val withdraw = (root["withdraw"] as? JsonPrimitive)?.booleanOrNull == true
    val homeId = (root["home_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val account = (root["account"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val fenceBoot = (root["fence_boot"] as? JsonPrimitive)?.intOrNull
    val refused = (root["refused"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val replaced = (root["replaced"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val unsettled = (root["enroll_unsettled"] as? JsonPrimitive)?.booleanOrNull == true
    val undelivered = (root["undelivered"] as? JsonPrimitive)?.booleanOrNull == true
    val unpairing = (root["unpairing"] as? JsonPrimitive)?.booleanOrNull == true
    val asked = (root["enroll_asked"] as? JsonPrimitive)?.booleanOrNull == true
    return AlarmEnrollment(
        reporting, home, last, withdraw, homeId, account, fenceBoot, refused, replaced, unsettled, undelivered, unpairing, asked,
    )
}

/**
 * Encrypted home record. Coordinates are not logged. A cipher or file failure reads as no home
 * and refuses to persist plaintext.
 */
internal class AlarmHomeVault(
    private val file: File,
    private val staging: File,
    private val cipher: AlarmHomeCipher,
) : AlarmEnrollmentStore {
    private val lock = Any()

    /** Decrypted once per process; every write or clear replaces it, so reads stay off the disk and Keystore. */
    private var cached: AlarmEnrollment? = null

    override fun read(): AlarmEnrollment = synchronized(lock) { current() }

    override fun update(block: (AlarmEnrollment) -> AlarmEnrollment): Boolean {
        synchronized(lock) {
            val next = block(current())
            if (next == AlarmEnrollment()) {
                // Clearing needs no cipher: delete the record so a Keystore failure cannot keep a home behind.
                staging.delete()
                file.delete()
                val cleared = !file.exists()
                cached = if (cleared) next else null
                return cleared
            }
            val sealed = try {
                cipher.encrypt(encodeAlarmEnrollment(next).encodeToByteArray())
            } catch (_: Exception) {
                return false
            }
            return try {
                staging.parentFile?.mkdirs()
                FileOutputStream(staging).use {
                    it.write(sealed)
                    it.fd.sync()
                }
                Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                cached = next
                true
            } catch (_: Exception) {
                staging.delete()
                cached = null
                false
            }
        }
    }

    private fun current(): AlarmEnrollment = cached ?: readUnlocked().also { cached = it }

    private fun readUnlocked(): AlarmEnrollment {
        val sealed = try {
            file.readBytes()
        } catch (_: Exception) {
            return AlarmEnrollment()
        }
        val plain = cipher.decrypt(sealed) ?: return AlarmEnrollment()
        return decodeAlarmEnrollment(plain.decodeToString()) ?: AlarmEnrollment()
    }

    companion object {
        fun open(context: Context): AlarmHomeVault {
            val directory = context.noBackupFilesDir
            return AlarmHomeVault(
                File(directory, "vesta-alarm-home.v1"),
                File(directory, "vesta-alarm-home.v1.tmp"),
                KeystoreAlarmHomeCipher(),
            )
        }
    }
}

/** In its own file, which can be written when the vault's cannot be deleted. */
internal class SharedAlarmClearGate(context: Context) : AlarmClearGate {
    private val prefs = context.getSharedPreferences("alarm_presence", Context.MODE_PRIVATE)
    private val pendingClear = File(context.noBackupFilesDir, "vesta-alarm-home-clear.v1")
    // A failed commit can update the in-memory preference while leaving the old value on disk.
    private var preferenceClearFailed = false

    override val pending: Boolean
        get() = !Files.notExists(pendingClear.toPath()) || preferenceClearFailed || prefs.getBoolean("clear_pending", false)

    override val lostFence: String? get() = prefs.getString("lost_fence", null)

    override var unrecognizedToken: String?
        get() = prefs.getString("unrecognized_token", null)
        set(value) {
            prefs.edit().putString("unrecognized_token", value).commit()
        }

    override fun recordLostFence(id: String?): Boolean = prefs.edit().putString("lost_fence", id).commit()

    // Keep the marker independent of both the vault and the preferences file. Older installs may still owe a
    // clear in preferences, which also serves as a fallback if the marker cannot be created.
    override fun record(pending: Boolean): Boolean = if (pending) {
        recordMarker(true) || prefs.edit().putBoolean("clear_pending", true).commit()
    } else {
        if (preferenceClearFailed || prefs.getBoolean("clear_pending", false)) {
            preferenceClearFailed = !prefs.edit().putBoolean("clear_pending", false).commit()
        }
        !preferenceClearFailed && recordMarker(false)
    }

    private fun recordMarker(pending: Boolean): Boolean = try {
        if (pending) pendingClear.createNewFile() else Files.deleteIfExists(pendingClear.toPath())
        FileChannel.open(pendingClear.toPath().parent, READ).use { it.force(true) }
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

private fun kotlinx.serialization.json.JsonElement?.strictFinite(): Double? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val value = primitive.content.toDoubleOrNull() ?: return null
    return value.takeIf { it.isFinite() }
}
