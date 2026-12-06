package ie.klatt.vesta

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HestiaInstallationSessionLocationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val marker = "hestia-installation-sign-out.v1"

    @Test
    fun theSignOutIntentIsKeptInNoBackupStorage() = runTest {
        assertTrue(HestiaInstallationSessionStore(context).beginSignOut(HestiaSignOutDestination.Address))

        assertArrayEquals(byteArrayOf(2), File(context.noBackupFilesDir, marker).readBytes())
        assertFalse(File(context.filesDir, marker).exists())
    }

    @Test
    fun anAppUpdateMovesTheLegacyIntentOutOfBackedUpStorage() = runTest {
        File(context.filesDir, marker).writeBytes(byteArrayOf(1))

        assertEquals(
            HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn),
            HestiaInstallationSessionStore(context).read(),
        )
        assertFalse(File(context.filesDir, marker).exists())
        assertArrayEquals(byteArrayOf(1), File(context.noBackupFilesDir, marker).readBytes())
    }
}
