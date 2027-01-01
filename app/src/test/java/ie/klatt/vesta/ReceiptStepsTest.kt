package ie.klatt.vesta

import android.app.Application
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Adds a receipt through the app's own host: the steps of Vesta for iOS, going back, a rotation and Hestia's answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS-w480dp-h1000dp", application = ReceiptEditorTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptStepsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val files = TemporaryFolder()

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val origin = checkNotNull(HestiaOrigin.parse("https://house.example.test"))
    private val photos = (1..2).map { Uri.parse("content://fixture.example.test/photo-$it") }
    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val requests = mutableListOf<HestiaRequest>()
    private val restoration = StateRestorationTester(compose)

    private var check: suspend () -> HestiaResponse? = { null }
    private var read: suspend () -> HestiaResponse? = { null }
    private var save: suspend () -> HestiaResponse? = { null }
    private var discard: suspend () -> HestiaResponse? = { null }
    private var recognize: suspend (List<Uri>) -> ReceiptPagesText = { ReceiptPagesText(Recognised, null) }
    private var clipboard = Pasted

    private val scan by lazy {
        ReceiptScanViewModel(application, SavedStateHandle(), { recognize(it) }) { recognize(listOf(it)) }
    }
    private val launchers = ReceiptLaunchers(
        onCamera = {
            checkNotNull(scan.prepareCamera())
            scan.onCameraResult(saved = true)
        },
        onPhotoPicker = {
            assertTrue(scan.preparePhotoPicker())
            scan.onPhotoPicked(photos[0])
        },
        onChoosePhotos = {
            checkNotNull(scan.prepareStagedPhotoPicker())
            scan.onPhotosPicked(photos)
        },
        clipboardText = { clipboard },
    )
    private val hestia by lazy {
        val keys = object : HestiaDeviceCredentialKeys {
            private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
            override fun current(): SecretKey = key
            override fun getOrCreate(): SecretKey = key
        }
        val storage = HestiaDeviceCredentialStore(files.newFolder(), keys)
        val attempts = FileHestiaDevicePairingAttemptStore(files.newFolder())
        val api = HestiaApi(HestiaTransport { reply(it) }, HestiaEventSource { _, _ -> flow { awaitCancellation() } })
        HestiaConnectionViewModel(api, requestScope) { scope, exchange ->
            HestiaDevicePairingController(scope, storage, attempts, exchange, scheduleRevocations = {})
        }
    }

    @After
    fun cancelRequests() = requestScope.cancel()

    @Test
    fun theStepsArePhotoTextCheckAndDoneAsOnTheIPhone() {
        addReceipt()
        for (option in listOf("Scan receipt", "Choose a photo", "Paste text", "Scan a long receipt")) {
            compose.onNodeWithText(option).assertIsDisplayed()
        }
        compose.onNodeWithText("Recognised text").assertDoesNotExist()
        compose.onNodeWithText("Back to text").assertDoesNotExist()

        compose.onNodeWithText("Choose a photo").performClick()
        // The text shows once, in a step of its own.
        editor().assertTextContains(Recognised)
        compose.onAllNodesWithText("Recognised text").assertCountEquals(1)
        compose.onNodeWithText("Choose a photo").assertDoesNotExist()
        compose.onNodeWithText("Fix anything misread, then send it to your server to read the receipt.").assertIsDisplayed()
        editor().performTextReplacement("$Recognised\nEdited")
        assertEquals(emptyList<String>(), receiptActions())

        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNodeWithText("Recognised text").assertDoesNotExist()
        compose.onNodeWithText("Read receipt").assertDoesNotExist()

        saveReceipt()
        awaitText("Receipt saved")
        compose.onNodeWithText("Done").performClick()
        assertHome()
        assertEquals(listOf("parse-text", "confirm"), receiptActions())
        val sent = Json.parseToJsonElement(checkNotNull(requests.single { it.path == Parse }.body)).jsonObject
        assertEquals(JsonPrimitive("$Recognised\nEdited"), sent["text"])
        assertEquals(JsonPrimitive("local_ocr"), sent["source_kind"])
    }

    @Test
    fun goingBackKeepsWhatWasTypedAndPhotographed() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        editor().assertTextContains(Pasted)
        editor().performTextReplacement("$Pasted\nTyped")

        goBack()
        compose.onNodeWithText("Choose a photo").assertIsDisplayed()
        editor().assertDoesNotExist()
        compose.onNodeWithText("Scan a long receipt").performClick()
        compose.onNodeWithText("Choose photos").performClick()
        compose.onNodeWithText("Photo 2").assertIsDisplayed()
        goBack()
        compose.onNodeWithText("Photo 2").assertDoesNotExist()
        compose.onNodeWithText("Back to text").performClick()
        editor().assertTextContains("$Pasted\nTyped")

        // From the check, back leads to the text as it was typed, and the draft at Hestia goes.
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        goBack()
        awaitText("Recognised text")
        editor().assertIsEnabled().assertTextContains("$Pasted\nTyped")
        assertEquals(listOf("parse-text", "delete"), receiptActions())

        // The photos of the long receipt still wait as well.
        goBack()
        compose.onNodeWithText("Scan a long receipt").performClick()
        compose.onNodeWithText("Photo 2").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()
        editor().assertTextContains(Recognised)

        goBack()
        goBack()
        assertHome()
        compose.runOnIdle { assertNull(scan.submissionLogin) }
    }

    @Test
    fun correctionsOnTheCheckComeBackOnlyWithTheSameText() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNode(hasSetTextAction() and hasText(Shop)).performTextReplacement("Corrected shop")
        goBack()
        awaitText("Recognised text")
        // An attempt that fails does not cost the correction either.
        read = { HestiaResponse(429) }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText("Too many receipts, try again in a minute")
        read = { null }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText("Corrected shop")

        goBack()
        awaitText("Recognised text")
        editor().performTextReplacement("Another text")
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNodeWithText("Corrected shop").assertDoesNotExist()
    }

    @Test
    fun aRotationKeepsEveryStep() {
        addReceipt()
        compose.onNodeWithText("Scan a long receipt").performClick()
        compose.onNodeWithText("Choose photos").performClick()
        rotate()
        compose.onNodeWithText("Photo 2").assertIsDisplayed()
        compose.onNodeWithText("Done").performClick()

        editor().performTextReplacement("Typed before turning the phone")
        rotate()
        editor().assertTextContains("Typed before turning the phone")

        val checked = CompletableDeferred<Unit>()
        val readNow = CompletableDeferred<Unit>()
        check = { checked.await().let { null } }
        read = { readNow.await().let { null } }
        compose.onNodeWithText("Read receipt").performClick()
        rotate()
        compose.onNodeWithText("Typed before turning the phone").assertIsNotEnabled()
        checked.complete(Unit)
        awaitState { receiptActions() == listOf("parse-text") }
        rotate()
        compose.onNodeWithText("Typed before turning the phone").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        // Hestia reads the text now, so there is nothing to go back to until it answers.
        goBack()
        compose.onNodeWithText("Typed before turning the phone").assertIsNotEnabled()
        readNow.complete(Unit)

        awaitText(Shop)
        compose.onNode(hasSetTextAction() and hasText(Shop)).performTextReplacement("Shop typed on the check")
        rotate()
        compose.onNodeWithText("Shop typed on the check").assertIsDisplayed()
        saveReceipt()
        awaitText("Receipt saved")
        rotate()
        compose.onNodeWithText("Receipt saved").assertIsDisplayed()
        assertEquals(listOf("parse-text", "confirm"), receiptActions())
    }

    @Test
    fun aDoubleTapReadsAndSavesOnce() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val probes = requests.count { it.path == Capabilities }
        doubleTap("Read receipt")
        awaitText(Shop)
        assertEquals(probes + 1, requests.count { it.path == Capabilities })

        val backAtOnce = { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle {
            backAtOnce()
            backAtOnce()
        }
        awaitText("Recognised text")
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        doubleTap("Save receipt")
        awaitText("Receipt saved")
        assertEquals(listOf("parse-text", "delete", "parse-text", "confirm"), receiptActions())
    }

    @Test
    fun theTextStaysWhenHestiaDoesNotReadIt() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        editor().performTextReplacement("Typed text")
        fun refused(status: Int, code: String) = HestiaResponse(status, """{"ok":false,"error":"$code"}""")
        val unclear = "A draft may already exist. Check your drafts in Hestia before reading again."
        val answers = listOf<Pair<() -> HestiaResponse, String>>(
            { refused(413, "budget_receipt_quota_exceeded") } to "Too many open drafts",
            { HestiaResponse(413) } to "Receipt text is too long",
            { refused(404, "budget_receipts_disabled") } to "Receipts are turned off",
            { HestiaResponse(429) } to "Too many receipts, try again in a minute",
            { HestiaResponse(503) } to unclear,
            { throw HestiaFailure(HestiaFailureKind.Network) } to unclear,
            { HestiaResponse(200, """{"draft":{}}""") } to unclear,
        )
        answers.forEachIndexed { index, (answer, shown) ->
            read = { answer() }
            compose.onNodeWithText("Read receipt").performClick()
            awaitState { receiptActions().size == index + 1 && hestia.receiptSubmission.value == null }
            compose.onNodeWithText(shown).assertIsDisplayed()
            editor().assertIsEnabled().assertTextContains("Typed text")
        }

        read = { null }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        // Nothing was sent again without a tap.
        assertEquals(List(answers.size + 1) { "parse-text" }, receiptActions())
    }

    @Test
    fun withoutAnAnswerToTheCheckTheSameLoginTriesAgain() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        check = { throw HestiaFailure(HestiaFailureKind.Network) }
        compose.onNodeWithText("Read receipt").performClick()
        val offline = "Could not reach Hestia over HTTPS. Check the address and network connection."
        awaitText(offline)
        editor().assertIsEnabled().performTextReplacement("Edited without a network")
        goBack()
        compose.onNodeWithText("Back to text").performClick()
        editor().assertTextContains("Edited without a network")
        assertEquals(emptyList<String>(), receiptActions())

        check = { null }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNodeWithText(offline).assertDoesNotExist()
        assertEquals(listOf("parse-text"), receiptActions())
    }

    @Test
    fun goingBackDuringTheCheckSendsNothing() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val checked = CompletableDeferred<Unit>()
        check = { checked.await().let { null } }
        compose.onNodeWithText("Read receipt").performClick()
        compose.onNodeWithText(Pasted).assertIsNotEnabled()
        goBack()
        editor().assertIsEnabled().assertTextContains(Pasted)
        compose.onNodeWithText("Could not reach Hestia", substring = true).assertDoesNotExist()

        checked.complete(Unit)
        awaitState { hestia.devicePairing?.receiptSubmissionAccess() != null }
        editor().assertIsEnabled()
        assertEquals(emptyList<String>(), receiptActions())
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(listOf("parse-text"), receiptActions())
    }

    @Test
    fun onlyAnAnswerFromHestiaEndsTheReceipt() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val checked = CompletableDeferred<Unit>()
        // Something else asks Hestia about this phone meanwhile.
        check = { checked.await().let { throw HestiaFailure(HestiaFailureKind.Network) } }
        compose.runOnIdle { hestia.devicePairing?.refresh() }
        editor().assertIsEnabled().assertTextContains(Pasted)
        checked.complete(Unit)
        awaitState { hestia.devicePairing?.state?.value?.isChecking == false }
        editor().assertIsEnabled().assertTextContains(Pasted)

        check = { HestiaResponse(403) }
        compose.onNodeWithText("Read receipt").performClick()
        awaitState { scan.submissionLogin == null }
        assertHome()
        assertEquals(emptyList<String>(), receiptActions())
    }

    @Test
    fun aReceiptThatMayBeSavedIsNotOfferedAgain() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        save = { awaitCancellation() }
        saveReceipt()
        awaitState { receiptActions().last() == "confirm" }
        // A new check takes the access away from the save that is under way.
        compose.runOnIdle { hestia.devicePairing?.refresh() }
        awaitState { scan.submissionLogin == null }
        assertHome()
        assertEquals(listOf("parse-text", "confirm"), receiptActions())
    }

    @Test
    fun aDraftThatCannotBeDeletedDoesNotCostTheText() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val answers = listOf(
            409 to "Receipt changed elsewhere",
            503 to "A draft may already exist. Check your drafts in Hestia before reading again.",
        )
        for ((status, shown) in answers) {
            discard = { HestiaResponse(status) }
            compose.onNodeWithText("Read receipt").performClick()
            awaitText(Shop)
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Back to text"))
            compose.onNodeWithText("Back to text").performClick()
            awaitText(shown)
            editor().assertIsEnabled().assertTextContains(Pasted)
        }
    }

    @Test
    fun receiptsTurnedOffDuringTheCheckCostNeitherTheTextNorTheCorrections() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        editor().performTextReplacement("Typed text")
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNode(hasSetTextAction() and hasText(Shop)).performTextReplacement("Corrected shop")
        compose.onNode(hasSetTextAction() and hasText("4.50")).performTextReplacement("5.50")

        for (code in listOf("budget_receipts_disabled", "budget_disabled")) {
            val off = HestiaResponse(404, """{"ok":false,"error":"$code"}""")
            save = { off }
            discard = { off }
            read = { off }
            saveReceipt()
            awaitText("Receipts are turned off")
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Back to text"))
            compose.onNodeWithText("Back to text").performClick()
            awaitText("A draft may already exist. Check your drafts in Hestia before reading again.")
            editor().assertIsEnabled().assertTextContains("Typed text")
            compose.onNodeWithText("Read receipt").performClick()
            awaitText("Receipts are turned off")
            editor().assertIsEnabled().assertTextContains("Typed text")

            // Once receipts are on again, the same text brings the corrected fields back.
            read = { null }
            compose.onNodeWithText("Read receipt").performClick()
            awaitText("Corrected shop")
            compose.onNode(hasSetTextAction() and hasText("5.50")).assertExists()
            compose.onNodeWithText(Shop).assertDoesNotExist()
        }

        // Closing works too. The draft could not be deleted, so the person is told before it closes.
        compose.onNodeWithText("Cancel").performClick()
        awaitText("A draft may already exist. Check your drafts in Hestia before reading again.")
        compose.onNodeWithText("Done").performClick()
        assertHome()
        compose.runOnIdle { assertNull(scan.submissionLogin) }
    }

    @Test
    fun startingOverForgetsTheTextAndCancelLeaves() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Start over").performClick()
        compose.onNodeWithText("Choose a photo").assertIsDisplayed()
        compose.onNodeWithText("Back to text").assertDoesNotExist()
        compose.runOnIdle { assertNull(scan.ui.text) }

        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertHome()
        openPhotoStep()
        compose.onNodeWithText("Back to text").assertDoesNotExist()
        assertEquals(emptyList<String>(), receiptActions())
    }

    @Test
    fun signingOutEndsTheReceipt() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.runOnIdle { hestia.signOut() }
        awaitState { scan.submissionLogin == null }
        compose.onNodeWithText(Pasted).assertDoesNotExist()
        compose.runOnIdle { assertNull(scan.ui.text) }
    }

    /** Signs in, pairs this phone and opens the photo step. */
    private fun addReceipt() {
        restoration.setContent { MaterialTheme { VestaContent(hestia, scan, launchers) } }
        compose.runOnIdle {
            hestia.editAddress(origin.address)
            hestia.connect()
        }
        awaitText("Username")
        compose.runOnIdle { hestia.signIn(Actor, "synthetic-password") }
        awaitState { hestia.devicePairing?.state?.value?.canPair == true }
        compose.runOnIdle { assertTrue(checkNotNull(hestia.devicePairing).pair()) }
        openPhotoStep()
    }

    /** Home asks Hestia again whenever it opens, and offers the button once the answer is there. */
    private fun openPhotoStep() {
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Add receipt").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Add receipt").performClick()
        compose.onNodeWithText("Choose a photo").assertIsDisplayed()
    }

    private fun editor() = compose.onNode(hasSetTextAction())

    private fun goBack() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    private fun rotate() = restoration.emulateSavedInstanceStateRestore()

    private fun saveReceipt() {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
    }

    /** Both taps arrive before the screen could react to the first. */
    private fun doubleTap(label: String) {
        val tap = checkNotNull(compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            tap()
            tap()
        }
    }

    private fun awaitText(label: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The test occupies the main thread, so the app goes on only while Compose is asked to become idle. */
    private fun awaitState(condition: () -> Boolean) = compose.waitUntil(5_000) {
        compose.waitForIdle()
        condition()
    }

    private fun assertHome() {
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
    }

    private fun receiptActions(): List<String> =
        requests.filter { it.path in listOf(Parse, Confirm, Delete) }.map { it.path.substringAfterLast('/') }

    private suspend fun reply(request: HestiaRequest): HestiaResponse {
        requests += request
        return when (request.path) {
            "/api/whoami" -> if (request.bearerToken == null) HestiaResponse(401)
            else HestiaResponse(200, """{"user":"$Actor","role":"viewer"}""")
            "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"fixture-installation-token"}""")
            "/api/discovery" -> HestiaResponse(403)
            "/api/auth/features" ->
                HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"]}""")
            Capabilities -> check() ?: HestiaResponse(200, """
                {"user":"$Actor","own_budget":null,"delegated_receipts":{"can_use":true,"permissions":["budget.receipts.add"]}}
            """.trimIndent())
            "/api/auth/device-token" -> HestiaResponse(200, """
                {"token":"hdt1.${"A".repeat(43)}","token_id":"test-slot","scope":"receipts","actor":"$Actor",
                 "owner":"fixture-owner","owner_key":"${"a".repeat(43)}","issued_permissions":["budget.receipts.add"],
                 "expires_at":"2099-01-02T00:00:00Z"}
            """.trimIndent())
            "/api/budget/receipts/device-token/revoke", "/api/logout" -> HestiaResponse(200, """{"ok":true}""")
            Parse -> read() ?: HestiaResponse(200, """
                {"receipt_id":"$ReceiptId","version":1,"draft":{"receipt_id":"$ReceiptId","version":1,
                 "status":"draft","raw_shop_name":"$Shop","receipt_date":"2030-01-03",
                 "total_amount":"4.50","currency":"PLN","receipt_kind":"purchase","payment_method":"cash",
                 "lines":[{"raw_name":"Fixture item","net_line_total":"4.50"}]}}
            """.trimIndent())
            Confirm -> save() ?: HestiaResponse(200, """
                {"ok":true,"receipt":{"receipt_id":"$ReceiptId","version":2,"status":"confirmed"}}
            """.trimIndent())
            Delete -> discard() ?: HestiaResponse(200, """{"ok":true,"deleted":true}""")
            else -> error("Unexpected route ${request.path}")
        }
    }

    private companion object {
        const val Actor = "fixture-delegate"
        const val Shop = "Fixture receipt shop"
        const val Recognised = "FIXTURE SHOP\nTOTAL 4.50"
        const val Pasted = "Pasted fixture 4.50"
        const val ReceiptId = "1a2b3c4d-1234-4567-89ab-cdef12345678"
        const val Capabilities = "/api/me/capabilities"
        const val Parse = "/api/budget/receipts/parse-text"
        const val Confirm = "/api/budget/receipts/confirm"
        const val Delete = "/api/budget/receipts/delete"
    }
}
