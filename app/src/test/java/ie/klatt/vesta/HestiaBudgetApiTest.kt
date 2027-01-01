package ie.klatt.vesta

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HestiaBudgetApiTest {
    @Test
    fun readsMonthlyBudgetWithOnlyTheAdmittedDeviceAndProjectsTheServerMonth() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaBudgetApi(HestiaTransport {
            requests += it
            monthReply()
        })

        val month = api.monthlyBudget(access(), YearMonth.of(2026, 3), "EUR") { true }
        val request = requests.single()
        assertEquals(Origin, request.origin)
        assertEquals("GET", request.method)
        assertEquals("/api/budget/analytics/monthly-budget", request.path)
        assertEquals(mapOf("period" to "2026-03", "currency" to "EUR"), request.query)
        assertEquals(DeviceBearer, request.bearerToken)
        assertNull(request.body)

        assertEquals(YearMonth.of(2026, 3), month.period)
        assertEquals(YearMonth.of(2026, 4), month.currentMonth)
        assertEquals("EUR", month.currency)
        assertEquals(listOf("EUR", "PLN"), month.availableCurrencies)
        assertEquals(Instant.ofEpochSecond(1_774_900_000L, 250_000_000L), month.ledgerAsOf)
        assertEquals(
            HestiaBudgetSummary(BigDecimal("300.00"), BigDecimal("320.10"), BigDecimal("-20.10")),
            month.summary,
        )
        val pace = requireNotNull(month.pace)
        assertEquals(HestiaBudgetPaceStatus.RunsOut, pace.status)
        assertEquals(BigDecimal("513.37"), pace.projectedMonthSpend?.setScale(2, RoundingMode.HALF_UP))
        assertEquals(18, pace.exhaustionDay)

        assertEquals(listOf("Fixture label", "Fixture display name", "Legacy fixture", null), month.categories.map { it.name })
        val first = month.categories.first()
        assertEquals("fixture-shared", first.categoryId)
        assertEquals(OneOffKey, first.oneOffKey)
        assertTrue(first.isOneOff)
        assertEquals(358, first.colorHue)
        assertEquals(BigDecimal("120.30"), first.netSpending)
        assertEquals(HestiaBudgetCategoryLimit(BigDecimal("100.00"), BigDecimal("120"), true), first.limit)
        assertFalse(month.categories[1].isOneOff)
        assertTrue(month.categories[2].isOneOff)
        assertNull(month.categories[2].oneOffKey)
        assertNull(month.categories.last().categoryId)
        assertNull(month.categories.last().limit)
    }

    @Test
    fun letsHestiaResolveTheCurrentMonthAndDefaultCurrencyWithoutFabricatingOptionalData() = runTest {
        var sent: HestiaRequest? = null
        val api = HestiaBudgetApi(HestiaTransport {
            sent = it
            HestiaResponse(200, """
                {"period":"2026-04","currency":"PLN","available_currencies":[],"summary":null,
                 "coverage":{"ledger_as_of":null},"category_spend":[]}
            """.trimIndent())
        })

        val budget = api.monthlyBudget(access()) { true }
        assertTrue(requireNotNull(sent).query.isEmpty())
        assertEquals(YearMonth.of(2026, 4), budget.period)
        assertEquals("PLN", budget.currency)
        assertTrue(budget.availableCurrencies.isEmpty())
        assertTrue(budget.categories.isEmpty())
        assertNull(budget.currentMonth)
        assertNull(budget.ledgerAsOf)
        assertNull(budget.summary)
        assertNull(budget.pace)
    }

    @Test
    fun keepsDirectSpendingSeparateFromExactLimitSpending() = runTest {
        val api = HestiaBudgetApi(HestiaTransport {
            HestiaResponse(200, """
                {"period":"2030-04","currency":"PLN","available_currencies":["PLN"],"category_spend":[
                   {"category_id":"parent","net_spending":"20.00","limit":{"monthly_limit":"100.00",
                    "remaining":"0","over_by":"20.25","percent_used_floor":"120","status":"exceeded"}},
                   {"category_id":"child","net_spending":"30.25","limit":null},
                   {"category_id":"parent","one_off":true,"net_spending":"70.00","limit":null},
                   {"category_id":"refunds","net_spending":"-5.00","limit":{"monthly_limit":"100.00",
                    "remaining":"125.50","over_by":"0","percent_used_floor":"0","status":"within"}},
                   {"category_id":"older","net_spending":"40.00","limit":{"monthly_limit":"300.00",
                    "remaining":"260.00","percent_used_floor":"13","status":"within"}}
                 ]}
            """.trimIndent())
        })

        val (parent, child, oneOff, refunds, older) = api.monthlyBudget(access()) { true }.categories

        assertEquals(BigDecimal("20.00"), parent.netSpending)
        assertEquals(BigDecimal("120.25"), parent.limit?.spendingBasis)
        assertEquals(BigDecimal("30.25"), child.netSpending)
        assertNull(child.limit)
        assertEquals(BigDecimal("70.00"), oneOff.netSpending)
        assertTrue(oneOff.isOneOff)
        assertNull(oneOff.limit)
        assertEquals(BigDecimal("-25.50"), refunds.limit?.spendingBasis)
        assertEquals(BigDecimal("300.00"), older.limit?.monthlyLimit)
        assertNull(older.limit?.spendingBasis)
    }

    @Test
    fun readsOnlyValidCatalogHuesUsingTheAdmittedBudgetDevice() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaBudgetApi(HestiaTransport {
            requests += it
            HestiaResponse(200, """
                {"categories":[
                    {"id":"fixture-zero","color_hue":0,"display_name":"Fixture category"},
                    {"id":"fixture-last","color_hue":359,"extra":{"future_field":true}},
                    {"id":"fixture-child","parent_id":"fixture-zero","color_hue":null},
                    {"id":"fixture-legacy"},
                    {"id":"fixture-too-large","color_hue":360},
                    {"id":"fixture-negative","color_hue":-1},
                    {"id":"fixture-text","color_hue":"45"},
                    {"id":"fixture-fraction","color_hue":12.5}
                ]}
            """.trimIndent())
        })

        assertEquals(mapOf("fixture-zero" to 0, "fixture-last" to 359), api.categoryCatalog(access()) { true }.colorHues())
        val request = requests.single()
        assertEquals(Origin, request.origin)
        assertEquals("GET", request.method)
        assertEquals("/api/budget/analytics/categories", request.path)
        assertEquals(DeviceBearer, request.bearerToken)
        assertTrue(request.query.isEmpty())
        assertNull(request.body)
    }

    @Test
    fun categoryCatalogRejectsInvalidEnvelopesAndDiscardsResponsesForStaleAccess() = runTest {
        val access = access()
        val valid = """{"id":"fixture-valid","name":"Fixture valid","color_hue":36}"""
        for (body in listOf(
            """{"categories":null}""",
            """{"categories":[{}]}""",
            """{"categories":[$valid,{"category_id":"fixture-monthly-key","color_hue":36}]}""",
            """{"categories":[$valid,{"id":12,"color_hue":36}]}""",
            """{"categories":[$valid,{"id":" ","color_hue":36}]}""",
            """{"categories":[$valid,{"id":null}]}""",
            """{"categories":[$valid,true]}""",
        )) {
            val invalid = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, body) })
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
                invalid.categoryCatalog(access) { true }
            }.kind)
        }

        var current = true
        var requests = 0
        val forbidden = HestiaBudgetApi(HestiaTransport {
            requests++
            current = false
            HestiaResponse(403)
        })
        fails<CancellationException> { forbidden.categoryCatalog(access) { current } }
        fails<CancellationException> { forbidden.categoryCatalog(access) { current } }
        assertEquals(1, requests)

        assertEquals(HestiaBudgetFailureKind.Forbidden, fails<HestiaBudgetFailure> {
            forbidden.categoryCatalog(access) { true }
        }.kind)
    }

    @Test
    fun readsTheCatalogDefinitionsAndToleratesUnknownFields() = runTest {
        val api = HestiaBudgetApi(HestiaTransport {
            HestiaResponse(200, """
                {"categories":[
                    {"id":"fixture-food","name":"fixture-food-internal","display_name":"Fixture food","parent_id":null,
                     "color_hue":120,"archived":false,"version":2,"created_at":1.5,"updated_at":2.5,
                     "translations":{"pl":"Fixture translation"},"future_field":{"nested":true}},
                    {"id":"fixture-old","name":"Fixture old","parent_id":"fixture-food","archived":true},
                    {"id":"fixture-flag-text","name":"Fixture flag","archived":"true"}
                ],"future_envelope":[]}
            """.trimIndent())
        })

        val catalog = api.categoryCatalog(access()) { true }
        assertEquals(
            listOf(
                HestiaBudgetCategoryDefinition("fixture-food", "fixture-food-internal", "Fixture food", null, 120, false),
                HestiaBudgetCategoryDefinition("fixture-old", "Fixture old", null, "fixture-food", null, true),
                HestiaBudgetCategoryDefinition("fixture-flag-text", "Fixture flag"),
            ),
            catalog,
        )
        assertEquals(listOf("Fixture food", "Fixture old", "Fixture flag"), catalog.map { it.title })
        assertEquals(mapOf("fixture-food" to 120), catalog.colorHues())
    }

    @Test
    fun readsTheAnalyticsOverviewForTheMonthAndCurrencyOnScreen() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaBudgetApi(HestiaTransport {
            requests += it
            HestiaResponse(200, """
                {"period":"2030-05","start":"2030-05-01","end":"2030-05-31","snapshot_digest":"fixture-digest",
                 "scope":{"future":true},"months":[],"transfer_summary":{},
                 "currencies":[{"currency":"EUR","expenses":"40.00","refunds":"2.50","net_spending":"37.50",
                                "income":"0","gross_debits":"40.00","future_total":"1"}],
                 "categories":[
                   {"category_id":"fixture-food","name":"fixture-food-internal","display_name":"Fixture food",
                    "archived":false,"currency":"EUR","expenses":"30.00","refunds":"0","net_spending":"30.00"},
                   {"category_id":"fixture-food","name":"Fixture trip","display_label":"Fixture trip label",
                    "one_off_key":"$OneOffKey","archived":false,"currency":"EUR","expenses":"5","refunds":"0",
                    "net_spending":"5.00"},
                   {"category_id":"fixture-old","name":"Fixture old","one_off":true,"archived":true,
                    "currency":"EUR","expenses":"2.50","refunds":"0","net_spending":"2.50"},
                   {"category_id":null,"name":null,"archived":false,"currency":"EUR","expenses":"0",
                    "refunds":"0","net_spending":"0"}
                 ]}
            """.trimIndent())
        })

        val overview = api.overview(access(), YearMonth.of(2030, 5), "EUR") { true }
        val request = requests.single()
        assertEquals(Origin, request.origin)
        assertEquals("GET", request.method)
        assertEquals("/api/budget/analytics/overview", request.path)
        assertEquals(mapOf("period" to "2030-05", "currency" to "EUR"), request.query)
        assertEquals(DeviceBearer, request.bearerToken)
        assertNull(request.body)

        assertEquals("2030-05", overview.period)
        assertEquals(listOf(HestiaBudgetCurrencyTotal("EUR", BigDecimal("37.50"))), overview.currencies)
        assertEquals(listOf("Fixture food", "Fixture trip label", "Fixture old", null), overview.categories.map { it.name })
        assertEquals(
            listOf("fixture-food:EUR", OneOffKey, "one-off:fixture-old:Fixture old:EUR", "uncategorised:EUR"),
            overview.categories.map { it.id },
        )
        assertEquals(listOf(false, true, true, false), overview.categories.map { it.isOneOff })
        assertEquals(listOf(false, false, true, false), overview.categories.map { it.archived })
        assertEquals(BigDecimal("30.00"), overview.categories.first().netSpending)
    }

    @Test
    fun readsSixMonthsOfChartHistoryAndTreatsAMissingSeriesAsNoBars() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        var body = """
            {"budget":{"period":"2030-05","currency":"PLN","future":true},"series":{"daily":[{"date":"2030-05-01","cumulative_spent":"1.00"}],
             "category_labels":[],"months":[
               {"period":"2030-04","has_activity":true,"is_current_month":false,"income_estimate_partial":false,
                "provisional":false,"start_budget":"100.00","spent":"80.25","categories":[]},
               {"period":"2030-05","has_activity":true,"is_current_month":true,"income_estimate_partial":true,
                "provisional":true,"start_budget":"100.00","spent":"12.00","categories":[],"future_field":1}
             ]}}
        """.trimIndent()
        val api = HestiaBudgetApi(HestiaTransport {
            requests += it
            HestiaResponse(200, body)
        })

        val months = api.monthlyCharts(access(), YearMonth.of(2030, 5), "PLN") { true }
        val request = requests.single()
        assertEquals("/api/budget/analytics/monthly-budget/charts", request.path)
        assertEquals(mapOf("period" to "2030-05", "currency" to "PLN", "history" to "6"), request.query)
        assertEquals(DeviceBearer, request.bearerToken)
        assertEquals(
            listOf(
                HestiaBudgetChartMonth(YearMonth.of(2030, 4), BigDecimal("100.00"), BigDecimal("80.25")),
                HestiaBudgetChartMonth(YearMonth.of(2030, 5), BigDecimal("100.00"), BigDecimal("12.00")),
            ),
            months,
        )

        body = """{"budget":{"period":"2030-05","currency":"PLN"},"series":null}"""
        assertTrue(api.monthlyCharts(access(), YearMonth.of(2030, 5), "PLN", history = 12) { true }.isEmpty())
        assertEquals("12", requests.last().query["history"])
    }

    @Test
    fun rejectsInvalidAnalyticsQueriesLocallyAndMalformedAnalyticsReplies() = runTest {
        var attempts = 0
        val access = access()
        val offline = HestiaBudgetApi(HestiaTransport {
            attempts++
            error("Invalid query must not reach the server")
        })
        for (call in listOf<suspend () -> Unit>(
            { offline.overview(access, YearMonth.of(1899, 12), "EUR") { true } },
            { offline.overview(access, YearMonth.of(2030, 5), "eur") { true } },
            { offline.monthlyCharts(access, YearMonth.of(2030, 5), "EUR", history = 3) { true } },
            { offline.monthlyCharts(access, YearMonth.of(2030, 5), "EURO") { true } },
        )) {
            assertEquals(HestiaBudgetFailureKind.InvalidRequest, fails<HestiaBudgetFailure> { call() }.kind)
        }
        assertEquals(0, attempts)

        val badOverviews = listOf(
            """{"period":"2030-5","currencies":[],"categories":[]}""",
            """{"period":"2030-05","currencies":null,"categories":[]}""",
            """{"period":"2030-05","currencies":[{"currency":"EUR","net_spending":37.5}],"categories":[]}""",
            """{"period":"2030-05","currencies":[],"categories":[{"currency":"eur","net_spending":"1"}]}""",
        )
        for (body in badOverviews) {
            val api = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, body) })
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
                api.overview(access, YearMonth.of(2030, 5), "EUR") { true }
            }.kind)
        }
        val badCharts = listOf(
            """{"budget":{"period":"2030-05","currency":"EUR"},"series":[]}""",
            """{"budget":{"period":"2030-05","currency":"EUR"},"series":{"months":null}}""",
            """{"budget":{"period":"2030-05","currency":"EUR"},"series":{"months":[{"period":"2030-13","start_budget":"1","spent":"1"}]}}""",
            """{"budget":{"period":"2030-05","currency":"EUR"},"series":{"months":[{"period":"2030-05","start_budget":"1","spent":"-"}]}}""",
            """{"series":null}""",
            """{"budget":{"period":"2030-5","currency":"EUR"},"series":null}""",
        )
        for (body in badCharts) {
            val api = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, body) })
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
                api.monthlyCharts(access, YearMonth.of(2030, 5), "EUR") { true }
            }.kind)
        }
        val denied = HestiaBudgetApi(HestiaTransport { HestiaResponse(401) })
        assertEquals(HestiaBudgetFailureKind.Unauthorized, fails<HestiaBudgetFailure> {
            denied.overview(access, YearMonth.of(2030, 5), "EUR") { true }
        }.kind)
    }

    @Test
    fun rejectsWellFormedAnalyticsRepliesScopedToAnotherMonthOrCurrency() = runTest {
        val access = access()
        val row = """{"category_id":"fixture-food","name":"Fixture food","archived":false,"currency":"EUR",
                      "expenses":"1.00","refunds":"0","net_spending":"1.00"}"""
        val total = """{"currency":"EUR","net_spending":"1.00"}"""
        val otherScopes = listOf(
            """{"period":"2030-04","currencies":[$total],"categories":[$row]}""",
            """{"period":"2030","currencies":[$total],"categories":[$row]}""",
            """{"period":"2030-05","currencies":[{"currency":"PLN","net_spending":"1.00"}],"categories":[$row]}""",
            """{"period":"2030-05","currencies":[$total],"categories":[${row.replace("EUR", "PLN")}]}""",
        )
        for (body in otherScopes) {
            val api = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, body) })
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
                api.overview(access, YearMonth.of(2030, 5), "EUR") { true }
            }.kind)
        }
        val matching = HestiaBudgetApi(HestiaTransport {
            HestiaResponse(200, """{"period":"2030-05","currencies":[$total],"categories":[$row]}""")
        })
        assertEquals("2030-05", matching.overview(access, YearMonth.of(2030, 5), "EUR") { true }.period)

        val months = """"series":{"daily":[],"category_labels":[],"months":[
            {"period":"2030-05","start_budget":"10.00","spent":"1.00"}]}"""
        for (budget in listOf("""{"period":"2030-04","currency":"EUR"}""", """{"period":"2030-05","currency":"PLN"}""")) {
            val api = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, """{"budget":$budget,$months}""") })
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
                api.monthlyCharts(access, YearMonth.of(2030, 5), "EUR") { true }
            }.kind)
        }
        val charts = HestiaBudgetApi(HestiaTransport {
            HestiaResponse(200, """{"budget":{"period":"2030-05","currency":"EUR"},$months}""")
        })
        assertEquals(1, charts.monthlyCharts(access, YearMonth.of(2030, 5), "EUR") { true }.size)
    }

    @Test
    fun requiresAnOwnBudgetDeviceAndTheAdvertisedCurrentBudgetGrant() {
        val own = credential()
        assertNotNull(HestiaBudgetAccess.from(own, authorization()))
        assertNull(HestiaBudgetAccess.from(own, authorization(advertised = false)))
        assertNull(HestiaBudgetAccess.from(own, authorization(canView = false)))
        assertNull(HestiaBudgetAccess.from(own, authorization(hasPermission = false)))
        assertNull(HestiaBudgetAccess.from(own, authorization(ownsBudget = false)))
        assertNull(HestiaBudgetAccess.from(credential(scope = "receipts", grants = "budget.receipts.view"), authorization()))

        val differentOrigin = HestiaSession(OtherOrigin, Actor, "different-origin-session")
        val differentActor = HestiaSession(Origin, "second-fixture-user", "different-profile-session")
        assertNull(HestiaBudgetAccess.from(own, authorization(session = differentOrigin)))
        assertNull(HestiaBudgetAccess.from(own, authorization(session = differentActor)))
        assertNull(HestiaBudgetAccess.from(
            own,
            authorization(session = HestiaSession(Origin, Actor, DeviceBearer)),
        ))
        val delegatedLedger = requireNotNull(
            HestiaDeviceCredential.fromExchange(Session, credentialRecord(owner = "delegated-ledger-fixture")),
        )
        assertNull(HestiaBudgetAccess.from(delegatedLedger, authorization()))
    }

    @Test
    fun usesTheOpaqueBearerOfTheVerifiedBudgetDevice() = runTest {
        val opaque = "synthetic-opaque-device/1+2="
        val access = requireNotNull(HestiaBudgetAccess.from(credential(token = opaque), authorization()))
        var bearer: String? = null
        val api = HestiaBudgetApi(HestiaTransport {
            bearer = it.bearerToken
            monthReply()
        })

        api.monthlyBudget(access) { true }
        assertEquals(opaque, bearer)
    }

    @Test
    fun staleScopeCancelsBeforeSendingAndDiscardsBothLateSuccessAndLateFailure() = runTest {
        var requests = 0
        val access = access()
        val api = HestiaBudgetApi(HestiaTransport {
            requests++
            monthReply()
        })
        fails<CancellationException> { api.monthlyBudget(access) { false } }
        assertEquals(0, requests)

        for (networkFailure in listOf(false, true)) {
            var current = true
            val late = HestiaBudgetApi(HestiaTransport {
                requests++
                current = false
                if (networkFailure) throw HestiaFailure(HestiaFailureKind.Network)
                monthReply()
            })
            fails<CancellationException> { late.monthlyBudget(access) { current } }
        }
        assertEquals(2, requests)
    }

    @Test
    fun rejectsInvalidQueryValuesLocallyAndNeverReplaysHttpFailures() = runTest {
        var attempts = 0
        val access = access()
        val invalidRequest = HestiaBudgetApi(HestiaTransport {
            attempts++
            error("Invalid query must not reach the server")
        })
        assertEquals(HestiaBudgetFailureKind.InvalidRequest, fails<HestiaBudgetFailure> {
            invalidRequest.monthlyBudget(access, YearMonth.of(1899, 12)) { true }
        }.kind)
        assertEquals(HestiaBudgetFailureKind.InvalidRequest, fails<HestiaBudgetFailure> {
            invalidRequest.monthlyBudget(access, currency = "usd") { true }
        }.kind)
        assertEquals(0, attempts)

        for ((status, expected) in mapOf(
            400 to HestiaBudgetFailureKind.InvalidRequest,
            401 to HestiaBudgetFailureKind.Unauthorized,
            403 to HestiaBudgetFailureKind.Forbidden,
            404 to HestiaBudgetFailureKind.Unavailable,
            409 to HestiaBudgetFailureKind.Unavailable,
            413 to HestiaBudgetFailureKind.Unavailable,
            503 to HestiaBudgetFailureKind.Unavailable,
            302 to HestiaBudgetFailureKind.Redirect,
            500 to HestiaBudgetFailureKind.InvalidResponse,
        )) {
            var sent = 0
            val client = HestiaBudgetApi(HestiaTransport {
                sent++
                HestiaResponse(status)
            })
            assertEquals(expected, fails<HestiaBudgetFailure> { client.monthlyBudget(access) { true } }.kind)
            assertEquals(1, sent)
        }
    }

    @Test
    fun rejectsMalformedAmountsPeriodsQuotesAndCurrencyListsInsteadOfShowingZeroes() = runTest {
        val badMonths = listOf(
            """{"period":"2026-13","currency":"PLN","available_currencies":[],"category_spend":[]}""",
            """{"period":"2026-02","currency":"pln","available_currencies":[],"category_spend":[]}""",
            """{"period":"2026-02","currency":"PLN","available_currencies":[12],"category_spend":[]}""",
            """{"period":"2026-02","currency":"PLN","available_currencies":[],"category_spend":[false]}""",
            """{"period":"2026-02","currency":"PLN","available_currencies":[],"category_spend":[],
                "summary":{"start_budget":"100.00","spent":10.00,"remaining":"90.00"}}""",
            """{"period":"2026-02","currency":"PLN","available_currencies":[],"category_spend":[],
                "pace":{"status":"within_budget","projected_month_spend":{"numerator":"100.00","denominator":0}}}""",
            """{"period":"2026-02","currency":"PLN","available_currencies":[],"category_spend":[],
                "coverage":{"ledger_as_of":"1774900000.25"}}""",
        )
        for (body in badMonths) {
            val api = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, body) })
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
                api.monthlyBudget(access()) { true }
            }.kind)
        }
    }

    @Test
    fun preservesExactMoneyAndToleratesAnUnknownPaceStatus() = runTest {
        val large = "99999999999999999999999999999999999999.01"
        val api = HestiaBudgetApi(HestiaTransport {
            HestiaResponse(200, """
                {"period":"2026-02","currency":"PLN","available_currencies":["PLN"],"category_spend":[],
                 "summary":{"start_budget":"$large","spent":"0","remaining":"$large"},
                 "pace":{"status":"future_status","projected_month_spend":null,"exhaustion_day":null}}
            """.trimIndent())
        })
        val month = api.monthlyBudget(access()) { true }
        assertEquals(BigDecimal(large), month.summary?.startBudget)
        assertEquals(BigDecimal(large), month.summary?.remaining)
        assertEquals(HestiaBudgetPaceStatus.Unknown, month.pace?.status)
        assertNull(month.pace?.projectedMonthSpend)
        assertNull(month.pace?.exhaustionDay)
    }

    @Test
    fun preservesEachDocumentedSpendingPaceStatus() = runTest {
        val statuses = mapOf(
            "historical" to HestiaBudgetPaceStatus.Historical,
            "no_budget" to HestiaBudgetPaceStatus.NoBudget,
            "already_reached" to HestiaBudgetPaceStatus.AlreadyReached,
            "no_positive_pace" to HestiaBudgetPaceStatus.NoPositivePace,
            "runs_out" to HestiaBudgetPaceStatus.RunsOut,
            "within_budget" to HestiaBudgetPaceStatus.WithinBudget,
        )
        for ((wire, expected) in statuses) {
            val api = HestiaBudgetApi(HestiaTransport {
                HestiaResponse(200, """
                    {"period":"2026-02","currency":"PLN","available_currencies":["PLN"],
                     "category_spend":[],"pace":{"status":"$wire"}}
                """.trimIndent())
            })
            assertEquals(expected, api.monthlyBudget(access()) { true }.pace?.status)
        }
    }

    @Test
    fun preservesTransportFailuresWithoutReissuingTheBudgetRead() = runTest {
        val failures = mapOf(
            HestiaFailureKind.Unauthorized to HestiaBudgetFailureKind.Unauthorized,
            HestiaFailureKind.Forbidden to HestiaBudgetFailureKind.Forbidden,
            HestiaFailureKind.Redirect to HestiaBudgetFailureKind.Redirect,
            HestiaFailureKind.Network to HestiaBudgetFailureKind.Network,
            HestiaFailureKind.InvalidResponse to HestiaBudgetFailureKind.InvalidResponse,
            HestiaFailureKind.DeviceUnavailable to HestiaBudgetFailureKind.Unavailable,
            HestiaFailureKind.CommandRefused to HestiaBudgetFailureKind.InvalidResponse,
        )
        for ((failure, expected) in failures) {
            var requests = 0
            val api = HestiaBudgetApi(HestiaTransport {
                requests++
                throw HestiaFailure(failure)
            })
            assertEquals(expected, fails<HestiaBudgetFailure> { api.monthlyBudget(access()) { true } }.kind)
            assertEquals(1, requests)
        }
    }

    @Test
    fun readsTheMonthsForecastAndTheMoneyOnTheAccounts() = runTest {
        var sent: HestiaRequest? = null
        val api = HestiaBudgetApi(HestiaTransport {
            sent = it
            forecastReply(ForecastJson)
        })

        val month = api.monthlyBudget(access()) { true }

        assertEquals("0.142.0", sent?.contractVersion)
        assertTrue(month.isCurrentMonth)
        assertEquals(
            HestiaBudgetForecast(
                status = HestiaBudgetForecastStatus.WithinBudget,
                expectedIncome = BigDecimal("250"),
                unsettled = BigDecimal("120"),
                // What the budget loses, not the 1800 that leave the accounts.
                fixedPayments = BigDecimal("600"),
                everydaySpending = BigDecimal("1000"),
                remaining = BigDecimal("3280"),
                savings = HestiaBudgetSavings(
                    leftNow = BigDecimal("11000"),
                    stillToPay = BigDecimal("2800"),
                    atMonthEnd = BigDecimal("8200"),
                    spare = BigDecimal("8200"),
                    isIncomplete = false,
                    shares = listOf(
                        share(HestiaBudgetAccountHolder.Joint, "4000", "1800", "2200"),
                        share(HestiaBudgetAccountHolder.Person("Anna"), "5000", "500", "4500"),
                        share(HestiaBudgetAccountHolder.Person("Ben"), "-1000", "500", "-1500"),
                        share(null, null, "0", null),
                    ),
                ),
            ),
            month.forecast.available(),
        )
        assertTrue(requireNotNull(month.forecast.available().savings).showsShares)
    }

    @Test
    fun aForecastBelowZeroSaysWhenTheBudgetRunsOut() = runTest {
        val forecast = month(
            ForecastJson
                .replace(""""status":"within_budget"""", """"status":"runs_out"""")
                .replace(""""remaining":"3280"""", """"remaining":"-320.50"""")
                .replace(""""runs_out_on":null""", """"runs_out_on":"2030-04-08""""),
        ).forecast.available()
        assertEquals(HestiaBudgetForecastStatus.RunsOut, forecast.status)
        assertEquals(BigDecimal("-320.50"), forecast.remaining)
        assertEquals(8, forecast.exhaustionDay)
    }

    @Test
    fun aForecastToleratesUnknownWordsAndMissingSavings() = runTest {
        mapOf(
            "already_reached" to HestiaBudgetForecastStatus.AlreadyReached,
            "no_budget" to HestiaBudgetForecastStatus.NoBudget,
            "something_new" to HestiaBudgetForecastStatus.Other,
        ).forEach { (raw, status) ->
            assertEquals(raw, status, month(ForecastJson.replace("within_budget", raw)).forecast.available().status)
        }
        val without = ForecastJson.substringBefore(""","savings":""") + ""","savings":null}"""
        assertNull(month(without).forecast.available().savings)
    }

    /** "Partial" with an amount leaves something out. Without one, a balance or a card limit isn't known. */
    @Test
    fun savingsSayThatSomethingIsLeftOut() = runTest {
        val partial = ForecastJson.replace(""""status":"available"""", """"status":"partial"""")
        val known = requireNotNull(month(partial).forecast.available().savings)
        assertEquals(BigDecimal("8200"), known.spare)
        assertTrue(known.isIncomplete)

        val unknown = requireNotNull(
            month(partial.replace(""""spare":"8200"""", """"spare":null""")).forecast.available().savings,
        )
        assertNull(unknown.spare)
        assertTrue(unknown.isIncomplete)
    }

    /** hestia before 0.141.0 sends the forecast as the spare, so an amount below zero isn't missing. */
    @Test
    fun anOlderAnswerLeavesTheForecastToTheApp() = runTest {
        val belowZero = HestiaBudgetSavings(
            leftNow = BigDecimal("8000"), stillToPay = BigDecimal("10010"), atMonthEnd = BigDecimal("-2010"),
            spare = BigDecimal("-2010"), isIncomplete = false, shares = emptyList(),
        )
        val answer = """"left_now":"8000","still_to_pay":"10010","spare":"-2010""""
        assertEquals(belowZero, savings(answer))
        assertEquals(
            "Without the forecast of hestia nothing is missing",
            belowZero, savings("""$answer,"in_budget":"-100","lowest_on":"2030-04-22""""),
        )

        val unknown = belowZero.copy(leftNow = null, atMonthEnd = null, spare = null, isIncomplete = true)
        assertEquals(unknown, savings(""""left_now":null,"still_to_pay":"10010","spare":null"""))
        assertEquals(
            unknown.copy(stillToPay = null, spare = BigDecimal("2200"), shares = listOf(
                share(HestiaBudgetAccountHolder.Joint, null, null, "2200"),
            )),
            savings(""""spare":"2200"""", """[{"holder":{"kind":"joint","name":null},"spare":"2200"}]"""),
        )
    }

    @Test
    fun aNewAnswerSaysWhatTheAccountsLackAndWhen() = runTest {
        val answer = """"left_now":"500","still_to_pay":"1000","spare":"-100","at_pace":"-500","in_budget":"-100",
            "lowest_on":"2030-04-22","expected_income":"450","rent_cover":"200","everyday_in_budget":"400""""
        val outlook = HestiaBudgetAccountsOutlook(
            lowest = BigDecimal("-100"), lowestOn = LocalDate.of(2030, 4, 22),
            expectedIncome = BigDecimal("450"), rentCover = BigDecimal("200"), everydaySpending = BigDecimal("400"),
        )
        val shortfall = HestiaBudgetSavings(
            leftNow = BigDecimal("500"), stillToPay = BigDecimal("1000"), atMonthEnd = BigDecimal("-500"),
            spare = BigDecimal("-100"), isIncomplete = false, shares = emptyList(), outlook = outlook,
        )
        assertEquals(shortfall, savings(answer))
        assertEquals(
            shortfall.copy(outlook = outlook.copy(isMinor = true)),
            savings("""$answer,"shortfall_is_minor":true"""),
        )
    }

    /** The forecast of a new answer is never worked out here, also when it is null. */
    @Test
    fun aNewAnswerCanLeaveThingsOut() = runTest {
        val known = """"left_now":"500","still_to_pay":"800","spare":"0""""
        assertEquals(
            HestiaBudgetAccountsOutlook(BigDecimal("0"), LocalDate.of(2030, 4, 30)),
            savings("""$known,"at_pace":"-300","in_budget":"0","lowest_on":"2030-04-30"""").outlook,
        )
        assertEquals(BigDecimal("-500"), savings(""""left_now":"500","spare":"0","at_pace":"-500"""").atMonthEnd)
        for (outlook in listOf(""""in_budget":null,"lowest_on":null""", """"in_budget":"0","lowest_on":"soon"""")) {
            val answer = savings("""$known,"at_pace":null,$outlook""")
            assertNull(outlook, answer.atMonthEnd)
            assertNull(outlook, answer.outlook)
        }
    }

    @Test
    fun aMonthWithoutAForecastSaysWhy() = runTest {
        assertEquals("An older hestia doesn't send the field", HestiaBudgetMonthForecast.NotOffered, month(null).forecast)
        assertEquals(HestiaBudgetMonthForecast.TooLittleHistory, month("null").forecast)
        assertEquals(HestiaBudgetMonthForecast.None, month("null", currentMonth = "2030-05").forecast)
        assertEquals(HestiaBudgetMonthForecast.None, month("null", summary = "null").forecast)
    }

    @Test
    fun aForecastWithABadAmountIsRefused() = runTest {
        listOf(
            ForecastJson.replace(""""remaining":"3280"""", """"remaining":"a lot""""),
            ForecastJson.replace(""""spare":"8200"""", """"spare":"a lot""""),
            ForecastJson.replace(""""left_now":"11000"""", """"left_now":"a lot""""),
            ForecastJson.replace(""""still_to_pay":"2800"""", """"still_to_pay":2800"""),
            ForecastJson.replace(""""left_now":"4000"""", """"left_now":"a lot""""),
            ForecastJson.replace(""""spare":"8200"""", """"spare":"8200","at_pace":"a lot""""),
            ForecastJson.replace(""""spare":"8200"""", """"spare":"8200","at_pace":"1","in_budget":"a lot""""),
            ForecastJson.replace(
                """"spare":"8200"""",
                """"spare":"8200","at_pace":"1","in_budget":"1","lowest_on":"2030-04-30","rent_cover":"a lot"""",
            ),
            ForecastJson.replace(
                """"spare":"8200"""",
                """"spare":null,"at_pace":null,"in_budget":null,"lowest_on":null,"rent_cover":"a lot"""",
            ),
            ForecastJson.replace(""""unsettled":{"amount":"120","complete":true},""", ""),
        ).forEach { bad ->
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> { month(bad) }.kind)
        }
    }

    @Test
    fun readsForHowManyMonthsTheSavingsLast() = runTest {
        val available = HestiaBudgetSavingsRunway(
            status = HestiaBudgetRunwayStatus.Available,
            savings = BigDecimal("6000"),
            balanceDate = LocalDate.of(2030, 4, 2),
            monthlySpending = BigDecimal("2000"),
            months = BigDecimal("3.0"),
            from = YearMonth.of(2030, 1),
            to = YearMonth.of(2030, 3),
        )
        assertEquals(available, runway(RunwayJson))
        val partial = available.copy(status = HestiaBudgetRunwayStatus.Partial)
        assertEquals(partial, runway(RunwayJson.replace("available", "partial")))
        assertEquals("A later state with a number", partial, runway(RunwayJson.replace("available", "estimated")))
    }

    /** What isn't known stays unknown. It is never a zero. */
    @Test
    fun savingsWithoutAnEstimateSayWhy() = runTest {
        val noEstimate = RunwayJson.replace(""""3.0"""", "null")
        val noBalance = requireNotNull(runway(
            noEstimate.replace("available", "no_balance").replace(""""6000"""", "null").replace(""""2030-04-02"""", "null"),
        ))
        assertEquals(HestiaBudgetRunwayStatus.NoBalance, noBalance.status)
        assertEquals(listOf(null, null, null), listOf(noBalance.savings, noBalance.balanceDate, noBalance.months))
        val noHistory = requireNotNull(runway(noEstimate.replace("available", "no_history").replace(""""2000"""", "null")))
        assertEquals(HestiaBudgetRunwayStatus.NoHistory, noHistory.status)
        assertEquals(listOf(null, null), listOf(noHistory.monthlySpending, noHistory.months))
        val noSpending = requireNotNull(runway(noEstimate.replace("available", "no_spending").replace(""""2000"""", """"0"""")))
        assertEquals(HestiaBudgetRunwayStatus.NoSpending, noSpending.status)
        assertEquals(listOf(BigDecimal("0"), null), listOf(noSpending.monthlySpending, noSpending.months))

        assertNull("A later state without a number", runway(noEstimate.replace("available", "estimated")))
        assertNull(runway("null"))
        assertNull("An older hestia doesn't send the field", runway(null))
    }

    @Test
    fun onlyABadAmountOfTheSavingsIsAnError() = runTest {
        // A later state without a number shows no card, but its amounts are read all the same.
        val later = RunwayJson.replace("available", "estimated").replace(""""3.0"""", "null")
        for (bad in listOf(
            RunwayJson.replace(""""6000"""", """"a lot""""),
            RunwayJson.replace(""""2000"""", """"a lot""""),
            RunwayJson.replace(""""3.0"""", """"a lot""""),
            later.replace(""""6000"""", """"a lot""""),
            later.replace(""""2000"""", """"a lot""""),
        )) {
            assertEquals(bad, HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> { runway(bad) }.kind)
        }
        val badDates = requireNotNull(runway(RunwayJson.replace("2030-", "30-")))
        assertEquals(listOf(null, null, null), listOf(badDates.balanceDate, badDates.from, badDates.to))
    }

    /** By the newest version that hestia knows, null for one that is older than all of them. */
    @Test
    fun aRefusedVersionIsFollowedByTheOneBeforeIt() = runTest {
        mapOf(
            "0.142.0" to listOf("0.142.0"),
            "0.141.0" to listOf("0.142.0", "0.141.0"),
            "0.111.0" to listOf("0.142.0", "0.141.0", "0.111.0"),
            null to listOf("0.142.0", "0.141.0", "0.111.0", null),
        ).forEach { (known, asked) ->
            val requests = mutableListOf<HestiaRequest>()
            val api = HestiaBudgetApi(HestiaTransport {
                requests += it
                if (it.contractVersion == known) forecastReply(ForecastJson) else HestiaResponse(400, VersionRefusal)
            })

            val month = api.monthlyBudget(access(), YearMonth.of(2030, 4), "PLN") { true }

            assertEquals(asked, requests.map { it.contractVersion })
            assertEquals("Only the version differs", 1, requests.map { it.url() }.distinct().size)
            assertEquals(BigDecimal("8200"), month.forecast.available().savings?.atMonthEnd)
        }
    }

    @Test
    fun anOlderHestiaIsAskedForTheMonthWithoutAForecast() = runTest {
        val versions = mutableListOf<String?>()
        val api = HestiaBudgetApi(HestiaTransport {
            versions += it.contractVersion
            if (it.contractVersion == null) monthReply() else HestiaResponse(400, VersionRefusal)
        })

        val month = api.monthlyBudget(access(), YearMonth.of(2026, 3), "EUR") { true }

        assertEquals(listOf("0.142.0", "0.141.0", "0.111.0", null), versions)
        assertEquals(HestiaBudgetMonthForecast.NotOffered, month.forecast)
        assertEquals(HestiaBudgetPaceStatus.RunsOut, month.pace?.status)
    }

    @Test
    fun onlyARefusedVersionIsAskedAgain() = runTest {
        mapOf(
            HestiaResponse(400, """{"ok":false,"error":"budget_analytics_invalid_period"}""") to HestiaBudgetFailureKind.InvalidRequest,
            HestiaResponse(400) to HestiaBudgetFailureKind.InvalidRequest,
            HestiaResponse(401, VersionRefusal) to HestiaBudgetFailureKind.Unauthorized,
            HestiaResponse(403, VersionRefusal) to HestiaBudgetFailureKind.Forbidden,
        ).forEach { (reply, kind) ->
            val versions = mutableListOf<String?>()
            val api = HestiaBudgetApi(HestiaTransport {
                versions += it.contractVersion
                reply
            })
            assertEquals(kind, fails<HestiaBudgetFailure> { api.monthlyBudget(access()) { true } }.kind)
            assertEquals(listOf<String?>("0.142.0"), versions)
        }
    }

    /** The current month with this value of `forecast`, or without the field. */
    private suspend fun month(forecast: String?, currentMonth: String = "2030-04", summary: String = SummaryJson) =
        HestiaBudgetApi(HestiaTransport { forecastReply(forecast, currentMonth, summary) }).monthlyBudget(access()) { true }

    private suspend fun runway(json: String?) =
        HestiaBudgetApi(HestiaTransport { forecastReply(ForecastJson, runway = json) }).monthlyBudget(access()) { true }.runway

    private fun HestiaBudgetMonthForecast.available() = (this as HestiaBudgetMonthForecast.Available).forecast

    /** What Vesta reads from savings with these fields. */
    private suspend fun savings(fields: String, holders: String = "[]"): HestiaBudgetSavings {
        val json = """{"status":"available",$fields,"holders":$holders}"""
        val forecast = ForecastJson.substringBefore(""","savings":""") + ""","savings":$json}"""
        return requireNotNull(month(forecast).forecast.available().savings)
    }

    private fun share(holder: HestiaBudgetAccountHolder?, leftNow: String?, stillToPay: String?, spare: String?) =
        HestiaBudgetSavingsShare(holder, leftNow?.toBigDecimal(), stillToPay?.toBigDecimal(), spare?.toBigDecimal())

    @Test
    fun readsTheBalancesByKindAndHolderWithHestiasTotals() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaBudgetApi(HestiaTransport {
            requests += it
            HestiaResponse(200, MoneyReply)
        })

        val sections = requireNotNull(api.money(access()) { true }).sections
        val request = requests.single()
        assertEquals("GET", request.method)
        assertEquals("/api/budget/analytics/money", request.path)
        assertEquals("0.110.0", request.contractVersion)
        assertEquals(DeviceBearer, request.bearerToken)
        assertTrue(request.query.isEmpty())

        assertEquals(HestiaBudgetAccountKind.entries, sections.map { it.kind })
        val current = sections.first()
        // The totals are hestia's: they differ here from what the accounts would add up to.
        assertEquals(listOf(amount("9000.5"), amount("70", "EUR")), current.totals)
        assertTrue(current.isIncomplete)
        assertTrue(current.showsHolders)
        assertEquals(
            listOf(Joint, HestiaBudgetAccountHolder.Person("Ola"), HestiaBudgetAccountHolder.Person("Jan"), null),
            current.groups.map { it.holder },
        )
        assertEquals(
            listOf(listOf(amount("5000")), listOf(amount("3000.5"), amount("70", "EUR")), listOf(amount("1000")), emptyList()),
            current.groups.map { it.totals },
        )
        assertEquals(
            listOf(listOf("joint"), listOf("ola", "ola-eur"), listOf("jan"), listOf("silent")),
            current.groups.map { group -> group.accounts.map { it.id } },
        )
        assertEquals(listOf(false, true, false, false), current.groups.map(current::showsSubtotal))

        val joint = current.groups.first().accounts.single()
        assertEquals("Example Bank · Everyday …\u20601234", joint.title)
        assertEquals(amount("4900"), joint.amount)
        assertEquals(amount("100"), joint.held)
        assertEquals(Instant.ofEpochSecond(1_798_030_000L), joint.fetchedAt)
        assertFalse(joint.isStale)
        val stale = current.groups[1].accounts.first()
        assertTrue(stale.isStale)
        assertNull("Nothing is blocked", stale.held)
        val silent = current.groups.last().accounts.single()
        assertEquals("Other Bank", silent.title)
        assertNull(silent.amount)
        assertNull(silent.fetchedAt)

        val cards = sections[1]
        assertEquals("What is owed, not what is available", amount("321.09"), cards.groups.single().accounts.single().amount)
        assertEquals(listOf(amount("321.09")), cards.totals)
        assertTrue(cards.showsHolders)
        assertFalse(cards.showsSubtotal(cards.groups.single()))
        assertFalse(cards.isIncomplete)
        val accounts = sections.flatMap { it.groups }.flatMap { it.accounts }
        assertTrue("Only a card has a limit, and this one's is set", accounts.none { it.lacksLimit })
    }

    @Test
    fun aCardWithoutALimitIsToldApartFromOneWithoutABalance() = runTest {
        val noDebt = MoneyReply.replace("\"debt\":\"321.09\"", "\"debt\":null")
        val noBalance = noDebt.replace("\"available\":\"678.91\"", "\"available\":null")
        for ((reply, lacksLimit) in listOf(noDebt to true, noBalance to false)) {
            val api = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, reply) })

            val cards = requireNotNull(api.money(access()) { true }).sections[1]
            assertEquals(HestiaBudgetAccountKind.CreditCard, cards.kind)
            assertTrue(cards.isIncomplete)
            assertEquals("A total of nothing would read as no debt", emptyList<HestiaBudgetAmount>(), cards.totals)
            val card = cards.groups.single().accounts.single()
            assertNull(card.amount)
            assertEquals(lacksLimit, card.lacksLimit)
        }
    }

    @Test
    fun balancesWithoutHoldersAreOneGroupPerKind() = runTest {
        for (holders in listOf("", "\"holders\":[],")) {
            val api = HestiaBudgetApi(HestiaTransport {
                HestiaResponse(200, """
                    {$holders"accounts":[
                       {"account_id":"a","kind":"current","bank_name":"Example Bank","currency":"PLN","status":"available","available":"10.10"},
                       {"account_id":"b","kind":"current","bank_name":"Other Bank","currency":"PLN","status":"available","available":"20.20"}],
                     "totals":[{"currency":"PLN","status":"available","current":"30.30","savings":"0","other":"0","card_debt":"0"}]}
                """.trimIndent())
            })

            val section = requireNotNull(api.money(access()) { true }).sections.single()
            assertEquals(listOf(amount("30.30")), section.totals)
            assertEquals(listOf("a", "b"), section.groups.single().accounts.map { it.id })
            assertFalse(section.showsHolders)
            assertFalse(section.showsSubtotal(section.groups.single()))
        }
    }

    @Test
    fun balancesKeepKindsStatusesAndHoldersThatHestiaMayAdd() = runTest {
        val api = HestiaBudgetApi(HestiaTransport {
            HestiaResponse(200, """
                {"holders":[],"accounts":[
                   {"account_id":"a","kind":"pension","bank_name":"Example Bank","currency":"PLN","status":"frozen","available":"10",
                    "holder":{"kind":"company","name":"Example Ltd"}},
                   {"account_id":"b","kind":"other","bank_name":"Example Bank","currency":"PLN","status":"available","available":"5",
                    "holder":{"kind":"trust","name":null}}],
                 "totals":[{"currency":"PLN","status":"partial","current":"0","savings":"0","other":"15","card_debt":"0"}]}
            """.trimIndent())
        })

        val section = requireNotNull(api.money(access()) { true }).sections.single()
        assertEquals(HestiaBudgetAccountKind.Other, section.kind)
        assertEquals(listOf(amount("15")), section.totals)
        assertEquals(
            listOf(HestiaBudgetAccountHolder.Other("Example Ltd"), HestiaBudgetAccountHolder.Other("trust")),
            section.groups.map { it.holder },
        )
    }

    /** Before 0.109.0 hestia refuses the unknown route like a lost permission. That must not close the budget. */
    @Test
    fun balancesThatAnOlderHestiaDoesNotOfferAreNotADenial() = runTest {
        fun api(status: Int, body: String = "") = HestiaBudgetApi(HestiaTransport { HestiaResponse(status, body) })

        assertNull(api(403, """{"ok":false,"error":"budget_forbidden"}""").money(access()) { true })
        assertNull(api(404).money(access()) { true })
        for ((status, kind) in listOf(
            401 to HestiaBudgetFailureKind.Unauthorized,
            500 to HestiaBudgetFailureKind.InvalidResponse,
            503 to HestiaBudgetFailureKind.Unavailable,
        )) {
            assertEquals(kind, fails<HestiaBudgetFailure> { api(status).money(access()) { true } }.kind)
        }
        for (broken in listOf(MoneyReply.replace("\"4900\"", "\"a lot\""), MoneyReply.replace("\"totals\"", "\"sums\""), "{}")) {
            val failure = fails<HestiaBudgetFailure> { api(200, broken).money(access()) { true } }
            assertEquals(HestiaBudgetFailureKind.InvalidResponse, failure.kind)
        }
    }

    private suspend inline fun <reified T : Throwable> fails(block: () -> Unit): T {
        try {
            block()
        } catch (failure: Throwable) {
            if (failure is T) return failure
            throw failure
        }
        error("Expected ${T::class.java.simpleName}")
    }

    private companion object {
        const val Actor = "fixture-budget-owner"
        const val OneOffKey = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val Origin = requireNotNull(HestiaOrigin.parse("https://budget.example.test"))
        val OtherOrigin = requireNotNull(HestiaOrigin.parse("https://other.example.test"))
        val DeviceBearer = "hdt1." + "a".repeat(43)
        val Session = HestiaSession(Origin, Actor, "synthetic-installation-bearer")

        fun access(): HestiaBudgetAccess = requireNotNull(HestiaBudgetAccess.from(credential(), authorization()))

        fun authorization(
            session: HestiaSession = Session,
            advertised: Boolean = true,
            canView: Boolean = true,
            hasPermission: Boolean = true,
            ownsBudget: Boolean = true,
        ): HestiaDeviceAuthorization {
            val permission = if (hasPermission) "\"budget.view\"" else ""
            val own = if (ownsBudget) """{"permissions":[$permission],"can_view":$canView,"can_use_receipts":false}"""
                else "null"
            val document = Json.parseToJsonElement("""
                {"user":"${session.user}","own_budget":$own,"delegated_receipts":null}
            """.trimIndent()) as JsonObject
            return HestiaDeviceAuthorization.decode(session, document, advertised)
        }

        fun credential(
            token: String = DeviceBearer,
            scope: String = "device",
            grants: String = "budget.view",
        ): HestiaDeviceCredential = requireNotNull(
            HestiaDeviceCredential.fromExchange(Session, credentialRecord(token, scope, grants)),
        )

        fun credentialRecord(
            token: String = DeviceBearer,
            scope: String = "device",
            grants: String = "budget.view",
            owner: String = Actor,
        ) = Json.parseToJsonElement("""
            {"token":"$token","token_id":"synthetic-slot","owner":"$owner","actor":"$Actor",
             "owner_key":"${"b".repeat(43)}","scope":"$scope","expires_at":"2035-01-02T03:04:05Z",
             "issued_permissions":["$grants"]}
        """.trimIndent()) as JsonObject

        val Joint = HestiaBudgetAccountHolder.Joint

        fun amount(value: String, currency: String = "PLN") = HestiaBudgetAmount(BigDecimal(value), currency)

        /** Two people, a joint account, a card and an account that nobody is named for. The name's case differs once. */
        val MoneyReply = """
        {
          "evaluated_at":1798030800,"evaluation_date":"2026-12-23","period":"2026-12","income_window":null,
          "accounts":[
            {"account_id":"ola","kind":"current","bank_name":"Example Bank","product":"Everyday","masked_suffix":"2222",
             "currency":"PLN","status":"stale","available":"3000.5","booked":"3000.5","held":"0.00","credit_limit":null,"debt":null,
             "for_later":"0","left_now":"3000.5","fetched_at":1797900000,"incomes":[],"holder":{"kind":"person","name":"Ola"}},
            {"account_id":"joint","kind":"current","bank_name":"Example Bank","product":"Everyday","masked_suffix":"1234",
             "currency":"PLN","status":"available","available":"4900","booked":"5000","held":"100","credit_limit":null,"debt":null,
             "for_later":"0","left_now":"4900","fetched_at":1798030000,"incomes":[],"holder":{"kind":"joint","name":null}},
            {"account_id":"jan","kind":"current","bank_name":"Other Bank","product":"","masked_suffix":"3333",
             "currency":"PLN","status":"available","available":"1000","booked":null,"held":null,"credit_limit":null,"debt":null,
             "for_later":null,"left_now":null,"fetched_at":1798030000,"incomes":[],"holder":{"kind":"person","name":"Jan"}},
            {"account_id":"ola-eur","kind":"current","bank_name":"Other Bank","product":null,"masked_suffix":"4444",
             "currency":"EUR","status":"available","available":"70","booked":"70","held":null,"credit_limit":null,"debt":null,
             "for_later":"0","left_now":"70","fetched_at":1798030000,"incomes":[],"holder":{"kind":"person","name":"ola"}},
            {"account_id":"silent","kind":"current","bank_name":"Other Bank","product":null,"masked_suffix":null,
             "currency":null,"status":"unavailable","available":null,"booked":null,"held":null,"credit_limit":null,"debt":null,
             "for_later":null,"left_now":null,"fetched_at":null,"incomes":[],"holder":null},
            {"account_id":"card","kind":"credit_card","bank_name":"Example Bank","product":"Card","masked_suffix":"9999",
             "currency":"PLN","status":"available","available":"678.91","booked":null,"held":null,"credit_limit":"1000",
             "debt":"321.09","for_later":null,"left_now":null,"fetched_at":1798030000,"incomes":[],
             "holder":{"kind":"person","name":"Jan"}},
            {"account_id":"savings","kind":"savings","bank_name":"Example Bank","product":null,"masked_suffix":"5555",
             "currency":"PLN","status":"available","available":"20000","booked":"20000","held":null,"credit_limit":null,"debt":null,
             "for_later":null,"left_now":null,"fetched_at":1798030000,"incomes":[],"holder":{"kind":"joint","name":null}},
            {"account_id":"unknown","kind":"unknown","bank_name":"Example Bank","product":null,"masked_suffix":"6666",
             "currency":"PLN","status":"available","available":"8","booked":"8","held":null,"credit_limit":null,"debt":null,
             "for_later":null,"left_now":null,"fetched_at":1798030000,"incomes":[],"holder":null}
          ],
          "totals":[
            {"currency":"PLN","status":"partial","current":"9000.5","savings":"20000","other":"8","card_debt":"321.09",
             "after_cards":null,"for_later":"0","left_now":null},
            {"currency":"EUR","status":"available","current":"70","savings":"0","other":"0","card_debt":"0",
             "after_cards":"70","for_later":"0","left_now":"70"}
          ],
          "holders":[
            {"holder":{"kind":"joint","name":null},"totals":[
              {"currency":"PLN","status":"available","current":"5000","savings":"20000","other":"0","card_debt":"0",
               "after_cards":"5000","for_later":"0","left_now":"5000"}]},
            {"holder":{"kind":"person","name":"Ola"},"totals":[
              {"currency":"PLN","status":"partial","current":"3000.5","savings":"0","other":"0","card_debt":"0",
               "after_cards":"3000.5","for_later":"0","left_now":null},
              {"currency":"EUR","status":"available","current":"70","savings":"0","other":"0","card_debt":"0",
               "after_cards":"70","for_later":"0","left_now":"70"}]},
            {"holder":{"kind":"person","name":"Jan"},"totals":[
              {"currency":"PLN","status":"available","current":"1000","savings":"0","other":"0","card_debt":"321.09",
               "after_cards":"678.91","for_later":"0","left_now":null}]},
            {"holder":null,"totals":[
              {"currency":"PLN","status":"partial","current":"0","savings":"0","other":"8","card_debt":"0",
               "after_cards":null,"for_later":"0","left_now":null}]}
          ]
        }
        """.trimIndent()

        const val VersionRefusal = """{"ok":false,"error":"budget_analytics_contract_version_invalid"}"""
        const val SummaryJson = """{"start_budget":"8000","spent":"3250","remaining":"4750"}"""

        /** The example of hestia #561, with an expected income, a person who is short and an account nobody is named for. */
        const val ForecastJson = """{"status":"within_budget","budget":"8250","expected_income":"250","spent":"3250",
             "unsettled":{"amount":"120","complete":true},
             "fixed":{"amount":"1800","budget_amount":"600","items":[
               {"source":"recurring","schedule_id":null,"label":"Gym","amount":"300","budget_amount":"300",
                "expected_date":"2030-04-25","overdue":false,"approximate":false}]},
             "everyday":{"start":"2030-03-21","end":"2030-04-19","days":30,"spent":"3000","daily":"100",
                "days_left":10,"expected":"1000"},
             "month_end":{"spent":"4970","remaining":"3280"},"runs_out_on":null,
             "days":[{"date":"2030-04-20","before":"3120","after":"3120"}],"savings":{"status":"available",
             "left_now":"11000","still_to_pay":"2800","spare":"8200","holders":[
               {"holder":{"kind":"joint","name":null},"left_now":"4000","still_to_pay":"1800","spare":"2200"},
               {"holder":{"kind":"person","name":"Anna"},"left_now":"5000","still_to_pay":"500","spare":"4500"},
               {"holder":{"kind":"person","name":"Ben"},"left_now":"-1000","still_to_pay":"500","spare":"-1500"},
               {"holder":null,"left_now":null,"still_to_pay":"0","spare":null}]}}"""

        /** The example of hestia #772. */
        const val RunwayJson = """{"status":"available","savings":"6000","balance_date":"2030-04-02",
             "monthly_spending":"2000","months":"3.0","from":"2030-01","to":"2030-03"}"""

        fun forecastReply(
            forecast: String?, currentMonth: String = "2030-04", summary: String = SummaryJson, runway: String? = null,
        ) = HestiaResponse(200, """
                {"period":"2030-04","current_month":"$currentMonth","currency":"PLN","available_currencies":["PLN"],
                 "summary":$summary,"category_spend":[]${forecast?.let { ""","forecast":$it""" }.orEmpty()}
                 ${runway?.let { ""","savings_runway":$it""" }.orEmpty()}}
            """.trimIndent())

        fun monthReply() = HestiaResponse(200, """
            {
              "period":"2026-03","current_month":"2026-04","currency":"EUR","available_currencies":["EUR","PLN"],
              "coverage":{"ledger_as_of":1774900000.25},
              "summary":{"start_budget":"300.00","spent":"320.10","remaining":"-20.10"},
              "pace":{"status":"runs_out","projected_month_spend":{"numerator":"1540.10","denominator":3},
                      "exhaustion_day":18},
              "category_spend":[
                {"category_id":"fixture-shared","name":"Fixture internal name","display_name":"Fixture display",
                 "display_label":"Fixture label","one_off_key":"$OneOffKey","color_hue":358,"net_spending":"120.30",
                 "limit":{"monthly_limit":"100.00","percent_used_floor":"120","status":"exceeded"}},
                {"category_id":"fixture-shared","name":"Fixture internal name","display_name":"Fixture display name",
                 "net_spending":"199.80","limit":null},
                {"category_id":"fixture-legacy","name":"Legacy fixture","net_spending":"0","one_off":true},
                {"category_id":null,"name":null,"net_spending":"0","limit":null}
              ]
            }
        """.trimIndent())
    }
}
