package ie.klatt.vesta

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaHomeTopBarTest {
    @get:Rule val compose = createComposeRule()

    private val clicked = mutableListOf<HomeAction>()

    private val iosOrder = listOf("Review receipts", "Budget", "Add receipt", "Calendar", "Settings")

    @Test
    fun titleIsRoomsAndActionsFollowIosOrderAsEnabledIconButtons() {
        show(width = 480)

        compose.onNodeWithText("Rooms").assertIsDisplayed()
        assertEquals(iosOrder, actionDescriptions())
        for (label in iosOrder) compose.onNodeWithContentDescription(label).assertIsDisplayed().assertIsEnabled()
        compose.onAllNodesWithContentDescription("More actions").assertCountEquals(0)
    }

    @Test
    fun eachActionInvokesItsOwnHandler() {
        show(width = 480)

        for (label in iosOrder) compose.onNodeWithContentDescription(label).performClick()

        assertEquals(HomeAction.entries - HomeAction.PairDevice - HomeAction.Alarm, clicked)
    }

    @Test
    fun pairDeviceTakesTheAddReceiptSlotOnlyWhileAddingIsUnavailable() {
        assertEquals(
            listOf(HomeAction.Budget, HomeAction.PairDevice, HomeAction.Calendar, HomeAction.Settings),
            actions(canReadBudget = true, calendarAvailable = true, canPairDevice = true).map { it.action },
        )
        assertEquals(
            listOf(HomeAction.AddReceipt, HomeAction.Settings),
            actions(canAddReceipt = true, canPairDevice = true).map { it.action },
        )
        assertEquals(listOf(HomeAction.Settings), actions(canPairDevice = false).map { it.action })
    }

    @Test
    fun pairDeviceRendersAsALabelledActionThatInvokesItsHandler() {
        show(width = 480, items = actions(canPairDevice = true))

        assertEquals(listOf("Pair device", "Settings"), actionDescriptions())
        compose.onNodeWithContentDescription("Pair device").assertIsEnabled().performClick()
        assertEquals(listOf(HomeAction.PairDevice), clicked)
    }

    @Test
    fun hiddenActionsAreOmittedWithoutReorderingTheRest() {
        assertEquals(listOf(HomeAction.Settings), actions().map { it.action })
        assertEquals(
            listOf(HomeAction.ReviewReceipts, HomeAction.Settings),
            actions(canReviewReceipts = true).map { it.action },
        )
        assertEquals(
            listOf(HomeAction.Budget, HomeAction.Settings),
            actions(canReadBudget = true).map { it.action },
        )
        assertEquals(
            listOf(HomeAction.AddReceipt, HomeAction.Settings),
            actions(canAddReceipt = true).map { it.action },
        )
        assertEquals(
            listOf(HomeAction.Calendar, HomeAction.Settings),
            actions(calendarAvailable = true).map { it.action },
        )
    }

    @Test
    fun hiddenActionsDoNotRenderAnIconButton() {
        show(width = 480, items = actions(canReviewReceipts = true, calendarAvailable = true))

        assertEquals(listOf("Review receipts", "Calendar", "Settings"), actionDescriptions())
    }

    @Test
    fun narrowWidthMovesTheLastActionsIntoAnOrderedOverflowMenu() {
        show(width = 240)

        assertEquals(listOf("Review receipts", "Budget", "More actions"), actionDescriptions())
        compose.onNodeWithContentDescription("Add receipt").assertDoesNotExist()

        compose.onNodeWithContentDescription("More actions").performClick()
        assertEquals(listOf("Add receipt", "Calendar", "Settings"), menuRows())
        compose.onAllNodes(hasText("Calendar") and hasAnyAncestor(isPopup())).onFirst().performClick()

        assertEquals(listOf(HomeAction.Calendar), clicked)
        assertEquals(emptyList<String>(), menuRows())
    }

    @Test
    fun overflowFollowsTheMeasuredTitleAndFontScale() {
        val case = mutableStateOf(Case("en", 1f, 344))
        compose.setContent { Localized(case.value) { Box(Modifier.width(case.value.width.dp)) { HestiaHomeTopBar(allActions()) } } }

        val cases = listOf(
            Case("en", 1f, 344, expectOverflow = false),
            Case("es", 1f, 360, expectOverflow = true),
            Case("en", 2f, 360, expectOverflow = true),
            Case("es", 1f, 420, expectOverflow = false),
            Case("en", 1f, 200, expectOverflow = true),
        )
        for (c in cases) {
            compose.runOnIdle { case.value = c }
            compose.waitForIdle()
            val descriptions = actionDescriptions()
            val more = localizedMore(c)
            assertEquals("$c", c.expectOverflow, more in descriptions)
            if (!c.expectOverflow) assertEquals("$c", 5, descriptions.size)
            val title = compose.onAllNodes(hasText(localizedRooms(c))).onFirst()
            val layout = mutableListOf<TextLayoutResult>()
            title.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layout)
            assertEquals("$c", 1, layout.single().lineCount)
            assertFalse("$c", layout.single().isLineEllipsized(0))
        }
    }

    @Test
    fun titleEllipsizesInsteadOfWrappingWhenNoActionFits() {
        val case = Case("es", 2f, 120, expectOverflow = true)
        compose.setContent { Localized(case) { Box(Modifier.width(120.dp)) { HestiaHomeTopBar(allActions()) } } }

        assertEquals(listOf(localizedMore(case)), actionDescriptions())
        val layout = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Habitaciones", substring = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action?.invoke(layout)
        assertEquals(1, layout.single().lineCount)
    }

    @Test
    fun inlineActionCountKeepsTheLargestPrefixAndReservesTheOverflowSlot() {
        assertEquals(5, inlineActionCount(240, actionPx = 48, total = 5))
        assertEquals(3, inlineActionCount(240, actionPx = 48, total = 3))
        assertEquals(3, inlineActionCount(192, actionPx = 48, total = 5))
        assertEquals(2, inlineActionCount(191, actionPx = 48, total = 5))
        assertEquals(0, inlineActionCount(40, actionPx = 48, total = 5))
        assertEquals(0, inlineActionCount(-10, actionPx = 48, total = 5))
        assertEquals(1, inlineActionCount(48, actionPx = 48, total = 1))
        assertEquals(0, inlineActionCount(100, actionPx = 0, total = 5))
    }

    @Test
    fun chromeIsRoundedPerElementAtFractionalDensity() {
        // 420 dpi: 12dp -> 31.5 -> 32px, each 4dp -> 10.5 -> 11px; 32 + 3 * 11 = 65px (not round(28 * 2.625) = 74 or 63).
        val density = Density(2.625f)
        assertEquals(65, density.homeBarChromePx())
        val actionPx = with(density) { 48.dp.roundToPx() } // 126
        // Exactly five actions fit with zero slack; one pixel less must overflow (4 inline + overflow button).
        assertEquals(5, inlineActionCount(5 * actionPx, actionPx, total = 5))
        assertEquals(3, inlineActionCount(5 * actionPx - 1, actionPx, total = 5))
    }

    private data class Case(val tag: String, val fontScale: Float, val width: Int, val expectOverflow: Boolean = false)

    @Composable
    private fun Localized(case: Case, content: @Composable () -> Unit) {
        val base = LocalContext.current
        val config = Configuration(LocalConfiguration.current).apply {
            setLocale(Locale.forLanguageTag(case.tag))
            fontScale = case.fontScale
        }
        val context = base.createConfigurationContext(config)
        val density = Density(context.resources.displayMetrics.density, case.fontScale)
        CompositionLocalProvider(
            LocalContext provides context,
            LocalResources provides context.resources,
            LocalConfiguration provides config,
            LocalDensity provides density,
        ) { MaterialTheme(content = content) }
    }

    private fun localized(case: Case, res: Int): String {
        val config = Configuration(RuntimeEnvironment.getApplication().resources.configuration)
            .apply { setLocale(Locale.forLanguageTag(case.tag)) }
        return RuntimeEnvironment.getApplication().createConfigurationContext(config).getString(res)
    }

    private fun localizedMore(case: Case) = localized(case, R.string.hestia_home_more_actions)

    private fun localizedRooms(case: Case) = localized(case, R.string.hestia_rooms)

    private fun menuRows() = compose.onAllNodes(hasClickAction() and hasAnyAncestor(isPopup())).fetchSemanticsNodes().map {
        it.config[SemanticsProperties.Text].single().text
    }

    private fun actionDescriptions() = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().map {
        it.config[SemanticsProperties.ContentDescription].single()
    }

    private fun actions(
        canReviewReceipts: Boolean = false,
        canReadBudget: Boolean = false,
        canAddReceipt: Boolean = false,
        calendarAvailable: Boolean = false,
        canPairDevice: Boolean = false,
    ) = homeToolbarItems(
        canReviewReceipts, canReadBudget, canAddReceipt, calendarAvailable,
        onReviewReceipts = { clicked += HomeAction.ReviewReceipts },
        onBudget = { clicked += HomeAction.Budget },
        onAddReceipt = { clicked += HomeAction.AddReceipt },
        onCalendar = { clicked += HomeAction.Calendar },
        onSettings = { clicked += HomeAction.Settings },
        canPairDevice = canPairDevice,
        onPairDevice = { clicked += HomeAction.PairDevice },
    )

    private fun allActions() = actions(true, true, true, true)

    private fun show(
        width: Int,
        items: List<HomeToolbarItem> = allActions(),
    ) = compose.setContent {
        MaterialTheme { Box(Modifier.width(width.dp)) { HestiaHomeTopBar(items) } }
    }
}
