package app.kithline.feature.contacts

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.kithline.database.ChatRepository
import app.kithline.designsystem.ActionRow
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.ConfirmDialog
import app.kithline.designsystem.Screen
import app.kithline.designsystem.SectionTitle
import app.kithline.designsystem.errorMessage
import app.kithline.designsystem.rememberKeyboardDismisser
import app.kithline.engine.KithlineEngine
import app.kithline.engine.MAX_GROUP_MEMBERS
import app.kithline.engine.MAX_GROUP_NAME
import app.kithline.model.Contact
import app.kithline.model.Group
import app.kithline.model.GroupRosterEntry
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kithline.designsystem.R as DesignR

@HiltViewModel
class NewGroupViewModel @Inject constructor(
    private val engine: KithlineEngine,
    repository: ChatRepository,
) : ViewModel() {
    data class State(val busy: Boolean = false, val message: Int? = null, val created: String? = null)

    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable.asStateFlow()
    val contacts = repository.contacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun create(name: String, members: List<String>) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                val conversation = withContext(Dispatchers.IO) { engine.groups.create(name, members) }
                mutable.update { it.copy(busy = false, created = conversation.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(busy = false, message = errorMessage(e)) }
            }
        }
    }

    fun consumed() = mutable.update { it.copy(created = null) }
}

@Composable
private fun Pick(contact: Contact, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(contact.name) },
        supportingContent = { Text(contact.shortId) },
        leadingContent = { Avatar(contact.name, contact.accountId) },
        trailingContent = { Checkbox(checked, onCheckedChange = null) },
        modifier = Modifier.toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
    )
}

@Composable
fun NewGroupScreen(onBack: () -> Unit, onCreated: (String) -> Unit, viewModel: NewGroupViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    var name by rememberSaveable { mutableStateOf("") }
    var chosen by rememberSaveable { mutableStateOf(listOf<String>()) }

    LaunchedEffect(state.created) {
        state.created?.let {
            viewModel.consumed()
            onCreated(it)
        }
    }

    Screen(stringResource(R.string.con_new_group), onBack = onBack) { modifier ->
        Column(modifier) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.message?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
            OutlinedTextField(
                name, { name = it.take(MAX_GROUP_NAME) }, label = { Text(stringResource(R.string.con_group_name)) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            Text(stringResource(R.string.con_group_pick), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(contacts.filterNot { it.blocked }, key = { it.accountId }) { contact ->
                    Pick(contact, contact.accountId in chosen) { on ->
                        chosen = if (on && chosen.size < MAX_GROUP_MEMBERS - 1) chosen + contact.accountId else chosen - contact.accountId
                    }
                }
            }
            Button(
                onClick = { viewModel.create(name, chosen) },
                enabled = !state.busy && name.isNotBlank() && chosen.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            ) { Text(stringResource(R.string.con_group_create)) }
        }
    }
}

@HiltViewModel
class GroupViewModel @Inject constructor(
    private val engine: KithlineEngine,
    repository: ChatRepository,
    saved: SavedStateHandle,
) : ViewModel() {
    val groupId: String = checkNotNull(saved["id"])

    /** Every change to a group also writes a notice, which brings the new list here. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val group: StateFlow<Group?> = repository.conversation(groupId)
        .mapLatest { engine.groups.get(groupId) }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val contacts = repository.contacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val message = MutableStateFlow<Int?>(null)
    private val mutableOwnId = MutableStateFlow("")
    val ownId: StateFlow<String> = mutableOwnId.asStateFlow()
    val deleted = MutableStateFlow(false)

    init {
        viewModelScope.launch { mutableOwnId.value = withContext(Dispatchers.IO) { engine.account?.accountId.orEmpty() } }
    }

    private fun work(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message.value = errorMessage(e)
            }
        }
    }

    fun rename(name: String) = work { engine.groups.rename(groupId, name) }
    fun add(accounts: List<String>) = work { engine.groups.add(groupId, accounts) }
    fun remove(account: String) = work { engine.groups.remove(groupId, account) }
    fun setAdmin(account: String, admin: Boolean) = work { engine.groups.setAdmin(groupId, account, admin) }
    fun leave() = work { engine.groups.leave(groupId) }
    fun delete() = work {
        engine.groups.delete(groupId, engine.transfers::removeFiles)
        deleted.value = true
    }
}

@Composable
fun GroupScreen(onBack: () -> Unit, onContact: (String) -> Unit, onDeleted: () -> Unit, viewModel: GroupViewModel = hiltViewModel()) {
    val group by viewModel.group.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val ownId by viewModel.ownId.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val deleted by viewModel.deleted.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var adding by rememberSaveable { mutableStateOf(false) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(message) {
        message?.let {
            viewModel.message.value = null
            snackbar.showSnackbar(context.getString(it))
        }
    }
    LaunchedEffect(deleted) { if (deleted) onDeleted() }

    val current = group
    val byId = contacts.associateBy { it.accountId }
    fun contact(id: String) = byId[id] ?: Contact(id)

    if (leaving) {
        ConfirmDialog(
            stringResource(R.string.con_group_leave), stringResource(R.string.con_group_leave_confirm), stringResource(R.string.con_group_leave),
            onDismiss = { leaving = false }, onConfirm = viewModel::leave,
        )
    }
    removing?.let { id ->
        ConfirmDialog(
            stringResource(R.string.con_group_remove), stringResource(R.string.con_group_remove_confirm, contact(id).name),
            stringResource(R.string.con_group_remove), onDismiss = { removing = null },
        ) { viewModel.remove(id) }
    }
    if (adding && current != null) {
        val candidates = contacts.filter { !it.blocked && current.member(it.accountId) == null }
        var chosen by remember { mutableStateOf(listOf<String>()) }
        AlertDialog(
            onDismissRequest = { adding = false },
            title = { Text(stringResource(R.string.con_group_add)) },
            text = {
                if (candidates.isEmpty()) {
                    Text(stringResource(R.string.con_group_add_none))
                } else {
                    LazyColumn {
                        items(candidates, key = { it.accountId }) { candidate ->
                            Pick(candidate, candidate.accountId in chosen) { on ->
                                chosen = if (on) chosen + candidate.accountId else chosen - candidate.accountId
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        adding = false
                        viewModel.add(chosen)
                    },
                    enabled = chosen.isNotEmpty(),
                ) { Text(stringResource(R.string.con_add)) }
            },
            dismissButton = { TextButton(onClick = { adding = false }) { Text(stringResource(DesignR.string.ds_cancel)) } },
        )
    }

    Screen(stringResource(R.string.con_group_info), onBack = onBack, snackbar = snackbar) { modifier ->
        if (current == null) return@Screen
        val admin = current.isAdmin(ownId)
        LazyColumn(modifier) {
            item {
                if (admin) {
                    var name by rememberSaveable(current.name) { mutableStateOf(current.name) }
                    val hideKeyboard = rememberKeyboardDismisser()
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            name, { name = it.take(MAX_GROUP_NAME) }, label = { Text(stringResource(R.string.con_group_name)) },
                            singleLine = true, modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            hideKeyboard()
                            viewModel.rename(name)
                        }, enabled = name.isNotBlank() && name != current.name) {
                            Text(stringResource(R.string.con_save))
                        }
                    }
                } else {
                    Text(current.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(16.dp))
                }
                Text(stringResource(R.string.con_group_how), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
                SectionTitle(stringResource(R.string.con_group_members, current.members.size, MAX_GROUP_MEMBERS))
                if (admin) ActionRow(stringResource(R.string.con_group_add)) { adding = true }
            }
            items(current.members, key = { it.accountId }) { member ->
                Member(
                    member, contact(member.accountId), own = member.accountId == ownId, canManage = admin,
                    onView = { onContact(member.accountId) },
                    onAdmin = { viewModel.setAdmin(member.accountId, it) },
                    onRemove = { removing = member.accountId },
                )
            }
            item {
                OutlinedButton(
                    onClick = { if (current.left) viewModel.delete() else leaving = true },
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) { Text(stringResource(if (current.left) R.string.con_group_delete else R.string.con_group_leave)) }
            }
        }
    }
}

@Composable
private fun Member(
    member: GroupRosterEntry,
    contact: Contact,
    own: Boolean,
    canManage: Boolean,
    onView: () -> Unit,
    onAdmin: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val title = if (own) stringResource(R.string.con_group_you) else contact.name
    ActionRow(
        title = title,
        summary = if (member.admin) stringResource(R.string.con_group_admin) else contact.shortId,
        leading = { Avatar(title, member.accountId) },
        trailing = {
            if (canManage && !own) {
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.con_group_options)) }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        fun act(block: () -> Unit) {
                            menu = false
                            block()
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(if (member.admin) R.string.con_group_drop_admin else R.string.con_group_make_admin)) },
                            onClick = { act { onAdmin(!member.admin) } },
                        )
                        DropdownMenuItem(text = { Text(stringResource(R.string.con_group_remove)) }, onClick = { act(onRemove) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.con_group_view)) }, onClick = { act(onView) })
                    }
                }
            }
        },
        onClick = { if (!own) onView() },
    )
}
