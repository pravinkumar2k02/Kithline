package app.kithline.feature.chat

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.kithline.designsystem.duration
import app.kithline.designsystem.rememberPermissionGate
import java.io.File

private val PILL = RoundedCornerShape(28.dp)

/** The writing area: text, attachments, the camera, and one button for voice or sending. */
@Composable
internal fun ComposerBar(composer: Composer, enabled: Boolean, nameOf: (String) -> String, viewModel: ChatViewModel) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var attachMenu by remember { mutableStateOf(false) }
    var viewOnce by rememberSaveable { mutableStateOf(false) }
    // Saved, because the system may rebuild this screen while the camera is in front.
    var photo by rememberSaveable { mutableStateOf<String?>(null) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { viewModel.attach(it, viewOnce) } }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { viewModel.attach(it, false) } }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        photo?.let { if (taken) viewModel.sendPhoto(it) else File(it).delete() }
        photo = null
    }
    val microphone = rememberPermissionGate(onDenied = { viewModel.notice.value = R.string.chat_mic_needed })
    val camera = rememberPermissionGate(onDenied = { viewModel.notice.value = R.string.chat_camera_needed })

    fun openCamera() = camera(listOf(Manifest.permission.CAMERA)) {
        val file = viewModel.newPhotoFile()
        photo = file.path
        try {
            takePhoto.launch(FileProvider.getUriForFile(context, context.packageName + ".camera", file))
        } catch (_: ActivityNotFoundException) {
            photo = null
            viewModel.notice.value = R.string.chat_no_camera
        }
    }

    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
        Column {
            val quoted = composer.editing ?: composer.replyTo
            if (quoted != null) {
                Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (composer.editing != null) {
                                stringResource(R.string.chat_editing)
                            } else {
                                stringResource(R.string.chat_replying, if (quoted.outgoing) stringResource(R.string.chat_you) else nameOf(quoted.senderId))
                            },
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                        )
                        Text(quoted.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = {
                        if (composer.editing != null) viewModel.edit(null) else viewModel.reply(null)
                    }) { Icon(Icons.Filled.Close, stringResource(R.string.chat_close)) }
                }
            }
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val recording = composer.recordingMillis
                if (recording != null) {
                    Surface(shape = PILL, color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                        Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { viewModel.finishVoice(send = false) }) { Icon(Icons.Filled.Delete, stringResource(R.string.chat_record_cancel)) }
                            Text(
                                stringResource(if (composer.holding) R.string.chat_recording_hold else R.string.chat_recording, duration(recording)),
                                Modifier.weight(1f).padding(end = 12.dp), color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                } else {
                    OutlinedTextField(
                        composer.text, viewModel::textChanged, placeholder = { Text(stringResource(R.string.chat_message_hint)) },
                        shape = PILL, modifier = Modifier.weight(1f), maxLines = 5, enabled = enabled,
                        leadingIcon = {
                            Box {
                                IconButton(onClick = { attachMenu = true }, enabled = enabled) { Icon(Icons.Filled.AttachFile, stringResource(R.string.chat_attach)) }
                                DropdownMenu(attachMenu, onDismissRequest = { attachMenu = false }) {
                                    fun media(once: Boolean) {
                                        attachMenu = false
                                        viewOnce = once
                                        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                                    }
                                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_camera)) }, onClick = {
                                        attachMenu = false
                                        openCamera()
                                    })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_media)) }, onClick = { media(false) })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_view_once)) }, onClick = { media(true) })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.chat_attach_file)) }, onClick = {
                                        attachMenu = false
                                        pickFile.launch(arrayOf("*/*"))
                                    })
                                }
                            }
                        },
                        trailingIcon = {
                            IconButton(onClick = { openCamera() }, enabled = enabled) { Icon(Icons.Filled.PhotoCamera, stringResource(R.string.chat_camera)) }
                        },
                    )
                }
                // One button in one place, so that a finger held on it stays on it while recording starts.
                val voice = composer.editing == null && (recording != null || composer.text.isBlank())
                val sendingVoice = recording != null && !composer.holding
                RoundButton(
                    icon = if (voice && !sendingVoice) Icons.Filled.Mic else Icons.AutoMirrored.Filled.Send,
                    description = stringResource(
                        when {
                            sendingVoice -> R.string.chat_record_stop
                            voice -> R.string.chat_record
                            else -> R.string.chat_send
                        },
                    ),
                    enabled = enabled && (voice || composer.text.isNotBlank()),
                    onTap = {
                        when {
                            sendingVoice -> viewModel.finishVoice(send = true)
                            voice -> microphone(listOf(Manifest.permission.RECORD_AUDIO)) { viewModel.startVoice(hold = false) }
                            else -> viewModel.send()
                        }
                    },
                    onHoldStart = {
                        val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        if (voice && recording == null && allowed) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            viewModel.startVoice(hold = true)
                            true
                        } else {
                            false
                        }
                    },
                    // Letting go sends; sliding away first discards.
                    onHoldEnd = { released -> viewModel.finishVoice(send = released) },
                )
            }
        }
    }
}

@Composable
private fun RoundButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onTap: () -> Unit,
    onHoldStart: () -> Boolean,
    onHoldEnd: (released: Boolean) -> Unit,
) {
    val tap by rememberUpdatedState(onTap)
    val holdStart by rememberUpdatedState(onHoldStart)
    val holdEnd by rememberUpdatedState(onHoldEnd)
    val usable by rememberUpdatedState(enabled)
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(56.dp).clip(CircleShape).background(if (enabled) colors.primary else colors.surfaceVariant)
            .semantics {
                role = Role.Button
                contentDescription = description
                if (!enabled) disabled()
                onClick {
                    if (usable) tap()
                    true
                }
            }
            .pointerInput(Unit) {
                var holding = false
                detectTapGestures(
                    onPress = {
                        holding = false
                        val released = tryAwaitRelease()
                        if (holding) {
                            holding = false
                            holdEnd(released)
                        }
                    },
                    onTap = { if (usable) tap() },
                    onLongPress = {
                        if (usable) {
                            holding = holdStart()
                            // A slow press on a button with nothing to hold is still a press.
                            if (!holding) tap()
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (enabled) colors.onPrimary else colors.onSurfaceVariant) }
}
