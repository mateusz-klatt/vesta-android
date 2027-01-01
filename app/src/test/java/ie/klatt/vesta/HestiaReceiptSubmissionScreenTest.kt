package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w450dp-h950dp")
class HestiaReceiptSubmissionScreenTest {
    @get:Rule val compose = createComposeRule()
    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun cancelRequests() = requestScope.cancel()

    @Test
    fun rendersUnitPriceBelowItemName() {
        val fixture = ReceiptSubmissionFixture(requestScope) { action ->
            if (action == "parse-text") {
                val id = "11111111-2222-4333-8444-555555555555"
                HestiaResponse(200, """
                    {"receipt_id":"$id","version":7,"draft":{"receipt_id":"$id","version":7,
                     "status":"draft","raw_shop_name":"Fixture shop","receipt_date":"2026-12-03","receipt_time":"12:34",
                     "receipt_kind":"purchase","payment_method":"cash","total_amount":"4.50","currency":"PLN",
                     "lines":[{"line_no":1,"line_kind":"item","raw_name":"Fixture item","quantity":"2","raw_unit":null,
                      "unit_price_raw":"2.25","gross_line_total":"4.50","discount_amount":"0","net_line_total":"4.50",
                      "ptu_code":null}]},"candidates":[]}
                """)
            } else {
                null
            }
        }
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("2 × 2.25"))
        compose.onNodeWithText("2 × 2.25").assertIsDisplayed()
    }

    @Test
    fun rendersTextAndReceiptFormThenSavesAndCloses() {
        val fixture = ReceiptSubmissionFixture(requestScope)
        var closed = false
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = { closed = true }) }
        }
        compose.runOnIdle { fixture.store.readText() }
        compose.onNodeWithText("Fixture shop").assertIsDisplayed()
        compose.onNodeWithText("Dec 3, 2026").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Cash").performClick()
        compose.onNodeWithText("Card").performClick()
        compose.onNode(hasSetTextAction() and hasText("12:34")).performTextReplacement("08:07")
        compose.onNode(hasSetTextAction() and hasText("4.50")).performTextReplacement("4,50")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("1 × —"))
        compose.onNodeWithText("1 × —").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.onNodeWithText("Receipt saved").assertIsDisplayed()
        compose.onNodeWithText("Waiting for the bank transaction").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            assertTrue(closed)
            assertEquals(listOf("parse-text", "confirm"), fixture.actions)
            val sent = Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject
            assertEquals(JsonPrimitive("card"), sent["payment_method"])
            assertEquals(JsonPrimitive("08:07"), sent["receipt_time"])
        }
    }

    @Test
    fun uncertainConfirmationReplacesReviewWithHestiaCheckNotice() {
        val fixture = ReceiptSubmissionFixture(requestScope) { action -> if (action == "confirm") HestiaResponse(409) else null }
        var closed = false
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = { closed = true }) }
        }
        compose.runOnIdle { fixture.store.readText() }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.onNodeWithText("The receipt may already be saved. Check Hestia before trying again.").assertIsDisplayed()
        compose.onNodeWithText("Save receipt").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            assertTrue(closed)
            assertEquals(listOf("parse-text", "confirm"), fixture.actions)
        }
    }

    @Test
    fun rejectedDeviceCredentialOffersPairAgainOnlyWhenTheHostCanPair() {
        val fixture = ReceiptSubmissionFixture(requestScope) { action ->
            if (action == "parse-text") HestiaResponse(401, RevokedDevice) else null
        }
        var pairAgain = 0
        val host = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                HestiaReceiptSubmissionScreen(
                    fixture.store,
                    onClose = {},
                    onPairAgain = if (host.value) ({ pairAgain += 1 }) else null,
                )
            }
        }
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        compose.runOnIdle { fixture.store.readText() }
        compose.onNodeWithText("You don’t have permission to use this feature.").assertIsDisplayed()
        compose.onNodeWithText("Pair again").performClick()
        compose.runOnIdle {
            assertEquals(1, pairAgain)
            host.value = false
        }
        compose.onNodeWithText("Pair again").assertDoesNotExist()
    }

    @Test
    fun bareUnauthorizedReplyShowsTheGenericErrorWithoutPairAgain() {
        val fixture = ReceiptSubmissionFixture(requestScope) { action -> if (action == "parse-text") HestiaResponse(401) else null }
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}, onPairAgain = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        compose.onNodeWithText("You don’t have permission to use this feature.").assertIsDisplayed()
        compose.onNodeWithText("Pair again").assertDoesNotExist()
    }

    @Test
    fun errorsWithATitleOnTheIPhoneHaveItHereToo() {
        fun refused(status: Int, code: String) = HestiaResponse(status, """{"ok":false,"error":"$code"}""")
        var readReply: HestiaResponse? = null
        var saveReply: HestiaResponse? = null
        val fixture = ReceiptSubmissionFixture(requestScope) { action ->
            when (action) {
                "parse-text" -> readReply
                "confirm" -> saveReply
                else -> null
            }
        }
        val none = ReceiptTextActions(onEdit = {}, onRead = {}, onStartOver = {}, onBack = {}, onCancel = {})
        compose.setContent {
            MaterialTheme {
                val ui by fixture.store.ui.collectAsState()
                val page = ui.page
                if (page is HestiaReceiptSubmissionPage.Text) {
                    ReceiptTextScreen(ReceiptScanUi(text = page.text), checking = false, reading = ui.busy, ui.issue, none)
                } else {
                    HestiaReceiptSubmissionScreen(fixture.store, onClose = {})
                }
            }
        }

        val readErrors = listOf(
            Triple(
                refused(413, "budget_receipt_quota_exceeded"),
                "Too many open drafts", "Confirm or discard some drafts on the server, then try again.",
            ),
            Triple(
                HestiaResponse(413),
                "Receipt text is too long", "The receipt is too large for the server. Shorten the text and read it again.",
            ),
            Triple(
                refused(404, "budget_receipts_disabled"),
                "Receipts are turned off", "The server owner has not enabled receipts yet.",
            ),
        )
        for ((reply, title, message) in readErrors) {
            readReply = reply
            compose.runOnIdle { fixture.store.readText() }
            compose.onNodeWithText(title).assertIsDisplayed()
            compose.onNodeWithText(message).assertIsDisplayed()
            compose.onNodeWithText("Initial fixture text").assertIsDisplayed()
        }
        // An error without a title on the iPhone list stays one sentence.
        readReply = HestiaResponse(429)
        compose.runOnIdle { fixture.store.readText() }
        compose.onNodeWithText("Too many receipts, try again in a minute").assertIsDisplayed()
        compose.onNodeWithText("Receipts are turned off").assertDoesNotExist()

        readReply = null
        saveReply = refused(404, "budget_receipt_not_found")
        compose.runOnIdle { fixture.store.readText() }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Draft no longer exists"))
        compose.onNodeWithText("Draft no longer exists").assertIsDisplayed()
        compose.onNodeWithText("Scan the receipt again.").assertIsDisplayed()
    }

    @Test
    fun inFlightConfirmationSurvivesDisposalAndRedeliveryToRecreatedScreen() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = ReceiptSubmissionFixture(requestScope, MatchGrants, payment = "card", confirmExtras = "") { action ->
            if (action == "confirm") {
                entered.complete(Unit)
                release.await()
            }
            null
        }
        val visible = mutableStateOf(true)
        compose.setContent {
            MaterialTheme { if (visible.value) HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.waitUntil(3_000) { entered.isCompleted }
        compose.runOnIdle { visible.value = false }
        compose.onNodeWithText("Add receipt").assertDoesNotExist()
        compose.runOnIdle { release.complete(Unit) }
        compose.waitUntil(3_000) { fixture.store.ui.value.page == HestiaReceiptSubmissionPage.Saved(linked = null) }
        compose.runOnIdle { visible.value = true }
        compose.onNodeWithText("Receipt saved").assertIsDisplayed()
        compose.onNodeWithText("Waiting for the bank transaction").assertDoesNotExist()
        compose.onNodeWithText("Linked to transaction").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("parse-text", "confirm"), fixture.actions) }
    }

    @Test
    fun conflictingFxEvidenceIsShownButCannotBeChosenOrSent() {
        val fixture = ReceiptSubmissionFixture(
            requestScope, MatchGrants, payment = "card",
            candidates = fixtureCandidates(fixtureCandidate(1).withFx(ConflictingFxJson)),
            draftExtras = KnownSource + "\"document_kind\":null,\"payment_evidence\":[{\"gateway_status\":\"paid\"}],",
        )
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val list = compose.onNode(hasScrollToIndexAction())
        val conflicting = hasText("Dec 3, 2026 · ", substring = true)
        list.performScrollToNode(hasText("Conflicting conversion evidence"))
        compose.onNodeWithText("Conflicting conversion evidence").assertIsDisplayed()
        compose.onNode(conflicting).assertIsNotEnabled().assertIsNotSelected().performClick().assertIsNotSelected()
        val review = fixture.store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertNull(review.candidate)
        fixture.store.selectCandidate(review.candidates.single())
        assertNull((fixture.store.ui.value.page as HestiaReceiptSubmissionPage.Review).candidate)
        list.performScrollToNode(hasText("Don’t link"))
        compose.onNodeWithText("Don’t link").assertIsSelected()
        list.performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.runOnIdle {
            assertEquals(JsonNull, Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject["link"])
        }
    }

    @Test
    fun choosingABankTransactionLinksItOnSave() {
        val fixture = ReceiptSubmissionFixture(
            requestScope, MatchGrants, payment = "card",
            candidates = fixtureCandidates(
                fixtureCandidate(1), fixtureCandidate(2, hit = false, date = "2026-12-04"), fixtureCandidate(3, date = null),
            ),
            confirmExtras = "\"linked\":true,",
        )
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Bank transaction"))
        list.performScrollToNode(hasText("Don’t link"))
        compose.onNodeWithText("Don’t link").assertIsSelected()
        // The currency layout comes from the platform locale data, so only its stable parts are matched.
        val first = hasText("Dec 3, 2026 · ", substring = true) and hasText("4.51 ✓", substring = true)
        val second = hasText("Dec 4, 2026 · ", substring = true) and hasText("4.52", substring = true) and
            !hasText("✓", substring = true)
        compose.onNode(first).assertIsNotSelected()
        list.performScrollToNode(second)
        compose.onNode(second).performClick().assertIsSelected()
        list.performScrollToNode(hasText("— · ", substring = true))
        compose.onNodeWithText("— · ", substring = true).assertIsNotSelected()
        list.performScrollToNode(hasText("Don’t link"))
        compose.onNodeWithText("Don’t link").assertIsNotSelected().performClick().assertIsSelected()
        list.performScrollToNode(second)
        compose.onNode(second).performClick().assertIsSelected()
        compose.onNodeWithText("No matching transaction yet. You can save the receipt without one.").assertDoesNotExist()
        list.performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.onNodeWithText("Linked to transaction").assertIsDisplayed()
        compose.runOnIdle {
            val link = Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject["link"]!!.jsonObject
            assertEquals(JsonPrimitive("fixture-candidate-token-2"), link["candidate_token"])
        }
    }

    @Test
    fun accountLabelTellsApartOnlyRowsThatWouldReadTheSame() {
        val twin = fixtureCandidate(2).replace("\"amount\":\"4.52\"", "\"amount\":\"4.51\"")
        val fixture = ReceiptSubmissionFixture(
            requestScope, MatchGrants, payment = "card",
            candidates = fixtureCandidates(
                fixtureCandidate(1).withLabel("•• 1234"),
                twin,
                fixtureCandidate(3, date = "2026-12-04").withLabel("•• 9012"),
            ),
        )
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val list = compose.onNode(hasScrollToIndexAction())
        val labelled = hasText("Dec 3, 2026 · ", substring = true) and hasText("4.51 ✓ · •• 1234", substring = true)
        val unlabelled = hasText("Dec 3, 2026 · ", substring = true) and hasText("4.51 ✓", substring = true) and
            !hasText("••", substring = true)
        val distinct = hasText("Dec 4, 2026 · ", substring = true) and !hasText("••", substring = true)
        list.performScrollToNode(labelled)
        compose.onNode(labelled).assertIsDisplayed()
        list.performScrollToNode(unlabelled)
        compose.onNode(unlabelled).assertIsDisplayed()
        list.performScrollToNode(distinct)
        compose.onNode(distinct).assertIsDisplayed()
        compose.onNodeWithText("9012", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("parse-text"), fixture.actions)
            // Add receipt keeps parse-text unversioned: 0.82.0 there would also change its candidates and FX tokens.
            assertNull(fixture.requests.single().contractVersion)
        }
    }

    @Test
    fun aConflictingFxRowDoesNotShareALabelWithALinkableTwin() {
        val linkable = fixtureCandidate(1).withLabel("•• 1234")
        val conflicting = fixtureCandidate(2).replace("\"amount\":\"4.52\"", "\"amount\":\"4.51\"")
            .withFx(ConflictingFxJson).withLabel("•• 5678")
        val fixture = ReceiptSubmissionFixture(
            requestScope, MatchGrants, payment = "card",
            candidates = fixtureCandidates(linkable, conflicting),
        )
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Conflicting conversion evidence"))
        val plain = hasText("Dec 3, 2026 · ", substring = true) and hasText("4.51 ✓", substring = true) and
            !hasText("••", substring = true)
        compose.onAllNodes(plain).assertCountEquals(2)
        compose.onAllNodesWithText("••", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Conflicting conversion evidence").assertIsDisplayed()
    }

    @Test
    fun editedShopReplacesMatchesWithStaleNoticeAndEmptyListExplainsSavingUnlinked() {
        val fixture = ReceiptSubmissionFixture(requestScope, MatchGrants, payment = "card")
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val list = compose.onNode(hasScrollToIndexAction())
        val empty = "No matching transaction yet. You can save the receipt without one."
        list.performScrollToNode(hasText(empty))
        compose.onNodeWithText(empty).assertIsDisplayed()
        compose.onNodeWithText("Don’t link").assertIsSelected()
        compose.onNode(hasSetTextAction() and hasText("Fixture shop")).performTextReplacement("Edited fixture shop")
        val stale = "Shop or NIP changed, so these matches no longer apply. Save without a link, or go back, correct the text and read it again."
        list.performScrollToNode(hasText(stale))
        compose.onNodeWithText(stale).assertIsDisplayed()
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.onNodeWithText("Don’t link").assertDoesNotExist()

        // Nothing is known yet about the new total, so it isn't said that nothing matches.
        compose.runOnIdle { fixture.store.editFields { copy(shop = "Fixture shop", total = "5.50") } }
        val edited = hasText("Total, currency or type was edited, so no matches are offered.", substring = true)
        list.performScrollToNode(edited)
        compose.onNode(edited).assertIsDisplayed()
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.onNodeWithText(stale).assertDoesNotExist()
    }

    @Test
    fun itemsThatDoNotAddUpAreSavedWithTheTotalAndABadFieldIsMarked() {
        val fixture = ReceiptSubmissionFixture(requestScope)
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        compose.onNode(hasSetTextAction() and hasText("4.50")).performTextReplacement("5.50")
        val list = compose.onNode(hasScrollToIndexAction())
        // The currency layout comes from the platform locale data, so only its stable parts are matched.
        val message = hasText("A line with the difference is added", substring = true) and hasText("1.00", substring = true)
        list.performScrollToNode(message)
        compose.onNode(message and hasText("PLN", substring = true)).assertIsDisplayed()
        compose.runOnIdle { fixture.store.editFields { copy(currency = "eur") } }
        compose.onNode(message and hasText("€", substring = true)).assertIsDisplayed()
        compose.runOnIdle { fixture.store.editFields { copy(currency = "PLN") } }
        list.performScrollToNode(hasText("12:34"))
        compose.onNode(hasSetTextAction() and hasText("12:34")).performTextReplacement("25:00")
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)).assert(hasText("25:00"))
        list.performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").assertIsNotEnabled()
        list.performScrollToNode(hasText("25:00"))
        compose.onNode(hasSetTextAction() and hasText("25:00")).performTextReplacement("")
        list.performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.onNodeWithText("Receipt saved").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("parse-text", "confirm"), fixture.actions) }
    }

    @Test
    fun aBadNipOrCurrencyAndAMissingDateAreMarked() {
        val fixture = ReceiptSubmissionFixture(requestScope, date = "")
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val marked = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(marked)
        compose.onNode(marked).assert(hasText("Set date"))
        compose.runOnIdle { fixture.store.editFields { copy(date = LocalDate.of(2026, 12, 3)) } }
        compose.onNode(marked).assertDoesNotExist()
        compose.runOnIdle { fixture.store.editFields { copy(taxNumber = "111") } }
        compose.onNode(marked).assert(hasText("111"))
        compose.runOnIdle { fixture.store.editFields { copy(taxNumber = "", currency = "PL") } }
        list.performScrollToNode(marked)
        compose.onNode(marked).assert(hasText("PL"))
        compose.runOnIdle { fixture.store.editFields { copy(currency = "PLN", total = "-4.50") } }
        list.performScrollToNode(marked)
        compose.onNode(marked).assert(hasText("-4.50"))
        compose.runOnIdle { fixture.store.editFields { copy(total = "4.50") } }
        compose.onNode(marked).assertDoesNotExist()
    }

    @Test
    fun halfTypedCurrencyIsOmittedFromTheAdjustmentNote() {
        val fixture = ReceiptSubmissionFixture(requestScope)
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        compose.runOnIdle { fixture.store.editFields { copy(total = "10.00", currency = "PL") } }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("5.5", substring = true))
        compose.onNode(hasText("5.5", substring = true)).assertIsDisplayed()
        compose.onNode(hasText("5.5", substring = true) and hasText("PL", substring = true)).assertDoesNotExist()
        compose.runOnIdle { fixture.store.editFields { copy(currency = "PLN") } }
        list.performScrollToNode(hasText("5.50", substring = true) and hasText("PLN", substring = true))
        compose.onNode(hasText("5.50", substring = true) and hasText("PLN", substring = true)).assertIsDisplayed()
    }

    @Test
    fun noMatchingTransactionNoticeHidesAfterDateIsEdited() {
        val fixture = ReceiptSubmissionFixture(requestScope, MatchGrants, payment = "card", candidates = "[]")
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val list = compose.onNode(hasScrollToIndexAction())
        val noMatch = hasText("No matching transaction yet. You can save the receipt without one.")
        list.performScrollToNode(noMatch)
        compose.onNode(noMatch).assertIsDisplayed()

        compose.runOnIdle { fixture.store.editFields { copy(date = LocalDate.of(2026, 12, 5)) } }
        compose.onNode(noMatch).assertDoesNotExist()

        compose.runOnIdle { fixture.store.editFields { copy(date = LocalDate.of(2026, 12, 3)) } }
        list.performScrollToNode(noMatch)
        compose.onNode(noMatch).assertIsDisplayed()
    }

    @Test
    fun anEditedTotalTakesTheMatchOffTheScreen() {
        val fixture = ReceiptSubmissionFixture(
            requestScope, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
            draftExtras = KnownSource,
        )
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = {}) }
        }
        compose.runOnIdle { fixture.store.readText() }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Don’t link"))
        compose.onNodeWithText("Don’t link").assertIsNotSelected()
        compose.runOnIdle { fixture.store.editFields { copy(total = "5.50") } }
        list.performScrollToNode(hasText("Don’t link"))
        compose.onNodeWithText("Don’t link").assertIsSelected()
    }
}

class HestiaReceiptSubmissionStoreTest {
    @Test
    fun aShopNameHestiaWouldRefuseIsCleanedAndShortened() = runTest {
        val names = listOf(
            "Fixture\u200B shop\u0007" to "Fixture shop",
            "x".repeat(200) to "x".repeat(128),
            "\uD83D\uDED2".repeat(129) to "\uD83D\uDED2".repeat(128),
            "x".repeat(127) + " shop" to "x".repeat(127),
            // Only the shortened text looks like a card number.
            "a".repeat(120) + " 1**23456" to "a".repeat(120) + " [REDACT",
            // The second number is found only once the first one is gone.
            "a".repeat(109) + " 4111111111111111****1234" to "a".repeat(109) + " [REDACTED][REDACTE",
            // NFKC expansions must be applied before the 128-code-point limit so Hestia does not reject them.
            "№".repeat(128) to "No".repeat(64),
            "a".repeat(127) + "™" to "a".repeat(127) + "T",
            "ﬁ½" to "fi1\u20442",
            // Private-use glyphs and standalone combining marks are stripped by Hestia; Arabic-Indic digits map to ASCII.
            "\uE000\u0301" to "",
            "Shop \uE000 \u0661\u0662" to "Shop 12",
            " " to "",
        )
        for ((typed, sent) in names) {
            val fixture = ReceiptSubmissionFixture(this)
            fixture.store.readText().join()
            fixture.store.editFields { copy(shop = typed) }
            fixture.store.save().join()
            assertEquals(listOf("parse-text", "confirm"), fixture.actions)
            assertEquals(JsonPrimitive(sent), Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject["raw_shop_name"])
        }
    }

    @Test
    fun theTotalIsSentAsThePlanCheckedIt() = runTest {
        for ((typed, sent) in listOf("0000000004.50" to "4.5", " 4,50 " to "4.5", "4.50000000000000000" to null, "-4.50" to null)) {
            val fixture = ReceiptSubmissionFixture(this)
            fixture.store.readText().join()
            fixture.store.editFields { copy(total = typed) }
            fixture.store.save().join()
            val body = fixture.requests.last().takeIf { it.path.endsWith("confirm") }?.body
            assertEquals(sent?.let(::JsonPrimitive), body?.let { Json.parseToJsonElement(it).jsonObject["total_amount"] })
        }
    }

    @Test
    fun rateLimitQuotaAndOversizedErrorsShowSpecificMessages() = runTest {
        val cases = listOf(
            HestiaResponse(429) to R.string.hestia_submission_rate_limited,
            HestiaResponse(413, """{"ok":false,"error":"budget_receipt_quota_exceeded"}""") to R.string.hestia_submission_draft_quota,
            HestiaResponse(413) to R.string.hestia_submission_too_large,
            HestiaResponse(400) to R.string.hestia_submission_rejected,
        )
        for ((reply, expected) in cases) {
            val fixture = ReceiptSubmissionFixture(this) { action -> if (action == "parse-text") reply else null }
            fixture.store.readText().join()
            assertEquals(reply.toString(), expected, fixture.store.ui.value.issue)
            assertTrue(fixture.store.ui.value.page is HestiaReceiptSubmissionPage.Text)
        }

        val tooLong = ReceiptSubmissionFixture(this, text = "x".repeat(33_000))
        tooLong.store.readText().join()
        assertEquals(R.string.hestia_submission_too_large, tooLong.store.ui.value.issue)

        val blank = ReceiptSubmissionFixture(this, text = "   ")
        blank.store.readText().join()
        assertEquals(R.string.hestia_submission_rejected, blank.store.ui.value.issue)
    }

    @Test
    fun turnedOffReceiptsKeepTheStepWithEverythingInIt() = runTest {
        for (code in listOf("budget_receipts_disabled", "budget_disabled")) {
            var off = true
            val fixture = ReceiptSubmissionFixture(this) { action ->
                HestiaResponse(404, """{"ok":false,"error":"$code"}""").takeIf { off && action != "delete" }
            }
            val store = fixture.store
            store.readText().join()
            assertEquals(HestiaReceiptSubmissionPage.Text("Initial fixture text"), store.ui.value.page)
            assertEquals(R.string.hestia_receipt_group_disabled, store.ui.value.issue)

            off = false
            store.readText().join()
            store.editFields { copy(shop = "Edited fixture shop") }
            off = true
            store.save().join()
            assertEquals("Edited fixture shop", (store.ui.value.page as HestiaReceiptSubmissionPage.Review).fields.shop)
            assertEquals(R.string.hestia_receipt_group_disabled, store.ui.value.issue)

            off = false
            store.save().join()
            assertEquals(HestiaReceiptSubmissionPage.Saved(linked = false), store.ui.value.page)
        }
    }

    @Test
    fun anExpiredDraftIsNamedAndItsTextCanBeReadAgain() = runTest {
        var expired = true
        val fixture = ReceiptSubmissionFixture(this) { action ->
            HestiaResponse(404, """{"ok":false,"error":"budget_receipt_not_found"}""").takeIf { expired && action != "parse-text" }
        }
        val store = fixture.store
        store.readText().join()
        store.save().join()
        assertTrue(store.ui.value.page is HestiaReceiptSubmissionPage.Review)
        assertEquals(R.string.hestia_submission_draft_expired, store.ui.value.issue)
        store.backToText().join()
        assertEquals(HestiaReceiptSubmissionPage.Text("Initial fixture text"), store.ui.value.page)
        assertNull(store.ui.value.issue)

        expired = false
        store.readText().join()
        store.save().join()
        assertEquals(HestiaReceiptSubmissionPage.Saved(linked = false), store.ui.value.page)
        assertEquals(listOf("parse-text", "confirm", "delete", "parse-text", "confirm"), fixture.actions)
    }

    @Test
    fun onlyAnUnauthorizedDeviceRequiresPairingAgain() = runTest {
        val outcomes = listOf(
            HestiaResponse(401, RevokedDevice) to true,
            HestiaResponse(401, """{"ok":false,"error":"device_token_expired"}""") to true,
            HestiaResponse(401, """{"ok":false,"error":"device_token_invalid"}""") to true,
            HestiaResponse(401) to false,
            HestiaResponse(401, """{"ok":false,"error":"auth_required"}""") to false,
            HestiaResponse(403, RevokedDevice) to false,
            HestiaResponse(400) to false,
        )
        for ((reply, pairing) in outcomes) {
            val fixture = ReceiptSubmissionFixture(this) { action -> if (action == "parse-text") reply else null }
            fixture.store.readText().join()
            assertEquals(pairing, fixture.store.ui.value.requiresPairing)
        }
    }

    @Test
    fun readEditsAndSavesOneVersionWhileSecondTapIsIgnored() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val fixture = ReceiptSubmissionFixture(this) { action ->
            if (action == "confirm") {
                started.complete(Unit)
                resume.await()
            }
            null
        }
        val store = fixture.store
        store.readText().join()
        val reviewed = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertEquals("Fixture shop", reviewed.fields.shop)
        assertEquals(LocalDate.of(2026, 12, 3), reviewed.fields.date)
        assertEquals(HestiaReceiptKind.Purchase, reviewed.fields.kind)
        assertEquals(HestiaReceiptPayment.Cash, reviewed.fields.payment)
        assertEquals(listOf(HestiaReceiptReviewLine("Fixture item", "4.50", "1", null)), reviewed.lines)
        store.editFields { copy(shop = "Reviewed fixture shop", total = "4,50", currency = "pln") }
        val firstSave = store.save()
        started.await()
        assertTrue(store.ui.value.busy)
        store.save().join()
        store.close().join()
        assertFalse(store.ui.value.closed)
        resume.complete(Unit)
        firstSave.join()
        assertEquals(HestiaReceiptSubmissionPage.Saved(linked = false), store.ui.value.page)
        assertFalse(store.ui.value.busy)
        assertEquals(listOf("parse-text", "confirm"), fixture.actions)
        val sent = Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject
        assertEquals(JsonPrimitive("Reviewed fixture shop"), sent["raw_shop_name"])
        assertEquals(JsonPrimitive(7), sent["expected_version"])
        assertEquals(JsonPrimitive("4.5"), sent["total_amount"])
        assertEquals(JsonPrimitive("PLN"), sent["currency"])
        assertNull(sent["lines"])
    }

    @Test
    fun itemsThatDoNotAddUpAreSavedWithoutABankTransaction() = runTest {
        // Total, then the lines the confirm sends as name, net and kind.
        val cases = listOf(
            "5.50" to listOf(
                Triple("Fixture item", "4.5", "item"), Triple("Pozostałe / nierozpoznane pozycje", "1", "item"),
            ),
            "3.50" to listOf(Triple("Tylko suma", "3.5", "other")),
        )
        for ((total, lines) in cases) {
            val fixture = ReceiptSubmissionFixture(this)
            fixture.store.readText().join()
            fixture.store.editFields { copy(total = total) }
            fixture.store.save().join()
            assertEquals(HestiaReceiptSubmissionPage.Saved(linked = false), fixture.store.ui.value.page)
            val sent = Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject
            assertEquals(JsonPrimitive(total.removeSuffix("0")), sent["total_amount"])
            assertEquals(JsonNull, sent["link"])
            assertEquals(lines, sent.getValue("lines").jsonArray.map { item ->
                val line = item.jsonObject
                fun value(name: String) = line.getValue(name).jsonPrimitive.content
                Triple(value("raw_name"), value("net_line_total"), value("line_kind"))
            })
        }
    }

    @Test
    fun backToTextAndCancelDiscardOnlyTheirCurrentDraft() = runTest {
        val fixture = ReceiptSubmissionFixture(this)
        val store = fixture.store
        store.readText().join()
        store.backToText().join()
        assertEquals(HestiaReceiptSubmissionPage.Text("Initial fixture text"), store.ui.value.page)
        store.readText().join()
        store.close().join()
        assertTrue(store.ui.value.closed)
        assertEquals(HestiaReceiptSubmissionPage.Stopped, store.ui.value.page)
        assertEquals(listOf("parse-text", "delete", "parse-text", "delete"), fixture.actions)
        fixture.requests.filter { it.path.endsWith("/delete") }.forEach { request ->
            assertEquals(JsonPrimitive(7), Json.parseToJsonElement(request.body!!).jsonObject["expected_version"])
        }
    }

    @Test
    fun goingBackRemembersOnlyTheFieldsThatThePersonChanged() = runTest {
        val store = ReceiptSubmissionFixture(this).store
        store.readText().join()
        fun fields() = (store.ui.value.page as HestiaReceiptSubmissionPage.Review).fields
        val read = fields()
        store.editFields { copy(shop = "Corrected shop", total = "5.50") }
        store.backToText().join()
        val corrections = checkNotNull((store.ui.value.page as HestiaReceiptSubmissionPage.Text).corrections)
        assertEquals("Initial fixture text", corrections.text)
        store.readText().join()
        assertEquals(read.copy(shop = "Corrected shop", total = "5.50"), fields())

        // A correction that was undone is gone, and the newest reading decides about everything else.
        store.editFields { copy(shop = read.shop, total = read.total) }
        store.backToText().join()
        assertNull((store.ui.value.page as HestiaReceiptSubmissionPage.Text).corrections)
        val other = HestiaReceiptReviewFields(
            "Other shop", "1234563218", LocalDate.of(2026, 12, 5), "08:07",
            HestiaReceiptKind.Refund, HestiaReceiptPayment.Blik, "7.00", "EUR",
        )
        assertEquals(other, HestiaReceiptCorrections("text", read, other).applyTo(read))
        assertEquals(other, HestiaReceiptCorrections("text", read, read).applyTo(other))
        assertEquals(
            other.copy(date = null, shop = "Corrected shop"),
            HestiaReceiptCorrections("text", read, read.copy(date = null, shop = "Corrected shop")).applyTo(other),
        )
    }

    @Test
    fun conflictOrLostReplyBlocksRepeatSaveAndDiscard() = runTest {
        for (failWithNetwork in listOf(false, true)) {
            val fixture = ReceiptSubmissionFixture(this) { action ->
                if (action != "confirm") null else if (failWithNetwork) throw HestiaFailure(HestiaFailureKind.Network)
                else HestiaResponse(409)
            }
            val store = fixture.store
            store.readText().join()
            store.save().join()
            assertEquals(HestiaReceiptSubmissionPage.Stopped, store.ui.value.page)
            assertEquals(R.string.hestia_submission_uncertain, store.ui.value.issue)
            store.save().join()
            store.backToText().join()
            store.close().join()
            assertTrue(store.ui.value.closed)
            assertEquals(listOf("parse-text", "confirm"), fixture.actions)
        }
    }

    @Test
    fun expiredPermissionErasesReviewAndInvalidFieldsNeverSendConfirmation() = runTest {
        lateinit var fixture: ReceiptSubmissionFixture
        fixture = ReceiptSubmissionFixture(this) { action ->
            if (action == "confirm") fixture.current = false
            null
        }
        val store = fixture.store
        store.readText().join()
        store.editFields { copy(taxNumber = "111", total = "0") }
        store.save().join()
        assertEquals(listOf("parse-text"), fixture.actions)
        store.editFields { copy(taxNumber = "", total = "4.50", date = null) }
        store.save().join()
        assertEquals(listOf("parse-text"), fixture.actions)
        store.editFields { copy(date = LocalDate.of(2026, 12, 3)) }
        val canceled = store.save()
        canceled.join()
        assertTrue(canceled.isCancelled)
        assertEquals(HestiaReceiptSubmissionPage.Stopped, store.ui.value.page)
        assertEquals(R.string.hestia_submission_access, store.ui.value.issue)
        store.save().join()
        assertEquals(listOf("parse-text", "confirm"), fixture.actions)
    }

    @Test
    fun definiteRejectionAllowsEditingWhereDeniedOrAmbiguousReplyClearsReview() = runTest {
        val outcomes = mapOf(
            400 to R.string.hestia_submission_rejected,
            401 to R.string.hestia_submission_access,
            404 to R.string.hestia_submission_uncertain,
        )
        for ((status, issue) in outcomes) {
            val fixture = ReceiptSubmissionFixture(this) { action -> if (action == "confirm") HestiaResponse(status) else null }
            val store = fixture.store
            store.readText().join()
            store.save().join()
            assertEquals(issue, store.ui.value.issue)
            assertEquals(status == 400, store.ui.value.page is HestiaReceiptSubmissionPage.Review)
        }
    }

    @Test
    fun theTextComesBackWithAWarningUnlessTheDraftIsGone() = runTest {
        val outcomes = listOf(
            DeleteOutcome(404, """{"ok":false,"error":"budget_receipt_not_found"}""", null),
            DeleteOutcome(404, """{"ok":false,"error":"budget_receipts_disabled"}""", R.string.hestia_submission_draft_uncertain),
            DeleteOutcome(404, """{"ok":false,"error":"budget_disabled"}""", R.string.hestia_submission_draft_uncertain),
            DeleteOutcome(404, "Not found", R.string.hestia_submission_draft_uncertain),
            DeleteOutcome(404, """{"ok":true,"error":"budget_receipt_not_found"}""", R.string.hestia_submission_draft_uncertain),
            DeleteOutcome(409, "", R.string.hestia_submission_changed),
            DeleteOutcome(429, "", R.string.hestia_submission_draft_uncertain),
            DeleteOutcome(503, "", R.string.hestia_submission_draft_uncertain),
        )
        for ((status, body, issue) in outcomes) {
            val fixture = ReceiptSubmissionFixture(this) { action ->
                if (action == "delete") HestiaResponse(status, body) else null
            }
            val store = fixture.store
            store.readText().join()
            val read = (store.ui.value.page as HestiaReceiptSubmissionPage.Review).fields
            store.editFields { copy(shop = "Corrected shop") }
            store.backToText().join()
            val page = store.ui.value.page as HestiaReceiptSubmissionPage.Text
            assertEquals("Initial fixture text", page.text)
            assertEquals(read.copy(shop = "Corrected shop"), page.corrections?.applyTo(read))
            assertEquals(issue, store.ui.value.issue)
            assertEquals(listOf("parse-text", "delete"), fixture.actions)
        }
    }

    @Test
    fun aDraftThatIsStillAtHestiaGoesBeforeTheTextIsReadAgain() = runTest {
        val lost = { throw HestiaFailure(HestiaFailureKind.Network) }
        val off = HestiaResponse(404, """{"ok":false,"error":"budget_receipts_disabled"}""")
        val outcomes = listOf<Pair<() -> HestiaResponse, Int>>(
            lost to R.string.hestia_submission_draft_uncertain,
            { HestiaResponse(503) } to R.string.hestia_submission_draft_uncertain,
            { HestiaResponse(200, "{}") } to R.string.hestia_submission_draft_uncertain,
            { off } to R.string.hestia_receipt_group_disabled,
            { HestiaResponse(429) } to R.string.hestia_submission_rate_limited,
        )
        for ((answer, issue) in outcomes) {
            var delete: () -> HestiaResponse? = lost
            val fixture = ReceiptSubmissionFixture(this) { action -> if (action == "delete") delete() else null }
            val store = fixture.store
            store.readText().join()
            store.editFields { copy(shop = "Corrected shop") }
            store.backToText().join()
            val text = store.ui.value.page as HestiaReceiptSubmissionPage.Text

            delete = answer
            store.readText().join()
            assertEquals(HestiaReceiptSubmissionUi(text, issue = issue), store.ui.value)
            assertEquals(listOf("parse-text", "delete", "delete"), fixture.actions)

            // Deleted now, or by somebody else meanwhile.
            val gone = HestiaResponse(404, """{"ok":false,"error":"budget_receipt_not_found"}""")
            delete = { gone.takeIf { answer === lost } }
            store.readText().join()
            assertEquals("Corrected shop", (store.ui.value.page as HestiaReceiptSubmissionPage.Review).fields.shop)
            assertEquals(listOf("parse-text", "delete", "delete", "delete", "parse-text"), fixture.actions)
            assertEquals(1, fixture.requests.filter { it.path.endsWith("/delete") }.map { it.body }.distinct().size)
        }
    }

    @Test
    fun aNotFoundThatIsNotHestiasKeepsTheDraftForTheNextTry() = runTest {
        var answer: HestiaResponse? = HestiaResponse(404, "Not found")
        val fixture = ReceiptSubmissionFixture(this) { action -> answer.takeIf { action == "delete" } }
        val store = fixture.store
        store.readText().join()
        store.backToText().join()

        store.readText().join()
        assertEquals("Initial fixture text", (store.ui.value.page as HestiaReceiptSubmissionPage.Text).text)
        assertEquals(R.string.hestia_submission_draft_uncertain, store.ui.value.issue)
        assertEquals(listOf("parse-text", "delete", "delete"), fixture.actions)

        answer = null
        store.readText().join()
        assertTrue(store.ui.value.page is HestiaReceiptSubmissionPage.Review)
        assertEquals(listOf("parse-text", "delete", "delete", "delete", "parse-text"), fixture.actions)
    }

    @Test
    fun aDraftThatCanNeverBeDeletedIsReportedBeforeTheTextIsReadAgain() = runTest {
        // Hestia answers at once, or when the lost delete is repeated.
        val answers = listOf(
            409 to R.string.hestia_submission_changed,
            400 to R.string.hestia_submission_draft_uncertain,
        ).flatMap { (status, issue) -> (1..2).map { Triple(status, issue, it) } }
        for ((status, issue, answeredDelete) in answers) {
            var deletes = 0
            val fixture = ReceiptSubmissionFixture(this) { action ->
                if (action != "delete") null
                else if (++deletes < answeredDelete) throw HestiaFailure(HestiaFailureKind.Network)
                else HestiaResponse(status)
            }
            val store = fixture.store
            store.readText().join()
            store.editFields { copy(shop = "Corrected shop") }
            store.backToText().join()
            if (answeredDelete == 2) store.readText().join()
            val sent = listOf("parse-text") + List(answeredDelete) { "delete" }
            assertEquals("Initial fixture text", (store.ui.value.page as HestiaReceiptSubmissionPage.Text).text)
            assertEquals(issue, store.ui.value.issue)
            assertEquals(sent, fixture.actions)

            // The person knows now and taps again. Another try could not delete that draft either.
            store.readText().join()
            assertEquals("Corrected shop", (store.ui.value.page as HestiaReceiptSubmissionPage.Review).fields.shop)
            assertEquals(sent + "parse-text", fixture.actions)
        }
    }

    @Test
    fun aDoubleTapDeletesTheOldDraftAndReadsTheTextOnce() = runTest {
        val resume = CompletableDeferred<Unit>()
        var deletes = 0
        val fixture = ReceiptSubmissionFixture(this) { action ->
            if (action == "delete") {
                if (deletes++ == 0) throw HestiaFailure(HestiaFailureKind.Network)
                resume.await()
            }
            null
        }
        val store = fixture.store
        store.readText().join()
        store.backToText().join()

        val taps = listOf(store.readText(), store.readText(), store.close())
        assertTrue(store.ui.value.busy)
        assertTrue(store.ui.value.page is HestiaReceiptSubmissionPage.Text)
        assertEquals(listOf("parse-text", "delete", "delete"), fixture.actions)
        resume.complete(Unit)
        taps.forEach { it.join() }
        assertTrue(store.ui.value.page is HestiaReceiptSubmissionPage.Review)
        assertEquals(listOf("parse-text", "delete", "delete", "parse-text"), fixture.actions)
    }

    @Test
    fun aDraftThatWasLeftBehindGoesBeforeTheNextReceiptOfTheSameAccount() = runTest {
        // The delete was lost, or Hestia did it although the access had changed when it answered.
        for (deleted in listOf(false, true)) {
            val cleanup = HestiaReceiptDraftCleanup()
            lateinit var left: ReceiptSubmissionFixture
            left = ReceiptSubmissionFixture(this, cleanup = cleanup) { action ->
                if (action == "delete") {
                    if (!deleted) throw HestiaFailure(HestiaFailureKind.Network)
                    left.current = false
                }
                null
            }
            left.store.readText().join()
            left.store.close().join()
            assertEquals(HestiaReceiptSubmissionPage.Stopped, left.store.ui.value.page)

            val other = ReceiptSubmissionFixture(this, cleanup = cleanup, actor = "other-actor")
            other.store.readText().join()
            assertEquals(listOf("parse-text"), other.actions)

            val next = ReceiptSubmissionFixture(this, cleanup = cleanup, text = "Another fixture text")
            next.store.readText().join()
            assertEquals(if (deleted) listOf("parse-text") else listOf("delete", "parse-text"), next.actions)
            if (!deleted) assertEquals(left.requests.last().body, next.requests.first().body)

            val last = ReceiptSubmissionFixture(this, cleanup = cleanup)
            last.store.readText().join()
            assertEquals(listOf("parse-text"), last.actions)
        }
    }

    @Test
    fun aDraftThatNobodySawGoesBeforeTheNextReceipt() = runTest {
        // The person left before Hestia answered, or Hestia answered with lines that this app can't show.
        for (left in listOf(true, false)) {
            val cleanup = HestiaReceiptDraftCleanup()
            lateinit var fixture: ReceiptSubmissionFixture
            fixture = ReceiptSubmissionFixture(this, cleanup = cleanup, lines = if (left) ReadableLines else "null") {
                if (left) fixture.current = false
                null
            }
            fixture.store.readText().join()
            assertEquals(!left, fixture.store.ui.value.page is HestiaReceiptSubmissionPage.Text)
            assertEquals(listOf("parse-text"), fixture.actions)

            var answer: HestiaResponse? = HestiaResponse(503)
            val next = ReceiptSubmissionFixture(this, cleanup = cleanup) { action -> answer.takeIf { action == "delete" } }
            next.store.readText().join()
            assertEquals(R.string.hestia_submission_draft_uncertain, next.store.ui.value.issue)
            answer = null
            next.store.readText().join()
            assertTrue(next.store.ui.value.page is HestiaReceiptSubmissionPage.Review)
            assertEquals(listOf("delete", "delete", "parse-text"), next.actions)
        }
    }

    @Test
    fun aDraftIsDeletedOnceAndOnlyAReadingEndsWithAConflict() = runTest {
        val cleanup = HestiaReceiptDraftCleanup()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var answer: HestiaResponse? = HestiaResponse(409)
        val fixture = ReceiptSubmissionFixture(this, cleanup = cleanup) { action ->
            if (action != "delete") null else {
                started.complete(Unit)
                resume.await()
                answer
            }
        }
        cleanup.add(fixture.draft)
        // Nobody sees this try, so the conflict waits for the next reading, which is told.
        val unseen = launch { cleanup.settleUnseen(fixture.api) }
        started.await()
        val reading = fixture.store.readText()
        assertEquals(listOf("delete"), fixture.actions)
        resume.complete(Unit)
        unseen.join()
        reading.join()
        assertEquals(R.string.hestia_submission_changed, fixture.store.ui.value.issue)
        assertEquals(listOf("delete", "delete"), fixture.actions)

        answer = null
        cleanup.add(fixture.draft)
        cleanup.add(fixture.draft)
        val again = launch { cleanup.settleUnseen(fixture.api) }
        fixture.store.readText().join()
        again.join()
        assertTrue(fixture.store.ui.value.page is HestiaReceiptSubmissionPage.Review)
        assertEquals(listOf("delete", "delete", "delete", "parse-text"), fixture.actions)
    }

    @Test
    fun networkMalformedAndServerErrorsKeepTheTextWithAWarningAndSendNothingAgain() = runTest {
        val outcomes = listOf<() -> HestiaResponse>(
            { throw HestiaFailure(HestiaFailureKind.Network) },
            { HestiaResponse(200, """{"draft":{"status":"draft"}}""") },
            { HestiaResponse(503) },
        )
        for (response in outcomes) {
            val fixture = ReceiptSubmissionFixture(this) { action -> if (action == "parse-text") response() else null }
            val store = fixture.store
            store.readText().join()
            assertEquals(HestiaReceiptSubmissionPage.Text("Initial fixture text"), store.ui.value.page)
            assertEquals(R.string.hestia_submission_draft_uncertain, store.ui.value.issue)
            store.close().join()
            assertTrue(store.ui.value.closed)
            assertEquals(listOf("parse-text"), fixture.actions)
        }
        val fixture = ReceiptSubmissionFixture(this) { action -> if (action == "parse-text") HestiaResponse(400) else null }
        fixture.store.readText().join()
        assertEquals(HestiaReceiptSubmissionPage.Text("Initial fixture text"), fixture.store.ui.value.page)
        assertEquals(R.string.hestia_submission_rejected, fixture.store.ui.value.issue)
    }

    @Test
    fun singleKnownCardMatchIsPreselectedAndSentAsTheLink() = runTest {
        val fixture = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
            draftExtras = KnownSource + "\"document_kind\":null,\"payment_evidence\":[{\"gateway_status\":\"paid\"}],",
            confirmExtras = "\"linked\":true,",
        )
        val store = fixture.store
        store.readText().join()
        val review = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertTrue(review.showsBankTransaction)
        assertEquals("fixture-account-1", review.candidate?.accountId)
        store.save().join()
        assertEquals(HestiaReceiptSubmissionPage.Saved(linked = true), store.ui.value.page)
        val link = Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject["link"]!!.jsonObject
        assertEquals(JsonPrimitive("fixture-account-1"), link["account_id"])
        assertEquals(JsonPrimitive(fixtureRef(1)), link["entry_reference"])
        assertEquals(JsonPrimitive("fixture-candidate-token-1"), link["candidate_token"])
    }

    @Test
    fun ambiguousOrUnknownMatchesAreNeverPreselected() = runTest {
        val one = fixtureCandidates(fixtureCandidate(1))
        val cases = listOf(
            Preselection("card", fixtureCandidates(fixtureCandidate(1), fixtureCandidate(2)), KnownSource),
            Preselection("card", fixtureCandidates(fixtureCandidate(1, strength = "future")), KnownSource),
            Preselection("cash", one, KnownSource),
            Preselection("unknown", one, KnownSource),
            Preselection("blik", one, ""),
            Preselection("blik", one, "\"source_kind\":\"future\","),
            Preselection("blik", one, KnownSource + "\"document_kind\":\"future\","),
            Preselection("blik", one, KnownSource + "\"gateway_status\":\"future\","),
            Preselection("blik", one, KnownSource + "\"payment_evidence\":[{\"gateway_status\":\"future\"}],"),
            Preselection("blik", one, KnownSource + "\"payment_evidence\":[7],"),
            // A conflicting FX candidate is dropped before preselection, so it is never chosen.
            Preselection("card", fixtureCandidates(fixtureCandidate(1).withFx(ConflictingFxJson)), KnownSource),
        )
        for (case in cases) {
            val fixture = ReceiptSubmissionFixture(
                this, MatchGrants, payment = case.payment, candidates = case.candidates, draftExtras = case.extras,
            )
            fixture.store.readText().join()
            assertNull(case.toString(), (fixture.store.ui.value.page as HestiaReceiptSubmissionPage.Review).candidate)
        }
        val blik = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "blik", candidates = one,
            draftExtras = KnownSource + "\"gateway_status\":\"registered\",",
        )
        blik.store.readText().join()
        assertEquals("fixture-account-1", (blik.store.ui.value.page as HestiaReceiptSubmissionPage.Review).candidate?.accountId)
    }

    @Test
    fun editedShopOrNipAndCashPaymentSaveWithoutTheChosenLink() = runTest {
        val edits = listOf<HestiaReceiptReviewFields.() -> HestiaReceiptReviewFields>(
            { copy(shop = "Other fixture shop") },
            { copy(taxNumber = "1234563218") },
            { copy(payment = HestiaReceiptPayment.Cash) },
            { copy(payment = HestiaReceiptPayment.Mixed) },
            { copy(total = "5.50") },
            { copy(currency = "EUR") },
            { copy(kind = HestiaReceiptKind.Refund) },
        )
        for (edit in edits) {
            val fixture = ReceiptSubmissionFixture(
                this, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
                draftExtras = KnownSource, confirmExtras = "\"linked\":false,",
            )
            val store = fixture.store
            store.readText().join()
            store.editFields(edit)
            val review = store.ui.value.page as HestiaReceiptSubmissionPage.Review
            assertTrue(review.candidate != null)
            assertNull(review.link)
            store.save().join()
            assertEquals(HestiaReceiptSubmissionPage.Saved(linked = false), store.ui.value.page)
            assertEquals(JsonNull, Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject["link"])
        }
    }

    @Test
    fun anEditedTotalTakesTheMatchesAwayUntilItIsUndone() = runTest {
        val fixture = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
            draftExtras = KnownSource,
        )
        val store = fixture.store
        store.readText().join()
        fun review() = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        val match = review().offered.single()
        assertTrue(review().link === match)
        store.editFields { copy(total = "5.50") }
        assertTrue(review().offered.isEmpty())
        assertNull(review().link)
        // The same amount, written differently.
        store.editFields { copy(total = "4,5", currency = "pln") }
        assertTrue(review().offered.single() === match)
        assertTrue(review().link === match)
    }

    @Test
    fun lenientBooleanLiteralIsNotALinkOutcome() = runTest {
        val fixture = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
            draftExtras = KnownSource, confirmExtras = "\"linked\":TRUE,",
        )
        val store = fixture.store
        store.readText().join()
        assertTrue((store.ui.value.page as HestiaReceiptSubmissionPage.Review).link != null)
        store.save().join()
        assertEquals(HestiaReceiptSubmissionPage.Saved(linked = null), store.ui.value.page)
    }

    @Test
    fun whitespaceAndHiddenCharactersKeepTheMatchAndServerOutcomeWins() = runTest {
        val fixture = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
            draftExtras = KnownSource, confirmExtras = "\"linked\":\"yes\",",
        )
        val store = fixture.store
        store.readText().join()
        store.editFields { copy(shop = "  Fixture\u00A0 sh\u200Bop ", taxNumber = " ") }
        val review = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertFalse(review.matchFieldsEdited)
        assertTrue(review.link != null)
        // Stripped characters leave the match intact; expanding compatibility characters change it.
        store.editFields { copy(shop = "Fixture\u00A0shop\uE000\u0301") }
        assertFalse((store.ui.value.page as HestiaReceiptSubmissionPage.Review).matchFieldsEdited)
        store.editFields { copy(shop = "Fixture\u00A0shop\u2116") }
        val edited = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertTrue(edited.matchFieldsEdited)
        store.editFields { copy(shop = "Fixture shop") }
        assertFalse((store.ui.value.page as HestiaReceiptSubmissionPage.Review).matchFieldsEdited)
        store.save().join()
        assertEquals(HestiaReceiptSubmissionPage.Saved(linked = null), store.ui.value.page)
    }

    @Test
    fun selectionAcceptsOnlyTheDraftsCandidatesWhileIdle() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val fixture = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "card",
            candidates = fixtureCandidates(fixtureCandidate(1), fixtureCandidate(2)), confirmExtras = "\"linked\":true,",
        ) { action ->
            if (action == "confirm") {
                started.complete(Unit)
                resume.await()
            }
            null
        }
        val other = ReceiptSubmissionFixture(this, MatchGrants, candidates = fixtureCandidates(fixtureCandidate(3)))
        other.store.readText().join()
        val foreign = (other.store.ui.value.page as HestiaReceiptSubmissionPage.Review).draft.candidates.single()
        val store = fixture.store
        store.selectCandidate(foreign)
        assertTrue(store.ui.value.page is HestiaReceiptSubmissionPage.Text)
        store.readText().join()
        fun review() = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertNull(review().candidate)
        val second = review().draft.candidates[1]
        store.selectCandidate(second)
        assertTrue(review().candidate === second)
        store.selectCandidate(foreign)
        assertTrue(review().candidate === second)
        store.selectCandidate(null)
        assertNull(review().candidate)
        store.selectCandidate(second)
        val saving = store.save()
        started.await()
        store.selectCandidate(null)
        assertTrue(review().candidate === second)
        resume.complete(Unit)
        saving.join()
        assertEquals(HestiaReceiptSubmissionPage.Saved(linked = true), store.ui.value.page)
        val link = Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject["link"]!!.jsonObject
        assertEquals(JsonPrimitive(fixtureRef(2)), link["entry_reference"])
    }

    @Test
    fun bankTransactionSectionNeedsMatchGrantKnownKindAndALinkablePayment() = runTest {
        val noGrant = ReceiptSubmissionFixture(this, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)))
        noGrant.store.readText().join()
        val hidden = noGrant.store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertFalse(hidden.showsBankTransaction)
        assertTrue(hidden.draft.candidates.isEmpty())
        val granted = ReceiptSubmissionFixture(this, MatchGrants, payment = "card")
        granted.store.readText().join()
        assertTrue((granted.store.ui.value.page as HestiaReceiptSubmissionPage.Review).showsBankTransaction)
        granted.store.editFields { copy(kind = null) }
        assertFalse((granted.store.ui.value.page as HestiaReceiptSubmissionPage.Review).showsBankTransaction)
        granted.store.editFields { copy(kind = HestiaReceiptKind.Refund, payment = HestiaReceiptPayment.Cash) }
        assertFalse((granted.store.ui.value.page as HestiaReceiptSubmissionPage.Review).showsBankTransaction)
    }

    @Test
    fun refusedLinkKeepsTheDraftForAnUnlinkedSave() = runTest {
        for (code in listOf("budget_receipt_tx_already_linked", "budget_receipt_stale_source")) {
            var confirms = 0
            val fixture = ReceiptSubmissionFixture(
                this, MatchGrants, payment = "card",
                candidates = fixtureCandidates(fixtureCandidate(1), fixtureCandidate(2)),
            ) { action ->
                if (action == "confirm" && confirms++ == 0) HestiaResponse(409, """{"ok":false,"error":"$code"}""") else null
            }
            val store = fixture.store
            store.readText().join()
            val first = (store.ui.value.page as HestiaReceiptSubmissionPage.Review).candidates.first()
            store.selectCandidate(first)
            store.save().join()
            val review = store.ui.value.page as HestiaReceiptSubmissionPage.Review
            assertEquals(R.string.hestia_submission_link_rejected, store.ui.value.issue)
            assertNull(review.candidate)
            assertEquals(listOf("fixture-account-2"), review.candidates.map { it.accountId })
            store.selectCandidate(first)
            assertNull((store.ui.value.page as HestiaReceiptSubmissionPage.Review).candidate)
            store.save().join()
            assertEquals(HestiaReceiptSubmissionPage.Saved(linked = false), store.ui.value.page)
            assertEquals(listOf("parse-text", "confirm", "confirm"), fixture.actions)
            val bodies = fixture.requests.drop(1).map { Json.parseToJsonElement(it.body!!).jsonObject }
            assertEquals(JsonPrimitive(fixtureRef(1)), bodies[0]["link"]!!.jsonObject["entry_reference"])
            assertEquals(JsonNull, bodies[1]["link"])
            assertEquals(bodies[0]["expected_version"], bodies[1]["expected_version"])
        }
    }

    @Test
    fun aDateTooFarFromTheLinkedTransactionNamesTheLinkAndKeepsTheMatch() = runTest {
        val refusal = HestiaResponse(400, """{"ok":false,"error":"budget_receipt_invalid_request"}""")
        var refuse = true
        val fixture = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
            draftExtras = KnownSource,
        ) { action -> refusal.takeIf { action == "confirm" && refuse } }
        val store = fixture.store
        store.readText().join()
        val match = (store.ui.value.page as HestiaReceiptSubmissionPage.Review).candidate
        assertNotNull(match)
        store.editFields { copy(date = LocalDate.of(2026, 12, 20)) }
        store.save().join()
        val review = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertEquals(R.string.hestia_submission_link_suspected, store.ui.value.issue)
        assertSame(match, review.candidate)
        assertEquals(LocalDate.of(2026, 12, 20), review.fields.date)

        // Without the link, the same answer has another reason.
        store.selectCandidate(null)
        assertNull(store.ui.value.issue)
        store.save().join()
        assertEquals(R.string.hestia_submission_rejected, store.ui.value.issue)

        refuse = false
        store.save().join()
        assertEquals(HestiaReceiptSubmissionPage.Saved(linked = false), store.ui.value.page)
        val links = fixture.requests.drop(1).map { Json.parseToJsonElement(it.body!!).jsonObject["link"] }
        assertEquals(JsonPrimitive(fixtureRef(1)), links[0]!!.jsonObject["entry_reference"])
        assertEquals(listOf(JsonNull, JsonNull), links.drop(1))
    }

    @Test
    fun uncodedConflictOnALinkedSaveStaysUncertain() = runTest {
        val fixture = ReceiptSubmissionFixture(
            this, MatchGrants, payment = "card", candidates = fixtureCandidates(fixtureCandidate(1)),
            draftExtras = KnownSource,
        ) { action -> if (action == "confirm") HestiaResponse(409) else null }
        fixture.store.readText().join()
        fixture.store.save().join()
        assertEquals(HestiaReceiptSubmissionPage.Stopped, fixture.store.ui.value.page)
        assertEquals(R.string.hestia_submission_uncertain, fixture.store.ui.value.issue)
    }

    private data class DeleteOutcome(val status: Int, val body: String, val issue: Int?)

    private data class Preselection(val payment: String, val candidates: String, val extras: String)
}

private class ReceiptSubmissionFixture(
    requestsScope: CoroutineScope,
    grants: List<String> = listOf(ReceiptAddGrant),
    payment: String = "cash",
    candidates: String = "[]",
    draftExtras: String = "",
    confirmExtras: String = "\"linked\":false,",
    date: String = "2026-12-03",
    text: String = "Initial fixture text",
    cleanup: HestiaReceiptDraftCleanup = HestiaReceiptDraftCleanup(),
    actor: String = "fixture-actor",
    lines: String = ReadableLines,
    override: suspend (String) -> HestiaResponse? = { null },
) {
    private val receiptId = "11111111-2222-4333-8444-555555555555"
    val requests = mutableListOf<HestiaRequest>()
    val actions get() = requests.map { it.path.substringAfterLast('/') }
    var current = true

    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val session = HestiaSession(origin, actor, "fixture-installation-token")
    private val grantList = grants.joinToString(",", "[", "]") { "\"$it\"" }
    private val authorization = HestiaDeviceAuthorization.decode(session, Json.parseToJsonElement("""
        {"user":"$actor","own_budget":null,"delegated_receipts":{"can_use":true,
         "permissions":$grantList}}
    """).jsonObject, false)
    private val credential = checkNotNull(HestiaDeviceCredential.fromExchange(session, Json.parseToJsonElement("""
        {"actor":"$actor","owner":"fixture-owner","owner_key":"${"x".repeat(43)}","scope":"receipts",
         "token_id":"fixture-slot","expires_at":"2031-01-02T03:04:05Z","token":"fixture-receipt-token",
         "issued_permissions":$grantList}
    """).jsonObject))
    val api = HestiaReceiptSubmissionApi(authorization, credential, { current }) { request ->
        requests += request
        val action = request.path.substringAfterLast('/')
        override(action) ?: when (action) {
            "parse-text" -> HestiaResponse(200, """
                {"receipt_id":"$receiptId","version":7,"draft":{"receipt_id":"$receiptId","version":7,
                 "status":"draft","raw_shop_name":"Fixture shop","receipt_date":"$date","receipt_time":"12:34",
                 "receipt_kind":"purchase","payment_method":"$payment","total_amount":"4.50","currency":"PLN",$draftExtras
                 "lines":$lines},"candidates":$candidates}
            """)
            "confirm" -> HestiaResponse(
                200, """{"ok":true,"receipt":{"receipt_id":"$receiptId","version":8,$confirmExtras"status":"confirmed"}}""",
            )
            "delete" -> HestiaResponse(200, """{"ok":true,"deleted":true}""")
            else -> error("Unexpected route")
        }
    }
    val store = HestiaReceiptSubmissionStore(api, requestsScope, text, HestiaReceiptTextSource.LocalOcr, cleanup = cleanup)

    /** What a discarded draft of this account leaves behind. */
    val draft = HestiaDiscardedReceiptDraft(receiptId, 7, origin, actor, credential.ownerKey)
}

private const val ReadableLines = """[{"line_no":1,"line_kind":"item","raw_name":"Fixture item","quantity":"1","raw_unit":null,
    "unit_price_raw":null,"gross_line_total":"4.50","discount_amount":"0","net_line_total":"4.50","ptu_code":null}]"""

private const val ReceiptAddGrant = "budget.receipts.add"
private const val RevokedDevice = """{"ok":false,"error":"device_token_revoked"}"""
private const val ReceiptMatchGrant = "budget.receipts.match"
private val MatchGrants = listOf(ReceiptAddGrant, ReceiptMatchGrant)
private const val KnownSource = "\"source_kind\":\"local_ocr\","

private fun fixtureCandidate(index: Int, strength: String = "nip", hit: Boolean = true, date: String? = "2026-12-03") = """
    {"account_id":"fixture-account-$index","entry_reference":"${fixtureRef(index)}","amount":"4.5$index",
     "currency":"PLN","credit_debit_indicator":"DBIT","transaction_date":${date?.let { "\"$it\"" } ?: "null"},"booking_date":null,
     "value_date":null,"merchant_token_hit":$hit,"match_strength":"$strength","date_distance":0,
     "candidate_token":"fixture-candidate-token-$index"}
"""

private const val ConflictingFxJson = """{"source":"bank_original","receipt_amount":"1.00","receipt_currency":"EUR",
    "booked_amount":"4.51","booked_currency":"PLN","implied_rate":"4.51","quote":null,"stated_rate":null,"explicit_fee":null,"conflicting":true}"""

private fun String.withFx(fx: String) = trimEnd().removeSuffix("}") + ",\"fx\":$fx}"

private fun String.withLabel(label: String) = trimEnd().removeSuffix("}") + ",\"account_label\":\"$label\"}"

private fun fixtureRef(index: Int) = index.toString(16).padStart(64, '0')

private fun fixtureCandidates(vararg items: String) = items.joinToString(",", "[", "]")
