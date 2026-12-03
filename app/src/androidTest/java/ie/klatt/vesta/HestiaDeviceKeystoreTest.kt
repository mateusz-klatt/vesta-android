package ie.klatt.vesta

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HestiaDeviceKeystoreTest {
    @Test
    fun androidKeystorePersistsAndClearsAnIsolatedCredential(): Unit = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(target.cacheDir.toPath(), "vesta-keystore-").toFile()
        val isolated = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
        }
        try {
            val origin = checkNotNull(HestiaOrigin.parse("https://house.example.test"))
            val session = HestiaSession(origin, "test-owner", "fixture-installation-token")
            val reply = Json.parseToJsonElement("""
                {"token":"fixture-device-token","token_id":"test-slot","scope":"receipts",
                   "actor":"test-owner","owner":"test-owner","owner_key":"${"a".repeat(43)}",
                   "issued_permissions":["budget.receipts.add"],"expires_at":"2099-01-02T00:00:00Z"}
            """.trimIndent()).jsonObject
            val credential = checkNotNull(HestiaDeviceCredential.fromExchange(session, reply))
            val store = HestiaDeviceCredentialStore(isolated)

            assertEquals(HestiaDeviceCredentialAvailability.Empty, store.availability(verifyWritable = true))
            assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(credential))
            val reopened = HestiaDeviceCredentialStore(isolated)
            val restored = reopened.read(origin, session.user) as HestiaDeviceCredentialRead.Found
            assertEquals(credential.token, restored.credential.token)
            assertEquals(credential.tokenId, restored.credential.tokenId)
            assertEquals(HestiaDeviceCredentialRemoval.Cleared, reopened.clearIfCurrent(restored.credential))
            assertEquals(HestiaDeviceCredentialRead.Missing, store.read(origin, session.user))
        } finally {
            directory.deleteRecursively()
        }
    }
}
