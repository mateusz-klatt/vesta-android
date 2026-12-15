package ie.klatt.vesta

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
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
class HestiaDevicePairingSectionTest {
    @get:Rule val compose = createComposeRule()

    private val state = mutableStateOf<HestiaDevicePairingUi?>(null)
    private val actions = mutableListOf<String>()

    @Test
    fun hiddenUntilAvailableAndPairOpensThePairingScreenWithoutADialog() {
        show()
        compose.onNodeWithText("Receipts").assertDoesNotExist()
        compose.runOnIdle { state.value = HestiaDevicePairingUi(HestiaDevicePairingStatus.NotPaired) }
        compose.onNodeWithText("Not paired").assertIsDisplayed()
        compose.onNodeWithText("Pair device").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }
    }

    @Test
    fun serverWithoutDeviceExchangeStillOffersTheScreenThatExplainsTheUpdate() {
        show(requiresUpdate = true)
        compose.onNodeWithText("Receipts").assertIsDisplayed()
        compose.onNodeWithText("Not paired").assertIsDisplayed()
        compose.onNodeWithText("Unpair device").assertDoesNotExist()
        compose.onNodeWithText("Pair device").performClick()
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }
    }

    @Test
    fun pairedSettingsOfferRePairingDirectlyAndConfirmBeforeUnpairing() {
        // Real controller state sets canPair = false while paired; Pair again is governed by ui.canPairAgain.
        show(HestiaDevicePairingUi(HestiaDevicePairingStatus.Paired, canPairAgain = true), canPair = false)
        compose.onNodeWithText("Paired").assertIsDisplayed()
        compose.onNodeWithText("Pair again").performClick()
        compose.onNode(isDialog()).assertDoesNotExist()

        compose.onNodeWithText("Unpair device").performClick()
        confirmation("This device will lose access to receipts.").assertIsDisplayed()
        confirmation("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("pair"), actions) }

        compose.onNodeWithText("Unpair device").performClick()
        confirmation("Unpair device").performClick()
        compose.runOnIdle { assertEquals(listOf("pair", "unpair"), actions) }
    }

    @Test
    fun busyDisablesActionsAndAccessChangesClearAnOpenConfirmation() {
        val paired = HestiaDevicePairingUi(HestiaDevicePairingStatus.Paired)
        show(paired)
        compose.onNodeWithText("Unpair device").performClick()
        compose.runOnIdle { state.value = paired.copy(isBusy = true) }
        confirmation("Unpair device").assertIsNotEnabled()
        compose.runOnIdle { state.value = paired.copy(accessGeneration = 1) }
        confirmation("Unpair device").assertDoesNotExist()

        compose.runOnIdle {
            state.value = paired.copy(
                accessGeneration = 1,
                isBusy = true,
                message = R.string.hestia_network_unavailable,
            )
        }
        compose.onNodeWithText("Pair again").assertIsNotEnabled()
        compose.onNodeWithText("Unpair device").assertIsNotEnabled()
        compose.onNodeWithText("Could not reach Hestia over HTTPS. Check the address and network connection.")
            .assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
    }

    @Test
    fun offersRePairingAfterLossAndSignInWhenExchangeRequiresIt() {
        show(HestiaDevicePairingUi(HestiaDevicePairingStatus.PairAgain))
        compose.onNodeWithText("Not paired").assertIsDisplayed()
        compose.onNodeWithText("Pair again").assertIsDisplayed()
        compose.runOnIdle {
            state.value = HestiaDevicePairingUi(HestiaDevicePairingStatus.PairAgain, needsSignIn = true)
        }
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        compose.onNodeWithText("Sign in").performClick()
        compose.runOnIdle {
            assertEquals(listOf("sign in"), actions)
            state.value = HestiaDevicePairingUi(HestiaDevicePairingStatus.Paired, canPairAgain = false)
        }
        compose.onNodeWithText("Pair again").assertDoesNotExist()
        compose.onNodeWithText("Unpair device").assertIsDisplayed()
    }

    @Test
    fun resetOfAnUncertainPairingNeedsAnExplicitConfirmation() {
        state.value = HestiaDevicePairingUi(HestiaDevicePairingStatus.NotPaired)
        compose.setContent {
            MaterialTheme {
                HestiaDevicePairingSection(
                    state = state.value,
                    onPair = { actions += "pair" },
                    onUnpair = { actions += "unpair" },
                    onSignInAgain = { actions += "sign in" },
                    onResetAttempt = { actions += "reset" },
                )
            }
        }
        compose.onNodeWithText("I checked paired devices").performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        confirmation("Cancel").performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        compose.onNodeWithText("I checked paired devices").performClick()
        confirmation("I checked paired devices").performClick()
        compose.runOnIdle { assertEquals(listOf("reset"), actions) }
    }

    private fun confirmation(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(isDialog()))

    private fun show(initial: HestiaDevicePairingUi? = null, requiresUpdate: Boolean = false, canPair: Boolean = true) {
        state.value = initial
        compose.setContent {
            MaterialTheme {
                HestiaDevicePairingSection(
                    state = state.value,
                    onPair = { actions += "pair" },
                    onUnpair = { actions += "unpair" },
                    onSignInAgain = { actions += "sign in" },
                    canPair = canPair,
                    requiresUpdate = requiresUpdate,
                )
            }
        }
    }
}
