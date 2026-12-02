package app.flick.tv.homeassistant

import app.flick.tv.notifications.cameraHlsStart
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class HaCameraPlaybackTest {
    @Test fun onlyAdvertisedWebRtcCamerasUseNativePlayback() {
        val capabilities = JSONObject().put("frontend_stream_types", JSONArray().put("hls"))
        assertFalse(supportsCameraWebRtc(null))
        assertFalse(supportsCameraWebRtc(capabilities))
        capabilities.getJSONArray("frontend_stream_types").put("web_rtc")
        assertTrue(supportsCameraWebRtc(capabilities))
    }

    @Test fun targetsTheBundledTransportWhenGo2RtcOmitsTheMediaId() {
        val candidate = JSONObject().put("candidate", "candidate:1 1 udp 1 192.0.2.1 12345 typ host")
        assertEquals(0, cameraIceCandidate(candidate)?.sdpMLineIndex)
        candidate.put("sdpMid", "video")
        assertEquals("video", cameraIceCandidate(candidate)?.sdpMid)
        candidate.put("sdpMLineIndex", -1)
        assertNull(cameraIceCandidate(candidate))
    }

    @Test fun hlsMovesOnlyForwardAndLeavesRoomBeforeThePlaylistEdge() {
        assertEquals(13_000L, cameraHlsStart(15_000, 2_000, 3_000))
        assertNull(cameraHlsStart(15_000, 12_000, 3_000))
        assertNull(cameraHlsStart(15_000, 2_000, 14_000))
        assertNull(cameraHlsStart(2_000, 0, 0))
    }

    @Test fun legacyServerFallsBackToHlsWithTheExistingCredentials() = runBlocking {
        val commands = CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            repeat(2) {
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(JSONObject().put("type", "auth_required").toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val json = JSONObject(text)
                        val type = json.getString("type")
                        commands.add(type)
                        val reply = when (type) {
                            "auth" -> JSONObject().put("type", if (json.getString("access_token") == "test-token") "auth_ok" else "auth_invalid")
                            "camera/capabilities" -> JSONObject().put("type", "result").put("id", json.getInt("id"))
                                .put("success", false)
                            "camera/stream" -> JSONObject().put("type", "result").put("id", json.getInt("id"))
                                .put("success", true).put("result", JSONObject().put("url", "/api/hls/0123456789abcdef/master_playlist.m3u8"))
                            else -> return
                        }
                        webSocket.send(reply.toString())
                    }
                }))
            }
            val origin = server.url("/").toString().trimEnd('/')
            val credentials = HaCredentials(origin, "test-token")
            val client = OkHttpClient()
            var native = false
            withCameraWebRtc(client, credentials, "camera.test") { native = true }
            assertFalse(native)
            assertEquals("$origin/api/hls/0123456789abcdef/master_playlist.m3u8",
                requestCameraStream(client, credentials, "camera.test"))
            assertEquals(listOf("auth", "camera/capabilities", "auth", "camera/stream"), commands)
        }
    }
}
