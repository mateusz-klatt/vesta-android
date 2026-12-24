package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale

/** What the accounts hold now. Missing balances never hide the rest of the budget. */
internal sealed interface HestiaBudgetBalances {
    data object Loading : HestiaBudgetBalances
    data object Failed : HestiaBudgetBalances
    data class Loaded(val money: HestiaBudgetMoney) : HestiaBudgetBalances
}

/** Where the money is now: current accounts, card debt, savings and the rest, each by person. */
@Composable
internal fun HestiaBudgetBalancesCard(balances: HestiaBudgetBalances, locale: Locale) {
    val time = rememberAlarmTimeFormat()
    val formats = remember(locale, time) { BalanceFormats(locale, time) }
    HestiaCard(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            stringResource(R.string.hestia_budget_balances),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        when (balances) {
            HestiaBudgetBalances.Loading -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            HestiaBudgetBalances.Failed -> Text(
                stringResource(R.string.hestia_budget_balances_failed),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            is HestiaBudgetBalances.Loaded -> balances.money.sections.forEach { BalanceSection(it, formats) }
        }
    }
}

@Composable
private fun BalanceSection(section: HestiaBudgetMoneySection, formats: BalanceFormats) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BalanceTotals(
            stringResource(section.kind.title), section.totals, formats, MaterialTheme.typography.titleSmall,
            isIncomplete = section.isIncomplete,
        )
        section.groups.forEach { group ->
            if (section.showsHolders) {
                val totals = if (section.showsSubtotal(group)) group.totals else emptyList()
                BalanceTotals(holderName(group.holder), totals, formats, MaterialTheme.typography.bodyMedium)
            }
            group.accounts.forEach { BalanceAccount(it, formats) }
        }
    }
}

@Composable
private fun BalanceTotals(
    title: String,
    totals: List<HestiaBudgetAmount>,
    formats: BalanceFormats,
    style: TextStyle,
    isIncomplete: Boolean = false,
) {
    BudgetRow(
        name = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, Modifier.alignByBaseline(), style = style)
                if (isIncomplete) BalanceWarning(R.string.hestia_budget_balances_incomplete, Modifier.alignByBaseline())
            }
        },
        amount = { totals.forEach { Text(formats.amount(it), style = style) } },
    )
}

@Composable
private fun BalanceAccount(account: HestiaBudgetAccount, formats: BalanceFormats) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val caption = MaterialTheme.typography.bodySmall
    BudgetRow(
        name = {
            Text(account.title, style = MaterialTheme.typography.bodyMedium, color = secondary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                account.fetchedAt?.let { Text(formats.time(it.toEpochMilli() / 1_000.0), style = caption, color = secondary) }
                if (account.isStale) BalanceWarning(R.string.hestia_budget_balance_stale)
            }
            account.held?.let {
                Text(stringResource(R.string.hestia_budget_blocked, formats.amount(it)), style = caption, color = secondary)
            }
            // Not in place of the amount: a sentence there would leave no room for the name.
            if (account.amount == null) {
                BalanceWarning(
                    if (account.lacksLimit) R.string.hestia_budget_no_card_limit else R.string.hestia_budget_no_balance,
                )
            }
        },
        amount = {
            account.amount?.let {
                Text(formats.amount(it), style = MaterialTheme.typography.bodyMedium, color = secondary)
            }
        },
    )
}

/**
 * A name with its amount beside it, or below it when the text is very large.
 * Reads as one element, so that TalkBack says the amount with the account it belongs to.
 */
@Composable
internal fun BudgetRow(name: @Composable ColumnScope.() -> Unit, amount: @Composable ColumnScope.() -> Unit) {
    StackableRow(Modifier.semantics(mergeDescendants = true) {}, name = name, amount = amount)
}

/** Side by side, or one below the other when the text is so large that one of them would break inside a word. */
@Composable
internal fun StackableRow(
    modifier: Modifier = Modifier,
    spacing: Dp = 12.dp,
    lineSpacing: Dp = 2.dp,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    name: @Composable ColumnScope.() -> Unit,
    amount: @Composable ColumnScope.() -> Unit,
) {
    val row = modifier.fillMaxWidth()
    val lines = Arrangement.spacedBy(lineSpacing)
    if (isTextVeryLarge()) {
        Column(row, verticalArrangement = lines) {
            name()
            amount()
        }
    } else {
        Row(row, horizontalArrangement = Arrangement.spacedBy(spacing), verticalAlignment = verticalAlignment) {
            Column(Modifier.weight(1f), verticalArrangement = lines, content = name)
            Column(horizontalAlignment = Alignment.End, verticalArrangement = lines, content = amount)
        }
    }
}

@Composable
internal fun isTextVeryLarge(): Boolean = LocalDensity.current.fontScale >= StackedFontScale

/** About where the accessibility text sizes of iOS begin. */
private const val StackedFontScale = 1.5f

@Composable
internal fun BalanceWarning(@StringRes text: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(text), modifier,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.accentText,
    )
}

@Composable
internal fun holderName(holder: HestiaBudgetAccountHolder?): String = when (holder) {
    HestiaBudgetAccountHolder.Joint -> stringResource(R.string.hestia_budget_joint)
    is HestiaBudgetAccountHolder.Person -> holder.name.ifEmpty { stringResource(R.string.hestia_budget_holder_unset) }
    is HestiaBudgetAccountHolder.Other -> holder.name
    null -> stringResource(R.string.hestia_budget_holder_unset)
}

private val HestiaBudgetAccountKind.title: Int
    @StringRes get() = when (this) {
        HestiaBudgetAccountKind.Current -> R.string.hestia_budget_current_accounts
        HestiaBudgetAccountKind.CreditCard -> R.string.hestia_budget_card_debt
        HestiaBudgetAccountKind.Savings -> R.string.hestia_budget_savings
        HestiaBudgetAccountKind.Other -> R.string.hestia_budget_other_accounts
    }

private class BalanceFormats(private val locale: Locale, val time: (Double) -> String) {
    fun amount(amount: HestiaBudgetAmount): String =
        hestiaMoneyFormat(locale, amount.currency)?.invoke(amount.value)
            ?: "${amount.value.toPlainString()} ${amount.currency}"
}
