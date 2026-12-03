package ai.opencode.feature.system.localserver

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.server.OpenCodeServer
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/**
 * The OpenCode server on this phone: Debian under PRoot running
 * `opencode serve` on 127.0.0.1. Commands return at once; [status] reports their progress, and
 * the work carries on while the app is in the background.
 */
class LocalServerClient(
    /** A 64-bit ARM phone (the only ABI PRoot ships for). */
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
    /**
     * When [server] is this phone's own and it isn't running (the app's process ended and took it
     * along), starts it and waits until it answers or fails. Returns it as it runs now (its
     * address and password, which a saved entry may have older ones of), or null: not this
     * phone's, stopped by the user, or failed.
     */
    val ensureRunning: suspend (server: OpenCodeServer) -> OpenCodeServer? = { null },
    /** Battery optimization still applies to the app, so Doze and the maker's power saving may stop the server. */
    val isBackgroundRestricted: () -> Boolean = { false },
    /** Asks Android to let the app run unrestricted in the background. */
    val requestBackgroundExemption: () -> Unit = {},
    /** The app may use all of the phone's shared storage, which the server then sees at /sdcard. */
    val hasStorageAccess: () -> Boolean = { false },
    /** Opens Android's All files access page for the app. */
    val requestStorageAccess: () -> Unit = {},
    /** Restarts a running server that started before storage access was granted. */
    val restartForStorage: () -> Unit = {},
    /** Downloads and apt prefer mirrors in China (Docker registry mirrors, npmmirror, Tsinghua). */
    val usesChinaMirrors: () -> Boolean = { false },
    val setUsesChinaMirrors: (Boolean) -> Unit = {},
    /** The installed opencode's version, or null. */
    val installedVersion: suspend () -> String? = { null },
    /** A newer OpenCode 2 on npm, or null (none, or offline). */
    val availableUpdate: suspend () -> OpenCodeRelease? = { null },
    /** Replaces opencode with the release, keeping Debian and the sessions. */
    val update: (OpenCodeRelease) -> Unit = {},
    /** The manifest of the backup at a content URI, or null when it isn't one or can't be read. */
    val readBackup: suspend (uri: String) -> LocalServerBackupManifest? = { null },
    /** There are settings, sessions or projects an import would replace, so it saves them first. */
    val hasBackupData: suspend () -> Boolean = { false },
    /** Writes a backup to a content URI (settings only, or everything with projects), stopping the server meanwhile. */
    val exportBackup: suspend (uri: String, includesProjects: Boolean) -> LocalServerBackupOutcome =
        { _, _ -> LocalServerBackupOutcome.Failed(LocalServerBackupFailure.busy, importing = false) },
    /** Imports a backup, saving what it replaces to Downloads/OpenCode first. */
    val importBackup: suspend (uri: String) -> LocalServerBackupOutcome =
        { LocalServerBackupOutcome.Failed(LocalServerBackupFailure.busy, importing = true) },
    /** Installs, then imports a backup before the server first starts. */
    val installAndRestore: suspend (uri: String) -> LocalServerBackupOutcome =
        { LocalServerBackupOutcome.Failed(LocalServerBackupFailure.busy, importing = true) },
    /** [server] is this phone's own. */
    val owns: (server: OpenCodeServer) -> Boolean = { false },
    /** Files below a folder of the server's global OpenCode folder (`~/.config/opencode`), relative to it. */
    val listConfigFiles: suspend (folder: String) -> List<String> = { emptyList() },
    /** A text file in that folder, or null when there's none. */
    val readConfigFile: suspend (path: String) -> String? = { null },
    val writeConfigFile: suspend (path: String, text: String) -> Unit = { _, _ -> },
    /** Deletes a file, or a folder with everything in it. */
    val deleteConfigFile: suspend (path: String) -> Unit = {},
) {
    companion object Key : DependencyKey<LocalServerClient> {
        internal val runtime: LocalServerRuntime by lazy { LocalServerRuntime(dependency(AppContext)) }

        override val liveValue: LocalServerClient by lazy {
            val context = dependency(AppContext)
            val configFiles = LocalServerConfigFiles.of(LocalServerPaths(context))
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
                isBackgroundRestricted = {
                    val power = context.getSystemService(PowerManager::class.java)
                    power != null && !power.isIgnoringBatteryOptimizations(context.packageName)
                },
                requestBackgroundExemption = {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                },
                hasStorageAccess = { runtime.hasStorageAccess },
                requestStorageAccess = {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                },
                restartForStorage = runtime::restartForStorage,
                usesChinaMirrors = { runtime.usesChinaMirrors },
                setUsesChinaMirrors = { runtime.usesChinaMirrors = it },
                installedVersion = { withContext(Dispatchers.IO) { runtime.installedVersion() } },
                availableUpdate = { runtime.availableUpdate() },
                update = { release ->
                    runtime.update(release)
                    LocalServerService.keepAlive(context)
                },
                readBackup = { uri ->
                    withContext(Dispatchers.IO) {
                        try {
                            context.contentResolver.openInputStream(uri.toUri())?.use(LocalServerBackup::readManifest)
                        } catch (_: java.io.IOException) {
                            null
                        } catch (_: SecurityException) {
                            null
                        }
                    }
                },
                hasBackupData = { withContext(Dispatchers.IO) { runtime.hasBackupData() } },
                exportBackup = { uri, includesProjects ->
                    val work = runtime.exportBackup(uri.toUri(), includesProjects)
                    LocalServerService.keepAlive(context)
                    work.await()
                },
                importBackup = { uri ->
                    val work = runtime.importBackup(uri.toUri())
                    LocalServerService.keepAlive(context)
                    work.await()
                },
                installAndRestore = { uri ->
                    val work = runtime.installAndRestore(uri.toUri())
                    LocalServerService.keepAlive(context)
                    work.await()
                },
                owns = { server -> runtime.owns(server) },
                listConfigFiles = { folder -> withContext(Dispatchers.IO) { configFiles.list(folder) } },
                readConfigFile = { path -> withContext(Dispatchers.IO) { configFiles.read(path) } },
                writeConfigFile = { path, text -> withContext(Dispatchers.IO) { configFiles.write(path, text) } },
                deleteConfigFile = { path -> withContext(Dispatchers.IO) { configFiles.delete(path) } },
                ensureRunning = { server ->
                    if (withContext(Dispatchers.IO) { runtime.owns(server) }) {
                        runtime.ensureRunning(onStart = { LocalServerService.keepAlive(context) })
                            ?.let { running -> server.copy(url = running.url, password = running.password, alternateURLs = emptyList(), preferredURLs = emptyList()) }
                    } else {
                        null
                    }
                },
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
