package ai.opencode.feature.system.localserver

import ai.opencode.server.OpenCodeServer

/** Where the on-device server is: installed or not, and whether it's running. */
sealed interface LocalServerStatus {
    /** Not this build or this phone: no PRoot, or not arm64. */
    data object Unsupported : LocalServerStatus

    data object NotInstalled : LocalServerStatus

    data class Installing(val step: LocalServerInstallStep, val fraction: Float?) : LocalServerStatus

    /** Installed and not running. */
    data object Stopped : LocalServerStatus

    data object Starting : LocalServerStatus

    data class Running(val server: OpenCodeServer) : LocalServerStatus

    data class Failed(val failure: LocalServerFailure, val installed: Boolean) : LocalServerStatus

    val isInstalled: Boolean
        get() = when (this) {
            Stopped, Starting, is Running -> true
            is Failed -> installed
            Unsupported, NotInstalled, is Installing -> false
        }

    /** Work the foreground service keeps the process alive for. */
    val isBusy: Boolean get() = this is Installing || this == Starting || this is Running
}

enum class LocalServerInstallStep { downloadingSystem, unpackingSystem, downloadingOpenCode, installingPackages }

enum class LocalServerFailure {
    /** No download URL answered with the pinned bytes. */
    download,
    /** Not enough free space. */
    storage,
    /** apt inside Debian failed. */
    packages,
    /** opencode exited, or never answered, after it was started. */
    start,
    other,
}
