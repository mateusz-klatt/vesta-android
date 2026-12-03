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
import androidx.compose.material3.TextButton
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
    val includesBudget: Boolean = false,
)

@Composable
internal fun HestiaDevicePairingSection(
    state: HestiaDevicePairingUi?,
    onPair: () -> Unit,
    onUnpair: () -> Unit,
    onSignInAgain: () -> Unit,
    modifier: Modifier = Modifier,
    canPair: Boolean = true,
    onResetAttempt: (() -> Unit)? = null,
) {
    if (state == null) return

    val title = if (state.budgetOnly) R.string.hestia_budget_title else R.string.hestia_pairing_receipts
    val paired = state.status == HestiaDevicePairingStatus.Paired
    val pairLabel = if (state.status == HestiaDevicePairingStatus.NotPaired) {
        R.string.hestia_pairing_pair_device
    } else {
        R.string.hestia_pairing_pair_again
    }
    val unpairColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
    // Discard confirmation from any previous account, permission set, or status.
    var dialog by remember(state.accessGeneration, state.status, state.needsSignIn, state.canPairAgain, canPair) {
        mutableStateOf<PairingDialog?>(null)
    }

    Column(modifier.fillMaxWidth()) {
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
        )
        if (paired || !state.needsSignIn || state.isBusy) {
            Row(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (paired || !state.needsSignIn) {
                    val status = if (paired) R.string.hestia_pairing_paired else R.string.hestia_pairing_not_paired
                    Text(stringResource(status), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state.isBusy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }
        }
        state.message?.let { message ->
            Text(
                stringResource(message),
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (canPair && !state.needsSignIn && (!paired || state.canPairAgain)) {
            TextButton(
                onClick = { dialog = PairingDialog.Pair },
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = !state.isBusy,
            ) {
                Text(stringResource(pairLabel))
            }
        }
        if (onResetAttempt != null) {
            TextButton(
                onClick = onResetAttempt,
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = !state.isBusy,
            ) {
                Text(stringResource(R.string.hestia_pairing_checked_devices))
            }
        }
        if (paired) {
            TextButton(
                onClick = { dialog = PairingDialog.Unpair },
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = !state.isBusy,
                colors = unpairColors,
            ) {
                Text(stringResource(R.string.hestia_pairing_unpair_device))
            }
        }
        if (state.needsSignIn) {
            TextButton(
                onClick = onSignInAgain,
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = !state.isBusy,
            ) {
                Text(stringResource(R.string.hestia_sign_in))
            }
        }
    }

    dialog?.let { action ->
        val unpair = action == PairingDialog.Unpair
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(title)) },
            text = if (unpair && !state.includesBudget) {
                { Text(stringResource(R.string.hestia_pairing_unpair_consequence)) }
            } else {
                null
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        dialog = null
                        if (unpair) onUnpair() else onPair()
                    },
                    enabled = !state.isBusy,
                    colors = if (unpair) unpairColors else ButtonDefaults.textButtonColors(),
                ) {
                    Text(stringResource(if (unpair) R.string.hestia_pairing_unpair_device else pairLabel))
                }
            },
            dismissButton = {
                TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.hestia_pairing_cancel)) }
            },
        )
    }
}

private enum class PairingDialog { Pair, Unpair }
