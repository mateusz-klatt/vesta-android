package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import ie.klatt.vesta.ReceiptReviewFixtures.ConflictingFx
import ie.klatt.vesta.ReceiptReviewFixtures.EntryA
import ie.klatt.vesta.ReceiptReviewFixtures.EntryB
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.Fx
import ie.klatt.vesta.ReceiptReviewFixtures.Routes
import ie.klatt.vesta.ReceiptReviewFixtures.Unsupported
import ie.klatt.vesta.ReceiptReviewFixtures.candidate
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import ie.klatt.vesta.ReceiptReviewFixtures.scope
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaReceiptCandidateLabelsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun decoderKeepsOnlyAMaskedFourDigitLabelAndNeverDropsTheCandidateForIt() {
        assertEquals(LabelA, decodeOne(JsonPrimitive(LabelA))?.accountLabel)
        assertEquals("•• 0000", decodeOne(JsonPrimitive("•• 0000"))?.accountLabel)
        assertNull(requireNotNull(decodeOne(null)).accountLabel)
        val malformed: List<JsonElement> = listOf(
            JsonNull,
            JsonPrimitive(""),
            JsonPrimitive("•• 12345"),
            JsonPrimitive("•• 1234" + "9".repeat(300)),
            JsonPrimitive("1234"),
            JsonPrimitive("** 1234"),
            JsonPrimitive("•• 12a4"),
            JsonPrimitive(LabelA.dropLast(1)),
            JsonPrimitive(" $LabelA"),
            JsonPrimitive("$LabelA "),
            JsonPrimitive("${LabelA.dropLast(1)}\u0664"),
            JsonPrimitive(LabelA.replace(' ', '\u00A0')),
            JsonPrimitive(1234),
            JsonPrimitive(true),
            JsonArray(listOf(JsonPrimitive(LabelA))),
            buildJsonObject { put("label", LabelA) },
        )
        for (value in malformed) {
            val decoded = decodeOne(value)
            assertNotNull("A malformed label must not drop the candidate: $value", decoded)
            assertNull("A malformed label is treated as absent: $value", decoded?.accountLabel)
        }
    }

    @Test
    fun labelsAreAppendedOnlyToRowsThatWouldOtherwiseReadTheSame() {
        assertEquals(
            listOf("d · 1 · $LabelA", "d · 1 · $LabelB", "e · 1"),
            receiptCandidateRowTexts(listOf("d · 1", "d · 1", "e · 1"), listOf(LabelA, LabelB, LabelC)),
        )
        assertEquals(
            listOf("d · 1", "d · 2"),
            receiptCandidateRowTexts(listOf("d · 1", "d · 2"), listOf(LabelA, LabelB)),
        )
        assertEquals(
            listOf("d · 1 · $LabelA", "d · 1"),
            receiptCandidateRowTexts(listOf("d · 1", "d · 1"), listOf(LabelA, null)),
        )
        assertEquals(emptyList<String>(), receiptCandidateRowTexts(emptyList(), emptyList()))
        // The same headline with a different FX body is not a collision; an identical body is.
        assertEquals(
            listOf("d · 1", "d · 1"),
            receiptCandidateRowTexts(
                listOf("d · 1", "d · 1"), listOf(LabelA, LabelB), listOf("d · 1" to false, "d · 1" to true),
            ),
        )
        assertEquals(
            listOf("d · 1 · $LabelA", "d · 1 · $LabelB"),
            receiptCandidateRowTexts(
                listOf("d · 1", "d · 1"), listOf(LabelA, LabelB), listOf("d · 1" to false, "d · 1" to false),
            ),
        )
    }

    @Test
    fun reviewEvidenceDetailAsksForCandidateTextsAndKeepsItsFallbacks() = runTest {
        val withTexts = HestiaReceiptEvidenceTest.evidenceReply(
            candidates = listOf(
                withLabel(candidate(EntryA, fx = Fx), LabelA).withFields(
                    "counterparty" to JsonPrimitive("Fixture Bakery"),
                    "title" to JsonPrimitive("Card payment"),
                ),
            ),
        )
        val current = Routes(detail = withTexts)
        val detail = HestiaReceiptInboxApi(current).evidenceDetail(scope(), FirstId) { true }
        assertEquals(listOf("0.114.0"), current.requests.map { it.contractVersion })
        assertEquals(HestiaReceiptInboxContract.Fx, detail.contract)
        assertEquals(LabelA, detail.candidates.single().accountLabel)
        assertEquals("Fixture Bakery", detail.candidates.single().counterparty)
        assertEquals("Card payment", detail.candidates.single().title)
        assertEquals(HestiaReceiptEvidenceTest.Target, detail.evidenceTarget)

        // A Hestia from 0.82.0 to 0.113.0 refuses 0.114.0; labels and evidence are still read without bank texts.
        val labelled = HestiaReceiptEvidenceTest.evidenceReply(candidates = listOf(withLabel(candidate(EntryA, fx = Fx), LabelA)))
        val labelFallback = Routes(detail = labelled, detailFirst = Unsupported)
        val labelDetail = HestiaReceiptInboxApi(labelFallback).evidenceDetail(scope(), FirstId) { true }
        assertEquals(listOf("0.114.0", "0.82.0"), labelFallback.requests.map { it.contractVersion })
        assertEquals(LabelA, labelDetail.candidates.single().accountLabel)
        assertNull(labelDetail.candidates.single().counterparty)
        assertNull(labelDetail.candidates.single().title)

        // A Hestia from 0.74.0 to 0.81.0 refuses 0.114.0 and 0.82.0; evidence is still read, without labels or texts.
        val olderVersions = mutableListOf<String?>()
        val olderResponses = ArrayDeque(listOf(
            Unsupported,
            Unsupported,
            HestiaReceiptEvidenceTest.evidenceReply(candidates = listOf(candidate(EntryA, fx = Fx))),
        ))
        val fallback = HestiaReceiptInboxApi { request ->
            olderVersions.add(request.contractVersion)
            olderResponses.removeFirst()
        }.evidenceDetail(scope(), FirstId) { true }
        assertEquals(listOf("0.114.0", "0.82.0", "0.74.0"), olderVersions)
        assertNotNull(fallback.candidates.single().fx)
        assertNull(fallback.candidates.single().accountLabel)
        assertNull(fallback.candidates.single().counterparty)
        assertEquals(HestiaReceiptEvidenceTest.Target, fallback.evidenceTarget)

        // A 429 on 0.114.0 is never read as an older Hestia, and it arms the evidence-detail cooldown.
        val review = scope()
        val cooldown = HestiaReceiptEvidenceDetailCooldown(
            monotonicNanos = { 1_000_000_000L },
            wallClock = { Instant.parse("2032-01-01T00:00:00Z") },
        )
        val limited = Routes(
            detail = withTexts,
            detailFirst = HestiaResponse(429, """{"error":"device_token_rate_limited"}""", retryAfter = "30"),
        )
        val failure = assertThrows(HestiaReceiptInboxFailure::class.java) {
            kotlinx.coroutines.runBlocking {
                HestiaReceiptInboxApi(limited).evidenceDetail(review, FirstId, cooldown) { true }
            }
        }
        assertEquals(HestiaReceiptInboxFailureKind.RateLimited, failure.kind)
        assertEquals(listOf("0.114.0"), limited.requests.map { it.contractVersion })
        assertEquals(30.0, requireNotNull(cooldown.remainingSeconds(review.cooldownKey)), 0.001)

        // The ordinary read is unchanged.
        val ordinary = Routes(detail = withTexts)
        HestiaReceiptInboxApi(ordinary).detail(scope(), FirstId) { true }
        HestiaReceiptInboxApi(ordinary).detail(scope(canMatch = false), FirstId) { true }
        assertEquals(listOf("0.70.0", "0.60.0"), ordinary.requests.map { it.contractVersion })
    }

    @Test
    fun aLoneSimilarAmountGuessIsDroppedAndReviewReasonIsTolerated() = runTest {
        // From 0.75.0 Hestia offers a weak similar-amount guess only when nothing else matches. Like iOS, review never shows it.
        val receipt = receiptJson(extra = mapOf("review_reason" to JsonPrimitive("attachment_unreadable")))
        val guess = candidate(EntryA, strength = "weak", rule = "similar_amount")
        val routes = Routes(detail = HestiaReceiptEvidenceTest.evidenceReply(receipt = receipt, target = null, candidates = listOf(guess)))
        val read = HestiaReceiptInboxApi(routes).evidenceDetail(scope(), FirstId) { true }
        assertEquals(emptyList<HestiaReceiptCandidate>(), read.candidates)
        assertNull(read.evidenceTarget)
        assertEquals(FirstId, read.summary.id)
        assertEquals(true, decodeOne(null, rule = "similar_amount")?.isSimilarAmount)

        // Other match rules still reach the review store, which keeps its own filter.
        val roundUp = Routes(detail = detailReply(candidates = listOf(candidate(EntryA, rule = "rounded_up"))))
        val kept = HestiaReceiptInboxApi(roundUp).detail(scope(), FirstId) { true }.candidates.single()
        assertEquals(true, kept.hasMatchRule)
        assertEquals(false, kept.isSimilarAmount)
    }

    @Test
    fun anEvidenceTargetWithoutCandidatesIsSuggestedAt082() = runTest {
        val routes = Routes(detail = HestiaReceiptEvidenceTest.evidenceReply(candidates = emptyList()))
        val read = HestiaReceiptInboxApi(routes).evidenceDetail(scope(), FirstId) { true }
        assertEquals(listOf("0.114.0"), routes.requests.map { it.contractVersion })
        assertEquals(emptyList<HestiaReceiptCandidate>(), read.candidates)
        assertEquals(HestiaReceiptEvidenceTest.Target, read.evidenceTarget)
    }

    @Test
    fun reviewShowsTheAccountLabelOnlyOnCollidingRows() {
        val state = mutableStateOf(ui(listOf(
            withLabel(candidate(EntryA), LabelA),
            withLabel(candidate(EntryB), LabelB),
            withLabel(candidate(EntryC, booking = "2030-04-06"), LabelC),
        )))
        compose.setContent {
            MaterialTheme { HestiaReceiptInboxScreen(state.value, {}, {}, {}, {}, {}, NoReview) }
        }
        compose.onAllNodesWithText("Apr 5, 2030 · ", substring = true).assertCountEquals(2)
        compose.onAllNodesWithText(" · $LabelA", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(" · $LabelB", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("Apr 6, 2030 · ", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(LabelC, substring = true).assertCountEquals(0)

        // Only the colliding row that has a label shows one.
        compose.runOnIdle { state.value = ui(listOf(withLabel(candidate(EntryA), LabelA), candidate(EntryB))) }
        compose.onAllNodesWithText("Apr 5, 2030 · ", substring = true).assertCountEquals(2)
        compose.onAllNodesWithText(" · $LabelA", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("••", substring = true).assertCountEquals(1)

        // Rows already told apart keep their plain text.
        compose.runOnIdle {
            state.value = ui(listOf(
                withLabel(candidate(EntryA), LabelA),
                withLabel(candidate(EntryC, booking = "2030-04-06"), LabelC),
            ))
        }
        compose.onAllNodesWithText("••", substring = true).assertCountEquals(0)
        compose.onNode(hasText("Apr 6, 2030 · ", substring = true)).assertExists()
    }

    @Test
    fun reviewRowsThatDifferByFxStayUnlabelled() {
        val otherFx = JsonObject(Fx + ("booked_amount" to JsonPrimitive("99.99")))
        showReview(listOf(
            withLabel(candidate(EntryA), LabelA),
            withLabel(candidate(EntryB, fx = Fx), LabelB),
            withLabel(candidate(EntryC, fx = ConflictingFx), LabelC),
            withLabel(candidate(EntryD, fx = otherFx), LabelD),
        ))
        compose.onAllNodesWithText("Apr 5, 2030 · ", substring = true).assertCountEquals(4)
        compose.onAllNodesWithText("••", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Conflicting conversion evidence").assertExists()
        compose.onAllNodesWithText("Receipt amount", substring = true).assertCountEquals(3)
    }

    @Test
    fun reviewIdenticalFxTwinsShowTheAccountLabel() {
        showReview(listOf(
            withLabel(candidate(EntryA, fx = Fx), LabelA),
            withLabel(candidate(EntryB, fx = Fx), LabelB),
        ))
        compose.onAllNodesWithText(" · $LabelA", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(" · $LabelB", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("Receipt amount", substring = true).assertCountEquals(2)
    }

    @Test
    fun sameDayWithADifferentAmountOrCurrencyStaysUnlabelled() {
        showReview(listOf(
            withLabel(candidate(EntryA), LabelA),
            withLabel(candidate(EntryB).withFields("amount" to JsonPrimitive("-15.00")), LabelB),
            withLabel(candidate(EntryC).withFields("currency" to JsonPrimitive("EUR")), LabelC),
        ))
        compose.onAllNodesWithText("Apr 5, 2030 · ", substring = true).assertCountEquals(3)
        compose.onAllNodesWithText("••", substring = true).assertCountEquals(0)
    }

    @Test
    fun aNullBookingDateFallsBackToTheTransactionDateWhenRowsCollide() {
        val fallenBack = candidate(EntryA).withFields(
            "booking_date" to JsonNull,
            "transaction_date" to JsonPrimitive("2030-04-05"),
        )
        val otherDay = candidate(EntryC).withFields(
            "booking_date" to JsonNull,
            "transaction_date" to JsonPrimitive("2030-04-06"),
        )
        showReview(listOf(
            withLabel(fallenBack, LabelA),
            withLabel(candidate(EntryB, booking = "2030-04-05"), LabelB),
            withLabel(otherDay, LabelC),
        ))
        compose.onAllNodesWithText(" · $LabelA", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(" · $LabelB", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("Apr 6, 2030 · ", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(LabelC, substring = true).assertCountEquals(0)
    }

    @Test
    fun aCancelledOrStaleUnsupportedContractDoesNotSend074() = runTest {
        val ready = detailReply()
        var checks = 0
        val stale = Routes(detail = ready, detailFirst = Unsupported)
        try {
            HestiaReceiptInboxApi(stale).evidenceDetail(scope(), FirstId) { ++checks < 4 }
            fail("A stale unsupported read must not fall through")
        } catch (failure: CancellationException) {
            assertEquals("Receipt review scope changed", failure.message)
        }
        assertEquals(4, checks)
        assertEquals(listOf("0.114.0"), stale.requests.map { it.contractVersion })

        val cancelled = Routes(detail = ready, detailFirst = Unsupported)
        lateinit var job: Job
        val api = HestiaReceiptInboxApi { request ->
            val response = cancelled.execute(request)
            job.cancel()
            response
        }
        job = launch { api.evidenceDetail(scope(), FirstId) { true } }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("0.114.0"), cancelled.requests.map { it.contractVersion })
    }

    @Test
    fun aFailed114ReadNeverRetriesOlderContracts() = runTest {
        val ready = detailReply()
        val refusals = listOf(
            HestiaResponse(503) to HestiaReceiptInboxFailureKind.Unavailable,
            HestiaResponse(400, """{"error":"budget_receipt_invalid_request"}""") to
                HestiaReceiptInboxFailureKind.InvalidResponse,
        )
        for ((response, kind) in refusals) {
            val routes = Routes(detail = ready, detailFirst = response)
            val failure = assertThrows(HestiaReceiptInboxFailure::class.java) {
                kotlinx.coroutines.runBlocking {
                    HestiaReceiptInboxApi(routes).evidenceDetail(scope(), FirstId) { true }
                }
            }
            assertEquals(kind, failure.kind)
            assertEquals(listOf("0.114.0"), routes.requests.map { it.contractVersion })
        }
        val versions = mutableListOf<String?>()
        val offline = HestiaReceiptInboxApi { request ->
            versions.add(request.contractVersion)
            throw HestiaFailure(HestiaFailureKind.Network)
        }
        val failure = assertThrows(HestiaReceiptInboxFailure::class.java) {
            kotlinx.coroutines.runBlocking { offline.evidenceDetail(scope(), FirstId) { true } }
        }
        assertEquals(HestiaReceiptInboxFailureKind.Network, failure.kind)
        assertEquals(listOf("0.114.0"), versions)
    }

    @Test
    fun bankTextsOrderRedactionDeduplicationBidiAndDetailDialog() {
        val item = candidate(EntryA).withFields(
            "counterparty" to JsonPrimitive("  Corner Bakery  "),
            "title" to JsonPrimitive("  Long remittance line for fixture testing  "),
        )
        val decoded = HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(listOf(item))) }).single()
        assertEquals(listOf("Corner Bakery", "Long remittance line for fixture testing"), receiptCandidateBankTexts(decoded).lines)

        // [usunięto], blanks, duplicates, and malformed values are dropped without dropping the candidate.
        val redacted = candidate(EntryA).withFields(
            "counterparty" to JsonPrimitive("[usunięto]"),
            "title" to JsonPrimitive("Invoice 42"),
        )
        assertEquals(listOf("Invoice 42"), receiptCandidateBankTexts(decodeJson(redacted)).lines)
        val bothRedacted = candidate(EntryA).withFields(
            "counterparty" to JsonPrimitive("  [usunięto]  "),
            "title" to JsonPrimitive("   "),
        )
        assertTrue(receiptCandidateBankTexts(decodeJson(bothRedacted)).isEmpty)
        val duplicate = candidate(EntryA).withFields(
            "counterparty" to JsonPrimitive("Coffee Shop"),
            "title" to JsonPrimitive("Coffee Shop"),
        )
        assertEquals(listOf("Coffee Shop"), receiptCandidateBankTexts(decodeJson(duplicate)).lines)
        val malformed = candidate(EntryA).withFields(
            "counterparty" to JsonPrimitive(123),
            "title" to JsonArray(listOf(JsonPrimitive("bad"))),
        )
        val malformedCandidate = decodeJson(malformed)
        assertNull(malformedCandidate.counterparty)
        assertNull(malformedCandidate.title)

        // RTL bank text is isolated with Unicode FSI/PDI (equivalent to <bdi>).
        val rtl = "مخبز"
        assertEquals("\u2068$rtl\u2069", bidiIsolateBankText(rtl))

        // Distinct bank texts avoid unnecessary account labels; identical ones still disambiguate.
        showReview(listOf(
            withLabel(candidate(EntryA).withFields("counterparty" to JsonPrimitive("Bakery"), "title" to JsonPrimitive("Card purchase")), LabelA),
            withLabel(candidate(EntryB).withFields("counterparty" to JsonPrimitive("Cafe"), "title" to JsonPrimitive("Card purchase")), LabelB),
        ))
        compose.onAllNodesWithText("••", substring = true).assertCountEquals(0)
        compose.onNodeWithText(bidiIsolateBankText("Bakery")).assertExists()
        compose.onNodeWithText(bidiIsolateBankText("Cafe")).assertExists()

        // Two info buttons exist (one per row with bank texts), and no detail dialog is open initially.
        compose.onAllNodes(hasText("Done") and hasAnyAncestor(isDialog())).assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Transaction").assertCountEquals(2)
        compose.onAllNodesWithText(bidiIsolateBankText("Card purchase")).assertCountEquals(2)
    }

    @Test
    fun reviewDetailDialogShowsFullBankTextAndClosesOnDone() {
        val longTitle = "Fixture remittance text " + "segment ".repeat(12) + "end"
        showReview(listOf(
            candidate(EntryA).withFields(
                "counterparty" to JsonPrimitive("Fixture Shop"),
                "title" to JsonPrimitive(longTitle),
            ),
        ))
        compose.onNodeWithContentDescription("Transaction").performClick()
        compose.onAllNodesWithText(bidiIsolateBankText(longTitle)).assertCountEquals(2)
        compose.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()
        compose.onAllNodes(hasText("Done") and hasAnyAncestor(isDialog())).assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "w320dp-h480dp-mdpi")
    fun reviewDetailDialogScrollsLongTitleAtLargeFontOnSmallScreen() {
        val tail = "END_MARKER_99"
        val longTitle = "Fixture remittance line " + (1..120).joinToString(" ") { "word$it" } + " $tail"
        val item = candidate(EntryA).withFields(
            "counterparty" to JsonPrimitive("Fixture Shop"),
            "title" to JsonPrimitive(longTitle),
        )
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                MaterialTheme { HestiaReceiptInboxScreen(ui(listOf(item)), {}, {}, {}, {}, {}, NoReview) }
            }
        }
        compose.onNodeWithContentDescription("Transaction").performClick()
        val scroller = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        scroller.assertExists()
        val titleNode = compose.onNode(hasText(bidiIsolateBankText(longTitle)) and hasAnyAncestor(isDialog()))
        titleNode.assertExists()
        val before = scroller.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("Expected dialog content to scroll at fontScale 2.0 (max=${before.maxValue()}, val=${before.value()})", before.maxValue() > 0f)
        // Scroll to the bottom of the dialog text at 2.0 font scale on a 320x480 screen.
        repeat(10) { scroller.performTouchInput { swipeUp() } }
        val after = scroller.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(after.maxValue(), after.value(), 1f)
        compose.onNode(hasText("Done") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    @Test
    fun identicalBankTextsStillShowAccountLabels() {
        showReview(listOf(
            withLabel(candidate(EntryA).withFields("counterparty" to JsonPrimitive("Bakery")), LabelA),
            withLabel(candidate(EntryB).withFields("counterparty" to JsonPrimitive("Bakery")), LabelB),
        ))
        compose.onAllNodesWithText(" · $LabelA", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(" · $LabelB", substring = true).assertCountEquals(1)
    }

    private fun decodeJson(item: JsonObject): HestiaReceiptCandidate =
        HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(listOf(item))) }).single()

    private fun decodeOne(label: JsonElement?, rule: String? = null): HestiaReceiptCandidate? {
        val item = candidate(EntryA, rule = rule).let { if (label == null) it else JsonObject(it + ("account_label" to label)) }
        return HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(listOf(item))) })
            .singleOrNull()
    }

    private fun showReview(candidates: List<JsonObject>) {
        compose.setContent {
            MaterialTheme { HestiaReceiptInboxScreen(ui(candidates), {}, {}, {}, {}, {}, NoReview) }
        }
    }

    private fun ui(candidates: List<JsonObject>): HestiaReceiptInboxUi {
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
        val offered = HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(candidates)) })
        val line = HestiaReceiptStoredLine("item", "Fixture item", "1", "14.50", "0", "14.50", "A", null, null)
        val detail = HestiaReceiptInboxDetail(
            summary, lines = listOf(line), candidates = offered, contract = HestiaReceiptInboxContract.Fx,
        )
        return HestiaReceiptInboxUi(
            selection = HestiaReceiptInboxSelection(summary, detail, candidates = offered),
            showsMatching = true,
        )
    }

    private fun withLabel(item: JsonObject, label: String) = JsonObject(item + ("account_label" to JsonPrimitive(label)))

    private fun JsonObject.withFields(vararg fields: Pair<String, JsonElement>) = JsonObject(this + mapOf(*fields))

    private companion object {
        const val LabelA = "•• 1234"
        const val LabelB = "•• 5678"
        const val LabelC = "•• 9012"
        const val LabelD = "•• 3456"
        val EntryC = "c".repeat(64)
        val EntryD = "d".repeat(64)
        val NoReview = HestiaReceiptInboxReviewActions({}, {}, {})
    }
}
