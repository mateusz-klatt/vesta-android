package ie.klatt.vesta

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class HomeAction(@StringRes val label: Int, @DrawableRes val icon: Int) {
    ReviewReceipts(R.string.hestia_receipt_inbox_open, R.drawable.ic_home_review_receipts),
    Budget(R.string.hestia_budget_title, R.drawable.ic_home_budget),
    AddReceipt(R.string.hestia_submission_title, R.drawable.ic_home_add_receipt),
    Calendar(R.string.hestia_calendar_open, R.drawable.ic_home_calendar),
    Settings(R.string.display_settings_title, R.drawable.ic_home_settings),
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
): List<HomeToolbarItem> = buildList {
    if (canReviewReceipts) add(HomeToolbarItem(HomeAction.ReviewReceipts, onReviewReceipts))
    if (canReadBudget) add(HomeToolbarItem(HomeAction.Budget, onBudget))
    if (canAddReceipt) add(HomeToolbarItem(HomeAction.AddReceipt, onAddReceipt))
    if (calendarAvailable) add(HomeToolbarItem(HomeAction.Calendar, onCalendar))
    add(HomeToolbarItem(HomeAction.Settings, onSettings))
}

private val ActionSize = 48.dp
private val TitleReserve = 120.dp

// Leaves room for the title; when not everything fits, one slot is given to the overflow button.
internal fun inlineActionCount(width: Dp, total: Int): Int {
    val slots = ((width - TitleReserve) / ActionSize).toInt()
    return if (total <= slots) total else (slots - 1).coerceAtLeast(0)
}

@Composable
internal fun HestiaHomeTopBar(items: List<HomeToolbarItem>, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val inline = inlineActionCount(maxWidth, items.size)
        TopAppBar(
            title = { Text(stringResource(R.string.hestia_rooms)) },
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
