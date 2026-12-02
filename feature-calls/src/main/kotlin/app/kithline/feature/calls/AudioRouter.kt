package app.kithline.feature.calls

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioRoute { EARPIECE, SPEAKER, BLUETOOTH, WIRED }

data class AudioRoutes(val current: AudioRoute = AudioRoute.EARPIECE, val available: List<AudioRoute> = emptyList())

private fun routeOf(device: AudioDeviceInfo): AudioRoute? = when (device.type) {
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.EARPIECE
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.SPEAKER
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioRoute.BLUETOOTH
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> AudioRoute.WIRED
    else -> null
}

/** Chooses between earpiece, speaker, Bluetooth and wired headsets for the duration of a call. */
@Singleton
class AudioRouter @Inject constructor(@ApplicationContext context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val mutable = MutableStateFlow(AudioRoutes())
    val routes: StateFlow<AudioRoutes> = mutable.asStateFlow()

    private var active = false
    private var video = false
    private var chosen: AudioRoute? = null
    private var focus: AudioFocusRequest? = null

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = apply()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = apply()
    }

    @Synchronized
    fun begin(isVideo: Boolean) {
        if (active) return
        active = true
        video = isVideo
        chosen = null
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .build()
        audio.requestAudioFocus(request)
        focus = request
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        audio.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
        apply()
    }

    @Synchronized
    fun select(route: AudioRoute) {
        chosen = route
        apply()
    }

    private fun available(): List<AudioRoute> {
        val list = if (Build.VERSION.SDK_INT >= 31) audio.availableCommunicationDevices else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        return list.mapNotNull(::routeOf).distinct()
    }

    @Synchronized
    @Suppress("DEPRECATION")
    private fun apply() {
        if (!active) return
        val available = available()
        // A headset the user just connected wins; otherwise speaker for video and earpiece for voice.
        val route = chosen?.takeIf { it in available }
            ?: listOf(AudioRoute.BLUETOOTH, AudioRoute.WIRED).firstOrNull { it in available }
            ?: if (video || AudioRoute.EARPIECE !in available) AudioRoute.SPEAKER else AudioRoute.EARPIECE
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                audio.availableCommunicationDevices.firstOrNull { routeOf(it) == route }?.let(audio::setCommunicationDevice)
            } else {
                if (route == AudioRoute.BLUETOOTH) {
                    audio.startBluetoothSco()
                    audio.isBluetoothScoOn = true
                } else if (audio.isBluetoothScoOn) {
                    audio.isBluetoothScoOn = false
                    audio.stopBluetoothSco()
                }
                audio.isSpeakerphoneOn = route == AudioRoute.SPEAKER
            }
        }
        mutable.value = AudioRoutes(route, available)
    }

    @Synchronized
    @Suppress("DEPRECATION")
    fun end() {
        if (!active) return
        active = false
        audio.unregisterAudioDeviceCallback(devices)
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                audio.clearCommunicationDevice()
            } else {
                if (audio.isBluetoothScoOn) audio.stopBluetoothSco()
                audio.isSpeakerphoneOn = false
            }
        }
        audio.mode = AudioManager.MODE_NORMAL
        focus?.let(audio::abandonAudioFocusRequest)
        focus = null
    }
}
