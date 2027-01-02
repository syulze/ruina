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

import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.eu.nl.syu.yareader.core.BackgroundThread
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.db.KnownFile
import org.eu.nl.syu.yareader.db.LibraryAccess
import org.eu.nl.syu.yareader.db.awaitForgetListedFiles
import org.eu.nl.syu.yareader.db.awaitListFiles
import org.eu.nl.syu.yareader.db.awaitLoadBookPaths
import org.eu.nl.syu.yareader.db.awaitLoadKnownFiles
import org.eu.nl.syu.yareader.db.awaitLoadRefusedFiles
import org.eu.nl.syu.yareader.db.awaitRecordMissingBooks
import org.eu.nl.syu.yareader.db.awaitUseLibraryFolder
import org.eu.nl.syu.yareader.engine.ReaderEngines
import org.eu.nl.syu.yareader.extensions.BookExtensions
import org.eu.nl.syu.yareader.extensions.ExtensionFulfillResult
import org.eu.nl.syu.yareader.library.BookImporter.PreparedBook
import org.eu.nl.syu.yareader.library.BookImporter.Way
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.models.BookInfo
import org.eu.nl.syu.yareader.models.DocumentFormat
import org.eu.nl.syu.yareader.models.FileInfo
import org.eu.nl.syu.yareader.models.isEncrypted

/**
 * One import of many files. What was imported before it is stopped stays in the library.
 *
 * As [BookImporter], it must not run on one of the queues.
 *
 * @param temporary a folder for files that are only needed for a moment
 */
class ImportJob(
    private val storage: BookStorage,
    private val library: LibraryAccess,
    private val extensions: BookExtensions,
    private val decryption: BookDecryption,
    private val sources: DecryptedSources,
    private val temporary: File,
    private val isPdfSupported: Boolean,
    private val listener: ImportListener,
) {
    /**
     * What a search of the library folder has found.
     *
     * @property isComplete false if some folder could not be read, or none is chosen
     * @property missingChanged how many books have lost their file, or got it back
     * @property signature see [LibraryScan.signature]; empty if it must be searched again anyway
     */
    class LibraryResult(val isComplete: Boolean, val isCanceled: Boolean, val missingChanged: Int = 0, val signature: String = "")

    private val importer = BookImporter(storage, library, decryption, isPdfSupported)
    private var waitingSince = TimeSource.Monotonic.markNow()

    /** When the last news about the library were told. */
    private var toldAt = TimeSource.Monotonic.markNow()

    /** Files of the library folder that it has no book of, and those of them that turned out to be none. See [listNewFiles]. */
    private val newFiles = HashSet<BookAddress>()
    private val refused = HashMap<String, Long>()

    /** Big files that the library can't have yet. [BookCompletion] reads the rest of them. */
    private val briefFiles = HashSet<BookAddress>()

    /** What is still prepared is not wanted any more. */
    @Volatile
    private var isAbandoned = false

    /** The app gets copies of its own. A download ticket is redeemed, and the book it stands for is imported in its place. */
    suspend fun copyBooks(items: List<ImportItem>) {
        listener.onFound(items.size)
        extensions.awaitLoaded()
        val kinds = extensions.fulfillableKinds()
        fun kindOf(item: ImportItem) = item.name.substringAfterLast('.', "").lowercase()
        forEach(items, { if (kindOf(it) in kinds) null else importer.prepare(it, Way.COPY) { isAbandoned } }) { item, book ->
            if (book == null) copyBookOfTicket(item, kindOf(item)) else importer.read(book)
        }
    }

    /** The books stay in this [folder], which is not the library folder. Each book of an archive is one of its own. */
    suspend fun linkBooks(folder: File) {
        val files = PlainFolder(folder).let { access ->
            val found = access.allFiles(listener::isStopRequested)
            if (!found.isComplete) listener.onError(ImportError.NoPermissions)
            found.files.mapNotNull { access.localFile(it.path)?.absoluteFile }
        }
        val items = files.flatMap { file -> booksOfArchive(file).ifEmpty { listOf(ImportItem(storage.addressOf(file), file.path, file.name)) } }
        listener.onFound(items.size)
        val known = library.awaitLoadBookPaths().mapTo(HashSet(), BookAddress::parse)
        fun prepare(item: ImportItem) = if (item.address in known) importer.refused(item, ItemStatus.SkippedCopy) else importer.prepare(item, Way.LINK)
        forEach(items, ::prepare) { _, book -> importer.read(book!!) }
    }

    private suspend fun booksOfArchive(file: File): List<ImportItem> {
        if (!file.name.endsWith(".zip", ignoreCase = true)) return emptyList()
        return BackgroundThread.await { ReaderEngines.active.getArchiveItems(file.path) }.map {
            val address = BookAddress(BookAddress.Place.OnDevice(file.path), it.name)
            ImportItem(address, address.toText(), it.name.substringAfterLast('/'))
        }
    }

    /**
     * Adds new books of the library folder, and finds out which have lost their file. New files are in the library at once,
     * by their name, and get everything else when they are read.
     *
     * @param folderId tells it from other folders. The books of the folder that was searched last are out of sight if that
     * was another one
     * @param isForced reads the books again that are already in the library
     * @param isBeingWritten whether another program hasn't finished this file. It is a book when it is searched the next time
     */
    suspend fun searchLibraryFolder(folderId: String, isForced: Boolean = false, isBeingWritten: (FolderEntry) -> Boolean = { false }): LibraryResult {
        if (library.awaitUseLibraryFolder(folderId)) tellChanged()
        val scan = storage.scan(listener::isStopRequested)
        if (scan == null || !scan.isComplete) listener.onError(ImportError.NoPermissions)
        if (scan == null) return LibraryResult(isComplete = false, isCanceled = false)
        val files = scan.books.associateBy { BookAddress.inLibrary(it.path) }
        log.info("${files.size} books found in the library folder, complete=${scan.isComplete}, stopped=${scan.isStopped}")
        listener.onFound(files.size)

        // For a book inside an archive, the library stores the path of the archive and of the book in it
        val knownFiles = library.awaitLoadKnownFiles() ?: throw IOException("the library can't be read")
        val libraryPaths = knownFiles.mapTo(HashSet(knownFiles.size)) { it.path }
        // What the last search has only listed is still to be read
        val known = knownFiles.filter { !it.isOnlyListed }.mapTo(HashSet()) { BookAddress.parse(it.path).file }
        // Encrypted files whose decrypted book is in the library already. Reading one again would only decrypt it again, or
        // add the encrypted book beside the decrypted one. Not even when asked to read everything again.
        val decrypted = sources.stillInLibrary(libraryPaths)
        // Looking for each file would be slow. But what is in a folder that can't be read is not gone
        val isInPlace = { book: BookInfo ->
            val address = book.fileInfo.address
            address != null && (address.file in files || !(address.isInLibrary && scan.isComplete) && storage.hasFileOf(book))
        }
        var isUnfinished = false
        val items = files.map { (address, file) -> ImportItem(address, address.toText(), file.name, file.size) }
        fun isToBeSkipped(item: ImportItem) = item.address.toNormalText() in decrypted || item.address in known && !isForced
        if (!listener.isStopRequested()) {
            val new = items.filter { it.address !in known && !isToBeSkipped(it) && !isBeingWritten(files.getValue(it.address)) }
            new.mapTo(newFiles) { it.address }
            listNewFiles(new, files, knownFiles)
            completeTwins(new, knownFiles)
        }
        fun prepare(item: ImportItem): PreparedBook {
            return when {
                isToBeSkipped(item) -> importer.refused(item, ItemStatus.SkippedCopy)
                isBeingWritten(files.getValue(item.address)) -> importer.refused(item, ItemStatus.Unprocessed)
                else -> importer.prepare(item, Way.LINK, item.address in briefFiles)
            }
        }
        val isStopped = !forEach(items, ::prepare) { item, book ->
            importer.read(book!!, isKnown = item.address in known, isInPlace).also { if (it?.status == ItemStatus.Unprocessed) isUnfinished = true }
        }
        library.awaitForgetListedFiles(refused.takeUnless { isStopped || scan.isStopped })
        if (scan.isStopped && !isStopped) listener.onError(ImportError.Canceled)
        if (isStopped || scan.isStopped) return LibraryResult(scan.isComplete, isCanceled = true)
        val missingChanged = if (scan.isConclusive) updateMissingBooks(files.keys) else 0
        if (missingChanged > 0) log.info("$missingChanged books have lost their file or have it again")
        return LibraryResult(scan.isComplete, false, missingChanged, if (isUnfinished) "" else scan.signature(folderId))
    }

    /**
     * Shows [new] files as books that aren't read yet. That takes a moment even for thousands of them.
     *
     * Not those of which that would be wrong in the end: files that were no books the last time, and those that may be
     * second copies, or books of the library that were moved.
     */
    private suspend fun listNewFiles(new: List<ImportItem>, files: Map<BookAddress, FolderEntry>, known: List<KnownFile>) {
        if (new.isEmpty()) return
        val newSizes = new.groupingBy { it.size }.eachCount()
        val refusedBefore = library.awaitLoadRefusedFiles()
        val listedBefore = known.filter { it.isOnlyListed }.mapTo(HashSet()) { it.path }
        val sizes = known.filter { !it.isOnlyListed }.mapTo(HashSet()) { it.size }
        new.filter { item ->
            val size = item.size ?: 0L
            size >= BookCompletion.MIN_SIZE && size !in sizes && newSizes[size] == 1 && refusedBefore[item.address.toText()] != size
        }.mapTo(briefFiles) { it.address }
        val listed = new.filter { item ->
            val size = item.size ?: 0L
            size > 0 && sizes.add(size) && refusedBefore[item.address.toText()] != size && item.address.toText() !in listedBefore && importer.looksLikeBook(item.name)
        }
        if (listed.isEmpty()) return
        val count = library.awaitListFiles(listed.map { item ->
            FileInfo(item.address.toText()).apply {
                fileName = item.name
                size = item.size ?: 0L
                modificationTime = files[item.address]?.modifiedAt ?: 0L
            }
        })
        log.info("$count new files are listed")
        if (count > 0) tellChanged()
    }

    /** Whether a new file is a copy of a known one, or that one in another place, shows only its fingerprint. */
    private suspend fun completeTwins(new: List<ImportItem>, known: List<KnownFile>) {
        val completion = BookCompletion(storage, library)
        val sizes = new.mapTo(HashSet()) { it.size }
        val twins = known.filter { it.size in sizes && completion.isIncomplete(it) }
        if (twins.isNotEmpty()) completion.complete(twins, threads)
    }

    private fun tellChanged() {
        toldAt = TimeSource.Monotonic.markNow()
        listener.onLibraryChanged()
    }

    private suspend fun updateMissingBooks(found: Set<BookAddress>): Int =
        library.awaitRecordMissingBooks(findMissingChanges(storage, library.awaitLoadKnownFiles().orEmpty(), found))

    /**
     * Many files can be read at once, but the engine, if a book needs it, and the library do one thing after the other. So the next
     * books are prepared, and the last ones are saved, while the others go on.
     *
     * @param prepare runs on many threads at once. Null leaves everything to [read]
     * @param read gets the books in their order
     * @return false if it was stopped
     */
    private suspend fun forEach(
        items: List<ImportItem>,
        prepare: (ImportItem) -> PreparedBook?,
        read: suspend (ImportItem, PreparedBook?) -> ImportResult?,
    ): Boolean {
        val next = items.iterator()
        val ahead = ArrayDeque<Deferred<PreparedBook?>>()
        // Not children of this one: if that is cancelled, the result of a child is lost, and with it a file
        val beside = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val preparing = Dispatchers.IO.limitedParallelism(threads)
        val saving = Saving(beside)
        try {
            for (item in items) {
                currentCoroutineContext().ensureActive()
                if (listener.isStopRequested()) {
                    saving.saveAll()
                    listener.onError(ImportError.Canceled)
                    return false
                }
                while (ahead.size < threads * AHEAD && next.hasNext()) next.next().let { ahead.add(beside.async(preparing) { prepare(it) }) }
                listener.onStarted(item.label)
                if (importer.waitingCount == 0) waitingSince = TimeSource.Monotonic.markNow()
                val book = ahead.first().await()
                ahead.removeFirst()
                read(item, book)?.let { finish(item, it) }
                saving.goOn()
            }
            saving.saveAll()
            return true
        } finally {
            isAbandoned = true
            withContext(NonCancellable) {
                for (book in ahead) runCatching { book.await() }.getOrNull()?.let(importer::discard)
                saving.finish()
                importer.close()
            }
        }
    }

    /** Saves the books in groups: as big as they get while the last one is saved. */
    private inner class Saving(private val scope: CoroutineScope) {
        private var running: Pair<BookImporter.Group, Deferred<Unit>>? = null

        /** After each book. It only waits if too much would be in memory. */
        suspend fun goOn() {
            if (running?.second?.isCompleted == true) finish()
            val isFull = importer.waitingCount >= MAX_GROUP_SIZE || importer.waitingBytes >= MAX_GROUP_BYTES
            // The user wants to see that something happens
            val isEnough = importer.waitingCount >= GROUP_SIZE || importer.waitingCount > 0 && waitingSince.elapsedNow() > GROUP_TIME
            if (isFull || isEnough && running == null) start()
        }

        suspend fun saveAll() {
            if (importer.waitingCount > 0) start()
            finish()
        }

        private suspend fun start() {
            finish()
            val group = importer.takeGroup()
            running = group to scope.async {
                val start = TimeSource.Monotonic.markNow()
                group.save()
                log.debug("${group.size} books are saved after ${start.elapsedNow()}")
            }
        }

        suspend fun finish() {
            val (group, work) = running ?: return
            running = null
            work.await()
            for ((item, result) in group.finish()) finish(item, result)
            if (toldAt.elapsedNow() > NEWS_TIME) tellChanged()
        }
    }

    private fun finish(item: ImportItem, result: ImportResult) {
        result.encryption?.takeIf { it.isEncrypted }?.let { listener.onEncrypted(item.label, it) }
        if (item.address in newFiles && !result.status.isInLibrary && result.status != ItemStatus.Unprocessed) refused[item.address.toText()] = item.size ?: 0L
        listener.onFinished(item.label, result.status)
    }

    /**
     * The app knows nothing of any kind of ticket: a file is a ticket when the extension of its name is a kind that an
     * installed extension declares in "fulfills".
     */
    private suspend fun copyBookOfTicket(item: ImportItem, kind: String): ImportResult? {
        val folder = File(temporary, "ticket-${System.nanoTime()}").apply { mkdirs() }
        try {
            val book = redeem(item, kind, folder) ?: return ImportResult(ItemStatus.TicketFailed)
            return importer.read(ImportItem(BookAddress(BookAddress.Place.OnDevice(book.absolutePath)), item.label, book.name), Way.COPY)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("cannot redeem the ticket '${item.label}'", e)
            return ImportResult(ItemStatus.TicketFailed)
        } finally {
            folder.deleteRecursively()
        }
    }

    /** @return the book the ticket stood for, in [folder], or null if no extension could get it. */
    private suspend fun redeem(item: ImportItem, kind: String, folder: File): File? {
        val ticket = File(folder, "ticket")
        val output = File(folder, "book")
        storage.read(item.address) { file -> file.stream().use { source -> ticket.outputStream().use { source.copyTo(it) } } } ?: return null
        when (val result = extensions.fulfillBook(kind, ticket, output)) {
            is ExtensionFulfillResult.Success -> {
                // The engine goes by the extension of the name, so the book is given a proper one
                val book = File(folder, bookFileName(result.suggestedName, output, item))
                if (!output.renameTo(book)) throw IOException("cannot rename $output")
                return book
            }
            is ExtensionFulfillResult.Failed -> log.info("${result.extensionId} could not redeem '${item.label}': ${result.reason}")
            ExtensionFulfillResult.NotHandled -> log.info("no extension took the ticket '${item.label}'")
        }
        return null
    }

    /** What a redeemed book is called: the extension's suggestion if it makes sense, else the ticket's name. */
    private fun bookFileName(suggested: String?, book: File, ticket: ImportItem): String {
        val clean = suggested?.trim()?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it && it != "." && it != ".." }
        if (clean != null && (DocumentFormat.byExtension(clean) ?: DocumentFormat.NONE) != DocumentFormat.NONE) return clean
        val base = (clean ?: ticket.name).substringBeforeLast('.').ifEmpty { "book" }
        return if (shapeOf(book) == BookShape.Mobipocket) "$base.mobi" else "$base.epub"
    }

    private companion object {
        val log = SRLog.create("import")
        const val GROUP_SIZE = 50
        const val MAX_GROUP_SIZE = 400

        /** Of covers. */
        const val MAX_GROUP_BYTES = 12L * 1024 * 1024

        /** Two are left for those who save the books and show what happens. */
        val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)

        /** For each thread. Enough to keep them busy. More would only take memory and hold files open. */
        const val AHEAD = 2
        val GROUP_TIME = 300.milliseconds

        /** The library is loaded again each time. */
        val NEWS_TIME = 500.milliseconds
    }
}
