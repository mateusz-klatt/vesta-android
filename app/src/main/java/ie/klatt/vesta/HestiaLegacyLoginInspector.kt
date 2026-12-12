package ie.klatt.vesta

import android.content.Context
import android.security.KeyStoreException as AndroidKeyStoreException
import android.security.keystore.KeyExpiredException
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Xml
import java.io.File
import java.io.IOException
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
    data object Missing : HestiaLegacyRead<Nothing>
    data object Unavailable : HestiaLegacyRead<Nothing>
    data object Corrupt : HestiaLegacyRead<Nothing>
}

internal data class HestiaLegacyRecordOwner(val account: String?, val loginId: String?)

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
) {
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
            val records = listOf(home, alerts, device)
            val owners = records.mapNotNull { (it as? HestiaLegacyRead.Found)?.value }
            return HestiaLegacyLogin(
                signOutPending = marker == HestiaLegacyRead.Corrupt || signOut != null && (!targeted || matches != false),
                session = session,
                records = records.any { it != HestiaLegacyRead.Missing },
                accounts = owners.mapNotNull { it.account }.toSet().takeIf {
                    records.none { it == HestiaLegacyRead.Unavailable || it == HestiaLegacyRead.Corrupt }
                },
                tagged = (session as? HestiaLegacyLogin.Session.Saved)?.loginId != null || owners.any { it.loginId != null },
                adoptsLegacy = !targeted,
                signOutUnresolved = marker == HestiaLegacyRead.Unavailable || targeted && matches == null &&
                    (session is HestiaLegacyLogin.Session.Locked || session == HestiaLegacyLogin.Session.Unavailable),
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
) {
    suspend fun inspect(): HestiaLegacyLoginInspection = withContext(Dispatchers.IO) {
        HestiaLegacyLoginInspection(sessions.inspectLegacy(), inspectHome(), inspectAlerts(), devices.inspectInstalled())
    }

    private fun inspectHome(): HestiaLegacyRead<HestiaLegacyRecordOwner> = inspectLegacyRecord {
        val sealed = Files.readAllBytes(home.toPath())
        val plain = openAlarmHome(sealed, homeKey) ?: return@inspectLegacyRecord HestiaLegacyRead.Corrupt
        val enrollment = try {
            decodeAlarmEnrollment(plain.decodeToString(throwOnInvalidSequence = true))
        } finally {
            plain.fill(0)
        } ?: return@inspectLegacyRecord HestiaLegacyRead.Corrupt
        HestiaLegacyRead.Found(HestiaLegacyRecordOwner(enrollment.account, enrollment.loginId))
    }

    private fun inspectAlerts(): HestiaLegacyRead<HestiaLegacyRecordOwner> = inspectLegacyRecord {
        // SharedPreferences would restore the backup by moving it over the main file.
        val input = try {
            Files.newInputStream(File(alerts.path + ".bak").toPath())
        } catch (_: NoSuchFileException) {
            Files.newInputStream(alerts.toPath())
        }
        input.use {
            val xml = Xml.newPullParser().apply { setInput(input, null) }
            if (xml.nextTag() != XmlPullParser.START_TAG || xml.name != "map") {
                return@inspectLegacyRecord HestiaLegacyRead.Corrupt
            }
            var present = false
            var account: String? = null
            var loginId: String? = null
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG || xml.depth != 2) continue
                present = true
                when (val name = xml.getAttributeValue(null, "name")) {
                    "enabled", "invalidation_pending" -> {
                        val value = xml.getAttributeValue(null, "value")
                        if (xml.name != "boolean" || value != "true" && value != "false") {
                            return@inspectLegacyRecord HestiaLegacyRead.Corrupt
                        }
                    }
                    "account", "login_id", "fingerprint", "install_id", "unregister_owed" -> {
                        if (xml.name != "string") return@inspectLegacyRecord HestiaLegacyRead.Corrupt
                        val value = xml.nextText()
                        if (name == "account") account = value
                        if (name == "login_id") loginId = value
                    }
                }
            }
            if (present) HestiaLegacyRead.Found(HestiaLegacyRecordOwner(account, loginId)) else HestiaLegacyRead.Missing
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
