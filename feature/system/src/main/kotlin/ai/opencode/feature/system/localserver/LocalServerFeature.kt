package ai.opencode.feature.system.localserver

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
    ) {
        val isConnected: Boolean
            get() = (status as? LocalServerStatus.Running)?.server?.persistenceID?.let { it == connectedServerID } == true
    }

    sealed interface Action {
        /** The sheet appeared: follow the server's status. */
        data object Task : Action
        /** The sheet is in front again (back from Android's battery dialog, say). */
        data object Resumed : Action
        data object AllowBackgroundTapped : Action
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
        data class Delegate(val action: DelegateAction) : Action
    }

    sealed interface DelegateAction {
        data class Connect(val server: OpenCodeServer) : DelegateAction
    }

    private enum class CancelID { Status, Log }

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        val client = dependency(LocalServerClient)
        return when (action) {
            Action.Resumed -> Reduced(state.copy(isBackgroundRestricted = client.isBackgroundRestricted()))
            Action.AllowBackgroundTapped -> Reduced(state, command(Haptic.tap) { client.requestBackgroundExemption() })
            Action.Task -> Reduced(
                state.copy(isBackgroundRestricted = client.isBackgroundRestricted()),
                Effect.run<Action> { send -> client.status().collect { send(Action.StatusChanged(it)) } }
                    .cancellable(CancelID.Status, cancelInFlight = true),
            )
            is Action.StatusChanged -> {
                if (action.status == state.status) return Reduced(state)
                val becameRunning = action.status is LocalServerStatus.Running && state.status !is LocalServerStatus.Running
                val haptics = dependency(HapticsClient)
                val effect: Effect<Action> = when {
                    becameRunning -> Effect.run { haptics.play(Haptic.success) }
                    action.status is LocalServerStatus.Failed && state.status !is LocalServerStatus.Failed -> Effect.run { haptics.play(Haptic.error) }
                    else -> Effect.none()
                }
                Reduced(state.copy(status = action.status), effect)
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
            is Action.Delegate -> Reduced(state)
        }
    }

    private fun command(haptic: Haptic, run: () -> Unit): Effect<Action> {
        val haptics = dependency(HapticsClient)
        return Effect.run { haptics.play(haptic); run() }
    }
}
