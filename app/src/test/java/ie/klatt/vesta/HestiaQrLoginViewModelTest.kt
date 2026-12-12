package ie.klatt.vesta

import java.io.File
import java.io.IOException
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HestiaQrLoginViewModelTest {
    @get:Rule val folder = TemporaryFolder()

    private val requests = mutableListOf<HestiaRequest>()
    private val routes = mutableMapOf<String, suspend (HestiaRequest) -> HestiaResponse>()

    @Test
    fun addressScanWaitsForConfirmationAndThenSignsInThroughTheVerifiedSessionPath() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        assertTrue(model.ui.value.canScanQrLogin)

        model.receiveQrScan(scan(Target))
        runCurrent()

        assertEquals(Target, model.ui.value.qrLogin.pendingOrigin)
        assertTrue("No request may precede confirmation", requests.isEmpty())

        model.confirmQrLogin()
        model.ui.first { !it.isBusy }

        assertEquals(
            listOf("/api/auth/features", "/api/auth/qr-redeem", "/api/whoami", "/api/discovery"),
            requests.map { it.path },
        )
        assertTrue(requests.all { it.origin == Target })
        assertEquals(listOf(null, null, Bearer, Bearer), requests.map { it.bearerToken })
        val ui = model.ui.value
        assertEquals(HestiaConnectionPage.Home(Target, Owner, HestiaHomeSummary(2, 1, 1, "home")), ui.page)
        assertEquals(Target.address, ui.address)
        assertNull(ui.qrLogin.pendingOrigin)
        assertNull(ui.qrLogin.message)
        assertFalse(ui.sessionWillNotPersist)
        val saved = storage.read() as HestiaInstallationSessionRead.Found
        assertEquals(Target, saved.session.origin)
        assertEquals("owner", saved.session.user)
        assertEquals(Bearer, saved.session.bearerToken)
    }

    @Test
    fun cancellingTheConfirmationSendsNothing() = runTest {
        serve(Target)
        val model = HestiaConnectionViewModel(api(), backgroundScope)

        model.receiveQrScan(scan(Target))
        model.cancelQrLogin()
        model.confirmQrLogin()
        runCurrent()

        assertTrue(requests.isEmpty())
        assertEquals(HestiaConnectionUi(), model.ui.value)
    }

    @Test
    fun editingTheAddressDropsAPendingScan() = runTest {
        serve(Target)
        val model = HestiaConnectionViewModel(api(), backgroundScope)

        model.receiveQrScan(scan(Target))
        model.editAddress("https://other.example")
        model.confirmQrLogin()
        runCurrent()

        assertTrue(requests.isEmpty())
        assertNull(model.ui.value.qrLogin.pendingOrigin)
    }

    @Test
    fun aStalePendingScanIsNotSubmittedAfterThePromptWasCleared() = runTest {
        serve(Target)
        val model = HestiaConnectionViewModel(api(), backgroundScope)
        model.editAddress("https://other.example")

        model.receiveQrScan(scan(Target))
        model.editAddress("https://hestia.example")
        model.confirmQrLogin()
        runCurrent()
        assertTrue(requests.isEmpty())

        // A later scan is accepted again once the stale one was dropped.
        model.receiveQrScan(scan(Target))
        assertEquals(Target, model.ui.value.qrLogin.pendingOrigin)
    }

    @Test
    fun invalidScanShowsAMessageWithoutAnyRequest() = runTest {
        val model = HestiaConnectionViewModel(api(), backgroundScope)

        model.receiveQrScan("https://hestia.example/login")
        runCurrent()

        assertTrue(requests.isEmpty())
        assertNull(model.ui.value.qrLogin.pendingOrigin)
        assertEquals(
            HestiaQrLoginMessage.Text(R.string.hestia_qr_not_sign_in_code),
            model.ui.value.qrLogin.message,
        )
        // A valid scan clears the old message.
        model.receiveQrScan(scan(Target))
        assertNull(model.ui.value.qrLogin.message)
    }

    @Test
    fun signInPageOffersScanningOnlyWhenTheServerAdvertisesQrLogin() = runTest {
        routes["/api/whoami"] = { HestiaResponse(401) }
        routes["/api/auth/features"] = { HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null}""") }
        val model = signInModel(Target)
        assertFalse(model.ui.value.canScanQrLogin)

        model.refreshQrLoginAvailability()
        runCurrent()
        assertFalse(model.ui.value.canScanQrLogin)
        model.receiveQrScan(scan(Target))
        assertNull(model.ui.value.qrLogin.pendingOrigin)

        routes["/api/auth/features"] = { features(Target) }
        model.refreshQrLoginAvailability()
        runCurrent()
        assertTrue(model.ui.value.canScanQrLogin)
        assertEquals(Target, model.ui.value.qrLogin.availableOrigin)

        routes["/api/auth/features"] = { throw HestiaFailure(HestiaFailureKind.Network) }
        model.refreshQrLoginAvailability()
        runCurrent()
        assertFalse(model.ui.value.canScanQrLogin)
    }

    @Test
    fun availabilityForAnEarlierPageIsIgnored() = runTest {
        routes["/api/whoami"] = { HestiaResponse(401) }
        val features = CompletableDeferred<HestiaResponse>()
        routes["/api/auth/features"] = { features.await() }
        val model = signInModel(Target)

        model.refreshQrLoginAvailability()
        runCurrent()
        model.changeServer()
        features.complete(features(Target))
        runCurrent()

        assertEquals(HestiaConnectionPage.Address, model.ui.value.page)
        assertNull(model.ui.value.qrLogin.availableOrigin)
        // Only the sign-in page probes availability.
        val before = requests.size
        model.refreshQrLoginAvailability()
        runCurrent()
        assertEquals(before, requests.size)
    }

    @Test
    fun availabilityArrivingAfterAPasswordSignInIsIgnored() = runTest {
        serve(Target)
        val features = CompletableDeferred<HestiaResponse>()
        routes["/api/auth/features"] = { features.await() }
        routes["/api/whoami"] = { if (it.bearerToken == null) HestiaResponse(401) else identity() }
        routes["/api/login"] = { HestiaResponse(200, """{"ok":true,"user":"owner","token":"$Bearer"}""") }
        val model = signInModel(Target)

        model.refreshQrLoginAvailability()
        runCurrent()
        model.signIn("owner", "fake-password")
        runCurrent()
        assertTrue(model.ui.value.page is HestiaConnectionPage.Home)
        features.complete(features(Target))
        runCurrent()

        assertNull(model.ui.value.qrLogin.availableOrigin)
    }

    @Test
    fun scanForTheShownSignInServerSignsInWithoutConfirmation() = runTest {
        serve(Target)
        routes["/api/whoami"] = { if (it.bearerToken == null) HestiaResponse(401) else identity() }
        val model = signInModel(Target)
        model.refreshQrLoginAvailability()
        runCurrent()
        requests.clear()

        model.receiveQrScan(scan(Target))
        runCurrent()

        assertNull(model.ui.value.qrLogin.pendingOrigin)
        assertEquals(
            listOf("/api/auth/features", "/api/auth/qr-redeem", "/api/whoami", "/api/discovery"),
            requests.map { it.path },
        )
        assertTrue(model.ui.value.page is HestiaConnectionPage.Home)
    }

    @Test
    fun scanForAnotherServerOnSignInAsksFirstAndKeepsThePageOnFailure() = runTest {
        serve(Target)
        routes["/api/whoami"] = { HestiaResponse(401) }
        routes["/api/auth/qr-redeem"] = { HestiaResponse(401, """{"error":{"code":"qr_code_invalid"}}""") }
        val model = signInModel(Saved)
        routes["/api/auth/features"] = {
            features(if (it.origin == Saved) Saved else Target)
        }
        model.refreshQrLoginAvailability()
        runCurrent()
        requests.clear()

        model.receiveQrScan(scan(Target))
        assertEquals(Target, model.ui.value.qrLogin.pendingOrigin)
        assertTrue(requests.isEmpty())
        model.confirmQrLogin()
        runCurrent()

        assertEquals(listOf(Target, Target), requests.map { it.origin })
        val ui = model.ui.value
        assertEquals(HestiaConnectionPage.SignIn(Saved), ui.page)
        assertEquals(Saved.address, ui.address)
        assertEquals(HestiaQrLoginMessage.Text(R.string.hestia_qr_invalid_code), ui.qrLogin.message)
        assertNull(ui.message)
        assertFalse(ui.isBusy)
    }

    @Test
    fun serverRefusalsAreShownWithoutDetail() = runTest {
        val cases = listOf(
            HestiaResponse(400, """{"error":{"code":"qr_auth_ambiguous"}}""") to
                HestiaQrLoginMessage.Text(R.string.hestia_qr_refused),
            HestiaResponse(400, """{"error":{"code":"qr_origin_mismatch"}}""") to
                HestiaQrLoginMessage.Text(R.string.hestia_qr_origin_mismatch),
            HestiaResponse(503) to HestiaQrLoginMessage.Text(R.string.hestia_qr_origin_unavailable),
            HestiaResponse(500) to HestiaQrLoginMessage.Text(R.string.hestia_qr_failed),
            HestiaResponse(429, retryAfter = "29.5") to HestiaQrLoginMessage.Text(R.string.hestia_qr_rate_limited),
            HestiaResponse(429, retryAfter = "0") to HestiaQrLoginMessage.Text(R.string.hestia_qr_rate_limited),
            HestiaResponse(429, retryAfter = "30") to HestiaQrLoginMessage.RetryIn(30),
        )
        cases.forEach { (reply, expected) ->
            requests.clear()
            serve(Target)
            routes["/api/auth/qr-redeem"] = { reply }
            assertEquals(expected, failedScan())
            assertEquals(listOf("/api/auth/features", "/api/auth/qr-redeem"), requests.map { it.path })
        }
    }

    @Test
    fun theFeaturesProbeOfTheScannedServerGatesTheRedeem() = runTest {
        val cases = listOf(
            HestiaResponse(200, """{"auth_contract":2,"features":[],"qr_origin":null}""") to
                HestiaQrLoginMessage.Text(R.string.hestia_qr_unsupported),
            HestiaResponse(404) to HestiaQrLoginMessage.Text(R.string.hestia_qr_unsupported),
            features(Saved) to HestiaQrLoginMessage.Text(R.string.hestia_qr_origin_mismatch),
            HestiaResponse(200, """{"auth_contract":2,"features":["qr_login"],"qr_origin":null}""") to
                HestiaQrLoginMessage.Text(R.string.hestia_qr_origin_mismatch),
            null to HestiaQrLoginMessage.Text(R.string.hestia_qr_failed),
        )
        cases.forEach { (reply, expected) ->
            requests.clear()
            serve(Target)
            routes["/api/auth/features"] = { reply ?: throw HestiaFailure(HestiaFailureKind.Network) }
            assertEquals(expected, failedScan())
            assertEquals(listOf("/api/auth/features"), requests.map { it.path })
        }
    }

    @Test
    fun aRedeemedSessionThatFailsVerificationIsLoggedOutAndNotKept() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        routes["/api/whoami"] = { HestiaResponse(200, """{"user":"someone-else","role":"admin"}""") }
        val loggedOut = CompletableDeferred<Unit>()
        routes["/api/logout"] = {
            loggedOut.complete(Unit)
            HestiaResponse(200, """{"ok":true}""")
        }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }

        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        model.ui.first { !it.isBusy }
        loggedOut.await()

        val ui = model.ui.value
        assertEquals(HestiaConnectionPage.Address, ui.page)
        assertEquals(R.string.hestia_invalid_response, ui.message)
        assertNull(ui.qrLogin.message)
        assertEquals("", ui.address)
        val logout = requests.single { it.path == "/api/logout" }
        assertEquals(Target, logout.origin)
        assertEquals(Bearer, logout.bearerToken)
        assertTrue(requests.none { it.path == "/api/discovery" })
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    /** Connect to a server whose login cannot be read yet, then a sign-in at a third server that fails. */
    @Test
    fun aFailedSignInElsewhereLeavesTheKeptLoginToBeRestored() = runTest {
        val keys = SessionKeys()
        val storage = HestiaInstallationSessionStore(folder.newFolder(), keys)
        val kept = requireNotNull(HestiaOrigin.parse("https://kept.example.test"))
        assertTrue(storage.save(HestiaSession(kept, "owner", "fixture-kept-token")))
        assertTrue(storage.beginSignOut(HestiaSignOutDestination.Address, keep = kept))
        keys.available = false
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        while (model.ui.value.page is HestiaConnectionPage.SigningOut) {
            model.retrySignOut()
            model.ui.first { !it.isBusy }
        }
        model.editAddress("synthetic")
        model.ui.first { it.canScanQrLogin }
        routes["/api/whoami"] = { HestiaResponse(200, """{"user":"someone-else","role":"admin"}""") }
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        assertEquals(R.string.hestia_invalid_response, model.ui.first { !it.isBusy }.message)
        keys.available = true
        assertEquals(
            HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.Address, kept), storage.read(),
        )

        // The next start, with the vault open.
        requests.clear()
        routes["/api/whoami"] = { identity() }
        val next = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        assertEquals(kept, (next.ui.first { !it.isBusy }.page as HestiaConnectionPage.Home).origin)
        assertEquals(kept, (storage.read() as HestiaInstallationSessionRead.Found).session.origin)
        assertTrue(requests.none { it.path == "/api/logout" && it.origin == kept })
    }

    /** The worker's recovery holds both stores for as long as their keys and the disk take. */
    @Test
    fun aSignInWaitsForStorageWithoutHoldingUpTheMainThread() = runTest {
        val main = Thread.currentThread()
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        val devices = HestiaDeviceCredentialStore(folder.newFolder(), DeviceKeys())
        assertTrue(devices.recordSignOut(null, emptySet()))
        serve(Target)
        val model = modelWith(storage, devices)
        model.ui.first { !it.isBusy }
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        routes["/api/discovery"] = {
            // Verified. From here on the sign-in settles storage, which somebody else now holds.
            assertTrue(storage.beginSignOut(HestiaSignOutDestination.Address, keep = Target))
            backgroundScope.launch(Dispatchers.IO) {
                storage.recordPendingSignOut { _, _ ->
                    held.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
            }
            assertTrue(withContext(Dispatchers.IO) { held.await(10, TimeUnit.SECONDS) })
            HestiaResponse(200, """{"summary":{"total":0,"confirmed":0,"unknown":0}}""")
        }
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        withContext(Dispatchers.IO) { held.await(10, TimeUnit.SECONDS) }
        val started = System.nanoTime()
        repeat(20) {
            runCurrent()
            withContext(Dispatchers.IO) { Thread.sleep(10) }
        }
        assertEquals(main, Thread.currentThread())
        assertTrue(model.ui.value.isBusy)
        assertTrue("The main thread waited", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10))
        release.countDown()
        assertTrue(model.ui.first { !it.isBusy }.page is HestiaConnectionPage.Home)
        assertEquals(Target, (storage.read() as HestiaInstallationSessionRead.Found).session.origin)
        assertNull(devices.owedSignOut())
    }

    /** The address is edited right after the login was saved, or right after the earlier sign-out was settled for it. */
    @Test
    fun aSignInSupersededWhileItSettlesLeavesNothingBehind() = runTest {
        for (settled in listOf(false, true)) {
            val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
            val devices = HestiaDeviceCredentialStore(folder.newFolder(), DeviceKeys())
            assertTrue(devices.recordSignOut(null, emptySet()))
            val owed = devices.owedSignOut()
            serve(Target)
            routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
            val model = modelWith(storage, devices)
            model.ui.first { !it.isBusy }
            val rolledBack = CompletableDeferred<Unit>()
            model.afterRollback = { rolledBack.complete(Unit) }
            var settlements = 0
            model.afterSettling = {
                settlements++
                if (settled) {
                    assertNull(devices.peekOwedSignOut())
                    model.editAddress("superseding")
                }
            }
            if (!settled) storage.afterCommit = { model.editAddress("superseding") }
            model.receiveQrScan(scan(Target))
            model.confirmQrLogin()
            rolledBack.await()
            assertEquals("superseding", model.ui.first { !it.isBusy && it.address == "superseding" }.address)
            assertEquals(if (settled) 1 else 0, settlements)
            storage.forgetProcessState()
            assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
            assertNull(storage.peekSignOut())
            assertEquals(owed, devices.owedSignOut())
        }
    }

    private fun TestScope.modelWith(storage: HestiaInstallationSessionStore, devices: HestiaDeviceCredentialStore) =
        HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage) { scope, exchange ->
            val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
            HestiaDevicePairingController(scope, devices, attempts, exchange, scheduleRevocations = {})
        }

    private class DeviceKeys : HestiaDeviceCredentialKeys {
        private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        override fun current(): SecretKey = key
        override fun getOrCreate(): SecretKey = key
    }

    @Test
    fun onlyASignInThatSucceedsSettlesWhatAnEarlierSignOutOwes() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        val devices = HestiaDeviceCredentialStore(folder.newFolder(), DeviceKeys())
        assertTrue(devices.recordSignOut(null, emptySet()))
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        routes["/api/whoami"] = { HestiaResponse(200, """{"user":"someone-else","role":"admin"}""") }
        val model = modelWith(storage, devices)
        model.ui.first { !it.isBusy }
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        assertEquals(HestiaConnectionPage.Address, model.ui.first { !it.isBusy }.page)
        assertEquals(true, devices.owedSignOut()?.local)

        // Another bearer, as the first one is being revoked.
        routes["/api/auth/qr-redeem"] = { HestiaResponse(200, """{"ok":true,"user":"owner","token":"$NewerBearer"}""") }
        routes["/api/whoami"] = { identity() }
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        assertTrue(model.ui.first { !it.isBusy }.page is HestiaConnectionPage.Home)
        assertNull(devices.owedSignOut())
    }

    @Test
    fun aCancelledSignInNeitherRollsBackNorLogsOutANewerSignInWithTheSameBearer() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        val model = racingSignIns(newerBearer = Bearer, storage)

        // Same account and bearer: the newer sign-in wrote the record and holds the bearer, so the older
        // attempt leaves the record and sends no logout that would sign the newer session out on the server.
        assertTrue(requests.none { it.path == "/api/logout" })
        val saved = storage.read() as HestiaInstallationSessionRead.Found
        assertEquals(Bearer, saved.session.bearerToken)
        assertEquals(HestiaConnectionPage.Home(Target, Owner, HestiaHomeSummary(2, 1, 1, "home")), model.ui.value.page)
    }

    @Test
    fun aBearerQueuedByAnOlderRollbackIsRevokedOnlyOnceANewerSessionNoLongerHoldsIt() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val firstVerifying = CompletableDeferred<Unit>()
        val firstVerification = CompletableDeferred<Unit>()
        val newerVerifying = CompletableDeferred<Unit>()
        val newerVerification = CompletableDeferred<Unit>()
        var verifications = 0
        // The first attempt is stuck in a verification that ignores cancellation; the newer one waits for the test.
        routes["/api/whoami"] = {
            when (++verifications) {
                1 -> {
                    firstVerifying.complete(Unit)
                    withContext(NonCancellable) { firstVerification.await() }
                    identity()
                }
                2 -> {
                    newerVerifying.complete(Unit)
                    newerVerification.await()
                    identity()
                }
                else -> if (it.bearerToken == NewerBearer) identity() else HestiaResponse(401)
            }
        }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        val rollbacks = MutableStateFlow(0)
        model.afterRollback = { rollbacks.value++ }
        val passes = MutableStateFlow(0)
        model.afterRevocations = { passes.value++ }
        model.ui.first { !it.isBusy }
        passes.first { it >= 1 }
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        firstVerifying.await()
        model.editAddress("synthetic")
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        newerVerifying.await()

        // Queue first: the older attempt rolls back while the newer one, verifying, holds the same bearer.
        firstVerification.complete(Unit)
        rollbacks.first { it >= 1 }
        passes.first { it >= 2 }
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })
        assertTrue(requests.none { it.path == "/api/logout" })

        // Then save: the newer attempt installs the queued bearer, and the pass after it still skips it.
        newerVerification.complete(Unit)
        model.ui.first { it.page is HestiaConnectionPage.Home && !it.isBusy }
        passes.first { it >= 3 }
        assertEquals(Bearer, (storage.read() as HestiaInstallationSessionRead.Found).session.bearerToken)
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })
        assertTrue(requests.none { it.path == "/api/logout" })

        // Then replace: the session expires on the server, and a QR sign-in installs a different bearer.
        routes["/api/discovery"] = { HestiaResponse(401) }
        model.refreshHome()
        model.ui.first { it.page == HestiaConnectionPage.SignIn(Target) && !it.isBusy }
        routes["/api/discovery"] = {
            HestiaResponse(200, """{"summary":{"total":2,"confirmed":1,"unknown":1},"mode":"home"}""")
        }
        routes["/api/auth/qr-redeem"] = { HestiaResponse(200, """{"ok":true,"user":"owner","token":"$NewerBearer"}""") }
        model.refreshQrLoginAvailability()
        model.ui.first { it.canScanQrLogin }
        model.receiveQrScan(scan(Target))
        model.ui.first { it.page is HestiaConnectionPage.Home && !it.isBusy }
        passes.first { it >= 4 }

        assertEquals(listOf(Bearer), requests.filter { it.path == "/api/logout" }.map { it.bearerToken })
        assertTrue(storage.pendingRevocations().isEmpty())
        assertEquals(NewerBearer, (storage.read() as HestiaInstallationSessionRead.Found).session.bearerToken)
    }

    @Test
    fun aCancelledSignInKeepsTheBearerOfTheInstalledSessionWithoutAStore() = runTest {
        val model = racingSignIns(newerBearer = Bearer, storage = null)

        assertTrue(requests.none { it.path == "/api/logout" })
        assertEquals(HestiaConnectionPage.Home(Target, Owner, HestiaHomeSummary(2, 1, 1, "home")), model.ui.value.page)
    }

    @Test
    fun aCancelledSignInWithADifferentBearerIsStillLoggedOut() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        val model = racingSignIns(newerBearer = NewerBearer, storage)

        val logout = requests.single { it.path == "/api/logout" }
        assertEquals(Target, logout.origin)
        assertEquals(Bearer, logout.bearerToken)
        val saved = storage.read() as HestiaInstallationSessionRead.Found
        assertEquals(NewerBearer, saved.session.bearerToken)
        assertEquals(HestiaConnectionPage.Home(Target, Owner, HestiaHomeSummary(2, 1, 1, "home")), model.ui.value.page)
    }

    /** Signs in twice; the first attempt is superseded, the second wins, and then the first attempt fails. */
    private suspend fun TestScope.racingSignIns(
        newerBearer: String,
        storage: HestiaInstallationSessionStore?,
    ): HestiaConnectionViewModel {
        serve(Target)
        var redeems = 0
        routes["/api/auth/qr-redeem"] = {
            val token = if (++redeems == 1) Bearer else newerBearer
            HestiaResponse(200, """{"ok":true,"user":"owner","token":"$token"}""")
        }
        val firstVerification = CompletableDeferred<Unit>()
        val verifying = CompletableDeferred<Unit>()
        var verifications = 0
        // The first attempt is stuck in a verification that ignores cancellation, like a blocking socket read.
        routes["/api/whoami"] = {
            if (++verifications == 1) {
                verifying.complete(Unit)
                withContext(NonCancellable) { firstVerification.await() }
            }
            identity()
        }
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        val rolledBack = CompletableDeferred<Unit>()
        model.afterRollback = { rolledBack.complete(Unit) }
        val passes = MutableStateFlow(0)
        model.afterRevocations = { passes.value++ }
        model.ui.first { !it.isBusy }
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        // Admission checks the revocation queue on the storage dispatcher before verification starts.
        verifying.await()
        assertEquals(1, verifications)

        model.editAddress("synthetic")
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        model.ui.first { it.page is HestiaConnectionPage.Home }
        firstVerification.complete(Unit)
        rolledBack.await()
        // The rollback queued the bearer; passes ran at launch, after the newer sign-in and after the rollback.
        if (storage != null) passes.first { it >= 3 }
        runCurrent()
        return model
    }

    @Test
    fun anAddressEditCompletesOnlyAfterTheSupersededRecordIsRemoved() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        val committed = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The save holds the commit lock after its record replaced the old one, so cleanup cannot run yet.
        storage.afterCommit = {
            committed.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) throw AssertionError("The cleanup was never released")
        }

        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        runCurrent()
        assertTrue("The sign-in never committed", withContext(Dispatchers.IO) { committed.await(5, TimeUnit.SECONDS) })
        model.editAddress("synthetic")
        runCurrent()

        // The edit is pending while the superseded record may still restore.
        assertTrue(model.ui.value.isBusy)
        assertFalse(model.ui.value.address == "synthetic")

        release.countDown()
        model.ui.first { it.address == "synthetic" }
        assertEquals(HestiaConnectionUi(address = "synthetic"), model.ui.value)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun leavingStopsAwayPresenceBeforeWaitingForTheCleanupOfALeftSignIn() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val enrollment = MemoryAlarmEnrollmentStore().apply {
            update { AlarmEnrollment(reporting = true, home = AlarmHome.of(10.0, 20.0), homeId = "synthetic-home") }
        }
        var fenceClears = 0
        val presence = AlarmPresenceCoordinator(
            store = enrollment,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onFailed: () -> Unit) = true
                override fun clear() { fenceClears++ }
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() = Unit
                override fun cancel() = Unit
                override fun deliverSoon() = Unit
            },
            locator = AlarmLocator { null },
            reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Recorded },
            scope = backgroundScope,
        )
        val devices = HestiaDeviceCredentialStore(folder.newFolder(), object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32) { 3 }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        })
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val model = HestiaConnectionViewModel(api(), backgroundScope, storage, presence) { scope, exchange ->
            HestiaDevicePairingController(scope, devices, attempts, exchange, scheduleRevocations = {})
        }
        model.ui.first { !it.isBusy }
        val release = holdCommit(storage)
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        awaitCommit(release)

        model.changeServer()
        // The superseded record still holds the leave, so nothing is cleared, yet nothing is reported any more.
        assertTrue(model.ui.value.isBusy)
        assertFalse(model.ui.value.page is HestiaConnectionPage.SigningOut)
        assertFalse(presence.reportingIntent)
        assertTrue(enrollment.read().reporting)
        assertEquals(0, fenceClears)

        release.second.countDown()
        assertEquals(HestiaConnectionPage.Address, model.ui.first { !it.isBusy && it.page !is HestiaConnectionPage.SigningOut }.page)
        assertEquals(AlarmEnrollment(), enrollment.read())
        assertTrue(fenceClears > 0)
    }

    @Test
    fun aCleanupThatKeepsFailingShowsAnErrorAndARetryThatCompletesTheLatestEdit() = runTest {
        val directory = folder.newFolder()
        val storage = HestiaInstallationSessionStore(directory, SessionKeys())
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        val shown = model.ui.first { !it.isBusy }.address
        val blocker = supersedeUnremovably(model, storage, directory)

        model.editAddress("synthetic")
        val firstWaiter = checkNotNull(model.cleanupWaiter)
        // A newer edit replaces the waiter rather than adding another.
        model.editAddress("synthetic-newer")
        assertTrue(firstWaiter.isCancelled)
        assertTrue(model.ui.value.isBusy)

        // The bounded cleanup gives up: the edit is not acknowledged, and the page offers a retry.
        val failed = model.ui.first { it.canRetryCleanup }
        assertFalse(failed.isBusy)
        assertEquals(shown, failed.address)
        assertEquals(R.string.hestia_session_cleanup_error, failed.message)
        assertFalse(failed.canScanQrLogin)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())

        // No request can move on past the unresolved cleanup.
        val sent = requests.size
        model.connect()
        model.receiveQrScan(scan(Target))
        runCurrent()
        assertEquals(sent, requests.size)
        assertEquals(failed, model.ui.value)

        // Retyping the edit that failed runs the cleanup again rather than being ignored.
        model.editAddress("synthetic-newer")
        assertTrue(model.ui.value.isBusy)
        assertEquals(R.string.hestia_session_cleanup_error, model.ui.first { it.canRetryCleanup }.message)

        // Storage recovers, and the explicit retry completes the latest edit before anything else.
        assertTrue(blocker.delete())
        model.retryCleanup()
        model.ui.first { it.address == "synthetic-newer" }
        assertEquals(HestiaConnectionUi(address = "synthetic-newer"), model.ui.value)
        // The marker survives a restart, so the cancelled sign-in is never restored.
        storage.forgetProcessState()
        assertEquals(HestiaInstallationSessionRead.Missing, HestiaInstallationSessionStore(directory, SessionKeys()).read())
    }

    @Test
    fun noSignInStartsWhileTheCleanupOfALeftSignInIsUnresolved() = runTest {
        val directory = folder.newFolder()
        val storage = HestiaInstallationSessionStore(directory, SessionKeys())
        serve(Target)
        routes["/api/whoami"] = { if (it.bearerToken == null) HestiaResponse(401) else identity() }
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        routes["/api/login"] = { error("No password sign-in may start") }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        model.editAddress(Target.address)
        model.connect()
        model.ui.first { it.page == HestiaConnectionPage.SignIn(Target) }
        model.refreshQrLoginAvailability()
        runCurrent()
        storage.unlink = { throw IOException("Synthetic unlink failure") }
        val blocker = File(directory, "hestia-installation-session.v1.superseded").apply { writeBytes(ByteArray(0)) }
        val release = holdCommit(storage)
        model.receiveQrScan(scan(Target))
        awaitCommit(release)
        // Leaving the sign-in supersedes its committed record, which can be neither removed nor marked.
        model.changeServer()
        release.second.countDown()

        val failed = model.ui.first { it.canRetryCleanup }
        assertEquals(HestiaConnectionPage.SignIn(Target), failed.page)
        assertFalse(failed.canScanQrLogin)
        val sent = requests.size
        model.signIn("owner", "fixture-password")
        model.receiveQrScan(scan(Target))
        runCurrent()
        assertEquals(sent, requests.size)
        assertEquals(failed, model.ui.value)

        // After recovery, the retry completes the cleanup and only then leaves the sign-in.
        assertTrue(blocker.delete())
        model.retryCleanup()
        assertEquals(HestiaConnectionPage.Address, model.ui.first { !it.isBusy && !it.canRetryCleanup }.page)
        storage.forgetProcessState()
        assertEquals(HestiaInstallationSessionRead.Missing, HestiaInstallationSessionStore(directory, SessionKeys()).read())
        // Requests start again.
        model.connect()
        runCurrent()
        assertTrue(requests.size > sent)
    }

    @Test
    fun clearingTheViewModelStopsWaitingForACleanup() = runTest {
        val directory = folder.newFolder()
        val storage = HestiaInstallationSessionStore(directory, SessionKeys())
        val owner = ViewModelStore()
        val model = ViewModelProvider.create(owner, viewModelFactory {
            initializer { HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage) }
        })[HestiaConnectionViewModel::class]
        model.ui.first { !it.isBusy }
        supersedeUnremovably(model, storage, directory)
        model.editAddress("synthetic")
        val waiter = checkNotNull(model.cleanupWaiter)

        owner.clear()
        assertTrue(waiter.isCancelled)
    }

    /**
     * Supersedes a QR sign-in whose record has just committed, while the record can be neither unlinked nor marked.
     * Returns the file that blocks the marker folder.
     */
    private suspend fun TestScope.supersedeUnremovably(
        model: HestiaConnectionViewModel,
        storage: HestiaInstallationSessionStore,
        directory: File,
    ): File {
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        storage.unlink = { throw IOException("Synthetic unlink failure") }
        val blocker = File(directory, "hestia-installation-session.v1.superseded").apply { writeBytes(ByteArray(0)) }
        val release = holdCommit(storage)
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        awaitCommit(release)
        // Supersede the committed sign-in by changing the address, then let the commit finish.
        model.editAddress("superseding")
        release.second.countDown()
        runCurrent()
        return blocker
    }

    @Test
    fun changingServerCompletesOnlyAfterTheSupersededRecordIsRemoved() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        routes["/api/whoami"] = { if (it.bearerToken == null) HestiaResponse(401) else identity() }
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        model.editAddress(Target.address)
        model.connect()
        model.ui.first { it.page == HestiaConnectionPage.SignIn(Target) }
        model.refreshQrLoginAvailability()
        runCurrent()
        val release = holdCommit(storage)

        model.receiveQrScan(scan(Target))
        awaitCommit(release)
        model.changeServer()
        runCurrent()

        assertEquals(HestiaConnectionPage.SignIn(Target), model.ui.value.page)
        assertTrue(model.ui.value.isBusy)

        release.second.countDown()
        model.ui.first { it.page == HestiaConnectionPage.Address }
        assertEquals(HestiaConnectionUi(address = Target.address), model.ui.value)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun theLastAddressEditWinsWhileAnEarlierOneWaitsForCleanup() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        val shown = model.ui.value.address
        val release = holdCommit(storage)

        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        awaitCommit(release)
        model.editAddress("synthetic")
        // Reverting to the address still shown is a new edit, not a no-op.
        model.editAddress(shown)
        model.editAddress(shown)
        runCurrent()
        assertTrue(model.ui.value.isBusy)

        release.second.countDown()
        model.ui.first { !it.isBusy }
        runCurrent()
        assertEquals(HestiaConnectionUi(address = shown), model.ui.value)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun anEditDroppedByANewerActionCanBeEnteredAgain() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        val release = holdCommit(storage)

        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        awaitCommit(release)
        model.editAddress("synthetic")
        // A newer action supersedes the waiting edit before its cleanup finishes.
        model.changeServer()
        release.second.countDown()
        model.ui.first { !it.isBusy }
        runCurrent()

        model.editAddress("synthetic")
        model.ui.first { !it.isBusy }
        runCurrent()
        assertEquals("synthetic", model.ui.value.address)
    }

    /** Makes the next save hold the commit lock right after its record is written, until released. */
    private fun holdCommit(storage: HestiaInstallationSessionStore): Pair<CountDownLatch, CountDownLatch> {
        val committed = CountDownLatch(1)
        val release = CountDownLatch(1)
        storage.afterCommit = {
            committed.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) throw AssertionError("The cleanup was never released")
        }
        return committed to release
    }

    private suspend fun TestScope.awaitCommit(latches: Pair<CountDownLatch, CountDownLatch>) {
        runCurrent()
        assertTrue("The sign-in never committed", withContext(Dispatchers.IO) { latches.first.await(5, TimeUnit.SECONDS) })
    }

    @Test
    fun leavingASignInWhoseRecordJustCommittedRemovesTheRecord() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        serve(Target)
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }
        // The sign-in is superseded after its record replaced the old one but before the model applied it.
        storage.afterCommit = { model.editAddress("synthetic") }
        routes["/api/logout"] = { HestiaResponse(200, """{"ok":true}""") }
        val rolledBack = CompletableDeferred<Unit>()
        model.afterRollback = { rolledBack.complete(Unit) }

        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        rolledBack.await()
        runCurrent()

        assertEquals(HestiaConnectionPage.Address, model.ui.value.page)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
    }

    @Test
    fun scansAreIgnoredWhileARequestRunsOrAPromptIsOpen() = runTest {
        serve(Target)
        val redeem = CompletableDeferred<HestiaResponse>()
        routes["/api/auth/qr-redeem"] = { redeem.await() }
        val model = HestiaConnectionViewModel(api(), backgroundScope)

        model.receiveQrScan(scan(Target))
        model.receiveQrScan(scan(Saved))
        assertEquals(Target, model.ui.value.qrLogin.pendingOrigin)

        model.confirmQrLogin()
        runCurrent()
        assertTrue(model.ui.value.isBusy)
        model.receiveQrScan(scan(Saved))
        model.receiveQrScan("not a code")
        assertNull(model.ui.value.qrLogin.pendingOrigin)
        assertNull(model.ui.value.qrLogin.message)

        redeem.complete(HestiaResponse(401, """{"error":{"code":"qr_code_invalid"}}"""))
        runCurrent()
        assertEquals(listOf("/api/auth/features", "/api/auth/qr-redeem"), requests.map { it.path })
    }

    @Test
    fun confirmationIsDroppedIfTheRequestStartedMeanwhile() = runTest {
        serve(Target)
        val whoami = CompletableDeferred<HestiaResponse>()
        routes["/api/whoami"] = { whoami.await() }
        val model = HestiaConnectionViewModel(api(), backgroundScope)
        model.editAddress(Target.address)

        model.receiveQrScan(scan(Target))
        model.connect()
        model.confirmQrLogin()
        runCurrent()

        assertEquals(listOf("/api/whoami"), requests.map { it.path })
        assertNull(model.ui.value.qrLogin.pendingOrigin)
    }

    @Test
    fun aQrSignInWhoseBearerIsQueuedForRevocationFailsRetryably() = runTest {
        val storage = HestiaInstallationSessionStore(folder.newFolder(), SessionKeys())
        assertTrue(storage.queueRevocation(HestiaSession(Target, "owner", Bearer)))
        serve(Target)
        routes["/api/logout"] = { throw HestiaFailure(HestiaFailureKind.Network) }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        model.ui.first { !it.isBusy }

        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        val failed = model.ui.first { !it.isBusy && it.qrLogin.message != null }

        assertEquals(HestiaQrLoginMessage.Text(R.string.hestia_qr_failed), failed.qrLogin.message)
        assertEquals(HestiaConnectionPage.Address, failed.page)
        // The single-use code is not redeemed again, and the bearer is never verified or dequeued.
        assertEquals(1, requests.count { it.path == "/api/auth/qr-redeem" })
        assertFalse(requests.any { it.path == "/api/whoami" && it.bearerToken == Bearer })
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        assertEquals(listOf(Bearer), storage.pendingRevocations().map { it.bearerToken })
    }

    @Test
    fun aFailedQrSignInAfterEditingTheAddressKeepsTheSavedLoginRetry() = runTest {
        var available = true
        val base = SessionKeys()
        val keys = object : HestiaInstallationSessionKeys by base {
            override fun current(): SecretKey? {
                if (!available) throw KeyStoreException("Synthetic locked key")
                return base.current()
            }
        }
        val storage = HestiaInstallationSessionStore(folder.newFolder(), keys)
        assertTrue(storage.save(HestiaSession(Saved, "owner", Bearer)))
        available = false
        routes["/api/auth/features"] = { throw HestiaFailure(HestiaFailureKind.Network) }
        val model = HestiaConnectionViewModel(api(), backgroundScope, installationSessions = storage)
        assertTrue(model.ui.first { !it.isBusy }.canRetryRestore)

        model.editAddress(Target.address)
        assertFalse(model.ui.value.canRetryRestore)
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        val failed = model.ui.first { !it.isBusy && it.qrLogin.message != null }
        assertEquals(HestiaQrLoginMessage.Text(R.string.hestia_qr_failed), failed.qrLogin.message)
        assertEquals(HestiaConnectionPage.Address, failed.page)

        model.editAddress("")
        assertTrue(model.ui.value.canRetryRestore)
        available = true
        routes["/api/whoami"] = { if (it.bearerToken == Bearer) identity() else HestiaResponse(401) }
        routes["/api/discovery"] = { HestiaResponse(403) }
        model.connect()
        assertEquals(HestiaConnectionPage.Home(Saved, Owner, null), model.ui.first { !it.isBusy }.page)
    }

    @Test
    fun scanningIsOfferedOnlyOnTheAddressAndSignInPages() {
        val ready = HestiaConnectionUi()
        assertTrue(ready.canScanQrLogin)
        assertFalse(ready.copy(isRestoring = true).canScanQrLogin)
        assertFalse(ready.copy(canRetryRestore = true).canScanQrLogin)
        val signIn = HestiaConnectionUi(page = HestiaConnectionPage.SignIn(Target))
        assertFalse(signIn.canScanQrLogin)
        assertFalse(signIn.copy(qrLogin = HestiaQrLoginUi(availableOrigin = Saved)).canScanQrLogin)
        assertTrue(signIn.copy(qrLogin = HestiaQrLoginUi(availableOrigin = Target)).canScanQrLogin)
        val home = HestiaConnectionUi(page = HestiaConnectionPage.Home(Target, Owner, null))
        assertFalse(home.copy(qrLogin = HestiaQrLoginUi(availableOrigin = Target)).canScanQrLogin)
        assertFalse(HestiaConnectionUi(page = HestiaConnectionPage.SigningOut(HestiaSignOutDestination.Address)).canScanQrLogin)
    }

    private suspend fun TestScope.failedScan(): HestiaQrLoginMessage? {
        val model = HestiaConnectionViewModel(api(), backgroundScope)
        model.receiveQrScan(scan(Target))
        model.confirmQrLogin()
        runCurrent()
        assertEquals(HestiaConnectionPage.Address, model.ui.value.page)
        assertFalse(model.ui.value.isBusy)
        assertNull(model.ui.value.message)
        return model.ui.value.qrLogin.message
    }

    private fun TestScope.signInModel(origin: HestiaOrigin): HestiaConnectionViewModel {
        val model = HestiaConnectionViewModel(api(), backgroundScope)
        model.editAddress(origin.address)
        model.connect()
        runCurrent()
        assertEquals(HestiaConnectionPage.SignIn(origin), model.ui.value.page)
        return model
    }

    private fun serve(origin: HestiaOrigin) {
        routes["/api/auth/features"] = { features(origin) }
        routes["/api/auth/qr-redeem"] = {
            HestiaResponse(200, """{"ok":true,"user":"owner","token":"$Bearer"}""")
        }
        routes["/api/whoami"] = { if (it.bearerToken == Bearer) identity() else HestiaResponse(401) }
        routes["/api/discovery"] = {
            HestiaResponse(200, """{"summary":{"total":2,"confirmed":1,"unknown":1},"mode":"home"}""")
        }
    }

    private fun api() = HestiaApi(HestiaTransport { request ->
        requests += request
        val route = routes[request.path] ?: error("Unexpected request ${request.path}")
        route(request)
    })

    private fun features(origin: HestiaOrigin) =
        HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","qr_login"],"qr_origin":"${origin.address}"}""")

    private fun identity() = HestiaResponse(200, """{"user":"owner","role":"admin"}""")

    private fun scan(origin: HestiaOrigin) = "hestia-login:${origin.address}#$FakeCode"

    private class SessionKeys : HestiaInstallationSessionKeys {
        private var key: SecretKey? = SecretKeySpec(ByteArray(32), "AES")

        var available = true

        override fun current(): SecretKey? = if (available) key else throw KeyStoreException("Synthetic locked key")

        override fun getOrCreate(): SecretKey = current() ?: throw KeyStoreException("No key")

        override fun delete() {
            key = null
        }
    }

    private companion object {
        const val Bearer = "fake-qr-session-token"
        const val NewerBearer = "fake-qr-session-token-newer"
        const val FakeCode = "AAAAAAAAAAAAAAAAAAA"
        val Target = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val Saved = requireNotNull(HestiaOrigin.parse("https://hestia.example:8443"))
        val Owner = HestiaIdentity.User("owner", HestiaRole.Admin)
    }
}
