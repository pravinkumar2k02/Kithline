package app.kithline.feature.contacts

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.kithline.common.AccountIds
import app.kithline.database.ChatRepository
import app.kithline.designsystem.ActionRow
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.Banner
import app.kithline.designsystem.Screen
import app.kithline.designsystem.SectionTitle
import app.kithline.designsystem.VerifiedMark
import app.kithline.designsystem.errorMessage
import app.kithline.designsystem.rememberQrScanner
import app.kithline.engine.KithlineEngine
import app.kithline.engine.NumberSearch
import app.kithline.model.Contact
import app.kithline.model.ContactCode
import app.kithline.model.ContactTrust
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kithline.designsystem.R as DesignR

private val LINK = Regex("kithline://add\\?\\S+")

data class NewChatState(
    /** Null until read. An account without a server finds people only by their code. */
    val serverless: Boolean? = null,
    val busy: Boolean = false,
    val search: NumberSearch? = null,
    val message: Int? = null,
    val open: String? = null,
    val codeWarningFor: String? = null,
)

@HiltViewModel
class NewChatViewModel @Inject constructor(
    private val engine: KithlineEngine,
    repository: ChatRepository,
) : ViewModel() {
    private val mutable = MutableStateFlow(NewChatState())
    val state: StateFlow<NewChatState> = mutable.asStateFlow()
    val contacts = repository.contacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            val serverless = withContext(Dispatchers.IO) { engine.serverless }
            mutable.update { it.copy(serverless = serverless) }
        }
    }

    fun inviteLink(onReady: (String) -> Unit) {
        viewModelScope.launch { onReady(withContext(Dispatchers.IO) { engine.contacts.myCode().toUri() }) }
    }

    fun searchNumber(input: String, region: String) = work {
        val result = engine.contacts.findByNumber(input, region.takeIf { it.isNotEmpty() && !input.trim().startsWith("+") })
        mutable.update { it.copy(search = result, message = if (result == null) R.string.con_invalid_number else null) }
    }

    fun addByNumber(accountId: String) = work {
        val e164 = mutable.value.search?.e164
        val added = engine.contacts.add(accountId, phoneE164 = e164)
        mutable.update { it.copy(open = added.conversation.id) }
    }

    fun addById(input: String) {
        // A whole invitation message may be pasted; the link is picked out of it.
        val link = LINK.find(input)?.value
        val code = link?.let(ContactCode::parse) ?: AccountIds.parse(input)?.let { ContactCode(it, null) }
        if (code == null) {
            val wrong = if (mutable.value.serverless == true) R.string.con_needs_link else R.string.con_invalid_id
            mutable.update { it.copy(message = wrong) }
        } else {
            addCode(code, scannedInPerson = false)
        }
    }

    fun scanned(text: String) {
        val code = ContactCode.parse(text)
        if (code == null) mutable.update { it.copy(message = R.string.con_invalid_code) } else addCode(code, scannedInPerson = true)
    }

    fun addCode(code: ContactCode, scannedInPerson: Boolean) = work {
        if (code.accountId == engine.account?.accountId) {
            mutable.update { it.copy(message = R.string.con_own_account) }
            return@work
        }
        // Without a server an id alone does not say where the account can be reached.
        if (engine.serverless && code.relayKey == null) {
            mutable.update { it.copy(message = R.string.con_needs_link) }
            return@work
        }
        val added = engine.contacts.addFromCode(code, scannedInPerson)
        if (added.codeMatched == false) {
            mutable.update { it.copy(codeWarningFor = added.conversation.id) }
        } else {
            mutable.update { it.copy(open = added.conversation.id) }
        }
    }

    fun openContact(accountId: String) = work {
        engine.chats.transaction {
            if (engine.chats.conversation(accountId) == null) {
                engine.chats.saveConversation(
                    app.kithline.model.Conversation(accountId, app.kithline.model.ConversationKind.DIRECT, lastActivityAt = System.currentTimeMillis()),
                )
            }
        }
        mutable.update { it.copy(open = accountId) }
    }

    fun consumed() = mutable.update { it.copy(open = null, codeWarningFor = null) }

    private fun work(block: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                mutable.update { it.copy(busy = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(busy = false, message = errorMessage(e)) }
            }
        }
    }
}

fun shareText(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, null))
}

@Composable
fun NewChatScreen(
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
    onMyCode: () -> Unit,
    onNewGroup: () -> Unit,
    incomingCode: String? = null,
    viewModel: NewChatViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val region = LocalConfiguration.current.locales[0].country
    var number by rememberSaveable { mutableStateOf("") }
    var id by rememberSaveable { mutableStateOf("") }
    var pendingLink by rememberSaveable { mutableStateOf(incomingCode) }
    val scan = rememberQrScanner(viewModel::scanned)
    val inviteTemplate = stringResource(R.string.con_invite_text, "%LINK%")

    LaunchedEffect(state.open) {
        state.open?.let {
            viewModel.consumed()
            onOpenChat(it)
        }
    }

    // A link opened from elsewhere is only a suggestion: the user confirms before anything is added.
    pendingLink?.let { link ->
        val code = ContactCode.parse(link)
        if (code != null) {
            AlertDialog(
                onDismissRequest = { pendingLink = null },
                title = { Text(stringResource(R.string.con_code_title)) },
                text = { Text(stringResource(R.string.con_code_confirm, AccountIds.display(code.accountId))) },
                confirmButton = {
                    TextButton(onClick = {
                        pendingLink = null
                        viewModel.addCode(code, scannedInPerson = false)
                    }) { Text(stringResource(R.string.con_add)) }
                },
                dismissButton = { TextButton(onClick = { pendingLink = null }) { Text(stringResource(DesignR.string.ds_cancel)) } },
            )
        }
    }
    state.codeWarningFor?.let { conversationId ->
        AlertDialog(
            onDismissRequest = viewModel::consumed,
            text = { Text(stringResource(R.string.con_code_mismatch)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.consumed()
                    onOpenChat(conversationId)
                }) { Text(stringResource(DesignR.string.ds_ok)) }
            },
        )
    }

    Screen(stringResource(R.string.con_new_chat), onBack = onBack) { modifier ->
        LazyColumn(modifier) {
            item {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.message?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
                ActionRow(stringResource(R.string.con_scan), leading = { Icon(Icons.Filled.QrCodeScanner, null) }, onClick = scan)
                ActionRow(stringResource(R.string.con_my_code), leading = { Icon(Icons.Filled.QrCode2, null) }, onClick = onMyCode)
                if (contacts.any { !it.blocked }) {
                    ActionRow(stringResource(R.string.con_new_group), leading = { Icon(Icons.Filled.GroupAdd, null) }, onClick = onNewGroup)
                }
                if (state.serverless == false) {
                    SectionTitle(stringResource(R.string.con_by_number))
                    SearchField(number, { number = it.take(32) }, stringResource(R.string.con_number_field), stringResource(R.string.con_search), KeyboardType.Phone) {
                        viewModel.searchNumber(number, region)
                    }
                }
            }
            state.search?.let { search ->
                item {
                    search.previousOwner?.let { owner ->
                        Banner(
                            stringResource(R.string.con_recycled_title) + "\n" + stringResource(R.string.con_recycled_body, owner.name),
                            MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    if (search.matches.isEmpty()) {
                        Text(stringResource(R.string.con_none_found, search.e164), Modifier.padding(16.dp))
                        OutlinedButton(
                            onClick = { viewModel.inviteLink { shareText(context, inviteTemplate.replace("%LINK%", it)) } },
                            modifier = Modifier.padding(horizontal = 16.dp),
                        ) { Text(stringResource(R.string.con_invite)) }
                    }
                }
                items(search.matches, key = { it.accountId }) { match ->
                    ActionRow(
                        title = AccountIds.display(match.accountId),
                        summary = stringResource(
                            if (match.numberVerified) DesignR.string.ds_number_verified else DesignR.string.ds_number_unverified,
                        ),
                        leading = { Avatar("#", match.accountId) },
                        trailing = { Button(onClick = { viewModel.addByNumber(match.accountId) }) { Text(stringResource(R.string.con_message)) } },
                        onClick = { viewModel.addByNumber(match.accountId) },
                    )
                }
            }
            item {
                val byLink = state.serverless == true
                SectionTitle(stringResource(if (byLink) R.string.con_by_link else R.string.con_by_id))
                SearchField(
                    id, { id = it.take(500) }, stringResource(if (byLink) R.string.con_link_field else R.string.con_id_field),
                    stringResource(R.string.con_add), KeyboardType.Uri,
                ) { viewModel.addById(id) }
                if (contacts.isNotEmpty()) SectionTitle(stringResource(R.string.con_saved))
            }
            items(contacts.filterNot { it.blocked }, key = { "saved-" + it.accountId }) { contact ->
                ContactRow(contact) { viewModel.openContact(contact.accountId) }
            }
        }
    }
}

@Composable
private fun SearchField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    action: String,
    keyboard: KeyboardType,
    onSubmit: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value, onChange, label = { Text(label, maxLines = 1) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard), modifier = Modifier.weight(1f),
        )
        Button(onClick = onSubmit, enabled = value.isNotBlank()) { Text(action) }
    }
}

@Composable
fun ContactRow(contact: Contact, onClick: () -> Unit) {
    ActionRow(
        title = contact.name,
        summary = contact.shortId,
        leading = { Avatar(contact.name, contact.accountId) },
        trailing = { if (contact.trust == ContactTrust.VERIFIED) VerifiedMark() },
        onClick = onClick,
    )
}
