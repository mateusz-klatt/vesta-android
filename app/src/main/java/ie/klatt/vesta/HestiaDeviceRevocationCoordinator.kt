package ie.klatt.vesta

import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val HestiaRevocationBudget = 8

internal data class LinkedPairingAttempt(val actor: String, val marker: HestiaPairingAttempt)
internal data class CorruptInstalledTarget(val generation: String, val digest: String)

internal data class HestiaRevocationEntry(
    val credential: HestiaDeviceCredential,
    val generation: UUID = UUID.randomUUID(),
    val charged: Int = 0,
    val reservation: UUID? = null,
    val terminal: HestiaDeviceRevocation? = null,
    val installs: Set<String> = emptySet(),
    val corruptTargets: Set<CorruptInstalledTarget> = emptySet(),
    val pairing: Set<LinkedPairingAttempt> = emptySet(),
)

internal data class HestiaRevocationReservation(val key: String, val entry: HestiaRevocationEntry) {
    fun matches(current: HestiaRevocationEntry): Boolean =
        entry.generation == current.generation && entry.reservation == current.reservation && entry.charged == current.charged
}

internal sealed interface HestiaRevocationOutcome {
    data class Terminal(val value: HestiaDeviceRevocation) : HestiaRevocationOutcome
    data object Refund : HestiaRevocationOutcome
    data object Charged : HestiaRevocationOutcome
}

internal data class HestiaRevocationPass(
    val entries: Map<String, HestiaRevocationEntry> = emptyMap(),
    val retry: Boolean = false,
    val quarantined: Boolean = false,
    val waiting: Boolean = false,
) {
    val runnable: Boolean get() = retry || entries.values.any { it.terminal != null || it.charged < HestiaRevocationBudget }
    val settled: Boolean get() = !runnable && !quarantined && !waiting
}

internal class HestiaRevocationHandoff(
    val credential: HestiaDeviceCredential,
    var pairing: LinkedPairingAttempt?,
    val terminal: HestiaDeviceRevocation? = null,
    var recoverPairing: (suspend () -> LinkedPairingAttempt?)? = null,
) {
    val id = UUID.randomUUID()
    var committed = false
}

internal class HestiaDeviceRevocationCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val lock = Any()
    internal val handoffs = linkedMapOf<UUID, HestiaRevocationHandoff>()
    internal val replacementLeases = mutableSetOf<String>()
    internal val outcomes = mutableMapOf<String, Pair<HestiaRevocationReservation, HestiaRevocationOutcome>>()
    internal val foregroundResets = mutableMapOf<String, UUID>()
    internal var sendLease: HestiaRevocationReservation? = null

    internal data class Admission(val revision: Long = 0, val key: String? = null, val generation: String? = null)
    internal val admission = AtomicReference(Admission())
    private var schedulerRunning = false

    fun invalidate(key: String? = null) {
        admission.updateAndGet {
            if (key == null || it.key == key || it.key == null) Admission(it.revision + 1)
            else it.copy(revision = it.revision + 1)
        }
    }

    suspend fun drain(store: HestiaDeviceCredentialStore, api: HestiaDeviceExchangeApi): HestiaRevocationPass {
        val attempted = mutableSetOf<String>()
        while (true) {
            val pass = store.reconcileRevocations()
            val key = pass.entries.entries.firstOrNull {
                it.key !in attempted && it.value.terminal == null && it.value.charged < HestiaRevocationBudget
            }?.key ?: return pass
            attempted += key
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val reservation = store.reserveRevocation(key) ?: return@withContext
                val outcome = try {
                    HestiaRevocationOutcome.Terminal(api.revoke(reservation.entry.credential, automatic = true))
                } catch (_: HestiaProvenPreSendFailure) {
                    HestiaRevocationOutcome.Refund
                } catch (failure: HestiaDeviceRequestFailure) {
                    if (failure.status in 500..599 || failure.status == 408 || failure.status == 429) {
                        HestiaRevocationOutcome.Refund
                    } else {
                        HestiaRevocationOutcome.Charged
                    }
                } catch (_: HestiaFailure) {
                    HestiaRevocationOutcome.Charged
                } catch (_: CancellationException) {
                    HestiaRevocationOutcome.Charged
                } catch (_: Exception) {
                    HestiaRevocationOutcome.Charged
                }
                store.completeRevocation(reservation, outcome)
            }
        }
    }

    fun wake(store: HestiaDeviceCredentialStore, schedule: suspend () -> Unit) {
        synchronized(lock) {
            if (schedulerRunning) return
            schedulerRunning = true
        }
        scope.launch {
            var wait = 1000L
            try {
                while (store.reconcileRevocations().let { it.runnable || it.waiting }) {
                    try {
                        schedule()
                        return@launch
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        delay(wait)
                        wait = (wait * 2).coerceAtMost(60_000)
                    }
                }
            } finally {
                synchronized(lock) { schedulerRunning = false }
            }
        }
    }
}
