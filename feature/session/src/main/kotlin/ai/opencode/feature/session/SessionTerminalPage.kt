package ai.opencode.feature.session

import ai.opencode.core.R as CoreR
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.strings.localized
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeIconSize
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.PtyClient
import ai.opencode.server.PtyListener
import ai.opencode.server.PtySocket
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/** A terminal over a session: one shell in [directory], for as long as its page stays. */
data class SessionTerminal(val id: UUID, val directory: String)

/** The terminal's place in the session's stack: negative with bit 30 set, never a browser's or a detail's id. */
fun sessionTerminalStackPage(state: SessionFeature.State): SessionStackPage? {
    val terminal = state.terminal ?: return null
    return SessionStackPage(
        id = (terminal.id.hashCode() and 0x3FFF_FFFF) or 0x4000_0000 or Int.MIN_VALUE,
        paneTitle = localized(R.string.session_terminal),
    )
}

/**
 * The terminal page: Termux's emulator and view, fed by the server's PTY ([PtyClient]) through
 * [TerminalConnection], with a row of the keys a phone keyboard lacks. Leaving it ends the shell.
 */
@Composable
fun SessionTerminalPage(store: StoreOf<SessionFeature.State, SessionFeature.Action>, modifier: Modifier = Modifier) {
    val terminal by store.observe { it.terminal }
    val server by store.observe { it.server }
    val current = terminal ?: return
    val context = LocalContext.current
    val connection = remember(current.id) { TerminalConnection(server, current.directory, context) }
    DisposableEffect(connection) { onDispose { connection.close() } }

    Column(modifier.background(OpenCodeTheme.colors.canvas).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OpenCodeIconButton(SFSymbol.ChevronLeft, stringResource(CoreR.string.common_back), { store.send(SessionFeature.Action.TerminalClosed) }, style = OpenCodeIconButtonStyle.Standard)
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(connection.title ?: stringResource(R.string.session_terminal), style = OpenCodeTextStyles.headline, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val status = when (connection.status) {
                    TerminalConnection.Status.Connecting -> stringResource(R.string.session_terminal_connecting)
                    TerminalConnection.Status.Reconnecting -> stringResource(R.string.session_terminal_reconnecting)
                    TerminalConnection.Status.Failed -> stringResource(R.string.session_terminal_failed)
                    else -> current.directory
                }
                Text(status, style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.secondaryText, maxLines = 1, overflow = TextOverflow.StartEllipsis)
            }
        }
        HorizontalDivider(thickness = OpenCodeSurfaces.hairline, color = OpenCodeTheme.colors.border)
        val foreground = OpenCodeTheme.colors.text.toArgb()
        val background = OpenCodeTheme.colors.canvas.toArgb()
        AndroidView(
            factory = { connection.view(it) },
            update = { connection.setColors(foreground, background) },
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 4.dp),
        )
        HorizontalDivider(thickness = OpenCodeSurfaces.hairline, color = OpenCodeTheme.colors.border)
        TerminalKeys(connection)
    }
}

/** Esc, Tab, Ctrl, Alt, the arrows and the symbols shells lean on. Ctrl and Alt hold for the next key. */
@Composable
private fun TerminalKeys(connection: TerminalConnection) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TerminalKey(stringResource(R.string.session_terminal_key_escape)) { connection.key(KeyEvent.KEYCODE_ESCAPE) }
        TerminalKey(stringResource(R.string.session_terminal_key_tab)) { connection.key(KeyEvent.KEYCODE_TAB) }
        TerminalKey(stringResource(R.string.session_terminal_key_control), selected = connection.control) { connection.control = !connection.control }
        TerminalKey(stringResource(R.string.session_terminal_key_alt), selected = connection.alt) { connection.alt = !connection.alt }
        TerminalArrow(SFSymbol.ChevronLeft, stringResource(R.string.session_terminal_key_left)) { connection.key(KeyEvent.KEYCODE_DPAD_LEFT) }
        TerminalArrow(SFSymbol.ChevronUp, stringResource(R.string.session_terminal_key_up)) { connection.key(KeyEvent.KEYCODE_DPAD_UP) }
        TerminalArrow(SFSymbol.ChevronDown, stringResource(R.string.session_terminal_key_down)) { connection.key(KeyEvent.KEYCODE_DPAD_DOWN) }
        TerminalArrow(SFSymbol.ChevronRight, stringResource(R.string.session_terminal_key_right)) { connection.key(KeyEvent.KEYCODE_DPAD_RIGHT) }
        for (symbol in listOf("-", "/", "|", "~", "_", "*")) TerminalKey(symbol) { connection.type(symbol.codePointAt(0)) }
    }
}

@Composable
private fun TerminalKey(label: String, selected: Boolean = false, onClick: () -> Unit) {
    TerminalKeyFace(selected, onClick) {
        Text(label, style = OpenCodeTextStyles.body.copy(fontFamily = OpenCodeFonts.monospace), modifier = Modifier.padding(horizontal = 10.dp))
    }
}

@Composable
private fun TerminalArrow(symbol: SFSymbol, description: String, onClick: () -> Unit) {
    TerminalKeyFace(selected = false, onClick) {
        OpenCodeIcon(symbol, contentDescription = description, size = OpenCodeIconSize.small)
    }
}

/** A flat key: no fill until it's held down (Ctrl, Alt). */
@Composable
private fun TerminalKeyFace(selected: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .height(48.dp)
            .widthIn(min = 48.dp)
            .background(if (selected) OpenCodeTheme.colors.inlineCodeFill else OpenCodeTheme.colors.canvas)
            .clickable(onClick = onClick)
            .openCodeTapTarget()
            .semantics { if (selected) this.selected = true },
        contentAlignment = Alignment.Center,
        content = { content() },
    )
}

/**
 * One terminal page's shell: creates it on the server, streams it into a Termux [TerminalSession]
 * and reconnects from the last cursor when the socket drops, until the shell ends or [close].
 * Lives on the main thread; socket callbacks are posted to it.
 */
internal class TerminalConnection(
    private val server: OpenCodeServer,
    private val directory: String,
    context: Context,
) : TerminalSession.Transport, PtyListener, TerminalSessionClient, TerminalViewClient {
    enum class Status { Connecting, Connected, Reconnecting, Ended, Failed }

    var status by mutableStateOf(Status.Connecting)
        private set
    var title by mutableStateOf<String?>(null)
        private set
    var control by mutableStateOf(false)
    var alt by mutableStateOf(false)

    private val client = dependency(PtyClient)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session = TerminalSession(TRANSCRIPT_ROWS, this, this)
    private var terminalView: TerminalView? = null
    private var ptyID: String? = null
    private var socket: PtySocket? = null
    private var cursor = 0L
    private var size: Pair<Int, Int>? = null
    private var resizeJob: Job? = null
    private var closed = false
    private var textSize = 0

    init {
        scope.launch {
            ptyID = try {
                client.create(server, directory)
            } catch (error: Exception) {
                AppLog.network.error("Terminal create failed: ${error.javaClass.simpleName}")
                status = Status.Failed
                return@launch
            }
            sendSize()
            connect()
        }
    }

    fun view(context: Context): TerminalView = TerminalView(context, null).also { view ->
        view.setTerminalViewClient(this)
        // Termux's setTypeface reuses the renderer setTextSize creates.
        textSize = sp(context, TEXT_SIZE_SP)
        view.setTextSize(textSize)
        view.setTypeface(ResourcesCompat.getFont(context, CoreR.font.openmono_regular))
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.attachSession(session)
        terminalView = view
    }

    /** The default text, background and cursor; Termux leaves the default background unpainted. */
    fun setColors(foreground: Int, background: Int) {
        val defaults = TerminalColors.COLOR_SCHEME.mDefaultColors
        defaults[TextStyle.COLOR_INDEX_FOREGROUND] = foreground
        defaults[TextStyle.COLOR_INDEX_BACKGROUND] = background
        defaults[TextStyle.COLOR_INDEX_CURSOR] = foreground
        session.emulator?.mColors?.let { colors ->
            for (index in TextStyle.COLOR_INDEX_FOREGROUND..TextStyle.COLOR_INDEX_CURSOR) colors.reset(index)
        }
        terminalView?.invalidate()
    }

    fun key(keyCode: Int) {
        val view = terminalView ?: return
        var modifiers = 0
        if (readControlKey()) modifiers = modifiers or com.termux.terminal.KeyHandler.KEYMOD_CTRL
        if (readAltKey()) modifiers = modifiers or com.termux.terminal.KeyHandler.KEYMOD_ALT
        view.handleKeyCode(keyCode, modifiers)
    }

    fun type(codePoint: Int) {
        terminalView?.inputCodePoint(codePoint, false, false)
    }

    fun close() {
        if (closed) return
        closed = true
        socket?.close()
        val id = ptyID
        scope.cancel()
        if (id != null) CoroutineScope(Dispatchers.IO).launch { runCatching { client.remove(server, directory, id) } }
    }

    private suspend fun connect() {
        val id = ptyID ?: return
        socket = try {
            client.connect(server, directory, id, cursor, this)
        } catch (error: Exception) {
            AppLog.network.error("Terminal connect failed: ${error.javaClass.simpleName}")
            reconnectLater()
            return
        }
        status = Status.Connected
        retries = 0
    }

    private var retries = 0

    private fun reconnectLater() {
        if (closed || status == Status.Ended) return
        status = Status.Reconnecting
        val wait = (1000L shl retries.coerceAtMost(4)).coerceAtMost(15_000L)
        retries++
        scope.launch {
            delay(wait)
            connect()
        }
    }

    private fun sendSize() {
        val id = ptyID ?: return
        val (columns, rows) = size ?: return
        resizeJob?.cancel()
        resizeJob = scope.launch {
            runCatching { client.resize(server, directory, id, columns, rows) }
        }
    }

    // TerminalSession.Transport

    override fun write(data: ByteArray, offset: Int, count: Int) {
        socket?.send(String(data, offset, count, Charsets.UTF_8))
    }

    override fun resize(columns: Int, rows: Int) {
        if (size == columns to rows) return
        size = columns to rows
        sendSize()
    }

    // PtyListener, on OkHttp's thread.

    override fun onOutput(text: String) {
        main.post {
            if (closed) return@post
            cursor += text.length
            val bytes = text.toByteArray(Charsets.UTF_8)
            session.append(bytes, bytes.size)
        }
    }

    override fun onCursor(cursor: Long) {
        main.post { this.cursor = cursor }
    }

    override fun onClosed(ended: Boolean) {
        main.post {
            if (closed) return@post
            socket = null
            if (ended) {
                status = Status.Ended
                session.finish("\r\n[${localized(R.string.session_terminal_ended)}]\r\n")
            } else {
                reconnectLater()
            }
        }
    }

    // TerminalSessionClient

    override fun onTextChanged(changedSession: TerminalSession) {
        terminalView?.onScreenUpdated()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {
        title = changedSession.title?.takeIf { it.isNotBlank() }
    }

    override fun onSessionFinished(finishedSession: TerminalSession) = Unit

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        if (text != null) clipboard?.setPrimaryClip(ClipData.newPlainText(null, text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(terminalView?.context)?.toString() ?: return
        this.session.emulator?.paste(text)
    }

    override fun onBell(session: TerminalSession) = Unit

    override fun onColorsChanged(session: TerminalSession) {
        terminalView?.invalidate()
    }

    override fun onTerminalCursorStateChange(state: Boolean) = Unit

    override fun getTerminalCursorStyle(): Int? = null

    // TerminalViewClient

    // Termux's pinch: each step past 10% changes the size by 2 px, then the gesture starts over.
    override fun onScale(scale: Float): Float {
        val view = terminalView ?: return 1f
        if (scale in 0.9f..1.1f) return scale
        val next = (textSize + if (scale > 1f) 2 else -2).coerceIn(sp(view.context, MIN_TEXT_SIZE_SP), sp(view.context, MAX_TEXT_SIZE_SP))
        if (next != textSize) {
            textSize = next
            view.setTextSize(next)
        }
        return 1f
    }

    private fun sp(context: Context, value: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics).toInt()

    override fun onSingleTapUp(e: MotionEvent) {
        val view = terminalView ?: return
        view.requestFocus()
        view.context.getSystemService(InputMethodManager::class.java)?.showSoftInput(view, 0)
    }

    override fun shouldBackButtonBeMappedToEscape() = false

    override fun shouldEnforceCharBasedInput() = true

    override fun shouldUseCtrlSpaceWorkaround() = false

    override fun isTerminalViewSelected() = true

    override fun copyModeChanged(copyMode: Boolean) = Unit

    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession) = false

    override fun onKeyUp(keyCode: Int, e: KeyEvent) = false

    override fun onLongPress(event: MotionEvent) = false

    override fun readControlKey(): Boolean = control.also { if (it) control = false }

    override fun readAltKey(): Boolean = alt.also { if (it) alt = false }

    override fun readShiftKey() = false

    override fun readFnKey() = false

    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = false

    override fun onEmulatorSet() = Unit

    // Termux's own diagnostics can quote terminal output, which never goes to the log.
    override fun logError(tag: String?, message: String?) = Unit
    override fun logWarn(tag: String?, message: String?) = Unit
    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
    override fun logStackTrace(tag: String?, e: Exception?) = Unit

    private companion object {
        const val TRANSCRIPT_ROWS = 2000
        const val TEXT_SIZE_SP = 13f
        const val MIN_TEXT_SIZE_SP = 8f
        const val MAX_TEXT_SIZE_SP = 28f
    }
}
