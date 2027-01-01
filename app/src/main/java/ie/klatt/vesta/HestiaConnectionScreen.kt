package ie.klatt.vesta

import android.Manifest
import android.content.pm.PackageManager
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.text.Collator

@Composable
internal fun HestiaConnectionScreen(
    viewModel: HestiaConnectionViewModel,
    onReceipts: () -> Unit,
    onAddReceipt: (() -> Unit)? = null,
    qrScanner: @Composable (onPayload: (String) -> Unit, onCancel: () -> Unit) -> Unit =
        { onPayload, onCancel -> HestiaQrScannerScreen(onPayload, onCancel) },
) {
    val state by viewModel.ui.collectAsState()
    val calendar by viewModel.calendar.ui.collectAsState()
    val pairing = viewModel.devicePairing?.state?.collectAsState()?.value
    val pairingScreen by viewModel.devicePairingScreen.collectAsState()
    val inbox by viewModel.receiptInbox.ui.collectAsState()
    val budget by viewModel.budget.ui.collectAsState()
    val budgetTransactions by viewModel.budget.transactions.ui.collectAsState()
    val budgetCategory by viewModel.budget.categoryTransactions.ui.collectAsState()
    val alarm by viewModel.alarm.ui.collectAsState()
    val alarmDevices by viewModel.alarm.devices.ui.collectAsState()
    LaunchedEffect(pairing) {
        bindObservedPairing(viewModel.receiptInbox, viewModel.budget)
    }
    val home = state.page as? HestiaConnectionPage.Home
    var showSettings by rememberSaveable(home != null) { mutableStateOf(false) }
    if (home != null) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle, home.origin, home.identity, viewModel) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.refreshCalendarBinding()
                viewModel.openDevicePairing()
            }
        }
        if (home.summary != null) {
            LaunchedEffect(lifecycle, home.origin, home.identity, viewModel) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.watchHome() }
            }
        }
        // Held here, so coming back from a category, or from the alarm opened over it, finds the budget where it was.
        val budgetList = if (budget != null) rememberLazyListState() else null
        alarm?.takeIf {
            pairing?.canViewAlarm == true ||
                (pairing?.alarmRecheckRequired == true && it.failure == HestiaAlarmFailure.Forbidden)
        }?.let { screen ->
            val canReadEvents = pairing?.canReadEvents == true
            if (screen.failure != HestiaAlarmFailure.Forbidden || pairing?.canManageUsers == true) {
                LaunchedEffect(lifecycle, viewModel.alarm, canReadEvents) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.alarm.watch(canReadEvents) }
                }
                LaunchedEffect(lifecycle, viewModel.alarm) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.alarm.watchAccess() }
                }
            }
            // Held here, so coming back from the devices finds the list where it was.
            val alarmList = rememberLazyListState()
            alarmDevices?.let { devices ->
                HestiaAlarmDevicesScreen(
                    devices,
                    remember(viewModel.alarm) { HestiaAlarmDevicesActions.of(viewModel.alarm.devices) },
                )
                return
            }
            HestiaAlarmScreen(screen, remember(viewModel.alarm) { HestiaAlarmActions.of(viewModel.alarm) }, alarmList)
            return
        }
        if (pairing?.canReadNativeBudget == true && viewModel.budget.hasCurrentScope()) {
            budgetCategory?.let { screen ->
                HestiaBudgetTransactionsScreen(
                    state = screen,
                    onLoadMore = viewModel.budget.categoryTransactions::loadMore,
                    onRetry = viewModel.budget.categoryTransactions::retry,
                    onRefresh = viewModel.budget.categoryTransactions::refresh,
                    onClose = viewModel.budget.categoryTransactions::close,
                )
                return
            }
            budget?.let { screen ->
                HestiaBudgetScreen(
                    state = screen,
                    onPreviousMonth = viewModel.budget::previousMonth,
                    onNextMonth = viewModel.budget::nextMonth,
                    onSelectCurrency = viewModel.budget::selectCurrency,
                    onRefresh = viewModel.budget::refresh,
                    onClose = viewModel.budget::close,
                    onCategory = viewModel.budget::openCategory,
                    list = budgetList ?: rememberLazyListState(),
                    transactions = {
                        budgetTransactions?.let { page ->
                            HestiaBudgetTransactionsCard(
                                state = page,
                                onLoadMore = viewModel.budget.transactions::loadMore,
                                onRetry = viewModel.budget.transactions::retry,
                            )
                        }
                    },
                )
                return
            }
        }
        if (pairing?.canReviewReceipts == true && viewModel.receiptInbox.hasCurrentScope()) {
            inbox?.let { page ->
                HestiaReceiptInboxScreen(
                    state = page,
                    onSelect = viewModel.receiptInbox::select,
                    onRefresh = viewModel::openReceiptInbox,
                    onRetryDetail = viewModel.receiptInbox::select,
                    onBackToInbox = viewModel.receiptInbox::backToInbox,
                    onClose = viewModel.receiptInbox::close,
                    review = HestiaReceiptInboxReviewActions(
                        onSelectCandidate = viewModel.receiptInbox::selectCandidate,
                        onSave = viewModel.receiptInbox::save,
                        onReload = viewModel.receiptInbox::reload,
                        picker = HestiaReceiptPickerActions.of(viewModel.receiptInbox),
                        groups = HestiaReceiptGroupsActions.of(viewModel.receiptInbox.groups),
                        evidence = HestiaReceiptEvidenceActions.of(viewModel.receiptInbox),
                    ),
                )
                return
            }
        }
        calendar.agenda?.let { agenda ->
            HestiaCalendarScreen(
                state = agenda,
                onGroupChanged = viewModel.calendar::selectGroup,
                onRefresh = viewModel.calendar::refresh,
                onClose = viewModel.calendar::close,
            )
            return
        }
    }
    val devicePairing = viewModel.devicePairing
    val presenceNeedsUnpair = viewModel.alarmPresence?.ui?.collectAsState()?.value?.repair == AlarmRepair.PairAgain
    if (pairingScreen && home != null && devicePairing != null && pairing != null) {
        HestiaDevicePairingScreen(
            state = if (presenceNeedsUnpair && pairing.ui?.canPairAgain == true) {
                pairing.copy(ui = pairing.ui.copy(canPairAgain = false))
            } else {
                pairing
            },
            onPair = devicePairing::pair,
            onUnpair = devicePairing::unpair,
            onSignInAgain = {
                viewModel.closeDevicePairingScreen()
                showSettings = false
                viewModel.signOut()
            },
            onResetAttempt = devicePairing::resetUncertainPairingAfterConfirmation,
            onClose = viewModel::closeDevicePairingScreen,
        )
        return
    }
    var scanningQr by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.canScanQrLogin) { if (!state.canScanQrLogin) scanningQr = false }
    if (scanningQr && state.canScanQrLogin) {
        qrScanner(
            { payload ->
                // Ignore a result that arrives after Cancel or after the scanner was left.
                if (scanningQr) {
                    scanningQr = false
                    viewModel.receiveQrScan(payload)
                }
            },
            { scanningQr = false },
        )
        return
    }
    state.qrLogin.pendingOrigin?.let { origin ->
        QrLoginConfirmation(origin, onConfirm = viewModel::confirmQrLogin, onCancel = viewModel::cancelQrLogin)
    }
    if (showSettings && home != null) {
        DisplaySettingsScreen(
            page = home,
            onDone = { showSettings = false },
            onChangeServer = {
                showSettings = false
                viewModel.changeServer()
            },
            onSignOut = {
                showSettings = false
                viewModel.signOut()
            },
            devicePairing = viewModel.devicePairing,
            onOpenPairing = viewModel::openDevicePairingScreen,
            alarm = viewModel.alarmPresence,
            alarmPush = viewModel.alarmPush,
        )
        return
    }
    val homeBarScroll = if (home != null) TopAppBarDefaults.exitUntilCollapsedScrollBehavior() else null
    val pull = rememberPullToRefreshState()
    // As on iOS, only a pull shows the indicator. It stays as long as that refresh runs, however it ends.
    var pulled by remember { mutableStateOf(false) }
    val refreshing = pulled && state.isBusy
    LaunchedEffect(pulled, state.isBusy) { if (!state.isBusy) pulled = false }
    Scaffold(
        // The pull is the outer one, so a collapsed title opens before the indicator appears.
        modifier = if (homeBarScroll != null) {
            Modifier
                .pullToRefresh(isRefreshing = refreshing, state = pull) {
                    viewModel.refreshHome()
                    pulled = viewModel.ui.value.isBusy
                }
                .nestedScroll(homeBarScroll.nestedScrollConnection)
        } else {
            Modifier
        },
        topBar = {
            if (home != null) {
                HestiaHomeTopBar(
                    items = homeToolbarItems(
                        canReviewReceipts = pairing?.canReviewReceipts == true,
                        canReadBudget = pairing?.canReadNativeBudget == true,
                        canAddReceipt = pairing?.canSubmitReceipt == true && onAddReceipt != null,
                        canPairDevice = pairing?.denial != null ||
                            pairing?.ui?.let { it.status != HestiaDevicePairingStatus.Paired } == true,
                        calendarAvailable = calendar.isAvailable,
                        onReviewReceipts = viewModel::openReceiptInbox,
                        onBudget = viewModel::openBudget,
                        onAddReceipt = { onAddReceipt?.invoke() },
                        onCalendar = viewModel.calendar::open,
                        onPairDevice = viewModel::openDevicePairingScreen,
                        canViewAlarm = pairing?.canViewAlarm == true,
                        onAlarm = viewModel::openAlarm,
                        onSettings = {
                            viewModel.openDevicePairing()
                            showSettings = true
                        },
                    ),
                    scrollBehavior = homeBarScroll,
                )
            }
        },
    ) { insets ->
        val scroll = key(home == null) { rememberScrollState() }
        Box(
            modifier = Modifier.fillMaxSize().padding(insets).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    // Below a short Home too, a finger can pull.
                    .then(if (home != null) Modifier.fillMaxHeight() else Modifier)
                    .verticalScroll(scroll)
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (home == null) {
                    HestiaTextButton(onClick = onReceipts) { Text(stringResource(R.string.hestia_submission_scan)) }
                    Text(stringResource(R.string.hestia_title), style = MaterialTheme.typography.headlineLarge)
                }
                val message = state.message
                // As on iOS, Home shows its notice first so a failed refresh is visible above the kept content.
                if (home != null && message != null) HestiaNotice(message)
                // Above the fields: below them a short screen or large text would hide why sign-in is needed again.
                if (home == null && message != null) key(message) {
                    val requester = remember { BringIntoViewRequester() }
                    var positioned by remember { mutableStateOf(false) }
                    HestiaError(
                        message,
                        Modifier.bringIntoViewRequester(requester).onGloballyPositioned { positioned = true },
                    )
                    LaunchedEffect(positioned) {
                        if (positioned) requester.bringIntoView()
                    }
                }
                if (state.sessionWillNotPersist) HestiaError(R.string.hestia_session_storage_error)
                when (val page = state.page) {
                    HestiaConnectionPage.Address -> {
                        OutlinedTextField(
                            colors = hestiaTextFieldColors(),
                            value = state.address,
                            onValueChange = viewModel::editAddress,
                            enabled = !state.isRestoring,
                            label = { Text(stringResource(R.string.hestia_server_address)) },
                            placeholder = { Text(stringResource(R.string.hestia_server_example)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = viewModel::connect,
                            enabled = !state.isBusy && !state.canRetryCleanup &&
                                (state.canRetryRestore || state.address.isNotBlank()),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val label = if (state.canRetryRestore) R.string.hestia_restore_retry else R.string.hestia_connect
                            Text(stringResource(label))
                        }
                        QrLoginSection(state) { scanningQr = true }
                        LocalNetworkAccess(enabled = !state.isBusy)
                    }

                    is HestiaConnectionPage.SignIn -> {
                        LaunchedEffect(page.origin) { viewModel.refreshQrLoginAvailability() }
                        SignInForm(page.origin, state.isBusy || state.canRetryCleanup, viewModel::signIn)
                        QrLoginSection(state) { scanningQr = true }
                        HestiaTextButton(onClick = viewModel::changeServer) {
                            Text(stringResource(R.string.hestia_change_server))
                        }
                    }

                    is HestiaConnectionPage.SigningOut -> {
                        Button(onClick = viewModel::retrySignOut, enabled = !state.isBusy) {
                            Text(stringResource(when (page.destination) {
                                HestiaSignOutDestination.SignIn -> R.string.hestia_sign_out
                                HestiaSignOutDestination.Address -> R.string.hestia_change_server
                            }))
                        }
                    }

                    is HestiaConnectionPage.Home -> {
                        val signedInUser = (page.identity as? HestiaIdentity.User)?.name
                        if (pairing?.budgetNeedsPairing == true) {
                            Text(
                                stringResource(
                                    if (pairing.budgetNeedsUnpair) R.string.hestia_budget_pair_again
                                    else R.string.hestia_budget_pair_device
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        val summary = page.summary
                        if (summary == null) {
                            signedInUser?.let { name ->
                                Text(
                                    stringResource(R.string.hestia_signed_in_as, name),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            Text(
                                stringResource(R.string.hestia_no_room_access),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            HomeRefreshButton(enabled = !state.isBusy, onClick = viewModel::refreshHome)
                        } else {
                            val context = LocalContext.current
                            val temperatureScale = remember(context) { DisplaySettings(context).temperature }
                            val controlEnabled = page.identity.allowsSwitchControl &&
                                !state.switchControlDenied && !state.isBusy
                            val changed by viewModel.changedDevices.nodes.collectAsState()
                            key(page.origin) {
                                summary.climate?.let { HestiaClimateHeader(it, temperatureScale) }
                                HomeOverviewCard(summary, signedInUser) {
                                    HomeRefreshButton(enabled = !state.isBusy, onClick = viewModel::refreshHome)
                                }
                                summary.airConditioning?.let { airConditioning ->
                                    HestiaAirConditioningCard(airConditioning, temperatureScale, controlEnabled) {
                                        viewModel.sendAirConditioning(page.origin, it)
                                    }
                                }
                                HestiaHomeScenes(
                                    summary = summary,
                                    enabled = controlEnabled,
                                    onScene = viewModel::runScene,
                                    onSetAllBlindsPosition = viewModel::setAllBlindsPosition,
                                )
                                HomeRooms(
                                    rooms = summary.rooms,
                                    changed = changed,
                                    temperatureScale = temperatureScale,
                                    controlEnabled = controlEnabled,
                                    onSwitch = viewModel::setSwitch,
                                    onBlindPosition = viewModel::setBlindPosition,
                                    onThermostatPower = viewModel::setThermostatPower,
                                    onThermostatTemperature = viewModel::setThermostatTemperature,
                                )
                            }
                        }
                    }
                }
                if (state.canRetryCleanup) {
                    Button(onClick = viewModel::retryCleanup, enabled = !state.isBusy) {
                        Text(stringResource(R.string.hestia_restore_retry))
                    }
                }
                if (state.isBusy && state.page !is HestiaConnectionPage.Home) {
                    Row(
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.hestia_connecting))
                    }
                }
            }
            if (home != null) PullToRefreshDefaults.Indicator(state = pull, isRefreshing = refreshing)
        }
    }
}

@Composable
private fun SignInForm(origin: HestiaOrigin, busy: Boolean, onSignIn: (String, String) -> Unit) {
    var user by remember(origin) { mutableStateOf("") }
    val password = remember(origin) { TextFieldState() }
    Text(origin.address, style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(
        colors = hestiaTextFieldColors(),
        value = user,
        onValueChange = { user = it },
        label = { Text(stringResource(R.string.hestia_username)) },
        enabled = !busy,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    HestiaSecretTextField(
        state = password,
        label = { Text(stringResource(R.string.hestia_password)) },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    )
    Button(
        onClick = {
            onSignIn(user, password.text.toString())
            password.clearText()
            password.undoState.clearHistory()
        },
        enabled = !busy && user.isNotBlank() && password.text.isNotEmpty(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.hestia_sign_in))
    }
}

@Composable
private fun QrLoginSection(state: HestiaConnectionUi, onScan: () -> Unit) {
    if (!state.canScanQrLogin) return
    OutlinedButton(onClick = onScan, enabled = !state.isBusy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.hestia_qr_scan))
    }
    state.qrLogin.message?.let { message ->
        Text(
            text = when (message) {
                is HestiaQrLoginMessage.Text -> stringResource(message.resource)
                is HestiaQrLoginMessage.RetryIn -> {
                    val locale = LocalConfiguration.current.locales[0]
                    val delay = remember(locale, message.seconds) {
                        MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
                            .format(Measure(message.seconds, MeasureUnit.SECOND))
                    }
                    stringResource(R.string.hestia_qr_rate_limited_in, delay)
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun QrLoginConfirmation(origin: HestiaOrigin, onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.hestia_qr_confirm_title)) },
        // Isolate this left-to-right origin inside the translated prompt.
        text = { Text(stringResource(R.string.hestia_qr_confirm_message, "\u2066${origin.address}\u2069")) },
        confirmButton = { HestiaTextButton(onClick = onConfirm) { Text(stringResource(R.string.hestia_sign_in)) } },
        dismissButton = { HestiaTextButton(onClick = onCancel) { Text(stringResource(R.string.hestia_pairing_cancel)) } },
    )
}

/** Discovery counters, Hestia's mode and Refresh, as the Home overview card on iOS. */
@Composable
private fun HomeOverviewCard(summary: HestiaHomeSummary, signedInUser: String?, refresh: @Composable () -> Unit) {
    HestiaCard {
        Text(
            stringResource(R.string.hestia_summary),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        signedInUser?.let { name ->
            Text(
                stringResource(R.string.hestia_signed_in_as, name),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Text(stringResource(R.string.hestia_device_total, summary.total))
        Text(stringResource(R.string.hestia_confirmed, summary.confirmed))
        Text(stringResource(R.string.hestia_unknown, summary.unknown))
        summary.mode?.let { Text(stringResource(R.string.hestia_mode, it)) }
        refresh()
    }
}

@Composable
private fun HomeRefreshButton(enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled) { Text(stringResource(R.string.hestia_refresh_home)) }
}

@Composable
private fun HomeRooms(
    rooms: List<HestiaRoom>,
    changed: Set<String>,
    temperatureScale: TemperatureScale,
    controlEnabled: Boolean,
    onSwitch: (String, Int?, Boolean) -> Unit,
    onBlindPosition: (String, Int) -> Unit,
    onThermostatPower: (String, Boolean) -> Unit,
    onThermostatTemperature: (String, Int) -> Unit,
) {
    if (rooms.isEmpty()) return
    val unassigned = stringResource(R.string.hestia_no_room)
    val locale = LocalConfiguration.current.locales[0]
    val sorted = remember(rooms, unassigned, locale) {
        val collator = Collator.getInstance(locale)
        rooms.sortedWith { left, right ->
            collator.compare(left.name ?: unassigned, right.name ?: unassigned)
        }
    }
    sorted.forEach { room ->
        HestiaCard {
            Text(
                room.name ?: unassigned,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            room.devices.forEach { device ->
                key(device.node) {
                    HestiaDeviceRow(changed = device.node in changed) {
                        HomeDevice(
                            device, temperatureScale, controlEnabled,
                            onSwitch, onBlindPosition, onThermostatPower, onThermostatTemperature,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeDevice(
    device: HestiaDevice,
    temperatureScale: TemperatureScale,
    controlEnabled: Boolean,
    onSwitch: (String, Int?, Boolean) -> Unit,
    onBlindPosition: (String, Int) -> Unit,
    onThermostatPower: (String, Boolean) -> Unit,
    onThermostatTemperature: (String, Int) -> Unit,
) {
    val label = device.name ?: stringResource(R.string.hestia_node, device.node)
    val channels = device.channels
    val blindLevel = device.blindLevel
    val aggregateState = device.aggregateSwitchState
    val thermostat = device.thermostat
    val sensor = device.sensor
    val kindLabel = deviceKindLabel(device.kind)
    if (thermostat != null) {
        HestiaThermostatRow(
            label = label,
            thermostat = thermostat,
            scale = temperatureScale,
            enabled = controlEnabled && device.controlNode != null,
            onSetPower = { onThermostatPower(device.node, it) },
            onSetTemperature = { onThermostatTemperature(device.node, it) },
        )
    } else if (device.controlNode != null && blindLevel != null) {
        HestiaBlindRow(label, blindLevel, enabled = controlEnabled, subtitle = kindLabel) {
            onBlindPosition(device.node, it)
        }
    } else if (device.switchNode != null && aggregateState != null) {
        DeviceSwitch(label, checked = aggregateState, enabled = controlEnabled, subtitle = kindLabel) {
            onSwitch(device.node, null, it)
        }
    } else if (sensor != null) {
        HestiaSensorRow(label, sensor, temperatureScale)
    } else {
        Column {
            Text(label)
            kindLabel?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (device.switchNode != null) {
            channels.orEmpty().forEach { channel ->
                val name = channel.name ?: stringResource(R.string.hestia_control_channel, channel.number)
                DeviceSwitch(name, checked = channel.on, enabled = controlEnabled) {
                    onSwitch(device.node, channel.number, it)
                }
            }
        }
    }
}

@Composable
private fun deviceKindLabel(kind: HestiaDeviceKind?): String? = when (kind) {
    HestiaDeviceKind.Light -> stringResource(R.string.hestia_device_light)
    HestiaDeviceKind.Socket -> stringResource(R.string.hestia_device_socket)
    HestiaDeviceKind.Blinds -> stringResource(R.string.hestia_device_blinds)
    HestiaDeviceKind.Thermostat -> stringResource(R.string.hestia_thermostat_title)
    null -> null
}

@Composable
internal fun DeviceSwitch(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    subtitle: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange,
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label)
            subtitle?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun LocalNetworkAccess(enabled: Boolean) {
    val context = LocalContext.current
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    var hasAccess by remember(context) {
        mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }
    var denied by remember { mutableStateOf(false) }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasAccess = granted
        denied = !granted
    }
    if (!hasAccess) {
        HestiaTextButton(onClick = { requestPermission.launch(permission) }, enabled = enabled) {
            Text(stringResource(R.string.hestia_local_network))
        }
    }
    if (denied) HestiaError(R.string.hestia_local_network_denied)
}

@Composable
private fun HestiaError(message: Int, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(message),
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
