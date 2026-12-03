package ai.opencode.feature.system.localserver

import java.io.File
import java.io.IOException

/**
 * Text files in the phone server's global OpenCode folder (`~/.config/opencode`): its config, and
 * the `skills/` and `agents/` folders. Paths are relative to that folder and never leave it.
 */
class LocalServerConfigFiles(private val root: File) {
    /** Files below [folder], relative to the root, sorted; hidden entries skipped. */
    fun list(folder: String): List<String> {
        val base = resolve(folder)
        if (!base.isDirectory) return emptyList()
        return base.walkTopDown()
            .maxDepth(MAX_DEPTH)
            .onEnter { it == base || !it.name.startsWith(".") }
            .filter { it.isFile && !it.name.startsWith(".") }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .sorted()
            .toList()
    }

    fun read(path: String): String? = resolve(path).takeIf { it.isFile }?.readText()

    /** Writes through a temporary file, so the server's watcher never reads half a file. */
    fun write(path: String, text: String) {
        val file = resolve(path)
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, ".${file.name}.new")
        temporary.writeText(text)
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("Couldn't replace the file")
        }
    }

    /** Deletes a file, or a folder with everything in it. */
    fun delete(path: String) {
        val file = resolve(path)
        if (file.exists() && !file.deleteRecursively()) throw IOException("Couldn't delete the file")
    }

    private fun resolve(path: String): File {
        require(LocalServerBackup.isSafe(path)) { "Unsafe path" }
        val file = File(root, path)
        val canonicalRoot = root.canonicalFile
        require(file.canonicalFile.toPath().startsWith(canonicalRoot.toPath())) { "Outside the config folder" }
        return file
    }

    companion object {
        private const val MAX_DEPTH = 4

        fun of(paths: LocalServerPaths): LocalServerConfigFiles = LocalServerConfigFiles(File(paths.home, ".config/opencode"))
    }
}
