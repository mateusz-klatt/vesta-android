package ie.klatt.vesta

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

internal enum class HomeAction(@StringRes val label: Int, @DrawableRes val icon: Int) {
    ReviewReceipts(R.string.hestia_receipt_inbox_open, R.drawable.ic_home_review_receipts),
    Budget(R.string.hestia_budget_title, R.drawable.ic_home_budget),
    AddReceipt(R.string.hestia_submission_title, R.drawable.ic_home_add_receipt),
    Alarm(R.string.hestia_alarm_title, R.drawable.ic_home_alarm),
    Calendar(R.string.hestia_calendar_open, R.drawable.ic_home_calendar),
    Settings(R.string.display_settings_title, R.drawable.ic_home_settings),

    /** Shown in the Add receipt slot while this device is not paired, like the iOS `link` button. */
    PairDevice(R.string.hestia_pairing_pair_device, R.drawable.ic_home_pair),
}

internal class HomeToolbarItem(val action: HomeAction, val onClick: () -> Unit)

// Order follows iOS HomeView; hidden actions are omitted, not disabled.
internal fun homeToolbarItems(
    canReviewReceipts: Boolean,
    canReadBudget: Boolean,
    canAddReceipt: Boolean,
    calendarAvailable: Boolean,
    onReviewReceipts: () -> Unit,
    onBudget: () -> Unit,
    onAddReceipt: () -> Unit,
    onCalendar: () -> Unit,
    onSettings: () -> Unit,
    canPairDevice: Boolean = false,
    onPairDevice: () -> Unit = {},
    canViewAlarm: Boolean = false,
    onAlarm: () -> Unit = {},
): List<HomeToolbarItem> = buildList {
    if (canReviewReceipts) add(HomeToolbarItem(HomeAction.ReviewReceipts, onReviewReceipts))
    if (canReadBudget) add(HomeToolbarItem(HomeAction.Budget, onBudget))
    if (canAddReceipt) {
        add(HomeToolbarItem(HomeAction.AddReceipt, onAddReceipt))
    } else if (canPairDevice) {
        add(HomeToolbarItem(HomeAction.PairDevice, onPairDevice))
    }
    if (canViewAlarm) add(HomeToolbarItem(HomeAction.Alarm, onAlarm))
    if (calendarAvailable) add(HomeToolbarItem(HomeAction.Calendar, onCalendar))
    add(HomeToolbarItem(HomeAction.Settings, onSettings))
}

private val ActionSize = 48.dp
// Material3 TopAppBar chrome without a navigation icon: a 12dp title inset plus three 4dp paddings.
// Each is rounded to pixels separately, exactly as the layout does, so fractional densities can't overfill.
private val TitleInset = 12.dp
private val BarPadding = 4.dp
private const val BarPaddingCount = 3

internal fun Density.homeBarChromePx(): Int = TitleInset.roundToPx() + BarPaddingCount * BarPadding.roundToPx()

// Largest prefix of actions that fits; one slot is given to the overflow button only when something overflows.
internal fun inlineActionCount(availablePx: Int, actionPx: Int, total: Int): Int {
    val slots = if (actionPx <= 0) 0 else (availablePx / actionPx).coerceAtLeast(0)
    return if (total <= slots) total else (slots - 1).coerceAtLeast(0)
}

@Composable
internal fun HestiaHomeTopBar(items: List<HomeToolbarItem>, modifier: Modifier = Modifier) {
    val title = stringResource(R.string.hestia_rooms)
    val titleStyle = MaterialTheme.typography.titleLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val insets = TopAppBarDefaults.windowInsets.asPaddingValues()
    val titlePx = remember(title, titleStyle, density, layoutDirection) {
        measurer.measure(title, titleStyle, maxLines = 1, softWrap = false).size.width
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val inline = with(density) {
            val insetsPx = insets.calculateStartPadding(layoutDirection).roundToPx() +
                insets.calculateEndPadding(layoutDirection).roundToPx()
            val available = constraints.maxWidth - insetsPx - homeBarChromePx() - titlePx
            inlineActionCount(available, ActionSize.roundToPx(), items.size)
        }
        TopAppBar(
            title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            actions = {
                items.take(inline).forEach { item ->
                    IconButton(onClick = item.onClick) {
                        Icon(painterResource(item.action.icon), stringResource(item.action.label))
                    }
                }
                if (items.size > inline) HomeOverflowMenu(items.drop(inline))
            },
        )
    }
}

@Composable
private fun HomeOverflowMenu(items: List<HomeToolbarItem>) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(onClick = { expanded = true }) {
        Icon(painterResource(R.drawable.ic_home_more), stringResource(R.string.hestia_home_more_actions))
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        items.forEach { item ->
            DropdownMenuItem(
                text = { Text(stringResource(item.action.label)) },
                leadingIcon = { Icon(painterResource(item.action.icon), contentDescription = null) },
                onClick = {
                    expanded = false
                    item.onClick()
                },
            )
        }
    }
}
