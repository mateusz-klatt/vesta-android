package ie.klatt.vesta

import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pull to refresh and the highlight of a live change on Home. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HestiaHomeRefreshTest {
    @get:Rule val compose = createComposeRule()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val frames = Channel<Set<String>>(Channel.UNLIMITED)
    private var user: String? = null
    private var reads = 0
    private var reply: suspend () -> HestiaResponse = { discovery(1) }
    private lateinit var model: HestiaConnectionViewModel

    private val page = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
    private val indicator = compose.onNode(
        SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
    )

    @After
    fun stopRequests() = requestScope.cancel()

    @Test
    fun aPullRefreshesOnceAndTheIndicatorEndsWithTheRefresh() {
        show()
        val answer = hold()
        indicator.assertDoesNotExist()

        pull()
        indicator.assertIsDisplayed()
        compose.onNodeWithText("Refresh").assertIsNotEnabled()
        pull()
        compose.runOnIdle {
            assertEquals(2, reads)
            answer.complete(discovery(2))
        }

        compose.onNodeWithText("Devices: 2").assertIsDisplayed()
        compose.onNodeWithText("Refresh").assertIsEnabled()
        indicator.assertDoesNotExist()
        pull()
        compose.runOnIdle { assertEquals(3, reads) }
    }

    @Test
    fun theIndicatorEndsWhenTheRefreshFailsOrIsCancelled() {
        show()
        val ends = listOf<(CompletableDeferred<HestiaResponse>) -> Unit>(
            { it.complete(HestiaResponse(503)) },
            { it.cancel() },
        )
        for ((index, end) in ends.withIndex()) {
            val answer = hold()
            pull()
            indicator.assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(index + 2, reads)
                end(answer)
            }
            indicator.assertDoesNotExist()
            compose.onNodeWithText("Devices: 1").assertIsDisplayed()
            compose.runOnIdle { assertEquals(index == 0, model.ui.value.message != null) }
        }
    }

    @Test
    fun leavingHomeDuringAPullLeavesNoIndicatorBehind() {
        show()
        val answer = hold()
        pull()
        indicator.assertIsDisplayed()

        compose.runOnIdle { model.changeServer() }
        indicator.assertDoesNotExist()
        compose.runOnIdle {
            answer.complete(discovery(2))
            reply = { discovery(3) }
            model.connect()
        }
        compose.onNodeWithText("Devices: 3").assertIsDisplayed()
        indicator.assertDoesNotExist()
    }

    @Test
    fun theButtonShowsNoIndicatorAndAPullMeanwhileAddsNoSecondRefresh() {
        show()
        // Answered at once, so no later request may look like this pull.
        pull()
        indicator.assertDoesNotExist()
        val answer = hold()
        compose.onNodeWithText("Refresh").performClick()
        compose.onNodeWithText("Refresh").assertIsNotEnabled()
        indicator.assertDoesNotExist()

        pull()
        compose.runOnIdle {
            assertEquals(3, reads)
            answer.complete(discovery(2))
        }
        compose.onNodeWithText("Devices: 2").assertIsDisplayed()
        indicator.assertDoesNotExist()
    }

    @Test
    fun aCollapsedTitleOpensBeforeThePullStarts() {
        show()
        val card = compose.onNodeWithText("Home overview")
        val top = card.fetchSemanticsNode().boundsInRoot.top

        page.performTouchInput {
            down(center)
            moveBy(Offset(0f, -300f))
        }
        compose.waitForIdle()
        page.performTouchInput { moveBy(Offset(0f, 150f)) }
        assertEquals(top, card.fetchSemanticsNode().boundsInRoot.top, 0.5f)
        page.performTouchInput { up() }
        compose.runOnIdle { assertEquals(1, reads) }

        pull()
        compose.runOnIdle { assertEquals(2, reads) }
    }

    @Test
    fun aHomeWithoutRoomsCanBePulledBelowItsText() {
        user = "viewer"
        reply = { HestiaResponse(403) }
        show()
        compose.onNodeWithText("You don’t have access to rooms.").assertIsDisplayed()

        reply = { discovery(1) }
        compose.onRoot().performTouchInput { swipe(Offset(centerX, height * 0.6f), Offset(centerX, height * 0.95f)) }
        compose.onNodeWithText("Devices: 1").assertIsDisplayed()
    }

    @Test
    fun aRowLightsUpForAMomentWhenItsDeviceChangesLive() {
        show()
        compose.onNodeWithText("Lamp 9").performScrollTo()
        val plain = background("Lamp 8")
        assertEquals(plain, background("Lamp 9"))

        compose.runOnIdle { frames.trySend(setOf("8")) }
        assertNotEquals(plain, background("Lamp 8"))
        assertEquals(plain, background("Lamp 9"))

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(HestiaChangedDevices.MarkMillis))
        assertEquals(plain, background("Lamp 8"))
    }

    private fun show() {
        val api = HestiaApi(HestiaTransport { request ->
            when (request.path) {
                "/api/auth/features" -> HestiaResponse(404)
                "/api/whoami" -> when {
                    user == null -> HestiaResponse(200, """{"user":null,"role":null}""")
                    request.bearerToken == null -> HestiaResponse(401)
                    else -> HestiaResponse(200, """{"user":"$user","role":"viewer"}""")
                }
                "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$user","token":"fake-session-token"}""")
                "/api/discovery" -> {
                    reads++
                    reply()
                }
                else -> error("Unexpected route ${request.path}")
            }
        }, HestiaEventSource { _, _ -> frames.receiveAsFlow() })
        model = HestiaConnectionViewModel(api, requestScope)
        compose.setContent { MaterialTheme { HestiaConnectionScreen(model, onReceipts = {}) } }
        compose.runOnIdle {
            model.editAddress("https://hestia.example")
            model.connect()
        }
        compose.runOnIdle { user?.let { model.signIn(it, "fake-password") } }
        compose.runOnIdle {
            assertTrue(model.ui.value.page is HestiaConnectionPage.Home)
            assertEquals(1, reads)
        }
    }

    /** Lets the next refresh wait for the answer that the test gives. */
    private fun hold() = CompletableDeferred<HestiaResponse>().also { answer -> reply = { answer.await() } }

    private fun pull() {
        page.performTouchInput { swipeDown() }
    }

    /** The colour at the left edge of a device's row, where nothing but its background is drawn. */
    private fun background(name: String): Color {
        val row = compose.onNodeWithText(name).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        return compose.onRoot().captureToImage().toPixelMap()[(row.left - 4).toInt(), row.center.y.toInt()]
    }

    private fun discovery(total: Int): HestiaResponse {
        val lamps = List(12) { """"$it":{"type":"light","name":"Lamp $it","switch":false,"endpoints":null}""" }
        return HestiaResponse(
            200, """{"summary":{"total":$total,"confirmed":1,"unknown":0},"devices":{${lamps.joinToString()}}}""",
        )
    }
}
