package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptOcrQueueTest {
    @Test
    fun aRetryDecodesOnlyAfterTheCancelledRecognitionReleasedItsBitmap() = runTest {
        val queue = ReceiptOcrQueue()
        val events = mutableListOf<String>()
        val firstRecognition = CompletableDeferred<String>()
        val cancelled = async {
            queue.read {
                events += "decode first"
                firstRecognition
            }
        }
        runCurrent()
        cancelled.cancel()
        val retry = async {
            queue.read {
                events += "decode retry"
                CompletableDeferred("Retry text")
            }
        }
        runCurrent()
        assertEquals(listOf("decode first"), events)

        // The model finishes reading the abandoned bitmap and releases it.
        events += "release first"
        firstRecognition.complete("Abandoned text")
        assertEquals("Retry text", retry.await())
        assertEquals(listOf("decode first", "release first", "decode retry"), events)
        assertTrue(runCatching { cancelled.await() }.exceptionOrNull() is CancellationException)
    }
}
