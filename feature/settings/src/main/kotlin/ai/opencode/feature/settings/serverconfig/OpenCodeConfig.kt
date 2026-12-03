package ai.opencode.feature.settings.serverconfig

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The global `opencode.json(c)` as a JSON object, and the edits Settings › Server Configuration makes to it. */
object OpenCodeConfig {
    const val JSON = "opencode.json"
    const val JSONC = "opencode.jsonc"
    const val OPENAI_COMPATIBLE = "@opencode/ai/providers/openai-compatible"
    private const val SCHEMA = "https://opencode.ai/config.json"

    /** What a new config file starts with. */
    const val STARTER = "{\n  \"\$schema\": \"$SCHEMA\"\n}\n"

    private val json = Json { prettyPrint = true; prettyPrintIndent = "  " }

    /** Parses JSON or JSONC (comments, trailing commas); throws on anything else. */
    fun parse(text: String): JsonObject {
        val stripped = stripJsonc(text)
        if (stripped.isBlank()) return JsonObject(emptyMap())
        return Json.parseToJsonElement(stripped) as? JsonObject ?: throw IllegalArgumentException("The top level isn’t an object")
    }

    // shortcut: comments in a .jsonc file are dropped when a form saves it; use the raw editor to keep them.
    fun encode(config: JsonObject): String {
        val withSchema = if ("\$schema" in config) config else JsonObject(mapOf("\$schema" to JsonPrimitive(SCHEMA)) + config)
        return json.encodeToString(JsonObject.serializer(), withSchema) + "\n"
    }

    /** Removes `//` and block comments outside strings, and commas before `}` or `]`. */
    fun stripJsonc(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                out.append(c)
                if (c == '\\' && i + 1 < text.length) {
                    out.append(text[i + 1])
                    i += 2
                    continue
                }
                if (c == '"') inString = false
                i++
                continue
            }
            when {
                c == '"' -> { inString = true; out.append(c); i++ }
                c == '/' && text.getOrNull(i + 1) == '/' -> { while (i < text.length && text[i] != '\n') i++ }
                c == '/' && text.getOrNull(i + 1) == '*' -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                }
                c == ',' -> {
                    val next = text.getOrNull(skipBlank(text, i + 1))
                    if (next != '}' && next != ']') out.append(c)
                    i++
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /** The index of the next character that isn't whitespace or a comment. */
    private fun skipBlank(text: String, from: Int): Int {
        var i = from
        while (i < text.length) {
            i = when {
                text[i].isWhitespace() -> i + 1
                text.startsWith("//", i) -> text.indexOf('\n', i).let { if (it < 0) text.length else it }
                text.startsWith("/*", i) -> text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
                else -> return i
            }
        }
        return i
    }

    fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    fun JsonObject.objectAt(key: String): JsonObject? = this[key] as? JsonObject

    fun mcpServers(config: JsonObject): Map<String, JsonObject> = entries(config.objectAt("mcp")?.objectAt("servers"))

    fun providers(config: JsonObject): Map<String, JsonObject> = entries(config.objectAt("providers"))

    private fun entries(map: JsonObject?): Map<String, JsonObject> =
        map.orEmpty().mapNotNull { (key, value) -> (value as? JsonObject)?.let { key to it } }.toMap()

    /** Sets (or, with a null [value], removes) a top-level string. */
    fun withString(config: JsonObject, key: String, value: String?): JsonObject =
        JsonObject(if (value == null) config - key else config + (key to JsonPrimitive(value)))

    /** Replaces [original] (null when new) with [name], or removes it when [value] is null. */
    fun withMCPServer(config: JsonObject, original: String?, name: String, value: JsonObject?): JsonObject {
        val mcp = config.objectAt("mcp") ?: JsonObject(emptyMap())
        val servers = replaced(mcp.objectAt("servers"), original, name, value)
        return JsonObject(config + ("mcp" to JsonObject(mcp + ("servers" to servers))))
    }

    fun withProvider(config: JsonObject, original: String?, id: String, value: JsonObject?): JsonObject =
        JsonObject(config + ("providers" to replaced(config.objectAt("providers"), original, id, value)))

    private fun replaced(map: JsonObject?, original: String?, key: String, value: JsonObject?): JsonObject {
        val entries = LinkedHashMap<String, JsonElement>()
        for ((name, element) in map.orEmpty()) {
            when {
                name == original && value != null -> entries[key] = value
                name == original || name == key -> Unit
                else -> entries[name] = element
            }
        }
        if (value != null) entries[key] = value
        return JsonObject(entries)
    }

    /** Splits a command line on spaces, keeping quoted parts whole. */
    fun splitCommand(line: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var started = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quote != null && c == quote -> quote = null
                quote == '"' && c == '\\' && i + 1 < line.length -> { current.append(line[i + 1]); i++ }
                quote != null -> current.append(c)
                c == '"' || c == '\'' -> { quote = c; started = true }
                c.isWhitespace() -> if (started) { parts += current.toString(); current.clear(); started = false }
                else -> { current.append(c); started = true }
            }
            i++
        }
        if (started) parts += current.toString()
        return parts
    }

    fun joinCommand(parts: List<String>): String = parts.joinToString(" ") { part ->
        if (part.isNotEmpty() && part.none { it.isWhitespace() || it == '"' || it == '\'' }) part
        else "\"" + part.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    /** `KEY=VALUE` lines → a string map; blank lines and lines without `=` are skipped. */
    fun parseVariables(text: String): Map<String, String> = text.lines()
        .mapNotNull { line ->
            val index = line.indexOf('=')
            if (index <= 0) null else line.substring(0, index).trim() to line.substring(index + 1).trim()
        }
        .filter { it.first.isNotEmpty() }
        .toMap()

    fun formatVariables(map: JsonObject?): String =
        map.orEmpty().entries.joinToString("\n") { (key, value) -> "$key=${(value as? JsonPrimitive)?.contentOrNull ?: value}" }

    fun stringMap(map: Map<String, String>): JsonObject = JsonObject(map.mapValues { JsonPrimitive(it.value) })
}

/** The form for one MCP server (`mcp.servers.<name>`); fields it doesn't show are kept as they are. */
data class MCPServerForm(
    val name: String = "",
    val remote: Boolean = false,
    /** A local server's command line. */
    val command: String = "",
    val url: String = "",
    /** A local server's environment, or a remote one's headers, as `KEY=VALUE` lines. */
    val variables: String = "",
    val enabled: Boolean = true,
) {
    fun applied(to: JsonObject?): JsonObject {
        val keep = LinkedHashMap(to.orEmpty())
        val dropped = if (remote) listOf("command", "environment", "cwd") else listOf("url", "headers", "oauth")
        dropped.forEach(keep::remove)
        keep["type"] = JsonPrimitive(if (remote) "remote" else "local")
        val variables = OpenCodeConfig.parseVariables(variables)
        val variablesKey = if (remote) "headers" else "environment"
        if (remote) {
            keep["url"] = JsonPrimitive(url.trim())
        } else {
            keep["command"] = JsonArray(OpenCodeConfig.splitCommand(command).map(::JsonPrimitive))
        }
        if (variables.isEmpty()) keep.remove(variablesKey) else keep[variablesKey] = OpenCodeConfig.stringMap(variables)
        if (enabled) keep.remove("disabled") else keep["disabled"] = JsonPrimitive(true)
        return JsonObject(keep)
    }

    val isComplete: Boolean
        get() = name.isNotBlank() && if (remote) url.isNotBlank() else OpenCodeConfig.splitCommand(command).isNotEmpty()

    companion object {
        fun from(name: String, server: JsonObject): MCPServerForm {
            val remote = (server["type"] as? JsonPrimitive)?.contentOrNull == "remote" || ("url" in server && "command" !in server)
            val command = (server["command"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            return MCPServerForm(
                name = name,
                remote = remote,
                command = OpenCodeConfig.joinCommand(command),
                url = (server["url"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                variables = OpenCodeConfig.formatVariables(server[if (remote) "headers" else "environment"] as? JsonObject),
                enabled = (server["disabled"] as? JsonPrimitive)?.contentOrNull != "true",
            )
        }
    }
}

/** The form for one provider (`providers.<id>`): its name, endpoint, key and models. */
data class ProviderForm(
    val id: String = "",
    val name: String = "",
    val baseURL: String = "",
    val apiKey: String = "",
    /** Model IDs, one per line. */
    val models: String = "",
    /** Uses OpenCode's OpenAI-compatible package; off for a built-in provider's own. */
    val openAICompatible: Boolean = true,
) {
    val modelIDs: List<String> get() = models.lines().map(String::trim).filter(String::isNotEmpty).distinct()

    val isComplete: Boolean get() = id.isNotBlank() && (!openAICompatible || (baseURL.isNotBlank() && modelIDs.isNotEmpty()))

    fun applied(to: JsonObject?): JsonObject {
        val keep = LinkedHashMap(to.orEmpty())
        if (name.isBlank()) keep.remove("name") else keep["name"] = JsonPrimitive(name.trim())
        val wasCompatible = (keep["package"] as? JsonPrimitive)?.contentOrNull == OpenCodeConfig.OPENAI_COMPATIBLE
        when {
            openAICompatible -> keep["package"] = JsonPrimitive(OpenCodeConfig.OPENAI_COMPATIBLE)
            wasCompatible -> keep.remove("package")
        }
        val settings = LinkedHashMap((keep["settings"] as? JsonObject).orEmpty())
        if (baseURL.isBlank()) settings.remove("baseURL") else settings["baseURL"] = JsonPrimitive(baseURL.trim())
        if (apiKey.isBlank()) settings.remove("apiKey") else settings["apiKey"] = JsonPrimitive(apiKey.trim())
        if (settings.isEmpty()) keep.remove("settings") else keep["settings"] = JsonObject(settings)
        val existing = (keep["models"] as? JsonObject).orEmpty()
        val models = modelIDs.associateWith { id -> existing[id] ?: JsonObject(mapOf("name" to JsonPrimitive(id))) }
        if (models.isEmpty()) keep.remove("models") else keep["models"] = JsonObject(models)
        return JsonObject(keep)
    }

    companion object {
        fun from(id: String, provider: JsonObject): ProviderForm {
            val settings = provider["settings"] as? JsonObject
            return ProviderForm(
                id = id,
                name = (provider["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                baseURL = (settings?.get("baseURL") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                apiKey = (settings?.get("apiKey") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                models = (provider["models"] as? JsonObject)?.keys.orEmpty().joinToString("\n"),
                openAICompatible = (provider["package"] as? JsonPrimitive)?.contentOrNull == OpenCodeConfig.OPENAI_COMPATIBLE,
            )
        }
    }
}

/** A skill or agent Markdown file in the global folder. */
data class ConfigDocument(val kind: Kind, val id: String, val path: String, val deletePath: String) {
    enum class Kind(val folder: String) { skill("skills"), agent("agents") }

    companion object {
        /** IDs safe as a file or folder name. */
        val idPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

        /** The skills and agents found among [paths] (relative to the global folder), as OpenCode names them. */
        fun found(kind: Kind, paths: List<String>): List<ConfigDocument> {
            val prefix = kind.folder + "/"
            return paths.filter { it.startsWith(prefix) && it.endsWith(".md") }.mapNotNull { path ->
                val inside = path.removePrefix(prefix)
                val parts = inside.split('/')
                when (kind) {
                    Kind.skill -> when {
                        parts.size == 1 -> ConfigDocument(kind, inside.removeSuffix(".md"), path, path)
                        parts.last() == "SKILL.md" -> ConfigDocument(kind, parts[parts.size - 2], path, path.removeSuffix("/SKILL.md"))
                        else -> null
                    }
                    Kind.agent -> ConfigDocument(kind, inside.removeSuffix(".md"), path, path)
                }
            }
                // A folder with SKILL.md is one skill; Markdown files inside it are its own.
                .filter { document -> kind != Kind.skill || paths.none { other -> other.endsWith("/SKILL.md") && other != document.path && document.path.startsWith(other.removeSuffix("SKILL.md")) } }
                .sortedBy { it.id.lowercase() }
        }

        fun new(kind: Kind, id: String): ConfigDocument = when (kind) {
            Kind.skill -> ConfigDocument(kind, id, "skills/$id/SKILL.md", "skills/$id")
            Kind.agent -> ConfigDocument(kind, id, "agents/$id.md", "agents/$id.md")
        }

        fun template(kind: Kind): String = when (kind) {
            Kind.skill -> "---\ndescription: \"\"\n---\n\n"
            Kind.agent -> "---\ndescription: \"\"\nmode: primary\n---\n\n"
        }
    }
}
