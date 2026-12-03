package app.kithline.feature.calls

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.kithline.database.AppPreferences
import app.kithline.designsystem.KithlineTheme
import app.kithline.engine.CallPhase
import app.kithline.engine.GroupCallPhase
import app.kithline.engine.KithlineEngine
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ACTION_START = "app.kithline.call.START"
private const val ACTION_ANSWER = "app.kithline.call.ANSWER"
private const val ACTION_SHOW = "app.kithline.call.SHOW"
private const val EXTRA_PEER = "peer"
private const val EXTRA_VIDEO = "video"

@AndroidEntryPoint
class CallActivity : ComponentActivity() {
    @Inject lateinit var engine: KithlineEngine
    @Inject lateinit var webRtc: WebRtcCalls
    @Inject lateinit var coordinator: CallCoordinator
    @Inject lateinit var preferences: AppPreferences

    private val viewModel: CallViewModel by viewModels()
    private val inPictureInPicture = mutableStateOf(false)
    private var afterPermissions: (() -> Unit)? = null

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = afterPermissions
        afterPermissions = null
        action?.invoke()
    }

    private val screenRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val permission = result.data
        val state = engine.calls.state.value
        if (result.resultCode != RESULT_OK || permission == null || state == null) return@registerForActivityResult
        // Android requires the foreground service to declare media projection before capture starts.
        CallService.start(this, state.video, sharing = true) {
            runCatching { webRtc.active.value?.startScreenShare(permission) { runOnUiThread(::stopSharing) } }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        showOverLockScreen()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        coordinator.start()
        lifecycleScope.launch {
            if (preferences.current().screenSecurity) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContent {
            KithlineTheme {
                val group by viewModel.groupState.collectAsStateWithLifecycle()
                if (group != null) {
                    GroupCallScreen(viewModel = viewModel, onJoin = ::answer, onClose = ::finishAndRemoveTask)
                } else {
                    CallScreen(
                        viewModel = viewModel,
                        compact = inPictureInPicture.value,
                        onAnswer = ::answer,
                        onShareScreen = ::shareScreen,
                        onStopSharing = ::stopSharing,
                        onClose = ::finishAndRemoveTask,
                    )
                }
            }
        }
        // Handling the request first marks a new call as starting; only then is "no call" a reason to leave.
        if (savedInstanceState == null) handle(intent)
        lifecycleScope.launch {
            combine(engine.calls.state, engine.groupCalls.state) { one, group -> one == null && group == null }
                .collect { idle -> if (idle && !viewModel.starting) finishAndRemoveTask() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    @Suppress("DEPRECATION")
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    private fun handle(intent: Intent) {
        when (intent.action) {
            ACTION_START -> {
                // A contact's account id, or the id of a group to call.
                val target = intent.getStringExtra(EXTRA_PEER) ?: return
                val video = intent.getBooleanExtra(EXTRA_VIDEO, false)
                intent.action = ACTION_SHOW
                if (engine.calls.busy || engine.groupCalls.busy) return
                viewModel.starting = true
                withPermissions(video) {
                    CallService.start(this, video)
                    viewModel.startCall(target, video) {
                        Toast.makeText(this, R.string.call_failed_start, Toast.LENGTH_LONG).show()
                        finishAndRemoveTask()
                    }
                }
            }
            ACTION_ANSWER -> {
                intent.action = ACTION_SHOW
                answer()
            }
        }
    }

    /** Accepts a ringing call, or joins a ringing group call. */
    private fun answer() {
        val group = engine.groupCalls.state.value?.takeIf { it.phase == GroupCallPhase.INCOMING }
        val video = group?.video ?: engine.calls.state.value?.video ?: return
        withPermissions(video) {
            CallService.start(this, video)
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { if (group != null) engine.groupCalls.join() else engine.calls.accept() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    viewModel.hangUp()
                }
            }
        }
    }

    /** Asks for microphone (and camera) at the moment they are needed. */
    private fun withPermissions(video: Boolean, action: () -> Unit) {
        val required = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (video) add(Manifest.permission.CAMERA)
        }
        val optional = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
        fun granted(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        if ((required + optional).all(::granted)) {
            action()
            return
        }
        afterPermissions = {
            if (required.all(::granted)) {
                action()
            } else {
                Toast.makeText(this, R.string.call_permission_needed, Toast.LENGTH_LONG).show()
                viewModel.hangUp()
                viewModel.starting = false
                if (engine.calls.state.value == null) finishAndRemoveTask()
            }
        }
        permissionRequest.launch((required + optional).toTypedArray())
    }

    private fun shareScreen() {
        screenRequest.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    private fun stopSharing() {
        webRtc.active.value?.stopScreenShare()
        engine.calls.state.value?.takeIf { it.phase != CallPhase.ENDED }?.let { CallService.start(this, it.video) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val state = engine.calls.state.value ?: return
        if (state.video && state.phase == CallPhase.CONNECTED && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(9, 16)).build()) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPictureInPicture.value = isInPictureInPictureMode
    }

    companion object {
        private fun base(context: Context, action: String) =
            Intent(context, CallActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun start(context: Context, peerId: String, video: Boolean) {
            context.startActivity(base(context, ACTION_START).putExtra(EXTRA_PEER, peerId).putExtra(EXTRA_VIDEO, video))
        }

        fun answer(context: Context): Intent = base(context, ACTION_ANSWER)

        fun show(context: Context): Intent = base(context, ACTION_SHOW)
    }
}
