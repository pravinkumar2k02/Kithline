package app.kithline.feature.contacts

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.kithline.common.AccountIds
import app.kithline.common.fromBase64Url
import app.kithline.common.toBase64Url
import app.kithline.database.ChatRepository
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.ConfirmDialog
import app.kithline.designsystem.QrImage
import app.kithline.designsystem.Screen
import app.kithline.designsystem.ScrollColumn
import app.kithline.designsystem.SwitchRow
import app.kithline.designsystem.errorMessage
import app.kithline.designsystem.rememberKeyboardDismisser
import app.kithline.designsystem.rememberQrScanner
import app.kithline.engine.DeviceSafetyNumber
import app.kithline.engine.KithlineEngine
import app.kithline.model.Contact
import app.kithline.model.ContactTrust
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kithline.designsystem.R as DesignR

private const val SAFETY_PREFIX = "kithline-sn:"

@HiltViewModel
class ContactViewModel @Inject constructor(
    private val engine: KithlineEngine,
    repository: ChatRepository,
    saved: SavedStateHandle,
) : ViewModel() {
    val accountId: String = checkNotNull(saved["id"])
    val contact = repository.contact(accountId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    /** Reports go to a server operator; without a server there is nobody to receive one. */
    val canReport = MutableStateFlow(false)
    private val mutableNumbers = MutableStateFlow<List<DeviceSafetyNumber>>(emptyList())
    val numbers = mutableNumbers.asStateFlow()
    val message = MutableStateFlow<Int?>(null)

    init {
        viewModelScope.launch { canReport.value = withContext(Dispatchers.IO) { !engine.serverless } }
        // Keys can change while the screen is open, which also changes the contact row.
        viewModelScope.launch {
            repository.contact(accountId).collectLatest { reload() }
        }
    }

    private suspend fun reload() {
        mutableNumbers.value = withContext(Dispatchers.IO) { engine.contacts.safetyNumbers(accountId) }
    }

    fun rename(name: String) = work { engine.contacts.rename(accountId, name) }

    fun setVerified(verified: Boolean) = work { engine.contacts.setVerified(accountId, verified) }

    fun acceptKey() = work { engine.contacts.acceptKeyChange(accountId) }

    fun refresh() = work(R.string.con_refreshed) { engine.contacts.refresh(accountId) }

    fun block(blocked: Boolean) = work { engine.contacts.setBlocked(accountId, blocked) }

    fun report(reason: String) = work(R.string.con_reported) { engine.contacts.report(accountId, reason, null) }

    fun scanned(text: String) {
        if (!text.startsWith(SAFETY_PREFIX)) {
            message.value = R.string.con_invalid_code
            return
        }
        work(null) {
            val bytes = runCatching { text.removePrefix(SAFETY_PREFIX).fromBase64Url() }.getOrNull()
            val matches = bytes != null && engine.contacts.matchesScanned(accountId, bytes)
            if (matches) engine.contacts.setVerified(accountId, true) else engine.contacts.setVerified(accountId, false)
            message.value = if (matches) R.string.con_scan_ok else R.string.con_scan_bad
        }
    }

    private fun work(success: Int? = null, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                reload()
                if (success != null) message.value = success
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message.value = errorMessage(e)
            }
        }
    }
}

@Composable
fun ContactScreen(onBack: () -> Unit, viewModel: ContactViewModel = hiltViewModel()) {
    val contact by viewModel.contact.collectAsStateWithLifecycle()
    val numbers by viewModel.numbers.collectAsStateWithLifecycle()
    val canReport by viewModel.canReport.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scan = rememberQrScanner(viewModel::scanned)
    var confirmBlock by rememberSaveable { mutableStateOf(false) }
    var reporting by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(message) {
        message?.let {
            viewModel.message.value = null
            snackbar.showSnackbar(context.getString(it))
        }
    }
    if (confirmBlock) {
        ConfirmDialog(
            stringResource(R.string.con_block), stringResource(R.string.con_block_confirm), stringResource(R.string.con_block),
            onDismiss = { confirmBlock = false },
        ) { viewModel.block(true) }
    }
    if (reporting) {
        val reasons = listOf(
            "spam" to R.string.con_report_spam, "abuse" to R.string.con_report_abuse,
            "impersonation" to R.string.con_report_impersonation, "other" to R.string.con_report_other,
        )
        AlertDialog(
            onDismissRequest = { reporting = false },
            title = { Text(stringResource(R.string.con_report_title)) },
            text = {
                Column {
                    reasons.forEach { (code, label) ->
                        TextButton(onClick = {
                            reporting = false
                            viewModel.report(code)
                        }) { Text(stringResource(label)) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { reporting = false }) { Text(stringResource(DesignR.string.ds_cancel)) } },
        )
    }

    Screen(stringResource(R.string.con_details), onBack = onBack, snackbar = snackbar) { modifier ->
        val current = contact ?: Contact(viewModel.accountId)
        ScrollColumn(modifier) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Avatar(current.name, current.accountId, 64.dp)
                Column {
                    Text(current.name, style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(if (current.trust == ContactTrust.VERIFIED) R.string.con_state_verified else R.string.con_state_unverified),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (current.phoneE164 != null) {
                        Text(
                            current.phoneE164 + " · " + stringResource(
                                if (current.numberVerified) DesignR.string.ds_number_verified else DesignR.string.ds_number_unverified,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            if (current.keyChangePending) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.con_key_changed_title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.con_key_changed_body))
                        Button(onClick = viewModel::acceptKey) { Text(stringResource(R.string.con_accept_key)) }
                    }
                }
            }
            var name by rememberSaveable(current.localName) { mutableStateOf(current.localName.orEmpty()) }
            val hideKeyboard = rememberKeyboardDismisser()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    name, { name = it.take(64) }, label = { Text(stringResource(R.string.con_rename)) }, singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    hideKeyboard()
                    viewModel.rename(name)
                }) { Text(stringResource(R.string.con_save)) }
            }
            Text(stringResource(R.string.con_id_label), style = MaterialTheme.typography.labelLarge)
            Text(AccountIds.display(current.accountId), fontFamily = FontFamily.Monospace)

            if (numbers.isEmpty()) {
                Text(stringResource(R.string.con_no_keys))
            } else {
                numbers.forEach { entry ->
                    Text(stringResource(R.string.con_safety_title, entry.deviceId), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.con_safety_body), style = MaterialTheme.typography.bodySmall)
                    // Digits are compared in order, so they stay left to right in every language.
                    Text(
                        entry.safetyNumber.digits.chunked(5).chunked(4).joinToString("\n") { it.joinToString("  ") },
                        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr),
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                    )
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        QrImage(SAFETY_PREFIX + entry.safetyNumber.scannable.toBase64Url())
                    }
                }
                OutlinedButton(onClick = scan, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.con_scan_safety)) }
                SwitchRow(
                    stringResource(R.string.con_verified_switch), checked = current.trust == ContactTrust.VERIFIED,
                    enabled = !current.keyChangePending, onChange = viewModel::setVerified,
                )
            }
            OutlinedButton(onClick = viewModel::refresh, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.con_refresh)) }
            OutlinedButton(
                onClick = { if (current.blocked) viewModel.block(false) else confirmBlock = true },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(if (current.blocked) R.string.con_unblock else R.string.con_block)) }
            if (canReport) {
                OutlinedButton(onClick = { reporting = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.con_report)) }
            }
        }
    }
}

@HiltViewModel
class MyCodeViewModel @Inject constructor(private val engine: KithlineEngine) : ViewModel() {
    class MyCode(val id: String, val link: String, val serverless: Boolean)

    val code = MutableStateFlow<MyCode?>(null)

    init {
        viewModelScope.launch {
            code.value = withContext(Dispatchers.IO) {
                val account = engine.account ?: return@withContext null
                MyCode(AccountIds.display(account.accountId), engine.contacts.myCode().toUri(), engine.serverless)
            }
        }
    }
}

@Composable
fun MyCodeScreen(onBack: () -> Unit, viewModel: MyCodeViewModel = hiltViewModel()) {
    val code by viewModel.code.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Screen(stringResource(R.string.con_my_title), onBack = onBack) { modifier ->
        ScrollColumn(modifier) {
            val mine = code ?: return@ScrollColumn
            val id = mine.id
            val link = mine.link
            Text(stringResource(R.string.con_my_body))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) { QrImage(link) }
            Text(id, fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            val template = stringResource(R.string.con_invite_text, link)
            Button(onClick = { shareText(context, template) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.con_share)) }
            OutlinedButton(
                onClick = {
                    // Without a server the id alone is not enough to add someone.
                    val copied = if (mine.serverless) link else id
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Kithline", copied))
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(if (mine.serverless) R.string.con_copy_link else R.string.con_copy_id)) }
        }
    }
}
