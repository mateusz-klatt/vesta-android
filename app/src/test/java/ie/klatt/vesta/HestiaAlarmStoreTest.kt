package ie.klatt.vesta

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HestiaAlarmStoreTest {
    private val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example.test"))
    private val session = HestiaSession(origin, "fixture-manager", "fixture-session")

    private inner class Fixture(
        scope: CoroutineScope,
        var canControl: Boolean = true,
        private val canManageUsers: Boolean = true,
        ackAllSupported: Boolean = false,
    ) {
        val sent = mutableListOf<HestiaRequest>()
        var access: HestiaAlarmAccess? = HestiaAlarmAccess(session, canControl, canManageUsers)
        var denied = 0
        var verified = 0
        var verifyResult: suspend () -> HestiaAlarmVerification = { HestiaAlarmVerification.Checked }
        var retryAlarm = false
        val expired = mutableListOf<HestiaSession>()
        val held = mutableMapOf<String, CompletableDeferred<HestiaResponse>>()
        val replies = mutableMapOf<String, () -> HestiaResponse>(
            HestiaAlarmStatusPath to { HestiaResponse(200, Status) },
            HestiaAlarmEventsPath to { HestiaResponse(200, Events) },
            HestiaAlarmModePath to { HestiaResponse(200, """{"ok":true,"mode":"armed","effective_armed":true,"household":"empty"}""") },
            HestiaAlarmAckPath to { HestiaResponse(200, """{"ok":true,"event":${event("e1", "fired", acked = true)}}""") },
            HestiaAlarmAckAllPath to { HestiaResponse(200, """{"ok":true,"acknowledged":2}""") },
            HestiaAlarmLeaveOutPath to { HestiaResponse(200, saved(leftOut = true)) },
            HestiaAuthFeaturesPath to {
                if (ackAllSupported) HestiaResponse(200, FeaturesAckAll) else HestiaResponse(200, FeaturesLegacy)
            },
        )
        /** The event list by cursor, instead of one reply for every page. */
        var eventPages: ((String?) -> HestiaResponse)? = null
        val frames = Channel<Unit>(Channel.UNLIMITED)
        var streamFailure: HestiaFailure? = null
        val store = HestiaAlarmStore(
            scope,
            HestiaAlarmApi { request ->
                sent += request
                held[request.path]?.await()
                    ?: eventPages?.takeIf { request.path == HestiaAlarmEventsPath }?.invoke(request.query["cursor"])
                    ?: checkNotNull(replies[request.path]).invoke()
            },
            currentAccess = { access },
            events = HestiaAlarmEventSource { _, _ ->
                flow {
                    streamFailure?.let { throw it }
                    for (frame in frames) emit(frame)
                }
            },
            onSessionExpired = { expired += it },
            checks = object : HestiaAlarmChecks {
                override fun onAlarmRefused() {
                    access = access?.copy(isRefused = true)
                }

                override fun recheckAlarm() {
                    denied++
                }

                override fun canRetryAlarm(session: HestiaSession) = retryAlarm

                override suspend fun verifyAlarm(): HestiaAlarmVerification {
                    verified++
                    return verifyResult()
                }
            },
        )
        val ui: HestiaAlarmUi get() = checkNotNull(store.ui.value)
        fun count(path: String) = sent.count { it.path == path }

        fun setMode() {
            store.requestMode(AlarmMode.Armed)
            store.confirmPendingMode()
        }

        fun confirmAccess() {
            access = HestiaAlarmAccess(session, canControl, canManageUsers)
            store.bind()
        }
    }

    @Test
    fun noAccessOpensNothingAndAccessLoadsStatusAndEvents() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.access = null
        fixture.store.open()
        assertNull(fixture.store.ui.value)
        fixture.access = HestiaAlarmAccess(session, true, canManageUsers = true)
        fixture.store.open()
        assertTrue(fixture.ui.isLoading)
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertEquals(listOf("e1", "e2"), fixture.ui.events.map { it.id })
        assertEquals("9:e2", fixture.ui.nextCursor)
        assertFalse(fixture.ui.isLoading)
        fixture.store.open()
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmStatusPath))
    }

    @Test
    fun armingAsksForConfirmationAndADoubleTapSendsOnce() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.store.requestMode(AlarmMode.Auto)
        fixture.store.requestMode(AlarmMode.Armed)
        assertEquals(AlarmMode.Armed, fixture.ui.pendingConfirmation)
        assertEquals(0, fixture.count(HestiaAlarmModePath))
        fixture.store.cancelPendingMode()
        assertNull(fixture.ui.pendingConfirmation)

        val reply = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmModePath] = reply
        fixture.store.requestMode(AlarmMode.Armed)
        fixture.store.confirmPendingMode()
        fixture.store.confirmPendingMode()
        fixture.store.requestMode(AlarmMode.Disarmed)
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmModePath))
        assertEquals(AlarmMode.Armed, fixture.ui.changingMode)
        assertNull(fixture.ui.pendingConfirmation)
        reply.complete(HestiaResponse(200, """{"ok":true,"mode":"armed","effective_armed":true,"household":"empty"}"""))
        runCurrent()
        assertNull(fixture.ui.changingMode)
        assertEquals(2, fixture.count(HestiaAlarmStatusPath))
    }

    @Test
    fun automaticAppliesAtOnceAndFailuresAreShown() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status.replace("\"auto\"", "\"armed\"")) }
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmModePath] = { HestiaResponse(429) }
        fixture.store.requestMode(AlarmMode.Auto)
        runCurrent()
        assertEquals(HestiaAlarmFailure.RateLimited, fixture.ui.failure)
        fixture.replies[HestiaAlarmModePath] = { HestiaResponse(500) }
        fixture.store.requestMode(AlarmMode.Auto)
        runCurrent()
        assertEquals(HestiaAlarmFailure.Mode, fixture.ui.failure)
        fixture.replies[HestiaAlarmModePath] = { throw HestiaFailure(HestiaFailureKind.Network) }
        fixture.store.requestMode(AlarmMode.Auto)
        runCurrent()
        assertEquals(HestiaAlarmFailure.Mode, fixture.ui.failure)
        assertNull(fixture.ui.changingMode)
        assertEquals(3, fixture.count(HestiaAlarmModePath))
        fixture.store.requestMode(AlarmMode.Unknown)
        fixture.store.requestMode(AlarmMode.Armed)
        assertNull(fixture.ui.pendingConfirmation)
    }

    private val gone = AlarmLeaveOut("gone", leftOut = true)

    /** The screen of a manager with one member for every reason why Auto doesn't count somebody. */
    private fun TestScope.managerFixture(members: String = """{"username":"fixture-manager","presence":"home"}"""): Fixture {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, statusWithUncounted(members)) }
        fixture.store.open()
        runCurrent()
        return fixture
    }

    private fun Fixture.choices() = checkNotNull(ui.status).uncountedInAuto.map { ui.leaveOutChoice(it)?.leftOut }

    private fun Fixture.leaveOut(choice: AlarmLeaveOut = gone) {
        store.requestLeaveOut(choice)
        store.confirmLeaveOut()
    }

    @Test
    fun onlyMembersWhoHoldAutoBackOrWereLeftOutHaveAButton() = runTest {
        val fixture = managerFixture()
        assertEquals(listOf(true, true, false, null, null), fixture.choices())
        assertEquals(gone, fixture.ui.leaveOutChoice(AlarmUncountedMember("gone", AlarmUncountedStatus.Missing)))
        assertEquals(
            "With nobody counted, leaving somebody out changes nothing",
            listOf(null, null, false, null, null), managerFixture(members = "").choices(),
        )
        fixture.access = HestiaAlarmAccess(session, canControl = true, canManageUsers = false)
        fixture.store.bind()
        assertEquals("Needs system.manage_users", List(5) { null }, fixture.choices())
        fixture.access = HestiaAlarmAccess(session, canControl = false, canManageUsers = true)
        fixture.store.bind()
        assertEquals("Needs alarm.control", List(5) { null }, fixture.choices())
    }

    @Test
    fun aMemberIsLeftOutOnlyAfterTheQuestionAndWithBothGrants() = runTest {
        val fixture = managerFixture()
        fixture.store.confirmLeaveOut()
        fixture.store.requestLeaveOut(gone)
        assertEquals(gone, fixture.ui.pendingLeaveOut)
        fixture.store.cancelLeaveOut()
        assertNull(fixture.ui.pendingLeaveOut)
        fixture.store.confirmLeaveOut()

        fixture.store.requestLeaveOut(gone)
        fixture.access = HestiaAlarmAccess(session, canControl = true, canManageUsers = false)
        // The grant is gone, but the screen doesn't know yet.
        fixture.store.confirmLeaveOut()
        assertNull(fixture.ui.pendingLeaveOut)
        assertNull(fixture.ui.changingMember)
        fixture.store.requestLeaveOut(gone)
        fixture.store.bind()
        assertNull("The question goes away with the grant", fixture.ui.pendingLeaveOut)
        fixture.store.requestLeaveOut(gone)
        assertNull(fixture.ui.pendingLeaveOut)
        runCurrent()
        assertEquals(0, fixture.count(HestiaAlarmLeaveOutPath))

        fixture.confirmAccess()
        fixture.leaveOut()
        runCurrent()
        fixture.replies[HestiaAlarmLeaveOutPath] = { HestiaResponse(200, saved(leftOut = false, username = "excused")) }
        fixture.leaveOut(AlarmLeaveOut("excused", leftOut = false))
        runCurrent()
        assertEquals(
            listOf("""{"username":"gone","left_out":true}""", """{"username":"excused","left_out":false}"""),
            fixture.sent.filter { it.path == HestiaAlarmLeaveOutPath }.map { it.body },
        )
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aChoiceIsSentOnceAndTheButtonsWaitForTheNewList() = runTest {
        val fixture = managerFixture()
        val answer = CompletableDeferred<HestiaResponse>()
        val list = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmLeaveOutPath] = answer
        fixture.leaveOut()
        assertEquals("gone", fixture.ui.changingMember)
        assertNull(fixture.ui.pendingLeaveOut)
        fixture.store.confirmLeaveOut()
        fixture.store.requestLeaveOut(AlarmLeaveOut("kept", leftOut = true))
        assertNull("Another member waits too", fixture.ui.pendingLeaveOut)
        fixture.store.confirmLeaveOut()
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmLeaveOutPath))

        // Leaving somebody out can arm the alarm at once.
        fixture.held[HestiaAlarmStatusPath] = list
        answer.complete(HestiaResponse(200, saved(leftOut = true)))
        runCurrent()
        assertEquals("gone", fixture.ui.changingMember)
        list.complete(HestiaResponse(200, """{"mode":"auto","effective_armed":true,"household":"empty",
            "members":[{"username":"fixture-manager","presence":"away"}],"uncounted_members":[{"username":"gone","status":"left_out"}]}"""))
        runCurrent()
        assertNull(fixture.ui.changingMember)
        assertEquals(true, fixture.ui.status?.effectiveArmed)
        assertEquals(listOf(false), fixture.choices())
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aSavedChoiceSaysWhetherTheAlarmIsArmedEvenIfTheNextReadFails() = runTest {
        val fixture = managerFixture()
        assertEquals(AlarmIdleReason.MemberNotCounted, fixture.ui.status?.idleReason)
        fixture.replies[HestiaAlarmStatusPath] = { throw HestiaFailure(HestiaFailureKind.Network) }

        fixture.leaveOut()
        runCurrent()
        assertEquals(true, fixture.ui.status?.effectiveArmed)
        assertNull("Why Auto couldn't arm doesn't hold any more", fixture.ui.status?.idleReason)
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)

        fixture.replies[HestiaAlarmLeaveOutPath] = { HestiaResponse(200, saved(leftOut = false, username = "excused")) }
        fixture.leaveOut(AlarmLeaveOut("excused", leftOut = false))
        runCurrent()
        assertEquals(false, fixture.ui.status?.effectiveArmed)
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)
    }

    @Test
    fun theAnswerToAChoiceDoesNotReplaceTheOneToALaterModeChange() = runTest {
        val fixture = managerFixture()
        val answer = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmLeaveOutPath] = answer
        fixture.leaveOut()
        runCurrent()
        fixture.replies[HestiaAlarmStatusPath] = { throw HestiaFailure(HestiaFailureKind.Network) }
        fixture.setMode()
        runCurrent()
        assertEquals(AlarmMode.Armed, fixture.ui.status?.mode)
        answer.complete(HestiaResponse(200, saved(leftOut = true).replace("\"effective_armed\":true", "\"effective_armed\":false")))
        runCurrent()
        assertEquals(AlarmMode.Armed, fixture.ui.status?.mode)
        assertEquals("Armed by the later change", true, fixture.ui.status?.effectiveArmed)
    }

    @Test
    fun theAnswerToAChoiceDoesNotReplaceTheOneToAutoSetAgainMeanwhile() = runTest {
        val fixture = managerFixture()
        val answer = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmLeaveOutPath] = answer
        fixture.leaveOut()
        runCurrent()
        fixture.replies[HestiaAlarmStatusPath] = { throw HestiaFailure(HestiaFailureKind.Network) }
        fixture.setMode()
        runCurrent()
        fixture.replies[HestiaAlarmModePath] = {
            HestiaResponse(200, """{"ok":true,"mode":"auto","effective_armed":true,"household":"empty"}""")
        }
        fixture.store.requestMode(AlarmMode.Auto)
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        answer.complete(HestiaResponse(200, saved(leftOut = true).replace("\"effective_armed\":true", "\"effective_armed\":false")))
        runCurrent()
        assertEquals("Armed by the later change", true, fixture.ui.status?.effectiveArmed)
    }

    @Test
    fun theQuestionGoesAwayOnceThereIsNothingToAsk() = runTest {
        val counted = managerFixture()
        counted.store.requestLeaveOut(gone)
        counted.store.refresh()
        runCurrent()
        assertEquals("The same list changes nothing", gone, counted.ui.pendingLeaveOut)
        counted.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        counted.store.refresh()
        runCurrent()
        assertNull("Counted again", counted.ui.pendingLeaveOut)

        val changed = managerFixture()
        changed.store.requestLeaveOut(gone)
        changed.held[HestiaAlarmStatusPath] = CompletableDeferred()
        changed.setMode()
        runCurrent()
        assertNull("Not in Auto any more", changed.ui.pendingLeaveOut)
    }

    @Test
    fun aReadStartedBeforeAChoiceCannotShowTheOldList() = runTest {
        val fixture = managerFixture()
        val stale = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmStatusPath] = stale
        fixture.store.refresh()
        runCurrent()
        fixture.held.clear()
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.leaveOut()
        runCurrent()
        stale.complete(HestiaResponse(200, statusWithUncounted("")))
        runCurrent()
        assertEquals(emptyList<AlarmUncountedMember>(), fixture.ui.status?.uncountedInAuto)
        assertFalse(fixture.ui.isLoading)
    }

    @Test
    fun aStaleChoiceReadsTheListWithoutANotice() = runTest {
        for (reply in listOf(HestiaResponse(409), HestiaResponse(404, """{"ok":false,"error":"alarm_member_missing"}"""))) {
            val fixture = managerFixture()
            fixture.replies[HestiaAlarmLeaveOutPath] = { reply }
            fixture.leaveOut()
            runCurrent()
            assertEquals(2, fixture.count(HestiaAlarmStatusPath))
            assertNull(fixture.ui.failure)
            assertNull(fixture.ui.changingMember)
        }
    }

    @Test
    fun aFailedChoiceSaysSoAndIsReadAgainIfItMayHaveBeenSaved() = runTest {
        val cases = listOf<Triple<() -> HestiaResponse, HestiaAlarmFailure, Int>>(
            Triple({ HestiaResponse(503) }, HestiaAlarmFailure.Member, 2),
            Triple({ throw HestiaFailure(HestiaFailureKind.Network) }, HestiaAlarmFailure.Member, 2),
            Triple({ HestiaResponse(200, "{}") }, HestiaAlarmFailure.Member, 2),
            Triple({ HestiaResponse(404) }, HestiaAlarmFailure.Member, 2),
            Triple({ HestiaResponse(429) }, HestiaAlarmFailure.MemberRateLimited, 1),
            Triple({ HestiaResponse(403) }, HestiaAlarmFailure.MemberRefused, 1),
        )
        for ((reply, failure, reads) in cases) {
            val fixture = managerFixture()
            fixture.replies[HestiaAlarmLeaveOutPath] = reply
            fixture.leaveOut()
            runCurrent()
            assertEquals(failure, fixture.ui.failure)
            assertNull("Not beside the mode picker", fixture.ui.modeFailure)
            assertEquals("$failure", reads, fixture.count(HestiaAlarmStatusPath))
            assertNull(fixture.ui.changingMember)
            assertEquals("The screen stays", AlarmMode.Auto, fixture.ui.status?.mode)
            assertEquals(if (failure == HestiaAlarmFailure.MemberRefused) 1 else 0, fixture.denied)
        }
    }

    @Test
    fun aLostAnswerLeavesANoticeOnlyWhileTheListStillOffersTheChoice() = runTest {
        val back = AlarmLeaveOut("excused", leftOut = false)
        fun list(status: String, mode: String = "auto") = """{"mode":"$mode","effective_armed":false,"household":"occupied",
            "members":[{"username":"fixture-manager","presence":"home"}],"uncounted_members":[$status]}"""
        val cases = listOf(
            Triple(gone, list("""{"username":"gone","status":"left_out"}"""), null),
            Triple(gone, list(""), null),
            Triple(gone, list("""{"username":"gone","status":"missing"}""", mode = "armed"), null),
            Triple(gone, list("""{"username":"gone","status":"held"},{"username":"kept","status":"left_out"}"""), HestiaAlarmFailure.Member),
            Triple(back, list("""{"username":"excused","status":"missing"}"""), null),
            Triple(back, list("""{"username":"excused","status":"left_out"}"""), HestiaAlarmFailure.Member),
        )
        for ((choice, list, notice) in cases) {
            val fixture = managerFixture()
            fixture.replies[HestiaAlarmLeaveOutPath] = { throw HestiaFailure(HestiaFailureKind.Network) }
            fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, list) }
            fixture.leaveOut(choice)
            runCurrent()
            assertEquals(list, notice, fixture.ui.failure)
            assertNull(fixture.ui.changingMember)
        }
    }

    @Test
    fun aNewChoiceClearsOnlyTheNoticeOfAnEarlierOne() = runTest {
        val fixture = managerFixture()
        fixture.replies[HestiaAlarmLeaveOutPath] = { HestiaResponse(503) }
        fixture.leaveOut()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Member, fixture.ui.failure)
        fixture.replies[HestiaAlarmLeaveOutPath] = { HestiaResponse(200, saved(leftOut = true)) }
        fixture.leaveOut()
        assertNull(fixture.ui.failure)
        runCurrent()
        assertNull(fixture.ui.failure)

        fixture.replies[HestiaAlarmModePath] = { HestiaResponse(500) }
        fixture.setMode()
        runCurrent()
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.leaveOut()
        runCurrent()
        assertEquals(emptyList<Boolean?>(), fixture.choices())
        assertEquals(HestiaAlarmFailure.Mode, fixture.ui.failure)
    }

    @Test
    fun aRefusedSessionEndsAChoiceAndClosesTheScreen() = runTest {
        val fixture = managerFixture()
        fixture.replies[HestiaAlarmLeaveOutPath] = { HestiaResponse(401) }
        fixture.leaveOut()
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertEquals(listOf(session), fixture.expired)
    }

    @Test
    fun anAnswerAfterClosingChangesNothing() = runTest {
        val fixture = managerFixture()
        val answer = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmLeaveOutPath] = answer
        fixture.leaveOut()
        runCurrent()
        fixture.store.close()
        fixture.store.requestLeaveOut(gone)
        fixture.store.cancelLeaveOut()
        fixture.store.open()
        runCurrent()
        assertNull("A reopened screen starts anew", fixture.ui.changingMember)
        val reads = fixture.count(HestiaAlarmStatusPath)
        answer.complete(HestiaResponse(503))
        runCurrent()
        assertEquals(reads, fixture.count(HestiaAlarmStatusPath))
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aRefusedReadDropsTheQuestionAndKeepsAChoiceInFlightSingle() = runTest {
        val fixture = managerFixture()
        fixture.store.requestLeaveOut(gone)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.refresh()
        runCurrent()
        assertNull(fixture.ui.pendingLeaveOut)

        val busy = managerFixture()
        busy.held[HestiaAlarmLeaveOutPath] = CompletableDeferred()
        busy.leaveOut()
        runCurrent()
        busy.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        busy.store.refresh()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Forbidden, busy.ui.failure)
        assertEquals("gone", busy.ui.changingMember)
    }

    @Test
    fun aRefusedChangeDropsTheQuestionAboutAMember() = runTest {
        val fixture = managerFixture()
        val answer = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmModePath] = answer
        fixture.setMode()
        runCurrent()
        fixture.store.requestLeaveOut(gone)
        answer.complete(HestiaResponse(403))
        runCurrent()
        assertEquals(HestiaAlarmFailure.ModeRefused, fixture.ui.failure)
        assertNull(fixture.ui.pendingLeaveOut)
    }

    @Test
    fun aChangedModeKeepsTheUncountedMembersAndDropsTheOldReason() = runTest {
        val fixture = managerFixture()
        assertEquals(AlarmIdleReason.MemberNotCounted, fixture.ui.status?.idleReason)
        val uncounted = fixture.ui.status?.uncountedMembers
        fixture.held[HestiaAlarmStatusPath] = CompletableDeferred()
        fixture.setMode()
        runCurrent()
        assertEquals(AlarmMode.Armed, fixture.ui.status?.mode)
        assertNull(fixture.ui.status?.autoIdleReason)
        assertEquals(uncounted, fixture.ui.status?.uncountedMembers)
        assertEquals("They matter only in Auto", emptyList<AlarmUncountedMember>(), fixture.ui.status?.uncountedInAuto)
    }

    @Test
    fun acknowledgeSendsOnceAndAStaleEventReloads() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val reply = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmAckPath] = reply
        fixture.store.acknowledge("e1")
        fixture.store.acknowledge("e1")
        fixture.store.acknowledge("missing")
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmAckPath))
        assertEquals(setOf("e1"), fixture.ui.acknowledging)
        reply.complete(HestiaResponse(200, """{"ok":true,"event":${event("e1", "fired", acked = true)}}"""))
        runCurrent()
        assertTrue(fixture.ui.events.first().isAcknowledged)
        assertTrue(fixture.ui.status?.lastEvent?.isAcknowledged == true)
        assertTrue(fixture.ui.acknowledging.isEmpty())
        fixture.store.acknowledge("e1")
        assertEquals(1, fixture.count(HestiaAlarmAckPath))

        fixture.held.clear()
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(409) }
        fixture.store.acknowledge("e2")
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmAckPath))
        assertEquals(2, fixture.count(HestiaAlarmStatusPath))
        assertNull(fixture.ui.failure)
    }

    @Test
    fun retryClearsOnlyThatEventsFailureWhenTheRequestStarts() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(403) }
        fixture.store.acknowledge("e2")
        fixture.store.acknowledge("e1")
        runCurrent()
        val refused = HestiaAlarmFailure.AcknowledgeRefused
        assertEquals(listOf("e2" to refused, "e1" to refused), fixture.ui.notAcknowledged.toList())

        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(429) }
        fixture.store.acknowledge("e2")
        assertEquals(mapOf("e1" to refused), fixture.ui.notAcknowledged)
        assertEquals(setOf("e2"), fixture.ui.acknowledging)
        runCurrent()
        assertEquals(
            listOf("e1" to refused, "e2" to HestiaAlarmFailure.RateLimited),
            fixture.ui.notAcknowledged.toList(),
        )
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aReadStartedBeforeAnAcknowledgementCannotUndoIt() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val stale = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmEventsPath] = stale
        fixture.store.refresh()
        runCurrent()
        fixture.held.clear()
        fixture.replies[HestiaAlarmEventsPath] =
            { HestiaResponse(200, """{"events":[${event("e1", "fired", acked = true)}],"next_cursor":null}""") }
        fixture.store.acknowledge("e1")
        runCurrent()
        // The interrupted read runs again.
        assertEquals(3, fixture.count(HestiaAlarmStatusPath))
        assertFalse(fixture.ui.isLoading)
        stale.complete(HestiaResponse(200, Events))
        runCurrent()
        assertTrue(fixture.ui.events.first().isAcknowledged)
    }

    @Test
    fun onlyAFiredEventIsAcknowledged() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmEventsPath] =
            { HestiaResponse(200, """{"events":[${event("e1", "pending")},${event("e2", "cancelled")}],"next_cursor":null}""") }
        fixture.store.open()
        runCurrent()
        fixture.store.acknowledge("e1")
        fixture.store.acknowledge("e2")
        runCurrent()
        assertEquals(0, fixture.count(HestiaAlarmAckPath))
    }

    @Test
    fun withoutControlTheScreenIsReadOnly() = runTest {
        val fixture = Fixture(backgroundScope, canControl = false)
        fixture.store.open()
        runCurrent()
        assertFalse(fixture.ui.canControl)
        fixture.store.requestMode(AlarmMode.Armed)
        fixture.store.requestMode(AlarmMode.Disarmed)
        fixture.store.acknowledge("e1")
        runCurrent()
        assertNull(fixture.ui.pendingConfirmation)
        assertEquals(0, fixture.count(HestiaAlarmModePath) + fixture.count(HestiaAlarmAckPath))

        fixture.access = HestiaAlarmAccess(session, true, canManageUsers = true)
        fixture.store.bind()
        assertTrue(fixture.ui.canControl)
        fixture.store.requestMode(AlarmMode.Armed)
        fixture.access = HestiaAlarmAccess(session, false, canManageUsers = true)
        fixture.store.bind()
        assertFalse(fixture.ui.canControl)
        assertNull(fixture.ui.pendingConfirmation)
        fixture.access = null
        fixture.store.bind()
        assertNull(fixture.store.ui.value)
    }

    @Test
    fun aRefusedLoginEndsEvenIfTheScreenClosedBeforeTheAnswer() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val mode = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmModePath] = mode
        fixture.setMode()
        runCurrent()
        fixture.store.close()
        mode.complete(HestiaResponse(401))
        runCurrent()
        assertEquals(listOf(session), fixture.expired)
    }

    @Test
    fun aRequestThatStartsAfterAnotherLoginOpenedEndsOnlyItsOwnLogin() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmModePath] = { HestiaResponse(401) }
        // Queued, not started: the screen reopens for another login first.
        fixture.setMode()
        fixture.store.close()
        fixture.access = HestiaAlarmAccess(HestiaSession(origin, "other", "other-session"), true, canManageUsers = true)
        fixture.store.open()
        runCurrent()
        assertEquals(listOf(session), fixture.expired)
        assertEquals(2, fixture.ui.events.size)
    }

    @Test
    fun aRefusalSurvivesItsRowDisappearingAModeChangeAndAnotherAcknowledgement() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(403) }
        fixture.store.acknowledge("e1")
        runCurrent()
        val refused = mapOf("e1" to HestiaAlarmFailure.AcknowledgeRefused)
        assertEquals(refused, fixture.ui.notAcknowledged)

        fixture.replies[HestiaAlarmEventsPath] = { page(null, "e9") }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(listOf("e9"), fixture.ids())
        assertEquals(refused, fixture.ui.notAcknowledged)

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status.replace("auto", "armed")) }
        fixture.setMode()
        runCurrent()
        assertEquals(AlarmMode.Armed, fixture.ui.status?.mode)
        assertEquals(refused, fixture.ui.notAcknowledged)

        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(200, """{"ok":true,"event":${event("e9", "fired", acked = true)}}""") }
        fixture.store.acknowledge("e9")
        runCurrent()
        assertTrue(fixture.ui.events.single().isAcknowledged)
        assertEquals(refused, fixture.ui.notAcknowledged)
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aFailedLiveReadKeepsAnAckFailureAndAManualRefreshClearsIt() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(500) }
        fixture.store.acknowledge("e1")
        fixture.store.acknowledge("e2")
        runCurrent()

        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(500) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)
        val failed = HestiaAlarmFailure.Acknowledge
        assertEquals(mapOf("e1" to failed, "e2" to failed), fixture.ui.notAcknowledged)

        fixture.store.refresh()
        assertTrue(fixture.ui.notAcknowledged.isEmpty())
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)
        runCurrent()
        assertTrue(fixture.ui.notAcknowledged.isEmpty())
    }

    @Test
    fun aLiveReloadClearsFailuresForEventsThatCanNoLongerBeAcknowledged() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(403) }
        fixture.store.acknowledge("e1")
        fixture.store.acknowledge("e2")
        runCurrent()
        assertEquals(setOf("e1", "e2"), fixture.ui.notAcknowledged.keys)

        fixture.replies[HestiaAlarmEventsPath] =
            { HestiaResponse(200, """{"events":[${event("e1", "fired", acked = true)},${event("e2", "fired")}]}""") }
        fixture.store.refreshLive()
        runCurrent()
        assertTrue(fixture.ui.events.first().isAcknowledged)
        assertEquals(mapOf("e2" to HestiaAlarmFailure.AcknowledgeRefused), fixture.ui.notAcknowledged)

        fixture.replies[HestiaAlarmEventsPath] =
            { HestiaResponse(200, """{"events":[${event("e2", "cancelled")}]}""") }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(AlarmEventState.Cancelled, fixture.ui.events.single().state)
        assertTrue(fixture.ui.notAcknowledged.isEmpty())
    }

    @Test
    fun aStatusOlderThanTheListDoesNotHideARefusal() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status.replace("fired", "pending")) }
        fixture.store.open()
        runCurrent()
        assertEquals(AlarmEventState.Pending, fixture.ui.status?.lastEvent?.state)
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(403) }
        fixture.store.acknowledge("e1")
        runCurrent()
        val refused = mapOf("e1" to HestiaAlarmFailure.AcknowledgeRefused)
        assertEquals(refused, fixture.ui.notAcknowledged)
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(refused, fixture.ui.notAcknowledged)
    }

    @Test
    fun aLateRefusalIsKeptForADroppedEventButSuppressedForAnAcknowledgedEvent() = runTest {
        for ((reloaded, expected) in listOf(
            page(null, "e9") to mapOf("e1" to HestiaAlarmFailure.AcknowledgeRefused),
            HestiaResponse(200, """{"events":[${event("e1", "fired", acked = true)}]}""") to emptyMap(),
        )) {
            val fixture = Fixture(backgroundScope)
            fixture.store.open()
            runCurrent()
            val ack = CompletableDeferred<HestiaResponse>()
            fixture.held[HestiaAlarmAckPath] = ack
            fixture.store.acknowledge("e1")
            runCurrent()
            fixture.replies[HestiaAlarmEventsPath] = { reloaded }
            fixture.store.refreshLive()
            runCurrent()
            assertEquals(if (expected.isEmpty()) listOf("e1") else listOf("e9"), fixture.ids())
            ack.complete(HestiaResponse(403))
            runCurrent()
            assertEquals(expected, fixture.ui.notAcknowledged)
            assertNull(fixture.ui.failure)
        }
    }

    @Test
    fun aReplyAfterCloseOrAnotherLoginChangesNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        val status = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmStatusPath] = status
        fixture.store.open()
        runCurrent()
        fixture.store.close()
        status.complete(HestiaResponse(200, Status))
        runCurrent()
        assertNull(fixture.store.ui.value)

        fixture.held.clear()
        fixture.store.open()
        runCurrent()
        val mode = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmModePath] = mode
        fixture.store.requestMode(AlarmMode.Armed)
        fixture.store.confirmPendingMode()
        runCurrent()
        fixture.access = HestiaAlarmAccess(HestiaSession(origin, "other", "other-session"), true, canManageUsers = true)
        mode.complete(HestiaResponse(200, """{"ok":true,"mode":"armed","effective_armed":true,"household":"empty"}"""))
        runCurrent()
        assertNull(fixture.store.ui.value)
        fixture.store.refresh()
        assertNull(fixture.store.ui.value)
    }

    @Test
    fun aRefusedSessionClosesAndEndsTheLoginAndAnOlderServerIsUnavailable() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(401) }
        fixture.store.open()
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertEquals(listOf(fixture.access?.session), fixture.expired)
        assertEquals(0, fixture.denied)

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(404) }
        fixture.store.open()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Unavailable, fixture.ui.failure)
        assertNull(fixture.ui.status)

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(503) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.store.refresh()
        runCurrent()
        assertNull(fixture.ui.failure)
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
    }

    @Test
    fun aRefusedWriteKeepsTheScreenAndSaysSo() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val before = fixture.ui
        fixture.replies[HestiaAlarmModePath] = { HestiaResponse(403) }
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(403) }
        fixture.store.requestMode(AlarmMode.Armed)
        fixture.store.confirmPendingMode()
        runCurrent()
        assertEquals(before.copy(failure = HestiaAlarmFailure.ModeRefused), fixture.ui)
        assertEquals(1, fixture.denied)

        // A reload does not hide it; the controls stay while the grant does.
        fixture.store.refresh()
        runCurrent()
        assertEquals(before.copy(failure = HestiaAlarmFailure.ModeRefused), fixture.ui)

        fixture.store.requestMode(AlarmMode.Armed)
        fixture.store.acknowledge("e1")
        runCurrent()
        val refused = before.copy(
            failure = HestiaAlarmFailure.ModeRefused,
            notAcknowledged = mapOf("e1" to HestiaAlarmFailure.AcknowledgeRefused),
        )
        assertEquals(refused, fixture.ui)
        assertEquals(2, fixture.denied)

        // The check found alarm.control gone.
        fixture.access = HestiaAlarmAccess(session, false, canManageUsers = true)
        fixture.store.bind()
        assertEquals(refused.copy(canControl = false, canManageDevices = false), fixture.ui)
    }

    @Test
    fun aSuccessfulWriteLeavesTheOtherOnesRefusal() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val mode = fixture.replies.getValue(HestiaAlarmModePath)
        fixture.replies[HestiaAlarmModePath] = { HestiaResponse(403) }
        fixture.setMode()
        runCurrent()
        fixture.store.acknowledge("e1")
        runCurrent()
        assertTrue(fixture.ui.events.first().isAcknowledged)
        assertEquals(HestiaAlarmFailure.ModeRefused, fixture.ui.failure)

        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(403) }
        fixture.store.acknowledge("e2")
        runCurrent()
        fixture.replies[HestiaAlarmModePath] = mode
        fixture.setMode()
        runCurrent()
        assertNull(fixture.ui.failure)
        assertEquals(mapOf("e2" to HestiaAlarmFailure.AcknowledgeRefused), fixture.ui.notAcknowledged)
    }

    @Test
    fun aRefusedReadHidesEverythingUntilAFreshCheckAndRead() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, Devices) }
        fixture.store.open()
        runCurrent()
        val before = fixture.ui
        fixture.store.devices.open()
        runCurrent()
        fixture.store.devices.requestRemoval("d1")
        assertEquals("d1", fixture.store.devices.ui.value?.pendingRemoval?.id)
        fixture.replies[HestiaAlarmAckPath] = { HestiaResponse(500) }
        fixture.store.acknowledge("e1")
        runCurrent()
        assertEquals(mapOf("e1" to HestiaAlarmFailure.Acknowledge), fixture.ui.notAcknowledged)
        fixture.store.requestMode(AlarmMode.Armed)

        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(403) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(Hidden, fixture.ui)
        // The open removal confirmation is gone along with the rows.
        assertEquals(HestiaAlarmDevicesUi(failure = HestiaAlarmDevicesFailure.Forbidden), fixture.store.devices.ui.value)
        assertEquals(1, fixture.denied)

        // Nothing is read before the check confirms the access.
        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(200, Events) }
        fixture.sent.clear()
        fixture.store.bind()
        fixture.store.refreshLive()
        fixture.store.devices.refresh()
        runCurrent()
        assertTrue(fixture.sent.isEmpty())
        assertEquals(Hidden, fixture.ui)

        val status = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmStatusPath] = status
        fixture.confirmAccess()
        runCurrent()
        fixture.store.bind()
        assertEquals(Hidden.copy(isLoading = true), fixture.ui)
        status.complete(HestiaResponse(503))
        runCurrent()
        assertEquals(HestiaAlarmUi(failure = HestiaAlarmFailure.Load), fixture.ui)

        // Reads recover, and the open device list with them.
        fixture.held.clear()
        fixture.store.refresh()
        runCurrent()
        assertEquals(before, fixture.ui)
        assertEquals(listOf("d1"), fixture.store.devices.ui.value?.devices?.map { it.id })
        assertNull(fixture.store.devices.ui.value?.failure)
    }

    @Test
    fun aReadRefusedAgainAfterAConfirmingCheckWaitsForTheNextPoll() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        // A refused page hides the list as well.
        fixture.eventPages = { HestiaResponse(403) }
        fixture.store.loadMore()
        runCurrent()
        assertEquals(Hidden, fixture.ui)
        assertEquals(1, fixture.denied)
        fixture.confirmAccess()
        runCurrent()
        fixture.store.bind()
        runCurrent()
        assertEquals(Hidden, fixture.ui)
        assertEquals(1, fixture.denied)
        assertEquals(2, fixture.count(HestiaAlarmStatusPath))

        // A foreground check that confirms the access reads once more.
        fixture.confirmAccess()
        runCurrent()
        assertEquals(1, fixture.denied)
        assertEquals(3, fixture.count(HestiaAlarmStatusPath))

        // The poll starts over.
        fixture.eventPages = null
        fixture.store.refreshLive()
        assertEquals(2, fixture.denied)
        fixture.confirmAccess()
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertTrue(fixture.ui.canControl)
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aMemberCanRecoverFromAFailedReloadAfterAccessWasConfirmed() = runTest {
        val fixture = Fixture(backgroundScope, canManageUsers = false)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.open()
        runCurrent()
        assertEquals(Hidden, fixture.ui)
        assertEquals(1, fixture.denied)

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(503) }
        fixture.confirmAccess()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)
        assertNull(fixture.ui.status)

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertTrue(fixture.ui.canControl)
        assertFalse(fixture.ui.canManageDevices)
        assertNull(fixture.ui.failure)
        assertEquals(1, fixture.denied)
    }

    @Test
    fun aMemberCanRecoverWhenASecondRefusalInterruptsTheReload() = runTest {
        val fixture = Fixture(backgroundScope, canManageUsers = false, ackAllSupported = true)
        fixture.store.open()
        runCurrent()

        val bulk = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmAckAllPath] = bulk
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmAckAllPath))

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Forbidden, fixture.ui.failure)
        assertEquals(1, fixture.denied)

        val recovery = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmStatusPath] = recovery
        fixture.confirmAccess()
        runCurrent()
        assertTrue(fixture.ui.isLoading)
        assertEquals(3, fixture.count(HestiaAlarmStatusPath))
        val eventReads = fixture.count(HestiaAlarmEventsPath)

        bulk.complete(HestiaResponse(403))
        runCurrent()
        assertEquals(2, fixture.denied)
        fixture.access = null
        fixture.retryAlarm = true
        fixture.store.bind()
        assertEquals(Hidden, fixture.ui)

        recovery.complete(HestiaResponse(200, Status.replace("\"auto\"", "\"armed\"")))
        runCurrent()
        assertEquals(Hidden, fixture.ui)
        assertEquals(eventReads, fixture.count(HestiaAlarmEventsPath))

        fixture.held.remove(HestiaAlarmStatusPath)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.retryAlarm = false
        fixture.confirmAccess()
        runCurrent()
        assertEquals(4, fixture.count(HestiaAlarmStatusPath))
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertFalse(fixture.ui.isLoading)
        assertNull(fixture.ui.failure)
    }

    @Test
    fun aMemberStopsRefreshingAfterTheReloadIsRefusedAgain() = runTest {
        val fixture = Fixture(backgroundScope, canManageUsers = false)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(503) }
        fixture.confirmAccess()
        runCurrent()
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(Hidden, fixture.ui)
        repeat(3) {
            fixture.store.refreshLive()
            runCurrent()
        }
        assertEquals(3, fixture.count(HestiaAlarmStatusPath))
        assertEquals(1, fixture.denied)
    }

    @Test
    fun theOpenDeviceListReloadsWhenControlReturnsAfterViewing() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, Devices) }
        fixture.store.open()
        runCurrent()
        fixture.store.devices.open()
        runCurrent()
        assertEquals(listOf("d1"), fixture.store.devices.ui.value?.devices?.map { it.id })

        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(403) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(HestiaAlarmDevicesFailure.Forbidden, fixture.store.devices.ui.value?.failure)

        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(200, Events) }
        fixture.canControl = false
        fixture.confirmAccess()
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertNull(fixture.store.devices.ui.value?.devices)
        assertEquals(1, fixture.count(HestiaAlarmDevicesPath))

        fixture.canControl = true
        fixture.confirmAccess()
        runCurrent()
        fixture.store.bind()
        runCurrent()
        assertEquals(listOf("d1"), fixture.store.devices.ui.value?.devices?.map { it.id })
        assertNull(fixture.store.devices.ui.value?.failure)
        assertEquals(2, fixture.count(HestiaAlarmDevicesPath))
    }

    @Test
    fun aLiveUpdateReadsTheOpenDeviceListAndAFailedReadChangesNothing() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(200, Devices) }
        fixture.store.open()
        runCurrent()
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(0, fixture.count(HestiaAlarmDevicesPath))
        fixture.store.devices.open()
        runCurrent()
        fixture.store.devices.requestRemoval("d1")
        val shown = checkNotNull(fixture.store.devices.ui.value)
        assertEquals("d1", shown.pendingRemoval?.id)

        for (code in listOf(503, 404, 429)) {
            fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(code) }
            fixture.store.refreshLive()
            runCurrent()
            assertEquals(shown, fixture.store.devices.ui.value)
        }
        assertEquals(0, fixture.denied)
        assertEquals(4, fixture.count(HestiaAlarmDevicesPath))

        fixture.replies[HestiaAlarmDevicesPath] = { HestiaResponse(403) }
        fixture.store.refreshLive()
        runCurrent()
        assertNull(fixture.store.devices.ui.value?.devices)
        assertNull(fixture.store.devices.ui.value?.pendingRemoval)
        assertEquals(HestiaAlarmDevicesFailure.Forbidden, fixture.store.devices.ui.value?.failure)
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertEquals(1, fixture.denied)
    }

    @Test
    fun reopeningTheScreenDoesNotClearARefusal() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.open()
        runCurrent()
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.store.close()
        fixture.store.open()
        runCurrent()
        assertEquals(Hidden, fixture.ui)
        assertEquals(1, fixture.count(HestiaAlarmStatusPath))

        fixture.confirmAccess()
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)

        // Confirmed while the screen was closed: it reads on opening.
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.refresh()
        runCurrent()
        fixture.store.close()
        fixture.confirmAccess()
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.store.open()
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
    }

    @Test
    fun aWriteInFlightStaysSingleThroughARefusedRead() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val mode = CompletableDeferred<HestiaResponse>()
        val ack = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmModePath] = mode
        fixture.held[HestiaAlarmAckPath] = ack
        fixture.setMode()
        fixture.store.acknowledge("e1")
        runCurrent()
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(Hidden.copy(changingMode = AlarmMode.Armed, acknowledging = setOf("e1")), fixture.ui)

        mode.complete(HestiaResponse(429))
        ack.complete(HestiaResponse(403))
        runCurrent()
        assertEquals(Hidden, fixture.ui)
    }

    @Test
    fun modeAndAcknowledgementStopBeingBusyAfterAFailedRecheck() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val mode = CompletableDeferred<HestiaResponse>()
        val ack = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmModePath] = mode
        fixture.held[HestiaAlarmAckPath] = ack
        fixture.setMode()
        fixture.store.acknowledge("e1")
        runCurrent()

        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.refresh()
        runCurrent()
        assertEquals(1, fixture.denied)
        fixture.access = null
        fixture.retryAlarm = true
        fixture.store.bind()
        assertEquals(Hidden.copy(changingMode = AlarmMode.Armed, acknowledging = setOf("e1")), fixture.ui)

        mode.complete(fixture.replies.getValue(HestiaAlarmModePath)())
        ack.complete(fixture.replies.getValue(HestiaAlarmAckPath)())
        runCurrent()
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status) }
        fixture.retryAlarm = false
        fixture.confirmAccess()
        runCurrent()
        assertTrue(fixture.ui.canControl)
        assertNull(fixture.ui.changingMode)
        assertTrue(fixture.ui.acknowledging.isEmpty())
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertFalse(fixture.ui.events.first().isAcknowledged)

        fixture.held.clear()
        fixture.setMode()
        fixture.store.acknowledge("e1")
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmModePath))
        assertEquals(2, fixture.count(HestiaAlarmAckPath))
    }

    @Test
    fun loadMoreAppendsOnceAndARaceWithAReloadIsDropped() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val page = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmEventsPath] = page
        fixture.store.loadMore()
        fixture.store.loadMore()
        runCurrent()
        assertTrue(fixture.ui.isLoadingMore)
        page.complete(HestiaResponse(200, """{"events":[${event("e2", "pending")},${event("e3", "cancelled")}],"next_cursor":null}"""))
        runCurrent()
        assertEquals(listOf("e1", "e2", "e3"), fixture.ui.events.map { it.id })
        assertFalse(fixture.ui.hasMoreEvents)
        assertEquals(1, fixture.sent.count { it.query["cursor"] == "9:e2" })
        fixture.store.loadMore()
        runCurrent()
        assertEquals(1, fixture.sent.count { it.query["cursor"] != null })
    }

    @Test
    fun liveAlarmFramesReloadUntilTheScreenCloses() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        val watcher = launch { fixture.store.watch() }
        fixture.frames.trySend(Unit)
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmStatusPath))
        fixture.store.close()
        fixture.frames.trySend(Unit)
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmStatusPath))
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(watcher.isCompleted)
    }

    /** Opens the list at e1..e4: page one, then one Load more. */
    private fun TestScope.openTwoPages(fixture: Fixture) {
        fixture.eventPages = { cursor -> if (cursor == null) page("9:e2", "e1", "e2") else page("8:e4", "e3", "e4") }
        fixture.store.open()
        runCurrent()
        fixture.store.loadMore()
        runCurrent()
        assertEquals(listOf("e1", "e2", "e3", "e4"), fixture.ids())
        fixture.sent.clear()
    }

    private fun Fixture.ids() = ui.events.map { it.id }

    private fun Fixture.cursors() = sent.filter { it.path == HestiaAlarmEventsPath }.map { it.query["cursor"] }

    @Test
    fun aLiveReloadCoversTheLoadedRowsAndAPullStartsOver() = runTest {
        val fixture = Fixture(backgroundScope)
        openTwoPages(fixture)
        // Page one has no event in common with the list, and e1 was acknowledged elsewhere.
        fixture.eventPages = { cursor ->
            when (cursor) {
                null -> page("c1", "n1", "n2")
                "c1" -> HestiaResponse(
                    200,
                    """{"events":[${event("e1", "fired", acked = true)},${event("e2", "fired")}],"next_cursor":"c2"}""",
                )
                else -> error("Unexpected cursor")
            }
        }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(listOf("n1", "n2", "e1", "e2"), fixture.ids())
        assertTrue(fixture.ui.events[2].isAcknowledged)
        assertEquals("c2", fixture.ui.nextCursor)
        assertEquals(listOf(null, "c1"), fixture.cursors())

        fixture.store.refresh()
        runCurrent()
        assertEquals(listOf("n1", "n2"), fixture.ids())
        assertEquals("c1", fixture.ui.nextCursor)
    }

    @Test
    fun aLiveReloadKeepsEveryLoadedPageAndEndsAtAPageWithoutNewRows() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.eventPages = { cursor -> (cursor?.toInt() ?: 0).let { page("${it + 1}", "e$it") } }
        fixture.store.open()
        runCurrent()
        repeat(6) {
            fixture.store.loadMore()
            runCurrent()
        }
        assertEquals(7, fixture.ui.events.size)
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(List(7) { "e$it" }, fixture.ids())
        assertEquals("7", fixture.ui.nextCursor)

        fixture.sent.clear()
        fixture.eventPages = { page("again", "e0") }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(listOf("e0"), fixture.ids())
        assertEquals(listOf(null, "again"), fixture.cursors())
        assertNull("Load more cannot repeat the same page", fixture.ui.nextCursor)

        fixture.store.refresh()
        runCurrent()
        assertEquals("again", fixture.ui.nextCursor)
        fixture.store.loadMore()
        runCurrent()
        assertEquals(listOf("e0"), fixture.ids())
        assertNull(fixture.ui.nextCursor)

        fixture.store.refreshLive()
        runCurrent()
        assertNull("A live refresh does not bring it back", fixture.ui.nextCursor)

        fixture.eventPages = { page(null) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(emptyList<String>(), fixture.ids())
        fixture.eventPages = { page("again", "e0") }
        fixture.store.refreshLive()
        runCurrent()
        assertNull("Nor does one after an empty list", fixture.ui.nextCursor)
        fixture.store.refresh()
        runCurrent()
        assertEquals("A pull starts over", "again", fixture.ui.nextCursor)
    }

    @Test
    fun aLaterPageThatFailsKeepsTheWholeList() = runTest {
        val fixture = Fixture(backgroundScope)
        openTwoPages(fixture)
        fixture.eventPages = { cursor -> if (cursor == null) page("c1", "n1", "n2") else HestiaResponse(500) }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(listOf("e1", "e2", "e3", "e4"), fixture.ids())
        assertEquals("8:e4", fixture.ui.nextCursor)
        assertEquals(HestiaAlarmFailure.Load, fixture.ui.failure)
        assertFalse(fixture.ui.isLoading)
    }

    @Test
    fun aLoadMoreWaitsForTheReloadAndSurvivesOne() = runTest {
        val fixture = Fixture(backgroundScope)
        openTwoPages(fixture)
        fixture.eventPages = { cursor ->
            when (cursor) {
                null -> page("9:e2", "e1", "e2")
                "9:e2" -> page("8:e4", "e3", "e4")
                "8:e4" -> page("7:e5", "e5")
                else -> page(null, "e6")
            }
        }
        // Asked for during a reload: it waits.
        val reload = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmEventsPath] = reload
        fixture.store.refreshLive()
        fixture.store.loadMore()
        runCurrent()
        assertTrue(fixture.ui.isLoadingMore)
        assertEquals(listOf<String?>(null), fixture.cursors())
        fixture.held.clear()
        reload.complete(page("9:e2", "e1", "e2"))
        runCurrent()
        assertEquals(listOf("e1", "e2", "e3", "e4", "e5"), fixture.ids())
        assertFalse(fixture.ui.isLoadingMore)

        // In flight when a pull starts over: it runs again afterwards.
        fixture.held[HestiaAlarmEventsPath] = CompletableDeferred()
        fixture.store.loadMore()
        runCurrent()
        fixture.held.clear()
        fixture.store.refresh()
        runCurrent()
        assertEquals(listOf("e1", "e2", "e3", "e4"), fixture.ids())
        assertFalse(fixture.ui.isLoadingMore)
        assertEquals("8:e4", fixture.ui.nextCursor)
    }

    @Test
    fun repeatedLiveUpdatesNeverInterruptAReload() = runTest {
        val fixture = Fixture(backgroundScope)
        openTwoPages(fixture)
        val secondPage = CompletableDeferred<HestiaResponse>()
        fixture.eventPages = { cursor ->
            when (cursor) {
                null -> {
                    if (!secondPage.isCompleted) fixture.held[HestiaAlarmEventsPath] = secondPage
                    page("9:e2", "e1", "e2")
                }
                "9:e2" -> page("8:e4", "e3", "e4")
                else -> page("7:e5", "e5")
            }
        }
        fixture.store.refreshLive()
        runCurrent()
        repeat(5) {
            fixture.store.refreshLive()
            runCurrent()
        }
        fixture.store.loadMore()
        runCurrent()
        assertEquals(listOf(null, "9:e2"), fixture.cursors())

        fixture.held.clear()
        secondPage.complete(page("8:e4", "e3", "e4"))
        runCurrent()
        // The reload, then the waiting Load more, then one reload for all the updates.
        assertEquals(listOf(null, "9:e2", "8:e4", null, "9:e2", "8:e4"), fixture.cursors())
        assertEquals(listOf("e1", "e2", "e3", "e4", "e5"), fixture.ids())
        assertFalse(fixture.ui.isLoading || fixture.ui.isLoadingMore)
    }

    @Test
    fun aLiveUpdateDuringALoadMoreRunsAfterItEvenIfItFails() = runTest {
        val fixture = Fixture(backgroundScope)
        openTwoPages(fixture)
        val more = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmEventsPath] = more
        fixture.store.loadMore()
        runCurrent()
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(listOf<String?>("8:e4"), fixture.cursors())
        fixture.held.clear()
        more.complete(HestiaResponse(500))
        runCurrent()
        assertEquals(listOf("8:e4", null, "9:e2"), fixture.cursors())
        assertNull(fixture.ui.failure)
    }

    @Test
    fun anAcknowledgementCarriesOutThePullItInterrupts() = runTest {
        val fixture = Fixture(backgroundScope)
        openTwoPages(fixture)
        fixture.held[HestiaAlarmEventsPath] = CompletableDeferred()
        fixture.store.refresh()
        runCurrent()
        fixture.held.clear()
        fixture.store.acknowledge("e1")
        runCurrent()
        assertEquals(listOf("e1", "e2"), fixture.ids())
        // The pull is done; later live reloads keep what is loaded.
        fixture.store.loadMore()
        runCurrent()
        fixture.store.refreshLive()
        runCurrent()
        assertEquals(listOf("e1", "e2", "e3", "e4"), fixture.ids())
    }

    @Test
    fun aRefusedStreamIsReplacedByABoundedPoll() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.streamFailure = HestiaFailure(HestiaFailureKind.Forbidden)
        val watcher = launch { fixture.store.watch() }
        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmStatusPath))
        advanceTimeBy(2)
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmStatusPath))
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(3, fixture.count(HestiaAlarmStatusPath))
        fixture.store.close()
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(watcher.isCompleted)
        assertEquals(3, fixture.count(HestiaAlarmStatusPath))
    }

    @Test
    fun theAccessIsCheckedEveryHalfMinuteWhileTheAlarmIsShown() = runTest {
        val fixture = Fixture(backgroundScope)
        val watcher = launch { fixture.store.watchAccess() }
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(0, fixture.verified)

        fixture.store.open()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, fixture.verified)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(2, fixture.verified)
        // The data has its own poll and stream.
        assertEquals(1, fixture.count(HestiaAlarmStatusPath))

        // A refused read already has a check of its own.
        fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(403) }
        fixture.store.refresh()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(2, fixture.verified)
        watcher.cancel()
    }

    @Test
    fun aQuietAccessCheck401ExpiresTheSessionOnceAndNeverTouchesANewerLogin() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.verifyResult = { HestiaAlarmVerification.Unauthorized }
        val watcher = launch { fixture.store.watchAccess() }
        advanceTimeBy(30_000)
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertEquals(listOf(session), fixture.expired)
        assertTrue(watcher.isCompleted)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf(session), fixture.expired)

        // A late 401 from an earlier login never closes or expires a newer login.
        fixture.expired.clear()
        val held = CompletableDeferred<HestiaAlarmVerification>()
        fixture.verifyResult = { held.await() }
        fixture.store.open()
        runCurrent()
        val secondWatcher = launch { fixture.store.watchAccess() }
        advanceTimeBy(30_000)
        runCurrent()

        val newer = HestiaSession(origin, "fixture-other", "fixture-other-session")
        fixture.access = HestiaAlarmAccess(newer, true, canManageUsers = true)
        fixture.store.bind()
        fixture.store.open()
        runCurrent()
        held.complete(HestiaAlarmVerification.Unauthorized)
        runCurrent()
        assertEquals(AlarmMode.Auto, fixture.ui.status?.mode)
        assertTrue(fixture.expired.isEmpty())
        assertFalse(secondWatcher.isCompleted)
        secondWatcher.cancel()
    }

    @Test
    fun pollingReadsImmediatelyOnReturnButLeavesTheFirstReadToOpen() = runTest {
        for (canManageUsers in listOf(false, true)) {
            val fixture = Fixture(backgroundScope, canManageUsers = canManageUsers)
            fixture.store.open()
            val first = launch { fixture.store.watch(canReadEvents = false) }
            runCurrent()
            assertEquals(1, fixture.count(HestiaAlarmStatusPath))
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(2, fixture.count(HestiaAlarmStatusPath))
            first.cancel()

            fixture.replies[HestiaAlarmStatusPath] = { HestiaResponse(200, Status.replace("auto", "armed")) }
            val resumed = launch { fixture.store.watch(canReadEvents = false) }
            runCurrent()
            assertEquals(3, fixture.count(HestiaAlarmStatusPath))
            assertEquals(AlarmMode.Armed, fixture.ui.status?.mode)
            resumed.cancel()

            fixture.store.close()
            fixture.store.open()
            val reopened = launch { fixture.store.watch(canReadEvents = false) }
            runCurrent()
            assertEquals(4, fixture.count(HestiaAlarmStatusPath))
            reopened.cancel()
        }
    }

    @Test
    fun aNetworkDropReloadsAndReconnects() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.open()
        runCurrent()
        fixture.streamFailure = HestiaFailure(HestiaFailureKind.Network)
        val watcher = launch { fixture.store.watch() }
        runCurrent()
        fixture.streamFailure = null
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmStatusPath))
        fixture.frames.trySend(Unit)
        runCurrent()
        assertEquals(3, fixture.count(HestiaAlarmStatusPath))
        watcher.cancel()
    }

    @Test
    fun acknowledgeAllGateRequiresSupportControlAndUnacknowledgedFiredEvent() = runTest {
        // Unsupported server hides the button even with alarm.control and fired events.
        val unsupported = Fixture(backgroundScope, canControl = true, ackAllSupported = false)
        unsupported.store.open()
        runCurrent()
        assertFalse(unsupported.ui.ackAllSupported)
        assertFalse(unsupported.ui.canAcknowledgeAll)
        unsupported.store.requestAcknowledgeAll()
        assertNull(unsupported.ui.pendingAckAll)

        // Without alarm.control, the button is hidden and features are not even probed.
        val readOnly = Fixture(backgroundScope, canControl = false, ackAllSupported = true)
        readOnly.store.open()
        runCurrent()
        assertFalse(readOnly.ui.canAcknowledgeAll)
        assertEquals(0, readOnly.count(HestiaAuthFeaturesPath))
        readOnly.store.requestAcknowledgeAll()
        assertNull(readOnly.ui.pendingAckAll)

        // With support and control, but no unacknowledged fired event, the button stays hidden.
        val noneFired = Fixture(backgroundScope, canControl = true, ackAllSupported = true)
        noneFired.replies[HestiaAlarmEventsPath] = {
            HestiaResponse(
                200,
                """{"events":[${event("e1", "pending")},${event("e2", "cancelled")},${event("e3", "fired", acked = true)}],"next_cursor":null}""",
            )
        }
        noneFired.store.open()
        runCurrent()
        assertFalse(noneFired.ui.canAcknowledgeAll)
        assertEquals(0, noneFired.ui.unacknowledgedFiredCount)

        // With support, control, and unacknowledged fired events, the button is shown.
        val supported = Fixture(backgroundScope, canControl = true, ackAllSupported = true)
        supported.store.open()
        runCurrent()
        assertTrue(supported.ui.ackAllSupported)
        assertTrue(supported.ui.canAcknowledgeAll)
        assertEquals(2, supported.ui.unacknowledgedFiredCount)
    }

    @Test
    fun acknowledgeAllCapturesBoundaryAtDialogOpenIsSingleFlightAndReloadsOnSuccess() = runTest {
        val fixture = Fixture(backgroundScope, ackAllSupported = true)
        fixture.replies[HestiaAlarmEventsPath] = {
            HestiaResponse(
                200,
                """{"events":[
                    ${event("e-cancelled", "cancelled", occurredAt = 50.0)},
                    ${event("e-pending", "pending", occurredAt = 40.0)},
                    ${event("e-acked-b", "fired", acked = true, occurredAt = 30.0)},
                    ${event("e-acked-a", "fired", acked = true, occurredAt = 30.0)},
                    ${event("e-fired-2", "fired", occurredAt = 20.0)},
                    ${event("e-fired-1", "fired", occurredAt = 10.0)}
                ],"next_cursor":null}""",
            )
        }
        fixture.store.open()
        runCurrent()
        assertTrue(fixture.ui.canAcknowledgeAll)
        assertEquals(2, fixture.ui.unacknowledgedFiredCount)

        fixture.store.requestAcknowledgeAll()
        assertEquals(HestiaAlarmAckAllConfirmation("e-acked-b"), fixture.ui.pendingAckAll)
        assertEquals(0, fixture.count(HestiaAlarmAckAllPath))

        // Cancel clears the dialog without sending.
        fixture.store.cancelAcknowledgeAll()
        assertNull(fixture.ui.pendingAckAll)

        // Open again; a newer fired event arrives before confirmation, but the captured boundary stays put.
        fixture.store.requestAcknowledgeAll()
        assertEquals("e-acked-b", fixture.ui.pendingAckAll?.boundaryEventId)
        fixture.replies[HestiaAlarmEventsPath] = {
            HestiaResponse(
                200,
                """{"events":[
                    ${event("e-newer-fired", "fired", occurredAt = 60.0)},
                    ${event("e-acked-b", "fired", acked = true, occurredAt = 30.0)},
                    ${event("e-fired-2", "fired", occurredAt = 20.0)},
                    ${event("e-fired-1", "fired", occurredAt = 10.0)}
                ],"next_cursor":null}""",
            )
        }
        fixture.store.refreshLive()
        runCurrent()
        assertEquals("e-acked-b", fixture.ui.pendingAckAll?.boundaryEventId)

        // Single-flight while in flight.
        val ackAllReply = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmAckAllPath] = ackAllReply
        fixture.store.confirmAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        fixture.store.requestAcknowledgeAll()
        runCurrent()
        assertTrue(fixture.ui.acknowledgingAll)
        assertNull(fixture.ui.pendingAckAll)
        assertEquals(1, fixture.count(HestiaAlarmAckAllPath))
        assertEquals("""{"through":"e-acked-b"}""", fixture.sent.single { it.path == HestiaAlarmAckAllPath }.body)

        // On success, reloads events.
        fixture.replies[HestiaAlarmEventsPath] = {
            HestiaResponse(
                200,
                """{"events":[
                    ${event("e-newer-fired", "fired", occurredAt = 60.0)},
                    ${event("e-acked-b", "fired", acked = true, occurredAt = 30.0)},
                    ${event("e-fired-2", "fired", acked = true, occurredAt = 20.0)},
                    ${event("e-fired-1", "fired", acked = true, occurredAt = 10.0)}
                ],"next_cursor":null}""",
            )
        }
        val statusBefore = fixture.count(HestiaAlarmStatusPath)
        ackAllReply.complete(HestiaResponse(200, """{"ok":true,"acknowledged":2}"""))
        runCurrent()
        assertFalse(fixture.ui.acknowledgingAll)
        assertNull(fixture.ui.ackAllNotice)
        assertEquals(statusBefore + 1, fixture.count(HestiaAlarmStatusPath))
        assertEquals(1, fixture.ui.unacknowledgedFiredCount)
    }

    @Test
    fun lateUnsupportedAckAllFromAnOldSessionDoesNotDisableItsReplacementOnTheSameServer() = runTest {
        for (code in listOf(404, 405)) {
            val fixture = Fixture(backgroundScope, ackAllSupported = true)
            fixture.store.open()
            runCurrent()

            val oldReply = CompletableDeferred<HestiaResponse>()
            fixture.held[HestiaAlarmAckAllPath] = oldReply
            fixture.store.requestAcknowledgeAll()
            fixture.store.confirmAcknowledgeAll()
            runCurrent()
            assertEquals(1, fixture.count(HestiaAlarmAckAllPath))

            fixture.store.close()
            fixture.access = HestiaAlarmAccess(HestiaSession(origin, "fixture-manager", "replacement"), true, true)
            fixture.store.open()
            runCurrent()
            assertTrue(fixture.ui.canAcknowledgeAll)

            oldReply.complete(HestiaResponse(code))
            runCurrent()
            fixture.store.bind()
            assertTrue("Late HTTP $code disabled the replacement session", fixture.ui.canAcknowledgeAll)
        }
    }

    @Test
    fun acknowledgeAllHidesButtonForServerOn404Or405WithoutErrorAndKeepsPerEventAck() = runTest {
        for (fallback in listOf(HestiaResponse(404), HestiaResponse(405))) {
            val fixture = Fixture(backgroundScope, ackAllSupported = true)
            fixture.store.open()
            runCurrent()
            assertTrue(fixture.ui.canAcknowledgeAll)

            fixture.replies[HestiaAlarmAckAllPath] = { fallback }
            fixture.store.requestAcknowledgeAll()
            fixture.store.confirmAcknowledgeAll()
            runCurrent()
            assertFalse(fixture.ui.ackAllSupported)
            assertFalse(fixture.ui.canAcknowledgeAll)
            assertFalse(fixture.ui.acknowledgingAll)
            assertNull(fixture.ui.ackAllNotice)
            assertNull(fixture.ui.failure)

            // Refresh and reopen on the same server keep the button hidden without re-probing.
            val probes = fixture.count(HestiaAuthFeaturesPath)
            fixture.store.refresh()
            runCurrent()
            fixture.store.close()
            fixture.store.open()
            runCurrent()
            assertFalse(fixture.ui.canAcknowledgeAll)
            assertEquals(probes, fixture.count(HestiaAuthFeaturesPath))

            // Per-event acknowledgement still works.
            fixture.store.acknowledge("e1")
            runCurrent()
            assertTrue(fixture.ui.events.first().isAcknowledged)

            // A different server is probed fresh and shows the button.
            val otherOrigin = checkNotNull(HestiaOrigin.parse("https://other.example.test"))
            fixture.store.close()
            fixture.access = HestiaAlarmAccess(HestiaSession(otherOrigin, "fixture-manager", "other-session"), true, true)
            fixture.store.open()
            runCurrent()
            assertTrue(fixture.ui.canAcknowledgeAll)
        }
    }

    @Test
    fun lateUnsupportedAckAllDisablesTheButtonAfterReopeningTheSameLogin() = runTest {
        for (code in listOf(404, 405)) {
            val fixture = Fixture(backgroundScope, ackAllSupported = true)
            fixture.store.open()
            runCurrent()
            val reply = CompletableDeferred<HestiaResponse>()
            fixture.held[HestiaAlarmAckAllPath] = reply
            fixture.store.requestAcknowledgeAll()
            fixture.store.confirmAcknowledgeAll()
            runCurrent()

            fixture.store.close()
            fixture.store.open()
            runCurrent()
            assertTrue(fixture.ui.ackAllSupported)
            assertTrue(fixture.ui.acknowledgingAll)

            reply.complete(HestiaResponse(code))
            runCurrent()
            assertFalse("HTTP $code should hide the button", fixture.ui.canAcknowledgeAll)
            fixture.store.close()
            fixture.store.open()
            runCurrent()
            assertFalse(fixture.ui.ackAllSupported)
        }
    }

    @Test
    fun lateForbiddenAckAllRechecksTheReopenedLoginOnly() = runTest {
        val fixture = Fixture(backgroundScope, ackAllSupported = true)
        val replacement = HestiaSession(origin, "fixture-manager", "replacement")
        for (login in listOf(replacement, session)) {
            fixture.access = HestiaAlarmAccess(session, true, true)
            fixture.store.open()
            runCurrent()
            val reply = CompletableDeferred<HestiaResponse>()
            fixture.held[HestiaAlarmAckAllPath] = reply
            fixture.store.requestAcknowledgeAll()
            fixture.store.confirmAcknowledgeAll()
            runCurrent()

            fixture.store.close()
            fixture.access = HestiaAlarmAccess(login, true, true)
            fixture.store.open()
            runCurrent()
            reply.complete(HestiaResponse(403))
            runCurrent()

            assertEquals(if (login === session) 1 else 0, fixture.denied)
            assertEquals(login === session, fixture.access?.isRefused)
            fixture.store.close()
        }
    }

    @Test
    fun reopeningTheSameSessionKeepsBulkAcknowledgementSingleFlightUntilTheWriteSettles() = runTest {
        val fixture = Fixture(backgroundScope, ackAllSupported = true)
        fixture.store.open()
        runCurrent()

        val reply = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmAckAllPath] = reply
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmAckAllPath))

        fixture.store.close()
        fixture.store.open()
        runCurrent()
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(1, fixture.count(HestiaAlarmAckAllPath))
        assertTrue(fixture.ui.acknowledgingAll)
        assertNull(fixture.ui.pendingAckAll)

        val reads = fixture.count(HestiaAlarmStatusPath)
        reply.complete(HestiaResponse(200, """{"ok":true,"acknowledged":1}"""))
        runCurrent()
        assertFalse(fixture.ui.acknowledgingAll)
        assertEquals(reads + 1, fixture.count(HestiaAlarmStatusPath))
        fixture.held.remove(HestiaAlarmAckAllPath)
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(2, fixture.count(HestiaAlarmAckAllPath))
    }

    @Test
    fun acknowledgeAllHandles429WaitTime409And404ListChanged403RefusalAnd401SessionExpiry() = runTest {
        val fixture = Fixture(backgroundScope, ackAllSupported = true)
        fixture.store.open()
        runCurrent()

        // 429 with Retry-After
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(429, retryAfter = "18") }
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(HestiaAlarmAckAllNotice.RateLimited(18), fixture.ui.ackAllNotice)
        assertTrue(fixture.ui.canAcknowledgeAll)

        // 429 without Retry-After
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(429) }
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(HestiaAlarmAckAllNotice.RateLimited(null), fixture.ui.ackAllNotice)

        // 409 reloads and says the list changed, preserving the notice after reload finishes.
        val before409 = fixture.count(HestiaAlarmStatusPath)
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(409, """{"ok":false,"error":"alarm_event_not_fired"}""") }
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(before409 + 1, fixture.count(HestiaAlarmStatusPath))
        assertEquals(HestiaAlarmAckAllNotice.ListChanged, fixture.ui.ackAllNotice)

        // 404 alarm_event_missing reloads and says the list changed (does NOT hide button).
        val before404 = fixture.count(HestiaAlarmStatusPath)
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(404, """{"ok":false,"error":"alarm_event_missing"}""") }
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(before404 + 1, fixture.count(HestiaAlarmStatusPath))
        assertEquals(HestiaAlarmAckAllNotice.ListChanged, fixture.ui.ackAllNotice)
        assertTrue(fixture.ui.ackAllSupported)

        // 503 shows failure without hiding the button.
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(503) }
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(HestiaAlarmAckAllNotice.Failed, fixture.ui.ackAllNotice)
        assertTrue(fixture.ui.ackAllSupported)

        // 403 behaves like existing ack refusal: keeps screen, sets refusal, marks refused & rechecks.
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(403) }
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertEquals(HestiaAlarmAckAllNotice.Refused, fixture.ui.ackAllNotice)
        assertEquals(1, fixture.denied)
        assertTrue(fixture.access?.isRefused == true)

        // Manual refresh clears the ack-all notice.
        fixture.confirmAccess()
        fixture.store.refresh()
        runCurrent()
        assertNull(fixture.ui.ackAllNotice)

        // 401 closes the screen and expires the session.
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(401) }
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()
        assertNull(fixture.store.ui.value)
        assertEquals(listOf(session), fixture.expired)
    }

    @Test
    fun acknowledgeAllIsOfferedOnlyWhenHestiaCanAcknowledgeSomething() = runTest {
        suspend fun offered(cursor: String?, vararg events: String): Boolean {
            val fixture = Fixture(backgroundScope, ackAllSupported = true)
            fixture.replies[HestiaAlarmEventsPath] = {
                HestiaResponse(
                    200,
                    """{"events":[${events.joinToString()}],"next_cursor":${cursor?.let { "\"$it\"" }}}""",
                )
            }
            fixture.store.open()
            runCurrent()
            fixture.store.requestAcknowledgeAll()
            assertEquals(fixture.ui.canAcknowledgeAll, fixture.ui.pendingAckAll != null)
            return fixture.ui.canAcknowledgeAll
        }

        val acked = event("new", "fired", acked = true, occurredAt = 30.0, fireAt = 40.0)
        assertTrue(offered(null, acked, event("old", "fired", occurredAt = 20.0, fireAt = 40.0)))
        // It fired after the newest event did.
        assertFalse(offered(null, acked, event("old", "fired", occurredAt = 20.0, fireAt = 41.0)))
        assertFalse(offered(null, acked, event("old", "fired", occurredAt = 20.0, fireAt = null)))
        // An undated boundary covers only itself.
        val undated = event("new", "fired", acked = true, occurredAt = 30.0, fireAt = null)
        assertFalse(offered("more", undated, event("old", "fired", occurredAt = 20.0)))
        assertTrue(offered(null, event("new", "fired", occurredAt = 30.0, fireAt = null)))
        // An eligible event may be on a page that is not loaded yet.
        assertTrue(offered("more", acked, event("old", "fired", occurredAt = 20.0, fireAt = 41.0)))
    }

    @Test
    fun acknowledgeAllIsWithdrawnOnceDoneUntilAnotherFireIsEligible() = runTest {
        for (acknowledged in listOf(0, 3)) {
            acknowledgeAllIsWithdrawnOnceDone(acknowledged)
        }
    }

    private fun TestScope.acknowledgeAllIsWithdrawnOnceDone(acknowledged: Int) {
        val fixture = Fixture(backgroundScope, ackAllSupported = true)
        val late = event("old", "fired", occurredAt = 20.0, fireAt = 41.0)
        val acked = event("new", "fired", acked = true, occurredAt = 30.0, fireAt = 40.0)
        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(200, """{"events":[$acked,$late],"next_cursor":"more"}""") }
        fixture.replies[HestiaAlarmAckAllPath] = { HestiaResponse(200, """{"ok":true,"acknowledged":$acknowledged}""") }
        fixture.store.open()
        runCurrent()
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()

        assertEquals(1, fixture.count(HestiaAlarmAckAllPath))
        assertFalse(fixture.ui.canAcknowledgeAll)
        // The event itself can still be acknowledged.
        assertEquals(1, fixture.ui.unacknowledgedFiredCount)

        // The clock stepped back: the same boundary covers this fire, and the list shows it.
        val earlier = event("earlier", "fired", occurredAt = 25.0, fireAt = 35.0)
        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(200, """{"events":[$acked,$earlier,$late],"next_cursor":"more"}""") }
        fixture.store.refreshLive()
        runCurrent()
        assertTrue(fixture.ui.canAcknowledgeAll)

        val newer = event("newer", "fired", occurredAt = 50.0)
        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(200, """{"events":[$newer,$acked,$late],"next_cursor":"more"}""") }
        fixture.store.refreshLive()
        runCurrent()
        assertTrue(fixture.ui.canAcknowledgeAll)
    }

    @Test
    fun aBulkReplyAfterReopeningStillWithdrawsTheAction() = runTest {
        val fixture = Fixture(backgroundScope, ackAllSupported = true)
        val late = event("old", "fired", occurredAt = 20.0, fireAt = 41.0)
        val acked = event("new", "fired", acked = true, occurredAt = 30.0, fireAt = 40.0)
        fixture.replies[HestiaAlarmEventsPath] = { HestiaResponse(200, """{"events":[$acked,$late],"next_cursor":"more"}""") }
        fixture.store.open()
        runCurrent()
        val reply = CompletableDeferred<HestiaResponse>()
        fixture.held[HestiaAlarmAckAllPath] = reply
        fixture.store.requestAcknowledgeAll()
        fixture.store.confirmAcknowledgeAll()
        runCurrent()

        fixture.store.close()
        fixture.store.open()
        runCurrent()
        assertTrue(fixture.ui.canAcknowledgeAll)
        reply.complete(HestiaResponse(200, """{"ok":true,"acknowledged":0}"""))
        runCurrent()

        assertFalse(fixture.ui.canAcknowledgeAll)
    }

    @Test
    fun acknowledgingTheNewestFireKeepsItsFireTimeForTheRest() = runTest {
        val fixture = Fixture(backgroundScope, ackAllSupported = true)
        fixture.replies[HestiaAlarmEventsPath] = {
            HestiaResponse(
                200,
                """{"events":[${event("e1", "fired", occurredAt = 30.0)},${event("e2", "fired", occurredAt = 20.0)}],"next_cursor":null}""",
            )
        }
        fixture.replies[HestiaAlarmAckPath] = {
            HestiaResponse(
                200,
                """{"ok":true,"event":{"id":"e1","node":1,"kind":"door","occurred_at":30,"state":"fired",
                    "acked_by":"fixture-manager","acked_at":31}}""",
            )
        }
        fixture.store.open()
        runCurrent()
        fixture.store.acknowledge("e1")
        runCurrent()

        assertEquals(1, fixture.ui.unacknowledgedFiredCount)
        assertTrue(fixture.ui.canAcknowledgeAll)
    }

    private companion object {
        fun page(cursor: String?, vararg ids: String) = HestiaResponse(
            200,
            """{"events":[${ids.joinToString { event(it, "fired") }}],"next_cursor":${if (cursor == null) "null" else "\"$cursor\""}}""",
        )

        fun event(
            id: String,
            state: String,
            acked: Boolean = false,
            occurredAt: Double = 10.0,
            fireAt: Double? = occurredAt.takeIf { state == "fired" },
        ) =
            """{"id":"$id","node":1,"kind":"door","occurred_at":$occurredAt,"state":"$state","fire_at":$fireAt,
               "acked_by":${if (acked) "\"fixture-manager\"" else "null"},"acked_at":${if (acked) "11" else "null"}}"""

        const val FeaturesAckAll = """{"auth_contract":2,"features":["capabilities"],"qr_origin":null,"budget_native_edit":false,"budget_delegated_read":false,"receipt_device_group_detail":false,"receipt_device_evidence":false,"receipt_device_transaction_search":false}"""
        const val FeaturesLegacy = """{"auth_contract":2,"features":["capabilities"],"qr_origin":null}"""
        val Status = """{"mode":"auto","mode_set_by":null,"mode_set_at":1,"effective_armed":false,"household":"occupied",
            "members":[{"username":"fixture-manager","presence":"home"}],"last_event":${event("e1", "fired")}}"""
        fun statusWithUncounted(members: String) = """{"mode":"auto","effective_armed":false,"household":"unknown",
            "members":[$members],"last_event":null,"auto_idle_reason":"member_not_counted","uncounted_members":[
            {"username":"gone","status":"missing"},{"username":"kept","status":"held"},{"username":"excused","status":"left_out"},
            {"username":"phoneless","status":"never_counted"},{"username":"future","status":"on_holiday"}]}"""
        /** With the last member left out, Auto arms an empty home. Taking that back disarms it. */
        fun saved(leftOut: Boolean, username: String = "gone") =
            """{"ok":true,"username":"$username","left_out":$leftOut,"effective_armed":$leftOut}"""
        val Hidden = HestiaAlarmUi(failure = HestiaAlarmFailure.Forbidden)
        const val Devices = """{"devices":[{"device_id":"d1","username":"fixture-user","device_name":"Synthetic Phone",
            "platform":"ios","state":"away","last_seen_at":1800000000,"enrolled_at":1799000000,"silent":false}]}"""
        val Events = """{"events":[${event("e1", "fired")},${event("e2", "fired")}],"next_cursor":"9:e2"}"""
    }
}
