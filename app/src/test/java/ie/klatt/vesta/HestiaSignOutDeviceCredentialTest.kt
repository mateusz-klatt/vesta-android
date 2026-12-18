package ie.klatt.vesta

import java.io.File
import java.security.KeyStoreException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Sign-out when the device-token vault cannot be read: it must never stay pending for good. */
@OptIn(ExperimentalCoroutinesApi::class)
class HestiaSignOutDeviceCredentialTest {
    @get:Rule val folder = TemporaryFolder()

    private val deviceKeys = DeviceKeys()
    private val deviceDirectory by lazy { folder.newFolder() }
    private val devices by lazy { HestiaDeviceCredentialStore(deviceDirectory, deviceKeys) }
    private val sessions by lazy { HestiaInstallationSessionStore(folder.newFolder(), SessionKeys()) }
    private val loggedOut = CompletableDeferred<Unit>()
    private var scheduled = 0
    private var modern = false

    @Test
    fun changingServerLogsOutTheSavedBearerWithoutAWritableMarkerOrQueue() = runTest {
        val directory = folder.newFolder()
        val missingJournal = File(folder.newFolder(), "missing-journal")
        val storage = HestiaInstallationSessionStore(directory, SessionKeys(), missingJournal)
        val origin = checkNotNull(HestiaOrigin.parse("https://session.example.test"))
        val saved = HestiaSession(origin, Actor, Session.bearerToken)
        assertTrue(storage.save(saved))
        assertTrue(File(directory, "hestia-installation-revocations.v1").mkdir())
        val logouts = mutableListOf<String?>()
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> throw HestiaFailure(HestiaFailureKind.Network)
                "/api/logout" -> {
                    assertEquals(origin, request.origin)
                    logouts += request.bearerToken
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected route")
            }
        })
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = storage) { scope, exchange ->
            HestiaDevicePairingController(scope, devices, attempts, exchange, scheduleRevocations = {})
        }
        assertTrue(model.ui.first { !it.isBusy }.canRetryRestore)

        model.changeServer()
        assertEquals(HestiaConnectionPage.Address, model.ui.first { !it.isBusy }.page)
        assertEquals(listOf<String?>(saved.bearerToken), logouts)
        assertEquals(HestiaInstallationSessionRead.Missing, storage.read())
        assertFalse(missingJournal.exists())
    }

    @Test
    fun aLockedDeviceVaultHoldsTheFirstSignOutAttemptButNotAnExplicitRetry() = runTest {
        assertTrue(devices.save(presenceCredential()))
        val model = homeModel()
        deviceKeys.locked = true

        model.signOut()
        val pending = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), pending.page)
        assertEquals(R.string.hestia_sign_out_pending, pending.message)
        assertTrue(sessions.readForSignOut() is HestiaInstallationSessionRead.Found)

        // Like the session store, the explicit retry goes on past the device queue it still cannot write.
        model.retrySignOut()
        val signedOut = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SignIn(Origin), signedOut.page)
        assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())
        // The session bearer is queued before the page changes and sent in the background.
        loggedOut.await()
        // The worker looks again once the device storage can be read.
        assertTrue(scheduled > 0)
    }

    @Test
    fun aCorruptDeviceRecordIsDiscardedAndSignOutCompletesAtOnce() = runTest {
        assertTrue(devices.save(presenceCredential()))
        val record = installedRecord(deviceDirectory)
        record.writeBytes(record.readBytes().copyOf(10))
        val model = homeModel()

        model.signOut()
        val signedOut = model.ui.first { !it.isBusy }
        assertEquals(HestiaConnectionPage.SignIn(Origin), signedOut.page)
        assertFalse(record.exists())
        assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())
        assertEquals(0, scheduled)
    }

    @Test
    fun signOutRevokesTheTokenInMemoryWhenItsRecordBecameUnreadable() = runTest {
        assertTrue(devices.save(presenceCredential()))
        modern = true
        val model = homeModel()
        model.openDevicePairing()
        val pairing = checkNotNull(model.devicePairing)
        pairing.state.first { it.ui?.status == HestiaDevicePairingStatus.Paired && !it.isChecking }
        val record = installedRecord(deviceDirectory)
        record.writeBytes(ByteArray(10))

        model.signOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertFalse(record.exists())
        assertEquals(listOf("device-synthetic"), devices.readRevocations().credentials.map { it.token })
        assertEquals(1, scheduled)
    }

    @Test
    fun signOutStaysPendingUntilTheHomeIsSureToBeCleared() = runTest {
        val model = homeModel()
        var confirmed = false
        var clears = 0
        checkNotNull(model.devicePairing).onSignedOut = { clears++; confirmed }

        model.signOut()
        // An explicit retry does not go past it either.
        repeat(2) {
            val pending = model.ui.first { !it.isBusy }
            assertEquals(HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn), pending.page)
            assertEquals(R.string.hestia_sign_out_pending, pending.message)
            assertTrue(sessions.readForSignOut() is HestiaInstallationSessionRead.Found)
            assertFalse(loggedOut.isCompleted)
            if (it == 0) model.retrySignOut()
        }

        confirmed = true
        val before = clears
        model.retrySignOut()
        assertEquals(HestiaConnectionPage.SignIn(Origin), model.ui.first { !it.isBusy }.page)
        assertEquals(before + 1, clears)
        assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())
        loggedOut.await()
    }

    @Test
    fun onlyAReturnToTheAppLooksAfterOwedRevokesNotARotation() = runTest {
        val model = homeModel()
        assertTrue(devices.queueRevocation(presenceCredential()))
        model.onAppStopped(changingConfigurations = true)
        model.onAppForeground()
        // The rotation is over, so this stop and start is the person leaving and coming back.
        model.onAppStopped(changingConfigurations = false)
        model.onAppForeground()
        while (scheduled == 0) withContext(Dispatchers.IO) { delay(10) }
        repeat(5) { devices.readRevocations() }
        runCurrent()
        assertEquals(1, scheduled)
    }

    private suspend fun TestScope.homeModel(): HestiaConnectionViewModel {
        assertTrue(sessions.save(Session))
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(200, Identity)
                "/api/discovery" -> HestiaResponse(403)
                "/api/logout" -> {
                    loggedOut.complete(Unit)
                    HestiaResponse(200, """{"ok":true}""")
                }
                "/api/auth/features" -> if (modern) {
                    HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"]}""")
                } else {
                    HestiaResponse(404)
                }
                "/api/me/capabilities" -> HestiaResponse(
                    200,
                    """
                    {"user":"$Actor","installation_permissions":["$HestiaPresenceReportPermission"],
                      "own_budget":{"permissions":["budget.receipts.add"],"can_use_receipts":true,"can_view":false},
                      "delegated_receipts":null}
                    """.trimIndent(),
                )
                // A server without device exchange keeps the pairing probe out of the way.
                else -> HestiaResponse(404)
            }
        })
        val attempts = FileHestiaDevicePairingAttemptStore(folder.newFolder())
        val model = HestiaConnectionViewModel(api, backgroundScope, installationSessions = sessions) { scope, exchange ->
            HestiaDevicePairingController(scope, devices, attempts, exchange, scheduleRevocations = { scheduled++ })
        }
        model.ui.first { it.page is HestiaConnectionPage.Home && !it.isBusy }
        return model
    }

    private fun presenceCredential(): HestiaDeviceCredential {
        val reply = Json.parseToJsonElement(
            """
            {"scope":"receipts","token":"device-synthetic","token_id":"fixture-slot","actor":"$Actor","owner":"$Actor",
              "owner_key":"${"a".repeat(43)}","expires_at":"2035-01-02T03:04:05Z",
              "issued_permissions":["budget.receipts.add","$HestiaPresenceReportPermission"]}
            """.trimIndent(),
        ) as JsonObject
        return checkNotNull(HestiaDeviceCredential.fromExchange(Session, reply))
    }

    private class DeviceKeys : HestiaDeviceCredentialKeys {
        @Volatile var locked = false
        private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        override fun current(): SecretKey? = key.takeUnless { locked }
        override fun getOrCreate(): SecretKey = current() ?: throw KeyStoreException("Synthetic locked key")
    }

    private class SessionKeys : HestiaInstallationSessionKeys {
        private val key = SecretKeySpec(ByteArray(32), "AES")
        override fun current(): SecretKey = key
        override fun getOrCreate(): SecretKey = key
        override fun delete() = Unit
    }

    private companion object {
        const val Actor = "fixture-account"
        const val Identity = """{"user":"$Actor","role":"viewer"}"""
        val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val Session = HestiaSession(Origin, Actor, "fixture-installation-token")
    }
}
