package app.kithline.feature.calls

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.net.ConnectivityManager
import android.os.PowerManager
import android.util.Log
import app.kithline.database.AppPreferences
import app.kithline.engine.CallMedia
import app.kithline.engine.CallMediaListener
import app.kithline.engine.CallPlatform
import app.kithline.engine.MediaConnection
import app.kithline.engine.RecordingGrant
import app.kithline.model.IceCandidateData
import app.kithline.protocol.IceConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.FrameCryptor
import org.webrtc.FrameCryptorAlgorithm
import org.webrtc.FrameCryptorFactory
import org.webrtc.FrameCryptorKeyDerivationAlgorithm
import org.webrtc.FrameCryptorKeyProvider
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

private const val STREAM_ID = "kithline"
private val KEY_SALT = "kithline/frame-key/v1".toByteArray()

/** What the call screen shows about the connection. Measured locally and never reported anywhere. */
data class CallQuality(val relayed: Boolean, val packetLossPercent: Double, val jitterMillis: Double, val kilobitsPerSecond: Long)

private data class CaptureProfile(val width: Int, val height: Int, val fps: Int, val maxBitrate: Int)

private val HIGH = CaptureProfile(1280, 720, 30, 2_500_000)
private val SAVING = CaptureProfile(640, 480, 24, 600_000)

/** The WebRTC implementation of the engine's call ports. */
@Singleton
class WebRtcCalls @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: AppPreferences,
    private val recorder: CallRecorder,
    private val announcer: CallAnnouncer,
) : CallPlatform {
    val egl: EglBase by lazy { EglBase.create() }

    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val audio = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setSamplesReadyCallback { samples -> active.value?.onMicrophoneSamples(samples) }
            .createAudioDeviceModule()
        PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }

    private val activeMedia = MutableStateFlow<Media?>(null)
    val active: StateFlow<Media?> = activeMedia.asStateFlow()

    override fun createMedia(video: Boolean, ice: IceConfig, listener: CallMediaListener): CallMedia {
        val relayOnly = runBlocking { preferences.current().relayCallsOnly }
        activeMedia.value?.close()
        return try {
            Media(video, ice, relayOnly, listener).also { activeMedia.value = it }
        } catch (e: LinkageError) {
            // A device whose processor the WebRTC build does not support fails the call, not the app.
            throw IllegalStateException("media engine unavailable", e)
        }
    }

    override fun startRecording(grant: RecordingGrant) {
        val media = activeMedia.value ?: error("no call")
        recorder.start(grant)
        media.attachRecorder()
    }

    override fun stopRecording() {
        activeMedia.value?.detachRecorder()
        recorder.stop()
    }

    override fun announceRecording(started: Boolean) = announcer.announce(started)

    private fun captureProfile(): CaptureProfile {
        val metered = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
        val saving = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        return if (metered || saving) SAVING else HIGH
    }

    inner class Media(
        val video: Boolean,
        ice: IceConfig,
        relayOnly: Boolean,
        private val listener: CallMediaListener,
    ) : CallMedia {
        private val profile = captureProfile()

        // Touching the factory first matters: building it is what loads WebRTC's native library.
        private val peerFactory = factory
        private val keys: FrameCryptorKeyProvider = FrameCryptorFactory.createFrameCryptorKeyProvider(
            true, KEY_SALT, 0, ByteArray(0), -1, 16, true, FrameCryptorKeyDerivationAlgorithm.PBKDF2,
        )
        private val cryptors = mutableListOf<FrameCryptor>()
        private var keyed = false

        private val audioSource: AudioSource
        private val audioTrack: AudioTrack
        private var videoSource: VideoSource? = null
        private var camera: CameraVideoCapturer? = null
        private var cameraHelper: SurfaceTextureHelper? = null
        private var screen: VideoCapturer? = null
        private var screenSource: VideoSource? = null
        private var screenTrack: VideoTrack? = null
        private var screenHelper: SurfaceTextureHelper? = null
        private var videoSender: RtpSender? = null
        private var cameraOn = video

        private val localVideoState = MutableStateFlow<VideoTrack?>(null)
        val localVideo: StateFlow<VideoTrack?> = localVideoState.asStateFlow()
        private val remoteVideoState = MutableStateFlow<VideoTrack?>(null)
        val remoteVideo: StateFlow<VideoTrack?> = remoteVideoState.asStateFlow()
        private val sharingState = MutableStateFlow(false)
        val sharingScreen: StateFlow<Boolean> = sharingState.asStateFlow()

        private var remoteAudio: AudioTrack? = null

        @Volatile
        private var microphoneOn = true

        @Volatile
        private var recording = false

        @Volatile
        private var closed = false

        private val connection: PeerConnection

        init {
            val servers = ice.servers.map { server ->
                PeerConnection.IceServer.builder(server.urls)
                    .setUsername(server.username.orEmpty())
                    .setPassword(server.credential.orEmpty())
                    .createIceServer()
            }
            val configuration = PeerConnection.RTCConfiguration(servers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                // Relaying hides each party's IP address from the other.
                if (relayOnly) iceTransportsType = PeerConnection.IceTransportsType.RELAY
            }
            connection = factory.createPeerConnection(configuration, observer()) ?: error("WebRTC unavailable")

            val processing = MediaConstraints().apply {
                for (name in listOf("googEchoCancellation", "googNoiseSuppression", "googAutoGainControl", "googHighpassFilter")) {
                    mandatory.add(MediaConstraints.KeyValuePair(name, "true"))
                }
            }
            audioSource = factory.createAudioSource(processing)
            audioTrack = factory.createAudioTrack("audio", audioSource)
            connection.addTrack(audioTrack, listOf(STREAM_ID))
            if (video) startCamera()
        }

        private fun startCamera() {
            val enumerator = Camera2Enumerator(context)
            val name = enumerator.deviceNames.firstOrNull(enumerator::isFrontFacing) ?: enumerator.deviceNames.firstOrNull() ?: return
            val capturer = enumerator.createCapturer(name, null) ?: return
            val source = factory.createVideoSource(false)
            val helper = SurfaceTextureHelper.create("camera", egl.eglBaseContext)
            capturer.initialize(helper, context, source.capturerObserver)
            capturer.startCapture(profile.width, profile.height, profile.fps)
            val track = factory.createVideoTrack("video", source)
            videoSender = connection.addTrack(track, listOf(STREAM_ID))
            videoSender?.let(::limitBitrate)
            camera = capturer
            cameraHelper = helper
            videoSource = source
            localVideoState.value = track
        }

        private fun limitBitrate(sender: RtpSender) {
            val parameters = sender.parameters
            if (parameters.encodings.isEmpty()) return
            parameters.encodings.forEach { it.maxBitrateBps = profile.maxBitrate }
            sender.parameters = parameters
        }

        // --- Signalling ---

        override suspend fun createOffer(iceRestart: Boolean): String {
            val constraints = MediaConstraints().apply {
                if (iceRestart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
            val offer = create { connection.createOffer(it, constraints) }
            set { connection.setLocalDescription(it, offer) }
            return offer.description
        }

        override suspend fun acceptOffer(sdp: String): String {
            set { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, sdp)) }
            val answer = create { connection.createAnswer(it, MediaConstraints()) }
            set { connection.setLocalDescription(it, answer) }
            return answer.description
        }

        override suspend fun applyAnswer(sdp: String) {
            set { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
        }

        override fun addCandidates(candidates: List<IceCandidateData>) {
            if (closed) return
            candidates.forEach { connection.addIceCandidate(IceCandidate(it.sdpMid, it.sdpMLineIndex, it.candidate)) }
        }

        @Synchronized
        override fun setMediaKey(key: ByteArray) {
            check(keys.setSharedKey(0, key.copyOf())) { "media key rejected" }
            if (keyed) return
            keyed = true
            connection.senders.forEach { sender ->
                cryptors.add(
                    FrameCryptorFactory.createFrameCryptorForRtpSender(factory, sender, STREAM_ID, FrameCryptorAlgorithm.AES_GCM, keys)
                        .apply { isEnabled = true },
                )
            }
        }

        @Synchronized
        private fun protect(receiver: RtpReceiver) {
            if (closed) return
            cryptors.add(
                FrameCryptorFactory.createFrameCryptorForRtpReceiver(factory, receiver, STREAM_ID, FrameCryptorAlgorithm.AES_GCM, keys)
                    .apply { isEnabled = true },
            )
        }

        private suspend fun create(call: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { continuation ->
            call(
                object : SdpObserver {
                    override fun onCreateSuccess(description: SessionDescription) = continuation.resume(description)
                    override fun onCreateFailure(error: String?) =
                        continuation.resumeWithException(IllegalStateException("SDP creation failed: ${error.orEmpty()}"))
                    override fun onSetSuccess() = Unit
                    override fun onSetFailure(error: String?) = Unit
                },
            )
        }

        private suspend fun set(call: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { continuation ->
            call(
                object : SdpObserver {
                    override fun onSetSuccess() = continuation.resume(Unit)
                    override fun onSetFailure(error: String?) =
                        continuation.resumeWithException(IllegalStateException("SDP rejected: ${error.orEmpty()}"))
                    override fun onCreateSuccess(description: SessionDescription) = Unit
                    override fun onCreateFailure(error: String?) = Unit
                },
            )
        }

        private fun observer() = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                listener.onCandidate(IceCandidateData(candidate.sdpMid.orEmpty(), candidate.sdpMLineIndex, candidate.sdp))
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                Log.i("KithlineCall", "media $newState")
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTING -> listener.onConnection(MediaConnection.CONNECTING)
                    PeerConnection.PeerConnectionState.CONNECTED -> listener.onConnection(MediaConnection.CONNECTED)
                    PeerConnection.PeerConnectionState.DISCONNECTED -> listener.onConnection(MediaConnection.DISCONNECTED)
                    PeerConnection.PeerConnectionState.FAILED -> listener.onConnection(MediaConnection.FAILED)
                    else -> Unit
                }
            }

            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
                protect(receiver)
                when (val track = receiver.track()) {
                    is VideoTrack -> remoteVideoState.value = track
                    is AudioTrack -> {
                        remoteAudio = track
                        if (recording) track.addSink(recorder.remoteSink)
                    }
                }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
        }

        // --- Controls ---

        override fun setMicrophone(on: Boolean) {
            microphoneOn = on
            if (!closed) audioTrack.setEnabled(on)
        }

        override fun setCamera(on: Boolean) {
            if (closed || cameraOn == on) return
            cameraOn = on
            localVideoState.value?.setEnabled(on)
            // Stopping capture also releases the camera and its indicator.
            if (on) camera?.startCapture(profile.width, profile.height, profile.fps) else camera?.stopCapture()
        }

        fun switchCamera() {
            camera?.switchCamera(null)
        }

        /** Replaces the camera with the screen. [permission] is the result of the system capture dialog. */
        fun startScreenShare(permission: Intent, onStopped: () -> Unit) {
            val sender = videoSender ?: return
            if (closed || screen != null) return
            val capturer = ScreenCapturerAndroid(
                permission,
                object : MediaProjection.Callback() {
                    override fun onStop() = onStopped()
                },
            )
            val source = factory.createVideoSource(true)
            val helper = SurfaceTextureHelper.create("screen", egl.eglBaseContext)
            capturer.initialize(helper, context, source.capturerObserver)
            val metrics = context.resources.displayMetrics
            val longest = maxOf(metrics.widthPixels, metrics.heightPixels)
            val scale = minOf(1f, 1280f / longest)
            capturer.startCapture((metrics.widthPixels * scale).toInt() and -2, (metrics.heightPixels * scale).toInt() and -2, 15)
            val track = factory.createVideoTrack("screen", source)
            sender.setTrack(track, false)
            screen = capturer
            screenSource = source
            screenTrack = track
            screenHelper = helper
            sharingState.value = true
        }

        fun stopScreenShare() {
            val capturer = screen ?: return
            screen = null
            if (!closed) videoSender?.setTrack(localVideoState.value, false)
            runCatching { capturer.stopCapture() }
            capturer.dispose()
            screenTrack?.dispose()
            screenSource?.dispose()
            screenHelper?.dispose()
            screenTrack = null
            screenSource = null
            screenHelper = null
            sharingState.value = false
        }

        // --- Recording ---

        fun attachRecorder() {
            recording = true
            remoteAudio?.addSink(recorder.remoteSink)
        }

        fun detachRecorder() {
            recording = false
            if (!closed) remoteAudio?.removeSink(recorder.remoteSink)
        }

        fun onMicrophoneSamples(samples: JavaAudioDeviceModule.AudioSamples) {
            if (recording && microphoneOn) recorder.onMicrophone(samples.data, samples.sampleRate, samples.channelCount)
        }

        // --- Quality ---

        private var lastBytes = 0L
        private var lastSampleAt = 0L

        suspend fun quality(): CallQuality? {
            if (closed) return null
            val report = suspendCancellableCoroutine { continuation -> connection.getStats { continuation.resume(it) } }
            val stats = report.statsMap.values
            val pair = stats.firstOrNull { it.type == "candidate-pair" && it.members["state"] == "succeeded" && it.members["nominated"] == true }
                ?: return null
            fun candidateType(key: String) = report.statsMap[pair.members[key] as? String]?.members?.get("candidateType")
            val inbound = stats.filter { it.type == "inbound-rtp" }
            fun sum(name: String) = inbound.sumOf { (it.members[name] as? Number)?.toDouble() ?: 0.0 }
            val lost = sum("packetsLost").coerceAtLeast(0.0)
            val received = sum("packetsReceived")
            val bytes = ((pair.members["bytesReceived"] as? Number)?.toLong() ?: 0) + ((pair.members["bytesSent"] as? Number)?.toLong() ?: 0)
            val now = System.currentTimeMillis()
            val rate = if (lastSampleAt > 0 && now > lastSampleAt) (bytes - lastBytes) * 8 / (now - lastSampleAt) else 0
            lastBytes = bytes
            lastSampleAt = now
            return CallQuality(
                relayed = candidateType("localCandidateId") == "relay" || candidateType("remoteCandidateId") == "relay",
                packetLossPercent = if (received + lost > 0) lost * 100 / (received + lost) else 0.0,
                jitterMillis = inbound.maxOfOrNull { ((it.members["jitter"] as? Number)?.toDouble() ?: 0.0) * 1000 } ?: 0.0,
                kilobitsPerSecond = rate.coerceAtLeast(0),
            )
        }

        @Synchronized
        override fun close() {
            if (closed) return
            detachRecorder()
            stopScreenShare()
            closed = true
            val local = localVideoState.value
            localVideoState.value = null
            remoteVideoState.value = null
            runCatching { camera?.stopCapture() }
            camera?.dispose()
            cryptors.forEach {
                it.isEnabled = false
                it.dispose()
            }
            cryptors.clear()
            connection.close()
            connection.dispose()
            local?.dispose()
            videoSource?.dispose()
            cameraHelper?.dispose()
            audioTrack.dispose()
            audioSource.dispose()
            keys.dispose()
            if (activeMedia.value === this) activeMedia.value = null
        }
    }
}
