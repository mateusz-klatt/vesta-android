package ie.klatt.vesta

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalReceiptOcrTest {
    @Test
    fun keepsRestoredCameraUriAndReclaimsOnlyAbandonedCaptures() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ReceiptScanner(context).use { scanner ->
            val current = scanner.createCapture()
            val captures = File(context.cacheDir, "receipt-captures")
            val restored = File.createTempFile("receipt-", ".jpg", captures)
            val abandoned = File.createTempFile("receipt-", ".jpg", captures)
            val restoredUri = FileProvider.getUriForFile(
                context,
                context.packageName + ".receipt-captures",
                restored,
            )
            try {
                scanner.removeAbandonedCaptures(restoredUri)
                assertFalse("An abandoned capture should be reclaimed", abandoned.exists())
                assertTrue("The camera request restored by Android should survive", restored.exists())

                scanner.removeAbandonedCaptures(pendingCapture = null)
                assertTrue("The restored capture should remain active in this process", restored.exists())
                checkNotNull(context.contentResolver.openInputStream(current)).close()
            } finally {
                scanner.deleteCapture(current)
                scanner.deleteCapture(restoredUri)
                abandoned.delete()
            }
        }
    }

    @Test
    fun recognizesAndRedactsSyntheticReceiptThroughCaptureProvider() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ReceiptScanner(context).use { scanner ->
            val receipt = scanner.createCapture()
            try {
                val bitmap = syntheticReceipt()
                try {
                    checkNotNull(context.contentResolver.openOutputStream(receipt)).use { output ->
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output))
                    }
                } finally {
                    bitmap.recycle()
                }

                val text = runBlocking { withTimeout(30_000) { scanner.recognize(receipt) } }.text
                assertTrue("The OCR output should include the receipt header", text.contains("PARAGON"))
                assertTrue("The OCR output should include the deposit", text.contains("1,00"))
                assertTrue("The OCR output should include the payable amount", text.contains("119,42"))
                val cardRow = text.lineSequence().map(String::trim).singleOrNull { it.startsWith("CARD") }
                assertTrue(
                    "The recognized card row should end at the redaction placeholder",
                    cardRow != null && Regex("""CARD\h+\[REDACTED\]""").matches(cardRow),
                )
            } finally {
                scanner.deleteCapture(receipt)
            }
        }
    }

    @Test
    fun readsLongReceiptPhotosInOrderAndRedactsTheMergedText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ReceiptScanner(context).use { scanner ->
            val pages = listOf(scanner.createCapture(), scanner.createCapture())
            try {
                listOf(syntheticReceipt(), syntheticFooter()).zip(pages).forEach { (bitmap, page) ->
                    try {
                        checkNotNull(context.contentResolver.openOutputStream(page)).use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output))
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }

                val result = runBlocking { withTimeout(60_000) { scanner.recognizePages(pages) } }
                val header = result.text.indexOf("PARAGON")
                val footer = result.text.indexOf("DZIEKUJEMY")
                assertTrue("Both photos should be read in order", header >= 0 && footer > header)
                assertFalse("The merged text should be redacted", result.text.contains("4111"))
            } finally {
                pages.forEach(scanner::deleteCapture)
            }
        }
    }

    private fun syntheticFooter(): Bitmap {
        val bitmap = Bitmap.createBitmap(800, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.MONOSPACE
            textSize = 46f
        }
        canvas.drawText("DZIEKUJEMY", 30f, 110f, ink)
        return bitmap
    }

    private fun syntheticReceipt(): Bitmap {
        val bitmap = Bitmap.createBitmap(800, 450, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.MONOSPACE
            textSize = 46f
        }
        canvas.drawText("PARAGON TESTOWY", 30f, 85f, ink)
        canvas.drawText("KAUCJA          1,00", 30f, 170f, ink)
        canvas.drawText("DO ZAPŁATY    119,42", 30f, 255f, ink)
        canvas.drawText("CARD 4111 1111 1111 1111", 30f, 340f, ink)
        return bitmap
    }
}
