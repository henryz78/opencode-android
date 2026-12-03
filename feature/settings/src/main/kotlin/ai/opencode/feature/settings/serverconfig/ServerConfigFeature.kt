package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.log.AppLog
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.serverconfig.OpenCodeConfig.string
import ai.opencode.feature.system.localserver.LocalServerClient
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeAutocompleteAgent
import ai.opencode.server.model.OpenCodeModel
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * The configuration side of Settings › Server Details. For the phone's own server ([State.editable])
 * it reads and writes the global `opencode.json(c)` (default model and agent, MCP servers,
 * providers) and the `skills/` and `agents/` Markdown files on disk; the server reloads them
 * itself. Any server gets its models and agents, for the Agents tray.
 */
class ServerConfigFeature : Reducer<ServerConfigFeature.State, ServerConfigFeature.Action> {
    data class State(
        val server: OpenCodeServer,
        /** The server is this phone's own, so its files can be read and written. */
        val editable: Boolean = true,
        val isLoading: Boolean = false,
        /** The config file in use, or the one a first save creates. */
        val configPath: String = OpenCodeConfig.JSON,
        /** Its text; null when there's no file yet. */
        val configText: String? = null,
        /** The parsed file; null while it doesn't parse (see [configError]). */
        val config: JsonObject? = JsonObject(emptyMap()),
        val configError: String? = null,
        val loadError: String? = null,
        val skills: List<ConfigDocument> = emptyList(),
        val agentFiles: List<ConfigDocument> = emptyList(),
        val models: List<OpenCodeModel> = emptyList(),
        /** Primary agents first, then subagents. */
        val agents: List<OpenCodeAutocompleteAgent> = emptyList(),
        /** What the editor page shows; null before it opens or while a file is read. */
        val editor: Editor? = null,
        val isSaving: Boolean = false,
        val saveError: String? = null,
        val confirmingDelete: Boolean = false,
    ) {
        val mcpServers: Map<String, JsonObject> get() = config?.let(OpenCodeConfig::mcpServers).orEmpty()
        val providers: Map<String, JsonObject> get() = config?.let(OpenCodeConfig::providers).orEmpty()
        val defaultModel: String? get() = config?.string("model")
        val defaultAgent: String? get() = config?.string("default_agent")
        val primaryAgents: List<OpenCodeAutocompleteAgent> get() = agents.filter { it.mode != "subagent" }
    }

    sealed interface Editor {
        data class MCP(val original: String?, val form: MCPServerForm) : Editor
        data class Provider(val original: String?, val form: ProviderForm) : Editor
        /** [fixedID]: a new file for a built-in agent, whose ID can't change. */
        data class Document(
            val kind: ConfigDocument.Kind,
            val original: ConfigDocument?,
            val id: String,
            val text: String,
            val fixedID: Boolean = false,
        ) : Editor
        data class Config(val text: String) : Editor

        val isNew: Boolean
            get() = when (this) {
                is MCP -> original == null
                is Provider -> original == null
                is Document -> original == null
                is Config -> false
            }
    }

    data class Snapshot(
        val configPath: String,
        val configText: String?,
        val skills: List<ConfigDocument>,
        val agentFiles: List<ConfigDocument>,
    )

    sealed interface Action {
        data object Task : Action
        data class Loaded(val snapshot: Snapshot) : Action
        data class LoadFailed(val message: String) : Action
        data class CatalogLoaded(val models: List<OpenCodeModel>, val agents: List<OpenCodeAutocompleteAgent>) : Action

        data class DefaultModelPicked(val model: String?) : Action
        data class DefaultAgentPicked(val agent: String?) : Action

        /** Opening the editor page: the view pushes it right after. */
        data class MCPTapped(val name: String?) : Action
        data class ProviderTapped(val id: String?) : Action
        data class DocumentTapped(val kind: ConfigDocument.Kind, val document: ConfigDocument?) : Action
        /** An agent with no file of its own (built in, or from the config): starts a file that overrides it. */
        data class AgentOverrideTapped(val agent: OpenCodeAutocompleteAgent) : Action
        data object ConfigTapped : Action
        data class DocumentOpened(val editor: Editor) : Action

        /** Typing in the editor. */
        data class EditorChanged(val editor: Editor) : Action
        /** The editor page closed. */
        data object EditorClosed : Action
        data object SaveTapped : Action
        data object DeleteTapped : Action
        data object DeleteConfirmed : Action
        data object DeleteCancelled : Action
        /** A save or delete landed; the editor page closes. */
        data object Saved : Action
        data class SaveFailed(val message: String) : Action
    }

    private object LoadID
    private object CatalogID
    private object SaveID
    private object OpenID

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> load(state.copy(isLoading = state.editable))
        is Action.Loaded -> {
            val text = action.snapshot.configText
            val parsed = text?.let { runCatching { OpenCodeConfig.parse(it) } } ?: Result.success(JsonObject(emptyMap()))
            Reduced(
                state.copy(
                    isLoading = false,
                    loadError = null,
                    configPath = action.snapshot.configPath,
                    configText = text,
                    config = parsed.getOrNull(),
                    configError = parsed.exceptionOrNull()?.let { localized(R.string.settings_server_config_invalid, it.message ?: "") },
                    skills = action.snapshot.skills,
                    agentFiles = action.snapshot.agentFiles,
                ),
            )
        }
        is Action.LoadFailed -> Reduced(state.copy(isLoading = false, loadError = action.message))
        is Action.CatalogLoaded -> Reduced(state.copy(models = action.models, agents = action.agents))

        is Action.DefaultModelPicked -> saveConfig(state, editingForm = false) { OpenCodeConfig.withString(it, "model", action.model) }
        is Action.DefaultAgentPicked -> saveConfig(state, editingForm = false) { OpenCodeConfig.withString(it, "default_agent", action.agent) }

        is Action.MCPTapped -> open(
            state,
            Editor.MCP(action.name, action.name?.let { name -> state.mcpServers[name]?.let { MCPServerForm.from(name, it) } } ?: MCPServerForm()),
        )
        is Action.ProviderTapped -> open(
            state,
            Editor.Provider(action.id, action.id?.let { id -> state.providers[id]?.let { ProviderForm.from(id, it) } } ?: ProviderForm()),
        )
        is Action.DocumentTapped -> {
            val document = action.document
            if (document == null) {
                open(state, Editor.Document(action.kind, null, "", ConfigDocument.template(action.kind)))
            } else {
                Reduced(
                    state.copy(editor = null, saveError = null, confirmingDelete = false),
                    Effect.run<Action> { send ->
                        val text = dependency(LocalServerClient).readConfigFile(document.path).orEmpty()
                        send(Action.DocumentOpened(Editor.Document(document.kind, document, document.id, text)))
                    }.cancellable(OpenID, cancelInFlight = true),
                )
            }
        }
        is Action.AgentOverrideTapped -> open(
            state,
            Editor.Document(ConfigDocument.Kind.agent, null, action.agent.id, "---\nmode: ${action.agent.mode}\n---\n\n", fixedID = true),
        )
        Action.ConfigTapped -> open(state, Editor.Config(state.configText ?: OpenCodeConfig.STARTER))
        is Action.DocumentOpened -> Reduced(state.copy(editor = action.editor))

        is Action.EditorChanged -> Reduced(state.copy(editor = action.editor, saveError = null))
        Action.EditorClosed -> Reduced(
            state.copy(editor = null, isSaving = false, saveError = null, confirmingDelete = false),
            Effect.merge(Effect.cancel(OpenID), Effect.cancel(SaveID)),
        )
        Action.SaveTapped -> save(state)
        Action.DeleteTapped -> Reduced(state.copy(confirmingDelete = state.editor?.isNew == false))
        Action.DeleteCancelled -> Reduced(state.copy(confirmingDelete = false))
        Action.DeleteConfirmed -> delete(state.copy(confirmingDelete = false))
        Action.Saved -> load(
            state.copy(isSaving = false, editor = null, saveError = null),
            Effect.run { _ -> dependency(HapticsClient).play(Haptic.success) },
        )
        is Action.SaveFailed -> Reduced(
            state.copy(isSaving = false, saveError = action.message),
            Effect.run { _ -> dependency(HapticsClient).play(Haptic.error) },
        )
    }

    private fun open(state: State, editor: Editor): Reduced<State, Action> =
        Reduced(state.copy(editor = editor, saveError = null, confirmingDelete = false))

    private fun load(state: State, then: Effect<Action> = Effect.none()): Reduced<State, Action> {
        val server = state.server
        return Reduced(
            state,
            Effect.merge(
                then,
                if (!state.editable) Effect.none() else Effect.run<Action> { send ->
                    try {
                        val files = dependency(LocalServerClient)
                        val json = files.readConfigFile(OpenCodeConfig.JSON)
                        val jsonc = if (json == null) files.readConfigFile(OpenCodeConfig.JSONC) else null
                        val path = if (json == null && jsonc != null) OpenCodeConfig.JSONC else OpenCodeConfig.JSON
                        send(
                            Action.Loaded(
                                Snapshot(
                                    configPath = path,
                                    configText = json ?: jsonc,
                                    skills = ConfigDocument.found(ConfigDocument.Kind.skill, files.listConfigFiles(ConfigDocument.Kind.skill.folder)),
                                    agentFiles = ConfigDocument.found(ConfigDocument.Kind.agent, files.listConfigFiles(ConfigDocument.Kind.agent.folder)),
                                ),
                            ),
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        AppLog.app.error("server config read failed: ${error.javaClass.simpleName}")
                        send(Action.LoadFailed(localized(R.string.settings_server_config_read_failed)))
                    }
                }.cancellable(LoadID, cancelInFlight = true),
                Effect.run<Action> { send ->
                    val client = dependency(OpenCodeClient)
                    try {
                        val agents = client.primaryAgents(server, null) + client.agents(server, null)
                        send(Action.CatalogLoaded(client.modelCatalog(server, null).models, agents.distinctBy { it.id }))
                    } catch (_: OpenCodeClientError) {
                        // The pickers fall back to what the file names.
                    }
                }.cancellable(CatalogID, cancelInFlight = true),
            ),
        )
    }

    private fun save(state: State): Reduced<State, Action> {
        val editor = state.editor ?: return Reduced(state)
        if (state.isSaving || !state.editable) return Reduced(state)
        return when (editor) {
            is Editor.MCP -> {
                val name = editor.form.name.trim()
                when {
                    !editor.form.isComplete -> failed(state, R.string.settings_server_config_incomplete)
                    !ConfigDocument.idPattern.matches(name) -> failed(state, R.string.settings_server_config_bad_name)
                    name != editor.original && name in state.mcpServers -> failed(state, R.string.settings_server_config_taken)
                    else -> saveConfig(state) { config ->
                        OpenCodeConfig.withMCPServer(config, editor.original, name, editor.form.copy(name = name).applied(editor.original?.let { state.mcpServers[it] }))
                    }
                }
            }
            is Editor.Provider -> {
                val id = editor.form.id.trim()
                when {
                    !editor.form.isComplete -> failed(state, R.string.settings_server_config_incomplete)
                    !ConfigDocument.idPattern.matches(id) -> failed(state, R.string.settings_server_config_bad_name)
                    id != editor.original && id in state.providers -> failed(state, R.string.settings_server_config_taken)
                    else -> saveConfig(state) { config ->
                        OpenCodeConfig.withProvider(config, editor.original, id, editor.form.applied(editor.original?.let { state.providers[it] }))
                    }
                }
            }
            is Editor.Document -> {
                val id = editor.id.trim()
                val existing = if (editor.kind == ConfigDocument.Kind.skill) state.skills else state.agentFiles
                val document = editor.original ?: ConfigDocument.new(editor.kind, id)
                when {
                    editor.original == null && !ConfigDocument.idPattern.matches(id) -> failed(state, R.string.settings_server_config_bad_name)
                    editor.original == null && existing.any { it.id == id } -> failed(state, R.string.settings_server_config_taken)
                    else -> write(state) { dependency(LocalServerClient).writeConfigFile(document.path, editor.text) }
                }
            }
            is Editor.Config -> {
                val invalid = runCatching { OpenCodeConfig.parse(editor.text) }.exceptionOrNull()
                if (invalid != null) {
                    Reduced(state.copy(saveError = localized(R.string.settings_server_config_invalid, invalid.message ?: "")))
                } else {
                    write(state) { dependency(LocalServerClient).writeConfigFile(state.configPath, editor.text) }
                }
            }
        }
    }

    private fun delete(state: State): Reduced<State, Action> = when (val editor = state.editor) {
        is Editor.MCP -> editor.original?.let { name -> saveConfig(state) { OpenCodeConfig.withMCPServer(it, name, name, null) } } ?: Reduced(state)
        is Editor.Provider -> editor.original?.let { id -> saveConfig(state) { OpenCodeConfig.withProvider(it, id, id, null) } } ?: Reduced(state)
        is Editor.Document -> editor.original?.let { document -> write(state) { dependency(LocalServerClient).deleteConfigFile(document.deletePath) } } ?: Reduced(state)
        is Editor.Config, null -> Reduced(state)
    }

    /** Edits the parsed config and writes it back; refused while the file doesn't parse, so nothing in it is lost. */
    private fun saveConfig(state: State, editingForm: Boolean = true, edit: (JsonObject) -> JsonObject): Reduced<State, Action> {
        val config = state.config ?: return if (editingForm) Reduced(state.copy(saveError = state.configError)) else Reduced(state)
        val text = OpenCodeConfig.encode(edit(config))
        val path = state.configPath
        return write(state) { dependency(LocalServerClient).writeConfigFile(path, text) }
    }

    private fun write(state: State, work: suspend () -> Unit): Reduced<State, Action> = Reduced(
        state.copy(isSaving = true, saveError = null),
        Effect.run<Action> { send ->
            try {
                work()
                send(Action.Saved)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AppLog.app.error("server config write failed: ${error.javaClass.simpleName}")
                send(Action.SaveFailed(localized(R.string.settings_server_config_save_failed)))
            }
        }.cancellable(SaveID, cancelInFlight = true),
    )

    private fun failed(state: State, message: Int): Reduced<State, Action> =
        Reduced(state.copy(saveError = localized(message)))
}
