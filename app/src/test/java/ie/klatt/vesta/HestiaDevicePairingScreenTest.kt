package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en-rUS")
class HestiaDevicePairingScreenTest {
    @get:Rule val compose = createComposeRule()

    private val state = mutableStateOf(HestiaDevicePairingState())
    private val actions = mutableListOf<String>()
    private var starts = true
    private val notPaired = HestiaDevicePairingState(
        ui = HestiaDevicePairingUi(HestiaDevicePairingStatus.NotPaired),
        canPair = true,
    )

    @Test
    fun exchangeServerShowsCancelAndAPairButtonButNoCodeField() {
        show(notPaired)
        compose.onNode(hasText("Pair device") and hasClickAction().not()).assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsEnabled()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("Scan QR").assertDoesNotExist()
        compose.onNodeWithText("Sign in").assertDoesNotExist()

        pairButton().performClick()
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }
    }

    @Test
    fun pairIsDisabledWhilePairingIsNotAllowedAndBusyBlocksCancel() {
        show(notPaired.copy(canPair = false))
        pairButton().assertIsNotEnabled()

        compose.runOnIdle { state.value = notPaired.copy(ui = notPaired.ui!!.copy(isBusy = true)) }
        pairButton().assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
    }

    @Test
    fun closesAfterAPairingItStartedCompletesButNotForAnAlreadyPairedDevice() {
        show(notPaired)
        pairButton().performClick()
        compose.runOnIdle { state.value = notPaired.copy(ui = notPaired.ui!!.copy(isBusy = true), canPair = false) }
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }
        compose.runOnIdle {
            state.value = HestiaDevicePairingState(
                ui = HestiaDevicePairingUi(HestiaDevicePairingStatus.Paired, attemptEnded = 1, pairSucceeded = 1),
            )
        }
        compose.runOnIdle { assertEquals(listOf("pair", "close"), actions) }
    }

    @Test
    fun pairedDeviceWithoutRotationOffersUnpairWithConfirmation() {
        show(HestiaDevicePairingState(ui = HestiaDevicePairingUi(HestiaDevicePairingStatus.Paired, canPairAgain = false)))
        compose.onNodeWithText("Pair again").assertIsDisplayed()
        compose.onNodeWithText("Paired").assertIsDisplayed()
        compose.onNodeWithText("Unpair phone").performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        compose.onNode(hasText("Unpair phone") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { assertEquals(listOf("unpair"), actions) }
    }

    @Test
    fun pairedDeviceWithRotationOffersPairAgainAndClosesOnlyAfterPairSucceeds() {
        val paired = HestiaDevicePairingUi(
            HestiaDevicePairingStatus.Paired,
            canPairAgain = true,
            accessGeneration = 1,
            attemptEnded = 0,
            pairSucceeded = 0,
        )
        show(HestiaDevicePairingState(ui = paired))
        compose.onNode(hasText("Pair again") and hasClickAction()).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }

        // A failed rotation keeps the screen open with the error message, even if a check bumps accessGeneration.
        compose.runOnIdle { state.value = HestiaDevicePairingState(ui = paired.copy(isBusy = true)) }
        compose.runOnIdle {
            state.value = HestiaDevicePairingState(
                ui = paired.copy(
                    isBusy = false,
                    accessGeneration = 2,
                    attemptEnded = 1,
                    message = R.string.hestia_network_unavailable,
                ),
            )
        }
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }

        // A tap that finishes before a busy frame never closes the screen on a later capability check.
        compose.onNode(hasText("Pair again") and hasClickAction()).performClick()
        compose.runOnIdle {
            state.value = HestiaDevicePairingState(
                ui = paired.copy(accessGeneration = 2, attemptEnded = 2, message = R.string.hestia_network_unavailable),
            )
        }
        compose.runOnIdle {
            state.value = HestiaDevicePairingState(ui = paired.copy(accessGeneration = 3, attemptEnded = 2))
        }
        compose.runOnIdle { assertEquals(listOf("pair", "pair"), actions) }

        // A successful rotation advances pairSucceeded and closes the screen.
        compose.onNode(hasText("Pair again") and hasClickAction()).performClick()
        compose.runOnIdle {
            state.value = HestiaDevicePairingState(ui = paired.copy(isBusy = true, accessGeneration = 3, attemptEnded = 2))
        }
        compose.runOnIdle {
            state.value = HestiaDevicePairingState(
                ui = paired.copy(isBusy = false, accessGeneration = 4, attemptEnded = 3, pairSucceeded = 1),
            )
        }
        compose.runOnIdle { assertEquals(listOf("pair", "pair", "pair", "close"), actions) }
    }

    @Test
    fun aTapThatStartedNothingLeavesTheScreenOpenWhateverChangesLater() {
        val paired = HestiaDevicePairingUi(HestiaDevicePairingStatus.Paired, canPairAgain = true, accessGeneration = 1)
        starts = false
        show(HestiaDevicePairingState(ui = paired))
        compose.onNode(hasText("Pair again") and hasClickAction()).performClick()
        // A later check has a generation of its own.
        compose.runOnIdle { state.value = HestiaDevicePairingState(isChecking = true) }
        compose.runOnIdle { state.value = HestiaDevicePairingState(ui = paired.copy(accessGeneration = 2)) }
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }
    }

    @Test
    fun expiredSessionOffersSignInInsteadOfPair() {
        show(HestiaDevicePairingState(ui = HestiaDevicePairingUi(HestiaDevicePairingStatus.NotPaired, needsSignIn = true)))
        compose.onNode(hasText("Pair device") and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithText("Sign in").performClick()
        compose.runOnIdle { assertEquals(listOf("sign in"), actions) }
    }

    @Test
    fun deviceLimitShowsTheNoticeAndThisDeviceName() {
        show(notPaired.copy(deviceLimit = HestiaDeviceLimit("Fixture Android", null, isOwner = true)))
        compose.onNodeWithText("Hestia already has 5 paired devices. Remove one in Hestia’s device list.")
            .assertIsDisplayed()
        compose.onNodeWithText("Fixture Android").assertIsDisplayed()
        pairButton().assertIsEnabled()

        compose.runOnIdle {
            state.value = notPaired.copy(deviceLimit = HestiaDeviceLimit("Fixture Android", "fixture-slot", isOwner = false))
        }
        compose.onNodeWithText("Hestia already has 5 paired devices. Ask the ledger owner to remove one.")
            .assertIsDisplayed()
        compose.onNodeWithText("fixture-slot").assertIsDisplayed()
    }

    @Test
    fun localProblemsTakePrecedenceAndOfferTheCheckedDevicesReset() {
        show(
            notPaired.copy(
                canPair = false,
                problem = HestiaDevicePairingProblem.ExchangeUncertain,
                canResetAttempt = true,
            ),
        )
        compose.onNodeWithText("Pairing may have completed. Check paired devices in Hestia before trying again.")
            .assertIsDisplayed()
        compose.onNodeWithText("I checked paired devices").performClick()
        compose.onNodeWithText(
            "Pairing may already have added this device to Hestia. Remove it from Hestia’s device list, " +
                "or keep it there, before you pair again.",
        ).assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }

        compose.onNodeWithText("I checked paired devices").performClick()
        compose.onNode(hasText("I checked paired devices") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { assertEquals(listOf("reset"), actions) }
    }

    @Test
    fun expiredInstallationSessionStaysOpenWithSignIn() {
        show(HestiaDevicePairingState(denial = HestiaDevicePairingDenial.SignInRequired))
        compose.onNodeWithText("Sign-in required").assertIsDisplayed()
        compose.onNode(hasText("Pair device") and hasClickAction()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        compose.onNodeWithText("Sign in").performClick()
        compose.runOnIdle { assertEquals(listOf("sign in"), actions) }
    }

    @Test
    fun forbiddenCapabilitiesExplainTheDenialAndKeepPairingDisabled() {
        show(HestiaDevicePairingState(denial = HestiaDevicePairingDenial.Forbidden))
        compose.onNodeWithText("You don’t have permission to use this feature.").assertIsDisplayed()
        compose.onNode(hasText("Pair device") and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithText("Sign in").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("close"), actions) }
    }

    @Test
    fun serverWithoutDeviceExchangeAsksForAnUpdateAndOffersNoPairing() {
        show(HestiaDevicePairingState(requiresUpdate = true))
        compose.onNodeWithText("Update Hestia to pair this device.").assertIsDisplayed()
        compose.onNode(hasText("Pair device") and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("close"), actions) }
    }

    @Test
    fun waitsWhileCheckingAndClosesWhenPairingIsNoLongerAvailable() {
        show(HestiaDevicePairingState(isChecking = true))
        compose.onNode(hasText("Pair device") and hasClickAction()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        compose.runOnIdle { state.value = HestiaDevicePairingState() }
        compose.runOnIdle { assertEquals(listOf("close"), actions) }
    }

    private fun pairButton() = compose.onNode(hasText("Pair device") and hasClickAction())

    private fun show(initial: HestiaDevicePairingState) {
        state.value = initial
        compose.setContent {
            MaterialTheme {
                HestiaDevicePairingScreen(
                    state = state.value,
                    onPair = {
                        actions += "pair"
                        starts
                    },
                    onUnpair = { actions += "unpair" },
                    onSignInAgain = { actions += "sign in" },
                    onResetAttempt = { actions += "reset" },
                    onClose = { actions += "close" },
                )
            }
        }
    }
}
