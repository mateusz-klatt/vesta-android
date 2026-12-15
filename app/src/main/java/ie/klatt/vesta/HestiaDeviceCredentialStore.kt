package ie.klatt.vesta

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.ProviderException
import java.util.UUID
import java.time.Instant
import java.time.format.DateTimeParseException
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
    /** Set only after the server explicitly rejects this bearer as expired. */
    val expired: Boolean,
    /** Set once this installed bearer is queued for revocation; it is no longer used. */
    val revoking: Boolean,
    val installGeneration: String? = null,
) {
    /** An expired bearer has nothing left to revoke. */
    fun asExpired(): HestiaDeviceCredential = marked(expired = true, revoking = false)

    fun asRevoking(): HestiaDeviceCredential = marked(expired, revoking = true)

    private fun marked(expired: Boolean, revoking: Boolean) = HestiaDeviceCredential(
        origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token, expired, revoking, installGeneration,
    )

    fun installedAs(generation: String) = HestiaDeviceCredential(
        origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token, expired, revoking, generation,
    )

    companion object {
        private const val BudgetView = "budget.view"
        private val OwnerKeyPattern = Regex("[A-Za-z0-9_-]{43}")

        fun fromExchange(session: HestiaSession, reply: JsonObject): HestiaDeviceCredential? =
            decode(session.origin, reply, expired = false)?.takeIf { it.actor == session.user && it.token != session.bearerToken }

        internal fun restore(record: JsonObject): HestiaDeviceCredential? {
            val origin = record["origin"].stringValue()?.let(HestiaOrigin::parse) ?: return null
            return decode(
                origin,
                record,
                expired = record["expired"] == JsonPrimitive(true),
                revoking = record["revoking"] == JsonPrimitive(true),
            )
        }

        private fun decode(
            origin: HestiaOrigin,
            body: JsonObject,
            expired: Boolean,
            revoking: Boolean = false,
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
            return HestiaDeviceCredential(origin, actor, owner, ownerKey, scope, tokenId, expiresAt, issuedPermissions, token, expired, revoking)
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

/** Held from a replacement's journal entry until it settles, so start-up recovery leaves that entry alone. */
internal val HestiaDeviceReplacementLock = kotlinx.coroutines.sync.Mutex()

internal open class HestiaDeviceCredentialStore(
    private val directory: File,
    private val keys: HestiaDeviceCredentialKeys,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, AndroidHestiaDeviceCredentialKeys) {
        enforceTransportAdmission = true
    }

    private var enforceTransportAdmission = false

    private val file = File(directory, "hestia-device-credential.v1")
    private val installed = File(directory, "hestia-device-installed.v2")
    private val activeRef = File(installed, "active-ref")
    private val migration = File(installed, "migration-complete")
    private val pendingRevocations = File(directory, "hestia-device-revocations.v1")
    private val expiredSlots = File(directory, "hestia-device-expired-slots.v1")
    private val attemptStore = FileHestiaDevicePairingAttemptStore(directory)
    internal val coordinator = synchronized(Coordinators) {
        Coordinators.getOrPut(directory.absoluteFile.normalize()) { HestiaDeviceRevocationCoordinator() }
    }

    private data class Install(
        val generation: String?,
        val read: HestiaDeviceCredentialRead,
        val corruptDigest: String? = null,
    )

    open suspend fun read(origin: HestiaOrigin, actor: String): HestiaDeviceCredentialRead =
        storageOperation(HestiaDeviceCredentialRead.Unavailable) {
            val result = readActive()
            if (result is HestiaDeviceCredentialRead.Found &&
                (result.credential.origin != origin || result.credential.actor != actor)
            ) HestiaDeviceCredentialRead.Missing else result
        }

    open suspend fun readInstalled(): HestiaDeviceCredentialRead =
        storageOperation(HestiaDeviceCredentialRead.Unavailable) { readActive() }

    suspend fun readExpiredSlots(): List<HestiaDeviceCredential> = storageOperation(emptyList()) {
        list(expiredSlots).filter { it.name.endsWith(SlotSuffix) }
            .mapNotNull { (readRecord(it) as? HestiaDeviceCredentialRead.Found)?.credential }
    }

    suspend fun discardCorrupt(): Boolean = storageOperation(false) {
        readInstall().read == HestiaDeviceCredentialRead.Missing
    }

    suspend fun clearIfCurrent(expected: HestiaDeviceCredential): HestiaDeviceCredentialRemoval =
        storageOperation(HestiaDeviceCredentialRemoval.Unavailable) {
            val current = readInstall()
            when (val stored = current.read) {
                HestiaDeviceCredentialRead.Missing -> HestiaDeviceCredentialRemoval.Missing
                HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                    HestiaDeviceCredentialRemoval.Unavailable
                is HestiaDeviceCredentialRead.Found -> if (!stored.credential.matchesBearer(expected) ||
                    (expected.installGeneration != null && expected.installGeneration != current.generation)
                ) {
                    HestiaDeviceCredentialRemoval.DifferentCredential
                } else if (coordinator.sendLease?.key == key(expected)) {
                    HestiaDeviceCredentialRemoval.Unavailable
                } else {
                    removeInstall(checkNotNull(current.generation))
                    HestiaDeviceCredentialRemoval.Cleared
                }
            }
        }

    suspend fun availability(verifyWritable: Boolean = false): HestiaDeviceCredentialAvailability =
        storageOperation(HestiaDeviceCredentialAvailability.Unavailable) {
            val current = readInstall()
            val found = current.read as? HestiaDeviceCredentialRead.Found
            val gate = found?.let { gate(it.credential) }
            when {
                gate == QueueGate.Unknown -> HestiaDeviceCredentialAvailability.Unavailable
                found == null && current.read != HestiaDeviceCredentialRead.Missing ->
                    HestiaDeviceCredentialAvailability.Unavailable
                found != null && !found.credential.expired && gate != QueueGate.Retired ->
                    HestiaDeviceCredentialAvailability.Present
                verifyWritable && (!Files.isWritable(directory.toPath()) || encryptionCipher().iv.size != IvBytes) ->
                    HestiaDeviceCredentialAvailability.Unavailable
                else -> HestiaDeviceCredentialAvailability.Empty
            }
        }

    suspend fun saveIfEmpty(credential: HestiaDeviceCredential): HestiaDeviceCredentialSave =
        storageOperation(HestiaDeviceCredentialSave.Unavailable) {
            val current = readInstall()
            val found = (current.read as? HestiaDeviceCredentialRead.Found)?.credential
            val gate = found?.let(::gate)
            if (gate(credential) != QueueGate.Open || gate == QueueGate.Unknown) {
                return@storageOperation HestiaDeviceCredentialSave.Unavailable
            }
            if (found != null && gate == QueueGate.Open && !found.expired) {
                return@storageOperation if (found.matchesBearer(credential)) {
                    HestiaDeviceCredentialSave.AlreadyInstalled
                } else {
                    HestiaDeviceCredentialSave.DifferentCredential
                }
            }
            if (found == null && current.read != HestiaDeviceCredentialRead.Missing) {
                return@storageOperation HestiaDeviceCredentialSave.Unavailable
            }
            if (found?.expired == true) writeExpiredSlot(found)
            publishInstall(credential)
            HestiaDeviceCredentialSave.Saved
        }

    suspend fun replaceIfCurrent(expected: HestiaDeviceCredential, replacement: HestiaDeviceCredential): Boolean =
        storageOperation(false) {
            val current = (readInstall().read as? HestiaDeviceCredentialRead.Found)?.credential
            if (current == null || !current.matchesBearer(expected) || gate(current) != QueueGate.Open ||
                gate(replacement) != QueueGate.Open
            ) return@storageOperation false
            publishInstall(replacement)
            true
        }

    suspend fun expire(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val current = readInstall()
        if (current.read == HestiaDeviceCredentialRead.Unavailable) return@storageOperation false
        writeExpiredSlot(credential.asExpired())
        if ((current.read as? HestiaDeviceCredentialRead.Found)?.credential?.matchesBearer(credential) == true) {
            publishInstall(credential.asExpired())
        }
        true
    }

    suspend fun markExpired(origin: HestiaOrigin, token: String): Boolean = storageOperation(false) {
        when (val stored = readInstall().read) {
            HestiaDeviceCredentialRead.Missing -> true
            HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable -> false
            is HestiaDeviceCredentialRead.Found -> {
                val current = stored.credential
                if (current.origin == origin && current.token == token && !current.expired &&
                    gate(current) == QueueGate.Open
                ) publishInstall(current.asExpired())
                true
            }
        }
    }

    private fun writeExpiredSlot(credential: HestiaDeviceCredential) {
        val name = digest("${credential.origin.address}\n${credential.ownerKey}\n${credential.tokenId}") + SlotSuffix
        writeRecord(credential, File(expiredSlots, name))
    }

    private fun readActive(): HestiaDeviceCredentialRead {
        val snapshot = coordinator.admission.get()
        val current = readInstall()
        val credential = (current.read as? HestiaDeviceCredentialRead.Found)?.credential
        if (credential == null) {
            coordinator.admission.compareAndSet(snapshot, HestiaDeviceRevocationCoordinator.Admission(snapshot.revision))
            return current.read
        }
        if (enforceTransportAdmission) HestiaDeviceTransportAdmission.remember(this, credential)
        return when (gate(credential)) {
            QueueGate.Open -> {
                if (!credential.expired) coordinator.admission.compareAndSet(
                    snapshot, snapshot.copy(key = key(credential), generation = current.generation),
                )
                current.read
            }
            QueueGate.Retired -> {
                coordinator.invalidate(key(credential))
                HestiaDeviceCredentialRead.Missing
            }
            QueueGate.Unknown -> {
                coordinator.invalidate(key(credential))
                HestiaDeviceCredentialRead.Unavailable
            }
        }
    }

    fun cachedAdmission(credential: HestiaDeviceCredential): Boolean = coordinator.admission.get().let {
        it.key == key(credential) && (credential.installGeneration == null || it.generation == credential.installGeneration)
    }

    /** Validate on disk again immediately before an ordinary device request. */
    suspend fun authorize(origin: HestiaOrigin, token: String): HestiaDeviceRevocationCoordinator.Admission? =
        storageOperation(null) {
            val found = (readActive() as? HestiaDeviceCredentialRead.Found)?.credential
            if (found == null || found.expired || found.origin != origin || found.token != token) return@storageOperation null
            coordinator.admission.get().takeIf { it.key == key(found) && it.generation == found.installGeneration }
        }

    private enum class QueueGate { Open, Retired, Unknown }

    private fun gate(credential: HestiaDeviceCredential): QueueGate {
        val key = key(credential)
        if (credential.revoking) {
            return if (merge(key, HestiaRevocationEntry(credential, installs = setOfNotNull(credential.installGeneration)))) {
                QueueGate.Retired
            } else {
                QueueGate.Unknown
            }
        }
        if (coordinator.handoffs.values.any { key(it.credential) == key }) return QueueGate.Retired
        val files = try { list(pendingRevocations) } catch (_: IOException) { return QueueGate.Unknown }
        if (files.any { archivedKey(it) == key }) return QueueGate.Retired
        return when (readQueue(key)) {
            is DurableRead.Ok, DurableRead.Corrupt -> QueueGate.Retired
            DurableRead.Unavailable -> QueueGate.Unknown
            DurableRead.Missing -> when {
                files.any { it.name == key + RefusalSuffix } -> QueueGate.Unknown
                files.any { it.name == key + RetirementSuffix } && key !in coordinator.replacementLeases ->
                    QueueGate.Unknown
                else -> QueueGate.Open
            }
        }
    }

    suspend fun save(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        if (readInstall().read == HestiaDeviceCredentialRead.Unavailable) return@storageOperation false
        publishInstall(credential)
        true
    }

    suspend fun clear(): Boolean = storageOperation(false) {
        val current = readInstall()
        if (current.read == HestiaDeviceCredentialRead.Missing) return@storageOperation true
        if (current.read !is HestiaDeviceCredentialRead.Found) return@storageOperation false
        removeInstall(checkNotNull(current.generation))
        true
    }

    private fun readInstall(): Install {
        val ref = readPointer()
        when (val completion = DurableFiles.read(migration, 8)) {
            is DurableRead.Ok -> {
                if (!completion.value.contentEquals(MigrationComplete)) return Install(null, HestiaDeviceCredentialRead.Unavailable)
                DurableFiles.verify(migration)
            }
            DurableRead.Missing -> {
                when (ref) {
                    DurableRead.Missing -> {
                        when (val legacy = readRecord(file)) {
                            HestiaDeviceCredentialRead.Missing -> Unit
                            is HestiaDeviceCredentialRead.Found -> return migrateInstall(legacy.credential)
                            else -> return Install(null, legacy)
                        }
                    }
                    is DurableRead.Ok -> {
                        val record = readRecord(record(ref.value))
                        if (record !is HestiaDeviceCredentialRead.Found) return Install(ref.value, HestiaDeviceCredentialRead.Unavailable)
                        DurableFiles.verify(record(ref.value))
                        DurableFiles.verify(activeRef)
                    }
                    else -> return Install(null, HestiaDeviceCredentialRead.Unavailable)
                }
                finishMigration()
            }
            else -> return Install(null, HestiaDeviceCredentialRead.Unavailable)
        }
        return when (ref) {
            DurableRead.Missing -> {
                sweepInstalls(null)
                Install(null, HestiaDeviceCredentialRead.Missing)
            }
            is DurableRead.Ok -> {
                DurableFiles.verify(activeRef)
                val target = record(ref.value)
                when (val record = readRecord(target)) {
                    is HestiaDeviceCredentialRead.Found -> {
                        DurableFiles.verify(target)
                        sweepInstalls(ref.value)
                        Install(ref.value, HestiaDeviceCredentialRead.Found(record.credential.installedAs(ref.value)))
                    }
                    HestiaDeviceCredentialRead.Missing -> {
                        removeInstall(ref.value)
                        Install(null, HestiaDeviceCredentialRead.Missing)
                    }
                    HestiaDeviceCredentialRead.Corrupt -> {
                        val bytes = (DurableFiles.read(target, MaxEnvelopeBytes) as? DurableRead.Ok)?.value
                        Install(ref.value, record, bytes?.let(::digest))
                    }
                    HestiaDeviceCredentialRead.Unavailable -> Install(ref.value, record)
                }
            }
            DurableRead.Corrupt -> Install(null, HestiaDeviceCredentialRead.Corrupt)
            DurableRead.Unavailable -> Install(null, HestiaDeviceCredentialRead.Unavailable)
        }
    }

    private fun migrateInstall(credential: HestiaDeviceCredential): Install {
        val generation = publishInstall(credential, sweep = false)
        finishMigration()
        sweepInstalls(generation)
        return Install(generation, HestiaDeviceCredentialRead.Found(credential.installedAs(generation)))
    }

    private fun finishMigration() {
        DurableFiles.remove(File(directory, "${file.name}.tmp"))
        DurableFiles.remove(file)
        DurableFiles.write(migration, MigrationComplete)
    }

    private fun publishInstall(credential: HestiaDeviceCredential, sweep: Boolean = true): String {
        coordinator.invalidate()
        val generation = UUID.randomUUID().toString()
        writeRecord(credential, record(generation))
        DurableFiles.write(activeRef, generation.encodeToByteArray())
        if (sweep) sweepInstalls(generation)
        if (enforceTransportAdmission) HestiaDeviceTransportAdmission.remember(this, credential)
        if (!credential.expired && !credential.revoking) {
            coordinator.admission.updateAndGet { it.copy(key = key(credential), generation = generation) }
        }
        return generation
    }

    private fun removeInstall(generation: String) {
        when (val current = readPointer()) {
            is DurableRead.Ok -> if (current.value == generation) {
                coordinator.invalidate()
                DurableFiles.remove(activeRef)
            }
            DurableRead.Missing -> Unit
            else -> throw IOException("Installed reference unavailable")
        }
        DurableFiles.remove(record(generation))
    }

    private fun sweepInstalls(current: String?) {
        list(installed).filter { candidate ->
            val name = candidate.name.removeSuffix(".tmp")
            name.startsWith("record-") && isGeneration(name.removePrefix("record-")) && name != "record-$current"
        }.forEach(DurableFiles::remove)
    }

    private fun record(generation: String) = File(installed, "record-$generation")

    private fun readPointer(): DurableRead<String> = when (val pointer = DurableFiles.read(activeRef, 36)) {
        is DurableRead.Ok -> pointer.value.decodeToString().takeIf(::isGeneration)
            ?.let { DurableRead.Ok(it) } ?: DurableRead.Corrupt
        DurableRead.Missing -> DurableRead.Missing
        else -> DurableRead.Unavailable
    }

    suspend fun handoff(transfer: HestiaRevocationHandoff): Boolean {
        coordinator.invalidate(key(transfer.credential))
        return withContext(NonCancellable) {
            storageOperation(false) {
                if (transfer.committed) return@storageOperation true
                coordinator.handoffs[transfer.id] = transfer
                adopt(transfer)
            }
        }
    }

    suspend fun queueRevocation(credential: HestiaDeviceCredential): Boolean =
        handoff(HestiaRevocationHandoff(credential, null))

    private fun adopt(handoff: HestiaRevocationHandoff): Boolean {
        val key = key(handoff.credential)
        if (leased(key) || handoff.recoverPairing != null) return false
        val current = recover(Install(null, HestiaDeviceCredentialRead.Unavailable), ::readInstall)
        val installed = (current.read as? HestiaDeviceCredentialRead.Found)?.credential
        val generation = current.generation
        val targets = if (generation != null && generation == handoff.credential.installGeneration &&
            current.read == HestiaDeviceCredentialRead.Corrupt && current.corruptDigest != null
        ) setOf(CorruptInstalledTarget(generation, current.corruptDigest)) else emptySet()
        val installs = setOfNotNull(generation.takeIf { installed?.matchesBearer(handoff.credential) == true })
        if (!merge(key, HestiaRevocationEntry(
                credential = handoff.credential,
                terminal = handoff.terminal,
                installs = installs,
                corruptTargets = targets,
                pairing = setOfNotNull(handoff.pairing),
            ))) return false
        handoff.committed = true
        coordinator.handoffs.remove(handoff.id)
        return true
    }

    /** Test and legacy callers can leave an unleased journal for startup recovery. */
    suspend fun journalRetirement(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        writeRecord(credential, queueFile(key(credential), RetirementSuffix))
        true
    }

    suspend fun leaseRetirement(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val key = key(credential)
        if (!coordinator.replacementLeases.add(key)) return@storageOperation false
        try {
            writeRecord(credential, queueFile(key, RetirementSuffix))
            true
        } catch (failure: Exception) {
            coordinator.replacementLeases.remove(key)
            throw failure
        }
    }

    suspend fun releaseRetirement(credential: HestiaDeviceCredential) = storageOperation(Unit) {
        coordinator.replacementLeases.remove(key(credential))
        Unit
    }

    suspend fun dropRetirement(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        DurableFiles.remove(queueFile(key(credential), RetirementSuffix))
        true
    }

    suspend fun settleRetirements() {
        reconcileRevocations(cleanup = false)
    }

    suspend fun dropRevocation(credential: HestiaDeviceCredential): Boolean = storageOperation(false) {
        val key = key(credential)
        if (leased(key)) return@storageOperation false
        DurableFiles.remove(queueFile(key))
        DurableFiles.remove(queueFile(key, RefusalSuffix))
        true
    }

    suspend fun readRevocations(): HestiaDeviceRevocations {
        val pass = reconcileRevocations(cleanup = false)
        return HestiaDeviceRevocations(pass.entries.values.map { it.credential }, !pass.retry && !pass.quarantined)
    }

    suspend fun requestForegroundReset() {
        val pass = reconcileRevocations(cleanup = false)
        storageOperation(Unit) {
            pass.entries.forEach { (key, entry) ->
                if (entry.terminal == null && entry.charged >= HestiaRevocationBudget) {
                    coordinator.foregroundResets[key] = entry.generation
                }
            }
        }
        reconcileRevocations()
    }

    private fun leased(key: String) = coordinator.sendLease?.key == key || key in coordinator.outcomes

    suspend fun reserveRevocation(key: String): HestiaRevocationReservation? = storageOperation(null) {
        if (coordinator.sendLease != null || key in coordinator.outcomes || key in coordinator.replacementLeases) {
            return@storageOperation null
        }
        val pass = reconcileLocked()
        val entry = pass.entries[key] ?: return@storageOperation null
        if (entry.terminal != null || entry.charged >= HestiaRevocationBudget ||
            coordinator.handoffs.values.any { key(it.credential) == key } ||
            DurableFiles.exists(queueFile(key, RetirementSuffix)) != DurableRead.Missing ||
            DurableFiles.exists(queueFile(key, RefusalSuffix)) != DurableRead.Missing
        ) return@storageOperation null
        val charged = entry.copy(charged = entry.charged + 1, reservation = UUID.randomUUID())
        // A failed sync cannot grant a wire request, even if the new entry becomes visible.
        writeQueue(key, charged)
        val checked = (readQueue(key) as? DurableRead.Ok)?.value ?: return@storageOperation null
        val reservation = HestiaRevocationReservation(key, charged)
        if (!reservation.matches(checked)) return@storageOperation null
        coordinator.sendLease = reservation
        reservation
    }

    suspend fun completeRevocation(reservation: HestiaRevocationReservation, outcome: HestiaRevocationOutcome) {
        storageOperation(Unit) {
            if (coordinator.sendLease != reservation) return@storageOperation
            coordinator.outcomes[reservation.key] = reservation to outcome
            coordinator.sendLease = null
            settleOutcome(reservation.key)
        }
    }

    private fun settleOutcome(key: String): Boolean {
        val (reservation, outcome) = coordinator.outcomes[key] ?: return true
        val current = (readQueue(key) as? DurableRead.Ok)?.value ?: return false
        val intended = when (outcome) {
            is HestiaRevocationOutcome.Terminal -> reservation.entry.copy(terminal = outcome.value, reservation = null)
            HestiaRevocationOutcome.Refund -> reservation.entry.copy(charged = reservation.entry.charged - 1, reservation = null)
            HestiaRevocationOutcome.Charged -> reservation.entry.copy(reservation = null)
        }
        if (reservation.matches(current)) {
            writeQueue(key, intended)
        } else if (current.generation != intended.generation || current.reservation != null ||
            current.charged != intended.charged || current.terminal != intended.terminal
        ) {
            return false
        } else {
            DurableFiles.verify(queueFile(key))
        }
        coordinator.outcomes.remove(key)
        return true
    }

    suspend fun reconcileRevocations(cleanup: Boolean = true): HestiaRevocationPass {
        val pendingPairing = storageOperation(emptyList()) {
            coordinator.handoffs.values.mapNotNull { handoff -> handoff.recoverPairing?.let { handoff to it } }
        }
        for ((handoff, recover) in pendingPairing) {
            val pairing = recover() ?: continue
            storageOperation(Unit) {
                if (coordinator.handoffs[handoff.id] === handoff) {
                    handoff.pairing = pairing
                    handoff.recoverPairing = null
                }
            }
        }
        val pass = storageOperation(HestiaRevocationPass(retry = true)) { reconcileLocked() }
        if (!cleanup) return pass
        val ready = pass.entries.filter { (key, entry) -> entry.terminal == HestiaDeviceRevocation.Done && key in readyForPairingCleanup }
        var retryPairing = false
        ready.forEach { (key, entry) ->
            val cleared = entry.pairing.all { link ->
                attemptStore.clearIfIdle(entry.credential.origin, link.actor, link.marker) in
                    setOf(HestiaPairingAttemptClear.Cleared, HestiaPairingAttemptClear.NotCurrent)
            }
            if (cleared) {
                storageOperation(Unit) {
                    val current = (readQueue(key) as? DurableRead.Ok)?.value
                    if (current?.generation == entry.generation && current.pairing == entry.pairing &&
                        current.terminal == entry.terminal && !leased(key) &&
                        coordinator.handoffs.values.none { key(it.credential) == key } &&
                        DurableFiles.exists(queueFile(key, RetirementSuffix)) == DurableRead.Missing
                    ) DurableFiles.remove(queueFile(key))
                }
            } else {
                retryPairing = true
            }
        }
        if (ready.isEmpty()) return pass
        val final = storageOperation(HestiaRevocationPass(retry = true)) { reconcileLocked() }
        return final.copy(retry = final.retry || retryPairing)
    }

    private val readyForPairingCleanup get() = synchronized(coordinator.lock) { readyPairing.toSet() }
    private val readyPairing = mutableSetOf<String>()

    private fun reconcileLocked(): HestiaRevocationPass {
        var retry = false
        var waiting = coordinator.sendLease != null || coordinator.replacementLeases.isNotEmpty()
        var quarantine = false
        val entries = linkedMapOf<String, HestiaRevocationEntry>()
        readyPairing.clear()
        for (key in coordinator.outcomes.keys.toList()) if (!recover { settleOutcome(key) }) retry = true
        for (handoff in coordinator.handoffs.values.toList()) {
            if (leased(key(handoff.credential))) waiting = true
            else if (!recover { adopt(handoff) }) retry = true
        }
        val install = recover(Install(null, HestiaDeviceCredentialRead.Unavailable), ::readInstall)
        if (install.read == HestiaDeviceCredentialRead.Unavailable) retry = true
        val active = (install.read as? HestiaDeviceCredentialRead.Found)?.credential
        if (active?.revoking == true) {
            val key = key(active)
            coordinator.invalidate(key)
            if (leased(key)) waiting = true
            else if (!recover { merge(key, HestiaRevocationEntry(active, installs = setOfNotNull(install.generation))) }) retry = true
        }
        val files = list(pendingRevocations)
        val keys = files.mapNotNull { candidate ->
            val name = candidate.name
            when {
                name.endsWith(RevocationSuffix) -> name.removeSuffix(RevocationSuffix)
                name.endsWith(RetirementSuffix) -> name.removeSuffix(RetirementSuffix)
                name.endsWith(RefusalSuffix) -> name.removeSuffix(RefusalSuffix)
                else -> null
            }
        }.distinct()
        quarantine = files.any { it.name.endsWith(".corrupt") }
        for (key in keys) {
            val queue = readQueue(key)
            if (leased(key)) {
                if (queue is DurableRead.Ok) entries[key] = queue.value
                waiting = true
                continue
            }
            val queueFile = queueFile(key)
            when (queue) {
                DurableRead.Corrupt -> {
                    coordinator.invalidate(key)
                    if (recover { quarantine(queueFile, key, "queue") }) quarantine = true else retry = true
                }
                DurableRead.Unavailable -> {
                    coordinator.invalidate(key)
                    retry = true
                    continue
                }
                else -> Unit
            }
            val journal = queueFile(key, RetirementSuffix)
            if (key in coordinator.replacementLeases) {
                if (queue is DurableRead.Ok) entries[key] = queue.value
                waiting = true
                continue
            }
            val journalRead = readRecord(journal)
            when (journalRead) {
                HestiaDeviceCredentialRead.Corrupt -> {
                    if (recover { quarantine(journal, key, "retire") }) quarantine = true else retry = true
                }
                HestiaDeviceCredentialRead.Unavailable -> {
                    retry = true
                    continue
                }
                is HestiaDeviceCredentialRead.Found -> {
                    val old = journalRead.credential
                    val redundant = queue !is DurableRead.Ok && active != null &&
                        (active.matchesBearer(old) || active.sameSlot(old) && !active.expired)
                    val comparable = active != null || install.read == HestiaDeviceCredentialRead.Missing
                    if (!recover {
                            when {
                                key(old) != key -> false
                                redundant -> { DurableFiles.remove(journal); true }
                                queue is DurableRead.Ok || comparable -> {
                                    if (!merge(key, HestiaRevocationEntry(old))) false
                                    else { DurableFiles.remove(journal); true }
                                }
                                else -> false
                            }
                        }) {
                        retry = true
                        continue
                    }
                }
                else -> Unit
            }
            val current = (readQueue(key) as? DurableRead.Ok)?.value
            if (current == null) {
                if (active?.let(::key) != key && coordinator.handoffs.values.none { key(it.credential) == key } &&
                    install.read != HestiaDeviceCredentialRead.Unavailable &&
                    DurableFiles.exists(journal) == DurableRead.Missing
                ) {
                    if (!recover { DurableFiles.remove(queueFile(key, RefusalSuffix)); true }) retry = true
                }
                continue
            }
            var entry: HestiaRevocationEntry = current
            if (!recover {
                    val count = legacyCount(key)
                    if (count != null) {
                        entry = entry.copy(charged = maxOf(entry.charged, count))
                        writeQueue(key, entry)
                        DurableFiles.remove(queueFile(key, RefusalSuffix))
                    }
                    DurableFiles.verify(queueFile)
                    if (entry.charged < HestiaRevocationBudget) coordinator.foregroundResets.remove(key)
                    if (entry.corruptTargets.isNotEmpty()) entry = reconcileCorruptTargets(key, entry)
                    if (entry.terminal != null || entry.charged >= HestiaRevocationBudget) {
                        if (entry.terminal == HestiaDeviceRevocation.Expired) writeExpiredSlot(entry.credential.asExpired())
                        if (!cleanupInstall(entry)) return@recover false
                        if (entry.terminal != null) {
                            coordinator.foregroundResets.remove(key)
                            if (entry.terminal == HestiaDeviceRevocation.Expired || entry.pairing.isEmpty()) {
                                DurableFiles.remove(queueFile)
                                return@recover true
                            }
                            readyPairing += key
                        } else if (coordinator.foregroundResets[key] == entry.generation) {
                            val reset = entry.copy(charged = 0, reservation = null)
                            writeQueue(key, reset)
                            entry = reset
                            coordinator.foregroundResets.remove(key)
                        }
                    }
                    entries[key] = entry
                    true
                }) retry = true
        }
        return HestiaRevocationPass(entries, retry, quarantine, waiting)
    }

    private fun reconcileCorruptTargets(key: String, original: HestiaRevocationEntry): HestiaRevocationEntry {
        var entry = original
        for (target in original.corruptTargets) {
            val current = readInstall()
            if (current.generation == target.generation) {
                when (val read = current.read) {
                    HestiaDeviceCredentialRead.Corrupt -> {
                        val observed = current.corruptDigest ?: throw IOException("Corrupt record unavailable")
                        if (observed != target.digest) {
                            entry = entry.copy(corruptTargets = entry.corruptTargets - target +
                                CorruptInstalledTarget(target.generation, observed))
                            writeQueue(key, entry)
                        }
                        removeInstall(target.generation)
                    }
                    is HestiaDeviceCredentialRead.Found -> if (read.credential.matchesBearer(original.credential)) {
                        entry = entry.copy(installs = entry.installs + target.generation)
                    }
                    HestiaDeviceCredentialRead.Unavailable -> throw IOException("Installed credential unavailable")
                    HestiaDeviceCredentialRead.Missing -> Unit
                }
            } else if (readPointer() == DurableRead.Missing || readPointer() is DurableRead.Ok) {
                DurableFiles.remove(record(target.generation))
            } else {
                throw IOException("Installed credential ownership unavailable")
            }
            entry = entry.copy(corruptTargets = entry.corruptTargets.filterNot { it.generation == target.generation }.toSet())
            writeQueue(key, entry)
        }
        return entry
    }

    private fun cleanupInstall(entry: HestiaRevocationEntry): Boolean {
        val current = readInstall()
        val found = (current.read as? HestiaDeviceCredentialRead.Found)?.credential
        if (found?.matchesBearer(entry.credential) == true &&
            (entry.installs.isEmpty() || current.generation in entry.installs)
        ) removeInstall(checkNotNull(current.generation))
        return current.read != HestiaDeviceCredentialRead.Unavailable &&
            (current.read != HestiaDeviceCredentialRead.Corrupt || (current.generation != null && current.generation !in entry.installs))
    }

    private fun merge(key: String, source: HestiaRevocationEntry): Boolean {
        val file = queueFile(key)
        val existing = when (val read = readQueue(key)) {
            is DurableRead.Ok -> read.value
            DurableRead.Missing -> null
            DurableRead.Corrupt -> if (quarantine(file, key, "queue")) null else return false
            DurableRead.Unavailable -> return false
        }
        val count = legacyCount(key) ?: 0
        val base = existing ?: source.copy(charged = if (list(pendingRevocations).any { archivedKey(it) == key }) {
            HestiaRevocationBudget
        } else { count })
        val next = base.copy(
            charged = maxOf(base.charged, count),
            terminal = base.terminal ?: source.terminal,
            reservation = base.reservation.takeIf { source.terminal == null },
            installs = base.installs + source.installs,
            corruptTargets = base.corruptTargets + source.corruptTargets,
            pairing = base.pairing + source.pairing,
        )
        if (existing == next) DurableFiles.verify(file) else writeQueue(key, next)
        return true
    }

    private fun legacyCount(key: String): Int? = when (val read = DurableFiles.read(queueFile(key, RefusalSuffix), HestiaRevocationBudget)) {
        DurableRead.Missing -> null
        is DurableRead.Ok -> if (read.value.any { it != 0.toByte() && it != 1.toByte() }) HestiaRevocationBudget
            else read.value.size.coerceAtMost(HestiaRevocationBudget)
        DurableRead.Corrupt -> HestiaRevocationBudget
        DurableRead.Unavailable -> throw IOException("Legacy revocation count unavailable")
    }

    private fun quarantine(file: File, key: String, type: String): Boolean {
        val before = (DurableFiles.read(file, MaxEnvelopeBytes) as? DurableRead.Ok)?.value ?: return false
        val corrupt = if (type == "queue") readQueue(key) == DurableRead.Corrupt
            else readRecord(file) == HestiaDeviceCredentialRead.Corrupt
        val after = (DurableFiles.read(file, MaxEnvelopeBytes) as? DurableRead.Ok)?.value ?: return false
        if (!corrupt || !before.contentEquals(after)) return false
        val archive = File(pendingRevocations, "$key.${UUID.randomUUID()}.$type.corrupt")
        DurableFiles.moveAside(file, archive)
        return true
    }

    private fun archivedKey(file: File): String? = when {
        file.name.endsWith(".queue.corrupt") -> file.name.substringBefore('.')
        file.name.endsWith(".retire.corrupt") -> null
        file.name.endsWith(".corrupt") -> file.name.removeSuffix(".corrupt")
        else -> null
    }

    private fun queueFile(key: String, suffix: String = RevocationSuffix): File = File(pendingRevocations, key + suffix)
    private fun key(credential: HestiaDeviceCredential): String = digest("${credential.origin.address}\n${credential.token}")
    private fun digest(value: String): String = digest(value.encodeToByteArray())
    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun list(dir: File): List<File> = when (val listed = DurableFiles.list(dir)) {
        is DurableRead.Ok -> listed.value
        DurableRead.Missing -> emptyList()
        else -> throw IOException("Directory unavailable")
    }

    private fun isGeneration(value: String): Boolean =
        value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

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
        // Legacy .revoke files held only a credential. Use a stable synthetic generation until rewritten.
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
        } else null
        if (reservation != null && (charged == 0 || terminal != null)) return null
        val installs = (body["installs"] as? JsonArray)?.map {
            it.stringValue()?.takeIf(::isGeneration) ?: return null
        }?.toSet() ?: return null
        val targets = (body["corrupt_targets"] as? JsonArray)?.map {
            val target = it as? JsonObject ?: return null
            CorruptInstalledTarget(
                target["generation"].stringValue()?.takeIf(::isGeneration) ?: return null,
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

    private fun uuid(value: JsonElement?): UUID? = value.stringValue()?.takeIf(::isGeneration)?.let(UUID::fromString)

    private fun readRecord(path: File): HestiaDeviceCredentialRead = when (val read = readEnvelope(path)) {
        is DurableRead.Ok -> HestiaDeviceCredential.restore(read.value)?.let(HestiaDeviceCredentialRead::Found)
            ?: HestiaDeviceCredentialRead.Corrupt
        DurableRead.Missing -> HestiaDeviceCredentialRead.Missing
        DurableRead.Corrupt -> HestiaDeviceCredentialRead.Corrupt
        DurableRead.Unavailable -> HestiaDeviceCredentialRead.Unavailable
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
            DurableFiles.write(destination, byteArrayOf(FormatVersion) + cipher.iv + cipher.doFinal(plain))
        } finally {
            plain.fill(0)
        }
    }

    private fun encryptionCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        updateAAD(AssociatedData)
    }

    private fun readEnvelope(source: File): DurableRead<JsonObject> {
        val input = DurableFiles.read(source, MaxEnvelopeBytes)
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
            try {
                (Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)) as? JsonObject)?.let { DurableRead.Ok(it) }
                    ?: DurableRead.Corrupt
            } catch (_: SerializationException) {
                DurableRead.Corrupt
            } catch (_: java.nio.charset.CharacterCodingException) {
                DurableRead.Corrupt
            } finally {
                plain.fill(0)
            }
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
        const val SlotSuffix = ".slot"
        val AssociatedData = "Vesta Hestia device credential v1".encodeToByteArray()
        val MigrationComplete = "complete".encodeToByteArray()
        val DigestPattern = Regex("[0-9a-f]{64}")
        val Coordinators = mutableMapOf<File, HestiaDeviceRevocationCoordinator>()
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
    if (expired) put("expired", true)
    if (revoking) put("revoking", true)
}

private val HestiaBearerPattern = Regex("[A-Za-z0-9._~+/-]+=*")

internal fun String.isHestiaBearerValue(): Boolean = length <= 2_048 && HestiaBearerPattern.matches(this)
