package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.VisibleForTesting
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.ProviderException
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
    /** No longer in use: the server explicitly rejected this bearer as expired, or it is [unsettled]. */
    val expired: Boolean,
    /** Set once this installed bearer is queued for revocation; it is no longer used. */
    val revoking: Boolean,
    /** The install this was read from, or null for one that only the server has issued so far. */
    val installGeneration: String? = null,
    /**
     * Its rotation got no clear answer, so hestia may accept only this bearer, or only one that never arrived. Nothing
     * may use it except the next rotation and its own revoke. On disk the rotation journal says so, never the record.
     */
    val unsettled: Boolean = false,
    /**
     * The person opted out of presence while this ended token was stored offline. It must never be renewed with
     * `presence_opt_in`; only an opt-out drop or a fresh pairing may replace it.
     */
    val presenceOptedOut: Boolean = false,
) {
    /** True for a presence.report-only credential (no receipt or budget permissions). */
    val isPresenceOnly: Boolean
        get() = issuedPermissions == setOf(HestiaPresenceReportPermission)

    /** An expired bearer has nothing left to revoke. */
    fun asExpired(): HestiaDeviceCredential = marked(expired = true, revoking = false, presenceOptedOut = presenceOptedOut)

    fun asPresenceOptedOut(): HestiaDeviceCredential = marked(expired = true, revoking = false, presenceOptedOut = true)

    fun asRevoking(): HestiaDeviceCredential = marked(expired && !unsettled, revoking = true, presenceOptedOut = presenceOptedOut)

    fun asUnsettled(): HestiaDeviceCredential = marked(expired = true, revoking = false, unsettled = true, presenceOptedOut = false)

    private fun marked(
        expired: Boolean,
        revoking: Boolean,
        unsettled: Boolean = false,
        presenceOptedOut: Boolean = false,
    ) = HestiaDeviceCredential(
        origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token, expired, revoking, installGeneration,
        unsettled, presenceOptedOut,
    )

    fun installedAs(generation: String) = HestiaDeviceCredential(
        origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token, expired, revoking, generation,
        unsettled, presenceOptedOut,
    )

    companion object {
        private const val BudgetView = "budget.view"
        private val OwnerKeyPattern = Regex("[A-Za-z0-9_-]{43}")

        fun fromExchange(session: HestiaSession, reply: JsonObject): HestiaDeviceCredential? =
            decode(session.origin, reply, expired = false)?.takeIf { it.actor == session.user && it.token != session.bearerToken }

        internal fun restore(record: JsonObject): HestiaDeviceCredential? {
            val origin = record["origin"].stringValue()?.let(HestiaOrigin::parse) ?: return null
            val expired = record["expired"] == JsonPrimitive(true)
            return decode(
                origin,
                record,
                expired = expired,
                revoking = record["revoking"] == JsonPrimitive(true),
                presenceOptedOut = expired && record["presence_opted_out"] == JsonPrimitive(true),
            )
        }

        private fun decode(
            origin: HestiaOrigin,
            body: JsonObject,
            expired: Boolean,
            revoking: Boolean = false,
            presenceOptedOut: Boolean = false,
        ): HestiaDeviceCredential? {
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
            return HestiaDeviceCredential(
                origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token,
                expired, revoking, presenceOptedOut = presenceOptedOut,
            )
        }
    }
}

internal sealed interface HestiaDeviceCredentialRead {
    data class Found(val credential: HestiaDeviceCredential) : HestiaDeviceCredentialRead
    data object Missing : HestiaDeviceCredentialRead
    data object Corrupt : HestiaDeviceCredentialRead
    data object Unavailable : HestiaDeviceCredentialRead
}

/** @param complete false when an entry or the queue could not be read, so another run is needed. */
internal class HestiaDeviceRevocations(val credentials: List<HestiaDeviceCredential>, val complete: Boolean)

internal enum class HestiaDeviceCredentialRemoval {
    Cleared, Missing, DifferentCredential, Unavailable,
}

internal enum class HestiaDeviceCredentialAvailability {
    Empty, Present, Unavailable,
}

internal enum class HestiaDeviceCredentialSave {
    Saved, AlreadyInstalled, DifferentCredential, Unavailable,
}

/** What became of the old bearer in a `prior_token` rotation. */
internal enum class HestiaRotationEnd {
    /** Nothing was sent, or hestia refused before it changed anything. */
    Unchanged,
    /** Hestia has replaced it, or no longer accepts it. */
    Ended,
    /** Hestia may have replaced it: the answer was lost or unclear. */
    Unanswered,
}

/**
 * The installed device token and the tokens whose revoke is still owed, encrypted on disk.
 *
 * An install is a generation: `record-G` is on disk before `active-ref` names it, and `active-ref` goes before the
 * record does. A token is out of use as soon as its revoke is queued, so every read of the installed one checks the queue.
 */
internal open class HestiaDeviceCredentialStore(
    private val directory: File,
    private val keys: HestiaDeviceCredentialKeys,
    private val disk: DurableFiles = DurableFiles,
    internal val coordinator: HestiaDeviceRevocationCoordinator = HestiaDeviceRevocationCoordinator.of(directory),
    /** Checks this store's bearers again at [HttpsHestiaTransport]. */
    private val guardsTransport: Boolean = false,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, AndroidHestiaDeviceCredentialKeys, guardsTransport = true)

    /** The record up to 2.2, moved to [installed] at the first read. */
    private val file = File(directory, "hestia-device-credential.v1")
    private val installed = File(directory, "hestia-device-installed.v2")
    private val activeRef = File(installed, "active-ref")
    private val migration = File(installed, "migration-complete")
    private val pendingRevocations = File(directory, "hestia-device-revocations.v1")
    private val expiredSlots = File(directory, "hestia-device-expired-slots.v1")
    private val renewalPriorFile = File(directory, "hestia-device-renewal-prior.v1")
    private val attemptStore = FileHestiaDevicePairingAttemptStore(directory)

    /** @param corruptDigest identifies the exact bytes of an unreadable record. */
    private class Install(val generation: String?, val read: HestiaDeviceCredentialRead, val corruptDigest: String? = null) {
        val credential: HestiaDeviceCredential? get() = (read as? HestiaDeviceCredentialRead.Found)?.credential
    }

    private enum class QueueGate { Open, Retired, Unsettled, Unknown }

    /** @param snapshot taken before the check, so a later invalidation wins over it. */
    private class CheckedInstall(
        val install: Install,
        val gate: QueueGate,
        val snapshot: HestiaDeviceRevocationCoordinator.Admission,
    ) {
        val credential: HestiaDeviceCredential? get() = install.credential
    }

    /** @property admission as this read left it, before any other read could change it. */
    class AdmittedRead(
        val read: HestiaDeviceCredentialRead,
        val admission: HestiaDeviceRevocationCoordinator.Admission,
    )

    suspend fun read(origin: HestiaOrigin, actor: String): HestiaDeviceCredentialRead =
        readWithAdmission(origin, actor).read

    open suspend fun readWithAdmission(origin: HestiaOrigin, actor: String): AdmittedRead = withContext(Dispatchers.IO) {
        synchronized(coordinator.lock) {
            val result = recover(HestiaDeviceCredentialRead.Unavailable) { readActive() }
            val foreign = result is HestiaDeviceCredentialRead.Found &&
                (result.credential.origin != origin || result.credential.actor != actor)
            AdmittedRead(
                if (foreign) HestiaDeviceCredentialRead.Missing else result,
                coordinator.admission.get(),
            )
        }
    }

    /** The installed credential, whichever account it belongs to. A token queued for revocation is not one. */
    open suspend fun readInstalled(): HestiaDeviceCredentialRead =
        storageOperation(HestiaDeviceCredentialRead.Unavailable) { readActive() }

    /** Slots hestia still lists for tokens that expired; only the owner can remove them there. */
    suspend fun readExpiredSlots(): List<HestiaDeviceCredential> = storageOperation(emptyList()) {
        list(expiredSlots).filter { it.name.endsWith(SlotSuffix) }
            .mapNotNull { (readRecord(it) as? HestiaDeviceCredentialRead.Found)?.credential }
    }

    /**
     * Deletes an installed record proven unreadable, when the person leaves the installation. It is compared by install
     * and bytes first. @return whether none is left.
     */
    suspend fun discardCorrupt(): Boolean = storageOperation(false) {
        val current = readInstall()
        when {
            current.read == HestiaDeviceCredentialRead.Missing -> true
            // Without a reference nothing says which install the bytes belong to.
            current.read != HestiaDeviceCredentialRead.Corrupt || current.generation == null -> false
            readInstall().corruptDigest != current.corruptDigest -> false
            else -> {
                removeInstall(current.generation)
                true
            }
        }
    }

    suspend fun clearIfCurrent(expected: HestiaDeviceCredential): HestiaDeviceCredentialRemoval =
        storageOperation(HestiaDeviceCredentialRemoval.Unavailable) {
            val current = readInstall()
            val stored = current.credential
            when {
                current.read == HestiaDeviceCredentialRead.Missing -> HestiaDeviceCredentialRemoval.Missing
                stored == null -> HestiaDeviceCredentialRemoval.Unavailable
                !stored.matchesBearer(expected) -> HestiaDeviceCredentialRemoval.DifferentCredential
                else -> {
                    removeInstall(checkNotNull(current.generation))
                    disk.remove(renewalPriorFile)
                    HestiaDeviceCredentialRemoval.Cleared
                }
            }
        }

    suspend fun availability(verifyWritable: Boolean = false): HestiaDeviceCredentialAvailability =
        storageOperation(HestiaDeviceCredentialAvailability.Unavailable) {
            val current = checkedInstall()
            when {
                !replaceable(current) -> if (current.credential != null &&
                    (current.gate == QueueGate.Open || current.gate == QueueGate.Unsettled)
                ) {
                    HestiaDeviceCredentialAvailability.Present
                } else {
                    HestiaDeviceCredentialAvailability.Unavailable
                }
                verifyWritable && (!Files.isWritable(directory.toPath()) || encryptionCipher().iv.size != IvBytes) ->
                    HestiaDeviceCredentialAvailability.Unavailable
                else -> HestiaDeviceCredentialAvailability.Empty
            }
        }

    /** Nothing is installed, or only a token that expired or whose revoke is on disk. */
    private fun replaceable(current: CheckedInstall): Boolean {
        if (current.install.read == HestiaDeviceCredentialRead.Missing) return true
        val credential = current.credential ?: return false
        return when (current.gate) {
            QueueGate.Open -> credential.expired
            QueueGate.Retired -> storeRevoke(credential)
            QueueGate.Unsettled, QueueGate.Unknown -> false
        }
    }

    /**
     * A token given up may be retired only in memory, and then its installed record is the one copy on disk: it stays
     * until the queue entry has been written and read back. What only this process knows about the token, like hestia's
     * answer or the pairing it came from, goes into that entry as well.
     */
    private fun storeRevoke(credential: HestiaDeviceCredential): Boolean {
        val key = key(credential)
        // An entry whose request is on the wire is on disk already, and must not change.
        val written = leased(key) || recover {
            coordinator.handoffs.values.filter { key(it.credential) == key }.all(::adopt) &&
                merge(key, installedSource(credential))
        }
        return written && readQueue(key) is DurableRead.Ok
    }

    suspend fun saveIfEmpty(credential: HestiaDeviceCredential): HestiaDeviceCredentialSave =
        storageOperation(HestiaDeviceCredentialSave.Unavailable) {
            val current = checkedInstall()
            val found = current.credential
            when {
                gate(credential) != QueueGate.Open -> HestiaDeviceCredentialSave.Unavailable
                replaceable(current) -> {
                    if (found?.expired == true) writeExpiredSlot(found)
                    publishInstall(credential)
                    HestiaDeviceCredentialSave.Saved
                }
                found == null || current.gate != QueueGate.Open -> HestiaDeviceCredentialSave.Unavailable
                found.matchesBearer(credential) -> HestiaDeviceCredentialSave.AlreadyInstalled
                else -> HestiaDeviceCredentialSave.DifferentCredential
            }
        }

    /** @return whether [replacement] is installed. After a failure either one may be: only a read can tell. */
    suspend fun replaceIfCurrent(expected: HestiaDeviceCredential, replacement: HestiaDeviceCredential): Boolean =
        storageOperation(false) {
            val current = checkedInstall()
            // Only a rotation replaces an unsettled bearer, with the one that hestia has just issued for its slot.
            if (current.credential?.matchesBearer(expected) != true ||
                current.gate != QueueGate.Open && current.gate != QueueGate.Unsettled ||
                gate(replacement) != QueueGate.Open
            ) {
                return@storageOperation false
            }
            publishInstall(replacement)
            recover { disk.remove(queueFile(key(expected), RotationSuffix)); true }
            true
        }

    /** Keeps the slot for its owner and marks the installed record, if it is this one. */
    suspend fun expire(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val current = readInstall()
        if (current.read == HestiaDeviceCredentialRead.Unavailable) return@storageOperation false
        writeExpiredSlot(credential)
        if (current.credential?.matchesBearer(credential) == true) publishInstall(credential.asExpired())
        true
    }

    /** Marks the installed record when the server refused its bearer as expired; any other record stays as it is. */
    suspend fun markExpired(origin: HestiaOrigin, token: String): Boolean = storageOperation(false) {
        val current = checkedInstall()
        val found = current.credential ?: return@storageOperation current.install.read == HestiaDeviceCredentialRead.Missing
        if (found.origin == origin && found.token == token && !found.expired && current.gate == QueueGate.Open) {
            publishInstall(found.asExpired())
        }
        true
    }

    /** Durably marks an installed ended credential as opted out so it is never renewed with `presence_opt_in`. */
    suspend fun markPresenceOptedOut(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val current = checkedInstall()
        val found = current.credential ?: return@storageOperation current.install.read == HestiaDeviceCredentialRead.Missing
        if (found.matchesBearer(credential) && found.expired && current.gate == QueueGate.Open &&
            !found.presenceOptedOut
        ) {
            publishInstall(found.asPresenceOptedOut())
        }
        true
    }

    /**
     * Keeps the ended token used to obtain [successor] until [successor] is accepted once, so a 401
     * `device_token_invalid` before first use can retry the 0.126.0 renewal with the ended token.
     * Stored as a map keyed by successor digest so staging a replacement never overwrites the prior
     * belonging to the currently installed bearer if replacement fails.
     */
    suspend fun saveRenewalPrior(prior: HestiaDeviceCredential, successor: HestiaDeviceCredential): Boolean =
        storageOperation(false) {
            val loaded = readRenewalPriorEntries()
            val existing = when (loaded) {
                is DurableRead.Ok -> loaded.value
                DurableRead.Missing -> emptyMap()
                DurableRead.Corrupt, DurableRead.Unavailable -> return@storageOperation false
            }
            val install = readInstall()
            if (install.read == HestiaDeviceCredentialRead.Unavailable ||
                install.read == HestiaDeviceCredentialRead.Corrupt
            ) {
                return@storageOperation false
            }
            val activeKey = install.credential?.let(::key)
            val entries = existing.toMutableMap()
            val successorKey = key(successor)
            entries.remove(successorKey)
            entries[successorKey] = prior.asExpired().encodeRecord()
            while (entries.size > MaxRenewalPriorEntries) {
                val victim = entries.keys.firstOrNull { it != activeKey && it != successorKey } ?: break
                entries.remove(victim)
            }
            writeRenewalPriorEntries(entries)
            true
        }

    suspend fun readRenewalPrior(successor: HestiaDeviceCredential): HestiaDeviceCredential? =
        storageOperation(null) {
            val loaded = readRenewalPriorEntries() as? DurableRead.Ok ?: return@storageOperation null
            val entry = loaded.value[key(successor)] ?: return@storageOperation null
            val prior = HestiaDeviceCredential.restore(entry) ?: return@storageOperation null
            prior.takeIf {
                it.origin == successor.origin && it.actor == successor.actor &&
                    it.owner == successor.owner && it.ownerKey == successor.ownerKey &&
                    it.token != successor.token
            }?.asExpired()
        }

    suspend fun clearRenewalPrior(successor: HestiaDeviceCredential? = null) {
        storageOperation(Unit) {
            if (successor == null) {
                disk.remove(renewalPriorFile)
            } else {
                removeRenewalPriorEntry(key(successor))
            }
            Unit
        }
    }

    /** Forgets the saved ended token once [token] has been accepted by hestia. */
    suspend fun confirmAccepted(origin: HestiaOrigin, token: String) {
        storageOperation(Unit) {
            removeRenewalPriorEntry(digest("${origin.address}\n$token"))
            Unit
        }
    }

    private fun readRenewalPriorEntries(): DurableRead<Map<String, JsonObject>> {
        val body = when (val read = readEnvelope(renewalPriorFile)) {
            is DurableRead.Ok -> read.value
            DurableRead.Missing -> return DurableRead.Missing
            DurableRead.Corrupt -> return DurableRead.Corrupt
            DurableRead.Unavailable -> return DurableRead.Unavailable
        }
        val entries = body["entries"] as? JsonObject
        if (entries != null) {
            return DurableRead.Ok(buildMap {
                entries.forEach { (k, v) -> if (v is JsonObject) put(k, v) }
            })
        }
        val successor = body["successor"].stringValue() ?: return DurableRead.Corrupt
        val prior = body["prior"] as? JsonObject ?: return DurableRead.Corrupt
        return DurableRead.Ok(mapOf(successor to prior))
    }

    private fun writeRenewalPriorEntries(entries: Map<String, JsonObject>) {
        if (entries.isEmpty()) {
            disk.remove(renewalPriorFile)
            return
        }
        writeEnvelope(
            renewalPriorFile,
            buildJsonObject {
                put("entries", buildJsonObject { entries.forEach { (k, v) -> put(k, v) } })
            },
        )
    }

    private fun removeRenewalPriorEntry(successorKey: String) {
        val loaded = readRenewalPriorEntries() as? DurableRead.Ok ?: return
        if (successorKey !in loaded.value) return
        writeRenewalPriorEntries(loaded.value - successorKey)
    }

    private fun writeExpiredSlot(credential: HestiaDeviceCredential) {
        val name = digest("${credential.origin.address}\n${credential.ownerKey}\n${credential.tokenId}") + SlotSuffix
        writeRecord(credential.asExpired(), File(expiredSlots, name))
    }

    private fun readActive(): HestiaDeviceCredentialRead {
        val current = checkedInstall()
        val credential = current.credential
        if (credential == null) {
            val unreadable = current.install.read == HestiaDeviceCredentialRead.Unavailable
            coordinator.admission.compareAndSet(
                current.snapshot,
                HestiaDeviceRevocationCoordinator.Admission(
                    current.snapshot.revision,
                    unreadable = unreadable,
                    masked = current.snapshot.held.takeIf { unreadable },
                ),
            )
            return current.install.read
        }
        if (guardsTransport) HestiaDeviceTransportAdmission.remember(this, credential)
        return when (current.gate) {
            QueueGate.Open -> {
                if (credential.expired) {
                    // It isn't in use, but it was read: a mark that failed half way must not leave it unreadable.
                    maskGivenUp(current.snapshot, key(credential))
                } else {
                    admit(current.snapshot, credential, checkNotNull(current.install.generation))
                }
                current.install.read
            }
            QueueGate.Retired -> {
                maskGivenUp(current.snapshot, key(credential))
                HestiaDeviceCredentialRead.Missing
            }
            QueueGate.Unsettled -> {
                maskGivenUp(current.snapshot, key(credential))
                HestiaDeviceCredentialRead.Found(credential.asUnsettled())
            }
            QueueGate.Unknown -> {
                if (credential.revoking) {
                    maskGivenUp(current.snapshot, key(credential))
                } else {
                    maskUnreadable(current.snapshot, key(credential))
                }
                HestiaDeviceCredentialRead.Unavailable
            }
        }
    }

    /** [key] is what is installed, so it also settles an unreadable state whose bearer was not known. */
    private fun maskGivenUp(snapshot: HestiaDeviceRevocationCoordinator.Admission, key: String) {
        val masked = HestiaDeviceRevocationCoordinator.Admission(snapshot.revision + 1)
        if (!coordinator.admission.compareAndSet(snapshot, masked)) coordinator.invalidate(key)
    }

    private fun maskUnreadable(snapshot: HestiaDeviceRevocationCoordinator.Admission, key: String) {
        val masked = HestiaDeviceRevocationCoordinator.Admission(snapshot.revision + 1, unreadable = true, masked = key)
        // If the bearer was given up since the snapshot, that stays.
        if (!coordinator.admission.compareAndSet(snapshot, masked)) coordinator.invalidate(key, unreadable = true)
    }

    private fun admit(
        snapshot: HestiaDeviceRevocationCoordinator.Admission,
        credential: HestiaDeviceCredential,
        generation: String,
    ) = coordinator.admission.compareAndSet(
        snapshot, HestiaDeviceRevocationCoordinator.Admission(snapshot.revision, key(credential), generation),
    )

    /** For the main thread: whether [credential] was installed and not retired when the disk was last read. */
    fun cachedAdmission(
        credential: HestiaDeviceCredential,
        admission: HestiaDeviceRevocationCoordinator.Admission = coordinator.admission.get(),
    ): Boolean = admission.key == key(credential) &&
        (credential.installGeneration == null || admission.generation == credential.installGeneration)

    /** For the main thread: whether the last check on disk could not tell what is installed. */
    fun installUnreadable(): Boolean = coordinator.admission.get().unreadable

    /**
     * Checks the disk again right before a device request.
     * @throws HestiaFailure Forbidden when this bearer may not be used, Network while storage cannot tell.
     */
    suspend fun authorize(origin: HestiaOrigin, token: String): HestiaDeviceRevocationCoordinator.Admission {
        var admission: HestiaDeviceRevocationCoordinator.Admission? = null
        val read = storageOperation(HestiaDeviceCredentialRead.Unavailable) {
            readActive().also { read ->
                val found = (read as? HestiaDeviceCredentialRead.Found)?.credential
                if (found != null && !found.expired && found.origin == origin && found.token == token) {
                    admission = coordinator.admission.get().takeIf {
                        it.key == key(found) && it.generation == found.installGeneration
                    }
                }
            }
        }
        if (read == HestiaDeviceCredentialRead.Unavailable) throw HestiaFailure(HestiaFailureKind.Network)
        return admission ?: throw HestiaFailure(HestiaFailureKind.Forbidden)
    }

    /**
     * Checks the disk right before probing `/api/alarm/presence` with the exact installed, non-revoking
     * expired bearer during auto-renewal. Normal routes continue using [authorize], which rejects expired tokens.
     */
    suspend fun authorizeExpiredProbe(
        origin: HestiaOrigin,
        token: String,
        expectedRevision: Long? = null,
    ): HestiaDeviceRevocationCoordinator.Admission {
        var admission: HestiaDeviceRevocationCoordinator.Admission? = null
        val read = storageOperation(HestiaDeviceCredentialRead.Unavailable) {
            val current = checkedInstall()
            val found = current.credential
            if (found != null && found.expired && !found.revoking && !found.presenceOptedOut &&
                current.gate == QueueGate.Open && found.origin == origin && found.token == token
            ) {
                val snapshot = coordinator.admission.get()
                if (!snapshot.unreadable && (expectedRevision == null || snapshot.revision == expectedRevision)) {
                    admission = snapshot
                }
            }
            current.install.read
        }
        if (read == HestiaDeviceCredentialRead.Unavailable) throw HestiaFailure(HestiaFailureKind.Network)
        return admission ?: throw HestiaFailure(HestiaFailureKind.Forbidden)
    }

    /** The installed record and whether its bearer is still in use, once any interrupted recovery for it has run. */
    private fun checkedInstall(): CheckedInstall {
        fun check(): CheckedInstall {
            val snapshot = coordinator.admission.get()
            val install = readInstall()
            return CheckedInstall(install, install.credential?.let(::gate) ?: QueueGate.Open, snapshot)
        }
        val first = check()
        if (first.gate != QueueGate.Unknown && first.install.read != HestiaDeviceCredentialRead.Corrupt) return first
        reconcileLocked()
        return check()
    }

    /** Only a queue proven to hold nothing for this bearer leaves it in use. */
    private fun gate(credential: HestiaDeviceCredential): QueueGate {
        val key = key(credential)
        if (credential.revoking) {
            return if (recover { merge(key, installedSource(credential)) }) QueueGate.Retired else QueueGate.Unknown
        }
        if (coordinator.handoffs.values.any { key(it.credential) == key }) return QueueGate.Retired
        val names = recover(null) { list(pendingRevocations) }?.map(File::getName) ?: return QueueGate.Unknown
        return when {
            names.any { archivedKey(it) == key } || key + RevocationSuffix in names -> QueueGate.Retired
            // A refusal count or an unleased journal is an interrupted recovery.
            key + RefusalSuffix in names -> QueueGate.Unknown
            key + RetirementSuffix in names && key !in coordinator.replacementLeases -> QueueGate.Unknown
            // Its rotation got no clear answer, unless its end or its revoke is on disk and only the journal is left over.
            key + RotationSuffix in names && key !in coordinator.replacementLeases ->
                if (credential.expired || recover(true) { slotQueuedForRevocation(credential) }) {
                    QueueGate.Unknown
                } else {
                    QueueGate.Unsettled
                }
            else -> QueueGate.Open
        }
    }

    private fun installedSource(credential: HestiaDeviceCredential) =
        HestiaRevocationEntry(credential, installs = setOfNotNull(credential.installGeneration))

    @VisibleForTesting
    suspend fun save(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        if (readInstall().read == HestiaDeviceCredentialRead.Unavailable) return@storageOperation false
        publishInstall(credential)
        true
    }

    private fun readInstall(): Install {
        val reference = readReference()
        when (val completed = disk.read(migration, MigrationComplete.size)) {
            is DurableRead.Ok -> {
                if (!completed.value.contentEquals(MigrationComplete)) return UnreadableInstall
                if (coordinator.syncedInstall == null) disk.verify(migration)
            }
            DurableRead.Missing -> migrateInstall(reference)?.let { return it }
            else -> return UnreadableInstall
        }
        return when (reference) {
            DurableRead.Missing -> {
                sweepInstalls(null)
                Install(null, HestiaDeviceCredentialRead.Missing)
            }
            is DurableRead.Ok -> readInstall(reference.value)
            DurableRead.Corrupt -> Install(null, HestiaDeviceCredentialRead.Corrupt)
            DurableRead.Unavailable -> UnreadableInstall
        }
    }

    private fun readInstall(generation: String): Install {
        val source = record(generation)
        val synced = coordinator.syncedInstall == generation
        if (!synced) disk.verify(activeRef)
        return when (val read = readRecord(source)) {
            is HestiaDeviceCredentialRead.Found -> {
                if (!synced) {
                    disk.verify(source)
                    sweepInstalls(generation)
                    coordinator.syncedInstall = generation
                }
                Install(generation, HestiaDeviceCredentialRead.Found(read.credential.installedAs(generation)))
            }
            HestiaDeviceCredentialRead.Missing -> {
                removeInstall(generation)
                Install(null, HestiaDeviceCredentialRead.Missing)
            }
            HestiaDeviceCredentialRead.Corrupt ->
                Install(generation, read, (disk.read(source, MaxEnvelopeBytes) as? DurableRead.Ok)?.value?.let(::digest))
            HestiaDeviceCredentialRead.Unavailable -> Install(generation, read)
        }
    }

    /**
     * Moves the older single record into an install of its own. The older record goes before the move counts as done, so
     * a later clear cannot bring it back.
     * @return null once the move is done and [reference] decides.
     */
    private fun migrateInstall(reference: DurableRead<String>): Install? {
        if (reference == DurableRead.Corrupt || reference == DurableRead.Unavailable) return UnreadableInstall
        val published = (reference as? DurableRead.Ok)?.let { readRecord(record(it.value)) }
        if (published == HestiaDeviceCredentialRead.Unavailable) return UnreadableInstall
        if (published !is HestiaDeviceCredentialRead.Found) {
            when (val older = readRecord(file)) {
                is HestiaDeviceCredentialRead.Found -> {
                    val generation = publishInstall(older.credential)
                    finishMigration()
                    return readInstall(generation)
                }
                HestiaDeviceCredentialRead.Missing -> Unit
                else -> if (published == null) return Install(null, older) else return UnreadableInstall
            }
        } else {
            disk.verify(record((reference as DurableRead.Ok).value))
            disk.verify(activeRef)
        }
        finishMigration()
        return null
    }

    private fun finishMigration() {
        disk.remove(File(directory, "${file.name}.tmp"))
        disk.remove(file)
        disk.write(migration, MigrationComplete)
    }

    private fun publishInstall(credential: HestiaDeviceCredential): String {
        // Until this is done, and if it fails, either token may be installed and only a read can tell. That is not the
        // same as having given the old one up.
        val snapshot = coordinator.invalidate(unreadable = true)
        coordinator.syncedInstall = null
        val generation = UUID.randomUUID().toString()
        writeRecord(credential, record(generation))
        disk.write(activeRef, generation.encodeToByteArray())
        sweepInstalls(generation)
        if (guardsTransport) HestiaDeviceTransportAdmission.remember(this, credential)
        if (credential.expired || credential.revoking) {
            coordinator.admission.compareAndSet(
                snapshot, HestiaDeviceRevocationCoordinator.Admission(snapshot.revision + 1),
            )
        } else {
            admit(snapshot, credential, generation)
        }
        return generation
    }

    private fun removeInstall(generation: String) {
        when (val current = readReference()) {
            is DurableRead.Ok -> if (current.value == generation) {
                coordinator.invalidate()
                coordinator.syncedInstall = null
                disk.remove(activeRef)
            }
            DurableRead.Missing -> Unit
            else -> throw IOException("Installed reference unavailable")
        }
        disk.remove(record(generation))
    }

    /** Deletes records that no reference names, left by an interrupted install or removal. */
    private fun sweepInstalls(current: String?) {
        list(installed).filter { candidate ->
            val name = candidate.name.removeSuffix(".tmp")
            name.startsWith(RecordPrefix) && isUuid(name.removePrefix(RecordPrefix)) && name != RecordPrefix + current
        }.forEach(disk::remove)
    }

    private fun record(generation: String) = File(installed, RecordPrefix + generation)

    private fun readReference(): DurableRead<String> = when (val reference = disk.read(activeRef, UuidLength)) {
        is DurableRead.Ok -> reference.value.decodeToString().takeIf(::isUuid)?.let { DurableRead.Ok(it) } ?: DurableRead.Corrupt
        DurableRead.Missing -> DurableRead.Missing
        else -> DurableRead.Unavailable
    }

    /** Takes [handoff]'s bearer out of use at once. @return whether its revoke is on disk; a retry passes the same handoff. */
    suspend fun handoff(handoff: HestiaRevocationHandoff): Boolean {
        val key = key(handoff.credential)
        coordinator.invalidate(key)
        return withContext(NonCancellable) {
            storageOperation(false) {
                if (handoff.committed) return@storageOperation true
                coordinator.handoffs[handoff.id] = handoff
                // A check that began before the line above may have admitted it again.
                coordinator.invalidate(key)
                // While its request is on the wire the entry must not change, but it already is on disk.
                if (leased(key)) readQueue(key) is DurableRead.Ok else adopt(handoff)
            }
        }
    }

    @VisibleForTesting
    suspend fun queueRevocation(credential: HestiaDeviceCredential): Boolean = handoff(HestiaRevocationHandoff(credential))

    private fun adopt(handoff: HestiaRevocationHandoff): Boolean {
        val key = key(handoff.credential)
        val install = recover(UnreadableInstall, ::readInstall)
        val owned = install.credential?.takeIf { it.matchesBearer(handoff.credential) }
        val entry = HestiaRevocationEntry(
            credential = handoff.credential,
            terminal = handoff.terminal,
            installs = setOfNotNull(handoff.credential.installGeneration, owned?.installGeneration),
            pairing = setOfNotNull(handoff.pairing),
        )
        if (!merge(key, entry)) return false
        handoff.committed = true
        coordinator.handoffs.remove(handoff.id)
        // Marked as well, so that losing the queue can neither revive the token nor forget it.
        if (owned != null && !owned.revoking) {
            recover { writeRecord(owned.asRevoking(), record(checkNotNull(owned.installGeneration))); true }
        }
        return true
    }

    /**
     * Journals the bearer before its replacement is requested, and keeps recovery away from the journal until
     * [releaseRetirement]. After a crash in between, the next pass compares the journal with what is installed.
     */
    suspend fun leaseRetirement(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val key = key(credential)
        if (!coordinator.replacementLeases.add(key)) return@storageOperation false
        val journalled = recover { writeRecord(credential, queueFile(key, RetirementSuffix)); true }
        if (!journalled) coordinator.replacementLeases.remove(key)
        journalled
    }

    suspend fun releaseRetirement(credential: HestiaDeviceCredential) = storageOperation(Unit) {
        coordinator.replacementLeases.remove(key(credential))
        Unit
    }

    /**
     * Journals an in-place `prior_token` rotation before the request leaves this phone. Hestia overwrites the old bearer
     * in its slot as soon as it commits. So until [finishRotation] says how it went, also after a crash, the journal
     * marks the old bearer as unsettled. One that already is keeps its journal, and stays out of use meanwhile.
     */
    suspend fun beginRotation(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val current = checkedInstall()
        if (current.credential?.matchesBearer(credential) != true ||
            !Files.isWritable(directory.toPath()) || encryptionCipher().iv.size != IvBytes
        ) {
            return@storageOperation false
        }
        val key = key(credential)
        val journal = queueFile(key, RotationSuffix)
        when (current.gate) {
            // A caller that still takes it for usable has missed how the earlier request ended.
            QueueGate.Unsettled -> credential.unsettled && recover { disk.verify(journal); true }
            QueueGate.Open -> {
                if (!coordinator.replacementLeases.add(key)) return@storageOperation false
                val journalled = recover { writeRecord(credential, journal); true }
                if (!journalled) {
                    // Nothing is sent, so a journal whose write only could not be confirmed must not stay.
                    recover { disk.remove(journal); true }
                    coordinator.replacementLeases.remove(key)
                }
                journalled
            }
            QueueGate.Retired, QueueGate.Unknown -> false
        }
    }

    /** @return whether the outcome is on disk. If not, [credential] is unsettled, whatever hestia said. */
    suspend fun finishRotation(credential: HestiaDeviceCredential, end: HestiaRotationEnd): Boolean =
        storageOperation(false) {
            val key = key(credential)
            coordinator.replacementLeases.remove(key)
            // A refusal says nothing about an earlier request that got no answer, so that one's journal stays.
            if (end == HestiaRotationEnd.Unchanged &&
                (credential.unsettled || recover { disk.remove(queueFile(key, RotationSuffix)); true })
            ) {
                return@storageOperation true
            }
            coordinator.invalidate(key)
            when (end) {
                HestiaRotationEnd.Unchanged -> false
                HestiaRotationEnd.Unanswered -> true
                HestiaRotationEnd.Ended -> {
                    val active = readInstall().credential
                    if (active?.matchesBearer(credential) == true && !active.expired && !slotQueuedForRevocation(active)) {
                        writeExpiredSlot(active)
                        publishInstall(active.asExpired())
                    }
                    settleRotation(key, readInstall())
                }
            }
        }

    @VisibleForTesting
    suspend fun readRevocations(): HestiaDeviceRevocations {
        val pass = storageOperation(HestiaRevocationPass(retry = true)) { reconcileLocked() }
        return HestiaDeviceRevocations(pass.entries.values.map { it.credential }, !pass.retry)
    }

    /** The person is back in the app: every exhausted revoke gets one new budget. */
    suspend fun requestForegroundReset() {
        storageOperation(Unit) {
            reconcileLocked().entries.forEach { (key, entry) ->
                if (entry.terminal == null && !entry.sendable) coordinator.foregroundResets[key] = entry.generation
            }
        }
        reconcileRevocations()
    }

    private fun leased(key: String) = coordinator.sendLease?.key == key || key in coordinator.outcomes

    /** Charges one request and claims the send. @return null when nothing may be sent, also if the charge may not be on disk. */
    suspend fun reserveRevocation(key: String): HestiaRevocationReservation? = storageOperation(null) {
        if (coordinator.sendLease != null || leased(key) || key in coordinator.replacementLeases) return@storageOperation null
        val entry = reconcileLocked().entries[key]?.takeIf { it.sendable } ?: return@storageOperation null
        if (coordinator.handoffs.values.any { key(it.credential) == key } ||
            disk.exists(queueFile(key, RetirementSuffix)) != DurableRead.Missing ||
            disk.exists(queueFile(key, RotationSuffix)) != DurableRead.Missing ||
            disk.exists(queueFile(key, RefusalSuffix)) != DurableRead.Missing
        ) {
            return@storageOperation null
        }
        val charged = entry.copy(charged = entry.charged + 1, reservation = UUID.randomUUID())
        writeQueue(key, charged)
        val reservation = HestiaRevocationReservation(key, charged)
        val stored = (readQueue(key) as? DurableRead.Ok)?.value
        if (stored == null || !reservation.matches(stored)) return@storageOperation null
        reservation.also { coordinator.sendLease = it }
    }

    suspend fun completeRevocation(reservation: HestiaRevocationReservation, outcome: HestiaRevocationOutcome) =
        storageOperation(Unit) {
            if (coordinator.sendLease != reservation) return@storageOperation
            coordinator.outcomes[reservation.key] = reservation to outcome
            coordinator.sendLease = null
            settleOutcome(reservation.key)
            Unit
        }

    /** Stores a reply against the reservation it answers. Until that is on disk, the key is neither sent nor reset. */
    private fun settleOutcome(key: String): Boolean {
        val (reservation, outcome) = coordinator.outcomes[key] ?: return true
        fun HestiaRevocationEntry.settled() = when (outcome) {
            is HestiaRevocationOutcome.Terminal -> copy(terminal = outcome.value, reservation = null)
            HestiaRevocationOutcome.Refund -> copy(charged = charged - 1, reservation = null)
            HestiaRevocationOutcome.Charged -> copy(reservation = null)
        }
        val current = when (val read = readQueue(key)) {
            is DurableRead.Ok -> read.value
            // This process still knows the entry exactly.
            DurableRead.Missing -> reservation.entry
            DurableRead.Corrupt -> if (quarantine(key, RevocationSuffix)) reservation.entry else return false
            DurableRead.Unavailable -> return false
        }
        // Otherwise an earlier try already stored it, or the entry is no longer the one this reply answers.
        if (reservation.matches(current)) writeQueue(key, current.settled()) else disk.verify(queueFile(key))
        coordinator.outcomes.remove(key)
        return true
    }

    /** Settles everything local: unfinished moves, owed cleanup and lost replies. Sends nothing. */
    suspend fun reconcileRevocations(): HestiaRevocationPass {
        val pass = storageOperation(HestiaRevocationPass(retry = true)) { reconcileLocked() }
        if (pass.pairingReady.isEmpty()) return pass
        // Outside the lock: a pairing in progress holds its marker, and is not waited for.
        var kept = false
        for (key in pass.pairingReady) {
            val entry = pass.entries.getValue(key)
            val cleared = entry.pairing.all { link ->
                attemptStore.clearIfIdle(entry.credential.origin, link.actor, link.marker) in SettledMarkers
            }
            if (cleared) storageOperation(Unit) { removeFinished(key, entry) } else kept = true
        }
        val final = storageOperation(HestiaRevocationPass(retry = true)) { reconcileLocked() }
        return final.copy(retry = final.retry || kept)
    }

    /** Removes a finished entry unless something arrived for it meanwhile. */
    private fun removeFinished(key: String, entry: HestiaRevocationEntry) {
        val stored = (readQueue(key) as? DurableRead.Ok)?.value ?: return
        // Every read decodes a credential object of its own; the key already says that it is the same bearer.
        val unchanged = stored.copy(credential = entry.credential) == entry
        if (unchanged && !leased(key) && sourcesGone(key)) disk.remove(queueFile(key))
    }

    private fun sourcesGone(key: String): Boolean = coordinator.handoffs.values.none { key(it.credential) == key } &&
        disk.exists(queueFile(key, RetirementSuffix)) == DurableRead.Missing &&
        disk.exists(queueFile(key, RotationSuffix)) == DurableRead.Missing

    /** One pass over the queue and its sources. Each key stands alone, so one that fails never holds back another. */
    private fun reconcileLocked(): HestiaRevocationPass {
        var retry = false
        var waiting = coordinator.sendLease != null || coordinator.replacementLeases.isNotEmpty()
        fun attempt(step: () -> Boolean): Boolean = recover(step).also { if (!it) retry = true }

        for (key in coordinator.outcomes.keys.toList()) attempt { settleOutcome(key) }
        for (handoff in coordinator.handoffs.values.toList()) {
            if (leased(key(handoff.credential))) waiting = true else attempt { adopt(handoff) }
        }
        val files = recover(null) { list(pendingRevocations) }
        if (files == null) {
            coordinator.invalidate(unreadable = true)
            return HestiaRevocationPass(retry = true, waiting = waiting)
        }
        val install = recover(UnreadableInstall, ::readInstall)
        if (install.read == HestiaDeviceCredentialRead.Unavailable) retry = true

        val entries = linkedMapOf<String, HestiaRevocationEntry>()
        val pairingReady = mutableSetOf<String>()
        val keys = files.mapNotNull { queueKey(it.name) } + listOfNotNull(install.credential?.let(::key))
        for (key in keys.distinct()) {
            var queue = readQueue(key)
            if (leased(key) || key in coordinator.replacementLeases) {
                if (queue is DurableRead.Ok) entries[key] = queue.value
                waiting = true
                continue
            }
            if (queue == DurableRead.Corrupt) {
                coordinator.invalidate(key)
                if (!attempt { quarantine(key, RevocationSuffix) }) continue
            } else if (queue == DurableRead.Unavailable) {
                // An entry that is there was given up, whatever it says.
                coordinator.invalidate(key, unreadable = files.none { it.name == key + RevocationSuffix })
                retry = true
                continue
            }
            if (!attempt { importInstalled(key, install) } ||
                !attempt { settleJournal(key, install) } ||
                !attempt { settleRotation(key, install) }
            ) {
                continue
            }
            queue = readQueue(key)
            if (queue !is DurableRead.Ok) {
                // A refusal count outlives its entry only when an earlier removal was interrupted.
                if (install.read != HestiaDeviceCredentialRead.Unavailable && sourcesGone(key)) {
                    attempt { disk.remove(queueFile(key, RefusalSuffix)); true }
                }
                continue
            }
            var entry = queue.value
            if (!attempt { entry = importCount(key, entry); disk.verify(queueFile(key)); true }) continue
            entries[key] = entry
            val cleaned = attempt { entry = discardCorruptInstalls(key, entry); cleanUp(entry) }
            entries[key] = entry
            if (entry.terminal != null) {
                coordinator.foregroundResets.remove(key)
                if (!cleaned) continue
                if (!sourcesGone(key)) {
                    retry = true
                } else if (entry.terminal == HestiaDeviceRevocation.Expired || entry.pairing.isEmpty()) {
                    if (attempt { disk.remove(queueFile(key)); true }) entries.remove(key)
                } else {
                    pairingReady += key
                }
            } else if (entry.sendable) {
                coordinator.foregroundResets.remove(key)
            } else if (coordinator.foregroundResets[key] == entry.generation) {
                val reset = entry.copy(charged = 0, reservation = null)
                if (attempt { writeQueue(key, reset); true }) {
                    entries[key] = reset
                    coordinator.foregroundResets.remove(key)
                }
            }
        }
        val left = recover(null) { list(pendingRevocations) }
        val quarantined = left.orEmpty().any { it.name.endsWith(CorruptSuffix) }
        return HestiaRevocationPass(entries, retry || left == null, quarantined, waiting, pairingReady)
    }

    /** An installed token already given up is itself a source: one marked so, or one whose queue entry was set aside. */
    private fun importInstalled(key: String, install: Install): Boolean {
        val credential = install.credential?.takeIf { key(it) == key } ?: return true
        if (!credential.revoking && !isArchived(key)) return true
        coordinator.invalidate(key)
        return merge(key, installedSource(credential))
    }

    /** Settles the journal of a replacement that an earlier process, or a failure, left unfinished. */
    private fun settleJournal(key: String, install: Install): Boolean {
        val journal = queueFile(key, RetirementSuffix)
        val old = when (val read = readJournal(key)) {
            is HestiaDeviceCredentialRead.Found -> read.credential
            HestiaDeviceCredentialRead.Missing -> return true
            HestiaDeviceCredentialRead.Corrupt -> return quarantine(key, RetirementSuffix)
            HestiaDeviceCredentialRead.Unavailable -> return false
        }
        val active = install.credential
        if (readQueue(key) == DurableRead.Missing && !isArchived(key)) {
            // The replacement never happened, or took over the same slot at hestia.
            val inUse = active != null && (active.matchesBearer(old) || active.sameSlot(old) && !active.expired)
            if (inUse) {
                disk.remove(journal)
                return true
            }
            if (active == null && install.read != HestiaDeviceCredentialRead.Missing) return false
        }
        if (!merge(key, HestiaRevocationEntry(old))) return false
        disk.remove(journal)
        return true
    }

    /**
     * Removes the journal of a rotation once it no longer says anything about the installed bearer. The journal of an
     * installed bearer that is still in question stays: only hestia's answer or its revoke settles that.
     */
    private fun settleRotation(key: String, install: Install): Boolean {
        val journal = queueFile(key, RotationSuffix)
        val active = install.credential
        val old = when (val read = readJournal(key, RotationSuffix)) {
            is HestiaDeviceCredentialRead.Found -> read.credential
            HestiaDeviceCredentialRead.Missing -> return true
            HestiaDeviceCredentialRead.Corrupt -> when {
                install.read == HestiaDeviceCredentialRead.Unavailable -> return false
                // The file's name still tells which bearer it is about.
                active != null && key(active) == key -> active
                else -> return quarantine(key, RotationSuffix)
            }
            HestiaDeviceCredentialRead.Unavailable -> return false
        }
        if (install.read == HestiaDeviceCredentialRead.Unavailable || install.read == HestiaDeviceCredentialRead.Corrupt) return false
        val slotRevoking = slotQueuedForRevocation(old)
        if (active != null && active.matchesBearer(old)) {
            when {
                // Hestia had replaced it with a bearer that this phone could not keep.
                slotRevoking -> removeInstall(checkNotNull(install.generation))
                !active.expired -> return true
            }
        } else if (!slotRevoking && (active == null || !active.sameSlot(old) || active.expired)) {
            writeExpiredSlot(old)
        }
        disk.remove(journal)
        return true
    }

    private fun slotQueuedForRevocation(target: HestiaDeviceCredential): Boolean =
        coordinator.handoffs.values.any { it.credential.sameSlot(target) } ||
            list(pendingRevocations).any { file ->
                file.name.endsWith(RevocationSuffix) &&
                    (readQueue(file.name.removeSuffix(RevocationSuffix)) as? DurableRead.Ok)
                        ?.value?.credential?.sameSlot(target) == true
            }

    /** Moves the refusal count that 2.2 kept beside an entry into it. */
    private fun importCount(key: String, entry: HestiaRevocationEntry): HestiaRevocationEntry {
        val count = refusalCount(key) ?: return entry
        val counted = entry.copy(charged = maxOf(entry.charged, count))
        writeQueue(key, counted)
        disk.remove(queueFile(key, RefusalSuffix))
        return counted
    }

    /**
     * An unreadable record of this entry's own install frees the slot for the next account at once. Its identity and
     * bytes are noted first, so after a crash only that record goes, never a later account's.
     */
    private fun discardCorruptInstalls(key: String, original: HestiaRevocationEntry): HestiaRevocationEntry {
        if (original.installs.isEmpty()) return original
        val current = readInstall()
        if (current.read == HestiaDeviceCredentialRead.Unavailable) {
            if (original.corruptTargets.isEmpty()) return original
            throw IOException("Installed credential unavailable")
        }
        var entry = original
        if (current.read == HestiaDeviceCredentialRead.Corrupt && current.generation in entry.installs) {
            val target = CorruptInstalledTarget(
                checkNotNull(current.generation), current.corruptDigest ?: throw IOException("Corrupt record unavailable"),
            )
            if (entry.corruptTargets != setOf(target)) {
                entry = entry.copy(corruptTargets = setOf(target))
                writeQueue(key, entry)
            }
            if (readInstall().corruptDigest != target.digest) throw IOException("Corrupt record changed")
            removeInstall(target.generation)
        }
        if (entry.corruptTargets.isEmpty()) return entry
        // Gone, or another install took its place.
        val active = when (val reference = readReference()) {
            is DurableRead.Ok -> reference.value
            DurableRead.Missing -> null
            else -> throw IOException("Installed reference unavailable")
        }
        entry.corruptTargets.map { it.generation }.filter { it != active }.forEach { disk.remove(record(it)) }
        return entry.copy(corruptTargets = emptySet()).also { writeQueue(key, it) }
    }

    /** What a finished or exhausted revoke owes locally. */
    private fun cleanUp(entry: HestiaRevocationEntry): Boolean {
        if (entry.sendable) return true
        if (entry.terminal == HestiaDeviceRevocation.Expired) writeExpiredSlot(entry.credential)
        val current = readInstall()
        if (current.credential?.matchesBearer(entry.credential) == true) removeInstall(checkNotNull(current.generation))
        removeRenewalPriorEntry(key(entry.credential))
        return current.read != HestiaDeviceCredentialRead.Unavailable
    }

    /** Adds [source] to the key's entry. It never lowers the count, reopens a finished entry or drops owed cleanup. */
    private fun merge(key: String, source: HestiaRevocationEntry): Boolean {
        val existing = when (val read = readQueue(key)) {
            is DurableRead.Ok -> read.value
            DurableRead.Missing -> null
            DurableRead.Corrupt -> if (quarantine(key, RevocationSuffix)) null else return false
            DurableRead.Unavailable -> return false
        }
        val count = refusalCount(key) ?: 0
        // What the entry set aside had cost is unknown, so it counts as spent.
        val base = existing ?: source.copy(charged = if (isArchived(key)) HestiaRevocationBudget else count)
        val terminal = base.terminal ?: source.terminal
        val next = base.copy(
            charged = maxOf(base.charged, count),
            reservation = base.reservation.takeIf { terminal == null },
            terminal = terminal,
            installs = base.installs + source.installs,
            corruptTargets = base.corruptTargets + source.corruptTargets,
            pairing = base.pairing + source.pairing,
        )
        if (existing == next) disk.verify(queueFile(key)) else writeQueue(key, next)
        return true
    }

    private fun refusalCount(key: String): Int? =
        when (val read = disk.read(queueFile(key, RefusalSuffix), HestiaRevocationBudget)) {
            DurableRead.Missing -> null
            is DurableRead.Ok -> if (read.value.any { it !in RefusalMarks }) {
                HestiaRevocationBudget
            } else {
                read.value.size.coerceAtMost(HestiaRevocationBudget)
            }
            else -> throw IOException("Refusal count unavailable")
        }

    /** Sets an entry or journal proven unreadable aside under a name of its own, with its bytes as they were. */
    private fun quarantine(key: String, suffix: String): Boolean {
        val source = queueFile(key, suffix)
        fun bytes() = (disk.read(source, MaxEnvelopeBytes) as? DurableRead.Ok)?.value
        val before = bytes() ?: return false
        val corrupt = if (suffix == RevocationSuffix) {
            readQueue(key) == DurableRead.Corrupt
        } else {
            readJournal(key, suffix) == HestiaDeviceCredentialRead.Corrupt
        }
        if (!corrupt || !before.contentEquals(bytes())) return false
        val kind = when (suffix) {
            RevocationSuffix -> QueueArchive
            RotationSuffix -> RotationArchive
            else -> JournalArchive
        }
        disk.moveAside(source, File(pendingRevocations, "$key.${UUID.randomUUID()}$kind"))
        return true
    }

    private fun isArchived(key: String) = list(pendingRevocations).any { archivedKey(it.name) == key }

    /** The key of an entry set aside, which still keeps its bearer out of use. A journal's archive says nothing. */
    private fun archivedKey(name: String): String? = when {
        name.endsWith(QueueArchive) -> name.substringBefore('.')
        name.endsWith(JournalArchive) || name.endsWith(RotationArchive) -> null
        // The single name up to 2.2.
        name.endsWith(CorruptSuffix) -> name.removeSuffix(CorruptSuffix).removeSuffix(RevocationSuffix)
        else -> null
    }

    private fun queueKey(name: String): String? =
        listOf(RevocationSuffix, RetirementSuffix, RotationSuffix, RefusalSuffix)
            .firstOrNull(name::endsWith)?.let(name::removeSuffix)

    private fun queueFile(key: String, suffix: String = RevocationSuffix): File = File(pendingRevocations, key + suffix)
    private fun key(credential: HestiaDeviceCredential): String = digest("${credential.origin.address}\n${credential.token}")
    private fun digest(value: String): String = digest(value.encodeToByteArray())
    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun list(dir: File): List<File> = when (val listed = disk.list(dir)) {
        is DurableRead.Ok -> listed.value
        DurableRead.Missing -> emptyList()
        else -> throw IOException("Directory unavailable")
    }

    private fun isUuid(value: String): Boolean =
        value.length == UuidLength && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private fun writeQueue(key: String, entry: HestiaRevocationEntry) = writeEnvelope(queueFile(key), buildJsonObject {
        put("credential", entry.credential.encodeRecord())
        put("generation", entry.generation.toString())
        put("charged", entry.charged)
        entry.reservation?.let { put("reservation", it.toString()) }
        entry.terminal?.let { put("terminal", it.name) }
        put("installs", JsonArray(entry.installs.map(::JsonPrimitive)))
        put("corrupt_targets", JsonArray(entry.corruptTargets.map { target ->
            buildJsonObject {
                put("generation", target.generation)
                put("digest", target.digest)
            }
        }))
        put("pairing", JsonArray(entry.pairing.map { link ->
            buildJsonObject {
                put("actor", link.actor)
                put("id", link.marker.id.toString())
                link.marker.verifiedSlot?.let { put("slot", it) }
            }
        }))
    })

    private fun readQueue(key: String): DurableRead<HestiaRevocationEntry> = when (val read = readEnvelope(queueFile(key))) {
        is DurableRead.Ok -> {
            val entry = decodeQueue(read.value, key)
            if (entry != null) DurableRead.Ok(entry) else DurableRead.Corrupt
        }
        DurableRead.Missing -> DurableRead.Missing
        DurableRead.Corrupt -> DurableRead.Corrupt
        DurableRead.Unavailable -> DurableRead.Unavailable
    }

    private fun decodeQueue(body: JsonObject, key: String): HestiaRevocationEntry? {
        // Up to 2.2 an entry was only the credential. Its generation is derived until the entry is written again.
        if ("credential" !in body) {
            val old = HestiaDeviceCredential.restore(body)?.takeIf { key(it) == key } ?: return null
            return HestiaRevocationEntry(old, UUID.nameUUIDFromBytes(key.encodeToByteArray()))
        }
        val credential = (body["credential"] as? JsonObject)?.let(HestiaDeviceCredential::restore)
            ?.takeIf { key(it) == key } ?: return null
        val generation = uuid(body["generation"]) ?: return null
        val charged = (body["charged"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)
            ?.content?.toIntOrNull()?.takeIf { it in 0..HestiaRevocationBudget } ?: return null
        val reservation = if ("reservation" in body) uuid(body["reservation"]) ?: return null else null
        val terminal = if ("terminal" in body) {
            HestiaDeviceRevocation.entries.firstOrNull { it.name == body["terminal"].stringValue() } ?: return null
        } else {
            null
        }
        if (reservation != null && (charged == 0 || terminal != null)) return null
        val installs = (body["installs"] as? JsonArray)?.map {
            it.stringValue()?.takeIf(::isUuid) ?: return null
        }?.toSet() ?: return null
        val targets = (body["corrupt_targets"] as? JsonArray)?.map {
            val target = it as? JsonObject ?: return null
            CorruptInstalledTarget(
                target["generation"].stringValue()?.takeIf(::isUuid) ?: return null,
                target["digest"].stringValue()?.takeIf(DigestPattern::matches) ?: return null,
            )
        }?.toSet() ?: return null
        val links = (body["pairing"] as? JsonArray)?.map {
            val link = it as? JsonObject ?: return null
            val actor = link["actor"].stringValue()?.takeIf { it == credential.actor } ?: return null
            val id = uuid(link["id"]) ?: return null
            val slot = if ("slot" in link) link["slot"].stringValue()?.takeIf(DigestPattern::matches) ?: return null else null
            LinkedPairingAttempt(actor, HestiaPairingAttempt(id, slot))
        }?.toSet() ?: return null
        return HestiaRevocationEntry(credential, generation, charged, reservation, terminal, installs, targets, links)
    }

    private fun uuid(value: JsonElement?): UUID? = value.stringValue()?.takeIf(::isUuid)?.let(UUID::fromString)

    private fun readRecord(path: File): HestiaDeviceCredentialRead = when (val read = readEnvelope(path)) {
        is DurableRead.Ok -> HestiaDeviceCredential.restore(read.value)?.let(HestiaDeviceCredentialRead::Found)
            ?: HestiaDeviceCredentialRead.Corrupt
        DurableRead.Missing -> HestiaDeviceCredentialRead.Missing
        DurableRead.Corrupt -> HestiaDeviceCredentialRead.Corrupt
        DurableRead.Unavailable -> HestiaDeviceCredentialRead.Unavailable
    }

    /** A journal is only valid under the name of the bearer it holds. */
    private fun readJournal(key: String, suffix: String = RetirementSuffix): HestiaDeviceCredentialRead {
        val read = readRecord(queueFile(key, suffix))
        val named = (read as? HestiaDeviceCredentialRead.Found)?.let { key(it.credential) == key } ?: true
        return if (named) read else HestiaDeviceCredentialRead.Corrupt
    }

    private fun writeRecord(credential: HestiaDeviceCredential, destination: File) =
        writeEnvelope(destination, credential.encodeRecord())

    private fun writeEnvelope(destination: File, value: JsonObject) {
        val cipher = encryptionCipher()
        val plain = value.toString().encodeToByteArray()
        try {
            if (cipher.iv.size != IvBytes || plain.size > MaxEnvelopeBytes - IvBytes - TagBytes - 1) {
                throw IOException("Credential envelope too large")
            }
            disk.write(destination, byteArrayOf(FormatVersion) + cipher.iv + cipher.doFinal(plain))
        } finally {
            plain.fill(0)
        }
    }

    private fun encryptionCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        updateAAD(AssociatedData)
    }

    private fun readEnvelope(source: File): DurableRead<JsonObject> {
        val input = disk.read(source, MaxEnvelopeBytes)
        val bytes = when (input) {
            is DurableRead.Ok -> input.value
            DurableRead.Missing -> return DurableRead.Missing
            else -> return DurableRead.Unavailable
        }
        return recover(DurableRead.Unavailable) {
            val version = bytes.firstOrNull()
            val key = (if (version == UnlockedOnlyFormatVersion) keys.unlockedOnly() else keys.current())
                ?: return@recover DurableRead.Unavailable
            if (bytes.size !in (IvBytes + TagBytes + 1)..MaxEnvelopeBytes || version !in ReadableVersions) {
                return@recover DurableRead.Corrupt
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBytes * 8, bytes, 1, IvBytes))
                updateAAD(AssociatedData)
            }
            val plain = try {
                cipher.doFinal(bytes, IvBytes + 1, bytes.size - IvBytes - 1)
            } catch (_: AEADBadTagException) {
                return@recover DurableRead.Corrupt
            }
            val value = try {
                Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            } catch (_: SerializationException) {
                null
            } catch (_: CharacterCodingException) {
                null
            } finally {
                plain.fill(0)
            } ?: return@recover DurableRead.Corrupt
            // It stays readable under the older key, while unlocked, until a later read can move it.
            if (version == UnlockedOnlyFormatVersion) recover { writeEnvelope(source, value); true }
            DurableRead.Ok(value)
        }
    }

    private fun recover(block: () -> Boolean): Boolean = recover(false, block)

    private fun <T> recover(fallback: T, block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        fallback
    } catch (_: GeneralSecurityException) {
        fallback
    } catch (_: ProviderException) {
        fallback
    } catch (_: SecurityException) {
        fallback
    }

    private suspend fun <T> storageOperation(unavailable: T, operation: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(coordinator.lock) { recover(unavailable, operation) }
    }

    private companion object {
        const val UnlockedOnlyFormatVersion: Byte = 1
        const val FormatVersion: Byte = 2
        val ReadableVersions = setOf(UnlockedOnlyFormatVersion, FormatVersion)
        const val IvBytes = 12
        const val TagBytes = 16
        const val MaxEnvelopeBytes = 16 * 1024
        const val RevocationSuffix = ".revoke"
        const val RefusalSuffix = ".refused"
        const val RetirementSuffix = ".retire"
        const val RotationSuffix = ".rotate"
        const val SlotSuffix = ".slot"
        const val MaxRenewalPriorEntries = 4
        const val CorruptSuffix = ".corrupt"
        const val QueueArchive = ".queue.corrupt"
        const val JournalArchive = ".retire.corrupt"
        const val RotationArchive = ".rotate.corrupt"
        const val RecordPrefix = "record-"
        const val UuidLength = 36
        /** One byte for each refusal: confirmed, or reserved by an attempt that never settled. */
        val RefusalMarks = setOf<Byte>(0, 1)
        val SettledMarkers = setOf(HestiaPairingAttemptClear.Cleared, HestiaPairingAttemptClear.NotCurrent)
        val UnreadableInstall = Install(null, HestiaDeviceCredentialRead.Unavailable)
        val AssociatedData = "Vesta Hestia device credential v1".encodeToByteArray()
        val MigrationComplete = "complete".encodeToByteArray()
        val DigestPattern = Regex("[0-9a-f]{64}")
    }
}

private fun HestiaDeviceCredential.sameSlot(other: HestiaDeviceCredential): Boolean =
    origin == other.origin && ownerKey == other.ownerKey && tokenId == other.tokenId

internal interface HestiaDeviceCredentialKeys {
    fun current(): SecretKey?
    fun getOrCreate(): SecretKey

    /** The key of records written up to 2.1.0, usable only while the device is unlocked. It is never created. */
    fun unlockedOnly(): SecretKey? = null
}

/**
 * A geofence can wake a stopped app while the phone is locked in a pocket, and the away alarm then needs the device
 * token. So this key works on a locked phone. The files stay in credential-encrypted storage, which is closed until
 * the first unlock after a boot, and the key can't leave the device.
 */
private object AndroidHestiaDeviceCredentialKeys : HestiaDeviceCredentialKeys {
    private const val Provider = "AndroidKeyStore"
    private const val UnlockedOnlyAlias = "vesta.hestia.device-credential.v1"
    private const val Alias = "vesta.hestia.device-credential.v2"

    override fun current(): SecretKey? = find(Alias)

    override fun unlockedOnly(): SecretKey? = find(UnlockedOnlyAlias)

    private fun find(alias: String): SecretKey? {
        val store = KeyStore.getInstance(Provider).apply { load(null) }
        val key = store.getKey(alias, null) ?: return null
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
                    .build(),
            )
        }
        .generateKey()
}

private fun JsonElement?.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun HestiaDeviceCredential.matchesBearer(other: HestiaDeviceCredential): Boolean =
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
    if (expired && !unsettled) put("expired", true)
    if (expired && !unsettled && presenceOptedOut) put("presence_opted_out", true)
    if (revoking) put("revoking", true)
}

private val HestiaBearerPattern = Regex("[A-Za-z0-9._~+/-]+=*")

internal fun String.isHestiaBearerValue(): Boolean = length <= 2_048 && HestiaBearerPattern.matches(this)
