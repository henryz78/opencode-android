package ai.opencode.feature.system.localserver

import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.server.OpenCodeServer
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

/**
 * Run on This Phone: installs, starts and stops the OpenCode server on this phone, and hands the
 * running server to the app to connect to ([Action.Delegate.Connect]).
 */
class LocalServerFeature : Reducer<LocalServerFeature.State, LocalServerFeature.Action> {
    data class State(
        val status: LocalServerStatus = LocalServerStatus.NotInstalled,
        /** The newest log lines, while the log is open. */
        val log: String? = null,
        val isConfirmingRemoval: Boolean = false,
        /** Battery optimization still applies, so the server may be stopped while the screen is off. */
        val isBackgroundRestricted: Boolean = false,
        /** The server the app is on now (opened from Settings), so Connect isn't offered for it. */
        val connectedServerID: String? = null,
        /** The server sees the phone's storage at /sdcard. */
        val hasStorageAccess: Boolean = false,
        val usesChinaMirrors: Boolean = false,
        val installedVersion: String? = null,
        /** A newer OpenCode 2 on npm, checked when the sheet opens. */
        val update: OpenCodeRelease? = null,
        /** Export's options while they're open: whether projects go too. */
        val exportOptions: Boolean? = null,
        /** The export chosen, until its destination is picked. */
        val exportsProjects: Boolean = false,
        /** A document picker for the sheet to open, which it reports with [Action.PickerOpened]. */
        val picker: BackupPicker? = null,
        /** A backup picked to import, while it's being confirmed. */
        val importReview: ImportReview? = null,
        /** The last export or import's result, until it's dismissed. */
        val backupOutcome: LocalServerBackupOutcome? = null,
    ) {
        val isConnected: Boolean
            get() = (status as? LocalServerStatus.Running)?.server?.persistenceID?.let { it == connectedServerID } == true
    }

    sealed interface BackupPicker {
        data class Export(val fileName: String) : BackupPicker
        data object Import : BackupPicker
    }

    /**
     * Importing asks twice when there's data to replace: what the backup holds, then that the
     * current data is saved and replaced ([isFinalStep]).
     */
    data class ImportReview(
        val uri: String,
        val manifest: LocalServerBackupManifest,
        /** Nothing installed yet: install, then restore. */
        val installsFirst: Boolean,
        /** There's data to save to Downloads first and replace. */
        val savesCurrent: Boolean,
        val isFinalStep: Boolean = false,
    )

    sealed interface Action {
        /** The sheet appeared: follow the server's status. */
        data object Task : Action
        /** The sheet is in front again (back from Android's battery dialog, say). */
        data object Resumed : Action
        data object AllowBackgroundTapped : Action
        data object AllowStorageTapped : Action
        data class ChinaMirrorsToggled(val isOn: Boolean) : Action
        data class VersionLoaded(val installed: String?, val update: OpenCodeRelease?) : Action
        data object UpdateTapped : Action
        data class StatusChanged(val status: LocalServerStatus) : Action
        data object InstallTapped : Action
        data object StartTapped : Action
        data object StopTapped : Action
        data object ConnectTapped : Action
        data object LogTapped : Action
        data class LogLoaded(val text: String) : Action
        data object RemoveTapped : Action
        data object RemoveConfirmed : Action
        data object RemoveCancelled : Action
        data object ExportTapped : Action
        data class ExportProjectsToggled(val isOn: Boolean) : Action
        data object ExportCancelled : Action
        data object ExportContinued : Action
        /** Import, or install and restore when nothing is installed. */
        data object ImportTapped : Action
        data object PickerOpened : Action
        data class ExportDestinationPicked(val uri: String?) : Action
        data class ImportFilePicked(val uri: String?) : Action
        data class ImportReviewLoaded(val uri: String, val manifest: LocalServerBackupManifest?, val installsFirst: Boolean, val savesCurrent: Boolean) : Action
        data object ImportContinued : Action
        data object ImportCancelled : Action
        data class BackupFinished(val outcome: LocalServerBackupOutcome) : Action
        data object BackupOutcomeDismissed : Action
        data class Delegate(val action: DelegateAction) : Action
    }

    sealed interface DelegateAction {
        data class Connect(val server: OpenCodeServer) : DelegateAction
    }

    private enum class CancelID { Status, Log, Version }

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        val client = dependency(LocalServerClient)
        return when (action) {
            Action.Resumed -> {
                val storage = client.hasStorageAccess()
                val next = state.copy(isBackgroundRestricted = client.isBackgroundRestricted(), hasStorageAccess = storage)
                // Just granted: a running server picks it up by starting again.
                Reduced(next, if (storage && !state.hasStorageAccess) Effect.run { client.restartForStorage() } else Effect.none())
            }
            is Action.ChinaMirrorsToggled -> {
                if (action.isOn == state.usesChinaMirrors) return Reduced(state)
                val haptics = dependency(HapticsClient)
                Reduced(
                    state.copy(usesChinaMirrors = action.isOn),
                    Effect.run { haptics.play(Haptic.selection); client.setUsesChinaMirrors(action.isOn) },
                )
            }
            Action.AllowStorageTapped -> Reduced(state, command(Haptic.tap) { client.requestStorageAccess() })
            Action.AllowBackgroundTapped -> Reduced(state, command(Haptic.tap) { client.requestBackgroundExemption() })
            Action.Task -> Reduced(
                state.copy(
                    isBackgroundRestricted = client.isBackgroundRestricted(),
                    hasStorageAccess = client.hasStorageAccess(),
                    usesChinaMirrors = client.usesChinaMirrors(),
                ),
                Effect.merge(
                    Effect.run<Action> { send -> client.status().collect { send(Action.StatusChanged(it)) } }
                        .cancellable(CancelID.Status, cancelInFlight = true),
                    loadVersion(client, checkForUpdate = true),
                ),
            )
            is Action.VersionLoaded -> {
                val installed = action.installed
                // Kept only while it's still newer than what's installed.
                val update = (action.update ?: state.update)
                    ?.takeIf { installed != null && LocalServerArtifacts.compareVersions(it.version, installed) > 0 }
                Reduced(state.copy(installedVersion = installed, update = update))
            }
            Action.UpdateTapped -> {
                val release = state.update ?: return Reduced(state)
                // Kept so a failed update can be tried again; VersionLoaded drops it once installed.
                Reduced(state, command(Haptic.confirm) { client.update(release) })
            }
            is Action.StatusChanged -> {
                if (action.status == state.status) return Reduced(state)
                val becameRunning = action.status is LocalServerStatus.Running && state.status !is LocalServerStatus.Running
                val updateFailed = (action.status as? LocalServerStatus.Running)?.updateFailure != null
                val haptics = dependency(HapticsClient)
                val effect: Effect<Action> = when {
                    becameRunning -> Effect.run { haptics.play(if (updateFailed) Haptic.error else Haptic.success) }
                    action.status is LocalServerStatus.Failed && state.status !is LocalServerStatus.Failed -> Effect.run { haptics.play(Haptic.error) }
                    else -> Effect.none()
                }
                // Installed, updated or removed: the version shown follows.
                val settled = action.status == LocalServerStatus.Stopped || action.status == LocalServerStatus.NotInstalled || action.status is LocalServerStatus.Running
                Reduced(state.copy(status = action.status), if (settled) Effect.merge(effect, loadVersion(client, checkForUpdate = false)) else effect)
            }
            Action.InstallTapped -> Reduced(state, command(Haptic.confirm) { client.install() })
            Action.StartTapped -> Reduced(state, command(Haptic.confirm) { client.start() })
            Action.StopTapped -> Reduced(state, command(Haptic.tap) { client.stop() })
            Action.ConnectTapped -> {
                val running = state.status as? LocalServerStatus.Running ?: return Reduced(state)
                Reduced(state, Effect.send(Action.Delegate(DelegateAction.Connect(running.server))))
            }
            Action.LogTapped -> {
                if (state.log != null) return Reduced(state.copy(log = null), Effect.cancel(CancelID.Log))
                Reduced(
                    state.copy(log = ""),
                    Effect.run<Action> { send ->
                        while (true) {
                            send(Action.LogLoaded(client.log()))
                            delay(2.seconds)
                        }
                    }.cancellable(CancelID.Log, cancelInFlight = true),
                )
            }
            is Action.LogLoaded -> if (state.log == null || state.log == action.text) Reduced(state) else Reduced(state.copy(log = action.text))
            Action.RemoveTapped -> Reduced(state.copy(isConfirmingRemoval = true))
            Action.RemoveCancelled -> Reduced(state.copy(isConfirmingRemoval = false))
            Action.RemoveConfirmed -> Reduced(state.copy(isConfirmingRemoval = false), command(Haptic.warning) { client.uninstall() })
            Action.ExportTapped -> Reduced(state.copy(exportOptions = false))
            is Action.ExportProjectsToggled -> Reduced(if (state.exportOptions == null) state else state.copy(exportOptions = action.isOn))
            Action.ExportCancelled -> Reduced(state.copy(exportOptions = null))
            Action.ExportContinued -> {
                val includesProjects = state.exportOptions ?: return Reduced(state)
                val name = LocalServerBackup.fileName(includesProjects, dependency(DateClient).now())
                Reduced(state.copy(exportOptions = null, exportsProjects = includesProjects, picker = BackupPicker.Export(name)))
            }
            Action.ImportTapped -> Reduced(state.copy(picker = BackupPicker.Import))
            Action.PickerOpened -> Reduced(state.copy(picker = null))
            is Action.ExportDestinationPicked -> {
                val uri = action.uri ?: return Reduced(state)
                val includesProjects = state.exportsProjects
                Reduced(state, backup(Haptic.confirm) { client.exportBackup(uri, includesProjects) })
            }
            is Action.ImportFilePicked -> {
                val uri = action.uri ?: return Reduced(state)
                val installsFirst = !state.status.isInstalled
                Reduced(
                    state,
                    Effect.run<Action> { send ->
                        val manifest = client.readBackup(uri)
                        val savesCurrent = !installsFirst && manifest != null && client.hasBackupData()
                        send(Action.ImportReviewLoaded(uri, manifest, installsFirst, savesCurrent))
                    },
                )
            }
            is Action.ImportReviewLoaded -> {
                val manifest = action.manifest
                    ?: return finished(state, LocalServerBackupOutcome.Failed(LocalServerBackupFailure.notABackup, importing = true))
                Reduced(state.copy(importReview = ImportReview(action.uri, manifest, action.installsFirst, action.savesCurrent)))
            }
            Action.ImportContinued -> {
                val review = state.importReview ?: return Reduced(state)
                if (review.savesCurrent && !review.isFinalStep) return Reduced(state.copy(importReview = review.copy(isFinalStep = true)))
                Reduced(
                    state.copy(importReview = null),
                    backup(if (review.savesCurrent) Haptic.warning else Haptic.confirm) {
                        if (review.installsFirst) client.installAndRestore(review.uri) else client.importBackup(review.uri)
                    },
                )
            }
            Action.ImportCancelled -> Reduced(state.copy(importReview = null))
            is Action.BackupFinished -> finished(state, action.outcome)
            Action.BackupOutcomeDismissed -> Reduced(state.copy(backupOutcome = null))
            is Action.Delegate -> Reduced(state)
        }
    }

    private fun backup(haptic: Haptic, run: suspend () -> LocalServerBackupOutcome): Effect<Action> {
        val haptics = dependency(HapticsClient)
        return Effect.run { send ->
            haptics.play(haptic)
            send(Action.BackupFinished(run()))
        }
    }

    /** Shows the result, except a stop the person made themselves. */
    private fun finished(state: State, outcome: LocalServerBackupOutcome): Reduced<State, Action> {
        val failure = (outcome as? LocalServerBackupOutcome.Failed)?.failure
        if (failure == LocalServerBackupFailure.cancelled) return Reduced(state)
        val haptics = dependency(HapticsClient)
        return Reduced(
            state.copy(backupOutcome = outcome),
            Effect.run { haptics.play(if (failure == null) Haptic.success else Haptic.error) },
        )
    }

    private fun loadVersion(client: LocalServerClient, checkForUpdate: Boolean): Effect<Action> = Effect.run<Action> { send ->
        val installed = client.installedVersion()
        send(Action.VersionLoaded(installed, null))
        if (checkForUpdate && installed != null) client.availableUpdate()?.let { send(Action.VersionLoaded(installed, it)) }
    }.cancellable(CancelID.Version, cancelInFlight = !checkForUpdate)

    private fun command(haptic: Haptic, run: () -> Unit): Effect<Action> {
        val haptics = dependency(HapticsClient)
        return Effect.run { haptics.play(haptic); run() }
    }
}
