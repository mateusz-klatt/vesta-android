package ie.klatt.vesta

import androidx.annotation.MainThread
import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class HestiaDevicePairingProblem { Storage, Occupied, ExchangeUncertain, RequestRejected }

/** Why Hestia refused the capability check, so the pairing screen can offer recovery instead of closing. */
internal enum class HestiaDevicePairingDenial { SignInRequired, Forbidden }

/** The device slot Hestia refused at its active-device limit, shown like iOS ReceiptDeviceLimitDetails. */
internal data class HestiaDeviceLimit(val deviceName: String, val tokenId: String?, val isOwner: Boolean)

internal data class HestiaDevicePairingState(
    val ui: HestiaDevicePairingUi? = null,
    val canPair: Boolean = false,
    val problem: HestiaDevicePairingProblem? = null,
    val canResetAttempt: Boolean = false,
    val canReviewReceipts: Boolean = false,
    val canSubmitReceipt: Boolean = false,
    val canReadNativeBudget: Boolean = false,
    /** A server probe for this binding is in flight. */
    val isChecking: Boolean = false,
    /** The server answered but has no native device exchange, so this app cannot pair with it. */
    val requiresUpdate: Boolean = false,
    val deviceLimit: HestiaDeviceLimit? = null,
    /** Hestia refused the capability check; pairing stays disabled. */
    val denial: HestiaDevicePairingDenial? = null,
)

internal class HestiaPairedDeviceAccess(
    val credential: HestiaDeviceCredential,
    val authorization: HestiaDeviceAuthorization,
    val generation: Long,
    /** The login this access belongs to: a new sign-in, even with the same credential, gets a new one. */
    val sessionId: Long = 0,
) {
    val grants: Set<String> get() = authorization.receiptGrants(credential)
}

@MainThread
internal class HestiaDevicePairingController(
    private val scope: CoroutineScope,
    private val store: HestiaDeviceCredentialStore,
    private val attemptStore: HestiaDevicePairingAttemptStore,
    private val api: HestiaDeviceExchangeApi = HestiaDeviceExchangeApi(),
    private val deviceName: String = "Vesta Android",
    /** Evidence-detail cooldowns for the 0.82.0 read and its 0.74.0 fallback; they outlive the Receipts screen but not the binding. */
    val evidenceDetailCooldown: HestiaReceiptEvidenceDetailCooldown = HestiaReceiptEvidenceDetailCooldown(),
) {
    private val mutableState = MutableStateFlow(HestiaDevicePairingState())
    val state = mutableState.asStateFlow()

    private var binding: Binding? = null
    private var probe: Job? = null
    private var generation = 0L
    private val mutations = mutableSetOf<CredentialScope>()

    fun bind(session: HestiaSession?): Boolean {
        if (binding?.session === session) return false
        probe?.cancel()
        // Sign-out and a new login start without the old session's cooldowns.
        evidenceDetailCooldown.clear()
        binding = session?.let { Binding(it, ++generation) }
        mutableState.value = HestiaDevicePairingState()
        refresh()
        return true
    }

    fun refresh(onUnavailable: (() -> Unit)? = null, onVerified: (() -> Unit)? = null) {
        val current = binding
        if (current == null || current.key in mutations) {
            onUnavailable?.invoke()
            return
        }
        probe?.cancel()
        current.authorization = null
        current.generation = ++generation
        mutableState.value = HestiaDevicePairingState(isChecking = true)
        probe = scope.launch {
            var legacy = false
            var denial: HestiaDevicePairingDenial? = null
            val authorization = try {
                api.probe(current.session) { binding === current }.also { legacy = it == null }
            } catch (failure: HestiaFailure) {
                denial = when (failure.kind) {
                    HestiaFailureKind.Unauthorized -> HestiaDevicePairingDenial.SignInRequired
                    HestiaFailureKind.Forbidden -> HestiaDevicePairingDenial.Forbidden
                    else -> null
                }
                null
            } catch (failure: HestiaDeviceRequestFailure) {
                denial = when (failure.status) {
                    401 -> HestiaDevicePairingDenial.SignInRequired
                    403 -> HestiaDevicePairingDenial.Forbidden
                    else -> null
                }
                null
            }
            if (binding !== current) return@launch
            if (authorization == null) {
                mutableState.value = HestiaDevicePairingState(requiresUpdate = legacy, denial = denial)
                onUnavailable?.invoke()
                return@launch
            }
            current.authorization = authorization
            current.needsSignIn = false
            current.grantsStale = false
            current.message = null
            restore(current)
            if (binding === current) retryPendingRevocations(current)
            if (binding === current) widenDelegated(current, authorization)
            // A superseded probe must not clear the spinner of the refresh that replaced it.
            if (probe === currentCoroutineContext()[Job] && binding === current) {
                current.attempt = readAttempt(current)
                publish(current)
                if (currentCoroutineContext().isActive) onVerified?.invoke()
            }
        }
    }

    fun receiptInboxAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canReviewReceipts) binding?.pairedAccess() else null

    fun receiptSubmissionAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canSubmitReceipt) binding?.pairedAccess() else null

    fun nativeBudgetAccess(): HestiaPairedDeviceAccess? =
        if (state.value.canReadNativeBudget) binding?.pairedAccess() else null

    fun pair() {
        val current = binding ?: return
        val authorization = current.authorization?.takeIf { it.canPairDevice } ?: return
        if (!mutableState.value.canPair) return
        mutate(current) {
            // Acquire the lease without a cancellation gap that could leak the open lock.
            when (val start = withContext(NonCancellable) {
                attemptStore.start(current.session.origin, current.session.user)
            }) {
                is HestiaPairingAttemptStart.Started -> start.lease.use { lease ->
                    currentCoroutineContext().ensureActive()
                    val readiness = store.availability(verifyWritable = true)
                    if (binding !== current || readiness != HestiaDeviceCredentialAvailability.Empty) {
                        current.problem = readiness.problem()
                        clearAttempt(lease)
                    } else {
                        exchange(current, authorization, lease)
                    }
                }
                HestiaPairingAttemptStart.Pending -> current.problem = HestiaDevicePairingProblem.ExchangeUncertain
                HestiaPairingAttemptStart.Unavailable -> current.problem = HestiaDevicePairingProblem.Storage
            }
            current.attempt = readAttempt(current)
        }
    }

    fun resetUncertainPairingAfterConfirmation() {
        val current = binding ?: return
        val expected = (current.attempt as? HestiaPairingAttemptRead.Pending)?.attempt ?: return
        if (!mutableState.value.canResetAttempt || mutations.isNotEmpty()) return
        mutate(current) {
            if (binding !== current || current.authorization?.canPairDevice != true) return@mutate
            val owned = current.ownedCredential
            // A widen marker names the token already in use. Clearing it does not touch that token.
            if (owned != null && expected.matches(owned.tokenId)) {
                attemptStore.clearIfIdle(current.session.origin, current.session.user, expected)
                current.attempt = readAttempt(current)
                return@mutate
            }
            val availability = store.availability()
            if (availability == HestiaDeviceCredentialAvailability.Empty) {
                attemptStore.clearIfIdle(current.session.origin, current.session.user, expected)
            } else {
                current.problem = availability.problem()
            }
            current.attempt = readAttempt(current)
        }
    }

    fun unpair() {
        val current = binding ?: return
        val credential = current.ownedCredential ?: return
        if (current.authorization == null) return
        mutate(current) {
            val attempt = readAttempt(current)
            current.attempt = attempt
            if (binding !== current || attempt == HestiaPairingAttemptRead.Unavailable ||
                (attempt is HestiaPairingAttemptRead.Pending && attempt.inFlight)
            ) {
                return@mutate
            }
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
                        // The credential may still be installed, so its cooldown stays too.
                        current.problem = HestiaDevicePairingProblem.Storage
                    } else {
                        evidenceDetailCooldown.clear()
                        restore(current)
                    }
                }
            }
        }
    }

    private suspend fun exchange(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        lease: HestiaPairingAttemptLease,
    ) {
        val result = try {
            api.exchange(authorization, deviceName) { binding === current }
        } catch (failure: HestiaDeviceRequestFailure) {
            when (failure.status) {
                // Only Hestia's exact limit refusal is known to precede the insert. Any other status may
                // come from an intermediary after a commit, so its marker waits for a confirmed reset.
                401 -> current.needsSignIn = true
                408 -> Unit
                409 -> if (failure.code == HestiaDeviceExchangeApi.DeviceLimitReached) {
                    current.deviceLimit = HestiaDeviceLimit(deviceName, null, authorization.pairsOwnSlot)
                    clearAttempt(lease)
                }
                // Hestia withdrew the grant after the capability check (budget_forbidden). Nothing is sent
                // again, even after a confirmed reset, until a fresh check of capabilities succeeds.
                403 -> {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                    current.grantsStale = true
                }
                in 400..499 -> current.problem = HestiaDevicePairingProblem.RequestRejected
            }
            current.message = if (failure.status == 403) R.string.hestia_control_forbidden else failure.redirectMessage()
            return
        } catch (failure: HestiaFailure) {
            current.message = failure.messageResource()
            return
        }
        withContext(NonCancellable) {
            when (result) {
                is HestiaDeviceExchangeResult.Issued -> install(current, result.credential, lease)
                is HestiaDeviceExchangeResult.RejectedIssuance -> {
                    current.problem = HestiaDevicePairingProblem.RequestRejected
                    settleUnused(result.credential, lease)
                }
                is HestiaDeviceExchangeResult.Superseded -> settleUnused(result.credential, lease)
            }
        }
    }

    /**
     * A delegated token cannot gain permissions through `prior_token`. The attempt marker names the
     * token already installed, before the fresh exchange, and that bearer stays active until the
     * replacement is stored. The exchange itself ignores cancellation so a minted bearer still comes
     * back as [HestiaDeviceExchangeResult.Superseded] and is revoked. The HTTPS call timeout bounds
     * the wait. A failed revoke stays queued for the next refresh.
     */
    private suspend fun widenDelegated(current: Binding, authorization: HestiaDeviceAuthorization) {
        val existing = current.ownedCredential ?: return
        if (current.key in mutations) return
        val live = authorization.delegatedCeiling(existing) ?: return
        if (current.declinedWidenGrants == live) return
        val generation = current.generation
        val started = withContext(NonCancellable) {
            attemptStore.start(current.session.origin, current.session.user)
        }
        val lease = when (started) {
            is HestiaPairingAttemptStart.Started -> started.lease
            HestiaPairingAttemptStart.Pending, HestiaPairingAttemptStart.Unavailable -> {
                if (binding === current) current.attempt = readAttempt(current)
                return
            }
        }
        // refresh() cancels this probe. The POST has to be a sibling of that job, or the
        // cancellation drops the minted bearer and releases the lease before it can be revoked.
        var handedOff = false
        try {
            if (!currentCoroutineContext().isActive) {
                clearAttempt(lease)
                return
            }
            // Name the installed token. An uncertain marker must not lock that token out, and a
            // later probe clears it once the lock is free.
            if (!lease.recordVerifiedSlot(existing.tokenId)) {
                current.problem = HestiaDevicePairingProblem.Storage
                clearAttempt(lease)
                return
            }
            handedOff = true
            // Undispatched so an immediate refusal is settled before this probe publishes.
            // httpDone stays false while the POST itself is parked, so this probe can publish and a
            // refresh can run. Once a reply, timeout, or transport failure exists, settlement is
            // joined before that publish.
            var httpDone = false
            val exchangeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val result = try {
                        // NonCancellable so a probe refresh cannot drop a minted bearer. The call
                        // timeout still bounds the wait and leaves a Superseded result to revoke.
                        withContext(NonCancellable) {
                            withTimeoutOrNull(WidenCallTimeoutMillis) {
                                api.exchange(authorization, deviceName, prior = null) {
                                    binding === current && current.generation == generation
                                }
                            }
                        }
                    } catch (_: CancellationException) {
                        // The call had not returned a bearer. Keep the installed-token marker.
                        httpDone = true
                        return@launch
                    } catch (failure: HestiaDeviceRequestFailure) {
                        httpDone = true
                        // A 4xx is a definite pre-insert refusal, even when this probe is no longer current.
                        if (failure.status in 400..499) {
                            clearAttempt(lease)
                            if (binding === current && failure.status == 409 &&
                                failure.code == HestiaDeviceExchangeApi.DeviceLimitReached
                            ) {
                                current.declinedWidenGrants = live
                                current.deviceLimit = HestiaDeviceLimit(deviceName, null, authorization.pairsOwnSlot)
                            }
                        }
                        return@launch
                    } catch (_: HestiaFailure) {
                        httpDone = true
                        return@launch
                    }
                    httpDone = true
                    if (result == null) return@launch
                    withContext(NonCancellable) {
                        settleWidened(current, authorization, existing, live, generation, result, lease)
                    }
                } finally {
                    lease.close()
                    withContext(NonCancellable) {
                        if (binding === current) {
                            current.attempt = readAttempt(current)
                            val newerProbe = probe?.takeIf { it.isActive && it !== currentCoroutineContext()[Job] }
                            publish(current, checking = mutableState.value.isChecking && newerProbe != null)
                        }
                    }
                }
            }
            if (httpDone) exchangeJob.join()
        } finally {
            if (!handedOff) lease.close()
            // A refresh may already have published while this lease was held. Publish the cleanup
            // anyway, and leave the spinner up only when a newer probe is still running.
            withContext(NonCancellable) {
                if (binding === current) {
                    current.attempt = readAttempt(current)
                    val newerProbe = probe?.takeIf { it !== currentCoroutineContext()[Job] && it.isActive }
                    publish(current, checking = newerProbe != null)
                }
            }
        }
    }

    private suspend fun settleWidened(
        current: Binding,
        authorization: HestiaDeviceAuthorization,
        existing: HestiaDeviceCredential,
        live: Set<String>,
        generation: Long,
        result: HestiaDeviceExchangeResult,
        lease: HestiaPairingAttemptLease,
    ) {
        val credential = when (result) {
            is HestiaDeviceExchangeResult.Issued -> result.credential
            is HestiaDeviceExchangeResult.RejectedIssuance -> result.credential
            is HestiaDeviceExchangeResult.Superseded -> result.credential
        }
        // The bearer is durable before any further await, so a crash can still revoke it.
        // Leave the installed token's marker in place when the queue itself cannot be written.
        if (!store.enqueueRevocation(credential)) {
            if (binding === current && current.generation == generation) {
                current.problem = HestiaDevicePairingProblem.Storage
            }
            return
        }
        val stillCurrent = binding === current && current.generation == generation
        val install = result is HestiaDeviceExchangeResult.Issued && stillCurrent &&
            current.permits(credential) && !authorization.needsDelegatedWiden(credential)
        if (!install) {
            if (stillCurrent && result !is HestiaDeviceExchangeResult.Superseded) {
                current.declinedWidenGrants = live
            }
            abandonWidened(credential, lease)
            return
        }
        if (!store.enqueueRevocation(existing)) {
            current.problem = HestiaDevicePairingProblem.Storage
            abandonWidened(credential, lease)
            return
        }
        // The previous bearer is queued, so the marker is no longer the crash record.
        lease.clear()
        when (store.replaceIfCurrent(existing, credential)) {
            HestiaDeviceCredentialSave.Saved, HestiaDeviceCredentialSave.AlreadyInstalled -> {
                if (binding === current && current.generation == generation) {
                    current.ownedCredential = credential
                    current.declinedWidenGrants = null
                    current.deviceLimit = null
                }
                // The replacement is stored, so it is no longer an orphan. The previous bearer is.
                store.dropRevocation(credential)
                revokeAndForget(existing)
            }
            HestiaDeviceCredentialSave.DifferentCredential -> {
                revokeAndForget(existing)
                abandonWidened(credential, lease)
            }
            HestiaDeviceCredentialSave.Unavailable -> {
                if (binding === current && current.generation == generation) {
                    current.problem = HestiaDevicePairingProblem.Storage
                }
                // The previous bearer could not be confirmed, so it stays put. The unused one is revoked.
                store.dropRevocation(existing)
                abandonWidened(credential, lease)
            }
        }
    }

    /**
     * Revoke a token this exchange will not keep. Once it is queued, the marker can go: the queue
     * is already crash-safe. A failed enqueue leaves the installed token's marker untouched.
     */
    private suspend fun abandonWidened(credential: HestiaDeviceCredential, lease: HestiaPairingAttemptLease) {
        if (!store.enqueueRevocation(credential)) return
        lease.clear()
        revokeAndForget(credential)
    }

    private suspend fun revokeAndForget(credential: HestiaDeviceCredential): Boolean {
        val revoked = revokeQuietly(credential)
        if (revoked) store.dropRevocation(credential)
        return revoked
    }

    private suspend fun retryPendingRevocations(current: Binding) {
        val pending = store.pendingRevocations()
        if (pending.isEmpty()) return
        // A read failure must not revoke: the installed bearer might be the one in the queue.
        val stored = when (val read = store.read(current.session.origin, current.session.user)) {
            is HestiaDeviceCredentialRead.Found -> read.credential
            HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable -> return
            HestiaDeviceCredentialRead.Missing -> null
        }
        var revokedOne = false
        for (credential in pending) {
            if (binding !== current) return
            if (stored != null && stored.matchesBearer(credential)) {
                store.dropRevocation(credential)
                continue
            }
            val revoked = withContext(NonCancellable) { revokeQuietly(credential) }
            if (revoked) {
                store.dropRevocation(credential)
                revokedOne = true
            }
        }
        if (revokedOne && binding === current && store.pendingRevocations().isEmpty()) {
            clearUnmatchedWidenAttempt(current)
        }
    }

    /** An id-only widen marker has done its job once every orphaned bearer is gone. */
    private suspend fun clearUnmatchedWidenAttempt(current: Binding) {
        val pending = readAttempt(current) as? HestiaPairingAttemptRead.Pending ?: return
        val active = current.ownedCredential
        if (pending.inFlight || (active != null && pending.attempt.matches(active.tokenId))) return
        attemptStore.clearIfIdle(current.session.origin, current.session.user, pending.attempt)
        if (binding === current) current.attempt = readAttempt(current)
    }

    private suspend fun revokeQuietly(credential: HestiaDeviceCredential): Boolean = try {
        api.revoke(credential)
        true
    } catch (_: HestiaFailure) {
        false
    } catch (_: HestiaDeviceRequestFailure) {
        false
    }

    private suspend fun install(
        current: Binding,
        credential: HestiaDeviceCredential,
        lease: HestiaPairingAttemptLease,
    ) {
        if (binding !== current || !current.permits(credential)) {
            if (binding === current) current.problem = HestiaDevicePairingProblem.RequestRejected
            settleUnused(credential, lease)
            return
        }
        if (!lease.recordVerifiedSlot(credential.tokenId)) {
            current.problem = HestiaDevicePairingProblem.Storage
            settleUnused(credential, lease)
            return
        }
        when (store.saveIfEmpty(credential)) {
            HestiaDeviceCredentialSave.Saved -> {
                if (binding === current) {
                    current.ownedCredential = credential
                    current.deviceLimit = null
                    lease.clear()
                } else {
                    settleUnused(credential, lease, clearStored = true)
                }
            }
            HestiaDeviceCredentialSave.AlreadyInstalled -> {
                if (binding === current) {
                    current.ownedCredential = credential
                    current.deviceLimit = null
                }
                lease.clear()
            }
            HestiaDeviceCredentialSave.DifferentCredential -> {
                current.problem = HestiaDevicePairingProblem.Occupied
                settleUnused(credential, lease)
            }
            HestiaDeviceCredentialSave.Unavailable -> {
                current.problem = HestiaDevicePairingProblem.Storage
                settleUnused(credential, lease, clearStored = true)
            }
        }
    }

    private suspend fun settleUnused(
        credential: HestiaDeviceCredential,
        lease: HestiaPairingAttemptLease,
        clearStored: Boolean = false,
    ) {
        // A failed revoke, or loss of the reply, must not look like a completed install.
        if (!lease.requireManualRecovery()) return
        try {
            api.revoke(credential)
        } catch (_: HestiaFailure) {
            return
        } catch (_: HestiaDeviceRequestFailure) {
            return
        }
        if (!clearStored || store.clearIfCurrent(credential) != HestiaDeviceCredentialRemoval.Unavailable) {
            lease.clear()
        }
    }

    private suspend fun clearAttempt(lease: HestiaPairingAttemptLease) {
        withContext(NonCancellable) { lease.clear() }
    }

    private suspend fun restore(current: Binding) {
        current.ownedCredential = null
        current.problem = when (val record = store.read(current.session.origin, current.session.user)) {
            is HestiaDeviceCredentialRead.Found -> if (current.owns(record.credential)) {
                // Receipt grants govern use and issuance. This record remains revocable by its owner.
                current.ownedCredential = record.credential
                null
            } else {
                HestiaDevicePairingProblem.Occupied
            }
            HestiaDeviceCredentialRead.Missing -> store.availability().problem()
            HestiaDeviceCredentialRead.Corrupt, HestiaDeviceCredentialRead.Unavailable ->
                HestiaDevicePairingProblem.Storage
        }
        current.attempt = readAttempt(current)
        val marker = (current.attempt as? HestiaPairingAttemptRead.Pending)?.attempt
        val credential = current.ownedCredential
        if (binding === current && marker != null && credential != null && marker.matches(credential.tokenId)) {
            attemptStore.clearIfIdle(current.session.origin, current.session.user, marker)
            current.attempt = readAttempt(current)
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

    private suspend fun readAttempt(current: Binding): HestiaPairingAttemptRead =
        attemptStore.read(current.session.origin, current.session.user)

    private fun publish(current: Binding, checking: Boolean = false) {
        if (binding !== current) return
        val authorization = current.authorization ?: return
        val paired = current.ownedCredential != null
        if (!paired && !authorization.canPairDevice) {
            mutableState.value = HestiaDevicePairingState()
            return
        }
        val status = if (paired) HestiaDevicePairingStatus.Paired else HestiaDevicePairingStatus.NotPaired
        val busy = current.key in mutations
        val pendingAttempt = current.attempt as? HestiaPairingAttemptRead.Pending
        val guardsInstalledToken = pendingAttempt != null &&
            current.ownedCredential?.let { pendingAttempt.attempt.matches(it.tokenId) } == true
        val problem = when (current.attempt) {
            HestiaPairingAttemptRead.Missing -> current.problem
            HestiaPairingAttemptRead.Unavailable -> HestiaDevicePairingProblem.Storage
            is HestiaPairingAttemptRead.Pending ->
                if (guardsInstalledToken) current.problem else HestiaDevicePairingProblem.ExchangeUncertain
        }
        val canRecover = current.problem == null || current.problem == HestiaDevicePairingProblem.RequestRejected
        val deviceAccess = current.pairedAccess()
        mutableState.value = HestiaDevicePairingState(
            ui = HestiaDevicePairingUi(
                status = status,
                isBusy = busy,
                needsSignIn = current.needsSignIn,
                // In-place rotation invalidates the old bearer on the server before the local write.
                canPairAgain = false,
                message = current.message,
                accessGeneration = current.generation,
                budgetOnly = !authorization.canAddReceipt && authorization.canReadBudget,
                includesBudget = deviceAccess?.let { authorization.allowsBudget(it.credential) } == true,
            ),
            canPair = authorization.canPairDevice && !paired && !busy && !current.needsSignIn && problem == null &&
                !current.grantsStale,
            problem = problem,
            canResetAttempt = authorization.canPairDevice && !busy && !current.needsSignIn &&
                !current.grantsStale && canRecover && pendingAttempt?.inFlight == false &&
                (!paired || guardsInstalledToken),
            canReviewReceipts = deviceAccess?.grants?.containsAll(ReceiptReviewPermissions) == true,
            canSubmitReceipt = deviceAccess?.grants?.contains(ReceiptAdd) == true,
            canReadNativeBudget = deviceAccess?.let { it.authorization.allowsBudget(it.credential) } == true,
            isChecking = checking,
            deviceLimit = current.deviceLimit,
        )
    }

    private fun Binding.pairedAccess(): HestiaPairedDeviceAccess? {
        if (key in mutations || needsSignIn) return null
        val credential = ownedCredential ?: return null
        val pending = attempt as? HestiaPairingAttemptRead.Pending
        val guardsInstalled = pending?.attempt?.matches(credential.tokenId) == true
        if (attempt != HestiaPairingAttemptRead.Missing && !guardsInstalled) return null
        val verifiedAuthorization = authorization ?: return null
        return HestiaPairedDeviceAccess(credential, verifiedAuthorization, generation, sessionId)
    }

    private class Binding(val session: HestiaSession, var generation: Long) {
        /** Fixed for the binding's life, unlike [generation], which each refresh advances. */
        val sessionId = generation
        val key = CredentialScope(session.origin, session.user)
        var authorization: HestiaDeviceAuthorization? = null
        var ownedCredential: HestiaDeviceCredential? = null
        var attempt: HestiaPairingAttemptRead = HestiaPairingAttemptRead.Unavailable
        var problem: HestiaDevicePairingProblem? = null
        var needsSignIn = false
        var deviceLimit: HestiaDeviceLimit? = null
        /** Hestia denied an exchange under these grants; they must be checked again before any retry. */
        var grantsStale = false

        /**
         * A fresh delegated exchange already failed to cover these grants. The same ceiling must not mint
         * another token on the next refresh.
         */
        var declinedWidenGrants: Set<String>? = null
        @StringRes var message: Int? = null

        fun owns(candidate: HestiaDeviceCredential): Boolean =
            candidate.origin == session.origin && candidate.actor == session.user && candidate.token != session.bearerToken

        fun permits(candidate: HestiaDeviceCredential): Boolean =
            owns(candidate) && authorization?.let {
                it.admits(candidate) && (ReceiptAdd in it.receiptGrants(candidate) || it.allowsBudget(candidate))
            } == true
    }

    private data class CredentialScope(val origin: HestiaOrigin, val actor: String)

    private companion object {
        const val ReceiptAdd = "budget.receipts.add"
        val ReceiptReviewPermissions = setOf(ReceiptAdd, "budget.receipts.view", "budget.receipts.edit")

        /** Same bound as the HTTPS client's call timeout, so a parked widen cannot outlive the POST. */
        const val WidenCallTimeoutMillis = 10_000L
    }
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
