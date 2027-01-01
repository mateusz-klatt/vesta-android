package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import ie.klatt.vesta.ReceiptReviewFixtures.ConfirmPath
import ie.klatt.vesta.ReceiptReviewFixtures.ConflictingFx
import ie.klatt.vesta.ReceiptReviewFixtures.EntryA
import ie.klatt.vesta.ReceiptReviewFixtures.EntryB
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.Fx
import ie.klatt.vesta.ReceiptReviewFixtures.Routes
import ie.klatt.vesta.ReceiptReviewFixtures.access
import ie.klatt.vesta.ReceiptReviewFixtures.candidate
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.saved
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.swipeDown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaReceiptInboxScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun merchantGroupingUsesIssuerAndNipBeforeNormalizedShopName() {
        val first = receipt.copy(
            id = "first", chainKey = "fixture-chain", displayShopName = null, rawShopName = "Chain label",
        )
        val second = receipt.copy(id = "second", chainKey = " fixture-chain ", displayShopName = "Canonical issuer")
        val sameTaxId = listOf(
            receipt.copy(id = "tax1", rawNip = "0000000017", displayShopName = null, rawShopName = "Alpha"),
            receipt.copy(id = "tax2", rawNip = "0000000017", displayShopName = null, rawShopName = "Beta"),
        )
        val fallback = listOf(
            receipt.copy(id = "fallback1", rawNip = "0000000018", displayShopName = null, rawShopName = " Café\u00a0  Noir "),
            receipt.copy(id = "fallback2", displayShopName = null, rawShopName = "CAFÉ NOIR"),
        )
        val unknown = receipt.copy(id = "unknown", rawShopName = " ", displayShopName = null)
        val groups = groupHestiaReceiptInbox(listOf(first, second) + sameTaxId + fallback + unknown)
        assertEquals(
            listOf(listOf("first", "second"), listOf("tax1", "tax2"), listOf("fallback1", "fallback2"), listOf("unknown")),
            groups.map { group -> group.receipts.map { it.id } },
        )
        assertEquals(listOf("Canonical issuer", "Alpha", "Café Noir", null), groups.map { it.title })
        assertNull(unknown.shopName)
    }

    @Test
    fun queueShowsTheReviewSummaryAndOpensItsExactReceiptId() {
        var selected: String? = null
        var closed = 0
        val state = HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Loaded(listOf(receipt)))
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state, { selected = it }, {}, {}, {}, { closed++ }, NoReview)
            }
        }

        listOf(
            "Receipts", "Fixture shop", "Imported", "2030-04-04", "Fixture INV-17", "$14.50",
            "Payment without a document — download it from shop.example.test",
            "🏦 2030-04-05 · -14.50 USD",
        ).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithContentDescription("Linked transaction, 2030-04-05 · -14.50 USD").assertIsDisplayed()
        compose.onNodeWithText("Imported").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            assertEquals("fixture-17", selected)
            assertEquals(1, closed)
        }
    }

    @Test
    fun theDetailShowsTheBankTransactionOfTheVersionThatIsOpen() {
        val listed = receipt.copy(version = 3)
        fun selection(detail: HestiaReceiptInboxSummary) =
            HestiaReceiptInboxUi(selection = HestiaReceiptInboxSelection(listed, HestiaReceiptInboxDetail(detail)))
        val state = mutableStateOf(selection(listed.copy(linkedTransaction = HestiaReceiptLinkedTransaction("2030-04-06", "-1.00", "USD"))))
        compose.setContent {
            MaterialTheme { HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, NoReview) }
        }
        compose.onNodeWithText("🏦 2030-04-06 · -1.00 USD").assertIsDisplayed()

        // Read without the transaction: the list had it for the same version, but not for a newer one.
        state.value = selection(listed.copy(linkedTransaction = null))
        compose.onNodeWithText("🏦 2030-04-05 · -14.50 USD").assertIsDisplayed()
        state.value = selection(listed.copy(linkedTransaction = null, version = 4))
        compose.onNodeWithText("🏦").assertIsDisplayed()
        compose.onNodeWithContentDescription("Linked transaction").assertIsDisplayed()

        state.value = selection(listed.copy(linked = false, linkedTransaction = null))
        compose.onNodeWithText("🏦", substring = true).assertDoesNotExist()
    }

    @Test
    fun aSaveRefusedAfterGoingBackShowsOverTheQueue() {
        val state = HestiaReceiptInboxUi(
            content = HestiaReceiptInboxContent.Loaded(listOf(receipt)),
            notice = R.string.hestia_submission_link_rejected,
        )
        compose.setContent {
            MaterialTheme { HestiaReceiptInboxScreen(state, {}, {}, {}, {}, {}, NoReview) }
        }
        compose.onNodeWithText("Pick a different transaction or save the receipt without one.").assertIsDisplayed()
    }

    @Test
    fun detailRejectsAnotherReceiptAndShowsFxOnlyWithMatchingAccess() {
        val old = receipt.copy(id = "older", displayShopName = "Different shop", totalAmount = "99.99")
        val selected = receipt.copy(status = HestiaReceiptInboxStatus.NeedsReview)
        val detail = HestiaReceiptInboxDetail(
            receipt,
            HestiaReceiptInboxFx("10.00", "EUR", "43.12", "PLN", HestiaReceiptInboxFxQuote("4.312", "EUR", "2030-04-04")),
        )
        val state = mutableStateOf(HestiaReceiptInboxUi(selection = HestiaReceiptInboxSelection(selected, HestiaReceiptInboxDetail(old))))
        var returned = false
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, {}, {}, { returned = true }, {}, NoReview)
            }
        }

        compose.onNodeWithText("Different shop").assertDoesNotExist()
        compose.onNodeWithText("99.99 USD").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(selection = HestiaReceiptInboxSelection(selected, detail)) }
        compose.onNodeWithText("14.50 USD").assertIsDisplayed()
        compose.onNodeWithText("Finish this receipt on the web.").assertIsDisplayed()
        compose.onNodeWithText("NBP rate").assertDoesNotExist()

        compose.runOnIdle { state.value = state.value.copy(showsMatching = true) }
        listOf("10.00 EUR", "43.12 PLN", "4.312 PLN / EUR · 2030-04-04").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle { assertEquals(true, returned) }
    }

    @Test
    fun queueAndDetailRespectRetryAndRefreshCallbacks() {
        val state = mutableStateOf(
            HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_unavailable)),
        )
        var refreshCount = 0
        var retriedId: String? = null
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, { refreshCount++ }, { retriedId = it }, {}, {}, NoReview)
            }
        }

        compose.onNodeWithText("Budget unavailable").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { state.value = HestiaReceiptInboxUi(content = HestiaReceiptInboxContent.Loaded(emptyList())) }
        compose.onNodeWithText("No receipts to review").assertIsDisplayed()
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }

        val denied = HestiaReceiptInboxContent.Failed(R.string.hestia_forbidden, retryable = false)
        compose.runOnIdle { state.value = state.value.copy(selection = HestiaReceiptInboxSelection(receipt, failure = denied)) }
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.runOnIdle {
            val rejected = HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_rejected)
            state.value = state.value.copy(selection = HestiaReceiptInboxSelection(receipt, failure = rejected))
        }
        compose.onNodeWithText("Receipt rejected").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle {
            assertEquals(2, refreshCount)
            assertEquals(receipt.id, retriedId)
        }
    }

    @Test
    fun choosingATransactionAndSavingRemovesTheReceiptFromTheInbox() {
        val routes = Routes(
            detail = detailReply(candidates = listOf(candidate(EntryA), candidate(EntryB, booking = "2030-04-06"))),
            confirm = mutableListOf(saved()),
        )
        val requests = MainScope()
        val store = HestiaReceiptInboxStore(requests, HestiaReceiptInboxApi(routes), access { true }, onDenied = {})
        compose.setContent {
            MaterialTheme {
                val state by store.ui.collectAsState()
                state?.let {
                    HestiaReceiptInboxScreen(
                        it, store::select, store::open, store::select, store::backToInbox, store::close,
                        HestiaReceiptInboxReviewActions(store::selectCandidate, store::save, store::reload),
                    )
                }
            }
        }
        compose.runOnIdle { store.open() }
        compose.waitUntil { compose.onAllNodesWithText("2030-04-04").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("2030-04-04").performClick()
        compose.waitUntil { compose.onAllNodesWithText("Transaction").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Save receipt").assertIsNotEnabled()
        compose.onNodeWithText("Don’t link").assertIsNotSelected().performClick().assertIsSelected()
        compose.onNodeWithText("Apr 6, 2030", substring = true).performClick()
        compose.onNodeWithText("Apr 6, 2030", substring = true).assertIsSelected()
        compose.onNodeWithText("Don’t link").assertIsNotSelected()
        compose.onNodeWithText("Save receipt").assertIsEnabled().performClick()

        compose.waitUntil { compose.onAllNodesWithText("No receipts to review").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Receipts").assertIsDisplayed()
        val confirm = routes.requests.single { it.path == ConfirmPath }
        val link = (Json.parseToJsonElement(requireNotNull(confirm.body)) as JsonObject)["link"] as JsonObject
        assertEquals(EntryB, link["entry_reference"]?.jsonPrimitive?.content)
        requests.cancel()
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h480dp")
    fun aRateLimitedRecheckScrollsTheReceiptToItsIssueWhenThePickerCloses() {
        // One unambiguous candidate is preselected, so Save is enabled until the rate limit blocks it.
        val routes = Routes(
            detailFirst = detailReply(candidates = listOf(candidate(EntryA, strength = "id"))),
            detail = HestiaResponse(429, """{"error":"device_token_rate_limited"}"""),
            features = { HestiaResponse(200, """{"auth_contract":2,"features":[],"receipt_device_transaction_search":true}""") },
            search = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val requests = MainScope()
        val store = HestiaReceiptInboxStore(requests, HestiaReceiptInboxApi(routes), access { true }, onDenied = {})
        compose.setContent {
            // A large font on a short screen pushes Save and the issue below the fold.
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                MaterialTheme {
                    val state by store.ui.collectAsState()
                    state?.let {
                        HestiaReceiptInboxScreen(
                            it, store::select, store::open, store::select, store::backToInbox, store::close,
                            HestiaReceiptInboxReviewActions(
                                store::selectCandidate, store::save, store::reload, HestiaReceiptPickerActions.of(store),
                            ),
                        )
                    }
                }
            }
        }
        compose.runOnIdle { store.open() }
        compose.waitUntil { compose.onAllNodesWithText("2030-04-04").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("2030-04-04").performClick()
        compose.waitUntil { compose.onAllNodesWithText("Transaction").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").assertIsEnabled()
        compose.runOnIdle { assertTrue(requireNotNull(store.ui.value?.selection).canSave) }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Find another transaction…"))
        compose.onNodeWithText("Find another transaction…").performClick()
        compose.onNodeWithText("Search by amount or text").performTextReplacement("fixture")
        // The search finds the receipt gone, and the re-check that follows is rate limited.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("Too many receipts, try again in a minute").fetchSemanticsNodes().isNotEmpty()
        }

        // The picker closed onto the receipt, which shows the blocking issue and Try again without a manual scroll.
        compose.onNodeWithText("Search by amount or text").assertDoesNotExist()
        compose.onNodeWithText("Too many receipts, try again in a minute").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        // The issue, not a missing link choice, is what holds Save back now.
        compose.runOnIdle {
            val blocked = requireNotNull(store.ui.value?.selection)
            assertTrue(blocked.hasLinkChoice)
            assertFalse(blocked.canSave)
        }
        requests.cancel()
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h560dp")
    fun aBlockingIssueIsReachedInOneScrollPastTheItemsAfterIt() {
        // Ten candidates start the issue below the fold; the evidence status follows it.
        val candidates = (1..10).map { n ->
            candidate("%064x".format(n), token = "token-$n", booking = "2030-04-%02d".format(n + 5))
        }
        val selection = reviewSelection(candidates)
        val state = mutableStateOf(HestiaReceiptInboxUi(
            selection = selection,
            showsMatching = true,
            transactionSearch = HestiaReceiptTransactionSearchContract.Search,
            evidence = HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_gone),
            picker = HestiaReceiptPickerUi(),
        ))
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, HestiaReceiptInboxReviewActions({}, {}, {}))
            }
        }
        compose.onNodeWithText("Search by amount or text").assertIsDisplayed()

        compose.runOnIdle {
            val blocked = HestiaReceiptInboxIssue(R.string.hestia_receipt_rate_limited, reopens = true, blocksSave = true)
            state.value = state.value.copy(selection = selection.copy(issue = blocked), picker = null)
        }
        compose.onNodeWithText("Too many receipts, try again in a minute").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("This receipt or suggested target is no longer available.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h480dp")
    fun aRowAddedWhileRevealingTheIssueRetargetsTheScroll() {
        val candidates = (1..10).map { n ->
            candidate("%064x".format(n), token = "token-$n", booking = "2030-04-%02d".format(n + 5))
        }
        val selection = reviewSelection(candidates)
        // Matching is on, but the feature probe has not yet advertised the transaction search.
        val state = mutableStateOf(HestiaReceiptInboxUi(selection = selection, showsMatching = true))
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, HestiaReceiptInboxReviewActions({}, {}, {}))
            }
        }
        compose.onNodeWithText("Transaction").assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            val blocked = HestiaReceiptInboxIssue(R.string.hestia_submission_changed, reopens = true, blocksSave = true)
            state.value = state.value.copy(selection = selection.copy(issue = blocked))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        // A late probe adds Find another transaction… before the issue while the reveal runs.
        compose.runOnUiThread { state.value = state.value.copy(transactionSearch = HestiaReceiptTransactionSearchContract.Search) }
        compose.mainClock.autoAdvance = true

        compose.onNodeWithText("Receipt changed elsewhere").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test
    fun transactionSectionExplainsWhatSaveWillDo() {
        val editable = reviewSelection(listOf(candidate(EntryA, fx = ConflictingFx), candidate(EntryB, fx = Fx)))
        assertEquals(2, editable.candidates.size)
        val state = mutableStateOf(HestiaReceiptInboxUi(selection = editable, showsMatching = true))
        var reloads = 0
        val review = HestiaReceiptInboxReviewActions({}, {}, { reloads++ })
        compose.setContent {
            MaterialTheme {
                HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, review)
            }
        }

        compose.onNodeWithText("Transaction").assertIsDisplayed()
        compose.onAllNodesWithText("10.00 EUR").assertCountEquals(2)
        compose.onNodeWithText("Conflicting conversion evidence").assertIsDisplayed()
        // Both fixture candidates share a date, so the conflicting one is told apart by its position.
        val rows = compose.onAllNodesWithText("Apr 5, 2030", substring = true)
        rows[0].assertIsNotEnabled().performClick()
        rows[1].assertIsEnabled()
        compose.onNodeWithText("Don’t link").assertIsEnabled()

        fun show(selection: HestiaReceiptInboxSelection, matching: Boolean = true) =
            compose.runOnIdle { state.value = HestiaReceiptInboxUi(selection = selection, showsMatching = matching) }

        show(reviewSelection(), matching = false)
        compose.onNodeWithText("No matching transaction yet. You can save the receipt without one.").assertIsDisplayed()
        compose.onNodeWithText("Don’t link").assertIsNotEnabled().assertIsSelected()

        show(reviewSelection(kind = "future"))
        compose.onNodeWithText("Type").assertIsDisplayed()
        compose.onNodeWithText("Save receipt").assertIsNotEnabled()

        val notes = listOf(
            reviewSelection(lines = null) to listOf("Receipt rejected", "The server could not accept this receipt."),
            reviewSelection(total = "0") to listOf("The receipt total is missing or invalid."),
            reviewSelection(document = "payment_confirmation", total = "20") to listOf(
                "Totals don’t add up", "Fix the receipt text so the item totals add up to the total, then read it again.",
            ),
        )
        for ((selection, texts) in notes) {
            show(selection)
            texts.forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        }
        // The currency layout comes from the platform locale data, so only its stable parts are matched.
        for ((selection, text, amount) in listOf(
            Triple(reviewSelection(total = "20"), "The items don’t add up to the total. A line with the difference is added", "5.50"),
            Triple(reviewSelection(total = "14.504"), "A line with the difference is added", "0.004"),
            // The list entry can be older than the receipt that is sent.
            Triple(
                reviewSelection(total = "20").let { it.copy(summary = it.summary.copy(currency = "EUR")) },
                "A line with the difference is added",
                "5.50",
            ),
            Triple(
                reviewSelection(lines = listOf(storedLine("future"))),
                "The items can’t be used. One line with the total replaces them",
                "14.50",
            ),
        )) {
            show(selection)
            compose.onNode(hasText(text, substring = true) and hasText(amount, substring = true) and hasText("PLN", substring = true))
                .assertIsDisplayed()
        }

        show(reviewSelection().copy(issue = HestiaReceiptInboxIssue(R.string.hestia_submission_link_rejected)))
        compose.onNodeWithText("Pick a different transaction or save the receipt without one.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        show(reviewSelection().copy(issue = HestiaReceiptInboxIssue(R.string.hestia_submission_changed, true, blocksSave = true)))
        compose.onNodeWithText("Receipt changed elsewhere").assertIsDisplayed()
        compose.onNodeWithText("Save receipt").assertIsNotEnabled()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { assertEquals(1, reloads) }
        val imported = reviewSelection()
        val webOnly = HestiaReceiptInboxSelection(
            imported.summary.copy(status = HestiaReceiptInboxStatus.NeedsReview),
            imported.detail?.copy(summary = imported.summary.copy(linked = true)),
        )
        show(webOnly)
        compose.onNodeWithText("Finish this receipt on the web.").assertIsDisplayed()
        show(webOnly.copy(detail = imported.detail?.copy(summary = imported.summary.copy(status = HestiaReceiptInboxStatus.Draft))))
        compose.onNodeWithText("Finish this receipt on the web.").assertIsDisplayed()
        show(webOnly.copy(summary = imported.summary.copy(linked = true)))
        compose.onNodeWithText("Finish this receipt on the web.").assertDoesNotExist()
        compose.onNodeWithText("Transaction").assertDoesNotExist()
        // A receipt that became read-only after a re-check still shows why.
        show(webOnly.copy(issue = HestiaReceiptInboxIssue(R.string.hestia_submission_changed)))
        compose.onNodeWithText("Receipt changed elsewhere").assertIsDisplayed()
        compose.onNodeWithText("Save receipt").assertDoesNotExist()

        show(
            reviewSelection().copy(
                saving = true,
                issue = HestiaReceiptInboxIssue(R.string.hestia_receipt_inbox_match_changed, reopens = true),
            ),
        )
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        val stale = reviewSelection(listOf(candidate(EntryB))).copy(
            issue = HestiaReceiptInboxIssue(R.string.hestia_receipt_inbox_match_changed, true),
            hasLinkChoice = true,
        )
        show(stale.copy(reloading = true))
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        compose.onNodeWithText("Don’t link").assertIsNotEnabled()
        compose.onNodeWithText("Apr 5, 2030", substring = true).assertIsNotEnabled()
        compose.onNodeWithText("Save receipt").assertIsNotEnabled()
        // A changed match still lets the owner save without a link.
        show(stale)
        compose.onNodeWithText("This match changed. Open the receipt again to choose a transaction.").assertIsDisplayed()
        compose.onNodeWithText("Save receipt").assertIsEnabled()
        compose.onNodeWithText("Try again").performClick()
        compose.runOnIdle { assertEquals(2, reloads) }
    }

    private fun reviewSelection(
        candidates: List<JsonObject> = emptyList(),
        kind: String = "purchase",
        total: String = "14.50",
        document: String? = null,
        lines: List<HestiaReceiptStoredLine>? = listOf(storedLine()),
    ): HestiaReceiptInboxSelection {
        val summary = HestiaReceiptInboxSummary(
            id = FirstId,
            status = HestiaReceiptInboxStatus.Imported,
            rawShopName = "Fixture shop",
            receiptDate = "2030-04-04",
            totalAmount = total,
            currency = "PLN",
            version = 3,
            receiptKind = kind,
            paymentMethod = "card",
            documentKind = document,
            knownReviewMetadata = true,
        )
        val offered = HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(candidates)) })
        val detail = HestiaReceiptInboxDetail(summary, lines = lines, candidates = offered, contract = HestiaReceiptInboxContract.Fx)
        return HestiaReceiptInboxSelection(summary, detail, candidates = offered)
    }

    private fun storedLine(kind: String = "item") =
        HestiaReceiptStoredLine(kind, "Fixture item", "1", "14.50", "0", "14.50", "A", null, null)

    private val NoReview = HestiaReceiptInboxReviewActions({}, {}, {})

    private val receipt = HestiaReceiptInboxSummary(
        id = "fixture-17",
        status = HestiaReceiptInboxStatus.Imported,
        displayShopName = "Fixture shop",
        dueDate = "2030-04-04",
        totalAmount = "14.50",
        currency = "USD",
        invoiceNumber = "Fixture INV-17",
        gatewayStatus = HestiaReceiptInboxGatewayStatus.Paid,
        hasDocument = false,
        payeeHost = "shop.example.test",
        linked = true,
        linkedTransaction = HestiaReceiptLinkedTransaction("2030-04-05", "-14.50", "USD"),
    )
}
