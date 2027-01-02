package ie.klatt.vesta

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-w480dp-h1000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptPhotoStagingTest {
    @get:Rule val compose = createComposeRule()

    private val photos = (1..3).map { Uri.parse("content://fixture.example.test/photo-$it") }
    private val events = mutableListOf<String>()
    private val staging = ReceiptStagingActions(
        onCamera = { events += "camera" },
        onChoosePhotos = { events += "choose" },
        onMove = { photo, offset -> events += "move ${photo.lastPathSegment} $offset" },
        onRemove = { photo -> events += "remove ${photo.lastPathSegment}" },
        onDone = { events += "done" },
        onStartOver = { events += "start over" },
        thumbnail = { photo ->
            events += "thumbnail ${photo.lastPathSegment}"
            ImageBitmap(2, 3).takeIf { photo == photos[0] }
        },
    )
    private val actions = ReceiptScreenActions(
        onCamera = { events += "single camera" },
        onPhotoPicker = { events += "single picker" },
        onLongReceipt = { events += "long receipt" },
        onHestia = { events += "cancel" },
        onEditText = { events += "edit $it" },
        onPaste = { events += "paste" },
        onText = { events += "text" },
    )
    private val textActions = ReceiptTextActions(
        onEdit = { events += "edit $it" },
        onRead = { events += "read" },
        onStartOver = { events += "start over" },
        onBack = { events += "back" },
        onCancel = { events += "cancel" },
    )

    @Test
    fun captureOptionsOfferALongReceiptAndTheWayBackToAText() {
        var state by mutableStateOf(ReceiptScanUi())
        compose.setContent { MaterialTheme { ReceiptScreen(state, actions, staging) } }

        compose.onNodeWithText("Scan a long receipt").performScrollTo().performClick()
        compose.onNodeWithText("Paste text").performClick()
        compose.onNodeWithText("Back to text").assertDoesNotExist()

        compose.runOnIdle {
            state = ReceiptScanUi(text = "SHOP", overlapReview = R.string.receipt_photos_overlap_uncertain)
        }
        // The text and what to check in it belong to the next step.
        compose.onNodeWithText("SHOP").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("Some photos may overlap. Check the receipt lines before confirming.").assertDoesNotExist()
        compose.onNodeWithText("Back to text").performClick()
        compose.runOnIdle { state = state.copy(stagedPhotos = emptyList()) }
        compose.onNodeWithText("Back to text").assertDoesNotExist()
        compose.onNodeWithText("Scan a long receipt").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(isReading = true) }
        compose.onNodeWithText("Scan a long receipt").assertDoesNotExist()
        compose.onNodeWithText("Choose photos").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("long receipt", "paste", "text"), events) }
    }

    @Test
    fun emptyStagingOffersCameraLibraryAndStartOver() {
        setStaging(ReceiptScanUi(stagedPhotos = emptyList()))

        compose.onNodeWithText(HINT).assertIsDisplayed()
        compose.onNodeWithText("Scan receipt").performClick()
        compose.onNodeWithText("Choose photos").performClick()
        compose.onNodeWithText("Start over").performClick()
        compose.onNodeWithText("Done").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("camera", "choose", "start over"), events) }
    }

    @Test
    fun unavailableLaunchersAndReadingDisableTheirButtons() {
        var state by mutableStateOf(ReceiptScanUi(stagedPhotos = emptyList(), cameraAvailable = false))
        compose.setContent { MaterialTheme { ReceiptPhotoStaging(state, checkNotNull(state.stagedPhotos), staging) } }
        compose.onNodeWithText("Scan receipt").assertIsNotEnabled()
        compose.onNodeWithText("Choose photos").assertIsEnabled()
        compose.runOnIdle { state = ReceiptScanUi(stagedPhotos = emptyList(), photoPickerAvailable = false) }
        compose.onNodeWithText("Scan receipt").assertIsEnabled()
        compose.onNodeWithText("Choose photos").assertIsNotEnabled()

        compose.runOnIdle { state = ReceiptScanUi(stagedPhotos = photos.take(2), isReading = true) }
        compose.onAllNodesWithContentDescription("Move photo down")[0].assertIsNotEnabled()
        compose.onAllNodesWithContentDescription("Move photo up")[1].assertIsNotEnabled()
        compose.runOnIdle { state = ReceiptScanUi(stagedPhotos = photos.take(2), cameraAvailable = false) }
        compose.onNodeWithText("Add another photo").performClick()
        compose.onNodeWithText("Scan receipt").assertIsNotEnabled()
        compose.onNodeWithText("Choose photos").assertIsEnabled()
    }

    @Test
    fun stagedPhotosCanBeReorderedRemovedAndRead() {
        setStaging(ReceiptScanUi(stagedPhotos = photos))

        compose.onNodeWithText("Photo 1").assertIsDisplayed()
        compose.onNodeWithText("Photo 3").assertIsDisplayed()
        val up = compose.onAllNodesWithContentDescription("Move photo up")
        val down = compose.onAllNodesWithContentDescription("Move photo down")
        up[0].assertIsNotEnabled()
        down[2].assertIsNotEnabled()
        up[1].performClick()
        down[1].performClick()
        compose.onAllNodesWithContentDescription("Remove photo")[2].performClick()
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithText("You can add up to 8 receipt photos.").assertDoesNotExist()

        compose.onNodeWithText("Add another photo").performClick()
        compose.onNodeWithText("Scan receipt").performClick()
        compose.onNodeWithText("Add another photo").performClick()
        compose.onNodeWithText("Choose photos").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf("move photo-2 -1", "move photo-2 1", "remove photo-3", "done", "camera", "choose"),
                events.filterNot { it.startsWith("thumbnail") },
            )
            assertEquals(
                photos.map { "thumbnail ${it.lastPathSegment}" }.toSet(),
                events.filter { it.startsWith("thumbnail") }.toSet(),
            )
        }
    }

    @Test
    fun aSinglePhotoCannotMoveAndAFullReceiptCannotGrow() {
        var state by mutableStateOf(ReceiptScanUi(stagedPhotos = photos.take(1)))
        compose.setContent { MaterialTheme { ReceiptPhotoStaging(state, checkNotNull(state.stagedPhotos), staging) } }
        compose.onNode(hasContentDescription("Move photo up")).assertDoesNotExist()
        compose.onNode(hasContentDescription("Remove photo")).assertIsEnabled()

        val full = (1..ReceiptPhotoOrder.MAX_PHOTOS).map { Uri.parse("content://fixture.example.test/full-$it") }
        compose.runOnIdle { state = ReceiptScanUi(stagedPhotos = full) }
        compose.onNodeWithText("You can add up to 8 receipt photos.").assertIsDisplayed()
        compose.onNodeWithText("Add another photo").assertIsNotEnabled()

        compose.runOnIdle { state = ReceiptScanUi(stagedPhotos = photos, cameraAvailable = false, isReading = true) }
        compose.onNodeWithText("Done").assertIsNotEnabled()
        compose.onAllNodesWithContentDescription("Remove photo")[0].assertIsNotEnabled()
    }

    @Test
    fun aMovedRowKeepsItsOwnThumbnailWhileAnotherIsStillLoading() {
        val slow = CompletableDeferred<ImageBitmap?>()
        val keyed = ReceiptStagingActions(
            onCamera = {}, onChoosePhotos = {}, onMove = { _, _ -> }, onRemove = {}, onDone = {}, onStartOver = {},
            thumbnail = { photo -> if (photo == photos[0]) ImageBitmap(2, 3) else slow.await() },
        )
        var order by mutableStateOf(photos.take(2))
        compose.setContent { MaterialTheme { ReceiptPhotoStaging(ReceiptScanUi(stagedPhotos = order), order, keyed) } }
        compose.onNodeWithTag(thumbnailTag(photos[0])).onChildren().assertCountEquals(1)
        compose.onNodeWithTag(thumbnailTag(photos[1])).onChildren().assertCountEquals(0)

        compose.runOnIdle { order = order.reversed() }
        compose.onNodeWithTag(thumbnailTag(photos[1])).onChildren().assertCountEquals(0)
        compose.onNodeWithTag(thumbnailTag(photos[0])).onChildren().assertCountEquals(1)
        compose.runOnIdle { order = listOf(photos[1]) }
        compose.onNodeWithTag(thumbnailTag(photos[1])).onChildren().assertCountEquals(0)
        compose.onAllNodesWithTag(THUMBNAIL_IMAGE_TAG).assertCountEquals(0)
    }

    @Test
    fun anUnreadablePhotoIsMarkedAndBlocksReading() {
        setStaging(ReceiptScanUi(stagedPhotos = photos, unreadablePhotos = setOf(photos[1])))
        compose.onNodeWithText("Couldn’t read photo").assertIsDisplayed()
        compose.onNodeWithText("Done").assertIsNotEnabled()
    }

    @Test
    fun theEditorSaysWhereRepeatedLinesWereRemoved() {
        val state = ReceiptScanUi(
            text = "SHOP",
            overlapReview = R.string.receipt_photos_overlap_uncertain,
            trimmedSeams = listOf(2),
        )
        compose.setContent { MaterialTheme { ReceiptTextScreen(state, false, false, issue = null, textActions) } }
        compose.onNodeWithText("Some photos may overlap. Check the receipt lines before confirming.", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText("Repeated lines were removed where photos 2 and 3 overlap.", substring = true)
            .assertIsDisplayed()
    }

    @Test
    fun theTextStepIsBusyWhileHestiaIsAskedAndLeavesOnlyBeforeTheTextIsSent() {
        var checking by mutableStateOf(false)
        var reading by mutableStateOf(false)
        var text by mutableStateOf(" ")
        compose.setContent {
            MaterialTheme { ReceiptTextScreen(ReceiptScanUi(text = text), checking, reading, issue = null, textActions) }
        }
        compose.onNodeWithText("Read receipt").assertIsNotEnabled()
        compose.onNodeWithText("Start over").performClick()
        compose.runOnIdle { text = "SHOP" }
        compose.onNodeWithText("Read receipt").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("SHOP 2")
        compose.runOnIdle { assertEquals(listOf("start over", "read", "edit SHOP 2"), events) }

        compose.runOnIdle { checking = true }
        compose.onNodeWithText("SHOP").assertIsNotEnabled()
        compose.onNodeWithText("Read receipt").assertIsNotEnabled()
        compose.onNodeWithText("Start over").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals("cancel", events.last())
            checking = false
            reading = true
        }
        compose.onNodeWithText("SHOP").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
    }

    @Test
    fun aTextThatIsTooLongHasItsOwnTitleOnBothSteps() {
        val state = ReceiptScanUi(text = "SHOP", message = R.string.receipt_text_too_long)
        var showsText by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                if (showsText) {
                    ReceiptTextScreen(state, checking = false, reading = false, state.message, textActions)
                } else {
                    ReceiptScreen(state, actions, staging)
                }
            }
        }
        compose.onNodeWithText("Receipt text is too long").assertExists()
        compose.onNodeWithText("The receipt is too large for the server. Shorten the text and read it again.").assertExists()
        compose.runOnIdle { showsText = true }
        compose.onNodeWithText("Receipt text is too long").assertExists()
        compose.onNodeWithText("The receipt is too large for the server. Shorten the text and read it again.").assertExists()
    }

    @Test
    fun theSignedOutScanNamesTheTextAsOnTheIPhone() {
        val signedOut = ReceiptScreenActions(
            onCamera = {}, onPhotoPicker = {}, onLongReceipt = {}, onHestia = {}, onEditText = {}, onPaste = null,
        )
        compose.setContent { MaterialTheme { ReceiptScreen(ReceiptScanUi(text = "SHOP"), signedOut, staging) } }
        compose.onNodeWithText("Recognised text").assertExists()
        compose.onNodeWithText("Recognized text").assertDoesNotExist()
    }

    private fun setStaging(state: ReceiptScanUi) {
        compose.setContent { MaterialTheme { ReceiptPhotoStaging(state, checkNotNull(state.stagedPhotos), staging) } }
    }

    private companion object {
        const val HINT =
            "Photograph the receipt from top to bottom. Overlap each photo with the previous one by about 20–30%."
    }
}
