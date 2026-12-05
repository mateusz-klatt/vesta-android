package ie.klatt.vesta

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.google.mlkit.common.MlKit
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HestiaCameraQrScannerTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aCameraThatCannotBindIsReportedOnceAndReleasedOnExit() {
        try {
            MlKit.initialize(RuntimeEnvironment.getApplication())
        } catch (failure: IllegalStateException) {
            if (failure.message != "MlKitContext is already initialized") throw failure
        }
        val results = mutableListOf<HestiaQrScanResult>()
        var shown by mutableStateOf(true)
        compose.setContent { if (shown) HestiaCameraQrScanner { results += it } }

        // Robolectric has no camera, so CameraX fails to bind after initializing off the main thread.
        compose.waitUntil(timeoutMillis = 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            results.isNotEmpty()
        }
        compose.runOnIdle { shown = false }
        compose.waitForIdle()

        assertEquals(listOf(HestiaQrScanResult.Unavailable), results)
    }
}
