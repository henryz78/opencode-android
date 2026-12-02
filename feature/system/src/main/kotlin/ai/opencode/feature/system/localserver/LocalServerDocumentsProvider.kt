package ai.opencode.feature.system.localserver

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Run on This Phone's home folder (/root in Debian) in the system Files app and every app's file
 * picker. Links are left out: they point into the guest, which the host would resolve elsewhere.
 */
class LocalServerDocumentsProvider : DocumentsProvider() {
    private val home: File by lazy { LocalServerPaths(requireNotNull(context)).home }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: rootColumns)
        if (!home.isDirectory) return result
        val context = requireNotNull(context)
        result.newRow()
            .add(Root.COLUMN_ROOT_ID, LocalServerDocuments.ROOT)
            .add(Root.COLUMN_DOCUMENT_ID, LocalServerDocuments.ROOT)
            .add(Root.COLUMN_TITLE, context.applicationInfo.loadLabel(context.packageManager).toString())
            .add(Root.COLUMN_ICON, context.applicationInfo.icon)
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
            .add(Root.COLUMN_MIME_TYPES, "*/*")
            .add(Root.COLUMN_AVAILABLE_BYTES, StatFs(home.path).availableBytes)
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: documentColumns).also { addRow(it, documentId, file(documentId)) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val result = MatrixCursor(projection ?: documentColumns)
        val parent = file(parentDocumentId)
        for (child in parent.listFiles().orEmpty().sortedBy { it.name }) {
            if (isLink(child)) continue
            addRow(result, LocalServerDocuments.childId(parentDocumentId, child.name), child)
        }
        return result
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val file = file(documentId)
        if (file.isDirectory) throw FileNotFoundException("A folder")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = file(parentDocumentId)
        val name = LocalServerDocuments.freeName(LocalServerDocuments.cleanName(displayName)) { File(parent, it).exists() }
        val file = File(parent, name)
        val created = if (mimeType == Document.MIME_TYPE_DIR) file.mkdir() else file.createNewFile()
        if (!created) throw IOException("Couldn’t create $name")
        return LocalServerDocuments.childId(parentDocumentId, name)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        if (documentId == LocalServerDocuments.ROOT) throw UnsupportedOperationException("The home folder")
        val file = file(documentId)
        val parentId = documentId.substringBeforeLast('/')
        val name = LocalServerDocuments.cleanName(displayName)
        val target = File(file.parentFile, name)
        if (target.exists() || !file.renameTo(target)) throw IOException("Couldn’t rename to $name")
        return LocalServerDocuments.childId(parentId, name)
    }

    override fun deleteDocument(documentId: String) {
        if (documentId == LocalServerDocuments.ROOT) throw UnsupportedOperationException("The home folder")
        LocalServerRuntime.deleteTree(file(documentId).toPath())
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        LocalServerDocuments.isChild(parentDocumentId, documentId)

    private fun file(documentId: String): File {
        val file = LocalServerDocuments.file(home, documentId) ?: throw FileNotFoundException("Not in the home folder")
        if (isLink(file) || !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw FileNotFoundException("No such document")
        return file
    }

    private fun addRow(cursor: MatrixCursor, documentId: String, file: File) {
        val isRoot = documentId == LocalServerDocuments.ROOT
        val flags = when {
            file.isDirectory -> Document.FLAG_DIR_SUPPORTS_CREATE
            else -> Document.FLAG_SUPPORTS_WRITE
        } or if (isRoot) 0 else Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, documentId)
            .add(Document.COLUMN_DISPLAY_NAME, if (isRoot) "root" else file.name)
            .add(Document.COLUMN_MIME_TYPE, if (file.isDirectory) Document.MIME_TYPE_DIR else mimeType(file.name))
            .add(Document.COLUMN_SIZE, if (file.isDirectory) null else file.length())
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            .add(Document.COLUMN_FLAGS, flags)
    }

    private fun isLink(file: File) = Files.isSymbolicLink(file.toPath())

    private fun mimeType(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    companion object {
        fun authority(context: Context) = "${context.packageName}.localserver.documents"

        /** Tells the Files app the home folder appeared or went, so it shows or drops the root. */
        fun notifyRootsChanged(context: Context) =
            context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority(context)), null)

        private val rootColumns = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_ICON,
            Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_AVAILABLE_BYTES,
        )
        private val documentColumns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}

/** Document IDs: `root` for the home folder, `root/<path>` under it. */
internal object LocalServerDocuments {
    const val ROOT = "root"

    /** The file [documentId] names under [home], or null when it would leave it or cross a link. */
    fun file(home: File, documentId: String): File? {
        if (documentId == ROOT) return home
        val path = documentId.removePrefix("$ROOT/").takeIf { it != documentId } ?: return null
        return if (LocalServerBackup.isInside(home, path)) File(home, path) else null
    }

    fun childId(parentId: String, name: String) = "$parentId/$name"

    fun isChild(parentId: String, documentId: String) = documentId.startsWith("$parentId/")

    fun cleanName(name: String): String {
        val cleaned = name.replace('/', '_').replace('\u0000', '_').trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "_" else cleaned
    }

    /** [name], or `name (2).ext` and on, the first that [taken] doesn't claim. */
    fun freeName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val extension = name.substring(dot)
        return generateSequence(2) { it + 1 }.map { "$base ($it)$extension" }.first { !taken(it) }
    }
}
