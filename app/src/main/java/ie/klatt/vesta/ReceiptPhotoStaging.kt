package ie.klatt.vesta

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** What the long-receipt staging list can ask the scanner to do. */
internal class ReceiptStagingActions(
    val onCamera: () -> Unit,
    val onChoosePhotos: () -> Unit,
    val onMove: (Uri, Int) -> Unit,
    val onRemove: (Uri) -> Unit,
    val onDone: () -> Unit,
    val onStartOver: () -> Unit,
    val thumbnail: suspend (Uri) -> ImageBitmap?,
)

/** Photos of a long receipt, top to bottom, before they are read together. */
@Composable
internal fun ReceiptPhotoStaging(state: ReceiptScanUi, photos: List<Uri>, actions: ReceiptStagingActions) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.receipt_photos_hint), style = MaterialTheme.typography.bodyMedium)
        if (photos.isEmpty()) {
            Button(
                onClick = actions.onCamera,
                enabled = !state.isBusy && state.cameraAvailable,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.take_receipt_photo))
            }
            OutlinedButton(
                onClick = actions.onChoosePhotos,
                enabled = !state.isBusy && state.photoPickerAvailable,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.receipt_photos_choose))
            }
            TextButton(onClick = actions.onStartOver, enabled = !state.isBusy) {
                Text(stringResource(R.string.receipt_photos_start_over))
            }
        } else {
            photos.forEachIndexed { index, photo ->
                // Keyed by photo so a moved row keeps its own thumbnail and actions.
                key(photo) {
                    StagedPhotoRow(StagedPhoto(photo, index, photo in state.unreadablePhotos), photos.size, !state.isBusy, actions)
                }
            }
            AddPhotoMenu(state, actions)
            if (state.isStagingFull) Text(stringResource(R.string.receipt_photos_limit))
            Button(
                onClick = actions.onDone,
                enabled = !state.isBusy && state.unreadablePhotos.isEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.receipt_photos_done))
            }
        }
    }
}

private class StagedPhoto(val uri: Uri, val index: Int, val unreadable: Boolean)

@Composable
private fun StagedPhotoRow(staged: StagedPhoto, count: Int, enabled: Boolean, actions: ReceiptStagingActions) {
    val photo = staged.uri
    val index = staged.index
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StagedThumbnail(photo, actions.thumbnail)
        Column(modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(stringResource(R.string.receipt_photo_number, index + 1))
            if (staged.unreadable) {
                Text(stringResource(R.string.receipt_photo_unreadable), color = MaterialTheme.colorScheme.error)
            }
        }
        if (count > 1) {
            GlyphButton(MOVE_UP_GLYPH, stringResource(R.string.receipt_photo_move_up), enabled && index > 0) {
                actions.onMove(photo, -1)
            }
            GlyphButton(MOVE_DOWN_GLYPH, stringResource(R.string.receipt_photo_move_down), enabled && index < count - 1) {
                actions.onMove(photo, 1)
            }
        }
        GlyphButton(REMOVE_GLYPH, stringResource(R.string.receipt_photo_remove), enabled) { actions.onRemove(photo) }
    }
}

@Composable
private fun StagedThumbnail(photo: Uri, load: suspend (Uri) -> ImageBitmap?) {
    val image by produceState<ImageBitmap?>(null, photo) { value = load(photo) }
    Box(Modifier.size(48.dp, 60.dp).background(MaterialTheme.colorScheme.surfaceVariant).testTag(thumbnailTag(photo))) {
        image?.let {
            Image(it, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.testTag(THUMBNAIL_IMAGE_TAG))
        }
    }
}

@Composable
private fun GlyphButton(glyph: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = label },
    ) {
        Text(glyph, modifier = Modifier.clearAndSetSemantics {})
    }
}

@Composable
private fun AddPhotoMenu(state: ReceiptScanUi, actions: ReceiptStagingActions) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = !state.isBusy && !state.isStagingFull,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.receipt_photos_add))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.take_receipt_photo)) },
                enabled = state.cameraAvailable,
                onClick = {
                    expanded = false
                    actions.onCamera()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.receipt_photos_choose)) },
                enabled = state.photoPickerAvailable,
                onClick = {
                    expanded = false
                    actions.onChoosePhotos()
                },
            )
        }
    }
}

internal const val THUMBNAIL_IMAGE_TAG = "receiptThumbnailImage"

internal fun thumbnailTag(photo: Uri): String = "receiptThumbnail:$photo"

private const val MOVE_UP_GLYPH = "▲"
private const val MOVE_DOWN_GLYPH = "▼"
private const val REMOVE_GLYPH = "✕"
