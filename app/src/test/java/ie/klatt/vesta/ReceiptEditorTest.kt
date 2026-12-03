package ie.klatt.vesta

import android.app.Application

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import com.google.mlkit.common.MlKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp", application = ReceiptEditorTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptEditorTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun recognizedTextIsEditableAndItsCorrectionsSurviveAPendingPhotoPicker() {
        compose.onNodeWithText("Server address").assertIsDisplayed()
        compose.onNodeWithText("Scan receipt").performClick()
        val scan = viewModel()
        compose.runOnIdle {
            scan.editText("No receipt yet")
            assertNull(scan.ui.text)
        }
        editor().assertDoesNotExist()

        compose.runOnIdle { scan.onTextRecognized("Cofee 4.00") }
        editor().assertIsEnabled().assertTextContains("Cofee 4.00")
        editor().performTextReplacement("Coffee 4.00")
        editor().assertTextContains("Coffee 4.00")
        compose.runOnIdle {
            assertEquals("Coffee 4.00", scan.ui.text)
            assertTrue(scan.preparePhotoPicker())
            scan.editText("Edit while waiting")
            assertEquals("Coffee 4.00", scan.ui.text)
        }
        compose.onNodeWithText("Coffee 4.00").assertIsNotEnabled()

        compose.runOnIdle { scan.onPhotoPicked(null) }
        editor().assertIsEnabled().assertTextContains("Coffee 4.00")

        val message = compose.activity.getString(R.string.receipt_no_text)
        compose.runOnIdle { scan.onTextRecognized(" \n ") }
        compose.onNodeWithText(message).assertIsDisplayed()
        editor().assertDoesNotExist()
    }

    @Test
    fun returnsToHestiaWhenAnInMemoryAddRouteLosesItsPairedSession() {
        val scan = viewModel()
        compose.runOnIdle {
            scan.beginSubmission(7L)
            scan.onTextRecognized("Sample private receipt")
        }
        compose.onNodeWithText("Server address").assertIsDisplayed()
        compose.onNodeWithText("Paste text").assertDoesNotExist()
        compose.onNodeWithText("Sample private receipt").assertDoesNotExist()
        compose.runOnIdle { assertNull(scan.submissionGeneration) }
    }

    @Test
    fun retainsOfflineScannerAcrossActivityRecreation() {
        compose.onNodeWithText("Scan receipt").performClick()
        val scan = viewModel()
        compose.runOnIdle { scan.onTextRecognized("Fixture text") }
        compose.activityRule.scenario.recreate()
        editor().assertTextContains("Fixture text")
        assertSame(scan, viewModel())
    }

    private fun viewModel(): ReceiptScanViewModel {
        val activity = compose.activity
        return compose.runOnIdle { ViewModelProvider(activity)[ReceiptScanViewModel::class.java] }
    }

    private fun editor() = compose.onNode(hasSetTextAction())
}

class ReceiptEditorTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // The JVM harness can retain ML Kit's singleton between test applications.
        try {
            MlKit.initialize(this)
        } catch (failure: IllegalStateException) {
            if (failure.message != "MlKitContext is already initialized") throw failure
        }
    }
}
