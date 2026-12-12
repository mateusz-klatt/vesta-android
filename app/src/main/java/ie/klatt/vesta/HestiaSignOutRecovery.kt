package ie.klatt.vesta

import java.util.concurrent.atomic.AtomicLong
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

/**
 * Counts the sign-ins of this process. A recovery that a sign-in has overtaken neither records nor clears anything
 * more, so what that login turns on is safe, and neither ever waits for the other.
 */
internal val HestiaSignIns = AtomicLong()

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
 * @return false when the sign-out could not be read or recorded, or a sign-in overtook this. A token that a locked vault still holds back keeps
 *   the revoke queue incomplete instead.
 */
internal suspend fun recoverHestiaSignOut(
    sessions: HestiaInstallationSessionStore,
    devices: HestiaDeviceCredentialStore,
    away: () -> AlarmPresenceCoordinator,
    alerts: () -> AlarmPushCoordinator,
): Boolean {
    val signIns = HestiaSignIns.get()
    val isCurrent = { HestiaSignIns.get() == signIns }
    when (val pending = sessions.readSignOutIntent()) {
        is HestiaInstallationSessionRead.PendingSignOut -> {
            val saved = (sessions.readForSignOut() as? HestiaInstallationSessionRead.Found)?.session
            val accounts = pending.keep?.let { keep ->
                devices.accountsElsewhere(keep) +
                    listOfNotNull(saved?.takeIf { it.origin != keep }?.let { alarmAccountKey(it.origin, it.user) })
            }
            if (!devices.recordSignOut(pending.keep, accounts.orEmpty(), isCurrent)) return false
        }
        HestiaInstallationSessionRead.Unavailable -> return false
        else -> Unit
    }
    val owed = devices.owedSignOut() ?: return true
    if (!owed.local) return true
    val cleared = withContext(Dispatchers.Main.immediate) {
        // A login is applied on this thread too, so it comes wholly before or after.
        if (!isCurrent()) return@withContext false
        if (owed.keep == null || away().belongsToAny(owed.accounts)) away().onSignedOut()
        alerts().endSignedOut(owed)
        true
    }
    return cleared && devices.settleLocalSignOut()
}

/** For the revoke worker: one that takes too long, or fails as locked storage does, is tried again. */
internal suspend fun HestiaSignOutHost.recoverSignOutInTime(): Boolean = try {
    withTimeoutOrNull(RecoveryTimeoutMillis) { recoverSignOut() } == true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
