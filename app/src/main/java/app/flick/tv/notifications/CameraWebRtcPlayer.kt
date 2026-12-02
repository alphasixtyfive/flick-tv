package app.flick.tv.notifications

import android.content.Context
import app.flick.tv.homeassistant.CameraWebRtcSignaling
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun playCameraWebRtc(
    context: Context,
    renderer: SurfaceViewRenderer,
    signaling: CameraWebRtcSignaling,
    onLive: () -> Unit,
) = coroutineScope {
    CameraWebRtcRuntime.initialize(context)
    val egl = EglBase.create()
    val firstFrame = CompletableDeferred<Unit>()
    val observer = CameraPeerObserver()
    var factory: PeerConnectionFactory? = null
    var peer: PeerConnection? = null
    var video: VideoTrack? = null
    var dataChannel: DataChannel? = null
    try {
        renderer.init(egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() { firstFrame.complete(Unit) }
            override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) = Unit
        })
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        val peers = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        factory = peers
        val connection = peers.createPeerConnection(signaling.rtcConfiguration, observer)
            ?: throw IOException("Couldn't start WebRTC")
        peer = connection
        dataChannel = signaling.dataChannel?.let { connection.createDataChannel(it, DataChannel.Init()) }
        connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))

        coroutineScope {
            launch {
                observer.state.collectLatest { state ->
                    if (state == PeerConnection.PeerConnectionState.DISCONNECTED) {
                        delay(4_000)
                        throw IOException("Camera media connection lost")
                    }
                    if (state == PeerConnection.PeerConnectionState.FAILED) throw IOException("Camera media connection failed")
                }
            }
            val pending = ArrayList<IceCandidate>()
            val offer = connection.createCameraOffer()
            connection.setCameraDescription(offer, local = true)
            launch {
                signaling.exchange(offer.description, observer.candidates,
                    answer = { sdp ->
                        connection.setCameraDescription(SessionDescription(SessionDescription.Type.ANSWER, sdp), local = false)
                        val track = connection.receivers.firstNotNullOfOrNull { it.track() as? VideoTrack }
                            ?: throw IOException("Camera didn't offer video")
                        video = track
                        track.addSink(renderer)
                        pending.forEach(connection::addIceCandidate)
                        pending.clear()
                    },
                    remoteCandidate = { candidate ->
                        if (connection.remoteDescription != null) connection.addIceCandidate(candidate)
                        else if (pending.size < 64) pending.add(candidate)
                    },
                )
            }
            firstFrame.await()
            onLive()
        }
    } finally {
        video?.removeSink(renderer)
        dataChannel?.dispose()
        peer?.dispose()
        factory?.dispose()
        renderer.release()
        egl.release()
        observer.candidates.cancel()
    }
}

private object CameraWebRtcRuntime {
    private var initialized = false

    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        initialized = true
    }
}

private class CameraPeerObserver : PeerConnection.Observer {
    val state = MutableStateFlow(PeerConnection.PeerConnectionState.NEW)
    val candidates = Channel<IceCandidate>(64)

    override fun onConnectionChange(value: PeerConnection.PeerConnectionState) { state.value = value }
    override fun onIceCandidate(candidate: IceCandidate) { candidates.trySend(candidate) }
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

private suspend fun PeerConnection.createCameraOffer(): SessionDescription = suspendCancellableCoroutine { result ->
    createOffer(object : CameraSdpObserver() {
        override fun onCreateSuccess(description: SessionDescription) = result.resume(description)
        override fun fail() = result.resumeWithException(IOException("Could not create a camera offer"))
    }, MediaConstraints())
}

private suspend fun PeerConnection.setCameraDescription(description: SessionDescription, local: Boolean) =
    suspendCancellableCoroutine<Unit> { result ->
        val callback = object : CameraSdpObserver() {
            override fun onSetSuccess() = result.resume(Unit)
            override fun fail() = result.resumeWithException(IOException("Camera WebRTC negotiation failed"))
        }
        if (local) setLocalDescription(callback, description) else setRemoteDescription(callback, description)
    }

private abstract class CameraSdpObserver : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = Unit
    override fun onSetSuccess() = Unit
    override fun onCreateFailure(error: String) = fail()
    override fun onSetFailure(error: String) = fail()
    abstract fun fail()
}
