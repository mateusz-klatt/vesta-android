package ie.klatt.vesta

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStoreException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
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

    @Test
    fun editingTheAddressCannotBypassTheStartupCheckForPendingSignOut() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        assertTrue(storage.beginSignOut(HestiaSignOutDestination.SignIn))
        val api = HestiaApi(HestiaTransport { error("Startup must honor the pending sign-out") })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)

        model.editAddress(Origin.address)
        model.changeServer()
        model.connect()

        val pending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), pending.page)
        assertEquals("", pending.address)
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
                when (request.path) {
                    "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                    else -> HestiaResponse(200, """{"user":"different-fixture-user","role":"viewer"}""")
                }
            }),
            backgroundScope,
            installationSessions = storage,
        )
        val passes = model.revocationPasses()
        val screen = model.ui.first { it.page is HestiaConnectionPage.SignIn && !it.isBusy }
        assertFalse(screen.isBusy)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        // The server did not reject the bearer, so it was queued before its record went and then logged out.
        passes.first { it >= 1 }
        assertEquals(listOf("/api/whoami", "/api/logout"), requests.map { it.path })
        assertEquals(Bearer, requests.last().bearerToken)
        assertTrue(storage.pendingRevocations().isEmpty())
    }

    @Test
    fun aServerWithAuthenticationOffGetsTheDroppedSessionRevoked() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        var online = false
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            assertEquals(Bearer, request.bearerToken)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, """{"user":null,"role":null}""")
                "/api/logout" -> if (online) {
                    HestiaResponse(200, """{"ok":true}""")
                } else {
                    throw HestiaFailure(HestiaFailureKind.Network)
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        // Offline, the bearer stays queued for a later pass.
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })

        online = true
        val restarted = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        restarted.revocationPasses().first { it >= 1 }
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(listOf("/api/whoami", "/api/logout", "/api/logout"), paths)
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
        val screen = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SignIn(Origin), screen.page)
        assertEquals(R.string.hestia_session_ended, screen.message)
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
        assertTrue(screen.canRetryRestore)
        assertSavedSession(storage)
    }

    @Test
    fun malformedWhoamiKeepsTheStoredSession() = runTest {
        assertRestoreCanRetry(R.string.hestia_invalid_response) { HestiaResponse(200, "[]") }
    }

    @Test
    fun successfulHttpResponseWithProxyHtmlKeepsTheStoredSession() = runTest {
        assertRestoreCanRetry(R.string.hestia_invalid_response) {
            HestiaResponse(200, "<!doctype html><html><title>Network sign-in</title></html>")
        }
    }

    @Test
    fun aJsonObjectWithoutAnIdentityKeepsTheStoredSession() = runTest {
        assertRestoreCanRetry(R.string.hestia_invalid_response) { HestiaResponse(200, """{"user":null}""") }
    }

    @Test
    fun aDifferentActorWithAnInvalidRoleDoesNotRejectTheStoredSession() = runTest {
        assertRestoreCanRetry(R.string.hestia_invalid_response) {
            HestiaResponse(200, """{"user":"other-fixture-account","role":7}""")
        }
    }

    @Test
    fun unauthorizedWhoamiClearsTheStoredSession() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val api = HestiaApi(HestiaTransport { request ->
            assertEquals("/api/whoami", request.path)
            HestiaResponse(401)
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun aNetworkErrorAllowsRetryingTheStoredLoginWithoutAPassword() = runTest {
        assertRestoreCanRetry(R.string.hestia_network_unavailable) {
            throw HestiaFailure(HestiaFailureKind.Network)
        }
    }

    @Test
    fun anUnexpectedRestoreFailureAllowsRetryingTheStoredLogin() = runTest {
        assertRestoreCanRetry(null) { error("Fixture transport failure") }
    }

    @Test
    fun unavailableKeystoreAtStartupOffersRetryAndRestoresAfterUnlock() = runTest {
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(folder.newFolder(), keys)
        assertTrue(storage.save(Session))
        keys.available = false
        val paths = mutableListOf<String>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            assertTrue(request.bearerToken == Bearer)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val locked = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.Address, locked.page)
        assertEquals("", locked.address)
        assertTrue(locked.canRetryRestore)
        assertTrue(paths.isEmpty())

        keys.available = true
        model.connect()
        val recovered = model.ui.first { !it.isBusy }
        assertEquals(HomeWithoutRooms, recovered.page)
        assertEquals(Origin.address, recovered.address)
        assertFalse(recovered.canRetryRestore)
        assertEquals(listOf("/api/whoami", "/api/discovery"), paths)
    }

    @Test
    fun editingTheAddressInTheRetryStateKeepsTheSavedLoginReachable() = runTest {
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(folder.newFolder(), keys)
        assertTrue(storage.save(Session))
        keys.available = false
        val api = HestiaApi(HestiaTransport { request ->
            assertTrue(request.bearerToken == Bearer)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertTrue(model.ui.first { !it.isBusy }.canRetryRestore)

        model.editAddress("https://other.example.test")
        val edited = model.ui.value
        assertEquals("https://other.example.test", edited.address)
        assertFalse(edited.canRetryRestore)
        assertTrue(edited.canScanQrLogin)

        model.editAddress("")
        val reverted = model.ui.value
        assertEquals("", reverted.address)
        assertTrue(reverted.canRetryRestore)

        keys.available = true
        model.connect()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        // Once restored, the retry address no longer applies.
        model.signOut()
        model.ui.first { it.page == HestiaConnectionPage.SignIn(Origin) && !it.isBusy }
        model.changeServer()
        model.editAddress("x")
        model.editAddress("")
        assertFalse(model.ui.value.canRetryRestore)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aWhoamiDeadlineAllowsRetryingTheStoredLoginWithoutAPassword() = runTest {
        val queuedRequest = CompletableDeferred<Request>()
        var callCancelled = false
        val timeOut = HttpsHestiaTransport(Call.Factory { request ->
            object : Call by HttpsHestiaTransport.defaultClient.newCall(request) {
                override fun enqueue(responseCallback: Callback) {
                    queuedRequest.complete(request)
                }

                override fun cancel() {
                    callCancelled = true
                }
            }
        })
        assertRestoreCanRetry(R.string.hestia_network_unavailable, onStarted = { model ->
            val request = queuedRequest.await()
            assertEquals("/api/whoami", request.url.encodedPath)
            assertTrue(request.header("Authorization") == "Bearer $Bearer")
            advanceTimeBy(HttpsHestiaTransport.defaultClient.callTimeoutMillis.toLong() - 1)
            assertTrue(model.ui.value.isBusy)
            assertFalse(callCancelled)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(callCancelled)
        }) { timeOut.execute(it) }
    }

    private suspend fun TestScope.assertRestoreCanRetry(
        expectedMessage: Int?,
        onStarted: suspend (HestiaConnectionViewModel) -> Unit = {},
        initialWhoami: suspend (HestiaRequest) -> HestiaResponse,
    ) {
        val storage = storage()
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            assertEquals(Origin, request.origin)
            assertTrue(request.bearerToken == Bearer)
            when (request.path) {
                "/api/whoami" -> if (paths.size == 1) initialWhoami(request) else HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        onStarted(model)
        val failed = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.Address, failed.page)
        assertEquals(Origin.address, failed.address)
        assertEquals(expectedMessage, failed.message)
        assertTrue(failed.canRetryRestore)
        assertSavedSession(storage)
        assertEquals(listOf("/api/whoami"), paths)

        model.connect()
        val recovered = model.ui.first { !it.isBusy }
        assertEquals(HomeWithoutRooms, recovered.page)
        assertFalse(recovered.canRetryRestore)
        assertEquals(listOf("/api/whoami", "/api/whoami", "/api/discovery"), paths)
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

    @Test
    fun damagedRecordDoesNotBlockSignOutAndTheLiveBearerIsRevoked() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        assertTrue(storage.save(Session))
        val revoked = CompletableDeferred<Unit>()
        val api = HestiaApi(HestiaTransport { request ->
            assertEquals(Origin, request.origin)
            assertTrue(request.bearerToken == Bearer)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    revoked.complete(Unit)
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        File(directory, "hestia-installation-session.v1").writeBytes(byteArrayOf(0))

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        revoked.await()
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun aJournalWriteFailureNeverCompletesTheSignOutUntilTheStoreDiscardsTheRecord() = runTest {
        val directory = folder.newFolder()
        val missingJournalDirectory = File(folder.newFolder(), "unavailable")
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(directory, keys, missingJournalDirectory)
        assertTrue(storage.save(Session))
        var online = true
        var revoked = false
        val paths = mutableListOf<String>()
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
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        keys.available = false
        online = false

        model.signOut()
        val pending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), pending.page)
        assertEquals(R.string.hestia_network_unavailable, pending.message)
        assertEquals(HestiaInstallationSessionRemoval.Unavailable, storage.clearIfCurrent(Session))
        assertFalse(missingJournalDirectory.exists())
        model.editAddress("")
        model.connect()
        model.signIn(Actor, "fixture-password")
        model.changeServer()
        assertEquals(pending, model.ui.value)

        // Revoking the bearer in memory does not complete the sign-out: only the store's last resort, which
        // discards the record that it cannot read, does.
        online = true
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertTrue(revoked)
        keys.available = true
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())

        val restarted = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HestiaConnectionPage.Address, restarted.ui.first { !it.isBusy }.page)
        assertEquals(listOf("/api/whoami", "/api/discovery", "/api/logout", "/api/logout"), paths)
    }

    @Test
    fun aSignOutWithoutAMarkerOrADeletableRecordStaysPendingUntilTheStoreRemovesTheRecord() = runTest {
        val directory = folder.newFolder()
        // The marker cannot be written while its folder is missing.
        val storage = HestiaInstallationSessionStore(directory, SessionKeys(), File(folder.newFolder(), "unavailable"))
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        val model = HestiaConnectionViewModel(
            revocationApi(paths) { HestiaResponse(200, """{"ok":true}""") },
            backgroundScope,
            installationSessions = storage,
        )
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        val record = File(directory, "hestia-installation-session.v1")
        storage.unlink = { throw IOException("Synthetic unlink failure") }

        model.signOut()
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)
        // The explicit retry, the last resort, cannot remove the record either.
        model.retrySignOut()
        val pending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), pending.page)
        assertEquals(R.string.hestia_sign_out_pending, pending.message)
        assertTrue(record.exists())
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })
        // Nothing restored the record, and the queued bearer stays live while its record is on disk.
        assertEquals(listOf("/api/whoami", "/api/discovery"), paths)

        storage.unlink = {
            // The bearer is queued before its record goes.
            assertTrue(File(directory, "hestia-installation-revocations.v1").length() > 0)
            Files.deleteIfExists(it.toPath())
        }
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertFalse(record.exists())
        passes.first { it >= 2 }
        assertEquals(listOf("/api/whoami", "/api/discovery", "/api/logout"), paths)
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun verifiedLoginStaysActiveWithAPersistenceWarningWhenSavingFails() = runTest {
        val keys = SessionKeys().apply { writable = false }
        val storage = HestiaInstallationSessionStore(folder.newFolder(), keys)
        val paths = mutableListOf<String>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401) else HestiaResponse(200, Identity)
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Bearer"}""")
                "/api/discovery" -> {
                    assertTrue(request.bearerToken == Bearer)
                    HestiaResponse(403)
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        model.editAddress(Origin.address)
        model.connect()
        model.ui.first { it.page == HestiaConnectionPage.SignIn(Origin) }
        model.signIn(Actor, "fixture-password")

        val home = model.ui.first { !it.isBusy }
        assertEquals(HomeWithoutRooms, home.page)
        assertTrue(home.sessionWillNotPersist)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())

        model.refreshHome()
        val refreshed = model.ui.first { !it.isBusy }
        assertTrue(refreshed.sessionWillNotPersist)
        assertEquals(listOf("/api/whoami", "/api/login", "/api/whoami", "/api/discovery", "/api/discovery"), paths)
    }

    @Test
    fun signingOutAnUnsavedLoginRetiresTheSavedLoginEvenAfterRestart() = runTest {
        assertUnsavedLoginSignOut(earlierSignOut = false)
    }

    @Test
    fun signingOutAnUnsavedLoginFinishesAnEarlierSignOut() = runTest {
        assertUnsavedLoginSignOut(earlierSignOut = true)
    }

    private suspend fun TestScope.assertUnsavedLoginSignOut(earlierSignOut: Boolean) {
        val directory = folder.newFolder()
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(directory, keys)
        val origin = checkNotNull(HestiaOrigin.parse("https://session.example.test"))
        val oldOrigin = checkNotNull(HestiaOrigin.parse("https://old.example.test"))
        val old = HestiaSession(oldOrigin, Actor, Bearer)
        assertTrue(storage.save(old))
        if (earlierSignOut) {
            assertTrue(storage.beginSignOut(HestiaSignOutDestination.Address, old))
            storage.beforeOperation = {
                storage.beforeOperation = {}
                throw IOException("Synthetic startup read failure")
            }
        } else {
            assertTrue(File(directory, "hestia-installation-session.v1.tmp").mkdir())
        }
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> when (request.bearerToken) {
                    null -> HestiaResponse(401)
                    Bearer -> throw HestiaFailure(HestiaFailureKind.Network)
                    else -> HestiaResponse(200, Identity)
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$NewerBearer"}""")
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> throw HestiaFailure(HestiaFailureKind.Network)
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertTrue(model.ui.first { !it.isBusy }.canRetryRestore)
        model.editAddress(origin.address)
        model.connect()
        assertEquals(HestiaConnectionPage.SignIn(origin), model.ui.first { !it.isBusy }.page)
        model.signIn(Actor, "fixture-password")
        assertTrue(model.ui.first { !it.isBusy }.sessionWillNotPersist)
        assertEquals(Bearer, (storage.readForSignOut() as HestiaInstallationSessionRead.Found).session.bearerToken)

        val snapshot = folder.newFolder()
        if (!earlierSignOut) {
            val marker = File(directory, "hestia-installation-sign-out.v1")
            val copiedMarker = File(snapshot, marker.name)
            val sync = storage.forceDirectory
            storage.forceDirectory = {
                sync(it)
                if (marker.exists() && !copiedMarker.exists()) {
                    val record = File(directory, "hestia-installation-session.v1")
                    record.copyTo(File(snapshot, record.name))
                    marker.copyTo(copiedMarker)
                }
            }
        }

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(origin), model.ui.first { !it.isBusy }.page)
        if (!earlierSignOut) {
            val reopened = HestiaInstallationSessionStore(snapshot, keys)
            assertEquals(
                HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn), reopened.read(),
            )
            val saved = reopened.readPendingSignOutSession() as? HestiaInstallationSessionRead.Found
            assertEquals(Bearer, saved?.session?.bearerToken)
            assertTrue(reopened.finishSignOut(null))
            assertEquals(HestiaInstallationSessionRead.Missing, reopened.read())
            assertEquals(listOf(Bearer), reopened.pendingRevocations().map { it.bearerToken })
        }
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        assertEquals(setOf(Bearer, NewerBearer), storage.pendingRevocations().map { it.bearerToken }.toSet())
    }

    @Test
    fun signOutRevokesTheBearerOnceAndLeavesNothingQueued() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        val model = HestiaConnectionViewModel(revocationApi(paths) { HestiaResponse(200, """{"ok":true}""") }, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        passes.first { it >= 2 }
        assertEquals(listOf("/api/whoami", "/api/discovery", "/api/logout"), paths)
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun anOfflineSignOutFinishesLocallyAndTheNextLaunchRevokesTheQueuedBearer() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        var online = false
        val api = revocationApi(paths) {
            if (!online) throw HestiaFailure(HestiaFailureKind.Network)
            HestiaResponse(200, """{"ok":true}""")
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val model = HestiaConnectionViewModel(api, scope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }

        model.signOut()
        val signedOut = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SignIn(Origin), signedOut.page)
        assertNull(signedOut.message)
        passes.first { it >= 2 }
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        assertEquals(Bearer, storage.pendingRevocations().single().bearerToken)
        // Still offline: a new connection attempt keeps the bearer queued.
        model.changeServer()
        model.editAddress(Origin.address)
        model.connect()
        passes.first { it >= 3 }
        assertEquals(Bearer, storage.pendingRevocations().single().bearerToken)
        scope.cancel()

        online = true
        val restarted = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val restartedPasses = restarted.revocationPasses()
        restartedPasses.first { it >= 1 }
        assertTrue(storage.pendingRevocations().isEmpty())
        // Sign-out, the connection attempt and the next launch each tried the logout once.
        assertEquals(3, paths.count { it == "/api/logout" })
        assertEquals("/api/logout", paths.last())
    }

    @Test
    fun aQueuedBearerTheServerAlreadyRejectsIsDropped() = runTest {
        val storage = storage()
        assertTrue(storage.queueRevocation(Session))
        val paths = mutableListOf<String>()
        val model = HestiaConnectionViewModel(revocationApi(paths) { HestiaResponse(401) }, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()

        passes.first { it >= 1 }
        assertEquals(listOf("/api/logout"), paths)
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(HestiaConnectionPage.Address, model.ui.first { !it.isBusy }.page)
    }

    @Test
    fun aQueuedBearerLeavesTheQueueOnlyForAFinalLogoutStatus() = runTest {
        val kept = listOf(408, 429, 502, 503, 504)
        val dequeued = listOf(200, 204, 301, 400, 403, 404, 500)
        for (status in kept + dequeued) {
            val storage = storage()
            assertTrue(storage.queueRevocation(Session))
            val paths = mutableListOf<String>()
            // A 200 without ok counts as done, like any other 2xx.
            val reply = if (status == 200) HestiaResponse(200, "{}") else HestiaResponse(status)
            val model = HestiaConnectionViewModel(revocationApi(paths) { reply }, backgroundScope, installationSessions = storage)
            model.revocationPasses().first { it >= 1 }
            assertEquals("HTTP $status", listOf("/api/logout"), paths)
            val pending = storage.pendingRevocations().map { it.bearerToken }
            assertEquals("HTTP $status", if (status in kept) listOf(Bearer) else emptyList<String>(), pending)
        }
    }

    @Test
    fun aQueuedBearerTheServerCannotReachStaysQueued() = runTest {
        val storage = storage()
        assertTrue(storage.queueRevocation(Session))
        val paths = mutableListOf<String>()
        val offline = revocationApi(paths) { throw HestiaFailure(HestiaFailureKind.Network) }
        val model = HestiaConnectionViewModel(offline, backgroundScope, installationSessions = storage)

        model.revocationPasses().first { it >= 1 }
        assertEquals(listOf("/api/logout"), paths)
        assertEquals(Bearer, storage.pendingRevocations().single().bearerToken)
    }

    @Test
    fun aCancelledLogoutEndsThePassInsteadOfCountingAsARetry() = runTest {
        val storage = storage()
        assertTrue(storage.queueRevocation(Session))
        val paths = mutableListOf<String>()
        val sent = CompletableDeferred<Unit>()
        val cancelling = revocationApi(paths) {
            sent.complete(Unit)
            throw CancellationException("fixture cancellation")
        }
        val model = HestiaConnectionViewModel(cancelling, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()

        // Storage runs on Dispatchers.IO, so the logout is awaited in real time; the rest of the pass then settles.
        withContext(Dispatchers.Default) { withTimeout(5_000) { sent.await() } }
        runCurrent()
        assertEquals(listOf("/api/logout"), paths)
        // Rethrown, the cancellation ends the pass before it reports; a Retry would have finished it.
        assertEquals(0, passes.value)
        assertEquals(Bearer, storage.pendingRevocations().single().bearerToken)
    }

    @Test
    fun aQueuedBearerThatFailsUnexpectedlyStaysQueued() = runTest {
        val storage = storage()
        assertTrue(storage.queueRevocation(Session))
        val paths = mutableListOf<String>()
        val model = HestiaConnectionViewModel(revocationApi(paths) { error("Fixture transport failure") }, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()

        passes.first { it >= 1 }
        assertEquals(listOf("/api/logout"), paths)
        assertEquals(Bearer, storage.pendingRevocations().single().bearerToken)
    }

    @Test
    fun aSecondExplicitRetryDiscardsASessionTheKeystoreCannotRead() = runTest {
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(folder.newFolder(), keys)
        assertTrue(storage.save(Session))
        assertTrue(storage.beginSignOut(HestiaSignOutDestination.SignIn))
        keys.available = false
        val model = HestiaConnectionViewModel(
            HestiaApi(HestiaTransport { error("An unreadable record has no bearer to send") }),
            backgroundScope,
            installationSessions = storage,
        )
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)

        model.retrySignOut()
        val stillPending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), stillPending.page)
        assertEquals(R.string.hestia_sign_out_pending, stillPending.message)

        model.retrySignOut()
        val discarded = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.Address, discarded.page)
        assertNull(discarded.message)
        keys.available = true
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        val restarted = HestiaConnectionViewModel(
            HestiaApi(HestiaTransport { error("Nothing to restore") }),
            backgroundScope,
            installationSessions = storage,
        )
        assertEquals(HestiaConnectionPage.Address, restarted.ui.first { !it.isBusy }.page)
    }

    @Test
    fun anUnexpectedStorageErrorDuringSignOutStaysPendingAndThenDiscardsLocally() = runTest {
        val keys = SessionKeys()
        val directory = folder.newFolder()
        val storage = HestiaInstallationSessionStore(directory, keys)
        assertTrue(storage.save(Session))
        assertTrue(storage.beginSignOut(HestiaSignOutDestination.Address))
        // A runtime error outside the store's classified failures escapes the store.
        val throwing = object : HestiaInstallationSessionKeys by keys {
            override fun current(): SecretKey? = throw IllegalStateException("Fixture provider failure")
        }
        val model = HestiaConnectionViewModel(
            HestiaApi(HestiaTransport { error("An unreadable record has no bearer to send") }),
            backgroundScope,
            installationSessions = HestiaInstallationSessionStore(directory, throwing),
        )
        val startup = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.Address), startup.page)

        model.retrySignOut()
        val pending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.Address), pending.page)
        assertEquals(R.string.hestia_sign_out_pending, pending.message)

        model.retrySignOut()
        assertEquals(HestiaConnectionPage.Address, model.ui.first { !it.isBusy }.page)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun anUnexpectedKeystoreErrorEndsTheRevocationPassAndKeepsTheQueue() = runTest {
        val keys = SessionKeys()
        val directory = folder.newFolder()
        assertTrue(HestiaInstallationSessionStore(directory, keys).queueRevocation(Session))
        val queue = File(directory, "hestia-installation-revocations.v1").readBytes()
        val throwing = object : HestiaInstallationSessionKeys by keys {
            override fun current(): SecretKey? = throw IllegalStateException("Fixture provider failure")
        }
        val paths = mutableListOf<String>()
        val model = HestiaConnectionViewModel(
            revocationApi(paths) { HestiaResponse(200, """{"ok":true}""") },
            backgroundScope,
            installationSessions = HestiaInstallationSessionStore(directory, throwing),
        )
        val passes = model.revocationPasses()

        passes.first { it >= 1 }
        assertTrue(paths.isEmpty())
        assertArrayEquals(queue, File(directory, "hestia-installation-revocations.v1").readBytes())
        assertEquals(HestiaConnectionPage.Address, model.ui.first { !it.isBusy }.page)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aQueuedBearerIsNotRevokedWhileARestoreInstallsIt() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        assertTrue(storage.queueRevocation(Session))
        val paths = mutableListOf<String>()
        val whoami = CompletableDeferred<HestiaResponse>()
        val restoring = CompletableDeferred<Unit>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            when (request.path) {
                "/api/whoami" -> {
                    restoring.complete(Unit)
                    whoami.await()
                }
                "/api/discovery" -> HestiaResponse(403)
                else -> error("No logout may be sent for the bearer being restored")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        restoring.await()
        runCurrent()
        assertEquals(listOf("/api/whoami"), paths)
        assertEquals(0, passes.value)

        whoami.complete(HestiaResponse(200, Identity))
        passes.first { it >= 1 }
        assertEquals(HomeWithoutRooms, model.ui.value.page)
        assertEquals(listOf("/api/whoami", "/api/discovery"), paths)
        assertEquals(Bearer, storage.pendingRevocations().single().bearerToken)
    }

    @Test
    fun aPasswordSignInThatCollidesWithAQueuedBearerRetriesOnceAndNeverDequeuesIt() = runTest {
        val fixture = CollidingSignIn(this, logins = listOf(Bearer, NewerBearer))
        fixture.signIn()

        val home = fixture.model.ui.first { !it.isBusy }
        assertEquals(HomeWithoutRooms, home.page)
        assertNull(home.message)
        assertEquals(2, fixture.loginCount)
        assertFalse(fixture.verified.contains(Bearer))
        assertEquals(NewerBearer, (fixture.storage.read() as HestiaInstallationSessionRead.Found).session.bearerToken)
        // The colliding bearer stays queued, and the next pass revokes it.
        assertEquals(listOf(Bearer), fixture.storage.pendingRevocations().map { it.bearerToken })
        fixture.online = true
        fixture.model.signOut()
        fixture.model.ui.first { it.page == HestiaConnectionPage.SignIn(Origin) && !it.isBusy }
        // Passes ran at launch, on Connect, after the sign-in and after the sign-out.
        fixture.passes.first { it >= 4 }
        assertTrue(fixture.storage.pendingRevocations().isEmpty())
        assertTrue(fixture.revoked.containsAll(listOf(Bearer, NewerBearer)))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aPasswordSignInThatCollidesTwiceFailsRetryably() = runTest {
        val fixture = CollidingSignIn(this, logins = listOf(Bearer, Bearer))
        fixture.signIn()

        val failed = fixture.model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SignIn(Origin), failed.page)
        assertEquals(R.string.hestia_invalid_response, failed.message)
        assertEquals(2, fixture.loginCount)
        assertTrue(fixture.verified.isEmpty())
        assertEquals(HestiaInstallationSessionRead.Missing, fixture.storage.read())
        // Only the passes at launch and on Connect tried the queued bearer; neither collision sent a logout.
        withContext(Dispatchers.IO) { Thread.sleep(200) }
        runCurrent()
        assertEquals(2, fixture.logoutAttempts)
        assertEquals(listOf(Bearer), fixture.storage.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun aRollbackLogoutInFlightBlocksARetryThatReceivesTheSameBearer() = runTest {
        // The first attempt verifies as a different account, so it rolls back and logs its bearer out.
        val fixture = CollidingSignIn(this, logins = listOf(Bearer, Bearer, Bearer), queue = emptyList())
        fixture.identity = { HestiaResponse(200, """{"user":"fixture-other-account","role":"viewer"}""") }
        fixture.online = true
        fixture.holdLogouts = true
        fixture.signIn()
        assertEquals(R.string.hestia_invalid_response, fixture.model.ui.first { !it.isBusy }.message)
        fixture.logoutStarted.await()

        fixture.identity = { HestiaResponse(200, Identity) }
        fixture.model.signIn(Actor, "fixture-password")
        val blocked = fixture.model.ui.first { !it.isBusy }
        assertEquals(R.string.hestia_invalid_response, blocked.message)
        assertEquals(HestiaConnectionPage.SignIn(Origin), blocked.page)
        assertEquals(3, fixture.loginCount)
        assertEquals(listOf(Bearer), fixture.verified)
        fixture.releaseLogouts.complete(Unit)
        assertEquals(HestiaInstallationSessionRead.Missing, fixture.storage.read())
    }

    /** A password sign-in whose login replies with [logins] in turn, while [queue] waits to be revoked. */
    private inner class CollidingSignIn(
        private val scope: TestScope,
        private val logins: List<String>,
        private val queue: List<HestiaSession> = listOf(Session),
    ) {
        val storage = storage()
        var online = false
        var holdLogouts = false
        var identity: () -> HestiaResponse = { HestiaResponse(200, Identity) }
        val verified = mutableListOf<String>()
        val revoked = mutableListOf<String>()
        val logoutStarted = CompletableDeferred<Unit>()
        val releaseLogouts = CompletableDeferred<Unit>()
        var loginCount = 0
        var logoutAttempts = 0
        lateinit var model: HestiaConnectionViewModel
        lateinit var passes: MutableStateFlow<Int>

        private val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> request.bearerToken?.let {
                    verified += it
                    identity()
                } ?: HestiaResponse(401)
                "/api/login" -> {
                    val token = logins.getOrElse(loginCount++) { error("Too many logins") }
                    HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$token"}""")
                }
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    logoutAttempts++
                    if (!online) throw HestiaFailure(HestiaFailureKind.Network)
                    logoutStarted.complete(Unit)
                    if (holdLogouts) releaseLogouts.await()
                    revoked += checkNotNull(request.bearerToken)
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })

        suspend fun signIn() {
            for (session in queue) assertTrue(storage.queueRevocation(session))
            model = HestiaConnectionViewModel(api, scope.backgroundScope, installationSessions = storage)
            passes = model.revocationPasses()
            model.ui.first { !it.isBusy && it.page == HestiaConnectionPage.Address }
            model.editAddress(Origin.address)
            model.connect()
            model.ui.first { it.page == HestiaConnectionPage.SignIn(Origin) && !it.isBusy }
            passes.first { it >= 2 }
            model.signIn(Actor, "fixture-password")
        }
    }

    @Test
    fun aBearerThatCannotBeQueuedKeepsItsRecordUntilTheServerRevokesIt() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        var online = true
        val api = revocationApi(paths) {
            if (!online) throw HestiaFailure(HestiaFailureKind.Network)
            HestiaResponse(200, """{"ok":true}""")
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val model = HestiaConnectionViewModel(api, scope, installationSessions = storage)
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        // The queue cannot be read or written while a directory stands in its place.
        val queue = File(directory, "hestia-installation-revocations.v1").apply { assertTrue(mkdir()) }
        online = false

        model.signOut()
        val pending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), pending.page)
        assertEquals(R.string.hestia_network_unavailable, pending.message)
        assertEquals(Bearer, (storage.readForSignOut() as HestiaInstallationSessionRead.Found).session.bearerToken)
        scope.cancel()

        // Restarting offline keeps the pending sign-out and its record.
        val restarted = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = restarted.revocationPasses()
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), restarted.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        assertTrue(storage.readForSignOut() is HestiaInstallationSessionRead.Found)
        assertEquals(1, paths.count { it == "/api/logout" })

        assertTrue(queue.delete())
        online = true
        restarted.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), restarted.ui.first { !it.isBusy }.page)
        passes.first { it >= 2 }
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(2, paths.count { it == "/api/logout" })
    }

    @Test
    fun anEnqueueErrorAfterARestartStillLogsOutTheBearerReadFromDisk() = runTest {
        val directory = folder.newFolder()
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(directory, keys)
        assertTrue(storage.save(Session))
        assertTrue(storage.beginSignOut(HestiaSignOutDestination.SignIn))
        // Reading works, but sealing the queue fails with an error outside the store's classified failures.
        val unsealable = object : HestiaInstallationSessionKeys by keys {
            override fun getOrCreate(): SecretKey = throw IllegalStateException("Fixture provider failure")
        }
        val reopened = HestiaInstallationSessionStore(directory, unsealable)
        val paths = mutableListOf<String>()
        var online = false
        val model = HestiaConnectionViewModel(
            revocationApi(paths) {
                if (!online) throw HestiaFailure(HestiaFailureKind.Network)
                HestiaResponse(200, """{"ok":true}""")
            },
            backgroundScope,
            installationSessions = reopened,
        )
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)

        model.retrySignOut()
        val offline = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), offline.page)
        assertEquals(R.string.hestia_network_unavailable, offline.message)
        assertEquals(listOf("/api/logout"), paths)
        assertTrue(reopened.readForSignOut() is HestiaInstallationSessionRead.Found)

        online = true
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertEquals(listOf("/api/logout", "/api/logout"), paths)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun aSignInCancelledByTeardownQueuesItsBearerAndTheNextLaunchRevokesIt() = runTest {
        val storage = storage()
        val paths = mutableListOf<String>()
        val verifying = CompletableDeferred<Unit>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) {
                    HestiaResponse(401)
                } else {
                    verifying.complete(Unit)
                    awaitCancellation()
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Bearer"}""")
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route")
            }
        })
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val model = HestiaConnectionViewModel(api, scope, installationSessions = storage)
        model.ui.first { !it.isBusy && it.page == HestiaConnectionPage.Address }
        model.editAddress(Origin.address)
        model.connect()
        model.ui.first { it.page == HestiaConnectionPage.SignIn(Origin) && !it.isBusy }
        model.signIn(Actor, "fixture-password")
        verifying.await()
        val rolledBack = CompletableDeferred<Unit>()
        model.afterRollback = { rolledBack.complete(Unit) }

        // The view model is torn down while the sign-in verifies its bearer.
        scope.cancel()
        rolledBack.await()
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })
        assertFalse(paths.contains("/api/logout"))

        val nextLaunch = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = nextLaunch.revocationPasses()
        passes.first { it >= 1 }
        assertEquals(1, paths.count { it == "/api/logout" })
        assertTrue(storage.pendingRevocations().isEmpty())
    }

    @Test
    fun aRolledBackBearerWhoseLogoutFailsStaysQueuedForALaterPass() = runTest {
        val storage = storage()
        val logouts = mutableListOf<String?>()
        var online = false
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) {
                    HestiaResponse(401)
                } else {
                    // The server answers for another account, so the sign-in rolls back.
                    HestiaResponse(200, """{"user":"fixture-other-account","role":"viewer"}""")
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Bearer"}""")
                "/api/logout" -> {
                    logouts += request.bearerToken
                    if (!online) throw HestiaFailure(HestiaFailureKind.Network)
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        model.ui.first { !it.isBusy && it.page == HestiaConnectionPage.Address }
        model.editAddress(Origin.address)
        model.connect()
        model.ui.first { it.page == HestiaConnectionPage.SignIn(Origin) && !it.isBusy }
        passes.first { it >= 2 }

        model.signIn(Actor, "fixture-password")
        assertEquals(R.string.hestia_invalid_response, model.ui.first { !it.isBusy }.message)
        passes.first { it >= 3 }
        assertEquals(listOf<String?>(Bearer), logouts)
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })

        online = true
        model.changeServer()
        model.editAddress(Origin.address)
        model.connect()
        passes.first { it >= 4 }
        assertEquals(listOf<String?>(Bearer, Bearer), logouts)
        assertTrue(storage.pendingRevocations().isEmpty())
    }

    @Test
    fun theLastResortQueuesTheBearerInMemoryBeforeDiscardingARecordItCannotRead() = runTest {
        val directory = folder.newFolder()
        val keys = SessionKeys()
        assertTrue(HestiaInstallationSessionStore(directory, keys).save(Session))
        var sealFailures = 0
        val flaky = object : HestiaInstallationSessionKeys by keys {
            override fun getOrCreate(): SecretKey {
                if (sealFailures > 0) {
                    sealFailures--
                    throw KeyStoreException("Synthetic sealing failure")
                }
                return keys.getOrCreate()
            }
        }
        val storage = HestiaInstallationSessionStore(directory, flaky)
        val paths = mutableListOf<String>()
        var online = true
        val api = revocationApi(paths) {
            if (!online) throw HestiaFailure(HestiaFailureKind.Network)
            HestiaResponse(200, """{"ok":true}""")
        }
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        // The record becomes unreadable, both attempts fail to seal the queue, and the server is unreachable.
        File(directory, "hestia-installation-session.v1").writeBytes(byteArrayOf(0))
        sealFailures = 2
        online = false

        model.signOut()
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        passes.first { it >= 2 }
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        // The bearer in memory was queued before the unreadable record went, so no immediate logout was needed.
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })
        assertEquals(3, paths.count { it == "/api/logout" })

        online = true
        model.changeServer()
        model.editAddress(Origin.address)
        model.connect()
        passes.first { it >= 3 }
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(4, paths.count { it == "/api/logout" })
    }

    @Test
    fun anUnexpectedErrorFinishingASignOutKeepsTheQueuedBearerAndItsDestination() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        val model = HestiaConnectionViewModel(
            revocationApi(paths) { HestiaResponse(200, """{"ok":true}""") },
            backgroundScope,
            installationSessions = storage,
        )
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        // finishSignOut fails twice with an error outside the store's classified failures.
        var unlinkFailures = 2
        storage.unlink = {
            if (unlinkFailures-- > 0) throw IllegalStateException("Synthetic unclassified failure")
            Files.deleteIfExists(it.toPath())
        }

        model.signOut()
        val pending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), pending.page)
        assertEquals(R.string.hestia_sign_out_pending, pending.message)
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })

        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        // The queued bearer is drained once, never also sent by the standalone fallback.
        passes.first { it >= 2 }
        runCurrent()
        assertEquals(1, paths.count { it == "/api/logout" })
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun anUnsavedLoginSignsOutBothBearersWithAnUnwritableQueue() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        val oldOrigin = checkNotNull(HestiaOrigin.parse("https://old.example.test"))
        val newOrigin = checkNotNull(HestiaOrigin.parse("https://new.example.test"))
        assertTrue(storage.save(HestiaSession(oldOrigin, Actor, Bearer)))
        assertTrue(File(directory, "hestia-installation-revocations.v1").mkdir())
        val logouts = mutableListOf<Pair<HestiaOrigin, String?>>()
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> when (request.bearerToken) {
                    null -> HestiaResponse(401)
                    Bearer -> throw HestiaFailure(HestiaFailureKind.Network)
                    else -> HestiaResponse(200, Identity)
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$NewerBearer"}""")
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    logouts += request.origin to request.bearerToken
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertTrue(model.ui.first { !it.isBusy }.canRetryRestore)
        model.editAddress(newOrigin.address)
        model.connect()
        assertEquals(HestiaConnectionPage.SignIn(newOrigin), model.ui.first { !it.isBusy }.page)
        model.signIn(Actor, "fixture-password")
        assertTrue(model.ui.first { !it.isBusy }.sessionWillNotPersist)
        assertEquals(Bearer, (storage.readForSignOut() as HestiaInstallationSessionRead.Found).session.bearerToken)

        var unlinkFailures = 1
        storage.unlink = {
            if (unlinkFailures-- > 0) throw IOException("Synthetic unlink failure")
            Files.deleteIfExists(it.toPath())
        }
        model.signOut()
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)
        val expected = listOf(newOrigin to NewerBearer, oldOrigin to Bearer)
        assertEquals(expected, logouts)
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(newOrigin), model.ui.first { !it.isBusy }.page)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        assertEquals(expected, logouts)
    }

    @Test
    fun aStaleSignOutOnlyRevokesTheBearerItHeldWhenTheQueueCannotBeWritten() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        assertTrue(storage.save(Session))
        val logouts = mutableListOf<String?>()
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    logouts += request.bearerToken
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        // A record of another session replaced the one in memory, and the queue cannot be written.
        assertTrue(storage.save(HestiaSession(Origin, Actor, NewerBearer)))
        assertTrue(storage.dropRevocation(Session))
        assertTrue(File(directory, "hestia-installation-revocations.v1").mkdir())

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertEquals(listOf<String?>(Bearer), logouts)
        assertEquals(NewerBearer, (storage.read() as HestiaInstallationSessionRead.Found).session.bearerToken)
    }

    @Test
    fun retryingAFailedStaleSignOutLeavesTheNewerBearerAlone() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        val origin = checkNotNull(HestiaOrigin.parse("https://session.example.test"))
        val old = HestiaSession(origin, Actor, Bearer)
        assertTrue(storage.save(old))
        val logouts = mutableListOf<String?>()
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    logouts += request.bearerToken
                    storage.beforeOperation = {
                        storage.beforeOperation = {}
                        throw IOException("Synthetic sign-out settlement failure")
                    }
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertTrue(model.ui.first { !it.isBusy }.page is HestiaConnectionPage.Home)
        passes.first { it >= 1 }
        assertTrue(storage.save(HestiaSession(origin, Actor, NewerBearer)))
        assertTrue(storage.dropRevocation(old))
        assertTrue(File(directory, "hestia-installation-revocations.v1").mkdir())

        model.signOut()
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(origin), model.ui.first { !it.isBusy }.page)
        assertEquals(listOf<String?>(Bearer), logouts)
        assertEquals(NewerBearer, (storage.read() as HestiaInstallationSessionRead.Found).session.bearerToken)
    }

    @Test
    fun aSignInIsRefusedWhileTheLastResortLogoutOfItsBearerIsInFlight() = runTest {
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(folder.newFolder(), keys)
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        var logouts = 0
        val fallbackStarted = CompletableDeferred<Unit>()
        val releaseFallback = CompletableDeferred<Unit>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401) else HestiaResponse(200, Identity)
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Bearer"}""")
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    if (++logouts <= 2) throw HestiaFailure(HestiaFailureKind.Network)
                    fallbackStarted.complete(Unit)
                    releaseFallback.await()
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        // Nothing can be queued or read while the Keystore is unavailable, so the last resort logs out directly.
        keys.available = false
        model.signOut()
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        fallbackStarted.await()
        keys.available = true

        model.signIn(Actor, "fixture-password")
        val refused = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SignIn(Origin), refused.page)
        assertEquals(R.string.hestia_invalid_response, refused.message)
        // Both logins received the bearer whose logout is in flight, and neither was verified.
        assertEquals(2, paths.count { it == "/api/login" })
        assertEquals(1, paths.count { it == "/api/whoami" })
        releaseFallback.complete(Unit)
    }

    @Test
    fun theLastResortDecidesItsFallbackFromTheQueueResultSoATransientReadFailureSendsOneLogout() = runTest {
        val directory = folder.newFolder()
        val keys = SessionKeys()
        assertTrue(HestiaInstallationSessionStore(directory, keys).save(Session))
        var sealFailures = 0
        val flaky = object : HestiaInstallationSessionKeys by keys {
            override fun getOrCreate(): SecretKey {
                if (sealFailures > 0) {
                    sealFailures--
                    throw KeyStoreException("Synthetic sealing failure")
                }
                return keys.getOrCreate()
            }
        }
        val storage = HestiaInstallationSessionStore(directory, flaky)
        val paths = mutableListOf<String>()
        var failedLogouts = 0
        var revoked = 0
        val api = revocationApi(paths) {
            if (failedLogouts > 0) {
                failedLogouts--
                throw HestiaFailure(HestiaFailureKind.Network)
            }
            revoked++
            HestiaResponse(200, """{"ok":true}""")
        }
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        // Both attempts fail to seal the queue and to log out; the last resort can seal it.
        File(directory, "hestia-installation-session.v1").writeBytes(byteArrayOf(0))
        sealFailures = 2
        failedLogouts = 2
        model.signOut()
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), model.ui.first { !it.isBusy }.page)
        // The storage operation right after the discard fails transiently.
        var failNext = false
        storage.unlink = {
            failNext = true
            Files.deleteIfExists(it.toPath())
        }
        storage.beforeOperation = {
            if (failNext) {
                failNext = false
                throw IOException("Synthetic transient read failure")
            }
        }

        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        passes.first { it >= 2 }
        runCurrent()
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })
        model.changeServer()
        model.editAddress(Origin.address)
        model.connect()
        passes.first { it >= 3 }
        runCurrent()
        // Queued, the bearer is only drained: exactly one logout reaches the server.
        assertEquals(1, revoked)
        assertTrue(storage.pendingRevocations().isEmpty())
    }

    @Test
    fun theSameBearerAtAnotherOriginStaysSavedWhileTheOldBearerIsRevoked() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        assertTrue(storage.save(Session))
        val logouts = mutableListOf<HestiaOrigin>()
        val api = HestiaApi(HestiaTransport { request ->
            assertEquals(Bearer, request.bearerToken)
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    logouts += request.origin
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        // The second server issued the same bearer string independently.
        assertTrue(storage.save(HestiaSession(OtherOrigin, Actor, Bearer)))

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        passes.first { it >= 2 }
        assertEquals(listOf(Origin), logouts)
        assertEquals(OtherOrigin, (storage.read() as HestiaInstallationSessionRead.Found).session.origin)
    }

    @Test
    fun anUnexpectedErrorWritingTheSignOutMarkerStillFinishesTheSignOut() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        val model = HestiaConnectionViewModel(
            revocationApi(paths) { HestiaResponse(200, """{"ok":true}""") },
            backgroundScope,
            installationSessions = storage,
        )
        val passes = model.revocationPasses()
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        var failures = 1
        storage.beforeOperation = { if (failures-- > 0) throw IllegalStateException("Synthetic unclassified failure") }

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        passes.first { it >= 2 }
        assertEquals(1, paths.count { it == "/api/logout" })
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun aSignInIsRefusedForABearerTheSignOutLoggedOutDirectly() = runTest {
        val directory = folder.newFolder()
        val storage = storage(directory)
        assertTrue(storage.save(Session))
        val paths = mutableListOf<String>()
        val api = HestiaApi(HestiaTransport { request ->
            paths += request.path
            when (request.path) {
                "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401) else HestiaResponse(200, Identity)
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Bearer"}""")
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        assertEquals(HomeWithoutRooms, model.ui.first { !it.isBusy }.page)
        // The queue cannot be written, so the sign-out logs the bearer out directly.
        assertTrue(File(directory, "hestia-installation-revocations.v1").mkdir())
        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertEquals(1, paths.count { it == "/api/logout" })

        // A same-second login returns the bearer that was just logged out; it is never verified.
        model.signIn(Actor, "fixture-password")
        val refused = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SignIn(Origin), refused.page)
        assertEquals(R.string.hestia_invalid_response, refused.message)
        assertEquals(2, paths.count { it == "/api/login" })
        assertEquals(1, paths.count { it == "/api/whoami" })
    }

    private fun revocationApi(paths: MutableList<String>, logout: () -> HestiaResponse) = HestiaApi(HestiaTransport { request ->
        paths += request.path
        assertEquals(Origin, request.origin)
        // A new connection asks who is signed in without a bearer.
        if (request.path == "/api/whoami" && request.bearerToken == null) return@HestiaTransport HestiaResponse(401)
        assertTrue(request.bearerToken == Bearer)
        when (request.path) {
            "/api/whoami" -> HestiaResponse(200, Identity)
            "/api/discovery" -> HestiaResponse(403)
            "/api/logout" -> logout()
            else -> error("Unexpected route")
        }
    })

    private fun HestiaConnectionViewModel.revocationPasses(): MutableStateFlow<Int> =
        MutableStateFlow(0).also { passes -> afterRevocations = { passes.value++ } }

    private suspend fun assertSavedSession(storage: HestiaInstallationSessionStore) {
        val saved = (storage.read() as HestiaInstallationSessionRead.Found).session
        assertEquals(Origin, saved.origin)
        assertEquals(Actor, saved.user)
        assertEquals(Bearer, saved.bearerToken)
    }

    private fun storage(directory: File = folder.newFolder()) = HestiaInstallationSessionStore(directory, SessionKeys())

    private class SessionKeys : HestiaInstallationSessionKeys {
        private var key: SecretKey? = SecretKeySpec(ByteArray(32), "AES")
        var available = true
        var writable = true

        override fun current(): SecretKey? {
            if (!available) throw KeyStoreException("Temporarily unavailable")
            return key
        }

        override fun getOrCreate(): SecretKey {
            if (!writable) throw KeyStoreException("Cannot write key")
            return current() ?: SecretKeySpec(ByteArray(32), "AES").also { key = it }
        }

        override fun delete() {
            key = null
        }
    }

    @Test
    fun anOldRestoreRejectionLeavesTheReplacementLoginIntact() = runTest {
        val storage = storage()
        assertTrue(storage.save(Session))
        val verifying = CompletableDeferred<Unit>()
        val reject = CompletableDeferred<Unit>()
        val logouts = mutableListOf<String?>()
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> {
                    assertEquals(Bearer, request.bearerToken)
                    verifying.complete(Unit)
                    reject.await()
                    HestiaResponse(401)
                }
                "/api/logout" -> {
                    logouts += request.bearerToken
                    HestiaResponse(401)
                }
                else -> error("Unexpected route")
            }
        })
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage)
        val passes = model.revocationPasses()
        verifying.await()
        assertTrue(storage.save(HestiaSession(Origin, Actor, NewerBearer)))
        reject.complete(Unit)
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        passes.first { it >= 1 }
        assertEquals(NewerBearer, (storage.read() as HestiaInstallationSessionRead.Found).session.bearerToken)
        assertEquals(listOf<String?>(Bearer), logouts)
    }

    private companion object {
        const val Actor = "fixture-account"
        const val Bearer = "fixture-installation-token"
        const val Identity = """{"user":"$Actor","role":"viewer"}"""
        val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val Session = HestiaSession(Origin, Actor, Bearer)
        const val NewerBearer = "fixture-newer-token"
        val OtherOrigin = requireNotNull(HestiaOrigin.parse("https://other.hestia.example"))
        val HomeWithoutRooms = HestiaConnectionPage.Home(Origin, HestiaIdentity.User(Actor, HestiaRole.Viewer), null)
    }
}
