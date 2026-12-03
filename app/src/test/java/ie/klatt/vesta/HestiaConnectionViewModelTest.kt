package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaConnectionViewModelTest {
    private val first = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
    private val second = requireNotNull(HestiaOrigin.parse("https://other.example"))
    private val loginReply = HestiaResponse(200, """{"ok":true,"user":"viewer","token":"fake-session-token"}""")
    private val summary = HestiaResponse(200, """{"summary":{"total":2,"confirmed":1,"unknown":1},"mode":"home"}""")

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
