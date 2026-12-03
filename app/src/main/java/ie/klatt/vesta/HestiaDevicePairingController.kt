package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class HestiaDevicePairingProblem { Storage, Occupied, ExchangeUncertain, RequestRejected }

internal data class HestiaDevicePairingState(
    val ui: HestiaDevicePairingUi? = null,
    val canPair: Boolean = false,
    val problem: HestiaDevicePairingProblem? = null,
)

@MainThread
internal class HestiaDevicePairingController(
    private val scope: CoroutineScope,
    private val store: HestiaDeviceCredentialStore,
    private val api: HestiaDeviceExchangeApi = HestiaDeviceExchangeApi(),
    private val deviceName: String = "Vesta Android",
) {
    private val mutableState = MutableStateFlow(HestiaDevicePairingState())
    val state = mutableState.asStateFlow()

    private var binding: Binding? = null
    private var probe: Job? = null
    private var generation = 0L
    private val mutations = mutableSetOf<CredentialScope>()
    private val uncertainMints = mutableSetOf<CredentialScope>()

    fun bind(session: HestiaSession?): Boolean {
        if (binding?.session === session) return false
        probe?.cancel()
        binding = session?.let { Binding(it, ++generation) }
        mutableState.value = HestiaDevicePairingState()
        refresh()
        return true
    }

    fun refresh() {
        val current = binding ?: return
        if (current.key in mutations) return
        probe?.cancel()
        current.authorization = null
        current.generation = ++generation
        mutableState.value = HestiaDevicePairingState()
        probe = scope.launch {
            val authorization = try {
                api.probe(current.session) { binding === current }
            } catch (_: HestiaFailure) {
                null
            } catch (_: HestiaDeviceRequestFailure) {
                null
            }
            if (binding !== current || authorization?.canAddReceipt != true) return@launch
            current.authorization = authorization
            current.needsSignIn = false
            current.message = null
            restore(current)
            publish(current)
        }
    }

    fun pair() {
        val current = binding ?: return
        val authorization = current.authorization ?: return
        if (!mutableState.value.canPair) return
        mutate(current) {
            val readiness = store.availability(verifyWritable = true)
            if (binding !== current) return@mutate
            if (readiness != HestiaDeviceCredentialAvailability.Empty) {
                current.problem = readiness.problem()
                return@mutate
            }
            exchange(current, authorization)
        }
    }

    fun unpair() {
        val current = binding ?: return
        val credential = current.credential ?: return
        if (current.authorization == null) return
        mutate(current) {
            try {
                api.revoke(credential)
            } catch (failure: HestiaDeviceRequestFailure) {
                current.message = failure.redirectMessage()
                current.problem = HestiaDevicePairingProblem.RequestRejected
                return@mutate
            } catch (failure: HestiaFailure) {
                current.message = failure.messageResource()
                current.problem = HestiaDevicePairingProblem.RequestRejected
                return@mutate
            }
            // The server acknowledged precisely this bearer. A new local bearer may already own the slot.
            withContext(NonCancellable) {
                val outcome = store.clearIfCurrent(credential)
                if (binding === current) {
                    if (outcome == HestiaDeviceCredentialRemoval.Unavailable) {
                        current.problem = HestiaDevicePairingProblem.Storage
                    } else {
                        restore(current)
                    }
                }
            }
        }
    }

    private suspend fun exchange(current: Binding, authorization: HestiaDeviceAuthorization) {
        val result = try {
            api.exchange(authorization, deviceName) { binding === current }
        } catch (failure: HestiaDeviceRequestFailure) {
            when (failure.status) {
                401 -> current.needsSignIn = true
                in 400..499 -> current.problem = HestiaDevicePairingProblem.RequestRejected
                else -> markUncertain(current)
            }
            current.message = failure.redirectMessage()
            return
        } catch (failure: HestiaFailure) {
            markUncertain(current)
            current.message = failure.messageResource()
            return
        }
        withContext(NonCancellable) {
            when (result) {
                is HestiaDeviceExchangeResult.Issued -> install(current, result.credential)
                is HestiaDeviceExchangeResult.Superseded -> settleUnused(current, result.credential)
            }
        }
    }

    private suspend fun install(current: Binding, credential: HestiaDeviceCredential) {
        if (binding !== current || !current.permits(credential)) {
            if (binding === current) current.problem = HestiaDevicePairingProblem.RequestRejected
            settleUnused(current, credential)
            return
        }
        when (store.saveIfEmpty(credential)) {
            HestiaDeviceCredentialSave.Saved -> {
                if (binding === current) {
                    current.credential = credential
                } else {
                    settleAndClear(current, credential)
                }
            }
            HestiaDeviceCredentialSave.AlreadyInstalled -> {
                if (binding === current) current.credential = credential
            }
            HestiaDeviceCredentialSave.DifferentCredential -> {
                current.problem = HestiaDevicePairingProblem.Occupied
                settleUnused(current, credential)
            }
            HestiaDeviceCredentialSave.Unavailable -> {
                current.problem = HestiaDevicePairingProblem.Storage
                settleAndClear(current, credential)
            }
        }
    }

    private suspend fun settleAndClear(current: Binding, credential: HestiaDeviceCredential) {
        // A storage error can occur after the move. Clear only the bearer the server acknowledged.
        if (settleUnused(current, credential) &&
            store.clearIfCurrent(credential) == HestiaDeviceCredentialRemoval.Unavailable
        ) {
            markUncertain(current)
        }
    }

    private suspend fun settleUnused(current: Binding, credential: HestiaDeviceCredential): Boolean = try {
        api.revoke(credential)
        true
    } catch (_: HestiaFailure) {
        markUncertain(current)
        false
    } catch (_: HestiaDeviceRequestFailure) {
        markUncertain(current)
        false
    }

    private suspend fun restore(current: Binding) {
        current.credential = null
        current.problem = when (val record = store.read(current.session.origin, current.session.user)) {
            is HestiaDeviceCredentialRead.Found -> if (current.permits(record.credential)) {
                current.credential = record.credential
                null
            } else {
                HestiaDevicePairingProblem.Occupied
            }
            HestiaDeviceCredentialRead.Missing -> store.availability().problem()
            HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                HestiaDevicePairingProblem.Storage
        }
    }

    private fun mutate(current: Binding, operation: suspend () -> Unit) {
        if (!mutations.add(current.key)) return
        current.message = null
        current.problem = null
        publish(current)
        scope.launch {
            try {
                if (binding === current) operation()
            } finally {
                mutations.remove(current.key)
                if (binding === current) publish(current)
                else if (binding?.key == current.key) refresh()
            }
        }
    }

    private fun markUncertain(current: Binding) {
        uncertainMints.add(current.key)
    }

    private fun publish(current: Binding) {
        if (binding !== current || current.authorization == null) return
        val paired = current.credential != null
        val status = if (paired) HestiaDevicePairingStatus.Paired else HestiaDevicePairingStatus.NotPaired
        val busy = current.key in mutations
        val problem = if (current.key in uncertainMints) {
            HestiaDevicePairingProblem.ExchangeUncertain
        } else {
            current.problem
        }
        mutableState.value = HestiaDevicePairingState(
            ui = HestiaDevicePairingUi(
                status = status,
                isBusy = busy,
                needsSignIn = current.needsSignIn,
                // In-place rotation invalidates the old bearer on the server before the local write.
                canPairAgain = false,
                message = current.message,
                accessGeneration = current.generation,
            ),
            canPair = !paired && !busy && !current.needsSignIn && problem == null,
            problem = problem,
        )
    }

    private class Binding(val session: HestiaSession, var generation: Long) {
        val key = CredentialScope(session.origin, session.user)
        var authorization: HestiaDeviceAuthorization? = null
        var credential: HestiaDeviceCredential? = null
        var problem: HestiaDevicePairingProblem? = null
        var needsSignIn = false
        @StringRes var message: Int? = null

        fun permits(candidate: HestiaDeviceCredential): Boolean =
            authorization?.let {
                it.admits(candidate) && "budget.receipts.add" in it.receiptGrants(candidate)
            } == true && candidate.token != session.bearerToken
    }

    private data class CredentialScope(val origin: HestiaOrigin, val actor: String)
}

private fun HestiaDeviceCredentialAvailability.problem(): HestiaDevicePairingProblem? = when (this) {
    HestiaDeviceCredentialAvailability.Empty -> null
    HestiaDeviceCredentialAvailability.Present -> HestiaDevicePairingProblem.Occupied
    HestiaDeviceCredentialAvailability.Unavailable -> HestiaDevicePairingProblem.Storage
}

@StringRes
private fun HestiaDeviceRequestFailure.redirectMessage(): Int? =
    R.string.hestia_redirect.takeIf { status in 300..399 }

@StringRes
private fun HestiaFailure.messageResource(): Int? = when (kind) {
    HestiaFailureKind.Redirect -> R.string.hestia_redirect
    HestiaFailureKind.Network -> R.string.hestia_network_unavailable
    HestiaFailureKind.InvalidResponse -> R.string.hestia_invalid_response
    else -> null
}
