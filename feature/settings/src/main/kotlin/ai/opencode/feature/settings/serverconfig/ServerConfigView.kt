package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.R as CoreR
import ai.opencode.core.diagnostics.HidesFromScreenshots
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextFieldDefaults
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsButtonRow
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsFooterText
import ai.opencode.feature.settings.SettingsMenuOption
import ai.opencode.feature.settings.SettingsMenuRow
import ai.opencode.feature.settings.SettingsSection
import ai.opencode.feature.settings.SettingsPageScaffold
import ai.opencode.feature.settings.SettingsRow
import ai.opencode.feature.settings.SettingsSegmentedControl
import ai.opencode.feature.settings.SettingsStore
import ai.opencode.feature.settings.SettingsToggleRow
import ai.opencode.feature.settings.serverconfig.OpenCodeConfig.string
import ai.opencode.feature.settings.settingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal typealias ServerConfigStore = StoreOf<ServerConfigFeature.State?, ServerConfigFeature.Action>

@Composable
internal fun rememberServerConfigStore(store: SettingsStore): ServerConfigStore = remember(store) {
    store.scope(
        state = { it.serverConfig },
        action = { action: ServerConfigFeature.Action -> SettingsFeature.Action.ServerConfig(action) },
    )
}

/**
 * Server Details' sections for the phone's own server, under its tiles: default model and agent,
 * providers, and the config file. [edit] opens the editor page.
 */
@Composable
fun ServerConfigSections(state: ServerConfigFeature.State, send: (ServerConfigFeature.Action) -> Unit, edit: (ServerConfigFeature.Action) -> Unit) {
    val automatic = stringResource(R.string.settings_server_config_automatic)
    Column {
        (state.loadError ?: state.configError)?.let { message ->
            Text(
                message,
                style = OpenCodeTextStyles.footnote,
                color = OpenCodeTheme.colors.destructive,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
            )
        }
        SettingsSection(
            header = stringResource(R.string.settings_server_config_defaults),
            footer = { SettingsFooterText(stringResource(R.string.settings_server_config_defaults_footer)) },
        ) {
            val modelSections = buildList<Pair<String?, List<SettingsMenuOption<String?>>>> {
                add(null to listOf(SettingsMenuOption<String?>(null, automatic)))
                state.defaultModel?.takeIf { current -> state.models.none { it.id == current } }?.let { add(null to listOf(SettingsMenuOption<String?>(it, it))) }
                state.models.groupBy { it.providerID }.forEach { (provider, models) ->
                    add(provider to models.map { SettingsMenuOption<String?>(it.id, it.name, it.id) })
                }
            }
            SettingsMenuRow(
                title = stringResource(R.string.settings_server_config_default_model),
                value = state.defaultModel?.let { id -> state.models.firstOrNull { it.id == id }?.name ?: id } ?: automatic,
                selection = state.defaultModel,
                sections = modelSections,
                onSelect = { send(ServerConfigFeature.Action.DefaultModelPicked(it)) },
            )
            SettingsDivider(inset = true)
            val agentOptions = buildList {
                add(SettingsMenuOption<String?>(null, automatic))
                state.defaultAgent?.takeIf { current -> state.primaryAgents.none { it.id == current } }?.let { add(SettingsMenuOption<String?>(it, it)) }
                state.primaryAgents.forEach { add(SettingsMenuOption<String?>(it.id, it.displayName, it.description)) }
            }
            SettingsMenuRow(
                title = stringResource(R.string.settings_server_config_default_agent),
                value = state.defaultAgent?.let { id -> state.agents.firstOrNull { it.id == id }?.displayName ?: id } ?: automatic,
                selection = state.defaultAgent,
                options = agentOptions,
                onSelect = { send(ServerConfigFeature.Action.DefaultAgentPicked(it)) },
            )
        }
        SettingsSection(
            header = stringResource(R.string.settings_server_config_providers),
            footer = { SettingsFooterText(stringResource(R.string.settings_server_config_providers_footer)) },
        ) {
            state.providers.forEach { (id, provider) ->
                SettingsRow(provider.string("name") ?: id, symbol = null, value = provider.summary(id)) {
                    edit(ServerConfigFeature.Action.ProviderTapped(id))
                }
                SettingsDivider(inset = true)
            }
            SettingsButtonRow(stringResource(R.string.settings_server_config_add_provider), { edit(ServerConfigFeature.Action.ProviderTapped(null)) }, symbol = SFSymbol.Plus)
        }
        SettingsSection(footer = { SettingsFooterText("~/.config/opencode/${state.configPath}") }) {
            SettingsRow(stringResource(R.string.settings_server_config_edit_file, state.configPath), symbol = null) {
                edit(ServerConfigFeature.Action.ConfigTapped)
            }
        }
    }
}

/** A local server's command or a remote one's address. */
private fun JsonObject.summary(): String? =
    string("url") ?: (this["command"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.let(OpenCodeConfig::joinCommand)

private fun JsonObject.summary(id: String): String {
    val models = (this["models"] as? JsonObject)?.size ?: 0
    val endpoint = (this["settings"] as? JsonObject)?.string("baseURL")
    return listOfNotNull(id, endpoint, "$models").joinToString(" · ")
}

/** Settings › Server Configuration › one entry: a form, or the Markdown or JSON text. */
@Composable
fun ServerConfigEditorPage(store: SettingsStore) {
    val config = rememberServerConfigStore(store)
    val stateOrNull by config.collectState()
    val send = config::send
    val state = stateOrNull
    val editor = state?.editor
    val title = when (editor) {
        is ServerConfigFeature.Editor.MCP -> editor.original ?: stringResource(R.string.settings_server_config_add_mcp)
        is ServerConfigFeature.Editor.Provider -> editor.original ?: stringResource(R.string.settings_server_config_add_provider)
        is ServerConfigFeature.Editor.Document -> editor.original?.id ?: stringResource(
            if (editor.kind == ConfigDocument.Kind.skill) R.string.settings_server_config_add_skill else R.string.settings_server_config_add_agent,
        )
        is ServerConfigFeature.Editor.Config -> state?.configPath.orEmpty()
        null -> ""
    }
    HidesFromScreenshots(shown = editor is ServerConfigFeature.Editor.Provider || editor is ServerConfigFeature.Editor.Config)

    SettingsPageScaffold(
        title = title,
        store = store,
        actions = {
            TextButton(enabled = editor != null && state?.isSaving == false, onClick = { send(ServerConfigFeature.Action.SaveTapped) }) {
                if (state?.isSaving == true) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(CoreR.string.common_save))
                }
            }
        },
    ) {
        if (state == null || editor == null) {
            item(key = "loading") {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            return@SettingsPageScaffold
        }
        val update = { next: ServerConfigFeature.Editor -> send(ServerConfigFeature.Action.EditorChanged(next)) }
        when (editor) {
            is ServerConfigFeature.Editor.MCP -> mcpForm(editor, update)
            is ServerConfigFeature.Editor.Provider -> providerForm(editor, update)
            is ServerConfigFeature.Editor.Document -> item(key = "document") {
                TextEditor(Pair(editor.kind, editor.original), editor.text, enabled = !state.isSaving, idField = if (editor.original == null) editor.id else null,
                    idEditable = !editor.fixedID, onID = { update(editor.copy(id = it)) }, onText = { update(editor.copy(text = it)) })
                SettingsFooterText(
                    stringResource(if (editor.kind == ConfigDocument.Kind.agent) R.string.settings_server_config_agents_footer else R.string.settings_server_config_skills_footer),
                    Modifier.padding(horizontal = 32.dp, vertical = 4.dp),
                )
            }
            is ServerConfigFeature.Editor.Config -> {
                if (state.configText == null) {
                    item(key = "config-new") {
                        SettingsFooterText(stringResource(R.string.settings_server_config_file_missing), Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                }
                item(key = "config") {
                    TextEditor("config", editor.text, enabled = !state.isSaving, idField = null, onID = {}, onText = { update(editor.copy(text = it)) })
                }
            }
        }
        state.saveError?.let { message ->
            item(key = "save-error") {
                Text(message, style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.destructive, modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
            }
        }
        if (!editor.isNew && editor !is ServerConfigFeature.Editor.Config) {
            settingsSection(key = "delete") {
                SettingsButtonRow(stringResource(CoreR.string.common_delete), { send(ServerConfigFeature.Action.DeleteTapped) }, destructive = true, enabled = !state.isSaving)
            }
        }
    }

    if (state?.confirmingDelete == true) {
        OpenCodeAlertDialog(
            onDismissRequest = { send(ServerConfigFeature.Action.DeleteCancelled) },
            title = { Text(stringResource(R.string.settings_server_config_delete_title, title)) },
            text = { Text(stringResource(R.string.settings_server_config_delete_message)) },
            confirmButton = {
                TextButton(onClick = { send(ServerConfigFeature.Action.DeleteConfirmed) }) {
                    Text(stringResource(CoreR.string.common_delete), color = OpenCodeTheme.colors.destructive)
                }
            },
            dismissButton = {
                TextButton(onClick = { send(ServerConfigFeature.Action.DeleteCancelled) }) { Text(stringResource(CoreR.string.common_cancel)) }
            },
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.mcpForm(
    editor: ServerConfigFeature.Editor.MCP,
    update: (ServerConfigFeature.Editor) -> Unit,
) {
    item(key = "mcp-form") {
        // Typing stays local so the cursor never waits on the store; the store keeps the copy that saves.
        var form by remember(editor.original) { mutableStateOf(editor.form) }
        // The switch below writes `enabled` through the store, so take it from there.
        val change = { next: MCPServerForm -> form = next; update(editor.copy(form = next.copy(enabled = editor.form.enabled))) }
        val local = stringResource(R.string.settings_server_config_local)
        val remote = stringResource(R.string.settings_server_config_remote)
        FormColumn {
            OpenCodeTextField(form.name, { change(form.copy(name = it)) }, label = stringResource(R.string.settings_server_config_name), singleLine = true, keyboardOptions = plain)
            SettingsSegmentedControl(
                options = listOf(false, true),
                selected = form.remote,
                title = { if (it) remote else local },
                onSelect = { change(form.copy(remote = it)) },
            )
            if (form.remote) {
                OpenCodeTextField(form.url, { change(form.copy(url = it)) }, label = stringResource(R.string.settings_server_config_url), singleLine = true,
                    keyboardOptions = plain.copy(keyboardType = KeyboardType.Uri))
            } else {
                OpenCodeTextField(form.command, { change(form.copy(command = it)) }, label = stringResource(R.string.settings_server_config_command),
                    placeholder = "npx -y @modelcontextprotocol/server-everything", textStyle = mono(), keyboardOptions = plain)
            }
            OpenCodeTextField(
                form.variables,
                { change(form.copy(variables = it)) },
                label = stringResource(if (form.remote) R.string.settings_server_config_headers else R.string.settings_server_config_environment),
                placeholder = "KEY=value",
                supportingText = stringResource(R.string.settings_server_config_variables_hint),
                minLines = 2,
                textStyle = mono(),
                keyboardOptions = plain,
            )
        }
    }
    settingsSection(key = "mcp-enabled") {
        var enabled by remember(editor.original) { mutableStateOf(editor.form.enabled) }
        SettingsToggleRow(stringResource(R.string.settings_server_config_enabled), enabled, { enabled = it; update(editor.copy(form = editor.form.copy(enabled = it))) })
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.providerForm(
    editor: ServerConfigFeature.Editor.Provider,
    update: (ServerConfigFeature.Editor) -> Unit,
) {
    item(key = "provider-form") {
        var form by remember(editor.original) { mutableStateOf(editor.form) }
        val change = { next: ProviderForm -> form = next; update(editor.copy(form = next.copy(openAICompatible = editor.form.openAICompatible))) }
        FormColumn {
            OpenCodeTextField(form.id, { change(form.copy(id = it)) }, label = stringResource(R.string.settings_server_config_provider_id),
                supportingText = stringResource(R.string.settings_server_config_provider_id_hint), singleLine = true, keyboardOptions = plain)
            OpenCodeTextField(form.name, { change(form.copy(name = it)) }, label = stringResource(R.string.settings_server_config_display_name), singleLine = true)
            OpenCodeTextField(form.baseURL, { change(form.copy(baseURL = it)) }, label = stringResource(R.string.settings_server_config_base_url),
                placeholder = "https://api.example.com/v1", singleLine = true, keyboardOptions = plain.copy(keyboardType = KeyboardType.Uri))
            OpenCodeTextField(form.apiKey, { change(form.copy(apiKey = it)) }, label = stringResource(R.string.settings_server_config_api_key),
                supportingText = stringResource(R.string.settings_server_config_api_key_hint), singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = plain.copy(keyboardType = KeyboardType.Password))
            OpenCodeTextField(form.models, { change(form.copy(models = it)) }, label = stringResource(R.string.settings_server_config_models),
                supportingText = stringResource(R.string.settings_server_config_models_hint), minLines = 3, textStyle = mono(), keyboardOptions = plain)
        }
    }
    settingsSection(key = "provider-compatible", footer = { SettingsFooterText(stringResource(R.string.settings_server_config_compatible_footer)) }) {
        var compatible by remember(editor.original) { mutableStateOf(editor.form.openAICompatible) }
        SettingsToggleRow(stringResource(R.string.settings_server_config_compatible), compatible, {
            compatible = it
            update(editor.copy(form = editor.form.copy(openAICompatible = it)))
        })
    }
}

@Composable
private fun TextEditor(
    key: Any,
    text: String,
    enabled: Boolean,
    idField: String?,
    onID: (String) -> Unit,
    onText: (String) -> Unit,
    idEditable: Boolean = true,
) {
    var value by remember(key) { mutableStateOf(text) }
    var id by remember(key) { mutableStateOf(idField.orEmpty()) }
    FormColumn {
        if (idField != null) {
            OpenCodeTextField(id, { id = it; onID(it) }, label = stringResource(R.string.settings_server_config_id),
                supportingText = if (idEditable) stringResource(R.string.settings_server_config_id_hint) else null, singleLine = true,
                enabled = enabled, readOnly = !idEditable, keyboardOptions = plain)
        }
        OpenCodeTextField(value, { value = it; onText(it) }, modifier = Modifier.fillMaxWidth(), minLines = 12, textStyle = mono(), enabled = enabled, keyboardOptions = plain)
    }
}

@Composable
private fun FormColumn(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
}

@Composable
private fun mono() = OpenCodeTextFieldDefaults.textStyle.copy(fontFamily = OpenCodeFonts.monospace)

private val plain = KeyboardOptions(autoCorrectEnabled = false)
