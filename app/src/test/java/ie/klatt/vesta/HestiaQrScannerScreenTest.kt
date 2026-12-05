package ie.klatt.vesta

import android.Manifest
import android.content.pm.PackageManager
import androidx.annotation.StringRes
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaQrScannerScreenTest {
    @get:Rule val compose = createComposeRule()

    private var granted = false
    private var rationale = false
    private var hasCamera = true
    private var requests = 0
    private var settingsOpened = 0
    private var cancelled = 0
    private val payloads = mutableListOf<String>()
    private var deliver: (HestiaCameraAccess) -> Unit = {}

    @Test
    fun firstVisitRequestsTheCameraAndShowsTheDeniedStateWithSettings() {
        show()
        compose.runOnIdle {
            assertEquals(1, requests)
            deliver(cameraAccessAfterRequest(granted = false, shouldShowRationale = false))
        }
        node(R.string.hestia_qr_camera_denied).assertIsDisplayed()
        node(R.string.hestia_qr_open_settings).performClick()
        compose.runOnIdle { assertEquals(1, settingsOpened) }
        node(R.string.hestia_qr_scan_title).assertIsDisplayed()
        node(R.string.hestia_pairing_cancel).performClick()
        compose.runOnIdle {
            assertEquals(1, cancelled)
            assertEquals(1, requests)
        }
    }

    @Test
    fun rationaleExplainsTheCameraBeforeAskingAgain() {
        rationale = true
        show()
        node(R.string.hestia_qr_camera_rationale).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }

        node(R.string.hestia_qr_scan).performClick()
        compose.runOnIdle {
            assertEquals(1, requests)
            granted = true
            deliver(cameraAccessAfterRequest(granted = true, shouldShowRationale = false))
        }
        compose.onNodeWithText(Scanner).performClick()
        compose.runOnIdle { assertEquals(listOf("fixture-payload"), payloads) }
    }

    @Test
    fun aDecodeLandingAfterCancelIsIgnored() {
        granted = true
        var late: (HestiaQrScanResult) -> Unit = {}
        compose.setContent {
            MaterialTheme {
                HestiaQrScannerScreen(
                    onPayload = { payloads += it },
                    onCancel = { cancelled++ },
                    cameraPermission = { grantedPermission() },
                    scanner = { onResult ->
                        late = onResult
                        Text(Scanner)
                    },
                )
            }
        }
        compose.onNodeWithText(Scanner).assertIsDisplayed()

        // The parent has not removed the scanner yet, so the camera can still report a decode.
        node(R.string.hestia_pairing_cancel).performClick()
        compose.runOnIdle { late(HestiaQrScanResult.Payload("late-payload")) }

        compose.runOnIdle {
            assertEquals(1, cancelled)
            assertTrue(payloads.isEmpty())
        }
    }

    @Test
    fun onlyTheFirstDecodeIsDelivered() {
        granted = true
        show()
        compose.onNodeWithText(Scanner).performClick()
        compose.onNodeWithText(Scanner).performClick()
        compose.runOnIdle { assertEquals(listOf("fixture-payload"), payloads) }
    }

    @Test
    fun missingCameraShowsTheIosFallbackMessage() {
        hasCamera = false
        show()
        node(R.string.hestia_qr_unavailable).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
    }

    @Test
    fun aCameraFailureFallsBackToTheMatchingState() {
        granted = true
        show(failing = true)
        compose.onNodeWithText(Scanner).performClick()
        node(R.string.hestia_qr_unavailable).assertIsDisplayed()
    }

    @Test
    fun aRevokedPermissionDuringScanningShowsTheDeniedState() {
        granted = true
        show(failing = true, revoke = true)
        compose.onNodeWithText(Scanner).performClick()
        node(R.string.hestia_qr_camera_denied).assertIsDisplayed()
    }

    @Test
    fun accessAfterARequestFollowsTheSystemAnswer() {
        assertEquals(HestiaCameraAccess.Available, cameraAccessAfterRequest(granted = true, shouldShowRationale = true))
        assertEquals(HestiaCameraAccess.Rationale, cameraAccessAfterRequest(granted = false, shouldShowRationale = true))
        assertEquals(HestiaCameraAccess.Denied, cameraAccessAfterRequest(granted = false, shouldShowRationale = false))
    }

    @Test
    fun theSystemPermissionDrivesTheDefaultCameraAccess() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        shadowOf(application).grantPermissions(Manifest.permission.CAMERA)
        compose.setContent {
            MaterialTheme {
                HestiaQrScannerScreen(onPayload = {}, onCancel = {}, scanner = { Text(Scanner) })
            }
        }
        compose.onNodeWithText(Scanner).assertIsDisplayed()
    }

    @Test
    fun aDeviceWithoutACameraIsUnavailableByDefault() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, false)
        compose.setContent {
            MaterialTheme {
                HestiaQrScannerScreen(onPayload = {}, onCancel = {}, scanner = { Text(Scanner) })
            }
        }
        node(R.string.hestia_qr_unavailable).assertIsDisplayed()
    }

    private fun show(failing: Boolean = false, revoke: Boolean = false) {
        compose.setContent {
            MaterialTheme {
                HestiaQrScannerScreen(
                    onPayload = { payloads += it },
                    onCancel = { cancelled++ },
                    cameraPermission = { onResult ->
                        deliver = onResult
                        HestiaCameraPermission(
                            hasCamera = { hasCamera },
                            isGranted = { granted },
                            shouldShowRationale = { rationale },
                            request = { requests++ },
                            openSettings = { settingsOpened++ },
                        )
                    },
                    scanner = { onResult ->
                        Button(onClick = {
                            if (revoke) granted = false
                            onResult(if (failing) HestiaQrScanResult.Unavailable else HestiaQrScanResult.Payload("fixture-payload"))
                        }) { Text(Scanner) }
                    },
                )
            }
        }
    }

    private fun grantedPermission() = HestiaCameraPermission(
        hasCamera = { true },
        isGranted = { true },
        shouldShowRationale = { false },
        request = {},
        openSettings = {},
    )

    private fun node(@StringRes res: Int) = compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(res))

    private companion object {
        const val Scanner = "Fixture scanner"
    }
}
