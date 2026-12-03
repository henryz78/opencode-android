package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.settings.Locked
import ai.opencode.feature.settings.serverconfig.ServerConfigFeature.Action
import ai.opencode.feature.settings.serverconfig.ServerConfigFeature.Editor
import ai.opencode.feature.settings.serverconfig.ServerConfigFeature.Snapshot
import ai.opencode.feature.settings.serverconfig.ServerConfigFeature.State
import ai.opencode.feature.system.localserver.LocalServerClient
import ai.opencode.feature.system.localserver.LocalServerStatus
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeAutocompleteAgent
import ai.opencode.server.model.OpenCodeModelCatalog
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class ServerConfigTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://127.0.0.1:4096", username = "opencode", password = "secret")

    private fun files(initial: Map<String, String>): Pair<Locked<Map<String, String>>, LocalServerClient> {
        val files = Locked(initial)
        return files to LocalServerClient(
            isSupported = { true },
            status = { flowOf(LocalServerStatus.Unsupported) },
            install = {}, start = {}, stop = {}, uninstall = {}, log = { "" },
            listConfigFiles = { folder -> files.value.keys.filter { it.startsWith("$folder/") }.sorted() },
            readConfigFile = { path -> files.value[path] },
            writeConfigFile = { path, text -> files.update { it + (path to text) } },
            deleteConfigFile = { path -> files.update { map -> map.filterKeys { it != path && !it.startsWith("$path/") } } },
        )
    }

    private val offline = OpenCodeClient.testValue.copy(modelCatalog = { _, _ -> throw OpenCodeClientError("Offline") })

    @Test fun jsoncWithCommentsAndTrailingCommasParses() {
        val config = OpenCodeConfig.parse(
            """
            {
              // the default
              "model": "a/b", /* inline */
              "url": "http://x//y",
              "list": [1, 2,],
            }
            """.trimIndent(),
        )
        assertEquals(JsonPrimitive("a/b"), config["model"])
        assertEquals(JsonPrimitive("http://x//y"), config["url"])
        assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), config["list"])
    }

    @Test fun mcpFormKeepsWhatItDoesNotShow() {
        val remote = OpenCodeConfig.parse("""{"type": "remote", "url": "https://mcp.example.com", "oauth": false, "timeout": {"call": 5}, "disabled": true}""")
        val form = MCPServerForm.from("example", remote)
        assertEquals(MCPServerForm("example", remote = true, url = "https://mcp.example.com", enabled = false), form)
        val local = form.copy(remote = false, command = "npx -y \"my server\"", variables = "LOG=info\nbad line", enabled = true).applied(remote)
        assertEquals(
            OpenCodeConfig.parse("""{"type": "local", "timeout": {"call": 5}, "command": ["npx", "-y", "my server"], "environment": {"LOG": "info"}}"""),
            local,
        )
        assertEquals("npx -y \"my server\"", MCPServerForm.from("example", local).command)
    }

    @Test fun providerFormWritesAnOpenAICompatibleProvider() {
        val form = ProviderForm(id = "acme", name = "Acme", baseURL = "https://llm.acme.dev/v1", apiKey = "k", models = "coder\n\ncoder\nchat")
        assertEquals(
            OpenCodeConfig.parse(
                """{"name": "Acme", "package": "${OpenCodeConfig.OPENAI_COMPATIBLE}", "settings": {"baseURL": "https://llm.acme.dev/v1", "apiKey": "k"},
                "models": {"coder": {"name": "coder"}, "chat": {"name": "chat"}}}""",
            ),
            form.applied(null),
        )
        val builtIn = ProviderForm(id = "openai", models = "custom", openAICompatible = false).applied(OpenCodeConfig.parse("""{"models": {"custom": {"modelID": "x"}}}"""))
        assertEquals(OpenCodeConfig.parse("""{"models": {"custom": {"modelID": "x"}}}"""), builtIn)
    }

    @Test fun skillsAndAgentsFollowOpenCodesIDs() {
        val skills = ConfigDocument.found(
            ConfigDocument.Kind.skill,
            listOf("skills/review.md", "skills/git-release/SKILL.md", "skills/git-release/references/policy.md", "skills/teams/deploy/SKILL.md"),
        )
        assertEquals(listOf("deploy", "git-release", "review"), skills.map { it.id })
        assertEquals("skills/teams/deploy", skills.first().deletePath)
        val agents = ConfigDocument.found(ConfigDocument.Kind.agent, listOf("agents/build.md", "agents/team/reviewer.md"))
        assertEquals(listOf("build", "team/reviewer"), agents.map { it.id })
    }

    @Test fun addingAnMCPServerWritesTheConfigAndRereads() = runTest {
        val before = "{\n  \"model\": \"a/b\"\n}\n"
        val (files, client) = files(mapOf("opencode.json" to before))
        val store = TestStore(State(server), ServerConfigFeature(), this) {
            this[LocalServerClient] = client
            this[OpenCodeClient] = offline
        }
        store.send(Action.Task) { it.copy(isLoading = true) }
        store.receive(Action.Loaded(Snapshot("opencode.json", before, emptyList(), emptyList()))) {
            it.copy(isLoading = false, configText = before, config = OpenCodeConfig.parse(before))
        }
        store.send(Action.MCPTapped(null)) { it.copy(editor = Editor.MCP(null, MCPServerForm())) }
        val form = MCPServerForm(name = "docs", remote = true, url = "https://mcp.example.com")
        store.send(Action.EditorChanged(Editor.MCP(null, form))) { it.copy(editor = Editor.MCP(null, form)) }
        store.send(Action.SaveTapped) { it.copy(isSaving = true) }
        store.receive(Action.Saved) { it.copy(isSaving = false, editor = null) }
        val after = files.value.getValue("opencode.json")
        store.receive(Action.Loaded(Snapshot("opencode.json", after, emptyList(), emptyList()))) {
            it.copy(configText = after, config = OpenCodeConfig.parse(after))
        }
        store.finish()
        assertEquals(
            OpenCodeConfig.parse("""{"${'$'}schema": "https://opencode.ai/config.json", "model": "a/b", "mcp": {"servers": {"docs": {"type": "remote", "url": "https://mcp.example.com"}}}}"""),
            OpenCodeConfig.parse(after),
        )
    }

    @Test fun aConfigThatDoesNotParseIsNeverOverwrittenByAForm() = runTest {
        val broken = "{ \"model\": "
        val (files, client) = files(mapOf("opencode.jsonc" to broken))
        val store = TestStore(State(server), ServerConfigFeature(), this) {
            this[LocalServerClient] = client
            this[OpenCodeClient] = offline
        }
        store.exhaustive = false
        store.send(Action.Task)
        store.receive(Action.Loaded(Snapshot("opencode.jsonc", broken, emptyList(), emptyList())))
        assertNull(store.state.config)
        store.send(Action.DefaultModelPicked("a/b"))
        store.send(Action.ProviderTapped(null))
        store.send(Action.EditorChanged(Editor.Provider(null, ProviderForm(id = "acme", baseURL = "https://x", models = "m"))))
        store.send(Action.SaveTapped)
        store.finish()
        assertEquals(store.state.configError, store.state.saveError)
        assertEquals(mapOf("opencode.jsonc" to broken), files.value)
    }

    @Test fun aRemoteServerOnlyReadsItsAgents() = runTest {
        val build = OpenCodeAutocompleteAgent(id = "build", name = "build", mode = "primary")
        val explore = OpenCodeAutocompleteAgent(id = "explore", name = "explore", mode = "subagent")

        val store = TestStore(State(server, editable = false), ServerConfigFeature(), this) {
            this[LocalServerClient] = LocalServerClient(
                isSupported = { true }, status = { flowOf(LocalServerStatus.Unsupported) },
                install = {}, start = {}, stop = {}, uninstall = {}, log = { "" },
                readConfigFile = { throw AssertionError("A remote server's files are never read") },
            )
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                modelCatalog = { _, _ -> OpenCodeModelCatalog(emptyList(), null) },
                primaryAgents = { _, _ -> listOf(build) },
                agents = { _, _ -> listOf(explore) },
            )
        }
        store.send(Action.Task)
        store.receive(Action.CatalogLoaded(emptyList(), listOf(build, explore))) { it.copy(agents = listOf(build, explore)) }
        store.send(Action.ConfigTapped) { it.copy(editor = Editor.Config(OpenCodeConfig.STARTER)) }
        store.send(Action.SaveTapped)
        store.finish()
        assertEquals(listOf(build), store.state.primaryAgents)
    }

    @Test fun changingABuiltInAgentWritesAFileWithItsID() = runTest {
        val plan = OpenCodeAutocompleteAgent(id = "plan", name = "plan", mode = "primary")
        val (files, client) = files(emptyMap())
        val store = TestStore(State(server, configText = null), ServerConfigFeature(), this) {
            this[LocalServerClient] = client
            this[OpenCodeClient] = offline
        }
        store.exhaustive = false
        store.send(Action.AgentOverrideTapped(plan))
        val text = "---\nmode: primary\n---\n\n"
        assertEquals(Editor.Document(ConfigDocument.Kind.agent, null, "plan", text, fixedID = true), store.state.editor)
        store.send(Action.SaveTapped)
        store.receive(Action.Saved)
        store.skipInFlightEffects()
        store.finish()
        assertEquals(text, files.value["agents/plan.md"])
    }
}
