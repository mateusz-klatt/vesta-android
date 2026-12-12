package ie.klatt.vesta

import java.security.KeyStoreException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Starts with no Activity after a process died in a sign-out, with the vault locked as on a locked phone. */
@OptIn(ExperimentalCoroutinesApi::class)
class HestiaSignOutRecoveryTest {
    @get:Rule val folder = TemporaryFolder()

    private val keys = Keys()
    private val deviceDirectory by lazy { folder.newFolder() }
    private val devices by lazy { HestiaDeviceCredentialStore(deviceDirectory, keys) }
    private val sessions by lazy { HestiaInstallationSessionStore(folder.newFolder(), keys) }
    private val enrollment = MemoryAlarmEnrollmentStore()
    private val pushStore = MemoryAlarmPushPreferences("0b7c2f7e-1d2a-4b4e-9c55-3a1f0e2d4c6b")
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())
    private var fenceClears = 0
    private val revoked = mutableListOf<HestiaRequest>()
    private val away by lazy {
        AlarmPresenceCoordinator(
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
            scope = scope,
        )
    }
    private val alerts by lazy {
        AlarmPushCoordinator(
            pushStore,
            object : AlarmPushMessaging {
                override val available = true
                override suspend fun token(): String = "fixture-fcm-token"
                override suspend fun deleteToken() = Unit
            },
            HestiaAlarmPushApi(HestiaTransport { error("No session to send with") }),
            scope,
        ) { true }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        HestiaSignIns.account = null
    }

    @After
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
        HestiaSignIns.account = null
    }

    private suspend fun recover() = recoverHestiaSignOut(sessions, devices, { away }, { alerts })

    private suspend fun drain() = drainHestiaDeviceRevocations(
        devices,
        HestiaDeviceExchangeApi(HestiaTransport { request ->
            revoked += request
            HestiaResponse(200, """{"ok":true}""")
        }),
    )

    @Test
    fun aLockedStartRevokesTheTokenOnceTheSameProcessUnlocks() = runTest {
        assertTrue(devices.save(credential(Origin, "device-synthetic")))
        turnOnAt(Origin)
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.SignIn))
        keys.locked = true

        assertTrue(recover())
        // The rest does not wait for the vault, and the worker comes back for the token.
        assertEquals(AlarmEnrollment(), enrollment.read())
        assertFalse(pushStore.enabled)
        assertFalse(drain())

        keys.locked = false
        assertTrue(recover())
        assertTrue(drain())
        assertEquals(listOf("device-synthetic"), revoked.map { it.bearerToken })
        assertEquals(HestiaDeviceCredentialRead.Missing, devices.readInstalled())
        assertNull(devices.owedSignOut())
    }

    @Test
    fun alertsEndHeadlessAndTheirRegistrationStaysOwed() = runTest {
        turnOnAt(Origin)
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.SignIn))
        assertTrue(recover())
        assertFalse(pushStore.enabled)
        assertEquals(alarmAccountKey(Origin, Actor), pushStore.unregisterOwed)
    }

    @Test
    fun theHomeOfATokenRevokedHeadlessIsStillKnownToBeItsServers() = runTest {
        assertTrue(devices.save(credential(Origin, "device-synthetic")))
        turnOnAt(Origin)
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = Other))
        keys.locked = true
        assertTrue(recover())
        // Nobody can tell yet whose home it is.
        assertTrue(enrollment.read().reporting)

        keys.locked = false
        // The worker drains the token before anyone clears the home.
        assertTrue(drain())
        assertTrue(recover())
        assertEquals(AlarmEnrollment(), enrollment.read())
        assertNull(devices.owedSignOut())
    }

    @Test
    fun whatTheReachedServerOwnsSurvivesTheRecovery() = runTest {
        assertTrue(devices.save(credential(Other, "device-synthetic")))
        turnOnAt(Other)
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = Other))
        keys.locked = true
        assertTrue(recover())
        keys.locked = false
        assertTrue(recover())
        assertTrue(drain())
        assertTrue(enrollment.read().reporting)
        assertEquals(0, fenceClears)
        assertTrue(pushStore.enabled)
        assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
        assertTrue(revoked.isEmpty())
    }

    @Test
    fun aLoginMadeAfterTheSignOutWasRecordedKeepsEverythingItTurnsOn() = runTest {
        for (keep in listOf(null, Other)) {
            assertTrue(devices.save(credential(Origin, "device-left")))
            assertTrue(devices.recordSignOut(keep, setOf(alarmAccountKey(Origin, Actor))))
            // The same account signs in again, pairs afresh and turns reporting and alerts on.
            assertTrue(devices.endLocalSignOut())
            turnOnAt(Origin)
            assertTrue(devices.save(credential(Origin, "device-fresh")))

            assertTrue(recover())
            assertTrue(enrollment.read().reporting)
            assertTrue(pushStore.enabled)
            val installed = devices.readInstalled() as HestiaDeviceCredentialRead.Found
            assertEquals("device-fresh", installed.credential.token)
            assertNull(devices.owedSignOut())
        }
    }

    @Test
    fun aTokenOwedWhileLockedIsNeverUsedAgainAndAFreshOneIsNotRevokedForIt() = runTest {
        assertTrue(devices.save(credential(Origin, "device-left")))
        keys.locked = true
        assertTrue(devices.recordSignOut(null, emptySet()))
        keys.locked = false
        // The next login finds an empty slot.
        assertEquals(HestiaDeviceCredentialRead.Missing, devices.read(Origin, Actor))
        assertEquals(HestiaDeviceCredentialSave.Saved, devices.saveIfEmpty(credential(Origin, "device-fresh")))
        assertTrue(drain())
        assertEquals(listOf("device-left"), revoked.map { it.bearerToken })
        assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
    }

    @Test
    fun aLaterFullSignOutWidensWhatAnEarlierConnectStillOwes() = runTest {
        assertTrue(devices.save(credential(Other, "device-synthetic")))
        keys.locked = true
        assertTrue(devices.recordSignOut(Other, emptySet()))
        assertTrue(devices.recordSignOut(null, emptySet()))
        keys.locked = false
        assertEquals(listOf("device-synthetic"), devices.readRevocations().credentials.map { it.token })
    }

    /** The recovery began during the sign-in, and is on its way to the main thread when the sign-in completes. */
    @Test
    fun aRecoveryThatASignInOvertakesClearsNothingOfTheNewLogin() {
        val main = StandardTestDispatcher(TestCoroutineScheduler())
        Dispatchers.setMain(main)
        runBlocking {
            turnOnAt(Origin)
            assertTrue(sessions.beginSignOut(HestiaSignOutDestination.SignIn))
            val recovery = async(Dispatchers.IO) { recover() }
            withTimeout(10_000) { while (devices.owedSignOut()?.local != true) delay(5) }

            // What a sign-in does once verified, and what its person then turns on.
            assertTrue(sessions.finishSignOut(null))
            assertTrue(devices.endLocalSignOut())
            turnOnAt(Origin)
            assertTrue(devices.save(credential(Origin, "device-fresh")))
            withTimeout(10_000) {
                while (!recovery.isCompleted) {
                    main.scheduler.runCurrent()
                    delay(5)
                }
            }
            assertTrue(recovery.await())
            assertTrue(enrollment.read().reporting)
            assertTrue(pushStore.enabled)
            assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
            assertNull(devices.owedSignOut())
        }
    }

    /** The intent cannot be read before a sign-in settles it and then acted on after. */
    @Test
    fun aSignInCannotSettleTheIntentWhileItIsBeingRecorded() = runBlocking {
        assertTrue(devices.save(credential(Other, "device-fresh")))
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = Origin))
        val signIns = CoroutineScope(Dispatchers.IO)
        var signIn: Deferred<Boolean>? = null
        assertTrue(sessions.recordPendingSignOut { keep, _ ->
            assertEquals(Origin, keep)
            signIn = signIns.async { sessions.save(HestiaSession(Other, Actor, "fixture-session")) }
            Thread.sleep(200)
            assertFalse(checkNotNull(signIn).isCompleted)
            true
        })
        assertTrue(checkNotNull(signIn).await())
        assertTrue(sessions.recordPendingSignOut { _, _ -> error("Nothing is pending") })
        assertTrue(recover())
        assertNull(devices.owedSignOut())
        assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
    }

    /** What was added to a record after it was read is not settled with it. */
    @Test
    fun onlyTheRecordThatWasAppliedIsSettled() = runTest {
        turnOnAt(Origin)
        assertTrue(devices.recordSignOut(Other, emptySet()))
        val read = checkNotNull(devices.owedSignOut())
        assertTrue(devices.recordSignOut(Other, setOf(alarmAccountKey(Origin, Actor))))
        assertFalse(devices.settleLocalSignOut(read))
        assertEquals(true, devices.owedSignOut()?.local)
        assertTrue(devices.endOwedSignOut(away, alerts))
        assertEquals(AlarmEnrollment(), enrollment.read())
        assertNull(devices.owedSignOut())
    }

    /** The record was read before the sign-in settled it, and the login is applied before the recovery goes on. */
    @Test
    fun aRecoveryThatReadTheRecordBeforeTheSignInClearsNothing() = runBlocking {
        val queue = LinkedBlockingQueue<Runnable>()
        val main = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue.add(block)
            }
        }
        fun next() = checkNotNull(queue.poll(20, TimeUnit.SECONDS))
        turnOnAt(Origin)
        assertTrue(devices.recordSignOut(null, emptySet()))
        val recovery = CoroutineScope(main).async { devices.endOwedSignOut(away, alerts) }
        next().run()
        // It has read the record by the time it is back for the main thread.
        val resumed = next()
        assertTrue(devices.endLocalSignOut())
        HestiaSignIns.account = alarmAccountKey(Origin, Actor)
        resumed.run()
        while (!recovery.isCompleted) next().run()

        assertFalse(recovery.await())
        assertTrue(enrollment.read().reporting)
        assertTrue(pushStore.enabled)
        assertNull(devices.owedSignOut())
    }

    @Test
    fun aSupersededSignInGivesBackWhatTheSignOutStillOwes() = runTest {
        val account = alarmAccountKey(Origin, Actor)
        assertTrue(devices.save(credential(Origin, "device-left")))
        keys.locked = true
        assertTrue(devices.recordSignOut(Other, setOf(account)))
        val earlier = checkNotNull(devices.owedSignOut())
        assertTrue(devices.endLocalSignOut())
        keys.locked = false
        // The token is queued for its revoke meanwhile, and is not owed again.
        assertEquals(1, devices.readRevocations().credentials.size)
        assertTrue(devices.reopenLocalSignOut(earlier))
        assertEquals(earlier.copy(device = null, deviceKeep = null), devices.owedSignOut())
    }

    /** A later record owes the token whichever server is kept, and giving back the rest does not spare it again. */
    @Test
    fun givingBackWhatIsOwedKeepsTheTokenWithItsOwnServer() = runTest {
        assertTrue(devices.save(credential(Other, "device-synthetic")))
        keys.locked = true
        assertTrue(devices.recordSignOut(Other, emptySet()))
        val earlier = checkNotNull(devices.owedSignOut())
        assertTrue(devices.recordSignOut(null, emptySet()))
        assertTrue(devices.reopenLocalSignOut(earlier))
        keys.locked = false
        assertEquals(listOf("device-synthetic"), devices.readRevocations().credentials.map { it.token })
    }

    /** Killed after the login was saved, before the older record was settled: the saved login decides. */
    @Test
    fun whatTheSavedLoginTurnedOnOutlivesAnOlderRecord() = runTest {
        for (keep in listOf(null, Other)) {
            assertTrue(sessions.save(HestiaSession(Origin, Actor, "fixture-session")))
            assertTrue(devices.recordSignOut(keep, setOf(alarmAccountKey(Origin, "fixture-left"))))
            turnOnAt(Origin)
            assertFalse(signOutEndsAlerts(sessions, devices, pushStore))
            keys.locked = true
            // Nobody can tell, so the alert is shown and the rest waits.
            assertFalse(signOutEndsAlerts(sessions, devices, pushStore))
            assertFalse(recover())
            keys.locked = false
            assertTrue(recover())
            assertTrue(enrollment.read().reporting)
            assertTrue(pushStore.enabled)
            assertNull(devices.owedSignOut())
        }
    }

    @Test
    fun whatAnotherAccountLeftStillEndsBesideASavedLogin() = runTest {
        assertTrue(sessions.save(HestiaSession(Other, Actor, "fixture-session")))
        assertTrue(devices.recordSignOut(null, emptySet()))
        turnOnAt(Origin)
        assertTrue(signOutEndsAlerts(sessions, devices, pushStore))
        assertTrue(recover())
        assertEquals(AlarmEnrollment(), enrollment.read())
        assertFalse(pushStore.enabled)
    }

    @Test
    fun anUnfinishedSignOutEndsOnlyTheAlertsOfWhoLeft() = runTest {
        fun ends() = signOutEndsAlerts(sessions, devices, pushStore)
        turnOnAt(Origin)
        assertFalse(ends())
        // Stored, with nothing recorded yet.
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = Origin))
        assertFalse(ends())
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = Other))
        assertTrue(ends())
        // Only its login is left to settle, so the alerts are a later login's.
        assertTrue(sessions.leaveOnlyLogin())
        assertFalse(ends())

        assertTrue(devices.recordSignOut(Origin, emptySet()))
        assertFalse(ends())
        assertTrue(devices.recordSignOut(null, emptySet()))
        assertTrue(ends())
        assertTrue(devices.endLocalSignOut())
        assertFalse(ends())
    }

    /** A login that could not be saved is not mistaken for one that the Connect before it left. */
    @Test
    fun nothingOfAnUnsavedLoginIsRecordedForTheConnectBeforeIt() = runTest {
        assertTrue(sessions.beginSignOut(HestiaSignOutDestination.Address, keep = Other))
        assertTrue(sessions.leaveOnlyLogin())
        assertTrue(devices.save(credential(Origin, "device-fresh")))
        turnOnAt(Origin)
        assertTrue(recover())
        assertNull(devices.owedSignOut())
        assertTrue(enrollment.read().reporting)
        assertTrue(pushStore.enabled)
        assertTrue(devices.readInstalled() is HestiaDeviceCredentialRead.Found)
    }

    @Test
    fun theWorkerGivesUpOnARecoveryThatHangsOrFails() = runTest {
        val hangs = object : HestiaSignOutHost {
            override suspend fun recoverSignOut(): Boolean = awaitCancellation()
        }
        assertFalse(hangs.recoverSignOutInTime())
        val fails = object : HestiaSignOutHost {
            override suspend fun recoverSignOut(): Boolean = error("Synthetic locked storage")
        }
        assertFalse(fails.recoverSignOutInTime())
    }

    private fun turnOnAt(origin: HestiaOrigin) {
        enrollment.update {
            AlarmEnrollment(
                reporting = true, home = AlarmHome.of(10.0, 20.0), homeId = "synthetic-home",
                account = alarmAccountKey(origin, Actor),
            )
        }
        pushStore.enabled = true
        pushStore.account = alarmAccountKey(origin, Actor)
        pushStore.origin = origin.address
    }

    private fun credential(origin: HestiaOrigin, token: String): HestiaDeviceCredential {
        val reply = Json.parseToJsonElement(
            """
            {"scope":"receipts","token":"$token","token_id":"fixture-slot","actor":"$Actor","owner":"$Actor",
              "owner_key":"${"a".repeat(43)}","expires_at":"2035-01-02T03:04:05Z",
              "issued_permissions":["budget.receipts.add","$HestiaPresenceReportPermission"]}
            """.trimIndent(),
        ) as JsonObject
        return checkNotNull(HestiaDeviceCredential.fromExchange(HestiaSession(origin, Actor, "fixture-session"), reply))
    }

    private class Keys : HestiaDeviceCredentialKeys, HestiaInstallationSessionKeys {
        @Volatile var locked = false
        private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        override fun current(): SecretKey = if (locked) throw KeyStoreException("Synthetic locked key") else key
        override fun getOrCreate(): SecretKey = current()
        override fun delete() = Unit
    }

    private companion object {
        const val Actor = "fixture-account"
        val Origin = requireNotNull(HestiaOrigin.parse("https://hestia.example"))
        val Other = requireNotNull(HestiaOrigin.parse("https://other.example.test"))
    }
}
