package app.kithline.feature.settings

import android.app.KeyguardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kithline.common.AccountIds
import app.kithline.database.NotificationDetail
import app.kithline.designsystem.ActionRow
import app.kithline.designsystem.CONNECTION_CHANNEL
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.ConfirmDialog
import app.kithline.designsystem.EmptyState
import app.kithline.designsystem.ExpressTurnScreen
import app.kithline.designsystem.RelaySettingsForm
import app.kithline.designsystem.Screen
import app.kithline.designsystem.ScrollColumn
import app.kithline.designsystem.SectionTitle
import app.kithline.designsystem.SwitchRow
import app.kithline.designsystem.fileSize
import app.kithline.designsystem.shortTime
import app.kithline.model.Contact
import app.kithline.model.ContactTrust
import app.kithline.designsystem.R as DesignR

private enum class Confirm { RESET_KEYS, LOGOUT, DELETE }

@Composable
fun SettingsScreen(
    versionName: String,
    onMyCode: () -> Unit,
    onDevices: () -> Unit,
    onSafety: () -> Unit,
    onConnection: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val app by viewModel.app.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var confirm by rememberSaveable { mutableStateOf<Confirm?>(null) }
    var numberDialog by rememberSaveable { mutableStateOf(false) }
    var notificationDialog by rememberSaveable { mutableStateOf(false) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { it?.let(viewModel::export) }
    val lockAvailable = context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    LifecycleResumeEffect(Unit) {
        viewModel.load()
        onPauseOrDispose {}
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            viewModel.consumedMessage()
            snackbar.showSnackbar(context.getString(it))
        }
    }

    Screen(stringResource(R.string.set_title), snackbar = snackbar) { modifier ->
        LazyColumn(modifier) {
            item {
                val account = state.account
                if (account != null) {
                    ActionRow(
                        title = account.displayName,
                        summary = AccountIds.display(account.accountId),
                        leading = { Avatar(account.displayName, account.accountId) },
                        onClick = onMyCode,
                    )
                }
                ActionRow(stringResource(R.string.set_my_code), onClick = onMyCode)

                SectionTitle(stringResource(R.string.set_privacy))
                SwitchRow(stringResource(R.string.set_read_receipts), checked = state.client.readReceipts) {
                    viewModel.updateClient(state.client.copy(readReceipts = it))
                }
                SwitchRow(stringResource(R.string.set_typing), checked = state.client.typingIndicators) {
                    viewModel.updateClient(state.client.copy(typingIndicators = it))
                }
                // Online status and phone numbers are things only a server can offer.
                if (!state.serverless) {
                    val privacy = state.privacy
                    SwitchRow(
                        stringResource(R.string.set_online), stringResource(R.string.set_online_summary),
                        checked = privacy?.showOnline == true, enabled = privacy != null,
                    ) { on -> privacy?.let { viewModel.updatePrivacy(it.copy(showOnline = on)) } }
                    SwitchRow(stringResource(R.string.set_last_seen), checked = privacy?.showLastSeen == true, enabled = privacy != null) { on ->
                        privacy?.let { viewModel.updatePrivacy(it.copy(showLastSeen = on)) }
                    }
                    val phone = state.phone
                    ActionRow(
                        stringResource(R.string.set_number),
                        stringResource(
                            when {
                                phone?.set != true -> R.string.set_number_none
                                phone.verified -> R.string.set_number_verified
                                else -> R.string.set_number_unverified
                            },
                        ),
                    ) { numberDialog = true }
                }

                SectionTitle(stringResource(R.string.set_security))
                SwitchRow(
                    stringResource(R.string.set_screen_security), stringResource(R.string.set_screen_security_summary),
                    checked = app.screenSecurity,
                ) { on -> viewModel.updateApp { it.copy(screenSecurity = on) } }
                SwitchRow(
                    stringResource(R.string.set_app_lock),
                    if (lockAvailable) null else stringResource(R.string.set_app_lock_unavailable),
                    checked = app.appLock, enabled = lockAvailable || app.appLock,
                ) { on -> viewModel.updateApp { it.copy(appLock = on) } }
                ActionRow(stringResource(R.string.set_notifications), stringResource(notificationLabel(app.notificationDetail))) { notificationDialog = true }
                val needsRelay = state.serverless && state.relays?.usesCallRelay != true
                SwitchRow(
                    stringResource(R.string.set_relay),
                    stringResource(if (needsRelay) R.string.set_relay_needs else R.string.set_relay_summary),
                    checked = app.relayCallsOnly, enabled = !needsRelay || app.relayCallsOnly,
                ) { on -> viewModel.updateApp { it.copy(relayCallsOnly = on) } }
                ActionRow(stringResource(R.string.set_safety), stringResource(R.string.set_safety_summary), onClick = onSafety)
                if (!state.serverless) ActionRow(stringResource(R.string.set_devices), onClick = onDevices)
                ActionRow(stringResource(R.string.set_reset_keys)) { confirm = Confirm.RESET_KEYS }

                SectionTitle(stringResource(R.string.set_data))
                SwitchRow(
                    stringResource(R.string.set_stay_connected),
                    stringResource(if (state.serverless) R.string.set_stay_connected_relays else R.string.set_stay_connected_summary),
                    checked = app.stayConnected,
                ) { on -> viewModel.updateApp { it.copy(stayConnected = on) } }
                ActionRow(stringResource(R.string.set_hide_notification), stringResource(R.string.set_hide_notification_summary)) {
                    context.startActivity(
                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, CONNECTION_CHANNEL),
                    )
                }
                ActionRow(stringResource(R.string.set_battery), stringResource(R.string.set_battery_summary)) {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                    )
                }
                SwitchRow(stringResource(R.string.set_wifi_only), checked = app.wifiOnlyTransfers) { on ->
                    viewModel.updateApp { it.copy(wifiOnlyTransfers = on) }
                }
                ActionRow(
                    stringResource(R.string.set_storage),
                    stringResource(R.string.set_storage_value, fileSize(state.attachmentBytes), fileSize(state.recordingBytes)),
                ) { viewModel.load() }
                if (!state.serverless) ActionRow(stringResource(R.string.set_export)) { exporter.launch("kithline-account.json") }

                SectionTitle(stringResource(R.string.set_account))
                val relays = state.relays
                if (state.serverless && relays != null) {
                    ActionRow(
                        stringResource(R.string.set_connection),
                        pluralStringResource(R.plurals.set_connection_relays, relays.relays.size, relays.relays.size) + " · " +
                            stringResource(
                                when {
                                    relays.callRelays.isEmpty() -> R.string.set_connection_no_turn
                                    relays.turnEnabled -> R.string.set_connection_turn
                                    else -> R.string.set_connection_turn_off
                                },
                            ),
                        onClick = onConnection,
                    )
                } else {
                    state.account?.let { account ->
                        ActionRow(
                            stringResource(R.string.set_server),
                            account.serverUrl + (account.serverCertificateSha256?.let { "\nSHA-256 " + it.chunked(16).joinToString(" ") } ?: ""),
                        ) {}
                    }
                    // With no server, signing out and deleting the account are the same thing.
                    ActionRow(stringResource(R.string.set_logout)) { confirm = Confirm.LOGOUT }
                }
                ActionRow(stringResource(R.string.set_delete_account)) { confirm = Confirm.DELETE }

                SectionTitle(stringResource(R.string.set_about))
                Text(stringResource(R.string.set_about_body, versionName), Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    when (confirm) {
        Confirm.RESET_KEYS -> ConfirmDialog(
            stringResource(R.string.set_reset_keys), stringResource(R.string.set_reset_keys_confirm), stringResource(R.string.set_reset_keys),
            onDismiss = { confirm = null }, onConfirm = viewModel::resetKeys,
        )
        Confirm.LOGOUT -> ConfirmDialog(
            stringResource(R.string.set_logout), stringResource(R.string.set_logout_confirm), stringResource(R.string.set_logout),
            onDismiss = { confirm = null }, onConfirm = viewModel::logout,
        )
        Confirm.DELETE -> ConfirmDialog(
            stringResource(R.string.set_delete_account),
            stringResource(if (state.serverless) R.string.set_delete_relays_confirm else R.string.set_delete_account_confirm),
            stringResource(R.string.set_delete_account), onDismiss = { confirm = null }, onConfirm = viewModel::deleteAccount,
        )
        null -> Unit
    }
    if (state.offerOfflineErase) {
        ConfirmDialog(
            stringResource(if (state.serverless) R.string.set_delete_account else R.string.set_logout),
            stringResource(if (state.serverless) R.string.set_delete_offline else R.string.set_logout_offline),
            stringResource(R.string.set_erase), onDismiss = viewModel::dismissOfflineErase, onConfirm = viewModel::eraseOffline,
        )
    }
    if (numberDialog) {
        val region = LocalConfiguration.current.locales[0].country
        var number by rememberSaveable { mutableStateOf("") }
        var discoverable by rememberSaveable { mutableStateOf(state.phone?.discoverable ?: true) }
        AlertDialog(
            onDismissRequest = { numberDialog = false },
            title = { Text(stringResource(R.string.set_number)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        number, { number = it.take(32) }, label = { Text(stringResource(R.string.set_number_field)) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    )
                    SwitchRow(stringResource(R.string.set_number_discoverable), checked = discoverable) { discoverable = it }
                    if (state.phone?.set == true) {
                        TextButton(onClick = {
                            numberDialog = false
                            viewModel.removeNumber()
                        }) { Text(stringResource(R.string.set_number_remove)) }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    numberDialog = false
                    viewModel.saveNumber(number, region, discoverable)
                }, enabled = number.isNotBlank()) { Text(stringResource(R.string.set_number_save)) }
            },
            dismissButton = { TextButton(onClick = { numberDialog = false }) { Text(stringResource(DesignR.string.ds_cancel)) } },
        )
    }
    if (notificationDialog) {
        AlertDialog(
            onDismissRequest = { notificationDialog = false },
            title = { Text(stringResource(R.string.set_notifications)) },
            text = {
                Column {
                    NotificationDetail.entries.forEach { detail ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = app.notificationDetail == detail, onClick = {
                                viewModel.updateApp { it.copy(notificationDetail = detail) }
                                notificationDialog = false
                            })
                            Text(stringResource(notificationLabel(detail)))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { notificationDialog = false }) { Text(stringResource(DesignR.string.ds_cancel)) } },
        )
    }
}

private fun notificationLabel(detail: NotificationDetail) = when (detail) {
    NotificationDetail.FULL -> R.string.set_notifications_full
    NotificationDetail.SENDER_ONLY -> R.string.set_notifications_sender
    NotificationDetail.HIDDEN -> R.string.set_notifications_hidden
}

@Composable
fun ConnectionScreen(onBack: () -> Unit, viewModel: SettingsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var signingUp by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { viewModel.load() }
    LaunchedEffect(state.message) {
        state.message?.let {
            viewModel.consumedMessage()
            snackbar.showSnackbar(context.getString(it))
        }
    }
    if (signingUp) {
        ExpressTurnScreen(onBack = { signingUp = false }) { username, password, servers ->
            signingUp = false
            viewModel.useExpressTurn(username, password, servers)
        }
        return
    }
    Screen(stringResource(R.string.set_connection), onBack = onBack, snackbar = snackbar) { modifier ->
        ScrollColumn(modifier) {
            state.relays?.let { RelaySettingsForm(it, viewModel::relayProblem, viewModel::saveRelays) { signingUp = true } }
        }
    }
}

@Composable
fun DevicesScreen(onBack: () -> Unit, viewModel: SettingsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var revoking by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) { viewModel.load() }
    revoking?.let { id ->
        ConfirmDialog(
            stringResource(R.string.set_device_revoke), stringResource(R.string.set_device_revoke_confirm),
            stringResource(R.string.set_device_revoke), onDismiss = { revoking = null },
        ) { viewModel.revoke(id) }
    }
    Screen(stringResource(R.string.set_devices), onBack = onBack) { modifier ->
        LazyColumn(modifier) {
            items(state.devices.orEmpty(), key = { it.deviceId }) { device ->
                ActionRow(
                    title = device.name + " (" + device.platform + ")",
                    summary = if (device.current) stringResource(R.string.set_this_device) else stringResource(R.string.set_device_seen, shortTime(device.lastSeenAt)),
                    trailing = {
                        if (!device.current) TextButton(onClick = { revoking = device.deviceId }) { Text(stringResource(R.string.set_device_revoke)) }
                    },
                ) {}
            }
            item { Text(stringResource(R.string.set_devices_note), Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
fun SafetyScreen(onBack: () -> Unit, onContact: (String) -> Unit, viewModel: SettingsViewModel = hiltViewModel()) {
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val changed = contacts.filter { it.keyChangePending }
    val unverified = contacts.filter { !it.keyChangePending && !it.blocked && it.trust == ContactTrust.UNVERIFIED }
    val blocked = contacts.filter { it.blocked }
    Screen(stringResource(R.string.set_safety), onBack = onBack) { modifier ->
        LazyColumn(modifier) {
            item { Text(stringResource(R.string.set_safety_tips), Modifier.fillMaxWidth().padding(16.dp)) }
            fun section(title: Int, list: List<Contact>) {
                if (list.isEmpty()) return
                item { SectionTitle(stringResource(title)) }
                items(list, key = { "$title-${it.accountId}" }) { contact ->
                    ActionRow(contact.name, contact.shortId, leading = { Avatar(contact.name, contact.accountId) }) { onContact(contact.accountId) }
                }
            }
            section(R.string.set_safety_changed, changed)
            section(R.string.set_safety_unverified, unverified)
            section(R.string.set_safety_blocked, blocked)
            if (changed.isEmpty() && unverified.isEmpty() && blocked.isEmpty()) {
                item { EmptyState(stringResource(R.string.set_safety_none)) }
            }
        }
    }
}
