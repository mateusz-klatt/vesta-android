package ie.klatt.vesta

import ie.klatt.vesta.ReceiptReviewFixtures.Candidates
import ie.klatt.vesta.ReceiptReviewFixtures.DetailPath
import ie.klatt.vesta.ReceiptReviewFixtures.DeviceBearer
import ie.klatt.vesta.ReceiptReviewFixtures.FeaturesPath
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.ListPath
import ie.klatt.vesta.ReceiptReviewFixtures.ReviewPermissions
import ie.klatt.vesta.ReceiptReviewFixtures.SecondId
import ie.klatt.vesta.ReceiptReviewFixtures.Session
import ie.klatt.vesta.ReceiptReviewFixtures.Unsupported
import ie.klatt.vesta.ReceiptReviewFixtures.access
import ie.klatt.vesta.ReceiptReviewFixtures.exchange
import ie.klatt.vesta.ReceiptReviewFixtures.json
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import ie.klatt.vesta.ReceiptReviewFixtures.scope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaReceiptEvidenceTest {
    @Test
    fun featuresReadTheEvidenceFlagFromTheNewestContractThatAdvertisesIt() = runTest {
        fun probe(vararg replies: Pair<String, String>): Pair<HestiaReceiptInboxFeatures, List<String?>> {
            val byVersion = replies.toMap()
            val requests = mutableListOf<String?>()
            val api = HestiaReceiptInboxApi { request ->
                requests += request.contractVersion
                byVersion[request.contractVersion]?.let { HestiaResponse(200, """{"auth_contract":2,"features":[]$it}""") }
                    ?: HestiaResponse(200, """{"auth_contract":2,"features":[]}""")
            }
            return kotlinx.coroutines.runBlocking { api.features(scope()) { true } } to requests
        }
        val both = ""","receipt_device_transaction_search":true,"receipt_device_evidence":true"""
        assertEquals(
            HestiaReceiptInboxFeatures(HestiaReceiptTransactionSearchContract.Picker, evidence = true) to listOf<String?>("0.76.0"),
            probe("0.76.0" to both),
        )
        assertEquals(
            HestiaReceiptInboxFeatures(HestiaReceiptTransactionSearchContract.Search, evidence = true) to listOf("0.76.0", "0.74.0"),
            probe("0.74.0" to both),
        )
        // The first device search predates evidence, whatever it says about it.
        assertEquals(
            HestiaReceiptInboxFeatures(HestiaReceiptTransactionSearchContract.Search) to listOf("0.76.0", "0.74.0", "0.71.0"),
            probe("0.71.0" to both),
        )
        val disabled = ""","receipt_device_transaction_search":false,"receipt_device_evidence":false"""
        assertEquals(HestiaReceiptInboxFeatures() to listOf<String?>("0.76.0"), probe("0.76.0" to disabled))
        assertEquals(
            HestiaReceiptInboxFeatures(evidence = true) to listOf<String?>("0.76.0"),
            probe("0.76.0" to ""","receipt_device_evidence":true"""),
        )
    }

    @Test
    fun theEvidenceDetailAsksContract074AndDecodesTheTargetStrictly() = runTest {
        val routes = EvidenceRoutes()
        val api = HestiaReceiptInboxApi(routes)
        val detail = api.evidenceDetail(scope(), FirstId) { true }
        val request = routes.requests.single()
        assertEquals(listOf(DetailPath, "GET", "0.74.0", DeviceBearer), listOf(request.path, request.method, request.contractVersion, request.bearerToken))
        assertEquals(mapOf("receipt_id" to FirstId), request.query)
        assertEquals(HestiaReceiptEvidenceTarget(SecondId, 7, "Fixture gateway", "2030-04-03"), detail.evidenceTarget)
        assertEquals(HestiaReceiptInboxContract.Fx, detail.contract)

        for (absent in listOf<JsonElement?>(null, JsonNull)) {
            val reply = HestiaReceiptInboxApi(EvidenceRoutes(evidence = { evidenceReply(target = absent) }))
            assertNull(reply.evidenceDetail(scope(), FirstId) { true }.evidenceTarget)
        }
        val unnamed = target(extra = mapOf("raw_shop_name" to JsonNull))
        assertNull(HestiaReceiptInboxApi(EvidenceRoutes(evidence = { evidenceReply(target = unnamed) }))
            .evidenceDetail(scope(), FirstId) { true }.evidenceTarget?.rawShopName)
        val missingName = JsonObject(target() - "raw_shop_name")
        assertNull(HestiaReceiptInboxApi(EvidenceRoutes(evidence = { evidenceReply(target = missingName) }))
            .evidenceDetail(scope(), FirstId) { true }.evidenceTarget?.rawShopName)

        val malformed = listOf(
            JsonPrimitive("target"),
            target(extra = mapOf("receipt_id" to JsonPrimitive("not-a-receipt"))),
            target(extra = mapOf("version" to JsonPrimitive(0))),
            target(extra = mapOf("version" to JsonPrimitive("7"))),
            JsonObject(target() - "version"),
            JsonObject(target() - "receipt_date"),
            target(extra = mapOf("raw_shop_name" to JsonPrimitive(7))),
            target(extra = mapOf("raw_shop_name" to JsonArray(emptyList()))),
        )
        for (target in malformed) {
            val failure = failureOf { HestiaReceiptInboxApi(EvidenceRoutes(evidence = { evidenceReply(target = target) })).evidenceDetail(scope(), FirstId) { true } }
            assertEquals(target.toString(), HestiaReceiptInboxFailureKind.InvalidResponse, failure)
        }
        assertEquals(HestiaReceiptInboxFailureKind.InvalidResponse, failureOf { api.evidenceDetail(scope(), "receipt") { true } })

        // Evidence needs the match grant on the owner's own ledger, so nothing is sent without it.
        val refused = EvidenceRoutes()
        for (scope in listOf(scope(canMatch = false), delegatedScope())) {
            assertEquals(HestiaReceiptInboxFailureKind.Forbidden, failureOf { HestiaReceiptInboxApi(refused).evidenceDetail(scope, FirstId) { true } })
        }
        assertTrue(refused.requests.isEmpty())
        assertTrue(scope().canAttachEvidence)
        assertFalse(delegatedScope().canAttachEvidence)
    }

    @Test
    fun theTargetIsReadOnTheLegacyContractLikeIos() = runTest {
        val routes = EvidenceRoutes()
        val summary = HestiaReceiptInboxApi(routes).evidenceTargetSummary(scope(), Target) { true }
        assertEquals(listOf("0.60.0"), routes.requests.map { it.contractVersion })
        assertEquals(mapOf("receipt_id" to SecondId), routes.requests.single().query)
        assertEquals(listOf("21.00", "PLN"), listOf(summary.totalAmount, summary.currency))
    }

    @Test
    fun attachSendsBothVersionsOnContract074AndChecksTheSavedReceipt() = runTest {
        val routes = EvidenceRoutes(attach = mutableListOf(attached()))
        val api = HestiaReceiptInboxApi(routes)
        val saved = api.attachEvidence(scope(), Source, Target) { true }
        val request = routes.requests.single()
        assertEquals(
            listOf(AttachPath, "POST", "0.74.0", DeviceBearer),
            listOf(request.path, request.method, request.contractVersion, request.bearerToken),
        )
        assertEquals(
            json("""{"receipt_id":"$FirstId","expected_version":3,"target_receipt_id":"$SecondId","target_expected_version":7}"""),
            json(requireNotNull(request.body)),
        )
        assertEquals(HestiaReceiptInboxStatus.Confirmed, saved.summary.status)
        assertEquals(4, saved.summary.version)
        assertEquals(1, saved.lines?.size)

        val mismatched = listOf(
            attachedJson(id = SecondId),
            attachedJson(status = "imported"),
            attachedJson(version = 3),
            attachedJson(evidenceFor = FirstId),
            attachedJson(evidenceFor = null),
        )
        for (reply in mismatched) {
            val kind = failureOf { HestiaReceiptInboxApi(EvidenceRoutes(attach = mutableListOf(HestiaResponse(200, reply)))).attachEvidence(scope(), Source, Target) { true } }
            assertEquals(reply, HestiaReceiptInboxFailureKind.Conflict, kind)
        }
        for (reply in listOf("""{"ok":false,"receipt":${attachedReceipt()}}""", """{"ok":true}""")) {
            val kind = failureOf { HestiaReceiptInboxApi(EvidenceRoutes(attach = mutableListOf(HestiaResponse(200, reply)))).attachEvidence(scope(), Source, Target) { true } }
            assertEquals(HestiaReceiptInboxFailureKind.InvalidResponse, kind)
        }

        val unsent = EvidenceRoutes()
        assertEquals(HestiaReceiptInboxFailureKind.Forbidden, failureOf { HestiaReceiptInboxApi(unsent).attachEvidence(delegatedScope(), Source, Target) { true } })
        assertTrue(unsent.requests.isEmpty())
    }

    @Test
    fun attachRefusalsMapToTheKindsIosTellsApart() = runTest {
        val cases = listOf(
            HestiaResponse(409, """{"error":"budget_receipt_conflict"}""") to HestiaReceiptInboxFailureKind.Conflict,
            HestiaResponse(409, """{"error":"budget_receipt_stale_source"}""") to HestiaReceiptInboxFailureKind.LinkStale,
            HestiaResponse(409, """{"error":"already_submitted"}""") to HestiaReceiptInboxFailureKind.AlreadySubmitted,
            HestiaResponse(409, """{"error":"budget_receipt_tx_already_linked"}""") to HestiaReceiptInboxFailureKind.LinkTaken,
            HestiaResponse(409, """{"error":"budget_requires_sqlite_users"}""") to HestiaReceiptInboxFailureKind.EvidenceConflict,
            HestiaResponse(409) to HestiaReceiptInboxFailureKind.EvidenceConflict,
            Unsupported to HestiaReceiptInboxFailureKind.UnsupportedContract,
            HestiaResponse(400, """{"error":{"code":"budget_auth_ambiguous"}}""") to HestiaReceiptInboxFailureKind.Rejected,
            HestiaResponse(413) to HestiaReceiptInboxFailureKind.Rejected,
            HestiaResponse(415) to HestiaReceiptInboxFailureKind.Rejected,
            HestiaResponse(401, """{"error":"device_token_revoked"}""") to HestiaReceiptInboxFailureKind.DeviceRevoked,
            HestiaResponse(403, """{"error":"budget_forbidden"}""") to HestiaReceiptInboxFailureKind.Forbidden,
            HestiaResponse(404, """{"error":"budget_receipt_not_found"}""") to HestiaReceiptInboxFailureKind.ReceiptGone,
            HestiaResponse(404, """{"error":"budget_receipts_disabled"}""") to HestiaReceiptInboxFailureKind.Disabled,
            HestiaResponse(429, """{"error":"device_token_rate_limited"}""") to HestiaReceiptInboxFailureKind.RateLimited,
            HestiaResponse(503) to HestiaReceiptInboxFailureKind.Unavailable,
        )
        for ((reply, kind) in cases) {
            val api = HestiaReceiptInboxApi(EvidenceRoutes(attach = mutableListOf(reply)))
            assertEquals("${reply.status} ${reply.body}", kind, failureOf { api.attachEvidence(scope(), Source, Target) { true } })
        }
    }

    @Test
    fun refusalsShowIosMessagesAndDecideWhatHappensToTheSuggestion() {
        fun of(kind: HestiaReceiptInboxFailureKind) = kind.evidenceRefusal(R.string.hestia_network_unavailable)
            .let { listOf(it.state.message, it.state.retries, it.withdraws, it.refreshes) }
        assertEquals(listOf(R.string.hestia_receipt_evidence_forbidden, false, true, false), of(HestiaReceiptInboxFailureKind.Forbidden))
        for (gone in listOf(HestiaReceiptInboxFailureKind.NotFound, HestiaReceiptInboxFailureKind.ReceiptGone)) {
            assertEquals(listOf(R.string.hestia_receipt_evidence_gone, true, true, false), of(gone))
        }
        assertEquals(listOf(R.string.hestia_receipt_evidence_gone, false, true, false), of(HestiaReceiptInboxFailureKind.Disabled))
        for (changed in listOf(
            HestiaReceiptInboxFailureKind.Conflict, HestiaReceiptInboxFailureKind.LinkStale,
            HestiaReceiptInboxFailureKind.LinkTaken, HestiaReceiptInboxFailureKind.AlreadySubmitted,
        )) {
            assertEquals(listOf(R.string.hestia_receipt_evidence_changed, true, false, true), of(changed))
        }
        assertEquals(listOf(R.string.hestia_receipt_evidence_rejected, true, true, true), of(HestiaReceiptInboxFailureKind.EvidenceConflict))
        for (rejected in listOf(HestiaReceiptInboxFailureKind.Rejected, HestiaReceiptInboxFailureKind.UnsupportedContract)) {
            assertEquals(listOf(R.string.hestia_receipt_evidence_rejected, false, true, false), of(rejected))
        }
        assertEquals(listOf(R.string.hestia_network_unavailable, false, false, false), of(HestiaReceiptInboxFailureKind.Network))

        val named = HestiaReceiptEvidenceSuggestion(FirstId, 3, Target)
        assertEquals("Fixture gateway", named.merchant)
        for (hidden in listOf(null, "  ", " [usunięto] ")) {
            assertNull(named.copy(target = Target.copy(rawShopName = hidden)).merchant)
        }
    }

    @Test
    fun theStoreOffersTheSuggestionAndAttachesItOnlyAfterConfirmation() = runTest {
        val routes = EvidenceRoutes(attach = mutableListOf(attached()), listed = mutableListOf(listReply(FirstId), listReply()))
        val harness = Harness(this, routes)
        val selection = harness.openFirst()

        assertEquals(listOf("0.74.0", "0.60.0"), routes.details().map { it.contractVersion })
        val suggestion = requireNotNull(selection.offeredEvidence)
        assertEquals(HestiaReceiptEvidenceSuggestion(FirstId, 3, Target, "21.00", "PLN"), suggestion)
        assertTrue(selection.canAttachEvidence)
        assertTrue(selection.canSave)

        harness.store.attachEvidence()
        assertTrue(routes.attaches().isEmpty())
        harness.store.requestEvidence()
        assertTrue(harness.selection.confirmingEvidence)
        harness.store.dismissEvidence()
        assertFalse(harness.selection.confirmingEvidence)
        harness.store.requestEvidence()
        harness.store.attachEvidence()
        val attaching = harness.selection
        assertTrue(attaching.saving)
        assertFalse(attaching.confirmingEvidence)
        assertEquals(HestiaReceiptEvidenceState.Attaching, harness.ui.evidence)
        // Only one write runs: Save, another attach and another receipt all wait.
        harness.store.attachEvidence()
        harness.store.save()
        harness.store.select(FirstId)
        runCurrent()

        assertEquals(1, routes.attaches().size)
        assertTrue(routes.requests.none { it.path == ReceiptReviewFixtures.ConfirmPath })
        val done = harness.selection
        assertEquals(HestiaReceiptEvidenceState.Attached, harness.ui.evidence)
        assertFalse(done.saving)
        assertFalse(done.canEdit)
        assertNull(done.offeredEvidence)
        assertEquals(HestiaReceiptInboxStatus.Confirmed, done.detail?.summary?.status)
        // Like iOS, the queue is read again afterwards.
        assertEquals(2, routes.requests.count { it.path == ListPath })
        assertEquals(emptyList<HestiaReceiptInboxSummary>(), (harness.ui.content as HestiaReceiptInboxContent.Loaded).receipts)

        // Going back keeps the outcome for the queue, as on iOS.
        harness.store.backToInbox()
        assertEquals(HestiaReceiptEvidenceState.Attached, harness.ui.evidence)
    }

    @Test
    fun noSuggestionIsOfferedWithoutEveryGate() = runTest {
        fun offered(harness: Harness): HestiaReceiptEvidenceSuggestion? = harness.openFirst().offeredEvidence

        val unadvertised = EvidenceRoutes(features = HestiaResponse(200, """{"auth_contract":2,"features":[],"receipt_device_transaction_search":true,"receipt_device_evidence":false}"""))
        assertNull(offered(Harness(this, unadvertised)))
        assertEquals(listOf("0.70.0"), unadvertised.details().map { it.contractVersion })

        val withCandidates = EvidenceRoutes(evidence = { evidenceReply(candidates = Candidates) })
        assertNull(offered(Harness(this, withCandidates)))
        assertEquals(listOf("0.74.0"), withCandidates.details().map { it.contractVersion })

        val itself = EvidenceRoutes(evidence = { evidenceReply(target = target(extra = mapOf("receipt_id" to JsonPrimitive(FirstId)))) })
        assertNull(offered(Harness(this, itself)))
        val noTarget = EvidenceRoutes(evidence = { evidenceReply(target = null) })
        assertNull(offered(Harness(this, noTarget)))
        val readOnly = EvidenceRoutes(evidence = { evidenceReply(receipt = receiptJson(status = "needs_review")) })
        assertNull(offered(Harness(this, readOnly)))
        assertEquals(1, readOnly.details().size)

        val withoutMatch = EvidenceRoutes()
        val harness = Harness(this, withoutMatch)
        harness.canMatch = false
        assertNull(offered(harness))
        assertTrue(withoutMatch.details().none { it.contractVersion == "0.74.0" })
    }

    @Test
    fun aTargetThatChangedOrIsGoneIsNotOfferedAndAnUnreadableOneHasNoTotal() = runTest {
        val changedTargets = listOf(
            targetReply(version = 8),
            targetReply(status = "imported"),
            targetReply(linked = false),
        )
        for (reply in changedTargets) {
            val harness = Harness(this, EvidenceRoutes(target = { reply }))
            assertNull(harness.openFirst().offeredEvidence)
            assertEquals(HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_changed, retries = true), harness.ui.evidence)
        }
        val gone = Harness(this, EvidenceRoutes(target = { HestiaResponse(404, """{"error":"budget_receipt_not_found"}""") }))
        assertNull(gone.openFirst().offeredEvidence)
        assertEquals(HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_gone, retries = true), gone.ui.evidence)

        val unreadable = Harness(this, EvidenceRoutes(target = { HestiaResponse(503) }))
        assertEquals(HestiaReceiptEvidenceSuggestion(FirstId, 3, Target), unreadable.openFirst().offeredEvidence)
        assertNull(unreadable.ui.evidence)

        val denied = Harness(this, EvidenceRoutes(target = { HestiaResponse(401, """{"error":"device_token_revoked"}""") }))
        denied.openFirst(expectSelection = false)
        assertEquals(1, denied.denials)
        assertNull(denied.store.ui.value)

        // Evidence access lost while the target was read offers nothing, as iOS's generation check does.
        val revoked = EvidenceRoutes()
        val harnessRef = arrayOfNulls<Harness>(1)
        revoked.onTarget = { harnessRef[0]?.canMatch = false }
        val lost = Harness(this, revoked).also { harnessRef[0] = it }
        assertNull(lost.openFirst().offeredEvidence)
        assertNull(lost.ui.evidence)
        val failedRead = EvidenceRoutes(target = { HestiaResponse(503) })
        val lostOnFailure = Harness(this, failedRead).also { harnessRef[0] = it }
        failedRead.onTarget = { harnessRef[0]?.canMatch = false }
        assertNull(lostOnFailure.openFirst().offeredEvidence)
    }

    @Test
    fun aRefusedEvidenceReadFallsBackToTheOrdinaryDetail() = runTest {
        val unsupported = EvidenceRoutes(evidence = { Unsupported })
        val harness = Harness(this, unsupported)
        assertNull(harness.openFirst().offeredEvidence)
        assertNotNull(harness.selection.detail)
        assertEquals(listOf("0.74.0", "0.70.0"), unsupported.details().map { it.contractVersion })
        // Like iOS, an unsupported evidence contract is not asked again in this review.
        harness.store.backToInbox()
        harness.store.select(FirstId)
        runCurrent()
        assertEquals(listOf("0.74.0", "0.70.0", "0.70.0"), unsupported.details().map { it.contractVersion })

        // A 403 reads the ordinary detail without candidates: Hestia refuses the evidence read only
        // without the match grant, and no candidate the evidence contract replaced may come back.
        val forbiddenRoutes = EvidenceRoutes(evidence = { HestiaResponse(403) }, ordinary = { evidenceReply(target = null, candidates = Candidates) })
        val refused = Harness(this, forbiddenRoutes)
        val shown = refused.openFirst()
        assertNotNull(shown.detail)
        assertTrue(shown.candidates.isEmpty())
        assertEquals(0, refused.denials)
        assertEquals(listOf("0.74.0", "0.70.0"), forbiddenRoutes.details().map { it.contractVersion })
        refused.store.backToInbox()
        refused.store.select(FirstId)
        runCurrent()
        assertEquals(listOf("0.74.0", "0.70.0", "0.74.0", "0.70.0"), forbiddenRoutes.details().map { it.contractVersion })

        // A 429 never downgrades: it shows the rate limit, and Try again asks 0.74.0 again.
        val limited = EvidenceRoutes(evidence = { HestiaResponse(429, """{"error":"device_token_rate_limited"}""") })
        val throttled = Harness(this, limited)
        assertEquals(HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_rate_limited), throttled.openFirst().failure)
        assertNull(throttled.selection.detail)
        limited.evidence = { evidenceReply() }
        throttled.store.select(FirstId)
        runCurrent()
        assertNotNull(throttled.selection.offeredEvidence)
        assertEquals(listOf("0.74.0", "0.74.0", "0.60.0"), limited.details().map { it.contractVersion })

        val unavailable = Harness(this, EvidenceRoutes(evidence = { HestiaResponse(503) }))
        assertNotNull(unavailable.openFirst().failure)

        // Access lost during the evidence read reads the ordinary detail again, as iOS does.
        val revoked = EvidenceRoutes()
        val ref = arrayOfNulls<Harness>(1)
        revoked.onEvidence = { ref[0]?.canMatch = false }
        val lost = Harness(this, revoked).also { ref[0] = it }
        assertNull(lost.openFirst().offeredEvidence)
        assertEquals(listOf("0.74.0", "0.70.0"), revoked.details().map { it.contractVersion })
    }

    @Test
    fun aChangedReceiptIsReadAgainAndSaveWaitsForIt() = runTest {
        val routes = EvidenceRoutes(attach = mutableListOf(HestiaResponse(409, """{"error":"budget_receipt_conflict"}""")))
        val harness = Harness(this, routes)
        harness.openFirst()
        routes.evidence = { evidenceReply(target = null) }
        harness.attach()

        assertEquals(HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_changed, retries = true), harness.ui.evidence)
        val refreshed = harness.selection
        assertNull(refreshed.offeredEvidence)
        assertFalse(refreshed.saving)
        assertFalse(refreshed.reloading)
        assertTrue(refreshed.canSave)
        // The refresh reads the contract the receipt was opened with.
        assertEquals(listOf("0.74.0", "0.60.0", "0.74.0"), routes.details().map { it.contractVersion })
        assertEquals(2, routes.requests.count { it.path == ListPath })

        // A failed refresh keeps the stale receipt, and Save waits for Try again.
        val unread = EvidenceRoutes(attach = mutableListOf(HestiaResponse(409, """{"error":"budget_receipt_stale_source"}""")))
        val blocked = Harness(this, unread)
        blocked.openFirst()
        unread.evidence = { HestiaResponse(503) }
        blocked.attach()
        val stale = blocked.selection
        assertEquals(true, stale.issue?.blocksSave)
        assertFalse(stale.canSave)
        assertFalse(stale.canAttachEvidence)

        // A receipt gone on refresh leaves the queue.
        val gone = EvidenceRoutes(attach = mutableListOf(HestiaResponse(409, """{"error":"budget_receipt_conflict"}""")))
        val leaving = Harness(this, gone)
        leaving.openFirst()
        gone.evidence = { HestiaResponse(404, """{"error":"budget_receipt_not_found"}""") }
        leaving.attach()
        assertNull(leaving.ui.selection)
        assertEquals(R.string.hestia_receipt_inbox_rejected, leaving.ui.notice)
        assertNull(leaving.ui.evidence)

        val deniedRefresh = EvidenceRoutes(attach = mutableListOf(HestiaResponse(409)))
        val denied = Harness(this, deniedRefresh)
        denied.openFirst()
        deniedRefresh.evidence = { HestiaResponse(401) }
        denied.attach()
        assertEquals(1, denied.denials)
    }

    @Test
    fun otherRefusalsKeepTheReviewOpenAndOnlyAWithdrawnSuggestionDisappears() = runTest {
        val forbidden = Harness(this, EvidenceRoutes(attach = mutableListOf(HestiaResponse(403))))
        forbidden.openFirst()
        forbidden.attach()
        assertEquals(0, forbidden.denials)
        assertEquals(HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_forbidden), forbidden.ui.evidence)
        assertNull(forbidden.selection.offeredEvidence)
        assertTrue(forbidden.selection.canSave)

        val offline = Harness(this, EvidenceRoutes(attach = mutableListOf(HestiaResponse(503))))
        offline.openFirst()
        offline.attach()
        assertEquals(HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_inbox_unavailable), offline.ui.evidence)
        assertTrue(offline.selection.canAttachEvidence)

        val revoked = Harness(this, EvidenceRoutes(attach = mutableListOf(HestiaResponse(401, """{"error":"device_token_revoked"}"""))))
        revoked.openFirst()
        revoked.attach()
        assertEquals(1, revoked.denials)
        assertNull(revoked.store.ui.value)

        // A failed queue read shows over the queue; a denied one closes the review.
        val listFailed = EvidenceRoutes(attach = mutableListOf(HestiaResponse(503)), listed = mutableListOf(listReply(FirstId), HestiaResponse(503)))
        val failing = Harness(this, listFailed)
        failing.openFirst()
        failing.attach()
        assertEquals(HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_inbox_unavailable), failing.ui.content)
        val listDenied = EvidenceRoutes(attach = mutableListOf(HestiaResponse(503)), listed = mutableListOf(listReply(FirstId), HestiaResponse(401)))
        val closing = Harness(this, listDenied)
        closing.openFirst()
        closing.attach()
        assertEquals(1, closing.denials)
    }

    @Test
    fun lostAccessWithdrawsTheSuggestionAndLateRepliesAreIgnored() = runTest {
        val revoked = Harness(this, EvidenceRoutes())
        revoked.openFirst()
        revoked.canMatch = false
        revoked.store.requestEvidence()
        assertNull(revoked.selection.offeredEvidence)
        assertFalse(revoked.selection.confirmingEvidence)

        val confirming = Harness(this, EvidenceRoutes())
        confirming.openFirst()
        confirming.store.requestEvidence()
        confirming.canMatch = false
        confirming.store.attachEvidence()
        assertNull(confirming.selection.offeredEvidence)
        assertTrue(confirming.routes.attaches().isEmpty())

        // A candidate-match revocation also withdraws evidence.
        val unmatched = Harness(this, EvidenceRoutes())
        unmatched.openFirst()
        unmatched.canMatch = false
        unmatched.store.selectCandidate(null)
        assertNull(unmatched.selection.evidenceSuggestion)

        // The write succeeded, but evidence access was lost: like iOS, only the queue is read again.
        val gate = CompletableDeferred<Unit>()
        val routes = EvidenceRoutes(attach = mutableListOf(attached()), attachGate = gate)
        val lost = Harness(this, routes)
        lost.openFirst()
        lost.store.requestEvidence()
        lost.store.attachEvidence()
        runCurrent()
        lost.canMatch = false
        gate.complete(Unit)
        runCurrent()
        assertNull(lost.ui.evidence)
        assertFalse(lost.selection.saving)
        assertEquals(2, routes.requests.count { it.path == ListPath })

        // A scope change during the write drops its reply.
        val closingGate = CompletableDeferred<Unit>()
        val closing = EvidenceRoutes(attach = mutableListOf(attached()), attachGate = closingGate)
        val gone = Harness(this, closing)
        gone.openFirst()
        gone.store.requestEvidence()
        gone.store.attachEvidence()
        runCurrent()
        gone.available = false
        closingGate.complete(Unit)
        runCurrent()
        assertEquals(1, closing.requests.count { it.path == ListPath })
        assertEquals(HestiaReceiptEvidenceState.Attaching, gone.ui.evidence)

        // Going back during the write still records its outcome for the queue.
        val backGate = CompletableDeferred<Unit>()
        val back = EvidenceRoutes(attach = mutableListOf(attached()), attachGate = backGate, listed = mutableListOf(listReply(FirstId), listReply()))
        val leaving = Harness(this, back)
        leaving.openFirst()
        leaving.store.requestEvidence()
        leaving.store.attachEvidence()
        runCurrent()
        leaving.store.backToInbox()
        backGate.complete(Unit)
        runCurrent()
        assertEquals(HestiaReceiptEvidenceState.Attached, leaving.ui.evidence)
        assertNull(leaving.ui.selection)
        assertFalse(leaving.store.isSaving())
    }

    @Test
    fun aReceiptOpenedBeforeTheFeaturesProbeAnswersIsReadOnTheEvidenceContract() = runTest {
        val gate = CompletableDeferred<Unit>()
        val routes = EvidenceRoutes(featuresGate = gate)
        val harness = Harness(this, routes)
        harness.store.open()
        runCurrent()
        harness.store.select(FirstId)
        runCurrent()
        assertTrue(routes.details().isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("0.74.0", "0.60.0"), routes.details().map { it.contractVersion })
        assertNotNull(harness.selection.offeredEvidence)
    }

    @Test
    fun theNotFoundRecheckOfAPickedTransactionReadsTheEvidenceContract() = runTest {
        val routes = EvidenceRoutes(
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val harness = Harness(this, routes)
        harness.openFirst()
        harness.store.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        val loaded = requireNotNull(harness.ui.picker).results as HestiaReceiptPickerResults.Loaded
        harness.store.pickTransaction(loaded.transactions.first())
        runCurrent()
        assertEquals(listOf("0.74.0", "0.60.0", "0.74.0", "0.60.0"), routes.details().map { it.contractVersion })
        assertEquals(HestiaReceiptPickerRefusal.of(HestiaReceiptInboxFailureKind.LinkStale), harness.ui.picker?.refusal)

        // A changed receipt replaces what is shown, keeping the evidence the re-check offered.
        val changed = EvidenceRoutes(
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val replaced = Harness(this, changed)
        replaced.openFirst()
        changed.evidence = { evidenceReply(receipt = receiptJson(version = 5)) }
        replaced.store.openPicker()
        replaced.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        replaced.store.pickTransaction((requireNotNull(replaced.ui.picker).results as HestiaReceiptPickerResults.Loaded).transactions.first())
        runCurrent()
        assertNull(replaced.ui.picker)
        assertEquals(5, replaced.selection.detail?.summary?.version)
        assertEquals(5, replaced.selection.offeredEvidence?.sourceVersion)
    }

    @Test
    fun anUnchangedReceiptTakesTheRecheckedCandidatesAndEvidence() = runTest {
        fun routes() = EvidenceRoutes(
            evidence = { evidenceReply(target = null, candidates = Candidates) },
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        suspend fun TestScope.pickAfter(harness: Harness, change: () -> Unit) {
            harness.openFirst()
            harness.store.selectCandidate(harness.selection.candidates.first())
            change()
            harness.store.openPicker()
            harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
            advanceTimeBy(1_000)
            runCurrent()
            val loaded = requireNotNull(harness.ui.picker).results as HestiaReceiptPickerResults.Loaded
            harness.store.pickTransaction(loaded.transactions.first())
            runCurrent()
        }

        // Another receipt became the evidence target at the same version: the suppressed candidates go.
        val suppressed = routes()
        val harness = Harness(this, suppressed)
        pickAfter(harness) { suppressed.evidence = { evidenceReply() } }
        assertEquals(HestiaReceiptPickerRefusal.of(HestiaReceiptInboxFailureKind.LinkStale), harness.ui.picker?.refusal)
        harness.store.closePicker()
        assertTrue(harness.selection.candidates.isEmpty())
        assertNull(harness.selection.chosen)
        assertEquals(HestiaReceiptEvidenceSuggestion(FirstId, 3, Target, "21.00", "PLN"), harness.selection.offeredEvidence)

        // The owner's choice stays while the fresh read still offers it.
        val same = routes()
        val kept = Harness(this, same)
        pickAfter(kept) {}
        kept.store.closePicker()
        assertEquals(2, kept.selection.candidates.size)
        assertEquals(kept.selection.candidates.first(), kept.selection.chosen)
        assertTrue(kept.selection.hasLinkChoice)
    }

    @Test
    fun aRateLimitedRecheckSaysSoInsteadOfRejectingTheReceipt() = runTest {
        val routes = EvidenceRoutes(search = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")))
        val harness = Harness(this, routes)
        harness.openFirst()
        routes.evidence = { HestiaResponse(429, """{"error":"device_token_rate_limited"}""") }
        harness.store.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(HestiaReceiptPickerResults.Failed(R.string.hestia_receipt_rate_limited), harness.ui.picker?.results)
        harness.store.closePicker()
        assertFalse(harness.selection.canSave)
        routes.evidence = { evidenceReply() }
        harness.store.reload()
        runCurrent()
        assertTrue(harness.selection.canSave)

        // A rate-limited re-check after a pick keeps the receipt with Try again, which reads 0.74.0 again.
        val picked = EvidenceRoutes(
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val pick = Harness(this, picked)
        pick.openFirst()
        picked.evidence = { HestiaResponse(429) }
        pick.store.openPicker()
        pick.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        pick.store.pickTransaction((requireNotNull(pick.ui.picker).results as HestiaReceiptPickerResults.Loaded).transactions.first())
        runCurrent()
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_receipt_rate_limited, reopens = true, blocksSave = true), pick.selection.issue)
        // Save waits: the receipt's candidates may be ones the evidence contract now suppresses.
        assertFalse(pick.selection.canSave)
        pick.store.save()
        runCurrent()
        assertEquals(1, picked.requests.count { it.path == ReceiptReviewFixtures.ConfirmPath })
        // A Try again that is rate limited again keeps Save waiting.
        pick.store.reload()
        runCurrent()
        assertFalse(pick.selection.canSave)
        picked.evidence = { evidenceReply() }
        pick.store.reload()
        runCurrent()
        assertEquals("0.74.0", picked.details().takeLast(2).first().contractVersion)
        assertNull(pick.selection.issue)
        assertTrue(pick.selection.canSave)
    }

    @Test
    fun thePickersTryAgainReadsTheBlockedReceiptBeforeSearching() = runTest {
        val routes = EvidenceRoutes(search = mutableListOf(
            HestiaResponse(404, """{"error":"budget_receipt_not_found"}"""),
            ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null),
        ))
        val harness = Harness(this, routes)
        harness.openFirst()
        routes.evidence = { HestiaResponse(429) }
        harness.store.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(true, harness.selection.issue?.blocksSave)

        // Rate limited again: the receipt and the picker stay blocked, and nothing is searched.
        harness.store.retrySearch()
        runCurrent()
        assertEquals(HestiaReceiptPickerResults.Failed(R.string.hestia_receipt_rate_limited), harness.ui.picker?.results)
        assertEquals(true, harness.selection.issue?.blocksSave)
        assertEquals(1, routes.requests.count { it.path == HestiaReceiptTransactionSearchPath })

        // Read again, then searched again: the rows can be tapped.
        routes.evidence = { evidenceReply() }
        val reads = routes.details().size
        harness.store.retrySearch()
        runCurrent()
        assertEquals("0.74.0", routes.details()[reads].contractVersion)
        assertNull(harness.selection.issue)
        advanceTimeBy(1_000)
        runCurrent()
        val loaded = harness.ui.picker?.results as HestiaReceiptPickerResults.Loaded
        assertTrue(requireNotNull(harness.ui.picker).canPick(loaded.transactions.single()))
        assertTrue(harness.selection.canPickTransaction)

        // A receipt that can no longer link a transaction closes the picker after the read.
        val closing = EvidenceRoutes(search = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")))
        val closed = Harness(this, closing)
        closed.openFirst()
        closing.evidence = { HestiaResponse(429) }
        closed.store.openPicker()
        closed.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        closing.evidence = { evidenceReply(receipt = receiptJson(extra = mapOf("payment_method" to JsonPrimitive("cash")))) }
        closed.store.retrySearch()
        runCurrent()
        assertNull(closed.ui.picker)
    }

    @Test
    fun onlyAReceiptEvidenceCouldApplyToWaitsForTheProbe() = runTest {
        val gate = CompletableDeferred<Unit>()
        val readOnly = HestiaResponse(200, """{"receipts":[${receiptJson(status = "needs_review")}],"next_cursor":null}""")
        val routes = EvidenceRoutes(featuresGate = gate, listed = mutableListOf(readOnly), ordinary = { evidenceReply(receipt = receiptJson(status = "needs_review"), target = null) })
        val harness = Harness(this, routes)
        harness.store.open()
        runCurrent()
        harness.store.select(FirstId)
        runCurrent()
        assertEquals(listOf("0.70.0"), routes.details().map { it.contractVersion })
        assertNotNull(harness.selection.detail)
        gate.complete(Unit)
    }

    @Test
    fun aRateLimitedTargetIsNeverOfferedWithoutItsTotal() = runTest {
        // Opening: the read fails with the rate limit, and Try again reads 0.74.0 and the target again.
        val opening = EvidenceRoutes(target = { HestiaResponse(429) })
        val opened = Harness(this, opening)
        assertEquals(HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_rate_limited), opened.openFirst().failure)
        assertNull(opened.selection.offeredEvidence)
        opening.target = { targetReply() }
        opened.store.select(FirstId)
        runCurrent()
        assertEquals("21.00", opened.selection.offeredEvidence?.receiptAmount)
        assertEquals(listOf("0.74.0", "0.60.0", "0.74.0", "0.60.0"), opening.details().map { it.contractVersion })

        // Re-check after a picked transaction: the receipt keeps Try again with the rate limit.
        val routes = EvidenceRoutes(
            evidence = { evidenceReply(target = null) },
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val harness = Harness(this, routes)
        harness.openFirst()
        routes.evidence = { evidenceReply() }
        routes.target = { HestiaResponse(429) }
        harness.store.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        harness.store.pickTransaction((requireNotNull(harness.ui.picker).results as HestiaReceiptPickerResults.Loaded).transactions.first())
        runCurrent()
        assertEquals(HestiaReceiptInboxIssue(R.string.hestia_receipt_rate_limited, reopens = true, blocksSave = true), harness.selection.issue)
        assertNull(harness.selection.offeredEvidence)
    }

    @Test
    fun aFreshRecheckClearsAnOlderEvidenceError() = runTest {
        val routes = EvidenceRoutes(
            target = { targetReply(version = 8) },
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val harness = Harness(this, routes)
        harness.openFirst()
        assertEquals(HestiaReceiptEvidenceState.Failed(R.string.hestia_receipt_evidence_changed, retries = true), harness.ui.evidence)
        routes.target = { targetReply() }
        harness.store.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        harness.store.pickTransaction((requireNotNull(harness.ui.picker).results as HestiaReceiptPickerResults.Loaded).transactions.first())
        runCurrent()
        assertNull(harness.ui.evidence)
        assertEquals("21.00", harness.selection.offeredEvidence?.receiptAmount)

        // A changed receipt replaces an older error the same way.
        val changed = EvidenceRoutes(
            target = { targetReply(version = 8) },
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val replaced = Harness(this, changed)
        replaced.openFirst()
        changed.target = { targetReply() }
        changed.evidence = { evidenceReply(receipt = receiptJson(version = 5)) }
        replaced.store.openPicker()
        replaced.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        replaced.store.pickTransaction((requireNotNull(replaced.ui.picker).results as HestiaReceiptPickerResults.Loaded).transactions.first())
        runCurrent()
        assertNull(replaced.ui.evidence)
    }

    @Test
    fun aLateRefusalAfterBackShowsOverTheQueue() = runTest {
        for ((reply, message) in listOf(
            HestiaResponse(403) to R.string.hestia_receipt_evidence_forbidden,
            HestiaResponse(429, """{"error":"device_token_rate_limited"}""") to R.string.hestia_receipt_rate_limited,
        )) {
            val gate = CompletableDeferred<Unit>()
            val harness = Harness(this, EvidenceRoutes(attach = mutableListOf(reply), attachGate = gate))
            harness.openFirst()
            harness.store.requestEvidence()
            harness.store.attachEvidence()
            runCurrent()
            harness.store.backToInbox()
            gate.complete(Unit)
            runCurrent()
            assertEquals(message, harness.ui.notice)
            assertEquals(0, harness.denials)
        }
    }

    private suspend fun failureOf(block: suspend () -> Unit): HestiaReceiptInboxFailureKind? = try {
        block()
        fail("Expected a failure")
        null
    } catch (failure: HestiaReceiptInboxFailure) {
        failure.kind
    }

    private fun delegatedScope() = HestiaReceiptInboxScope(
        requireNotNull(HestiaDeviceCredential.fromExchange(Session, JsonObject(exchange() + ("owner" to JsonPrimitive("fixture-household"))))),
        ReviewPermissions + "budget.receipts.match",
    )

    internal class EvidenceRoutes(
        var evidence: () -> HestiaResponse = { evidenceReply() },
        var ordinary: () -> HestiaResponse = { evidenceReply(target = null) },
        var target: () -> HestiaResponse = { targetReply() },
        private val attach: MutableList<HestiaResponse> = mutableListOf(),
        private val attachGate: CompletableDeferred<Unit>? = null,
        private val listed: MutableList<HestiaResponse> = mutableListOf(),
        private val features: HestiaResponse = Advertised,
        private val featuresGate: CompletableDeferred<Unit>? = null,
        val search: MutableList<HestiaResponse> = mutableListOf(),
        val confirm: MutableList<HestiaResponse> = mutableListOf(),
    ) : HestiaTransport {
        val requests = mutableListOf<HestiaRequest>()
        var onEvidence: () -> Unit = {}
        var onTarget: () -> Unit = {}

        fun details() = requests.filter { it.path == DetailPath }
        fun attaches() = requests.filter { it.path == AttachPath }

        override suspend fun execute(request: HestiaRequest): HestiaResponse {
            requests += request
            return when (request.path) {
                FeaturesPath -> {
                    featuresGate?.await()
                    features
                }
                HestiaReceiptTransactionSearchPath -> search.removeAt(0)
                ReceiptReviewFixtures.ConfirmPath -> confirm.removeAt(0)
                ListPath -> if (listed.isEmpty()) listReply(FirstId) else listed.removeAt(0)
                AttachPath -> {
                    attachGate?.await()
                    attach.removeAt(0)
                }
                else -> when {
                    request.query["receipt_id"] == SecondId -> target().also { onTarget() }
                    request.contractVersion == "0.74.0" -> evidence().also { onEvidence() }
                    else -> ordinary()
                }
            }
        }
    }

    private class Harness(private val test: TestScope, val routes: EvidenceRoutes) {
        var canMatch = true
        var available = true
        var denials = 0
        val store = HestiaReceiptInboxStore(
            test.backgroundScope,
            HestiaReceiptInboxApi(routes),
            currentAccess = access({ available }) { canMatch },
            onDenied = { denials++ },
        )
        val ui: HestiaReceiptInboxUi get() = requireNotNull(store.ui.value)
        val selection: HestiaReceiptInboxSelection get() = requireNotNull(ui.selection)

        fun openFirst(expectSelection: Boolean = true): HestiaReceiptInboxSelection {
            store.open()
            test.runCurrent()
            store.select(FirstId)
            test.runCurrent()
            return if (expectSelection) selection else HestiaReceiptInboxSelection(Source)
        }

        fun attach() {
            store.requestEvidence()
            store.attachEvidence()
            test.runCurrent()
        }
    }

    internal companion object {
        const val AttachPath = "/api/budget/receipts/attach-evidence"
        val Advertised = HestiaResponse(
            200, """{"auth_contract":2,"features":[],"receipt_device_transaction_search":true,"receipt_device_evidence":true}""",
        )
        val Target = HestiaReceiptEvidenceTarget(SecondId, 7, "Fixture gateway", "2030-04-03")
        val Source = HestiaReceiptInboxSummary(id = FirstId, status = HestiaReceiptInboxStatus.Imported, version = 3)

        fun target(extra: Map<String, JsonElement> = emptyMap()) = JsonObject(buildJsonObject {
            put("receipt_id", SecondId)
            put("version", 7)
            put("raw_shop_name", "Fixture gateway")
            put("receipt_date", "2030-04-03")
        } + extra)

        fun evidenceReply(
            receipt: JsonObject = receiptJson(),
            target: JsonElement? = target(),
            candidates: List<JsonObject> = emptyList(),
        ) = HestiaResponse(200, buildJsonObject {
            put("receipt", receipt)
            put("candidates", JsonArray(candidates))
            target?.let { put("evidence_target", it) }
        }.toString())

        fun targetReply(version: Int = 7, status: String = "confirmed", linked: Boolean = true) = HestiaResponse(
            200,
            buildJsonObject {
                put("receipt", receiptJson(id = SecondId, status = status, version = version, extra = mapOf(
                    "linked" to JsonPrimitive(linked),
                    "total_amount" to JsonPrimitive("21.00"),
                    "raw_shop_name" to JsonPrimitive("Fixture gateway"),
                )))
            }.toString(),
        )

        fun listReply(vararg ids: String) = HestiaResponse(
            200, """{"receipts":[${ids.joinToString(",") { receiptJson(id = it).toString() }}],"next_cursor":null}""",
        )

        fun attachedReceipt(
            id: String = FirstId,
            status: String = "confirmed",
            version: Int = 4,
            evidenceFor: String? = SecondId,
        ) = receiptJson(id = id, status = status, version = version, extra = mapOf(
            "evidence_for_receipt_id" to (evidenceFor?.let(::JsonPrimitive) ?: JsonNull),
        ))

        fun attachedJson(id: String = FirstId, status: String = "confirmed", version: Int = 4, evidenceFor: String? = SecondId) =
            """{"ok":true,"receipt":${attachedReceipt(id, status, version, evidenceFor)}}"""

        fun attached() = HestiaResponse(200, attachedJson())
    }
}
