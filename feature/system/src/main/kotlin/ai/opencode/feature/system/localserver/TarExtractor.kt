package ai.opencode.feature.system.localserver

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission

/**
 * Unpacks a tar stream (ustar, PAX and GNU long names) into a directory: regular files,
 * directories and symlinks as they are, hard links as copies (an app's data directory can't hold
 * them). Device nodes and FIFOs are skipped; PRoot binds the host's /dev. Every file and directory
 * stays readable and writable by its owner so it can be updated and deleted later.
 */
class TarExtractor(
    private val destination: File,
    /** Leading path components dropped from every entry, like `tar --strip-components`. */
    private val stripComponents: Int = 0,
    /** Which (stripped) paths to keep; everything by default. */
    private val include: (String) -> Boolean = { true },
) {
    class Summary(val files: Int, val directories: Int, val symlinks: Int, val hardLinks: Int, val skipped: Int)

    private var files = 0
    private var directories = 0
    private var symlinks = 0
    private var hardLinks = 0
    private var skipped = 0
    private val directoryModes = LinkedHashMap<File, Int>()
    private val root = destination.canonicalFile

    fun extract(input: InputStream, onBytes: (Long) -> Unit = {}): Summary {
        root.mkdirs()
        val stream = CountingStream(input, onBytes)
        val header = ByteArray(BLOCK)
        var longName: String? = null
        var longLink: String? = null
        var pax: Map<String, String> = emptyMap()
        while (true) {
            if (!stream.readBlock(header)) break
            if (header.all { it == 0.toByte() }) break
            val type = header[156].toInt().toChar()
            val size = pax["size"]?.toLong() ?: parseNumber(header, 124, 12)
            when (type) {
                'x' -> { pax = parsePax(stream.readText(size)); continue }
                'g' -> { stream.skipPadded(size); continue }
                'L' -> { longName = stream.readText(size).trimEnd('\u0000'); continue }
                'K' -> { longLink = stream.readText(size).trimEnd('\u0000'); continue }
            }
            val name = pax["path"] ?: longName ?: headerName(header)
            val link = pax["linkpath"] ?: longLink ?: field(header, 157, 100)
            val mode = parseNumber(header, 100, 8).toInt() and 0xfff
            longName = null
            longLink = null
            pax = emptyMap()

            val relative = strip(name)
            val target = relative?.takeIf(include)?.let(::resolve)
            if (target == null) {
                stream.skipPadded(size)
                continue
            }
            when (type) {
                '0', '\u0000', '7' -> {
                    target.parentFile?.mkdirs()
                    replace(target)
                    target.outputStream().use { stream.copyTo(it, size) }
                    stream.skipPadding(size)
                    setMode(target, mode or OWNER_READ_WRITE)
                    files++
                }
                '5' -> {
                    target.mkdirs()
                    directoryModes[target] = mode
                    directories++
                    stream.skipPadded(size)
                }
                '2' -> {
                    target.parentFile?.mkdirs()
                    replace(target)
                    Files.createSymbolicLink(target.toPath(), Paths.get(link))
                    symlinks++
                    stream.skipPadded(size)
                }
                '1' -> {
                    val source = strip(link)?.let(::resolve)
                    if (source != null && source.isFile) {
                        target.parentFile?.mkdirs()
                        replace(target)
                        source.copyTo(target, overwrite = true)
                        setMode(target, (modeOf(source) ?: mode) or OWNER_READ_WRITE)
                        hardLinks++
                    } else {
                        skipped++
                    }
                    stream.skipPadded(size)
                }
                else -> {
                    skipped++
                    stream.skipPadded(size)
                }
            }
        }
        // Last, so a read-only directory still took its files.
        for ((directory, mode) in directoryModes) setMode(directory, mode or OWNER_ALL)
        return Summary(files, directories, symlinks, hardLinks, skipped)
    }

    private fun strip(name: String): String? {
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.size <= stripComponents) return null
        return parts.drop(stripComponents).joinToString("/")
    }

    /** The entry's file under [root], or null for a path that would leave it. */
    private fun resolve(relative: String): File? {
        if (relative.split('/').any { it == ".." }) return null
        val file = File(root, relative)
        val parent = file.parentFile?.canonicalFile ?: return null
        // The parent may be a symlink the archive made; it still has to stay inside.
        if (parent != root && !parent.path.startsWith(root.path + File.separator)) return null
        return file
    }

    private fun replace(target: File) {
        val path = target.toPath()
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.deleteIfExists(path)
    }

    private fun modeOf(file: File): Int? = try {
        Files.getPosixFilePermissions(file.toPath()).fold(0) { mode, permission -> mode or (PERMISSION_BITS[permission] ?: 0) }
    } catch (_: UnsupportedOperationException) {
        null
    }

    private fun setMode(file: File, mode: Int) {
        val permissions = PERMISSION_BITS.filterValues { mode and it != 0 }.keys
        try {
            Files.setPosixFilePermissions(file.toPath(), permissions)
        } catch (_: UnsupportedOperationException) {
            file.setReadable(true, true)
            file.setWritable(true, true)
            if (mode and 0b001_001_001 != 0) file.setExecutable(true, mode and 0b000_001_001 == 0)
        }
    }

    private fun headerName(header: ByteArray): String {
        val name = field(header, 0, 100)
        val magic = field(header, 257, 6)
        val prefix = if (magic.startsWith("ustar")) field(header, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    private class CountingStream(private val input: InputStream, private val onBytes: (Long) -> Unit) {
        private var total = 0L
        private val buffer = ByteArray(64 * 1024)

        fun readBlock(into: ByteArray): Boolean {
            var read = 0
            while (read < into.size) {
                val n = input.read(into, read, into.size - read)
                if (n < 0) {
                    if (read == 0) return false
                    throw IOException("Truncated tar header")
                }
                read += n
            }
            advance(read.toLong())
            return true
        }

        fun copyTo(output: java.io.OutputStream, size: Long) {
            var remaining = size
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n < 0) throw IOException("Truncated tar entry")
                output.write(buffer, 0, n)
                remaining -= n
                advance(n.toLong())
            }
        }

        fun readText(size: Long): String {
            val bytes = java.io.ByteArrayOutputStream()
            copyTo(bytes, size)
            skipPadding(size)
            return bytes.toString(Charsets.UTF_8.name())
        }

        fun skipPadded(size: Long) {
            skip(size)
            skipPadding(size)
        }

        fun skipPadding(size: Long) {
            val padding = (BLOCK - size % BLOCK) % BLOCK
            skip(padding)
        }

        private fun skip(count: Long) {
            var remaining = count
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n < 0) throw IOException("Truncated tar entry")
                remaining -= n
                advance(n.toLong())
            }
        }

        private fun advance(count: Long) {
            total += count
            onBytes(total)
        }
    }

    companion object {
        private const val BLOCK = 512
        private const val OWNER_READ_WRITE = 0b110_000_000
        private const val OWNER_ALL = 0b111_000_000

        private val PERMISSION_BITS = mapOf(
            PosixFilePermission.OWNER_READ to 0b100_000_000,
            PosixFilePermission.OWNER_WRITE to 0b010_000_000,
            PosixFilePermission.OWNER_EXECUTE to 0b001_000_000,
            PosixFilePermission.GROUP_READ to 0b000_100_000,
            PosixFilePermission.GROUP_WRITE to 0b000_010_000,
            PosixFilePermission.GROUP_EXECUTE to 0b000_001_000,
            PosixFilePermission.OTHERS_READ to 0b000_000_100,
            PosixFilePermission.OTHERS_WRITE to 0b000_000_010,
            PosixFilePermission.OTHERS_EXECUTE to 0b000_000_001,
        )

        private fun field(header: ByteArray, offset: Int, length: Int): String {
            var end = offset
            while (end < offset + length && header[end] != 0.toByte()) end++
            return String(header, offset, end - offset, Charsets.UTF_8)
        }

        /** Octal, or GNU base-256 when the high bit is set. */
        private fun parseNumber(header: ByteArray, offset: Int, length: Int): Long {
            if (header[offset].toInt() and 0x80 != 0) {
                var value = 0L
                for (i in offset + 1 until offset + length) value = (value shl 8) or (header[i].toLong() and 0xff)
                return value
            }
            val text = field(header, offset, length).trim().trim('\u0000')
            return if (text.isEmpty()) 0 else text.toLong(8)
        }

        /** `<length> <key>=<value>\n` records. */
        private fun parsePax(text: String): Map<String, String> {
            val result = HashMap<String, String>()
            var index = 0
            val bytes = text.toByteArray(Charsets.UTF_8)
            while (index < bytes.size) {
                val space = bytes.indexOfFrom(' '.code.toByte(), index)
                if (space < 0) break
                val length = String(bytes, index, space - index, Charsets.UTF_8).toIntOrNull() ?: break
                if (length <= 0 || index + length > bytes.size) break
                val record = String(bytes, space + 1, index + length - space - 2, Charsets.UTF_8)
                val equals = record.indexOf('=')
                if (equals > 0) result[record.substring(0, equals)] = record.substring(equals + 1)
                index += length
            }
            return result
        }

        private fun ByteArray.indexOfFrom(value: Byte, from: Int): Int {
            for (i in from until size) if (this[i] == value) return i
            return -1
        }
    }
}
