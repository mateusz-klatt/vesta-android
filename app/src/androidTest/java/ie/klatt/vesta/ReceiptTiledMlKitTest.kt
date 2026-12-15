package ie.klatt.vesta

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiptTiledMlKitTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun recoversNearlyAllRowsOfAnEightyLineReceipt() = assertTiledReceipt(80)

    @Test
    fun recoversNearlyAllRowsOfAOneHundredSixtyLineReceipt() = assertTiledReceipt(160)

    @Test
    fun registersThreeOverlappingPhotosAndKeepsBothDrinks() {
        val names = listOf("APPLES", "HAM", "WATERMELON", "MILK", "OAT BISCUITS", "BREAD", "BUTTER", "RICE", "COFFEE")
        val drink = "DRINK 9.95"
        val rows = List(40) { index ->
            if (index in 13..14) drink else "${names[index % names.size]} ${index + 20}.95"
        }
        ReceiptScanner(context).use { scanner ->
            val pages = List(3) { scanner.createCapture() }
            try {
                for ((page, start) in pages.zip(listOf(0, 12, 24))) {
                    write(page, rows.subList(start, start + 16), baseline = 39, fontSize = 37f)
                }
                val result = runBlocking { withTimeout(120_000) { scanner.recognizePages(pages) } }
                assertTrue(result.text.lines().size <= rows.size)
                val expected = rows.toSet()
                val recovered = result.text.lineSequence().map(::normalize).filter(expected::contains).toList()
                assertTrue("Recognized ${recovered.size} rows", recovered.size in rows.size - 2..rows.size)
                assertEquals(2, recovered.count { it == drink })
                assertEquals(rows.filter(recovered.toSet()::contains), recovered)
                assertNull(result.overlapReview)
            } finally {
                pages.forEach(scanner::deleteCapture)
            }
        }
    }

    @Test
    fun regionDecoderCapsStripsOfAWideTallReceipt() {
        val width = 4100
        val height = 12400
        ReceiptScanner(context).use { scanner ->
            val uri = scanner.createCapture()
            try {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
                try {
                    bitmap.eraseColor(Color.BLUE)
                    Canvas(bitmap).drawRect(0f, 0f, width.toFloat(), height / 2f, Paint().apply { color = Color.RED })
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { output ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    }
                } finally {
                    bitmap.recycle()
                }
                ReceiptPhotoDecoder(context.contentResolver, uri).use { decoder ->
                    assertEquals(ReceiptImageSize(width, height), decoder.size)
                    assertTrue(decoder.canReadStrips)
                    val strips = ReceiptOCRStrip.plan(width, height)
                    for ((strip, color) in listOf(strips.first() to Color.RED, strips.last() to Color.BLUE)) {
                        for (resampling in listOf(false, true)) {
                            val crop = decoder.decode(strip, resampling)
                            try {
                                assertTrue("Decoded ${crop.width}×${crop.height}", maxOf(crop.width, crop.height) <= 4096)
                                assertEquals(strip.height.toDouble() / width, crop.height.toDouble() / crop.width, 0.001)
                                assertEquals(color, crop.getPixel(crop.width / 2, crop.height / 2))
                            } finally {
                                crop.recycle()
                            }
                        }
                    }
                }
            } finally {
                scanner.deleteCapture(uri)
            }
        }
    }

    @Test
    fun regionDecoderReadsExifRotatedReceiptFromItsUprightTop() {
        ReceiptScanner(context).use { scanner ->
            val uri = scanner.createCapture()
            try {
                val bitmap = Bitmap.createBitmap(800, 200, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(Color.BLUE)
                    canvas.drawRect(0f, 0f, 400f, 200f, Paint().apply { color = Color.RED })
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { output ->
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output))
                    }
                } finally {
                    bitmap.recycle()
                }
                val file = File(File(context.cacheDir, "receipt-captures"), checkNotNull(uri.lastPathSegment))
                ExifInterface(file).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                    saveAttributes()
                }
                ReceiptPhotoDecoder(context.contentResolver, uri).use { decoder ->
                    assertEquals(ReceiptImageSize(200, 800), decoder.size)
                    assertTrue(decoder.canReadStrips)
                    val strips = ReceiptOCRStrip.plan(decoder.size.width, decoder.size.height)
                    for ((strip, expected) in listOf(strips.first() to Color.RED, strips.last() to Color.BLUE)) {
                        val crop = decoder.decode(strip, resampling = false)
                        try {
                            assertEquals(200, crop.width)
                            assertEquals(strip.height, crop.height)
                            val color = crop.getPixel(crop.width / 2, crop.height / 2)
                            assertTrue(kotlin.math.abs(Color.red(expected) - Color.red(color)) <= 2)
                            assertTrue(kotlin.math.abs(Color.blue(expected) - Color.blue(color)) <= 2)
                        } finally {
                            crop.recycle()
                        }
                    }
                }
            } finally {
                scanner.deleteCapture(uri)
            }
        }
    }

    private fun assertTiledReceipt(count: Int) {
        val names = listOf("APPLES", "BREAD", "YOGURT", "COFFEE", "ORANGES", "BUTTER", "BANANAS", "CHEESE")
        val rows = List(count) { "${names[it % names.size]} ${it + 10}.95" }
        ReceiptScanner(context).use { scanner ->
            val uri = scanner.createCapture()
            try {
                write(uri, rows, baseline = 52, fontSize = 35f, extraRow = true)
                val lines = runBlocking { withTimeout(120_000) { scanner.recognize(uri) } }.text.lines()
                val expected = rows.withIndex().associate { it.value to it.index }
                val recognized = lines.mapNotNull { expected[normalize(it)] }
                assertTrue("Recognized ${lines.size} lines", recognized.toSet().size >= (count * 95 + 99) / 100)
                assertEquals(recognized.distinct().sorted(), recognized)
            } finally {
                scanner.deleteCapture(uri)
            }
        }
    }

    private fun write(uri: Uri, rows: List<String>, baseline: Int, fontSize: Float, extraRow: Boolean = false) {
        val width = 576
        val pitch = 52
        val bitmap = Bitmap.createBitmap(width, (rows.size + if (extraRow) 1 else 0) * pitch, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textSize = fontSize
            }
            for ((index, row) in rows.withIndex()) {
                val y = (index * pitch + baseline).toFloat()
                val price = row.substringAfterLast(' ')
                canvas.drawText(row.substringBeforeLast(' '), 28f, y, ink)
                canvas.drawText(price, width - 28f - ink.measureText(price), y, ink)
            }
            checkNotNull(context.contentResolver.openOutputStream(uri)).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, output))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun normalize(line: String): String = line.uppercase().replace(',', '.').trim().split(Regex("\\s+")).joinToString(" ")
}
