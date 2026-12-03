package app.kithline.testing

import app.kithline.engine.CallMedia
import app.kithline.engine.CallMediaListener
import app.kithline.engine.CallPlatform
import app.kithline.engine.DeviceSigner
import app.kithline.engine.FileArea
import app.kithline.engine.RecordingGrant
import app.kithline.model.IceCandidateData
import app.kithline.protocol.IceConfig
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class SoftwareDeviceSigner : DeviceSigner {
    private var pair: KeyPair? = null

    override fun ensureKey() {
        if (pair == null) pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    }

    override fun publicKey(): ByteArray = pair!!.public.encoded

    override fun sign(payload: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(checkNotNull(pair) { "no key" }.private)
        update(payload)
        sign()
    }

    override fun delete() { pair = null }
}

class DirectoryFileArea(root: File) : FileArea {
    override val attachments = File(root, "attachments").apply { mkdirs() }
    override val temporary = File(root, "temporary").apply { mkdirs() }
    override val recordings = File(root, "recordings").apply { mkdirs() }
}

private fun sdp(fingerprint: String, kind: String) =
    "v=0\r\no=- $kind 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 $fingerprint\r\n"

/** Stands in for WebRTC so that the call state machine can be driven deterministically. */
class FakeCallMedia(val listener: CallMediaListener, val video: Boolean, private val fingerprint: String) : CallMedia {
    @Volatile var key: ByteArray? = null
    @Volatile var remoteSdp: String? = null
    @Volatile var keyWasSetBeforeRemoteDescription = false
    @Volatile var closed = false
    @Volatile var restarts = 0
    val candidates = java.util.concurrent.CopyOnWriteArrayList<IceCandidateData>()
    @Volatile var microphoneEnabled = true

    override suspend fun createOffer(iceRestart: Boolean): String {
        if (iceRestart) restarts++
        listener.onCandidate(IceCandidateData("0", 0, "candidate:$fingerprint"))
        return sdp(fingerprint, "offer")
    }

    override suspend fun acceptOffer(sdp: String): String {
        keyWasSetBeforeRemoteDescription = key != null
        remoteSdp = sdp
        listener.onCandidate(IceCandidateData("0", 0, "candidate:$fingerprint"))
        return sdp(fingerprint, "answer")
    }

    override suspend fun applyAnswer(sdp: String) {
        keyWasSetBeforeRemoteDescription = key != null
        remoteSdp = sdp
    }

    override fun addCandidates(candidates: List<IceCandidateData>) { this.candidates.addAll(candidates) }
    override fun setMediaKey(key: ByteArray) { this.key = key.copyOf() }
    override fun setMicrophone(on: Boolean) { microphoneEnabled = on }
    override fun setCamera(on: Boolean) = Unit
    override fun close() { closed = true }
}

class FakeCallPlatform(private val fingerprint: String) : CallPlatform {
    @Volatile var media: FakeCallMedia? = null
    val recordings = java.util.concurrent.CopyOnWriteArrayList<RecordingGrant>()
    @Volatile var recording = false
    val announcements = java.util.concurrent.CopyOnWriteArrayList<Boolean>()

    /** One for every connection of a group call. */
    val groupMedia = java.util.concurrent.CopyOnWriteArrayList<FakeCallMedia>()

    override fun createMedia(video: Boolean, ice: IceConfig, listener: CallMediaListener) =
        FakeCallMedia(listener, video, fingerprint).also { media = it }

    override fun createGroupMedia(peerId: String, video: Boolean, ice: IceConfig, listener: CallMediaListener) =
        FakeCallMedia(listener, video, fingerprint).also(groupMedia::add)

    override fun startRecording(grant: RecordingGrant) {
        recordings.add(grant)
        recording = true
    }

    override fun stopRecording() { recording = false }
    override fun announceRecording(started: Boolean) { announcements.add(started) }
}
