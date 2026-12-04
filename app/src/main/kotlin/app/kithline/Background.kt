package app.kithline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.kithline.database.AppPreferences
import app.kithline.database.ChatRepository
import app.kithline.database.NotificationDetail
import app.kithline.database.RecordingRepository
import app.kithline.engine.CallPhase
import app.kithline.engine.EngineEvent
import app.kithline.engine.GroupCallPhase
import app.kithline.engine.KithlineEngine
import app.kithline.engine.previewOf
import app.kithline.model.ConversationKind
import app.kithline.network.NetworkFailure
import app.kithline.designsystem.CONNECTION_CHANNEL
import app.kithline.designsystem.R as DesignR
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val CHANNEL_MESSAGES = "messages"
private const val OLD_CHANNEL_CONNECTION = "connection"
private const val CONNECTION_ID = 7
private const val SYNC_WORK = "sync"
private const val BACKGROUND_GRACE_MS = 30_000L
const val EXTRA_CONVERSATION = "conversation"

/** What the user is looking at, so that no notification is raised for it. */
@Singleton
class ForegroundState @Inject constructor() {
    val visible = MutableStateFlow(false)

    @Volatile
    var openConversation: String? = null
}

/**
 * Decides when to hold the connection: while the app is on screen, during a call, or always if the
 * user chose to stay connected. Otherwise a periodic job collects what has queued up.
 */
@Singleton
class ConnectionController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: KithlineEngine,
    private val preferences: AppPreferences,
    private val repository: ChatRepository,
    private val recordings: RecordingRepository,
    private val foreground: ForegroundState,
    private val notifier: Notifier,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var wifiOnly = false

    @OptIn(FlowPreview::class)
    fun start() {
        notifier.createChannels()
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    foreground.visible.value = true
                    scope.launch { updateService() }
                }

                override fun onStop(owner: LifecycleOwner) {
                    foreground.visible.value = false
                }
            },
        )
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        engine.transfers.networkAllowed = {
            !wifiOnly || connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        }
        connectivity.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch(Dispatchers.IO) { if (engine.account != null) engine.transfers.resumePending() }
                }
            },
        )
        scope.launch(Dispatchers.IO) {
            // Decrypted copies from an earlier run have no business surviving it.
            engine.transfers.clearTemporary()
            recordings.applyRetention(preferences.current().recordingRetentionDays)
        }
        scope.launch {
            preferences.settings.collectLatest {
                val relaxed = wifiOnly && !it.wifiOnlyTransfers
                wifiOnly = it.wifiOnlyTransfers
                if (relaxed) scope.launch(Dispatchers.IO) { engine.transfers.resumePending() }
            }
        }
        scope.launch {
            combine(
                repository.accountId(),
                foreground.visible,
                preferences.settings.map { it.stayConnected }.distinctUntilChanged(),
                combine(engine.calls.state, engine.groupCalls.state) { _, _ -> engine.calls.busy || engine.groupCalls.busy }
                    .distinctUntilChanged(),
            ) { account, visible, stay, inCall -> account != null && (visible || stay || inCall) }
                .debounce { if (it) 0 else BACKGROUND_GRACE_MS }
                .distinctUntilChanged()
                .collectLatest { connect -> if (connect) engine.run() }
        }
        scope.launch {
            combine(repository.accountId(), preferences.settings.map { it.stayConnected }) { a, s -> a != null && s }
                .distinctUntilChanged()
                .collectLatest { updateService() }
        }
        scope.launch {
            engine.events.collect { event ->
                when (event) {
                    is EngineEvent.MessageArrived -> notifier.message(event.conversationId, event.messageId)
                    EngineEvent.Revoked -> preferences.update { app.kithline.database.AppSettings() }
                    else -> Unit
                }
            }
        }
        scope.launch {
            var ringing: String? = null
            engine.calls.state.collect { call ->
                if (call?.phase == CallPhase.INCOMING) ringing = call.callId
                if (call != null && call.callId == ringing && call.phase == CallPhase.ENDED) {
                    if (call.connectedAt == 0L && call.endReason != app.kithline.model.HangupReason.DECLINED) notifier.missedCall(call.peerId)
                    ringing = null
                }
            }
        }
        scope.launch {
            var ringing: String? = null
            engine.groupCalls.state.collect { call ->
                if (call?.phase == GroupCallPhase.INCOMING) ringing = call.callId
                if (call != null && call.callId == ringing && call.phase == GroupCallPhase.ENDED) {
                    if (call.connectedAt == 0L && call.endReason != app.kithline.model.HangupReason.DECLINED) notifier.missedCall(call.groupId)
                    ringing = null
                }
            }
        }
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SYNC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build(),
        )
    }

    private suspend fun updateService() {
        val wanted = preferences.current().stayConnected && repository.accountId().first() != null
        val intent = Intent(context, ConnectionService::class.java)
        if (wanted) {
            // Android allows this only while the app is visible; otherwise it starts at the next opening.
            if (foreground.visible.value) runCatching { ContextCompat.startForegroundService(context, intent) }
        } else {
            context.stopService(intent)
        }
    }
}

@AndroidEntryPoint
class ConnectionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CONNECTION_CHANNEL)
            .setSmallIcon(DesignR.drawable.ic_kithline_mark)
            .setContentTitle(getString(R.string.notify_connection_title))
            .setContentText(getString(R.string.notify_connection_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val started = runCatching { ServiceCompat.startForeground(this, CONNECTION_ID, notification, type) }.isSuccess
        if (!started) stopSelf()
        return START_STICKY
    }
}

/**
 * Reconnects after the phone restarts or the app is updated, if the user asked to stay connected.
 * Without this nothing would ring until the app was next opened.
 */
@AndroidEntryPoint
class RestartReceiver : BroadcastReceiver() {
    @Inject lateinit var preferences: AppPreferences
    @Inject lateinit var repository: ChatRepository

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (preferences.current().stayConnected && repository.accountId().first() != null) {
                    runCatching { ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java)) }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

@Singleton
class Notifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: KithlineEngine,
    private val preferences: AppPreferences,
    private val foreground: ForegroundState,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannels() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MESSAGES, context.getString(R.string.notify_channel_messages), NotificationManager.IMPORTANCE_HIGH),
        )
        // "Low" is silent. "Minimum" is not allowed for a running service: Android answers it with a
        // louder notice of its own.
        val connection = NotificationChannel(CONNECTION_CHANNEL, context.getString(R.string.notify_channel_connection), NotificationManager.IMPORTANCE_LOW)
        connection.setSound(null, null)
        connection.enableVibration(false)
        connection.setShowBadge(false)
        connection.lockscreenVisibility = android.app.Notification.VISIBILITY_SECRET
        manager.createNotificationChannel(connection)
        manager.deleteNotificationChannel(OLD_CHANNEL_CONNECTION)
    }

    private fun allowed() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun open(conversationId: String): PendingIntent = PendingIntent.getActivity(
        context, conversationId.hashCode(),
        Intent(context, MainActivity::class.java).putExtra(EXTRA_CONVERSATION, conversationId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Notification content is built on the device after decryption; nothing passes through a push service. */
    private suspend fun post(conversationId: String, text: String?, fallback: Int) {
        if (!allowed()) return
        val detail = preferences.current().notificationDetail
        val conversation = engine.chats.conversation(conversationId)
        val name = if (conversation?.kind == ConversationKind.GROUP) conversation.title else engine.chats.contact(conversationId)?.name
        val builder = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(DesignR.drawable.ic_kithline_mark)
            .setContentTitle(if (detail == NotificationDetail.HIDDEN) context.getString(R.string.app_name) else name)
            .setContentText(if (detail == NotificationDetail.FULL && text != null) text else context.getString(fallback))
            .setContentIntent(open(conversationId))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
        manager.notify(conversationId, 1, builder.build())
    }

    suspend fun message(conversationId: String, messageId: String) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (foreground.visible.value && foreground.openConversation == conversationId) return@withContext
        if (engine.chats.conversation(conversationId)?.muted == true) return@withContext
        val message = engine.chats.message(conversationId, messageId) ?: return@withContext
        val preview = previewOf(message.content)
        // In a group, say who wrote it.
        val text = if (message.senderId == conversationId) preview else "${engine.chats.contact(message.senderId)?.name.orEmpty()}: $preview"
        post(conversationId, text, R.string.notify_new_message)
    }

    suspend fun missedCall(peerId: String) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        post(peerId, null, R.string.notify_missed_call)
    }

    fun clear(conversationId: String) = manager.cancel(conversationId, 1)
}

/** Collects queued messages while the app is closed. */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val engine: KithlineEngine,
    private val recordings: RecordingRepository,
    private val preferences: AppPreferences,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try {
            recordings.applyRetention(preferences.current().recordingRetentionDays)
            if (engine.account != null) {
                engine.syncOnce()
                engine.maintain()
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: NetworkFailure) {
            Result.retry()
        } catch (_: Exception) {
            Result.failure()
        }
    }
}
