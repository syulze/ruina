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

package org.eu.nl.syu.yareader.db

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.eu.nl.syu.yareader.audio.AudioSeries
import org.eu.nl.syu.yareader.audio.AudiobookInfo
import org.eu.nl.syu.yareader.audio.AudiobookProgress
import org.eu.nl.syu.yareader.backup.ReadingHistoryEntry
import org.eu.nl.syu.yareader.core.Utils
import org.eu.nl.syu.yareader.models.BookEncryption
import org.eu.nl.syu.yareader.models.BookInfo
import org.eu.nl.syu.yareader.models.FileInfo
import org.eu.nl.syu.yareader.models.SeriesIcon
import org.eu.nl.syu.yareader.reader.ReadingSession

/** The way to the library's database, whether or not it is there yet. */
interface LibraryAccess {
    /** Runs [action] at once if there is a connection to the database, or else as soon as there is one. */
    fun withLibrary(action: (LibraryDatabase) -> Unit)
}

/** For a part of the app that needs the library as long as it is there itself. */
interface LibraryConnection : LibraryAccess {
    fun close()
}

private suspend fun <T> LibraryAccess.ask(call: LibraryDatabase.((T) -> Unit) -> Unit): T = suspendCancellableCoroutine { continuation ->
    withLibrary { library ->
        try {
            library.call { if (continuation.isActive) continuation.resume(it) }
        } catch (e: Throwable) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    }
}

suspend fun LibraryAccess.awaitLoadBookInfo(fileInfo: FileInfo): BookInfo? =
    ask { answer -> loadBookInfo(FileInfo(fileInfo), answer) }

suspend fun LibraryAccess.awaitLoadOverviewCacheRecord(cacheKey: String): OverviewCacheRecord? =
    ask { answer -> loadOverviewCacheRecord(cacheKey, answer) }

suspend fun LibraryAccess.awaitLoadRecentOverviewCacheRecords(maxCount: Int): List<OverviewCacheRecord> =
    ask { answer -> loadRecentOverviewCacheRecords(maxCount) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitClearOverviewCacheByType(cacheType: String): Boolean =
    ask { answer -> clearOverviewCacheByType(cacheType, answer) }

suspend fun LibraryAccess.awaitFindBooks(bookInfo: BookInfo): List<BookInfo> =
    ask { answer -> findBooks(BookInfo(bookInfo)) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitFindBooksByPathName(path: String): List<BookInfo> =
    ask { answer -> findBooksByPathName(path) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitFindBooksByFingerprint(fingerprint: String): List<BookInfo> =
    ask { answer -> findBooksByFingerprint(fingerprint) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitLoadAllReadingInfo(): List<BookInfo> =
    ask { answer -> loadAllReadingInfo { answer(it?.toList().orEmpty()) } }

/**
 * Adds the reading data of [books] and the [sessions] that are not known yet.
 * @param mergeMode bookmarks that aren't among the new ones stay
 */
suspend fun LibraryAccess.awaitRestoreReadingInfo(
    books: Collection<BookInfo>, sessions: Collection<ReadingHistoryEntry>, mergeMode: Boolean = true,
): Boolean = ask { answer -> restoreReadingInfo(books, mergeMode, sessions, answer) }

/** For a file that has been moved: it is recognized by its contents. */
suspend fun LibraryAccess.awaitUpdateBookPath(fingerprint: String, path: String, folder: String?, name: String?): Boolean =
    ask { answer -> updateBookPathByFingerprint(fingerprint, path, folder, name, answer) }

suspend fun LibraryAccess.awaitCurrentBook(): String =
    ask { answer -> getCurrentBook(answer) }

/** Makes the book at this path the one that is read now. */
suspend fun LibraryAccess.awaitSetCurrentBook(path: String): Boolean =
    ask { answer -> setCurrentBook(path, Utils.timeStamp(), answer) }

/** The picture as it is stored, null if none is stored yet. */
suspend fun LibraryAccess.awaitBookCoverData(book: BookInfo): ByteArray? =
    ask { answer -> getBookCoverData(book, answer) }

suspend fun LibraryAccess.awaitRecentBooks(maxCount: Int): List<BookInfo> =
    ask { answer -> loadRecentBooks(maxCount) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitBookList(sorting: BooksSorting, filters: BookFilters): List<BookInfo> =
    ask { answer -> loadBookList(sorting, filters.copy()) { answer(it?.toList().orEmpty()) } }

/** Also those that the library doesn't show since the user has chosen another folder for it. */
suspend fun LibraryAccess.awaitAllBooks(): List<BookInfo> =
    ask { answer -> loadBookList(BooksSorting(), BookFilters(), withLeft = true) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitSearchBooks(query: String, sorting: BooksSorting): List<BookInfo> =
    ask { answer -> searchBooks(query, sorting) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitHandbook(type: HandbookType): Handbook? =
    ask { answer -> getHandbook(type, answer) }

suspend fun LibraryAccess.awaitBookReadingHistory(bookId: Long): List<ReadingSession> =
    ask { answer -> loadBookReadingHistory(bookId, answer) }

suspend fun LibraryAccess.awaitGlobalReadingHistory(): List<ReadingSession> =
    ask { answer -> loadGlobalReadingHistory(answer) }

suspend fun LibraryAccess.awaitDeleteReadingSessionsByBookAndDay(bookId: Long, dayStart: Long, dayEnd: Long): Boolean =
    ask { answer -> deleteReadingSessionsByBookAndDay(bookId, dayStart, dayEnd, answer) }

suspend fun LibraryAccess.awaitTextSearchHistory(maxCount: Int): List<SearchHistoryItem> =
    ask { answer -> loadTextSearchHistory(maxCount) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitDefinitionHistory(maxCount: Int): List<SearchHistoryItem> =
    ask { answer -> loadDefinitionHistory(maxCount) { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitSaveTextSearchHistoryItem(searchItem: SearchHistoryItem): Boolean =
    ask { answer -> saveTextSearchHistoryItem(searchItem, answer) }

suspend fun LibraryAccess.awaitClearTextSearchHistory(): Boolean =
    ask { answer -> clearTextSearchHistoryItem(answer) }

suspend fun LibraryAccess.awaitSaveDefinitionHistoryItem(searchItem: SearchHistoryItem): Boolean =
    ask { answer -> saveDefinitionHistoryItem(searchItem, answer) }

suspend fun LibraryAccess.awaitRemoveDefinitionHistoryItem(item: SearchHistoryItem): Boolean =
    ask { answer -> removeDefinitionHistoryItem(item, answer) }

suspend fun LibraryAccess.awaitClearDefinitionHistory(): Boolean =
    ask { answer -> clearDefinitionHistoryItem(answer) }

suspend fun LibraryAccess.awaitLoadBookPaths(): Set<String> =
    ask { answer -> loadBookPaths(answer) }

suspend fun LibraryAccess.awaitLoadKnownFiles(): List<KnownFile>? =
    ask { answer -> loadKnownFiles(answer) }

suspend fun LibraryAccess.awaitLoadRefusedFiles(): Map<String, Long> =
    ask { answer -> loadRefusedFiles(answer) }

suspend fun LibraryAccess.awaitLoadFingerprints(): Map<String, List<KnownFile>>? =
    ask { answer -> loadFingerprints(answer) }

suspend fun LibraryAccess.awaitListFiles(files: List<FileInfo>): Int =
    ask { answer -> listFiles(files, answer) }

suspend fun LibraryAccess.awaitForgetListedFiles(refused: Map<String, Long>?): Int =
    ask { answer -> forgetListedFiles(refused, answer) }

suspend fun LibraryAccess.awaitUseLibraryFolder(folder: String): Boolean =
    ask { answer -> useLibraryFolder(folder, answer) }

/** See [LibraryDatabase.limitCover]. */
suspend fun LibraryAccess.awaitLimitedCover(data: ByteArray): ByteArray {
    val database = suspendCancellableCoroutine { continuation -> withLibrary { if (continuation.isActive) continuation.resume(it) } }
    return withContext(Dispatchers.Default) { database.limitCover(data) }
}

suspend fun LibraryAccess.awaitLoadMissingBooks(): List<BookInfo> =
    ask { answer -> loadMissingBooks { answer(it?.toList().orEmpty()) } }

suspend fun LibraryAccess.awaitRecordMissingBooks(changes: List<MissingChange>): Int =
    ask { answer -> recordMissingBooks(changes, answer) }

suspend fun LibraryAccess.awaitSaveBookInfo(bookInfo: BookInfo): Boolean =
    ask { answer -> saveBookInfo(BookInfo(bookInfo), answer) }

suspend fun LibraryAccess.awaitSaveNewBooks(books: List<Pair<BookInfo, ByteArray?>>): List<Boolean> =
    ask { answer -> saveNewBooks(books, answer) }

suspend fun LibraryAccess.awaitCompleteBooks(books: List<CompletedBook>): Int =
    ask { answer -> completeBooks(books, answer) }

suspend fun LibraryAccess.awaitSaveBookCoverData(bookInfo: BookInfo, data: ByteArray?): Boolean =
    ask { answer -> saveBookCoverData(bookInfo, data, answer) }

suspend fun LibraryAccess.awaitRemoveMultipleBooksFromRecent(books: Collection<BookInfo>): Map<BookInfo, Boolean> =
    ask { answer -> removeMultipleBooksFromRecent(books.toList()) { answer(it.orEmpty()) } }

suspend fun LibraryAccess.awaitRemoveMultipleBookInfo(books: Collection<BookInfo>): Map<BookInfo, Boolean> =
    ask { answer -> removeMultipleBookInfo(books.toList()) { answer(it.orEmpty()) } }

suspend fun LibraryAccess.awaitSetBookEncryption(bookId: Long, encryption: BookEncryption): Boolean =
    ask { answer -> setBookEncryption(bookId, encryption, answer) }

suspend fun LibraryAccess.awaitPortBookInfo(sourceBookId: Long, targetBookId: Long): Boolean =
    ask { answer -> portBookInfo(sourceBookId, targetBookId, answer) }

suspend fun LibraryAccess.awaitLoadAudiobooks(): List<AudiobookInfo> =
    ask { answer -> loadAudiobooks(answer) }

suspend fun LibraryAccess.awaitLoadAudiobookById(audiobookId: Long): AudiobookInfo? =
    ask { answer -> loadAudiobookById(audiobookId, answer) }

suspend fun LibraryAccess.awaitSaveAudiobooks(audiobooks: Collection<AudiobookInfo>): Boolean =
    ask { answer -> saveAudiobooks(audiobooks, answer) }

suspend fun LibraryAccess.awaitSaveAudiobookProgress(progress: AudiobookProgress): Boolean =
    ask { answer -> saveAudiobookProgress(progress, answer) }

suspend fun LibraryAccess.awaitLoadAudiobookProgress(audiobookId: Long): AudiobookProgress? =
    ask { answer -> loadAudiobookProgress(audiobookId, answer) }

suspend fun LibraryAccess.awaitSaveAudiobookSeries(series: AudioSeries): Long? =
    ask { answer -> saveAudiobookSeries(series, answer) }

suspend fun LibraryAccess.awaitSaveReadingSession(session: ReadingSession): Boolean =
    ask { answer -> saveReadingSession(session, answer) }

suspend fun LibraryAccess.awaitRenameSeries(name: String, newName: String): Boolean =
    ask { answer -> renameSeries(name, newName, answer) }

suspend fun LibraryAccess.awaitDisbandSeries(name: String): Boolean =
    ask { answer -> disbandSeries(name, answer) }

suspend fun LibraryAccess.awaitSaveSeriesIcon(name: String, bookId: Long?, picture: ByteArray?, changed: Long): Boolean =
    ask { answer -> saveSeriesIcon(name, bookId, picture, changed, answer) }

suspend fun LibraryAccess.awaitGroupIntoSeries(name: String, numbers: Map<Long, Int?>, canMove: Boolean): Boolean =
    ask { answer -> groupIntoSeries(name, numbers, canMove, answer) }

suspend fun LibraryAccess.awaitAddBooksToSeries(bookIds: Collection<Long>, name: String): Boolean =
    ask { answer -> addBooksToSeries(bookIds, name, answer) }

/** @return null if they could not be read. */
suspend fun LibraryAccess.awaitLoadSeriesIcons(): Map<String, SeriesIcon>? =
    ask { answer -> loadSeriesIcons(answer) }

suspend fun LibraryAccess.awaitLoadSeriesPicture(name: String): ByteArray? =
    ask { answer -> loadSeriesPicture(name, answer) }

suspend fun LibraryAccess.awaitWriteCount(): Long =
    ask { answer -> writeCount(answer) }
