package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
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

    @Test
    fun cancellingAfterTheModelAcceptedTheBitmapStillHoldsTheQueue() = runTest {
        val queue = ReceiptOcrQueue()
        val events = mutableListOf<String>()
        val firstRecognition = CompletableDeferred<String>()
        lateinit var caller: Job
        caller = launch {
            queue.read<String> {
                events += "first accepted"
                // Cancellation lands before the completion handle reaches the queue.
                caller.cancel()
                yield()
                firstRecognition
            }
        }
        runCurrent()
        val retry = async {
            queue.read {
                events += "decode retry"
                CompletableDeferred("Retry text")
            }
        }
        runCurrent()
        assertTrue(caller.isCancelled)
        assertEquals(listOf("first accepted"), events)

        events += "release first"
        firstRecognition.complete("Abandoned text")
        assertEquals("Retry text", retry.await())
        assertEquals(listOf("first accepted", "release first", "decode retry"), events)
    }

    @Test
    fun aCancelledCallerDoesNotStartDecoding() = runTest {
        val queue = ReceiptOcrQueue()
        val blocker = CompletableDeferred<String>()
        val first = async { queue.read { blocker } }
        runCurrent()
        val waiting = async { queue.read<String> { error("A cancelled caller must not decode") } }
        runCurrent()
        waiting.cancel()
        blocker.complete("First text")
        assertEquals("First text", first.await())
        assertTrue(runCatching { waiting.await() }.exceptionOrNull() is CancellationException)
    }
}
