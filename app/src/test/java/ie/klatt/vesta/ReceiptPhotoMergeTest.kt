package ie.klatt.vesta

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mirrors Vesta iOS ReceiptMultiPhotoVisionTests for photos without a geometric registration. */
class ReceiptPhotoMergeTest {
    @Test
    fun mixedRepeatedTextRunKeepsAllPurchasesAndRequestsReview() {
        val repeated = listOf("DRINK 9.95", "DRINK 9.95", "RICE 3.50")
        val first = listOf("SHOP") + repeated
        val second = repeated + "TOTAL 46.80"
        val result = merge(first, second)
        assertEquals((first + second).joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
    }

    @Test
    fun uniqueThreeLineAlignmentDropsRunOnceAndRequestsSoftReview() {
        val first = listOf("SHOP", "APPLE 1.25", "RICE 3.50", "DRINK 9.95")
        val second = listOf("apple  1,25", "RICE 3.50", "DRINK 9.95", "TOTAL 14.70")
        val result = merge(first, second)
        assertEquals((first + second.takeLast(1)).joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
        assertEquals(listOf(1), result.trimmedSeams)
    }

    @Test
    fun identicalPurchasesAtASeamAreRemovedButTheSeamIsReported() {
        // Three identical lines bought twice cannot be told apart from an overlap, as on iOS.
        val first = listOf("SHOP", "APPLE 1.25", "RICE 3.50", "DRINK 9.95")
        val second = listOf("APPLE 1.25", "RICE 3.50", "DRINK 9.95", "TOTAL 29.40")
        val result = merge(listOf("HEADER"), first, second)
        assertEquals((listOf("HEADER") + first + "TOTAL 29.40").joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
        assertEquals(listOf(2), result.trimmedSeams)
    }

    @Test
    fun uniqueBoundaryRunAlsoAppearingInsideEitherPhotoIsPreserved() {
        val run = listOf("APPLE 1.25", "RICE 3.50", "DRINK 9.95")
        val cases = listOf(
            (run + "SHOP" + run) to (run + "TOTAL"),
            (listOf("SHOP") + run) to (run + "SUBTOTAL" + run),
        )
        for ((first, second) in cases) {
            val result = merge(first, second)
            assertEquals((first + second).joinToString("\n"), result.text)
            assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
        }
    }

    @Test
    fun amountOrTaxClassMismatchKeepsAllLinesAndAsksForReview() {
        val first = listOf("APPLES 1.30", "RICE 2.40 A", "BREAD 3.50")
        for (differentRice in listOf("RICE 2.41 A", "RICE 2.40 B")) {
            val second = listOf("APPLES 1.30", differentRice, "BREAD 3.50")
            val result = merge(first, second)
            assertEquals((first + second).joinToString("\n"), result.text)
            assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
        }
    }

    @Test
    fun twoMatchingRowsAreNeverRemoved() {
        val first = listOf("BREAD 1.00", "RICE 2.00", "MILK 3.00")
        val second = listOf("RICE 2.00", "MILK 3.00", "HAM 4.00")
        val result = merge(first, second)
        assertEquals((first + second).joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
    }

    @Test
    fun repeatOnlyOrAmbiguousPeriodicRunsAreNeverRemoved() {
        val sequences = listOf(
            List(4) { "DRINK 9.95" },
            listOf("DRINK 9.95", "RICE 2.00", "HAM 3.00", "DRINK 9.95", "RICE 2.00", "HAM 3.00"),
        )
        for (repeated in sequences) {
            val first = listOf("SHOP") + repeated
            val second = repeated + "THANK YOU"
            val result = merge(first, second)
            assertEquals((first + second).joinToString("\n"), result.text)
            assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
        }
    }

    @Test
    fun singlePhotoKeepsExactOrderingAndText() {
        val first = listOf("SHOP", "DRINK 9.95", "DRINK 9.95", "SUMA PLN 19.90")
        val result = merge(first)
        assertEquals(first.joinToString("\n"), result.text)
        assertNull(result.overlapReview)
    }

    @Test
    fun unpricedRunsDoNotAlignAndNoPhotosMakeNoText() {
        val first = listOf("SHOP", "THANK YOU", "SEE YOU", "AGAIN")
        val second = listOf("THANK YOU", "SEE YOU", "AGAIN", "BYE")
        assertEquals(ReceiptOverlapReview.Uncertain, merge(first, second).overlapReview)
        assertEquals(ReceiptPagesText("", null), merge())
    }

    @Test
    fun normalizesMinusSignsSpacingAndCurrencyBeforeAligning() {
        val first = listOf("SHOP", "DISCOUNT −1.00", "RICE 2.00 PLN", "HAM 3.00 C")
        val second = listOf("discount -1,00", "rice 2,00 pln", "ham  3,00 c", "TOTAL 4.00")
        val result = merge(first, second)
        assertEquals((first + "TOTAL 4.00").joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
    }

    @Test
    fun alignsALongerRunAndAnUncertainSeamOutranksAnEstimatedOne() {
        val middle = listOf("APPLES 1.10", "BREAD 2.10", "COFFEE 3.10", "DATES 4.10", "EGGS 5.10")
        val first = listOf("SHOP", "APPLES 1.10", "BREAD 2.10", "COFFEE 3.10", "DATES 4.10")
        val third = listOf("FLOUR 6.10", "TOTAL 21.50")
        val result = merge(first, middle, third)
        assertEquals((first + "EGGS 5.10" + third).joinToString("\n"), result.text)
        assertEquals(ReceiptOverlapReview.Uncertain, result.overlapReview)
        assertEquals(listOf(1), result.trimmedSeams)

        val estimatedAfterUncertain = merge(listOf("SHOP"), middle, middle.takeLast(3) + "TOTAL 15.50")
        assertEquals(ReceiptOverlapReview.Uncertain, estimatedAfterUncertain.overlapReview)
        assertEquals((listOf("SHOP") + middle + "TOTAL 15.50").joinToString("\n"), estimatedAfterUncertain.text)
    }

    @Test
    fun readsPagesInOrderSkipsBlankLinesAndRedactsTheMergedText() = runTest {
        val pages = mapOf(
            "first" to "SHOP\n\nCARD 4111 1111 1111 1111\nRICE 2.00\nHAM 3.00\nMILK 4.00",
            "second" to "RICE 2.00\nHAM 3.00\nMILK 4.00\nTOTAL 9.00",
        )
        val read = mutableListOf<String>()
        val result = recognizeReceiptPages(listOf("first", "second")) { page ->
            read += page
            ReceiptPageText(pages.getValue(page))
        }
        assertEquals(listOf("first", "second"), read)
        assertFalse(result.text.contains("4111"))
        assertTrue(result.text.startsWith("SHOP\nCARD "))
        assertTrue(result.text.endsWith("\nRICE 2.00\nHAM 3.00\nMILK 4.00\nTOTAL 9.00"))
        assertEquals(ReceiptOverlapReview.TextAlignment, result.overlapReview)
    }

    @Test
    fun priceReviewFromAnyPhotoSurvivesBothKindsOfSeam() = runTest {
        val shared = "RICE 2.00\nHAM 3.00\nMILK 4.00"
        val first = ReceiptPageText("SHOP\n$shared", needsReview = true)
        val aligned = ReceiptPageText("$shared\nTOTAL 9.00")
        val uncertain = ReceiptPageText("TOTAL 9.00", needsReview = true)

        val estimated = recognizeReceiptPages(listOf(first, aligned)) { it }
        val kept = recognizeReceiptPages(listOf(first.copy(needsReview = false), uncertain)) { it }

        assertEquals(ReceiptOverlapReview.TextAlignmentWithUnresolvedPrices, estimated.overlapReview)
        assertEquals(listOf(1), estimated.trimmedSeams)
        assertEquals(ReceiptOverlapReview.UncertainWithUnresolvedPrices, kept.overlapReview)
        assertEquals(emptyList<Int>(), kept.trimmedSeams)
    }

    @Test
    fun aBlankOrFailedPhotoStopsTheMergeAndIsReported() = runTest {
        val pages = mapOf("first" to "SHOP\nRICE 2.00", "second" to " \n", "fourth" to "TOTAL 2.00")
        val result = recognizeReceiptPages(listOf("first", "second", "third", "fourth")) { page ->
            ReceiptPageText(pages[page] ?: throw IOException("Unreadable fixture"))
        }
        assertEquals(ReceiptPagesText("", null, unreadablePages = listOf(1, 2)), result)
    }

    @Test
    fun aCancelledPageIsNotMistakenForAnUnreadableOne() = runTest {
        val failure = runCatching {
            recognizeReceiptPages(listOf("first")) { throw CancellationException("Stopped fixture") }
        }.exceptionOrNull()
        assertEquals("Stopped fixture", failure?.message)
    }

    @Test
    fun stopsReadingWhenCancelled() {
        val read = mutableListOf<String>()
        val failure = runCatching {
            runBlocking {
                val job = async(start = CoroutineStart.UNDISPATCHED) {
                    recognizeReceiptPages(listOf("first", "second")) { page ->
                        read += page
                        this@runBlocking.cancel()
                        ReceiptPageText("RICE 2.00")
                    }
                }
                job.await()
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(listOf("first"), read)
    }

    @Test
    fun stagingCapsAtEightAndIgnoresDuplicates() {
        val photos = (1..6).map { "photo-$it" }
        val first = ReceiptPhotoOrder<String>().adding(photos + "photo-1")
        assertEquals(photos, first.order.photos)
        assertTrue(first.rejected.isEmpty())
        assertEquals(2, first.order.remainingSlots)

        val second = first.order.adding(listOf("photo-6", "photo-7", "photo-8", "photo-9", "photo-10"))
        assertEquals(photos + "photo-7" + "photo-8", second.order.photos)
        assertEquals(listOf("photo-9", "photo-10"), second.rejected)
        assertTrue(second.order.isFull)
        assertEquals(listOf("photo-11"), second.order.adding(listOf("photo-11")).rejected)
        assertEquals(ReceiptPhotoOrder.MAX_PHOTOS, second.order.photos.size)
    }

    @Test
    fun stagingMovesAndRemovesPhotosWithinBounds() {
        val order = ReceiptPhotoOrder(listOf("a", "b", "c"))
        assertEquals(listOf("b", "a", "c"), order.moving("b", -1).photos)
        assertEquals(listOf("a", "c", "b"), order.moving("b", 1).photos)
        assertSame(order, order.moving("a", -1))
        assertSame(order, order.moving("c", 1))
        assertSame(order, order.moving("missing", 1))
        assertEquals(listOf("a", "c"), order.removing("b").photos)
        assertFalse(order.removing("b").isFull)
    }

    private fun merge(vararg pages: List<String>): ReceiptPagesText {
        val merger = ReceiptPageMerger()
        pages.forEach(merger::add)
        return merger.result()
    }
}
