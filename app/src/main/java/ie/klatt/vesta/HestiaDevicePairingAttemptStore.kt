package ie.klatt.vesta

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class HestiaPairingAttempt(val id: UUID, val verifiedSlot: String? = null) {
    fun matches(tokenId: String): Boolean = verifiedSlot == attemptDigest(tokenId)
}

internal sealed interface HestiaPairingAttemptRead {
    data class Pending(val attempt: HestiaPairingAttempt, val inFlight: Boolean = false) : HestiaPairingAttemptRead
    data object Missing : HestiaPairingAttemptRead
    data object Unavailable : HestiaPairingAttemptRead
}

internal sealed interface HestiaPairingAttemptStart {
    data class Started(val lease: HestiaPairingAttemptLease) : HestiaPairingAttemptStart
    data object Pending : HestiaPairingAttemptStart
    data object Unavailable : HestiaPairingAttemptStart
}

internal enum class HestiaPairingAttemptClear { Cleared, NotCurrent, Busy, Unavailable }

internal interface HestiaPairingAttemptLease : AutoCloseable {
    suspend fun recordVerifiedSlot(tokenId: String): Boolean
    suspend fun requireManualRecovery(): Boolean
    suspend fun clear(): HestiaPairingAttemptClear
}

internal interface HestiaDevicePairingAttemptStore {
    suspend fun read(origin: HestiaOrigin, actor: String): HestiaPairingAttemptRead
    suspend fun start(origin: HestiaOrigin, actor: String): HestiaPairingAttemptStart
    suspend fun clearIfIdle(origin: HestiaOrigin, actor: String, expected: HestiaPairingAttempt): HestiaPairingAttemptClear
    suspend fun requireManualRecoveryIfIdle(
        origin: HestiaOrigin, actor: String, expected: HestiaPairingAttempt,
    ): HestiaPairingAttempt? = null
}

/** The files contain one random attempt identifier and, after server verification, a slot digest. */
internal class FileHestiaDevicePairingAttemptStore(noBackupDirectory: File) : HestiaDevicePairingAttemptStore {
    constructor(context: Context) : this(context.noBackupFilesDir)

    private val directory = noBackupDirectory.toPath().toAbsolutePath().normalize()

    override suspend fun read(origin: HestiaOrigin, actor: String): HestiaPairingAttemptRead =
        io(HestiaPairingAttemptRead.Unavailable) {
            val path = recordPath(origin, actor)
            val current = readRecord(path)
            if (current !is HestiaPairingAttemptRead.Pending) return@io current
            val channel = tryLock(path) ?: return@io current.copy(inFlight = true)
            try {
                readRecord(path)
            } finally {
                releaseLock(path, channel)
            }
        }

    override suspend fun start(origin: HestiaOrigin, actor: String): HestiaPairingAttemptStart =
        io(HestiaPairingAttemptStart.Unavailable) {
            val path = recordPath(origin, actor)
            val channel = tryLock(path) ?: return@io HestiaPairingAttemptStart.Pending
            var transferred = false
            try {
                when (readRecord(path)) {
                    HestiaPairingAttemptRead.Missing -> {
                        val attempt = HestiaPairingAttempt(UUID.randomUUID())
                        writeRecord(path, attempt)
                        transferred = true
                        HestiaPairingAttemptStart.Started(Lease(path, attempt.id, channel))
                    }
                    is HestiaPairingAttemptRead.Pending -> HestiaPairingAttemptStart.Pending
                    HestiaPairingAttemptRead.Unavailable -> HestiaPairingAttemptStart.Unavailable
                }
            } finally {
                if (!transferred) releaseLock(path, channel)
            }
        }

    override suspend fun clearIfIdle(
        origin: HestiaOrigin,
        actor: String,
        expected: HestiaPairingAttempt,
    ): HestiaPairingAttemptClear = io(HestiaPairingAttemptClear.Unavailable) {
        val path = recordPath(origin, actor)
        val channel = tryLock(path) ?: return@io HestiaPairingAttemptClear.Busy
        try {
            clearRecord(path, expected.id, expected)
        } finally {
            releaseLock(path, channel)
        }
    }

    override suspend fun requireManualRecoveryIfIdle(
        origin: HestiaOrigin, actor: String, expected: HestiaPairingAttempt,
    ): HestiaPairingAttempt? = io(null) {
        val path = recordPath(origin, actor)
        val channel = tryLock(path) ?: return@io null
        try {
            val current = (readRecord(path) as? HestiaPairingAttemptRead.Pending)?.attempt ?: return@io null
            val recovery = HestiaPairingAttempt(expected.id)
            if (current != expected && current != recovery) return@io null
            if (current != recovery) writeRecord(path, recovery)
            DurableFiles.verify(path.toFile())
            recovery
        } finally {
            releaseLock(path, channel)
        }
    }

    private inner class Lease(private val path: Path, private val id: UUID, private val channel: FileChannel) :
        HestiaPairingAttemptLease {
        override suspend fun recordVerifiedSlot(tokenId: String): Boolean = io(false) {
            val record = readRecord(path) as? HestiaPairingAttemptRead.Pending
            if (!channel.isOpen || record?.attempt?.id != id) return@io false
            val verifiedSlot = attemptDigest(tokenId)
            if (record.attempt.verifiedSlot != null) return@io record.attempt.verifiedSlot == verifiedSlot
            writeRecord(path, record.attempt.copy(verifiedSlot = verifiedSlot))
            true
        }

        override suspend fun requireManualRecovery(): Boolean = io(false) {
            val record = readRecord(path) as? HestiaPairingAttemptRead.Pending
            if (!channel.isOpen || record?.attempt?.id != id) return@io false
            if (record.attempt.verifiedSlot != null) writeRecord(path, HestiaPairingAttempt(id))
            DurableFiles.verify(path.toFile())
            true
        }

        override suspend fun clear(): HestiaPairingAttemptClear = io(HestiaPairingAttemptClear.Unavailable) {
            if (channel.isOpen) clearRecord(path, id) else HestiaPairingAttemptClear.NotCurrent
        }

        override fun close() {
            if (channel.isOpen) releaseLock(path, channel)
        }
    }

    private fun recordPath(origin: HestiaOrigin, actor: String): Path =
        directory.resolve("hestia-device-pairing-v1-" + attemptDigest(origin.address + "\u0000" + actor))

    private fun readRecord(path: Path): HestiaPairingAttemptRead {
        val bytes = try {
            Files.newInputStream(path).use { it.readNBytes(RecordLimit + 1) }
        } catch (_: NoSuchFileException) {
            return HestiaPairingAttemptRead.Missing
        }
        if (bytes.size > RecordLimit) return HestiaPairingAttemptRead.Unavailable
        val fields = bytes.toString(Charsets.US_ASCII).split('\n')
        val id = try {
            UUID.fromString(fields[0]).takeIf { it.toString() == fields[0] }
        } catch (_: IllegalArgumentException) {
            null
        } ?: return HestiaPairingAttemptRead.Unavailable
        val slot = fields.getOrNull(1)
        if (fields.size > 2 || (slot != null && !DigestPattern.matches(slot))) return HestiaPairingAttemptRead.Unavailable
        return HestiaPairingAttemptRead.Pending(HestiaPairingAttempt(id, slot))
    }

    private fun writeRecord(path: Path, attempt: HestiaPairingAttempt) {
        val staging = path.resolveSibling(path.fileName.toString() + ".tmp")
        val text = attempt.id.toString() + attempt.verifiedSlot?.let { "\n$it" }.orEmpty()
        try {
            FileOutputStream(staging.toFile()).use {
                it.write(text.toByteArray(Charsets.US_ASCII))
                it.fd.sync()
            }
            Files.move(staging, path, ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory()
        } finally {
            Files.deleteIfExists(staging)
        }
    }

    private fun clearRecord(
        path: Path,
        id: UUID,
        expected: HestiaPairingAttempt? = null,
    ): HestiaPairingAttemptClear = when (val record = readRecord(path)) {
        is HestiaPairingAttemptRead.Pending -> {
            if (record.attempt.id == id && (expected == null || record.attempt == expected)) {
                Files.delete(path)
                syncDirectory()
                HestiaPairingAttemptClear.Cleared
            } else {
                HestiaPairingAttemptClear.NotCurrent
            }
        }
        HestiaPairingAttemptRead.Missing -> HestiaPairingAttemptClear.NotCurrent
        HestiaPairingAttemptRead.Unavailable -> HestiaPairingAttemptClear.Unavailable
    }

    private fun syncDirectory() = FileChannel.open(directory, READ).use { it.force(true) }

    private fun tryLock(path: Path): FileChannel? {
        // Avoid opening a second descriptor for our own lock file. Some systems release process
        // locks on the file when any descriptor to it closes.
        if (!synchronized(ReservedPaths) { ReservedPaths.add(path) }) return null
        var channel: FileChannel? = null
        var acquired = false
        try {
            channel = FileChannel.open(path.resolveSibling(path.fileName.toString() + ".lock"), CREATE, WRITE)
            acquired = channel.tryLock() != null
            return channel.takeIf { acquired }
        } catch (_: OverlappingFileLockException) {
            return null
        } finally {
            if (!acquired) releaseLock(path, channel)
        }
    }

    private fun releaseLock(path: Path, channel: FileChannel?) {
        try {
            channel?.close()
        } catch (_: IOException) {
            // The channel may be closing after an unrelated storage failure.
        } finally {
            synchronized(ReservedPaths) { ReservedPaths.remove(path) }
        }
    }

    private suspend fun <T> io(unavailable: T, operation: () -> T): T = withContext(Dispatchers.IO) {
        try {
            operation()
        } catch (_: IOException) {
            unavailable
        } catch (_: SecurityException) {
            unavailable
        }
    }

    private companion object {
        const val RecordLimit = 101
        val DigestPattern = Regex("[0-9a-f]{64}")
        val ReservedPaths = mutableSetOf<Path>()
    }
}

private fun attemptDigest(value: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
