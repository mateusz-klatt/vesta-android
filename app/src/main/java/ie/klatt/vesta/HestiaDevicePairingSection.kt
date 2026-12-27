package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal enum class HestiaDevicePairingStatus { NotPaired, PairAgain, Paired }

internal data class HestiaDevicePairingUi(
    val status: HestiaDevicePairingStatus,
    val isBusy: Boolean = false,
    val needsSignIn: Boolean = false,
    val canPairAgain: Boolean = true,
    @StringRes val message: Int? = null,
    val accessGeneration: Long = 0,
    val budgetOnly: Boolean = false,
    val presenceOnly: Boolean = false,
    val includesBudget: Boolean = false,
    val attemptEnded: Long = 0,
    val pairSucceeded: Long = 0,
)

@StringRes
internal fun HestiaDevicePairingUi.sectionTitle(): Int = when {
    presenceOnly -> R.string.hestia_alarm_section_title
    budgetOnly -> R.string.hestia_budget_title
    else -> R.string.hestia_pairing_receipts
}

/** The text shown for a pairing state: a local problem first, then Hestia's answer, then the device limit. */
@StringRes
internal fun HestiaDevicePairingState.displayMessage(): Int? = when (problem) {
    HestiaDevicePairingProblem.Storage -> R.string.hestia_pairing_storage_problem
    HestiaDevicePairingProblem.Occupied -> R.string.hestia_pairing_occupied_problem
    HestiaDevicePairingProblem.ExchangeUncertain -> R.string.hestia_pairing_uncertain_problem
    HestiaDevicePairingProblem.RequestRejected -> R.string.hestia_pairing_rejected_problem
    null -> ui?.message ?: deviceLimit?.let {
        if (it.isOwner) R.string.hestia_pairing_device_limit_owner else R.string.hestia_pairing_device_limit_delegate
    }
}

/**
 * The Settings summary of device pairing. Pairing itself happens on [HestiaDevicePairingScreen];
 * [onPair] opens it. [requiresUpdate] keeps the entry visible for a server without device exchange.
 */
@Composable
internal fun HestiaDevicePairingSection(
    state: HestiaDevicePairingUi?,
    onPair: () -> Unit,
    onUnpair: () -> Unit,
    onSignInAgain: () -> Unit,
    modifier: Modifier = Modifier,
    canPair: Boolean = true,
    onResetAttempt: (() -> Unit)? = null,
    requiresUpdate: Boolean = false,
    denied: Boolean = false,
    showHeading: Boolean = true,
) {
    // A server that needs an update, or a denied capability check, still offers the screen that explains it.
    if (state == null && !requiresUpdate && !denied) return
    val ui = state ?: HestiaDevicePairingUi(HestiaDevicePairingStatus.NotPaired)

    val title = ui.sectionTitle()
    val paired = ui.status == HestiaDevicePairingStatus.Paired
    val pairLabel = if (ui.status == HestiaDevicePairingStatus.NotPaired) {
        R.string.hestia_pairing_pair_device
    } else {
        R.string.hestia_pairing_pair_again
    }
    // Discard confirmation from any previous account, permission set, or status.
    var confirmUnpair by remember(ui.accessGeneration, ui.status, ui.needsSignIn, requiresUpdate) { mutableStateOf(false) }
    var confirmReset by remember(ui.accessGeneration, ui.status, onResetAttempt != null) { mutableStateOf(false) }

    Column(modifier.fillMaxWidth()) {
        if (showHeading) {
            Text(
                stringResource(title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
            )
        }
        if (paired || !ui.needsSignIn || ui.isBusy) {
            Row(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (paired || !ui.needsSignIn) {
                    val status = if (paired) R.string.hestia_pairing_paired else R.string.hestia_pairing_not_paired
                    Text(stringResource(status), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (ui.isBusy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }
        }
        ui.message?.let { message ->
            Text(
                stringResource(message),
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if ((requiresUpdate && !paired) || denied || (!ui.needsSignIn && ((canPair && !paired) || (paired && ui.canPairAgain)))) {
            HestiaTextButton(
                onClick = onPair,
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = !ui.isBusy,
            ) {
                Text(stringResource(pairLabel))
            }
        }
        if (onResetAttempt != null) {
            HestiaTextButton(
                onClick = { confirmReset = true },
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = !ui.isBusy,
            ) {
                Text(stringResource(R.string.hestia_pairing_checked_devices))
            }
        }
        if (paired && !requiresUpdate) {
            HestiaUnpairButton(enabled = !ui.isBusy, onClick = { confirmUnpair = true })
        }
        if (ui.needsSignIn) {
            HestiaTextButton(
                onClick = onSignInAgain,
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = !ui.isBusy,
            ) {
                Text(stringResource(R.string.hestia_sign_in))
            }
        }
    }

    if (confirmReset && onResetAttempt != null) {
        HestiaResetAttemptConfirmation(
            busy = ui.isBusy,
            onDismiss = { confirmReset = false },
            onConfirm = {
                confirmReset = false
                onResetAttempt()
            },
        )
    }
    if (confirmUnpair && !requiresUpdate) {
        HestiaUnpairConfirmation(
            title = title,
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
internal fun HestiaUnpairButton(enabled: Boolean, onClick: () -> Unit) {
    HestiaTextButton(
        onClick = onClick,
        modifier = Modifier.padding(horizontal = 16.dp),
        enabled = enabled,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) {
        Text(stringResource(R.string.hestia_pairing_unpair_device))
    }
}

/**
 * An uncertain pairing may have left an active device in Hestia whose reply never arrived. The marker is
 * dropped only after the user confirms that device was removed from Hestia's list or is kept on purpose.
 */
@Composable
internal fun HestiaResetAttemptConfirmation(busy: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.hestia_pairing_reset_confirmation)) },
        confirmButton = {
            HestiaTextButton(onClick = onConfirm, enabled = !busy) {
                Text(stringResource(R.string.hestia_pairing_checked_devices))
            }
        },
        dismissButton = {
            HestiaTextButton(onClick = onDismiss) { Text(stringResource(R.string.hestia_pairing_cancel)) }
        },
    )
}

/** Unpairing revokes this device's credential on Hestia, so it is always confirmed first. */
@Composable
internal fun HestiaUnpairConfirmation(
    @StringRes title: Int,
    state: HestiaDevicePairingUi,
    onDismiss: () -> Unit,
    onUnpair: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = if (!state.includesBudget && !state.presenceOnly) {
            { Text(stringResource(R.string.hestia_pairing_unpair_consequence)) }
        } else {
            null
        },
        confirmButton = {
            HestiaTextButton(
                onClick = onUnpair,
                enabled = !state.isBusy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.hestia_pairing_unpair_device))
            }
        },
        dismissButton = {
            HestiaTextButton(onClick = onDismiss) { Text(stringResource(R.string.hestia_pairing_cancel)) }
        },
    )
}
