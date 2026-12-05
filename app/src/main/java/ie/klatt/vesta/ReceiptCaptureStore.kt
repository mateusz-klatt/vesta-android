package ie.klatt.vesta

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Private camera files owned by one app process. */
internal class ReceiptCaptureStore {
    private val processPrefix = "receipt-${UUID.randomUUID().toString().replace("-", "")}-"
    private val adopted = mutableSetOf<String>()

    fun createCapture(directory: File): File {
        directory.mkdirs()
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("Could not create receipt capture directory")
        }
        return File.createTempFile(processPrefix, ".jpg", directory)
    }

    @Synchronized
    fun removeAbandonedCaptures(directory: File, pendingName: String?, stagedNames: Collection<String> = emptyList()) {
        (stagedNames + listOfNotNull(pendingName)).filter(::isCaptureName).forEach(adopted::add)

        val files = try {
            if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return
            directory.listFiles() ?: return
        } catch (_: SecurityException) {
            return
        }
        for (file in files) {
            val name = file.name
            if (!isCaptureName(name) || name.startsWith(processPrefix) || name in adopted) continue
            try {
                if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) file.delete()
            } catch (_: SecurityException) {
                // Cache reclamation is best effort. A file can become inaccessible mid-sweep.
            }
        }
    }

    companion object {
        private val captureName = Regex("receipt-(?:[0-9a-f]{32}-)?[0-9]{1,20}\\.jpg")

        fun isCaptureName(name: String): Boolean = captureName.matches(name)
    }
}
