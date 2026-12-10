package com.corejbh.zerowallet.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/** One document in the folder the user chose for automatic backups. */
internal class BackupFolderEntry(
    val documentId: String,
    val name: String,
    val lastModifiedMillis: Long
)

/**
 * The SAF folder automatic backups are written to.
 *
 * A tree URI the user picked once is all this needs: the activity takes a persistable
 * permission for it, so the folder survives a restart, and every read and write goes through
 * the content resolver against documents the user's own storage provider owns. Nothing here
 * asks for a storage permission, and nothing is written anywhere the user did not point at.
 *
 * The wallet keeps [KEEP_FILES] backups and no more: an automatic save that ran every hour
 * for a month would otherwise fill the folder with copies of the same channels, and the file
 * worth keeping is the newest one.
 */
internal class AutoBackupFolder(private val appContext: Context) {

    private val resolver get() = appContext.contentResolver

    /** `ZeroWallet` for `primary:ZeroWallet`, or the provider's own name for anything else. */
    fun label(tree: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull().orEmpty()
        val tail = id.substringAfterLast(':').substringAfterLast('/')
        return tail.ifBlank { "Selected folder" }
    }

    /** Every document directly inside [tree]. */
    fun list(tree: Uri): List<BackupFolderEntry> {
        val parentId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            ?: return emptyList()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val out = ArrayList<BackupFolderEntry>()
        runCatching {
            resolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    out += BackupFolderEntry(id, name, cursor.getLong(2))
                }
            }
        }
        return out
    }

    /** Creates a document called [name] in [tree]; null when the provider refuses. */
    fun create(tree: Uri, name: String): Uri? = runCatching {
        val parentId = DocumentsContract.getTreeDocumentId(tree)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
        DocumentsContract.createDocument(resolver, parent, ChannelBackup.MIME_TYPE, name)
    }.getOrNull()

    /** Copies [source] into a new document called [name]; null when it could not be written. */
    fun write(tree: Uri, name: String, source: File): Uri? {
        val document = create(tree, name) ?: return null
        val copied = runCatching {
            val out = resolver.openOutputStream(document) ?: error("the document could not be opened")
            out.use { sink -> source.inputStream().use { input -> input.copyTo(sink, PIECE) } }
        }
        if (copied.isFailure) {
            deleteDocument(tree, document)
            return null
        }
        return document
    }

    /** Opens a document of [tree] for reading, by its document id. */
    fun openInput(tree: Uri, documentId: String): InputStream? = runCatching {
        resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, documentId))
    }.getOrNull()

    /** SHA-256 of the document's bytes as the provider serves them now, or null. */
    fun sha256(tree: Uri, documentId: String): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val read = runCatching {
            val input = openInput(tree, documentId) ?: error("the document could not be opened")
            input.use { source ->
                val buffer = ByteArray(PIECE)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
                buffer.fill(0)
            }
        }
        if (read.isFailure) return null
        return hex(digest.digest())
    }

    /** Copies a document of [tree] into [target]; true when the whole file arrived. */
    fun readInto(tree: Uri, documentId: String, target: File): Boolean = runCatching {
        val input = openInput(tree, documentId) ?: error("the document could not be opened")
        input.use { source ->
            target.outputStream().use { sink ->
                val buffer = ByteArray(PIECE)
                var total = 0L
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > ChannelBackup.MAX_BACKUP_BYTES) {
                        error("the document is larger than a channel backup")
                    }
                    sink.write(buffer, 0, count)
                }
                buffer.fill(0)
                sink.flush()
            }
        }
        target.isFile
    }.getOrDefault(false)

    /** Deletes one document of [tree]. */
    fun deleteDocument(tree: Uri, document: Uri): Boolean = runCatching {
        DocumentsContract.deleteDocument(resolver, document)
    }.getOrDefault(false)

    /**
     * Deletes the oldest automatic backups in [tree] so at most [keep] remain.
     *
     * Only files this app wrote automatically are considered: a folder the user also saves
     * backups into by hand keeps every file they put there, because deleting a backup the
     * wallet did not make is not rotation, it is data loss. Ordering is by the modified time
     * the provider reports, then by name, since a name carries the time this app wrote it.
     */
    fun rotate(tree: Uri, keep: Int = KEEP_FILES) {
        val automatic = list(tree)
            .filter { it.name.endsWith(ChannelBackup.FILE_SUFFIX) && isAutomatic(it.name) }
            .sortedWith(
                compareByDescending<BackupFolderEntry> { it.lastModifiedMillis }
                    .thenByDescending { it.name }
            )
        automatic.drop(keep).forEach { entry ->
            deleteDocument(tree, DocumentsContract.buildDocumentUriUsingTree(tree, entry.documentId))
        }
    }

    /** True for a file name this app's automatic save or test save produced. */
    fun isAutomatic(name: String): Boolean =
        name.startsWith(AUTO_PREFIX) || name.startsWith(TEST_PREFIX)

    /** The file name an automatic save uses: `zerowallet-auto-<chain>-20261211-081500.zwbackup`. */
    fun autoFileName(networkId: String, epochMillis: Long): String {
        val stamp = java.time.Instant.ofEpochMilli(epochMillis)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US))
        return "$AUTO_PREFIX$networkId-$stamp${ChannelBackup.FILE_SUFFIX}"
    }

    /** The file name a test save uses. */
    fun testFileName(networkId: String, epochMillis: Long): String =
        autoFileName(networkId, epochMillis).replace(AUTO_PREFIX, TEST_PREFIX)

    companion object {
        /** Backups kept in the folder; the newest this many survive a rotation. */
        const val KEEP_FILES = 3

        /** What an automatic save's file name starts with. */
        private const val AUTO_PREFIX = "zerowallet-auto-"

        /** What a test save's file name starts with; rotated like an automatic one. */
        private const val TEST_PREFIX = "zerowallet-test-"

        private const val PIECE = 64 * 1024

        fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            bytes.forEach { append(String.format(Locale.US, "%02x", it.toInt() and 0xFF)) }
        }
    }
}
