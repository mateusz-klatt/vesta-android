package ie.klatt.vesta

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lets one full-size receipt bitmap exist at a time, across pages, scans and retries.
 * Cancelling a caller stops it waiting, but the next page starts only after the
 * previous recognition has finished and released its bitmap.
 */
internal class ReceiptOcrQueue {
    private val mutex = Mutex()

    /** [start] decodes one page and returns its recognition, which completes after the bitmap is released. */
    suspend fun <T> read(start: suspend () -> Deferred<T>): T = mutex.withLock {
        currentCoroutineContext().ensureActive()
        // Once decoding begins, the lock is held until the bitmap is released, even if the caller
        // is cancelled after the model accepted the bitmap but before its completion was returned.
        val recognition = withContext(NonCancellable) { start().also { it.join() } }
        currentCoroutineContext().ensureActive()
        recognition.await()
    }
}
