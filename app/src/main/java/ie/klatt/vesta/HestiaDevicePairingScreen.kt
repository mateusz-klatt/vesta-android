package ie.klatt.vesta

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * The full-screen "Pair device" flow, following iOS ReceiptPairingView for servers with native device exchange:
 * Cancel, the pairing notice, the device-limit details, then Pair device (or Pair again) or Sign in.
 * Opening this screen is the confirmation iOS asks for; nothing is sent until the Pair button is tapped.
 *
 * When a paired device cannot rotate in place (e.g. a narrow delegated token), it offers Unpair here instead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaDevicePairingScreen(
    state: HestiaDevicePairingState,
    /** @return whether a pairing started. */
    onPair: () -> Boolean,
    onUnpair: () -> Unit,
    onSignInAgain: () -> Unit,
    onResetAttempt: () -> Unit,
    onClose: () -> Unit,
) {
    val ui = state.ui
    val busy = ui?.isBusy == true
    val status = ui?.status ?: HestiaDevicePairingStatus.NotPaired
    // Like iOS, close once a pairing or rotation this screen started has completed.
    var requested by rememberSaveable { mutableStateOf(false) }
    var sawBusy by rememberSaveable { mutableStateOf(false) }
    var requestedFromPaired by rememberSaveable { mutableStateOf(false) }
    var requestedFromGeneration by rememberSaveable { mutableStateOf(0L) }
    var confirmUnpair by rememberSaveable(ui?.accessGeneration, status, state.requiresUpdate) { mutableStateOf(false) }
    var confirmReset by rememberSaveable(ui?.accessGeneration, status, state.canResetAttempt) { mutableStateOf(false) }
    val currentGeneration = ui?.accessGeneration ?: 0L
    LaunchedEffect(requested, sawBusy, requestedFromPaired, requestedFromGeneration, status, currentGeneration, busy) {
        if (!requested) return@LaunchedEffect
        if (busy) {
            sawBusy = true
            return@LaunchedEffect
        }
        val completed = status == HestiaDevicePairingStatus.Paired &&
            (!requestedFromPaired || currentGeneration != requestedFromGeneration)
        if (completed) {
            onClose()
        } else if (sawBusy) {
            requested = false
            sawBusy = false
        }
    }
    // Pairing is unavailable without a reason to show (no grant, or the server could not be checked).
    // A denial stays on screen so the user can sign in or see why pairing is off.
    val gone = ui == null && !state.isChecking && !state.requiresUpdate && state.denial == null
    LaunchedEffect(gone) {
        if (gone) onClose()
    }
    BackHandler { if (!busy) onClose() }

    val title = if (status == HestiaDevicePairingStatus.NotPaired) {
        R.string.hestia_pairing_pair_device
    } else {
        R.string.hestia_pairing_pair_again
    }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(title)) },
            navigationIcon = {
                HestiaTextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.hestia_pairing_cancel)) }
            },
        )
    }) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (state.requiresUpdate) {
                    PairingNotice(R.string.hestia_pairing_update_required)
                } else if (state.denial == HestiaDevicePairingDenial.SignInRequired) {
                    PairingNotice(R.string.hestia_pairing_sign_in_required)
                    Button(onClick = onSignInAgain) { Text(stringResource(R.string.hestia_sign_in)) }
                } else if (state.denial == HestiaDevicePairingDenial.Forbidden) {
                    PairingNotice(R.string.hestia_control_forbidden)
                } else if (ui == null) {
                    CircularProgressIndicator()
                } else {
                    val notice = state.displayMessage()
                    notice?.let { PairingNotice(it) }
                    // Hestia's own answer (such as a denied exchange) also shows beside a local problem.
                    ui.message?.takeIf { it != notice }?.let { PairingNotice(it) }
                    state.deviceLimit?.let { DeviceLimitDetails(it) }
                    when {
                        ui.needsSignIn -> Button(onClick = onSignInAgain, enabled = !busy) {
                            Text(stringResource(R.string.hestia_sign_in))
                        }
                        status == HestiaDevicePairingStatus.Paired && !ui.canPairAgain -> {
                            Text(
                                stringResource(R.string.hestia_pairing_paired),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            HestiaUnpairButton(enabled = !busy, onClick = { confirmUnpair = true })
                        }
                        else -> Button(
                            onClick = {
                                requestedFromPaired = status == HestiaDevicePairingStatus.Paired
                                requestedFromGeneration = ui.accessGeneration
                                sawBusy = false
                                requested = onPair()
                            },
                            enabled = !busy && if (status == HestiaDevicePairingStatus.Paired) ui.canPairAgain else state.canPair,
                        ) {
                            Text(stringResource(title))
                        }
                    }
                    if (state.canResetAttempt) {
                        HestiaTextButton(onClick = { confirmReset = true }, enabled = !busy) {
                            Text(stringResource(R.string.hestia_pairing_checked_devices))
                        }
                    }
                    if (busy) CircularProgressIndicator()
                }
            }
        }
    }

    if (confirmReset && state.canResetAttempt) {
        HestiaResetAttemptConfirmation(
            busy = busy,
            onDismiss = { confirmReset = false },
            onConfirm = {
                confirmReset = false
                onResetAttempt()
            },
        )
    }
    if (confirmUnpair && ui != null && !state.requiresUpdate) {
        HestiaUnpairConfirmation(
            title = if (ui.budgetOnly) R.string.hestia_budget_title else R.string.hestia_pairing_receipts,
            state = ui,
            onDismiss = { confirmUnpair = false },
            onUnpair = {
                confirmUnpair = false
                onUnpair()
            },
        )
    }
}

@Composable
private fun PairingNotice(@StringRes message: Int) {
    Text(
        stringResource(message),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** iOS ReceiptDeviceLimitDetails: this device's name and, when known, the slot Hestia refused. */
@Composable
private fun DeviceLimitDetails(limit: HestiaDeviceLimit) {
    SelectionContainer {
        Column {
            Text(limit.deviceName, color = MaterialTheme.colorScheme.onSurfaceVariant)
            limit.tokenId?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
            }
        }
    }
}
