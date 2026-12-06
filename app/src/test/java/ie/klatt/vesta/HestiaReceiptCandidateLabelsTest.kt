package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
        assertNull(requireNotNull(decodeOne(null)).accountLabel)
        val malformed: List<JsonElement> = listOf(
            JsonNull,
            JsonPrimitive(""),
            JsonPrimitive("•• 12345"),
            JsonPrimitive("•• 1234" + "9".repeat(300)),
            JsonPrimitive("1234"),
            JsonPrimitive("** 1234"),
            JsonPrimitive("•• 12a4"),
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
    }

    @Test
    fun reviewEvidenceDetailAsksForAccountLabelsAndKeepsItsFallbacks() = runTest {
        val labelled = HestiaReceiptEvidenceTest.evidenceReply(candidates = listOf(withLabel(candidate(EntryA, fx = Fx), LabelA)))
        val current = Routes(detail = labelled)
        val detail = HestiaReceiptInboxApi(current).evidenceDetail(scope(), FirstId) { true }
        assertEquals(listOf("0.82.0"), current.requests.map { it.contractVersion })
        assertEquals(HestiaReceiptInboxContract.Fx, detail.contract)
        assertEquals(LabelA, detail.candidates.single().accountLabel)
        assertEquals(HestiaReceiptEvidenceTest.Target, detail.evidenceTarget)

        // A Hestia from 0.74.0 to 0.81.0 refuses 0.82.0; evidence is still read, without labels.
        val older = Routes(detail = HestiaReceiptEvidenceTest.evidenceReply(candidates = listOf(candidate(EntryA, fx = Fx))),
            detailFirst = Unsupported)
        val fallback = HestiaReceiptInboxApi(older).evidenceDetail(scope(), FirstId) { true }
        assertEquals(listOf("0.82.0", "0.74.0"), older.requests.map { it.contractVersion })
        assertNotNull(fallback.candidates.single().fx)
        assertNull(fallback.candidates.single().accountLabel)
        assertEquals(HestiaReceiptEvidenceTest.Target, fallback.evidenceTarget)

        // A 429 on 0.82.0 is never read as an older Hestia, and it arms the evidence-detail cooldown.
        val review = scope()
        val cooldown = HestiaReceiptEvidenceDetailCooldown(
            monotonicNanos = { 1_000_000_000L },
            wallClock = { Instant.parse("2032-01-01T00:00:00Z") },
        )
        val limited = Routes(
            detail = labelled,
            detailFirst = HestiaResponse(429, """{"error":"device_token_rate_limited"}""", retryAfter = "30"),
        )
        val failure = assertThrows(HestiaReceiptInboxFailure::class.java) {
            kotlinx.coroutines.runBlocking {
                HestiaReceiptInboxApi(limited).evidenceDetail(review, FirstId, cooldown) { true }
            }
        }
        assertEquals(HestiaReceiptInboxFailureKind.RateLimited, failure.kind)
        assertEquals(listOf("0.82.0"), limited.requests.map { it.contractVersion })
        assertEquals(30.0, requireNotNull(cooldown.remainingSeconds(review.cooldownKey)), 0.001)

        // The ordinary read is unchanged.
        val ordinary = Routes(detail = labelled)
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
        assertEquals(listOf("0.82.0"), routes.requests.map { it.contractVersion })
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

    private fun decodeOne(label: JsonElement?, rule: String? = null): HestiaReceiptCandidate? {
        val item = candidate(EntryA, rule = rule).let { if (label == null) it else JsonObject(it + ("account_label" to label)) }
        return HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(listOf(item))) })
            .singleOrNull()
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

    private companion object {
        const val LabelA = "•• 1234"
        const val LabelB = "•• 5678"
        const val LabelC = "•• 9012"
        val EntryC = "c".repeat(64)
        val NoReview = HestiaReceiptInboxReviewActions({}, {}, {})
    }
}
