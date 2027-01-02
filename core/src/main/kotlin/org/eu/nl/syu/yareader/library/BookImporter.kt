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

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.eu.nl.syu.genrescollection.GenresCollection
import org.eu.nl.syu.yareader.core.BackgroundThread
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.db.KnownFile
import org.eu.nl.syu.yareader.db.LibraryAccess
import org.eu.nl.syu.yareader.db.awaitCurrentBook
import org.eu.nl.syu.yareader.db.awaitFindBooksByFingerprint
import org.eu.nl.syu.yareader.db.awaitFindBooksByPathName
import org.eu.nl.syu.yareader.db.awaitLimitedCover
import org.eu.nl.syu.yareader.db.awaitLoadFingerprints
import org.eu.nl.syu.yareader.db.awaitSaveNewBooks
import org.eu.nl.syu.yareader.db.awaitSetCurrentBook
import org.eu.nl.syu.yareader.engine.EngineDocument
import org.eu.nl.syu.yareader.engine.EngineInput
import org.eu.nl.syu.yareader.engine.ReaderEngineProvider
import org.eu.nl.syu.yareader.engine.ReaderEngines
import org.eu.nl.syu.yareader.image.CoverSize
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.models.BookEncryption
import org.eu.nl.syu.yareader.models.BookInfo
import org.eu.nl.syu.yareader.models.DocumentFormat
import org.eu.nl.syu.yareader.models.isEncrypted

/** @property encryption null if it isn't known */
data class ImportResult(val status: ItemStatus, val encryption: BookEncryption? = null)

/**
 * Makes one file after the other a book of the library. Nothing that goes wrong with one of them matters to the others.
 * Only [prepare] can be used for many at once. Most books don't need the engine after it, see [ReaderEngineProvider.readDetails].
 *
 * What it has read is only saved by [takeGroup] and [Group.save], many books at once. That is much faster than one by one, and
 * the next books can be read meanwhile.
 *
 * It waits for the engine, the database and the extensions, so it must not run on one of the queues.
 */
class BookImporter(
    private val storage: BookStorage,
    private val library: LibraryAccess,
    private val decryption: BookDecryption,
    private val isPdfSupported: Boolean,
) {
    enum class Way {
        /** The app gets a copy of its own. */
        COPY,

        /** The file stays where it is. */
        LINK,
    }

    /**
     * A book that isn't in the library yet.
     *
     * @property copy what will be the file of the book, null if that stays where it is
     * @property before books of the same contents that have lost their file
     */
    internal class ReadBook(
        val item: ImportItem,
        val info: BookInfo,
        val cover: Deferred<ByteArray>?,
        val copy: PreparedCopy?,
        val isDecrypted: Boolean,
        val isKnown: Boolean,
        val before: List<BookInfo>,
    )

    internal class LoadedBook(val info: BookInfo, val cover: ByteArray?)

    private val waiting = ArrayList<ReadBook>()

    /** The contents of all books that were read and aren't in the library yet. */
    private val unsaved = HashSet<String>()

    /** Big covers are made smaller while the engine reads the next books. */
    private val covers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The contents that the library has, and the files of them. Asking for them book by book takes longer than reading a book:
     * each question waits until the window has got its books.
     */
    private var knownFingerprints: HashMap<String, List<KnownFile>>? = null

    private var document: EngineDocument? = null

    /** How many books have been read, but belong to no group yet. */
    val waitingCount: Int get() = waiting.size

    /** The size of their covers, which are in memory until they are saved. */
    var waitingBytes = 0L
        private set

    /**
     * The file of a book is ready for [read]: opened, copied if the app gets one of its own, and it is known what is in it.
     *
     * @property result if it is no book, or can't be read
     * @property fingerprint of the file, if that is known already
     * @property loaded null if the engine has to open the book
     */
    class PreparedBook internal constructor(
        internal val item: ImportItem,
        internal val result: ImportResult? = null,
        internal val file: BookHandle? = null,
        internal var copy: PreparedCopy? = null,
        internal val fingerprint: String? = null,
        internal val encryption: BookEncryption? = null,
        internal val loaded: LoadedBook? = null,
    )

    /** For a file that is not to be looked at. */
    fun refused(item: ImportItem, status: ItemStatus) = PreparedBook(item, ImportResult(status))

    /** Judges by the name alone. Of an archive nobody knows what is in it. */
    fun looksLikeBook(name: String): Boolean = SyncFolderRules.whyNotBook(name) == null && !name.endsWith(".zip", ignoreCase = true) &&
        (isPdfSupported || DocumentFormat.byExtension(name) != DocumentFormat.PDF)

    /**
     * Does what needs no other book, no engine and no library, so many files can be prepared at once, on any threads.
     * What it returns has to be given to [read] or [discard].
     *
     * @param isBrief [BookCompletion] does the rest. Only for a file that stays where it is, and whose contents the library can't have
     * @param isStopped nobody wants the book any more. It may be a big one
     */
    fun prepare(item: ImportItem, way: Way, isBrief: Boolean = false, isStopped: () -> Boolean = { false }): PreparedBook {
        SyncFolderRules.whyNotBook(item.name)?.let { return refused(item, it) }
        if (DocumentFormat.byExtension(item.name) == DocumentFormat.PDF && !isPdfSupported) return refused(item, ItemStatus.PdfNotSupported)
        var book: PreparedBook? = null
        val failure = attempt(item) {
            when (val opened = storage.open(item.address)) {
                is OpenResult.Opened -> null.also { book = if (way == Way.COPY) prepareCopy(item, opened.book, isStopped) else prepareLink(item, opened.book, isBrief) }
                is OpenResult.Failed -> throw opened.cause
                else -> ImportResult(ItemStatus.ReadFailed)
            }
        }
        return book ?: PreparedBook(item, failure)
    }

    /** Another app has to give its file only once, and what is examined is what will be kept. */
    private fun prepareCopy(item: ImportItem, file: BookHandle, isStopped: () -> Boolean): PreparedBook = file.use {
        val size = file.parts().size.takeIf { it > 0 }
        val copy = file.stream().use { storage.prepareCopy(StoppableStream(it, isStopped), size) }
        var kept: BookHandle? = null
        var isGood = false
        try {
            kept = PlainFile(copy.file, file.name)
            prepared(item, kept, copy, copy.fingerprint).also { isGood = true }
        } finally {
            if (!isGood) {
                kept?.close()
                storage.discard(copy)
            }
        }
    }

    private fun prepareLink(item: ImportItem, file: BookHandle, isBrief: Boolean): PreparedBook {
        var isGood = false
        try {
            // Of an archive the engine wants the one of the book in it
            val isArchive = item.address.entryInArchive != null || item.name.endsWith(".zip", ignoreCase = true)
            val hasFingerprint = !isArchive && file.forEngine() !is EngineInput.InMemory
            // Without a title it would be taken for a file that nobody has read yet
            val brief = if (hasFingerprint && isBrief) readDetails(item, file, null, isBrief = true)?.takeIf { !it.info.title.isNullOrBlank() } else null
            val loaded = brief ?: if (hasFingerprint) readDetails(item, file, null) else null
            return if (loaded != null) PreparedBook(item, null, file, null, loaded.info.fileInfo.fingerprint, BookEncryption.None, loaded).also { isGood = true }
            else prepared(item, file, null, if (hasFingerprint) file.stream().use(::fingerprintOf) else null).also { isGood = true }
        } finally {
            if (!isGood) file.close()
        }
    }

    private fun prepared(item: ImportItem, file: BookHandle, copy: PreparedCopy?, fingerprint: String?): PreparedBook {
        // It doesn't know encrypted ones
        val loaded = if (fingerprint == null || item.address.entryInArchive != null) null else readDetails(item, file, fingerprint)
        val encryption = if (loaded != null) BookEncryption.None else EncryptionDetector.detect(file.parts(), item.address.entryInArchive)
        return PreparedBook(item, null, file, copy, fingerprint, encryption, loaded)
    }

    private fun readDetails(item: ImportItem, file: BookHandle, fingerprint: String?, isBrief: Boolean = false): LoadedBook? {
        val info = BookInfo(item.address.toText())
        val details = ReaderEngines.active.readDetails(file.forEngine().withFingerprint(fingerprint), file.name, info, isBrief) ?: return null
        info.fileInfo.setLoaded(item.address, file.name, details.file)
        return LoadedBook(info, details.cover)
    }

    private class StoppableStream(source: InputStream, private val isStopped: () -> Boolean) : FilterInputStream(source) {
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (isStopped()) throw IOException("the import was stopped") else super.read(b, off, len)
    }

    /** For a book of [prepare] that isn't wanted any more. */
    fun discard(book: PreparedBook) {
        book.file?.close()
        book.copy?.let(storage::discard)
        book.copy = null
    }

    /** [prepare] and [read] in one. */
    suspend fun read(item: ImportItem, way: Way): ImportResult? = read(prepare(item, way))

    /**
     * @param prepared used up in any case
     * @param isKnown the library has a book of this address, which is only read again
     * @param isInPlace whether a book of the library still has its file. If not, this file takes its place
     * @return null if the book is good and waits for [takeGroup]
     */
    suspend fun read(prepared: PreparedBook, isKnown: Boolean = false, isInPlace: (BookInfo) -> Boolean = storage::hasFileOf): ImportResult? = try {
        prepared.result ?: attempt(prepared.item) { readPrepared(prepared, prepared.file!!, isKnown, isInPlace) }
    } finally {
        discard(prepared)
    }

    private inline fun attempt(item: ImportItem, action: () -> ImportResult?): ImportResult? = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        log.error("cannot read '${item.address}'", e)
        ImportResult(ItemStatus.ReadFailed)
    } catch (e: Exception) {
        log.error("cannot import '${item.address}'", e)
        ImportResult(ItemStatus.Failed)
    } catch (_: OutOfMemoryError) {
        log.error("'${item.address}' is too big for the memory of this device")
        ImportResult(ItemStatus.ReadFailed)
    }

    private suspend fun readPrepared(book: PreparedBook, file: BookHandle, isKnown: Boolean, isInPlace: (BookInfo) -> Boolean): ImportResult? {
        val item = book.item
        val twins = Twins()
        if (book.copy != null && isDuplicate(twins.of(book.fingerprint), book.fingerprint, isInPlace)) return ImportResult(ItemStatus.SkippedCopy)
        var encryption = book.encryption
        var isDecrypted = false
        if (encryption != null && encryption.isEncrypted) {
            // An extension would get the whole archive, and the book would take its place
            val decrypted = if (item.address.entryInArchive == null && decryption.happensOnImport(encryption)) {
                // The library has it with an encrypted file. A decrypted copy must not become a second book
                if (isKnown) return decryptKnown(item, encryption)
                decryption.decryptForImport(encryption, file) { plain -> plain.inputStream().use { storage.prepareCopy(it, plain.length()) } }
            } else null
            if (decrypted != null) {
                book.copy?.let(storage::discard)
                book.copy = decrypted
                encryption = BookEncryption.None
                isDecrypted = true
                if (isDuplicate(twins.of(decrypted.fingerprint), decrypted.fingerprint, isInPlace)) return ImportResult(ItemStatus.SkippedCopy)
            } else if (decryption.skipsEncrypted()) {
                // Nothing could take the encryption off, and the user doesn't want it
                return ImportResult(ItemStatus.Encrypted, encryption)
            }
        }
        val input = book.copy?.let { EngineInput.OnDisk(it.file, it.fingerprint) } ?: file.forEngine().withFingerprint(book.fingerprint)
        val loaded = book.loaded ?: BackgroundThread.await { load(input, file.name, item.address) }
            ?: return ImportResult(if (encryption.isEncrypted) ItemStatus.Encrypted else ItemStatus.Failed, encryption)
        loaded.info.encryption = encryption
        // Only now is the fingerprint of a book in an archive known
        val fingerprint = loaded.info.fileInfo.fingerprint
        // If the file was moved, the database recognizes it and keeps the reading data
        val before = if (isKnown) emptyList() else twins.of(fingerprint)
        if (!isKnown && isDuplicate(before, fingerprint, isInPlace)) return ImportResult(ItemStatus.SkippedCopy, encryption)
        waiting.add(ReadBook(item, loaded.info, loaded.cover?.let { startLimiting(it) }, book.copy, isDecrypted, isKnown, before))
        if (!fingerprint.isNullOrEmpty()) unsaved.add(fingerprint)
        waitingBytes += loaded.cover?.size ?: 0
        book.copy = null
        return null
    }

    /** Not too many at once: until then they are in memory as big as they are in the book. */
    private suspend fun startLimiting(cover: ByteArray): Deferred<ByteArray> {
        if (cover.size <= CoverSize.MAX_UNCHANGED_SIZE) return CompletableDeferred(cover)
        val running = waiting.mapNotNull { it.cover }.filter { !it.isCompleted }
        if (running.size >= COVERS_AT_ONCE) running.first().await()
        return covers.async { library.awaitLimitedCover(cover) }
    }

    private fun EngineInput.withFingerprint(fingerprint: String?) = when (this) {
        is EngineInput.OnDisk -> EngineInput.OnDisk(file, fingerprint)
        is EngineInput.Opened -> EngineInput.Opened(descriptor, fingerprint)
        is EngineInput.InMemory -> this
    }

    /** As much of it as is needed to find its file. */
    private fun bookOf(file: KnownFile) = BookInfo(file.path).apply {
        id = file.bookId
        isFileMissing = file.isMissing
    }

    /** The books of the library with the same contents. The file and the book in it are mostly the same, so it is only asked once. */
    private inner class Twins {
        private var fingerprint: String? = null
        private var books = emptyList<BookInfo>()

        suspend fun of(fingerprint: String?): List<BookInfo> {
            if (fingerprint.isNullOrEmpty()) return emptyList()
            if (fingerprint != this.fingerprint) {
                val known = knownFingerprints ?: library.awaitLoadFingerprints()?.let { HashMap(it) }?.also { knownFingerprints = it }
                books = if (known == null) library.awaitFindBooksByFingerprint(fingerprint) else known[fingerprint].orEmpty().map(::bookOf)
            }
            this.fingerprint = fingerprint
            return books
        }
    }

    /** Whether the library, or what will be saved, has a book of the same contents and its file. */
    private fun isDuplicate(twins: List<BookInfo>, fingerprint: String?, isInPlace: (BookInfo) -> Boolean): Boolean =
        !fingerprint.isNullOrEmpty() && (fingerprint in unsaved || twins.any(isInPlace))

    private suspend fun decryptKnown(item: ImportItem, encryption: BookEncryption): ImportResult {
        val book = library.awaitFindBooksByPathName(item.address.toText()).firstOrNull() ?: return ImportResult(ItemStatus.Failed, encryption)
        book.encryption = encryption
        val isDone = decryption.decryptLibraryBook(storage, library, book) is BookDecryptOutcome.Success
        return if (isDone) ImportResult(ItemStatus.Updated, BookEncryption.None) else ImportResult(ItemStatus.SkippedCopy, encryption)
    }

    /** On the engine's queue. */
    private fun load(input: EngineInput, name: String, address: BookAddress): LoadedBook? {
        val document = document ?: ReaderEngines.active.createDocument().apply { createDocView() }.also { document = it }
        if (!document.loadDocument(input, name, address.entryToOpen, true)) return null
        val info = BookInfo(address.toText())
        document.updateBookInfo(info, address.file, name, GenresCollection.getInstance())
        if (!SyncFolderRules.isExpectedFormat(info.fileInfo.fileName ?: name, info.format)) {
            log.error("'$address' was opened as ${info.format}, it must be damaged")
            return null
        }
        return LoadedBook(info, document.getBookCoverData())
    }

    /** Books that are saved together. */
    inner class Group internal constructor(private val books: List<ReadBook>) {
        val size: Int get() = books.size
        private lateinit var named: List<Pair<ReadBook, BookInfo>>
        private lateinit var isSaved: List<Boolean>

        /**
         * On any thread, while the next books are read, but only one group after the other. It is not interrupted: a book would
         * lose its file, or the file its book. [finish] has to follow.
         */
        suspend fun save() = withContext(NonCancellable) {
            named = books.mapNotNull { book ->
                (if (book.copy == null) book.info else storage.addOwnCopy(book.info, book.copy))?.let { book to it }
            }
            isSaved = library.awaitSaveNewBooks(named.map { (book, info) -> info to book.cover?.await() })
        }

        /** Where the books are read. */
        suspend fun finish(): List<Pair<ImportItem, ImportResult>> = withContext(NonCancellable) {
            val saved = HashMap<ReadBook, BookInfo>()
            for ((index, entry) in named.withIndex()) {
                val (book, info) = entry
                if (isSaved[index]) saved[book] = info else if (book.copy != null) info.fileInfo.address?.let(storage::undoAdd)
            }
            followLastBook(saved)
            books.map { book ->
                val info = saved[book]
                if (info != null && book.isDecrypted) decryption.recordSource(book.item.address.toText(), info.fileInfo.pathNameWA.orEmpty())
                book.info.fileInfo.fingerprint?.let {
                    if (info != null) knownFingerprints?.set(it, listOf(fileOf(info)))
                    unsaved.remove(it)
                }
                val status = if (info == null) ItemStatus.SaveFailed else if (book.isKnown || book.before.isNotEmpty()) ItemStatus.Updated else ItemStatus.Ok
                book.item to ImportResult(status, book.info.encryption)
            }
        }
    }

    /** The books that wait now. They are only in the library when it has been saved. */
    fun takeGroup(): Group = Group(waiting.toList()).also {
        waiting.clear()
        waitingBytes = 0
    }

    private fun fileOf(info: BookInfo) =
        KnownFile(info.id ?: 0, info.fileInfo.pathNameWA.orEmpty(), info.fileInfo.size, isOnlyListed = false, isMissing = false, hasFingerprint = true)

    /** The book that is read now is remembered by its path. */
    private suspend fun followLastBook(saved: Map<ReadBook, BookInfo>) {
        val moved = saved.filterKeys { it.before.isNotEmpty() }.ifEmpty { return }
        val lastPath = library.awaitCurrentBook().ifEmpty { return }
        val book = moved.entries.find { (book, _) -> book.before.any { it.fileInfo.pathNameWA == lastPath } } ?: return
        book.value.fileInfo.pathNameWA?.let { library.awaitSetCurrentBook(it) }
    }

    /** What still waits is forgotten. */
    suspend fun close() = withContext(NonCancellable) {
        for (book in waiting) book.copy?.let(storage::discard)
        waiting.clear()
        unsaved.clear()
        covers.cancel()
        document?.let { BackgroundThread.await { it.recycle() } }
        document = null
    }

    private companion object {
        val log = SRLog.create("bookimport")
        const val COVERS_AT_ONCE = 6
    }
}
