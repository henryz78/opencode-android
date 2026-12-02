package ai.opencode.feature.system.localserver

import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeServer
import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Installs and runs OpenCode 2 on this phone, inside Debian under PRoot: no root, no Termux. One
 * per process ([LocalServerClient.liveValue]); work runs on its own scope so it carries on while
 * no screen watches it, and [LocalServerService] keeps the process in the foreground meanwhile.
 */
internal class LocalServerRuntime(private val context: Context) {
    private val paths = LocalServerPaths(context)
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            AppLog.app.error("Local server work failed: ${error.javaClass.simpleName}")
            _status.value = LocalServerStatus.Failed(LocalServerFailure.other, installed = isInstalled())
        },
    )
    private val mutex = Mutex()
    private val _status = MutableStateFlow(initialStatus())
    val status: StateFlow<LocalServerStatus> = _status.asStateFlow()

    init {
        scope.launch {
            status.map { it.isInstalled }.distinctUntilChanged().drop(1)
                .collect { LocalServerDocumentsProvider.notifyRootsChanged(context) }
        }
    }
    private var job: Job? = null
    @Volatile private var process: Process? = null

    val isSupported: Boolean
        get() = Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a") && paths.proot.isFile && paths.loader.isFile

    private fun initialStatus(): LocalServerStatus = when {
        !isSupported -> LocalServerStatus.Unsupported
        isInstalled() -> LocalServerStatus.Stopped
        else -> LocalServerStatus.NotInstalled
    }

    // Each sets a busy status before returning, so LocalServerService, started next, doesn't see
    // the idle one and stop.
    fun install() = launch(LocalServerStatus.Installing(LocalServerInstallStep.downloadingSystem, null)) { installNow() }

    fun start() {
        stoppedByUser.delete()
        val first = if (isInstalled()) LocalServerStatus.Starting else LocalServerStatus.Installing(LocalServerInstallStep.downloadingSystem, null)
        launch(first) { if (!isInstalled()) installNow(); if (isInstalled()) startNow() }
    }

    /** Stops the server (or an install) and keeps it stopped until [start]: no automatic restart. */
    fun stop() {
        if (paths.base.isDirectory) try { stoppedByUser.createNewFile() } catch (_: IOException) {}
        job?.cancel()
        // Taken first, so watch() sees a stop, not an exit.
        val running = process
        process = null
        scope.launch(Dispatchers.IO) {
            // A running apt or opencode holds the lock in waitFor; ending them lets that return.
            running?.destroy()
            killLocalProcesses()
            mutex.withLock {
                stopProcess()
                if (!_status.value.isBusy) return@withLock
                _status.value = initialStatus()
            }
        }
    }

    fun uninstall() {
        job?.cancel()
        val running = process
        process = null
        scope.launch(Dispatchers.IO) {
            running?.destroy()
            killLocalProcesses()
            mutex.withLock {
                stopProcess()
                deleteTree(paths.base.toPath())
                _status.value = initialStatus()
                AppLog.app.notice("Local server removed")
            }
        }
    }

    private val mirrorsFile: File get() = File(context.filesDir, "local-server-mirrors")

    /** Downloads and apt prefer mirrors in China. Defaults to on in China's time zones until the user chooses. */
    var usesChinaMirrors: Boolean
        get() = try {
            mirrorsFile.takeIf { it.isFile }?.readText()?.trim()?.let { it == "china" }
        } catch (_: IOException) {
            null
        } ?: (java.util.TimeZone.getDefault().id in LocalServerArtifacts.chinaTimeZones)
        set(value) {
            try { mirrorsFile.writeText(if (value) "china" else "default") } catch (_: IOException) {}
            // apt reads its sources at the next install or update; rewrite them now if Debian is there.
            if (paths.rootfs.isDirectory) try { writeAptSources(value) } catch (_: IOException) {}
        }

    /** The app may read and write all of the phone's shared storage ("All files access"). */
    val hasStorageAccess: Boolean get() = Environment.isExternalStorageManager()

    @Volatile private var startedWithStorage = false

    /** Restarts a running server that was started before storage access was granted, so /sdcard appears. */
    fun restartForStorage() {
        if (!hasStorageAccess || startedWithStorage || _status.value !is LocalServerStatus.Running) return
        launch(LocalServerStatus.Starting, whileRunning = true) {
            stopProcess()
            startNow()
        }
    }

    /**
     * Whether [server] is this phone's own: 127.0.0.1 on one of the ports it uses, user opencode,
     * while it's installed. Not by password, so an entry saved with an older one is still found.
     */
    fun owns(server: OpenCodeServer): Boolean {
        if (!isSupported || server.username != USERNAME) return false
        val address = server.url.removePrefix("http://").trimEnd('/')
        if (address.substringBefore(':') != "127.0.0.1") return false
        val port = address.substringAfter(':', "").toIntOrNull() ?: return false
        if (port !in PREFERRED_PORT until PREFERRED_PORT + PORT_ATTEMPTS) return false
        return _status.value.isInstalled || _status.value is LocalServerStatus.Installing
    }

    /**
     * Starts the server when it's installed and stopped (the process it ran in ended, say), then
     * waits until it answers or fails. Returns at once while an install is still going.
     */
    suspend fun ensureRunning(onStart: () -> Unit, timeoutSeconds: Long = START_TIMEOUT_SECONDS + 10): OpenCodeServer? {
        val current = _status.value
        val stopped = current == LocalServerStatus.Stopped || (current is LocalServerStatus.Failed && current.installed)
        if (stopped && !stoppedByUser.exists()) {
            start()
            onStart()
        }
        if (_status.value == LocalServerStatus.Starting) {
            withTimeoutOrNull(TimeUnit.SECONDS.toMillis(timeoutSeconds)) {
                _status.first { it != LocalServerStatus.Starting }
            }
        }
        return (_status.value as? LocalServerStatus.Running)?.server
    }

    /** The newest lines of the install and server logs, for the sheet. */
    fun logTail(lines: Int = 80): String {
        val log = listOf(paths.installLog, paths.serverLog).filter { it.isFile }.maxByOrNull { it.lastModified() } ?: return ""
        return try {
            log.readLines().takeLast(lines).joinToString("\n")
        } catch (_: IOException) {
            ""
        }
    }

    /** Null when other work is running, or this phone can't run the server. */
    private fun launch(first: LocalServerStatus, whileRunning: Boolean = false, work: suspend () -> Unit): Job? {
        if (!isSupported || job?.isActive == true || (!whileRunning && process?.isAlive == true)) return null
        _status.value = first
        return scope.launch {
            mutex.withLock {
                try {
                    work()
                } catch (cancelled: CancellationException) {
                    stopProcess()
                    _status.value = initialStatus()
                    throw cancelled
                }
            }
        }.also { job = it }
    }

    // Backup

    /** Anything an import would replace that's worth saving first. */
    fun hasBackupData(): Boolean = isInstalled() && LocalServerBackup.hasData(paths.home)

    /** Writes a backup to [target], with the server stopped meanwhile. */
    fun exportBackup(target: Uri, includesProjects: Boolean): Deferred<LocalServerBackupOutcome> =
        backup(LocalServerStatus.BackingUp(LocalServerBackupStep.exporting), importing = false) {
            if (!isInstalled()) return@backup LocalServerBackupOutcome.Failed(LocalServerBackupFailure.busy, importing = false)
            val manifest = manifest(includesProjects)
            try {
                val output = context.contentResolver.openOutputStream(target, "wt") ?: throw IOException("no stream for the destination")
                output.use { writeBackup(manifest, it) }
                AppLog.app.notice("Local server data exported (${manifest.paths.size} paths, projects ${manifest.includesProjects})")
                LocalServerBackupOutcome.Exported
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                note(paths.installLog, "Export failed: ${error.javaClass.simpleName}: ${error.message}")
                AppLog.app.error("Local server export failed: ${error.javaClass.simpleName}")
                try { android.provider.DocumentsContract.deleteDocument(context.contentResolver, target) } catch (_: Exception) {}
                LocalServerBackupOutcome.Failed(LocalServerBackupFailure.write, importing = false)
            }
        }

    /** Replaces what [source] holds, saving everything in the home folder to Downloads first when there's anything. */
    fun importBackup(source: Uri): Deferred<LocalServerBackupOutcome> =
        backup(LocalServerStatus.BackingUp(LocalServerBackupStep.importing), importing = true) {
            if (!isInstalled()) return@backup LocalServerBackupOutcome.Failed(LocalServerBackupFailure.busy, importing = true)
            importNow({ context.contentResolver.openInputStream(source) ?: throw IOException("no stream for the backup") }, saveCurrent = true)
        }

    /** Installs, then imports [source] before the server first starts. */
    fun installAndRestore(source: Uri): Deferred<LocalServerBackupOutcome> =
        backup(LocalServerStatus.Installing(LocalServerInstallStep.downloadingSystem, null), importing = true) {
            val copy = paths.restoreCopy
            try {
                paths.base.mkdirs()
                (context.contentResolver.openInputStream(source) ?: throw IOException("no stream for the backup")).use { input ->
                    copy.outputStream().use { input.copyTo(it) }
                }
                if (copy.inputStream().use(LocalServerBackup::readManifest) == null) {
                    return@backup LocalServerBackupOutcome.Failed(LocalServerBackupFailure.notABackup, importing = true)
                }
                installNow()
                if (!isInstalled()) return@backup LocalServerBackupOutcome.Failed(LocalServerBackupFailure.install, importing = true)
                importNow({ copy.inputStream() }, saveCurrent = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                note(paths.installLog, "Couldn’t read the backup: ${error.javaClass.simpleName}: ${error.message}")
                LocalServerBackupOutcome.Failed(LocalServerBackupFailure.read, importing = true)
            } finally {
                copy.delete()
            }
        }

    /**
     * Runs [work] with the server stopped, then starts it again if it was running. The result
     * arrives when [work] ends, or as cancelled when Stop ends it first.
     */
    private fun backup(
        first: LocalServerStatus,
        importing: Boolean,
        work: suspend () -> LocalServerBackupOutcome,
    ): Deferred<LocalServerBackupOutcome> {
        val result = CompletableDeferred<LocalServerBackupOutcome>()
        val wasRunning = process?.isAlive == true
        val started = launch(first, whileRunning = true) {
            stopProcess()
            paths.base.mkdirs()
            paths.installLog.writeText("")
            val outcome = try {
                work()
            } finally {
                // Install and restore keeps a failed install’s status; one that never began goes back.
                if (_status.value is LocalServerStatus.BackingUp || _status.value is LocalServerStatus.Installing) _status.value = initialStatus()
            }
            result.complete(outcome)
            if (wasRunning && isInstalled() && !stoppedByUser.exists()) startNow()
        }
        if (started == null) result.complete(LocalServerBackupOutcome.Failed(LocalServerBackupFailure.busy, importing))
        else started.invokeOnCompletion { result.complete(LocalServerBackupOutcome.Failed(LocalServerBackupFailure.cancelled, importing)) }
        return result
    }

    private fun manifest(includesProjects: Boolean) = LocalServerBackupManifest(
        includesProjects = includesProjects,
        created = Instant.now(),
        opencodeVersion = installedVersion(),
        paths = LocalServerBackup.paths(paths.home, includesProjects),
    )

    /** Debian's tar writes the manifest and [manifest]'s paths, gzipped, to [output]. */
    private suspend fun writeBackup(manifest: LocalServerBackupManifest, output: OutputStream) {
        val file = File(paths.rootfs, LocalServerBackup.MANIFEST_NAME)
        file.writeText(manifest.toJson())
        try {
            val exit = runTar(LocalServerBackup.exportCommand(manifest.paths), input = null, output = output)
            // 1: a file changed while it was read; the archive is still whole.
            if (exit != 0 && exit != 1) throw IOException("tar exited with $exit")
        } finally {
            file.delete()
        }
    }

    private suspend fun importNow(open: () -> InputStream, saveCurrent: Boolean): LocalServerBackupOutcome {
        val manifest = try {
            open().use(LocalServerBackup::readManifest)
        } catch (error: Exception) {
            note(paths.installLog, "Couldn’t read the backup: ${error.javaClass.simpleName}: ${error.message}")
            return LocalServerBackupOutcome.Failed(LocalServerBackupFailure.read, importing = true)
        } ?: return LocalServerBackupOutcome.Failed(LocalServerBackupFailure.notABackup, importing = true)
        val home = paths.home.apply { mkdirs() }
        var savedAs: String? = null
        if (saveCurrent && LocalServerBackup.hasData(home)) {
            _status.value = LocalServerStatus.BackingUp(LocalServerBackupStep.savingCurrent)
            savedAs = try {
                saveToDownloads(manifest(includesProjects = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                note(paths.installLog, "Couldn’t save the current data: ${error.javaClass.simpleName}: ${error.message}")
                AppLog.app.error("Local server import stopped: saving the current data failed (${error.javaClass.simpleName})")
                return LocalServerBackupOutcome.Failed(LocalServerBackupFailure.saveCurrent, importing = true)
            }
        }
        _status.value = LocalServerStatus.BackingUp(LocalServerBackupStep.importing)
        val replaced = LocalServerBackup.replaced(home, manifest)
        val aside = paths.beforeImport
        // A leftover from an import the process didn't live through; that import saved its data first.
        deleteTree(aside.toPath())
        try {
            for (path in replaced) move(File(home, path), File(aside, path))
            if (manifest.paths.isNotEmpty()) {
                val exit = open().use { runTar(LocalServerBackup.importCommand(manifest.paths), input = it, output = null) }
                if (exit != 0) throw IOException("tar exited with $exit")
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { putBack(home, manifest.paths + replaced, replaced) }
            throw cancelled
        } catch (error: Exception) {
            note(paths.installLog, "Import failed: ${error.javaClass.simpleName}: ${error.message}")
            AppLog.app.error("Local server import failed: ${error.javaClass.simpleName}")
            withContext(NonCancellable) { putBack(home, manifest.paths + replaced, replaced) }
            return LocalServerBackupOutcome.Failed(LocalServerBackupFailure.restore, importing = true)
        }
        deleteTree(aside.toPath())
        AppLog.app.notice("Local server data imported (${manifest.paths.size} paths, saved first ${savedAs != null})")
        return LocalServerBackupOutcome.Imported(savedAs)
    }

    /** Removes what an import unpacked and moves [replaced] back from where it was set aside. */
    private fun putBack(home: File, unpacked: List<String>, replaced: List<String>) {
        for (path in unpacked.distinct()) if (LocalServerBackup.isInside(home, path)) deleteTree(File(home, path).toPath())
        try {
            for (path in replaced) {
                val saved = File(paths.beforeImport, path)
                if (LocalServerBackup.exists(saved)) move(saved, File(home, path))
            }
            deleteTree(paths.beforeImport.toPath())
        } catch (error: IOException) {
            // What's left stays in before-import; the copy in Downloads has it too.
            note(paths.installLog, "Couldn’t put the data back: ${error.javaClass.simpleName}: ${error.message}")
            AppLog.app.error("Local server import couldn't put the data back: ${error.javaClass.simpleName}")
        }
    }

    /** Moves a file, folder or link (not what it points to). */
    private fun move(from: File, to: File) {
        to.parentFile?.mkdirs()
        Files.move(from.toPath(), to.toPath())
    }

    /** Writes a backup with everything to Downloads/OpenCode and returns its name there. */
    private suspend fun saveToDownloads(manifest: LocalServerBackupManifest): String {
        val resolver = context.contentResolver
        val name = LocalServerBackup.savedFileName(Instant.now())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, LocalServerBackup.MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${LocalServerBackup.SAVED_FOLDER}")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Downloads refused the file")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("no stream for the file")).use { writeBackup(manifest, it) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (error: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw error
        }
        return resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: name
    }

    /**
     * Runs Debian's tar with [input] on its stdin and its stdout into [output]; its messages go to
     * the install log. Without the phone's storage bound, so a link to /sdcard leads nowhere.
     */
    private suspend fun runTar(command: List<String>, input: InputStream?, output: OutputStream?): Int {
        val running = spawn(command, paths.installLog, piped = true, sharedStorage = false)
        process = running
        var outputError: IOException? = null
        val feeding = kotlin.concurrent.thread(name = "local-server-tar-in") {
            try {
                running.outputStream.use { stdin -> input?.copyTo(stdin) }
            } catch (_: IOException) {
                // tar ended early; its exit code says why.
            }
        }
        val draining = kotlin.concurrent.thread(name = "local-server-tar-out") {
            try {
                running.inputStream.use { stdout -> stdout.copyTo(output ?: OutputStream.nullOutputStream()) }
            } catch (error: IOException) {
                outputError = error
                running.destroy()
            }
        }
        return try {
            val exit = runInterruptible(Dispatchers.IO) { running.waitFor() }
            runInterruptible(Dispatchers.IO) { feeding.join(); draining.join() }
            outputError?.let { throw it }
            exit
        } finally {
            if (process === running) process = null
        }
    }

    // Install

    private fun isInstalled(): Boolean {
        val state = readState()
        return paths.rootfs.isDirectory && paths.opencode.isFile &&
            state.getProperty(KEY_OPENCODE) != null &&
            state.getProperty(KEY_PACKAGES) == LocalServerArtifacts.aptPackages.joinToString(",")
    }

    /** The installed opencode's version, or null. */
    fun installedVersion(): String? = readState().getProperty(KEY_OPENCODE)?.takeIf { paths.opencode.isFile }

    /** The newest OpenCode 2 on npm when it's newer than the installed one, or null (also offline). */
    suspend fun availableUpdate(): OpenCodeRelease? = withContext(Dispatchers.IO) {
        val installed = installedVersion() ?: return@withContext null
        for (url in LocalServerArtifacts.opencodeLatestURLs(usesChinaMirrors)) {
            val release = try { fetchRelease(url) } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
                ?: continue
            val major = release.version.substringBefore('.').toIntOrNull()
            if (major != LocalServerArtifacts.OPENCODE_MAJOR) return@withContext null
            return@withContext release.takeIf { LocalServerArtifacts.compareVersions(it.version, installed) > 0 }
        }
        null
    }

    /** Replaces opencode with [release], keeping Debian and the sessions, and starts it again if it was running. */
    fun update(release: OpenCodeRelease) {
        val before = _status.value
        launch(LocalServerStatus.Installing(LocalServerInstallStep.downloadingOpenCode, 0f), whileRunning = true) {
            val wasRunning = process?.isAlive == true || _status.value is LocalServerStatus.Running
            val artifact = LocalServerArtifacts.opencode(release.version, release.digest, release.size, usesChinaMirrors)
            try {
                paths.installLog.writeText("")
                val archive = download(artifact, LocalServerInstallStep.downloadingOpenCode)
                stopProcess()
                _status.value = LocalServerStatus.Installing(LocalServerInstallStep.downloadingOpenCode, null)
                unpackOpenCode(archive)
                val state = readState()
                state.setProperty(KEY_OPENCODE, release.version)
                writeState(state)
                archive.delete()
                AppLog.app.notice("Local server updated to opencode ${release.version}")
            } catch (error: IOException) {
                note(paths.installLog, "Failed: ${error.javaClass.simpleName}: ${error.message}")
                AppLog.app.error("Local server update failed: ${error.javaClass.simpleName}")
                _status.value = LocalServerStatus.afterFailedUpdate(
                    before,
                    serverIsAlive = process?.isAlive == true,
                    failure = (error as? InstallFailure)?.failure ?: LocalServerFailure.download,
                    installed = isInstalled(),
                )
                return@launch
            }
            _status.value = LocalServerStatus.Stopped
            if (wasRunning && !stoppedByUser.exists()) startNow()
        }
    }

    private fun fetchRelease(url: String): OpenCodeRelease? {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Accept", "application/json")
        try {
            if (connection.responseCode != 200) return null
            val text = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val json = Json.parseToJsonElement(text).jsonObject
            val version = json["version"]?.jsonPrimitive?.content ?: return null
            val dist = json["dist"]?.jsonObject ?: return null
            val digest = dist["integrity"]?.jsonPrimitive?.content?.let(LocalServerArtifacts::sha512Hex) ?: return null
            val size = dist["size"]?.jsonPrimitive?.longOrNull ?: 0L
            return OpenCodeRelease(version, digest, size)
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun installNow() {
        paths.base.mkdirs()
        paths.installLog.writeText("")
        try {
            val state = readState()
            if (state.getProperty(KEY_ROOTFS) != LocalServerArtifacts.debianRootfs.digest || !paths.rootfs.isDirectory) {
                requireSpace(REQUIRED_FREE_BYTES)
                val archive = download(LocalServerArtifacts.debianRootfs(usesChinaMirrors), LocalServerInstallStep.downloadingSystem)
                unpackRootfs(archive)
                state.setProperty(KEY_ROOTFS, LocalServerArtifacts.debianRootfs.digest)
                state.remove(KEY_OPENCODE)
                state.remove(KEY_PACKAGES)
                writeState(state)
                archive.delete()
            }
            configureRootfs()
            val installedOpenCode = state.getProperty(KEY_OPENCODE)
            if (installedOpenCode == null || !paths.opencode.isFile ||
                LocalServerArtifacts.compareVersions(installedOpenCode, LocalServerArtifacts.OPENCODE_VERSION) < 0
            ) {
                val pinned = LocalServerArtifacts.opencode
                val archive = download(
                    LocalServerArtifacts.opencode(LocalServerArtifacts.OPENCODE_VERSION, pinned.digest, pinned.size, usesChinaMirrors),
                    LocalServerInstallStep.downloadingOpenCode,
                )
                unpackOpenCode(archive)
                state.setProperty(KEY_OPENCODE, LocalServerArtifacts.OPENCODE_VERSION)
                writeState(state)
                archive.delete()
            }
            val packages = LocalServerArtifacts.aptPackages.joinToString(",")
            if (state.getProperty(KEY_PACKAGES) != packages) {
                _status.value = LocalServerStatus.Installing(LocalServerInstallStep.installingPackages, null)
                val exit = runGuest(ProotCommand.aptInstall(LocalServerArtifacts.aptPackages), paths.installLog)
                // Stop ends apt too; that's a cancel, not a failure.
                currentCoroutineContextEnsureActive()
                if (exit != 0) throw InstallFailure(LocalServerFailure.packages, "apt exited with $exit")
                state.setProperty(KEY_PACKAGES, packages)
                writeState(state)
            }
            _status.value = LocalServerStatus.Stopped
            AppLog.app.notice("Local server installed (opencode ${state.getProperty(KEY_OPENCODE)})")
        } catch (failure: InstallFailure) {
            note(paths.installLog, "Failed: ${failure.message}")
            AppLog.app.error("Local server install failed: ${failure.failure}")
            _status.value = LocalServerStatus.Failed(failure.failure, installed = false)
        } catch (error: IOException) {
            note(paths.installLog, "Failed: ${error.javaClass.simpleName}: ${error.message}")
            AppLog.app.error("Local server install failed: ${error.javaClass.simpleName}")
            _status.value = LocalServerStatus.Failed(LocalServerFailure.other, installed = false)
        }
    }

    private fun requireSpace(bytes: Long) {
        val free = StatFs(context.filesDir.path).availableBytes
        if (free < bytes) throw InstallFailure(LocalServerFailure.storage, "needs ${bytes shr 20} MB, ${free shr 20} MB free")
    }

    /** The artifact, downloaded (resumed when a partial copy is there) and checked against its digest. */
    private suspend fun download(artifact: LocalServerArtifact, step: LocalServerInstallStep): File {
        paths.downloads.mkdirs()
        val file = File(paths.downloads, artifact.name)
        val known = artifact.size > 0
        fun complete() = (!known || file.length() == artifact.size) && file.isFile && digest(file, artifact.algorithm) == artifact.digest
        fun fraction(done: Long) = if (known) done.toFloat() / artifact.size else null
        if (complete()) return file
        // Without a size, a partial copy can't be told from a whole one.
        if (!known) file.delete()
        for (url in artifact.urls) {
            currentCoroutineContextEnsureActive()
            _status.value = LocalServerStatus.Installing(step, fraction(file.length()))
            note(paths.installLog, "Downloading ${artifact.name} from ${URL(url).host}")
            try {
                fetch(url, file, if (known) artifact.size else Long.MAX_VALUE) { done -> _status.value = LocalServerStatus.Installing(step, fraction(done)) }
            } catch (error: IOException) {
                note(paths.installLog, "${URL(url).host}: ${error.javaClass.simpleName}: ${error.message}")
                continue
            }
            if (complete()) return file
            note(paths.installLog, "${artifact.name} from ${URL(url).host} didn't match its digest")
            file.delete()
        }
        throw InstallFailure(LocalServerFailure.download, "no source served ${artifact.name}")
    }

    /** Downloads [url] into [file], following HTTPS redirects, appending to a partial copy where the server allows it. */
    private suspend fun fetch(url: String, file: File, size: Long, progress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        var target = URL(url)
        var hops = 0
        val origin = target.host
        var bearer: String? = null
        while (true) {
            val existing = if (file.length() in 1 until size) file.length() else 0L
            val connection = target.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            if (existing > 0) connection.setRequestProperty("Range", "bytes=$existing-")
            // Only to the registry itself: its redirect to a CDN carries its own signature.
            if (bearer != null && target.host == origin) connection.setRequestProperty("Authorization", "Bearer $bearer")
            try {
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_UNAUTHORIZED && bearer == null) {
                    // A Docker registry: an anonymous pull token from the realm it names, then again.
                    bearer = registryToken(connection.getHeaderField("WWW-Authenticate")) ?: throw IOException("HTTP 401")
                    continue
                }
                if (code in REDIRECTS) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("redirect without Location")
                    target = URL(target, location)
                    if (target.protocol != "https") throw IOException("refused a redirect to ${target.protocol}")
                    if (++hops > MAX_REDIRECTS) throw IOException("too many redirects")
                    continue
                }
                if (code == 416) { file.delete(); throw IOException("HTTP 416") }
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) throw IOException("HTTP $code")
                val append = code == HttpURLConnection.HTTP_PARTIAL
                var done = if (append) existing else 0L
                java.io.FileOutputStream(file, append).use { output ->
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(256 * 1024)
                        var reported = 0L
                        while (true) {
                            ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            done += n
                            if (done - reported > 1_000_000) { progress(done); reported = done }
                        }
                    }
                }
                progress(done)
                return@withContext
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun unpackRootfs(archive: File) {
        _status.value = LocalServerStatus.Installing(LocalServerInstallStep.unpackingSystem, 0f)
        deleteTree(paths.rootfsPartial.toPath())
        deleteTree(paths.rootfs.toPath())
        val total = archive.length().toFloat()
        val summary = ProgressStream(archive.inputStream().buffered(1 shl 16)) { read ->
            _status.value = LocalServerStatus.Installing(LocalServerInstallStep.unpackingSystem, read / total)
        }.use { counted ->
            GZIPInputStream(counted, 1 shl 16).use { TarExtractor(paths.rootfsPartial).extract(it) }
        }
        note(paths.installLog, "Unpacked ${summary.files} files, ${summary.symlinks} links, ${summary.directories} directories")
        if (!paths.rootfsPartial.renameTo(paths.rootfs)) throw IOException("couldn't move the unpacked system into place")
    }

    /** An anonymous token for `Bearer realm="…",service="…",scope="…"`, or null. */
    private fun registryToken(challenge: String?): String? {
        if (challenge == null || !challenge.startsWith("Bearer", ignoreCase = true)) return null
        val fields = Regex("""(\w+)="([^"]*)"""").findAll(challenge).associate { it.groupValues[1] to it.groupValues[2] }
        val realm = fields["realm"]?.takeIf { it.startsWith("https://") } ?: return null
        val query = buildList {
            fields["service"]?.let { add("service=" + java.net.URLEncoder.encode(it, "UTF-8")) }
            add("scope=" + java.net.URLEncoder.encode(fields["scope"] ?: "repository:library/debian:pull", "UTF-8"))
        }.joinToString("&")
        val connection = URL("$realm?$query").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        return try {
            if (connection.responseCode != 200) return null
            val json = Json.parseToJsonElement(connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }).jsonObject
            (json["token"] ?: json["access_token"])?.jsonPrimitive?.content
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            connection.disconnect()
        }
    }

    /** Unpacks next to the current binary, then swaps it in, so a failed update leaves the old one. */
    private fun unpackOpenCode(archive: File) {
        val bin = paths.opencode.parentFile!!
        val staging = File(bin, ".opencode-new")
        deleteTree(staging.toPath())
        staging.mkdirs()
        GZIPInputStream(archive.inputStream().buffered(1 shl 16), 1 shl 16).use {
            TarExtractor(staging, stripComponents = 2, include = { path -> path == "opencode" }).extract(it)
        }
        val unpacked = File(staging, "opencode")
        if (!unpacked.isFile) throw IOException("the package had no bin/opencode")
        unpacked.setExecutable(true, false)
        Files.move(unpacked.toPath(), paths.opencode.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        deleteTree(staging.toPath())
    }

    /** Name resolution, the home folder, and the scratch directories PRoot binds. */
    private fun configureRootfs() {
        val etc = File(paths.rootfs, "etc")
        etc.mkdirs()
        File(etc, "resolv.conf").apply { delete(); writeText(dnsServers().joinToString("") { "nameserver $it\n" }) }
        File(etc, "hosts").writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
        writeAptSources(usesChinaMirrors)
        File(paths.rootfs, "root/projects").mkdirs()
        val storageLink = File(paths.rootfs, "root/sdcard").toPath()
        if (!Files.exists(storageLink, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try { Files.createSymbolicLink(storageLink, Paths.get(ProotCommand.GUEST_STORAGE)) } catch (_: IOException) {}
        }
        File(paths.rootfs, "tmp").apply { mkdirs(); setWritable(true, false) }
        paths.prootTmp.mkdirs()
        paths.shm.mkdirs()
        paths.fakeProc.mkdirs()
        for ((name, text) in ProotCommand.fakeProcContents(Runtime.getRuntime().availableProcessors())) File(paths.fakeProc, name).writeText(text)
    }

    /** Points Debian's sources at deb.debian.org or the mirror in China. */
    private fun writeAptSources(chinaMirrors: Boolean) {
        val sources = File(paths.rootfs, "etc/apt/sources.list.d/debian.sources")
        if (!sources.isFile) return
        val text = sources.readText()
        val (from, to) = if (chinaMirrors) LocalServerArtifacts.DEBIAN_APT to LocalServerArtifacts.CHINA_APT_MIRROR
        else LocalServerArtifacts.CHINA_APT_MIRROR to LocalServerArtifacts.DEBIAN_APT
        val rewritten = text.replace("URIs: $from/", "URIs: $to/")
        if (rewritten != text) sources.writeText(rewritten)
    }

    private fun dnsServers(): List<String> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val system = manager?.getLinkProperties(manager.activeNetwork)?.dnsServers.orEmpty()
            .filter { it is java.net.Inet4Address }
            .mapNotNull { it.hostAddress }
        return (system + listOf("1.1.1.1", "8.8.8.8")).distinct()
    }

    // Run

    private suspend fun startNow() {
        if (process?.isAlive == true) return
        _status.value = LocalServerStatus.Starting
        // One left from before (its PRoot killed, the app restarted) would hold the port and
        // answer the readiness check in the new one's place.
        withContext(Dispatchers.IO) { killLocalProcesses() }
        configureRootfs()
        val password = password()
        val port = freePort()
        paths.serverLog.writeText("")
        val started = try {
            spawn(ProotCommand.serve(port), paths.serverLog, mapOf("OPENCODE_PASSWORD" to password))
        } catch (error: IOException) {
            note(paths.serverLog, "Couldn’t start PRoot: ${error.message}")
            _status.value = LocalServerStatus.Failed(LocalServerFailure.start, installed = true)
            return
        }
        process = started
        val server = OpenCodeServer(url = "http://127.0.0.1:$port", username = USERNAME, password = password, name = Build.MODEL)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            currentCoroutineContextEnsureActive()
            if (!started.isAlive) break
            if (answers(port, server)) {
                _status.value = LocalServerStatus.Running(server)
                AppLog.app.notice("Local server running")
                watch(started)
                return
            }
            delay(500)
        }
        AppLog.app.error("Local server didn't answer (alive ${started.isAlive})")
        stopProcess()
        _status.value = LocalServerStatus.Failed(LocalServerFailure.start, installed = true)
    }

    /** Marks the server stopped if opencode exits on its own. */
    private fun watch(running: Process) {
        scope.launch {
            withContext(Dispatchers.IO) { running.waitFor() }
            if (process === running) {
                process = null
                AppLog.app.notice("Local server exited (${running.exitValue()})")
                _status.value = LocalServerStatus.Failed(LocalServerFailure.start, installed = true)
            }
        }
    }

    private fun stopProcess() {
        val running = process
        process = null
        if (running != null) {
            running.destroy()
            if (!running.waitFor(5, TimeUnit.SECONDS)) running.destroyForcibly()
        }
        killLocalProcesses()
        if (_status.value is LocalServerStatus.Running || _status.value == LocalServerStatus.Starting) _status.value = LocalServerStatus.Stopped
        if (running != null) AppLog.app.notice("Local server stopped")
    }

    /**
     * Ends every process of the local server, PRoot and everything it runs: a guest's executable is
     * PRoot's loader. Killing PRoot alone leaves its tracees running, so they're found this way
     * rather than through the Process handle, which also outlives none of them across app restarts.
     */
    private fun killLocalProcesses() {
        val first = localPids()
        if (first.isEmpty()) return
        for (pid in first) signal(pid, OsConstants.SIGTERM)
        repeat(30) {
            if (localPids().isEmpty()) return
            Thread.sleep(100)
        }
        val left = localPids()
        for (pid in left) signal(pid, OsConstants.SIGKILL)
        AppLog.app.notice("Local server processes ended (${first.size}, ${left.size} forced)")
    }

    private fun localPids(): List<Int> {
        val self = android.os.Process.myPid()
        val names = setOf(paths.proot.name, paths.loader.name)
        return File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }.filter { pid ->
            pid != self && try {
                Files.readSymbolicLink(Paths.get("/proc/$pid/exe")).fileName?.toString() in names
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun signal(pid: Int, signal: Int) {
        try { Os.kill(pid, signal) } catch (_: ErrnoException) {}
    }

    private fun answers(port: Int, server: OpenCodeServer): Boolean = try {
        val connection = URL("http://127.0.0.1:$port/api/info").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 1_000
        connection.readTimeout = 2_000
        server.basicAuthorization?.let { connection.setRequestProperty("Authorization", it) }
        try { connection.responseCode == 200 } finally { connection.disconnect() }
    } catch (_: IOException) {
        false
    }

    private fun freePort(): Int {
        for (port in PREFERRED_PORT until PREFERRED_PORT + PORT_ATTEMPTS) {
            try {
                ServerSocket().use { it.reuseAddress = true; it.bind(InetSocketAddress(LOOPBACK, port)) }
                return port
            } catch (_: IOException) {
            }
        }
        return ServerSocket(0, 0, LOOPBACK).use { it.localPort }
    }

    /** Outside [LocalServerPaths.base], so a removed and reinstalled server keeps it and saved entries still sign in. */
    private val passwordFile: File get() = File(context.filesDir, "local-server-password")

    /** The user stopped the server: nothing starts it again until they do. */
    private val stoppedByUser: File get() = File(paths.base, "stopped")

    /** The server's password, made once and kept with its files. */
    private fun password(): String {
        val file = passwordFile
        val older = File(paths.base, "password")
        if (!file.isFile && older.isFile) older.renameTo(file)
        if (file.isFile) file.readText().trim().takeIf { it.isNotEmpty() }?.let { return it }
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        file.writeText(password)
        file.setReadable(false, false)
        file.setReadable(true, true)
        return password
    }

    private suspend fun runGuest(command: List<String>, log: File): Int {
        val running = spawn(command, log)
        process = running
        return try {
            withContext(Dispatchers.IO) { running.waitFor() }
        } finally {
            if (process === running) process = null
        }
    }

    /** [piped]: stdin and stdout stay with the caller, and only stderr goes to [log]. */
    private fun spawn(
        guest: List<String>,
        log: File,
        environment: Map<String, String> = emptyMap(),
        piped: Boolean = false,
        sharedStorage: Boolean = true,
    ): Process {
        paths.prootTmp.mkdirs()
        val storage = if (sharedStorage && hasStorageAccess) Environment.getExternalStorageDirectory().path else null
        if (sharedStorage) startedWithStorage = storage != null
        val builder = ProcessBuilder(ProotCommand.arguments(paths, guest, unreadableProc(), storage)).directory(paths.base)
        if (piped) builder.redirectError(ProcessBuilder.Redirect.appendTo(log))
        else builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        builder.environment().clear()
        builder.environment().putAll(ProotCommand.environment(paths, environment))
        return builder.start()
    }

    private fun unreadableProc(): List<String> = ProotCommand.fakeProcFiles.filter { name ->
        try {
            File("/proc/$name").readBytes()
            false
        } catch (_: IOException) {
            true
        }
    }

    // Files

    private fun readState(): Properties = Properties().apply {
        if (paths.state.isFile) paths.state.inputStream().use(::load)
    }

    private fun writeState(state: Properties) {
        paths.state.outputStream().use { state.store(it, null) }
    }

    private fun note(log: File, line: String) {
        try { log.appendText("$line\n") } catch (_: IOException) {}
    }

    private suspend fun currentCoroutineContextEnsureActive() = kotlin.coroutines.coroutineContext.ensureActive()

    private class InstallFailure(val failure: LocalServerFailure, message: String) : IOException(message)

    private class ProgressStream(input: InputStream, private val onRead: (Long) -> Unit) : FilterInputStream(input) {
        private var total = 0L
        private var reported = 0L

        override fun read(): Int = super.read().also { if (it >= 0) advance(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) advance(it.toLong()) }

        private fun advance(count: Long) {
            total += count
            if (total - reported > 512_000) { reported = total; onRead(total) }
        }
    }

    companion object {
        const val USERNAME = "opencode"
        private const val PREFERRED_PORT = 4096
        private const val PORT_ATTEMPTS = 10
        /** opencode listens on 127.0.0.1; Android's getLoopbackAddress() is ::1, a different socket. */
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        /** Both downloads, Debian unpacked, opencode (270 MB unpacked) and the apt packages, with room to spare. */
        private const val REQUIRED_FREE_BYTES = 1_000L shl 20
        private const val START_TIMEOUT_SECONDS = 180L
        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private const val KEY_ROOTFS = "rootfs"
        private const val KEY_OPENCODE = "opencode"
        private const val KEY_PACKAGES = "packages"

        /** A file's digest as lowercase hex. */
        fun digest(file: File, algorithm: String): String {
            val digest = MessageDigest.getInstance(algorithm)
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Deletes a tree without following its symlinks, which may point anywhere on the host. */
        fun deleteTree(root: Path) {
            if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    dir.toFile().setWritable(true, true)
                    dir.toFile().setExecutable(true, true)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
