package ai.opencode.feature.system.localserver

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream

/** A backup's first member: what it holds, so an import knows what it replaces. */
data class LocalServerBackupManifest(
    val includesProjects: Boolean,
    val created: Instant,
    /** The opencode that wrote it. */
    val opencodeVersion: String?,
    /** What it holds, relative to the guest's home folder. */
    val paths: List<String>,
) {
    fun toJson(): String = buildJsonObject {
        put("format", LocalServerBackup.FORMAT)
        put("kind", if (includesProjects) "full" else "config")
        put("created", created.toString())
        opencodeVersion?.let { put("opencode", it) }
        put("paths", JsonArray(paths.map(::JsonPrimitive)))
    }.toString()

    companion object {
        /** Null for anything but a manifest this version can read. */
        fun parse(text: String): LocalServerBackupManifest? = try {
            val json = Json.parseToJsonElement(text).jsonObject
            if (json["format"]?.jsonPrimitive?.content != LocalServerBackup.FORMAT.toString()) {
                null
            } else {
                val kind = json["kind"]?.jsonPrimitive?.content
                val paths = json["paths"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                if ((kind != "full" && kind != "config") || !paths.all(LocalServerBackup::isSafe)) {
                    null
                } else {
                    LocalServerBackupManifest(
                        includesProjects = kind == "full",
                        created = Instant.parse(json["created"]!!.jsonPrimitive.content),
                        opencodeVersion = json["opencode"]?.jsonPrimitive?.content,
                        paths = paths,
                    )
                }
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: NullPointerException) {
            null
        } catch (_: java.time.format.DateTimeParseException) {
            null
        }
    }
}

/**
 * Backups of the guest's home folder (/root) as `.tar.gz`, written and read by Debian's own tar so
 * links and modes survive. Settings only by default; with projects, everything but the cache.
 */
object LocalServerBackup {
    const val FORMAT = 1
    const val MANIFEST_NAME = "opencode-backup.json"
    const val MIME_TYPE = "application/gzip"
    /** Under Downloads, where the data an import replaces is saved first. */
    const val SAVED_FOLDER = "OpenCode"

    /** opencode's data folder (XDG), and its parts that belong to projects or only last a week. */
    private const val DATA = ".local/share/opencode"
    private val projectData = setOf("snapshot", "worktree", "repos", "log", "tool-output", "shell", "blobs")
    private val settings = listOf(".config/opencode", ".local/state/opencode", ".gitconfig", ".git-credentials", ".ssh")
    private const val CACHE = ".cache"

    /** Relative, inside the home folder, nothing climbing out. */
    fun isSafe(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith("/") && path.split('/').none { it.isEmpty() || it == "." || it == ".." }

    /** [path] under [home] with no linked folder on the way, so moving or deleting it on the host stays inside [home]. */
    fun isInside(home: File, path: String): Boolean {
        if (!isSafe(path)) return false
        var folder = home
        for (part in path.split('/').dropLast(1)) {
            folder = File(folder, part)
            if (!java.nio.file.Files.isDirectory(folder.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
        }
        return true
    }

    /** What a backup of [home] holds: the settings that exist, or every top-level entry but the cache. */
    fun paths(home: File, includesProjects: Boolean): List<String> {
        if (includesProjects) return home.list().orEmpty().filter { it != CACHE }.sorted()
        val data = File(home, DATA).list().orEmpty().filter { it !in projectData }.sorted().map { "$DATA/$it" }
        return (settings + data).filter { exists(File(home, it)) }
    }

    /** What an import replaces: everything a backup with projects would hold, or just what this one holds. */
    fun replaced(home: File, manifest: LocalServerBackupManifest): List<String> =
        if (manifest.includesProjects) paths(home, includesProjects = true)
        else manifest.paths.filter { isInside(home, it) && exists(File(home, it)) }

    /** Anything worth saving before an import: settings, sessions or a project. */
    fun hasData(home: File): Boolean =
        paths(home, includesProjects = false).isNotEmpty() || File(home, "projects").list().orEmpty().isNotEmpty()

    /** `tar` inside Debian writing the manifest (at the guest's /) and [paths] (under /root) to stdout. */
    fun exportCommand(paths: List<String>): List<String> =
        listOf("/bin/tar", "-czf", "-", "-C", "/", MANIFEST_NAME) + paths.map { "root/$it" }

    /** `tar` inside Debian unpacking just [paths] (under /root) from stdin. */
    fun importCommand(paths: List<String>): List<String> = listOf("/bin/tar", "-xzf", "-", "-C", "/") + paths.map { "root/$it" }

    /** Reads the manifest, which must come first; null when [input] isn't a backup. */
    fun readManifest(input: InputStream): LocalServerBackupManifest? = try {
        GZIPInputStream(input, 1 shl 16).use { gzip ->
            val header = gzip.readNBytes(512)
            if (header.size < 512) return null
            val name = header.copyOfRange(0, 100).takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
            if (name != MANIFEST_NAME && name != "./$MANIFEST_NAME") return null
            val size = header.copyOfRange(124, 136).toString(Charsets.US_ASCII).trim { it == ' ' || it == '\u0000' }.toLongOrNull(8)
            if (size == null || size > MAX_MANIFEST_BYTES) return null
            LocalServerBackupManifest.parse(gzip.readNBytes(size.toInt()).toString(Charsets.UTF_8))
        }
    } catch (_: IOException) {
        null
    }

    /** `opencode-phone-config-2026-12-02.tar.gz`, or `-full-` with projects. */
    fun fileName(includesProjects: Boolean, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
        "opencode-phone-${if (includesProjects) "full" else "config"}-${DAY.withZone(zone).format(now)}.tar.gz"

    /** What an import saves first: `opencode-phone-before-import-2026-12-02-1530.tar.gz`. */
    fun savedFileName(now: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
        "opencode-phone-before-import-${MINUTE.withZone(zone).format(now)}.tar.gz"

    fun exists(file: File) = file.exists() || java.nio.file.Files.isSymbolicLink(file.toPath())

    private const val MAX_MANIFEST_BYTES = 1L shl 20
    private val DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm")
}
