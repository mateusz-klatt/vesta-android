package ie.klatt.vesta

import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AlarmPresenceEdgesTest {
    @get:Rule val folder = TemporaryFolder()

    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
    private val credential = AlarmReporterCredential(origin, "hdt1.synthetic-device-token")
    private val home = checkNotNull(AlarmHome.of(10.0, 20.0))

    @Test
    fun theHomeCipherRoundTripsAndRejectsTamperedOrForeignRecords() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = KeystoreAlarmHomeCipher { key }
        val plain = "synthetic".encodeToByteArray()
        val sealed = cipher.encrypt(plain)
        assertArrayEquals(plain, cipher.decrypt(sealed))
        assertNull(cipher.decrypt(byteArrayOf(1)))
        assertNull(cipher.decrypt(byteArrayOf(40, 1, 2)))
        assertNull(cipher.decrypt(sealed.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }))
        val other = KeystoreAlarmHomeCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
        assertNull(other.decrypt(sealed))
    }

    @Test
    fun aVaultThatCannotEncryptOrWriteKeepsNoPlaintextAndReadsEmpty() {
        val directory = folder.newFolder()
        val failing = AlarmHomeVault(
            File(directory, "home"),
            File(directory, "home.tmp"),
            object : AlarmHomeCipher {
                override fun encrypt(plain: ByteArray): ByteArray = error("keystore unavailable")
                override fun decrypt(sealed: ByteArray): ByteArray? = null
            },
        )
        assertFalse(failing.update { AlarmEnrollment(reporting = true, home = home) })
        assertEquals(AlarmEnrollment(), failing.read())
        assertTrue(directory.listFiles().orEmpty().isEmpty())

        val blocked = File(directory, "blocked").apply { mkdirs() }
        val unwritable = AlarmHomeVault(
            File(blocked, "home"),
            blocked,
            KeystoreAlarmHomeCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() },
        )
        assertFalse(unwritable.update { AlarmEnrollment(reporting = true) })
        assertEquals(AlarmEnrollment(), unwritable.read())
    }

    @Test
    fun theVaultDecryptsOnceAndAClearDeletesTheRecordEvenWithoutAKeystore() {
        val directory = folder.newFolder()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var decrypts = 0
        var encryptFails = false
        val real = KeystoreAlarmHomeCipher { key }
        val counting = object : AlarmHomeCipher {
            override fun encrypt(plain: ByteArray): ByteArray =
                if (encryptFails) error("keystore unavailable") else real.encrypt(plain)
            override fun decrypt(sealed: ByteArray): ByteArray? = real.decrypt(sealed).also { decrypts++ }
        }
        val file = File(directory, "home")
        AlarmHomeVault(file, File(directory, "home.tmp"), counting)
            .update { AlarmEnrollment(reporting = true, home = home) }
        val vault = AlarmHomeVault(file, File(directory, "home.tmp"), counting)
        repeat(3) { assertEquals(home, vault.read().home) }
        assertEquals(1, decrypts)
        vault.update { it.copy(lastPlace = AlarmPlace.Away) }
        assertEquals(AlarmPlace.Away, vault.read().lastPlace)
        assertEquals(1, decrypts)

        encryptFails = true
        vault.update { AlarmEnrollment() }
        assertFalse(file.exists())
        assertEquals(AlarmEnrollment(), vault.read())
        assertEquals(AlarmEnrollment(), AlarmHomeVault(file, File(directory, "home.tmp"), counting).read())
    }

    @Test
    fun malformedEnrollmentRecordsDecodeAsNothing() {
        assertNull(decodeAlarmEnrollment("not-json"))
        assertNull(decodeAlarmEnrollment("[]"))
        assertNull(decodeAlarmEnrollment("""{"reporting":"yes"}"""))
        assertNull(decodeAlarmEnrollment("""{"reporting":true,"latitude":1}"""))
        assertNull(decodeAlarmEnrollment("""{"reporting":true,"latitude":"1","longitude":2}"""))
        assertEquals(AlarmEnrollment(reporting = true), decodeAlarmEnrollment("""{"reporting":true,"last":7}"""))
        assertNull(AlarmHome.of(Double.NaN, 0.0))
        assertNull(AlarmHome.of(91.0, 0.0))
        assertNull(AlarmHome.of(0.0, 181.0))
        assertEquals(home.hashCode(), checkNotNull(AlarmHome.of(10.0, 20.0)).hashCode())
        assertFalse(home.equals("AlarmHome"))
    }

    @Test
    fun presenceRepliesThatAreNotHestiasAndFailuresRetry() = runTest {
        assertNull(decodeAlarmPresence("x".repeat(40_000)))
        assertNull(decodeAlarmPresence("[]"))
        assertNull(decodeAlarmPresence("""{"ok":false,"state":"home"}"""))
        assertNull(decodeAlarmPresence("""{"ok":true,"state":"home","device_id":"d","reported_at":"1","effective_armed":true}"""))
        assertNull(decodeAlarmPresence("""{"ok":true,"state":"home","device_id":"d","reported_at":1,"effective_armed":"true"}"""))
        assertNull(decodeAlarmPresence("""{"ok":true,"state":"home","device_id":"d","reported_at":1e999,"effective_armed":true}"""))

        val outcomes = mapOf(
            200 to AlarmReportResult.Retry,
            400 to AlarmReportResult.Retry,
            // Without hestia's error code they come from a proxy in front of it.
            401 to AlarmReportResult.Retry,
            403 to AlarmReportResult.Retry,
            404 to AlarmReportResult.Retry,
            405 to AlarmReportResult.Retry,
            410 to AlarmReportResult.Retry,
            501 to AlarmReportResult.Retry,
            429 to AlarmReportResult.Retry,
        )
        outcomes.forEach { (status, expected) ->
            val api = HestiaAlarmPresenceApi(HestiaTransport { HestiaResponse(status, """{"ok":true}""") })
            assertEquals(expected, api.report(credential, AlarmPlace.Away) { true })
        }
        // Only hestia's own codes identify a problem with the token.
        val refusals = listOf(
            Triple(401, "device_token_revoked", AlarmReportResult.Refused),
            Triple(401, "device_token_invalid", AlarmReportResult.Unrecognized),
            Triple(401, "budget_forbidden", AlarmReportResult.Retry),
            Triple(401, "device_token_expired", AlarmReportResult.DeviceExpired),
            Triple(403, "budget_forbidden", AlarmReportResult.Refused),
            Triple(403, "auth_forbidden", AlarmReportResult.Refused),
            Triple(403, "alarm_device_forbidden", AlarmReportResult.Refused),
            Triple(403, "alarm_presence_replaced", AlarmReportResult.Replaced),
            Triple(403, "proxy_denied", AlarmReportResult.Retry),
            Triple(400, "alarm_presence_invalid", AlarmReportResult.Rejected),
            Triple(400, "incomplete body", AlarmReportResult.Retry),
        )
        refusals.forEach { (status, code, expected) ->
            val api = HestiaAlarmPresenceApi(HestiaTransport { HestiaResponse(status, """{"ok":false,"error":"$code"}""") })
            assertEquals(expected, api.report(credential, AlarmPlace.Away) { true })
        }
        val down = HestiaAlarmPresenceApi(HestiaTransport { throw HestiaFailure(HestiaFailureKind.Network) })
        assertEquals(AlarmReportResult.Retry, down.report(credential, AlarmPlace.Away) { true })
        val broken = HestiaAlarmPresenceApi(HestiaTransport { error("synthetic transport fault") })
        assertEquals(AlarmReportResult.Retry, broken.report(credential, AlarmPlace.Away) { true })
        val degraded = HestiaAlarmPresenceApi(HestiaTransport {
            HestiaResponse(200, """{"ok":true,"state":"travelling"}""")
        })
        assertEquals(AlarmReportResult.Degraded, degraded.report(credential, AlarmPlace.Home) { true })
    }

    @Test
    fun theTransportTellsARejectedReportFromAProxysBadRequest() = runBlocking {
        fun answering(body: String, type: String) = HestiaAlarmPresenceApi(HttpsHestiaTransport(
            HttpsHestiaTransport.defaultClient.newBuilder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(400)
                    .message("Synthetic response")
                    .body(body.toResponseBody(type.toMediaType()))
                    .build()
            }.build(),
        ))
        val json = "application/json; charset=utf-8"
        val replies = listOf(
            Triple("""{"ok":false,"error":"alarm_invalid_request"}""", json, AlarmReportResult.Rejected),
            // hestia's codes for a request that arrived broken.
            Triple("""{"ok":false,"error":"invalid JSON"}""", json, AlarmReportResult.Retry),
            Triple("""{"ok":false,"error":"budget_auth_ambiguous"}""", json, AlarmReportResult.Retry),
            Triple("<html>Bad Request</html>", "text/html", AlarmReportResult.Retry),
            Triple("", json, AlarmReportResult.Retry),
        )
        replies.forEach { (body, type, expected) ->
            assertEquals(body, expected, answering(body, type).report(credential, AlarmPlace.Away) { true })
        }
    }

    @Test
    fun permissionPhasesFollowEachAnswerAndRevocationStopsMonitoring() = runTest {
        val store = MemoryAlarmEnrollmentStore()
        var cleared = 0
        val coordinator = AlarmPresenceCoordinator(
            store = store,
            geofence = object : AlarmGeofenceMonitor {
                override fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit) = true
                override fun clear() { cleared++ }
            },
            scheduler = object : AlarmRefreshScheduler {
                override fun ensure() = Unit
                override fun cancel() = Unit
                override fun deliverSoon() = Unit
            },
            locator = AlarmLocator { error("no fix") },
            reporter = AlarmPresenceReporter { _, _, _ -> AlarmReportResult.Recorded },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            locationGranted = { true },
        )
        coordinator.onAccess(true, credential, paired = true)
        coordinator.onToggle(true, fineGranted = true, backgroundGranted = false)
        assertEquals(AlarmPermissionPhase.BackgroundRationale, coordinator.ui.value.phase)
        coordinator.onRationaleContinue()
        assertEquals(AlarmPermissionPhase.RequestBackground, coordinator.ui.value.phase)
        coordinator.onPermissionLaunchStarted()
        assertEquals(AlarmPermissionPhase.AwaitingBackground, coordinator.ui.value.phase)
        coordinator.onRationaleContinue()
        coordinator.onPermissionLaunchStarted()
        coordinator.onRationaleDismiss()
        assertEquals(AlarmPermissionPhase.AwaitingBackground, coordinator.ui.value.phase)
        coordinator.onBackgroundResult(false)
        assertEquals(AlarmPermissionPhase.Denied, coordinator.ui.value.phase)

        coordinator.onToggle(true, fineGranted = false, backgroundGranted = false)
        coordinator.onFineResult(granted = false, backgroundGranted = false)
        assertEquals(AlarmPermissionPhase.Denied, coordinator.ui.value.phase)
        coordinator.onFineResult(granted = true, backgroundGranted = true)
        assertEquals(AlarmPermissionPhase.Ready, coordinator.ui.value.phase)

        coordinator.setHomeHere()
        advanceUntilIdle()
        assertTrue(coordinator.ui.value.homeFailed)
        assertNull(store.read().home)

        store.update { it.copy(home = home, homeId = "synthetic-home") }
        coordinator.onBackgroundResult(true)
        coordinator.refreshPermissions(fineGranted = true, backgroundGranted = false)
        assertEquals(AlarmPermissionPhase.Denied, coordinator.ui.value.phase)
        assertEquals(1, cleared)
        coordinator.refreshPermissions(fineGranted = true, backgroundGranted = false)
        coordinator.refreshPermissions(fineGranted = true, backgroundGranted = true)
        assertEquals(AlarmPermissionPhase.Ready, coordinator.ui.value.phase)
        assertTrue(coordinator.ui.value.homeSaved)
    }
}
