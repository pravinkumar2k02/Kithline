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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kithline.designsystem.Avatar
import app.kithline.designsystem.RecordingRed
import app.kithline.designsystem.duration
import app.kithline.engine.CallPhase
import app.kithline.engine.GroupCallPhase
import app.kithline.engine.GroupCallState
import app.kithline.engine.GroupRecording
import app.kithline.engine.Participant
import app.kithline.model.HangupReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import org.webrtc.VideoTrack
import app.kithline.designsystem.R as DesignR

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GroupCallScreen(viewModel: CallViewModel, onJoin: () -> Unit, onClose: () -> Unit) {
    val state by viewModel.groupState.collectAsStateWithLifecycle()
    val names by viewModel.groupNames.collectAsStateWithLifecycle()
    val connections by viewModel.groupMedia.collectAsStateWithLifecycle()
    val local by viewModel.groupLocalVideo.collectAsStateWithLifecycle()
    val routes by viewModel.routes.collectAsStateWithLifecycle()
    var recordDialog by rememberSaveable { mutableStateOf(false) }
    val call = state
    val title = names.first
    fun name(id: String) = names.second[id].orEmpty()

    Surface(Modifier.fillMaxSize(), color = Color(0xFF121017), contentColor = Color.White) {
        if (call == null) return@Surface
        BackHandler(enabled = call.phase == GroupCallPhase.ENDED) { onClose() }
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Indicator(call.recording, ::name, viewModel::revokeRecording)
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                GroupStatus(call, name(call.startedBy))
                Text(stringResource(R.string.call_group_encrypted), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
            }
            LazyVerticalGrid(GridCells.Fixed(2), Modifier.weight(1f).padding(horizontal = 8.dp)) {
                items(call.participants, key = { it.accountId }) { participant ->
                    val media = connections[participant.accountId]
                    val track by remember(media) { media?.remoteVideo ?: flowOf<VideoTrack?>(null) }.collectAsStateWithLifecycle(null)
                    Tile(participant, name(participant.accountId), call.video, track, viewModel)
                }
            }
            val mine = local
            if (call.video && mine != null && call.cameraOn && call.phase == GroupCallPhase.ACTIVE) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterEnd) {
                    VideoView(
                        mine, viewModel.webRtc, mirror = true, overlay = true,
                        modifier = Modifier.width(80.dp).aspectRatio(3f / 4f).clip(RoundedCornerShape(10.dp)),
                    )
                }
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (call.phase) {
                    GroupCallPhase.INCOMING -> {
                        CallButton(Icons.Filled.CallEnd, stringResource(R.string.call_decline), RecordingRed, viewModel::hangUp)
                        CallButton(Icons.Filled.Call, stringResource(R.string.call_group_join), Color(0xFF2E7D32), onJoin)
                    }
                    GroupCallPhase.ENDED -> CallButton(Icons.Filled.CallEnd, stringResource(R.string.call_ended), Color.DarkGray, onClose)
                    GroupCallPhase.ACTIVE -> {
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
                        }
                        val idle = call.recording == GroupRecording.Off
                        val everyone = call.participants.isNotEmpty() && call.participants.all { it.phase == CallPhase.CONNECTED }
                        if (everyone || !idle) {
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

        if (recordDialog && call.recording == GroupRecording.Off) {
            ConsentDialog(
                title = stringResource(R.string.call_record_title),
                body = stringResource(R.string.call_group_record_body),
                confirm = stringResource(R.string.call_record_request),
                dismiss = stringResource(DesignR.string.ds_cancel),
                onDismiss = { recordDialog = false },
            ) {
                recordDialog = false
                viewModel.requestRecording()
            }
        }
        (call.recording as? GroupRecording.AskedMe)?.let { asked ->
            ConsentDialog(
                title = stringResource(R.string.call_record_ask_title, name(asked.by)),
                body = stringResource(R.string.call_group_record_ask_body),
                confirm = stringResource(R.string.call_record_allow),
                dismiss = stringResource(R.string.call_record_refuse),
                onDismiss = { viewModel.answerRecording(false) },
            ) { viewModel.answerRecording(true) }
        }
    }
}

@Composable
private fun Tile(participant: Participant, name: String, video: Boolean, track: VideoTrack?, viewModel: CallViewModel) {
    val live = participant.phase == CallPhase.CONNECTED || participant.phase == CallPhase.RECONNECTING
    Column(
        Modifier.padding(6.dp).clip(RoundedCornerShape(16.dp)).background(Color(0xFF221F2B)).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (video && live && participant.cameraOn && track != null) {
            VideoView(track, viewModel.webRtc, mirror = false, overlay = false, modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f))
        } else {
            Avatar(name, participant.accountId, 64.dp)
        }
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val status = when {
            participant.phase == CallPhase.RECONNECTING -> stringResource(R.string.call_reconnecting)
            !live -> stringResource(R.string.call_connecting)
            !participant.microphoneOn -> stringResource(R.string.call_group_muted)
            else -> participant.securityCode?.let { stringResource(R.string.call_group_code, it) }.orEmpty()
        }
        Text(status, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun GroupStatus(call: GroupCallState, startedBy: String) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(call.phase) {
        while (call.phase == GroupCallPhase.ACTIVE) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val text = when (call.phase) {
        GroupCallPhase.INCOMING -> stringResource(R.string.call_group_incoming, startedBy)
        GroupCallPhase.ACTIVE -> if (call.participants.isEmpty() || call.connectedAt == 0L) {
            stringResource(R.string.call_group_waiting)
        } else {
            stringResource(R.string.call_group_with, call.participants.size) + " · " + duration((now - call.connectedAt).coerceAtLeast(0))
        }
        GroupCallPhase.ENDED -> stringResource(
            when (call.endReason) {
                HangupReason.TIMEOUT -> R.string.call_end_timeout
                HangupReason.SECURITY -> R.string.call_end_security
                HangupReason.FAILED -> R.string.call_end_failed
                else -> R.string.call_ended
            },
        )
    }
    Text(text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
}

/** A permanent, unmistakable indicator for as long as anything is being recorded. */
@Composable
private fun Indicator(recording: GroupRecording, name: (String) -> String, onStop: () -> Unit) {
    val text = when (recording) {
        is GroupRecording.Active -> if (recording.byMe) {
            stringResource(R.string.call_record_active_me)
        } else {
            stringResource(R.string.call_record_active_peer) + " (" + name(recording.by) + ")"
        }
        is GroupRecording.AskingOthers -> stringResource(R.string.call_record_waiting)
        is GroupRecording.Agreed -> stringResource(R.string.call_record_agreed)
        else -> return
    }
    val active = recording is GroupRecording.Active
    Row(
        Modifier.fillMaxWidth().background(if (active) RecordingRed else Color(0xFF3A3644)).padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Assertive },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Filled.FiberManualRecord, null, tint = Color.White, modifier = Modifier.size(14.dp))
        Text(text, color = Color.White, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        TextButton(onClick = onStop) { Text(stringResource(R.string.call_record_withdraw), color = Color.White) }
    }
}
