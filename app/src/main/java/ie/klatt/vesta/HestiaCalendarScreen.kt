package ie.klatt.vesta

import android.icu.text.DateFormat
import android.icu.util.TimeZone
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

internal data class HestiaCalendarUi(
    val today: LocalDate,
    val timeZone: ZoneId,
    val content: HestiaCalendarContent = HestiaCalendarContent.Loading,
    val groups: List<String> = emptyList(),
    val selectedGroup: String? = null,
    val isRefreshing: Boolean = false,
)

internal sealed interface HestiaCalendarContent {
    data object Loading : HestiaCalendarContent
    data class Loaded(val days: List<HestiaAgendaDay>, val truncated: Boolean) : HestiaCalendarContent
    data object Disabled : HestiaCalendarContent
    data object Unavailable : HestiaCalendarContent
    data class Failed(@StringRes val detail: Int? = null) : HestiaCalendarContent
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HestiaCalendarScreen(
    state: HestiaCalendarUi,
    onGroupChanged: (String?) -> Unit,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    val locale = LocalLocale.current.platformLocale
    val use24HourTime = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val formatters = remember(locale, state.timeZone, use24HourTime) {
        AgendaFormatters(locale, state.timeZone, use24HourTime)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.hestia_calendar_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    if (state.groups.size > 1) {
                        AgendaGroupMenu(state.groups, state.selectedGroup, onGroupChanged)
                    }
                },
                actions = {
                    HestiaTextButton(onClick = onClose) { Text(stringResource(R.string.display_settings_done)) }
                },
            )
        },
    ) { insets ->
        PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize().padding(insets),
        ) {
            AgendaList(state, formatters)
            when (val content = state.content) {
                HestiaCalendarContent.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                is HestiaCalendarContent.Loaded -> {
                    if (content.days.isEmpty()) {
                        AgendaStatus(R.string.hestia_calendar_empty, modifier = Modifier.align(Alignment.Center))
                    }
                }
                HestiaCalendarContent.Disabled -> {
                    AgendaStatus(R.string.hestia_calendar_disabled, modifier = Modifier.align(Alignment.Center))
                }
                HestiaCalendarContent.Unavailable -> {
                    AgendaStatus(R.string.hestia_calendar_unavailable, modifier = Modifier.align(Alignment.Center))
                }
                is HestiaCalendarContent.Failed -> {
                    AgendaStatus(
                        R.string.hestia_calendar_failed,
                        Modifier.align(Alignment.Center),
                        content.detail,
                        onRetry = onRefresh,
                    )
                }
            }
        }
    }
}

@Composable
private fun AgendaGroupMenu(
    groups: List<String>,
    selectedGroup: String?,
    onGroupChanged: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                painter = painterResource(R.drawable.ic_filter),
                contentDescription = stringResource(R.string.hestia_calendar_group),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            groups.forEachIndexed { index, group ->
                val value = group.takeIf { index != 0 }
                val isSelected = selectedGroup == value
                DropdownMenuItem(
                    text = { Text(group) },
                    leadingIcon = { RadioButton(selected = isSelected, onClick = null) },
                    modifier = Modifier.semantics { selected = isSelected },
                    onClick = {
                        expanded = false
                        onGroupChanged(value)
                    },
                )
            }
        }
    }
}

@Composable
private fun AgendaList(state: HestiaCalendarUi, formatters: AgendaFormatters) {
    val loaded = state.content as? HestiaCalendarContent.Loaded
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (loaded != null) {
            loaded.days.forEach { day ->
                item {
                    val label = when (day.date) {
                        state.today -> stringResource(R.string.hestia_calendar_today)
                        state.today.plusDays(1) -> stringResource(R.string.hestia_calendar_tomorrow)
                        else -> formatters.day(day.date)
                    }
                    Text(
                        label,
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                items(day.occurrences) { occurrence -> AgendaRow(occurrence, formatters) }
            }
            if (loaded.truncated) {
                item {
                    Text(
                        stringResource(R.string.hestia_calendar_truncated),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun AgendaRow(occurrence: HestiaAgendaOccurrence, formatters: AgendaFormatters) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                occurrence.summary.ifBlank { stringResource(R.string.hestia_calendar_no_title) },
                style = MaterialTheme.typography.bodyLarge,
            )
            if (occurrence.location.isNotBlank()) {
                Text(
                    occurrence.location,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            val time = if (occurrence.allDay) {
                stringResource(R.string.hestia_calendar_all_day)
            } else {
                formatters.timeRange(occurrence.start, occurrence.end)
            }
            time?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End,
                )
            }
            if (occurrence.status == HestiaAgendaStatus.Tentative) {
                Text(
                    stringResource(R.string.hestia_calendar_tentative),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.accentText,
                )
            }
        }
    }
}

@Composable
private fun AgendaStatus(
    @StringRes title: Int,
    modifier: Modifier = Modifier,
    @StringRes detail: Int? = null,
    onRetry: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        detail?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        onRetry?.let {
            HestiaTextButton(onClick = it) { Text(stringResource(R.string.hestia_alarm_retry)) }
        }
    }
}

private class AgendaFormatters(locale: Locale, private val zone: ZoneId, use24HourTime: Boolean) {
    private val formatZone = TimeZone.getTimeZone(java.util.TimeZone.getTimeZone(zone).id)
    private val dateFormat = DateFormat.getInstanceForSkeleton("EEEEMMMd", locale).apply {
        timeZone = formatZone
    }
    private val timeFormat = DateFormat.getInstanceForSkeleton(if (use24HourTime) "Hm" else "hm", locale).apply {
        timeZone = formatZone
    }

    fun day(date: LocalDate): String = dateFormat.format(Date.from(date.atStartOfDay(zone).toInstant()))

    fun timeRange(start: HestiaAgendaTime, end: HestiaAgendaTime): String? {
        if (start !is HestiaAgendaTime.Timed || end !is HestiaAgendaTime.Timed) return null
        val from = time(start.instant)
        return if (end.instant > start.instant) "$from – ${time(end.instant)}" else from
    }

    private fun time(instant: Instant): String = timeFormat.format(Date.from(instant))
}
