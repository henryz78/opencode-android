package ai.opencode.server.live

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.PtyFrames
import ai.opencode.server.PtyListener
import ai.opencode.server.PtySocket
import ai.opencode.server.R
import ai.opencode.server.ServerLinkClient
import kotlinx.serialization.Serializable
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit

@Serializable
internal data class PtyCreateBody(val cwd: String)

@Serializable
internal data class PtySize(val rows: Int, val cols: Int)

@Serializable
internal data class PtyUpdateBody(val size: PtySize)

@Serializable
internal data class PtyInfo(val id: String)

internal suspend fun requestCreatePty(server: OpenCodeServer, directory: String): String =
    request<DataPayload<PtyInfo>>(
        "/api/pty",
        query = locationQuery(directory),
        method = "POST",
        body = encodedBody(PtyCreateBody(cwd = directory)),
        server = server,
    ).data.id

internal suspend fun requestResizePty(server: OpenCodeServer, directory: String, ptyID: String, columns: Int, rows: Int) {
    perform(
        "/api/pty/$ptyID",
        query = locationQuery(directory),
        method = "PUT",
        body = encodedBody(PtyUpdateBody(PtySize(rows = rows, cols = columns))),
        server = server,
    )
}

internal suspend fun requestRemovePty(server: OpenCodeServer, directory: String, ptyID: String) {
    perform("/api/pty/$ptyID", query = locationQuery(directory), method = "DELETE", server = server)
}

internal suspend fun openPtySocket(server: OpenCodeServer, directory: String, ptyID: String, cursor: Long, listener: PtyListener): PtySocket {
    val target = dependency(ServerLinkClient).route(server)
    val url = target.endpoint("/api/pty/$ptyID/connect", locationQuery(directory) + ("cursor" to cursor.toString()))
        ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
    val builder = Request.Builder().url(url)
    target.authorize(builder)
    val client = dependency(OpenCodeTransport).request.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
    val socket = client.newWebSocket(builder.build(), object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) = listener.onOutput(text)

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val frame = bytes.toByteArray()
            val cursor = PtyFrames.cursor(frame)
            if (cursor != null) listener.onCursor(cursor) else listener.onOutput(frame.decodeToString())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(PtyFrames.ended(code))

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            listener.onClosed(ended = response?.code == 404)
    })
    return object : PtySocket {
        override fun send(text: String) = socket.send(text)

        override fun close() {
            socket.close(1000, null)
        }
    }
}
