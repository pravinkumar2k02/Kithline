package app.kithline.feature.chat

import android.content.Context
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.kithline.database.ChatRepository
import app.kithline.designsystem.ConfirmDialog
import app.kithline.designsystem.Screen
import app.kithline.engine.KithlineEngine
import app.kithline.model.AttachmentKind
import app.kithline.model.Content
import app.kithline.model.Message
import app.kithline.model.TransferStatus
import coil.compose.AsyncImage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class MediaViewModel @Inject constructor(
    private val engine: KithlineEngine,
    repository: ChatRepository,
    @ApplicationContext private val context: Context,
    saved: SavedStateHandle,
) : ViewModel() {
    private val conversationId: String = checkNotNull(saved["id"])
    private val messageId: String = checkNotNull(saved["message"])
    val message = repository.message(conversationId, messageId).stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val mutableFile = MutableStateFlow<File?>(null)
    val file = mutableFile.asStateFlow()
    val failure = MutableStateFlow(false)
    val saved = MutableStateFlow<Int?>(null)
    private var requested = false
    private var opening = false
    private var viewOnceShown = false

    /** Downloads when needed, then decrypts into a temporary file that lives as long as this screen. */
    fun update(current: Message) {
        val content = current.content as? Content.File ?: return
        val state = current.attachment ?: return
        if (mutableFile.value != null || opening) return
        val ready = state.status == TransferStatus.DONE || (current.outgoing && state.localPath != null)
        if (!ready) {
            if (!requested && state.status != TransferStatus.FAILED) {
                requested = true
                viewModelScope.launch(Dispatchers.IO) { engine.transfers.resume(conversationId, messageId) }
            }
            if (state.status == TransferStatus.FAILED && requested) failure.value = true
            return
        }
        // A view-once file may be shown only to its recipient.
        if (content.viewOnce && current.outgoing) return
        opening = true
        viewModelScope.launch {
            try {
                mutableFile.value = withContext(Dispatchers.IO) { engine.transfers.open(conversationId, messageId) }
                viewOnceShown = content.viewOnce
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure.value = true
            }
        }
    }

    fun retry() {
        failure.value = false
        requested = false
        opening = false
        message.value?.let(::update)
    }

    fun save(target: Uri) {
        val source = mutableFile.value ?: return
        viewModelScope.launch {
            saved.value = try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(target)!!.use { output -> source.inputStream().use { it.copyTo(output) } }
                }
                R.string.chat_saved
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                R.string.chat_open_failed
            }
        }
    }

    override fun onCleared() {
        mutableFile.value?.parentFile?.deleteRecursively()
        if (viewOnceShown) {
            // Erase as the viewer closes; the file and its key are gone from then on.
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { engine.transfers.consumeViewOnce(conversationId, messageId) }
        }
    }
}

@Composable
fun MediaViewerScreen(onBack: () -> Unit, viewModel: MediaViewModel = hiltViewModel()) {
    val message by viewModel.message.collectAsStateWithLifecycle()
    val file by viewModel.file.collectAsStateWithLifecycle()
    val failure by viewModel.failure.collectAsStateWithLifecycle()
    val savedNotice by viewModel.saved.collectAsStateWithLifecycle()
    val content = message?.content as? Content.File
    val pointer = content?.attachment
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var confirmSave by remember { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let(viewModel::save)
    }

    LaunchedEffect(message) { message?.let(viewModel::update) }
    LaunchedEffect(savedNotice) {
        savedNotice?.let {
            viewModel.saved.value = null
            snackbar.showSnackbar(context.getString(it))
        }
    }
    // View-once media cannot be captured by screenshots or screen recording.
    val activity = LocalActivity.current
    if (content?.viewOnce == true && activity != null) {
        DisposableEffect(Unit) {
            val already = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { if (!already) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
    }
    if (confirmSave && pointer != null) {
        ConfirmDialog(
            stringResource(R.string.chat_save),
            stringResource(R.string.chat_save_warning) + if (pointer.kind == AttachmentKind.FILE) "\n\n" + stringResource(R.string.chat_file_risk) else "",
            stringResource(R.string.chat_save), onDismiss = { confirmSave = false },
        ) { saver.launch(pointer.fileName) }
    }

    Screen(
        title = if (content?.viewOnce == true) stringResource(R.string.chat_view_once_notice) else pointer?.fileName.orEmpty(),
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (file != null && content?.viewOnce == false) {
                IconButton(onClick = { confirmSave = true }) { Icon(Icons.Filled.Save, stringResource(R.string.chat_save)) }
            }
        },
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            val current = file
            when {
                failure -> OutlinedButton(onClick = viewModel::retry) { Text(stringResource(R.string.chat_retry)) }
                current == null -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val state = message?.attachment
                    if (state != null && state.total > 0) {
                        CircularProgressIndicator(progress = { state.transferred.toFloat() / state.total })
                    } else {
                        CircularProgressIndicator()
                    }
                }
                pointer?.kind == AttachmentKind.IMAGE -> ZoomableImage(current, stringResource(R.string.chat_photo))
                pointer?.kind == AttachmentKind.VIDEO || pointer?.kind == AttachmentKind.AUDIO || pointer?.kind == AttachmentKind.VOICE -> Player(current)
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Text(pointer?.fileName.orEmpty(), color = Color.White)
                    Text(stringResource(R.string.chat_file_risk), color = Color.White, modifier = Modifier.padding(vertical = 16.dp))
                    OutlinedButton(onClick = { confirmSave = true }) { Text(stringResource(R.string.chat_save)) }
                }
            }
        }
    }
}

@Composable
private fun ZoomableImage(file: File, description: String) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    AsyncImage(
        file, description, contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize().transformable(transform)
            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
    )
}

@Composable
private fun Player(file: File) {
    val context = LocalContext.current
    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { player.pause() }
    AndroidView(factory = { PlayerView(it).apply { this.player = player } }, modifier = Modifier.fillMaxSize())
}
