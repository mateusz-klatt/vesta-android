package ie.klatt.vesta

import ie.klatt.vesta.HestiaReceiptEvidenceTest.Companion.evidenceReply
import ie.klatt.vesta.HestiaReceiptEvidenceTest.Companion.listReply
import ie.klatt.vesta.HestiaReceiptEvidenceTest.EvidenceRoutes
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.ReviewPermissions
import ie.klatt.vesta.ReceiptReviewFixtures.SecondId
import ie.klatt.vesta.ReceiptReviewFixtures.Session
import ie.klatt.vesta.ReceiptReviewFixtures.access
import ie.klatt.vesta.ReceiptReviewFixtures.exchange
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaReceiptEvidenceCooldownTest {
    private var nanos = 1_000_000_000L
    private val cooldown = HestiaReceiptEvidenceDetailCooldown(monotonicNanos = { nanos }, wallClock = { WallClock })

    private fun advance(seconds: Double) {
        nanos += (seconds * 1_000_000_000L).toLong()
    }

    @Test
    fun beforeTheDeadlineNothingIsSentAndTheFirstReadAfterItAsks082Again() = runTest {
        val routes = EvidenceRoutes(evidence = { Limited })
        val harness = Harness(this, routes)
        assertEquals(RateLimitedUi, harness.openFirst().failure)
        // A 429 on 0.114.0 does not fall back to 0.82.0/0.74.0, and it arms the cooldown.
        assertEquals(listOf("0.114.0"), routes.details().map { it.contractVersion })
        assertEquals(30.0, requireNotNull(cooldown.remainingSeconds(evidenceScope(1).cooldownKey)), 0.001)

        routes.evidence = { evidenceReply() }
        harness.store.select(FirstId)
        runCurrent()
        assertEquals(RateLimitedUi, harness.selection.failure)
        advance(29.9)
        harness.store.select(FirstId)
        runCurrent()
        assertEquals(RateLimitedUi, harness.selection.failure)
        // Neither the evidence contract nor an older one was asked while the deadline held.
        assertEquals(listOf("0.114.0"), routes.details().map { it.contractVersion })

        advance(0.2)
        harness.store.select(FirstId)
        runCurrent()
        assertNull(harness.selection.failure)
        assertNotNull(harness.selection.offeredEvidence)
        assertEquals(listOf("0.114.0", "0.114.0", "0.60.0"), routes.details().map { it.contractVersion })
    }

    @Test
    fun a429OnThe074RetryAfterUnsupported114And082ArmsTheCooldownAndStopsThere() = runTest {
        val replies = ArrayDeque(listOf(ReceiptReviewFixtures.Unsupported, ReceiptReviewFixtures.Unsupported, Limited))
        val routes = EvidenceRoutes(evidence = { replies.removeFirst() })
        val harness = Harness(this, routes)
        assertEquals(RateLimitedUi, harness.openFirst().failure)
        assertEquals(listOf("0.114.0", "0.82.0", "0.74.0"), routes.details().map { it.contractVersion })
        assertEquals(30.0, requireNotNull(cooldown.remainingSeconds(evidenceScope(1).cooldownKey)), 0.001)

        routes.evidence = { evidenceReply() }
        harness.store.select(FirstId)
        runCurrent()
        assertEquals(RateLimitedUi, harness.selection.failure)
        assertEquals(listOf("0.114.0", "0.82.0", "0.74.0"), routes.details().map { it.contractVersion })
    }

    @Test
    fun a429ThatArrivesAfterLeavingTheReceiptStillArmsTheGate() = runTest {
        val leaves = listOf<(Harness) -> Unit>(
            { it.store.backToInbox() },
            { it.store.close() },
            { it.store.select(SecondId) },
        )
        for (leave in leaves) {
            cooldown.clear()
            // Both receipts are listed, so selecting the other one cancels the first read too.
            val routes = EvidenceRoutes(evidence = { Limited }, listed = mutableListOf(listReply(FirstId, SecondId)))
            var held: CompletableDeferred<Unit>? = CompletableDeferred()
            val holding = HestiaTransport { request ->
                if (request.contractVersion == "0.114.0" && request.query["receipt_id"] == FirstId) held?.await()
                routes.execute(request)
            }
            val harness = Harness(this, routes, holding)
            harness.store.open()
            runCurrent()
            harness.store.select(FirstId)
            runCurrent()
            leave(harness)
            runCurrent()
            requireNotNull(held).complete(Unit)
            held = null
            runCurrent()
            assertEquals(30.0, requireNotNull(cooldown.remainingSeconds(evidenceScope(1).cooldownKey)), 0.001)

            routes.evidence = { evidenceReply() }
            val before = routes.details().count { it.contractVersion == "0.114.0" && it.query["receipt_id"] == FirstId }
            assertEquals(1, before)
            assertTrue(routes.details().none { it.contractVersion == "0.82.0" || it.contractVersion == "0.74.0" })
            assertEquals(RateLimitedUi, harness.openFirst().failure)
            assertEquals(before, routes.details().count { it.contractVersion == "0.114.0" && it.query["receipt_id"] == FirstId })
        }
    }

    @Test
    fun aRefreshAfterEvidenceAndItsReloadSendNothingWhileTheGateHolds() = runTest {
        val routes = EvidenceRoutes(attach = mutableListOf(HestiaResponse(409, """{"error":"budget_receipt_conflict"}""")))
        val harness = Harness(this, routes)
        assertNotNull(harness.openFirst().offeredEvidence)
        cooldown.record("30", evidenceScope(1).cooldownKey)
        val sent = routes.details().size

        harness.store.requestEvidence()
        harness.store.attachEvidence()
        runCurrent()
        assertEquals(1, routes.attaches().size)
        val issue = requireNotNull(harness.selection.issue)
        assertEquals(R.string.hestia_receipt_rate_limited, issue.message)
        assertTrue(issue.reopens)
        assertEquals(sent, routes.details().size)

        harness.store.reload()
        runCurrent()
        assertEquals(R.string.hestia_receipt_rate_limited, harness.selection.issue?.message)
        assertEquals(sent, routes.details().size)

        advance(30.0)
        harness.store.reload()
        runCurrent()
        assertEquals("0.114.0", routes.details()[sent].contractVersion)
        assertNull(harness.selection.issue)
    }

    @Test
    fun aRecheckAfterAPickedTransactionSendsNothingWhileTheGateHolds() = runTest {
        val routes = EvidenceRoutes(
            evidence = { evidenceReply(target = null) },
            search = mutableListOf(ReceiptTransactionFixtures.page(listOf(ReceiptTransactionFixtures.row(1)), null)),
            confirm = mutableListOf(HestiaResponse(404, """{"error":"budget_receipt_not_found"}""")),
        )
        val harness = Harness(this, routes)
        assertNotNull(harness.openFirst().detail)
        cooldown.record("30", evidenceScope(1).cooldownKey)
        val sent = routes.details().size

        harness.store.openPicker()
        harness.store.searchTransactions(HestiaReceiptTransactionQuery("fixture"))
        advanceTimeBy(1_000)
        runCurrent()
        val picker = requireNotNull(requireNotNull(harness.store.ui.value).picker)
        harness.store.pickTransaction((picker.results as HestiaReceiptPickerResults.Loaded).transactions.first())
        runCurrent()
        assertEquals(1, routes.requests.count { it.path == ReceiptReviewFixtures.ConfirmPath })
        // The re-check is refused by the gate, so the receipt keeps Try again and nothing reaches 0.82.0.
        assertEquals(R.string.hestia_receipt_rate_limited, harness.selection.issue?.message)
        assertEquals(sent, routes.details().size)
    }

    @Test
    fun theCooldownSurvivesReopeningReceipts() = runTest {
        val routes = EvidenceRoutes(evidence = { Limited })
        val harness = Harness(this, routes)
        harness.openFirst()
        routes.evidence = { evidenceReply() }

        harness.store.close()
        assertEquals(RateLimitedUi, harness.openFirst().failure)
        // A new Receipts screen over the same pairing shares its cooldown too.
        val another = Harness(this, routes)
        assertEquals(RateLimitedUi, another.openFirst().failure)
        assertEquals(listOf("0.114.0"), routes.details().map { it.contractVersion })
    }

    @Test
    fun aNewLoginDoesNotInheritTheDeadline() = runTest {
        val routes = EvidenceRoutes(evidence = { Limited })
        val harness = Harness(this, routes)
        harness.openFirst()
        routes.evidence = { evidenceReply() }

        harness.sessionId = 2
        harness.store.close()
        assertNull(harness.openFirst().failure)
        assertNotNull(harness.selection.offeredEvidence)
        assertEquals(listOf("0.114.0", "0.114.0", "0.60.0"), routes.details().map { it.contractVersion })
    }

    @Test
    fun aLate429FromASupersededLoginLandsUnderItsOwnKey() = runTest {
        val superseded = evidenceScope(sessionId = 1)
        val current = evidenceScope(sessionId = 2)
        var stillCurrent = true
        val versions = mutableListOf<String?>()
        val api = HestiaReceiptInboxApi { request ->
            versions.add(request.contractVersion)
            // The login is replaced while its read is in flight.
            stillCurrent = false
            HestiaResponse(429, LimitedBody, retryAfter = "45")
        }
        try {
            api.evidenceDetail(superseded, FirstId, cooldown) { stillCurrent }
            fail("A stale read must not complete")
        } catch (_: CancellationException) {
        }
        // The stale 429 is the 0.114.0 read, recorded under NonCancellable, and it does not fall back.
        assertEquals(listOf("0.114.0"), versions)
        assertEquals(45.0, requireNotNull(cooldown.remainingSeconds(superseded.cooldownKey)), 0.001)
        assertNull(cooldown.remainingSeconds(current.cooldownKey))

        // Nor does it move a deadline the current login already has.
        cooldown.record("10", current.cooldownKey)
        stillCurrent = true
        try {
            api.evidenceDetail(superseded, FirstId, cooldown) { stillCurrent }
        } catch (_: CancellationException) {
        }
        assertEquals(listOf("0.114.0", "0.114.0"), versions)
        assertEquals(10.0, requireNotNull(cooldown.remainingSeconds(current.cooldownKey)), 0.001)
    }

    @Test
    fun retryAfterDefaultsTo60SecondsAndIsCappedAt120() {
        val keys = (1L..4L).map { evidenceScope(it).cooldownKey }
        cooldown.record(null, keys[0])
        cooldown.record("600", keys[1])
        cooldown.record("not a delay", keys[2])
        cooldown.record("Thu, 01 Jan 2032 00:00:30 GMT", keys[3])
        assertEquals(60.0, requireNotNull(cooldown.remainingSeconds(keys[0])), 0.001)
        assertEquals(120.0, requireNotNull(cooldown.remainingSeconds(keys[1])), 0.001)
        assertEquals(60.0, requireNotNull(cooldown.remainingSeconds(keys[2])), 0.001)
        assertEquals(30.0, requireNotNull(cooldown.remainingSeconds(keys[3])), 0.001)
        cooldown.record("0", keys[0])
        assertNull(cooldown.remainingSeconds(keys[0]))
    }

    @Test
    fun theMapStaysBoundedAndEvictsExpiredEntries() {
        val keys = (1L..10L).map { evidenceScope(it).cooldownKey }
        keys.forEachIndexed { index, key ->
            cooldown.record("${index + 1}", key)
            advance(0.001)
        }
        assertEquals(HestiaReceiptEvidenceDetailCooldown.MaximumEntries, cooldown.entries())
        // The oldest entries made way for the newest.
        assertNull(cooldown.remainingSeconds(keys[0]))
        assertNull(cooldown.remainingSeconds(keys[1]))
        assertNotNull(cooldown.remainingSeconds(keys[9]))

        advance(5.0)
        assertNull(cooldown.remainingSeconds(keys[4]))
        assertEquals(5, cooldown.entries())
        advance(10.0)
        assertNull(cooldown.remainingSeconds(keys[9]))
        assertEquals(0, cooldown.entries())

        cooldown.record(null, keys[0])
        cooldown.clear()
        assertEquals(0, cooldown.entries())
        assertTrue(cooldown.remainingSeconds(keys[0]) == null)
    }

    private fun evidenceScope(sessionId: Long) = HestiaReceiptInboxScope(
        requireNotNull(HestiaDeviceCredential.fromExchange(Session, exchange())),
        ReviewPermissions + "budget.receipts.match",
        sessionId,
    )

    private inner class Harness(private val test: TestScope, routes: EvidenceRoutes, transport: HestiaTransport = routes) {
        var sessionId = 1L
        private val paired = access { true }
        val store = HestiaReceiptInboxStore(
            test.backgroundScope,
            HestiaReceiptInboxApi(transport),
            currentAccess = {
                paired()?.let { HestiaPairedDeviceAccess(it.credential, it.authorization, it.generation, sessionId) }
            },
            onDenied = {},
            evidenceCooldown = { cooldown },
        )
        val selection: HestiaReceiptInboxSelection get() = requireNotNull(requireNotNull(store.ui.value).selection)

        fun openFirst(): HestiaReceiptInboxSelection {
            store.open()
            test.runCurrent()
            store.select(FirstId)
            test.runCurrent()
            return selection
        }
    }

    private companion object {
        val WallClock: Instant = Instant.parse("2032-01-01T00:00:00Z")
        const val LimitedBody = """{"error":"device_token_rate_limited"}"""
        val Limited = HestiaResponse(429, LimitedBody, retryAfter = "30")
        val RateLimitedUi = HestiaReceiptInboxContent.Failed(R.string.hestia_receipt_rate_limited)
    }
}
