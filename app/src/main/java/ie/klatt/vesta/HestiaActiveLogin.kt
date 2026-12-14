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
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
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
     * not act, until [proof] turns up. A new login starts without them.
     */
    data class Unverified(val id: String, val proof: HestiaLegacyProof) : HestiaActiveLogin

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

/** What can still prove whose the records from before login ids are. */
internal sealed interface HestiaLegacyProof {
    /** Opening the login that was saved at the update, known by a [digest] of its sealed record. */
    data class SavedLogin(val digest: String) : HestiaLegacyProof

    /** There was no saved login, and some record could not be read yet. All of them together may name one account. */
    data object Records : HestiaLegacyProof

    /** The evidence is permanently damaged or cannot name a single account. */
    data object Nothing : HestiaLegacyProof
}

/** The active [login] as it was read. [revision] differs after every change, also between two sign-outs. */
internal data class HestiaActiveLoginState(val login: HestiaActiveLogin, val revision: String)

/**
 * A sign-in under way: its session is stored under [id] before [HestiaActiveLoginStore.signIn] makes it the active one.
 * Until then, or until it is abandoned, [id] is not retired, so cleanup leaves that session alone.
 */
internal class HestiaLoginCandidate(val id: String, internal val basis: HestiaActiveLoginState) {
    internal enum class Stage { Open, Deciding, Over }

    internal val stage = AtomicReference(Stage.Open)
}

/** What a phone updated from a version without login ids holds. */
internal data class HestiaLegacyLogin(
    val signOutPending: Boolean,
    val session: Session,
    /** Whether any record is live or could not be inspected. */
    val records: Boolean,
    /** Accounts that could prove ownership, empty on permanent damage and null when a retry could settle the proof. */
    val accounts: Set<String>?,
    /** Whether any of them, or the session, already names a login id, so the active login was recorded once and is lost. */
    val tagged: Boolean,
    val adoptsLegacy: Boolean = true,
    val signOutUnresolved: Boolean = false,
    val recordsUnavailable: Boolean = accounts == null,
) {
    sealed interface Session {
        /** There is none, for example as a 401 removed it. The rest then carries on for its account. */
        data object Missing : Session
        /** A superseded save whose file could not be unlinked; ignored like [Missing], with its [digest] to match a locked read. */
        data class Superseded(val digest: String, val loginId: String? = null) : Session
        data class Corrupt(val digest: String) : Session
        data object Unavailable : Session
        /** The envelope is readable, but the session cannot be opened yet. */
        data class Locked(val digest: String) : Session
        data class Saved(val account: String, val digest: String? = null, val loginId: String? = null) : Session
    }
}

internal enum class HestiaActiveLoginChange {
    /** In force, also for a new process. [HestiaActiveLoginStore.settle] comes before anything that can't be undone. */
    Stored,

    /** The active login changed since, or the sign-in was abandoned. Nothing changed here. */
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
    /** Guarded by [admission]. */
    private val reserved = mutableSetOf<String>()
    /** Whether the record is known to survive a power loss. A new process cannot know that of what it reads. */
    private var settled = false

    /** Test hook: flushes the directory, so a rename in it survives a power loss. */
    @VisibleForTesting internal var forceDirectory: (File) -> Unit = { directory ->
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    /** Test hook: runs with a change staged, before it replaces the record. */
    @VisibleForTesting internal var beforeCommit: () -> Unit = {}

    /**
     * The active login, or null when none was ever recorded here: [migrate] comes first. It may read the disk, or wait
     * for a change under way, so the main thread uses [peek].
     */
    fun read(): HestiaActiveLoginState? = peek() ?: storage.withLock { load() }

    /** What this process has read or recorded last. Null says nothing but that [read] found no readable record yet. */
    fun peek(): HestiaActiveLoginState? = synchronized(admission) { known }

    /** Records the first active login of this installation. One that was recorded before is returned as it is. */
    fun migrate(legacy: HestiaLegacyLogin): HestiaActiveLoginState = storage.withLock {
        load()?.let { return it }
        if (legacy.tagged) {
            lost = true
            // Best effort: the tags stay as evidence.
            note()
            return Unreadable
        }
        val unresolvedSession = legacy.session == HestiaLegacyLogin.Session.Unavailable ||
            legacy.recordsUnavailable && legacy.session is HestiaLegacyLogin.Session.Saved && legacy.session.digest == null
        if (legacy.signOutUnresolved || unresolvedSession) {
            return Unreadable
        }
        val first = HestiaActiveLoginState(legacy.owner(newId()), newId())
        // Not recorded: nothing acts, and the next read migrates again. Should the record be lost before the first
        // change, migrating again comes to the same answer, so [recorded] is not needed yet.
        if (stage(first) && commit(first)) first else Unreadable
    }

    private fun HestiaLegacyLogin.owner(id: String): HestiaActiveLogin = when {
        session is HestiaLegacyLogin.Session.Locked ->
            HestiaActiveLogin.Unverified(id, HestiaLegacyProof.SavedLogin(session.digest))
        recordsUnavailable -> when (session) {
            is HestiaLegacyLogin.Session.Saved ->
                HestiaActiveLogin.Unverified(id, HestiaLegacyProof.SavedLogin(requireNotNull(session.digest)))
            is HestiaLegacyLogin.Session.Corrupt ->
                HestiaActiveLogin.Unverified(id, HestiaLegacyProof.SavedLogin(session.digest))
            else -> HestiaActiveLogin.Unverified(id, HestiaLegacyProof.Records)
        }
        signOutPending -> HestiaActiveLogin.None
        session is HestiaLegacyLogin.Session.Saved ->
            HestiaActiveLogin.Owner(id, session.account, adoptsLegacy)
        session is HestiaLegacyLogin.Session.Corrupt ->
            HestiaActiveLogin.Unverified(id, HestiaLegacyProof.Nothing)
        !records -> HestiaActiveLogin.None
        accounts == null -> HestiaActiveLogin.Unverified(id, HestiaLegacyProof.Records)
        accounts.size == 1 -> HestiaActiveLogin.Owner(id, accounts.single(), adoptsLegacy = true)
        else -> HestiaActiveLogin.Unverified(id, HestiaLegacyProof.Nothing)
    }

    /** Resolves a pending proof with a fresh inspection of the legacy records. */
    fun resolveLegacy(expected: HestiaActiveLoginState, legacy: HestiaLegacyLogin): HestiaActiveLoginChange {
        val unverified = expected.login as? HestiaActiveLogin.Unverified ?: return HestiaActiveLoginChange.Superseded
        val matches = when (val proof = unverified.proof) {
            HestiaLegacyProof.Records ->
                legacy.session == HestiaLegacyLogin.Session.Missing ||
                    legacy.session is HestiaLegacyLogin.Session.Superseded
            is HestiaLegacyProof.SavedLogin -> proof.digest == when (val session = legacy.session) {
                is HestiaLegacyLogin.Session.Saved -> session.digest
                is HestiaLegacyLogin.Session.Corrupt -> session.digest
                is HestiaLegacyLogin.Session.Superseded -> session.digest
                is HestiaLegacyLogin.Session.Locked -> session.digest.takeIf { legacy.tagged }
                else -> null
            }
            HestiaLegacyProof.Nothing -> false
        }
        if (!matches) return HestiaActiveLoginChange.Superseded
        if (legacy.tagged) return markLost(expected)
        if (legacy.signOutUnresolved) return HestiaActiveLoginChange.Superseded
        val next = legacy.owner(unverified.id)
        return if (next == unverified) HestiaActiveLoginChange.Superseded else replace(expected, next)
    }

    /** Starts a sign-in with an id of its own. It can only replace what is active now; null before [migrate]. */
    fun candidate(): HestiaLoginCandidate? {
        val basis = read() ?: return null
        return HestiaLoginCandidate(newId(), basis).also { synchronized(admission) { reserved += it.id } }
    }

    /**
     * Gives up [candidate].
     *
     * @return false when it is too late: the sign-in takes effect, unless [signIn] reports otherwise, and leaving it
     * is a sign-out.
     */
    fun abandon(candidate: HestiaLoginCandidate): Boolean {
        val abandoned = candidate.stage.compareAndSet(HestiaLoginCandidate.Stage.Open, HestiaLoginCandidate.Stage.Over)
        if (abandoned) release(candidate)
        return abandoned
    }

    /** Makes [candidate] the active login. After [HestiaActiveLoginChange.Failed] it may be tried again or abandoned. */
    fun signIn(candidate: HestiaLoginCandidate, account: String): HestiaActiveLoginChange = storage.withLock {
        // The stage is final before another attempt with the same candidate may start.
        val change = replace(candidate.basis, HestiaActiveLogin.Owner(candidate.id, account)) {
            candidate.stage.compareAndSet(HestiaLoginCandidate.Stage.Open, HestiaLoginCandidate.Stage.Deciding)
        }
        if (change == HestiaActiveLoginChange.Failed) {
            candidate.stage.compareAndSet(HestiaLoginCandidate.Stage.Deciding, HestiaLoginCandidate.Stage.Open)
        } else {
            candidate.stage.set(HestiaLoginCandidate.Stage.Over)
            release(candidate)
        }
        change
    }

    private fun release(candidate: HestiaLoginCandidate) {
        synchronized(admission) { reserved -= candidate.id }
    }

    /**
     * Whether the login [id] is over for good, so that its session and device token may be revoked and its records
     * deleted: it is neither active nor being signed in to, and no power loss can bring it back.
     */
    fun isRetired(id: String): Boolean = storage.withLock {
        // Both under the lock, so that no change comes between them.
        settle() && synchronized(admission) {
            when (val login = known?.login) {
                is HestiaActiveLogin.Owner -> id != login.id && id !in reserved
                is HestiaActiveLogin.Unverified -> !login.migrationPending() && id != login.id && id !in reserved
                HestiaActiveLogin.None -> id !in reserved
                HestiaActiveLogin.Unreadable, null -> false
            }
        }
    }

    fun signOut(expected: HestiaActiveLoginState): HestiaActiveLoginChange = replace(expected, HestiaActiveLogin.None)

    /**
     * Makes sure that the active login survives a power loss. Until it does, nothing of an earlier login may be
     * revoked or deleted, as that login could come back.
     */
    fun settle(): Boolean = storage.withLock {
        val login = load()?.login
        if (login == null || login == HestiaActiveLogin.Unreadable || login.migrationPending()) return false
        if (!settled) settled = note()
        settled
    }

    private fun HestiaActiveLogin.migrationPending(): Boolean =
        this is HestiaActiveLogin.Unverified && proof != HestiaLegacyProof.Nothing

    /**
     * Runs [action] if [login], which came from [read], is still the active one; it cannot change meanwhile. For
     * handing over a request or showing an alert. It never reads the disk, and [action] must not wait for the network,
     * the disk, the Keystore, or another thread.
     *
     * @return null when [login] is not active any more.
     */
    fun <T : Any> whileActive(login: HestiaActiveLogin.Owner, action: () -> T): T? = synchronized(admission) {
        if ((known?.login as? HestiaActiveLogin.Owner)?.id == login.id) action() else null
    }

    private fun markLost(expected: HestiaActiveLoginState): HestiaActiveLoginChange = storage.withLock {
        if (load()?.revision != expected.revision) return HestiaActiveLoginChange.Superseded
        settled = false
        // Leave [recorded] in place before removing [file], so a crash never turns a loss back into an update.
        if (!note()) return HestiaActiveLoginChange.Failed
        try {
            Files.deleteIfExists(file.toPath())
        } catch (_: IOException) {
            return HestiaActiveLoginChange.Failed
        }
        synchronized(admission) { known = null }
        lost = true
        // Best effort: [recorded] is already flushed, and [file] is unlinked.
        note()
        HestiaActiveLoginChange.Stored
    }

    private fun replace(
        expected: HestiaActiveLoginState,
        next: HestiaActiveLogin,
        decide: () -> Boolean = { true },
    ): HestiaActiveLoginChange = storage.withLock {
        if (load()?.revision != expected.revision) return HestiaActiveLoginChange.Superseded
        val state = HestiaActiveLoginState(next, newId())
        // From here on older records may belong to a login that is over, so a lost record must not look like an update.
        if (!note() || !stage(state)) return HestiaActiveLoginChange.Failed
        beforeCommit()
        when {
            !decide() -> {
                staging.delete()
                HestiaActiveLoginChange.Superseded
            }
            commit(state) -> HestiaActiveLoginChange.Stored
            else -> HestiaActiveLoginChange.Failed
        }
    }

    private fun stage(state: HestiaActiveLoginState): Boolean = try {
        FileOutputStream(staging).use { output ->
            val record = state.encode().toString().toByteArray(Charsets.UTF_8)
            output.write(checksum(record) + record)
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
        val stored = try {
            // No record comes near this size, and a damaged file may be too large for memory.
            if (Files.size(file.toPath()) > MaxRecordBytes) return Unreadable
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            // Fails closed: only a name that definitely does not exist was never recorded.
            return if (lost || !Files.notExists(recorded.toPath())) Unreadable else null
        } catch (_: IOException) {
            return Unreadable
        }
        val record = stored.drop(ChecksumBytes).toByteArray()
        // A damaged id would otherwise read as another login's, and make the active one look retired.
        if (!stored.take(ChecksumBytes).toByteArray().contentEquals(checksum(record))) return Unreadable
        val state = decode(record.toString(Charsets.UTF_8)) ?: return Unreadable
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
                when (val proof = login.proof) {
                    is HestiaLegacyProof.SavedLogin -> put("saved", proof.digest)
                    HestiaLegacyProof.Records -> put("records", true)
                    HestiaLegacyProof.Nothing -> Unit
                }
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
            "unverified" -> record.text("login")?.let { HestiaActiveLogin.Unverified(it, record.proof()) }
            "owner" -> record.owner()
            else -> null
        } ?: return null
        val state = HestiaActiveLoginState(login, record.text("revision") ?: return null)
        // One that says anything else as well is damaged.
        return state.takeIf { it.encode() == record }
    }

    private fun JsonObject.proof(): HestiaLegacyProof {
        text("saved")?.let { return HestiaLegacyProof.SavedLogin(it) }
        val records = (this["records"] as? JsonPrimitive)?.booleanOrNull == true
        return if (records) HestiaLegacyProof.Records else HestiaLegacyProof.Nothing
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

        const val ChecksumBytes = 32
        const val MaxRecordBytes = 64 * 1024L

        fun checksum(record: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(record)
    }
}
