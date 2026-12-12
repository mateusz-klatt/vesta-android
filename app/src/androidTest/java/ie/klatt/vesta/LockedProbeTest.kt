package ie.klatt.vesta

import android.app.KeyguardManager
import android.content.ContextWrapper
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LockedProbeTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(target.filesDir, "locked-probe").apply { mkdirs() }
    private val store = HestiaDeviceCredentialStore(object : ContextWrapper(target) {
        override fun getNoBackupFilesDir(): File = directory
    })

    @Test
    fun save(): Unit = runBlocking {
        directory.listFiles()?.forEach { it.delete() }
        val session = HestiaSession(checkNotNull(HestiaOrigin.parse("https://house.example.test")), "test-owner", "fixture-installation-token")
        val reply = Json.parseToJsonElement("""
            {"token":"fixture-device-token","token_id":"test-slot","scope":"receipts",
               "actor":"test-owner","owner":"test-owner","owner_key":"${"a".repeat(43)}",
               "issued_permissions":["budget.receipts.add"],"expires_at":"2099-01-02T00:00:00Z"}
        """.trimIndent()).jsonObject
        assertEquals(HestiaDeviceCredentialSave.Saved, store.saveIfEmpty(checkNotNull(HestiaDeviceCredential.fromExchange(session, reply))))
        report("save")
    }

    @Test
    fun read(): Unit = runBlocking { report("read") }

    private suspend fun report(step: String) {
        val locked = target.getSystemService(KeyguardManager::class.java).isDeviceLocked
        val before = File(directory, "hestia-device-credential.v1").readBytes()[0]
        val read = store.readInstalled()
        val after = File(directory, "hestia-device-credential.v1").readBytes()[0]
        val result = if (read is HestiaDeviceCredentialRead.Found) "Found(${read.credential.token})" else read.toString()
        Log.i("LockedProbe", "$step deviceLocked=$locked format=$before->$after result=$result")
    }
}
