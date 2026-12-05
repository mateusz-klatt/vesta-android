package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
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
class HestiaConnectionViewModelTest {
    private val first = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val second = requireNotNull(HestiaOrigin.parse("https://other.example"))
    private val loginReply = HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
    private val summary = HestiaResponse(200, """{"summary":{"total":2,"confirmed":1,"unknown":1},"mode":"home"}""")

    @Test
    fun invalidOriginStaysOnAddressPageWithoutSendingARequest() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val model = HestiaConnectionViewModel(
            HestiaApi(HestiaTransport { request ->
                requests += request
                HestiaResponse(401)
            }),
            requestScope = backgroundScope,
        )
        val invalid = "http://hestia.example"

        model.editAddress(invalid)
        model.connect()
        runCurrent()

        assertTrue(requests.isEmpty())
        assertEquals(
            HestiaConnectionUi(address = invalid, message = R.string.hestia_invalid_address),
            model.ui.value,
        )
        model.editAddress(first.address)
        assertEquals(HestiaConnectionUi(address = first.address), model.ui.value)
    }

    @Test
    fun anUnexpectedRequestErrorFailsTheRequestInsteadOfTheApp() = runTest {
        val model = HestiaConnectionViewModel(
            HestiaApi(HestiaTransport { error("Fixture platform failure") }),
            requestScope = backgroundScope,
        )
        model.editAddress(first.address)
        model.connect()
        runCurrent()

        assertEquals(
            HestiaConnectionUi(address = first.address, message = R.string.hestia_invalid_response),
            model.ui.value,
        )
    }

    @Test
    fun aCancelledRequestIsNotReportedAsAFailure() = runTest {
        val model = HestiaConnectionViewModel(
            HestiaApi(HestiaTransport { throw kotlinx.coroutines.CancellationException("Fixture cancellation") }),
            requestScope = backgroundScope,
        )
        model.editAddress(first.address)
        model.connect()
        runCurrent()

        assertEquals(HestiaConnectionUi(address = first.address), model.ui.value)
    }

    @Test
    fun authenticationOffDisconnectsLocallyWithoutLogout() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/discovery" -> summary
                else -> error("Unexpected request")
            }
        })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        assertEquals(
            HestiaConnectionPage.Home(
                first, HestiaIdentity.AuthenticationOff, HestiaHomeSummary(2, 1, 1, "home"),
            ),
            model.ui.value.page,
        )

        model.signOut()
        runCurrent()

        assertEquals(HestiaConnectionUi(address = first.address), model.ui.value)
        assertEquals(listOf("/api/whoami", "/api/discovery"), requests.map { it.path })
        assertTrue(requests.all { it.bearerToken == null })
    }

    @Test
    fun forbiddenDiscoveryKeepsTheVerifiedSessionWithoutRoomData() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) {
                    HestiaResponse(401)
                } else {
                    HestiaResponse(200, """{"user":"viewer","role":"viewer"}""")
                }
                "/api/login" -> loginReply
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected request")
            }
        })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()

        model.signIn("viewer", "fake-password")
        runCurrent()

        val page = model.ui.value.page as HestiaConnectionPage.Home
        assertEquals(HestiaIdentity.User("viewer", HestiaRole.Viewer), page.identity)
        assertNull(page.summary)
        assertNull(model.ui.value.message)
        assertFalse(requests.any { it.path == "/api/logout" })

        model.changeServer()
        runCurrent()
        val logout = requests.single { it.path == "/api/logout" }
        assertEquals(first, logout.origin)
        assertEquals("fake-session-token", logout.bearerToken)
    }

    @Test
    fun wrongIdentityStillClosesTheCandidateBeforeAnyDiscovery() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
                    else HestiaResponse(200, """{"user":"other-fixture","role":"viewer"}""")
                "/api/login" -> loginReply
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected request")
            }
        })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        model.signIn("viewer", "fake-password")
        runCurrent()

        assertEquals(HestiaConnectionPage.SignIn(first), model.ui.value.page)
        assertEquals(R.string.hestia_invalid_response, model.ui.value.message)
        assertTrue(requests.none { it.path == "/api/discovery" })
        assertEquals("fake-session-token", requests.single { it.path == "/api/logout" }.bearerToken)
    }

    @Test
    fun lateLoginCannotReplaceTheNewServerOrSendItsBearerThere() = runTest {
        val login = CompletableDeferred<HestiaResponse>()
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/whoami" -> if (request.origin == first) {
                    HestiaResponse(401)
                } else {
                    HestiaResponse(200, """{"user":null,"role":null}""")
                }
                "/api/login" -> withContext(NonCancellable) { login.await() }
                "/api/discovery" -> summary
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected request")
            }
        })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        assertEquals(HestiaConnectionPage.SignIn(first), model.ui.value.page)
        val replacement = HestiaConnectionPage.Home(
            second, HestiaIdentity.AuthenticationOff, HestiaHomeSummary(2, 1, 1, "home"),
        )
        try {
            model.signIn("viewer", "fake-password")
            model.signIn("viewer", "fake-password")
            runCurrent()
            assertTrue(model.ui.value.isBusy)
            assertEquals(1, requests.count { it.path == "/api/login" })

            model.changeServer()
            model.editAddress(second.address)
            model.connect()
            runCurrent()
            assertEquals(replacement, model.ui.value.page)
        } finally {
            login.complete(loginReply)
        }

        runCurrent()
        assertEquals(replacement, model.ui.value.page)
        val newOriginRequests = requests.filter { it.origin == second }
        assertEquals(listOf("/api/whoami", "/api/discovery"), newOriginRequests.map { it.path })
        assertTrue(newOriginRequests.all { it.bearerToken == null && it.body == null })
    }

    @Test
    fun signOutDropsLocalHomeBeforeBestEffortLogout() = runTest {
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) {
                    HestiaResponse(401)
                } else {
                    HestiaResponse(200, """{"user":"viewer","role":"viewer"}""")
                }
                "/api/login" -> loginReply
                "/api/discovery" -> summary
                "/api/logout" -> throw HestiaFailure(HestiaFailureKind.Network)
                else -> error("Unexpected request")
            }
        })
        val model = HestiaConnectionViewModel(api, requestScope = backgroundScope)
        model.editAddress(first.address)
        model.connect()
        runCurrent()
        model.signIn("viewer", "fake-password")
        runCurrent()
        assertTrue(model.ui.value.page is HestiaConnectionPage.Home)

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(first), model.ui.value.page)
        assertFalse(requests.any { it.path == "/api/logout" })
        model.changeServer()
        model.editAddress(second.address)
        runCurrent()
        val logout = requests.single { it.path == "/api/logout" }
        assertEquals("POST", logout.method)
        assertEquals(first, logout.origin)
        assertEquals("fake-session-token", logout.bearerToken)
        assertEquals(HestiaConnectionUi(address = second.address), model.ui.value)
    }
}
