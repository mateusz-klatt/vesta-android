package ie.klatt.vesta

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.math.BigDecimal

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

/** How much can be moved to savings now, in total and from whose accounts. */
@Composable
internal fun HestiaBudgetSavingsCard(savings: HestiaBudgetSavings, formats: BudgetFormats) {
    val isMissing = savings.isMissing
    HestiaCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ForecastHeading(if (isMissing) R.string.hestia_budget_savings_missing else R.string.hestia_budget_savings_spare)
        savings.spare?.let { ForecastAmount(formats.amount(it.abs()), isMissing) }
        if (savings.isIncomplete) BalanceWarning(R.string.hestia_budget_balances_incomplete)
        if (savings.showsShares) savings.shares.forEach { ForecastShare(it, formats, plus = savings.needsPlus(it)) }
    }
}

@Composable
private fun ForecastStep(@StringRes label: Int, value: String) {
    BudgetRow(
        name = {
            Text(
                stringResource(label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        amount = { Text(value, style = MaterialTheme.typography.bodyMedium) },
    )
}

@Composable
private fun ForecastShare(share: HestiaBudgetSavingsShare, formats: BudgetFormats, plus: Boolean) {
    BudgetRow(
        name = { Text(holderName(share.holder), style = MaterialTheme.typography.bodyMedium) },
        amount = {
            if (share.spare == null) {
                BalanceWarning(R.string.hestia_budget_balances_incomplete)
            } else {
                Text(
                    if (plus) formats.amountWithPlus(share.spare) else formats.amount(share.spare),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (share.spare.signum() < 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        },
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
