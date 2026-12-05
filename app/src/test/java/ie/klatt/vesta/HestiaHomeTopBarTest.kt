package ie.klatt.vesta

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

        assertEquals(HomeAction.entries, clicked)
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
        show(width = 280)

        assertEquals(listOf("Review receipts", "Budget", "More actions"), actionDescriptions())
        compose.onNodeWithContentDescription("Add receipt").assertDoesNotExist()

        compose.onNodeWithContentDescription("More actions").performClick()
        for (label in listOf("Add receipt", "Calendar", "Settings")) compose.onNodeWithText(label).assertIsDisplayed()
        compose.onNodeWithText("Calendar").performClick()

        assertEquals(listOf(HomeAction.Calendar), clicked)
        compose.onNodeWithText("Calendar").assertDoesNotExist()
    }

    @Test
    fun overflowOnlyAppearsWhenFiveActionsDoNotFit() {
        assertEquals(5, inlineActionCount(360.dp, total = 5))
        assertEquals(3, inlineActionCount(280.dp, total = 3))
        assertEquals(3, inlineActionCount(320.dp, total = 5))
        assertEquals(2, inlineActionCount(280.dp, total = 5))
        assertEquals(0, inlineActionCount(100.dp, total = 5))
    }

    private fun actionDescriptions() = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().map {
        it.config[SemanticsProperties.ContentDescription].single()
    }

    private fun actions(
        canReviewReceipts: Boolean = false,
        canReadBudget: Boolean = false,
        canAddReceipt: Boolean = false,
        calendarAvailable: Boolean = false,
    ) = homeToolbarItems(
        canReviewReceipts, canReadBudget, canAddReceipt, calendarAvailable,
        onReviewReceipts = { clicked += HomeAction.ReviewReceipts },
        onBudget = { clicked += HomeAction.Budget },
        onAddReceipt = { clicked += HomeAction.AddReceipt },
        onCalendar = { clicked += HomeAction.Calendar },
        onSettings = { clicked += HomeAction.Settings },
    )

    private fun show(
        width: Int,
        items: List<HomeToolbarItem> = actions(true, true, true, true),
    ) = compose.setContent {
        MaterialTheme { Box(Modifier.width(width.dp)) { HestiaHomeTopBar(items) } }
    }
}
