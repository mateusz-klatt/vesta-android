package ie.klatt.vesta

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerColors
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** The bar that every step of adding a receipt has, as on iOS. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReceiptStepScaffold(actions: @Composable RowScope.() -> Unit, content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.hestia_submission_title)) }, actions = actions) },
        content = content,
    )
}

@Composable
private fun ReceiptStepPage(busy: Boolean, actions: @Composable RowScope.() -> Unit, content: LazyListScope.() -> Unit) {
    ReceiptStepScaffold(actions) { insets ->
        Box(
            Modifier.fillMaxSize().padding(insets).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                content = content,
            )
            if (busy) CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}

internal class ReceiptTextActions(
    val onEdit: (String) -> Unit,
    val onRead: () -> Unit,
    val onStartOver: () -> Unit,
    val onBack: () -> Unit,
    val onCancel: () -> Unit,
)

/**
 * The text step. The text stays on this phone until "Read receipt".
 *
 * @param checking Hestia is asked whether this phone may still add a receipt. Nothing is sent yet, so leaving works.
 * @param reading Hestia has the text and reads it.
 */
@Composable
internal fun ReceiptTextScreen(
    state: ReceiptScanUi,
    checking: Boolean,
    reading: Boolean,
    @StringRes issue: Int?,
    actions: ReceiptTextActions,
) {
    val enabled = !checking && !reading
    val text = state.text.orEmpty()
    BackHandler { if (!reading) actions.onBack() }
    ReceiptStepPage(
        busy = !enabled,
        actions = {
            HestiaTextButton(enabled = !reading, onClick = actions.onCancel) {
                Text(stringResource(R.string.hestia_pairing_cancel))
            }
        },
    ) {
        item {
            OutlinedTextField(
                colors = hestiaTextFieldColors(),
                value = text, onValueChange = actions.onEdit, enabled = enabled,
                label = { Text(stringResource(R.string.hestia_submission_text)) },
                supportingText = { Text(stringResource(R.string.hestia_submission_text_help)) },
                modifier = Modifier.fillMaxWidth(), minLines = 10, maxLines = 16,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                ),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
        }
        state.overlapNotice()?.let { notice -> item { notice() } }
        issue?.let { item { ReceiptIssue(it) } }
        item {
            ButtonPair {
                Button(enabled = enabled && text.isNotBlank(), onClick = actions.onRead) {
                    Text(stringResource(R.string.hestia_submission_read))
                }
                HestiaTextButton(
                    enabled = enabled,
                    onClick = actions.onStartOver,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.receipt_photos_start_over)) }
            }
        }
    }
}

/**
 * The steps after Hestia read the text: the check and the result.
 *
 * @param notice What the person should know about the photos while checking the lines.
 */
@Composable
internal fun HestiaReceiptSubmissionScreen(
    store: HestiaReceiptSubmissionStore,
    onClose: () -> Unit,
    onPairAgain: (() -> Unit)? = null,
    notice: (@Composable () -> Unit)? = null,
) {
    val ui by store.ui.collectAsState()
    LaunchedEffect(store, ui.closed) {
        if (store.ui.value.closed) onClose()
    }
    val finished = ui.page is HestiaReceiptSubmissionPage.Saved || ui.page is HestiaReceiptSubmissionPage.Stopped
    BackHandler {
        // One step back from the check is the text, which would be lost if the whole flow closed.
        if (ui.page is HestiaReceiptSubmissionPage.Review) store.backToText() else if (!ui.busy) store.close()
    }

    ReceiptStepPage(
        busy = ui.busy,
        actions = {
            if (ui.requiresPairing && onPairAgain != null) {
                HestiaTextButton(enabled = !ui.busy, onClick = onPairAgain) {
                    Text(stringResource(R.string.hestia_pairing_pair_again))
                }
            }
            val label = if (finished) R.string.display_settings_done else R.string.hestia_pairing_cancel
            HestiaTextButton(enabled = !ui.busy, onClick = { store.close() }) { Text(stringResource(label)) }
        },
    ) {
        when (val page = ui.page) {
            // [ReceiptTextScreen] shows the text, also while Hestia reads it.
            is HestiaReceiptSubmissionPage.Text -> Unit
            is HestiaReceiptSubmissionPage.Review -> {
                item { ReceiptReviewHeader(page.fields, !ui.busy, store::editFields) }
                item {
                    Text(
                        stringResource(R.string.hestia_submission_items, page.lines.size),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                items(page.lines) { line ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(line.name)
                            line.quantity?.let { quantity ->
                                Text(
                                    "$quantity × ${line.unitPrice ?: "—"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Text(line.net)
                    }
                }
                notice?.let { item { it() } }
                if ((page.confirmPlan as? HestiaReceiptInboxConfirmPlan.Ready)?.adjustment != null ||
                    page.confirmPlan is HestiaReceiptInboxConfirmPlan.Blocked
                ) {
                    item {
                        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                            ReceiptInboxPlanNote(
                                page.confirmPlan,
                                page.fields.currency.trim().uppercase(Locale.ROOT).takeIf { page.fields.currencyValid },
                            )
                        }
                    }
                }
                if (page.showsBankTransaction) receiptBankTransaction(page, !ui.busy, store::selectCandidate)
                ui.issue?.let { issue -> item { ReceiptIssue(issue) } }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !ui.busy && page.confirmation != null,
                            onClick = { store.save() },
                        ) { Text(stringResource(R.string.hestia_submission_save)) }
                        HestiaTextButton(enabled = !ui.busy, onClick = { store.backToText() }) {
                            Text(stringResource(R.string.hestia_submission_back_to_text))
                        }
                    }
                }
            }
            is HestiaReceiptSubmissionPage.Saved -> {
                item {
                    Text(
                        stringResource(R.string.hestia_submission_saved),
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
                    )
                }
                page.linked?.let { linked ->
                    item {
                        val outcome = if (linked) {
                            R.string.hestia_submission_linked
                        } else {
                            R.string.hestia_submission_awaiting_link
                        }
                        Text(stringResource(outcome), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            HestiaReceiptSubmissionPage.Stopped -> ui.issue?.let { issue -> item { ReceiptIssue(issue) } }
        }
    }
}

private fun LazyListScope.receiptBankTransaction(
    page: HestiaReceiptSubmissionPage.Review,
    enabled: Boolean,
    onSelect: (HestiaReceiptCandidate?) -> Unit,
) {
    item {
        Text(
            stringResource(R.string.hestia_submission_bank_transaction), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
    }
    item {
        if (page.matchFieldsEdited) {
            Text(
                stringResource(R.string.hestia_submission_matches_stale), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(Modifier.selectableGroup()) {
                ReceiptCandidateOption(
                    stringResource(R.string.hestia_submission_dont_link), page.candidate == null || page.offered.isEmpty(), enabled,
                ) { onSelect(null) }
                val labels = describeCandidates(page.offered) { candidate -> !candidate.isLinkable }
                page.offered.forEachIndexed { index, candidate ->
                    ReceiptCandidateOption(
                        labels[index], page.candidate === candidate, enabled && candidate.isLinkable,
                    ) { onSelect(candidate) }
                    val bankTexts = receiptCandidateBankTexts(candidate)
                    if (!bankTexts.isEmpty) {
                        Column(Modifier.padding(start = 48.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            bankTexts.lines.forEach { line ->
                                Text(
                                    bidiIsolateBankText(line),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (!candidate.isLinkable) ReceiptFxConflict(Modifier.padding(start = 48.dp))
                }
            }
        }
    }
    if (page.offered.isEmpty() && !page.matchFieldsEdited && (page.amountEdited || !page.dateEdited)) {
        item {
            Text(
                // After an edit hestia hasn't been asked yet whether something matches.
                stringResource(
                    if (page.amountEdited) R.string.hestia_submission_matches_amount_stale else R.string.hestia_submission_no_matches,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ReceiptCandidateOption(label: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(label)
    }
}

/** Hestia's web review label for a transaction that cannot be linked until its FX evidence is resolved. */
@Composable
internal fun ReceiptFxConflict(modifier: Modifier = Modifier) {
    Text(stringResource(R.string.hestia_receipt_inbox_conflicting_fx), modifier, fontWeight = FontWeight.Bold)
}

@Composable
internal fun describeCandidate(candidate: HestiaReceiptCandidate, day: LocalDate? = candidate.date): String {
    val locale = LocalConfiguration.current.locales[0]
    val date = day?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)) ?: "—"
    val amount = formatHestiaTransactionMoney(candidate.amount, candidate.currency, locale)
    val merchant = if (candidate.merchantTokenHit) " ✓" else ""
    return "$date · $amount$merchant"
}

/** An error while a receipt is added. One that iOS gives a title is shown as there, any other as one sentence. */
@Composable
internal fun ReceiptIssue(@StringRes issue: Int) {
    val title = receiptIssueTitle(issue)
    // Whoever changed the draft may have confirmed it, and a second reading would double the receipt.
    val message = if (issue == R.string.hestia_submission_changed) R.string.hestia_submission_uncertain else issue
    Column(
        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (title == null) {
            Text(stringResource(message), color = MaterialTheme.colorScheme.error)
        } else {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The title that iOS `ReceiptError` has for the same message. */
@StringRes
private fun receiptIssueTitle(@StringRes issue: Int): Int? = when (issue) {
    R.string.hestia_submission_draft_quota -> R.string.hestia_submission_draft_quota_title
    R.string.hestia_submission_draft_expired -> R.string.hestia_submission_draft_expired_title
    R.string.hestia_submission_too_large, R.string.receipt_text_too_long -> R.string.hestia_submission_too_large_title
    R.string.hestia_receipt_group_disabled -> R.string.hestia_submission_disabled_title
    R.string.hestia_submission_changed -> R.string.hestia_submission_changed
    else -> null
}

@Composable
private fun ReceiptReviewHeader(
    fields: HestiaReceiptReviewFields,
    enabled: Boolean,
    edit: (HestiaReceiptReviewFields.() -> HestiaReceiptReviewFields) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(R.string.hestia_submission_receipt), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        ReceiptField(fields.shop, R.string.hestia_submission_shop, enabled) { value -> edit { copy(shop = value) } }
        ReceiptField(fields.taxNumber, R.string.hestia_submission_tax_number, enabled, KeyboardType.Number, fields.taxNumberValid) { value ->
            edit { copy(taxNumber = value) }
        }
        ReceiptDateField(fields.date, enabled) { value -> edit { copy(date = value) } }
        ReceiptField(fields.time, R.string.hestia_submission_time, enabled, KeyboardType.Text, fields.timeValid) { value ->
            edit { copy(time = value) }
        }
        ReceiptChoice(
            R.string.hestia_submission_kind, fields.kind, HestiaReceiptKind.entries, enabled && fields.kind != null,
            { if (it == HestiaReceiptKind.Purchase) R.string.hestia_submission_purchase else R.string.hestia_submission_refund },
        ) { value -> edit { copy(kind = value) } }
        ReceiptChoice(
            R.string.hestia_submission_payment, fields.payment, HestiaReceiptPayment.entries, enabled,
            { payment ->
                when (payment) {
                    HestiaReceiptPayment.Card -> R.string.hestia_submission_card
                    HestiaReceiptPayment.Blik -> R.string.hestia_submission_blik
                    HestiaReceiptPayment.Cash -> R.string.hestia_submission_cash
                    HestiaReceiptPayment.Mixed -> R.string.hestia_submission_mixed
                    HestiaReceiptPayment.Unknown -> R.string.hestia_submission_unknown
                }
            },
        ) { value -> edit { copy(payment = value) } }
        ReceiptField(fields.total, R.string.hestia_submission_total, enabled, KeyboardType.Decimal, fields.totalValid) { value ->
            edit { copy(total = value) }
        }
        ReceiptField(fields.currency, R.string.hestia_submission_currency, enabled, KeyboardType.Ascii, fields.currencyValid) { value ->
            edit { copy(currency = value) }
        }
    }
}

@Composable
private fun ReceiptField(
    text: String,
    @StringRes label: Int,
    enabled: Boolean,
    keyboard: KeyboardType = KeyboardType.Text,
    valid: Boolean = true,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        colors = hestiaTextFieldColors(),
        value = text, onValueChange = onChange, enabled = enabled, singleLine = true, isError = !valid,
        label = { Text(stringResource(label)) }, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = keyboard),
    )
}

/** Today and the current year are accent text on the plain picker, and typing a date shows a field label. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun hestiaDatePickerColors(): DatePickerColors = DatePickerDefaults.colors(
    todayContentColor = MaterialTheme.colorScheme.accentText,
    currentYearContentColor = MaterialTheme.colorScheme.accentText,
    dateTextFieldColors = hestiaTextFieldColors(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReceiptDateField(date: LocalDate?, enabled: Boolean, onPick: (LocalDate) -> Unit) {
    var pickerOpen by remember { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val formatted = date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
    Column {
        Text(stringResource(R.string.hestia_submission_date), style = MaterialTheme.typography.labelMedium)
        // A receipt can't be saved without a date, so a missing one stands out, and not by its colour alone.
        val missing = stringResource(R.string.hestia_submission_set_date)
        OutlinedButton(
            enabled = enabled, onClick = { pickerOpen = true },
            modifier = if (formatted == null) Modifier.semantics { error(missing) } else Modifier,
            border = if (formatted == null) {
                BorderStroke(2.dp, MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.outlinedButtonBorder(enabled)
            },
        ) {
            if (formatted != null) Text(formatted)
            else Text(missing, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
        }
    }
    if (pickerOpen) {
        val picker = rememberDatePickerState(
            initialSelectedDateMillis = date?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
            yearRange = minOf(date?.year ?: 1900, 1900)..maxOf(date?.year ?: 2100, 2100),
        )
        DatePickerDialog(
            onDismissRequest = { pickerOpen = false },
            confirmButton = {
                HestiaTextButton(enabled = picker.selectedDateMillis != null, onClick = {
                    picker.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                    pickerOpen = false
                }) { Text(stringResource(R.string.display_settings_done)) }
            },
            dismissButton = {
                HestiaTextButton(onClick = { pickerOpen = false }) { Text(stringResource(R.string.hestia_pairing_cancel)) }
            },
        ) { DatePicker(picker, colors = hestiaDatePickerColors()) }
    }
}

@Composable
private fun <T> ReceiptChoice(
    @StringRes caption: Int,
    selected: T?,
    options: List<T>,
    enabled: Boolean,
    label: (T) -> Int,
    onSelect: (T) -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    Column {
        Text(stringResource(caption), style = MaterialTheme.typography.labelMedium)
        Box {
            OutlinedButton(enabled = enabled, onClick = { picking = true }) {
                Text(stringResource(selected?.let(label) ?: R.string.hestia_submission_unknown))
            }
            DropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                options.forEach { option ->
                    DropdownMenuItem(text = { Text(stringResource(label(option))) }, onClick = {
                        picking = false
                        onSelect(option)
                    })
                }
            }
        }
    }
}
