package ie.klatt.vesta

import android.app.Application
import android.net.Uri
import android.os.Looper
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
    private var capabilitiesBody: String? = null
    private var tokenPermissions: List<String> = listOf("budget.receipts.add")
    private var recognize: suspend (List<Uri>) -> ReceiptPagesText = { ReceiptPagesText(Recognised, null) }
    private var clipboard = Pasted

    /** Holds the check that home starts when it opens after [sendTextBehindTheScreen]. */
    private var homeCheck: CompletableDeferred<Unit>? = null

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
        val answers = listOf<Pair<() -> HestiaResponse, String>>(
            { refused(413, "budget_receipt_quota_exceeded") } to "Too many open drafts",
            { HestiaResponse(413) } to "Receipt text is too long",
            { refused(404, "budget_receipts_disabled") } to "Receipts are turned off",
            { HestiaResponse(429) } to "Too many receipts, try again in a minute",
            { HestiaResponse(503) } to DraftLeft,
            { throw HestiaFailure(HestiaFailureKind.Network) } to DraftLeft,
            { HestiaResponse(200, """{"draft":{}}""") } to DraftLeft,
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
    fun aDraftThatCannotBeDeletedCostsNoTextAndGoesBeforeTheNextReading() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNode(hasSetTextAction() and hasText(Shop)).performTextReplacement("Corrected shop")
        discard = { throw HestiaFailure(HestiaFailureKind.Network) }
        backToText()
        awaitText(DraftLeft)
        editor().assertIsEnabled().assertTextContains(Pasted)

        // The draft is still there, so the text is not read a second time.
        compose.onNodeWithText("Read receipt").performClick()
        awaitState { receiptActions().size == 3 && hestia.receiptSubmission.value == null }
        compose.onNodeWithText(DraftLeft).assertIsDisplayed()
        editor().assertIsEnabled().assertTextContains(Pasted)
        assertEquals(listOf("parse-text", "delete", "delete"), receiptActions())

        rotate()
        discard = { null }
        doubleTap("Read receipt")
        awaitText("Corrected shop")
        assertEquals(listOf("parse-text", "delete", "delete", "delete", "parse-text"), receiptActions())
        assertEquals(1, requests.filter { it.path == Delete }.map { it.body }.distinct().size)
    }

    @Test
    fun aDraftThatWasChangedElsewhereIsReportedBeforeTheTextIsReadAgain() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        discard = { HestiaResponse(409) }
        backToText()
        awaitText("Receipt changed elsewhere")
        compose.onNodeWithText("The receipt may already be saved. Check Hestia before trying again.").assertIsDisplayed()
        editor().assertIsEnabled().assertTextContains(Pasted)
        assertEquals(listOf("parse-text", "delete"), receiptActions())

        // The person knows now, and only the next tap reads the text again.
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(listOf("parse-text", "delete", "parse-text"), receiptActions())

        // Cancel says it as well before the receipt closes.
        compose.onNodeWithText("Cancel").performClick()
        awaitText("Receipt changed elsewhere")
        compose.onNodeWithText("Done").performClick()
        assertHome()
    }

    @Test
    fun aDraftThatWasLeftBehindGoesBeforeTheNextReceipt() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        discard = { HestiaResponse(503) }
        backToText()
        awaitText(DraftLeft)
        compose.onNodeWithText("Cancel").performClick()
        assertHome()

        openPhotoStep()
        clipboard = "Another fixture 7.00"
        compose.onNodeWithText("Paste text").performClick()
        // Another device confirmed the draft meanwhile.
        discard = { HestiaResponse(409) }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText("Receipt changed elsewhere")
        editor().assertIsEnabled().assertTextContains("Another fixture 7.00")
        assertEquals(listOf("parse-text", "delete", "delete"), receiptActions())
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(listOf("parse-text", "delete", "delete", "parse-text"), receiptActions())
    }

    @Test
    fun cancelDuringTheCheckSendsNothing() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val checked = CompletableDeferred<Unit>()
        check = { checked.await().let { null } }
        compose.onNodeWithText("Read receipt").performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertHome()
        checked.complete(Unit)
        awaitState { hestia.devicePairing?.receiptSubmissionAccess() != null }
        compose.waitForIdle()
        assertEquals(emptyList<String>(), receiptActions())
    }

    @Test
    fun cancelThatComesBeforeTheScreenShowsTheReadingLeavesNoDraft() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val readNow = CompletableDeferred<Unit>()
        val cancel = sendTextBehindTheScreen("Cancel") { readNow.await().let { null } }
        cancel()
        compose.mainClock.autoAdvance = true
        assertHome()
        compose.runOnIdle { assertNull(scan.submissionLogin) }
        assertEquals(listOf("parse-text"), receiptActions())

        // Home asks Hestia about this phone at the same time, and the draft goes once that is answered.
        awaitState { hestia.devicePairing?.state?.value?.isChecking == true }
        readNow.complete(Unit)
        compose.waitForIdle()
        assertEquals(listOf("parse-text"), receiptActions())
        checkNotNull(homeCheck).complete(Unit)
        awaitState { receiptActions().size == 2 }
        val deleted = Json.parseToJsonElement(checkNotNull(requests.last { it.path == Delete }.body)).jsonObject
        assertEquals(JsonPrimitive(ReceiptId), deleted["receipt_id"])
        assertEquals(JsonPrimitive(1), deleted["expected_version"])

        // It is gone, so the next receipt has nothing to delete.
        check = { null }
        read = { null }
        openPhotoStep()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(listOf("parse-text", "delete", "parse-text"), receiptActions())
    }

    @Test
    fun cancelThatComesBeforeTheScreenShowsTheCheckLeavesNoDraft() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val cancel = sendTextBehindTheScreen("Cancel") { null }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            hestia.receiptSubmission.value?.store?.openDraft != null
        }
        cancel()
        cancel()
        compose.mainClock.autoAdvance = true
        assertHome()
        checkNotNull(homeCheck).complete(Unit)
        awaitState { receiptActions().size > 1 && hestia.devicePairing?.receiptSubmissionAccess() != null }
        compose.waitForIdle()
        assertEquals(listOf("parse-text", "delete"), receiptActions())
    }

    @Test
    fun aDraftOfAReceiptThatWasLeftGoesBeforeTheNextReadingIfItCannotGoAtOnce() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val readNow = CompletableDeferred<Unit>()
        val cancel = sendTextBehindTheScreen("Cancel") { readNow.await().let { null } }
        cancel()
        compose.mainClock.autoAdvance = true
        assertHome()
        check = { null }
        checkNotNull(homeCheck).complete(Unit)
        awaitState { hestia.devicePairing?.receiptSubmissionAccess() != null }
        discard = { HestiaResponse(503) }
        readNow.complete(Unit)
        awaitState { receiptActions() == listOf("parse-text", "delete") }

        read = { null }
        openPhotoStep()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(DraftLeft)
        assertEquals(listOf("parse-text", "delete", "delete"), receiptActions())
        discard = { null }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(listOf("parse-text", "delete", "delete", "delete", "parse-text"), receiptActions())
    }

    @Test
    fun backAndStartOverCannotTakeTheTextAwayOnceHestiaHasIt() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val readNow = CompletableDeferred<Unit>()
        val startOver = tap("Start over")
        sendTextBehindTheScreen("Cancel") { readNow.await().let { null } }
        compose.activity.onBackPressedDispatcher.onBackPressed()
        startOver()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText(Pasted).assertIsNotEnabled()
        readNow.complete(Unit)
        awaitText(Shop)
        assertEquals(listOf("parse-text"), receiptActions())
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
            backToText()
            awaitText(DraftLeft)
            editor().assertIsEnabled().assertTextContains("Typed text")
            compose.onNodeWithText("Read receipt").performClick()
            awaitText("Receipts are turned off")
            editor().assertIsEnabled().assertTextContains("Typed text")

            // Once receipts are on again, the old draft goes and the same text brings the corrected fields back.
            discard = { null }
            read = { null }
            compose.onNodeWithText("Read receipt").performClick()
            awaitText("Corrected shop")
            compose.onNode(hasSetTextAction() and hasText("5.50")).assertExists()
            compose.onNodeWithText(Shop).assertDoesNotExist()
        }

        // Closing works too. The draft could not be deleted, so the person is told before it closes.
        discard = { HestiaResponse(404, """{"ok":false,"error":"budget_disabled"}""") }
        compose.onNodeWithText("Cancel").performClick()
        awaitText(DraftLeft)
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

    @Test
    fun staleReadAndEditActionsAfterCancelCannotSendOrModifyOfflineText() {
        scan.onTextRecognized("OFFLINE RECEIPT")
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val staleRead = tap("Read receipt")
        val staleEdit = checkNotNull(editor().fetchSemanticsNode().config[SemanticsActions.SetText].action)
        val cancel = tap("Cancel")

        compose.runOnIdle {
            cancel()
            staleRead()
            staleEdit(androidx.compose.ui.text.AnnotatedString("MUTATED"))
        }
        compose.waitForIdle()
        assertHome()
        assertEquals(emptyList<String>(), receiptActions())
        compose.runOnIdle { assertEquals("OFFLINE RECEIPT", scan.ui.text) }
    }

    @Test
    fun explicitDontLinkSurvivesBackToTextAndRereadingTheSameText() {
        capabilitiesBody = """
            {"user":"$Actor","own_budget":null,
             "delegated_receipts":{"can_use":true,"permissions":["budget.receipts.add","budget.receipts.match"]}}
        """.trimIndent()
        tokenPermissions = listOf("budget.receipts.add", "budget.receipts.match")
        var parseCount = 0
        read = {
            parseCount++
            HestiaResponse(200, cardDraftWithCandidate(parseCount))
        }
        save = {
            HestiaResponse(
                200,
                """{"ok":true,"receipt":{"receipt_id":"$ReceiptId","version":${parseCount + 1},"status":"confirmed"}}""",
            )
        }
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Don\u2019t link"))
        compose.onNodeWithText("Don\u2019t link").performClick()

        backToText()
        awaitText("Read receipt")
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        compose.runOnIdle {
            val review = hestia.receiptSubmission.value?.store?.ui?.value?.page as? HestiaReceiptSubmissionPage.Review
            assertNull(review?.candidate)
            assertTrue(review?.declinedLink == true)
        }
        saveReceipt()
        awaitText("Receipt saved")
        val confirmBody = Json.parseToJsonElement(checkNotNull(requests.single { it.path == Confirm }.body)).jsonObject
        assertEquals(JsonNull, confirmBody["link"])
    }

    @Test
    fun forbiddenDeleteOnBackToTextRechecksAccessAndUnblocksTheNextRead() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        discard = { HestiaResponse(403, """{"ok":false,"error":"budget_forbidden"}""") }
        backToText()
        awaitText("Receipt changed elsewhere")
        editor().assertIsEnabled().assertTextContains(Pasted)

        // The refused draft must be dropped without retrying it against a newer version.
        discard = { error("Refused draft must not be retried") }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(listOf("parse-text", "delete", "parse-text"), receiptActions())
    }

    @Test
    fun forbiddenDeleteOnSettleRechecksAccessAndDropsOnlyAfterFreshConfirmation() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val read1 = CompletableDeferred<Unit>()
        val cancel = sendTextBehindTheScreen("Cancel") { read1.await().let { null } }
        cancel()
        compose.mainClock.autoAdvance = true
        assertHome()
        checkNotNull(homeCheck).complete(Unit)
        awaitState { hestia.devicePairing?.receiptSubmissionAccess() != null }
        discard = { HestiaResponse(503) }
        read1.complete(Unit)
        awaitState { receiptActions() == listOf("parse-text", "delete") }

        // Next read hits 403 while settling the old draft; fresh check still grants add, so it warns and drops it.
        discard = { HestiaResponse(403, """{"ok":false,"error":"budget_forbidden"}""") }
        openPhotoStep()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Read receipt").performClick()
        awaitText("Receipt changed elsewhere")
        assertEquals(listOf("parse-text", "delete", "delete"), receiptActions())

        // The following tap reads cleanly without retrying the dropped draft.
        discard = { error("Refused draft must not be retried") }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(listOf("parse-text", "delete", "delete", "parse-text"), receiptActions())

        // When the fresh check confirms access is revoked, the draft is kept and the submission stops.
        discard = { HestiaResponse(403, """{"ok":false,"error":"budget_forbidden"}""") }
        check = {
            HestiaResponse(200, """{"user":"$Actor","own_budget":null,"delegated_receipts":null}""")
        }
        backToText()
        awaitState { hestia.receiptSubmission.value?.store?.ui?.value?.page == HestiaReceiptSubmissionPage.Stopped }
        assertEquals(
            R.string.hestia_submission_access,
            hestia.receiptSubmission.value?.store?.ui?.value?.issue,
        )
    }

    @Test
    fun nextReadWaitsForAnInFlightCancelledParseAndStopsIfItsDeleteFails() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val read1 = CompletableDeferred<Unit>()
        val cancel = sendTextBehindTheScreen("Cancel") { read1.await().let { null } }
        cancel()
        compose.mainClock.autoAdvance = true
        assertHome()
        checkNotNull(homeCheck).complete(Unit)
        awaitState { hestia.devicePairing?.receiptSubmissionAccess() != null }

        // Start the next read before the cancelled parse has answered.
        openPhotoStep()
        compose.onNodeWithText("Paste text").performClick()
        read = { null }
        compose.onNodeWithText("Read receipt").performClick()
        compose.waitForIdle()
        assertEquals(listOf("parse-text"), receiptActions())

        // When the cancelled parse returns a draft whose delete fails, no second parse is sent.
        discard = { HestiaResponse(503) }
        read1.complete(Unit)
        awaitText(DraftLeft)
        val beforeRetry = receiptActions()
        assertEquals("parse-text", beforeRetry.first())
        assertTrue(
            "Expected only failed delete(s) before retry: $beforeRetry",
            beforeRetry.size >= 2 && beforeRetry.drop(1).all { it == "delete" },
        )

        // Once deletion works, the next tap clears the old draft and parses the new text.
        discard = { null }
        compose.onNodeWithText("Read receipt").performClick()
        awaitText(Shop)
        assertEquals(beforeRetry + listOf("delete", "parse-text"), receiptActions())
    }

    @Test
    fun supersedingPresenceRefreshReturnsCheckingScreenToEditableTextWithoutSending() {
        addReceipt()
        compose.onNodeWithText("Paste text").performClick()
        val firstCheck = CompletableDeferred<Unit>()
        var checkCalls = 0
        check = {
            checkCalls++
            if (checkCalls == 1) firstCheck.await()
            null
        }
        compose.onNodeWithText("Read receipt").performClick()
        awaitState { hestia.receiptSubmissionOpening.value == HestiaReceiptSubmissionOpening.Checking }
        compose.onNodeWithText("Read receipt").assertIsNotEnabled()

        // A presence-driven refresh cancels the outstanding receipt permission probe.
        compose.runOnIdle { checkNotNull(hestia.devicePairing).onCredentialExpired(fromPresenceReport = true) }
        awaitState { hestia.receiptSubmissionOpening.value == HestiaReceiptSubmissionOpening.Idle }
        compose.onNodeWithText("Read receipt").assertIsEnabled()
        firstCheck.complete(Unit)
        compose.waitForIdle()
        assertFalse(hestia.receiptSubmission.value != null)
        assertEquals(emptyList<String>(), receiptActions())
    }

    private fun cardDraftWithCandidate(index: Int): String = """
        {"receipt_id":"$ReceiptId","version":$index,"draft":{"receipt_id":"$ReceiptId","version":$index,
         "status":"draft","raw_shop_name":"$Shop","receipt_date":"2030-01-03","source_kind":"local_ocr",
         "total_amount":"4.50","currency":"PLN","receipt_kind":"purchase","payment_method":"card",
         "lines":[{"raw_name":"Fixture item","net_line_total":"4.50"}]},
         "candidates":[{"account_id":"fixture-account-1","entry_reference":"${"0".repeat(64)}","amount":"4.50",
          "currency":"PLN","credit_debit_indicator":"DBIT","transaction_date":"2030-01-03","booking_date":null,
          "value_date":null,"merchant_token_hit":true,"match_strength":"nip","date_distance":0,
          "candidate_token":"fixture-candidate-token-$index"}]}
    """.trimIndent()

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

    private fun backToText() {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Back to text"))
        compose.onNodeWithText("Back to text").performClick()
    }

    private fun saveReceipt() {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save receipt"))
        compose.onNodeWithText("Save receipt").performClick()
    }

    /** The button's action as the screen shows it now. */
    private fun tap(label: String): () -> Boolean =
        checkNotNull(compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    /**
     * Has Hestia check this phone and then get the text, while the screen stands still at the check.
     *
     * @return the action of the button [label] during the check. Hestia answers with [reply].
     */
    private fun sendTextBehindTheScreen(label: String, reply: suspend () -> HestiaResponse?): () -> Boolean {
        val checked = CompletableDeferred<Unit>()
        check = { checked.await().let { null } }
        read = reply
        compose.onNodeWithText("Read receipt").performClick()
        val action = tap(label)
        compose.mainClock.autoAdvance = false
        checked.complete(Unit)
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            receiptActions() == listOf("parse-text")
        }
        homeCheck = CompletableDeferred()
        check = { homeCheck?.await().let { null } }
        return action
    }

    /** Both taps arrive before the screen could react to the first. */
    private fun doubleTap(label: String) {
        val tap = tap(label)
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
            Capabilities -> check() ?: HestiaResponse(200, capabilitiesBody ?: """
                {"user":"$Actor","own_budget":null,"delegated_receipts":{"can_use":true,"permissions":["budget.receipts.add"]}}
            """.trimIndent())
            "/api/auth/device-token" -> HestiaResponse(200, """
                {"token":"hdt1.${"A".repeat(43)}","token_id":"test-slot","scope":"receipts","actor":"$Actor",
                 "owner":"fixture-owner","owner_key":"${"a".repeat(43)}",
                 "issued_permissions":[${tokenPermissions.joinToString(",") { "\"$it\"" }}],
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
        const val DraftLeft = "A draft may already exist. Check your drafts in Hestia before reading again."
        const val ReceiptId = "1a2b3c4d-1234-4567-89ab-cdef12345678"
        const val Capabilities = "/api/me/capabilities"
        const val Parse = "/api/budget/receipts/parse-text"
        const val Confirm = "/api/budget/receipts/confirm"
        const val Delete = "/api/budget/receipts/delete"
    }
}
