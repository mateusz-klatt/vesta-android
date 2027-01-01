package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.YearMonth

/**
 * What will be left at the month end at the present pace, and how hestia gets there from what remains now.
 *
 * @param forecast null while there is too little history for one.
 */
@Composable
internal fun HestiaBudgetForecastCard(
    forecast: HestiaBudgetForecast?,
    remainingNow: BigDecimal?,
    formats: BudgetFormats,
) {
    HestiaCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ForecastHeading(R.string.hestia_budget_forecast)
        if (forecast == null) {
            Text(
                stringResource(R.string.hestia_budget_forecast_no_history),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@HestiaCard
        }
        Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ForecastAmount(formats.amount(forecast.remaining), isMissing = forecast.remaining.signum() < 0)
            // In words too, so that it doesn't depend on the colour.
            forecast.status.title?.let { title ->
                val isWarning = forecast.status == HestiaBudgetForecastStatus.RunsOut ||
                    forecast.status == HestiaBudgetForecastStatus.AlreadyReached
                Text(
                    stringResource(title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        forecast.exhaustionDay?.let { ForecastStep(R.string.hestia_budget_exhaustion_day, formats.wholeNumber.format(it)) }
        HorizontalDivider()
        remainingNow?.let { ForecastStep(R.string.hestia_budget_remaining_now, formats.amount(it)) }
        // A step of nothing explains nothing.
        listOf(
            R.string.hestia_budget_expected_income to forecast.expectedIncome,
            R.string.hestia_budget_unsettled to forecast.unsettled.negate(),
            R.string.hestia_budget_fixed_payments to forecast.fixedPayments.negate(),
            R.string.hestia_budget_everyday_spending to forecast.everydaySpending.negate(),
        ).filter { (_, amount) -> amount.signum() != 0 }
            .forEach { (label, amount) -> ForecastStep(label, formats.amount(amount)) }
    }
}

/** The money on the accounts now, and what the rest of the month leaves of it. A forecast below zero isn't red. */
@Composable
internal fun HestiaBudgetSavingsCard(savings: HestiaBudgetSavings, month: YearMonth, formats: BudgetFormats) {
    HestiaCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ForecastHeading(R.string.hestia_budget_accounts_now)
        if (savings.leftNow == null) {
            Text(
                stringResource(R.string.hestia_budget_accounts_unknown),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ForecastAmount(formats.amount(savings.leftNow), isMissing = savings.leftNow.signum() < 0)
                Text(
                    stringResource(R.string.hestia_budget_accounts_left),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (savings.isIncomplete) BalanceWarning(R.string.hestia_budget_balances_incomplete)
        savings.stillToPay?.let {
            HorizontalDivider()
            AmountRow(stringResource(R.string.hestia_budget_accounts_spending), formats.amount(it))
        }
        savings.atMonthEnd?.let {
            AmountRow(
                stringResource(R.string.hestia_budget_accounts_projection, formats.day(month.atEndOfMonth())),
                formats.amount(it),
                note = savings.spare?.takeIf { it.signum() > 0 }?.let { stringResource(R.string.hestia_budget_savings_spare) },
            )
        }
        if (savings.spare != null && savings.outlook != null) SavingsAdvice(savings.spare, savings.outlook, formats)
        SavingsDetails(savings, formats)
    }
}

/** Whether money has to be moved to the accounts. In words, so that it doesn't depend on the colour. */
@Composable
private fun SavingsAdvice(spare: BigDecimal, outlook: HestiaBudgetAccountsOutlook, formats: BudgetFormats) {
    if (spare.signum() > 0) return
    val isMissing = spare.signum() < 0
    Text(
        if (isMissing) {
            stringResource(R.string.hestia_budget_accounts_gap, formats.day(outlook.lowestOn), formats.exactAmount(spare.abs()))
        } else {
            stringResource(R.string.hestia_budget_accounts_no_move)
        },
        style = MaterialTheme.typography.bodyMedium,
        color = if (isMissing && !outlook.isMinor) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}

/** What the amount is made of and whose it is, closed until somebody asks. */
@Composable
private fun SavingsDetails(savings: HestiaBudgetSavings, formats: BudgetFormats) {
    var isOpen by rememberSaveable { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { isOpen = !isOpen }.semantics {
            // TalkBack says "collapsed" or "expanded" for these, in the language of the phone.
            if (isOpen) collapse { isOpen = false; true } else expand { isOpen = true; true }
        },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.hestia_budget_accounts_details),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.accentText,
        )
        Icon(painterResource(if (isOpen) R.drawable.ic_chevron_down else R.drawable.ic_chevron_end), contentDescription = null)
    }
    if (isOpen) {
        Text(
            stringResource(R.string.hestia_budget_accounts_note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        savings.outlook?.let { SavingsOutlook(it, formats) }
        if (savings.showsShares) savings.shares.forEach { SavingsShare(it, formats) }
    }
}

@Composable
private fun SavingsOutlook(outlook: HestiaBudgetAccountsOutlook, formats: BudgetFormats) {
    AmountRow(
        stringResource(R.string.hestia_budget_accounts_minimum, formats.day(outlook.lowestOn)),
        formats.amount(outlook.lowest),
    )
    outlook.expectedIncome?.takeIf { it.signum() != 0 }?.let {
        AmountRow(stringResource(R.string.hestia_budget_expected_income), formats.amount(it))
    }
    outlook.rentCover?.takeIf { it.signum() != 0 }?.let {
        AmountRow(stringResource(R.string.hestia_budget_accounts_rent), formats.amount(it))
    }
    outlook.everydaySpending?.let { AmountRow(stringResource(R.string.hestia_budget_accounts_everyday), formats.amount(it)) }
}

@Composable
private fun SavingsShare(share: HestiaBudgetSavingsShare, formats: BudgetFormats) {
    Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        StackableRow(
            name = { Text(holderName(share.holder), style = MaterialTheme.typography.bodyMedium) },
            amount = {
                if (share.spare == null) {
                    BalanceWarning(R.string.hestia_budget_balances_incomplete)
                } else {
                    Text(formats.amount(share.spare), style = MaterialTheme.typography.bodyMedium)
                }
            },
        )
        // Not beside the name: two amounts would leave no room for it.
        if (share.leftNow != null && share.stillToPay != null) {
            Text(
                // From left to right in every language, also when an amount has its own direction.
                "\u2068${formats.amount(share.leftNow)}\u2069 − \u2068${formats.amount(share.stillToPay)}\u2069",
                Modifier.align(if (isTextVeryLarge()) Alignment.Start else Alignment.End),
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** How many months of spending the savings cover, or why nobody can say. It is no alarm, so nothing is red. */
@Composable
internal fun HestiaBudgetRunwayCard(runway: HestiaBudgetSavingsRunway, formats: BudgetFormats) {
    HestiaCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ForecastHeading(R.string.hestia_budget_runway_title)
        runway.status.reason?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        runway.months?.let { ForecastAmount(formats.oneDecimal.format(it), isMissing = false) }
        if (runway.status == HestiaBudgetRunwayStatus.Partial) BalanceWarning(R.string.hestia_budget_balances_incomplete)
        runway.savings?.let { savings ->
            HorizontalDivider()
            val label = stringResource(R.string.hestia_budget_savings)
            AmountRow(runway.balanceDate?.let { "$label · ${formats.day(it)}" } ?: label, formats.amount(savings))
        }
        if (runway.monthlySpending != null && runway.from != null && runway.to != null) {
            AmountRow(
                stringResource(R.string.hestia_budget_runway_spending, formats.month(runway.from), formats.month(runway.to)),
                formats.amount(runway.monthlySpending),
            )
        }
        if (runway.months != null) {
            Text(
                stringResource(R.string.hestia_budget_runway_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The result of the forecast is what counts, so the amounts that lead to it step back. */
@Composable
private fun ForecastStep(@StringRes label: Int, value: String) =
    AmountRow(stringResource(label), value, amountColor = MaterialTheme.colorScheme.onSurfaceVariant)

/** @param note a small line below the label. */
@Composable
private fun AmountRow(
    label: String,
    amount: String,
    note: String? = null,
    amountColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    BudgetRow(
        name = {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            note?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        amount = { Text(amount, style = MaterialTheme.typography.bodyMedium, color = amountColor) },
    )
}

@Composable
private fun ForecastHeading(@StringRes title: Int) {
    Text(
        stringResource(title),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
    )
}

@Composable
private fun ForecastAmount(amount: String, isMissing: Boolean) {
    Text(
        amount,
        style = MaterialTheme.typography.headlineMedium,
        color = if (isMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    )
}

private val HestiaBudgetForecastStatus.title: Int?
    @StringRes get() = when (this) {
        HestiaBudgetForecastStatus.WithinBudget -> R.string.hestia_budget_within_budget
        HestiaBudgetForecastStatus.RunsOut -> R.string.hestia_budget_over_budget_pace
        HestiaBudgetForecastStatus.AlreadyReached -> R.string.hestia_budget_reached
        HestiaBudgetForecastStatus.NoBudget -> R.string.hestia_budget_no_budget
        HestiaBudgetForecastStatus.Other -> null
    }

/** Why there is no estimate. */
private val HestiaBudgetRunwayStatus.reason: Int?
    @StringRes get() = when (this) {
        HestiaBudgetRunwayStatus.Available, HestiaBudgetRunwayStatus.Partial -> null
        HestiaBudgetRunwayStatus.NoBalance -> R.string.hestia_budget_no_balance
        HestiaBudgetRunwayStatus.NoHistory -> R.string.hestia_budget_runway_no_history
        HestiaBudgetRunwayStatus.NoSpending -> R.string.hestia_budget_runway_no_spending
    }
