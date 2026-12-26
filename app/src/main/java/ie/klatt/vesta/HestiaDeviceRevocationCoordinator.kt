package ie.klatt.vesta

import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Automatic self-revoke requests one queued bearer may cost hestia until the person opens the app again. */
internal const val HestiaRevocationBudget = 8

internal data class LinkedPairingAttempt(val actor: String, val marker: HestiaPairingAttempt)

/** An unreadable installed record, by its install and its exact bytes. */
internal data class CorruptInstalledTarget(val generation: String, val digest: String)

/** One bearer's durable revoke: what it has cost so far, and the local cleanup it still owes. */
internal data class HestiaRevocationEntry(
    val credential: HestiaDeviceCredential,
    val generation: UUID = UUID.randomUUID(),
    val charged: Int = 0,
    val reservation: UUID? = null,
    /** Hestia's final answer; only local cleanup is left. */
    val terminal: HestiaDeviceRevocation? = null,
    val installs: Set<String> = emptySet(),
    val corruptTargets: Set<CorruptInstalledTarget> = emptySet(),
    val pairing: Set<LinkedPairingAttempt> = emptySet(),
) {
    val sendable: Boolean get() = terminal == null && charged < HestiaRevocationBudget
}

/** One charge, on disk before its request is sent. */
internal data class HestiaRevocationReservation(val key: String, val entry: HestiaRevocationEntry) {
    fun matches(current: HestiaRevocationEntry): Boolean =
        entry.generation == current.generation && entry.reservation == current.reservation && entry.charged == current.charged
}

internal sealed interface HestiaRevocationOutcome {
    data class Terminal(val value: HestiaDeviceRevocation) : HestiaRevocationOutcome
    data object Refund : HestiaRevocationOutcome
    data object Charged : HestiaRevocationOutcome
}

/**
 * The whole queue as one pass over storage left it.
 *
 * @param retry something could not be read, written or cleaned up.
 * @param waiting a request or a replacement in this process still holds an entry.
 * @param pairingReady finished entries that only wait for their pairing marker to go.
 */
internal data class HestiaRevocationPass(
    val entries: Map<String, HestiaRevocationEntry> = emptyMap(),
    val retry: Boolean = false,
    val quarantined: Boolean = false,
    val waiting: Boolean = false,
    val pairingReady: Set<String> = emptySet(),
) {
    val runnable: Boolean get() = retry || entries.values.any { it.terminal != null || it.sendable }
    val settled: Boolean get() = !runnable && !quarantined && !waiting
}

/** A bearer this phone gave up. It stays registered until its revoke is on disk, so a retry cannot queue it twice. */
internal class HestiaRevocationHandoff(
    val credential: HestiaDeviceCredential,
    val pairing: LinkedPairingAttempt? = null,
    val terminal: HestiaDeviceRevocation? = null,
) {
    val id: UUID = UUID.randomUUID()
    var committed = false
}

/**
 * The only owner of automatic self-revokes in this process: start-up, foreground, the pairing controller and
 * WorkManager all send through [drain]. [lock] guards the local state and is never held across a request.
 */
internal class HestiaDeviceRevocationCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val lock = Any()
    internal val handoffs = linkedMapOf<UUID, HestiaRevocationHandoff>()
    /** Bearers whose replacement is under way, so recovery leaves their journals alone. */
    internal val replacementLeases = mutableSetOf<String>()
    /** Replies that could not be stored yet. */
    internal val outcomes = mutableMapOf<String, Pair<HestiaRevocationReservation, HestiaRevocationOutcome>>()
    /** Exhausted entries the person's return to the app gives a new budget, by entry generation. */
    internal val foregroundResets = mutableMapOf<String, UUID>()
    /** The install whose files this process has synced, so ordinary reads need not again. */
    internal var syncedInstall: String? = null
    internal var sendLease: HestiaRevocationReservation? = null
    /** Apart from [lock], which is held during storage work that the main thread must not wait for. */
    private val wakeLock = Any()
    private var wakeJob: Job? = null

    /**
     * The installed bearer last verified as not retired. [revision] dates checks, so an older one never unmasks.
     * [unreadable]: there is none because the last check could not read the disk, not because it was given up.
     * [masked] is the bearer that this is about, or null if it is not known.
     */
    internal data class Admission(
        val revision: Long = 0,
        val key: String? = null,
        val generation: String? = null,
        val unreadable: Boolean = false,
        val masked: String? = null,
    ) {
        val held: String? get() = key ?: masked

        fun admits(other: Admission): Boolean = key != null && key == other.key && generation == other.generation

        fun admitsExpiredProbe(other: Admission): Boolean = !other.unreadable && revision == other.revision
    }

    internal val admission = AtomicReference(Admission())

    /**
     * Masks [key], or whichever bearer is admitted, until a later check on disk admits one again.
     * [unreadable]: because the disk could not tell, not because the bearer was given up. One already given up stays so here,
     * and giving up one bearer says nothing about another.
     */
    fun invalidate(key: String? = null, unreadable: Boolean = false): Admission = admission.updateAndGet {
        val held = it.held
        when {
            key != null && key != held -> it.copy(revision = it.revision + 1)
            !unreadable -> Admission(it.revision + 1)
            held == null -> it.copy(revision = it.revision + 1)
            else -> Admission(it.revision + 1, unreadable = true, masked = held)
        }
    }

    /** Sends each entry at most once. A caller that is cancelled still settles the request it started. */
    suspend fun drain(store: HestiaDeviceCredentialStore, api: HestiaDeviceExchangeApi): HestiaRevocationPass {
        val attempted = mutableSetOf<String>()
        while (true) {
            val pass = store.reconcileRevocations()
            val key = pass.entries.entries.firstOrNull { it.key !in attempted && it.value.sendable }?.key ?: return pass
            attempted += key
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val reservation = store.reserveRevocation(key) ?: return@withContext
                store.completeRevocation(reservation, send(api, reservation.entry.credential))
            }
        }
    }

    private suspend fun send(api: HestiaDeviceExchangeApi, credential: HestiaDeviceCredential): HestiaRevocationOutcome = try {
        HestiaRevocationOutcome.Terminal(api.revoke(credential, automatic = true))
    } catch (_: HestiaUnsentRequestFailure) {
        HestiaRevocationOutcome.Refund
    } catch (failure: HestiaDeviceRequestFailure) {
        if (failure.status in 500..599 || failure.status == 408 || failure.status == 429) {
            HestiaRevocationOutcome.Refund
        } else {
            HestiaRevocationOutcome.Charged
        }
    } catch (_: Exception) {
        // The request may have arrived.
        HestiaRevocationOutcome.Charged
    }

    /** Keeps trying to schedule the worker, with backoff, while anything is owed. */
    fun wake(store: HestiaDeviceCredentialStore, schedule: suspend () -> Unit) = synchronized(wakeLock) {
        if (wakeJob?.isActive == true) return@synchronized
        wakeJob = scope.launch {
            var wait = FirstWakeMillis
            while (true) {
                delay(wait)
                wait = (wait * 2).coerceAtMost(MaxWakeMillis)
                try {
                    if (store.reconcileRevocations().let { it.runnable || it.waiting }) schedule()
                    return@launch
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The next round tries again.
                }
            }
        }
    }

    /** The worker is scheduled, so it retries from here. */
    fun scheduled() = synchronized(wakeLock) {
        wakeJob?.cancel()
        wakeJob = null
    }

    companion object {
        private const val FirstWakeMillis = 1_000L
        private const val MaxWakeMillis = 60_000L
        private val shared = mutableMapOf<File, HestiaDeviceRevocationCoordinator>()

        /** One per storage directory, however many stores open it. */
        fun of(directory: File): HestiaDeviceRevocationCoordinator = synchronized(shared) {
            shared.getOrPut(directory.absoluteFile.normalize()) { HestiaDeviceRevocationCoordinator() }
        }
    }
}
