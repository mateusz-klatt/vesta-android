package ie.klatt.vesta

import androidx.annotation.VisibleForTesting
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Whose home, alerts, and device token may act on this phone. */
internal sealed interface HestiaActiveLogin {
    /** Nobody is signed in: nothing stored here may act. */
    data object None : HestiaActiveLogin

    /**
     * @param id names one login. Signing in again after a sign-out gets a new one; after a 401 or an expiry it is kept.
     * @param account the [alarmAccountKey] of the login.
     * @param adoptsLegacy whether records from before login ids may be this login's, see [owns].
     */
    data class Owner(val id: String, val account: String, val adoptsLegacy: Boolean = false) : HestiaActiveLogin

    /**
     * Records from before login ids exist, and nothing that can be read now proves whose they are, for example as the
     * phone is locked. They are kept, but do not act, until [HestiaActiveLoginStore.verifyLegacy].
     */
    data class Unverified(val id: String) : HestiaActiveLogin

    /** The record is damaged, unreadable, or gone although others name a login. It is never taken for [None]. */
    data object Unreadable : HestiaActiveLogin
}

/**
 * Whether a record tagged [loginId], or an untagged one of [account], is this login's. One without either proves
 * nothing, so it is not.
 */
internal fun HestiaActiveLogin.owns(loginId: String?, account: String?): Boolean = when {
    this !is HestiaActiveLogin.Owner -> false
    loginId != null -> loginId == id
    else -> adoptsLegacy && account == this.account
}

/** What a phone updated from a version without login ids holds. */
internal data class HestiaLegacyLogin(
    val signOutPending: Boolean,
    val session: Session,
    /** Whether any home, alert settings, or device token is stored. */
    val records: Boolean,
    /** Whether any of them already names a login id, so the active login was recorded once and is lost. */
    val tagged: Boolean,
) {
    sealed interface Session {
        data object Missing : Session
        data object Locked : Session
        data class Saved(val account: String) : Session
    }
}

internal enum class HestiaActiveLoginChange {
    Stored,

    /** In force, also for a new process, but a power loss may still undo it. [HestiaActiveLoginStore.settle] retries. */
    NotDurable,

    /** Someone else changed the active login first. Nothing changed here. */
    Superseded,

    /** Nothing changed. */
    Failed,
}

/**
 * The only commit point of a sign-in, a sign-out, or a change of server. It holds no secret and is not encrypted, so
 * it reads the same on a locked phone. The application keeps one instance per process.
 */
internal class HestiaActiveLoginStore(
    noBackupDirectory: File,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val file = File(noBackupDirectory, "hestia-active-login.v1")
    private val staging = File(noBackupDirectory, "hestia-active-login.v1.tmp")
    private val lock = Any()
    private var known: HestiaActiveLogin? = null
    private var unsettled = false

    /** Test hook: flushes the directory, so the rename in it survives a power loss. */
    @VisibleForTesting internal var forceDirectory: (File) -> Unit = { directory ->
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    /** The active login, or null when none was ever recorded here: [migrate] comes first. */
    fun read(): HestiaActiveLogin? = synchronized(lock) { current() }

    /** Records the first active login of this installation. One that is already recorded, or unreadable, is returned as it is. */
    fun migrate(legacy: HestiaLegacyLogin): HestiaActiveLogin = synchronized(lock) {
        current()?.let { return it }
        if (legacy.tagged) return HestiaActiveLogin.Unreadable
        val session = legacy.session
        val first = when {
            legacy.signOutPending -> HestiaActiveLogin.None
            session is HestiaLegacyLogin.Session.Saved ->
                HestiaActiveLogin.Owner(newId(), session.account, adoptsLegacy = true)
            session is HestiaLegacyLogin.Session.Locked || legacy.records -> HestiaActiveLogin.Unverified(newId())
            else -> HestiaActiveLogin.None
        }
        // Not recorded: nothing acts, and the next read migrates again.
        if (write(first) == HestiaActiveLoginChange.Failed) HestiaActiveLogin.Unreadable else first
    }

    /** [account]'s login has been read or verified by the server, so it takes over [unverified] and its own records. */
    fun verifyLegacy(unverified: HestiaActiveLogin.Unverified, account: String): HestiaActiveLoginChange =
        replace(unverified, HestiaActiveLogin.Owner(unverified.id, account, adoptsLegacy = true))

    /** A new login of [account], whose session is already stored under [id]. */
    fun signIn(expected: HestiaActiveLogin, id: String, account: String): HestiaActiveLoginChange =
        replace(expected, HestiaActiveLogin.Owner(id, account))

    fun signOut(expected: HestiaActiveLogin): HestiaActiveLoginChange = replace(expected, HestiaActiveLogin.None)

    /** Makes a [HestiaActiveLoginChange.NotDurable] change durable. @return whether nothing is left to settle. */
    fun settle(): Boolean = synchronized(lock) {
        if (unsettled) unsettled = !syncDirectory()
        !unsettled
    }

    /**
     * Runs [action] if [login] is still the active one, which cannot change meanwhile. For handing over a request or
     * showing an alert; [action] must not wait for the network, the Keystore, or this store's other callers.
     *
     * @return null when [login] is no longer active.
     */
    fun <T : Any> whileActive(login: HestiaActiveLogin.Owner, action: () -> T): T? = synchronized(lock) {
        if ((current() as? HestiaActiveLogin.Owner)?.id == login.id) action() else null
    }

    private fun replace(expected: HestiaActiveLogin, next: HestiaActiveLogin): HestiaActiveLoginChange =
        synchronized(lock) {
            if (current() != expected) HestiaActiveLoginChange.Superseded else write(next)
        }

    private fun write(next: HestiaActiveLogin): HestiaActiveLoginChange {
        try {
            FileOutputStream(staging).use { output ->
                output.write(checkNotNull(next.encode()).toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: IOException) {
            staging.delete()
            return HestiaActiveLoginChange.Failed
        }
        known = next
        unsettled = !syncDirectory()
        return if (unsettled) HestiaActiveLoginChange.NotDurable else HestiaActiveLoginChange.Stored
    }

    private fun syncDirectory(): Boolean = try {
        forceDirectory(checkNotNull(file.parentFile))
        true
    } catch (_: IOException) {
        false
    }

    /** An unreadable record is not remembered, as a later read may succeed. */
    private fun current(): HestiaActiveLogin? {
        known?.let { return it }
        val text = try {
            Files.readAllBytes(file.toPath()).toString(Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: IOException) {
            return HestiaActiveLogin.Unreadable
        }
        return decode(text)?.also { known = it } ?: HestiaActiveLogin.Unreadable
    }

    private fun HestiaActiveLogin.encode(): JsonObject? = when (this) {
        HestiaActiveLogin.None -> buildJsonObject { put("state", "none") }
        is HestiaActiveLogin.Unverified -> buildJsonObject {
            put("state", "unverified")
            put("login", id)
        }
        is HestiaActiveLogin.Owner -> buildJsonObject {
            put("state", "owner")
            put("login", id)
            put("account", account)
            put("legacy", adoptsLegacy)
        }
        HestiaActiveLogin.Unreadable -> null
    }

    private fun decode(text: String): HestiaActiveLogin? {
        val record = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return null
        val login = record.text("login")
        return when (record.text("state")) {
            "none" -> HestiaActiveLogin.None
            "unverified" -> login?.let(HestiaActiveLogin::Unverified)
            "owner" -> {
                val legacy = (record["legacy"] as? JsonPrimitive)?.booleanOrNull ?: return null
                HestiaActiveLogin.Owner(login ?: return null, record.text("account") ?: return null, legacy)
            }
            else -> null
        }
    }

    private fun JsonObject.text(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeUnless(String::isBlank)
}
