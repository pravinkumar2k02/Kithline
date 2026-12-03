package app.kithline.feature.calls

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.kithline.database.AppPreferences
import app.kithline.database.ChatRepository
import app.kithline.database.Recording
import app.kithline.database.RecordingRepository
import app.kithline.designsystem.ActionRow
import app.kithline.designsystem.ConfirmDialog
import app.kithline.designsystem.EmptyState
import app.kithline.designsystem.Screen
import app.kithline.designsystem.SectionTitle
import app.kithline.designsystem.duration
import app.kithline.designsystem.fileSize
import app.kithline.designsystem.shortTime
import app.kithline.model.Contact
import app.kithline.model.SystemEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class CallEntry(val id: String, val peerId: String, val name: String, val video: Boolean, val missed: Boolean, val outgoing: Boolean, val seconds: Long, val at: Long)

@HiltViewModel
class CallHistoryViewModel @Inject constructor(repository: ChatRepository) : ViewModel() {
    val entries = combine(repository.callHistory(), repository.conversations()) { messages, rows ->
        val names = rows.associate { it.conversation.id to it.title }
        messages.map { message ->
            val parts = message.systemDetail.orEmpty().split(':')
            val missed = message.system == SystemEvent.CALL_MISSED
            CallEntry(
                id = message.id,
                peerId = message.conversationId,
                name = names[message.conversationId] ?: Contact(message.conversationId).name,
                video = parts.firstOrNull() == "video",
                missed = missed,
                outgoing = !missed && parts.getOrNull(3) == "out",
                seconds = if (missed) 0 else parts.getOrNull(1)?.toLongOrNull() ?: 0,
                at = message.sentAt,
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
}

@Composable
fun CallHistoryScreen(
    onCall: (peerId: String, video: Boolean) -> Unit,
    onOpenChat: (String) -> Unit,
    onRecordings: () -> Unit,
    viewModel: CallHistoryViewModel = hiltViewModel(),
) {
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    Screen(
        stringResource(R.string.call_history_title),
        actions = { IconButton(onClick = onRecordings) { Icon(Icons.Filled.FiberManualRecord, stringResource(R.string.call_recordings)) } },
    ) { modifier ->
        val list = entries ?: return@Screen
        if (list.isEmpty()) {
            EmptyState(stringResource(R.string.call_history_empty), modifier)
        } else {
            LazyColumn(modifier) {
                items(list, key = { it.peerId + it.id }) { entry ->
                    val direction = stringResource(
                        when {
                            entry.missed -> R.string.call_history_missed
                            entry.outgoing -> R.string.call_history_outgoing
                            else -> R.string.call_history_incoming
                        },
                    )
                    ActionRow(
                        title = entry.name,
                        summary = "$direction · ${shortTime(entry.at)}" + if (entry.seconds > 0) " · " + duration(entry.seconds * 1000) else "",
                        leading = {
                            Icon(
                                when {
                                    entry.missed -> Icons.AutoMirrored.Filled.CallMissed
                                    entry.outgoing -> Icons.AutoMirrored.Filled.CallMade
                                    else -> Icons.AutoMirrored.Filled.CallReceived
                                },
                                null,
                                tint = if (entry.missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        trailing = {
                            IconButton(onClick = { onCall(entry.peerId, entry.video) }) {
                                Icon(
                                    if (entry.video) Icons.Filled.Videocam else Icons.Filled.Call,
                                    stringResource(if (entry.video) R.string.call_video else R.string.call_audio),
                                )
                            }
                        },
                        onClick = { onOpenChat(entry.peerId) },
                    )
                }
            }
        }
    }
}

@HiltViewModel
class RecordingsViewModel @Inject constructor(
    private val recordings: RecordingRepository,
    private val preferences: AppPreferences,
    repository: ChatRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    val items = combine(recordings.all(), repository.conversations()) { list, rows ->
        val names = rows.associate { it.conversation.id to it.title }
        list.map { it to (names[it.peerId] ?: Contact(it.peerId).name) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val retention = preferences.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val mutablePlaying = MutableStateFlow<String?>(null)
    val playing = mutablePlaying.asStateFlow()
    private var player: ExoPlayer? = null
    private var temporary: File? = null

    fun toggle(recording: Recording) {
        val same = mutablePlaying.value == recording.id
        stop()
        if (same) return
        viewModelScope.launch {
            val file = runCatching { withContext(Dispatchers.IO) { recordings.open(recording.id) } }.getOrNull() ?: return@launch
            temporary = file
            player = ExoPlayer.Builder(context).build().apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) stop()
                    }
                })
                setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                prepare()
                play()
            }
            mutablePlaying.value = recording.id
        }
    }

    fun stop() {
        player?.release()
        player = null
        temporary?.parentFile?.deleteRecursively()
        temporary = null
        mutablePlaying.value = null
    }

    fun delete(recording: Recording) {
        stop()
        viewModelScope.launch(Dispatchers.IO) { recordings.delete(recording.id) }
    }

    fun setRetention(days: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            preferences.update { it.copy(recordingRetentionDays = days) }
            recordings.applyRetention(days)
        }
    }

    override fun onCleared() = stop()
}

@Composable
fun RecordingsScreen(onBack: () -> Unit, viewModel: RecordingsViewModel = hiltViewModel()) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val playing by viewModel.playing.collectAsStateWithLifecycle()
    val settings by viewModel.retention.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<Recording?>(null) }
    LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { viewModel.stop() }
    deleting?.let { recording ->
        ConfirmDialog(
            stringResource(R.string.call_delete), stringResource(R.string.call_delete_confirm), stringResource(R.string.call_delete),
            onDismiss = { deleting = null },
        ) { viewModel.delete(recording) }
    }
    Screen(stringResource(R.string.call_recordings), onBack = onBack) { modifier ->
        Column(modifier) {
            SectionTitle(stringResource(R.string.call_retention))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(7, 30, 90, 0).forEach { days ->
                    FilterChip(
                        selected = settings?.recordingRetentionDays == days,
                        onClick = { viewModel.setRetention(days) },
                        label = { Text(if (days == 0) stringResource(R.string.call_retention_never) else stringResource(R.string.call_retention_days, days)) },
                    )
                }
            }
            val list = items
            if (list != null && list.isEmpty()) EmptyState(stringResource(R.string.call_recordings_empty))
            LazyColumn {
                items(list.orEmpty(), key = { it.first.id }) { (recording, name) ->
                    ListItem(
                        headlineContent = { Text(name) },
                        supportingContent = { Text("${shortTime(recording.startedAt)} · ${duration(recording.durationMs)} · ${fileSize(recording.bytes)}") },
                        leadingContent = {
                            IconButton(onClick = { viewModel.toggle(recording) }) {
                                Icon(
                                    if (playing == recording.id) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                    stringResource(if (playing == recording.id) R.string.call_stop_playback else R.string.call_play),
                                )
                            }
                        },
                        trailingContent = {
                            IconButton(onClick = { deleting = recording }) { Icon(Icons.Filled.Delete, stringResource(R.string.call_delete)) }
                        },
                    )
                }
            }
        }
    }
}
