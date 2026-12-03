package app.kithline.feature.calls

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.StopScreenShare
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.RecordingRed
import app.kithline.designsystem.duration
import app.kithline.engine.CallPhase
import app.kithline.engine.CallState
import app.kithline.engine.KithlineEngine
import app.kithline.engine.RecordingStatus
import app.kithline.model.HangupReason
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CallViewModel @Inject constructor(
    private val engine: KithlineEngine,
    val webRtc: WebRtcCalls,
    private val router: AudioRouter,
) : ViewModel() {
    val state = engine.calls.state
    val media = webRtc.active
    val routes = router.routes
    val groupState = engine.groupCalls.state
    val groupMedia = webRtc.group
    val groupLocalVideo = webRtc.groupLocalVideo

    /** The title of the group being called, and a name for everyone in it. */
    val groupNames = engine.groupCalls.state.map { it?.groupId }.distinctUntilChanged()
        .map { id ->
            if (id == null) return@map "" to emptyMap<String, String>()
            val members = engine.groups.get(id)?.members.orEmpty()
            val names = members.associate { it.accountId to (engine.chats.contact(it.accountId)?.name ?: it.name.orEmpty()) }
            engine.chats.conversation(id)?.title.orEmpty() to names
        }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, "" to emptyMap())

    /** True between asking to start a call and the engine reporting it, so the screen does not close early. */
    @Volatile
    var starting = false

    val peerName = engine.calls.state.map { it?.peerId }.distinctUntilChanged()
        .map { peer -> peer?.let { engine.chats.contact(it)?.name }.orEmpty() }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    val localVideo = media.flatMapLatest { it?.localVideo ?: flowOf(null) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val remoteVideo = media.flatMapLatest { it?.remoteVideo ?: flowOf(null) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val sharing = media.flatMapLatest { it?.sharingScreen ?: flowOf(false) }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val quality = media.flatMapLatest { active ->
        flow {
            while (active != null) {
                emit(runCatching { active.quality() }.getOrNull())
                delay(3_000)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(1000), null)

    /** Calls a contact, or everyone in a group, depending on what [target] names. */
    fun startCall(target: String, video: Boolean, onFailure: () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (engine.groups.get(target) != null) engine.groupCalls.start(target, video) else engine.calls.start(target, video)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onFailure()
            } finally {
                starting = false
            }
        }
    }

    private fun act(block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) { runCatching { block() } }
    }

    private val inGroup get() = engine.groupCalls.state.value != null

    fun hangUp() = act { if (inGroup) engine.groupCalls.hangUp() else engine.calls.hangUp() }
    fun microphone(on: Boolean) = act { if (inGroup) engine.groupCalls.setMicrophone(on) else engine.calls.setMicrophone(on) }
    fun camera(on: Boolean) = act { if (inGroup) engine.groupCalls.setCamera(on) else engine.calls.setCamera(on) }
    fun switchCamera() {
        (media.value ?: groupMedia.value.values.firstOrNull())?.switchCamera()
    }
    fun route(route: AudioRoute) = router.select(route)
    fun requestRecording() = act {
        if (inGroup) engine.groupCalls.requestRecording(lawNoticeAccepted = true) else engine.calls.requestRecording(lawNoticeAccepted = true)
    }
    fun answerRecording(accept: Boolean) = act {
        if (inGroup) {
            engine.groupCalls.answerRecordingRequest(accept, lawNoticeAccepted = accept)
        } else {
            engine.calls.answerRecordingRequest(accept, lawNoticeAccepted = accept)
        }
    }
    fun revokeRecording() = act { if (inGroup) engine.groupCalls.revokeRecording() else engine.calls.revokeRecording() }
}

@Composable
internal fun VideoView(track: VideoTrack, webRtc: WebRtcCalls, mirror: Boolean, overlay: Boolean, modifier: Modifier) {
    var renderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceViewRenderer(context).apply {
                init(webRtc.egl.eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                setEnableHardwareScaler(true)
                setZOrderMediaOverlay(overlay)
                renderer = this
            }
        },
        update = { it.setMirror(mirror) },
        onRelease = {
            renderer = null
            it.release()
        },
    )
    val target = renderer
    DisposableEffect(track, target) {
        if (target != null) runCatching { track.addSink(target) }
        onDispose { if (target != null) runCatching { track.removeSink(target) } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CallScreen(
    viewModel: CallViewModel,
    compact: Boolean,
    onAnswer: () -> Unit,
    onShareScreen: () -> Unit,
    onStopSharing: () -> Unit,
    onClose: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val name by viewModel.peerName.collectAsStateWithLifecycle()
    val local by viewModel.localVideo.collectAsStateWithLifecycle()
    val remote by viewModel.remoteVideo.collectAsStateWithLifecycle()
    val sharing by viewModel.sharing.collectAsStateWithLifecycle()
    val routes by viewModel.routes.collectAsStateWithLifecycle()
    val quality by viewModel.quality.collectAsStateWithLifecycle()
    var recordDialog by rememberSaveable { mutableStateOf(false) }
    val call = state

    Surface(Modifier.fillMaxSize(), color = Color(0xFF121017), contentColor = Color.White) {
        if (call == null) return@Surface
        val live = call.phase == CallPhase.CONNECTED || call.phase == CallPhase.RECONNECTING
        val remoteTrack = remote
        Box(Modifier.fillMaxSize()) {
            if (call.video && remoteTrack != null && live && call.peerCameraOn) {
                VideoView(remoteTrack, viewModel.webRtc, mirror = false, overlay = false, modifier = Modifier.fillMaxSize())
            }
            if (compact) {
                RecordingIndicator(call, compact = true, onStop = {})
                return@Surface
            }
            BackHandler(enabled = call.phase == CallPhase.ENDED) { onClose() }
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                RecordingIndicator(call, compact = false, onStop = viewModel::revokeRecording)
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!(call.video && live && call.peerCameraOn)) Avatar(name, call.peerId, 96.dp)
                    Text(name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    Status(call)
                    Text(stringResource(R.string.call_encrypted), style = MaterialTheme.typography.labelMedium)
                    call.securityCode?.let { Text(stringResource(R.string.call_code, it), textAlign = TextAlign.Center) }
                    if (live && !call.peerMicrophoneOn) Text(stringResource(R.string.call_peer_muted))
                    if (live && call.video && !call.peerCameraOn) Text(stringResource(R.string.call_peer_camera_off))
                    quality?.takeIf { live }?.let {
                        Text(
                            stringResource(
                                R.string.call_quality,
                                stringResource(if (it.relayed) R.string.call_relayed else R.string.call_direct),
                                it.kilobitsPerSecond.toInt(), it.packetLossPercent, it.jitterMillis,
                            ),
                            style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                        )
                    }
                }
                val localTrack = local
                if (call.video && localTrack != null && call.cameraOn && !sharing && call.phase != CallPhase.ENDED) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterEnd) {
                        VideoView(
                            localTrack, viewModel.webRtc, mirror = true, overlay = true,
                            modifier = Modifier.width(96.dp).aspectRatio(3f / 4f).clip(RoundedCornerShape(12.dp)),
                        )
                    }
                }
                FlowRow(
                    Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (call.phase) {
                        CallPhase.INCOMING -> {
                            CallButton(Icons.Filled.CallEnd, stringResource(R.string.call_decline), RecordingRed, viewModel::hangUp)
                            CallButton(Icons.Filled.Call, stringResource(R.string.call_answer), Color(0xFF2E7D32), onAnswer)
                        }
                        CallPhase.ENDED -> CallButton(Icons.Filled.CallEnd, stringResource(R.string.call_ended), Color.DarkGray, onClose)
                        else -> {
                            CallButton(
                                if (call.microphoneOn) Icons.Filled.Mic else Icons.Filled.MicOff,
                                stringResource(if (call.microphoneOn) R.string.call_mute else R.string.call_unmute),
                                toggled(!call.microphoneOn),
                            ) { viewModel.microphone(!call.microphoneOn) }
                            RouteButton(routes, viewModel::route)
                            if (call.video) {
                                CallButton(
                                    if (call.cameraOn) Icons.Filled.Videocam else Icons.Filled.VideocamOff,
                                    stringResource(if (call.cameraOn) R.string.call_camera_off else R.string.call_camera_on),
                                    toggled(!call.cameraOn),
                                ) { viewModel.camera(!call.cameraOn) }
                                CallButton(Icons.Filled.Cameraswitch, stringResource(R.string.call_switch_camera), toggled(false), viewModel::switchCamera)
                                if (live) {
                                    CallButton(
                                        if (sharing) Icons.Filled.StopScreenShare else Icons.Filled.ScreenShare,
                                        stringResource(if (sharing) R.string.call_stop_sharing else R.string.call_share_screen),
                                        toggled(sharing), if (sharing) onStopSharing else onShareScreen,
                                    )
                                }
                            }
                            if (call.phase == CallPhase.CONNECTED || call.recording != RecordingStatus.Off) {
                                val idle = call.recording == RecordingStatus.Off
                                CallButton(
                                    Icons.Filled.FiberManualRecord,
                                    stringResource(if (idle) R.string.call_record else R.string.call_stop_record),
                                    if (idle) toggled(false) else RecordingRed,
                                ) { if (idle) recordDialog = true else viewModel.revokeRecording() }
                            }
                            CallButton(Icons.Filled.CallEnd, stringResource(R.string.call_hang_up), RecordingRed, viewModel::hangUp)
                        }
                    }
                }
            }
        }

        if (recordDialog && call.recording == RecordingStatus.Off) {
            ConsentDialog(
                title = stringResource(R.string.call_record_title),
                body = stringResource(R.string.call_record_body),
                confirm = stringResource(R.string.call_record_request),
                dismiss = stringResource(app.kithline.designsystem.R.string.ds_cancel),
                onDismiss = { recordDialog = false },
            ) {
                recordDialog = false
                viewModel.requestRecording()
            }
        }
        if (call.recording is RecordingStatus.AwaitingMe) {
            ConsentDialog(
                title = stringResource(R.string.call_record_ask_title, name),
                body = stringResource(R.string.call_record_ask_body),
                confirm = stringResource(R.string.call_record_allow),
                dismiss = stringResource(R.string.call_record_refuse),
                onDismiss = { viewModel.answerRecording(false) },
            ) { viewModel.answerRecording(true) }
        }
    }
}

internal fun toggled(on: Boolean) = if (on) Color(0xFF6D5BB5) else Color(0xFF3A3644)

/** A permanent, unmistakable indicator for as long as anything is being recorded. */
@Composable
private fun RecordingIndicator(call: CallState, compact: Boolean, onStop: () -> Unit) {
    val text = when (val recording = call.recording) {
        is RecordingStatus.Active -> stringResource(if (recording.byMe) R.string.call_record_active_me else R.string.call_record_active_peer)
        is RecordingStatus.AwaitingPeer -> stringResource(R.string.call_record_waiting)
        is RecordingStatus.Agreed -> stringResource(R.string.call_record_agreed)
        else -> return
    }
    val active = call.recording is RecordingStatus.Active
    Row(
        Modifier.fillMaxWidth().background(if (active) RecordingRed else Color(0xFF3A3644)).padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Assertive },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Filled.FiberManualRecord, null, tint = Color.White, modifier = Modifier.size(14.dp))
        Text(text, color = Color.White, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        if (!compact) TextButton(onClick = onStop) { Text(stringResource(R.string.call_record_withdraw), color = Color.White) }
    }
}

@Composable
private fun Status(call: CallState) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(call.phase) {
        while (call.phase == CallPhase.CONNECTED) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val text = when (call.phase) {
        CallPhase.DIALING -> stringResource(R.string.call_dialing)
        CallPhase.RINGING -> stringResource(R.string.call_ringing)
        CallPhase.INCOMING -> stringResource(if (call.video) R.string.call_incoming_video else R.string.call_incoming_audio)
        CallPhase.CONNECTING -> stringResource(R.string.call_connecting)
        CallPhase.CONNECTED -> duration((now - call.connectedAt).coerceAtLeast(0))
        CallPhase.RECONNECTING -> stringResource(R.string.call_reconnecting)
        CallPhase.ENDED -> stringResource(
            when (call.endReason) {
                HangupReason.DECLINED -> R.string.call_end_declined
                HangupReason.BUSY -> R.string.call_end_busy
                HangupReason.TIMEOUT -> R.string.call_end_timeout
                HangupReason.FAILED -> R.string.call_end_failed
                HangupReason.SECURITY -> R.string.call_end_security
                else -> R.string.call_ended
            },
        )
    }
    Text(text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
}

@Composable
internal fun CallButton(icon: ImageVector, label: String, color: Color, onClick: () -> Unit) {
    FilledIconButton(
        onClick = onClick,
        shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = color, contentColor = Color.White),
        modifier = Modifier.size(60.dp),
    ) { Icon(icon, contentDescription = label) }
}

@Composable
internal fun RouteButton(routes: AudioRoutes, onSelect: (AudioRoute) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun icon(route: AudioRoute) = when (route) {
        AudioRoute.EARPIECE -> Icons.Filled.Hearing
        AudioRoute.SPEAKER -> Icons.Filled.VolumeUp
        AudioRoute.BLUETOOTH -> Icons.Filled.Bluetooth
        AudioRoute.WIRED -> Icons.Filled.Headset
    }
    fun label(route: AudioRoute) = when (route) {
        AudioRoute.EARPIECE -> R.string.call_route_earpiece
        AudioRoute.SPEAKER -> R.string.call_route_speaker
        AudioRoute.BLUETOOTH -> R.string.call_route_bluetooth
        AudioRoute.WIRED -> R.string.call_route_wired
    }
    Box {
        CallButton(icon(routes.current), stringResource(R.string.call_audio_route), toggled(routes.current == AudioRoute.SPEAKER)) { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            routes.available.forEach { route ->
                DropdownMenuItem(
                    text = { Text(stringResource(label(route))) },
                    leadingIcon = { Icon(icon(route), null) },
                    onClick = {
                        open = false
                        onSelect(route)
                    },
                )
            }
        }
    }
}

/** Recording cannot be requested or allowed without confirming the legal notice. */
@Composable
internal fun ConsentDialog(title: String, body: String, confirm: String, dismiss: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    var accepted by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(body)
                Row(
                    Modifier.toggleable(value = accepted, role = Role.Checkbox, onValueChange = { accepted = it }),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(accepted, onCheckedChange = null)
                    Text(stringResource(R.string.call_record_law), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm, enabled = accepted) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismiss) } },
    )
}
