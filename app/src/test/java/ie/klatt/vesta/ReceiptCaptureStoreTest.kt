package ie.klatt.vesta

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReceiptCaptureStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun reclaimsEarlierProcessFilesAndLegacyCaptures() {
        val directory = temporaryFolder.newFolder("receipt-captures")
        val earlier = ReceiptCaptureStore().createCapture(directory)
        val legacy = File(directory, "receipt-123.jpg").apply { createNewFile() }
        val unrelated = File(directory, "receipt-user.jpg").apply { createNewFile() }
        val nested = File(directory, "receipt-456.jpg").apply { mkdir() }
        val outside = temporaryFolder.newFile("receipt-789.jpg")
        val store = ReceiptCaptureStore()
        val current = store.createCapture(directory)

        store.removeAbandonedCaptures(directory, pendingName = null)

        assertFalse(earlier.exists())
        assertFalse(legacy.exists())
        assertTrue(unrelated.isFile)
        assertTrue(nested.isDirectory)
        assertTrue(outside.isFile)
        assertTrue(current.isFile)
    }

    @Test
    fun retainsRestoredCapturesAcrossSubsequentSweepsInTheSameProcess() {
        val directory = temporaryFolder.newFolder("receipt-captures")
        val restored = ReceiptCaptureStore().createCapture(directory)
        val abandoned = File(directory, "receipt-123.jpg").apply { createNewFile() }
        val store = ReceiptCaptureStore()

        store.removeAbandonedCaptures(directory, pendingName = restored.name)
        store.removeAbandonedCaptures(directory, pendingName = null)

        assertTrue(restored.isFile)
        assertFalse(abandoned.exists())
    }

    @Test
    fun retainsRestoredStagedCaptures() {
        val directory = temporaryFolder.newFolder("receipt-captures")
        val earlier = ReceiptCaptureStore()
        val staged = listOf(earlier.createCapture(directory), earlier.createCapture(directory))
        val abandoned = earlier.createCapture(directory)
        val store = ReceiptCaptureStore()

        store.removeAbandonedCaptures(directory, pendingName = null, stagedNames = staged.map(File::getName) + "../x")
        store.removeAbandonedCaptures(directory, pendingName = null)

        assertTrue(staged.all(File::isFile))
        assertFalse(abandoned.exists())
    }

    @Test
    fun ignoresInvalidPendingNamesAndUnavailableDirectories() {
        val directory = temporaryFolder.newFolder("receipt-captures")
        val abandoned = File(directory, "receipt-123.jpg").apply { createNewFile() }
        val notDirectory = temporaryFolder.newFile()
        val store = ReceiptCaptureStore()

        store.removeAbandonedCaptures(notDirectory, pendingName = null)
        store.removeAbandonedCaptures(directory, pendingName = "../${abandoned.name}")

        assertTrue(notDirectory.isFile)
        assertFalse(abandoned.exists())
    }
}
