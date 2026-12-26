package ie.klatt.vesta

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    private val iosOrder = listOf("Review receipts", "Budget", "Add receipt", "Alarm", "Calendar", "Settings")

    @Test
    fun titleIsRoomsAndActionsFollowIosOrderAsEnabledIconButtons() {
        show(width = 480)

        compose.onNodeWithText("Rooms").assertIsDisplayed()
        assertInlineActions(iosOrder)
    }

    @Test
    fun eachActionInvokesItsOwnHandler() {
        show(width = 480)

        for (label in iosOrder) compose.onNodeWithContentDescription(label).performClick()

        assertEquals(HomeAction.entries - HomeAction.PairDevice, clicked)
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
    fun pairDeviceRendersInTheThirdSlotAndInvokesItsHandler() {
        show(width = 360, items = actions(true, true, false, true, canPairDevice = true, canViewAlarm = true))

        assertInlineActions(listOf("Review receipts", "Budget", "Pair phone", "Alarm", "Calendar", "Settings"))
        compose.onNodeWithContentDescription("Pair phone").assertIsEnabled().performClick()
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
    fun veryNarrowWidthKeepsAllActionsInTheScrollableRow() {
        show(width = 240)

        assertEquals(iosOrder, actionDescriptions())
        compose.onAllNodes(isPopup()).assertCountEquals(0)
        compose.onNodeWithContentDescription("Settings").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf(HomeAction.Settings), clicked)
    }

    @Test
    fun allSixActionsFitAt360DpWithLargeTextAndTranslatedTitle() {
        val case = mutableStateOf(Case("en", 1f))
        compose.setContent {
            Localized(case.value) { Box(Modifier.width(360.dp)) { HestiaHomeTopBar(allActions()) } }
        }

        for (c in listOf(Case("en", 1f), Case("en", 2f), Case("es", 2f))) {
            compose.runOnIdle { case.value = c }
            compose.onNodeWithText(localized(c, R.string.hestia_rooms)).assertIsDisplayed()
            assertInlineActions((HomeAction.entries - HomeAction.PairDevice).map { localized(c, it.label) })
        }
    }

    @Test
    fun rightToLeftMirrorsTheActionOrder() {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme { Box(Modifier.width(360.dp)) { HestiaHomeTopBar(allActions()) } }
            }
        }

        val bounds = iosOrder.map {
            compose.onNodeWithContentDescription(it).assertIsDisplayed().getUnclippedBoundsInRoot()
        }
        bounds.zipWithNext().forEach { (first, second) -> assertTrue(second.right <= first.left) }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun collapsedTopBarAt360DpShowsAllSixActionsAndMeasuresTitleFit() {
        var behaviorRef: androidx.compose.material3.TopAppBarScrollBehavior? = null
        compose.setContent {
            MaterialTheme {
                val behavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
                behaviorRef = behavior
                Box(Modifier.width(360.dp)) { HestiaHomeTopBar(allActions(), scrollBehavior = behavior) }
            }
        }
        compose.runOnIdle {
            val state = checkNotNull(behaviorRef).state
            assertTrue("Expected collapsible top bar, limit=${state.heightOffsetLimit}", state.heightOffsetLimit < 0f)
            state.heightOffset = state.heightOffsetLimit
        }
        compose.waitForIdle()

        assertInlineActions(iosOrder)
        compose.runOnIdle {
            assertTrue("Expected collapsed top bar", checkNotNull(behaviorRef).state.collapsedFraction > 0.99f)
        }
        val titleNode = compose.onNodeWithText("Rooms").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        titleNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertEquals(1, layouts.size)
        val titleBounds = titleNode.getUnclippedBoundsInRoot()
        val firstAction = compose.onNodeWithContentDescription(iosOrder.first()).getUnclippedBoundsInRoot()
        assertTrue(
            "Collapsed title should share the action bar row: title=$titleBounds firstAction=$firstAction",
            titleBounds.top < firstAction.bottom && titleBounds.bottom > firstAction.top,
        )
        assertTrue(
            "Collapsed title overlaps actions: title=$titleBounds firstAction=$firstAction",
            titleBounds.right <= firstAction.left,
        )
        assertTrue("Collapsed title should measure cleanly: ${layouts.single()}", layouts.single().lineCount == 1)
    }

    private fun assertInlineActions(labels: List<String>) {
        assertEquals(labels, actionDescriptions())
        compose.onAllNodes(isPopup()).assertCountEquals(0)
        val bounds = labels.map { label ->
            compose.onNodeWithContentDescription(label)
                .assertIsDisplayed()
                .assertIsEnabled()
                .getUnclippedBoundsInRoot()
        }
        bounds.forEach {
            assertTrue(it.right - it.left >= 48.dp)
            assertTrue(it.bottom - it.top >= 48.dp)
            assertEquals(bounds.first().top, it.top)
        }
        bounds.zipWithNext().forEach { (left, right) -> assertTrue(left.right <= right.left) }
    }

    private data class Case(val tag: String, val fontScale: Float)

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

    private fun actionDescriptions() = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().map {
        it.config[SemanticsProperties.ContentDescription].single()
    }

    private fun actions(
        canReviewReceipts: Boolean = false,
        canReadBudget: Boolean = false,
        canAddReceipt: Boolean = false,
        calendarAvailable: Boolean = false,
        canPairDevice: Boolean = false,
        canViewAlarm: Boolean = false,
    ) = homeToolbarItems(
        canReviewReceipts, canReadBudget, canAddReceipt, calendarAvailable,
        onReviewReceipts = { clicked += HomeAction.ReviewReceipts },
        onBudget = { clicked += HomeAction.Budget },
        onAddReceipt = { clicked += HomeAction.AddReceipt },
        onCalendar = { clicked += HomeAction.Calendar },
        onSettings = { clicked += HomeAction.Settings },
        canPairDevice = canPairDevice,
        onPairDevice = { clicked += HomeAction.PairDevice },
        canViewAlarm = canViewAlarm,
        onAlarm = { clicked += HomeAction.Alarm },
    )

    private fun allActions() = actions(true, true, true, true, canViewAlarm = true)

    private fun show(
        width: Int,
        items: List<HomeToolbarItem> = allActions(),
    ) = compose.setContent {
        MaterialTheme { Box(Modifier.width(width.dp)) { HestiaHomeTopBar(items) } }
    }
}
