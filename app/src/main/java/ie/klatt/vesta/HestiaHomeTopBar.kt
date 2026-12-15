package ie.klatt.vesta

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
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

@Composable
internal fun HestiaHomeTopBar(
    items: List<HomeToolbarItem>,
    scrollBehavior: TopAppBarScrollBehavior? = null,
) {
    val colors = MaterialTheme.colorScheme
    // Like the iOS navigation bar, give the expanded title its own line below the actions.
    LargeTopAppBar(
        title = { Text(stringResource(R.string.hestia_rooms), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = colors.background,
            scrolledContainerColor = colors.surface,
            actionIconContentColor = colors.primary,
        ),
        scrollBehavior = scrollBehavior,
        actions = {
            // If a window is narrower than the touch targets, the same row stays reachable by scrolling.
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                items.forEach { item ->
                    IconButton(onClick = item.onClick, modifier = Modifier.size(48.dp)) {
                        Icon(painterResource(item.action.icon), stringResource(item.action.label))
                    }
                }
            }
        },
    )
}
