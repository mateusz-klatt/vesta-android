package ie.klatt.vesta

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Serializes receipt bitmap lifetimes across pages, strips, scans and retries.
 * The next read starts after the previous recognition finishes and releases its bitmap.
 */
internal class ReceiptOcrQueue {
    private val mutex = Mutex()

    /** [start] decodes one input and returns its recognition, which completes after the bitmap is released. */
    suspend fun <T> read(start: suspend () -> Deferred<T>): T = mutex.withLock {
        currentCoroutineContext().ensureActive()
        // Once decoding begins, the lock is held until the bitmap is released, even if the caller
        // is cancelled after the model accepted the bitmap but before its completion was returned.
        val recognition = withContext(NonCancellable) { start().also { it.join() } }
        currentCoroutineContext().ensureActive()
        recognition.await()
    }
}
