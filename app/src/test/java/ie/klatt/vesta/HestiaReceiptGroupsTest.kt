package ie.klatt.vesta

import ie.klatt.vesta.ReceiptGroupFixtures.EvidenceId
import ie.klatt.vesta.ReceiptGroupFixtures.GroupId
import ie.klatt.vesta.ReceiptGroupFixtures.Members
import ie.klatt.vesta.ReceiptGroupFixtures.Reference
import ie.klatt.vesta.ReceiptGroupFixtures.Routes
import ie.klatt.vesta.ReceiptGroupFixtures.detail
import ie.klatt.vesta.ReceiptGroupFixtures.groupRef
import ie.klatt.vesta.ReceiptGroupFixtures.grouped
import ie.klatt.vesta.ReceiptGroupFixtures.member
import ie.klatt.vesta.ReceiptGroupFixtures.page
import ie.klatt.vesta.ReceiptReviewFixtures.DeviceBearer
import ie.klatt.vesta.ReceiptReviewFixtures.FeaturesPath
import ie.klatt.vesta.ReceiptReviewFixtures.FirstId
import ie.klatt.vesta.ReceiptReviewFixtures.ListPath
import ie.klatt.vesta.ReceiptReviewFixtures.SecondId
import ie.klatt.vesta.ReceiptReviewFixtures.json
import ie.klatt.vesta.ReceiptReviewFixtures.receiptJson
import ie.klatt.vesta.ReceiptReviewFixtures.scope
import java.math.BigDecimal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaReceiptGroupsTest {
    @Test
    fun onlyTheProbeAndTheGroupReadSendTheGroupContract() = runTest {
        val harness = Harness(this)
        harness.openReceipt()
        harness.openGroup()
        harness.store.groups?.closeGroup()
        harness.openList()

        val sent = harness.routes.groupRequests
        assertEquals(listOf(FeaturesPath, HestiaReceiptGroupDetailPath, ListPath), sent.map { it.path })
        val (probe, read, list) = sent
        assertNull(probe.bearerToken)
        assertEquals(listOf("GET", DeviceBearer, mapOf("group_id" to GroupId)), listOf(read.method, read.bearerToken, read.query))
        assertEquals(listOf("POST", DeviceBearer), listOf(list.method, list.bearerToken))
        assertEquals(json("""{"status":"confirmed","linked":true}"""), json(requireNotNull(list.body)))
        assertEquals(listOf("0.81.0", "0.81.0", "0.65.0"), sent.map { it.contractVersion })
        assertEquals("0.65.0", harness.routes.requests.first { it.path == ListPath }.contractVersion)
    }

    @Test
    fun withoutTheCapabilityNothingIsOfferedOrRead() = runTest {
        val absent = listOf(
            HestiaResponse(200, "{}"),
            HestiaResponse(200, """{"receipt_device_group_detail":false}"""),
            HestiaResponse(200, """{"receipt_device_group_detail":"true"}"""),
            HestiaResponse(404),
        )
        for (features in absent) {
            val harness = Harness(this, Routes(features = features))
            harness.openReceipt()
            assertNotNull(harness.summary().group)
            assertNull(harness.ui?.groups)
            harness.openGroup()
            harness.openList()
            harness.store.groups?.run { refreshList(); loadMore(); selectListed(FirstId); closeListed(); closeList() }
            runCurrent()
            assertEquals(listOf(FeaturesPath), harness.routes.groupRequests.map { it.path })
        }
        assertTrue(HestiaReceiptGroupsApi(HestiaReceiptInboxApi(Routes())).offered(scope()) { true })
    }

    @Test
    fun aReceiptNamesOnlyAGroupThatCanBeOpened() {
        assertEquals(Reference, groupRef().receiptGroupReference())
        val bad = listOf(groupRef(members = 0), groupRef(version = 0), groupRef(id = "not-a-group"), json("{}"), json("[]"), null)
        bad.forEach { assertNull(it.receiptGroupReference()) }
        val quoted = """{"group_id":"$GroupId","group_version":"3","member_count":2}"""
        assertNull(json(quoted).receiptGroupReference())
    }

    @Test
    fun theGroupShowsItsReceiptsEvidenceTotalAndPayment() = runTest {
        val members = listOf(member(FirstId, amount = "20.50"), member(SecondId, shop = " ", amount = "4.25", kind = "refund"))
        val group = load(detail(members, evidence = member(EvidenceId, shop = "Fixture gateway")))

        assertEquals(listOf("Fixture shop", null), group.members.map { it.shopName })
        assertEquals(listOf(BigDecimal("20.50"), BigDecimal("-4.25")), group.members.map { it.amount })
        assertEquals("2030-04-04", group.members.first().date)
        assertEquals("Fixture gateway", group.evidence?.shopName)
        assertEquals(BigDecimal("16.25") to "PLN", group.total)
        assertEquals(HestiaReceiptGroupPayment("Fixture bank •••• 1234", "2030-04-06", "-20.50", "PLN"), group.payment)
    }

    @Test
    fun theTotalNeedsEveryAmountInOneCurrency() = runTest {
        val others = listOf(
            member(SecondId, currency = "EUR"), member(SecondId, kind = "future"), member(SecondId, amount = "-1"),
            member(SecondId, currency = "zł"),
        )
        for (other in others) assertNull(load(detail(listOf(member(FirstId), other))).total)
        assertNull(load(detail(listOf(member(SecondId, currency = "zł"), member(FirstId)))).total)
    }

    @Test
    fun aMissingOrUnreadablePaymentKeepsTheReceipts() = runTest {
        for (payment in listOf(null, "null", "[]", "{}", """{"account_label":7}""")) {
            val group = load(detail(payment = payment))
            assertNull(group.payment)
            assertEquals(2, group.members.size)
            assertNotNull(group.total)
        }
        val sparse = load(detail(payment = """{"account_label":"Fixture bank","booking_date":null,"amount":null,"currency":null}"""))
        assertEquals(HestiaReceiptGroupPayment("Fixture bank"), sparse.payment)
    }

    @Test
    fun aGroupWithHiddenReceiptsShowsNoTotalOrPayment() = runTest {
        val group = load(detail(listOf(member(FirstId))))
        assertTrue(group.partial)
        assertNull(group.total)
        assertNull(group.payment)
        assertEquals(listOf(FirstId), group.members.map { it.id })
    }

    @Test
    fun anEmptyOrChangedGroupIsNotShown() = runTest {
        assertEquals(HestiaReceiptGroupRead.Empty, read(detail(emptyList(), group = groupRef(0))))
        val changed = listOf(
            detail(group = groupRef(version = 4)),
            detail(group = groupRef(id = GroupId.replace('a', 'b'))),
            detail(group = groupRef(1)),
            detail(group = "null"),
            detail(Members + member(EvidenceId)),
            detail(listOf(member(FirstId), member(FirstId))),
            detail(listOf(member(FirstId), "{}")),
            detail(listOf(member(SecondId))),
            detail(evidence = member(SecondId)),
        )
        changed.forEach { assertEquals(it.body, HestiaReceiptGroupRead.Changed, read(it)) }
        // The receipt may be the group's payment evidence rather than one of its receipts.
        assertTrue(read(detail(evidence = member(EvidenceId)), receiptId = EvidenceId) is HestiaReceiptGroupRead.Loaded)
    }

    @Test
    fun aReceiptOpensItsGroupAndDoneReturnsToIt() = runTest {
        val harness = Harness(this)
        harness.openReceipt()
        val receipt = harness.summary()
        harness.routes.gate = CompletableDeferred()
        harness.openGroup()
        assertEquals(HestiaReceiptGroupSheet(receipt), harness.sheet)
        harness.release()
        assertEquals(2, harness.sheet?.group?.members?.size)
        assertNotNull(harness.sheet?.group?.payment)

        harness.store.groups?.closeGroup()
        assertNull(harness.sheet)
        assertEquals(receipt, harness.summary())
        harness.openGroup()
        harness.store.backToInbox()
        assertNull(harness.sheet)
        assertNotNull(harness.ui?.groups)
    }

    @Test
    fun aClosedGroupIgnoresItsLateReply() = runTest {
        val harness = Harness(this)
        harness.openReceipt()
        harness.routes.gate = CompletableDeferred()
        harness.openGroup()
        harness.store.groups?.closeGroup()
        harness.release()
        assertNull(harness.sheet)
    }

    @Test
    fun withoutBudgetAccessThePaymentIsDropped() = runTest {
        val harness = Harness(this)
        harness.openReceipt()
        harness.routes.gate = CompletableDeferred()
        harness.openGroup()
        harness.budget = false
        harness.release()
        assertNotNull(harness.sheet?.group)
        assertNull(harness.sheet?.group?.payment)
    }

    @Test
    fun aFailedGroupSaysWhyAndKeepsTheReceipt() = runTest {
        val failures = listOf(
            HestiaResponse(403) to HestiaReceiptGroupFailure.NoAccess,
            HestiaResponse(404) to HestiaReceiptGroupFailure.Empty,
            detail(emptyList(), group = groupRef(0)) to HestiaReceiptGroupFailure.Empty,
            detail(group = groupRef(version = 9)) to HestiaReceiptGroupFailure.Changed,
            HestiaResponse(429) to HestiaReceiptGroupFailure.RateLimited,
            HestiaResponse(503) to HestiaReceiptGroupFailure.Unavailable,
            HestiaResponse(400) to HestiaReceiptGroupFailure.Unavailable,
            HestiaResponse(200, "{}") to HestiaReceiptGroupFailure.Unavailable,
        )
        val harness = Harness(this)
        harness.openReceipt()
        for ((reply, failure) in failures) {
            harness.routes.detail = reply
            harness.openGroup()
            assertEquals(failure, harness.sheet?.failure)
            assertNull(harness.sheet?.group)
        }
        assertEquals(0, harness.denials)
        assertNotNull(harness.ui?.selection?.detail)
        val retryable = HestiaReceiptGroupFailure.entries.filter { it.retryable }
        assertEquals(listOf(HestiaReceiptGroupFailure.RateLimited, HestiaReceiptGroupFailure.Unavailable), retryable)
        assertEquals(HestiaReceiptGroupFailure.Empty, HestiaReceiptGroupFailure.of(HestiaReceiptInboxFailureKind.ReceiptGone))

        harness.routes.detail = detail()
        harness.openGroup()
        assertNull(harness.sheet?.failure)
        assertNotNull(harness.sheet?.group)
    }

    @Test
    fun a401ClosesTheReview() = runTest {
        val harness = Harness(this)
        harness.openReceipt()
        harness.routes.detail = HestiaResponse(401)
        harness.openGroup()
        assertNull(harness.ui)
        assertEquals(1, harness.denials)

        val listing = Harness(this, Routes().apply { pages = mutableListOf(HestiaResponse(401)) })
        listing.openReceipt()
        listing.openList()
        assertNull(listing.ui)
        assertEquals(1, listing.denials)
    }

    @Test
    fun aSessionOrBudgetSwitchDropsTheLateReply() = runTest {
        val switches = listOf<(Harness) -> Unit>(
            { it.available = false }, { it.generation++ }, { it.available = false; it.store.bind() },
            { it.store.close() },
        )
        for (reply in listOf(detail(), HestiaResponse(403), HestiaResponse(503), HestiaResponse(401))) for (switch in switches) {
            val harness = Harness(this)
            harness.openReceipt()
            harness.routes.detail = reply
            harness.routes.gate = CompletableDeferred()
            harness.openGroup()
            switch(harness)
            harness.release()
            assertNull(harness.sheet?.group)
            assertNull(harness.sheet?.failure)
            assertEquals(0, harness.denials)
            val sent = harness.routes.requests.size
            harness.openList()
            assertEquals(sent, harness.routes.requests.size)
        }
    }

    @Test
    fun aSwitchDropsALateList() = runTest {
        val harness = Harness(this)
        harness.openReceipt()
        harness.routes.gate = CompletableDeferred()
        harness.openList()
        harness.generation++
        harness.release()
        assertEquals(emptyList<HestiaReceiptInboxSummary>(), harness.list?.receipts)
        harness.store.bind()
        assertNull(harness.ui)
    }

    @Test
    fun theListPagesThroughSavedGroupedReceipts() = runTest {
        val harness = Harness(this)
        harness.routes.pages = mutableListOf(
            page(
                JsonObject(grouped() + ("linked_transaction" to json(ReceiptGroupFixtures.Payment))),
                receiptJson(SecondId, status = "confirmed"), grouped(EvidenceId, status = "needs_review"), next = "more",
            ),
            HestiaResponse(503),
            page(grouped(), grouped(SecondId), receiptJson("bad"), next = "more"),
        )
        harness.openReceipt()
        harness.openList()
        assertEquals(listOf(FirstId), harness.list?.receipts?.map { it.id })
        assertEquals(listOf(false), harness.list?.receipts?.map { it.hasBankLink })
        harness.store.groups?.openList()

        harness.store.groups?.loadMore()
        harness.store.groups?.loadMore()
        runCurrent()
        assertEquals(HestiaReceiptGroupListStatus.PageFailed, harness.list?.status)
        harness.store.groups?.loadMore()
        runCurrent()
        assertEquals(listOf(FirstId, SecondId), harness.list?.receipts?.map { it.id })
        // Hestia repeated the cursor, so the list ends there.
        assertNull(harness.list?.nextCursor)
        harness.store.groups?.loadMore()
        runCurrent()
        val bodies = harness.routes.groupRequests.filter { it.path == ListPath }.map { it.body.orEmpty() }
        assertEquals(listOf(false, true, true), bodies.map { "\"cursor\":\"more\"" in it })
    }

    @Test
    fun aListedReceiptOpensItsGroupAndReturnsToTheList() = runTest {
        val harness = Harness(this)
        harness.routes.pages.add(page(grouped()))
        harness.openReceipt()
        harness.openList()
        val groups = requireNotNull(harness.store.groups)
        groups.selectListed("missing")
        assertNull(harness.list?.selected)
        groups.selectListed(SecondId)
        val selected = requireNotNull(harness.list?.selected)
        assertEquals(SecondId, selected.id)
        assertEquals(Reference, selected.group)
        groups.openGroup(selected)
        runCurrent()
        assertNotNull(harness.sheet?.group)
        groups.closeGroup()
        assertEquals(selected, harness.list?.selected)
        groups.closeListed()
        assertNull(harness.list?.selected)
        groups.refreshList()
        groups.selectListed(FirstId)
        assertNull(harness.list?.selected)
        runCurrent()
        assertEquals(listOf(FirstId), harness.list?.receipts?.map { it.id })
        groups.closeList()
        assertNull(harness.list)
        assertNotNull(harness.ui?.groups)
    }

    @Test
    fun aRefusalOverTheListClearsIt() = runTest {
        val harness = Harness(this)
        harness.routes.pages.add(HestiaResponse(403))
        harness.openReceipt()
        harness.openList()
        val groups = requireNotNull(harness.store.groups)
        groups.selectListed(FirstId)
        harness.routes.detail = HestiaResponse(403)
        groups.openGroup(requireNotNull(harness.list?.selected))
        runCurrent()
        val denied = denied(HestiaReceiptGroupFailure.NoAccess)
        assertEquals(HestiaReceiptGroupsUi(list = denied), harness.ui?.groups)
        groups.refreshList()
        runCurrent()
        assertEquals(denied, harness.list)
        assertEquals(0, harness.denials)
        harness.routes.pages.add(HestiaResponse(503))
        groups.refreshList()
        runCurrent()
        assertEquals(denied(HestiaReceiptGroupFailure.Unavailable), harness.list)
    }

    @Test
    fun aReplyThatArrivesAfterTheListWasDeniedIsDropped() = runTest {
        val harness = Harness(this)
        harness.routes.pages = mutableListOf(page(grouped(), next = "more"), HestiaResponse(403))
        harness.openReceipt()
        harness.openList()
        val groups = requireNotNull(harness.store.groups)
        groups.selectListed(FirstId)
        val gate = CompletableDeferred<Unit>()
        harness.routes.gate = gate
        groups.openGroup(requireNotNull(harness.list?.selected))
        runCurrent()
        // The next page is refused while the group is still being read.
        harness.routes.gate = null
        groups.loadMore()
        runCurrent()
        val refused = HestiaReceiptGroupsUi(list = denied(HestiaReceiptGroupFailure.NoAccess))
        assertEquals(refused, harness.ui?.groups)
        gate.complete(Unit)
        runCurrent()
        assertEquals(refused, harness.ui?.groups)
    }

    @Test
    fun refusalsKeepTheirReasonThroughTheProductionTransport() = runBlocking {
        val disabled = HestiaResponse(404, """{"ok":false,"error":"budget_receipts_disabled"}""")
        val missing = HestiaResponse(404, """{"ok":false,"error":"budget_receipt_not_found"}""")
        val cases = listOf(
            disabled to HestiaReceiptGroupFailure.Disabled,
            missing to HestiaReceiptGroupFailure.Empty,
            HestiaResponse(404) to HestiaReceiptGroupFailure.Empty,
            HestiaResponse(403, """{"ok":false,"error":"budget_forbidden"}""") to HestiaReceiptGroupFailure.NoAccess,
        )
        for ((reply, failure) in cases) {
            val routes = Routes().apply { detail = reply; pages = mutableListOf(reply) }
            val api = HestiaReceiptGroupsApi(HestiaReceiptInboxApi(ReceiptGroupFixtures.overHttp(routes)))
            assertEquals(failure, failureOf { api.read(scope(), Reference, FirstId) { true } })
            assertEquals(failure, failureOf { api.list(scope(), null) { true } })
        }
        assertEquals(listOf("0.81.0", "0.65.0"), Routes().run {
            val api = HestiaReceiptGroupsApi(HestiaReceiptInboxApi(ReceiptGroupFixtures.overHttp(this)))
            api.read(scope(), Reference, FirstId) { true }
            api.list(scope(), null) { true }
            requests.map { it.contractVersion }
        })
    }

    @Test
    fun anExpiredCursorIsToldApartThroughTheProductionTransport() = runBlocking {
        val routes = Routes().apply { pages = mutableListOf(ExpiredCursor, ExpiredCursor) }
        val api = HestiaReceiptGroupsApi(HestiaReceiptInboxApi(ReceiptGroupFixtures.overHttp(routes)))
        val kinds = listOf("more", null).map { cursor ->
            (runCatching { api.list(scope(), cursor) { true } }.exceptionOrNull() as HestiaReceiptInboxFailure).kind
        }
        assertEquals(listOf(HestiaReceiptInboxFailureKind.CursorExpired, HestiaReceiptInboxFailureKind.InvalidResponse), kinds)
    }

    @Test
    fun anExpiredCursorRestartsFromTheFirstPage() = runTest {
        val harness = Harness(this)
        harness.routes.pages = mutableListOf(page(grouped(), next = "old"), ExpiredCursor, page(grouped(SecondId), next = "new"))
        harness.openReceipt()
        harness.openList()
        harness.store.groups?.loadMore()
        runCurrent()
        assertEquals(listOf(SecondId), harness.list?.receipts?.map { it.id })
        assertEquals(HestiaReceiptGroupListStatus.Loaded, harness.list?.status)
        assertEquals("new", harness.list?.nextCursor)
        val bodies = harness.routes.groupRequests.filter { it.path == ListPath }.map { it.body.orEmpty() }
        assertEquals(listOf(false, true, false), bodies.map { "cursor" in it })
    }

    @Test
    fun aFailedCursorRestartKeepsTheReceiptsAndRetriesFromTheFirstPage() = runTest {
        val harness = Harness(this)
        harness.routes.pages = mutableListOf(
            page(grouped(), next = "old"),
            ExpiredCursor,
            HestiaResponse(503),
            page(grouped(SecondId), next = "new"),
            page(grouped(EvidenceId)),
        )
        harness.openReceipt()
        harness.openList()
        val groups = requireNotNull(harness.store.groups)
        groups.loadMore()
        runCurrent()
        assertEquals(HestiaReceiptGroupListStatus.Unavailable, harness.list?.status)
        assertEquals(listOf(FirstId), harness.list?.receipts?.map { it.id })
        assertNull(harness.list?.nextCursor)
        groups.loadMore()
        runCurrent()
        assertEquals(listOf(null, "old", null), harness.routes.listCursors())

        groups.refreshList()
        runCurrent()
        assertEquals(HestiaReceiptGroupListStatus.Loaded, harness.list?.status)
        assertEquals(listOf(SecondId), harness.list?.receipts?.map { it.id })
        groups.loadMore()
        runCurrent()
        assertEquals(listOf(SecondId, EvidenceId), harness.list?.receipts?.map { it.id })
        assertNull(harness.list?.nextCursor)
        assertEquals(listOf(null, "old", null, null, "new"), harness.routes.listCursors())
    }

    @Test
    fun aLatePageCannotRestoreTheCursorAfterARefresh() = runTest {
        val routes = Routes().apply {
            pages = mutableListOf(
                page(grouped(), next = "old"),
                page(grouped(EvidenceId), next = "old"),
                page(grouped(SecondId), next = "new"),
            )
        }
        val transport = HestiaTransport { request -> withContext(NonCancellable) { routes.execute(request) } }
        val harness = Harness(this, routes, transport)
        harness.openReceipt()
        harness.openList()
        val groups = requireNotNull(harness.store.groups)
        val gate = CompletableDeferred<Unit>()
        routes.gate = gate
        groups.loadMore()
        runCurrent()
        routes.gate = null
        groups.refreshList()
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(listOf(SecondId), harness.list?.receipts?.map { it.id })
        assertEquals("new", harness.list?.nextCursor)
        assertEquals(listOf(null, "old", null), routes.listCursors())
    }

    @Test
    fun disabledReceiptsSaySoWithoutClosingTheReview() = runTest {
        val disabled = HestiaResponse(404, """{"ok":false,"error":"budget_receipts_disabled"}""")
        val harness = Harness(this)
        harness.routes.pages.add(disabled)
        harness.openReceipt()
        harness.routes.detail = disabled
        harness.openGroup()
        assertEquals(HestiaReceiptGroupFailure.Disabled, harness.sheet?.failure)
        harness.store.groups?.closeGroup()

        val expected = denied(HestiaReceiptGroupFailure.Disabled)
        harness.openList()
        harness.store.groups?.selectListed(FirstId)
        harness.store.groups?.openGroup(requireNotNull(harness.list?.selected))
        runCurrent()
        assertEquals(HestiaReceiptGroupsUi(list = expected), harness.ui?.groups)
        harness.store.groups?.refreshList()
        runCurrent()
        assertEquals(expected, harness.list)
        assertEquals(0, harness.denials)
    }

    private fun denied(reason: HestiaReceiptGroupFailure) =
        HestiaReceiptGroupList(status = HestiaReceiptGroupListStatus.Unavailable, failure = reason)

    private suspend fun failureOf(read: suspend () -> Unit): HestiaReceiptGroupFailure? = try {
        read()
        null
    } catch (failure: HestiaReceiptInboxFailure) {
        HestiaReceiptGroupFailure.of(failure.kind)
    }

    private suspend fun read(reply: HestiaResponse, receiptId: String = FirstId): HestiaReceiptGroupRead {
        val api = HestiaReceiptGroupsApi(HestiaReceiptInboxApi(Routes().apply { detail = reply }))
        return api.read(scope(), Reference, receiptId) { true }
    }

    private suspend fun load(reply: HestiaResponse) = (read(reply) as HestiaReceiptGroupRead.Loaded).group

    private val ExpiredCursor = HestiaResponse(400, """{"ok":false,"error":"budget_receipt_invalid_request"}""")

    private fun Routes.listCursors() = groupRequests.filter { it.path == ListPath }.map {
        json(requireNotNull(it.body)).jsonObject["cursor"]?.jsonPrimitive?.content
    }

    private class Harness(
        private val test: TestScope,
        val routes: Routes = Routes(),
        transport: HestiaTransport = routes,
    ) {
        var denials = 0
        var available = true
        var generation = 1L
        var budget = true
        private val inbox = HestiaReceiptInboxApi(transport)
        val store = HestiaReceiptInboxStore(
            test.backgroundScope,
            inbox,
            currentAccess = ReceiptGroupFixtures.access({ available }, { generation }) { budget },
            onDenied = { denials++ },
            groupsApi = HestiaReceiptGroupsApi(inbox),
        )
        val ui get() = store.ui.value
        val sheet get() = ui?.groups?.sheet
        val list get() = ui?.groups?.list

        fun summary() = requireNotNull(ui?.selection?.detail).summary

        fun openReceipt() {
            store.open()
            test.runCurrent()
            store.select(FirstId)
            test.runCurrent()
        }

        fun openGroup() {
            ui?.selection?.detail?.let { store.groups?.openGroup(it.summary) }
            test.runCurrent()
        }

        fun openList() {
            store.groups?.openList()
            test.runCurrent()
        }

        fun release() {
            routes.gate?.complete(Unit)
            test.runCurrent()
        }
    }
}
