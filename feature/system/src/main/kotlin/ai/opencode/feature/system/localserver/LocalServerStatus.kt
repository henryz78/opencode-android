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

    /** [updateFailure]: the last update failed before the server was stopped for it. */
    data class Running(val server: OpenCodeServer, val updateFailure: LocalServerFailure? = null) : LocalServerStatus

    data class Failed(val failure: LocalServerFailure, val installed: Boolean) : LocalServerStatus

    /** Exporting or importing a backup, with the server stopped meanwhile. */
    data class BackingUp(val step: LocalServerBackupStep) : LocalServerStatus

    val isInstalled: Boolean
        get() = when (this) {
            Stopped, Starting, is Running, is BackingUp -> true
            is Failed -> installed
            Unsupported, NotInstalled, is Installing -> false
        }

    /** Work the foreground service keeps the process alive for. */
    val isBusy: Boolean get() = this is Installing || this == Starting || this is Running || this is BackingUp

    companion object {
        /** A server the update never stopped is still running: it keeps Stop and the foreground service. */
        fun afterFailedUpdate(
            before: LocalServerStatus,
            serverIsAlive: Boolean,
            failure: LocalServerFailure,
            installed: Boolean,
        ): LocalServerStatus =
            if (before is Running && serverIsAlive) before.copy(updateFailure = failure) else Failed(failure, installed)
    }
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

enum class LocalServerBackupStep { exporting, savingCurrent, importing }

sealed interface LocalServerBackupOutcome {
    data object Exported : LocalServerBackupOutcome

    /** [savedAs]: the file in Downloads/OpenCode holding what the import replaced, or null when there was nothing. */
    data class Imported(val savedAs: String?) : LocalServerBackupOutcome

    data class Failed(val failure: LocalServerBackupFailure, val importing: Boolean) : LocalServerBackupOutcome
}

enum class LocalServerBackupFailure {
    /** Not a file this app exported. */
    notABackup,
    /** The picked file couldn't be read. */
    read,
    /** The backup couldn't be written (no space, or the destination refused it). */
    write,
    /** The data an import replaces couldn't be saved first, so nothing was imported. */
    saveCurrent,
    /** Unpacking failed; the data from before is back in place. */
    restore,
    /** Install and restore: the install failed. */
    install,
    /** Other work (an install, an update) is still running. */
    busy,
    /** Stopped before it finished; an import puts the data from before back. */
    cancelled,
}
