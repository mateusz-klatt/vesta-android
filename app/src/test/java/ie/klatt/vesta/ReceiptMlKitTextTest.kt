package ie.klatt.vesta

import android.graphics.Point
import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = ReceiptEditorTestApplication::class)
class ReceiptMlKitTextTest {
    @Test
    fun convertsPixelBoundsAndUpperEdgeToVisionCoordinates() {
        val fragment = receiptTextFragment(
            "MLEKO",
            Rect(20, 40, 100, 89),
            arrayOf(Point(20, 40), Point(100, 48), Point(98, 89), Point(20, 80)),
            imageWidth = 200,
            imageHeight = 400,
        )

        assertEquals(ReceiptTextBox(0.10, 0.7775, 0.40, 0.1225), fragment.box)
        assertEquals(-0.05, checkNotNull(fragment.rowSlope), 1e-12)
    }

    @Test
    fun usesCornerBoundsAndOmitsSlopeAtVisionWidthCutoff() {
        val fragment = receiptTextFragment(
            "SOK",
            null,
            arrayOf(Point(0, 100), Point(20, 102), Point(18, 123), Point(-2, 121)),
            imageWidth = 200,
            imageHeight = 400,
        )

        assertEquals(ReceiptTextBox(-0.01, 0.6925, 0.11, 0.0575), fragment.box)
        assertNull(fragment.rowSlope)
    }

    @Test
    fun holdsTextWhenEitherImageDimensionIsNonPositive() {
        val dimensions = listOf(-200 to 400, 200 to -400, 0 to 400, 200 to 0)
        for ((width, height) in dimensions) {
            val fragment = receiptTextFragment("SKLEP", Rect(), null, width, height)
            assertTrue("Unexpected finite box for $width × $height", !fragment.hasFiniteBox)
            assertTrue(fragment.box.x.isNaN())
            assertTrue(fragment.box.y.isNaN())
        }
    }

    @Test
    fun holdsTextWithoutPositionAndRequestsReview() {
        val positioned = receiptTextFragment("SKLEP", Rect(10, 20, 90, 50), null, 200, 400)
        val unpositioned = receiptTextFragment("SUMA", null, null, 200, 400)
        val ordering = ReceiptLineOrdering.ordering(listOf(unpositioned, positioned), imageAspectRatio = 2.0)

        assertEquals(listOf("SKLEP", "SUMA"), ordering.lines.map(TextFragment::text))
        assertEquals(ReceiptTextBox.zero, ordering.lines.last().box)
        assertTrue(ordering.needsReview)
    }

    @Test
    fun ordersShuffledMlKitBlocksAndLinesOnATallReceiptBeforeRedaction() = runTest {
        val recognized = Text("Raw OCR order", listOf(
            block(line("4111111111111111", 25, 300, 150), line("3,49 A", 170, 41, 50)),
            block(line("MLEKO", 25, 41, 60), line("SKLEP", 25, 40, 60)),
        ))

        // The tall-image scale keeps the two rows one pixel apart in separate bands.
        val page = recognized.orderedReceiptText(width = 250, height = 1000)
        val result = recognizeReceiptPages(listOf(recognized)) { it.orderedReceiptText(width = 250, height = 1000) }

        assertEquals("SKLEP\nMLEKO 3,49 A\n4111111111111111", page.text)
        assertEquals("SKLEP\nMLEKO 3,49 A\n[REDACTED]", result.text)
    }

    private fun block(vararg lines: Text.Line): Text.TextBlock =
        Text.TextBlock("Raw block order", Rect(), emptyList<Point>(), "pl", null, lines.toList())

    private fun line(text: String, x: Int, y: Int, width: Int): Text.Line =
        Text.Line(text, Rect(x, y, x + width, y + 1), emptyList<Point>(), "pl", null, emptyList<Text.Element>(), 1f, 0f)
}
