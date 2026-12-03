package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w450dp-h950dp")
class HestiaReceiptSubmissionScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun rendersTextAndReceiptFormThenSavesAndCloses() {
        val fixture = ReceiptSubmissionFixture()
        var closed = false
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store) { closed = true } }
        }
        compose.onNodeWithText("Read receipt").performClick()
        compose.onNodeWithText("Fixture shop").assertIsDisplayed()
        compose.onNodeWithText("Dec 3, 2026").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("Cash").performClick()
        compose.onNodeWithText("Card").performClick()
        compose.onNode(hasSetTextAction() and hasText("12:34")).performTextReplacement("08:07")
        compose.onNode(hasSetTextAction() and hasText("4.50")).performTextReplacement("4,50")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
        compose.onNodeWithText("Receipt saved").assertIsDisplayed()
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
        val fixture = ReceiptSubmissionFixture { action -> if (action == "confirm") HestiaResponse(409) else null }
        var closed = false
        compose.setContent {
            MaterialTheme { HestiaReceiptSubmissionScreen(fixture.store, onClose = { closed = true }) }
        }
        compose.onNodeWithText("Read receipt").performClick()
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
}

class HestiaReceiptSubmissionStoreTest {
    @Test
    fun readEditsAndSavesOneVersionWhileSecondTapIsIgnored() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val fixture = ReceiptSubmissionFixture { action ->
            if (action == "confirm") {
                started.complete(Unit)
                resume.await()
            }
            null
        }
        val store = fixture.store
        store.readText()
        val reviewed = store.ui.value.page as HestiaReceiptSubmissionPage.Review
        assertEquals("Fixture shop", reviewed.fields.shop)
        assertEquals(LocalDate.of(2026, 12, 3), reviewed.fields.date)
        assertEquals(HestiaReceiptKind.Purchase, reviewed.fields.kind)
        assertEquals(HestiaReceiptPayment.Cash, reviewed.fields.payment)
        assertEquals(listOf(HestiaReceiptReviewLine("Fixture item", "4.50")), reviewed.lines)
        store.editFields { copy(shop = "Reviewed fixture shop", total = "4,50", currency = "pln") }
        val firstSave = async { store.save() }
        started.await()
        assertTrue(store.ui.value.busy)
        store.save()
        assertFalse(store.close())
        resume.complete(Unit)
        firstSave.await()
        assertEquals(HestiaReceiptSubmissionPage.Saved, store.ui.value.page)
        assertFalse(store.ui.value.busy)
        assertEquals(listOf("parse-text", "confirm"), fixture.actions)
        val sent = Json.parseToJsonElement(fixture.requests.last().body!!).jsonObject
        assertEquals(JsonPrimitive("Reviewed fixture shop"), sent["raw_shop_name"])
        assertEquals(JsonPrimitive(7), sent["expected_version"])
        assertEquals(JsonPrimitive("4.50"), sent["total_amount"])
        assertEquals(JsonPrimitive("PLN"), sent["currency"])
        assertNull(sent["lines"])
    }

    @Test
    fun backToTextAndCancelDiscardOnlyTheirCurrentDraft() = runTest {
        val fixture = ReceiptSubmissionFixture()
        val store = fixture.store
        store.readText()
        store.backToText()
        assertEquals(HestiaReceiptSubmissionPage.Text("Initial fixture text"), store.ui.value.page)
        store.editText("Updated fixture text")
        store.readText()
        assertTrue(store.close())
        assertEquals(HestiaReceiptSubmissionPage.Stopped, store.ui.value.page)
        assertEquals(listOf("parse-text", "delete", "parse-text", "delete"), fixture.actions)
        fixture.requests.filter { it.path.endsWith("/delete") }.forEach { request ->
            assertEquals(JsonPrimitive(7), Json.parseToJsonElement(request.body!!).jsonObject["expected_version"])
        }
    }

    @Test
    fun conflictOrLostReplyBlocksRepeatSaveAndDiscard() = runTest {
        for (failWithNetwork in listOf(false, true)) {
            val fixture = ReceiptSubmissionFixture { action ->
                if (action != "confirm") null else if (failWithNetwork) throw HestiaFailure(HestiaFailureKind.Network)
                else HestiaResponse(409)
            }
            val store = fixture.store
            store.readText()
            store.save()
            assertEquals(HestiaReceiptSubmissionPage.Stopped, store.ui.value.page)
            assertEquals(R.string.hestia_submission_uncertain, store.ui.value.issue)
            store.save()
            store.backToText()
            assertTrue(store.close())
            assertEquals(listOf("parse-text", "confirm"), fixture.actions)
        }
    }

    @Test
    fun expiredPermissionErasesReviewAndInvalidFieldsNeverSendConfirmation() = runTest {
        lateinit var fixture: ReceiptSubmissionFixture
        fixture = ReceiptSubmissionFixture { action ->
            if (action == "confirm") fixture.current = false
            null
        }
        val store = fixture.store
        store.readText()
        store.editFields { copy(taxNumber = "111", total = "0") }
        store.save()
        assertEquals(listOf("parse-text"), fixture.actions)
        store.editFields { copy(taxNumber = "", total = "4.50") }
        assertTrue(runCatching { store.save() }.exceptionOrNull() is CancellationException)
        assertEquals(HestiaReceiptSubmissionPage.Stopped, store.ui.value.page)
        assertEquals(R.string.hestia_submission_access, store.ui.value.issue)
        store.save()
        assertEquals(listOf("parse-text", "confirm"), fixture.actions)
    }

    @Test
    fun definiteRejectionAllowsEditingWhereDeniedOrMissingDraftClearsReview() = runTest {
        val outcomes = mapOf(
            400 to R.string.hestia_submission_rejected,
            401 to R.string.hestia_submission_access,
            404 to R.string.hestia_submission_missing,
        )
        for ((status, issue) in outcomes) {
            val fixture = ReceiptSubmissionFixture { action -> if (action == "confirm") HestiaResponse(status) else null }
            val store = fixture.store
            store.readText()
            store.save()
            assertEquals(issue, store.ui.value.issue)
            assertEquals(status == 400, store.ui.value.page is HestiaReceiptSubmissionPage.Review)
        }
    }

    @Test
    fun discardOfExpiredDraftReturnsToTextAndChangedDraftRemainsUntouched() = runTest {
        for (status in listOf(404, 409, 503)) {
            val fixture = ReceiptSubmissionFixture { action -> if (action == "delete") HestiaResponse(status) else null }
            val store = fixture.store
            store.readText()
            store.backToText()
            val ui = store.ui.value
            when (status) {
                404 -> assertEquals(HestiaReceiptSubmissionPage.Text("Initial fixture text"), ui.page)
                409 -> assertEquals(R.string.hestia_submission_changed, ui.issue)
                503 -> assertEquals(R.string.hestia_submission_rejected, ui.issue)
            }
            assertEquals(listOf("parse-text", "delete"), fixture.actions)
        }
    }
}

private class ReceiptSubmissionFixture(override: suspend (String) -> HestiaResponse? = { null }) {
    private val receiptId = "11111111-2222-4333-8444-555555555555"
    val requests = mutableListOf<HestiaRequest>()
    val actions get() = requests.map { it.path.substringAfterLast('/') }
    var current = true

    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val session = HestiaSession(origin, "fixture-actor", "fixture-installation-token")
    private val authorization = HestiaDeviceAuthorization.decode(session, Json.parseToJsonElement("""
        {"user":"fixture-actor","own_budget":null,"delegated_receipts":{"can_use":true,
         "permissions":["budget.receipts.add"]}}
    """).jsonObject, false)
    private val credential = checkNotNull(HestiaDeviceCredential.fromExchange(session, Json.parseToJsonElement("""
        {"actor":"fixture-actor","owner":"fixture-owner","owner_key":"${"x".repeat(43)}","scope":"receipts",
         "token_id":"fixture-slot","expires_at":"2031-01-02T03:04:05Z","token":"fixture-receipt-token",
         "issued_permissions":["budget.receipts.add"]}
    """).jsonObject))
    private val api = HestiaReceiptSubmissionApi(authorization, credential, { current }) { request ->
        requests += request
        val action = request.path.substringAfterLast('/')
        override(action) ?: when (action) {
            "parse-text" -> HestiaResponse(200, """
                {"receipt_id":"$receiptId","version":7,"draft":{"receipt_id":"$receiptId","version":7,
                 "status":"draft","raw_shop_name":"Fixture shop","receipt_date":"2026-12-03","receipt_time":"12:34",
                 "receipt_kind":"purchase","payment_method":"cash","total_amount":"4.50","currency":"PLN",
                 "lines":[{"raw_name":"Fixture item","net_line_total":"4.50"}]},"candidates":[]}
            """)
            "confirm" -> HestiaResponse(200, """{"ok":true,"receipt":{"receipt_id":"$receiptId","version":8,"status":"confirmed"}}""")
            "delete" -> HestiaResponse(200, """{"ok":true,"deleted":true}""")
            else -> error("Unexpected route")
        }
    }
    val store = HestiaReceiptSubmissionStore(api, "Initial fixture text", HestiaReceiptTextSource.LocalOcr)
}
