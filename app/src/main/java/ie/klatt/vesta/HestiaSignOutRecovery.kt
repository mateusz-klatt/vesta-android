package ie.klatt.vesta

import java.io.IOException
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
    return withContext(Dispatchers.Main.immediate) { devices.endOwedSignOut(away(), alerts()) }
}

/** How many sign-ins this process has applied. Main thread only, like everything that a login turns on. */
internal object HestiaSignIns {
    var applied = 0L
}

/**
 * Ends the away intent, home and alerts that a sign-out still owes, if any. Call it on the main thread, which does
 * not wait for storage.
 *
 * A sign-in settles the record first and is then applied here in one step. So if none was applied since before the
 * record was read, nothing on this phone is a later login's yet.
 *
 * @return false when it has to be tried again.
 */
internal suspend fun HestiaDeviceCredentialStore.endOwedSignOut(
    away: AlarmPresenceCoordinator?,
    alerts: AlarmPushCoordinator?,
): Boolean {
    val signIns = HestiaSignIns.applied
    val owed = owedSignOut()?.takeIf { it.local } ?: return true
    if (HestiaSignIns.applied != signIns) return false
    if (owed.keep == null || away?.belongsToAny(owed.accounts) == true) away?.onSignedOut()
    alerts?.endSignedOut(owed)
    return settleLocalSignOut(owed)
}

/** Whether a sign-out that this phone has recorded, but perhaps not finished, ends the alerts that [alerts] describes. */
internal fun signOutEndsAlerts(
    sessions: HestiaInstallationSessionStore,
    devices: HestiaDeviceCredentialStore,
    alerts: AlarmPushPreferences,
): Boolean = try {
    // In this order, as the intent goes only once the rest is recorded.
    val pending = sessions.peekSignOut()?.takeUnless { it.loginOnly }
        ?.let { HestiaOwedSignOut(device = null, deviceKeep = it.keep, local = true, keep = it.keep, accounts = emptySet()) }
    listOfNotNull(pending, devices.peekOwedSignOut()?.takeIf { it.local }).any(alerts::endWith)
} catch (_: IOException) {
    // Not known to be anyone's who left: a missed alarm is worse than one too many.
    false
}

/** For the revoke worker: one that takes too long, or fails as locked storage does, is tried again. */
internal suspend fun HestiaSignOutHost.recoverSignOutInTime(): Boolean = try {
    withTimeoutOrNull(RecoveryTimeoutMillis) { recoverSignOut() } == true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
