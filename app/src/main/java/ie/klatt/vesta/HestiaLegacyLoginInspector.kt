package ie.klatt.vesta

import android.content.Context
import android.security.KeyStoreException as AndroidKeyStoreException
import android.security.keystore.KeyExpiredException
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Xml
import androidx.annotation.VisibleForTesting
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

internal sealed interface HestiaLegacyRead<out T> {
    data class Found<T>(val value: T) : HestiaLegacyRead<T>
    data class Inactive(val owner: HestiaLegacyRecordOwner? = null) : HestiaLegacyRead<Nothing>
    data object Missing : HestiaLegacyRead<Nothing>
    data object Unavailable : HestiaLegacyRead<Nothing>
    data object Corrupt : HestiaLegacyRead<Nothing>
}

internal data class HestiaLegacyRecordOwner(val account: String?, val loginId: String?)

internal data class HestiaLegacyHomeDebts(val clearPending: Boolean, val lostFence: String?)

internal data class HestiaLegacyAlertDebts(val invalidationPending: Boolean, val unregisterOwed: String?)

internal data class HestiaLegacySignOut(
    val destination: HestiaSignOutDestination,
    val targetDigest: String?,
    val matchesSession: Boolean?,
)

internal data class HestiaLegacySessionInspection(
    val session: HestiaLegacyLogin.Session,
    val noBackupMarker: HestiaLegacyRead<HestiaLegacySignOut>,
    val filesMarker: HestiaLegacyRead<HestiaLegacySignOut>,
)

internal data class HestiaLegacyLoginInspection(
    val installation: HestiaLegacySessionInspection,
    val home: HestiaLegacyRead<HestiaLegacyRecordOwner>,
    val alerts: HestiaLegacyRead<HestiaLegacyRecordOwner>,
    val device: HestiaLegacyRead<HestiaLegacyRecordOwner>,
    val homeDebts: HestiaLegacyRead<HestiaLegacyHomeDebts> = HestiaLegacyRead.Missing,
    val alertDebts: HestiaLegacyRead<HestiaLegacyAlertDebts> = HestiaLegacyRead.Missing,
    val homePairingLoginId: String? = null,
    val deviceRetained: HestiaLegacyRead<Nothing> = HestiaLegacyRead.Missing,
) {
    /** Honor sign-out, then a clean saved login or unanimous live records. Anything else never adopts legacy records. */
    val login: HestiaLegacyLogin
        get() {
            val (session, noBackup, files) = installation
            // #90 gives the current location precedence once a valid marker has been published there.
            val marker = when {
                noBackup is HestiaLegacyRead.Found || noBackup == HestiaLegacyRead.Unavailable -> noBackup
                files != HestiaLegacyRead.Missing -> files
                else -> noBackup
            }
            val signOut = (marker as? HestiaLegacyRead.Found)?.value
            val targeted = signOut?.targetDigest != null
            val matches = signOut?.matchesSession
            val records = listOf(home, alerts, device, deviceRetained)
            val live = records.mapNotNull { (it as? HestiaLegacyRead.Found)?.value }
            val readable = records.none { it == HestiaLegacyRead.Unavailable || it == HestiaLegacyRead.Corrupt } &&
                live.all { it.account != null }
            val tagged = (session as? HestiaLegacyLogin.Session.Saved)?.loginId != null ||
                (session as? HestiaLegacyLogin.Session.Superseded)?.loginId != null ||
                live.any { it.loginId != null } ||
                records.any { (it as? HestiaLegacyRead.Inactive)?.owner?.loginId != null } ||
                homePairingLoginId != null
            return HestiaLegacyLogin(
                signOutPending = marker == HestiaLegacyRead.Corrupt ||
                    marker == HestiaLegacyRead.Unavailable ||
                    signOut != null && (!targeted || matches != false),
                session = session,
                accounts = if (readable) live.mapNotNull { it.account }.toSet() else null,
                tagged = tagged,
                adoptsLegacy = !targeted,
            )
        }
}

/** Reads the committed records without running any store recovery. */
internal class HestiaLegacyLoginInspector(
    private val sessions: HestiaInstallationSessionStore,
    private val devices: HestiaDeviceCredentialStore,
    private val home: File,
    private val homeKey: () -> SecretKey?,
    private val alerts: File,
    private val presence: File = File(alerts.parentFile, "$AlarmPresencePreferencesName.xml"),
) {
    @VisibleForTesting internal var openPreferences: (File) -> InputStream = { Files.newInputStream(it.toPath()) }

    suspend fun inspect(): HestiaLegacyLoginInspection = withContext(Dispatchers.IO) {
        val installation = sessions.inspectLegacy()
        val homeDebts = inspectPreferences(presence, setOf("clear_pending"), setOf("lost_fence")).whenFound {
            HestiaLegacyRead.Found(HestiaLegacyHomeDebts(it["clear_pending"] == "true", it["lost_fence"]))
        }
        val homeRead = inspectHome()
        val enrollment = when (homeDebts) {
            HestiaLegacyRead.Missing -> homeRead.owner
            is HestiaLegacyRead.Found -> if (homeDebts.value.clearPending) {
                when (val read = homeRead.owner) {
                    is HestiaLegacyRead.Found -> HestiaLegacyRead.Inactive(
                        read.value.loginId?.let { HestiaLegacyRecordOwner(null, it) },
                    )
                    is HestiaLegacyRead.Inactive -> read
                    HestiaLegacyRead.Missing -> HestiaLegacyRead.Inactive()
                    HestiaLegacyRead.Unavailable -> HestiaLegacyRead.Unavailable
                    HestiaLegacyRead.Corrupt -> HestiaLegacyRead.Corrupt
                }
            } else {
                homeRead.owner
            }
            is HestiaLegacyRead.Inactive -> homeDebts
            HestiaLegacyRead.Unavailable -> HestiaLegacyRead.Unavailable
            HestiaLegacyRead.Corrupt -> HestiaLegacyRead.Corrupt
        }
        val pairingTag = homeRead.pairingLoginId ?: if (
            enrollment == HestiaLegacyRead.Unavailable || enrollment == HestiaLegacyRead.Corrupt
        ) {
            (homeRead.owner as? HestiaLegacyRead.Found)?.value?.loginId
                ?: (homeRead.owner as? HestiaLegacyRead.Inactive)?.owner?.loginId
        } else {
            null
        }
        val settings = inspectPreferences(
            alerts,
            setOf("enabled", "invalidation_pending"),
            setOf("account", "login_id", "fingerprint", "install_id", "unregister_owed"),
        )
        val alertOwner = settings.whenFound {
            val account = it["account"]
            val loginId = it["login_id"]
            if (account != null && account.isBlank() || loginId != null && loginId.isBlank()) {
                HestiaLegacyRead.Corrupt
            } else {
                val owner = HestiaLegacyRecordOwner(account, loginId)
                if (it["enabled"] == "true") HestiaLegacyRead.Found(owner) else HestiaLegacyRead.Inactive(owner)
            }
        }
        val alertDebts = settings.whenFound {
            HestiaLegacyRead.Found(HestiaLegacyAlertDebts(it["invalidation_pending"] == "true", it["unregister_owed"]))
        }
        val deviceInspection = devices.inspectLegacy()
        HestiaLegacyLoginInspection(
            installation, enrollment, alertOwner, deviceInspection.installed, homeDebts, alertDebts, pairingTag,
            deviceInspection.retained,
        )
    }

    private data class HomeInspection(
        val owner: HestiaLegacyRead<HestiaLegacyRecordOwner>,
        val pairingLoginId: String? = null,
    )

    private fun inspectHome(): HomeInspection {
        var pairingLoginId: String? = null
        val owner = inspectLegacyRecord {
            val sealed = Files.newInputStream(home.toPath()).use { it.readNBytes(AlarmHomeMaxBytes + 1) }
            if (sealed.size > AlarmHomeMaxBytes) return@inspectLegacyRecord HestiaLegacyRead.Corrupt
            val plain = openAlarmHome(sealed, homeKey) ?: return@inspectLegacyRecord HestiaLegacyRead.Corrupt
            val enrollment = try {
                decodeAlarmEnrollment(plain.decodeToString(throwOnInvalidSequence = true))
            } finally {
                plain.fill(0)
            } ?: return@inspectLegacyRecord HestiaLegacyRead.Corrupt
            pairingLoginId = enrollment.pairingLoginId
            val owner = HestiaLegacyRecordOwner(enrollment.account, enrollment.loginId)
            if (enrollment.reporting) HestiaLegacyRead.Found(owner) else HestiaLegacyRead.Inactive(owner)
        }
        return HomeInspection(owner, pairingLoginId)
    }

    private fun openPreferenceSnapshot(file: File): InputStream {
        // SharedPreferences would restore the backup by moving it over the main file.
        val backup = File(file.path + ".bak")
        return try {
            openPreferences(backup)
        } catch (_: NoSuchFileException) {
            try {
                openPreferences(file)
            } catch (_: NoSuchFileException) {
                // A writer may have moved the main file just after the first open.
                openPreferences(backup)
            }
        }
    }

    private fun inspectPreferences(
        file: File,
        booleans: Set<String>,
        strings: Set<String>,
    ): HestiaLegacyRead<Map<String, String>> {
        val first = parsePreferenceSnapshot(file, booleans, strings)
        // A writer may have opened a new main file before publishing its complete contents.
        return if (first == HestiaLegacyRead.Corrupt) parsePreferenceSnapshot(file, booleans, strings) else first
    }

    private fun parsePreferenceSnapshot(
        file: File,
        booleans: Set<String>,
        strings: Set<String>,
    ): HestiaLegacyRead<Map<String, String>> = inspectLegacyRecord {
        openPreferenceSnapshot(file).use { input ->
            val xml = Xml.newPullParser().apply { setInput(input, null) }
            if (xml.nextTag() != XmlPullParser.START_TAG || xml.name != "map") {
                return@inspectLegacyRecord HestiaLegacyRead.Corrupt
            }
            val values = mutableMapOf<String, String>()
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG || xml.depth != 2) continue
                when (val name = xml.getAttributeValue(null, "name").orEmpty()) {
                    in booleans -> {
                        val value = xml.getAttributeValue(null, "value").orEmpty()
                        if (xml.name != "boolean" || value != "true" && value != "false") {
                            return@inspectLegacyRecord HestiaLegacyRead.Corrupt
                        }
                        values[name] = value
                    }
                    in strings -> {
                        if (xml.name != "string") return@inspectLegacyRecord HestiaLegacyRead.Corrupt
                        values[name] = xml.nextText()
                    }
                }
            }
            if (values.isEmpty()) HestiaLegacyRead.Missing else HestiaLegacyRead.Found(values)
        }
    }

    companion object {
        fun open(context: Context): HestiaLegacyLoginInspector {
            // The Context storage getters can create directories.
            val data = context.dataDir
            val noBackup = File(data, "no_backup")
            return HestiaLegacyLoginInspector(
                HestiaInstallationSessionStore(
                    noBackup, AndroidHestiaInstallationSessionKeys(), legacySignOutDirectory = File(data, "files"),
                ),
                HestiaDeviceCredentialStore(noBackup, AndroidHestiaDeviceCredentialKeys),
                File(noBackup, AlarmHomeFileName),
                ::existingAndroidKeystoreAlarmHomeKey,
                File(data, "shared_prefs/$AlarmPushPreferencesName.xml"),
            )
        }
    }
}

private fun <T, R> HestiaLegacyRead<T>.whenFound(read: (T) -> HestiaLegacyRead<R>): HestiaLegacyRead<R> = when (this) {
    is HestiaLegacyRead.Found -> read(value)
    is HestiaLegacyRead.Inactive -> this
    HestiaLegacyRead.Missing -> HestiaLegacyRead.Missing
    HestiaLegacyRead.Unavailable -> HestiaLegacyRead.Unavailable
    HestiaLegacyRead.Corrupt -> HestiaLegacyRead.Corrupt
}

internal fun <T> inspectLegacyRecord(read: () -> HestiaLegacyRead<T>): HestiaLegacyRead<T> = try {
    read()
} catch (_: NoSuchFileException) {
    HestiaLegacyRead.Missing
} catch (_: CharacterCodingException) {
    HestiaLegacyRead.Corrupt
} catch (_: XmlPullParserException) {
    HestiaLegacyRead.Corrupt
} catch (_: AEADBadTagException) {
    HestiaLegacyRead.Corrupt
} catch (_: KeyPermanentlyInvalidatedException) {
    HestiaLegacyRead.Corrupt
} catch (_: KeyExpiredException) {
    HestiaLegacyRead.Corrupt
} catch (_: IOException) {
    HestiaLegacyRead.Unavailable
} catch (_: GeneralSecurityException) {
    HestiaLegacyRead.Unavailable
} catch (_: AndroidKeyStoreException) {
    HestiaLegacyRead.Unavailable
} catch (_: ProviderException) {
    HestiaLegacyRead.Unavailable
} catch (_: SecurityException) {
    HestiaLegacyRead.Unavailable
}

internal fun ByteArray.toHexDigest(): String = joinToString("") { "%02x".format(it) }
