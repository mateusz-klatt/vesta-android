package ie.klatt.vesta

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HestiaInstallationSessionKeystoreTest {
    @Test
    fun productionKeystoreRoundTripsInstallationSessionAndFencesClears(): Unit = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(target.cacheDir.toPath(), "vesta-installation-session-").toFile()
        val isolated = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
        }
        try {
            val origin = checkNotNull(HestiaOrigin.parse("https://session.example.test"))
            val otherOrigin = checkNotNull(HestiaOrigin.parse("https://other-session.example.test"))
            val first = HestiaSession(origin, "synthetic-user", "synthetic-installation-bearer")
            val replacement = HestiaSession(origin, first.user, "synthetic-replacement-bearer")
            val store = HestiaInstallationSessionStore(isolated)
            assertEquals(HestiaInstallationSessionRead.Missing, store.read())
            assertTrue(store.save(first))
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertTrue(keyStore.containsAlias("vesta.hestia.installation-session.v1"))

            val reopened = HestiaInstallationSessionStore(isolated)
            val restored = (reopened.read() as HestiaInstallationSessionRead.Found).session
            assertEquals(first.origin, restored.origin)
            assertEquals(first.user, restored.user)
            assertEquals(first.bearerToken, restored.bearerToken)

            assertTrue(reopened.save(replacement))
            val wrongSessions = listOf(
                first,
                HestiaSession(otherOrigin, replacement.user, replacement.bearerToken),
                HestiaSession(origin, "other-synthetic-user", replacement.bearerToken),
            )
            for (wrong in wrongSessions) {
                assertEquals(HestiaInstallationSessionRemoval.DifferentSession, store.clearIfCurrent(wrong))
            }
            val stillSaved = (reopened.read() as HestiaInstallationSessionRead.Found).session
            assertEquals(replacement.origin, stillSaved.origin)
            assertEquals(replacement.user, stillSaved.user)
            assertEquals(replacement.bearerToken, stillSaved.bearerToken)
            assertEquals(HestiaInstallationSessionRemoval.Cleared, reopened.clearIfCurrent(replacement))
            assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        } finally {
            directory.deleteRecursively()
        }
    }
}
