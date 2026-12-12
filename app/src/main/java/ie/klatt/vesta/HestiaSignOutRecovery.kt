package ie.klatt.vesta

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What a sign-out still owes on this phone. It needs no key to write or read, so a locked vault neither blocks the
 * sign-out nor loses the rest of it.
 */
internal data class HestiaOwedSignOut(
    /** Digest of the installed token's record: one installed later differs, so it is never revoked for this. */
    val device: String?,
    /** A token of this server is not being left. */
    val deviceKeep: HestiaOrigin?,
    /** The away intent, home, fence and alerts may still have to go. */
    val local: Boolean,
    /** Those of this server stay, and then only those of [accounts] go. Null for a sign-out of everything. */
    val keep: HestiaOrigin?,
    /** [alarmAccountKey] of the accounts known to be left. */
    val accounts: Set<String>,
)

private const val RecoveryTimeoutMillis = 30_000L

/** The app, which finishes a sign-out that an earlier process could not. */
internal interface HestiaSignOutHost {
    /** @return false when it has to be tried again. */
    suspend fun recoverSignOut(): Boolean
}

/**
 * Finishes the device's part of a sign-out, at a start or from the revoke worker, with no Activity and perhaps a
 * locked vault. The view model finishes the login's part.
 *
 * Each of the two steps reads what is owed and acts on it in one go, under the lock of the store that holds it. A
 * sign-in settles both first, so whenever it comes, nothing of the new login is recorded or cleared.
 *
 * @return false when the sign-out could not be read, recorded or settled. A token that a locked vault still holds
 *   back keeps the revoke queue incomplete instead.
 */
internal suspend fun recoverHestiaSignOut(
    sessions: HestiaInstallationSessionStore,
    devices: HestiaDeviceCredentialStore,
    away: () -> AlarmPresenceCoordinator,
    alerts: () -> AlarmPushCoordinator,
): Boolean {
    if (!sessions.recordPendingSignOut(devices::recordPendingSignOut)) return false
    if (devices.owedSignOut()?.local != true) return true
    return withContext(Dispatchers.Main.immediate) {
        devices.applyLocalSignOut { it.endOnThisPhone(away(), alerts()) }
    }
}

/** Ends the away intent, home and alerts that belong to who left. */
internal fun HestiaOwedSignOut.endOnThisPhone(away: AlarmPresenceCoordinator?, alerts: AlarmPushCoordinator?) {
    if (keep == null || away?.belongsToAny(accounts) == true) away?.onSignedOut()
    alerts?.endSignedOut(this)
}

/** For the revoke worker: one that takes too long, or fails as locked storage does, is tried again. */
internal suspend fun HestiaSignOutHost.recoverSignOutInTime(): Boolean = try {
    withTimeoutOrNull(RecoveryTimeoutMillis) { recoverSignOut() } == true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
