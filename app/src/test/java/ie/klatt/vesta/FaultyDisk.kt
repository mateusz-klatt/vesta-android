package ie.klatt.vesta

import java.io.File
import java.io.IOException

internal enum class DiskStep { Read, Exists, List, Write, Remove, Verify, MoveAside }

internal enum class DiskFault {
    /** The step fails and changes nothing. */
    Refused,
    /** The step is done, yet reports failure, as when only the directory sync fails. */
    Unconfirmed,
    /** The process dies before the step: nothing after it runs either. */
    DiesBefore,
    /** The process dies right after the step. */
    DiesAfter,
}

/** Stands for the process ending. Nothing in the app catches it. */
internal class ProcessDeath : Error("Synthetic process death")

/** Real files, with faults at chosen steps. */
internal class FaultyDisk : DurableFiles() {
    @Volatile var fault: (DiskStep, File) -> DiskFault? = { _, _ -> null }

    /** Faults at the next [step] on a file for which [matches] holds, then never again. */
    fun once(fault: DiskFault, step: DiskStep, matches: (File) -> Boolean) {
        var armed = true
        this.fault = { current, file -> fault.takeIf { armed && current == step && matches(file) }?.also { armed = false } }
    }

    fun refuse(vararg steps: DiskStep, matches: (File) -> Boolean) {
        fault = { step, file -> DiskFault.Refused.takeIf { step in steps && matches(file) } }
    }

    fun heal() {
        fault = { _, _ -> null }
    }

    override fun read(file: File, maxBytes: Int): DurableRead<ByteArray> =
        if (unreadable(DiskStep.Read, file)) DurableRead.Unavailable else super.read(file, maxBytes)

    override fun exists(file: File): DurableRead<Unit> =
        if (unreadable(DiskStep.Exists, file)) DurableRead.Unavailable else super.exists(file)

    override fun list(directory: File): DurableRead<List<File>> =
        if (unreadable(DiskStep.List, directory)) DurableRead.Unavailable else super.list(directory)

    override fun write(file: File, bytes: ByteArray, staging: File) =
        change(DiskStep.Write, file) { super.write(file, bytes, staging) }

    override fun remove(file: File) = change(DiskStep.Remove, file) { super.remove(file) }
    override fun verify(file: File) = change(DiskStep.Verify, file) { super.verify(file) }
    override fun moveAside(file: File, archive: File) = change(DiskStep.MoveAside, file) { super.moveAside(file, archive) }

    private fun unreadable(step: DiskStep, file: File) = fault(step, file) != null

    private fun change(step: DiskStep, file: File, action: () -> Unit) {
        when (fault(step, file)) {
            null -> action()
            DiskFault.Refused -> throw IOException("Synthetic disk failure")
            DiskFault.Unconfirmed -> {
                action()
                throw IOException("Synthetic sync failure")
            }
            DiskFault.DiesBefore -> throw ProcessDeath()
            DiskFault.DiesAfter -> {
                action()
                throw ProcessDeath()
            }
        }
    }
}

/** The file of the installed device credential, or one that does not exist. */
internal fun installedRecord(directory: File): File {
    val installed = File(directory, "hestia-device-installed.v2")
    val reference = File(installed, "active-ref")
    return File(installed, if (reference.isFile) "record-" + reference.readText() else "record-none")
}
