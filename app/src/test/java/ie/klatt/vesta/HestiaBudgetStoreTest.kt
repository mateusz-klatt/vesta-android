package ie.klatt.vesta

import java.time.YearMonth
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaBudgetStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun budgetOwnerWithoutReceiptsCanPairAndReadOnlyBudget() = runTest {
        var budget = true
        val paths = mutableListOf<String>()
        val keys = object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32), "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }
        val root = folder.newFolder()
        val pairing = HestiaDevicePairingController(
            backgroundScope,
            HestiaDeviceCredentialStore(root, keys),
            FileHestiaDevicePairingAttemptStore(root),
            HestiaDeviceExchangeApi(HestiaTransport { request ->
                paths += request.path
                when (request.path) {
                    "/api/auth/features" -> HestiaResponse(200, Features)
                    "/api/me/capabilities" -> HestiaResponse(200, capabilities(budget))
                    "/api/auth/device-token" -> HestiaResponse(200, Exchange)
                    HestiaDeviceSelfRevokePath -> HestiaResponse(200, """{"ok":true}""")
                    else -> error("Unexpected route")
                }
            }),
            scheduleRevocations = {},
        )
        pairing.bind(Session)
        assertTrue(pairing.state.first { it.canPair }.ui?.budgetOnly == true)
        pairing.pair()
        pairing.state.first { it.canReadNativeBudget }
        val proof = requireNotNull(pairing.nativeBudgetAccess())
        assertEquals(HestiaDeviceScope.Device, proof.credential.scope)
        assertEquals(setOf("budget.view"), proof.credential.issuedPermissions)
        assertNull(pairing.receiptSubmissionAccess())
        assertNull(pairing.receiptInboxAccess())
        assertEquals(1, paths.count { it == "/api/auth/device-token" })

        budget = false
        pairing.refresh()
        pairing.state.first { !it.isChecking && it.ui?.status == HestiaDevicePairingStatus.Paired }
        assertNull(pairing.nativeBudgetAccess())
        assertFalse(pairing.state.value.canReadNativeBudget)
        pairing.unpair()
        pairing.state.first { it.ui == null }
        assertEquals(1, paths.count { it == HestiaDeviceSelfRevokePath })
    }

    @Test
    fun monthAndCurrencyFollowTheBoundAccountAndDenialClearsTheSnapshot() = runTest {
        var access: HestiaPairedDeviceAccess? = access(1)
        var status = 200
        var denials = 0
        val requests = mutableListOf<HestiaRequest>()
        val transactionApi = HestiaBudgetTransactionsApi(HestiaTransport { request ->
            requests += request
            val period = request.query.getValue("period")
            val currency = request.query["currency"] ?: "EUR"
            HestiaResponse(status, """
                {"period":"$period","transactions":[{"account_id":"fixture-account","entry_reference":"entry-1","amount":"25.125",
                 "currency":"$currency","credit_debit_indicator":"DBIT",
                 "effective":{"category_id":"fixture-category","kind":"expense"}}],
                 "filtered_total":1,"next_cursor":null}
            """.trimIndent())
        })
        val store = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi(HestiaTransport { request ->
                requests += request
                if (request.path == "/api/budget/analytics/categories") {
                    return@HestiaTransport HestiaResponse(status, """
                        {"categories":[{"id":"fixture-category","color_hue":210}]}
                    """.trimIndent())
                }
                val period = request.query["period"] ?: "2030-07"
                val currency = request.query["currency"] ?: "EUR"
                HestiaResponse(status, """
                    {"period":"$period","current_month":"2030-07","currency":"$currency",
                     "available_currencies":["EUR","PLN"],"summary":null,"pace":null,
                     "category_spend":[{"category_id":"fixture-category","net_spending":"25.125"}]}
                """.trimIndent())
            }),
            transactionApi,
            { access },
            { denials++ },
        )
        store.open()
        runCurrent()
        val month = (store.ui.value?.content as HestiaBudgetContent.Loaded).monthly
        assertEquals(YearMonth.of(2030, 7), month.period)
        assertEquals(210, month.categories.single().colorHue)
        assertEquals(1, store.transactions.ui.value?.transactions?.size)
        store.openCategory(month.categories.single())
        runCurrent()
        assertEquals("fixture-category", requests.last().query["category_id"])
        assertEquals(1, store.categoryTransactions.ui.value?.transactions?.size)
        store.categoryTransactions.close()
        assertEquals(1, store.transactions.ui.value?.transactions?.size)
        assertFalse(requireNotNull(store.ui.value).canGoNext)
        store.nextMonth()
        store.previousMonth()
        runCurrent()
        assertEquals(mapOf("period" to "2030-06", "currency" to "EUR"), requests.last { it.path == Monthly }.query)
        assertTrue(requireNotNull(store.ui.value).canGoNext)
        store.selectCurrency("PLN")
        runCurrent()
        assertEquals(mapOf("period" to "2030-06", "currency" to "PLN"), requests.last { it.path == Monthly }.query)
        assertTrue(requests.all { it.bearerToken == DeviceToken && it.origin == Origin })

        status = 403
        store.refresh()
        runCurrent()
        assertNull(store.ui.value)
        assertNull(store.transactions.ui.value)
        assertEquals(1, denials)
        assertFalse(store.hasCurrentScope())
        status = 200
        store.open()
        runCurrent()
        access = access(2)
        assertTrue(store.hasCurrentScope())
        store.bind()
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
        val rotated = requireNotNull(HestiaDeviceCredential.fromExchange(Session, json(Exchange.replace("test-slot", "rotated-slot"))))
        access = HestiaPairedDeviceAccess(rotated, access(2).authorization, generation = 2, sessionId = access(2).sessionId)
        assertFalse(store.hasCurrentScope())
        store.bind()
        assertNull(store.ui.value)
    }

    @Test
    fun categoryStaleCursorRefreshesTheAllTransactionsSnapshotBeforeReturning() = runTest {
        val access = access(1)
        var changed = false
        var conflicts = 0
        fun transaction(entry: String) = """
            {"account_id":"fixture-account","entry_reference":"$entry","amount":"25.00","currency":"PLN",
             "credit_debit_indicator":"DBIT","effective":{"category_id":"fixture-category","kind":"expense"}}
        """.trimIndent()
        val store = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi(HestiaTransport { request ->
                if (request.path.endsWith("/categories")) HestiaResponse(200, """{"categories":[]}""")
                else HestiaResponse(200, """
                    {"period":"2030-07","current_month":"2030-07","currency":"PLN",
                     "available_currencies":["PLN"],"summary":null,"pace":null,
                     "category_spend":[{"category_id":"fixture-category","net_spending":"25.00"}]}
                """.trimIndent())
            }),
            HestiaBudgetTransactionsApi(HestiaTransport { request ->
                val category = request.query["category_id"]
                if (request.query["cursor"] != null) {
                    conflicts++
                    changed = true
                    HestiaResponse(409, """{"ok":false,"error":"budget_analytics_stale_cursor"}""")
                } else {
                    val firstCategoryPage = category != null && !changed
                    val rows = if (firstCategoryPage) {
                        (1..50).joinToString(",") { transaction("initial-category-$it") }
                    } else {
                        transaction(if (changed) "current-entry" else "previous-entry")
                    }
                    val total = if (firstCategoryPage) 51 else 1
                    val next = if (firstCategoryPage) "\"fixture-category-cursor\"" else "null"
                    HestiaResponse(200, """
                        {"period":"2030-07","transactions":[$rows],"filtered_total":$total,"next_cursor":$next}
                    """.trimIndent())
                }
            }),
            { access },
            { error("A stale page does not revoke this device") },
        )
        store.open()
        runCurrent()
        val monthly = (store.ui.value?.content as HestiaBudgetContent.Loaded).monthly
        assertEquals("previous-entry", store.transactions.ui.value?.transactions?.single()?.entryReference)
        store.openCategory(monthly.categories.single())
        runCurrent()
        assertEquals(50, store.categoryTransactions.ui.value?.transactions?.size)
        store.categoryTransactions.loadMore()
        runCurrent()
        assertEquals(1, conflicts)
        assertEquals("current-entry", store.categoryTransactions.ui.value?.transactions?.single()?.entryReference)
        store.categoryTransactions.close()
        assertEquals("current-entry", store.transactions.ui.value?.transactions?.single()?.entryReference)
    }

    @Test
    fun analyticsFollowTheResolvedMonthAndCurrencyAndFailWithoutHidingTheBudget() = runTest {
        val access = access(1)
        var analyticsStatus = 200
        var denials = 0
        val requests = mutableListOf<HestiaRequest>()
        val store = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi(HestiaTransport { request ->
                requests += request
                val period = request.query["period"] ?: "2030-07"
                val currency = request.query["currency"] ?: "EUR"
                when (request.path) {
                    "/api/budget/analytics/categories" -> HestiaResponse(200, """
                        {"categories":[{"id":"fixture-category","name":"Fixture category","color_hue":30},
                                       {"id":"fixture-idle","name":"Fixture idle","archived":true}]}
                    """.trimIndent())
                    "/api/budget/analytics/overview" -> HestiaResponse(analyticsStatus, """
                        {"period":"$period","currencies":[{"currency":"$currency","net_spending":"25.00"}],
                         "categories":[{"category_id":"fixture-category","name":"Fixture category","archived":false,
                                        "currency":"$currency","expenses":"25.00","refunds":"0","net_spending":"25.00"}]}
                    """.trimIndent())
                    "/api/budget/analytics/monthly-budget/charts" -> HestiaResponse(analyticsStatus, """
                        {"budget":{"period":"$period","currency":"$currency"},"series":{"daily":[],"category_labels":[],"months":[
                          {"period":"$period","start_budget":"100.00","spent":"25.00"}]}}
                    """.trimIndent())
                    Monthly -> HestiaResponse(200, """
                        {"period":"$period","current_month":"2030-07","currency":"$currency",
                         "available_currencies":["EUR","PLN"],"summary":null,"pace":null,
                         "category_spend":[{"category_id":"fixture-category","net_spending":"25.00"}]}
                    """.trimIndent())
                    MoneyPath -> HestiaResponse(404)
                    else -> error("Unexpected route")
                }
            }),
            HestiaBudgetTransactionsApi(HestiaTransport { request ->
                HestiaResponse(200, """
                    {"period":"${request.query.getValue("period")}","transactions":[],"filtered_total":0,"next_cursor":null}
                """.trimIndent())
            }),
            { access },
            { denials++ },
        )
        store.open()
        assertEquals(null, store.ui.value?.analytics)
        runCurrent()
        val opened = requireNotNull(store.ui.value)
        val loaded = opened.analytics as HestiaBudgetAnalyticsContent.Loaded
        assertEquals("2030-07", loaded.analytics.overview.period)
        assertEquals(listOf(YearMonth.of(2030, 7)), loaded.analytics.months.map { it.period })
        assertEquals(listOf("fixture-category", "fixture-idle"), opened.catalog.map { it.id })
        assertEquals(HestiaBudgetCatalogStatus.Loaded, opened.catalogStatus)
        assertEquals(30, (opened.content as HestiaBudgetContent.Loaded).monthly.categories.single().colorHue)
        assertEquals(mapOf("period" to "2030-07", "currency" to "EUR"), requests.last { it.path.endsWith("/overview") }.query)
        assertEquals(
            mapOf("period" to "2030-07", "currency" to "EUR", "history" to "6"),
            requests.last { it.path.endsWith("/charts") }.query,
        )

        store.selectCurrency("PLN")
        assertEquals(null, store.ui.value?.analytics)
        runCurrent()
        val pln = store.ui.value?.analytics as HestiaBudgetAnalyticsContent.Loaded
        assertEquals("PLN", pln.analytics.overview.currencies.single().currency)
        assertEquals(mapOf("period" to "2030-07", "currency" to "PLN"), requests.last { it.path.endsWith("/overview") }.query)

        analyticsStatus = 503
        store.previousMonth()
        runCurrent()
        val failed = requireNotNull(store.ui.value)
        assertTrue(failed.content is HestiaBudgetContent.Loaded)
        assertEquals(
            HestiaBudgetAnalyticsContent.Failed(
                HestiaBudgetContent.Failed(R.string.hestia_budget_unavailable, R.string.hestia_budget_unavailable_message),
            ),
            failed.analytics,
        )

        analyticsStatus = 200
        store.refresh()
        runCurrent()
        val retried = store.ui.value?.analytics as HestiaBudgetAnalyticsContent.Loaded
        assertEquals("2030-06", retried.analytics.overview.period)
        assertEquals(0, denials)

        analyticsStatus = 401
        store.refresh()
        runCurrent()
        assertNull(store.ui.value)
        assertEquals(1, denials)
        assertFalse(store.hasCurrentScope())
    }

    @Test
    fun aDenialFromEitherAnalyticsEndpointClosesBudgetWhateverTheOtherReturnsOrWhenItArrives() = runTest {
        for (overviewStatus in listOf(503, 401)) {
            val chartsStatus = if (overviewStatus == 401) 503 else 401
            for (overviewFirst in listOf(true, false)) {
                val gates = mapOf(OverviewPath to CompletableDeferred<Unit>(), ChartsPath to CompletableDeferred<Unit>())
                var denials = 0
                val store = analyticsStore(onDenied = { denials++ }) { request ->
                    gates.getValue(request.path).await()
                    HestiaResponse(if (request.path == OverviewPath) overviewStatus else chartsStatus)
                }
                store.open()
                runCurrent()
                assertEquals(HestiaBudgetAnalyticsContent.Loading, store.ui.value?.analytics)

                val order = if (overviewFirst) listOf(OverviewPath, ChartsPath) else listOf(ChartsPath, OverviewPath)
                val firstStatus = if (order.first() == OverviewPath) overviewStatus else chartsStatus
                gates.getValue(order.first()).complete(Unit)
                runCurrent()
                if (firstStatus == 401) {
                    assertNull(store.ui.value)
                    assertEquals(1, denials)
                } else {
                    assertEquals(HestiaBudgetAnalyticsContent.Loading, store.ui.value?.analytics)
                    assertEquals(0, denials)
                }

                gates.getValue(order.last()).complete(Unit)
                runCurrent()
                assertNull(store.ui.value)
                assertEquals(1, denials)
                assertFalse(store.hasCurrentScope())
            }
        }
    }

    @Test
    fun aFailedCatalogIsReportedAndAnEarlierCatalogIsKeptOnlyAsStaleData() = runTest {
        var catalogStatus = 503
        val store = analyticsStore(catalog = { HestiaResponse(catalogStatus, CatalogReply) })
        val unavailable = HestiaBudgetCatalogStatus.Failed(
            HestiaBudgetContent.Failed(R.string.hestia_budget_unavailable, R.string.hestia_budget_unavailable_message),
        )
        store.open()
        runCurrent()
        var ui = requireNotNull(store.ui.value)
        assertTrue(ui.analytics is HestiaBudgetAnalyticsContent.Loaded)
        assertEquals(unavailable, ui.catalogStatus)
        assertTrue(ui.catalog.isEmpty())
        assertNull((ui.content as HestiaBudgetContent.Loaded).monthly.categories.single().colorHue)

        catalogStatus = 200
        store.refresh()
        runCurrent()
        ui = requireNotNull(store.ui.value)
        assertEquals(HestiaBudgetCatalogStatus.Loaded, ui.catalogStatus)
        assertEquals(listOf("fixture-category"), ui.catalog.map { it.id })

        catalogStatus = 503
        store.refresh()
        runCurrent()
        ui = requireNotNull(store.ui.value)
        assertEquals(unavailable, ui.catalogStatus)
        assertEquals(listOf("fixture-category"), ui.catalog.map { it.id })
        assertEquals(30, (ui.content as HestiaBudgetContent.Loaded).monthly.categories.single().colorHue)
        assertTrue(ui.analytics is HestiaBudgetAnalyticsContent.Loaded)
    }

    @Test
    fun aMalformedCatalogFailsAndARefreshShowsLoadingUntilItSettlesWithoutRestarting() = runTest {
        var body = """{"categories":[{}]}"""
        var gate: CompletableDeferred<Unit>? = null
        var catalogCalls = 0
        val store = analyticsStore(catalog = {
            catalogCalls++
            gate?.await()
            HestiaResponse(200, body)
        })
        fun ui() = requireNotNull(store.ui.value)
        fun hue() = (ui().content as HestiaBudgetContent.Loaded).monthly.categories.single().colorHue

        store.open()
        runCurrent()
        assertEquals(
            HestiaBudgetCatalogStatus.Failed(HestiaBudgetContent.Failed(R.string.hestia_invalid_response)),
            ui().catalogStatus,
        )
        assertTrue(ui().catalog.isEmpty())

        body = CatalogReply
        gate = CompletableDeferred()
        store.refresh()
        runCurrent()
        assertEquals(HestiaBudgetCatalogStatus.Loading, ui().catalogStatus)
        store.refresh()
        runCurrent()
        assertEquals(HestiaBudgetCatalogStatus.Loading, ui().catalogStatus)
        assertEquals(2, catalogCalls)
        requireNotNull(gate).complete(Unit)
        runCurrent()
        assertEquals(HestiaBudgetCatalogStatus.Loaded, ui().catalogStatus)
        assertEquals(30, hue())

        gate = CompletableDeferred()
        store.refresh()
        runCurrent()
        assertEquals(HestiaBudgetCatalogStatus.Loading, ui().catalogStatus)
        assertEquals(listOf("fixture-category"), ui().catalog.map { it.id })
        assertEquals(30, hue())
        body = """{"categories":[{"id":"fixture-category","name":"Fixture category","color_hue":90}]}"""
        requireNotNull(gate).complete(Unit)
        runCurrent()
        assertEquals(HestiaBudgetCatalogStatus.Loaded, ui().catalogStatus)
        assertEquals(90, hue())
        assertEquals(3, catalogCalls)
    }

    @Test
    fun aDelegatedMonthlyFailureStaysOnTheSharedReadOnlyScreen() = runTest {
        var denials = 0
        val delegate = HestiaSession(Origin, "fixture-delegate", "fixture-installation")
        val authorization = HestiaDeviceAuthorization.decode(
            delegate,
            json("""{"user":"fixture-delegate","own_budget":null,"delegated_receipts":null,"delegated_budget":{"can_view":true,"can_use_receipts":false,"permissions":["budget.view"]}}"""),
            budgetReadAdvertised = true,
            budgetDelegatedRead = true,
        )
        val credential = requireNotNull(HestiaDeviceCredential.fromExchange(delegate, json("""
            {"token":"fixture-device","token_id":"test-slot","scope":"device","actor":"fixture-delegate",
             "owner":"fixture-owner","owner_key":"${"A".repeat(43)}","issued_permissions":["budget.view"],
             "expires_at":"2099-01-03T00:00:00Z"}
        """)))
        val store = HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi(HestiaTransport { request ->
                when (request.path) {
                    "/api/budget/analytics/categories" -> HestiaResponse(200, CatalogReply)
                    Monthly -> HestiaResponse(503)
                    else -> error(request.path)
                }
            }),
            HestiaBudgetTransactionsApi(HestiaTransport {
                HestiaResponse(200, """{"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}""")
            }),
            { HestiaPairedDeviceAccess(credential, authorization, 1) },
            { denials++ },
        )
        store.open()
        runCurrent()
        val ui = requireNotNull(store.ui.value)
        assertTrue(ui.sharedReadOnly)
        assertEquals(
            HestiaBudgetContent.Failed(R.string.hestia_budget_unavailable, R.string.hestia_budget_unavailable_message),
            ui.content,
        )
        assertEquals(0, denials)
    }

    @Test
    fun balancesBelongToTheCurrentMonthAndFailWithoutHidingTheBudget() = runTest {
        var reply = HestiaResponse(200, MoneyReply)
        var held: CompletableDeferred<Unit>? = null
        var asked = 0
        var denials = 0
        val store = analyticsStore(onDenied = { denials++ }, money = {
            asked++
            held?.await()
            reply
        })
        fun balances() = requireNotNull(store.ui.value).balances
        fun shown() = (balances() as HestiaBudgetBalances.Loaded).money.sections.single().totals.single().value.toPlainString()

        held = CompletableDeferred()
        store.open()
        runCurrent()
        assertEquals(HestiaBudgetBalances.Loading, balances())
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
        held.complete(Unit)
        runCurrent()
        assertEquals("120.50", shown())

        // A refresh keeps the last balances on screen until the new ones arrive.
        held = CompletableDeferred()
        reply = HestiaResponse(200, MoneyReply.replace("120.50", "99.00"))
        store.refresh()
        runCurrent()
        assertEquals("120.50", shown())
        held.complete(Unit)
        runCurrent()
        assertEquals("99.00", shown())
        held = null

        store.previousMonth()
        runCurrent()
        assertNull(balances())
        assertEquals("An earlier month doesn't ask for them", 2, asked)
        store.nextMonth()
        runCurrent()
        assertEquals("99.00", shown())

        reply = HestiaResponse(503)
        store.refresh()
        runCurrent()
        assertEquals(HestiaBudgetBalances.Failed, balances())
        assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)

        // An older hestia, and one without accounts.
        for (missing in listOf(HestiaResponse(403), HestiaResponse(404), HestiaResponse(200, """{"accounts":[],"totals":[]}"""))) {
            reply = missing
            store.refresh()
            runCurrent()
            assertNull(balances())
            assertTrue(store.ui.value?.content is HestiaBudgetContent.Loaded)
        }
        assertEquals(0, denials)

        reply = HestiaResponse(401)
        store.refresh()
        runCurrent()
        assertNull(store.ui.value)
        assertEquals(1, denials)
    }

    @Test
    fun balancesThatArriveAfterTheMonthChangedAreDropped() = runTest {
        val held = CompletableDeferred<Unit>()
        val store = analyticsStore(money = {
            held.await()
            HestiaResponse(200, MoneyReply)
        })
        store.open()
        runCurrent()
        store.previousMonth()
        held.complete(Unit)
        runCurrent()
        assertEquals(YearMonth.of(2030, 6), (store.ui.value?.content as HestiaBudgetContent.Loaded).monthly.period)
        assertNull(store.ui.value?.balances)
    }

    private fun TestScope.analyticsStore(
        onDenied: () -> Unit = {},
        money: suspend () -> HestiaResponse = { HestiaResponse(404) },
        catalog: suspend () -> HestiaResponse = { HestiaResponse(200, CatalogReply) },
        analytics: suspend (HestiaRequest) -> HestiaResponse = { scopedAnalyticsReply(it) },
    ): HestiaBudgetStore {
        val access = access(1)
        return HestiaBudgetStore(
            backgroundScope,
            HestiaBudgetApi(HestiaTransport { request ->
                when (request.path) {
                    "/api/budget/analytics/categories" -> catalog()
                    OverviewPath, ChartsPath -> analytics(request)
                    MoneyPath -> money()
                    Monthly -> HestiaResponse(200, """
                        {"period":"${request.query["period"] ?: "2030-07"}","current_month":"2030-07","currency":"EUR",
                         "available_currencies":["EUR"],"summary":null,"pace":null,
                         "category_spend":[{"category_id":"fixture-category","net_spending":"25.00"}]}
                    """.trimIndent())
                    else -> error("Unexpected route")
                }
            }),
            HestiaBudgetTransactionsApi(HestiaTransport {
                HestiaResponse(200, """{"period":"2030-07","transactions":[],"filtered_total":0,"next_cursor":null}""")
            }),
            { access },
            onDenied,
        )
    }

    private companion object {
        val Origin = requireNotNull(HestiaOrigin.parse("https://budget.example.test"))
        val Session = HestiaSession(Origin, "fixture-owner", "fixture-installation")
        const val DeviceToken = "fixture-device"
        const val Monthly = "/api/budget/analytics/monthly-budget"
        const val OverviewPath = "/api/budget/analytics/overview"
        const val ChartsPath = "/api/budget/analytics/monthly-budget/charts"
        const val MoneyPath = "/api/budget/analytics/money"
        const val MoneyReply = """{"accounts":[{"account_id":"fixture-account","kind":"current","bank_name":"Fixture Bank",
            "currency":"EUR","status":"available","available":"120.50"}],
            "totals":[{"currency":"EUR","status":"available","current":"120.50","savings":"0","other":"0","card_debt":"0"}]}"""
        const val CatalogReply = """{"categories":[{"id":"fixture-category","name":"Fixture category","color_hue":30}]}"""

        fun scopedAnalyticsReply(request: HestiaRequest): HestiaResponse = if (request.path == OverviewPath) {
            HestiaResponse(200, """
                {"period":"2030-07","currencies":[{"currency":"EUR","net_spending":"25.00"}],"categories":[]}
            """.trimIndent())
        } else {
            HestiaResponse(200, """
                {"budget":{"period":"2030-07","currency":"EUR"},
                 "series":{"daily":[],"category_labels":[],"months":[{"period":"2030-07","start_budget":"1","spent":"1"}]}}
            """.trimIndent())
        }
        const val Features = """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null}"""
        val Exchange = """
            {"token":"$DeviceToken","token_id":"test-slot","scope":"device","actor":"fixture-owner",
             "owner":"fixture-owner","owner_key":"${"A".repeat(43)}","issued_permissions":["budget.view"],
             "expires_at":"2099-01-03T00:00:00Z"}
        """.trimIndent()

        fun capabilities(budget: Boolean) = """
            {"user":"fixture-owner","own_budget":{"can_view":$budget,"can_use_receipts":false,
              "permissions":["budget.view"]},"delegated_receipts":null}
        """.trimIndent()

        fun access(generation: Long): HestiaPairedDeviceAccess {
            val authorization = HestiaDeviceAuthorization.decode(Session, json(capabilities(true)), budgetReadAdvertised = true)
            val credential = requireNotNull(HestiaDeviceCredential.fromExchange(Session, json(Exchange)))
            return HestiaPairedDeviceAccess(credential, authorization, generation)
        }

        fun json(source: String) = Json.parseToJsonElement(source) as JsonObject
    }
}
