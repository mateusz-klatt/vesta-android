package ie.klatt.vesta

import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HestiaInstallationSessionNavigationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun reopensTheVerifiedServerWithoutASecondPasswordAndClearsItOnSignOut() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val requests = mutableListOf<HestiaRequest>()
        val api = HestiaApi(HestiaTransport { request ->
            requests += request
            assertEquals(Origin, request.origin)
            assertEquals(Bearer, request.bearerToken)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val home = model.ui.first { it.page is HestiaConnectionPage.Home }.page as HestiaConnectionPage.Home
        assertEquals(Origin, home.origin)
        assertNull(home.summary)
        assertEquals(listOf("/api/whoami", "/api/discovery"), requests.map { it.path })

        model.signOut()
        model.ui.first { it.page is HestiaConnectionPage.SignIn && !it.isBusy }
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun failedSignOutStaysPendingAfterStorageAndConnectivityRecoverAndAppRestarts() = runTest {
        assertPendingSignOutSurvivesRestart(HestiaSignOutDestination.SignIn, HestiaConnectionPage.SignIn(Origin))
    }

    @Test
    fun failedChangeServerStaysPendingAfterStorageAndConnectivityRecoverAndAppRestarts() = runTest {
        assertPendingSignOutSurvivesRestart(HestiaSignOutDestination.Address, HestiaConnectionPage.Address)
    }

    private suspend fun TestScope.assertPendingSignOutSurvivesRestart(
        destination: HestiaSignOutDestination,
        signedOutPage: HestiaConnectionPage,
    ) {
        val directory = folder.newFolder()
        val journal = folder.newFolder()
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(directory, keys, journal)
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        var online = true
        var revoked = false
        val logoutRetried = CompletableDeferred<Unit>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            assertEquals(Origin, request.origin)
            assertTrue(request.bearerToken == Bearer)
            when (request.path) {
                "/api/whoami" -> if (revoked) HestiaResponse(401) else HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    if (!online) throw HestiaFailure(HestiaFailureKind.Network)
                    revoked = true
                    logoutRetried.complete(Unit)
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })

        val initialScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val model = HestiaConnectionViewModel(api, initialScope, installationSessions = storage)
        try {
            assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
            online = false
            keys.available = false
            when (destination) {
                HestiaSignOutDestination.SignIn -> model.signOut()
                HestiaSignOutDestination.Address -> model.changeServer()
            }
            val failed = model.ui.first { !it.isBusy }
            assertEquals(HestiaConnectionPage.SigningOut(destination), failed.page)
            assertEquals(R.string.hestia_network_unavailable, failed.message)
            assertEquals(HestiaInstallationSessionRemoval.Unavailable, storage.clearIfCurrent(Session))
            assertEquals(listOf("/api/whoami", "/api/discovery", "/api/logout"), paths)
            assertFalse(revoked)
        } finally {
            initialScope.cancel()
        }

        keys.available = true
        online = true
        val reopened = HestiaInstallationSessionStore(directory, keys, journal)
        assertTrue(reopened.readForSignOut() is HestiaInstallationSessionRead.Found)
        assertFalse(reopened.save(Session))
        val restarted = HestiaConnectionViewModel(api, backgroundScope, installationSessions = reopened)
        val pending = restarted.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(destination), pending.page)
        assertEquals(R.string.hestia_sign_out_pending, pending.message)
        assertEquals(3, paths.size)

        restarted.retrySignOut()
        val signedOut = restarted.ui.first { !it.isBusy }
        assertEquals(signedOutPage, signedOut.page)
        assertEquals(Origin.address, signedOut.address)
        assertNull(signedOut.message)
        assertEquals(HestiaInstallationSessionRead.Missing, reopened.read())
        logoutRetried.await()
        assertEquals(listOf("/api/whoami", "/api/discovery", "/api/logout", "/api/logout"), paths)
        assertTrue(revoked)

        val nextLaunch = HestiaConnectionViewModel(api, backgroundScope, installationSessions = reopened)
        assertEquals(HestiaConnectionPage.Address, nextLaunch.ui.first { !it.isBusy }.page)
        assertEquals(4, paths.size)
    }

    @Test
    fun cannotRestoreADifferentServerActorFromTheStoredBinding() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val requests = mutableListOf<HestiaRequest>()
        val model = HestiaConnectionViewModel(
            HestiaApi(HestiaTransport { request ->
                requests += request
                HestiaResponse(200, """{"user":"different-fixture-user","role":"viewer"}""")
            }),
            backgroundScope,
            installationSessions = storage,
        )
        val screen = model.ui.first { it.page is HestiaConnectionPage.SignIn && !it.isBusy }
        assertFalse(screen.isBusy)
        assertEquals(listOf("/api/whoami"), requests.map { it.path })
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun malformedDiscoveryAfterWhoamiKeepsTheVerifiedSessionAcrossRestart() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        var discovery = HestiaResponse(200, """{"summary":[]}""")
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            assertEquals(Origin, request.origin)
            assertEquals(Bearer, request.bearerToken)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> discovery
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val unavailable = model.ui.first { !it.isBusy }
        assertEquals(Origin.address, unavailable.address)
        assertEquals(HomeWithoutRooms, unavailable.page)
        assertEquals(R.string.hestia_invalid_response, unavailable.message)
        assertSavedSession(storage)

        discovery = HestiaResponse(200, """{"summary":{"total":0,"confirmed":0,"unknown":0}}""")
        val homeWithRooms = HomeWithoutRooms.copy(summary = HestiaHomeSummary(0, 0, 0, null))
        model.refreshHome()
        val refreshed = model.ui.first { !it.isBusy }
        assertEquals(homeWithRooms, refreshed.page)
        assertNull(refreshed.message)

        val restarted = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage(directory))
        assertEquals(homeWithRooms, restarted.ui.first { !it.isBusy }.page)
        assertEquals(
            listOf("/api/whoami", "/api/discovery", "/api/discovery", "/api/whoami", "/api/discovery"),
            paths,
        )
    }

    @Test
    fun explicitUnauthorizedDiscoveryClearsTheVerifiedSession() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            assertEquals(Origin, request.origin)
            assertEquals(Bearer, request.bearerToken)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(401)
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        assertEquals(listOf("/api/whoami", "/api/discovery"), paths)
    }

    @Test
    fun anHttpServerErrorFromWhoamiKeepsTheStoredSessionForVerification() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val api = HestiaApi(HestiaTransport { request ->
            assertEquals("/api/whoami", request.path)
            HestiaResponse(500)
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val screen = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.Address, screen.page)
        assertEquals(Origin.address, screen.address)
        assertEquals(R.string.hestia_invalid_response, screen.message)
        assertSavedSession(storage)
    }

    @Test
    fun malformedWhoamiClearsTheStoredSession() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val api = HestiaApi(HestiaTransport { request ->
            assertEquals("/api/whoami", request.path)
            HestiaResponse(200, "[]")
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun savesOnlyTheServerVerifiedInstallationLogin() = runTest {
        val storage = storage()
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401) else HestiaResponse(200, Identity)
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Bearer"}""")
                "/api/discovery" -> HestiaResponse(403)
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        model.editAddress(Origin.address)
        model.connect()
        model.ui.first { it.page is HestiaConnectionPage.SignIn }
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        model.signIn(Actor, "fixture-password")
        model.ui.first { it.page is HestiaConnectionPage.Home }
        assertSavedSession(storage)
    }

    private suspend fun assertSavedSession(storage: HestiaInstallationSessionStore) {
        val saved = (storage.read() as HestiaInstallationSessionRead.Found).session
        assertEquals(Origin, saved.origin)
        assertEquals(Actor, saved.user)
        assertEquals(Bearer, saved.bearerToken)
    }

    private fun storage(directory: File = folder.newFolder()) = HestiaInstallationSessionStore(directory, SessionKeys())

    private class SessionKeys : HestiaInstallationSessionKeys {
        private val key = SecretKeySpec(ByteArray(32), "AES")
        var available = true

        override fun current(): SecretKey? = key.takeIf { available }
        override fun getOrCreate(): SecretKey = key
    }

    private companion object {
        const val Actor = "fixture-account"
        const val Bearer = "fixture-installation-token"
        const val Identity = """{"user":"$Actor","role":"viewer"}"""
        val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val Session = HestiaSession(Origin, Actor, Bearer)
        val HomeWithoutRooms = HestiaConnectionPage.Home(Origin, HestiaIdentity.User(Actor, HestiaRole.Viewer), null)
    }
}
