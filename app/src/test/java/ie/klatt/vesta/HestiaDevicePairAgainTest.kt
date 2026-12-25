package ie.klatt.vesta

import java.io.File
import java.security.KeyStoreException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * "Pair again" has hestia replace the device token in its slot. However that ends, the phone must know which token is
 * still good, and hestia must not be left with one that nobody holds.
 */
class HestiaDevicePairAgainTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun whatHestiaRefusesLeavesTheTokenInUse() = runTest {
        val refusals = listOf(
            400 to "budget_invalid_request",
            401 to "native_session_required",
            403 to "budget_forbidden",
            404 to "budget_receipts_disabled",
            409 to "synthetic_conflict",
            413 to "budget_invalid_request",
            415 to "budget_invalid_request",
        )
        for ((status, code) in refusals) {
            val phone = Phone(backgroundScope) { refused(status, code) }.open()
            val answered = phone.pair()
            phone.assertInUse(Old)
            assertEquals(code, status == 401, answered.ui?.needsSignIn)
            assertEquals(code, HestiaDevicePairingProblem.RequestRejected.takeIf { status != 401 }, answered.problem)
            assertFalse(code, checkNotNull(answered.ui).canPairAgain)

            // A new check offers it again.
            assertTrue(code, checkNotNull(phone.refresh().ui).canPairAgain)
            assertEquals(code, listOf(rotation(Old)), phone.exchanges)
            assertTrue(code, phone.revoked.isEmpty())
        }
    }

    @Test
    fun anAnswerThatProvesNothingLeavesTheTokenUnsettled() = runTest {
        val answers = mapOf<String, () -> HestiaResponse>(
            "no answer" to { throw HestiaFailure(HestiaFailureKind.Network) },
            "half an answer" to { HestiaResponse(200, "{") },
            "a bare 401" to { HestiaResponse(401) },
            "a bare 403" to { HestiaResponse(403) },
            "a bare 404" to { HestiaResponse(404) },
            "a timeout" to { HestiaResponse(408) },
            "a bare conflict" to { HestiaResponse(409) },
            "a proxy's 502" to { HestiaResponse(502) },
            "a 503 with a code" to { refused(503, "budget_unavailable") },
        )
        for ((name, answer) in answers) {
            val phone = Phone(backgroundScope) { answer() }.open()
            val after = phone.pair()
            val rejected = name == "a bare 403" || name == "a bare 404" || name == "a bare conflict"
            assertEquals(name, HestiaDevicePairingProblem.RequestRejected.takeIf { rejected }, after.problem)
            assertEquals(name, HestiaDevicePairingStatus.PairAgain, after.ui?.status)
            assertFalse(name, after.canResetAttempt)
            assertEquals(name, !rejected && name != "a bare 401", after.canPair)
            phone.assertUnsettled()

            // A replacement keeps its slot, so Pair again is offered right away without a reset confirmation.
            val checked = phone.refresh()
            phone.assertUnsettled()
            assertFalse(name, checked.canResetAttempt)
            assertTrue(name, checked.canPair)
            assertEquals(name, R.string.hestia_pairing_pair_again, checked.displayMessage())
            assertEquals(name, 1, phone.exchanges.size)
            assertTrue(name, phone.revoked.isEmpty())
        }
    }

    @Test
    fun anUnsettledTokenIsReplacedImmediatelyWithoutCheckingDevices() = runTest {
        val phone = Phone(backgroundScope) {
            if (it == 1) throw HestiaFailure(HestiaFailureKind.Network) else issued(New)
        }.open()
        val unsettled = phone.pair()
        phone.assertUnsettled()
        assertNull(unsettled.problem)
        assertFalse(unsettled.canResetAttempt)
        assertTrue(unsettled.canPair)
        assertEquals(R.string.hestia_network_unavailable, unsettled.displayMessage())

        val paired = phone.pair()
        phone.assertInUse(New)
        assertNull(paired.problem)
        assertTrue(checkNotNull(paired.ui).canPairAgain)
        assertEquals(List(2) { rotation(Old) }, phone.exchanges)
        assertTrue(phone.revoked.isEmpty())
        assertTrue(phone.store.readExpiredSlots().isEmpty())
    }

    @Test
    fun aRefusalSaysNothingAboutAnEarlierRequestThatGotNoAnswer() = runTest {
        val phone = Phone(backgroundScope) {
            when (it) {
                1, 3 -> throw HestiaFailure(HestiaFailureKind.Network)
                2 -> refused(404, "budget_receipts_disabled")
                else -> issued(New)
            }
        }.open()
        phone.pair()
        phone.assertUnsettled()

        assertEquals(HestiaDevicePairingProblem.RequestRejected, phone.pair().problem)
        phone.assertUnsettled()
        assertEquals(HestiaPairingAttemptRead.Missing, phone.marker())
        assertTrue(phone.refresh().canPair)

        val again = phone.pair()
        assertNull(again.problem)
        assertEquals(HestiaDevicePairingStatus.PairAgain, again.ui?.status)
        assertFalse(again.canResetAttempt)
        assertTrue(again.canPair)
        phone.assertUnsettled()
        phone.pair()
        phone.assertInUse(New)
        assertEquals(List(4) { rotation(Old) }, phone.exchanges)
    }

    @Test
    fun theNextProcessFindsTheTokenUnsettled() = runTest {
        // Killed during the request: the marker comes first, then the journal.
        val before = Phone(backgroundScope).open()
        before.leaveMarker()
        assertTrue(before.store.beginRotation(checkNotNull(before.installed())))

        val phone = Phone(backgroundScope, before.storage).open(token = null)
        assertNull(phone.state.problem)
        assertEquals(HestiaDevicePairingStatus.PairAgain, phone.state.ui?.status)
        assertFalse(phone.state.canResetAttempt)
        assertTrue(phone.state.canPair)
        phone.assertUnsettled()
        phone.pair()
        phone.assertInUse(New)
        assertEquals(listOf(rotation(Old)), phone.exchanges)
    }

    @Test
    fun aMarkerWithoutAJournalMeansThatNothingWasSent() = runTest {
        // Killed between the two.
        val phone = Phone(backgroundScope)
        phone.leaveMarker()
        phone.open()
        phone.assertInUse(Old)
        assertNull(phone.state.problem)
        assertTrue(phone.state.canSubmitReceipt)
        assertTrue(checkNotNull(phone.state.ui).canPairAgain)

        // Beside a token that has expired it is from a new pairing, which may have reached hestia.
        val expired = Phone(backgroundScope)
        expired.leaveMarker()
        expired.open(credential(Old).asExpired())
        assertEquals(HestiaDevicePairingProblem.ExchangeUncertain, expired.state.problem)
        assertTrue(expired.state.canResetAttempt)
    }

    @Test
    fun aTokenThatHasEndedIsReplacedByANewPairing() = runTest {
        val phone = Phone(backgroundScope) {
            when (it) {
                1 -> refused(409, HestiaDeviceExchangeApi.PriorTokenInvalid)
                2 -> refused(409, HestiaDeviceExchangeApi.DeviceLimitReached)
                else -> issued(New, slot = "fixture-new-slot")
            }
        }.open()
        val limited = phone.pair()
        assertEquals(HestiaDevicePairingStatus.NotPaired, limited.ui?.status)
        assertNotNull(limited.deviceLimit)
        assertTrue(limited.canPair)
        assertNull(phone.installed())
        assertTrue(phone.journals().isEmpty())
        assertEquals(HestiaPairingAttemptRead.Missing, phone.marker())
        assertEquals(listOf(rotation(Old), newPairing()), phone.exchanges)
        // Hestia also says so for a token of another ledger, which would still count as a second phone.
        assertEquals(listOf(Old), phone.revoked)

        val paired = phone.pair()
        phone.assertInUse(New)
        assertNull(paired.deviceLimit)
        assertEquals(newPairing(), phone.exchanges.last())
        assertEquals(listOf(Old), phone.revoked)
    }

    @Test
    fun aNewPairingWithoutAnAnswerStaysUncertain() = runTest {
        val phone = Phone(backgroundScope) {
            if (it == 1) refused(409, HestiaDeviceExchangeApi.PriorTokenInvalid) else throw HestiaFailure(HestiaFailureKind.Network)
        }.open()
        val uncertain = phone.pair()
        assertEquals(HestiaDevicePairingProblem.ExchangeUncertain, uncertain.problem)
        assertEquals(HestiaDevicePairingStatus.NotPaired, uncertain.ui?.status)
        assertFalse(uncertain.canPair)
        assertTrue(uncertain.canResetAttempt)
        assertNull(phone.installed())
        assertEquals(listOf(Old), phone.revoked)
    }

    @Test
    fun aTokenWhoseRevokeCannotBeStoredIsNotReplacedYet() = runTest {
        val phone = Phone(backgroundScope) {
            if (it == 1) {
                disk.refuse(DiskStep.Write) { file -> file.extension == "revoke" }
                refused(409, HestiaDeviceExchangeApi.PriorTokenInvalid)
            } else {
                issued(New)
            }
        }.open()
        assertEquals(HestiaDevicePairingStatus.NotPaired, phone.pair().ui?.status)
        assertNull(phone.controller.presenceCredential())
        assertEquals(listOf(rotation(Old)), phone.exchanges)
        assertTrue(phone.revoked.isEmpty())

        // Once storage works again, it is revoked, and the person can pair.
        phone.disk.heal()
        phone.drain()
        assertEquals(listOf(Old), phone.revoked)
        phone.refresh()
        phone.checkDevices()
        phone.pair()
        phone.assertInUse(New)
        assertEquals(listOf(rotation(Old), newPairing()), phone.exchanges)
    }

    @Test
    fun aPhoneThatAManagerRemovedReportsAgainOnlyWhenThePersonAsks() = runTest {
        for (removed in listOf(false, true)) {
            val phone = Phone(backgroundScope) {
                when (it) {
                    1 -> throw HestiaFailure(HestiaFailureKind.Network)
                    2 -> refused(409, HestiaDeviceExchangeApi.PriorTokenInvalid)
                    else -> issued(New, if (removed) listOf(ReceiptAdd) else Presence, "fixture-new-slot")
                }
            }.open()
            phone.controller.presenceRemoved = { removed }
            phone.pair()
            phone.pair()
            assertEquals(listOf(rotation(Old), rotation(Old), newPairing(optIn = !removed)), phone.exchanges)
            assertEquals(New, phone.installed()?.token)
        }

        // Pairing a phone that is not paired is asking.
        val unpaired = Phone(backgroundScope).open(token = null)
        unpaired.controller.presenceRemoved = { true }
        unpaired.pair()
        assertEquals(listOf(newPairing()), unpaired.exchanges)
    }

    @Test
    fun anAccountThatLeavesBeforeTheRequestKeepsItsToken() = runTest {
        // Before the journal, and right after it.
        val early = Phone(backgroundScope, permissions = listOf(ReceiptAdd)).open()
        early.onStart = { early.controller.bind(null) }
        val late = Phone(backgroundScope, permissions = listOf(ReceiptAdd)).open()
        late.onWrite({ it.extension == "rotate" }) { late.controller.bind(null) }
        for (phone in listOf(early, late)) {
            phone.pairAndLeave()
            assertTrue(phone.exchanges.isEmpty())
            val kept = checkNotNull(phone.installed())
            assertEquals(Old, kept.token)
            assertFalse(kept.expired)
            assertTrue(phone.journals().isEmpty())
            assertEquals(HestiaPairingAttemptRead.Missing, phone.marker())
            assertTrue(phone.revoked.isEmpty())
        }
    }

    @Test
    fun aTokenIssuedForAnAccountThatLeftIsRevoked() = runTest {
        // While the reply is on its way, and while its token is being stored.
        val waiting = Phone(backgroundScope, permissions = listOf(ReceiptAdd)) {
            controller.bind(null)
            issued(New, listOf(ReceiptAdd))
        }.open()
        val storing = Phone(backgroundScope, permissions = listOf(ReceiptAdd)) { issued(New, listOf(ReceiptAdd)) }.open()
        storing.onWrite({ it.name == "active-ref" }) { storing.controller.bind(null) }
        for (phone in listOf(waiting, storing)) {
            phone.pairAndLeave()
            assertEquals(listOf(rotation(Old, optIn = false)), phone.exchanges)
            assertEquals(listOf(New), phone.revoked)
            assertNull(phone.installed())
            assertTrue(phone.journals().isEmpty())
            assertEquals(HestiaPairingAttemptRead.Missing, phone.marker())
        }
    }

    @Test
    fun theSamePersonSigningInAgainMeanwhilePairsAnew() = runTest {
        val phone = Phone(backgroundScope) {
            if (it == 1) controller.bind(HestiaSession(Origin, Actor, "installer-later"))
            issued(if (it == 1) New else "device-synthetic-later")
        }.open()
        assertTrue(phone.controller.pair())
        phone.settled { it.ui != null }
        assertEquals(listOf(New), phone.revoked)
        assertNull(phone.installed())
        phone.pair()
        phone.assertInUse("device-synthetic-later")
        assertEquals(listOf(rotation(Old), newPairing()), phone.exchanges)
    }

    @Test
    fun anAccountThatLeavesBeforeTheNewPairingSendsNoMore() = runTest {
        val phone = Phone(backgroundScope, permissions = listOf(ReceiptAdd)) {
            controller.bind(null)
            refused(409, HestiaDeviceExchangeApi.PriorTokenInvalid)
        }.open()
        phone.pairAndLeave()
        assertEquals(1, phone.exchanges.size)
        assertEquals(listOf(Old), phone.revoked)
        assertNull(phone.installed())
        assertTrue(phone.journals().isEmpty())
        assertEquals(HestiaPairingAttemptRead.Missing, phone.marker())
    }

    @Test
    fun nothingIsSentForATokenThatIsNoLongerInstalled() = runTest {
        val replaced = Phone(backgroundScope).open()
        assertTrue(replaced.store.save(credential("device-synthetic-other")))
        assertNull(replaced.pair().problem)
        replaced.assertInUse("device-synthetic-other")

        val missing = Phone(backgroundScope).open()
        assertEquals(HestiaDeviceCredentialRemoval.Cleared, missing.store.clearIfCurrent(credential(Old)))
        assertNull(missing.pair().problem)
        assertTrue(missing.state.canPair)

        val corrupt = Phone(backgroundScope).open()
        installedRecord(corrupt.storage).writeBytes(ByteArray(10))
        assertEquals(HestiaDevicePairingProblem.Storage, corrupt.pair().problem)

        val locked = Phone(backgroundScope).open()
        locked.keys.locked = true
        assertEquals(HestiaDevicePairingProblem.Storage, locked.pair().problem)
        assertTrue(locked.controller.credentialUnreadable())
        locked.keys.locked = false
        locked.refresh()
        locked.assertInUse(Old)

        for (phone in listOf(replaced, missing, corrupt, locked)) {
            assertTrue(phone.exchanges.isEmpty())
            assertEquals(HestiaPairingAttemptRead.Missing, phone.marker())
        }
    }

    @Test
    fun nothingIsSentWithoutAJournal() = runTest {
        for (fault in listOf(DiskFault.Refused, DiskFault.Unconfirmed)) {
            val phone = Phone(backgroundScope).open()
            phone.disk.once(fault, DiskStep.Write) { it.extension == "rotate" }
            assertEquals(HestiaDevicePairingProblem.Storage, phone.pair().problem)
            assertTrue(phone.exchanges.isEmpty())
            phone.assertInUse(Old)

            assertNull(phone.refresh().problem)
            phone.pair()
            phone.assertInUse(New)
        }

        // One that may be on disk, and cannot be removed, counts: hestia tells whether the token is still good.
        val stuck = Phone(backgroundScope).open()
        stuck.disk.fault = { step, file ->
            when {
                file.extension != "rotate" -> null
                step == DiskStep.Write -> DiskFault.Unconfirmed
                step == DiskStep.Remove -> DiskFault.Refused
                else -> null
            }
        }
        assertEquals(HestiaDevicePairingProblem.Storage, stuck.pair().problem)
        assertTrue(stuck.exchanges.isEmpty())
        assertEquals(HestiaPairingAttemptRead.Missing, stuck.marker())
        stuck.assertUnsettled()
        stuck.disk.heal()
        assertTrue(stuck.refresh().canPair)
        stuck.pair()
        stuck.assertInUse(New)
        assertEquals(listOf(rotation(Old)), stuck.exchanges)
    }

    @Test
    fun aRefusalThatCannotBeStoredLeavesTheTokenUnsettled() = runTest {
        val phone = Phone(backgroundScope) {
            if (it == 1) {
                disk.refuse(DiskStep.Remove) { file -> file.extension == "rotate" }
                refused(404, "budget_receipts_disabled")
            } else {
                issued(New)
            }
        }.open()
        assertEquals(HestiaDevicePairingProblem.Storage, phone.pair().problem)
        phone.assertUnsettled()
        assertEquals(HestiaPairingAttemptRead.Missing, phone.marker())

        phone.disk.heal()
        assertTrue(phone.refresh().canPair)
        phone.pair()
        phone.assertInUse(New)
        assertEquals(List(2) { rotation(Old) }, phone.exchanges)
    }

    @Test
    fun aReplacementThatCannotBeStoredIsRevoked() = runTest {
        val loseMarker: Phone.() -> Unit = { markers().forEach { assertTrue(it.delete()) } }
        val refuseInstall: Phone.() -> Unit = { disk.refuse(DiskStep.Write) { it.name == "active-ref" } }
        for ((name, fail) in listOf("no marker to note its slot" to loseMarker, "not installed" to refuseInstall)) {
            val phone = Phone(backgroundScope) {
                fail()
                issued(New)
            }.open()
            val failed = phone.pair()
            assertEquals(name, HestiaDevicePairingProblem.Storage, failed.problem)
            assertEquals(name, HestiaDevicePairingStatus.NotPaired, failed.ui?.status)
            assertEquals(name, listOf(New), phone.revoked)
            assertNull(name, phone.installed())
            assertTrue(name, phone.journals().isEmpty())
            assertEquals(name, HestiaPairingAttemptRead.Missing, phone.marker())
            phone.disk.heal()
            assertTrue(name, phone.refresh().canPair)
        }
    }

    @Test
    fun aReplacementThatThisPhoneMayNotUseIsRevoked() = runTest {
        val replies = mapOf(
            "too little" to issued(New, listOf(ReceiptView)),
            "more than this account may do" to issued(New, listOf(ReceiptAdd, "budget.receipts.match")),
            "another slot" to issued(New, listOf(ReceiptAdd), slot = "fixture-other-slot"),
        )
        for ((name, reply) in replies) {
            val phone = Phone(backgroundScope, permissions = listOf(ReceiptAdd)) { reply }.open()
            val rejected = phone.pair()
            assertEquals(name, HestiaDevicePairingProblem.RequestRejected, rejected.problem)
            assertEquals(name, HestiaDevicePairingStatus.NotPaired, rejected.ui?.status)
            assertEquals(name, listOf(New), phone.revoked)
            assertTrue(name, phone.journals().isEmpty())
            assertEquals(name, HestiaPairingAttemptRead.Missing, phone.marker())
            // Hestia has replaced the old one either way, so it is not sent again.
            assertTrue(name, phone.installed()?.let { it.expired && !it.unsettled } != false)
            assertTrue(name, phone.refresh().canPair)
            phone.pair()
            assertEquals(name, newPairing(optIn = false), phone.exchanges.last())
        }
    }

    @Test
    fun theReplacementReportsPresenceOnlyWhileThePersonWantsIt() = runTest {
        val off = Phone(backgroundScope) { issued(New, listOf(ReceiptAdd)) }
        off.intent = false
        off.open()
        off.pair()
        assertEquals(listOf(rotation(Old, optIn = false)), off.exchanges)
        assertEquals(New, off.installed()?.token)

        // Turned off while the request is out.
        val during = Phone(backgroundScope) {
            intent = false
            if (it == 1) issued(New) else issued("device-synthetic-later", listOf(ReceiptAdd))
        }.open()
        during.pair()
        assertEquals(listOf(rotation(Old), rotation(New, optIn = false)), during.exchanges)
        assertEquals("device-synthetic-later", during.installed()?.token)
        assertNull(during.controller.presenceCredential())
        assertTrue(during.revoked.isEmpty())
    }

    @Test
    fun aTapStartsNothingThatIsNoLongerOffered() = runTest {
        val phone = Phone(backgroundScope).open()
        assertTrue(checkNotNull(phone.state.ui).canPairAgain)
        // Hestia refused a report after the screen was drawn, so only an unpair helps.
        phone.controller.presenceNeedsUnpair = { true }
        assertFalse(phone.controller.pair())
        phone.controller.presenceNeedsUnpair = { false }

        assertTrue(phone.controller.pair())
        assertFalse(phone.controller.pair())
        phone.settled()
        assertEquals(1, phone.exchanges.size)

        phone.controller.bind(null)
        assertFalse(phone.controller.pair())
        assertEquals(1, phone.exchanges.size)
    }

    @Test
    fun withoutANegotiatedContractNoTokenIsReplaced() = runTest {
        // Each check asks for the features twice, and the second answer settles the contract. Without it hestia would drop
        // presence and the budget from the new token.
        var negotiates = false
        val features: (Int) -> HestiaResponse = { if (it % 2 == 0 && !negotiates) HestiaResponse(503) else NativeBudget }
        val paired = Phone(backgroundScope, features = features).open()
        paired.assertInUse(Old)
        assertFalse(checkNotNull(paired.state.ui).canPairAgain)
        assertFalse(paired.controller.pair())

        val before = Phone(backgroundScope).open()
        assertTrue(before.store.beginRotation(checkNotNull(before.installed())))
        val unsettled = Phone(backgroundScope, before.storage, features = features).open(token = null)
        unsettled.assertUnsettled()
        assertNull(unsettled.state.problem)
        assertFalse(unsettled.state.canPair)
        assertFalse(unsettled.controller.pair())
        assertTrue(paired.exchanges.isEmpty() && unsettled.exchanges.isEmpty())

        negotiates = true
        assertTrue(checkNotNull(paired.refresh().ui).canPairAgain)
        assertTrue(unsettled.refresh().canPair)
        unsettled.pair()
        unsettled.assertInUse(New)
    }

    @Test
    fun leavingRevokesAnUnsettledToken() = runTest {
        // Also one without presence: hestia may keep its slot for a phone that no longer uses it.
        val lost: suspend Phone.(Int) -> HestiaResponse = { throw HestiaFailure(HestiaFailureKind.Network) }
        val signedOut = Phone(backgroundScope, permissions = listOf(ReceiptAdd), exchange = lost).open()
        signedOut.pair()
        assertTrue(signedOut.controller.beginSignOut())
        assertTrue(signedOut.controller.queueSignOutRevocation())

        val other = Phone(backgroundScope, permissions = listOf(ReceiptAdd), exchange = lost).open()
        other.pair()
        other.controller.bind(HestiaSession(Origin, "fixture-other", "installer-other"))
        assertTrue(other.settled { it.ui != null }.canPair)

        for (phone in listOf(signedOut, other)) {
            assertNull(phone.installed())
            phone.drain()
            assertEquals(listOf(Old), phone.revoked)
            assertTrue(phone.journals().isEmpty())
            assertNull(phone.installed())
        }
    }

    @Test
    fun nothingElseUsesAnUnsettledToken() = runTest {
        val phone = Phone(backgroundScope) { throw HestiaFailure(HestiaFailureKind.Network) }.open()
        phone.pair()
        assertFalse(phone.controller.rotatePresence())
        assertEquals(AlarmEnrollOutcome.NotStarted, phone.controller.enrollPresence(AlarmEnrollmentGate { _, _ -> true }))
        assertNull(phone.controller.receiptSubmissionAccess())
        val refused = try {
            phone.store.authorize(Origin, Old)
            null
        } catch (failure: HestiaFailure) {
            failure.kind
        }
        assertEquals(HestiaFailureKind.Forbidden, refused)
        assertEquals(1, phone.exchanges.size)
        phone.assertUnsettled()
    }

    @Test
    fun unsettledTokenStaysBlockedForUnavailableInFlightAndMismatchedMarkers() = runTest {
        val phone = Phone(backgroundScope) { throw HestiaFailure(HestiaFailureKind.Network) }.open()
        phone.pair()
        val idle = (phone.marker() as HestiaPairingAttemptRead.Pending).attempt

        phone.attemptOverride = HestiaPairingAttemptRead.Unavailable
        val unavailable = phone.refresh()
        assertEquals(HestiaDevicePairingProblem.Storage, unavailable.problem)
        assertEquals(HestiaDevicePairingStatus.NotPaired, unavailable.ui?.status)
        assertFalse(unavailable.canPair)
        assertFalse(unavailable.canResetAttempt)

        phone.attemptOverride = HestiaPairingAttemptRead.Pending(idle, inFlight = true)
        val inFlight = phone.refresh()
        assertEquals(HestiaDevicePairingProblem.ExchangeUncertain, inFlight.problem)
        assertEquals(HestiaDevicePairingStatus.NotPaired, inFlight.ui?.status)
        assertFalse(inFlight.canPair)
        assertFalse(inFlight.canResetAttempt)

        phone.attemptOverride = HestiaPairingAttemptRead.Pending(
            idle.copy(verifiedSlot = "other-slot"),
            inFlight = false,
        )
        val mismatched = phone.refresh()
        assertEquals(HestiaDevicePairingProblem.ExchangeUncertain, mismatched.problem)
        assertEquals(HestiaDevicePairingStatus.NotPaired, mismatched.ui?.status)
        assertFalse(mismatched.canPair)
        assertTrue(mismatched.canResetAttempt)
    }

    /** A phone whose account may report presence, and does if [permissions] say so. Its storage and hestia can fail. */
    private inner class Phone(
        scope: CoroutineScope,
        val storage: File = folder.newFolder(),
        private val permissions: List<String> = Presence,
        features: (Int) -> HestiaResponse = { Modern },
        /** Hestia's answer to each exchange, counted from 1. */
        exchange: suspend Phone.(Int) -> HestiaResponse = { issued(New) },
    ) {
        val keys = Keys()
        val disk = FaultyDisk()
        val store = HestiaDeviceCredentialStore(storage, keys, disk, HestiaDeviceRevocationCoordinator())
        var intent = HestiaPresenceReportPermission in permissions

        /** Runs once the marker of a pairing is on disk, before anything else. */
        var onStart: () -> Unit = {}
        var attemptOverride: HestiaPairingAttemptRead? = null
        private val files = FileHestiaDevicePairingAttemptStore(storage)
        private val attempts = object : HestiaDevicePairingAttemptStore by files {
            override suspend fun read(origin: HestiaOrigin, actor: String) = attemptOverride ?: files.read(origin, actor)
            override suspend fun start(origin: HestiaOrigin, actor: String) = files.start(origin, actor).also { onStart() }
        }

        /** What hestia was asked for, and the bearers it was told to revoke, in this order. */
        val exchanges = mutableListOf<JsonObject>()
        val revoked = mutableListOf<String?>()
        private var checks = 0
        private val api = HestiaDeviceExchangeApi(HestiaTransport { request ->
            when (request.path) {
                "/api/auth/features" -> features(++checks)
                "/api/me/capabilities" -> capabilities(boundUser())
                HestiaDeviceExchangePath -> {
                    exchanges += Json.parseToJsonElement(checkNotNull(request.body)).jsonObject
                    exchange(this@Phone, exchanges.size)
                }
                HestiaDeviceSelfRevokePath -> {
                    revoked += request.bearerToken
                    HestiaResponse(200, """{"ok":true}""")
                }
                else -> error("Unexpected request ${request.path}")
            }
        })
        val controller: HestiaDevicePairingController = HestiaDevicePairingController(
            scope, store, attempts, api, presenceIntent = { intent }, scheduleRevocations = {},
        )
        val state: HestiaDevicePairingState get() = controller.state.value

        private fun boundUser(): String = checkNotNull(controller.boundSession()).user

        /** The person opens the app, with [token] installed if there is one. */
        suspend fun open(token: HestiaDeviceCredential? = credential(Old, permissions)): Phone {
            if (token != null) assertTrue(store.save(token))
            controller.bind(Session)
            settled { it.ui != null }
            return this
        }

        /** The person taps Pair, or Pair again. */
        suspend fun pair(): HestiaDevicePairingState {
            assertTrue(controller.pair())
            return settled()
        }

        /** The same for an account that leaves meanwhile, once everything that this started has ended. */
        suspend fun pairAndLeave() {
            assertTrue(controller.pair())
            assertTrue(controller.queueSignOutRevocation())
            assertNull(controller.boundSession())
        }

        /** The person taps "I checked paired devices". */
        suspend fun checkDevices(): HestiaDevicePairingState {
            assertTrue(state.canResetAttempt)
            controller.resetUncertainPairingAfterConfirmation()
            return settled()
        }

        suspend fun refresh(): HestiaDevicePairingState {
            controller.refresh()
            return settled()
        }

        suspend fun settled(expected: (HestiaDevicePairingState) -> Boolean = { true }): HestiaDevicePairingState =
            controller.state.first { !it.isChecking && it.ui?.isBusy != true && expected(it) }

        /** Sends the revokes that are owed, like the worker. */
        suspend fun drain() {
            store.coordinator.drain(store, api)
        }

        /** Runs [action] right before each write of a file for which [matches] holds. */
        fun onWrite(matches: (File) -> Boolean, action: () -> Unit) {
            disk.fault = { step, file ->
                if (step == DiskStep.Write && matches(file)) action()
                null
            }
        }

        /** What a pairing leaves that was killed before it noted anything else. */
        suspend fun leaveMarker() = (files.start(Origin, Actor) as HestiaPairingAttemptStart.Started).lease.close()

        suspend fun marker(): HestiaPairingAttemptRead = files.read(Origin, Actor)

        fun markers(): List<File> = storage.listFiles().orEmpty()
            .filter { it.name.startsWith("hestia-device-pairing-v1-") && it.extension != "lock" }

        fun journals(): List<File> = storage.walkTopDown().filter { it.extension == "rotate" }.toList()

        suspend fun installed(): HestiaDeviceCredential? =
            (store.readInstalled() as? HestiaDeviceCredentialRead.Found)?.credential

        suspend fun assertInUse(token: String) {
            val installed = checkNotNull(installed())
            assertEquals(token, installed.token)
            assertFalse(installed.expired)
            assertEquals(HestiaDevicePairingStatus.Paired, state.ui?.status)
            assertEquals(token, controller.presenceCredential()?.token)
            assertTrue(journals().isEmpty())
            assertEquals(HestiaPairingAttemptRead.Missing, marker())
        }

        /** [Old] is kept, and only the next replacement may use it. */
        suspend fun assertUnsettled() {
            val installed = checkNotNull(installed())
            assertEquals(Old, installed.token)
            assertTrue(installed.unsettled)
            assertTrue(installed.expired)
            assertEquals(HestiaDevicePairingStatus.PairAgain, state.ui?.status)
            assertNull(controller.presenceCredential())
            assertTrue(controller.hasExpiredDevice())
            assertEquals(1, journals().size)
        }
    }

    private class Keys : HestiaDeviceCredentialKeys {
        @Volatile var locked = false
        private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun current(): SecretKey? = key.takeUnless { locked }
        override fun getOrCreate(): SecretKey = current() ?: throw KeyStoreException("Synthetic unavailable key")
    }

    private companion object {
        const val Actor = "fixture-user"
        const val Old = "device-synthetic-old"
        const val New = "device-synthetic-new"
        const val ReceiptAdd = "budget.receipts.add"
        const val ReceiptView = "budget.receipts.view"
        val Presence = listOf(ReceiptAdd, HestiaPresenceReportPermission)
        val Origin = requireNotNull(HestiaOrigin.parse("https://home.example.test"))
        val Session = HestiaSession(Origin, Actor, "installer-synthetic")
        val Modern = HestiaResponse(200, """{"auth_contract":2,"features":["capabilities","device_exchange"]}""")
        val NativeBudget = HestiaResponse(
            200, """{"auth_contract":2,"features":["capabilities","device_exchange","budget_native_read"],"qr_origin":null}""",
        )

        fun capabilities(user: String) = HestiaResponse(200, """
            {"user":"$user","installation_permissions":["$HestiaPresenceReportPermission"],
              "own_budget":{"permissions":["$ReceiptAdd","$ReceiptView"],"can_use_receipts":true,"can_view":false},
              "delegated_receipts":null}
        """.trimIndent())

        fun refused(status: Int, code: String) = HestiaResponse(status, """{"error":{"code":"$code"}}""")

        fun issued(token: String, permissions: List<String> = Presence, slot: String = "fixture-slot") = HestiaResponse(200, """
            {"scope":"receipts","token":"$token","token_id":"$slot","actor":"$Actor","owner":"$Actor",
              "owner_key":"${"a".repeat(43)}","expires_at":"2035-01-02T03:04:05Z",
              "issued_permissions":${permissions.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }}}
        """.trimIndent())

        fun credential(token: String, permissions: List<String> = Presence): HestiaDeviceCredential = requireNotNull(
            HestiaDeviceCredential.fromExchange(Session, Json.parseToJsonElement(issued(token, permissions).body).jsonObject),
        )

        /** The request that replaces [prior] in its slot. */
        fun rotation(prior: String, optIn: Boolean = true) =
            JsonObject(newPairing(optIn) + ("prior_token" to JsonPrimitive(prior)))

        /** The request for a new slot. */
        fun newPairing(optIn: Boolean = true) = buildJsonObject {
            put("device_name", "Vesta Android")
            if (optIn) put("presence_opt_in", true)
        }
    }
}
