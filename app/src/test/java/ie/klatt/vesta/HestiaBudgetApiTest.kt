package ie.klatt.vesta

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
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
                    {"id":"fixture-fraction","color_hue":12.5},
                    {"category_id":"fixture-monthly-key","color_hue":36},
                    {"id":12,"color_hue":36},
                    {"id":" ","color_hue":36},
                    true
                ]}
            """.trimIndent())
        })

        assertEquals(mapOf("fixture-zero" to 0, "fixture-last" to 359), api.categoryHues(access()) { true })
        val request = requests.single()
        assertEquals(Origin, request.origin)
        assertEquals("GET", request.method)
        assertEquals("/api/budget/analytics/categories", request.path)
        assertEquals(DeviceBearer, request.bearerToken)
        assertTrue(request.query.isEmpty())
        assertNull(request.body)
    }

    @Test
    fun categoryHuesRejectsInvalidEnvelopesAndDiscardsResponsesForStaleAccess() = runTest {
        val access = access()
        val invalid = HestiaBudgetApi(HestiaTransport { HestiaResponse(200, """{"categories":null}""") })
        assertEquals(HestiaBudgetFailureKind.InvalidResponse, fails<HestiaBudgetFailure> {
            invalid.categoryHues(access) { true }
        }.kind)

        var current = true
        var requests = 0
        val forbidden = HestiaBudgetApi(HestiaTransport {
            requests++
            current = false
            HestiaResponse(403)
        })
        fails<CancellationException> { forbidden.categoryHues(access) { current } }
        fails<CancellationException> { forbidden.categoryHues(access) { current } }
        assertEquals(1, requests)

        assertEquals(HestiaBudgetFailureKind.Forbidden, fails<HestiaBudgetFailure> {
            forbidden.categoryHues(access) { true }
        }.kind)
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
        assertNull(HestiaDeviceCredential.fromExchange(Session, credentialRecord(owner = "delegated-ledger-fixture")))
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
