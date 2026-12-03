package app.kithline.feature.chat

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import app.kithline.designsystem.ActionRow
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.Banner
import app.kithline.designsystem.ConfirmDialog
import app.kithline.designsystem.EmptyState
import app.kithline.designsystem.VerifiedMark
import app.kithline.designsystem.duration
import app.kithline.designsystem.rememberPermissionGate
import app.kithline.designsystem.shortTime
import app.kithline.model.Contact
import app.kithline.model.ContactTrust
import app.kithline.model.Content
import app.kithline.model.ConversationKind
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.SystemEvent
import app.kithline.designsystem.R as DesignR

private val REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

private val TIMERS = listOf(
    0L to R.string.chat_timer_off, 30L to R.string.chat_timer_30s, 300L to R.string.chat_timer_5m,
    3600L to R.string.chat_timer_1h, 86_400L to R.string.chat_timer_1d, 604_800L to R.string.chat_timer_1w,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    onBack: () -> Unit,
    onContact: (String) -> Unit,
    onGroup: (String) -> Unit,
    onCall: (peerId: String, video: Boolean) -> Unit,
    onOpenMedia: (conversationId: String, messageId: String) -> Unit,
    viewModel: ChatViewModel = hiltViewModel(),
) {
    val conversation by viewModel.conversation.collectAsStateWithLifecycle()
    val contactState by viewModel.contact.collectAsStateWithLifecycle()
    val contact = contactState ?: Contact(viewModel.conversationId)
    val group by viewModel.group.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val ownId by viewModel.ownId.collectAsStateWithLifecycle()
    val isGroup = conversation?.kind == ConversationKind.GROUP
    val title = if (isGroup) conversation?.title.orEmpty() else contact.name
    val you = stringResource(R.string.chat_you)
    val names = remember(contacts) { contacts.associate { it.accountId to it.name } }
    val nameOf: (String) -> String = { id -> if (id == ownId) you else names[id] ?: Contact(id).shortId }
    val openDetails = { if (isGroup) onGroup(viewModel.conversationId) else onContact(viewModel.conversationId) }
    // A member whose key changed holds up their copy of group messages until the user accepts it.
    val changed = group?.let { g -> contacts.firstOrNull { c -> c.keyChangePending && g.member(c.accountId) != null } }
    val canWrite = if (isGroup) group?.left == false else !contact.blocked
    val composer by viewModel.composer.collectAsStateWithLifecycle()
    val typing by viewModel.typing.collectAsStateWithLifecycle()
    val presence by viewModel.presence.collectAsStateWithLifecycle()
    val previews by viewModel.previews.collectAsStateWithLifecycle()
    val playback by viewModel.playback.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val messages = viewModel.messages.collectAsLazyPagingItems()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val list = rememberLazyListState()

    var selected by remember { mutableStateOf<Message?>(null) }
    var forwarding by remember { mutableStateOf<Message?>(null) }
    var history by remember { mutableStateOf<Message?>(null) }
    var deletingForAll by remember { mutableStateOf<Message?>(null) }
    var timerDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(notice) {
        notice?.let {
            viewModel.notice.value = null
            snackbar.showSnackbar(context.getString(it))
        }
    }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.leave() }
    LaunchedEffect(resumed, conversation?.unread) { if (resumed) viewModel.seen() }
    // Follow new messages while the user is at the bottom.
    val newest = if (messages.itemCount > 0) messages.peek(0)?.id else null
    LaunchedEffect(newest) { if (list.firstVisibleItemIndex <= 1) list.scrollToItem(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = {
                        viewModel.leave()
                        onBack()
                    }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(DesignR.string.ds_back)) }
                },
                title = {
                    Row(
                        Modifier.clickable { openDetails() },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Avatar(title, viewModel.conversationId, 36.dp)
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 18.sp, modifier = Modifier.weight(1f, fill = false))
                                if (!isGroup && contact.trust == ContactTrust.VERIFIED) VerifiedMark()
                            }
                            val members = group?.takeUnless { it.left }?.members?.joinToString { nameOf(it.accountId) }
                            val status = when {
                                typing -> stringResource(R.string.chat_typing)
                                presence.online == true -> stringResource(R.string.chat_online)
                                presence.lastSeenAt != null -> stringResource(R.string.chat_last_seen, shortTime(presence.lastSeenAt!!))
                                (conversation?.disappearingSeconds ?: 0) > 0 -> stringResource(R.string.chat_timer)
                                else -> members
                            }
                            if (status != null) {
                                Text(status, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                },
                actions = {
                    var menu by remember { mutableStateOf(false) }
                    if (!isGroup) {
                        IconButton(onClick = { onCall(viewModel.conversationId, false) }, enabled = !contact.blocked && !contact.keyChangePending) {
                            Icon(Icons.Filled.Call, stringResource(R.string.chat_audio_call))
                        }
                        IconButton(onClick = { onCall(viewModel.conversationId, true) }, enabled = !contact.blocked && !contact.keyChangePending) {
                            Icon(Icons.Filled.Videocam, stringResource(R.string.chat_video_call))
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.chat_more)) }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(if (isGroup) R.string.chat_group_info else R.string.chat_info)) }, onClick = {
                                menu = false
                                openDetails()
                            })
                            DropdownMenuItem(text = { Text(stringResource(R.string.chat_timer)) }, onClick = {
                                menu = false
                                timerDialog = true
                            })
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            val review = if (isGroup) changed?.accountId else viewModel.conversationId.takeIf { contact.keyChangePending }
            if (review != null) {
                val warning = if (isGroup) stringResource(R.string.chat_key_banner_member, nameOf(review)) else stringResource(R.string.chat_key_banner)
                Banner(warning, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer) {
                    TextButton(onClick = { onContact(review) }) { Text(stringResource(R.string.chat_review)) }
                }
            }
            if (isGroup && group?.left == true) {
                Banner(stringResource(R.string.chat_group_left_banner), MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (contact.blocked) {
                Banner(stringResource(R.string.chat_blocked_banner), MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (messages.itemCount == 0) {
                    EmptyState(stringResource(R.string.chat_empty_conversation))
                } else {
                    LazyColumn(state = list, reverseLayout = true, modifier = Modifier.fillMaxSize()) {
                        items(count = messages.itemCount, key = messages.itemKey { it.id }) { index ->
                            val message = messages[index] ?: return@items
                            MessageRow(
                                message = message,
                                name = { id -> if (!isGroup && id == viewModel.conversationId) title else nameOf(id) },
                                showSender = isGroup,
                                preview = previews[message.id],
                                playback = playback?.takeIf { it.messageId == message.id },
                                actions = BubbleActions(
                                    select = { selected = message },
                                    open = { onOpenMedia(viewModel.conversationId, message.id) },
                                    loadPreview = { viewModel.loadPreview(message) },
                                    download = { viewModel.download(message) },
                                    pause = { viewModel.pause(message) },
                                    cancel = { viewModel.cancelTransfer(message) },
                                    play = { viewModel.togglePlay(message) },
                                    speed = viewModel::cycleSpeed,
                                    retry = { viewModel.retry(message) },
                                ),
                            )
                        }
                    }
                }
            }
            ComposerBar(composer, canWrite, { id -> if (!isGroup && id == viewModel.conversationId) title else nameOf(id) }, viewModel)
        }
    }

    selected?.let { message ->
        ModalBottomSheet(onDismissRequest = { selected = null }) {
            fun act(block: () -> Unit) {
                selected = null
                block()
            }
            val real = message.system == null && !message.deleted
            if (real) {
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    REACTIONS.forEach { emoji -> TextButton(onClick = { act { viewModel.react(message, emoji) } }) { Text(emoji, fontSize = 24.sp) } }
                }
                ActionRow(stringResource(R.string.chat_reply)) { act { viewModel.reply(message) } }
                if (message.content is Content.Text) {
                    ActionRow(stringResource(R.string.chat_copy)) {
                        act { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Kithline", message.text)) }
                    }
                }
                val content = message.content
                if (content is Content.Text || (content is Content.File && !content.viewOnce && content.attachment.attachmentId.isNotEmpty())) {
                    ActionRow(stringResource(R.string.chat_forward)) { act { forwarding = message } }
                }
                if (viewModel.canEdit(message)) ActionRow(stringResource(R.string.chat_edit)) { act { viewModel.edit(message) } }
                ActionRow(stringResource(if (message.starred) R.string.chat_unstar else R.string.chat_star)) { act { viewModel.star(message) } }
                if (message.editHistory.isNotEmpty()) ActionRow(stringResource(R.string.chat_history)) { act { history = message } }
                if (message.outgoing && message.status == MessageStatus.FAILED) {
                    ActionRow(stringResource(R.string.chat_retry)) { act { viewModel.retry(message) } }
                }
                if (message.outgoing) ActionRow(stringResource(R.string.chat_delete_everyone)) { act { deletingForAll = message } }
            }
            // Notices that a call was recorded stay as evidence of it.
            if (message.system != SystemEvent.RECORDING_STARTED && message.system != SystemEvent.RECORDING_STOPPED) {
                ActionRow(stringResource(R.string.chat_delete_me)) { act { viewModel.deleteForMe(message) } }
            }
        }
    }

    deletingForAll?.let { message ->
        ConfirmDialog(
            stringResource(R.string.chat_delete_everyone), stringResource(R.string.chat_delete_everyone_confirm),
            stringResource(R.string.chat_delete_everyone), onDismiss = { deletingForAll = null },
        ) { viewModel.deleteForEveryone(message) }
    }
    history?.let { message ->
        AlertDialog(
            onDismissRequest = { history = null },
            title = { Text(stringResource(R.string.chat_history)) },
            text = { Column { (message.editHistory + message.text).forEach { Text(it, Modifier.padding(vertical = 4.dp)) } } },
            confirmButton = { TextButton(onClick = { history = null }) { Text(stringResource(DesignR.string.ds_ok)) } },
        )
    }
    forwarding?.let { message ->
        val groups by viewModel.groupChats.collectAsStateWithLifecycle()
        AlertDialog(
            onDismissRequest = { forwarding = null },
            title = { Text(stringResource(R.string.chat_forward_to)) },
            text = {
                LazyColumn {
                    items(groups, key = { it.conversation.id }) { target ->
                        ActionRow(target.title, leading = { Avatar(target.title, target.conversation.id, 32.dp) }) {
                            forwarding = null
                            viewModel.forward(message, listOf(target.conversation.id))
                        }
                    }
                    items(contacts.filterNot { it.blocked }, key = { it.accountId }) { target ->
                        ActionRow(target.name, leading = { Avatar(target.name, target.accountId, 32.dp) }) {
                            forwarding = null
                            viewModel.forward(message, listOf(target.accountId))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { forwarding = null }) { Text(stringResource(DesignR.string.ds_cancel)) } },
        )
    }
    if (timerDialog) {
        AlertDialog(
            onDismissRequest = { timerDialog = false },
            title = { Text(stringResource(R.string.chat_timer)) },
            text = {
                Column {
                    TIMERS.forEach { (seconds, label) ->
                        TextButton(onClick = {
                            timerDialog = false
                            viewModel.setTimer(seconds)
                        }) {
                            Text((if (conversation?.disappearingSeconds == seconds) "• " else "") + stringResource(label))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { timerDialog = false }) { Text(stringResource(DesignR.string.ds_cancel)) } },
        )
    }
}

@Composable
private fun ComposerBar(composer: Composer, enabled: Boolean, nameOf: (String) -> String, viewModel: ChatViewModel) {
    var attachMenu by remember { mutableStateOf(false) }
    var viewOnce by rememberSaveable { mutableStateOf(false) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { viewModel.attach(it, viewOnce) } }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { viewModel.attach(it, false) } }
    val gate = rememberPermissionGate(onDenied = { viewModel.notice.value = R.string.chat_mic_needed })

    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
        Column {
            val context = composer.editing ?: composer.replyTo
            if (context != null) {
                Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (composer.editing != null) {
                                stringResource(R.string.chat_editing)
                            } else {
                                stringResource(R.string.chat_replying, if (context.outgoing) stringResource(R.string.chat_you) else nameOf(context.senderId))
                            },
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                        )
                        Text(context.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = {
                        if (composer.editing != null) viewModel.edit(null) else viewModel.reply(null)
                    }) { Icon(Icons.Filled.Close, stringResource(R.string.chat_close)) }
                }
            }
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val recording = composer.recordingMillis
                if (recording != null) {
                    IconButton(onClick = { viewModel.finishVoice(send = false) }) { Icon(Icons.Filled.Delete, stringResource(R.string.chat_record_cancel)) }
                    Text(stringResource(R.string.chat_recording, duration(recording)), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                    FilledIconButton(onClick = { viewModel.finishVoice(send = true) }) {
                        Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.chat_record_stop))
                    }
                } else {
                    Box {
                        IconButton(onClick = { attachMenu = true }, enabled = enabled) { Icon(Icons.Filled.AttachFile, stringResource(R.string.chat_attach)) }
                        DropdownMenu(attachMenu, onDismissRequest = { attachMenu = false }) {
                            fun media(once: Boolean) {
                                attachMenu = false
                                viewOnce = once
                                pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            }
                            DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_media)) }, onClick = { media(false) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_view_once)) }, onClick = { media(true) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_file)) }, onClick = {
                                attachMenu = false
                                pickFile.launch(arrayOf("*/*"))
                            })
                        }
                    }
                    OutlinedTextField(
                        composer.text, viewModel::textChanged, placeholder = { Text(stringResource(R.string.chat_message_hint)) },
                        modifier = Modifier.weight(1f), maxLines = 5, enabled = enabled,
                    )
                    if (composer.text.isBlank() && composer.editing == null) {
                        FilledIconButton(onClick = { gate(listOf(Manifest.permission.RECORD_AUDIO)) { viewModel.startVoice() } }, enabled = enabled) {
                            Icon(Icons.Filled.Mic, stringResource(R.string.chat_record))
                        }
                    } else {
                        FilledIconButton(onClick = viewModel::send, enabled = composer.text.isNotBlank() && enabled) {
                            Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.chat_send))
                        }
                    }
                }
            }
        }
    }
}
