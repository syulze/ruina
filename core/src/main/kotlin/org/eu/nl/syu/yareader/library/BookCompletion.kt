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

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.db.CompletedBook
import org.eu.nl.syu.yareader.db.KnownFile
import org.eu.nl.syu.yareader.db.LibraryAccess
import org.eu.nl.syu.yareader.db.awaitCompleteBooks
import org.eu.nl.syu.yareader.db.awaitLimitedCover
import org.eu.nl.syu.yareader.db.awaitLoadKnownFiles
import org.eu.nl.syu.yareader.engine.ReaderEngines
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.models.BookInfo

/**
 * Big books are in the library before all of their file was read: the import leaves out the fingerprint and the cover, because
 * the disk alone would need seconds for that. They get both here, in the background. A cover that is wanted earlier is read by
 * whoever shows it.
 *
 * It can be cancelled at any time, and the next time it goes on. Not for one of the queues, as [BookImporter].
 */
class BookCompletion(private val storage: BookStorage, private val library: LibraryAccess) {

    /** All books that still need it. @return how many got it */
    suspend fun completeAll(): Int {
        val books = library.awaitLoadKnownFiles().orEmpty().filter(::isIncomplete)
        if (books.isEmpty()) return 0
        return complete(books, FEW_THREADS).also { log.info("$it of ${books.size} big books are complete now") }
    }

    fun isIncomplete(file: KnownFile): Boolean {
        if (file.hasFingerprint || file.isOnlyListed || file.isMissing) return false
        val address = BookAddress.parse(file.path)
        return address.isInLibrary && address.entryInArchive == null
    }

    /** @param threads how many books are read at once */
    suspend fun complete(books: List<KnownFile>, threads: Int): Int = coroutineScope {
        val dispatcher = Dispatchers.IO.limitedParallelism(threads)
        // Few at a time: their covers are in memory until they are saved
        books.chunked(GROUP_SIZE).sumOf { group ->
            ensureActive()
            val read = group.map { async(dispatcher) { read(it) } }.mapNotNull { it.await() }
            if (read.isEmpty()) 0 else library.awaitCompleteBooks(read)
        }
    }

    private suspend fun read(book: KnownFile): CompletedBook? = try {
        val address = BookAddress.parse(book.path)
        val opened = (storage.open(address) as? OpenResult.Opened)?.book
        val result = opened?.use { file ->
            val info = BookInfo(book.path)
            val engine = ReaderEngines.active
            val details = engine.readDetails(file.forEngine(), file.name, info)
            val fingerprint = info.fileInfo.fingerprint.takeIf { details != null }?.ifEmpty { null } ?: file.stream().use(::fingerprintOf)
            fingerprint to details?.cover?.takeIf { it.isNotEmpty() }
        }
        result?.let { (fingerprint, cover) -> CompletedBook(book.bookId, book.path, fingerprint, cover?.let { library.awaitLimitedCover(it) }) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        log.warn("cannot read '${book.path}', it stays incomplete", e)
        null
    }

    companion object {
        private val log = SRLog.create("completion")
        private const val GROUP_SIZE = 8

        /** The user is doing something else meanwhile. */
        private const val FEW_THREADS = 2

        /** Smaller ones are complete at once: that takes less than to come back to them. */
        const val MIN_SIZE = 768L * 1024
    }
}
