package app.flick.tv.homeassistant

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

internal data class HaCameraSnapshot(val entityId: String, val url: String)

internal object HaCamera {
    const val ViewAction = "flick_tv_view_camera"
    private val streamPath = Regex("/api/hls/[A-Za-z0-9_-]{12,128}/[A-Za-z0-9_-]+\\.m3u8")

    fun sameOrigin(first: HttpUrl, second: HttpUrl): Boolean =
        first.scheme == second.scheme && first.host == second.host && first.port == second.port &&
            second.username.isEmpty() && second.password.isEmpty()

    fun snapshot(origin: String, image: String?): HaCameraSnapshot? {
        val server = origin.toHttpUrlOrNull() ?: return null
        val source = image ?: return null
        val url = server.resolve(source) ?: return null
        if (!sameOrigin(server, url) || url.fragment != null || url.queryParameter("authSig").isNullOrBlank()) return null
        val prefix = "/api/camera_proxy/"
        val basePath = server.encodedPath.trimEnd('/')
        val apiPath = if (url.encodedPath.startsWith(basePath + prefix)) url.encodedPath.removePrefix(basePath)
            else url.encodedPath
        if (!apiPath.startsWith(prefix)) return null
        val entityId = apiPath.removePrefix(prefix).takeIf(::isEntity) ?: return null
        val snapshotUrl = if (source.startsWith(prefix)) url.newBuilder().encodedPath(basePath + apiPath).build() else url
        return HaCameraSnapshot(entityId, snapshotUrl.toString())
    }

    fun streamUrl(origin: String, path: String): String? {
        val server = origin.toHttpUrlOrNull() ?: return null
        if (!streamPath.matches(path)) return null
        return server.newBuilder().encodedPath(server.encodedPath.trimEnd('/') + path).build().toString()
    }

    fun isEntity(value: String): Boolean = HaPolicy.domain(value) == "camera"
}

/** Uses a camera-owned socket so switching profiles or dismissing the viewer releases the subscription. */
internal class HaCameraSocket(
    private val socket: WebSocket,
    private val messages: ReceiveChannel<JSONObject>,
) {
    fun send(id: Int, type: String, entity: String, fields: JSONObject = JSONObject()) {
        val request = fields.put("id", id).put("type", type).put("entity_id", entity)
        if (!socket.send(request.toString())) throw HaException("Home Assistant closed the camera request")
    }

    suspend fun receive(): JSONObject = messages.receive()

    suspend fun result(id: Int): JSONObject? {
        while (true) {
            val reply = receive()
            if (reply.optString("type") == "result" && reply.optInt("id") == id) {
                return if (reply.optBoolean("success")) reply.optJSONObject("result") else null
            }
        }
    }
}

internal suspend fun <T> withCameraSocket(
    client: OkHttpClient,
    credentials: HaCredentials,
    read: suspend (HaCameraSocket) -> T,
): T {
    val messages = Channel<JSONObject>(64)
    val request = Request.Builder().url("${credentials.url}/api/websocket").build()
    val socket = client.newWebSocket(request, object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.length > 128 * 1024) {
                messages.close(HaException("Home Assistant returned an invalid camera response"))
                return
            }
            val message = runCatching { JSONObject(text) }.getOrNull() ?: return
            if (!messages.trySend(message).isSuccess) messages.close(HaException("Too many camera messages"))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            messages.close(HaException("Home Assistant is unavailable"))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            messages.close(HaException("Home Assistant closed the camera request"))
        }
    })
    try {
        if (messages.receive().optString("type") != "auth_required" ||
            !socket.send(JSONObject().put("type", "auth").put("access_token", credentials.token).toString()) ||
            messages.receive().optString("type") != "auth_ok") {
            throw HaException("Home Assistant rejected sign-in")
        }
        return read(HaCameraSocket(socket, messages))
    } finally {
        messages.cancel()
        socket.cancel()
    }
}

internal suspend fun requestCameraStream(client: OkHttpClient, credentials: HaCredentials, camera: String): String {
    require(HaCamera.isEntity(camera))
    return withTimeoutOrNull(8_000) {
        withCameraSocket(client, credentials) { connection ->
            connection.send(1, "camera/stream", camera, JSONObject().put("format", "hls"))
            val path = connection.result(1)?.optString("url").orEmpty()
            HaCamera.streamUrl(credentials.url, path) ?: throw HaException("Camera stream unavailable")
        }
    } ?: throw HaException("Camera request timed out")
}
