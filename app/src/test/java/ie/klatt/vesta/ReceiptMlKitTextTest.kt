package ie.klatt.vesta

import android.graphics.Point
import android.graphics.Rect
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
    fun holdsTextWithoutPositionAndRequestsReview() {
        val positioned = receiptTextFragment("SKLEP", Rect(10, 20, 90, 50), null, 200, 400)
        val unpositioned = receiptTextFragment("SUMA", null, null, 200, 400)
        val ordering = ReceiptLineOrdering.ordering(listOf(unpositioned, positioned), imageAspectRatio = 2.0)

        assertEquals(listOf("SKLEP", "SUMA"), ordering.lines.map(TextFragment::text))
        assertEquals(ReceiptTextBox.zero, ordering.lines.last().box)
        assertTrue(ordering.needsReview)
    }

    @Test
    fun testRecognizeOrdersAndRedactsBeforeShowing() = runTest {
        val fragments = listOf(
            TextFragment("4111111111111111", ReceiptTextBox(0.1, 0.2, 0.5, 0.02)),
            TextFragment("SKLEP", ReceiptTextBox(0.1, 0.9, 0.3, 0.02)),
        )
        val result = recognizeReceiptPages(listOf(fragments)) { ReceiptLineOrdering.ordering(it).toReceiptPageText() }

        assertEquals("SKLEP\n[REDACTED]", result.text)
    }
}
