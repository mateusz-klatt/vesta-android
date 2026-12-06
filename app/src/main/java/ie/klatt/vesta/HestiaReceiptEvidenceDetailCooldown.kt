package ie.klatt.vesta

import java.time.Instant

/**
 * Cooldowns for the evidence detail after a 429, one per device session, like iOS's
 * `ReceiptEvidenceDetailCooldown`. The read asks 0.82.0 and, only when that contract is rejected, 0.74.0; a 429 on
 * either attempt is recorded here and never downgrades further. The pairing controller owns them, so closing and
 * reopening Receipts cannot retry before Hestia's deadline. A 429 is recorded where the response is first mapped,
 * before any stale-screen filtering. Entries are keyed by origin, the device credential and the login's session id
 * and read and written by exact key, so a late 429 from a superseded login or credential lands under its own dead
 * key and never moves the current deadline. Expired entries are evicted on access, the map holds at most
 * [MaximumEntries], and sign-out, a rebind and an unpair that detached the credential clear it.
 */
internal class HestiaReceiptEvidenceDetailCooldown(
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val wallClock: () -> Instant = Instant::now,
) {
    internal data class Key(
        val origin: HestiaOrigin,
        val actor: String,
        val ownerKey: String,
        val tokenId: String,
        val sessionId: Long,
    )

    // Insertion order: the oldest entry goes first once the map is full.
    private val deadlines = LinkedHashMap<Key, Long>()

    /** The seconds left before [key] may read the evidence detail again, or null when it may read it now. */
    @Synchronized
    fun remainingSeconds(key: Key): Double? {
        val now = monotonicNanos()
        evictExpired(now)
        val deadline = deadlines[key] ?: return null
        return (deadline - now) / NanosPerSecond
    }

    /** Records Hestia's `Retry-After` ([DefaultRetryAfterSeconds] when missing, at most [MaximumRetryAfterSeconds]). */
    @Synchronized
    fun record(retryAfter: String?, key: Key) {
        val now = monotonicNanos()
        val seconds = (HestiaQrLoginApi.retryAfter(retryAfter, wallClock()) ?: DefaultRetryAfterSeconds)
            .coerceIn(0.0, MaximumRetryAfterSeconds)
        evictExpired(now)
        deadlines.remove(key)
        deadlines[key] = now + (seconds * NanosPerSecond).toLong()
        val iterator = deadlines.keys.iterator()
        while (deadlines.size > MaximumEntries) {
            iterator.next()
            iterator.remove()
        }
    }

    @Synchronized
    fun clear() {
        deadlines.clear()
    }

    @Synchronized
    internal fun entries(): Int = deadlines.size

    private fun evictExpired(now: Long) {
        deadlines.values.removeAll { it - now <= 0 }
    }

    companion object {
        const val MaximumEntries = 8

        /** Hestia's device read limit is 30 requests a minute, so its `Retry-After` never exceeds that window. */
        const val DefaultRetryAfterSeconds = 60.0
        const val MaximumRetryAfterSeconds = 120.0
        private const val NanosPerSecond = 1_000_000_000.0
    }
}
