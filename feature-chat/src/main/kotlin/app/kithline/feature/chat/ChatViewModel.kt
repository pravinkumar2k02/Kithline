package app.kithline.feature.chat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.paging.cachedIn
import app.kithline.database.ChatRepository
import app.kithline.designsystem.errorMessage
import app.kithline.engine.EngineEvent
import app.kithline.engine.FileArea
import app.kithline.engine.KithlineEngine
import app.kithline.engine.OutgoingAttachment
import app.kithline.model.Content
import app.kithline.model.ConversationKind
import app.kithline.model.Group
import app.kithline.model.Message
import app.kithline.model.TransferStatus
import app.kithline.protocol.PresenceResponse
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PREVIEW_CACHE_ENTRIES = 60
private const val TYPING_REPEAT_MS = 4_000L

data class Composer(
    val text: String = "",
    val replyTo: Message? = null,
    val editing: Message? = null,
    val recordingMillis: Long? = null,
    /** The record button is being held down; letting go sends. */
    val holding: Boolean = false,
)

data class Playback(val messageId: String, val playing: Boolean, val position: Long, val duration: Long, val speed: Float)

data class TransferRate(val bytesPerSecond: Long)

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val engine: KithlineEngine,
    repository: ChatRepository,
    files: FileArea,
    @ApplicationContext private val context: Context,
    saved: SavedStateHandle,
) : ViewModel() {
    val conversationId: String = checkNotNull(saved["id"])

    val conversation = repository.conversation(conversationId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val contact = repository.contact(conversationId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val contacts = repository.contacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Set while this conversation is a group. Every change to it also writes a notice, which reloads it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val group: StateFlow<Group?> = repository.conversation(conversationId)
        .mapLatest { row -> if (row?.kind == ConversationKind.GROUP) engine.groups.get(conversationId) else null }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val mutableOwnId = MutableStateFlow("")
    val ownId: StateFlow<String> = mutableOwnId.asStateFlow()

    val groupChats = repository.conversations()
        .map { rows -> rows.filter { it.conversation.kind == ConversationKind.GROUP } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val messages = repository.messages(conversationId).cachedIn(viewModelScope)

    private val mutableComposer = MutableStateFlow(Composer())
    val composer: StateFlow<Composer> = mutableComposer.asStateFlow()

    private val mutableTyping = MutableStateFlow(false)
    val typing: StateFlow<Boolean> = mutableTyping.asStateFlow()

    private val mutablePresence = MutableStateFlow(PresenceResponse())
    val presence: StateFlow<PresenceResponse> = mutablePresence.asStateFlow()

    /** Decrypted photo previews, in temporary files, for the messages recently on screen. */
    private val mutablePreviews = MutableStateFlow<Map<String, File>>(emptyMap())
    val previews: StateFlow<Map<String, File>> = mutablePreviews.asStateFlow()
    private val previewOrder = LinkedHashSet<String>()

    private val mutablePlayback = MutableStateFlow<Playback?>(null)
    val playback: StateFlow<Playback?> = mutablePlayback.asStateFlow()

    val notice = MutableStateFlow<Int?>(null)

    private val preparer = AttachmentPreparer(context, files)
    private val recorder = VoiceRecorder(context)
    private var recordingTicker: Job? = null
    private var typingClear: Job? = null
    private var lastTypingSent = 0L
    private var player: ExoPlayer? = null
    private var playbackTicker: Job? = null

    /** Outlives the screen, so that a draft and a "stopped typing" notice still go out when it closes. */
    private val finishing = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        viewModelScope.launch {
            val draft = withContext(Dispatchers.IO) { engine.chats.conversation(conversationId)?.draft.orEmpty() }
            mutableComposer.update { if (it.text.isEmpty()) it.copy(text = draft) else it }
        }
        viewModelScope.launch { mutableOwnId.value = withContext(Dispatchers.IO) { engine.account?.accountId.orEmpty() } }
        viewModelScope.launch {
            engine.events.collect { event ->
                if (event is EngineEvent.Typing && event.conversationId == conversationId) {
                    mutableTyping.value = event.active
                    typingClear?.cancel()
                    typingClear = launch {
                        delay(8_000)
                        mutableTyping.value = false
                    }
                }
                if (event is EngineEvent.MessageArrived && event.conversationId == conversationId) mutableTyping.value = false
            }
        }
        viewModelScope.launch {
            // Online status is something only a server can offer, and only about one person.
            val askable = withContext(Dispatchers.IO) { !engine.serverless && engine.groups.get(conversationId) == null }
            while (isActive && askable) {
                runCatching { withContext(Dispatchers.IO) { engine.api.presence(conversationId) } }
                    .onSuccess { mutablePresence.value = it }
                delay(30_000)
            }
        }
    }

    private fun io(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice.value = errorMessage(e)
            }
        }
    }

    /** Called while the conversation is actually visible. */
    fun seen() = io { engine.messenger.markRead(conversationId) }

    // --- Composing ---

    fun textChanged(text: String) {
        mutableComposer.update { it.copy(text = text.take(16_000)) }
        val now = System.currentTimeMillis()
        if (mutableComposer.value.editing == null && text.isNotBlank() && now - lastTypingSent > TYPING_REPEAT_MS) {
            lastTypingSent = now
            io { engine.messenger.sendTyping(conversationId, true) }
        }
    }

    fun reply(message: Message?) = mutableComposer.update { it.copy(replyTo = message, editing = null) }

    fun edit(message: Message?) = mutableComposer.update {
        it.copy(editing = message, replyTo = null, text = message?.text.orEmpty())
    }

    fun send() {
        val current = mutableComposer.value
        if (current.text.isBlank()) return
        mutableComposer.value = Composer()
        lastTypingSent = 0
        io {
            val editing = current.editing
            if (editing != null) {
                engine.messenger.edit(conversationId, editing.id, current.text)
            } else {
                engine.messenger.sendText(conversationId, current.text, current.replyTo?.id)
            }
        }
    }

    fun attach(uri: Uri, viewOnce: Boolean) {
        val replyTo = mutableComposer.value.replyTo?.id
        mutableComposer.update { it.copy(replyTo = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val prepared = preparer.prepare(uri)
                    val once = viewOnce && (prepared.kind.name == "IMAGE" || prepared.kind.name == "VIDEO")
                    send(prepared, once, replyTo)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = R.string.chat_attach_failed
            }
        }
    }

    private fun send(file: OutgoingAttachment, viewOnce: Boolean, replyTo: String?) {
        engine.transfers.sendFile(conversationId, file, viewOnce = viewOnce, replyToId = replyTo)
    }

    // --- Camera ---

    /** An empty file for the camera to fill. */
    fun newPhotoFile(): File = preparer.newCaptureFile()

    fun sendPhoto(path: String) {
        val replyTo = mutableComposer.value.replyTo?.id
        mutableComposer.update { it.copy(replyTo = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { send(preparer.prepareCapture(File(path)), false, replyTo) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = R.string.chat_attach_failed
            }
        }
    }

    fun startVoice(hold: Boolean) {
        try {
            stopPlayback()
            recorder.start(preparer.newVoiceFile())
        } catch (_: Exception) {
            notice.value = R.string.chat_attach_failed
            return
        }
        mutableComposer.update { it.copy(recordingMillis = 0, holding = hold) }
        recordingTicker = viewModelScope.launch {
            while (isActive) {
                delay(100)
                val elapsed = recorder.sample()
                mutableComposer.update { it.copy(recordingMillis = elapsed) }
            }
        }
    }

    fun finishVoice(send: Boolean) {
        recordingTicker?.cancel()
        mutableComposer.update { it.copy(recordingMillis = null, holding = false) }
        if (!send) {
            recorder.cancel()
            return
        }
        val note = recorder.finish()
        if (note == null) {
            notice.value = R.string.chat_record_short
            return
        }
        io { send(note, false, null) }
    }

    // --- Message actions ---

    fun react(message: Message, emoji: String) = io {
        val mine = message.reactions[engine.account?.accountId]
        engine.messenger.react(conversationId, message.id, if (mine == emoji) null else emoji)
    }

    fun canEdit(message: Message): Boolean = message.outgoing && !message.deleted && message.content is Content.Text &&
        System.currentTimeMillis() - message.sentAt < app.kithline.engine.EDIT_WINDOW_MS

    fun star(message: Message) = io {
        engine.chats.transaction {
            engine.chats.message(conversationId, message.id)?.let { engine.chats.saveMessage(it.copy(starred = !it.starred)) }
        }
    }

    fun deleteForMe(message: Message) = io { engine.messenger.deleteForMe(conversationId, message.id) }

    fun deleteForEveryone(message: Message) = io { engine.messenger.deleteForEveryone(conversationId, message.id) }

    fun retry(message: Message) = io {
        if (message.attachment != null) engine.transfers.resume(conversationId, message.id) else engine.messenger.retry(conversationId, message.id)
    }

    fun forward(message: Message, targets: List<String>) = io {
        if (message.content is Content.Text) engine.messenger.forwardText(message, targets) else engine.transfers.forward(message, targets)
    }

    fun setTimer(seconds: Long) = io { engine.messenger.setDisappearingTimer(conversationId, seconds) }

    // --- Transfers and playback ---

    fun download(message: Message) = io { engine.transfers.resume(conversationId, message.id) }

    fun pause(message: Message) = io { engine.transfers.pause(conversationId, message.id) }

    fun cancelTransfer(message: Message) = io { engine.transfers.cancel(conversationId, message.id) }

    fun loadPreview(message: Message) {
        val state = message.attachment ?: return
        if (state.previewPath == null || mutablePreviews.value.containsKey(message.id)) return
        io {
            val file = engine.transfers.open(conversationId, message.id, preview = true)
            synchronized(previewOrder) {
                previewOrder.add(message.id)
                mutablePreviews.update { it + (message.id to file) }
                while (previewOrder.size > PREVIEW_CACHE_ENTRIES) {
                    val oldest = previewOrder.first()
                    previewOrder.remove(oldest)
                    mutablePreviews.value[oldest]?.parentFile?.deleteRecursively()
                    mutablePreviews.update { it - oldest }
                }
            }
        }
    }

    fun togglePlay(message: Message) {
        val current = mutablePlayback.value
        if (current?.messageId == message.id) {
            player?.let { if (it.isPlaying) it.pause() else it.play() }
            return
        }
        if (message.attachment?.status != TransferStatus.DONE) {
            download(message)
            return
        }
        stopPlayback()
        viewModelScope.launch {
            val file = try {
                withContext(Dispatchers.IO) { engine.transfers.open(conversationId, message.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice.value = R.string.chat_open_failed
                return@launch
            }
            val created = ExoPlayer.Builder(context).build()
            player = created
            created.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            created.prepare()
            created.play()
            mutablePlayback.value = Playback(message.id, true, 0, 0, 1f)
            playbackTicker = launch {
                while (isActive) {
                    if (created.playbackState == Player.STATE_ENDED) {
                        created.pause()
                        created.seekTo(0)
                    }
                    mutablePlayback.update {
                        it?.copy(
                            playing = created.isPlaying, position = created.currentPosition,
                            duration = created.duration.coerceAtLeast(0), speed = created.playbackParameters.speed,
                        )
                    }
                    delay(100)
                }
            }
        }
    }

    fun cycleSpeed() {
        val active = player ?: return
        val next = when (active.playbackParameters.speed) {
            1f -> 1.5f
            1.5f -> 2f
            else -> 1f
        }
        active.playbackParameters = PlaybackParameters(next)
    }

    fun stopPlayback() {
        playbackTicker?.cancel()
        player?.release()
        player = null
        mutablePlayback.value = null
    }

    /** Saves the draft; the screen calls this whenever it stops being visible. */
    fun leave() {
        val state = mutableComposer.value
        val typed = lastTypingSent > 0
        lastTypingSent = 0
        finishing.launch {
            val draft = if (state.editing == null) state.text else return@launch
            engine.chats.transaction {
                engine.chats.conversation(conversationId)?.let { if (it.draft != draft) engine.chats.saveConversation(it.copy(draft = draft)) }
            }
            if (typed) engine.messenger.sendTyping(conversationId, false)
        }
        if (state.recordingMillis != null) finishVoice(send = false)
        player?.pause()
    }

    override fun onCleared() {
        stopPlayback()
        recorder.cancel()
        mutablePreviews.value.values.forEach { it.parentFile?.deleteRecursively() }
    }
}
