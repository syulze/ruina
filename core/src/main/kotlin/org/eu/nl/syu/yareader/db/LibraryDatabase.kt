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

import org.eu.nl.syu.yareader.audio.AudioSeries
import org.eu.nl.syu.yareader.audio.AudiobookInfo
import org.eu.nl.syu.yareader.audio.AudiobookProgress
import org.eu.nl.syu.yareader.backup.ReadingHistoryEntry
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.core.TaskQueue
import org.eu.nl.syu.yareader.core.TaskQueues
import org.eu.nl.syu.yareader.image.CoverSize
import org.eu.nl.syu.yareader.models.BookEncryption
import org.eu.nl.syu.yareader.models.BookInfo
import org.eu.nl.syu.yareader.models.FileInfo
import org.eu.nl.syu.yareader.models.SeriesIcon
import org.eu.nl.syu.yareader.reader.ReadingSession

/**
 * The library's database, for any thread. Everything is done on its own [queue], in the order in which it was asked for.
 *
 * The callbacks run on the queue that has asked, or else on the main one. They are called even if something has failed,
 * with an empty answer. In a coroutine, use the `await…` functions of [LibraryAccess] instead.
 *
 * @param open runs on the queue
 */
class LibraryDatabase(private val queue: TaskQueue, open: () -> DBWrapper) {

    // Only for the queue
    private var books: DBWrapper? = null

    /** For any thread. */
    @Volatile
    private var platform: LibraryPlatform? = null

    @Volatile
    var isOpen = false
        private set

    /** Why the database couldn't be opened; null if it was, or if it is still being opened. */
    @Volatile
    var openError: SqlException? = null
        private set

    init {
        queue.post {
            try {
                books = open().also { platform = it.platform }
                isOpen = true
            } catch (e: Exception) {
                log.error("Failed to open database", e)
                openError = e as? SqlException ?: SqlException("$e", e)
            }
        }
    }

    /** After all that was asked for before. */
    fun close() = queue.post {
        isOpen = false
        val opened = books
        books = null
        opened?.close()
    }

    /** @param ifFailed the answer if [work] throws, or if the database couldn't be opened */
    private fun <T> ask(name: String, ifFailed: T, callback: ((T) -> Unit)?, work: (DBWrapper) -> T) {
        val asking = TaskQueues.currentOrMain()
        queue.post {
            val answer = try {
                work(books ?: throw IllegalStateException("the database isn't open"))
            } catch (e: Exception) {
                log.error("$name has failed", e)
                ifFailed
            }
            if (callback != null) asking.post { callback(answer) }
        }
    }

    fun loadBookInfo(fileInfo: FileInfo, callback: (BookInfo?) -> Unit) {
        val file = FileInfo(fileInfo)
        ask("loadBookInfo", null, callback) { it.loadBookInfo(file) }
    }

    /**
     * Save book information
     * @param bookInfo book information to save
     * @param callback callback to run at the end of the save operation
     *
     * If the callback is not null, the callback will be called even if no books are saved.
     */
    fun saveBookInfo(bookInfo: BookInfo, callback: ((Boolean) -> Unit)? = null) {
        val book = BookInfo(bookInfo)
        ask("saveBookInfo", false, callback) { it.saveBookInfo(book) }
    }

    /**
     * Saving information about multiple books
     * @param books collection of the book information
     * @param callback callback to run at the end of the save operation
     *
     * If the callback is not null, the callback will be called even if no books are saved.
     */
    fun saveMultipleBookInfo(
        books: Collection<BookInfo>,
        callback: ((Map<BookInfo, Boolean>?) -> Unit)? = null
    ) {
        ask("saveMultipleBookInfo", null, callback) { if (books.isEmpty()) null else it.saveBookInfos(books) }
    }

    /**
     * Saves books that were just read, each with its cover. One that can't be saved doesn't stop the others.
     * @param callback gets for each book, in the same order, whether it is saved
     */
    fun saveNewBooks(books: List<Pair<BookInfo, ByteArray?>>, callback: (List<Boolean>) -> Unit) {
        ask("saveNewBooks", books.map { false }, callback) { it.saveNewBooks(books) }
    }

    /** See [DBWrapper.completeBooks]. */
    fun completeBooks(books: List<CompletedBook>, callback: (Int) -> Unit) {
        ask("completeBooks", 0, callback) { it.completeBooks(books) }
    }

    /**
     * A cover as it is going to be stored. Saving one does this too, but then all others have to wait for it: here it is
     * done on the thread that calls.
     */
    fun limitCover(data: ByteArray): ByteArray = platform?.let { CoverSize.limit(data, it::shrinkCover) } ?: data

    /**
     * Find books by fingerprint or by book metadata (if fingerprint not specified)
     * @param bookInfo book metadata
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if no books are found. In this case, the `books` callback argument will be null.
     */
    fun findBooks(bookInfo: BookInfo, callback: (Collection<BookInfo>?) -> Unit) {
        ask("findBooks", null, callback) { it.findBooks(bookInfo) }
    }

    /**
     * Find book by path
     * @param path full path to book
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if no books are found. In this case, the `books` callback argument will be null.
     */
    fun findBooksByPathName(path: String, callback: (Collection<BookInfo>?) -> Unit) {
        ask("findBooksByPathName", null, callback) { it.findBooksByPathName(path) }
    }

    /**
     * Find book by fingerprint
     * @param fingerprint fingerprint to search
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if no books are found. In this case, the `books` callback argument will be null.
     */
    fun findBooksByFingerprint(fingerprint: String, callback: (Collection<BookInfo>?) -> Unit) {
        ask("findBooksByFingerprint", null, callback) { it.findBooksByFingerprint(fingerprint) }
    }

    /**
     * Load the paths of all books in the library.
     */
    fun loadBookPaths(callback: (Set<String>) -> Unit) {
        ask("loadBookPaths", emptySet(), callback) { it.loadBookPaths() }
    }

    /** See [DBWrapper.loadKnownFiles]. null if it can't be read */
    fun loadKnownFiles(callback: (List<KnownFile>?) -> Unit) {
        ask("loadKnownFiles", null, callback) { it.loadKnownFiles() }
    }

    fun loadRefusedFiles(callback: (Map<String, Long>) -> Unit) {
        ask("loadRefusedFiles", emptyMap(), callback) { it.loadRefusedFiles() }
    }

    fun loadFingerprints(callback: (Map<String, List<KnownFile>>?) -> Unit) {
        ask("loadFingerprints", null, callback) { it.loadFingerprints() }
    }

    /** See [DBWrapper.listFiles]. */
    fun listFiles(files: List<FileInfo>, callback: ((Int) -> Unit)? = null) {
        ask("listFiles", 0, callback) { it.listFiles(files) }
    }

    /** See [DBWrapper.forgetListedFiles]. */
    fun forgetListedFiles(refused: Map<String, Long>?, callback: ((Int) -> Unit)? = null) {
        ask("forgetListedFiles", 0, callback) { it.forgetListedFiles(refused) }
    }

    /** See [DBWrapper.rememberLibraryFolder]. */
    fun rememberLibraryFolder(folder: String) = ask("rememberLibraryFolder", Unit, null) { it.rememberLibraryFolder(folder) }

    /** See [DBWrapper.useLibraryFolder]. */
    fun useLibraryFolder(folder: String, callback: ((Boolean) -> Unit)? = null) {
        ask("useLibraryFolder", false, callback) { it.useLibraryFolder(folder) }
    }

    fun loadMissingBooks(callback: (Collection<BookInfo>?) -> Unit) {
        ask("loadMissingBooks", null, callback) { it.loadMissingBooks() }
    }

    fun recordMissingBooks(changes: List<MissingChange>, callback: ((Int) -> Unit)? = null) {
        ask("recordMissingBooks", 0, callback) { it.recordMissingBooks(changes) }
    }

    fun updateBookPathByFingerprint(
        fingerprint: String,
        newPath: String,
        newDirPath: String?,
        newFileName: String?,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("updateBookPathByFingerprint", false, callback) { it.updateBookPathByFingerprint(fingerprint, newPath, newDirPath, newFileName) }
    }

    fun markBookMissing(bookId: Long, callback: ((Boolean) -> Unit)? = null) {
        ask("markBookMissing", false, callback) { it.markBookMissing(bookId) }
    }

    fun setBookEncryption(bookId: Long, encryption: BookEncryption, callback: ((Boolean) -> Unit)? = null) {
        ask("setBookEncryption", false, callback) { it.setBookEncryption(bookId, encryption) }
    }

    fun clearBookMissing(bookId: Long, callback: ((Boolean) -> Unit)? = null) {
        ask("clearBookMissing", false, callback) { it.clearBookMissing(bookId) }
    }

    fun portBookInfo(
        sourceBookId: Long,
        targetBookId: Long,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("portBookInfo", false, callback) { it.portBookInfo(sourceBookId, targetBookId) }
    }

    /**
     * Get book cover image data
     * @param bookInfo book information for which to get the book cover image
     * @param callback callback to run when cover data is loaded
     */
    fun getBookCoverData(bookInfo: BookInfo, callback: (ByteArray?) -> Unit) {
        ask("getBookCoverData", null, callback) { it.getBookCoverData(bookInfo) }
    }

    fun loadOverviewCacheRecord(
        cacheKey: String,
        callback: (OverviewCacheRecord?) -> Unit
    ) {
        ask("loadOverviewCacheRecord", null, callback) { it.loadOverviewCacheRecord(cacheKey) }
    }

    fun loadRecentOverviewCacheRecords(
        maxCount: Int,
        callback: (Collection<OverviewCacheRecord>?) -> Unit
    ) {
        ask("loadRecentOverviewCacheRecords", null, callback) { it.loadRecentOverviewCacheRecords(maxCount) }
    }

    /**
     * Save book cover image data
     * @param bookInfo book information for which to get the book cover image
     * @param data book cover image data to save
     * @param callback callback to run when cover data is saved
     */
    fun saveBookCoverData(
        bookInfo: BookInfo,
        data: ByteArray?,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("saveBookCoverData", false, callback) { it.saveBookCoverData(bookInfo, data) }
    }

    fun saveOverviewCacheRecord(
        record: OverviewCacheRecord,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("saveOverviewCacheRecord", false, callback) { it.saveOverviewCacheRecord(record) }
    }

    /**
     * Saving book cover image data for multiple books
     * @param covers image data map for multiple books
     * @param callback callback to run when cover data is saved
     *
     * If the callback is not null, the callback will be called even if no book covers are saved.
     */
    fun saveMultipleBookCoverData(
        covers: Map<BookInfo, ByteArray?>,
        callback: ((Map<BookInfo, Boolean>?) -> Unit)? = null
    ) {
        ask("saveMultipleBookCoverData", null, callback) {
            if (covers.isEmpty()) null else covers.mapValues { (book, cover) -> it.saveBookCoverData(book, cover) }
        }
    }

    /**
     * Delete all stored book cover images so they will be re-extracted on next access.
     * @param callback callback with success result
     */
    fun clearAllBookCovers(callback: ((Boolean) -> Unit)? = null) {
        ask("clearAllBookCovers", false, callback) { it.clearAllBookCovers() }
    }

    fun clearOverviewCache(callback: ((Boolean) -> Unit)? = null) {
        ask("clearOverviewCache", false, callback) { it.clearOverviewCache() }
    }

    fun clearOverviewCacheByBookId(bookId: Long, callback: ((Boolean) -> Unit)? = null) {
        ask("clearOverviewCacheByBookId", false, callback) { it.clearOverviewCacheByBookId(bookId) }
    }

    fun clearOverviewCacheByPathKey(pathKey: String, callback: ((Boolean) -> Unit)? = null) {
        ask("clearOverviewCacheByPathKey", false, callback) { it.clearOverviewCacheByPathKey(pathKey) }
    }

    fun clearOverviewCacheByType(cacheType: String, callback: ((Boolean) -> Unit)? = null) {
        ask("clearOverviewCacheByType", false, callback) { it.clearOverviewCacheByType(cacheType) }
    }

    /**
     * Load recent books (with bookmarks)
     * @param maxCount maximum items count in result
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if no recent books are found. In this case, the `books` callback argument will be empty.
     */
    fun loadRecentBooks(maxCount: Int, callback: (Collection<BookInfo>?) -> Unit) {
        ask("loadRecentBooks", null, callback) { it.loadRecentBooks(maxCount) }
    }

    /**
     * Remove book from recent list
     * @param bookInfo book info to remove from recent list
     * @param callback callback to run at the end of remove process
     *
     * The callback will be called regardless of result.
     */
    fun removeBooksFromRecent(bookInfo: BookInfo, callback: (Boolean) -> Unit) {
        ask("removeBooksFromRecent", false, callback) { it.removeBooksFromRecent(bookInfo) }
    }

    /**
     * Remove multiple books from recent list
     * @param books books collection to be deleted
     * @param callback callback to run at the end of operation
     */
    fun removeMultipleBooksFromRecent(
        books: Collection<BookInfo>,
        callback: ((Map<BookInfo, Boolean>?) -> Unit)? = null
    ) {
        ask("removeMultipleBooksFromRecent", null, callback) {
            if (books.isEmpty()) null else books.associateWith { book -> it.removeBooksFromRecent(book) }
        }
    }

    /**
     * Load filtered book list (with bookmarks)
     * @param sorting book sorting attribute
     * @param filters book filters collection
     * @param withLeft also those that are not shown since the user has chosen another library folder
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if no books are found. In this case, the `books` callback argument will be empty.
     */
    fun loadBookList(
        sorting: BooksSorting,
        filters: BookFilters,
        withLeft: Boolean = false,
        callback: (Collection<BookInfo>?) -> Unit
    ) {
        ask("loadBookList", null, callback) { it.loadBookList(sorting, filters, withLeft) }
    }

    /**
     * Remove book record from database
     * @param bookInfo book to be deleted
     * @param callback callback to run at the end of operation
     */
    fun removeBookInfo(bookInfo: BookInfo, callback: ((Boolean) -> Unit)? = null) {
        ask("removeBookInfo", false, callback) { it.removeBookInfo(bookInfo) != null }
    }

    /**
     * Remove multiple book records from database
     * @param books books collection to be deleted
     * @param callback callback to run at the end of operation
     */
    fun removeMultipleBookInfo(
        books: Collection<BookInfo>,
        callback: ((Map<BookInfo, Boolean>?) -> Unit)? = null
    ) {
        ask("removeMultipleBookInfo", null, callback) {
            if (books.isEmpty()) null
            else books.associateWith { book -> it.removeBookInfo(book) != null }.also { _ -> it.forgetIconsOfEmptySeries() }
        }
    }

    /**
     * Gets the specified handbook
     * @param handbookType type of the handbook
     * @param callback callback to return loaded data
     */
    fun getHandbook(
        handbookType: HandbookType,
        callback: (Handbook?) -> Unit
    ) {
        ask("getHandbook", null, callback) { it.getHandbook(handbookType) }
    }

    /**
     * Load book search history
     * @param maxCount maximum items count in result
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called even if no history are found. In this case, the `history` callback argument will be null.
     */
    fun loadBookSearchHistory(maxCount: Int, callback: (Collection<SearchHistoryItem>?) -> Unit) {
        ask("loadBookSearchHistory", null, callback) { it.loadBookSearchHistory(maxCount) }
    }

    /**
     * Save new book search history item
     * @param searchItem book search history item
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called on any result.
     */
    fun saveBookSearchHistoryItem(
        searchItem: SearchHistoryItem,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("saveBookSearchHistoryItem", false, callback) { it.saveBookSearchHistoryItem(searchItem) }
    }

    /**
     * Remove book search history item
     * @param searchItem book search history item
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called on any result.
     */
    fun removeBookSearchHistoryItem(
        searchItem: SearchHistoryItem,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("removeBookSearchHistoryItem", false, callback) { it.removeBookSearchHistoryItem(searchItem) }
    }

    /**
     * Clear book search history
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called on any result.
     */
    fun clearBookSearchHistoryItem(callback: ((Boolean) -> Unit)? = null) {
        ask("clearBookSearchHistoryItem", false, callback) { it.clearBookSearchHistoryItem() }
    }

    /**
     * Search books by search query
     * @param searchQuery search query
     * @param sorting book sorting attribute
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if no books are found. In this case, the `books` callback argument will be empty.
     * Search is carried out only by author, title and series.
     */
    fun searchBooks(
        searchQuery: String,
        sorting: BooksSorting,
        callback: (Collection<BookInfo>?) -> Unit
    ) {
        ask("searchBooks", null, callback) { it.searchBooks(searchQuery, sorting) }
    }

    /**
     * Load text search history
     * @param maxCount maximum items count in result
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called even if no history are found. In this case, the `history` callback argument will be null.
     */
    fun loadTextSearchHistory(maxCount: Int, callback: (Collection<SearchHistoryItem>?) -> Unit) {
        ask("loadTextSearchHistory", null, callback) { it.loadTextSearchHistory(maxCount) }
    }

    fun loadDefinitionHistory(maxCount: Int, callback: (Collection<SearchHistoryItem>?) -> Unit) {
        ask("loadDefinitionHistory", null, callback) { it.loadDefinitionHistory(maxCount) }
    }

    /**
     * Save new text search history item
     * @param searchItem text search history item
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called on any result.
     */
    fun saveTextSearchHistoryItem(
        searchItem: SearchHistoryItem,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("saveTextSearchHistoryItem", false, callback) { it.saveTextSearchHistoryItem(searchItem) }
    }

    fun saveDefinitionHistoryItem(
        searchItem: SearchHistoryItem,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("saveDefinitionHistoryItem", false, callback) { it.saveDefinitionHistoryItem(searchItem) }
    }

    /**
     * Remove text search history item
     * @param searchItem text search history item
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called on any result.
     */
    fun removeTextSearchHistoryItem(
        searchItem: SearchHistoryItem,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("removeTextSearchHistoryItem", false, callback) { it.removeTextSearchHistoryItem(searchItem) }
    }

    /**
     * Clear text search history
     * @param callback callback to run at the end of the loading
     *
     * The callback will be called on any result.
     */
    fun clearTextSearchHistoryItem(callback: ((Boolean) -> Unit)? = null) {
        ask("clearTextSearchHistoryItem", false, callback) { it.clearTextSearchHistoryItem() }
    }

    fun removeDefinitionHistoryItem(
        searchItem: SearchHistoryItem,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("removeDefinitionHistoryItem", false, callback) { it.removeDefinitionHistoryItem(searchItem) }
    }

    fun clearDefinitionHistoryItem(callback: ((Boolean) -> Unit)? = null) {
        ask("clearDefinitionHistoryItem", false, callback) { it.clearDefinitionHistoryItem() }
    }

    /**
     * Gets the currently read book
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if no books are found. In this case, the `result` callback argument will be empty.
     */
    fun getCurrentBook(callback: (String) -> Unit) {
        ask("getCurrentBook", "", callback) { it.getCurrentBook() }
    }

    /**
     * Sets the currently read book
     * @param filePath full file path to book file
     * @param timestamp file open event timestamp
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if error occurred. In this case, the `result` callback argument will be false.
     */
    fun setCurrentBook(
        filePath: String,
        timestamp: Long,
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("setCurrentBook", false, callback) { it.setCurrentBook(filePath, timestamp) }
    }

    /**
     * Unset the currently read book
     * @param callback callback to run at the end of the search
     *
     * The callback will be called even if error occurred. In this case, the `result` callback argument will be false.
     */
    fun unsetCurrentBook(callback: ((Boolean) -> Unit)? = null) {
        ask("unsetCurrentBook", false, callback) { it.unsetCurrentBook() }
    }

    /**
     * Load all books with reading information (status, rating, progress or bookmarks)
     * @param callback callback to run at the end of the loading
     */
    fun loadAllReadingInfo(callback: (Collection<BookInfo>?) -> Unit) {
        ask("loadAllReadingInfo", null, callback) { it.loadAllReadingInfo() }
    }

    /**
     * Restore reading information for multiple books
     * @param books reading info for books
     * @param callback callback to run at the end of operation
     */
    fun restoreReadingInfo(
        books: Collection<BookInfo>,
        mergeMode: Boolean = false,
        sessions: Collection<ReadingHistoryEntry> = emptyList(),
        callback: ((Boolean) -> Unit)? = null
    ) {
        ask("restoreReadingInfo", false, callback) { it.restoreReadingInfo(books, mergeMode, sessions) }
    }

    fun saveReadingSession(session: ReadingSession, callback: ((Boolean) -> Unit)? = null) {
        ask("saveReadingSession", false, callback) { it.saveReadingSession(session) }
    }

    fun loadGlobalReadingHistory(callback: (List<ReadingSession>) -> Unit) {
        ask("loadGlobalReadingHistory", emptyList(), callback) { it.loadGlobalReadingHistory() }
    }

    fun loadBookReadingHistory(bookId: Long, callback: (List<ReadingSession>) -> Unit) {
        ask("loadBookReadingHistory", emptyList(), callback) { it.loadBookReadingHistory(bookId) }
    }

    fun deleteReadingSessionsByBookAndDay(bookId: Long, dayStart: Long, dayEnd: Long, callback: ((Boolean) -> Unit)? = null) {
        ask("deleteReadingSessionsByBookAndDay", false, callback) { it.deleteReadingSessionsByBookAndDay(bookId, dayStart, dayEnd) }
    }

    fun saveAudiobooks(audiobooks: Collection<AudiobookInfo>, callback: ((Boolean) -> Unit)? = null) {
        ask("saveAudiobooks", false, callback) { it.saveAudiobooks(audiobooks) }
    }

    fun loadAudiobooks(callback: (List<AudiobookInfo>) -> Unit) {
        ask("loadAudiobooks", emptyList(), callback) { it.loadAudiobooks() }
    }

    fun loadAudiobookById(audiobookId: Long, callback: (AudiobookInfo?) -> Unit) {
        ask("loadAudiobookById", null, callback) { it.loadAudiobookById(audiobookId) }
    }

    fun saveAudiobookProgress(progress: AudiobookProgress, callback: ((Boolean) -> Unit)? = null) {
        ask("saveAudiobookProgress", false, callback) { it.saveAudiobookProgress(progress) }
    }

    fun loadAudiobookProgress(audiobookId: Long, callback: (AudiobookProgress?) -> Unit) {
        ask("loadAudiobookProgress", null, callback) { it.loadAudiobookProgress(audiobookId) }
    }

    fun saveAudiobookSeries(series: AudioSeries, callback: ((Long?) -> Unit)? = null) {
        ask("saveAudiobookSeries", null, callback) { it.saveAudiobookSeries(series) }
    }

    /**
     * Give a series another name. If there already is a series of that name, both become one.
     */
    fun renameSeries(name: String, newName: String, callback: (Boolean) -> Unit) {
        ask("renameSeries", false, callback) { it.renameSeries(name, newName) }
    }

    /**
     * Take all books out of a series, which is gone after that.
     */
    fun disbandSeries(name: String, callback: (Boolean) -> Unit) {
        ask("disbandSeries", false, callback) { it.disbandSeries(name) }
    }

    /**
     * Choose what stands for a series in the library
     * @param bookId the book whose cover is used
     * @param picture an image to use instead. If both are null, the first book is used
     * @param changed when that was decided
     */
    fun saveSeriesIcon(name: String, bookId: Long?, picture: ByteArray?, changed: Long, callback: (Boolean) -> Unit) {
        ask("saveSeriesIcon", false, callback) { it.saveSeriesIcon(name, bookId, picture, changed) }
    }

    /**
     * Put books into a series, which is created if there is none of that name.
     * @param numbers the number of each book in the series, by the id of the book
     * @param canMove whether books may leave the series they are in; otherwise those stay there
     */
    fun groupIntoSeries(name: String, numbers: Map<Long, Int?>, canMove: Boolean, callback: (Boolean) -> Unit) {
        ask("groupIntoSeries", false, callback) { it.groupIntoSeries(name, numbers, canMove) }
    }

    /**
     * Put books into a series that exists already. Those that come from elsewhere have no number in it.
     */
    fun addBooksToSeries(bookIds: Collection<Long>, name: String, callback: (Boolean) -> Unit) {
        ask("addBooksToSeries", false, callback) { it.addBooksToSeries(bookIds, name) }
    }

    fun loadSeriesIcons(callback: (Map<String, SeriesIcon>?) -> Unit) {
        ask("loadSeriesIcons", null, callback) {
            // Books can leave a series in many ways, and not all of them know about icons
            it.forgetIconsOfEmptySeries()
            it.loadSeriesIcons()
        }
    }

    fun loadSeriesPicture(name: String, callback: (ByteArray?) -> Unit) {
        ask("loadSeriesPicture", null, callback) { it.loadSeriesPicture(name) }
    }

    /** Increases on every write that changes data; `-1` if the database cannot report it. */
    fun writeCount(callback: (Long) -> Unit) {
        ask("writeCount", -1L, callback) { it.writeCount }
    }

    private companion object {
        val log = SRLog.create("library")
    }
}
