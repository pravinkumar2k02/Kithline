package app.kithline.feature.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Badge
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.kithline.database.ChatRepository
import app.kithline.database.ConversationRow
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.Banner
import app.kithline.designsystem.ConfirmDialog
import app.kithline.designsystem.EmptyState
import app.kithline.designsystem.Screen
import app.kithline.designsystem.VerifiedMark
import app.kithline.designsystem.shortTime
import app.kithline.engine.KithlineEngine
import app.kithline.model.ContactTrust
import app.kithline.model.Conversation
import app.kithline.model.ConversationKind
import app.kithline.model.Message
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SearchHit(val message: Message, val title: String)

@HiltViewModel
class ConversationsViewModel @Inject constructor(
    private val engine: KithlineEngine,
    repository: ChatRepository,
) : ViewModel() {
    val rows = repository.conversations().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val connected = engine.connected
    val query = MutableStateFlow("")

    @OptIn(ExperimentalCoroutinesApi::class)
    val hits = combine(query, repository.conversations()) { q, rows -> q.trim() to rows }
        .mapLatest { (q, rows) ->
            if (q.length < 2) return@mapLatest emptyList()
            val names = rows.associate { it.conversation.id to it.title }
            engine.chats.search(q).map { SearchHit(it, names[it.conversationId].orEmpty()) }
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val starred = repository.starred().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun change(id: String, update: (Conversation) -> Conversation) {
        viewModelScope.launch(Dispatchers.IO) {
            engine.chats.transaction { engine.chats.conversation(id)?.let { engine.chats.saveConversation(update(it)) } }
        }
    }

    fun delete(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (engine.groups.get(id) != null) {
                engine.groups.leave(id)
                engine.groups.delete(id, engine.transfers::removeFiles)
            } else {
                engine.chats.messages(id).forEach(engine.transfers::removeFiles)
                engine.chats.deleteConversation(id)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ConversationsScreen(
    onOpen: (String) -> Unit,
    onNewChat: () -> Unit,
    onStarred: () -> Unit,
    viewModel: ConversationsViewModel = hiltViewModel(),
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val connected by viewModel.connected.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val hits by viewModel.hits.collectAsStateWithLifecycle()
    var searching by rememberSaveable { mutableStateOf(false) }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }

    deleting?.let { id ->
        val group = rows.orEmpty().any { it.conversation.id == id && it.conversation.kind == ConversationKind.GROUP }
        ConfirmDialog(
            stringResource(R.string.chat_delete_chat),
            stringResource(if (group) R.string.chat_delete_group_confirm else R.string.chat_delete_chat_confirm),
            stringResource(R.string.chat_delete_chat), onDismiss = { deleting = null },
        ) { viewModel.delete(id) }
    }

    Screen(
        title = stringResource(R.string.chat_title),
        actions = {
            IconButton(onClick = {
                searching = !searching
                viewModel.query.value = ""
            }) {
                Icon(if (searching) Icons.Filled.Close else Icons.Filled.Search, contentDescription = stringResource(R.string.chat_search))
            }
            IconButton(onClick = onStarred) { Icon(Icons.Filled.Star, contentDescription = stringResource(R.string.chat_starred)) }
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onNewChat) {
                Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = stringResource(R.string.chat_new))
            }
        },
    ) { modifier ->
        Column(modifier) {
            if (!connected) {
                Banner(stringResource(R.string.chat_offline), MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (searching) {
                OutlinedTextField(
                    query, { viewModel.query.value = it.take(100) }, placeholder = { Text(stringResource(R.string.chat_search_hint)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth().padding(12.dp),
                )
            }
            val list = rows
            when {
                searching && query.trim().length >= 2 ->
                    if (hits.isEmpty()) {
                        EmptyState(stringResource(R.string.chat_search_none))
                    } else {
                        LazyColumn { items(hits, key = { it.message.conversationId + it.message.id }) { HitRow(it, onOpen) } }
                    }
                list == null -> Unit
                list.isEmpty() -> EmptyState(stringResource(R.string.chat_empty))
                else -> LazyColumn {
                    val (archived, active) = list.partition { it.conversation.archived }
                    items(active, key = { it.conversation.id }) { row ->
                        ConversationItem(row, onOpen, viewModel, { deleting = it })
                    }
                    if (archived.isNotEmpty()) {
                        item {
                            Text(
                                stringResource(R.string.chat_archived, archived.size),
                                modifier = Modifier.fillMaxWidth().clickable { showArchived = !showArchived }.padding(16.dp),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (showArchived) {
                            items(archived, key = { it.conversation.id }) { row -> ConversationItem(row, onOpen, viewModel, { deleting = it }) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HitRow(hit: SearchHit, onOpen: (String) -> Unit) {
    ListItem(
        headlineContent = { Text(hit.title) },
        supportingContent = { Text(hit.message.text, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = { Text(shortTime(hit.message.receivedAt)) },
        modifier = Modifier.clickable { onOpen(hit.message.conversationId) },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationItem(
    row: ConversationRow,
    onOpen: (String) -> Unit,
    viewModel: ConversationsViewModel,
    onDelete: (String) -> Unit,
) {
    val conversation = row.conversation
    var menu by remember { mutableStateOf(false) }
    Box {
        ListItem(
            leadingContent = { Avatar(row.title, conversation.id) },
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        row.title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                        fontWeight = if (conversation.unread > 0) FontWeight.Bold else FontWeight.Normal,
                    )
                    if (row.contact?.trust == ContactTrust.VERIFIED) VerifiedMark()
                    if (conversation.muted) Icon(Icons.Filled.NotificationsOff, stringResource(R.string.chat_mute), Modifier.size(14.dp))
                }
            },
            supportingContent = {
                if (conversation.draft.isNotEmpty()) {
                    Text(stringResource(R.string.chat_draft, conversation.draft), maxLines = 1, overflow = TextOverflow.Ellipsis, fontStyle = FontStyle.Italic)
                } else {
                    Text(conversation.lastPreview, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            },
            trailingContent = {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(shortTime(conversation.lastActivityAt), style = MaterialTheme.typography.labelSmall)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (conversation.pinned) Icon(Icons.Filled.PushPin, stringResource(R.string.chat_pin), Modifier.size(14.dp))
                        if (conversation.unread > 0) Badge { Text(conversation.unread.toString()) }
                    }
                }
            },
            modifier = Modifier.combinedClickable(onClick = { onOpen(conversation.id) }, onLongClick = { menu = true }),
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            fun act(block: () -> Unit) {
                menu = false
                block()
            }
            DropdownMenuItem(
                text = { Text(stringResource(if (conversation.pinned) R.string.chat_unpin else R.string.chat_pin)) },
                onClick = { act { viewModel.change(conversation.id) { it.copy(pinned = !it.pinned) } } },
            )
            DropdownMenuItem(
                text = { Text(stringResource(if (conversation.archived) R.string.chat_unarchive else R.string.chat_archive)) },
                onClick = { act { viewModel.change(conversation.id) { it.copy(archived = !it.archived) } } },
            )
            DropdownMenuItem(
                text = { Text(stringResource(if (conversation.muted) R.string.chat_unmute else R.string.chat_mute)) },
                onClick = { act { viewModel.change(conversation.id) { it.copy(muted = !it.muted) } } },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_delete_chat)) },
                onClick = { act { onDelete(conversation.id) } },
            )
        }
    }
}

@Composable
fun StarredScreen(onBack: () -> Unit, onOpen: (String) -> Unit, viewModel: ConversationsViewModel = hiltViewModel()) {
    val starred by viewModel.starred.collectAsStateWithLifecycle()
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val names = rows.orEmpty().associate { it.conversation.id to it.title }
    Screen(stringResource(R.string.chat_starred), onBack = onBack) { modifier ->
        if (starred.isEmpty()) {
            EmptyState(stringResource(R.string.chat_starred_empty), modifier)
        } else {
            LazyColumn(modifier) {
                items(starred, key = { it.conversationId + it.id }) { HitRow(SearchHit(it, names[it.conversationId].orEmpty()), onOpen) }
            }
        }
    }
}
