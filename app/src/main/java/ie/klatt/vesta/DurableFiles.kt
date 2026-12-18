package ie.klatt.vesta

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes

internal sealed interface DurableRead<out T> {
    data class Ok<T>(val value: T) : DurableRead<T>
    data object Missing : DurableRead<Nothing>
    data object Corrupt : DurableRead<Nothing>
    data object Unavailable : DurableRead<Nothing>
}

/** File operations that tell an absent file from an unreadable one, and return only once a change is on disk. */
internal open class DurableFiles {
    open fun read(file: File, maxBytes: Int): DurableRead<ByteArray> = try {
        DurableRead.Ok(Files.newInputStream(file.toPath()).use { it.readNBytes(maxBytes + 1) })
    } catch (_: NoSuchFileException) {
        DurableRead.Missing
    } catch (_: IOException) {
        DurableRead.Unavailable
    } catch (_: SecurityException) {
        DurableRead.Unavailable
    }

    open fun exists(file: File): DurableRead<Unit> = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        DurableRead.Ok(Unit)
    } catch (_: NoSuchFileException) {
        absent(file)
    } catch (_: IOException) {
        DurableRead.Unavailable
    } catch (_: SecurityException) {
        DurableRead.Unavailable
    }

    /**
     * Newer platforms also report an attribute read as "no such file" when something in the path is not a directory,
     * which proves nothing about what the directory held.
     */
    private fun absent(file: File): DurableRead<Nothing> {
        val parent = file.absoluteFile.parentFile ?: return DurableRead.Missing
        return try {
            val directory = Files.readAttributes(parent.toPath(), BasicFileAttributes::class.java).isDirectory
            if (directory) DurableRead.Missing else DurableRead.Unavailable
        } catch (_: NoSuchFileException) {
            absent(parent)
        } catch (_: IOException) {
            DurableRead.Unavailable
        } catch (_: SecurityException) {
            DurableRead.Unavailable
        }
    }

    open fun list(directory: File): DurableRead<List<File>> = try {
        DurableRead.Ok(Files.newDirectoryStream(directory.toPath()).use { files ->
            files.map { it.toFile() }.sortedBy(File::getName)
        })
    } catch (_: NoSuchFileException) {
        DurableRead.Missing
    } catch (_: DirectoryIteratorException) {
        DurableRead.Unavailable
    } catch (_: IOException) {
        DurableRead.Unavailable
    } catch (_: SecurityException) {
        DurableRead.Unavailable
    }

    open fun sync(directory: File) {
        FileChannel.open(directory.toPath(), READ).use { it.force(true) }
    }

    private fun mkdir(directory: File) {
        when (exists(directory)) {
            DurableRead.Missing -> {
                val parent = checkNotNull(directory.parentFile)
                mkdir(parent)
                Files.createDirectory(directory.toPath())
                sync(directory)
                sync(parent)
            }
            is DurableRead.Ok -> Unit
            else -> throw IOException("Directory unavailable")
        }
    }

    open fun write(file: File, bytes: ByteArray, staging: File = File(file.parentFile, "${file.name}.tmp")) {
        val parent = checkNotNull(file.parentFile)
        mkdir(parent)
        // Remove a stale stage without following it.
        Files.deleteIfExists(staging.toPath())
        FileOutputStream(staging).use {
            it.write(bytes)
            it.fd.sync()
        }
        Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        sync(parent)
    }

    open fun remove(file: File) {
        Files.deleteIfExists(file.toPath())
        val parent = checkNotNull(file.parentFile)
        when (exists(parent)) {
            is DurableRead.Ok -> sync(parent)
            DurableRead.Missing -> Unit
            else -> throw IOException("Directory unavailable")
        }
    }

    /** Makes sure that what a possibly interrupted write left is on disk. */
    open fun verify(file: File) {
        FileChannel.open(file.toPath(), READ).use { it.force(true) }
        sync(checkNotNull(file.parentFile))
    }

    /** Never replaces an earlier archive. */
    open fun moveAside(file: File, archive: File) {
        if (exists(archive) != DurableRead.Missing) throw IOException("Archive name unavailable")
        Files.move(file.toPath(), archive.toPath(), ATOMIC_MOVE)
        sync(checkNotNull(file.parentFile))
    }

    companion object : DurableFiles()
}
