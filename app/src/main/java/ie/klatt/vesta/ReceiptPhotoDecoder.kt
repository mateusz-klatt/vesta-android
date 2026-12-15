package ie.klatt.vesta

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import java.io.Closeable
import java.io.IOException
import kotlin.math.roundToInt

/** Owns the region decoder for one photo, without retaining its decoded pixels. */
internal class ReceiptPhotoDecoder(private val resolver: ContentResolver, private val uri: Uri) : Closeable {
    private val source = ImageDecoder.createSource(resolver, uri)
    private val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { options ->
        open().use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("Could not read receipt image dimensions")
    }
    private val orientation = try {
        open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    } catch (_: IOException) {
        ExifInterface.ORIENTATION_NORMAL
    }
    private val swapsAxes = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
    val size = if (swapsAxes) ReceiptImageSize(bounds.outHeight, bounds.outWidth)
        else ReceiptImageSize(bounds.outWidth, bounds.outHeight)
    private val tall = ReceiptOCRStrip.shouldTile(size.width, size.height)
    private val region = if (tall) openRegionDecoder() else null
    val canReadStrips: Boolean get() = region != null

    private fun open() = resolver.openInputStream(uri) ?: throw IOException("Could not open receipt photo")

    private fun openRegionDecoder(): BitmapRegionDecoder? = try {
        resolver.openFileDescriptor(uri, "r")?.use { BitmapRegionDecoder.newInstance(it) }
            ?: open().use { BitmapRegionDecoder.newInstance(it) }
    } catch (_: IOException) {
        // Some providers supply a pipe, and some image formats have no region decoder.
        try {
            open().use { BitmapRegionDecoder.newInstance(it) }
        } catch (_: IOException) {
            null
        }
    }

    fun decode(strip: ReceiptOCRStrip?, resampling: Boolean): Bitmap {
        val bitmap = if (strip == null) {
            decodeWhole { actual ->
                val downsampled = receiptDownsampleSize(actual.width, actual.height)
                when {
                    downsampled != null -> ReceiptImageSize(downsampled.first, downsampled.second)
                    ReceiptOCRStrip.shouldTile(actual.width, actual.height) -> actual.scaled(0.5)
                    else -> actual
                }
            }
        } else {
            val decoder = checkNotNull(region)
            val crop = rawRegion(strip, decoder.width, decoder.height)
            decoder.decodeRegion(crop, BitmapFactory.Options().apply {
                inSampleSize = receiptStripSampleSize(maxOf(crop.width(), crop.height()))
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            }) ?: throw IOException("Could not decode receipt strip")
        }
        return prepare(bitmap, if (strip == null) ExifInterface.ORIENTATION_NORMAL else orientation, resampling)
    }

    fun preview(): ReceiptPhotoPreview {
        val previewScale = ReceiptPhotoPreview.scaleFor(size, maxScale = if (tall) 0.5 else 1.0)
        val bitmap = decodeWhole { it.scaled(previewScale) }
        try {
            val width = bitmap.width
            val height = bitmap.height
            val row = IntArray(width)
            val gray = ByteArray(width * height)
            for (y in 0 until height) {
                bitmap.getPixels(row, 0, width, 0, y, width, 1)
                for ((x, pixel) in row.withIndex()) {
                    val luminance = (54 * (pixel ushr 16 and 255) + 183 * (pixel ushr 8 and 255) + 19 * (pixel and 255)) / 256
                    val alpha = pixel ushr 24
                    gray[y * width + x] = ((luminance * alpha + 255 * (255 - alpha)) / 255).toByte()
                }
            }
            return ReceiptPhotoPreview(size, ReceiptGrayImage(ReceiptImageSize(width, height), gray), previewScale)
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeWhole(target: (ReceiptImageSize) -> ReceiptImageSize): Bitmap =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val actual = ReceiptImageSize(info.size.width, info.size.height)
            val size = target(actual)
            if (size != actual) decoder.setTargetSize(size.width, size.height)
        }

    private fun rawRegion(strip: ReceiptOCRStrip, width: Int, height: Int): Rect = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL ->
            Rect(0, height - strip.bottom, width, height - strip.top)
        ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_ROTATE_90 ->
            Rect(strip.top, 0, strip.bottom, height)
        ExifInterface.ORIENTATION_TRANSVERSE, ExifInterface.ORIENTATION_ROTATE_270 ->
            Rect(width - strip.bottom, 0, width - strip.top, height)
        else -> Rect(0, strip.top, width, strip.bottom)
    }

    override fun close() {
        region?.recycle()
    }

    private fun prepare(bitmap: Bitmap, orientation: Int, resampling: Boolean): Bitmap {
        if (orientation <= ExifInterface.ORIENTATION_NORMAL && !resampling) return bitmap
        try {
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.setRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.setRotate(90f)
                    matrix.postScale(1f, -1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            }
            if (resampling) {
                val edge = maxOf(bitmap.width, bitmap.height)
                val scale = when {
                    edge < 850 -> 1.5
                    edge < 2000 -> 1.35
                    else -> 1600.0 / edge
                }
                val x = (bitmap.width * scale).roundToInt().coerceAtLeast(1).toFloat() / bitmap.width
                val y = (bitmap.height * scale).roundToInt().coerceAtLeast(1).toFloat() / bitmap.height
                if (swapsAxes && orientation != ExifInterface.ORIENTATION_NORMAL) matrix.postScale(y, x)
                else matrix.postScale(x, y)
            }
            val prepared = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (prepared !== bitmap) bitmap.recycle()
            return prepared
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }
}
