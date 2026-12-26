package ie.klatt.vesta

import androidx.annotation.VisibleForTesting
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Hestia contract that first accepts `presence_opt_in` on device exchange. Presence reports themselves are unversioned. */
internal const val HestiaAlarmPresenceContract = "0.90.0"

internal const val HestiaAlarmPresencePath = "/api/alarm/presence"
internal const val HestiaPresenceReportPermission = "presence.report"

/** Geofence radius from the away-alarm spec. Coordinates never leave the device. */
internal const val AlarmHomeRadiusMeters = 150f

/** Short enough that the server's 24h staleness window stays fresh while the device is enrolled. */
internal const val AlarmPresenceRefreshHours = 6L

internal enum class AlarmPlace(val wire: String) {
    Home("home"),
    Away("away"),
}

/** A decoded presence value. Unknown future server values degrade instead of failing the call. */
internal enum class AlarmPresenceValue { Home, Away, Unknown }

/**
 * Device-only home. [toString] is redacted so a log or a crash report cannot record the coordinate.
 */
internal class AlarmHome private constructor(val latitude: Double, val longitude: Double) {
    override fun toString(): String = "AlarmHome"
    override fun equals(other: Any?): Boolean =
        other is AlarmHome && latitude == other.latitude && longitude == other.longitude

    override fun hashCode(): Int = 31 * latitude.hashCode() + longitude.hashCode()

    companion object {
        fun of(latitude: Double, longitude: Double): AlarmHome? {
            if (!latitude.isFinite() || !longitude.isFinite()) return null
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
            return AlarmHome(latitude, longitude)
        }
    }
}

/** @param account [alarmAccountKey] of the token's origin and actor; null only where no account is known. */
internal data class AlarmReporterCredential(
    val origin: HestiaOrigin,
    val token: String,
    val account: String? = null,
)

/**
 * The account the away-alarm intent and home belong to: a digest of the origin and actor, so the encrypted
 * record does not need to name either.
 */
internal fun alarmAccountKey(origin: HestiaOrigin, actor: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest("${origin.address}\n$actor".encodeToByteArray())
        .joinToString("") { "%02x".format(it) }

internal data class AlarmEnrollment(
    /** The persisted "Report when I'm away" intent. It survives unpair; logout and toggle off clear it. */
    val reporting: Boolean = false,
    val home: AlarmHome? = null,
    val lastPlace: AlarmPlace? = null,
    /** Toggle off still owes hestia a rotation without presence_opt_in, which unenrolls this device. */
    val withdrawPending: Boolean = false,
    /** Random geofence request id for [home]; a late event from an earlier home carries another id. */
    val homeId: String? = null,
    /** [alarmAccountKey] of the account that opted in. Another account on this phone starts clean. */
    val account: String? = null,
    /** Android boot on which this fence was registered and its place classified. */
    val fenceBoot: Int? = null,
    /** Digest of the device token that hestia takes no more reports from, until another token replaces it. */
    val refusedToken: String? = null,
    /** Digest of the device token this phone already tried to replace, by itself, with one that reports. */
    val replacedToken: String? = null,
    /** That replacement's outcome is unknown: a new token may exist. Nothing is minted again until this phone unpairs. */
    val enrollUnsettled: Boolean = false,
    /** [lastPlace] still has to reach hestia. A broadcast may end before its delivery job is stored. */
    val undelivered: Boolean = false,
    /** An unpair is revoking the token: nothing is watched, recorded or sent until it settles. */
    val unpairing: Boolean = false,
    /**
     * The person turned reporting on or set home, and no replacement has been sent since. Neither a launch nor a
     * refusal sets it, and a refusal clears it.
     */
    val enrollAsked: Boolean = false,
) {
    /** A manager removed this phone from the alarm. That also holds for a token that replaced the refused one. */
    val removed: Boolean get() = refusedToken != null && !enrollAsked
}

/**
 * Asked twice before a replacement: once, without side effects, before it starts, and again, to commit, right before
 * the request is sent.
 */
internal class AlarmEnrollmentGate(private val gate: (AlarmReporterCredential, Boolean) -> Boolean) {
    fun allows(bearer: AlarmReporterCredential): Boolean = gate(bearer, false)
    fun commit(bearer: AlarmReporterCredential): Boolean = gate(bearer, true)
}

/** How an attempt to replace a token that cannot report ended. */
internal enum class AlarmEnrollOutcome {
    /** Nothing was sent. */
    NotStarted,
    Installed,
    /** Hestia refused, or the new token was revoked: no unused device is left behind. */
    Refused,
    /** A new token may exist that this phone does not hold. */
    Unknown,
}

/**
 * What a clear keeps: the state of the pairing, not the home or the intent. A replacement whose outcome is unknown, or an
 * unpair in progress, outlives an opt-out.
 */
internal fun AlarmEnrollment.withoutReporting(): AlarmEnrollment = AlarmEnrollment(
    replacedToken = replacedToken,
    enrollUnsettled = enrollUnsettled,
    unpairing = unpairing,
)

internal interface AlarmEnrollmentStore {
    /** @return null while the record, which may hold an opt-in or an opt-out, cannot be read. */
    fun readOrNull(): AlarmEnrollment? = read()

    /** [readOrNull], or an empty record. */
    fun read(): AlarmEnrollment
    /** @return true when the new value was committed; false leaves the previous one in place. */
    fun update(block: (AlarmEnrollment) -> AlarmEnrollment): Boolean
}

internal class MemoryAlarmEnrollmentStore : AlarmEnrollmentStore {
    private val lock = Any()
    private var current = AlarmEnrollment()
    override fun read(): AlarmEnrollment = synchronized(lock) { current }
    override fun update(block: (AlarmEnrollment) -> AlarmEnrollment): Boolean {
        synchronized(lock) { current = block(current) }
        return true
    }
}

/** What the record could not be told, kept apart from it so that it outlives the process. */
internal interface AlarmClearGate {
    /** Held from a look at the gate to the write of the record that depends on it. */
    val lock: Any get() = this

    /** A clear is still owed, or whether one is cannot be read now. */
    val pending: Boolean

    /** The clear known to be owed. */
    fun intent(): AlarmClearIntent? = AlarmClearIntent.Clear.takeIf { pending }

    /** @return whether the next process is sure to read [pending]. */
    fun record(intent: AlarmClearIntent): Boolean = record(true)

    /** A fence known to be lost, which the record may still name. Home ids are never reused, so an old one is harmless. */
    val lostFence: String?

    /** Digest of a token hestia did not recognize. Both refusal and recovery must outlive a vault write failure. */
    var unrecognizedToken: String?

    /** @return whether the next process is sure to read [lostFence]. */
    fun recordLostFence(id: String?): Boolean

    /** @return whether the next process is sure to read [pending]. */
    fun record(pending: Boolean): Boolean
}

internal class MemoryAlarmClearGate : AlarmClearGate {
    override var pending = false
        private set
    override var lostFence: String? = null
        private set
    override var unrecognizedToken: String? = null

    override fun recordLostFence(id: String?): Boolean {
        lostFence = id
        return true
    }

    override fun record(pending: Boolean): Boolean {
        this.pending = pending
        return true
    }
}

internal enum class AlarmFenceResult { Registered, AccuracyOff, LocationOff, Failed }

internal interface AlarmGeofenceMonitor {
    /**
     * @return false when registration failed at once. Otherwise [onSettled] runs later on the main thread. Play
     * services refuses while Location Accuracy is off, so the next reconcile registers again.
     */
    fun replace(home: AlarmHome, requestId: String, onSettled: (AlarmFenceResult) -> Unit): Boolean
    fun clear()
}

internal interface AlarmRefreshScheduler {
    fun ensure()
    fun cancel()

    /** One delivery for a transition that woke the process before the app resolved its access. */
    fun deliverSoon()

    /** [deliverSoon] for a broadcast: returns once the job is stored. @return false if it may not have been. */
    suspend fun deliverSoonStored(): Boolean {
        deliverSoon()
        return true
    }

    /**
     * A delivery in a while, unless one is queued or running already: for the app's own report, whose process may die
     * before it is done.
     */
    fun backUpDelivery() {}

    /**
     * One reconcile, without waiting for the periodic refresh, after Play services dropped the fence while no
     * Activity was running. It registers again only while monitoring still holds. Returns once the job is stored.
     */
    suspend fun reconcileSoon() {}
}

internal fun interface AlarmLocator {
    suspend fun current(): AlarmHome?
}

/**
 * [Refused] is hestia's own code for a token it takes no more reports from: a manager removed the device from alarm
 * presence, or the token was revoked. A misconfigured hestia can return [Unrecognized] for a valid token.
 * [Replaced] confirms the token while another phone reports for the same person.
 */
internal enum class AlarmReportResult {
    Recorded, Degraded, Replaced, Rejected, Unrecognized, Refused, DeviceExpired, Retry, Skipped,
}

internal fun interface AlarmPresenceReporter {
    suspend fun report(
        credential: AlarmReporterCredential,
        place: AlarmPlace,
        isCurrent: () -> Boolean,
    ): AlarmReportResult
}

internal enum class AlarmPermissionPhase {
    Idle,
    FineRationale,
    RequestFine,
    AwaitingFine,
    BackgroundRationale,
    RequestBackground,
    AwaitingBackground,
    Ready,
    Denied,
}

internal enum class AlarmRepair { None, Pair, PairAgain, Expired }

internal data class AlarmPresenceUi(
    val visible: Boolean = false,
    /** The saved opt-in, which a fresh pairing uses. It stays on while this device cannot report, so it can be turned off. */
    val optedIn: Boolean = false,
    /** Opted in, and hestia has not refused this device's token. */
    val reporting: Boolean = false,
    val homeSaved: Boolean = false,
    val phase: AlarmPermissionPhase = AlarmPermissionPhase.Idle,
    val repair: AlarmRepair = AlarmRepair.None,
    val tokenUnrecognized: Boolean = false,
    /** Hestia rejected the last report itself, which pairing again would not change. */
    val reportRejected: Boolean = false,
    val savingHome: Boolean = false,
    val homeFailed: Boolean = false,
    /** Home is saved, but nothing watches it, so leaving goes unnoticed. */
    val homeUnwatched: Boolean = false,
    /** The token can't be read for now, so nothing is sent, while the place is still watched. */
    val pairingUnreadable: Boolean = false,
    /** The reason is that the phone's Location Accuracy is off. */
    val accuracyOff: Boolean = false,
    /** The phone's location settings hold the remedy. */
    val locationSettings: Boolean = false,
)

/**
 * Opt-in, geofence, and presence reports. The server only receives `home` or `away`.
 * A newer report cancels the previous one before it is sent.
 */
internal class AlarmPresenceCoordinator(
    private val store: AlarmEnrollmentStore,
    private val geofence: AlarmGeofenceMonitor,
    private val scheduler: AlarmRefreshScheduler,
    private val locator: AlarmLocator,
    private val reporter: AlarmPresenceReporter,
    private val scope: CoroutineScope,
    /** Stored device token with presence.report, for a process woken by a geofence or WorkManager. */
    private val headlessCredential: suspend () -> AlarmReporterCredential? = { null },
    private val locationGranted: () -> Boolean = { false },
    private val markCredentialExpired: suspend (AlarmReporterCredential) -> Unit = {},
    private val bootCount: () -> Int? = { null },
    private val clearGate: AlarmClearGate = MemoryAlarmClearGate(),
) {
    private val mutableUi = MutableStateFlow(AlarmPresenceUi())
    val ui = mutableUi.asStateFlow()

    private var allowed = false
    /** Set once the signed-in app reports access. Until then a background wake uses the stored token. */
    private var accessKnown = false
    /** The last look at the vault failed, so a token may be there. Any look that ends in an answer settles it. */
    private var credentialUnreadable = false
    private var paired = false
    /** While [accessKnown] is not set: the vault was read, and no token in it may report. A failed read says nothing. */
    private var tokenAbsent = false
    /** Known to have nothing to report with, so a fence or work left by an earlier process goes as well. */
    private val unpaired: Boolean get() = if (accessKnown) allowed && !paired else tokenAbsent
    private var locationReady = false
    private var credential: AlarmReporterCredential? = null
    private var expiredCredential: AlarmReporterCredential? = null
    /** The token hestia last refused a report from. Until another replaces it, this device counts as unable to report. */
    private var refusedCredential: AlarmReporterCredential? = null
    /** The token of the last report, if hestia rejected what the report said. */
    private var rejectedCredential: AlarmReporterCredential? = null
    private var deviceExpired = false
    private var reportGeneration = 0L
    private var homeGeneration = 0L
    private var credentialReadGeneration = 0L
    private var reportJob: Deferred<Boolean>? = null
    private var homeJob: Job? = null
    private var withdrawJob: Job? = null
    private var locatingPlaceJob: Job? = null
    private var savingHome = false
    /** The home id the geofence was last registered for in this process; null when none is registered. */
    private var installedHomeId: String? = null
    /**
     * How the last registration for this home failed; null when it succeeded or none was answered yet.
     * Kept until a registration succeeds, so the warning does not go away while the next one is pending.
     */
    private var fenceFailure: AlarmFenceResult? = null
    /** The person came back from the phone's settings while a registration was pending: if it fails, try once more. */
    private var retryFence = false
    /** Read once the gate can be, unless a fence was lost meanwhile. */
    private var lostFenceRead = false
    private var invalidatedFence: String? = null
        get() {
            if (!lostFenceRead && !clearGate.pending) invalidatedFence = clearGate.lostFence
            return field
        }
        set(value) {
            lostFenceRead = true
            field = value
        }
    /** The signed-in account, from the app; null until it is known. */
    private var account: String? = null
    /** Null until this process has settled it: an earlier one may have left the periodic work scheduled. */
    private var refreshScheduled: Boolean? = null

    /** A report found the token expired; the pairing controller re-reads it so Pair again is offered. */
    var onCredentialExpired: () -> Unit = {}

    /** A report confirmed hestia accepted this bearer. */
    var onTokenAccepted: (AlarmReporterCredential) -> Unit = {}

    /** A report met `device_token_invalid`, so the pairing controller can retry a saved ended prior once. */
    var onTokenInvalid: (AlarmReporterCredential) -> Unit = {}

    /** Runs whenever [reportingIntent] or [enrollmentReady] changes so pairing UI can re-publish. */
    var onPresenceReadinessChanged: () -> Unit = {}

    private var lastPublishedIntent: Boolean? = null
    private var lastPublishedReady: Boolean? = null

    /**
     * Drops presence on hestia: rotates a receipts/budget token without `presence_opt_in`, or revokes/clears a
     * presence-only token. @return true once presence withdrawal is settled or durably queued.
     */
    var withdrawPresence: (suspend () -> Boolean)? = null

    /**
     * Replaces a device token that cannot report with a fresh one that can. It asks its argument just before it
     * sends anything, and stops unless that agrees.
     */
    var enrollPresence: (suspend (begin: AlarmEnrollmentGate) -> AlarmEnrollOutcome)? = null
    private var enrolling = false

    /** This process recorded a place for this fence id, so the place is not from before an interruption. */
    private var observedFence: String? = null

    /** A clear of this process that storage refused. [clearGate] may remember it for the next one. */
    private var localClear: AlarmClearIntent? = null

    /** What storage says about the record, taken from one read: two could disagree. */
    private sealed interface RecordState {
        class Readable(val enrollment: AlarmEnrollment) : RecordState

        /** It may be anything, and nothing says that the person opted out: what is registered and scheduled stays. */
        data object Unreadable : RecordState

        /** Whatever is stored no longer counts, and nothing is watched or sent. */
        class ClearOwed(val intent: AlarmClearIntent) : RecordState
    }

    /** An [onAccess] or [onAccessUnresolved] that came while the record could not be read. */
    private class HeldAccess(val account: String?, val replay: () -> Unit) {
        var sessionEnded = false
    }

    /** Replayed in order once the record can be read. Only the latest answer for an account is kept. */
    private val heldAccess = ArrayDeque<HeldAccess>()

    /**
     * The person crossed the fence, or it was lost, while the record could not be read. Once it can be, the place in it
     * is dropped and a new fence observes again. A process that dies first needs no note: the next one trusts neither
     * the place nor the fence it finds.
     */
    private var missedEvent = false

    /** [reconcile] was due while the record could not be read. */
    private var reconcileOwed = false

    /** An unpair of this process failed, and the record may still say that it is under way. */
    private var unpairAbandoned = false

    /** A fence that no longer counts may still be registered. */
    private var fenceLeft = false

    /** The home id left by this process while monitoring is interrupted. An earlier process may have registered any other. */
    private var restingHomeId: String? = null

    private fun readRecord(): RecordState = synchronized(clearGate.lock) {
        val local = localClear
        when {
            local != null -> RecordState.ClearOwed(local)
            clearGate.pending -> clearGate.intent()?.let { RecordState.ClearOwed(it) } ?: RecordState.Unreadable
            else -> store.readOrNull()?.let { RecordState.Readable(it) } ?: RecordState.Unreadable
        }
    }

    private fun readEnrollment(): AlarmEnrollment? = (readRecord() as? RecordState.Readable)?.enrollment

    /** While the record is not [RecordState.Readable] it counts as empty, so nothing is sent. */
    private fun currentEnrollment(): AlarmEnrollment = synchronized(clearGate.lock) {
        readEnrollment() ?: store.read().withoutReporting()
    }

    /**
     * Every wake starts here. An owed clear is finished, and one that still cannot be leaves nothing watched or
     * scheduled. Once the record can be read, whatever came meanwhile is applied to it.
     */
    private fun settle(): RecordState {
        var record = readRecord()
        if (record is RecordState.ClearOwed) {
            stopMonitoring()
            finishClear()
            record = readRecord()
        }
        if (record !is RecordState.Readable) return record
        if (forgetAbandonedUnpair()) reconcileOwed = true
        val held = heldAccess.toList()
        heldAccess.clear()
        for (access in held) {
            access.replay()
            if (access.sessionEnded) onSessionEnded()
        }
        if (missedEvent || reconcileOwed) reconcile()
        return readRecord()
    }

    /** Unconditional: a fresh process has no record of what an earlier one registered. */
    private fun stopMonitoring() {
        geofence.clear()
        scheduler.cancel()
        installedHomeId = null
        fenceLeft = false
        refreshScheduled = false
    }

    /**
     * Crossings go unnoticed from here on, and an event that the fence queued before says nothing about what comes
     * after. So the place goes, and a fence registered later, maybe by another process, has a new id.
     */
    private fun clearFence() {
        if (installedHomeId == null && !fenceLeft) return
        observedFence = null
        // First, in case the process dies before the fence is gone: the old id no longer counts by then.
        invalidateFence()
        geofence.clear()
        installedHomeId = null
        fenceLeft = missedEvent
    }

    private fun AlarmEnrollment.withPairing(from: AlarmEnrollment) = copy(
        replacedToken = from.replacedToken,
        enrollUnsettled = from.enrollUnsettled,
        unpairing = from.unpairing,
    )

    /**
     * Every write goes through here. Only a write that settles the pairing ([pairing]: an enrollment attempt, or an
     * unpair) may change its state; any other keeps it as stored, even one that replaces the whole record.
     */
    private fun updateEnrollment(pairing: Boolean = false, block: (AlarmEnrollment) -> AlarmEnrollment): Boolean =
        synchronized(clearGate.lock) {
            if (readRecord() !is RecordState.Readable) return@synchronized false
            store.update { stored ->
                val next = block(stored)
                if (pairing) next else next.withPairing(stored)
            }
        }

    /** The old home goes first, and only then the note that it has to. */
    private fun finishClear(): Boolean = synchronized(clearGate.lock) {
        val record = readRecord()
        val intent = (record as? RecordState.ClearOwed)?.intent ?: return@synchronized record is RecordState.Readable
        val cleared = store.update { stored ->
            stored.withoutReporting().copy(
                // Turning reporting off and on again does not make hestia take this token's reports.
                refusedToken = stored.refusedToken.takeIf { intent != AlarmClearIntent.Clear },
                withdrawPending = intent == AlarmClearIntent.DisableAndWithdraw ||
                    (intent == AlarmClearIntent.Disable && stored.withdrawPending),
            )
        }
        if (!cleared) return@synchronized false
        if (intent == AlarmClearIntent.Clear && clearGate.unrecognizedToken != null) clearGate.unrecognizedToken = null
        localClear = null
        clearGate.record(false) && readRecord() is RecordState.Readable
    }

    /**
     * An enrolled device keeps `presence_opt_in` while this is on, even without location access. A record that cannot be
     * read does not say that the person opted out. If it turns out so, [onAccess] has the token withdrawn.
     */
    val reportingIntent: Boolean get() = mayReport()

    /** Hestia takes no more reports from this phone, and the person has not asked to bring it back since. */
    val removed: Boolean get() = currentEnrollment().removed

    /**
     * Whether a fresh token may enroll this device. One that can't report yet makes its person unknown, and then
     * Auto can't arm.
     */
    val enrollmentReady: Boolean
        get() = currentEnrollment().let { it.reporting && it.home != null && it.homeId != null } && locationGranted()

    /** Test hook that runs immediately before a report is eligible to hit the network. */
    @VisibleForTesting
    internal var beforeSend: suspend (Long) -> Unit = {}

    /**
     * @param grantKnown the capability check resolved, so a missing grant is a real loss of presence.report.
     * @param account [alarmAccountKey] of the signed-in session. An intent or home kept for another account
     *   on this phone is cleared, even on the same origin.
     * @param credentialUnreadable the token's vault could not be read, which is not the same as [paired] being false.
     */
    fun onAccess(
        allowed: Boolean,
        credential: AlarmReporterCredential?,
        paired: Boolean,
        grantKnown: Boolean = false,
        account: String? = null,
        deviceExpired: Boolean = false,
        credentialMissing: Boolean = false,
        credentialUnreadable: Boolean = false,
    ) {
        // An earlier answer for this account is out of date.
        if (heldAccess.lastOrNull()?.let { it.account == account } == true) heldAccess.removeLast()
        val stored = when (val record = settle()) {
            is RecordState.Readable -> record.enrollment
            // Nothing is cleared, withdrawn or enrolled for a record that could not be read.
            RecordState.Unreadable -> {
                heldAccess.addLast(HeldAccess(account) {
                    onAccess(
                        allowed, credential, paired, grantKnown, account, deviceExpired, credentialMissing, credentialUnreadable,
                    )
                })
                return
            }
            is RecordState.ClearOwed -> {
                heldAccess.clear()
                AlarmEnrollment()
            }
        }
        if (account != null) {
            this.account = account
            if (stored.account != null && stored.account != account) {
                clearEnrollment()
            } else if (stored.account == null && stored.reporting) {
                updateEnrollment { it.copy(account = account) }
            }
        }
        val couldSend = accessKnown && canSend()
        credentialReadGeneration++
        // A token that can't be read now may still be there: like in a process without the app, monitoring goes on, and
        // each wake tries to read it again.
        accessKnown = !credentialUnreadable
        tokenAbsent = false
        this.credentialUnreadable = credentialUnreadable
        credential?.let(::noteToken)
        this.allowed = allowed
        val matchedExpired = credential != null && credential == expiredCredential
        // An unreadable vault says nothing new about a token already known to have expired.
        this.deviceExpired = deviceExpired || matchedExpired ||
            (credentialUnreadable && this.deviceExpired && stored.account == account)
        if (!deviceExpired && !credentialUnreadable && !matchedExpired && (credential != null || (!paired && credentialMissing))) {
            expiredCredential = null
        }
        this.credential = credential.takeUnless { this.deviceExpired || it == refusedCredential }
        // A working token needs no replacement, so an earlier request is used up.
        if (this.credential != null && currentEnrollment().enrollAsked) updateEnrollment { it.copy(enrollAsked = false) }
        this.paired = paired
        // The app can resolve access without Settings ever opening, while an earlier process's geofence
        // is still live, so the location grant is read here rather than only on the Settings screen.
        locationReady = locationGranted()
        if (!allowed || this.deviceExpired) stopReports()
        // An unpair that revoked the token and then died: finish it, once the token is known to be gone.
        if (currentEnrollment().unpairing && !paired && credentialMissing) {
            onUnpaired()
            return
        }
        reconcile()
        if (!allowed && grantKnown && mayReport()) {
            clearEnrollment()
            return
        }
        deliverPendingIfNowSendable(couldSend)
        // Invariant: a presence token without the intent owes hestia withdrawal (rotation or self-revoke).
        // Also retries clearing an ended presence-only token whose opt-out withdrawal is pending.
        if ((this.credential != null || (this.deviceExpired && currentEnrollment().withdrawPending)) &&
            !mayReport() && !enabling()
        ) {
            if (this.credential != null && !currentEnrollment().withdrawPending) {
                updateEnrollment { it.copy(withdrawPending = true) }
            }
            withdraw()
        } else if (currentEnrollment().withdrawPending && !mayReport() &&
            this.credential == null && !this.deviceExpired && !credentialUnreadable && credentialMissing
        ) {
            updateEnrollment { it.copy(withdrawPending = false) }
        }
        enrollIfReady()
        redeliverOwed()
    }

    /** Whether the person is, or for all that storage can tell may be, opted in. */
    private fun mayReport(record: RecordState = readRecord()): Boolean = when (record) {
        is RecordState.Readable -> record.enrollment.reporting
        RecordState.Unreadable -> true
        is RecordState.ClearOwed -> false
    }

    /**
     * The capability check is running or found nothing out, so monitoring stays as it is. Another account's intent
     * and home still go.
     */
    fun onAccessUnresolved(account: String) {
        val owed = readRecord() is RecordState.ClearOwed
        val record = settle()
        if (record == RecordState.Unreadable) {
            // It changes nothing about an answer for the same account. Another account is told apart only later.
            if (heldAccess.lastOrNull()?.let { it.account == account } != true) {
                heldAccess.addLast(HeldAccess(account) { onAccessUnresolved(account) })
            }
            return
        }
        val known = listOfNotNull(this.account, (record as? RecordState.Readable)?.enrollment?.account)
        if (owed || known.any { it != account }) onAccess(false, null, paired = false, account = account)
    }

    /**
     * The app lost its session (a 401 or expiry), which is not a sign-out. The device token is independent of
     * the session, so the geofence, home and reports carry on, through the stored token as after a cold start.
     */
    fun onSessionEnded() {
        credentialReadGeneration++
        tokenAbsent = unpaired
        accessKnown = false
        heldAccess.lastOrNull()?.sessionEnded = true
    }

    fun onToggle(enabled: Boolean, fineGranted: Boolean, backgroundGranted: Boolean) {
        if (!enabled) {
            disable()
            return
        }
        settle()
        askToEnroll()
        when {
            fineGranted && backgroundGranted -> enableMonitoring()
            !fineGranted -> phase(AlarmPermissionPhase.FineRationale)
            else -> phase(AlarmPermissionPhase.BackgroundRationale)
        }
    }

    fun onRationaleContinue() {
        phase(when (mutableUi.value.phase) {
            AlarmPermissionPhase.FineRationale -> AlarmPermissionPhase.RequestFine
            AlarmPermissionPhase.BackgroundRationale -> AlarmPermissionPhase.RequestBackground
            else -> mutableUi.value.phase
        })
    }

    fun onRationaleDismiss() {
        if (mutableUi.value.phase == AlarmPermissionPhase.FineRationale ||
            mutableUi.value.phase == AlarmPermissionPhase.BackgroundRationale
        ) {
            phase(AlarmPermissionPhase.Idle)
        }
    }

    fun onPermissionLaunchStarted() {
        phase(when (mutableUi.value.phase) {
            AlarmPermissionPhase.RequestFine -> AlarmPermissionPhase.AwaitingFine
            AlarmPermissionPhase.RequestBackground -> AlarmPermissionPhase.AwaitingBackground
            else -> mutableUi.value.phase
        })
    }

    fun onFineResult(granted: Boolean, backgroundGranted: Boolean) {
        when {
            !granted -> phase(AlarmPermissionPhase.Denied)
            backgroundGranted -> enableMonitoring()
            else -> phase(AlarmPermissionPhase.BackgroundRationale)
        }
    }

    fun onBackgroundResult(granted: Boolean) {
        if (granted) enableMonitoring() else phase(AlarmPermissionPhase.Denied)
    }

    fun refreshPermissions(fineGranted: Boolean, backgroundGranted: Boolean) {
        val ready = fineGranted && backgroundGranted
        // Always show the hint for a missing grant, even when onAccess already recorded it as missing.
        if (!ready && currentEnrollment().reporting) phase(AlarmPermissionPhase.Denied)
        if (ready == locationReady) {
            // Back from the phone's settings, where Location Accuracy may have been turned on.
            if (mutableUi.value.homeUnwatched) {
                retryFence = installedHomeId != null
                reconcile()
            } else {
                notifyReadinessIfChanged()
            }
            return
        }
        val couldSend = canSend()
        locationReady = ready
        if (ready && currentEnrollment().reporting) phase(AlarmPermissionPhase.Ready)
        reconcile()
        deliverPendingIfNowSendable(couldSend)
        enrollIfReady()
    }

    fun setHomeHere() {
        val before = settle()
        if (!locationReady || !allowed) return
        when (before) {
            is RecordState.Readable -> if (!before.enrollment.reporting) return
            RecordState.Unreadable -> {
                if (mutableUi.value.optedIn) publish(homeFailed = true)
                return
            }
            is RecordState.ClearOwed -> return
        }
        if (homeJob?.isActive == true) return
        askToEnroll()
        val ticket = ++homeGeneration
        savingHome = true
        homeJob = scope.launch {
            val home = try {
                locator.current()
            } catch (cancelled: CancellationException) {
                savingHome = false
                publish()
                throw cancelled
            } catch (_: Exception) {
                null
            }
            savingHome = false
            val after = settle()
            if (ticket != homeGeneration || !mayReport(after) || !locationReady || !allowed) {
                publish()
                return@launch
            }
            if (home == null) {
                publish(homeFailed = true)
                return@launch
            }
            val homeId = UUID.randomUUID().toString()
            val saved = updateEnrollment {
                it.copy(home = home, homeId = homeId, lastPlace = null, fenceBoot = bootCount())
            } || readEnrollment()?.homeId == homeId
            if (!saved) {
                publish(homeFailed = true)
                return@launch
            }
            supersedeReport()
            fenceFailure = null
            reconcile(homeFailed = false)
            enrollIfReady()
        }
        publish()
    }

    /**
     * [onPlace] for a broadcast, which Android may end as soon as it finishes: returns once the delivery is stored.
     */
    suspend fun onTransition(place: AlarmPlace, geofenceIds: Collection<String>) {
        // A cold wake may see a stale refusal from an earlier token; read the vault before dropping the crossing.
        if (!accessKnown && credential == null && currentEnrollment().refusedToken != null) {
            adoptStoredCredential()
        }
        // Read first: settling may already replace the fence.
        val fence = currentEnrollment().homeId
        // Not stored in time: the record says so, and the next wake queues it.
        if (recordPlace(place, geofenceIds)) {
            redelivered = scheduler.deliverSoonStored()
            return
        }
        // The stored id may be new, and not registered yet: this event found its fence stale, or came from a fence that
        // an earlier process cleared. This process may be awake only for the broadcast.
        if (missedEvent || mayMonitor { it.homeId != fence || it.homeId !in geofenceIds }) scheduler.reconcileSoon()
    }

    /** Whether a background reconcile may have a fence to register. */
    private fun mayMonitor(also: (AlarmEnrollment) -> Boolean = { true }): Boolean = when (val record = readRecord()) {
        is RecordState.Readable -> record.enrollment.let { it.reporting && it.home != null && also(it) }
        RecordState.Unreadable -> true
        is RecordState.ClearOwed -> false
    }

    private fun askToEnroll() {
        if (!currentEnrollment().enrollAsked) updateEnrollment { it.copy(enrollAsked = true) }
    }

    /**
     * A geofence transition. The place is always recorded while enrolled, and WorkManager delivers it
     * once a network is available, so a transition is not lost when Wi-Fi drops on the way out, or when
     * access is briefly unresolved. Any in-flight report for an older place is cancelled first.
     */
    /**
     * @param geofenceIds request ids of the geofences that fired. An event from an earlier home's geofence
     *   is ignored. Null only for an in-process caller that already knows the current home.
     */
    fun onPlace(place: AlarmPlace, geofenceIds: Collection<String>? = null) {
        if (recordPlace(place, geofenceIds)) queueDelivery()
    }

    /**
     * Counts as queued only once WorkManager has stored the job; until then no second one replaces it. The enqueue
     * itself starts here, before this returns.
     */
    private fun queueDelivery() {
        redelivered = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val stored = try {
                scheduler.deliverSoonStored()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!stored) redelivered = false
        }
    }

    /** @return whether [place] was stored, so it needs delivering. */
    private fun recordPlace(place: AlarmPlace, geofenceIds: Collection<String>?): Boolean {
        val enrollment = when (val record = settle()) {
            is RecordState.Readable -> record.enrollment
            RecordState.Unreadable -> {
                missEvent()
                return false
            }
            is RecordState.ClearOwed -> return false
        }
        if (!fenceIsCurrent(enrollment)) return false
        if (deviceExpired || enrollment.homeId == invalidatedFence) return false
        if (geofenceIds != null && !locationGranted()) return false
        // Monitoring that was interrupted, or a token hestia refused, does not observe a place.
        if (interrupted(enrollment)) return false
        var recorded = false
        val committed = updateEnrollment { enrollment ->
            val current = geofenceIds == null || (enrollment.homeId != null && enrollment.homeId in geofenceIds)
            if (enrollment.reporting && enrollment.home != null && current) {
                recorded = true
                enrollment.copy(lastPlace = place, undelivered = true)
            } else {
                enrollment
            }
        }
        val valid = enrollment.reporting && enrollment.home != null &&
            (geofenceIds == null || (enrollment.homeId != null && enrollment.homeId in geofenceIds))
        if (!committed && valid) {
            // The older place is still stored, and is no longer where the person is: it is dropped, or at least never
            // sent, and a new fence observes again.
            invalidateFence()
            reconcile()
            return false
        }
        if (!recorded || !committed) return false
        observedFence = enrollment.homeId
        supersedeReport()
        publish()
        return true
    }

    /**
     * Play services reported the fence lost; a delayed transition for that registration is no longer usable. The
     * process may have no Activity to reconcile it, so a one-time job registers the fence again if it still should.
     */
    suspend fun onGeofenceLost() {
        if (settle() is RecordState.ClearOwed) return
        invalidateFence()
        // Shown at once if the new id could not be stored: the job may take a while.
        publish()
        if (missedEvent || mayMonitor()) scheduler.reconcileSoon()
    }

    /**
     * Boot, package replacement, or a location provider change can wake this without an Activity.
     *
     * @return false when the record or the stored token could not be read, or a lost fence not be replaced, so a worker
     *   should try again.
     */
    suspend fun recoverGeofence(replace: Boolean): Boolean {
        val record = settle()
        if (replace && record !is RecordState.ClearOwed) invalidateFence()
        if (record !is RecordState.Readable) return false
        val readable = accessKnown || adoptStoredCredential()
        locationReady = locationGranted()
        readEnrollment()?.let(::fenceIsCurrent)
        // Where nothing can be reported either: an earlier process may have left a fence and its work.
        if (credential != null || readEnrollment()?.let(::interrupted) == true) reconcile()
        if (owesDelivery()) redelivered = scheduler.deliverSoonStored()
        return when (val left = readRecord()) {
            is RecordState.Readable ->
                readable && !reconcileOwed && left.enrollment.homeId.let { it == null || it != invalidatedFence }
            RecordState.Unreadable -> false
            is RecordState.ClearOwed -> readable
        }
    }

    /** Set once this process has queued a delivery that an earlier one may have lost. */
    private var redelivered = false

    private fun owesDelivery(): Boolean = !redelivered && placeUndelivered()

    /** Whatever became of one report, hestia still lacks the stored place, and this phone may send it. */
    private fun placeUndelivered(): Boolean = placeUndelivered(currentEnrollment())

    private fun placeUndelivered(enrollment: AlarmEnrollment): Boolean =
        enrollment.undelivered && enrollment.lastPlace != null && !interrupted(enrollment)

    /** No place needs another try. A record that can't be read may still hold one. */
    private fun nothingOwed(): Boolean = when (val record = readRecord()) {
        is RecordState.Readable -> !placeUndelivered(record.enrollment)
        RecordState.Unreadable -> false
        is RecordState.ClearOwed -> true
    }

    private fun redeliverOwed() {
        if (owesDelivery()) queueDelivery()
    }

    suspend fun reconcileSoon() = scheduler.reconcileSoon()

    /** The stored place may be wrong and the fence gone, and neither can be changed yet. */
    private fun missEvent() {
        supersedeReport()
        installedHomeId = null
        missedEvent = true
        fenceLeft = true
    }

    private fun invalidateFence() {
        val record = readRecord()
        if (record == RecordState.Unreadable) {
            missEvent()
            return
        }
        supersedeReport()
        if (installedHomeId != null) fenceLeft = true
        installedHomeId = null
        missedEvent = false
        val id = (record as? RecordState.Readable)?.enrollment?.homeId ?: return
        // Lost earlier, maybe in a process that died: the warning stays until the replacement is registered.
        if (id == invalidatedFence) fenceFailure = fenceFailure ?: AlarmFenceResult.Failed
        invalidatedFence = id
        // Noted first, in case the process dies before the record changes: a transition that this fence queued may be
        // the first thing the next process sees. Every later attempt writes it again, so a failed write is retried.
        clearGate.recordLostFence(id)
        if (updateEnrollment { it.copy(lastPlace = null, homeId = UUID.randomUUID().toString(), fenceBoot = bootCount()) }) {
            invalidatedFence = null
            clearGate.recordLostFence(null)
        } else {
            fenceFailure = fenceFailure ?: AlarmFenceResult.Failed
        }
    }

    /** A fence from an earlier boot, or one that was lost, is replaced. @return whether [enrollment]'s still counts. */
    private fun fenceIsCurrent(enrollment: AlarmEnrollment): Boolean {
        val id = enrollment.homeId
        if (id == null) {
            missedEvent = false
            return true
        }
        if (missedEvent || enrollment.fenceBoot != bootCount() || id == invalidatedFence) {
            invalidateFence()
            return false
        }
        return true
    }

    private fun currentPlace(): AlarmPlace? {
        val enrollment = readEnrollment() ?: return null
        return enrollment.lastPlace.takeIf { fenceIsCurrent(enrollment) }
    }

    fun onForeground() {
        if (settle() !is RecordState.Readable) return
        // Storage refused the new id of a cleared or lost fence, so none is registered.
        if (invalidatedFence != null) reconcile()
        // Not while the person is turning reporting back on: the withdrawal would strip the presence they want.
        if (currentEnrollment().withdrawPending && (credential != null || deviceExpired) && !enabling()) withdraw()
        if (!accessKnown && credential == null && reportingIntent) {
            // The device token can still report after the login expires.
            scope.launch {
                if (!adoptStoredCredential()) return@launch
                reconcile()
                reportCurrentPlace()
            }
        } else {
            reportCurrentPlace()
        }
    }

    private fun reportCurrentPlace() {
        if (!canSend()) return
        val place = currentPlace() ?: return
        if (placeUndelivered()) scheduler.backUpDelivery()
        val report = enqueue(place)
        // This report may have replaced the one of a delivery job, and nothing else would send the place soon.
        scope.launch {
            report.join()
            val unsent = when (report.getCompletionExceptionOrNull()) {
                null -> !report.getCompleted()
                // Whatever superseded it erased the place, or sends it unless its job could not be stored. That is known
                // only a little later.
                is CancellationException -> {
                    delay(ENQUEUE_SETTLES_MS)
                    owesDelivery()
                }
                else -> true
            }
            // A record that can't be read now may still hold the place.
            if (unsent || readRecord() == RecordState.Unreadable) queueDelivery()
        }
    }

    /**
     * Periodic refresh and background deliveries. Sends the latest stored place, never an older one.
     *
     * @return false when the latest place still needs sending, so WorkManager retries with its own backoff.
     */
    suspend fun refreshFromWorker(): Boolean {
        // After an opt-out there is nothing to send.
        if (settle() is RecordState.ClearOwed) return true
        val done = refreshNow()
        // A record that could not be read may still hold a place.
        return done && !reconcileOwed && readRecord() != RecordState.Unreadable
    }

    private suspend fun refreshNow(): Boolean {
        if (!accessKnown) adoptStoredCredential()
        reconcile()
        // One read for both, so that a failed one can't look like nothing to send.
        val enrollment = when (val record = readRecord()) {
            is RecordState.Readable -> record.enrollment
            RecordState.Unreadable -> return false
            is RecordState.ClearOwed -> return true
        }
        val place = enrollment.lastPlace.takeIf { fenceIsCurrent(enrollment) } ?: return true
        // Not yet able to send (access unresolved or no presence token) is worth a retry; an opt-out is not.
        if (!canSend(enrollment)) return !awaitingAccess()
        val report = enqueue(place)
        report.join()
        return when (report.getCompletionExceptionOrNull()) {
            null -> report.getCompleted()
            // Superseded: the report that took over may still fail, and a newer place may have no stored job.
            is CancellationException -> nothingOwed()
            else -> false
        }
    }

    /** A refused token is not worth a retry: only pairing again brings another. */
    private fun awaitingAccess(): Boolean =
        !deviceExpired && refusedCredential == null && credential == null && (!accessKnown || allowed)

    private fun deliverPendingIfNowSendable(couldSend: Boolean) {
        if (!couldSend && canSend() && currentPlace() != null) queueDelivery()
    }

    /** @return false when the vault could not be read. */
    private suspend fun adoptStoredCredential(): Boolean = readStoredCredential().also { publish() }

    private suspend fun readStoredCredential(): Boolean {
        val enrollment = when (val record = readRecord()) {
            is RecordState.Readable -> record.enrollment
            RecordState.Unreadable -> return false
            is RecordState.ClearOwed -> return true
        }
        if (!enrollment.reporting || enrollment.home == null || enrollment.unpairing) return true
        val readGeneration = ++credentialReadGeneration
        val previous = credential
        credential = null
        val stored = try {
            headlessCredential()
        } catch (cancelled: CancellationException) {
            // A cancelled read proves nothing about the held token; restore it only if nothing changed meanwhile.
            val current = (readRecord() as? RecordState.Readable)?.enrollment
            if (credentialReadGeneration == readGeneration && previous != null &&
                current != null && current.reporting && current.home != null && !current.unpairing &&
                previous.account == current.account
            ) {
                credential = previous
            }
            throw cancelled
        } catch (_: Exception) {
            // The app's own answer, if it came meanwhile, is newer.
            if (!accessKnown) credentialUnreadable = true
            return false
        }
        if (accessKnown) return true
        credentialUnreadable = false
        if (stored == null) {
            credential = null
            tokenAbsent = true
            return true
        }
        // The app may have resolved access, or the person may have opted out, while the token was read.
        // A token for another account on this phone never reports for this one's home.
        val current = when (val record = readRecord()) {
            is RecordState.Readable -> record.enrollment
            RecordState.Unreadable -> return false
            is RecordState.ClearOwed -> return true
        }
        if (accessKnown) return true
        if (!current.reporting || current.account == null || stored.account != current.account ||
            stored == expiredCredential
        ) {
            credential = null
            return true
        }
        noteToken(stored)
        if (stored == refusedCredential) {
            credential = null
            return true
        }
        allowed = true
        paired = true
        tokenAbsent = false
        deviceExpired = false
        credential = stored
        locationReady = locationGranted()
        return true
    }

    /**
     * Toggle off, unpair, and logout. Stops monitoring and deletes the stored home.
     * @return whether the next process is sure to find it cleared. Until then this one counts it as cleared.
     */
    fun clearEnrollment(intent: AlarmClearIntent = AlarmClearIntent.Clear): Boolean {
        // A running withdrawal is left to finish: its exchange must settle so a late token is revoked.
        credentialReadGeneration++
        stopReports()
        homeJob?.cancel()
        forgetHeld()
        stopMonitoring()
        fenceFailure = null
        refusedCredential = null
        val noted = synchronized(clearGate.lock) {
            // What an earlier opt-out or sign-out still owes stays owed.
            val earlier = (readRecord() as? RecordState.ClearOwed)?.intent
            val owed = maxOf(intent, earlier ?: intent)
            localClear = owed
            clearGate.record(owed).also { recorded ->
                if (recorded && owed == AlarmClearIntent.Clear) clearGate.unrecognizedToken = null
            }
        }
        val cleared = finishClear() || localClear == null
        phase(AlarmPermissionPhase.Idle, homeFailed = false)
        reconcile()
        return noted || cleared
    }

    /** The record it was meant for goes. */
    private fun forgetHeld() {
        heldAccess.clear()
        missedEvent = false
        reconcileOwed = false
    }

    /**
     * Unpair: hestia revoked the token and unenrolled this device. The home goes with the token, but the
     * intent stays, so the next fresh pair asks for presence and the Unpair, then Pair, notice cannot loop.
     */
    fun onUnpaired() {
        unpairAbandoned = false
        val before = currentEnrollment()
        // Home stays for the same account, so pairing again needs one slot, not two. No place does: a new fence
        // observes one.
        val kept = if (before.reporting) {
            AlarmEnrollment(
                reporting = true,
                home = before.home,
                homeId = before.home?.let { UUID.randomUUID().toString() },
                account = before.account,
                fenceBoot = before.home?.let { bootCount() },
            )
        } else {
            AlarmEnrollment()
        }
        credentialReadGeneration++
        stopReports()
        homeJob?.cancel()
        forgetHeld()
        // Owed until one write replaces the whole record, so no later pairing finds the old home.
        synchronized(clearGate.lock) {
            localClear = AlarmClearIntent.Clear
            clearGate.record(AlarmClearIntent.Clear)
            // If that fails, the intent goes too: an empty record needs no new file. A record that cannot be read is
            // not replaced either way, and the clear stays owed.
            if (store.update { kept } || store.update { AlarmEnrollment() }) {
                localClear = null
                clearGate.record(false)
            }
        }
        stopMonitoring()
        restingHomeId = readEnrollment()?.homeId
        credential = null
        refusedCredential = null
        if (clearGate.unrecognizedToken != null) clearGate.unrecognizedToken = null
        paired = false
        credentialUnreadable = false
        reconcile()
    }

    /**
     * Before an unpair revokes the token: the stored place, and any unsettled replacement, go first, so that a
     * crash after the revoke cannot leave them for the next pairing.
     * @return false when that could not be stored, so the unpair waits.
     */
    fun onUnpairing(): Boolean {
        settle()
        credentialReadGeneration++
        stopReports()
        // Until it settles, nothing is watched, recorded or sent. A crash leaves this set: the next process finishes
        // the unpair once it finds the token gone, or waits for another tap on Unpair.
        val committed = updateEnrollment(pairing = true) { it.copy(unpairing = true, lastPlace = null, undelivered = false) }
        // Otherwise the mark in the record is still that of an earlier unpair, which failed.
        if (committed) unpairAbandoned = false
        reconcile()
        return committed
    }

    /** The revoke failed, so the token is still in use: monitoring resumes, with a new fence that observes anew. */
    fun onUnpairAbandoned() {
        unpairAbandoned = true
        forgetAbandonedUnpair()
        reconcile()
    }

    /** Until the record can be read and written, every wake tries again. @return whether monitoring may resume. */
    private fun forgetAbandonedUnpair(): Boolean {
        if (!unpairAbandoned) return false
        val enrollment = readEnrollment() ?: return false
        if (enrollment.unpairing && !updateEnrollment(pairing = true) { it.copy(unpairing = false) }) return false
        unpairAbandoned = false
        return enrollment.unpairing
    }

    /** Toggle off: stop and forget everything, then withdraw presence (rotate, revoke, or clear an ended token). */
    private fun disable() {
        val enrolled = credential != null
        val expired = deviceExpired
        val refused = refusedCredential
        clearEnrollment(if (enrolled || expired) AlarmClearIntent.DisableAndWithdraw else AlarmClearIntent.Disable)
        refusedCredential = refused
        if (enrolled || expired) withdraw()
    }

    /** Failure leaves [AlarmEnrollment.withdrawPending] set; the next foreground or access retries. */
    private fun withdraw() {
        if (withdrawJob?.isActive == true) return
        val rotate = withdrawPresence ?: return
        withdrawJob = scope.launch {
            val dropped = try {
                rotate()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!dropped) return@launch
            updateEnrollment { it.copy(withdrawPending = false) }
            if (!mayReport()) {
                credentialReadGeneration++
                credential = null
            }
            publish()
        }
    }

    /** Pairing may come before home or location access, so the last of them enrolls this device. */
    private fun enrollIfReady() {
        val enroll = enrollPresence ?: return
        if (enrolling || !canEnroll()) return
        enrolling = true
        scope.launch {
            try {
                // Only a settled outcome clears the marker. An unknown one stays until an unpair, so no later try,
                // even one the person asks for, mints again.
                val outcome = enroll(AlarmEnrollmentGate(::beginEnrollment))
                val settled = outcome == AlarmEnrollOutcome.Installed || outcome == AlarmEnrollOutcome.Refused
                if (settled && currentEnrollment().enrollUnsettled) {
                    updateEnrollment(pairing = true) { it.copy(enrollUnsettled = false) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Unknown, like a lost reply. The old token stays, and Settings asks to pair again.
            } finally {
                enrolling = false
                publish()
            }
        }
    }

    private fun canEnroll(): Boolean =
        accessKnown && allowed && paired && !deviceExpired && credential == null && enrollmentReady

    /**
     * One try per token, because a lost reply can leave an unused device behind. The person asking again allows
     * another, and only that brings back a device that a manager removed.
     */
    private fun beginEnrollment(bearer: AlarmReporterCredential, commit: Boolean): Boolean {
        val key = tokenKey(bearer)
        val enrollment = readEnrollment() ?: return false
        if (!canEnroll() || enrollment.enrollUnsettled || enrollment.unpairing || enrollment.removed) return false
        if (!enrollment.enrollAsked && (key == enrollment.replacedToken || bearer == refusedCredential)) return false
        if (!commit) return true
        // Written before anything is sent, so a lost reply or a crash leaves the attempt unsettled.
        return updateEnrollment(pairing = true) { it.copy(replacedToken = key, enrollUnsettled = true, enrollAsked = false) }
    }

    private fun enableMonitoring() {
        locationReady = true
        updateEnrollment { it.copy(reporting = true, account = it.account ?: account, withdrawPending = false) }
        phase(AlarmPermissionPhase.Ready, homeFailed = false)
        reconcile()
        enrollIfReady()
    }

    private fun enqueue(place: AlarmPlace): Deferred<Boolean> {
        val ticket = ++reportGeneration
        reportJob?.cancel()
        return scope.async { deliver(ticket, place) }.also { reportJob = it }
    }

    private fun supersedeReport() {
        reportGeneration++
        reportJob?.cancel()
        reportJob = null
    }

    /** @return true once the report is settled (sent, refused, or superseded); false if the place still needs sending. */
    private suspend fun deliver(ticket: Long, place: AlarmPlace): Boolean {
        var waitMs = 1_000L
        var failures = 0
        var replaced = 0
        var rejected = false
        while (true) {
            beforeSend(ticket)
            if (ticket != reportGeneration) return true
            // Not sent. The token may only be missing while the vault is read.
            val current = credential.takeIf { canSend() } ?: return nothingOwed()
            val result = reporter.report(current, place) {
                ticket == reportGeneration && canSend() && credential == current
            }
            if (ticket != reportGeneration) return true
            // A reply to a bearer that has since been replaced (a 401 for a rotated token, say) says nothing
            // about the newer one, so the same place goes again with it rather than being dropped.
            if (credential != current) {
                if (++replaced >= MAX_ATTEMPTS) return false
                continue
            }
            // hestia reads a body that was lost on the way as an empty report, and rejects that. A second rejection counts.
            if (result == AlarmReportResult.Rejected && !rejected) {
                rejected = true
                delay(waitMs)
                continue
            }
            when (result) {
                // Not sent, or the answer came too late to count.
                AlarmReportResult.Skipped -> return nothingOwed()
                AlarmReportResult.Recorded, AlarmReportResult.Degraded, AlarmReportResult.Replaced,
                AlarmReportResult.Rejected, AlarmReportResult.Unrecognized -> {
                    val marker = clearGate.unrecognizedToken
                    val nextMarker = when (result) {
                        AlarmReportResult.Unrecognized -> tokenKey(current)
                        AlarmReportResult.Recorded, AlarmReportResult.Degraded, AlarmReportResult.Replaced -> null
                        else -> marker
                    }
                    if (nextMarker != marker) clearGate.unrecognizedToken = nextMarker
                    if (result != AlarmReportResult.Rejected && result != AlarmReportResult.Unrecognized) {
                        onTokenAccepted(current)
                    } else if (result == AlarmReportResult.Unrecognized) {
                        onTokenInvalid(current)
                    }
                    rejectedCredential = current.takeIf { result == AlarmReportResult.Rejected }
                    publish()
                    if (currentEnrollment().let { it.undelivered && it.lastPlace == place }) {
                        updateEnrollment { if (it.lastPlace == place) it.copy(undelivered = false) else it }
                    }
                    return true
                }
                AlarmReportResult.DeviceExpired -> {
                    credentialReadGeneration++
                    expiredCredential = current
                    deviceExpired = true
                    credential = null
                    stopReports(currentCoroutineContext()[Job])
                    reconcile()
                    invalidateFence()
                    withContext(NonCancellable) { markCredentialExpired(current) }
                    onCredentialExpired()
                    return true
                }
                AlarmReportResult.Refused -> {
                    refuse(current, keep = currentCoroutineContext()[Job])
                    return true
                }
                AlarmReportResult.Retry -> {
                    if (++failures >= MAX_ATTEMPTS) return false
                    delay(waitMs)
                    waitMs = (waitMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
        }
    }

    /** The last place stored for this home, if its fence is still current. */
    fun lastKnownPlace(): AlarmPlace? = currentPlace()

    /** After installing a token that enrolls this phone, asks for the current place if none is waiting to be sent. */
    fun onEnrolled() {
        val enrollment = readEnrollment() ?: return
        val home = enrollment.home ?: return
        val homeId = enrollment.homeId ?: return
        if (!monitoring(enrollment) || credential == null || placeUndelivered(enrollment) ||
            locatingPlaceJob?.isActive == true
        ) return
        locatingPlaceJob = scope.launch {
            val found = try {
                locator.current()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return@launch
            val current = readEnrollment() ?: return@launch
            if (!monitoring(current) || credential == null || placeUndelivered(current) ||
                current.homeId != homeId || current.home != home
            ) return@launch
            val place = if (distanceMeters(home, found) <= AlarmHomeRadiusMeters) AlarmPlace.Home else AlarmPlace.Away
            onPlace(place, listOf(homeId))
        }
    }

    /** Keeps a removal marker on [bearer] so an automatic replacement never clears it. @return true once durably stored. */
    fun keepRemoved(bearer: AlarmReporterCredential): Boolean {
        if (account != null && account != bearer.account) return false
        supersedeReport()
        return refuse(bearer)
    }

    /** A manager removed this device from alarm presence, so hestia takes no more reports from its token, expired or not. */
    fun onReportingWithdrawn(bearer: AlarmReporterCredential) {
        // A token that replaced it meanwhile, or another account, is unaffected.
        if (credential != null && credential != bearer || account != null && account != bearer.account) return
        supersedeReport()
        refuse(bearer)
    }

    /** Without a usable token Settings asks to pair again, as for one issued without presence.report. */
    private fun refuse(bearer: AlarmReporterCredential, keep: Job? = null): Boolean {
        credentialReadGeneration++
        refusedCredential = bearer
        credential = null
        stopReports(keep)
        // Turning reporting on before the removal is not asking to come back.
        val committed = updateEnrollment { it.copy(refusedToken = tokenKey(bearer), enrollAsked = false) }
        // The fence goes too, with the place it observed.
        reconcile()
        return committed
    }

    /** Recognizes a token that an earlier process saw refused, and forgets a refusal once another token replaces it. */
    private fun noteToken(token: AlarmReporterCredential) {
        val key = tokenKey(token)
        val unrecognized = clearGate.unrecognizedToken
        if (unrecognized != null && unrecognized != key) {
            clearGate.unrecognizedToken = null
            // Hestia had already replaced the earlier token when its last report arrived, so this one sends that place.
            updateEnrollment { if (it.lastPlace == null) it else it.copy(undelivered = true) }
            redelivered = false
        }
        if (token == refusedCredential) return
        val refused = currentEnrollment().refusedToken
        refusedCredential = token.takeIf { refused == key }
        if (refused != null && refusedCredential == null) updateEnrollment { it.copy(refusedToken = null) }
    }

    private fun unrecognized(): Boolean {
        val token = clearGate.unrecognizedToken ?: return false
        return credential?.let { tokenKey(it) == token } == true
    }

    /** The same digest as an account's, so the record does not hold the token. */
    private fun tokenKey(token: AlarmReporterCredential): String = alarmAccountKey(token.origin, token.token)

    private fun stopReports(keep: Job? = null) {
        reportGeneration++
        val job = reportJob
        reportJob = null
        if (job != null && job != keep) job.cancel()
        locatingPlaceJob?.cancel()
        locatingPlaceJob = null
        homeGeneration++
    }

    private fun reconcile(homeFailed: Boolean = mutableUi.value.homeFailed) {
        val record = dropStalePlace()
        reconcileOwed = record == RecordState.Unreadable
        if (reconcileOwed) {
            // What is registered and scheduled stays as it is: the next wake settles it.
            publish(homeFailed = homeFailed)
            return
        }
        watch((record as? RecordState.Readable)?.enrollment ?: AlarmEnrollment())
        publish(homeFailed = homeFailed && currentEnrollment().home == null)
    }

    /** @return the record as this leaves it. One that could not be read at any step leaves the rest undone. */
    private fun dropStalePlace(): RecordState {
        val found = readRecord()
        if (found !is RecordState.Readable) return found
        fenceIsCurrent(found.enrollment)
        val current = readRecord()
        if (current !is RecordState.Readable) return current
        val unseen = current.enrollment
        // This process cannot show that the fence stayed registered, or that location access did not lapse, since
        // the place was stored. Its registration observes the place again. If the place cannot be erased, the fence
        // is invalidated, which in memory at least keeps it from being sent.
        if (unseen.homeId != null && !placeIsOurs(unseen) && monitoring(unseen)) {
            val homeId = unseen.homeId
            val erased = updateEnrollment {
                if (it.homeId == homeId) it.copy(lastPlace = null, undelivered = false) else it
            }
            // A report of the erased place may be waiting for its next try.
            if (erased) supersedeReport() else invalidateFence()
        }
        val left = readRecord()
        if (left !is RecordState.Readable) return left
        val stopped = left.enrollment
        if (interrupted(stopped) &&
            (stopped.lastPlace != null || installedHomeId != null || stopped.homeId != restingHomeId)
        ) {
            // What the fence observed before is not sent once monitoring resumes; its new fence observes again. An
            // earlier process may have registered it.
            fenceLeft = true
            clearFence()
            restingHomeId = readEnrollment()?.homeId
        }
        return readRecord()
    }

    /** Registers the fence and the periodic work that [enrollment] needs, and no others. */
    private fun watch(enrollment: AlarmEnrollment) {
        val home = enrollment.home
        val watched = monitoring(enrollment)
        if (watched && home != null && enrollment.homeId != invalidatedFence) {
            // Register only when the home or the monitoring state changes, not on every refresh.
            val homeId = checkNotNull(enrollment.homeId)
            if (homeId != installedHomeId) {
                installedHomeId = homeId
                fenceLeft = false
                retryFence = false
                // A registration that fails here waits for the next reconcile rather than scheduling one, which
                // would retry at once, and fail again, while Play services or location stays unavailable.
                val accepted = geofence.replace(home, homeId) { result ->
                    if (installedHomeId == homeId) {
                        val retry = retryFence
                        onFenceSettled(result)
                        if (retry && fenceFailure != null) reconcile() else publish()
                    }
                }
                // The publish below shows it.
                if (!accepted && installedHomeId == homeId) onFenceSettled(AlarmFenceResult.Failed)
            }
            if (refreshScheduled != true) {
                scheduler.ensure()
                refreshScheduled = true
            }
        } else if (watched && home != null) {
            // The fence was invalidated, but the new id could not be stored. The periodic work stays, so a background
            // refresh stores and registers a new one once storage recovers.
            if (installedHomeId != null) geofence.clear()
            installedHomeId = null
            if (refreshScheduled != true) {
                scheduler.ensure()
                refreshScheduled = true
            }
        } else {
            clearFence()
            // Work from an earlier process stays while anything else interrupts monitoring, and notices when, say,
            // location access is back. Without a token it leads nowhere.
            if (refreshScheduled ?: (unpaired && enrollment.home != null)) {
                scheduler.cancel()
                refreshScheduled = false
            }
        }
    }

    private fun onFenceSettled(result: AlarmFenceResult) {
        retryFence = false
        fenceFailure = result.takeIf { it != AlarmFenceResult.Registered }
        if (fenceFailure != null) {
            installedHomeId = null
            invalidateFence()
        }
    }

    private fun monitoring(enrollment: AlarmEnrollment = currentEnrollment()): Boolean {
        return allowed && !deviceExpired && locationReady && enrollment.reporting && enrollment.home != null &&
            enrollment.homeId != null && !interrupted(enrollment)
    }

    /**
     * Enrolled, but this phone cannot observe or report its place: no location access, no token, an expired one, or one
     * hestia refused.
     */
    private fun interrupted(enrollment: AlarmEnrollment): Boolean =
        enrollment.reporting && enrollment.home != null &&
            (!locationGranted() || unpaired || deviceExpired || refusedCredential != null ||
                refusalCounts(enrollment) || enrollment.unpairing)

    /** The refusal of an earlier token stays in the record if it could not be cleared. It says nothing about this one. */
    private fun refusalCounts(enrollment: AlarmEnrollment): Boolean {
        val refused = enrollment.refusedToken ?: return false
        return credential?.let { tokenKey(it) == refused } ?: true
    }

    /** The person is partway through turning reporting on (rationale or system permission prompt). */
    private fun enabling(): Boolean = mutableUi.value.phase in setOf(
        AlarmPermissionPhase.FineRationale,
        AlarmPermissionPhase.RequestFine,
        AlarmPermissionPhase.AwaitingFine,
        AlarmPermissionPhase.BackgroundRationale,
        AlarmPermissionPhase.RequestBackground,
        AlarmPermissionPhase.AwaitingBackground,
    )

    /**
     * This process recorded the place, or watches the fence since it erased an earlier one. Any other place is from an
     * earlier process, which may have missed a crossing.
     */
    private fun placeIsOurs(enrollment: AlarmEnrollment): Boolean = enrollment.lastPlace == null ||
        enrollment.homeId == installedHomeId || enrollment.homeId == observedFence

    /** Asked before every report, also right before its request, so no other check has to know whose place it is. */
    private fun canSend(enrollment: AlarmEnrollment = currentEnrollment()): Boolean =
        monitoring(enrollment) && credential != null && placeIsOurs(enrollment)

    private fun phase(next: AlarmPermissionPhase, homeFailed: Boolean = mutableUi.value.homeFailed) {
        publish(phase = next, homeFailed = homeFailed)
    }

    private fun publish(
        phase: AlarmPermissionPhase = mutableUi.value.phase,
        homeFailed: Boolean = mutableUi.value.homeFailed,
    ) {
        val enrollment = currentEnrollment()
        val unrecognized = unrecognized()
        val repair = when {
            !allowed || !enrollment.reporting -> AlarmRepair.None
            unrecognized -> AlarmRepair.PairAgain
            credential != null -> AlarmRepair.None
            deviceExpired -> AlarmRepair.Expired
            // [AlarmPresenceUi.pairingUnreadable] says so. Only a token that hestia refused is known to need another,
            // and as below, location access and home come first.
            credentialUnreadable -> {
                val refused = refusedCredential != null || refusalCounts(enrollment)
                if (refused && locationReady && enrollment.home != null) AlarmRepair.PairAgain else AlarmRepair.None
            }
            // Location access and home come first; with both, the phone first tries to enroll by itself.
            paired -> if (enrolling || !locationReady || enrollment.home == null) AlarmRepair.None else AlarmRepair.PairAgain
            else -> AlarmRepair.Pair
        }
        mutableUi.value = AlarmPresenceUi(
            visible = allowed,
            optedIn = enrollment.reporting,
            reporting = enrollment.reporting && !unrecognized && refusedCredential == null &&
                !refusalCounts(enrollment),
            homeSaved = enrollment.home != null,
            phase = phase,
            repair = repair,
            tokenUnrecognized = unrecognized && repair == AlarmRepair.PairAgain,
            reportRejected = allowed && enrollment.reporting && credential != null && credential == rejectedCredential,
            savingHome = savingHome,
            homeFailed = homeFailed,
            // Also when the id of a replacement fence could not be stored, so none is registered.
            homeUnwatched = monitoring(enrollment) && (fenceFailure != null || enrollment.homeId == invalidatedFence),
            pairingUnreadable = monitoring(enrollment) && credentialUnreadable && credential == null,
            accuracyOff = monitoring(enrollment) && fenceFailure == AlarmFenceResult.AccuracyOff,
            locationSettings = monitoring(enrollment) &&
                (fenceFailure == AlarmFenceResult.AccuracyOff || fenceFailure == AlarmFenceResult.LocationOff),
        )
        notifyReadinessIfChanged()
    }

    private fun notifyReadinessIfChanged() {
        val intentNow = reportingIntent
        val readyNow = enrollmentReady
        if (intentNow == lastPublishedIntent && readyNow == lastPublishedReady) return
        lastPublishedIntent = intentNow
        lastPublishedReady = readyNow
        onPresenceReadinessChanged()
    }

    private companion object {
        const val MAX_ATTEMPTS = 4
        const val MAX_BACKOFF_MS = 60_000L
        /** Longer than [AlarmRefreshScheduler.deliverSoonStored] may take. */
        const val ENQUEUE_SETTLES_MS = 10_000L
    }
}

private fun distanceMeters(a: AlarmHome, b: AlarmHome): Double {
    val earthRadiusMeters = 6_371_000.0
    val dLat = Math.toRadians(b.latitude - a.latitude)
    val dLon = Math.toRadians(b.longitude - a.longitude)
    val sinLat = kotlin.math.sin(dLat / 2)
    val sinLon = kotlin.math.sin(dLon / 2)
    val h = sinLat * sinLat +
        kotlin.math.cos(Math.toRadians(a.latitude)) * kotlin.math.cos(Math.toRadians(b.latitude)) * sinLon * sinLon
    return 2 * earthRadiusMeters * kotlin.math.asin(kotlin.math.sqrt(h.coerceIn(0.0, 1.0)))
}
