package app.flick.tv.homeassistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection

internal suspend fun withCameraWebRtc(
    client: OkHttpClient,
    credentials: HaCredentials,
    camera: String,
    play: suspend (CameraWebRtcSignaling) -> Unit,
) {
    require(HaCamera.isEntity(camera))
    withCameraSocket(client, credentials) { connection ->
        connection.send(1, "camera/capabilities", camera)
        if (!supportsCameraWebRtc(connection.result(1))) return@withCameraSocket
        connection.send(2, "camera/webrtc/get_client_config", camera)
        val config = connection.result(2) ?: return@withCameraSocket
        play(CameraWebRtcSignaling(connection, camera, config))
    }
}

internal fun supportsCameraWebRtc(result: JSONObject?): Boolean =
    result?.optJSONArray("frontend_stream_types")?.strings()?.any { it == "web_rtc" } == true

internal class CameraWebRtcSignaling(
    private val connection: HaCameraSocket,
    private val camera: String,
    config: JSONObject,
) {
    private val configuration = config.optJSONObject("configuration")
    val dataChannel = config.string("dataChannel")

    val rtcConfiguration: PeerConnection.RTCConfiguration
        get() = PeerConnection.RTCConfiguration(iceServers(configuration?.optJSONArray("iceServers"))).apply {
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            if (configuration?.optString("iceTransportPolicy") == "relay") {
                iceTransportsType = PeerConnection.IceTransportsType.RELAY
            }
        }

    suspend fun exchange(
        offer: String,
        localCandidates: ReceiveChannel<IceCandidate>,
        answer: suspend (String) -> Unit,
        remoteCandidate: (IceCandidate) -> Unit,
    ) = coroutineScope {
        val offerId = 3
        val session = CompletableDeferred<String>()
        connection.send(offerId, "camera/webrtc/offer", camera, JSONObject().put("offer", offer))
        launch {
            val sessionId = session.await()
            var id = offerId
            for (candidate in localCandidates) {
                val ice = JSONObject().put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex)
                connection.send(++id, "camera/webrtc/candidate", camera,
                    JSONObject().put("session_id", sessionId).put("candidate", ice))
            }
        }
        while (true) {
            val packet = connection.receive()
            if (packet.optInt("id") != offerId) continue
            when (packet.optString("type")) {
                "result" -> if (!packet.optBoolean("success")) throw HaException("Home Assistant rejected WebRTC")
                "event" -> {
                    val event = packet.optJSONObject("event") ?: continue
                    when (event.optString("type")) {
                        "session" -> event.string("session_id")?.let { session.complete(it) }
                        "answer" -> event.string("answer")?.let { answer(it) }
                        "candidate" -> event.optJSONObject("candidate")?.let(::cameraIceCandidate)?.let(remoteCandidate)
                        "error" -> throw HaException("Home Assistant could not start WebRTC")
                    }
                }
            }
        }
    }

    private fun iceServers(servers: JSONArray?): List<PeerConnection.IceServer> = buildList {
        if (servers == null) return@buildList
        for (i in 0 until servers.length()) {
            val server = servers.optJSONObject(i) ?: continue
            val urls = server.optJSONArray("urls")?.strings() ?: listOfNotNull(server.string("urls"))
            val valid = urls.filter { it.substringBefore(':') in setOf("stun", "stuns", "turn", "turns") }
            if (valid.isNotEmpty()) add(PeerConnection.IceServer.builder(valid)
                .setUsername(server.string("username").orEmpty()).setPassword(server.string("credential").orEmpty())
                .createIceServer())
        }
    }
}

internal fun cameraIceCandidate(candidate: JSONObject): IceCandidate? {
    val sdp = candidate.string("candidate")?.takeIf { it.startsWith("candidate:") } ?: return null
    val mid = candidate.string("sdpMid")
    val index = (candidate.opt("sdpMLineIndex") as? Number)?.toInt()
    if (index != null && index < 0) return null
    return IceCandidate(mid.orEmpty(), index ?: if (mid == null) 0 else -1, sdp)
}

private fun JSONObject.string(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { opt(it) as? String }
