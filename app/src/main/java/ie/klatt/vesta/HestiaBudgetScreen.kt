package ie.klatt.vesta

import android.icu.text.DateFormat
import android.icu.util.TimeZone
import android.icu.util.ULocale
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Date
import java.util.Locale

internal data class HestiaBudgetUi(
    val content: HestiaBudgetContent = HestiaBudgetContent.Loading,
    val canGoNext: Boolean = false,
    val isRefreshing: Boolean = false,
    val analytics: HestiaBudgetAnalyticsContent? = null,
    /** Null for an earlier month, without accounts, or when this hestia doesn't offer the balances. */
    val balances: HestiaBudgetBalances? = null,
    val catalog: List<HestiaBudgetCategoryDefinition> = emptyList(),
    val catalogStatus: HestiaBudgetCatalogStatus = HestiaBudgetCatalogStatus.Loading,
    /** A delegated ledger. The screen stays the owner's, without write controls or the owner's name. */
    val sharedReadOnly: Boolean = false,
)

/** Whether [HestiaBudgetUi.catalog] is the complete catalog; after a failure it is only stale data. */
internal sealed interface HestiaBudgetCatalogStatus {
    data object Loading : HestiaBudgetCatalogStatus
    data object Loaded : HestiaBudgetCatalogStatus
    data class Failed(val failure: HestiaBudgetContent.Failed) : HestiaBudgetCatalogStatus
}

internal sealed interface HestiaBudgetAnalyticsContent {
    data object Loading : HestiaBudgetAnalyticsContent
    data class Loaded(val analytics: HestiaBudgetAnalytics) : HestiaBudgetAnalyticsContent
    data class Failed(val failure: HestiaBudgetContent.Failed) : HestiaBudgetAnalyticsContent
}

internal sealed interface HestiaBudgetContent {
    data object Loading : HestiaBudgetContent
    data class Loaded(val monthly: HestiaBudgetMonthly) : HestiaBudgetContent
    data class Failed(
        @StringRes val title: Int,
        @StringRes val message: Int? = null,
        val retryable: Boolean = true,
    ) : HestiaBudgetContent
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaBudgetScreen(
    state: HestiaBudgetUi,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectCurrency: (String) -> Unit,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
    onCategory: ((HestiaBudgetCategory) -> Unit)? = null,
    list: LazyListState = rememberLazyListState(),
    transactions: @Composable () -> Unit = {},
) {
    BackHandler(onBack = onClose)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.hestia_budget_title)) },
                navigationIcon = {
                    HestiaTextButton(onClick = onClose) { Text(stringResource(R.string.display_settings_done)) }
                },
            )
        },
    ) { insets ->
        val body = Modifier.fillMaxSize().padding(insets)
        when (val content = state.content) {
            HestiaBudgetContent.Loading -> Box(body, contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            is HestiaBudgetContent.Loaded -> PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = onRefresh,
                modifier = body,
            ) {
                MonthlyBudget(
                    content.monthly, state.canGoNext, state.sharedReadOnly, onPreviousMonth, onNextMonth,
                    onSelectCurrency, onCategory, transactions,
                    BudgetAnalyticsState(state.analytics, state.catalog, state.catalogStatus, onRefresh),
                    state.balances, list,
                )
            }
            is HestiaBudgetContent.Failed -> Box(body.padding(24.dp), contentAlignment = Alignment.Center) {
                BudgetStatus(content, onRefresh)
            }
        }
    }
}

@Composable
private fun MonthlyBudget(
    monthly: HestiaBudgetMonthly,
    canGoNext: Boolean,
    sharedReadOnly: Boolean,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectCurrency: (String) -> Unit,
    onCategory: ((HestiaBudgetCategory) -> Unit)?,
    transactions: @Composable () -> Unit,
    analytics: BudgetAnalyticsState,
    balances: HestiaBudgetBalances?,
    list: LazyListState,
) {
    val locale = LocalLocale.current.platformLocale
    val formats = remember(locale, monthly.currency) { BudgetFormats(locale, monthly.currency) }
    val monthTitle = remember(locale, monthly.period) { formatHestiaBudgetMonth(monthly.period, locale) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "month") {
            BudgetMonthSwitcher(monthTitle, monthly, canGoNext, onPreviousMonth, onNextMonth, onSelectCurrency)
        }
        if (sharedReadOnly) {
            item(key = "shared-read-only") {
                Text(
                    stringResource(R.string.hestia_budget_shared_read_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item(key = "summary") { BudgetSummaryCard(monthly, formats) }
        balances?.let { item(key = "balances") { HestiaBudgetBalancesCard(it, locale) } }
        when (val month = monthly.forecast) {
            HestiaBudgetMonthForecast.NotOffered -> monthly.pace?.let { item(key = "pace") { BudgetPaceCard(it, formats) } }
            HestiaBudgetMonthForecast.None -> Unit
            HestiaBudgetMonthForecast.TooLittleHistory ->
                item(key = "forecast") { HestiaBudgetForecastCard(null, null, formats) }
            is HestiaBudgetMonthForecast.Available -> {
                item(key = "forecast") {
                    HestiaBudgetForecastCard(month.forecast, monthly.summary?.remaining, formats)
                }
                month.forecast.savings?.let {
                    item(key = "savings") { HestiaBudgetSavingsCard(it, monthly.period, formats) }
                }
            }
        }
        monthly.runway?.let { item(key = "runway") { HestiaBudgetRunwayCard(it, formats) } }
        item(key = "categories") { BudgetCategoryCard(monthly.categories, formats, onCategory) }
        when (val content = analytics.content) {
            null -> Unit
            HestiaBudgetAnalyticsContent.Loading -> item(key = "analytics-loading") { BudgetPendingCard(null) }
            is HestiaBudgetAnalyticsContent.Loaded -> {
                item(key = "analytics-total") { BudgetTotalCard(content.analytics, monthly.currency, locale) }
                item(key = "analytics-catalog") {
                    when (val status = analytics.catalogStatus) {
                        HestiaBudgetCatalogStatus.Loaded ->
                            BudgetCatalogCard(content.analytics.overview, analytics.catalog, locale)
                        HestiaBudgetCatalogStatus.Loading -> BudgetPendingCard(R.string.hestia_budget_categories)
                        is HestiaBudgetCatalogStatus.Failed ->
                            BudgetFailedCard(R.string.hestia_budget_categories, status.failure, analytics.onRetry)
                    }
                }
            }
            is HestiaBudgetAnalyticsContent.Failed -> item(key = "analytics-failed") {
                BudgetFailedCard(null, content.failure, analytics.onRetry)
            }
        }
        item(key = "transactions") { transactions() }
    }
}

@Composable
private fun BudgetPendingCard(@StringRes title: Int?) {
    BudgetCard {
        title?.let { BudgetCardHeading(it) }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    }
}

@Composable
private fun BudgetFailedCard(@StringRes title: Int?, failure: HestiaBudgetContent.Failed, onRetry: () -> Unit) {
    BudgetCard {
        title?.let { BudgetCardHeading(it) }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { BudgetStatus(failure, onRetry) }
    }
}

@Composable
private fun BudgetCardHeading(@StringRes title: Int) {
    Text(stringResource(title), modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun BudgetMonthSwitcher(
    title: String,
    monthly: HestiaBudgetMonthly,
    canGoNext: Boolean,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectCurrency: (String) -> Unit,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        BudgetMonthButton(R.string.hestia_budget_previous_month, if (rtl) "›" else "‹", true, onPreviousMonth)
        Text(
            title,
            modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        BudgetMonthButton(R.string.hestia_budget_next_month, if (rtl) "‹" else "›", canGoNext, onNextMonth)
        if (monthly.availableCurrencies.size > 1) {
            BudgetCurrencyMenu(monthly.currency, monthly.availableCurrencies, onSelectCurrency)
        }
    }
}

@Composable
private fun BudgetMonthButton(@StringRes label: Int, symbol: String, enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(label)
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.semantics { contentDescription = description }) {
        Text(symbol, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun BudgetCurrencyMenu(currency: String, currencies: List<String>, onSelectCurrency: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val description = stringResource(R.string.hestia_budget_currency)
    Box {
        HestiaTextButton(onClick = { expanded = true }, modifier = Modifier.semantics { contentDescription = description }) {
            Text(currency)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            currencies.forEach { option ->
                val isSelected = option == currency
                DropdownMenuItem(
                    text = { Text(option) },
                    leadingIcon = { RadioButton(selected = isSelected, onClick = null) },
                    modifier = Modifier.semantics { selected = isSelected },
                    onClick = {
                        expanded = false
                        onSelectCurrency(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun BudgetSummaryCard(monthly: HestiaBudgetMonthly, formats: BudgetFormats) {
    val summary = monthly.summary
    BudgetCard {
        if (summary == null) {
            Text(stringResource(R.string.hestia_budget_no_configuration), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val isOver = summary.remaining.signum() < 0
            Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(
                        if (monthly.isCurrentMonth) R.string.hestia_budget_remaining_now else R.string.hestia_budget_remaining,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    formats.amount(summary.remaining),
                    style = MaterialTheme.typography.displaySmall,
                    color = if (isOver) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BudgetMetric(R.string.hestia_budget_spent, formats.amount(summary.spent), Modifier.weight(1f))
                BudgetMetric(R.string.hestia_budget_title, formats.amount(summary.startBudget), Modifier.weight(1f))
            }
        }
        monthly.ledgerAsOf?.let { BudgetLabeledValue(R.string.hestia_budget_data_as_of, formats.dateTime.format(Date.from(it))) }
    }
}

@Composable
private fun BudgetMetric(@StringRes label: Int, amount: String, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(amount, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun BudgetPaceCard(pace: HestiaBudgetPace, formats: BudgetFormats) {
    val status = when (pace.status) {
        HestiaBudgetPaceStatus.Historical -> R.string.hestia_budget_previous_month
        HestiaBudgetPaceStatus.NoBudget -> R.string.hestia_budget_no_budget
        HestiaBudgetPaceStatus.AlreadyReached -> R.string.hestia_budget_reached
        HestiaBudgetPaceStatus.NoPositivePace -> R.string.hestia_budget_no_spending_pace
        HestiaBudgetPaceStatus.RunsOut -> R.string.hestia_budget_over_budget_pace
        HestiaBudgetPaceStatus.WithinBudget -> R.string.hestia_budget_within_budget
        HestiaBudgetPaceStatus.Unknown -> R.string.hestia_budget_unknown
    }
    BudgetCard {
        BudgetLabeledValue(R.string.hestia_budget_pace, stringResource(status))
        pace.projectedMonthSpend?.let { BudgetLabeledValue(R.string.hestia_budget_projected_spend, formats.amount(it)) }
        pace.exhaustionDay?.let { BudgetLabeledValue(R.string.hestia_budget_exhaustion_day, formats.wholeNumber.format(it)) }
    }
}

@Composable
private fun BudgetCategoryCard(
    categories: List<HestiaBudgetCategory>,
    formats: BudgetFormats,
    onCategory: ((HestiaBudgetCategory) -> Unit)?,
) {
    BudgetCard {
        Text(
            stringResource(R.string.hestia_budget_categories),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        if (categories.isEmpty()) {
            Text(stringResource(R.string.hestia_budget_no_categories), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        categories.sortedByDescending { it.displayedSpending }.forEach { category ->
            val onClick = onCategory?.takeUnless { category.isOneOff }?.let { { it(category) } }
            BudgetCategoryRow(category, formats, onClick)
        }
    }
}

@Composable
private fun BudgetCategoryRow(category: HestiaBudgetCategory, formats: BudgetFormats, onClick: (() -> Unit)?) {
    val limit = category.limit
    val limitSpending = limit?.spendingBasis
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val progressColor = if (limit?.isOver == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val modifier = Modifier.fillMaxWidth().let { if (onClick == null) it else it.clickable(onClick = onClick) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            category.colorHue?.let { hue ->
                Box(Modifier.size(8.dp).background(Color.hsv(hue.toFloat(), 0.65f, 0.85f), CircleShape))
            }
            Text(
                category.name ?: stringResource(R.string.hestia_budget_uncategorised),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (onClick != null) HestiaChevron()
        }
        if (limit != null && limitSpending == null) {
            BudgetLabeledValue(R.string.hestia_budget_spent, formats.amount(category.netSpending))
        }
        StackableRow(spacing = 8.dp, name = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                when {
                    limit == null -> Text(formats.amount(category.netSpending), style = MaterialTheme.typography.bodyMedium)
                    limitSpending == null -> {
                        Text(stringResource(R.string.hestia_budget_title), style = MaterialTheme.typography.bodyMedium)
                        Text(formats.amount(limit.monthlyLimit), style = MaterialTheme.typography.bodyMedium, color = secondary)
                    }
                    else -> {
                        Text(formats.amount(limitSpending), style = MaterialTheme.typography.bodyMedium)
                        Text("/ ${formats.amount(limit.monthlyLimit)}", style = MaterialTheme.typography.bodyMedium, color = secondary)
                    }
                }
            }
        }, amount = {
            if (limit == null) {
                Text(stringResource(R.string.hestia_budget_no_limit), style = MaterialTheme.typography.bodyMedium, color = secondary)
            } else {
                Text(
                    formats.percent.format(limit.percentUsedFloor.setScale(0, RoundingMode.DOWN).movePointLeft(2)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (limit.isOver) progressColor else secondary,
                )
            }
        })
        if (limit != null) {
            val progress = limit.percentUsedFloor.movePointLeft(2).toFloat().coerceIn(0f, 1f)
            val label = stringResource(R.string.hestia_budget_used)
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                color = progressColor,
            )
        }
    }
}

private class BudgetAnalyticsState(
    val content: HestiaBudgetAnalyticsContent?,
    val catalog: List<HestiaBudgetCategoryDefinition>,
    val catalogStatus: HestiaBudgetCatalogStatus,
    val onRetry: () -> Unit,
)

/** The "Total" card: per-currency net spending and the monthly spend bars. */
@Composable
private fun BudgetTotalCard(analytics: HestiaBudgetAnalytics, currency: String, locale: Locale) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    BudgetCard {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.hestia_budget_total),
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(analytics.overview.period, style = MaterialTheme.typography.labelSmall, color = secondary)
        }
        analytics.overview.currencies.forEach { total ->
            val amount = remember(locale, total) { BudgetFormats(locale, total.currency).amount(total.netSpending) }
            StackableRow(spacing = 8.dp, name = {
                Text(total.currency, style = MaterialTheme.typography.bodyMedium)
            }, amount = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.hestia_budget_spent), style = MaterialTheme.typography.bodyMedium, color = secondary)
                    Text(amount, style = MaterialTheme.typography.bodyMedium)
                }
            })
        }
        if (analytics.months.isNotEmpty()) {
            Text(stringResource(R.string.hestia_budget_spent), style = MaterialTheme.typography.labelSmall, color = secondary)
            BudgetMonthlyBars(analytics.months, currency, locale)
        }
    }
}

@Composable
private fun BudgetMonthlyBars(months: List<HestiaBudgetChartMonth>, currency: String, locale: Locale) {
    val formats = remember(locale, currency) { BudgetFormats(locale, currency) }
    val values = months.map { it.spent.toDouble().takeIf(Double::isFinite)?.coerceAtLeast(0.0) ?: 0.0 }
    val maximum = maxOf(1.0, values.maxOrNull() ?: 1.0)
    val barColor = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 84.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        months.forEachIndexed { index, month ->
            val label = "${month.period} ${formats.amount(month.spent)}"
            val barHeight = maxOf(3.0, 64.0 * values[index] / maximum).dp
            Column(
                modifier = Modifier.weight(1f).clearAndSetSemantics { contentDescription = label },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(Modifier.fillMaxWidth().height(barHeight).background(barColor, RoundedCornerShape(3.dp)))
                Text(
                    month.period.toString().takeLast(2),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private class BudgetCatalogRow(
    val id: String,
    val title: String?,
    val total: HestiaBudgetOverviewCategory?,
    val colorHue: Int?,
    val archived: Boolean,
)

/** Overview category totals first, then catalog categories without spending, each id once. */
private fun budgetCatalogRows(
    overview: HestiaBudgetOverview,
    definitions: List<HestiaBudgetCategoryDefinition>,
): List<BudgetCatalogRow> {
    val byId = definitions.distinctBy { it.id }.associateBy { it.id }
    val totals = overview.categories.sortedByDescending { it.netSpending }.map { total ->
        val definition = total.categoryId?.let(byId::get)
        BudgetCatalogRow(
            id = total.id,
            title = total.name ?: definition?.title,
            total = total,
            colorHue = definition?.colorHue,
            archived = definition?.archived ?: total.archived,
        )
    }
    val represented = overview.categories.mapNotNull { it.categoryId }.toSet()
    val unspent = definitions.filter { it.id !in represented }.map {
        BudgetCatalogRow(id = it.id, title = it.title, total = null, colorHue = it.colorHue, archived = it.archived)
    }
    return (totals + unspent).distinctBy { it.id }
}

/** The analytics "Categories" card: overview totals joined with the category catalog. */
@Composable
private fun BudgetCatalogCard(
    overview: HestiaBudgetOverview,
    definitions: List<HestiaBudgetCategoryDefinition>,
    locale: Locale,
) {
    val rows = remember(overview, definitions) { budgetCatalogRows(overview, definitions) }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    BudgetCard {
        Text(
            stringResource(R.string.hestia_budget_categories),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        if (rows.isEmpty()) {
            Text(stringResource(R.string.hestia_budget_no_categories), color = secondary)
        }
        rows.forEach { row ->
            StackableRow(spacing = 8.dp, name = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    row.colorHue?.let { hue ->
                        Box(Modifier.size(8.dp).background(Color.hsv(hue.toFloat(), 0.65f, 0.85f), CircleShape))
                    }
                    Text(
                        row.title ?: stringResource(R.string.hestia_budget_uncategorised),
                        style = MaterialTheme.typography.bodyMedium,
                        textDecoration = if (row.archived) TextDecoration.LineThrough else null,
                    )
                }
            }, amount = {
                row.total?.let { total ->
                    val amount = remember(locale, total) { BudgetFormats(locale, total.currency).amount(total.netSpending) }
                    Text(amount, style = MaterialTheme.typography.bodyMedium, color = secondary)
                }
            })
        }
    }
}

@Composable
private fun BudgetCard(content: @Composable () -> Unit) {
    HestiaCard(verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
}

@Composable
private fun BudgetLabeledValue(@StringRes label: Int, value: String) {
    StackableRow(spacing = 8.dp, name = {
        Text(
            stringResource(label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }, amount = {
        Text(value, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
    })
}

@Composable
private fun BudgetStatus(content: HestiaBudgetContent.Failed, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(content.title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        content.message?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (content.retryable) {
            HestiaTextButton(onClick = onRetry) { Text(stringResource(R.string.hestia_budget_retry)) }
        }
    }
}

private val budgetTimeZone = ZoneId.of("Europe/Warsaw")

internal fun formatHestiaBudgetMonth(month: YearMonth, locale: Locale): String =
    budgetDateFormat("yMMMM", locale)(month.atDay(1))

/** A budget month is a Gregorian one, also where people use another calendar. */
private fun budgetDateFormat(skeleton: String, locale: Locale): (LocalDate) -> String {
    val calendarLocale = ULocale.forLocale(locale).setKeywordValue("calendar", "gregorian")
    val format = DateFormat.getInstanceForSkeleton(skeleton, calendarLocale).apply {
        timeZone = TimeZone.getTimeZone(budgetTimeZone.id)
    }
    return { format.format(Date.from(it.atStartOfDay(budgetTimeZone).toInstant())) }
}

internal class BudgetFormats(private val locale: Locale, private val code: String) {
    val wholeNumber: NumberFormat = NumberFormat.getIntegerInstance(locale)
    val oneDecimal: NumberFormat = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
    }
    val percent: NumberFormat = NumberFormat.getPercentInstance(locale)
    val dateTime: DateFormat = DateFormat.getInstanceForSkeleton("yMMMdjm", locale)

    /** Day and month without the year, such as "31 Jan". */
    val day: (LocalDate) -> String = budgetDateFormat("MMMd", locale)
    private val shortMonth = budgetDateFormat("yMMM", locale)
    private val money = hestiaMoneyFormat(locale, code)

    /** Such as "Jan 2027". */
    fun month(value: YearMonth): String = shortMonth(value.atDay(1))

    fun amount(value: BigDecimal): String = money?.invoke(value) ?: "${value.toPlainString()} $code"

    /** With every decimal, so that an amount that is missing never reads as zero. */
    fun exactAmount(value: BigDecimal): String =
        hestiaMoneyFormat(locale, code, value.stripTrailingZeros().scale())?.invoke(value) ?: "${value.toPlainString()} $code"
}
