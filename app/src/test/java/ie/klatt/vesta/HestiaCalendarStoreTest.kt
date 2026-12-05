package ie.klatt.vesta

import java.time.ZonedDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaCalendarStoreTest {
    @Test
    fun probesOncePerBindingAndOpensTheLocalThirtyDayWindow() = runTest {
        val fixture = Fixture(backgroundScope, instances = { page("First event", truncated = true) })
        fixture.bind()
        fixture.store.open()
        assertNull(fixture.store.ui.value.agenda)
        runCurrent()
        fixture.bind()
        runCurrent()

        assertTrue(fixture.store.ui.value.isAvailable)
        assertEquals(listOf(FeaturesPath, CapabilitiesPath), fixture.requests.map { it.path })
        fixture.store.open()
        assertEquals(HestiaCalendarContent.Loading, fixture.agenda.content)
        runCurrent()

        assertEquals(
            mapOf("from" to "2026-03-29", "to" to "2026-04-28", "tz" to "Europe/Warsaw"),
            fixture.agendaRequests.single().query,
        )
        assertEquals(listOf("Home", "Work"), fixture.agenda.groups)
        assertNull(fixture.agenda.selectedGroup)
        val content = fixture.agenda.content as HestiaCalendarContent.Loaded
        assertTrue(content.truncated)
        assertEquals("First event", content.days.single().occurrences.single().summary)
    }

    @Test
    fun refreshKeepsSameGroupDataAndIgnoresALateDenialAfterSelectionChanges() = runTest {
        val late = CompletableDeferred<HestiaResponse>()
        var loads = 0
        val fixture = Fixture(backgroundScope, instances = { request ->
            val load = ++loads
            assertEquals(if (load == 3) "Work" else null, request.query["group"])
            when (load) {
                1 -> page("Home event")
                2 -> withContext(NonCancellable) { late.await() }
                3 -> page("Work event", group = "Work")
                else -> page("Latest home event")
            }
        })
        try {
            fixture.bind()
            runCurrent()
            fixture.store.open()
            runCurrent()
            val initial = fixture.agenda.content
            fixture.store.refresh()
            runCurrent()
            assertEquals(initial, fixture.agenda.content)
            assertTrue(fixture.agenda.isRefreshing)

            fixture.store.selectGroup("Unknown")
            assertEquals(2, fixture.agendaRequests.size)
            fixture.store.selectGroup("Work")
            assertEquals(HestiaCalendarContent.Loading, fixture.agenda.content)
            assertFalse(fixture.agenda.isRefreshing)
            runCurrent()
            assertEquals("Work", fixture.agenda.selectedGroup)
            assertEquals("Work event", fixture.summary)
            late.complete(HestiaResponse(401))
            runCurrent()
            assertEquals("Work event", fixture.summary)
            assertTrue(fixture.denials.isEmpty())

            fixture.store.selectGroup("Home")
            runCurrent()
            assertNull(fixture.agenda.selectedGroup)
            assertEquals("Latest home event", fixture.summary)
        } finally {
            late.complete(HestiaResponse(401))
        }
    }

    @Test
    fun refreshUsesTheCurrentZoneAndDoesNotKeepDataFromAnEarlierWindow() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.bind()
        runCurrent()
        fixture.store.open()
        runCurrent()
        fixture.now = ZonedDateTime.parse("2026-04-02T00:15:00-03:00[America/Sao_Paulo]")

        fixture.store.refresh()
        assertEquals(HestiaCalendarContent.Loading, fixture.agenda.content)
        assertFalse(fixture.agenda.isRefreshing)
        runCurrent()
        assertEquals(
            mapOf("from" to "2026-04-02", "to" to "2026-05-02", "tz" to "America/Sao_Paulo"),
            fixture.agendaRequests.last().query,
        )
    }

    @Test
    fun groupMissingFromThePageReloadsTheCurrentDefault() = runTest {
        var loads = 0
        val fixture = Fixture(backgroundScope, instances = {
            when (++loads) {
                1 -> page("First home event")
                2 -> page("Stale group event", group = "Work", groups = listOf("Home"))
                else -> page("Latest home event", groups = listOf("Home"))
            }
        })
        fixture.bind()
        runCurrent()
        fixture.store.open()
        runCurrent()
        fixture.store.selectGroup("Work")
        runCurrent()

        assertEquals(listOf(null, "Work", null), fixture.agendaRequests.map { it.query["group"] })
        assertEquals(listOf("Home"), fixture.agenda.groups)
        assertNull(fixture.agenda.selectedGroup)
        assertEquals("Latest home event", fixture.summary)
    }

    @Test
    fun closeAndUnbindDiscardResponsesEvenWhenTheTransportCannotCancel() = runTest {
        val late = CompletableDeferred<HestiaResponse>()
        var loads = 0
        val fixture = Fixture(backgroundScope, instances = {
            if (++loads == 1) withContext(NonCancellable) { late.await() } else page("Current event")
        })
        try {
            fixture.bind()
            runCurrent()
            fixture.store.open()
            runCurrent()
            fixture.store.close()
            assertTrue(fixture.store.ui.value.isAvailable)
            assertNull(fixture.store.ui.value.agenda)
            fixture.store.open()
            runCurrent()
            assertEquals("Current event", fixture.summary)
            fixture.store.unbind()
            late.complete(HestiaResponse(403))
            runCurrent()

            assertEquals(HestiaCalendarState(), fixture.store.ui.value)
            assertEquals(1, fixture.requests.count { it.path == FeaturesPath })
        } finally {
            late.complete(HestiaResponse(403))
        }
    }

    @Test
    fun aReplacedBindingIgnoresAnOldProbeAndHidesCalendarIfTheNewServerIsOlder() = runTest {
        val late = CompletableDeferred<HestiaResponse>()
        val fixture = Fixture(backgroundScope, features = { request ->
            if (request.origin == Origin) withContext(NonCancellable) { late.await() } else HestiaResponse(404)
        })
        try {
            fixture.bind()
            runCurrent()
            fixture.store.bind(OtherOrigin, HestiaIdentity.AuthenticationOff, null)
            runCurrent()
            fixture.store.open()
            late.complete(HestiaResponse(401))
            runCurrent()

            assertEquals(HestiaCalendarState(), fixture.store.ui.value)
            assertTrue(fixture.denials.isEmpty())
            assertEquals(listOf(Origin, OtherOrigin), fixture.requests.map { it.origin })
        } finally {
            late.complete(HestiaResponse(401))
        }
    }

    @Test
    fun forbiddenAgendaClosesAndProbesExactlyOnce() = runTest {
        var probes = 0
        val fixture = Fixture(
            backgroundScope,
            capabilities = { if (++probes == 1) Allowed else HestiaResponse(403) },
            instances = { HestiaResponse(403) },
        )
        fixture.bind()
        runCurrent()
        fixture.store.open()
        runCurrent()

        assertEquals(HestiaCalendarState(), fixture.store.ui.value)
        assertEquals(2, fixture.requests.count { it.path == FeaturesPath })
        assertEquals(2, probes)
        fixture.store.open()
        runCurrent()
        assertEquals(1, fixture.agendaRequests.size)
        assertTrue(fixture.denials.isEmpty())
    }

    @Test
    fun unauthorizedClearsTheBindingAndNotifiesItsOwner() = runTest {
        val fixture = Fixture(backgroundScope, instances = { HestiaResponse(401) })
        fixture.bind()
        runCurrent()
        fixture.store.open()
        runCurrent()

        assertEquals(HestiaCalendarState(), fixture.store.ui.value)
        assertEquals(listOf(Origin to Session), fixture.denials)
        fixture.store.refreshAvailability()
        runCurrent()
        assertEquals(1, fixture.requests.count { it.path == FeaturesPath })
    }

    @Test
    fun distinguishesDisabledUnavailableAndMalformedResponses() = runTest {
        val responses = ArrayDeque(listOf(
            HestiaResponse(200, """{"enabled":false,"groups":[],"instances":[],"truncated":false}"""),
            HestiaResponse(503),
            HestiaResponse(200, "{}"),
        ))
        val fixture = Fixture(backgroundScope, instances = { responses.removeFirst() })
        fixture.bind()
        runCurrent()
        fixture.store.open()
        runCurrent()
        assertEquals(HestiaCalendarContent.Disabled, fixture.agenda.content)

        fixture.store.refresh()
        runCurrent()
        assertEquals(HestiaCalendarContent.Unavailable, fixture.agenda.content)

        fixture.store.refresh()
        runCurrent()
        assertEquals(HestiaCalendarContent.Failed(), fixture.agenda.content)
        assertTrue(fixture.store.ui.value.isAvailable)
    }

    @Test
    fun transientProbeFailuresKeepTheLastKnownAvailabilityButForbiddenHidesCalendar() = runTest {
        var failure: HestiaFailureKind? = null
        val fixture = Fixture(backgroundScope, capabilities = {
            failure?.let { throw HestiaFailure(it) } ?: Allowed
        })
        fixture.bind()
        runCurrent()
        assertTrue(fixture.store.ui.value.isAvailable)

        for (kind in listOf(HestiaFailureKind.Network, HestiaFailureKind.InvalidResponse)) {
            failure = kind
            fixture.store.refreshAvailability()
            runCurrent()
            assertTrue(fixture.store.ui.value.isAvailable)
        }
        assertTrue(fixture.denials.isEmpty())

        failure = HestiaFailureKind.Forbidden
        fixture.store.refreshAvailability()
        runCurrent()
        assertEquals(HestiaCalendarState(), fixture.store.ui.value)

        failure = HestiaFailureKind.Network
        fixture.store.refreshAvailability()
        runCurrent()
        assertFalse(fixture.store.ui.value.isAvailable)
        assertEquals(5, fixture.requests.count { it.path == CapabilitiesPath })
    }

    @Test
    fun reprobesKeepALoadedAgendaOnlyForRetryableWireReplies() = runTest {
        val malformed = HestiaResponse(200, """{"user":"viewer","installation_permissions":"calendar.view"}""")
        val unavailable = HestiaResponse(503)
        val definitive = listOf(
            HestiaResponse(302),
            HestiaResponse(404),
            HestiaResponse(200, """{"user":"viewer","installation_permissions":["ioc.view"]}"""),
        )
        for (reply in listOf(malformed, unavailable) + definitive) {
            var probes = 0
            val fixture = Fixture(backgroundScope, capabilities = { if (++probes == 1) Allowed else reply })
            fixture.bind()
            runCurrent()
            fixture.store.open()
            runCurrent()
            assertEquals("Example event", fixture.summary)

            fixture.store.refreshAvailability()
            runCurrent()

            assertEquals(2, probes)
            if (reply in definitive) {
                assertEquals(HestiaCalendarState(), fixture.store.ui.value)
            } else {
                assertTrue(fixture.store.ui.value.isAvailable)
                assertEquals("Example event", fixture.summary)
            }
            assertTrue(fixture.denials.isEmpty())
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        features: suspend (HestiaRequest) -> HestiaResponse = { Features },
        capabilities: suspend (HestiaRequest) -> HestiaResponse = { Allowed },
        instances: suspend (HestiaRequest) -> HestiaResponse = { page("Example event") },
    ) {
        var now = ZonedDateTime.parse("2026-03-29T00:30:00+01:00[Europe/Warsaw]")
        val requests = mutableListOf<HestiaRequest>()
        val denials = mutableListOf<Pair<HestiaOrigin, HestiaSession?>>()
        val store = HestiaCalendarStore(
            scope,
            HestiaCalendarApi(HestiaTransport { request ->
                requests += request
                when (request.path) {
                    FeaturesPath -> features(request)
                    CapabilitiesPath -> capabilities(request)
                    InstancesPath -> instances(request)
                    else -> error("Unexpected request")
                }
            }),
            onUnauthorized = { origin, session -> denials += origin to session },
            now = { now },
        )
        val agenda: HestiaCalendarUi get() = requireNotNull(store.ui.value.agenda)
        val agendaRequests: List<HestiaRequest> get() = requests.filter { it.path == InstancesPath }
        val summary: String get() =
            (agenda.content as HestiaCalendarContent.Loaded).days.single().occurrences.single().summary

        fun bind() = store.bind(Origin, HestiaIdentity.User("viewer", HestiaRole.Viewer), Session)
    }

    private companion object {
        const val FeaturesPath = "/api/auth/features"
        const val CapabilitiesPath = "/api/me/capabilities"
        const val InstancesPath = "/api/calendars/instances"
        val Origin = requireNotNull(HestiaOrigin.parse("https://calendar.example.test"))
        val OtherOrigin = requireNotNull(HestiaOrigin.parse("https://other.example.test"))
        val Session = HestiaSession(Origin, "viewer", "synthetic-token")
        val Features = HestiaResponse(200, """{"auth_contract":2,"features":["calendar_instances","capabilities"]}""")
        val Allowed = HestiaResponse(200, """{"user":"viewer","installation_permissions":["calendar.view"]}""")

        fun page(
            summary: String,
            group: String = "Home",
            groups: List<String> = listOf("Home", "Work"),
            truncated: Boolean = false,
        ): HestiaResponse {
            val groupObjects = groups.joinToString(",") { """{"id":"$it"}""" }
            return HestiaResponse(200, """
                {"enabled":true,"groups":[$groupObjects],"truncated":$truncated,"instances":[{
                  "instance_id":"event","event_id":"event","revision":1,"group":"$group",
                  "summary":"$summary","location":"","start":{"date":"2026-03-29"},
                  "end":{"date":"2026-03-30"},"all_day":true,"status":"confirmed","recurrence_id":null
                }]}
            """.trimIndent())
        }
    }
}
