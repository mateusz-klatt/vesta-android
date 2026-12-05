package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import ie.klatt.vesta.ReceiptReviewFixtures.EntryA
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.SecondId
import ie.klatt.vesta.ReceiptReviewFixtures.candidate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1400dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaReceiptEvidenceScreenTest {
    @get:Rule val compose = createComposeRule()

    private var attaches = 0
    private var confirms = 0
    private var dismissals = 0
    private val retries = mutableListOf<String>()
    private val review = HestiaReceiptInboxReviewActions(
        {}, {}, {},
        evidence = HestiaReceiptEvidenceActions(
            onAttach = { attaches++ }, onConfirm = { confirms++ }, onDismiss = { dismissals++ }, onRetry = { retries += it },
        ),
    )

    @Test
    fun theSuggestionShowsTheTargetAndAsksBeforeAttaching() {
        val state = mutableStateOf(ui(selection()))
        compose.setContent { MaterialTheme { HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, review) } }
        fun show(value: HestiaReceiptInboxUi) = compose.runOnIdle { state.value = value }

        compose.onNodeWithText("Suggested receipt").assertIsDisplayed()
        compose.onNodeWithText("Fixture gateway").assertIsDisplayed()
        compose.onNodeWithText("2030-04-03").assertIsDisplayed()
        compose.onNodeWithText("21.00 PLN").assertIsDisplayed()
        compose.onNodeWithText("Attach as evidence").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, attaches) }

        show(ui(selection().copy(confirmingEvidence = true)))
        compose.onNodeWithText("Attach this receipt as payment evidence?").assertIsDisplayed()
        compose.onNode(hasText("Attach as evidence") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf(1, 1), listOf(confirms, dismissals)) }

        // A redacted or blank merchant names the date instead, and an unread total is left out.
        val unnamed = Suggestion.copy(target = Suggestion.target.copy(rawShopName = "[usunięto]"), receiptAmount = null)
        show(ui(selection(unnamed)))
        compose.onNodeWithText("Receipt from 2030-04-03").assertIsDisplayed()
        compose.onNodeWithText("21.00 PLN").assertDoesNotExist()

        // Nothing is attached while another write runs, nor once the version is stale.
        show(ui(selection().copy(saving = true, confirmingEvidence = true)))
        compose.onAllNodesWithText("Attach as evidence")[0].assertIsNotEnabled()
        show(ui(selection().copy(issue = HestiaReceiptInboxIssue(R.string.hestia_submission_changed, true, blocksSave = true))))
        compose.onNodeWithText("Attach as evidence").assertIsNotEnabled()

        // Like iOS, a transaction on offer hides the suggestion, and so does another receipt's suggestion.
        val withCandidate = selection().let { selected ->
            val offered = HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(listOf(candidate(EntryA)))) })
            selected.copy(candidates = offered)
        }
        show(ui(withCandidate))
        compose.onNodeWithText("Suggested receipt").assertDoesNotExist()
        show(ui(selection(Suggestion.copy(sourceId = SecondId), confirming = true)))
        compose.onNodeWithText("Suggested receipt").assertDoesNotExist()
        compose.onNodeWithText("Attach this receipt as payment evidence?").assertDoesNotExist()
    }

    @Test
    fun theStatusShowsAttachingAttachedAndFailuresWithTryAgainWhileQueued() {
        val state = mutableStateOf(ui(selection(), HestiaReceiptEvidenceState.Attaching))
        compose.setContent { MaterialTheme { HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, review) } }
        fun show(value: HestiaReceiptInboxUi) = compose.runOnIdle { state.value = value }
        fun scrollTo(text: String) = compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))

        scrollTo("Attaching evidence…")
        compose.onNodeWithText("Attaching evidence…").assertIsDisplayed()

        val confirmed = selection().let { it.copy(detail = it.detail?.copy(summary = it.summary.copy(status = HestiaReceiptInboxStatus.Confirmed))) }
        show(ui(confirmed, HestiaReceiptEvidenceState.Attached))
        compose.onNodeWithText("Payment evidence attached").assertIsDisplayed()
        compose.onNodeWithText("Suggested receipt").assertDoesNotExist()

        val changed = HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_changed, retries = true)
        show(ui(selection(null), changed))
        scrollTo("This evidence suggestion changed or the receipt was already attached.")
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { assertEquals(listOf(FirstId), retries) }
        show(ui(selection(null).copy(reloading = true), changed))
        scrollTo("Try again")
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        // A receipt no longer queued cannot be opened again.
        show(ui(selection(null), changed, queued = false))
        compose.onNodeWithText("Try again").assertDoesNotExist()
        show(ui(selection(null), HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_forbidden)))
        scrollTo("You don’t have permission to attach payment evidence.")
        compose.onNodeWithText("Try again").assertDoesNotExist()

        // The queue keeps the attached outcome, as iOS's list does.
        show(HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Loaded(emptyList()), evidence = HestiaReceiptEvidenceState.Attached))
        compose.onNodeWithText("Payment evidence attached").assertIsDisplayed()
    }

    private fun ui(
        selection: HestiaReceiptInboxSelection,
        evidence: HestiaReceiptEvidenceState? = null,
        queued: Boolean = true,
    ) = HestiaReceiptInboxUi(
        content = HestiaReceiptInboxContent.Loaded(if (queued) listOf(selection.summary) else emptyList()),
        selection = selection,
        showsMatching = true,
        evidence = evidence,
    )

    private fun selection(
        suggestion: HestiaReceiptEvidenceSuggestion? = Suggestion,
        confirming: Boolean = false,
    ): HestiaReceiptInboxSelection {
        val summary = HestiaReceiptInboxSummary(
            id = FirstId,
            status = HestiaReceiptInboxStatus.Imported,
            rawShopName = "Fixture shop",
            receiptDate = "2030-04-04",
            totalAmount = "14.50",
            currency = "PLN",
            version = 3,
            receiptKind = "purchase",
            paymentMethod = "card",
            knownReviewMetadata = true,
        )
        val line = HestiaReceiptStoredLine("item", "Fixture item", "1", "14.50", "0", "14.50", "A", null, null)
        val detail = HestiaReceiptInboxDetail(summary, lines = listOf(line), contract = HestiaReceiptInboxContract.Fx)
        return HestiaReceiptInboxSelection(summary, detail, evidenceSuggestion = suggestion, confirmingEvidence = confirming)
    }

    private companion object {
        val Suggestion = HestiaReceiptEvidenceSuggestion(
            FirstId, 3, HestiaReceiptEvidenceTarget(SecondId, 7, "Fixture gateway", "2030-04-03"), "21.00", "PLN",
        )
    }
}
