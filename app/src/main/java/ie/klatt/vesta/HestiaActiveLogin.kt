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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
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
     * Records from before login ids exist, and nothing that could be read proved whose they are. They are kept, but do
     * not act. Only opening the saved login that was there at the update proves it, see
     * [HestiaActiveLoginStore.verifyLegacy]; any other login starts without them.
     *
     * @param savedLogin a digest of that saved login's sealed record, or null when there was none.
     */
    data class Unverified(val id: String, val savedLogin: String?) : HestiaActiveLogin

    /** The record is damaged, unreadable, or lost. It is never taken for [None]. */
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

/** The active [login] as it was read. [revision] differs after every change, also between two sign-outs. */
internal data class HestiaActiveLoginState(val login: HestiaActiveLogin, val revision: String)

/** A sign-in under way: its session is stored under [id] before [HestiaActiveLoginStore.signIn] makes it the active one. */
internal class HestiaLoginCandidate(val id: String, internal val basis: HestiaActiveLoginState)

/** What a phone updated from a version without login ids holds. */
internal data class HestiaLegacyLogin(
    val signOutPending: Boolean,
    val session: Session,
    /** Whether any home, alert settings, or device token is stored. */
    val records: Boolean,
    /** The accounts that those records name, as far as they can be read. */
    val accounts: Set<String>,
    /** Whether any of them, or the session, already names a login id, so the active login was recorded once and is lost. */
    val tagged: Boolean,
) {
    sealed interface Session {
        /** There is none, for example as a 401 removed it. The rest then carries on for its account. */
        data object Missing : Session
        data class Locked(val digest: String) : Session
        data class Saved(val account: String) : Session
    }
}

internal enum class HestiaActiveLoginChange {
    /** In force, also for a new process. [HestiaActiveLoginStore.settle] comes before anything that can't be undone. */
    Stored,

    /** The active login changed since, or the caller gave up. Nothing changed here. */
    Superseded,

    /** It could not be written. Nothing changed. */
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
    /** Outlives [file], so that one that is gone is not taken for an update from a version without login ids. */
    private val recorded = File(noBackupDirectory, "hestia-active-login.v1.recorded")

    /** Serializes changes and disk access. Never taken while [admission] is held. */
    private val storage = ReentrantLock()
    /** Guards [known] for moments only, never across disk access, so the main thread may take it. */
    private val admission = Any()
    private var known: HestiaActiveLoginState? = null
    private var lost = false
    /** Whether the record is known to survive a power loss. A new process cannot know that of what it reads. */
    private var settled = false

    /** Test hook: flushes the directory, so a rename in it survives a power loss. */
    @VisibleForTesting internal var forceDirectory: (File) -> Unit = { directory ->
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    /** Test hook: runs with a change staged, before it replaces the record. */
    @VisibleForTesting internal var beforeCommit: () -> Unit = {}

    /** The active login, or null when none was ever recorded here: [migrate] comes first. */
    fun read(): HestiaActiveLoginState? {
        synchronized(admission) { known }?.let { return it }
        // A change under way on a record that could not be read so far: it is not waited for.
        if (!storage.tryLock()) return Unreadable
        try {
            return load()
        } finally {
            storage.unlock()
        }
    }

    /** Records the first active login of this installation. One that was recorded before is returned as it is. */
    fun migrate(legacy: HestiaLegacyLogin): HestiaActiveLoginState = storage.withLock {
        load()?.let { return it }
        if (legacy.tagged) {
            lost = true
            // Best effort: the tags stay as evidence.
            note()
            return Unreadable
        }
        val first = HestiaActiveLoginState(legacy.owner(), newId())
        // Not recorded: nothing acts, and the next read migrates again.
        if (write(first)) first else Unreadable
    }

    /**
     * A single account that the records name goes on after a 401, as before. Several, or none, prove nothing, and
     * [owns] still looks at each record.
     */
    private fun HestiaLegacyLogin.owner(): HestiaActiveLogin = when {
        signOutPending -> HestiaActiveLogin.None
        session is HestiaLegacyLogin.Session.Saved ->
            HestiaActiveLogin.Owner(newId(), session.account, adoptsLegacy = true)
        session is HestiaLegacyLogin.Session.Locked -> HestiaActiveLogin.Unverified(newId(), session.digest)
        !records -> HestiaActiveLogin.None
        accounts.size == 1 -> HestiaActiveLogin.Owner(newId(), accounts.single(), adoptsLegacy = true)
        else -> HestiaActiveLogin.Unverified(newId(), savedLogin = null)
    }

    /**
     * The saved login whose sealed record has the digest [savedLogin] was opened, and is [account]'s. If it is the one
     * that was there at the update, it goes on with its own records. No server needs to confirm it.
     */
    fun verifyLegacy(expected: HestiaActiveLoginState, savedLogin: String, account: String): HestiaActiveLoginChange {
        val unverified = expected.login as? HestiaActiveLogin.Unverified
        if (unverified == null || unverified.savedLogin != savedLogin) return HestiaActiveLoginChange.Superseded
        return replace(expected, HestiaActiveLogin.Owner(unverified.id, account, adoptsLegacy = true))
    }

    /** Starts a sign-in with an id of its own. It can only replace what is active now; null before [migrate]. */
    fun candidate(): HestiaLoginCandidate? = read()?.let { HestiaLoginCandidate(newId(), it) }

    /** @param isCurrent whether the sign-in is still wanted, checked last before it takes effect. */
    fun signIn(
        candidate: HestiaLoginCandidate,
        account: String,
        isCurrent: () -> Boolean = { true },
    ): HestiaActiveLoginChange = replace(candidate.basis, HestiaActiveLogin.Owner(candidate.id, account), isCurrent)

    fun signOut(expected: HestiaActiveLoginState): HestiaActiveLoginChange = replace(expected, HestiaActiveLogin.None)

    /**
     * Makes sure that the active login survives a power loss. Until it does, nothing of an earlier login may be
     * revoked or deleted, as that login could come back.
     */
    fun settle(): Boolean = storage.withLock {
        if (load()?.login.let { it == null || it == HestiaActiveLogin.Unreadable }) return false
        if (!settled) settled = note()
        settled
    }

    /**
     * Runs [action] if [login] is still the active one, which cannot change meanwhile. For handing over a request or
     * showing an alert; [action] must not wait for the network, the disk, the Keystore, or another thread.
     *
     * @return null when [login] is not active.
     */
    fun <T : Any> whileActive(login: HestiaActiveLogin.Owner, action: () -> T): T? {
        read()
        return synchronized(admission) {
            if ((known?.login as? HestiaActiveLogin.Owner)?.id == login.id) action() else null
        }
    }

    private fun replace(
        expected: HestiaActiveLoginState,
        next: HestiaActiveLogin,
        isCurrent: () -> Boolean = { true },
    ): HestiaActiveLoginChange = storage.withLock {
        if (load()?.revision != expected.revision) return HestiaActiveLoginChange.Superseded
        val state = HestiaActiveLoginState(next, newId())
        if (!stage(state)) return HestiaActiveLoginChange.Failed
        beforeCommit()
        when {
            !isCurrent() -> {
                staging.delete()
                HestiaActiveLoginChange.Superseded
            }
            commit(state) -> HestiaActiveLoginChange.Stored
            else -> HestiaActiveLoginChange.Failed
        }
    }

    private fun write(state: HestiaActiveLoginState): Boolean = stage(state) && commit(state)

    private fun stage(state: HestiaActiveLoginState): Boolean = try {
        FileOutputStream(staging).use { output ->
            output.write(state.encode().toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        true
    } catch (_: IOException) {
        staging.delete()
        false
    }

    /** What was admitted between the rename and [known] counts as done just before the change. */
    private fun commit(state: HestiaActiveLoginState): Boolean {
        try {
            Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: IOException) {
            staging.delete()
            return false
        }
        synchronized(admission) { known = state }
        lost = false
        settled = note()
        return true
    }

    /** Leaves [recorded] beside the record and flushes both names. */
    private fun note(): Boolean = try {
        FileOutputStream(recorded, true).use { it.fd.sync() }
        forceDirectory(checkNotNull(file.parentFile))
        true
    } catch (_: IOException) {
        false
    }

    /** Only a record that was read is remembered, as a later attempt at another may succeed. */
    private fun load(): HestiaActiveLoginState? {
        synchronized(admission) { known }?.let { return it }
        val text = try {
            Files.readAllBytes(file.toPath()).toString(Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            // Fails closed: only a name that definitely does not exist was never recorded.
            return if (lost || !Files.notExists(recorded.toPath())) Unreadable else null
        } catch (_: IOException) {
            return Unreadable
        }
        val state = decode(text) ?: return Unreadable
        synchronized(admission) { known = state }
        return state
    }

    private fun HestiaActiveLoginState.encode(): JsonObject = buildJsonObject {
        put("revision", revision)
        when (val login = login) {
            HestiaActiveLogin.None -> put("state", "none")
            is HestiaActiveLogin.Unverified -> {
                put("state", "unverified")
                put("login", login.id)
                login.savedLogin?.let { put("saved", it) }
            }
            is HestiaActiveLogin.Owner -> {
                put("state", "owner")
                put("login", login.id)
                put("account", login.account)
                put("legacy", login.adoptsLegacy)
            }
            HestiaActiveLogin.Unreadable -> error("Never recorded")
        }
    }

    private fun decode(text: String): HestiaActiveLoginState? {
        val record = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return null
        val login = when (record.text("state")) {
            "none" -> HestiaActiveLogin.None
            "unverified" -> record.text("login")?.let { HestiaActiveLogin.Unverified(it, record.text("saved")) }
            "owner" -> record.owner()
            else -> null
        } ?: return null
        return HestiaActiveLoginState(login, record.text("revision") ?: return null)
    }

    private fun JsonObject.owner(): HestiaActiveLogin.Owner? {
        val legacy = (this["legacy"] as? JsonPrimitive)?.booleanOrNull ?: return null
        return HestiaActiveLogin.Owner(text("login") ?: return null, text("account") ?: return null, legacy)
    }

    private fun JsonObject.text(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeUnless(String::isBlank)

    private companion object {
        /** A sign-in may still replace it; one that did makes every other that started from it late. */
        val Unreadable = HestiaActiveLoginState(HestiaActiveLogin.Unreadable, revision = "")
    }
}
