package ai.opencode.server

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.server.live.openPtySocket
import ai.opencode.server.live.requestCreatePty
import ai.opencode.server.live.requestRemovePty
import ai.opencode.server.live.requestResizePty

/**
 * The server's terminals (`/api/pty`): a shell in a folder, streamed over a WebSocket. Output is
 * text; a binary frame starting with 0 carries the output cursor after a replay, so a reconnect
 * picks up where the last one stopped.
 */
class PtyClient(
    /** Starts a shell in [directory]; returns its ID. */
    val create: suspend (server: OpenCodeServer, directory: String) -> String,
    val resize: suspend (server: OpenCodeServer, directory: String, ptyID: String, columns: Int, rows: Int) -> Unit,
    /** Ends the shell; the server forgets it. */
    val remove: suspend (server: OpenCodeServer, directory: String, ptyID: String) -> Unit,
    /** Attaches to the shell, replaying its output from [cursor]. */
    val connect: suspend (server: OpenCodeServer, directory: String, ptyID: String, cursor: Long, listener: PtyListener) -> PtySocket,
) {
    companion object Key : DependencyKey<PtyClient> {
        override val liveValue = PtyClient(::requestCreatePty, ::requestResizePty, ::requestRemovePty, ::openPtySocket)
        override val testValue = PtyClient(
            create = { _, _ -> throw OpenCodeClientError("PtyClient.create is unimplemented") },
            resize = { _, _, _, _, _ -> },
            remove = { _, _, _ -> },
            connect = { _, _, _, _, _ -> throw OpenCodeClientError("PtyClient.connect is unimplemented") },
        )
    }
}

/** A terminal's socket. Called on OkHttp's thread. */
interface PtyListener {
    fun onOutput(text: String)

    /** The output cursor after the replay: [onOutput] text counts on from here (in UTF-16 units). */
    fun onCursor(cursor: Long)

    /** The socket closed: [ended] when the shell is gone (exited or unknown), not just the connection. */
    fun onClosed(ended: Boolean)
}

interface PtySocket {
    fun send(text: String): Boolean

    fun close()
}

object PtyFrames {
    /** The cursor a `0x00`-prefixed JSON frame carries, or null for any other frame. */
    fun cursor(frame: ByteArray): Long? {
        if (frame.isEmpty() || frame[0] != 0.toByte()) return null
        val json = frame.copyOfRange(1, frame.size).decodeToString()
        return Regex("\"cursor\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull()
    }

    /** Closed by the server because the shell exited or was never there (normal close or 4404). */
    fun ended(code: Int) = code == 1000 || code == 4404
}
