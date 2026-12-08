package dev.genhome

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

internal data class SharedMediaFile(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val uri: Uri
)

/** Indexes only the tree URI the user explicitly granted via ACTION_OPEN_DOCUMENT_TREE. */
internal class SafMediaCatalog(context: Context, private val tree: Uri) {
    private val resolver: ContentResolver = context.contentResolver
    private val files = ConcurrentHashMap<String, SharedMediaFile>()
    @Volatile private var lastScanMs = 0L
    @Volatile private var hasScanned = false
    @Volatile private var truncated = false

    fun snapshot(force: Boolean = false): List<SharedMediaFile> {
        if (!force && hasScanned && System.currentTimeMillis() - lastScanMs < 15_000) return files.values.sortedBy { it.name.lowercase() }
        synchronized(this) {
            if (!force && hasScanned && System.currentTimeMillis() - lastScanMs < 15_000) return files.values.sortedBy { it.name.lowercase() }
            files.clear()
            truncated = false
            val visited = HashSet<String>()
            val pending = ArrayDeque<Pair<String, Int>>()
            pending.add(DocumentsContract.getTreeDocumentId(tree) to 0)
            var count = 0
            while (pending.isNotEmpty() && count < MAX_DOCUMENTS) {
                val (parentId, depth) = pending.removeFirst()
                if (depth > MAX_DEPTH || !visited.add(parentId)) continue
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                )
                try {
                    resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                        val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val mimeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                        val sizeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                        if (idColumn < 0 || nameColumn < 0 || mimeColumn < 0) return@use
                        while (cursor.moveToNext() && count < MAX_DOCUMENTS) {
                            count++
                            val documentId = cursor.getString(idColumn) ?: continue
                            val name = cursor.getString(nameColumn)?.take(256) ?: "Media"
                            val mime = if (mimeColumn >= 0) cursor.getString(mimeColumn).orEmpty() else ""
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                pending.add(documentId to depth + 1)
                            } else if (isVideo(name, mime)) {
                                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
                                val id = digest(documentId)
                                val size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else -1L
                                files[id] = SharedMediaFile(id, name, safeMime(mime, name), size, uri)
                            }
                        }
                    }
                } catch (_: SecurityException) {
                    // A provider can revoke a tree grant at any time; never try to bypass it.
                } catch (_: Exception) {
                    // One unreadable subfolder must not prevent other selected-folder media from appearing.
                }
            }
            truncated = pending.isNotEmpty() || count >= MAX_DOCUMENTS
            lastScanMs = System.currentTimeMillis()
            hasScanned = true
            return files.values.sortedBy { it.name.lowercase() }
        }
    }

    fun find(id: String): SharedMediaFile? {
        if (!id.matches(Regex("^[a-f0-9]{24}$"))) return null
        snapshot()
        return files[id]
    }

    fun asJson(): JSONArray = JSONArray().apply {
        snapshot().forEach { file ->
            put(JSONObject()
                .put("id", file.id)
                .put("name", file.name)
                .put("mimeType", file.mimeType)
                .put("size", file.size))
        }
    }

    fun scanInfo(): JSONObject = JSONObject().put("items", asJson()).put("truncated", truncated)

    private fun digest(documentId: String): String = MessageDigest.getInstance("SHA-256")
        .digest((tree.toString() + "|" + documentId).toByteArray(Charsets.UTF_8))
        .take(12).joinToString("") { "%02x".format(it) }

    private fun isVideo(name: String, mime: String): Boolean {
        if (mime.startsWith("video/", ignoreCase = true)) return true
        val extension = name.substringAfterLast('.', "").lowercase()
        return extension in VIDEO_EXTENSIONS
    }

    private fun safeMime(mime: String, name: String): String {
        if (mime.matches(Regex("^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+$"))) return mime
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts" -> "video/mp2t"
            else -> "application/octet-stream"
        }
    }

    companion object {
        private const val MAX_DOCUMENTS = 5_000
        private const val MAX_DEPTH = 16
        private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m2ts", "mpg", "mpeg", "3gp")
    }
}
