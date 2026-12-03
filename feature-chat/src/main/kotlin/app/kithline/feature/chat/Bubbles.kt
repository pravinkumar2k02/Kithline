package app.kithline.feature.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kithline.common.fromBase64
import app.kithline.designsystem.duration
import app.kithline.designsystem.fileSize
import app.kithline.designsystem.shortTime
import app.kithline.model.AttachmentKind
import app.kithline.model.Content
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.SystemEvent
import app.kithline.model.TransferStatus
import coil.compose.AsyncImage
import java.io.File

class BubbleActions(
    val select: () -> Unit,
    val open: () -> Unit,
    val loadPreview: () -> Unit,
    val download: () -> Unit,
    val pause: () -> Unit,
    val cancel: () -> Unit,
    val play: () -> Unit,
    val speed: () -> Unit,
    val retry: () -> Unit,
)

/** What happened to a group. [name] turns an account id into the name to show. */
@Composable
private fun groupText(detail: String, name: (String) -> String): String {
    val kind = detail.substringBefore('|')
    val value = detail.substringAfter('|', "")
    return when (kind) {
        "created" -> stringResource(R.string.chat_group_created)
        "invited" -> stringResource(R.string.chat_group_invited, name(value))
        "added" -> stringResource(R.string.chat_group_added, name(value))
        "removed" -> stringResource(R.string.chat_group_removed, name(value))
        "left" -> stringResource(R.string.chat_group_left, name(value))
        "youLeft" -> stringResource(R.string.chat_group_you_left)
        "youRemoved" -> stringResource(R.string.chat_group_you_removed, name(value))
        "renamed" -> stringResource(R.string.chat_group_renamed, value)
        "admin" -> stringResource(R.string.chat_group_admin, name(value))
        "notAdmin" -> stringResource(R.string.chat_group_not_admin, name(value))
        else -> stringResource(R.string.chat_sys_group)
    }
}

@Composable
fun systemText(message: Message, name: (String) -> String): String {
    val detail = message.systemDetail.orEmpty()
    return when (message.system) {
        SystemEvent.KEY_CHANGED -> stringResource(R.string.chat_sys_key_changed)
        SystemEvent.DECRYPTION_FAILED -> stringResource(R.string.chat_sys_decrypt_failed)
        SystemEvent.TIMER_CHANGED -> {
            val seconds = detail.toLongOrNull() ?: 0
            if (seconds == 0L) {
                stringResource(R.string.chat_sys_timer_off)
            } else {
                stringResource(R.string.chat_sys_timer_on, android.text.format.DateUtils.formatElapsedTime(seconds))
            }
        }
        SystemEvent.CALL_MISSED -> stringResource(if (detail == "video") R.string.chat_sys_missed_video else R.string.chat_sys_missed_audio)
        SystemEvent.CALL_COMPLETED -> {
            val parts = detail.split(':')
            stringResource(
                if (parts.firstOrNull() == "video") R.string.chat_sys_call_video else R.string.chat_sys_call_audio,
                duration((parts.getOrNull(1)?.toLongOrNull() ?: 0) * 1000),
            )
        }
        SystemEvent.CALL_REJECTED_INSECURE -> stringResource(R.string.chat_sys_call_rejected)
        SystemEvent.RECORDING_STARTED -> stringResource(
            if (detail == "me") R.string.chat_sys_rec_started_me else R.string.chat_sys_rec_started_peer, shortTime(message.sentAt),
        )
        SystemEvent.RECORDING_STOPPED -> stringResource(R.string.chat_sys_rec_stopped, shortTime(message.sentAt))
        SystemEvent.NEW_DEVICE -> stringResource(R.string.chat_sys_new_device)
        SystemEvent.GROUP_CHANGED -> groupText(detail, name)
        null -> ""
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MessageRow(
    message: Message,
    /** Turns an account id into the name to show. */
    name: (String) -> String,
    /** In a group each incoming message says who wrote it. */
    showSender: Boolean,
    preview: File?,
    playback: Playback?,
    actions: BubbleActions,
) {
    if (message.system != null) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp),
                modifier = Modifier.combinedClickable(onClick = {}, onLongClick = actions.select),
            ) {
                Text(
                    systemText(message, name), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
        return
    }
    val outgoing = message.outgoing
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        contentAlignment = if (outgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Column(horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            Surface(
                color = if (outgoing) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(
                    topStart = 18.dp, topEnd = 18.dp,
                    bottomStart = if (outgoing) 18.dp else 4.dp, bottomEnd = if (outgoing) 4.dp else 18.dp,
                ),
                modifier = Modifier.widthIn(max = 320.dp).combinedClickable(
                    onClick = { if (message.content is Content.File) actions.open() },
                    onLongClick = actions.select,
                ),
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (showSender && !outgoing) {
                        Text(name(message.senderId), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Body(message, name, preview, playback, actions)
                    Footer(message)
                }
            }
            if (message.reactions.isNotEmpty()) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), shadowElevation = 1.dp) {
                    Text(message.reactions.values.joinToString(" "), Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                }
            }
        }
    }
}

@Composable
private fun Body(message: Message, name: (String) -> String, preview: File?, playback: Playback?, actions: BubbleActions) {
    val content = message.content
    if (message.deleted || content == null) {
        Text(stringResource(R.string.chat_deleted), fontStyle = FontStyle.Italic)
        return
    }
    val reply = when (content) {
        is Content.Text -> content.replyTo
        is Content.File -> content.replyTo
        else -> null
    }
    val forwarded = (content as? Content.Text)?.forwarded == true || (content as? Content.File)?.forwarded == true
    if (forwarded) Text(stringResource(R.string.chat_forwarded), style = MaterialTheme.typography.labelSmall, fontStyle = FontStyle.Italic)
    if (reply != null) {
        Column(
            Modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)).padding(8.dp),
        ) {
            Text(
                name(reply.authorId),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
            )
            Text(reply.excerpt, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
    }
    when (content) {
        is Content.Text -> Text(content.text)
        is Content.File -> {
            FileBody(message, content, preview, playback, actions)
            if (content.caption.isNotEmpty()) Text(content.caption)
        }
        else -> Unit
    }
}

@Composable
private fun FileBody(message: Message, content: Content.File, preview: File?, playback: Playback?, actions: BubbleActions) {
    val pointer = content.attachment
    val state = message.attachment
    if (content.viewOnce) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Filled.LocalFireDepartment, null)
            Text(
                stringResource(
                    when {
                        message.viewed -> R.string.chat_view_once_viewed
                        message.outgoing -> R.string.chat_view_once_sent
                        else -> R.string.chat_view_once_open
                    },
                ),
            )
        }
        if (state != null) Transfer(message, actions)
        return
    }
    when (pointer.kind) {
        AttachmentKind.IMAGE, AttachmentKind.VIDEO -> {
            LaunchedEffect(message.id, state?.previewPath) { actions.loadPreview() }
            // The small thumbnail travels inside the message, so scrolling downloads nothing.
            val thumbnail = remember(pointer.thumbnail) {
                pointer.thumbnail?.let { encoded ->
                    runCatching { encoded.fromBase64().let { BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull()?.asImageBitmap()
                }
            }
            val ratio = if (pointer.width > 0 && pointer.height > 0) pointer.width.toFloat() / pointer.height else 4f / 3f
            val height = (240 / ratio.coerceIn(0.6f, 2f)).dp
            val description = stringResource(if (pointer.kind == AttachmentKind.IMAGE) R.string.chat_photo else R.string.chat_video)
            Box(Modifier.width(240.dp).height(height).clip(RoundedCornerShape(12.dp)).background(Color.DarkGray), contentAlignment = Alignment.Center) {
                if (preview != null) {
                    AsyncImage(preview, description, contentScale = ContentScale.Crop, modifier = Modifier.width(240.dp).height(height))
                } else if (thumbnail != null) {
                    Image(thumbnail, description, contentScale = ContentScale.Crop, modifier = Modifier.width(240.dp).height(height))
                } else {
                    Text(description, color = Color.White)
                }
                if (pointer.kind == AttachmentKind.VIDEO) {
                    Icon(Icons.Filled.PlayArrow, stringResource(R.string.chat_play), tint = Color.White, modifier = Modifier.size(48.dp))
                }
            }
        }
        AttachmentKind.VOICE, AttachmentKind.AUDIO -> {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                IconButton(onClick = actions.play) {
                    Icon(if (playback?.playing == true) Icons.Filled.Pause else Icons.Filled.PlayArrow, stringResource(R.string.chat_play))
                }
                val total = if (playback != null && playback.duration > 0) playback.duration else pointer.durationMs
                val progress = if (playback != null && total > 0) playback.position.toFloat() / total else 0f
                Waveform(pointer.waveform, progress, Modifier.width(140.dp).height(32.dp))
                Column {
                    Text(duration(if (playback != null) playback.position else pointer.durationMs), style = MaterialTheme.typography.labelSmall)
                    if (playback != null) {
                        TextButton(onClick = actions.speed) {
                            Text(stringResource(R.string.chat_speed, playback.speed.toString().removeSuffix(".0")))
                        }
                    }
                }
            }
        }
        AttachmentKind.FILE -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null)
            Column {
                Text(pointer.fileName, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(fileSize(pointer.size), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (state != null) Transfer(message, actions)
}

@Composable
private fun Waveform(encoded: String?, progress: Float, modifier: Modifier) {
    val bars = remember(encoded) { encoded?.let { runCatching { it.fromBase64() }.getOrNull() }?.takeIf { it.isNotEmpty() } ?: ByteArray(32) { 30 } }
    val played = MaterialTheme.colorScheme.primary
    val rest = LocalContentColor.current.copy(alpha = 0.35f)
    androidx.compose.foundation.Canvas(modifier) {
        val step = size.width / bars.size
        bars.forEachIndexed { index, value ->
            val barHeight = (size.height * (value.toInt().coerceIn(0, 100) / 100f)).coerceAtLeast(3f)
            drawRoundRect(
                color = if (index.toFloat() / bars.size < progress) played else rest,
                topLeft = androidx.compose.ui.geometry.Offset(index * step, (size.height - barHeight) / 2),
                size = androidx.compose.ui.geometry.Size(step * 0.6f, barHeight),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(step * 0.3f),
            )
        }
    }
}

@Composable
private fun Transfer(message: Message, actions: BubbleActions) {
    val state = message.attachment ?: return
    when (state.status) {
        TransferStatus.DONE -> Unit
        TransferStatus.IDLE -> TextButton(onClick = actions.download) {
            Icon(Icons.Filled.Download, null)
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.chat_download) + " · " + fileSize(state.total))
        }
        else -> Column {
            // Speed is measured between the progress updates that reach the screen.
            var lastBytes by remember { mutableLongStateOf(state.transferred) }
            var lastAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
            var rate by remember { mutableStateOf(0L) }
            LaunchedEffect(state.transferred) {
                val now = System.currentTimeMillis()
                if (now - lastAt >= 500) {
                    rate = ((state.transferred - lastBytes) * 1000 / (now - lastAt)).coerceAtLeast(0)
                    lastBytes = state.transferred
                    lastAt = now
                }
            }
            val running = state.status == TransferStatus.RUNNING || state.status == TransferStatus.QUEUED
            if (running && state.total > 0) {
                LinearProgressIndicator(progress = { state.transferred.toFloat() / state.total }, modifier = Modifier.width(220.dp))
            }
            Text(
                when (state.status) {
                    TransferStatus.PAUSED -> stringResource(R.string.chat_transfer_paused)
                    TransferStatus.FAILED -> stringResource(R.string.chat_transfer_failed)
                    TransferStatus.QUEUED -> stringResource(R.string.chat_transfer_waiting)
                    else -> stringResource(R.string.chat_transfer_progress, fileSize(state.transferred), fileSize(state.total), fileSize(rate))
                },
                style = MaterialTheme.typography.labelSmall,
            )
            Row {
                if (running) {
                    TextButton(onClick = actions.pause) { Text(stringResource(R.string.chat_pause)) }
                } else {
                    TextButton(onClick = actions.download) { Text(stringResource(R.string.chat_resume)) }
                }
                IconButton(onClick = actions.cancel) { Icon(Icons.Filled.Close, stringResource(R.string.chat_cancel_transfer)) }
            }
        }
    }
}

@Composable
private fun Footer(message: Message) {
    Row(Modifier.heightIn(min = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val small = Modifier.size(13.dp)
        if (message.starred) Icon(Icons.Filled.Star, stringResource(R.string.chat_starred_mark), small)
        if (message.expiresInSeconds > 0) Icon(Icons.Filled.Timer, stringResource(R.string.chat_expires), small)
        if (message.editHistory.isNotEmpty()) Text(stringResource(R.string.chat_edited), style = MaterialTheme.typography.labelSmall)
        Text(shortTime(message.sentAt), style = MaterialTheme.typography.labelSmall)
        if (message.outgoing && !message.deleted) {
            val (icon, label) = when (message.status) {
                MessageStatus.SENDING -> Icons.Filled.Schedule to R.string.chat_status_sending
                MessageStatus.SENT -> Icons.Filled.Check to R.string.chat_status_sent
                MessageStatus.DELIVERED -> Icons.Filled.DoneAll to R.string.chat_status_delivered
                MessageStatus.READ -> Icons.Filled.DoneAll to R.string.chat_status_read
                MessageStatus.FAILED -> Icons.Filled.Error to R.string.chat_status_failed
                MessageStatus.RECEIVED -> Icons.Filled.Check to R.string.chat_status_sent
            }
            val tint = when (message.status) {
                MessageStatus.READ -> MaterialTheme.colorScheme.tertiary
                MessageStatus.FAILED -> MaterialTheme.colorScheme.error
                else -> LocalContentColor.current
            }
            Icon(icon, stringResource(label), small, tint = tint)
        }
    }
}
