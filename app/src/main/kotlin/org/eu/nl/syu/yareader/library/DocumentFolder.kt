/*
 * Ruina - An open-source ebook reader
 * Copyright (C) 2026 Ruina Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.eu.nl.syu.yareader.library

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.SoftReference
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.engine.EngineInput

/**
 * A folder that the user has chosen with Android's picker.
 *
 * @param root its path, if that is known: the app may not be allowed to write there, but files of other apps can have it
 */
class DocumentFolder(private val resolver: ContentResolver, private val tree: Uri, private val root: File? = null) : FolderAccess {

    private class NoAccessException(cause: Exception?) : IOException(cause)

    override fun list(path: String): List<FolderEntry>? = try {
        val folder = if (path.isEmpty()) rootId() else locate(path, isFolder = true)?.let(DocumentsContract::getDocumentId)
        folder?.let { id -> children(id).map { it.toEntry(path) } }
    } catch (e: NoAccessException) {
        log.error("cannot read the folder '$path'", e.cause)
        null
    }

    override fun localFile(path: String): File? = root?.let { if (path.isEmpty()) it else File(it, path) }

    override fun find(path: String): FileState = try {
        if (locate(path) != null) FileState.FOUND else FileState.NOT_THERE
    } catch (_: NoAccessException) {
        FileState.NO_ACCESS
    }

    override fun hasFolder(path: String) = try {
        locate(path, isFolder = true) != null
    } catch (_: NoAccessException) {
        false
    }

    override fun makeFolder(path: String): Boolean = try {
        folderFor(path)
        true
    } catch (e: IOException) {
        log.error("cannot create the folder '$path'", e)
        false
    }

    override fun open(path: String): BookHandle {
        val name = path.substringAfterLast('/')
        // Each question to another app takes time, so it isn't asked first whether the file is there
        (idOnStorage(path) ?: recentId(path))?.let { id ->
            try {
                val file = OpenDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, id), name)
                if (!file.isFolder) return file
                file.close()
            } catch (_: IOException) {
                // Why, is only known after a look into the folder
            }
        }
        return OpenDocument(resolver, locate(path) ?: throw FileNotFoundException(path), name)
    }

    override fun create(folder: String, name: String, source: InputStream, size: Long?): String = try {
        checkFileName(name)
        val parent = folderFor(folder)
        val part = make(parent, "$PART_PREFIX${System.nanoTime()}$PART_SUFFIX")
        var renamed: Uri? = null
        try {
            if (write(part, source, size)?.canBeRenamed == true) {
                // The app that has the folder doesn't replace files either, but only we look at capital letters
                renamed = attempt("rename a copy") { DocumentsContract.renameDocument(resolver, part, freeName(name, namesIn(parent))) }
                RecentFolders.forget()
            }
            // Without another name it is seen before it is complete, but there is no other way
            nameOf(renamed ?: copyOf(part, parent, name, size))
        } finally {
            if (renamed == null) remove(part)
        }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException("cannot create $name", e) // Also what the other app has done wrong
    }

    private fun copyOf(part: Uri, folderId: String, name: String, size: Long?): Uri {
        val file = make(folderId, freeName(name, namesIn(folderId)))
        try {
            (resolver.openInputStream(part) ?: throw IOException("cannot read the copy of $name")).use { write(file, it, size) }
            return file
        } catch (e: Exception) {
            remove(file)
            throw e
        }
    }

    override fun move(path: String, toFolder: String, name: String): String? {
        try {
            val source = locate(path) ?: return null
            fun read() = resolver.openInputStream(source) ?: throw IOException("cannot read '$path'")
            // If the size isn't known, everything is read twice: a copy that isn't complete must not take the place of the book
            val size = row(source)?.size ?: read().use { it.copyTo(Nowhere) }
            if (size == 0L) throw IOException("'$path' is empty")
            val copy = read().use { create(toFolder, name, it, size) }
            if (remove(source)) return copy
            when (find(path)) {
                FileState.NOT_THERE -> return copy
                FileState.FOUND -> delete(if (toFolder.isEmpty()) copy else "$toFolder/$copy")
                // Nobody knows whether the copy is the only one now
                FileState.NO_ACCESS -> Unit
            }
            log.error("cannot delete '$path' after it was copied")
        } catch (e: Exception) {
            log.error("cannot move '$path' to '$toFolder'", e)
        }
        return null
    }

    private object Nowhere : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    override fun delete(path: String): Boolean = try {
        locate(path)?.let(::remove) == true
    } catch (_: NoAccessException) {
        false
    }

    /** @return what Android says about the [file] now */
    private fun write(file: Uri, source: InputStream, size: Long?): Row? {
        // The descriptor and not a stream: only with that it is sure that everything has reached the storage
        val target = resolver.openFileDescriptor(file, "w") ?: throw IOException("cannot write to $file")
        val copied = ParcelFileDescriptor.AutoCloseOutputStream(target).use {
            copyChecked(source, it, size).also { _ ->
                try {
                    Os.fsync(target.fileDescriptor)
                } catch (e: ErrnoException) {
                    // Pipes and some apps don't know that
                    if (e.errno != OsConstants.EINVAL) throw IOException("cannot write to $file", e)
                }
            }
        }
        val row = row(file)
        val written = row?.size
        if (written != null && written != copied) throw IOException("$file has $written of $copied bytes")
        return row
    }

    private fun make(folderId: String, name: String, type: String = "application/octet-stream"): Uri = try {
        DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, folderId), type, name)
    } catch (e: Exception) {
        throw IOException("cannot create $name", e)
    } finally {
        RecentFolders.forget()
    } ?: throw IOException("cannot create $name")

    private fun remove(file: Uri): Boolean =
        (attempt("delete a file") { DocumentsContract.deleteDocument(resolver, file) } == true).also { RecentFolders.forget() }

    private fun folderFor(path: String): String = locateDirectly(path, isFolder = true)?.let(DocumentsContract::getDocumentId) ?: path.split('/').filter { it.isNotEmpty() }.fold(rootId()) { id, name ->
        val folders = children(id).filter { it.isFolder }
        (folders.firstOrNull { it.name == name } ?: folders.firstOrNull { it.name.equals(name, ignoreCase = true) })?.id
            ?: DocumentsContract.getDocumentId(make(id, name, Document.MIME_TYPE_DIR))
    }

    private fun namesIn(folderId: String) = children(folderId).map { it.name }

    /** Not every app keeps to the name that it was asked for. */
    private fun nameOf(file: Uri): String = row(file)?.name ?: throw IOException("$file can't be found")

    private fun row(file: Uri): Row? = attempt("ask for a file") {
        resolver.query(file, Row.COLUMNS, null, null, null)?.use { if (it.moveToFirst()) Row(it) else null }
    }

    private fun <T> attempt(what: String, action: () -> T): T? = try {
        action()
    } catch (e: Exception) {
        log.warn("cannot $what: $e")
        null
    }

    /** What Android says about one document. */
    private class Row(cursor: Cursor) {
        val id: String = cursor.getString(0).orEmpty()
        val name: String = cursor.getString(1).orEmpty()
        val isFolder = cursor.getString(2) == Document.MIME_TYPE_DIR
        /** Some apps say 0 or -1 if they don't know it. */
        val size: Long? = if (cursor.isNull(3)) null else cursor.getLong(3).takeIf { it > 0 }
        val modifiedAt: Long? = if (cursor.isNull(4)) null else cursor.getLong(4)
        val canBeRenamed = cursor.getInt(5) and Document.FLAG_SUPPORTS_RENAME != 0

        companion object {
            val COLUMNS = arrayOf(
                Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
            )
        }
    }

    private fun Row.toEntry(folder: String) = FolderEntry(
        path = if (folder.isEmpty()) name else "$folder/$name",
        name = name,
        isFolder = isFolder,
        size = size,
        modifiedAt = modifiedAt,
        platformId = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(),
    )

    private fun rootId(): String = try {
        DocumentsContract.getTreeDocumentId(tree)
    } catch (e: IllegalArgumentException) {
        throw NoAccessException(e)
    }

    /** @return null if it isn't there. */
    private fun locate(path: String, isFolder: Boolean = false): Uri? {
        val names = path.split('/').filter { it.isNotEmpty() }
        if (names.isEmpty() || ".." in names) return null
        locateDirectly(path, isFolder)?.let { return it }
        var id = rootId()
        names.forEachIndexed { index, name -> id = child(id, name, isFolder || index < names.lastIndex) ?: return null }
        return DocumentsContract.buildDocumentUriUsingTree(tree, id)
    }

    /** On device storage the id of a document is its path. @return null if it is somewhere else, or there can't be such a file. */
    private fun idOnStorage(path: String): String? {
        if (tree.authority != EXTERNAL_STORAGE) return null
        val names = path.split('/').filter { it.isNotEmpty() }
        if (names.isEmpty() || ".." in names) return null
        val root = rootId()
        return root + (if (root.endsWith(":")) "" else "/") + names.joinToString("/")
    }

    /** Elsewhere than on device storage, each folder on the way has to be listed. */
    private fun locateDirectly(path: String, isFolder: Boolean): Uri? {
        val id = idOnStorage(path) ?: return null
        return try {
            val document = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            resolver.query(document, arrayOf(Document.COLUMN_MIME_TYPE), null, null, null)?.use { row ->
                document.takeIf { row.moveToFirst() && (row.getString(0) == Document.MIME_TYPE_DIR) == isFolder }
            }
        } catch (_: Exception) {
            null // Why, is only known after a look into the folder
        }
    }

    /**
     * As [locate] for a file, but by what was in the folders a moment ago: an import opens one book after the other, and each
     * would have to wait until the other app has listed the whole folder again.
     */
    private fun recentId(path: String): String? {
        val names = path.split('/').filter { it.isNotEmpty() }
        if (names.isEmpty() || ".." in names) return null
        return try {
            var id = rootId()
            // One after the other: what several threads miss is only asked for once
            synchronized(RecentFolders) {
                names.forEachIndexed { index, name ->
                    val content = RecentFolders.find(tree, id) ?: children(id).let { RecentFolders.find(tree, id) } ?: return null
                    id = (if (index < names.lastIndex) content.folders else content.files)[name] ?: return null
                }
            }
            id
        } catch (_: NoAccessException) {
            null // Is found out again, and said, by the look into the folder
        }
    }

    private fun child(folderId: String, name: String, isFolder: Boolean): String? =
        children(folderId).firstOrNull { it.name == name && it.isFolder == isFolder }?.id

    private fun children(folderId: String): List<Row> = try {
        // One question for the whole folder: a DocumentFile asks for each property of each file
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId), Row.COLUMNS, null, null, null)?.use {
            ArrayList<Row>(it.count).apply { while (it.moveToNext()) add(Row(it)) }
        }?.also { rows -> RecentFolders.remember(tree, folderId, RecentFolder(rows)) }
    } catch (e: Exception) {
        throw NoAccessException(e)
    } ?: throw NoAccessException(null)

    /** The ids of what was in a folder. Of two with the same name it is the first one, as in [child]. */
    private class RecentFolder(rows: List<Row>) {
        val readAt = SystemClock.elapsedRealtime()
        val files = HashMap<String, String>()
        val folders = HashMap<String, String>()

        init {
            for (row in rows) (if (row.isFolder) folders else files).let { if (row.name !in it) it[row.name] = row.id }
        }
    }

    /** Only for a moment, as others change the folders too. Not in a [DocumentFolder], because there is a new one for each question. */
    private object RecentFolders {
        private const val MAX_AGE = 20_000L
        private const val MAX_FOLDERS = 500

        private var content = SoftReference<HashMap<Pair<Uri, String>, RecentFolder>>(null)

        @Synchronized
        fun find(tree: Uri, folderId: String): RecentFolder? =
            content.get()?.get(tree to folderId)?.takeIf { SystemClock.elapsedRealtime() - it.readAt < MAX_AGE }

        @Synchronized
        fun remember(tree: Uri, folderId: String, folder: RecentFolder) {
            // On device storage the ids are known without it
            if (tree.authority == EXTERNAL_STORAGE) return
            val folders = content.get() ?: HashMap<Pair<Uri, String>, RecentFolder>().also { content = SoftReference(it) }
            if (folders.size >= MAX_FOLDERS) folders.clear()
            folders[tree to folderId] = folder
        }

        @Synchronized
        fun forget() = content.clear()
    }

    private companion object {
        val log = SRLog.create("documentfolder")
        const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    }
}

/** A file that another app or Android itself gives out. */
class OpenDocument(private val resolver: ContentResolver, private val uri: Uri, override val name: String) : BookHandle {
    private val descriptor = try {
        resolver.openFileDescriptor(uri, "r")
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException("cannot open $uri", e) // Also what the other app has done wrong
    } ?: throw IOException("cannot open $uri")

    /** Not every app gives a real file: what can only be read from start to end has no size. */
    private val isRealFile = descriptor.statSize > 0

    /** Some apps also open those. */
    internal val isFolder: Boolean get() = try {
        OsConstants.S_ISDIR(Os.fstat(descriptor.fileDescriptor).st_mode)
    } catch (_: ErrnoException) {
        false
    }

    private val bytes by lazy { stream().use { it.readBytes() } }

    // What is open already needn't be opened again by the other app
    override fun stream(): InputStream = if (isRealFile) channel().stream() else try {
        resolver.openInputStream(uri)
    } catch (e: SecurityException) {
        throw IOException(e)
    } ?: throw IOException("cannot read $uri")

    private fun channel() = FileInputStream(descriptor.fileDescriptor).channel

    override fun parts() = if (isRealFile) channel().parts() else ByteSource(bytes)

    override fun forEngine() = if (isRealFile) EngineInput.Opened(descriptor.fd) else EngineInput.InMemory(bytes)

    override fun close() = descriptor.close()
}
