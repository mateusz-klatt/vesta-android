package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaQrLoginScreenTest {
    @get:Rule val compose = createComposeRule()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = mutableListOf<HestiaRequest>()

    @After
    fun cancelRequests() = requestScope.cancel()

    @Test
    fun scanOnTheAddressPageAsksBeforeSigningInAndCancelSendsNothing() {
        showScreen(features = qrFeatures) { request ->
            when (request.path) {
                "/api/auth/qr-redeem" -> HestiaResponse(401, """{"error":{"code":"qr_code_invalid"}}""")
                else -> error("Unexpected request ${request.path}")
            }
        }

        node(R.string.hestia_qr_scan).performClick()
        compose.onNodeWithText(FakeScan).performClick()
        node(R.string.hestia_qr_confirm_title).assertIsDisplayed()
        node(R.string.hestia_qr_confirm_message, "⁦$Server⁩").assertIsDisplayed()
        node(R.string.hestia_pairing_cancel).performClick()
        node(R.string.hestia_qr_confirm_title).assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }

        node(R.string.hestia_qr_scan).performClick()
        compose.onNodeWithText(FakeScan).performClick()
        node(R.string.hestia_sign_in).performClick()

        node(R.string.hestia_qr_invalid_code).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("/api/auth/features", "/api/auth/qr-redeem"), requests.map { it.path })
        }
    }

    @Test
    fun scannerCancelReturnsWithoutAScan() {
        showScreen { error("Unexpected request ${it.path}") }

        node(R.string.hestia_qr_scan).performClick()
        node(R.string.hestia_pairing_cancel).performClick()

        node(R.string.hestia_qr_scan).assertIsDisplayed()
        node(R.string.hestia_qr_confirm_title).assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test
    fun aScanDeliveredAfterCancelIsNotSubmitted() {
        var late: (String) -> Unit = {}
        val api = HestiaApi(HestiaTransport { requests += it; error("Unexpected request ${it.path}") })
        val viewModel = HestiaConnectionViewModel(api, requestScope)
        compose.setContent {
            MaterialTheme {
                HestiaConnectionScreen(viewModel, onReceipts = {}, qrScanner = { onPayload, onCancel ->
                    late = onPayload
                    Button(onClick = onCancel) { Text(FakeScan) }
                })
            }
        }
        node(R.string.hestia_qr_scan).performClick()
        compose.onNodeWithText(FakeScan).performClick()
        // The camera's last decode arrives after Cancel.
        compose.runOnIdle { late("hestia-login:$Server#AAAAAAAAAAAAAAAAAAA") }

        node(R.string.hestia_qr_confirm_title).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(null, viewModel.ui.value.qrLogin.pendingOrigin)
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun invalidScanExplainsItselfUnderTheButton() {
        showScreen(scanned = "https://hestia.example/") { error("Unexpected request ${it.path}") }

        node(R.string.hestia_qr_scan).performClick()
        compose.onNodeWithText(FakeScan).performClick()

        node(R.string.hestia_qr_not_sign_in_code).assertIsDisplayed()
        node(R.string.hestia_qr_confirm_title).assertDoesNotExist()
    }

    @Test
    fun rateLimitShowsTheLocalizedDelay() {
        showScreen(features = qrFeatures) { HestiaResponse(429, retryAfter = "30") }

        node(R.string.hestia_qr_scan).performClick()
        compose.onNodeWithText(FakeScan).performClick()
        node(R.string.hestia_sign_in).performClick()

        node(R.string.hestia_qr_rate_limited_in, "30 seconds").assertIsDisplayed()
    }

    @Test
    fun signInPageShowsTheButtonOnlyWhenTheServerAdvertisesQrLogin() {
        showScreen(features = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities"],"qr_origin":null}""")) {
            HestiaResponse(401)
        }
        connect()
        field(R.string.hestia_username).assertIsDisplayed()
        node(R.string.hestia_qr_scan).assertDoesNotExist()
    }

    @Test
    fun signInPageScanForTheSameServerSkipsTheConfirmation() {
        val redeem = CompletableDeferred<HestiaResponse>()
        showScreen(features = qrFeatures) { request ->
            when (request.path) {
                "/api/whoami" -> HestiaResponse(401)
                "/api/auth/qr-redeem" -> redeem.await()
                else -> error("Unexpected request ${request.path}")
            }
        }
        connect()

        node(R.string.hestia_qr_scan).performClick()
        compose.onNodeWithText(FakeScan).performClick()

        node(R.string.hestia_qr_confirm_title).assertDoesNotExist()
        node(R.string.hestia_qr_scan).assertIsNotEnabled()
        compose.runOnIdle { redeem.complete(HestiaResponse(503)) }
        node(R.string.hestia_qr_origin_unavailable).assertIsDisplayed()
    }

    private val qrFeatures =
        HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","qr_login"],"qr_origin":"$Server"}""")

    private fun showScreen(
        features: HestiaResponse = HestiaResponse(404),
        scanned: String = "hestia-login:$Server#AAAAAAAAAAAAAAAAAAA",
        reply: suspend (HestiaRequest) -> HestiaResponse,
    ) {
        val api = HestiaApi(HestiaTransport {
            requests += it
            if (it.path == "/api/auth/features") features else reply(it)
        })
        val viewModel = HestiaConnectionViewModel(api, requestScope)
        compose.setContent {
            MaterialTheme {
                HestiaConnectionScreen(viewModel, onReceipts = {}, qrScanner = { onPayload, onCancel ->
                    HestiaQrScannerScreen(
                        onPayload = onPayload,
                        onCancel = onCancel,
                        cameraPermission = { grantedCamera() },
                        scanner = { onResult ->
                            Button(onClick = { onResult(HestiaQrScanResult.Payload(scanned)) }) { Text(FakeScan) }
                        },
                    )
                })
            }
        }
    }

    private fun connect() {
        field(R.string.hestia_server_address).performTextReplacement(Server)
        node(R.string.hestia_connect).performClick()
        compose.runOnIdle { requests.clear() }
    }

    private fun node(@StringRes res: Int, vararg args: Any) = compose.onNodeWithText(string(res, *args))

    private fun field(@StringRes res: Int) = hasText(string(res)).let { label ->
        compose.onNode(hasSetTextAction() and (label or hasAnyDescendant(label)))
    }

    private fun string(@StringRes res: Int, vararg args: Any) =
        RuntimeEnvironment.getApplication().getString(res, *args)

    private companion object {
        const val Server = "https://hestia.example"
        const val FakeScan = "Fake scan"

        fun grantedCamera() = HestiaCameraPermission(
            hasCamera = { true },
            isGranted = { true },
            shouldShowRationale = { false },
            request = { error("Already granted") },
            openSettings = {},
        )
    }
}
