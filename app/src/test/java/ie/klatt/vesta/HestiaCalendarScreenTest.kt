package ie.klatt.vesta

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaCalendarScreenTest {
    @get:Rule val compose = createComposeRule()

    private val today = LocalDate.of(2030, 4, 4)
    private val zone = ZoneId.of("Europe/Paris")

    @Test
    fun rendersLocalizedAgendaRowsAndKeepsTheOriginalEventText() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, "24")
        val tomorrow = today.plusDays(1)
        val later = today.plusDays(2)
        val allDay = event("one", " ", HestiaAgendaTime.AllDay(today), HestiaAgendaTime.AllDay(tomorrow))
        val timed = event(
            id = "two",
            summary = "Team call",
            start = HestiaAgendaTime.Timed(Instant.parse("2030-04-05T07:15:00Z")),
            end = HestiaAgendaTime.Timed(Instant.parse("2030-04-05T07:45:00Z")),
        ).copy(location = "Meeting room", status = HestiaAgendaStatus.Tentative)
        val reminderStart = HestiaAgendaTime.Timed(Instant.parse("2030-04-06T14:00:00Z"))
        val reminder = event("three", "Reminder", reminderStart, reminderStart)
        val days = listOf(
            HestiaAgendaDay(today, listOf(allDay)),
            HestiaAgendaDay(tomorrow, listOf(timed)),
            HestiaAgendaDay(later, listOf(reminder)),
        )
        val state = HestiaCalendarUi(today, zone, HestiaCalendarContent.Loaded(days, truncated = true))
        compose.setContent {
            MaterialTheme { HestiaCalendarScreen(state, {}, {}, {}) }
        }

        listOf(
            "Agenda", "Today", "(No title)", "All day", "Tomorrow", "Team call",
            "Meeting room", "09:15 – 09:45", "Tentative", "Saturday, Apr 6", "Reminder", "16:00",
            "Some events are not shown because the result was truncated.",
        ).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithContentDescription("Group").assertDoesNotExist()
    }

    @Test
    fun routesGroupChoicePullToRefreshAndDone() {
        val groups = listOf("Personal", "School")
        val state = mutableStateOf(
            HestiaCalendarUi(today, zone, HestiaCalendarContent.Loaded(emptyList(), truncated = false), groups),
        )
        val groupChanges = mutableListOf<String?>()
        var refreshCount = 0
        var closed = false
        compose.setContent {
            MaterialTheme {
                HestiaCalendarScreen(
                    state = state.value,
                    onGroupChanged = {
                        groupChanges.add(it)
                        state.value = state.value.copy(selectedGroup = it)
                    },
                    onRefresh = { refreshCount++ },
                    onClose = { closed = true },
                )
            }
        }

        compose.onNodeWithContentDescription("Group").performClick()
        compose.onNodeWithText("Personal").assertIsSelected()
        compose.onNodeWithText("School").performClick()
        compose.onNodeWithContentDescription("Group").performClick()
        compose.onNodeWithText("School").assertIsSelected()
        compose.onNodeWithText("Personal").performClick()
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.onNodeWithText("No upcoming events").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            assertEquals(listOf("School", null), groupChanges)
            assertEquals(1, refreshCount)
            assertTrue(closed)
        }
    }

    @Test
    fun distinguishesDisabledUnavailableAndFailedCalendarStates() {
        val state = mutableStateOf(HestiaCalendarUi(today, zone))
        var refreshed = 0
        compose.setContent {
            MaterialTheme { HestiaCalendarScreen(state.value, {}, { refreshed++ }, {}) }
        }

        compose.runOnIdle { state.value = state.value.copy(content = HestiaCalendarContent.Disabled) }
        compose.onNodeWithText("Calendars are off in hestia").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(content = HestiaCalendarContent.Unavailable) }
        compose.onNodeWithText("Calendars are unavailable right now").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(content = HestiaCalendarContent.Failed(R.string.hestia_invalid_response))
        }
        compose.onNodeWithText("Couldn’t load agenda").assertIsDisplayed()
        compose.onNodeWithText("Hestia returned an unexpected response.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, refreshed) }
    }

    @Test
    fun germanLargeTextCalendarTitleFitsWithoutEllipsis() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(base.resources.configuration).apply {
            setLocale(Locale.GERMANY)
            fontScale = 2f
        }
        val context = base.createConfigurationContext(config)
        val density = Density(context.resources.displayMetrics.density, 2f)
        val title = context.getString(R.string.hestia_calendar_title)
        assertEquals("Terminübersicht", title)
        val state = HestiaCalendarUi(
            today, zone, HestiaCalendarContent.Loaded(emptyList(), truncated = false), listOf("Persönlich", "Schule"),
        )
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides context,
                LocalResources provides context.resources,
                LocalConfiguration provides config,
                LocalDensity provides density,
            ) {
                MaterialTheme { Box(Modifier.width(360.dp)) { HestiaCalendarScreen(state, {}, {}, {}) } }
            }
        }

        val layouts = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertEquals(1, layouts.size)
        assertFalse("Expected '$title' to fit without ellipsis", layouts.single().hasVisualOverflow)
    }

    private fun event(
        id: String,
        summary: String,
        start: HestiaAgendaTime,
        end: HestiaAgendaTime,
    ) = HestiaAgendaOccurrence(
        id = id,
        eventId = id,
        revision = 1,
        group = "Personal",
        summary = summary,
        location = "",
        start = start,
        end = end,
        status = HestiaAgendaStatus.Confirmed,
        recurrenceId = null,
    )
}
