package ie.klatt.vesta

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS")
class DisplaySettingsScreenTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun resetDisplaySettings() {
        val settings = DisplaySettings(context)
        settings.temperature = TemperatureScale.Celsius
        settings.language = null
    }

    @Test
    fun unitSelectionUpdatesTheScreenAndPersistsAcrossInstances() {
        val actions = mutableListOf<String>()
        showScreen(actions)

        compose.onNodeWithText("Celsius (°C)").assertIsDisplayed()
        compose.onNodeWithText("Temperature").performClick()
        compose.onNodeWithText("Fahrenheit (°F)").performClick().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(TemperatureScale.Fahrenheit, DisplaySettings(context).temperature)
        }

        compose.onNodeWithText("Language").performClick()
        compose.onNodeWithText("العربية").assertIsDisplayed()
        compose.onAllNodesWithText("System")[1].performClick()
        compose.onNodeWithText("Language").assertIsDisplayed()

        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Change server").performClick()
        compose.onNodeWithText("Disconnect").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("done", "server", "sign out"), actions) }
    }

    @Test
    fun appLanguageUsesTheManifestLocaleListAndSupportsReturningToTheSystemLanguage() {
        val settings = DisplaySettings(context)
        val tags = settings.languages.map(Locale::toLanguageTag)
        assertEquals(45, tags.toSet().size)
        val traditionalChinese = settings.languages.single { it.toLanguageTag() == "zh-Hant" }

        settings.language = traditionalChinese
        assertEquals(traditionalChinese, DisplaySettings(context).language)
        settings.language = null
        assertNull(DisplaySettings(context).language)
    }

    private fun showScreen(actions: MutableList<String>) {
        val home = HestiaConnectionPage.Home(
            origin = checkNotNull(HestiaOrigin.parse("https://hestia.example")),
            identity = HestiaIdentity.AuthenticationOff,
            summary = HestiaHomeSummary(total = 0, confirmed = 0, unknown = 0, mode = null),
        )
        compose.setContent {
            MaterialTheme {
                DisplaySettingsScreen(
                    page = home,
                    onDone = { actions += "done" },
                    onChangeServer = { actions += "server" },
                    onSignOut = { actions += "sign out" },
                )
            }
        }
    }
}
