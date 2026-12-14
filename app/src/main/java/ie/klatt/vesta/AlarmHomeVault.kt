package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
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
        return try {
            openAlarmHome(sealed, key)
        } catch (_: Exception) {
            null
        }
    }
}

private const val TRANSFORMATION = "AES/GCM/NoPadding"

internal fun openAlarmHome(sealed: ByteArray, key: () -> SecretKey?): ByteArray? {
    if (sealed.size < 2 || sealed.size > AlarmHomeMaxBytes) return null
    val ivLength = sealed[0].toInt() and 0xff
    if (ivLength !in 12..16 || sealed.size <= 1 + ivLength) return null
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(
        Cipher.DECRYPT_MODE,
        key() ?: return null,
        GCMParameterSpec(128, sealed.copyOfRange(1, 1 + ivLength)),
    )
    return cipher.doFinal(sealed.copyOfRange(1 + ivLength, sealed.size))
}

private const val AlarmHomeKeyAlias = "vesta-alarm-home"
internal const val AlarmHomeFileName = "vesta-alarm-home.v1"
internal const val AlarmHomeMaxBytes = 16 * 1024

internal fun existingAndroidKeystoreAlarmHomeKey(): SecretKey? =
    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(AlarmHomeKeyAlias, null) as? SecretKey

private fun androidKeystoreAlarmHomeKey(): SecretKey {
    existingAndroidKeystoreAlarmHomeKey()?.let { return it }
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
    enrollment.loginId?.let { put("login_id", it) }
    enrollment.pairingLoginId?.let { put("pairing_login_id", it) }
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
    val account = if ("account" in root) root.nonBlankString("account") ?: return null else null
    val fenceBoot = (root["fence_boot"] as? JsonPrimitive)?.intOrNull
    val refused = (root["refused"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val replaced = (root["replaced"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val unsettled = (root["enroll_unsettled"] as? JsonPrimitive)?.booleanOrNull == true
    val undelivered = (root["undelivered"] as? JsonPrimitive)?.booleanOrNull == true
    val unpairing = (root["unpairing"] as? JsonPrimitive)?.booleanOrNull == true
    val asked = (root["enroll_asked"] as? JsonPrimitive)?.booleanOrNull == true
    val loginId = if ("login_id" in root) root.nonBlankString("login_id") ?: return null else null
    val pairingLoginId = if ("pairing_login_id" in root) root.nonBlankString("pairing_login_id") ?: return null else null
    // Earlier records written before pairing_login_id existed stored a retained pairing's tag in login_id once
    // reporting had been cleared. Restore it into pairingLoginId here so later rewrites keep the tag without
    // copying a reporting login's id onto an explicitly untagged pairing.
    val hasPairing = replaced != null || unsettled || unpairing
    val resolvedPairingLoginId = pairingLoginId
        ?: loginId?.takeIf { !reporting && account == null && home == null && hasPairing }
    return AlarmEnrollment(
        reporting, home, last, withdraw, homeId, account, fenceBoot, refused, replaced, unsettled, undelivered, unpairing,
        asked, loginId, resolvedPairingLoginId,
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
            Files.newInputStream(file.toPath()).use { it.readNBytes(AlarmHomeMaxBytes + 1) }
        } catch (_: Exception) {
            return AlarmEnrollment()
        }
        if (sealed.size > AlarmHomeMaxBytes) return AlarmEnrollment()
        val plain = cipher.decrypt(sealed) ?: return AlarmEnrollment()
        return decodeAlarmEnrollment(plain.decodeToString()) ?: AlarmEnrollment()
    }

    companion object {
        fun open(context: Context): AlarmHomeVault {
            val directory = context.noBackupFilesDir
            return AlarmHomeVault(
                File(directory, AlarmHomeFileName),
                File(directory, "$AlarmHomeFileName.tmp"),
                KeystoreAlarmHomeCipher(),
            )
        }
    }
}

internal const val AlarmPresencePreferencesName = "alarm_presence"

/** In its own file, which can be written when the vault's cannot be deleted. */
internal class SharedAlarmClearGate(context: Context) : AlarmClearGate {
    private val prefs = context.getSharedPreferences(AlarmPresencePreferencesName, Context.MODE_PRIVATE)

    override val pending: Boolean get() = prefs.getBoolean("clear_pending", false)

    override val lostFence: String? get() = prefs.getString("lost_fence", null)

    override var unrecognizedToken: String?
        get() = prefs.getString("unrecognized_token", null)
        set(value) {
            prefs.edit().putString("unrecognized_token", value).commit()
        }

    override fun recordLostFence(id: String?): Boolean = prefs.edit().putString("lost_fence", id).commit()

    // Written at once: the process may not outlive the sign-out that owes the clear.
    override fun record(pending: Boolean): Boolean = prefs.edit().putBoolean("clear_pending", pending).commit()
}

private fun JsonObject.nonBlankString(field: String): String? =
    (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeUnless(String::isBlank)

private fun kotlinx.serialization.json.JsonElement?.strictFinite(): Double? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val value = primitive.content.toDoubleOrNull() ?: return null
    return value.takeIf { it.isFinite() }
}
