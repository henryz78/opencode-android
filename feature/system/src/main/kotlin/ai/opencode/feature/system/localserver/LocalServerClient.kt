package ai.opencode.feature.system.localserver

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/**
 * The OpenCode server on this phone (experimental, debug builds only): Debian under PRoot running
 * `opencode serve` on 127.0.0.1. Commands return at once; [status] reports their progress, and
 * the work carries on while the app is in the background.
 */
class LocalServerClient(
    /** A 64-bit ARM phone and a build that ships PRoot (debug builds). */
    val isSupported: () -> Boolean,
    val status: () -> Flow<LocalServerStatus>,
    /** Downloads and sets up Debian, OpenCode and its tools. */
    val install: () -> Unit,
    /** Installs first when needed, then starts the server. */
    val start: () -> Unit,
    /** Stops the server, or cancels an install. */
    val stop: () -> Unit,
    /** Stops it and deletes everything it downloaded. */
    val uninstall: () -> Unit,
    /** The newest lines of the install or server log. */
    val log: suspend () -> String,
) {
    companion object Key : DependencyKey<LocalServerClient> {
        internal val runtime: LocalServerRuntime by lazy { LocalServerRuntime(dependency(AppContext)) }

        override val liveValue: LocalServerClient by lazy {
            val context = dependency(AppContext)
            fun keepingAlive(command: () -> Unit): () -> Unit = {
                command()
                LocalServerService.keepAlive(context)
            }
            LocalServerClient(
                isSupported = { runtime.isSupported },
                status = { runtime.status },
                install = keepingAlive(runtime::install),
                start = keepingAlive(runtime::start),
                stop = runtime::stop,
                uninstall = runtime::uninstall,
                log = { withContext(Dispatchers.IO) { runtime.logTail() } },
            )
        }

        override val testValue = LocalServerClient(
            isSupported = { false },
            status = { flowOf(LocalServerStatus.Unsupported) },
            install = {},
            start = {},
            stop = {},
            uninstall = {},
            log = { "" },
        )
    }
}
