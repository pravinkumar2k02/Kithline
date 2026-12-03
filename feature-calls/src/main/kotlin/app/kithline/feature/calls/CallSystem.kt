package app.kithline.feature.calls

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.kithline.database.AppPreferences
import app.kithline.database.NotificationDetail
import app.kithline.engine.CallPhase
import app.kithline.engine.CallState
import app.kithline.engine.GroupCallPhase
import app.kithline.engine.KithlineEngine
import app.kithline.designsystem.R as DesignR
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val TAG = "KithlineCall"
private const val CHANNEL_INCOMING = "calls_incoming"
private const val CHANNEL_ONGOING = "calls_ongoing"
private const val INCOMING_ID = 41
private const val ONGOING_ID = 42

internal const val ACTION_HANG_UP = "app.kithline.call.HANG_UP"

private fun flags() = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

@Singleton
class CallNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: KithlineEngine,
    private val preferences: AppPreferences,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannels() {
        val incoming = NotificationChannel(CHANNEL_INCOMING, context.getString(R.string.call_channel_incoming), NotificationManager.IMPORTANCE_HIGH)
        incoming.setSound(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
        )
        incoming.enableVibration(true)
        incoming.vibrationPattern = longArrayOf(0, 800, 600, 800)
        manager.createNotificationChannel(incoming)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ONGOING, context.getString(R.string.call_channel_ongoing), NotificationManager.IMPORTANCE_LOW),
        )
    }

    @Volatile
    private var named: Pair<String, String>? = null

    /**
     * Looks up the caller's name, unless the user asked for notifications that reveal nothing.
     * Reads the database, so it must run off the main thread; [ongoing] uses what it found.
     */
    fun displayName(conversationId: String): String {
        val hidden = runBlocking { preferences.current().notificationDetail } == NotificationDetail.HIDDEN
        // A group is named by its title, a person by what the user calls them.
        val name = if (hidden) null else engine.chats.conversation(conversationId)?.title ?: engine.chats.contact(conversationId)?.name
        return (name ?: context.getString(R.string.call_someone)).also { named = conversationId to it }
    }

    private fun hangUpIntent(): PendingIntent = PendingIntent.getBroadcast(
        context, 1, Intent(context, CallActionReceiver::class.java).setAction(ACTION_HANG_UP), flags(),
    )

    /** [conversationId] is the caller, or the group being called. */
    fun showIncoming(conversationId: String, video: Boolean) {
        val show = PendingIntent.getActivity(context, 2, CallActivity.show(context), flags())
        val answer = PendingIntent.getActivity(context, 3, CallActivity.answer(context), flags())
        val caller = Person.Builder().setName(displayName(conversationId)).setImportant(true).build()
        val notification = NotificationCompat.Builder(context, CHANNEL_INCOMING)
            .setSmallIcon(DesignR.drawable.ic_kithline_mark)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, hangUpIntent(), answer))
            .setContentText(context.getString(if (video) R.string.call_incoming_video else R.string.call_incoming_audio))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setFullScreenIntent(show, true)
            .setContentIntent(show)
            .setOngoing(true)
            .build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        runCatching { manager.notify(INCOMING_ID, notification) }.onFailure {
            // Without the full-screen permission the call style is refused; post a plain notification.
            manager.notify(
                INCOMING_ID,
                NotificationCompat.Builder(context, CHANNEL_INCOMING).setSmallIcon(DesignR.drawable.ic_kithline_mark)
                    .setContentTitle(displayName(conversationId)).setContentIntent(show)
                    .addAction(0, context.getString(R.string.call_answer), answer)
                    .addAction(0, context.getString(R.string.call_decline), hangUpIntent())
                    .setOngoing(true).build(),
            )
        }
    }

    fun cancelIncoming() = manager.cancel(INCOMING_ID)

    fun ongoing(): Notification {
        val conversation = engine.calls.state.value?.peerId ?: engine.groupCalls.state.value?.groupId
        val show = PendingIntent.getActivity(context, 4, CallActivity.show(context), flags())
        return NotificationCompat.Builder(context, CHANNEL_ONGOING)
            .setSmallIcon(DesignR.drawable.ic_kithline_mark)
            .setContentTitle(named?.takeIf { it.first == conversation }?.second ?: context.getString(R.string.call_ongoing))
            .setContentText(context.getString(R.string.call_ongoing))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(show)
            .addAction(0, context.getString(R.string.call_hang_up), hangUpIntent())
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}

@AndroidEntryPoint
class CallActionReceiver : BroadcastReceiver() {
    @Inject lateinit var engine: KithlineEngine

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_HANG_UP) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                engine.calls.hangUp()
                engine.groupCalls.hangUp()
            } finally {
                pending.finish()
            }
        }
    }
}

/** Keeps the process, microphone and camera alive while a call is in progress. */
@AndroidEntryPoint
class CallService : Service() {
    @Inject lateinit var notifications: CallNotifications

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val video = intent?.getBooleanExtra(EXTRA_VIDEO, false) == true
        val sharing = intent?.getBooleanExtra(EXTRA_SHARING, false) == true
        var types = 0
        if (Build.VERSION.SDK_INT >= 30) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (video && ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
        }
        if (sharing && Build.VERSION.SDK_INT >= 29) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        val started = runCatching { ServiceCompat.startForeground(this, ONGOING_ID, notifications.ongoing(), types) }.isSuccess
        val waiting = onForeground
        onForeground = null
        starting = false
        val unwanted = stopRequested
        stopRequested = false
        if (started && !unwanted) waiting?.invoke() else stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        private const val EXTRA_VIDEO = "video"
        private const val EXTRA_SHARING = "sharing"

        @Volatile
        private var onForeground: (() -> Unit)? = null

        // Android kills the app if a foreground service is stopped before it has shown itself, so a
        // stop that arrives during start-up is remembered and carried out from inside the service.
        @Volatile
        private var starting = false

        @Volatile
        private var stopRequested = false

        /** Must be called while the app is visible, as Android requires for microphone and camera. */
        fun start(context: Context, video: Boolean, sharing: Boolean = false, then: (() -> Unit)? = null) {
            onForeground = then
            val intent = Intent(context, CallService::class.java).putExtra(EXTRA_VIDEO, video).putExtra(EXTRA_SHARING, sharing)
            starting = true
            stopRequested = false
            runCatching { ContextCompat.startForegroundService(context, intent) }.onFailure { starting = false }
        }

        fun stop(context: Context) {
            if (starting) stopRequested = true else context.stopService(Intent(context, CallService::class.java))
        }
    }
}

/** Reacts to the call state: ringing, audio routing, proximity sensor and network changes. */
@Singleton
class CallCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: KithlineEngine,
    private val webRtc: WebRtcCalls,
    private val dataLinks: WebRtcDataLinks,
    private val notifications: CallNotifications,
    private val router: AudioRouter,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var proximity: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var started = false

    /** Set by the app: while it is on screen, an incoming call opens the call screen directly. */
    @Volatile
    var appVisible: () -> Boolean = { false }

    fun start() {
        if (started) return
        started = true
        notifications.createChannels()
        engine.calls.platform = webRtc
        engine.groupCalls.platform = webRtc
        engine.peerFiles.links = dataLinks
        scope.launch {
            engine.calls.state.distinctUntilChangedBy { it?.let { s -> s.callId to s.phase } }.collectLatest { state ->
                // Phase and failure category only: no identifiers, addresses or session descriptions.
                state?.let { Log.i(TAG, "call ${it.phase}" + (it.endReason?.let { r -> " $r" } ?: "") + (it.failure?.let { f -> " ($f)" } ?: "")) }
                when (state?.phase) {
                    null -> releaseIfIdle()
                    CallPhase.INCOMING -> ring(state.peerId, state.video)
                    CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING -> {
                        notifications.cancelIncoming()
                        engage(state.peerId, state.video)
                    }
                    CallPhase.CONNECTED, CallPhase.RECONNECTING -> engage(state.peerId, state.video)
                    CallPhase.ENDED -> {
                        releaseIfIdle()
                        delay(2_500)
                        engine.calls.dismiss()
                    }
                }
            }
        }
        scope.launch {
            engine.groupCalls.state.distinctUntilChangedBy { it?.let { s -> s.callId to s.phase } }.collectLatest { state ->
                state?.let { Log.i(TAG, "group call ${it.phase}" + (it.endReason?.let { r -> " $r" } ?: "")) }
                when (state?.phase) {
                    null -> releaseIfIdle()
                    GroupCallPhase.INCOMING -> ring(state.groupId, state.video)
                    GroupCallPhase.ACTIVE -> {
                        notifications.cancelIncoming()
                        engage(state.groupId, state.video)
                    }
                    GroupCallPhase.ENDED -> {
                        releaseIfIdle()
                        delay(2_500)
                        engine.groupCalls.dismiss()
                    }
                }
            }
        }
    }

    private fun ring(conversationId: String, video: Boolean) {
        notifications.showIncoming(conversationId, video)
        if (appVisible()) runCatching { context.startActivity(CallActivity.show(context)) }
    }

    private fun engage(conversationId: String, video: Boolean) {
        notifications.displayName(conversationId)
        router.begin(video)
        if (!video && proximity == null) {
            val power = context.getSystemService(PowerManager::class.java)
            if (power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximity = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "kithline:call").apply { acquire(4 * 60 * 60 * 1000L) }
            }
        }
        if (networkCallback == null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                private var current: Network? = null
                override fun onAvailable(network: Network) {
                    val previous = current
                    current = network
                    if (previous != null && previous != network) {
                        scope.launch {
                            engine.calls.onNetworkChanged()
                            engine.groupCalls.onNetworkChanged()
                        }
                    }
                }
            }
            context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }
    }

    /** A call of one kind going quiet must not take the audio away from a call of the other. */
    private fun releaseIfIdle() {
        if (engine.calls.busy || engine.groupCalls.busy) return
        notifications.cancelIncoming()
        router.end()
        proximity?.takeIf { it.isHeld }?.release()
        proximity = null
        networkCallback?.let { context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        networkCallback = null
        CallService.stop(context)
    }
}
