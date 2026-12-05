package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.Candidates
import ie.klatt.vesta.ReceiptReviewFixtures.ConfirmPath
import ie.klatt.vesta.ReceiptReviewFixtures.ConflictingFx
import ie.klatt.vesta.ReceiptReviewFixtures.DetailPath
import ie.klatt.vesta.ReceiptReviewFixtures.DeviceBearer
import ie.klatt.vesta.ReceiptReviewFixtures.EntryA
import ie.klatt.vesta.ReceiptReviewFixtures.EntryB
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.Fx
import ie.klatt.vesta.ReceiptReviewFixtures.InvalidCandidates
import ie.klatt.vesta.ReceiptReviewFixtures.ListPath
import ie.klatt.vesta.ReceiptReviewFixtures.Routes
import ie.klatt.vesta.ReceiptReviewFixtures.SecondId
import ie.klatt.vesta.ReceiptReviewFixtures.UnknownSourceFx
import ie.klatt.vesta.ReceiptReviewFixtures.Unsupported
import ie.klatt.vesta.ReceiptReviewFixtures.access
import ie.klatt.vesta.ReceiptReviewFixtures.candidate
import ie.klatt.vesta.ReceiptReviewFixtures.detailReply
import ie.klatt.vesta.ReceiptReviewFixtures.json
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import ie.klatt.vesta.ReceiptReviewFixtures.saved
import ie.klatt.vesta.ReceiptReviewFixtures.scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaReceiptInboxReviewTest {
    @Test
    fun detailDecodesTheEditableReceiptItsLinesAndValidatedCandidates() = runTest {
        val transport = Routes(detail = detailReply(candidates = Candidates + InvalidCandidates))
        val detail = HestiaReceiptInboxApi(transport).detail(scope(), FirstId) { true }

        val receipt = detail.summary
        assertEquals(3, receipt.version)
        assertEquals(listOf("purchase", "card", "12:30"), listOf(receipt.receiptKind, receipt.paymentMethod, receipt.receiptTime))
        assertFalse(receipt.hasLinkedTransaction)
        assertEquals(HestiaReceiptKind.Purchase, receipt.kind)
        assertEquals(HestiaReceiptPayment.Card, receipt.payment)
        assertTrue(receipt.knownReviewMetadata)
        assertTrue(receipt.isEditableInReview)
        assertEquals(HestiaReceiptInboxContract.Fx, detail.contract)
        assertEquals(listOf(HestiaReceiptStoredLine("item", "Fixture item", "1", "14.50", "0", "14.50", "A", null, null)), detail.lines)
        assertEquals(listOf(EntryA, EntryB), detail.candidates.map { it.entryReference })
        val first = detail.candidates.first()
        assertEquals(java.time.LocalDate.parse("2030-04-05"), first.bookingDate)
        assertEquals(java.time.LocalDate.parse("2030-04-04"), first.date)
        assertTrue(first.hasDirection)
        assertEquals("id", first.strength)
        assertNull(first.fx)
        assertFalse(first.hasMatchRule)
        assertEquals(
            HestiaReceiptInboxConfirmPlan.Ready("14.5", null, null),
            detail.confirmPlan,
        )

        val unlinkable = listOf(
            receiptJson(status = "needs_review"),
            receiptJson(extra = mapOf("linked" to JsonPrimitive(true))),
            receiptJson(extra = mapOf("linked_transaction" to buildJsonObject { put("account_label", "Fixture") })),
            receiptJson(extra = mapOf("version" to JsonPrimitive("3"))),
            receiptJson(extra = mapOf("version" to JsonPrimitive(0))),
            receiptJson(extra = mapOf("version" to JsonPrimitive(3.5))),
            receiptJson(extra = mapOf("version" to JsonArray(emptyList()))),
        )
        for (json in unlinkable) {
            val summary = HestiaReceiptInboxApi(Routes(detail = detailReply(json))).detail(scope(), FirstId) { true }.summary
            assertFalse(summary.isEditableInReview)
        }
        val unknown = HestiaReceiptInboxApi(Routes(detail = detailReply(receiptJson(extra = mapOf(
            "receipt_kind" to JsonPrimitive("future"),
            "source_kind" to JsonPrimitive("future"),
            "lines" to JsonArray(listOf(JsonPrimitive("not a line"))),
            "payment_method" to JsonPrimitive("future"),
        ))))).detail(scope(), FirstId) { true }
        assertNull(unknown.summary.kind)
        assertEquals(HestiaReceiptPayment.Unknown, unknown.summary.payment)
        assertFalse(unknown.summary.knownReviewMetadata)
        val numericDocument = HestiaReceiptInboxApi(Routes(detail = detailReply(receiptJson(extra = mapOf(
            "document_kind" to JsonPrimitive(1),
        ))))).detail(scope(), FirstId) { true }
        assertFalse(numericDocument.summary.knownReviewMetadata)
        assertNull(unknown.lines)
        assertEquals(
            HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.InvalidForm),
            unknown.confirmPlan,
        )
    }

    @Test
    fun withoutTheMatchGrantTheDetailOffersNoCandidates() = runTest {
        val transport = Routes(detail = detailReply())
        val detail = HestiaReceiptInboxApi(transport).detail(scope(canMatch = false), FirstId) { true }
        assertTrue(detail.candidates.isEmpty())
        assertEquals(HestiaReceiptInboxContract.Legacy, detail.contract)
        assertEquals("0.60.0", transport.requests.single().contractVersion)
    }

    @Test
    fun confirmSendsTheStoredFieldsWithTheChosenLinkOrNone() = runTest {
        val transport = Routes(detail = detailReply(), confirm = mutableListOf(saved(), saved()))
        val api = HestiaReceiptInboxApi(transport)
        val scope = scope()
        val detail = api.detail(scope, FirstId) { true }
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val link = detail.candidates[1]

        val result = api.confirm(scope, detail, requireNotNull(detail.confirmation(plan, linking = true)), link) { true }
        assertEquals(4, result.version)
        api.confirm(scope, detail, requireNotNull(detail.confirmation(plan, linking = false)), null) { true }

        val (linked, unlinked) = transport.requests.filter { it.path == ConfirmPath }
        listOf(linked, unlinked).forEach {
            assertEquals("POST", it.method)
            assertEquals("0.70.0", it.contractVersion)
            assertEquals(DeviceBearer, it.bearerToken)
        }
        assertEquals(
            json("""
                {"receipt_id":"$FirstId","expected_version":3,"receipt_kind":"purchase","receipt_date":"2030-04-04",
                 "receipt_time":"12:30","total_amount":"14.5","currency":"PLN","payment_method":"card",
                 "link":{"account_id":"fixture-account","candidate_token":"token-B_2","entry_reference":"$EntryB"}}
            """.trimIndent()),
            json(requireNotNull(linked.body)),
        )
        assertEquals(JsonNull, (json(requireNotNull(unlinked.body)) as JsonObject)["link"])
    }

    @Test
    fun confirmRefusesForeignLinksAndUnconfirmableFields() = runTest {
        val api = HestiaReceiptInboxApi(Routes(detail = detailReply()))
        val detail = api.detail(scope(), FirstId) { true }
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val fields = requireNotNull(detail.confirmation(plan, linking = false))
        val foreign = api.detail(scope(), FirstId) { true }.candidates.first()
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { api.confirm(scope(), detail, fields, foreign) { true } }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { api.confirm(scope(canMatch = false), detail, fields, detail.candidates.first()) { true } }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                api.confirm(scope(), detail.copy(summary = detail.summary.copy(version = null)), fields, null) { true }
            }
        }

        val incomplete = listOf(
            mapOf("receipt_kind" to JsonPrimitive("future")),
            mapOf("receipt_date" to JsonPrimitive("2030-02-30")),
            mapOf("receipt_date" to JsonPrimitive("30-04-04")),
            mapOf("currency" to JsonPrimitive("pln")),
            mapOf("receipt_time" to JsonPrimitive("25:00")),
            mapOf("receipt_date" to JsonPrimitive("0000-01-01")),
        )
        for (change in incomplete) {
            val other = detailOf(receiptJson(extra = change))
            assertNull(other.confirmation(plan, linking = false))
        }
        val cash = detailOf(receiptJson(extra = mapOf("payment_method" to JsonPrimitive("cash"), "receipt_time" to JsonPrimitive(""))))
        assertNotNull(cash.confirmation(plan, linking = false))
        assertNull(cash.confirmation(plan, linking = true))
        val noTotal = detailOf(receiptJson(extra = mapOf("total_amount" to JsonPrimitive("0"))))
        assertEquals(HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.InvalidTotal), noTotal.confirmPlan)
        val noLines = detailOf(receiptJson(extra = mapOf("lines" to JsonNull)))
        assertEquals(HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.InvalidForm), noLines.confirmPlan)
        val mismatch = detailOf(receiptJson(extra = mapOf(
            "document_kind" to JsonPrimitive("payment_confirmation"), "total_amount" to JsonPrimitive("20"),
        )))
        assertEquals(HestiaReceiptInboxConfirmPlan.Blocked(HestiaReceiptConfirmLineError.TotalMismatch), mismatch.confirmPlan)
    }

    @Test
    fun confirmKeepsLinkRefusalsDistinctOnlyForALinkedRequest() = runTest {
        val cases = listOf(
            Triple(409, "budget_receipt_tx_already_linked", HestiaReceiptInboxFailureKind.LinkTaken),
            Triple(409, "budget_receipt_stale_source", HestiaReceiptInboxFailureKind.LinkStale),
            Triple(409, "budget_receipt_conflict", HestiaReceiptInboxFailureKind.Conflict),
            Triple(409, "already_submitted", HestiaReceiptInboxFailureKind.AlreadySubmitted),
            Triple(409, "budget_requires_sqlite_users", HestiaReceiptInboxFailureKind.Rejected),
            Triple(400, "budget_receipt_total_mismatch", HestiaReceiptInboxFailureKind.Rejected),
            Triple(413, "too_large", HestiaReceiptInboxFailureKind.Rejected),
            Triple(403, "budget_forbidden", HestiaReceiptInboxFailureKind.Forbidden),
            Triple(503, "budget_unavailable", HestiaReceiptInboxFailureKind.Unavailable),
        )
        for ((status, code, kind) in cases) {
            assertEquals(kind, confirmFailure(HestiaResponse(status, """{"ok":false,"error":"$code"}"""), linking = true))
        }
        for (code in listOf("budget_receipt_tx_already_linked", "budget_receipt_stale_source")) {
            assertEquals(
                HestiaReceiptInboxFailureKind.Rejected,
                confirmFailure(HestiaResponse(409, """{"ok":false,"error":"$code"}"""), linking = false),
            )
        }
        for (reply in listOf(
            HestiaResponse(200, """{"ok":false,"receipt":${receiptJson(version = 4)}}"""),
            HestiaResponse(200, """{"ok":true,"receipt":${receiptJson(version = 3)}}"""),
            HestiaResponse(200, """{"ok":true,"receipt":${receiptJson(SecondId, version = 4)}}"""),
            HestiaResponse(200, """{"ok":true}"""),
            HestiaResponse(200, """{"ok":true,"receipt":${receiptJson(extra = mapOf("version" to JsonNull))}}"""),
        )) {
            assertEquals(HestiaReceiptInboxFailureKind.InvalidResponse, confirmFailure(reply, linking = false))
        }
    }

    @Test
    fun anOlderServerConfirmsOnTheLegacyContractUnlessTheLinkNeedsFx() = runTest {
        val transport = Routes(detail = detailReply(candidates = listOf(candidate(EntryA, fx = Fx))), confirm = mutableListOf(
            Unsupported, saved(), Unsupported,
        ))
        val api = HestiaReceiptInboxApi(transport)
        val detail = api.detail(scope(), FirstId) { true }
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        api.confirm(scope(), detail, requireNotNull(detail.confirmation(plan, false)), null) { true }
        val failure = assertThrows(HestiaReceiptInboxFailure::class.java) {
            kotlinx.coroutines.runBlocking {
                api.confirm(scope(), detail, requireNotNull(detail.confirmation(plan, true)), detail.candidates.single()) { true }
            }
        }
        assertEquals(HestiaReceiptInboxFailureKind.LinkStale, failure.kind)
        assertEquals(
            listOf("0.70.0", "0.70.0", "0.60.0", "0.70.0"),
            transport.requests.map { it.contractVersion },
        )

        val plainLink = Routes(detail = detailReply(), confirm = mutableListOf(Unsupported, saved()))
        val plainApi = HestiaReceiptInboxApi(plainLink)
        val plainDetail = plainApi.detail(scope(), FirstId) { true }
        plainApi.confirm(scope(), plainDetail, requireNotNull(plainDetail.confirmation(plan, true)), plainDetail.candidates.first()) { true }
        assertEquals(listOf("0.70.0", "0.70.0", "0.60.0"), plainLink.requests.map { it.contractVersion })
        assertTrue(requireNotNull(plainLink.requests.last().body).contains(EntryA))

        val legacyRoutes = Routes(detail = detailReply(), confirm = mutableListOf(Unsupported, Unsupported))
        val legacy = HestiaReceiptInboxApi(legacyRoutes)
        val old = legacy.detail(scope(canMatch = false), FirstId) { true }
        assertEquals(HestiaReceiptInboxFailureKind.UnsupportedContract, assertThrows(HestiaReceiptInboxFailure::class.java) {
            kotlinx.coroutines.runBlocking { legacy.confirm(scope(canMatch = false), old, requireNotNull(old.confirmation(plan, false)), null) { true } }
        }.kind)
        assertEquals(listOf("0.60.0", "0.70.0", "0.60.0"), legacyRoutes.requests.map { it.contractVersion })
        assertThrows(CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { legacy.confirm(scope(), old, requireNotNull(old.confirmation(plan, false)), null) { false } }
        }
    }

    @Test
    fun theStoreOffersTheDetailCandidatesAndSavesTheChosenOne() = runTest {
        val harness = Harness(this, Routes(detail = detailReply(), confirm = mutableListOf(saved())))
        val store = harness.store
        val selection = harness.openFirst()
        assertEquals(listOf(EntryA, EntryB), selection.candidates.map { it.entryReference })
        assertNull(selection.chosen)
        assertFalse(selection.canSave)

        store.save()
        store.selectCandidate(selection.candidates[1])
        val chosen = requireNotNull(store.ui.value?.selection)
        assertSame(selection.candidates[1], chosen.chosen)
        assertTrue(chosen.canSave)

        store.save()
        assertTrue(store.ui.value?.selection?.saving == true)
        store.selectCandidate(null)
        store.select(FirstId)
        assertSame(selection.candidates[1], store.ui.value?.selection?.chosen)
        runCurrent()
        val state = requireNotNull(store.ui.value)
        assertNull(state.selection)
        assertEquals(emptyList<HestiaReceiptInboxSummary>(), (state.content as HestiaReceiptInboxContent.Loaded).receipts)
        val body = json(requireNotNull(harness.routes.requests.last().body)) as JsonObject
        assertEquals(JsonPrimitive(EntryB), (body["link"] as JsonObject)["entry_reference"])

        // Once the Save finished, a refresh and a new selection read Hestia again.
        store.select(FirstId)
        store.open()
        runCurrent()
        store.select(FirstId)
        runCurrent()
        assertEquals(2, harness.routes.requests.count { it.path == ListPath })
        assertNotNull(store.ui.value?.selection?.detail)
    }

    @Test
    fun aRefusedLinkKeepsTheReceiptOpenAndDropsOnlyThatTransaction() = runTest {
        val routes = Routes(
            detail = detailReply(candidates = listOf(candidate(EntryA, strength = "id"))),
            confirm = mutableListOf(
                HestiaResponse(409, """{"ok":false,"error":"budget_receipt_tx_already_linked"}"""),
                saved(),
            ),
        )
        val harness = Harness(this, routes)
        val opened = harness.openFirst()
        val preselected = requireNotNull(opened.chosen)
        assertTrue(opened.hasLinkChoice)

        harness.store.save()
        runCurrent()
        val refused = requireNotNull(harness.store.ui.value?.selection)
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_submission_link_rejected, reopens = true), refused.issue)
        assertTrue(refused.candidates.isEmpty())
        assertNull(refused.chosen)
        assertFalse(refused.saving)
        assertFalse(refused.canSelect(preselected, canMatch = true))
        assertTrue(refused.canSave)

        harness.store.save()
        runCurrent()
        assertNull(harness.store.ui.value?.selection)
        assertEquals(JsonNull, (json(requireNotNull(routes.requests.last().body)) as JsonObject)["link"])
    }

    @Test
    fun aVersionConflictHoldsSaveUntilTheReceiptIsReadAgain() = runTest {
        val routes = Routes(
            detailFirst = detailReply(candidates = emptyList()),
            detail = detailReply(receiptJson(version = 5), candidates = emptyList()),
            confirm = mutableListOf(
                HestiaResponse(409, """{"ok":false,"error":"budget_receipt_conflict"}"""),
                HestiaResponse(200, """{"ok":true,"receipt":${receiptJson(status = "confirmed", version = 6)}}"""),
            ),
        )
        val harness = Harness(this, routes)
        harness.openFirst()
        harness.store.save()
        runCurrent()
        val conflicted = requireNotNull(harness.store.ui.value?.selection)
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_submission_changed, true, blocksSave = true), conflicted.issue)
        assertFalse(conflicted.canSave)
        harness.store.save()
        runCurrent()
        assertEquals(1, routes.requests.count { it.path == ConfirmPath })

        // Try again reads the receipt again, so the next Save sends Hestia's current version.
        harness.store.reload()
        runCurrent()
        val reloaded = requireNotNull(harness.store.ui.value?.selection)
        assertNull(reloaded.issue)
        assertTrue(reloaded.canSave)
        harness.store.save()
        runCurrent()
        val sent = routes.requests.filter { it.path == ConfirmPath }.map { json(requireNotNull(it.body)) as JsonObject }
        assertEquals(listOf(JsonPrimitive(3), JsonPrimitive(5)), sent.map { it["expected_version"] })
        assertNull(harness.store.ui.value?.selection)
    }

    @Test
    fun aStaleLinkStillSavesAnotherChoiceWithTheSameVersion() = runTest {
        val stale = HestiaResponse(409, """{"ok":false,"error":"budget_receipt_stale_source"}""")
        for (pickOther in listOf(true, false)) {
            val routes = Routes(detail = detailReply(), confirm = mutableListOf(stale, saved()))
            val harness = Harness(this, routes)
            val opened = harness.openFirst()
            harness.store.selectCandidate(opened.candidates.first())
            harness.store.save()
            runCurrent()
            val refused = requireNotNull(harness.store.ui.value?.selection)
            assertTrue(requireNotNull(refused.issue).reopens)
            assertFalse(refused.canSave)
            harness.store.selectCandidate(if (pickOther) refused.candidates.single() else null)
            assertTrue(requireNotNull(harness.store.ui.value?.selection).canSave)
            harness.store.save()
            runCurrent()
            assertNull(harness.store.ui.value?.selection)
            val sent = routes.requests.filter { it.path == ConfirmPath }.map { json(requireNotNull(it.body)) as JsonObject }
            assertEquals(listOf(JsonPrimitive(3), JsonPrimitive(3)), sent.map { it["expected_version"] })
            val link = sent.last()["link"]
            if (pickOther) {
                assertEquals(JsonPrimitive(EntryB), (link as JsonObject)["entry_reference"])
            } else {
                assertEquals(JsonNull, link)
            }
        }
    }

    @Test
    fun aFailedReloadAfterAStaleLinkKeepsAnUnlinkedSave() = runTest {
        val routes = Routes(
            detailFirst = detailReply(),
            detail = HestiaResponse(503, "{}"),
            confirm = mutableListOf(HestiaResponse(409, """{"ok":false,"error":"budget_receipt_stale_source"}"""), saved()),
        )
        val harness = Harness(this, routes)
        val opened = harness.openFirst()
        harness.store.selectCandidate(opened.candidates.first())
        harness.store.save()
        runCurrent()
        harness.store.reload()
        assertTrue(harness.store.ui.value?.selection?.reloading == true)
        harness.store.reload()
        runCurrent()
        val failed = requireNotNull(harness.store.ui.value?.selection)
        assertFalse(failed.reloading)
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_receipt_inbox_unavailable, reopens = true), failed.issue)
        assertEquals(opened.candidates.drop(1), failed.candidates)
        assertEquals(2, routes.requests.count { it.path == DetailPath })

        harness.store.selectCandidate(null)
        harness.store.save()
        runCurrent()
        assertNull(harness.store.ui.value?.selection)
        val unlinked = json(requireNotNull(routes.requests.last().body)) as JsonObject
        assertEquals(JsonNull, unlinked["link"])
        assertEquals(JsonPrimitive(3), unlinked["expected_version"])

        // Without a refusal there is nothing to reload, and a denied reload ends the session.
        val idle = Harness(this, Routes(detail = detailReply()))
        idle.openFirst()
        idle.store.reload()
        assertFalse(idle.store.ui.value?.selection?.reloading == true)
        val denied = Harness(this, Routes(
            detailFirst = detailReply(),
            detail = HestiaResponse(401, "{}"),
            confirm = mutableListOf(HestiaResponse(409, """{"ok":false,"error":"budget_receipt_conflict"}""")),
        ))
        denied.openFirst()
        denied.store.selectCandidate(null)
        denied.store.save()
        runCurrent()
        denied.store.reload()
        runCurrent()
        assertNull(denied.store.ui.value)
        assertEquals(1, denied.denials)
    }

    @Test
    fun choicesWaitForAPendingReload() = runTest {
        val routes = Routes(
            detailFirst = detailReply(),
            detail = detailReply(candidates = listOf(candidate(EntryB, strength = "id"))),
            confirm = mutableListOf(HestiaResponse(409, """{"ok":false,"error":"budget_receipt_stale_source"}""")),
        )
        val harness = Harness(this, routes)
        val opened = harness.openFirst()
        harness.store.selectCandidate(opened.candidates.first())
        harness.store.save()
        runCurrent()
        harness.store.reload()
        val pending = requireNotNull(harness.store.ui.value?.selection)
        assertFalse(pending.canSelect(pending.candidates.single(), canMatch = true))
        harness.store.selectCandidate(null)
        harness.store.selectCandidate(pending.candidates.single())
        assertSame(pending, harness.store.ui.value?.selection)

        // The reloaded receipt then shows its own unambiguous match, as any fresh read does.
        runCurrent()
        val reloaded = requireNotNull(harness.store.ui.value?.selection)
        assertFalse(reloaded.reloading)
        assertEquals(EntryB, reloaded.chosen?.entryReference)
        assertTrue(reloaded.hasLinkChoice)
    }

    @Test
    fun aReceiptGoneOnReloadLeavesTheQueue() = runTest {
        val routes = Routes(
            detailFirst = detailReply(),
            detail = HestiaResponse(404, """{"ok":false,"error":"budget_receipt_not_found"}"""),
            confirm = mutableListOf(HestiaResponse(409, """{"ok":false,"error":"budget_receipt_stale_source"}""")),
        )
        val harness = Harness(this, routes)
        val opened = harness.openFirst()
        harness.store.selectCandidate(opened.candidates.first())
        harness.store.save()
        runCurrent()
        harness.store.reload()
        runCurrent()
        val state = requireNotNull(harness.store.ui.value)
        assertNull(state.selection)
        assertEquals(emptyList<HestiaReceiptInboxSummary>(), (state.content as HestiaReceiptInboxContent.Loaded).receipts)
        assertEquals(R.string.hestia_receipt_inbox_rejected, state.notice)
        assertEquals(1, routes.requests.count { it.path == ConfirmPath })
    }

    @Test
    fun aBare404OnReloadKeepsTheReceipt() = runTest {
        val routes = Routes(
            detailFirst = detailReply(),
            detail = HestiaResponse(404, "<html>Not Found</html>"),
            confirm = mutableListOf(HestiaResponse(409, """{"ok":false,"error":"budget_receipt_stale_source"}""")),
        )
        val harness = Harness(this, routes)
        val opened = harness.openFirst()
        harness.store.selectCandidate(opened.candidates.first())
        harness.store.save()
        runCurrent()
        harness.store.reload()
        runCurrent()
        val state = requireNotNull(harness.store.ui.value)
        val selection = requireNotNull(state.selection)
        assertFalse(selection.reloading)
        assertEquals(R.string.hestia_receipt_inbox_rejected, selection.issue?.message)
        assertEquals(1, (state.content as HestiaReceiptInboxContent.Loaded).receipts.size)
        assertNull(state.notice)
    }

    @Test
    fun twoRapidSavesSendOneConfirm() = runTest {
        val routes = Routes(detail = detailReply(candidates = emptyList()), confirm = mutableListOf(saved()))
        val harness = Harness(this, routes)
        harness.openFirst()
        harness.store.save()
        harness.store.save()
        runCurrent()
        assertEquals(1, routes.requests.count { it.path == ConfirmPath })
    }

    @Test
    fun aRefusalAfterGoingBackShowsOverTheQueue() = runTest {
        val routes = Routes(
            detail = detailReply(),
            confirm = mutableListOf(HestiaResponse(409, """{"ok":false,"error":"budget_receipt_tx_already_linked"}""")),
        )
        val harness = Harness(this, routes)
        val opened = harness.openFirst()
        harness.store.selectCandidate(opened.candidates.first())
        harness.store.save()
        harness.store.backToInbox()
        runCurrent()
        val state = requireNotNull(harness.store.ui.value)
        assertNull(state.selection)
        assertEquals(R.string.hestia_submission_link_rejected, state.notice)
        // Opening a receipt again clears the notice.
        harness.store.select(FirstId)
        assertNull(harness.store.ui.value?.notice)
    }

    @Test
    fun refusalsAndUncertainFailuresShowTheIosMessage() = runTest {
        val cases = listOf(
            """{"ok":false,"error":"budget_receipt_stale_source"}""" to
                HestiaReceiptInboxIssue(R.string.hestia_receipt_inbox_match_changed, reopens = true),
            """{"ok":false,"error":"budget_receipt_conflict"}""" to
                HestiaReceiptInboxIssue(R.string.hestia_submission_changed, reopens = true, blocksSave = true),
            """{"ok":false,"error":"budget_receipt_total_mismatch"}""" to
                HestiaReceiptInboxIssue(R.string.hestia_submission_rejected),
        )
        for ((reply, issue) in cases) {
            val status = if (reply.contains("total_mismatch")) 400 else 409
            val routes = Routes(detail = detailReply(), confirm = mutableListOf(HestiaResponse(status, reply)))
            val harness = Harness(this, routes)
            val opened = harness.openFirst()
            harness.store.selectCandidate(opened.candidates.first())
            harness.store.save()
            runCurrent()
            val after = requireNotNull(harness.store.ui.value?.selection)
            assertEquals(issue, after.issue)
            val dropped = issue.message == R.string.hestia_receipt_inbox_match_changed
            assertEquals(if (dropped) opened.candidates.drop(1) else opened.candidates, after.candidates)
        }

        val network = Routes(detail = detailReply(), confirmFailure = HestiaFailure(HestiaFailureKind.Network))
        val harness = Harness(this, network)
        harness.openFirst()
        harness.store.selectCandidate(null)
        harness.store.save()
        runCurrent()
        assertEquals(
            HestiaReceiptInboxIssue(R.string.hestia_network_unavailable),
            harness.store.ui.value?.selection?.issue,
        )
    }

    @Test
    fun anAlreadySavedReceiptLeavesTheQueueAndADenialClosesReview() = runTest {
        val saved = Harness(this, Routes(
            detail = detailReply(),
            confirm = mutableListOf(HestiaResponse(409, """{"ok":false,"error":"already_submitted"}""")),
        ))
        saved.openFirst()
        saved.store.selectCandidate(null)
        saved.store.save()
        runCurrent()
        assertNull(saved.store.ui.value?.selection)

        val denied = Harness(this, Routes(detail = detailReply(), confirm = mutableListOf(HestiaResponse(403))))
        denied.openFirst()
        denied.store.selectCandidate(null)
        denied.store.save()
        runCurrent()
        assertNull(denied.store.ui.value)
        assertEquals(1, denied.denials)
    }

    @Test
    fun theLiveMatchGrantGatesTheCandidatesAndTheLink() = runTest {
        val withoutMatch = Harness(this, Routes(detail = detailReply(), confirm = mutableListOf(saved())), canMatch = false)
        val plain = withoutMatch.openFirst()
        assertTrue(plain.candidates.isEmpty())
        assertTrue(plain.canSave)
        assertFalse(requireNotNull(withoutMatch.store.ui.value).showsMatching)
        withoutMatch.store.selectCandidate(null)
        withoutMatch.store.save()
        runCurrent()
        val request = withoutMatch.routes.requests.last()
        // A review-only device read the detail on 0.60.0 but still confirms on the current contract first.
        assertEquals("0.70.0", request.contractVersion)
        assertEquals(JsonNull, (json(requireNotNull(request.body)) as JsonObject)["link"])

        val revoked = Harness(this, Routes(detail = detailReply()))
        val opened = revoked.openFirst()
        revoked.store.selectCandidate(opened.candidates.first())
        revoked.canMatch = false
        revoked.store.save()
        val cleared = requireNotNull(revoked.store.ui.value)
        assertFalse(cleared.showsMatching)
        assertTrue(cleared.selection?.candidates.orEmpty().isEmpty())
        assertNull(cleared.selection?.chosen)
        revoked.store.selectCandidate(null)
        assertFalse(requireNotNull(revoked.store.ui.value?.selection).hasLinkChoice)
        assertTrue(revoked.routes.requests.none { it.path == ConfirmPath })
    }

    @Test
    fun preselectionNeedsOneUnambiguousKnownMatch() = runTest {
        val cases = listOf(
            listOf(candidate(EntryA, strength = "distinctive")) to true,
            listOf(candidate(EntryA, strength = "strong", fx = Fx)) to true,
            listOf(candidate(EntryA, strength = "strong")) to false,
            listOf(candidate(EntryA, strength = "generic")) to false,
            listOf(candidate(EntryA, strength = "id", direction = null)) to false,
            listOf(candidate(EntryA, strength = "id", fx = ConflictingFx)) to false,
            listOf(candidate(EntryA, strength = "id", fx = UnknownSourceFx)) to false,
            listOf(candidate(EntryA, strength = "id", rule = "rounded_up")) to false,
            listOf(candidate(EntryA, strength = "id"), candidate(EntryB, strength = "id")) to false,
        )
        for ((candidates, preselected) in cases) {
            val harness = Harness(this, Routes(detail = detailReply(candidates = candidates)))
            assertEquals(preselected, harness.openFirst().chosen != null)
        }
        val unknownSource = Harness(this, Routes(detail = detailReply(
            receiptJson(extra = mapOf("source_kind" to JsonPrimitive("future"))),
            candidates = listOf(candidate(EntryA, strength = "id")),
        )))
        assertNull(unknownSource.openFirst().chosen)

        // A conflicting sole candidate stays on offer, as on the web, but is never chosen or sent.
        val conflictingRoutes = Routes(detail = detailReply(candidates = listOf(candidate(EntryA, strength = "id", fx = ConflictingFx))))
        val conflicting = Harness(this, conflictingRoutes)
        val offered = conflicting.openFirst()
        val sole = offered.candidates.single()
        assertNull(offered.chosen)
        assertFalse(sole.isLinkable)
        assertFalse(offered.canSelect(sole, canMatch = true))
        conflicting.store.selectCandidate(sole)
        assertNull(conflicting.store.ui.value?.selection?.chosen)
        val api = HestiaReceiptInboxApi(conflictingRoutes)
        val detail = api.detail(scope(), FirstId) { true }
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val fields = requireNotNull(detail.confirmation(plan, true))
        val refused = runCatching { api.confirm(scope(), detail, fields, detail.candidates.single()) { true } }
        assertTrue(refused.exceptionOrNull() is IllegalArgumentException)
        assertTrue(conflictingRoutes.requests.none { it.path == ConfirmPath })

        val cash = Harness(this, Routes(detail = detailReply(
            receiptJson(extra = mapOf("payment_method" to JsonPrimitive("cash"))),
        )))
        assertTrue(cash.openFirst().candidates.isEmpty())
    }

    @Test
    fun candidateFxEvidenceIsReadConservatively() = runTest {
        val fx = { value: JsonElement -> candidate(EntryA, fx = value) }
        fun decode(item: JsonObject) =
            HestiaReceiptCandidate.decodeAll(buildJsonObject { put("candidates", JsonArray(listOf(item))) }).singleOrNull()
        // Malformed evidence drops the candidate, conflicting or not: every BudgetReceiptFx field is required.
        val required = listOf(
            "source", "receipt_amount", "receipt_currency", "booked_amount", "booked_currency", "implied_rate",
            "quote", "stated_rate", "explicit_fee", "conflicting",
        )
        for (base in listOf(Fx, ConflictingFx)) {
            required.forEach { assertNull(it, decode(fx(JsonObject(base - it)))) }
            val invalid = mapOf(
                "receipt_amount" to JsonPrimitive("ten"),
                "receipt_currency" to JsonPrimitive("eur"),
                "booked_amount" to JsonPrimitive(43.12),
                "booked_currency" to JsonNull,
                "implied_rate" to JsonPrimitive("rate"),
                "quote" to JsonPrimitive("none"),
                "stated_rate" to JsonArray(emptyList()),
                "explicit_fee" to JsonPrimitive(0),
            )
            invalid.forEach { (key, value) -> assertNull(key, decode(fx(JsonObject(base + (key to value))))) }
        }
        // A present nested part must be complete too.
        val quote = buildJsonObject {
            put("rate", "4.3120"); put("unit_currency", "EUR"); put("publication_date", "2030-04-03")
            put("table_number", "065/A/NBP/2030"); put("estimated_amount", "43.12"); put("difference", "0.00")
        }
        val stated = buildJsonObject {
            put("source", "bank_original"); put("rate", "4.31"); put("unit_currency", "EUR"); put("counter_currency", "PLN")
        }
        val fee = buildJsonObject { put("amount", "0.50"); put("currency", "PLN") }
        val complete = Fx + mapOf("quote" to quote, "stated_rate" to stated, "explicit_fee" to fee)
        assertNotNull(decode(fx(JsonObject(complete))))
        val brokenParts = mapOf(
            "quote" to listOf(JsonObject(emptyMap()), JsonObject(quote + ("publication_date" to JsonPrimitive("03.04.2030")))),
            "stated_rate" to listOf(JsonObject(emptyMap()), JsonObject(stated + ("source" to JsonPrimitive("nbp")))),
            "explicit_fee" to listOf(JsonObject(emptyMap()), JsonObject(fee + ("amount" to JsonPrimitive(0.5)))),
        )
        for ((key, broken) in brokenParts) {
            broken.forEach { assertNull("$key $it", decode(fx(JsonObject(complete + (key to it))))) }
        }
        // Each inner field must be present and of its contract type.
        for ((key, part) in listOf("quote" to quote, "stated_rate" to stated, "explicit_fee" to fee)) {
            for (field in part.keys) {
                val variants = listOf(JsonObject(part - field), JsonObject(part + (field to JsonPrimitive(1)))) +
                    if (field == "table_number") emptyList() else listOf(JsonObject(part + (field to JsonPrimitive("x"))))
                variants.forEach { assertNull("$key.$field", decode(fx(JsonObject(complete + (key to it))))) }
            }
        }
        val partial = Harness(this, Routes(detail = detailReply(
            candidates = listOf(candidate(EntryA, strength = "id", fx = JsonObject(complete + ("quote" to JsonObject(emptyMap()))))),
        )))
        val offered = partial.openFirst()
        assertTrue(offered.candidates.isEmpty())
        assertNull(offered.chosen)

        val dropped = listOf(
            fx(JsonPrimitive("malformed")),
            fx(JsonObject(Fx - "conflicting")),
            fx(JsonObject(Fx + ("conflicting" to JsonPrimitive("false")))),
            fx(JsonObject(Fx + ("conflicting" to JsonNull))),
            fx(JsonObject(Fx + ("source" to JsonPrimitive(1)))),
        )
        dropped.forEach { assertNull(it.toString(), decode(it)) }

        val kept = requireNotNull(decode(fx(ConflictingFx)))
        assertEquals(listOf(true, false), listOf(kept.fx?.conflicting, kept.isLinkable))

        val decoded = listOf(
            fx(Fx),
            fx(UnknownSourceFx),
            JsonObject(candidate(EntryA) + mapOf("fx" to JsonNull, "match_rule" to JsonNull)),
            candidate(EntryA, rule = "similar_amount", direction = "SIDEWAYS"),
        ).map { requireNotNull(decode(it)) }
        val evidence = decoded.map { it.fx }
        assertEquals(HestiaReceiptCandidateFx(HestiaReceiptInboxFx("10.00", "EUR", "43.12", "PLN"), false, true), evidence[0])
        assertEquals(false, evidence[1]?.knownSource)
        assertNull(evidence[2])
        assertFalse(decoded[2].hasMatchRule)
        assertTrue(decoded[3].hasMatchRule)
        assertFalse(decoded[3].hasDirection)
        assertEquals(java.math.BigDecimal("14.50"), decoded[3].amount)
    }

    @Test
    fun anOversizedConfirmIsRefusedBeforeSending() = runTest {
        // 299 four-byte names push the remainder plan past Hestia's 128 KiB body limit.
        val wide = "\uD83D\uDE00".repeat(128)
        val lines = JsonArray(List(299) {
            buildJsonObject {
                put("line_kind", "item")
                put("raw_name", wide)
                put("quantity", "1")
                put("gross_line_total", "0.01")
                put("discount_amount", "0")
                put("net_line_total", "0.01")
                put("ptu_code", JsonNull)
                put("raw_unit", JsonNull)
                put("unit_price_raw", JsonNull)
            }
        })
        val routes = Routes(detail = detailReply(receiptJson(extra = mapOf("lines" to lines)), candidates = emptyList()))
        val harness = Harness(this, routes)
        val opened = harness.openFirst()
        assertEquals(HestiaReceiptTotalAdjustment.Remainder, (opened.detail?.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready).adjustment)
        harness.store.save()
        runCurrent()
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_submission_rejected), harness.store.ui.value?.selection?.issue)
        assertTrue(routes.requests.none { it.path == ConfirmPath })
    }

    @Test
    fun theStoreIgnoresActionsWithoutAnEditableSelection() = runTest {
        val routes = Routes(
            detail = detailReply(receiptJson(extra = mapOf("receipt_time" to JsonPrimitive("25:00"))), candidates = emptyList()),
            confirm = mutableListOf(saved()),
        )
        val harness = Harness(this, routes)
        harness.store.selectCandidate(null)
        harness.store.save()
        assertNull(harness.store.ui.value)
        harness.store.open()
        harness.store.selectCandidate(null)
        harness.store.save()
        runCurrent()
        harness.store.selectCandidate(null)
        harness.store.save()
        assertNull(harness.store.ui.value?.selection)

        harness.store.select(FirstId)
        runCurrent()
        harness.store.save()
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_submission_rejected), harness.store.ui.value?.selection?.issue)
        assertTrue(routes.requests.none { it.path == ConfirmPath })

        val queued = Harness(this, Routes(detail = detailReply(receiptJson(status = "needs_review"))))
        val webOnly = queued.openFirst()
        assertFalse(webOnly.canEdit)
        assertTrue(webOnly.candidates.isEmpty())
        queued.store.selectCandidate(null)
        assertFalse(requireNotNull(queued.store.ui.value?.selection).hasLinkChoice)
    }

    @Test
    fun queueAndDetailFailuresAreShownOrEndTheSession() = runTest {
        val shown = listOf(
            HestiaResponse(503, "{}") to HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_unavailable),
            HestiaResponse(302, "") to HestiaReceiptInboxContent.Failed(R.string.hestia_redirect),
            HestiaResponse(404, "{}") to HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_rejected, retryable = false),
            HestiaResponse(429, "{}") to HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_rate_limited),
        )
        for ((reply, failed) in shown) {
            val queue = Harness(this, Routes(detail = reply, listFailure = reply))
            queue.store.open()
            runCurrent()
            assertEquals(failed, queue.store.ui.value?.content)

            val detail = Harness(this, Routes(detail = reply))
            assertEquals(failed, detail.openFirst().failure)
        }
        val denied = HestiaResponse(401, "{}")
        val queue = Harness(this, Routes(detail = denied, listFailure = denied))
        queue.store.open()
        runCurrent()
        assertNull(queue.store.ui.value)
        assertEquals(1, queue.denials)
        val detail = Harness(this, Routes(detail = denied))
        detail.store.open()
        runCurrent()
        detail.store.select(FirstId)
        runCurrent()
        assertNull(detail.store.ui.value)
        assertEquals(1, detail.denials)
    }

    @Test
    fun theSelectionOnlyEditsItsOwnCurrentDetail() = runTest {
        val harness = Harness(this, Routes(detail = detailReply()))
        val selection = harness.openFirst()
        val other = selection.copy(summary = selection.summary.copy(id = SecondId))
        val loading = HestiaReceiptInboxSelection(selection.summary)
        for (stale in listOf(other, loading)) {
            assertFalse(stale.canEdit)
            assertTrue(stale.hasUnknownKind)
            assertFalse(stale.canSave)
        }
        val candidate = selection.candidates.first()
        assertTrue(selection.canSelect(candidate, canMatch = true))
        assertFalse(selection.canSelect(candidate, canMatch = false))
        assertFalse(selection.copy(saving = true).canSelect(candidate, canMatch = true))
        assertFalse(other.canSelect(candidate, canMatch = true))

        harness.store.selectCandidate(candidate)
        harness.available = false
        harness.store.selectCandidate(null)
        harness.store.save()
        assertSame(candidate, harness.store.ui.value?.selection?.chosen)
        assertFalse(harness.store.ui.value?.selection?.saving == true)
    }

    @Test
    fun aSaveInFlightOutlivesTheDetailAndHoldsBackARefresh() = runTest {
        val routes = Routes(detail = detailReply(candidates = emptyList()), confirm = mutableListOf(saved()))
        val harness = Harness(this, routes)
        harness.openFirst()
        harness.store.save()
        harness.store.select(FirstId)
        assertTrue(harness.store.ui.value?.selection?.saving == true)
        harness.store.backToInbox()
        harness.store.open()
        runCurrent()
        val state = requireNotNull(harness.store.ui.value)
        assertNull(state.selection)
        assertEquals(emptyList<HestiaReceiptInboxSummary>(), (state.content as HestiaReceiptInboxContent.Loaded).receipts)
        assertEquals(1, routes.requests.count { it.path == ListPath })
    }

    @Test
    fun aLegacyDetailOffersNoFxCandidates() = runTest {
        val routes = Routes(
            detail = detailReply(candidates = listOf(candidate(EntryA, fx = Fx), candidate(EntryB))),
            detailFirst = Unsupported,
        )
        val opened = Harness(this, routes).openFirst()
        assertEquals(HestiaReceiptInboxContract.Legacy, opened.detail?.contract)
        assertEquals(listOf(EntryB), opened.candidates.map { it.entryReference })

        val listedUnknown = Harness(this, Routes(
            detail = detailReply(candidates = listOf(candidate(EntryA, strength = "id"))),
            listed = receiptJson(extra = mapOf("source_kind" to JsonPrimitive("future"))),
        ))
        assertNull(listedUnknown.openFirst().chosen)
        val listedKind = Harness(this, Routes(
            detail = detailReply(candidates = listOf(candidate(EntryA, strength = "id"))),
            listed = receiptJson(extra = mapOf("receipt_kind" to JsonPrimitive("future"))),
        ))
        val unknownKind = listedKind.openFirst()
        assertNull(unknownKind.chosen)
        assertTrue(unknownKind.hasUnknownKind)
        assertFalse(unknownKind.canSave)
    }

    private suspend fun confirmFailure(reply: HestiaResponse, linking: Boolean): HestiaReceiptInboxFailureKind {
        val api = HestiaReceiptInboxApi(Routes(detail = detailReply(), confirm = mutableListOf(reply)))
        val detail = api.detail(scope(), FirstId) { true }
        val plan = detail.confirmPlan as HestiaReceiptInboxConfirmPlan.Ready
        val link = detail.candidates.first().takeIf { linking }
        return try {
            api.confirm(scope(), detail, requireNotNull(detail.confirmation(plan, linking)), link) { true }
            error("Expected a failure")
        } catch (failure: HestiaReceiptInboxFailure) {
            failure.kind
        }
    }

    private suspend fun detailOf(receipt: JsonObject): HestiaReceiptInboxDetail =
        HestiaReceiptInboxApi(Routes(detail = detailReply(receipt))).detail(scope(), FirstId) { true }

    private class Harness(scope: TestScope, val routes: Routes, var canMatch: Boolean = true) {
        var denials = 0
        var available = true
        private val test = scope
        val store = HestiaReceiptInboxStore(
            scope.backgroundScope,
            HestiaReceiptInboxApi(routes),
            currentAccess = access({ available }) { canMatch },
            onDenied = { denials++ },
        )

        fun openFirst(): HestiaReceiptInboxSelection {
            store.open()
            test.runCurrent()
            store.select(FirstId)
            test.runCurrent()
            return requireNotNull(store.ui.value?.selection)
        }
    }
}
