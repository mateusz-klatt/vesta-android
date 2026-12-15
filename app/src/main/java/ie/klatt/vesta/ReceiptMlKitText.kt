package ie.klatt.vesta

import android.graphics.Point
import android.graphics.Rect
import com.google.mlkit.vision.text.Text

internal fun Text.orderedReceiptText(width: Int, height: Int): ReceiptPageText {
    val aspectRatio = if (width > 0 && height > 0) height.toDouble() / width else 1.0
    return ReceiptLineOrdering.ordering(receiptFragments(width, height), imageAspectRatio = aspectRatio).toReceiptPageText()
}

internal fun Text.receiptFragments(width: Int, height: Int): List<TextFragment> = textBlocks.flatMap { block ->
    block.lines.map { line -> receiptTextFragment(line.text, line.boundingBox, line.cornerPoints, width, height) }
}

internal fun receiptTextFragment(
    text: String, bounds: Rect?, corners: Array<Point>?, imageWidth: Int, imageHeight: Int,
): TextFragment {
    val box = if (imageWidth <= 0 || imageHeight <= 0) {
        null
    } else {
        bounds ?: corners?.takeIf { it.size == 4 }?.let { points ->
            Rect(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
        }
    }
    // Missing geometry and invalid image dimensions go through the held-fragment path.
    if (box == null) return TextFragment(text, ReceiptTextBox(Double.NaN, Double.NaN, 0.0, 0.0))

    val width = imageWidth.toDouble()
    val height = imageHeight.toDouble()
    val normalized = ReceiptTextBox(
        x = box.left / width,
        y = (height - box.bottom) / height,
        width = (box.right.toDouble() - box.left) / width,
        height = (box.bottom.toDouble() - box.top) / height,
    )
    // ML Kit lists corners clockwise from the top left. Flip the y delta
    // and apply Vision's 0.10 normalized-width cutoff to that upper edge.
    val rowSlope = corners?.takeIf { it.size == 4 }?.let { (left, right) ->
        val run = right.x / width - left.x / width
        if (run > 0.10) {
            val rise = (height - right.y) / height - (height - left.y) / height
            rise / run
        } else {
            null
        }
    }
    return TextFragment(text, normalized, rowSlope)
}
