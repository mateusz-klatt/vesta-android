package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.AEADBadTagException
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

    /** [decrypt], telling a record that can never be read from one that cannot be read now. */
    fun open(sealed: ByteArray): DurableRead<ByteArray> =
        decrypt(sealed)?.let { DurableRead.Ok(it) } ?: DurableRead.Unavailable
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

    override fun decrypt(sealed: ByteArray): ByteArray? = (open(sealed) as? DurableRead.Ok)?.value

    override fun open(sealed: ByteArray): DurableRead<ByteArray> = try {
        val secret = key()
        val ivLength = sealed.firstOrNull()?.toInt()?.and(0xff) ?: 0
        if (ivLength !in 12..16 || sealed.size < 1 + ivLength + 16) {
            DurableRead.Corrupt
        } else {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, sealed, 1, ivLength))
            DurableRead.Ok(cipher.doFinal(sealed, 1 + ivLength, sealed.size - 1 - ivLength))
        }
    } catch (_: AEADBadTagException) {
        DurableRead.Corrupt
    } catch (_: Exception) {
        DurableRead.Unavailable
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
 * and refuses to persist plaintext. Until the failure passes, see [readOrNull], nothing replaces the record either.
 */
internal class AlarmHomeVault(
    private val file: File,
    private val staging: File,
    private val cipher: AlarmHomeCipher,
    private val disk: DurableFiles = DurableFiles,
) : AlarmEnrollmentStore {
    private val lock = Any()

    /** Decrypted once per process; every write or clear replaces it, so reads stay off the disk and Keystore. */
    private var cached: AlarmEnrollment? = null

    override fun readOrNull(): AlarmEnrollment? = synchronized(lock) { current() }

    override fun read(): AlarmEnrollment = synchronized(lock) { current() ?: AlarmEnrollment() }

    override fun update(block: (AlarmEnrollment) -> AlarmEnrollment): Boolean = synchronized(lock) {
        current()?.let { publish(block(it)) } ?: false
    }

    private fun publish(next: AlarmEnrollment): Boolean = try {
        // The primary record goes last, so an interrupted removal never brings an older staged one back.
        if (next == AlarmEnrollment()) {
            disk.remove(staging)
            disk.remove(file)
        } else {
            disk.write(file, cipher.encrypt(encodeAlarmEnrollment(next).encodeToByteArray()), staging)
        }
        cached = next
        true
    } catch (_: Exception) {
        // The change may be on disk or not, so the next access reads it. What was only staged does not count.
        cached = null
        try {
            disk.remove(staging)
        } catch (_: Exception) {
            // The next write replaces it.
        }
        false
    }

    /** @return null while the record cannot be read. */
    private fun current(): AlarmEnrollment? {
        cached?.let { return it }
        return when (val stored = readStored()) {
            is DurableRead.Ok -> stored.value
            DurableRead.Missing -> AlarmEnrollment()
            // It may have held a replacement whose outcome is unknown, so nothing is minted until this phone unpairs.
            DurableRead.Corrupt -> AlarmEnrollment(enrollUnsettled = true)
            DurableRead.Unavailable -> null
        }.also { cached = it }
    }

    private fun readStored(): DurableRead<AlarmEnrollment> {
        val primary = readFile(file)
        if (primary is DurableRead.Ok || primary == DurableRead.Unavailable) return primary
        val staged = readFile(staging)
        return if (staged == DurableRead.Missing) primary else staged
    }

    private fun readFile(path: File): DurableRead<AlarmEnrollment> = when (val input = disk.read(path, MaxRecordBytes)) {
        is DurableRead.Ok -> when (val plain = cipher.open(input.value)) {
            is DurableRead.Ok ->
                decodeAlarmEnrollment(plain.value.decodeToString())?.let { DurableRead.Ok(it) } ?: DurableRead.Corrupt
            DurableRead.Corrupt -> DurableRead.Corrupt
            DurableRead.Missing, DurableRead.Unavailable -> DurableRead.Unavailable
        }
        DurableRead.Missing -> DurableRead.Missing
        DurableRead.Corrupt -> DurableRead.Corrupt
        DurableRead.Unavailable -> DurableRead.Unavailable
    }

    companion object {
        private const val MaxRecordBytes = 64 * 1024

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

private fun kotlinx.serialization.json.JsonElement?.strictFinite(): Double? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val value = primitive.content.toDoubleOrNull() ?: return null
    return value.takeIf { it.isFinite() }
}
