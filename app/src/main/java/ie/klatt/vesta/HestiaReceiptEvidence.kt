package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** The confirmed receipt Hestia suggests an imported one is payment evidence for. */
internal data class HestiaReceiptEvidenceTarget(
    val receiptId: String,
    val version: Int,
    val rawShopName: String?,
    val receiptDate: String,
)

/**
 * The evidence on offer for the selected receipt: its source version, the target, and the target's
 * total when its own read succeeded, as on iOS.
 */
internal data class HestiaReceiptEvidenceSuggestion(
    val sourceId: String,
    val sourceVersion: Int,
    val target: HestiaReceiptEvidenceTarget,
    val receiptAmount: String? = null,
    val receiptCurrency: String? = null,
) {
    /** iOS hides a blank merchant and Hestia's redaction marker, and names the date instead. */
    val merchant: String?
        get() = target.rawShopName?.trim()?.takeUnless { it.isEmpty() || it == RedactedShopName }

    private companion object {
        const val RedactedShopName = "[usunięto]"
    }
}

/** iOS's evidence status: attaching, attached, or why the suggestion or the attachment failed. */
internal sealed interface HestiaReceiptEvidenceState {
    data object Attaching : HestiaReceiptEvidenceState
    data object Attached : HestiaReceiptEvidenceState

    /** With [retries], Try again opens the receipt again, while it is still in the queue. */
    data class Failed(@param:StringRes val message: Int, val retries: Boolean = false) : HestiaReceiptEvidenceState
}

/** What a refused attachment does, as iOS decides it from the refusal. */
internal class HestiaReceiptEvidenceRefusal(
    val state: HestiaReceiptEvidenceState.Failed,
    /** The suggestion is withdrawn: Hestia will refuse it again. */
    val withdraws: Boolean,
    /** The receipt changed or may have: it is read again before anything else is sent. */
    val refreshes: Boolean,
)

internal fun HestiaReceiptInboxFailureKind.evidenceRefusal(@StringRes otherwise: Int): HestiaReceiptEvidenceRefusal =
    when (this) {
        HestiaReceiptInboxFailureKind.Forbidden ->
            refusal(R.string.hestia_receipt_evidence_forbidden, withdraws = true)
        HestiaReceiptInboxFailureKind.NotFound, HestiaReceiptInboxFailureKind.ReceiptGone ->
            refusal(R.string.hestia_receipt_evidence_gone, withdraws = true, retries = true)
        HestiaReceiptInboxFailureKind.Disabled ->
            refusal(R.string.hestia_receipt_evidence_gone, withdraws = true)
        HestiaReceiptInboxFailureKind.Conflict, HestiaReceiptInboxFailureKind.LinkStale,
        HestiaReceiptInboxFailureKind.LinkTaken, HestiaReceiptInboxFailureKind.AlreadySubmitted ->
            refusal(R.string.hestia_receipt_evidence_changed, refreshes = true)
        HestiaReceiptInboxFailureKind.EvidenceConflict ->
            refusal(R.string.hestia_receipt_evidence_rejected, withdraws = true, refreshes = true)
        // Attach shares the device's 30-a-minute receipt limit from 0.74.0; iOS names the minute.
        HestiaReceiptInboxFailureKind.RateLimited -> refusal(R.string.hestia_receipt_evidence_rate_limited)
        HestiaReceiptInboxFailureKind.Rejected, HestiaReceiptInboxFailureKind.UnsupportedContract ->
            refusal(R.string.hestia_receipt_evidence_rejected, withdraws = true)
        else -> refusal(otherwise)
    }

private fun refusal(
    @StringRes message: Int,
    withdraws: Boolean = false,
    refreshes: Boolean = false,
    retries: Boolean = refreshes,
) = HestiaReceiptEvidenceRefusal(HestiaReceiptEvidenceState.Failed(message, retries), withdraws, refreshes)

/** The receipt review's evidence actions. */
internal class HestiaReceiptEvidenceActions(
    val onAttach: () -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onDismiss: () -> Unit = {},
    val onRetry: (String) -> Unit = {},
) {
    internal companion object {
        fun of(store: HestiaReceiptInboxStore) = HestiaReceiptEvidenceActions(
            onAttach = store::requestEvidence,
            onConfirm = store::attachEvidence,
            onDismiss = store::dismissEvidence,
            onRetry = store::select,
        )
    }
}

/** iOS's Suggested receipt section. Attach asks first, as iOS's alert does. */
internal fun LazyListScope.receiptEvidenceSuggestion(
    selection: HestiaReceiptInboxSelection,
    actions: HestiaReceiptEvidenceActions,
) {
    val suggestion = selection.offeredEvidence ?: return
    item {
        Text(
            stringResource(R.string.hestia_receipt_evidence_suggested),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
    }
    item {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val merchant = suggestion.merchant
            if (merchant != null) {
                Text(merchant)
                EvidenceValue(R.string.hestia_receipt_inbox_date, suggestion.target.receiptDate)
            } else {
                Text(stringResource(R.string.hestia_receipt_evidence_receipt_from, suggestion.target.receiptDate))
            }
            suggestion.receiptAmount?.let { amount ->
                EvidenceValue(
                    R.string.hestia_receipt_inbox_total,
                    listOfNotNull(amount, suggestion.receiptCurrency).joinToString(" "),
                )
            }
            TextButton(onClick = actions.onAttach, enabled = selection.canAttachEvidence) {
                Text(stringResource(R.string.hestia_receipt_evidence_attach))
            }
        }
    }
}

/** iOS's evidence status section. Try again reads the receipt again while the queue still lists it. */
internal fun LazyListScope.receiptEvidenceStatus(
    evidence: HestiaReceiptEvidenceState?,
    selection: HestiaReceiptInboxSelection,
    listed: Boolean,
    actions: HestiaReceiptEvidenceActions,
) {
    when (evidence) {
        null -> Unit
        HestiaReceiptEvidenceState.Attaching -> item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp))
                Text(stringResource(R.string.hestia_receipt_evidence_attaching))
            }
        }
        HestiaReceiptEvidenceState.Attached -> item { HestiaReceiptEvidenceAttached() }
        is HestiaReceiptEvidenceState.Failed -> item {
            Column {
                Text(
                    stringResource(evidence.message),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (evidence.retries && listed) {
                    TextButton(
                        onClick = { actions.onRetry(selection.summary.id) },
                        enabled = !selection.saving && !selection.reloading,
                    ) {
                        Text(stringResource(R.string.hestia_receipt_inbox_retry))
                    }
                }
            }
        }
    }
}

@Composable
internal fun HestiaReceiptEvidenceAttached() {
    Text(
        stringResource(R.string.hestia_receipt_evidence_attached),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun HestiaReceiptEvidenceConfirmation(selection: HestiaReceiptInboxSelection, actions: HestiaReceiptEvidenceActions) {
    if (!selection.confirmingEvidence || selection.offeredEvidence == null) return
    AlertDialog(
        onDismissRequest = actions.onDismiss,
        title = { Text(stringResource(R.string.hestia_receipt_evidence_confirm_title)) },
        confirmButton = {
            TextButton(onClick = actions.onConfirm, enabled = selection.canAttachEvidence) {
                Text(stringResource(R.string.hestia_receipt_evidence_attach))
            }
        },
        dismissButton = {
            TextButton(onClick = actions.onDismiss) { Text(stringResource(R.string.hestia_receipt_picker_cancel)) }
        },
    )
}

@Composable
private fun EvidenceValue(@StringRes label: Int, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(label),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End)
    }
}
