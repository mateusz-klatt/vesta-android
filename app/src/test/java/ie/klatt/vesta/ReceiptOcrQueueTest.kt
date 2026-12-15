package ie.klatt.vesta

import com.google.android.gms.tasks.TaskCompletionSource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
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
    fun aFragmentExtractionErrorFailsTheReadAndReleasesTheQueue() = runTest {
        val queue = ReceiptOcrQueue()
        val recognition = TaskCompletionSource<String>()
        val error = AssertionError("Synthetic fragment extraction failure")
        val events = mutableListOf<String>()
        val fragments: Deferred<List<TextFragment>> = recognition.task.completeReceiptRead(releaseBitmap = { events += "release bitmap" }) {
            events += "extract fragments"
            throw error
        }
        val read = async { runCatching { queue.read { fragments } } }
        runCurrent()
        try {
            recognition.setResult("OCR text")
            assertTrue(fragments.isCompleted)
        } finally {
            if (!fragments.isCompleted) fragments.cancel()
        }

        val failure = read.await().exceptionOrNull()
        assertTrue(failure is AssertionError)
        assertEquals(error.message, failure?.message)
        assertEquals(listOf("release bitmap", "extract fragments"), events)
        val retry = ReceiptPageText("Retry text")
        assertEquals(retry, queue.read { CompletableDeferred(retry) })
    }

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
