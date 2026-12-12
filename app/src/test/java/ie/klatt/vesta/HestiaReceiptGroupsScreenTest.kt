package ie.klatt.vesta

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import ie.klatt.vesta.ReceiptGroupFixtures.EvidenceId
import ie.klatt.vesta.ReceiptGroupFixtures.Reference
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.SecondId
import java.math.BigDecimal
import org.junit.Assert.assertEquals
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
class HestiaReceiptGroupsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val events = mutableListOf<String>()
    private val state = mutableStateOf(HestiaReceiptInboxUi())
    private val receipt = HestiaReceiptInboxSummary(
        id = FirstId,
        status = HestiaReceiptInboxStatus.Confirmed,
        rawShopName = "Fixture shop",
        receiptDate = "2030-04-04",
        group = Reference,
    )
    private val actions = HestiaReceiptGroupsActions(
        onOpenList = { events += "list" },
        onCloseList = { events += "close list" },
        onRefresh = { events += "refresh" },
        onLoadMore = { events += "more" },
        onSelect = { events += "select $it" },
        onCloseReceipt = { events += "close receipt" },
        onOpenGroup = { events += "group ${it.id}" },
        onCloseGroup = { events += "close group" },
    )

    @Test
    fun groupedReceiptsAreMarkedOnlyWhenGroupsAreOffered() {
        val queue = HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Loaded(listOf(receipt, receipt.copy(id = SecondId, group = null))))
        show(queue)
        compose.onNodeWithText("In group").assertDoesNotExist()
        compose.onNodeWithText("Receipt groups").assertDoesNotExist()

        change(queue.copy(groups = HestiaReceiptGroupsUi()))
        compose.onNodeWithText("In group").assertIsDisplayed()
        compose.onNode(hasText("In group") and hasContentDescription("Receipts: 2")).assertIsDisplayed()
        compose.onNodeWithText("Receipt groups").performClick()
        // In the list the badge is part of the row, which opens the receipt.
        compose.onNodeWithText("In group").performClick()
        assertEvents("list", "select inbox $FirstId")
    }

    @Test
    fun theBadgeOnAReceiptOpensItsGroupAndComesBack() {
        val open = HestiaReceiptInboxUi(
            selection = HestiaReceiptInboxSelection(receipt, HestiaReceiptInboxDetail(receipt)),
            groups = HestiaReceiptGroupsUi(),
        )
        show(open)
        compose.onNode(hasText("In group") and hasClickAction()).performClick()
        assertEvents("group $FirstId")

        change(open.copy(groups = HestiaReceiptGroupsUi(sheet = HestiaReceiptGroupSheet(receipt))))
        compose.onNodeWithText("Group").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEvents("group $FirstId", "close group", "close group")

        // Another receipt's group never covers this one.
        change(open.copy(groups = HestiaReceiptGroupsUi(sheet = HestiaReceiptGroupSheet(receipt.copy(id = SecondId)))))
        compose.onNodeWithText("Group").assertDoesNotExist()
        compose.onNodeWithText("In group").assertIsDisplayed()
        change(open.copy(selection = open.selection?.copy(saving = true)))
        compose.onNode(hasText("In group") and hasClickAction()).assertIsNotEnabled()
        change(open.copy(groups = null))
        compose.onNodeWithText("In group").assertDoesNotExist()
    }

    @Test
    fun theGroupShowsItsContentsAndLeavesOutAMissingPayment() {
        val group = HestiaReceiptGroup(
            members = listOf(
                HestiaReceiptGroupMember(FirstId, "Fixture shop", "2030-04-04", BigDecimal("14.50"), "USD"),
                HestiaReceiptGroupMember(SecondId, amount = BigDecimal("-4.25"), currency = "USD"),
            ),
            evidence = HestiaReceiptGroupMember(EvidenceId, "Fixture gateway", amount = BigDecimal("7.5")),
            payment = HestiaReceiptGroupPayment("Fixture bank", "2030-04-06", "-10.25", "USD"),
        )
        show(sheet(HestiaReceiptGroupSheet(receipt, group)))
        listOf(
            "Receipts", "Total", "$10.25", "Fixture shop", "2030-04-04", "$14.50", "Unknown merchant", "-$4.25",
            "Payment evidence", "Fixture gateway", "7.5", "Bank transaction", "Fixture bank", "2030-04-06",
            "Booked amount", "-10.25 USD",
        ).forEach { compose.onNode(hasText(it), useUnmergedTree = true).assertIsDisplayed() }

        change(sheet(HestiaReceiptGroupSheet(receipt, group.copy(payment = null, evidence = null, partial = true))))
        listOf("Bank transaction", "Payment evidence", "Total").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        change(sheet(HestiaReceiptGroupSheet(receipt, group.copy(payment = HestiaReceiptGroupPayment("Fixture bank")))))
        compose.onNodeWithText("Fixture bank").assertIsDisplayed()
        compose.onNodeWithText("Booked amount").assertDoesNotExist()
    }

    @Test
    fun aGroupThatCannotBeShownSaysWhy() {
        val messages = mapOf(
            HestiaReceiptGroupFailure.NoAccess to "You don’t have access to this receipt group.",
            HestiaReceiptGroupFailure.Empty to "This group is empty or no longer exists.",
            HestiaReceiptGroupFailure.Changed to "This group changed. Refresh the receipt list, then open it again.",
            HestiaReceiptGroupFailure.Disabled to "The server owner has not enabled receipts yet.",
            HestiaReceiptGroupFailure.RateLimited to "Too many requests. Try again later.",
            HestiaReceiptGroupFailure.Unavailable to null,
        )
        show(sheet(HestiaReceiptGroupSheet(receipt)))
        for ((failure, message) in messages) {
            change(sheet(HestiaReceiptGroupSheet(receipt, failure = failure)))
            compose.onNodeWithText("Receipt group unavailable").assertIsDisplayed()
            message?.let { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.onAllNodesWithText("Try again").assertCountEquals(if (failure.retryable) 1 else 0)
        }
        compose.onNodeWithText("Try again").performClick()
        assertEvents("group $FirstId")
    }

    @Test
    fun theListOpensSavedReceiptsAndShowsItsStates() {
        val loaded = HestiaReceiptGroupList(listOf(receipt), HestiaReceiptGroupListStatus.Loaded, nextCursor = "more")
        show(list(loaded))
        listOf("Receipt groups", "Fixture shop", "Receipt saved", "In group").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Fixture shop").performClick()
        compose.onNodeWithText("Load more").performClick()
        compose.onNodeWithText("Done").performClick()
        assertEvents("select $FirstId", "more", "close list")

        events.clear()
        change(list(loaded.copy(status = HestiaReceiptGroupListStatus.PageFailed)))
        compose.onNodeWithText("Try again").performClick()
        change(list(loaded.copy(loadingMore = true)))
        compose.onNodeWithText("Load more").assertDoesNotExist()
        change(list(loaded.copy(receipts = emptyList(), refreshing = true, nextCursor = null)))
        compose.onNodeWithText("No receipt groups found").assertDoesNotExist()
        compose.onNodeWithText("Load more").assertDoesNotExist()
        change(list(loaded.copy(status = HestiaReceiptGroupListStatus.Unavailable, nextCursor = null)))
        compose.onNodeWithText("Fixture shop").assertIsDisplayed()
        compose.onNodeWithText("Load more").assertDoesNotExist()
        compose.onNodeWithText("No receipt groups found").assertDoesNotExist()
        compose.onNodeWithText("Receipt group unavailable").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        val denied = HestiaReceiptGroupList(status = HestiaReceiptGroupListStatus.Unavailable, failure = HestiaReceiptGroupFailure.NoAccess)
        change(list(denied))
        compose.onNodeWithText("You don’t have access to this receipt group.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        change(list(denied.copy(failure = HestiaReceiptGroupFailure.Disabled)))
        compose.onNodeWithText("The server owner has not enabled receipts yet.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        change(list(HestiaReceiptGroupList(status = HestiaReceiptGroupListStatus.Loaded)))
        compose.onNodeWithText("No receipt groups found").assertIsDisplayed()

        change(list(loaded.copy(selected = receipt)))
        compose.onNodeWithText("Save receipt").assertDoesNotExist()
        compose.onNode(hasText("In group") and hasClickAction()).performClick()
        compose.onNodeWithText("Done").performClick()
        assertEvents("more", "refresh", "group $FirstId", "close receipt")
        change(list(loaded.copy(selected = receipt.copy(rawShopName = null))))
        compose.onAllNodesWithText("Receipt").assertCountEquals(2)
    }

    @Test
    fun withoutAStoreTheActionsDoNothing() {
        with(HestiaReceiptGroupsActions.of(null)) {
            listOf(onOpenList, onCloseList, onRefresh, onLoadMore, onCloseReceipt, onCloseGroup).forEach { it() }
            onSelect(FirstId)
            onOpenGroup(receipt)
        }
        assertTrue(events.isEmpty())
    }

    private fun sheet(sheet: HestiaReceiptGroupSheet) = HestiaReceiptInboxUi(
        selection = HestiaReceiptInboxSelection(receipt, HestiaReceiptInboxDetail(receipt)),
        groups = HestiaReceiptGroupsUi(sheet = sheet),
    )

    private fun list(list: HestiaReceiptGroupList) = HestiaReceiptInboxUi(groups = HestiaReceiptGroupsUi(list = list))

    private fun show(shown: HestiaReceiptInboxUi) {
        state.value = shown
        val review = HestiaReceiptInboxReviewActions({}, {}, {}, groups = actions)
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, { events += "select inbox $it" }, {}, {}, {}, {}, review)
            }
        }
    }

    private fun change(shown: HestiaReceiptInboxUi) = compose.runOnIdle { state.value = shown }

    private fun assertEvents(vararg expected: String) = compose.runOnIdle { assertEquals(expected.toList(), events) }
}
