package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaLiveHomeTest {
    private val origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))

    @Test
    fun catchesUpAcrossReconnectAndStopsWithTheScreen() = runTest {
        var connections = 0
        var reads = 0
        var streamClosed = false
        val source = HestiaEventSource { selected, bearer ->
            assertEquals(origin, selected)
            assertEquals(null, bearer)
            flow {
                connections++
                if (connections == 2) {
                    try {
                        emit(emptySet())
                        awaitCancellation()
                    } finally {
                        streamClosed = true
                    }
                } else {
                    emit(emptySet())
                }
            }
        }
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> authenticationOff
                "/api/discovery" -> discovery(++reads)
                else -> error("Unexpected request")
            }
        }, source)
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(origin.address)
        model.connect()
        runCurrent()
        assertEquals(1, model.total())

        val screen = backgroundScope.launch { model.watchHome() }
        runCurrent()
        assertEquals(2, model.total())
        advanceTimeBy(1_250)
        runCurrent()
        assertEquals(2, connections)
        assertEquals(3, model.total())

        screen.cancel()
        runCurrent()
        assertTrue(streamClosed)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(2, connections)
    }

    @Test
    fun manualRefreshWorksWhenEventsAreForbiddenAndExpiredAuthClearsTheSnapshot() = runTest {
        var discoveryReply = discovery(1)
        val events = HestiaEventSource { _, _ ->
            flow { throw HestiaFailure(HestiaFailureKind.Forbidden) }
        }
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> authenticationOff
                "/api/discovery" -> discoveryReply
                else -> error("Unexpected request")
            }
        }, events)
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(origin.address)
        model.connect()
        runCurrent()
        model.watchHome()

        discoveryReply = discovery(2)
        model.refreshHome()
        runCurrent()
        assertFalse(model.ui.value.isBusy)
        assertEquals(2, model.total())

        discoveryReply = HestiaResponse(401)
        model.refreshHome()
        runCurrent()
        assertEquals(HestiaConnectionPage.SignIn(origin), model.ui.value.page)
        assertEquals(R.string.hestia_pairing_sign_in_required, model.ui.value.message)
    }

    @Test
    fun usesDiscoveryAsAFallbackWhenTheLiveStreamIsUnavailable() = runTest {
        var reads = 0
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> authenticationOff
                "/api/discovery" -> discovery(++reads)
                else -> error("Unexpected request")
            }
        }, HestiaEventSource { _, _ ->
            flow { throw HestiaFailure(HestiaFailureKind.Network) }
        })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(origin.address)
        model.connect()
        runCurrent()
        assertEquals(1, model.total())

        backgroundScope.launch { model.watchHome() }
        runCurrent()
        assertEquals(2, model.total())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, model.total())
    }

    @Test
    fun retriesAFailedDiscoveryAfterConnectingEvenIfNoOtherEventArrives() = runTest {
        var reads = 0
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> authenticationOff
                "/api/discovery" -> when (++reads) {
                    1 -> discovery(1)
                    2 -> HestiaResponse(503)
                    else -> discovery(2)
                }
                else -> error("Unexpected request")
            }
        }, HestiaEventSource { _, _ ->
            flow {
                emit(emptySet())
                awaitCancellation()
            }
        })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(origin.address)
        model.connect()
        runCurrent()
        assertEquals(1, model.total())

        backgroundScope.launch { model.watchHome() }
        runCurrent()
        assertEquals(3, reads)
        assertEquals(2, model.total())
    }

    @Test
    fun neverAppliesARefreshThatReturnedAfterChangingServer() = runTest {
        val refresh = CompletableDeferred<HestiaResponse>()
        var reads = 0
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> authenticationOff
                "/api/discovery" -> if (++reads == 1) discovery(1) else refresh.await()
                else -> error("Unexpected request")
            }
        }, HestiaEventSource { _, _ -> flow { emit(emptySet()) } })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(origin.address)
        model.connect()
        runCurrent()

        val screen = backgroundScope.launch { model.watchHome() }
        runCurrent()
        assertEquals(2, reads)
        model.changeServer()
        refresh.complete(discovery(2))
        runCurrent()

        assertEquals(HestiaConnectionPage.Address, model.ui.value.page)
        assertTrue(screen.isCancelled)
    }

    @Test
    fun dropsRoomsAfterRevocationAndRestoresAccessWithoutReauthentication() = runTest {
        var discoveryReply = discovery(1)
        var streamFailure = HestiaFailureKind.Forbidden
        var streams = 0
        val events = HestiaEventSource { selected, bearer ->
            assertEquals(origin, selected)
            assertEquals("fake-session-token", bearer)
            streams++
            flow { throw HestiaFailure(streamFailure) }
        }
        var loggedOut = false
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
                    else HestiaResponse(200, """{"user":"viewer","role":"viewer"}""")
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
                "/api/discovery" -> {
                    assertEquals("fake-session-token", request.bearerToken)
                    discoveryReply
                }
                "/api/logout" -> {
                    assertEquals(origin, request.origin)
                    assertEquals("fake-session-token", request.bearerToken)
                    loggedOut = true
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected request")
            }
        }, events)
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(origin.address)
        model.connect()
        runCurrent()
        model.signIn("viewer", "fake-password")
        runCurrent()
        assertEquals(1, model.total())

        discoveryReply = HestiaResponse(403)
        model.watchHome()
        runCurrent()
        assertNull((model.ui.value.page as HestiaConnectionPage.Home).summary)
        assertNull(model.ui.value.message)
        model.watchHome()
        assertEquals(1, streams)
        assertFalse(loggedOut)

        discoveryReply = discovery(2)
        model.refreshHome()
        runCurrent()
        assertEquals(2, model.total())

        streamFailure = HestiaFailureKind.Unauthorized
        model.watchHome()
        assertEquals(HestiaConnectionPage.SignIn(origin), model.ui.value.page)
        assertEquals(R.string.hestia_session_ended, model.ui.value.message)
        assertFalse(loggedOut)
    }

    @Test
    fun marksTheDevicesOfALiveEventForAMomentAndForgetsThemWithTheSession() = runTest {
        val frames = Channel<Set<String>>(Channel.UNLIMITED)
        var reads = 0
        var held: CompletableDeferred<Unit>? = null
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> authenticationOff
                "/api/discovery" -> {
                    held?.await()
                    discovery(++reads)
                }
                else -> error("Unexpected request")
            }
        }, HestiaEventSource { _, _ -> frames.receiveAsFlow() })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        val marked = model.changedDevices.nodes
        fun pass(millis: Long) {
            advanceTimeBy(millis)
            runCurrent()
        }
        model.editAddress(origin.address)
        model.connect()
        runCurrent()
        backgroundScope.launch { model.watchHome() }
        frames.trySend(emptySet())
        runCurrent()
        assertEquals(2, reads)
        assertEquals(emptySet<String>(), marked.value)
        pass(250)

        // Marked at once, while the new state is still being read.
        held = CompletableDeferred()
        frames.trySend(setOf("7", "9"))
        runCurrent()
        assertEquals(2, reads)
        assertEquals(setOf("7", "9"), marked.value)
        held.complete(Unit)
        pass(1_000)
        assertEquals(3, reads)

        // One that changes again stays marked for the whole time from then on.
        frames.trySend(setOf("7"))
        runCurrent()
        pass(HestiaChangedDevices.MarkMillis - 1_000)
        assertEquals(setOf("7"), marked.value)
        pass(999)
        assertEquals(setOf("7"), marked.value)
        pass(1)
        assertEquals(emptySet<String>(), marked.value)

        frames.trySend(setOf("9"))
        runCurrent()
        assertEquals(setOf("9"), marked.value)
        model.changeServer()
        assertEquals(emptySet<String>(), marked.value)
    }

    private fun HestiaConnectionViewModel.total() =
        requireNotNull((ui.value.page as HestiaConnectionPage.Home).summary).total

    private fun discovery(total: Int) =
        HestiaResponse(200, """{"summary":{"total":$total,"confirmed":$total,"unknown":0},"devices":{}}""")

    private companion object {
        val authenticationOff = HestiaResponse(200, """{"user":null,"role":null}""")
    }
}
