package ie.klatt.vesta

import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.first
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
        val saved = (storage.read() as HestiaInstallationSessionRead.Found).session
        assertEquals(Origin, saved.origin)
        assertEquals(Actor, saved.user)
        assertEquals(Bearer, saved.bearerToken)
    }

    private fun storage(): HestiaInstallationSessionStore {
        val key = SecretKeySpec(ByteArray(32), "AES")
        val keys = object : HestiaInstallationSessionKeys {
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }
        return HestiaInstallationSessionStore(folder.newFolder(), keys)
    }

    private companion object {
        const val Actor = "fixture-account"
        const val Bearer = "fixture-installation-token"
        const val Identity = """{"user":"$Actor","role":"viewer"}"""
        val Origin = requireNotNull(HestiaOrigin.parse("https://installation.example.test"))
        val Session = HestiaSession(Origin, Actor, Bearer)
    }
}
