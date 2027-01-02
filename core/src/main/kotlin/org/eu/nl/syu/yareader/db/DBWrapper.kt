/*
 * Ruina - An open-source ebook reader
 * Copyright (C) 2024-2026 Ruina Contributors
 * Modified by Ruina Contributors.
 *
 * book reader based on crengine-ng
 * Copyright (C) 2024 by Aleksey Chernov <valexlin@gmail.com>
 *
 * Based on CoolReader project code at https://github.com/buggins/coolreader
 * Copyright (C) 2010-2021 by Vadim Lopatin <coolreader.org@gmail.com>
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

import org.eu.nl.syu.genrescollection.GenreRecord
import org.eu.nl.syu.genrescollection.GenresCollection
import org.eu.nl.syu.yareader.image.CoverSize
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.models.BookEncryption
import org.eu.nl.syu.yareader.models.BookInfo
import org.eu.nl.syu.yareader.reader.Bookmark
import org.eu.nl.syu.yareader.engine.ReaderEngines
import org.eu.nl.syu.yareader.models.DocumentFormat
import org.eu.nl.syu.yareader.models.FileInfo
import org.eu.nl.syu.yareader.models.SeriesIcon
import org.eu.nl.syu.yareader.reader.ReadingSession
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.core.htmlToPlainText
import org.eu.nl.syu.yareader.core.Utils
import org.eu.nl.syu.yareader.audio.AudioChapter
import org.eu.nl.syu.yareader.audio.AudioSeries
import org.eu.nl.syu.yareader.audio.AudiobookInfo
import org.eu.nl.syu.yareader.audio.AudiobookProgress
import org.eu.nl.syu.yareader.backup.ReadingHistoryEntry

/** What the database of the library needs the platform for. */
interface LibraryPlatform {
    /** @return a smaller picture, or null if this isn't one */
    fun shrinkCover(data: ByteArray): ByteArray?

    /** What a page with this HTML would show, without pictures. */
    fun textOfHtml(html: String): String
}

/** Reads and writes the library. Not for more than one thread at a time, see [LibraryDatabase]. */
class DBWrapper(private val db: SqlDatabase, internal val platform: LibraryPlatform) : AutoCloseable {

    val writeCount: Long get() = db.writeCount

    private val mAuthorsHandbook = Handbook()
    private val mSeriesHandbook = Handbook()
    private val mKeywordsHandbook = Handbook()
    private val mUnsupportedGenresHandbook = Handbook()
    private val mDirectoriesHandbook = Handbook()

    private var mAudiobookCache: List<AudiobookInfo>? = null
    private var mAudiobookCacheById: Map<Long, AudiobookInfo> = emptyMap()

    override fun close() {
        mAuthorsHandbook.clear()
        mSeriesHandbook.clear()
        mKeywordsHandbook.clear()
        mDirectoriesHandbook.clear()
        db.close()
    }

    private fun cacheAudiobooks(audiobooks: List<AudiobookInfo>) {
        mAudiobookCache = audiobooks
        mAudiobookCacheById = audiobooks.mapNotNull { audiobook ->
            audiobook.id?.let { it to audiobook }
        }.toMap()
    }

    private fun invalidateAudiobookCache() {
        mAudiobookCache = null
        mAudiobookCacheById = emptyMap()
    }

    /**
     * Load book information from database by path name.
     * @param fileInfo file information
     * @return if successful, a BookInfo object that contains all information about the book: authors, title, series, genres, bookmarks, etc., null otherwise.
     */
    fun loadBookInfo(fileInfo: FileInfo): BookInfo? {
        try {
            val bookInfo = BookInfo(FileInfo(fileInfo))
            if (loadByPathname(bookInfo)) {
                loadBookmarks(bookInfo)
                return bookInfo
            }
        } catch (e: Exception) {
            log.error("loadBookInfo() failed", e)
        }
        return null
    }

    /**
     * Save book information to database
     * @param bookInfo book to be saved
     * @return true if book information successfully saved, false otherwise.
     *
     * When you save information about a book, all bookmarks for that book are also saved.
     * In addition, when saving, if necessary, the reference book of authors is replenished.
     * Either all of it is saved or nothing, unless this is a part of a bigger transaction: then the caller decides.
     */
    fun saveBookInfo(bookInfo: BookInfo): Boolean =
        saveTogether(listOf(bookInfo)) { saveBookInfoParts(bookInfo) }

    /**
     * Save many books. One transaction for all is much faster than one for each: every one waits for the storage.
     * @return which books were saved
     */
    fun saveBookInfos(books: Collection<BookInfo>): Map<BookInfo, Boolean> {
        if (saveTogether(books) { books.all { saveBookInfoParts(it) } })
            return books.associateWith { true }
        // One of them can't be saved. The others can.
        return books.associateWith { saveBookInfo(it) }
    }

    /**
     * Saves books that were just read, each with its cover. One that can't be saved doesn't stop the others.
     *
     * Here a big cover isn't made smaller any more: that takes longer than everything else, see [LibraryDatabase.limitCover].
     * @return for each book, in the same order, whether it is saved
     */
    fun saveNewBooks(books: List<Pair<BookInfo, ByteArray?>>): List<Boolean> {
        // One transaction for all, with their covers: each waits for the storage
        val areSaved = db.withoutWaiting {
            saveTogether(books.map { it.first }) {
                books.all { (book, cover) ->
                    (saveUnknownBook(book) || saveBookInfoParts(book)).also { if (it && cover != null) writeCover(book.id!!, cover) }
                }
            }
        }
        if (areSaved) return books.map { true }
        // One of them can't be saved. The others can.
        return books.map { (book, cover) -> saveBookInfo(book).also { if (it && cover != null) saveBookCoverData(book, cover) } }
    }

    /** What is there already stays. @return how many books didn't have it */
    fun completeBooks(books: List<CompletedBook>): Int = db.withoutWaiting {
        db.transaction {
            val count = books.count { book ->
                val isNew = with(DBContract.BookTable) {
                    db.update(
                        TABLE_NAME, mapOf(COLUMN_NAME_FINGERPRINT to book.fingerprint),
                        "${DBContract.ID}=? AND $COLUMN_NAME_FILEPATH=? AND IFNULL($COLUMN_NAME_FINGERPRINT, '')=''", listOf(book.bookId, book.path)
                    ) > 0
                }
                if (isNew && book.cover != null && !hasCover(book.bookId)) writeCover(book.bookId, book.cover)
                isNew
            }
            commit()
            count
        }
    }

    private fun hasCover(bookId: Long): Boolean = with(DBContract.BookCoverTable) {
        db.query("SELECT 1 FROM $TABLE_NAME WHERE $COLUMN_NAME_BOOK=?", listOf(bookId)).use { it.next() }
    }

    /**
     * Almost all books of an import are of this kind: the library has nothing of the file, or only its name. Then there is nothing
     * to compare, to keep or to remove, and a book takes a few statements instead of two dozens.
     *
     * @return false if it isn't of this kind. Then nothing was done
     */
    private fun saveUnknownBook(book: BookInfo): Boolean = with(DBContract.BookTable) {
        val path = book.fileInfo.pathNameWA
        val fingerprint = book.fileInfo.fingerprint
        if (book.id != null || path.isNullOrEmpty() || book.allBookmarks.isNotEmpty()) return false
        val before = BookInfo()
        val sameFile = equal(COLUMN_NAME_FILEPATH, path)
        val same = if (fingerprint.isNullOrEmpty()) sameFile else equal(COLUMN_NAME_FINGERPRINT, fingerprint).run { SqlCondition("$sql OR ${sameFile.sql}", args + sameFile.args) }
        db.query(
            "SELECT ${DBContract.ID}, CASE WHEN $IS_ONLY_LISTED THEN 1 ELSE 0 END, $COLUMN_NAME_MODIFICATION_TIME, $COLUMN_NAME_FILENAME, " +
                    "$COLUMN_NAME_DIRECTORY FROM $TABLE_NAME WHERE ${same.sql}", same.args
        ).use { rs ->
            if (rs.next()) {
                if (rs.int(1) == 0) return false
                before.id = rs.long(0)
                before.fileInfo.modificationTime = rs.long(2)
                // What stays as it is isn't written, and its index isn't either
                before.fileInfo.pathName = book.fileInfo.pathName
                before.fileInfo.archiveName = book.fileInfo.archiveName
                before.fileInfo.fileName = rs.text(3)
                before.fileInfo.dirPath = rs.longOrNull(4)?.let(mDirectoriesHandbook::getById)?.name
                if (rs.next()) return false
            }
        }
        val values = QueryHelper(book, before)
        book.id = before.id?.takeIf(values::update) ?: if (before.id == null) values.insert() else null
        val id = book.id ?: throw SqlException("'$path' can't be saved")
        with(DBContract.BookAuthorTable) { saveLinks(id, TABLE_NAME, COLUMN_NAME_BOOK, COLUMN_NAME_AUTHOR, getAuthorIds(book.authors), emptyList()) }
        with(DBContract.BookKeywordTable) { saveLinks(id, TABLE_NAME, COLUMN_NAME_BOOK, COLUMN_NAME_KEYWORD, getKeywordIds(book.keywords), emptyList()) }
        with(DBContract.BookGenreTable) { saveLinks(id, TABLE_NAME, COLUMN_NAME_BOOK, COLUMN_NAME_GENRE, book.genresIds.orEmpty(), emptyList()) }
        with(DBContract.BookUnsupportedGenreTable) {
            saveLinks(id, TABLE_NAME, COLUMN_NAME_BOOK, COLUMN_NAME_UNSUPPORTED_GENRE, getUnsupportedGenreIds(book.unsupportedGenres), emptyList())
        }
        true
    }

    /**
     * Runs [save] in one transaction and undoes everything if it returns false or throws.
     * Within another transaction it only runs [save]: undoing a part would undo the whole.
     */
    private fun saveTogether(books: Collection<BookInfo>, save: () -> Boolean): Boolean {
        if (db.isInTransaction) return save()
        val newBooks = books.filter { it.id == null }
        val newBookmarks = books.flatMap { book -> book.allBookmarks.filter { it.id == null } }
        val saved = try {
            db.transaction { save().also { if (it) commit() } }
        } catch (e: Exception) {
            log.error("saving failed, nothing is changed", e)
            false
        }
        if (!saved) {
            // These ids are gone, or belong to something else soon
            newBooks.forEach { it.id = null }
            newBookmarks.forEach { it.id = null }
            loadHandbooks()
        }
        return saved
    }

    private fun saveBookInfoParts(bookInfo: BookInfo): Boolean {
        var res = false
        try {
            // save main data
            res = saveMainBookInfo(bookInfo)
            if (res) {
                // save bookmarks
                val existingBookmarks: HashMap<String, Bookmark> = loadBookmarksHash(bookInfo)
                var changed = 0
                var removed = 0
                var added = 0
                var failed = 0
                for (bmk in bookInfo.allBookmarks) {
                    val existing = existingBookmarks[bmk.uniqueKey]
                    if (existing != null) {
                        bmk.id = existing.id
                        if (bmk != existing) {
                            if (saveBookmark(bookInfo.id!!, bmk))
                                changed++
                            else
                                failed++
                        }
                        existingBookmarks.remove(bmk.uniqueKey) // saved
                    } else {
                        // create new
                        if (saveBookmark(bookInfo.id!!, bmk))
                            added++
                        else
                            failed++
                    }
                }
                if (existingBookmarks.isNotEmpty()) {
                    // remove bookmarks that are missing in the new object
                    for ((_, bmk) in existingBookmarks.entries) {
                        if (deleteBookmark(bmk))
                            removed++
                        else
                            failed++
                    }
                }
                if (added + changed + removed > 0)
                    log.info("bookmarks: added:$added, updated: $changed, removed:$removed, failed:$failed")
            }
            if (res) {
                bookInfo.id?.let { clearOverviewCacheByBookId(it) }
            }
        } catch (e: Exception) {
            log.error("saveBookInfo() failed", e)
            res = false
        }
        return res
    }

    /**
     * Delete book record from database
     * @param bookInfo book to be deleted
     * @return ID of the deleted book if successful, null otherwise.
     */
    fun removeBookInfo(bookInfo: BookInfo): Long? {
        val bookId = getBookId(bookInfo) ?: return null
        val byBook = listOf(
            DBContract.BookCoverTable.TABLE_NAME to DBContract.BookCoverTable.COLUMN_NAME_BOOK,
            DBContract.BookmarkTable.TABLE_NAME to DBContract.BookmarkTable.COLUMN_NAME_BOOK,
            DBContract.BookAuthorTable.TABLE_NAME to DBContract.BookAuthorTable.COLUMN_NAME_BOOK,
            DBContract.BookKeywordTable.TABLE_NAME to DBContract.BookKeywordTable.COLUMN_NAME_BOOK,
            DBContract.BookGenreTable.TABLE_NAME to DBContract.BookGenreTable.COLUMN_NAME_BOOK,
            DBContract.BookUnsupportedGenreTable.TABLE_NAME to DBContract.BookUnsupportedGenreTable.COLUMN_NAME_BOOK,
            DBContract.BookTable.TABLE_NAME to DBContract.ID,
        )
        try {
            db.transaction {
                for ((table, column) in byBook)
                    db.delete(table, "$column=?", listOf(bookId))
                db.delete(
                    DBContract.CurrentBookTable.TABLE_NAME,
                    "${DBContract.CurrentBookTable.COLUMN_NAME_FILEPATH}=?",
                    listOf(bookInfo.fileInfo.pathNameWA)
                )
                commit()
            }
        } catch (e: Exception) {
            log.error("deleteBookInfo() failed", e)
            return null
        }
        clearOverviewCacheByBookId(bookId)
        return bookId
    }

    /**
     * Find books by fingerprint or by book metadata (if fingerprint not specified)
     * @param bookInfo book metadata
     * @return BookInfo collection if any books are found, null otherwise
     */
    fun findBooks(bookInfo: BookInfo): Collection<BookInfo>? {
        var resList: Collection<BookInfo>? = null
        if (bookInfo.id != null) {
            resList = findBooksBy("${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}", bookInfo.id)
        }
        if (null == resList && bookInfo.fileInfo.fingerprint?.isNotEmpty() == true)
            resList = findBooksBy(
                "${DBContract.BookTable.TABLE_NAME}.${DBContract.BookTable.COLUMN_NAME_FINGERPRINT}",
                bookInfo.fileInfo.fingerprint
            )
        if (null == resList)
            resList = findBooksByMetadata(bookInfo)
        if (resList != null) {
            for (bi in resList) {
                loadBookmarks(bi)
            }
        }
        return resList
    }

    /**
     * Find book by path
     * @param path full path to book
     * @return BookInfo collection if any books are found, null otherwise
     */
    fun findBooksByPathName(path: String): Collection<BookInfo>? {
        val resList: Collection<BookInfo>? =
            findBooksBy("${DBContract.BookTable.TABLE_NAME}.${DBContract.BookTable.COLUMN_NAME_FILEPATH}", path)?.also {
                for (bi in it) {
                    loadBookmarks(bi)
                }
            }
        return resList
    }

    /**
     * Find book by fingerprint
     * @param fingerprint fingerprint to search
     * @return BookInfo collection if any books are found, null otherwise
     */
    fun findBooksByFingerprint(fingerprint: String): Collection<BookInfo>? {
        val resList: Collection<BookInfo>? =
            findBooksBy(
                "${DBContract.BookTable.TABLE_NAME}.${DBContract.BookTable.COLUMN_NAME_FINGERPRINT}",
                fingerprint
            )?.also {
                for (bi in it) {
                    loadBookmarks(bi)
                }
            }
        return resList
    }

    /**
     * Get book cover image data
     * @param bookInfo book information for which to get the book cover image
     * @return book cover image data if found, null - otherwise
     */
    fun getBookCoverData(bookInfo: BookInfo): ByteArray? {
        val bookId = bookInfo.id ?: findBooks(bookInfo)?.firstOrNull()?.id ?: return null
        return try {
            db.query(
                "SELECT ${DBContract.BookCoverTable.COLUMN_NAME_COVER_DATA} " +
                        "FROM ${DBContract.BookCoverTable.TABLE_NAME} " +
                        "WHERE ${DBContract.BookCoverTable.COLUMN_NAME_BOOK}=?",
                listOf(bookId)
            ).use { rs -> if (rs.next()) rs.blob(0) else null }
        } catch (e: SqlException) {
            log.error("getBookCoverData() error", e)
            null
        }
    }

    /**
     * Save book cover image data
     * @param bookInfo book information for which to get the book cover image
     * @return true if successfully, false - otherwise.
     */
    fun saveBookCoverData(bookInfo: BookInfo, data: ByteArray?): Boolean {
        val bookId = bookInfo.id ?: findBooks(bookInfo)?.firstOrNull()?.id ?: return false
        return try {
            val limited = data?.let { CoverSize.limit(it, platform::shrinkCover) }
            db.transaction { writeCover(bookId, limited).also { commit() } }
        } catch (e: SqlException) {
            log.error("saveBookCoverData(): $e")
            false
        }
    }

    /** In a transaction. @return false if it is too big */
    private fun writeCover(bookId: Long, stored: ByteArray?): Boolean {
        val isTooBig = stored != null && stored.size > CoverSize.MAX_STORED_SIZE
        if (isTooBig) log.error("a cover of ${stored.size} bytes is left out")
        if (stored == null || isTooBig) db.delete(DBContract.BookCoverTable.TABLE_NAME, "${DBContract.BookCoverTable.COLUMN_NAME_BOOK}=?", listOf(bookId))
        else db.insert(
            DBContract.BookCoverTable.TABLE_NAME,
            mapOf(
                DBContract.BookCoverTable.COLUMN_NAME_BOOK to bookId,
                DBContract.BookCoverTable.COLUMN_NAME_COVER_DATA to stored,
            ),
            OnConflict.REPLACE
        )
        return !isTooBig
    }

    /**
     * Delete all stored book cover images so they will be re-extracted on next access.
     * @return true if successful
     */
    fun clearAllBookCovers(): Boolean {
        return try {
            db.execute("DELETE FROM ${DBContract.BookCoverTable.TABLE_NAME}")
            true
        } catch (e: SqlException) {
            log.error("clearAllBookCovers(): $e")
            false
        }
    }

    fun loadOverviewCacheRecord(cacheKey: String): OverviewCacheRecord? {
        return try {
            db.query(
                "${DBContract.OverviewCacheTable.SQL_QUERY_ALL} WHERE ${DBContract.OverviewCacheTable.COLUMN_NAME_CACHE_KEY}=? LIMIT 1",
                listOf(cacheKey)
            ).use { cursor ->
                if (!cursor.next()) return null
                OverviewCacheRecord(
                    cacheKey = cursor.text(0) ?: return null,
                    cacheType = cursor.text(1) ?: return null,
                    bookId = cursor.longOrNull(2),
                    pathKey = cursor.text(3) ?: return null,
                    modificationTime = cursor.long(4),
                    isDarkTheme = cursor.int(5) != 0,
                    swatchCode = cursor.text(6).orEmpty(),
                    brightnessCode = cursor.text(7).orEmpty(),
                    schemaVersion = cursor.int(8),
                    payload = cursor.text(9).orEmpty(),
                    bitmapData = cursor.blob(10),
                    updatedAt = cursor.long(11)
                )
            }
        } catch (e: SqlException) {
            log.error("loadOverviewCacheRecord() error", e)
            null
        }
    }

    fun loadRecentOverviewCacheRecords(maxCount: Int): Collection<OverviewCacheRecord>? {
        val resList = ArrayList<OverviewCacheRecord>()
        val query = "SELECT " +
            "  ${DBContract.OverviewCacheTable.COLUMN_NAME_CACHE_KEY}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_CACHE_TYPE}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_BOOK_ID}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_PATH_KEY}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_MODIFICATION_TIME}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_IS_DARK_THEME}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_SWATCH_CODE}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_BRIGHTNESS_CODE}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_SCHEMA_VERSION}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_PAYLOAD}" +
            ", ${DBContract.OverviewCacheTable.COLUMN_NAME_UPDATED_AT}" +
            " FROM ${DBContract.OverviewCacheTable.TABLE_NAME}" +
            " ORDER BY ${DBContract.OverviewCacheTable.COLUMN_NAME_UPDATED_AT} DESC LIMIT $maxCount"
        try {
            db.query(query).use { cursor ->
                while (cursor.next()) {
                    resList.add(
                        OverviewCacheRecord(
                            cacheKey = cursor.text(0).orEmpty(),
                            cacheType = cursor.text(1).orEmpty(),
                            bookId = cursor.longOrNull(2),
                            pathKey = cursor.text(3).orEmpty(),
                            modificationTime = cursor.long(4),
                            isDarkTheme = cursor.int(5) != 0,
                            swatchCode = cursor.text(6).orEmpty(),
                            brightnessCode = cursor.text(7).orEmpty(),
                            schemaVersion = cursor.int(8),
                            payload = cursor.text(9).orEmpty(),
                            bitmapData = null,
                            updatedAt = cursor.long(10)
                        )
                    )
                }
            }
        } catch (e: SqlException) {
            log.error("loadRecentOverviewCacheRecords() error", e)
        }
        return resList
    }

    fun saveOverviewCacheRecord(record: OverviewCacheRecord): Boolean {
        return try {
            val values = mapOf(
                DBContract.OverviewCacheTable.COLUMN_NAME_CACHE_KEY to record.cacheKey,
                DBContract.OverviewCacheTable.COLUMN_NAME_CACHE_TYPE to record.cacheType,
                DBContract.OverviewCacheTable.COLUMN_NAME_BOOK_ID to record.bookId,
                DBContract.OverviewCacheTable.COLUMN_NAME_PATH_KEY to record.pathKey,
                DBContract.OverviewCacheTable.COLUMN_NAME_MODIFICATION_TIME to record.modificationTime,
                DBContract.OverviewCacheTable.COLUMN_NAME_IS_DARK_THEME to record.isDarkTheme,
                DBContract.OverviewCacheTable.COLUMN_NAME_SWATCH_CODE to record.swatchCode,
                DBContract.OverviewCacheTable.COLUMN_NAME_BRIGHTNESS_CODE to record.brightnessCode,
                DBContract.OverviewCacheTable.COLUMN_NAME_SCHEMA_VERSION to record.schemaVersion,
                DBContract.OverviewCacheTable.COLUMN_NAME_PAYLOAD to record.payload,
                DBContract.OverviewCacheTable.COLUMN_NAME_BITMAP_DATA to record.bitmapData,
                DBContract.OverviewCacheTable.COLUMN_NAME_UPDATED_AT to record.updatedAt,
            )
            db.insert(DBContract.OverviewCacheTable.TABLE_NAME, values, OnConflict.REPLACE) != -1L
        } catch (e: SqlException) {
            log.error("saveOverviewCacheRecord() failed", e)
            false
        }
    }

    fun clearOverviewCache(): Boolean {
        return try {
            db.execute("DELETE FROM ${DBContract.OverviewCacheTable.TABLE_NAME}")
            true
        } catch (e: SqlException) {
            log.error("clearOverviewCache(): $e")
            false
        }
    }

    fun clearOverviewCacheByBookId(bookId: Long): Boolean {
        return try {
            db.delete(
                DBContract.OverviewCacheTable.TABLE_NAME,
                "${DBContract.OverviewCacheTable.COLUMN_NAME_BOOK_ID}=?",
                listOf(bookId)
            ) >= 0
        } catch (e: SqlException) {
            log.error("clearOverviewCacheByBookId(): $e")
            false
        }
    }

    fun clearOverviewCacheByPathKey(pathKey: String): Boolean {
        return try {
            db.delete(
                DBContract.OverviewCacheTable.TABLE_NAME,
                "${DBContract.OverviewCacheTable.COLUMN_NAME_PATH_KEY}=?",
                listOf(pathKey)
            ) >= 0
        } catch (e: SqlException) {
            log.error("clearOverviewCacheByPathKey(): $e")
            false
        }
    }

    fun clearOverviewCacheByType(cacheType: String): Boolean {
        return try {
            db.delete(
                DBContract.OverviewCacheTable.TABLE_NAME,
                "${DBContract.OverviewCacheTable.COLUMN_NAME_CACHE_TYPE}=?",
                listOf(cacheType)
            ) >= 0
        } catch (e: SqlException) {
            log.error("clearOverviewCacheByType(): $e")
            false
        }
    }

    /**
     * Load recent books list (with bookmarks)
     * @param maxCount is max number of recent books to get
     * @return list of loaded books
     */
    fun loadRecentBooks(maxCount: Int): Collection<BookInfo>? {
        val lastVisited = DBContract.BookTable.COLUMN_NAME_LAST_VISITED_TIME
        val books = loadBooks("loadRecentBooks", "WHERE $lastVisited>0 AND $IS_SHOWN ORDER BY $lastVisited DESC LIMIT ?", listOf(maxCount))
        loadBookmarksOfAll(books)
        return books
    }

    /**
     * @return paths of all books in the library
     */
    fun loadBookPaths(): Set<String> {
        val paths = HashSet<String>()
        try {
            db.query(
                "SELECT ${DBContract.BookTable.COLUMN_NAME_FILEPATH} FROM ${DBContract.BookTable.TABLE_NAME}"
            ).use { rs ->
                while (rs.next())
                    rs.text(0)?.let { paths.add(it) }
            }
        } catch (e: SqlException) {
            log.error("loadBookPaths() error", e)
        }
        return paths
    }

    fun loadMissingBooks(): Collection<BookInfo>? {
        val books = loadBooks("loadMissingBooks", "WHERE ${DBContract.BookTable.COLUMN_NAME_FILE_MISSING} != 0 AND $IS_SHOWN")
        loadBookmarksOfAll(books)
        return books.ifEmpty { null }
    }

    /** What the library has, for a search of its folder. */
    fun loadKnownFiles(): List<KnownFile> = buildList { forEachKnownFile { file, _ -> add(file) } }

    /** All fingerprints that the library has, each with the files of its books. */
    fun loadFingerprints(): Map<String, List<KnownFile>> {
        val files = HashMap<String, List<KnownFile>>()
        forEachKnownFile { file, fingerprint -> if (!fingerprint.isNullOrEmpty()) files[fingerprint] = files[fingerprint].orEmpty() + file }
        return files
    }

    private inline fun forEachKnownFile(use: (KnownFile, fingerprint: String?) -> Unit) = with(DBContract.BookTable) {
        db.query(
            "SELECT ${DBContract.ID}, $COLUMN_NAME_FILEPATH, $COLUMN_NAME_FILESIZE, CASE WHEN $IS_ONLY_LISTED THEN 1 ELSE 0 END, " +
                    "$COLUMN_NAME_FILE_MISSING, $COLUMN_NAME_FINGERPRINT FROM $TABLE_NAME"
        ).use { rs ->
            while (rs.next()) {
                val path = rs.text(1) ?: continue
                val fingerprint = rs.text(5)
                use(KnownFile(rs.long(0), path, rs.long(2), rs.int(3) != 0, rs.int(4) != 0, !fingerprint.isNullOrEmpty()), fingerprint)
            }
        }
    }

    /** Files that were no books when they were last read, each with its size then. */
    fun loadRefusedFiles(): Map<String, Long> = with(DBContract.RefusedFileTable) {
        db.query("SELECT $COLUMN_NAME_FILEPATH, $COLUMN_NAME_FILESIZE FROM $TABLE_NAME").use { rs ->
            buildMap { while (rs.next()) rs.text(0)?.let { put(it, rs.long(1)) } }
        }
    }


    /**
     * Shows new files as books before they are read, see [BookInfo.isOnlyListed]. Paths that the library has are left alone.
     *
     * @return how many are new
     */
    fun listFiles(files: List<FileInfo>): Int = db.withoutWaiting {
        db.transaction {
            val count = files.count { file ->
                db.insert(
                    DBContract.BookTable.TABLE_NAME,
                    mapOf(
                        DBContract.BookTable.COLUMN_NAME_FILEPATH to file.pathNameWA,
                        DBContract.BookTable.COLUMN_NAME_DIRECTORY to getDirectoryId(file.dirPath),
                        DBContract.BookTable.COLUMN_NAME_FILENAME to file.fileName,
                        DBContract.BookTable.COLUMN_NAME_FORMAT to documentFormatToInt(DocumentFormat.byExtension(file.fileName.orEmpty()) ?: DocumentFormat.NONE),
                        DBContract.BookTable.COLUMN_NAME_FILESIZE to file.size,
                        DBContract.BookTable.COLUMN_NAME_MODIFICATION_TIME to file.modificationTime,
                    ),
                    OnConflict.IGNORE
                ) >= 0
            }
            commit()
            count
        }
    }

    /**
     * Ends what [listFiles] has begun: what is still only listed is no book.
     *
     * @param refused the files of the library folder that are none, null to leave those as they were
     * @return how many were taken out of the library
     */
    fun forgetListedFiles(refused: Map<String, Long>?): Int = db.withoutWaiting {
        db.transaction {
            val count = db.delete(DBContract.BookTable.TABLE_NAME, "$IS_ONLY_LISTED AND $IS_IN_LIBRARY_FOLDER")
            if (refused != null) with(DBContract.RefusedFileTable) {
                db.execute("DELETE FROM $TABLE_NAME")
                for ((path, size) in refused) db.insert(TABLE_NAME, mapOf(COLUMN_NAME_FILEPATH to path, COLUMN_NAME_FILESIZE to size))
            }
            commit()
            count
        }
    }

    /** Which folder the books of the library folder are in, if that wasn't known before. See [useLibraryFolder]. */
    fun rememberLibraryFolder(folder: String) {
        if (folder.isNotEmpty() && loadLibraryFolder() == null) writeLibraryFolder(folder)
    }

    private fun loadLibraryFolder(): String? = with(DBContract.LibraryFolderTable) {
        db.query("SELECT $COLUMN_NAME_FOLDER FROM $TABLE_NAME").use { rs -> if (rs.next()) rs.text(0) else null }
    }

    private fun writeLibraryFolder(folder: String?) = with(DBContract.LibraryFolderTable) {
        db.execute("DELETE FROM $TABLE_NAME")
        if (folder != null) db.insert(TABLE_NAME, mapOf(COLUMN_NAME_FOLDER to folder))
    }

    /**
     * From now on, the addresses in the library folder are about this [folder]. Its books take the place of those of the
     * last one, and of all others without a file: these are still known, with everything that was read in them, but they
     * are not shown until they have a file again. Those that were in this folder before are there at once.
     *
     * @return whether it is another folder than before
     */
    // Each search of the folder begins with this, so it comes again if the power fails now
    fun useLibraryFolder(folder: String): Boolean = db.withoutWaiting {
        db.transaction {
            val book = DBContract.BookTable.TABLE_NAME
            val path = DBContract.BookTable.COLUMN_NAME_FILEPATH
            val missing = DBContract.BookTable.COLUMN_NAME_FILE_MISSING
            val last = loadLibraryFolder()
            with(DBContract.LeftBookTable) {
                // Some have got a file in the meantime
                db.delete(TABLE_NAME, "$COLUMN_NAME_BOOK IN (SELECT ${DBContract.ID} FROM $book WHERE IFNULL($missing, 0)=0)")
                if (last != folder) writeLibraryFolder(folder)
                if (last != null && last != folder) {
                    db.delete(book, "$IS_ONLY_LISTED AND $IS_IN_LIBRARY_FOLDER")
                    db.execute("INSERT OR IGNORE INTO $TABLE_NAME ($COLUMN_NAME_BOOK) SELECT ${DBContract.ID} FROM $book WHERE IFNULL($missing, 0)!=0")
                    db.execute(
                        "INSERT OR REPLACE INTO $TABLE_NAME ($COLUMN_NAME_BOOK, $COLUMN_NAME_FOLDER)" +
                                " SELECT ${DBContract.ID}, ? FROM $book WHERE IFNULL($missing, 0)=0 AND $IS_IN_LIBRARY_FOLDER",
                        listOf(last)
                    )
                    val prefix = "'${BookAddress.LEFT}' || ${DBContract.ID} || ':'"
                    db.execute("UPDATE $book SET $path=$prefix || $path, $missing=1 WHERE $IS_IN_LIBRARY_FOLDER")
                    db.execute(
                        "UPDATE OR IGNORE $book SET $path=substr($path, length($prefix) + 1), $missing=0" +
                                " WHERE ${DBContract.ID} IN (SELECT $COLUMN_NAME_BOOK FROM $TABLE_NAME WHERE $COLUMN_NAME_FOLDER=?)" +
                                " AND substr($path, 1, length($prefix))=$prefix",
                        listOf(folder)
                    )
                    db.delete(TABLE_NAME, "$COLUMN_NAME_BOOK IN (SELECT ${DBContract.ID} FROM $book WHERE IFNULL($missing, 0)=0)")
                    // The same path is another book now
                    db.execute("DELETE FROM ${DBContract.CurrentBookTable.TABLE_NAME} WHERE ${inLibraryFolder(DBContract.CurrentBookTable.COLUMN_NAME_FILEPATH)}")
                    clearOverviewCache()
                }
            }
            commit()
            last != null && last != folder
        }
    }

    private fun loadBookById(bookInfo: BookInfo, bookId: Long): Boolean {
        return findBookBy(bookInfo, "${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}", bookId)
    }

    fun updateBookPathByFingerprint(fingerprint: String, newPath: String, newDirPath: String?, newFileName: String?): Boolean {
        if (fingerprint.isEmpty() || newPath.isEmpty()) return false
        return try {
            val bookId = findBooksBy("${DBContract.BookTable.TABLE_NAME}.${DBContract.BookTable.COLUMN_NAME_FINGERPRINT}", fingerprint)?.firstOrNull()?.id
            val cv = mapOf(
                DBContract.BookTable.COLUMN_NAME_FILEPATH to newPath,
                DBContract.BookTable.COLUMN_NAME_DIRECTORY to getDirectoryId(newDirPath),
                DBContract.BookTable.COLUMN_NAME_FILENAME to newFileName,
                DBContract.BookTable.COLUMN_NAME_FILE_MISSING to 0,
            )
            db.update(
                DBContract.BookTable.TABLE_NAME,
                cv,
                "${DBContract.BookTable.COLUMN_NAME_FINGERPRINT}=?",
                listOf(fingerprint)
            ).also { updated ->
                if (updated > 0 && bookId != null) {
                    clearOverviewCacheByBookId(bookId)
                }
            } > 0
        } catch (e: Exception) {
            log.error("updateBookPathByFingerprint() failed", e)
            false
        }
    }

    fun markBookMissing(bookId: Long): Boolean {
        return try {
            val cv = mapOf(DBContract.BookTable.COLUMN_NAME_FILE_MISSING to 1)
            db.update(DBContract.BookTable.TABLE_NAME, cv, "${DBContract.ID}=?", listOf(bookId)) > 0
        } catch (e: Exception) {
            log.error("markBookMissing() failed", e)
            false
        }
    }

    fun clearBookMissing(bookId: Long): Boolean {
        return try {
            val cv = mapOf(DBContract.BookTable.COLUMN_NAME_FILE_MISSING to 0)
            db.update(DBContract.BookTable.TABLE_NAME, cv, "${DBContract.ID}=?", listOf(bookId)) > 0
        } catch (e: Exception) {
            log.error("clearBookMissing() failed", e)
            false
        }
    }

    fun setBookEncryption(bookId: Long, encryption: BookEncryption): Boolean {
        return try {
            val cv = mapOf(DBContract.BookTable.COLUMN_NAME_ENCRYPTION to encryption.id)
            db.update(DBContract.BookTable.TABLE_NAME, cv, "${DBContract.ID}=?", listOf(bookId)) > 0
        } catch (e: Exception) {
            log.error("setBookEncryption() failed", e)
            false
        }
    }

    /**
     * Records which books have lost their file and which ones have it again. A book that has another address by now
     * was moved in the meantime, and nobody has looked for it there.
     *
     * @return how many books have changed
     */
    fun recordMissingBooks(changes: List<MissingChange>): Int {
        if (changes.isEmpty()) return 0
        return try {
            db.withoutWaiting {
                db.transaction {
                    val changed = changes.sumOf { change ->
                        db.update(
                            DBContract.BookTable.TABLE_NAME,
                            mapOf(DBContract.BookTable.COLUMN_NAME_FILE_MISSING to change.isMissing),
                            "${DBContract.ID}=? AND ${DBContract.BookTable.COLUMN_NAME_FILEPATH}=?",
                            listOf(change.bookId, change.address)
                        )
                    }
                    commit()
                    changed
                }
            }
        } catch (e: Exception) {
            log.error("recordMissingBooks() failed", e)
            0
        }
    }

    /**
     * For a database that comes from another device: records at once that all books are missing whose address
     * [isOfOtherDevice]. They have it again when the library finds a file with the same contents.
     *
     * @return how many books that were
     */
    fun markBooksOfOtherDevices(isOfOtherDevice: (String) -> Boolean): Int {
        val changes = try {
            db.query(
                "SELECT ${DBContract.ID}, ${DBContract.BookTable.COLUMN_NAME_FILEPATH} FROM ${DBContract.BookTable.TABLE_NAME}" +
                        " WHERE IFNULL(${DBContract.BookTable.COLUMN_NAME_FILE_MISSING}, 0)=0"
            ).use { rs ->
                buildList<MissingChange> {
                    while (rs.next()) {
                        val address = rs.text(1) ?: continue
                        if (isOfOtherDevice(address)) add(MissingChange(rs.long(0), address, true))
                    }
                }
            }
        } catch (e: SqlException) {
            log.error("markBooksOfOtherDevices() failed", e)
            return 0
        }
        // The folder there isn't the one here
        writeLibraryFolder(null)
        return recordMissingBooks(changes)
    }

    fun portBookInfo(sourceBookId: Long, targetBookId: Long): Boolean {
        if (sourceBookId == targetBookId) return false
        val moved = try {
            db.transaction { movedInto(sourceBookId, targetBookId).also { if (it) commit() } }
        } catch (e: Exception) {
            log.error("portBookInfo() failed", e)
            false
        }
        if (!moved) loadHandbooks()
        return moved
    }

    private fun movedInto(sourceBookId: Long, targetBookId: Long): Boolean {
        val source = BookInfo()
        val target = BookInfo()
        if (!loadBookById(source, sourceBookId) || !loadBookById(target, targetBookId)) return false
        loadBookmarks(source)
        loadBookmarks(target)
        target.title = source.title
        target.authors = source.authors
        target.series = source.series
        target.seriesNumber = source.seriesNumber
        target.keywords = source.keywords
        target.genresIds = source.genresIds
        target.unsupportedGenres = source.unsupportedGenres
        target.language = source.language
        target.description = source.description
        target.flags = source.flags
        target.domVersion = source.domVersion
        target.blockRenderingFlags = source.blockRenderingFlags
        target.readingStatus = source.readingStatus
        target.rating = source.rating
        target.extraData = source.extraData
        target.fileInfo.lastAccessTime = maxOf(target.fileInfo.lastAccessTime, source.fileInfo.lastAccessTime)
        // As new ones: the rows of the missing book are deleted with it
        source.lastPosition?.let { target.setLastPosition(Bookmark(it).apply { id = null }) }
        for (n in 0 until source.bookmarkCount)
            target.addBookmark(Bookmark(source.getBookmark(n)).apply { id = null })
        val expected = target.allBookmarks.mapTo(HashSet()) { it.uniqueKey }
        if (!saveBookInfo(target)) return false
        if (!loadBookmarksHash(target).keys.containsAll(expected)) {
            log.error("portBookInfo(): not all bookmarks were saved, nothing is moved")
            return false
        }
        // The time spent on it belongs to the book, not to the file. It would be deleted with the source.
        db.executeUpdate(
            "UPDATE ${DBContract.ReadingSessionTable.TABLE_NAME}" +
                " SET ${DBContract.ReadingSessionTable.COLUMN_NAME_BOOK_ID}=?" +
                " WHERE ${DBContract.ReadingSessionTable.COLUMN_NAME_BOOK_ID}=?",
            listOf(targetBookId, sourceBookId)
        )
        with(DBContract.ReadingPaceTable) {
            db.executeUpdate("UPDATE OR IGNORE $TABLE_NAME SET $COLUMN_NAME_BOOK_ID=? WHERE $COLUMN_NAME_BOOK_ID=?", listOf(targetBookId, sourceBookId))
        }
        // Its cover may stand for its series
        db.executeUpdate(
            "UPDATE ${DBContract.SeriesCoverTable.TABLE_NAME} SET ${DBContract.SeriesCoverTable.COLUMN_NAME_BOOK}=?" +
                ", ${DBContract.SeriesCoverTable.COLUMN_NAME_CHANGED}=? WHERE ${DBContract.SeriesCoverTable.COLUMN_NAME_BOOK}=?",
            listOf(targetBookId, System.currentTimeMillis(), sourceBookId)
        )
        val wasCurrent = getCurrentBook().let { it.isNotEmpty() && it == source.fileInfo.pathNameWA }
        if (removeBookInfo(source) == null) return false
        if (wasCurrent) target.fileInfo.pathNameWA?.let { setCurrentBook(it, Utils.timeStamp()) }
        return true
    }

    /**
     * Remove book from recent list
     * @param bookInfo book info to remove from recent list
     */
    fun removeBooksFromRecent(bookInfo: BookInfo): Boolean {
        var res = false
        val bookId = getBookId(bookInfo)
        bookId?.let { id ->
            try {
                res = db.update(
                    DBContract.BookTable.TABLE_NAME,
                    mapOf(DBContract.BookTable.COLUMN_NAME_LAST_VISITED_TIME to 0),
                    "${DBContract.ID}=?",
                    listOf(id)
                ) > 0
            } catch (e: Exception) {
                log.error("removeBooksFromRecent():", e)
            }
        }
        return res
    }

    /**
     * Load filtered book list (with bookmarks)
     * @param sorting book sorting attribute
     * @param filters book filters collection
     * @return book information collection
     */
    fun loadBookList(
        sorting: BooksSorting,
        filters: BookFilters,
        withLeft: Boolean = false
    ): Collection<BookInfo>? {
        val joinClause = StringBuilder()
        val whereClause = StringBuilder()
        var insertDistinctClause = false
        var haveBookAuthorJoin = false
        var haveAuthorJoin = false
        var haveBookGenreJoin = false
        var haveUnsupportedBookGenreJoin = false
        var haveBookKeywordJoin = false
        var haveKeywordJoin = false
        val categoryConditions = linkedMapOf<String, MutableList<SqlCondition>>()
        val args = ArrayList<Any?>()
        whereClause.append("WHERE ").append(if (withLeft) "1" else IS_SHOWN)

        fun addCategoryCondition(category: String, condition: SqlCondition) {
            categoryConditions.getOrPut(category) { mutableListOf() }.add(condition)
        }

        fun addCategoryCondition(category: String, condition: String, vararg args: Any?) =
            addCategoryCondition(category, SqlCondition(condition, args.toList()))

        if (filters.isNotEmpty()) {
            for (filter in filters) {
                when (filter.filterField) {
                    BookFilterType.FilterAuthor -> {
                        insertDistinctClause = true
                        if (!haveBookAuthorJoin) {
                            joinClause.append(" LEFT JOIN ${DBContract.BookAuthorTable.TABLE_NAME} ON")
                            joinClause.append(" ${DBContract.BookAuthorTable.TABLE_NAME}.${DBContract.BookAuthorTable.COLUMN_NAME_BOOK}=${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}")
                            haveBookAuthorJoin = true
                        }
                        if (!haveAuthorJoin) {
                            joinClause.append(" INNER JOIN ${DBContract.AuthorTable.TABLE_NAME} ON")
                            joinClause.append(" ${DBContract.AuthorTable.TABLE_NAME}.${DBContract.ID}=${DBContract.BookAuthorTable.TABLE_NAME}.${DBContract.BookAuthorTable.COLUMN_NAME_AUTHOR}")
                            haveAuthorJoin = true
                        }
                        addCategoryCondition(
                            "author",
                            db.contains("${DBContract.AuthorTable.TABLE_NAME}.${DBContract.AuthorTable.COLUMN_NAME_NAME}", listOf(filter.filterValue))
                        )
                    }

                    BookFilterType.FilterAuthorId -> {
                        insertDistinctClause = true
                        if (!haveBookAuthorJoin) {
                            joinClause.append(" LEFT JOIN ${DBContract.BookAuthorTable.TABLE_NAME} ON")
                            joinClause.append(" ${DBContract.BookAuthorTable.TABLE_NAME}.${DBContract.BookAuthorTable.COLUMN_NAME_BOOK}=${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}")
                            haveBookAuthorJoin = true
                        }
                        addCategoryCondition(
                            "author",
                            "${DBContract.BookAuthorTable.TABLE_NAME}.${DBContract.BookAuthorTable.COLUMN_NAME_AUTHOR}=?", filter.filterValue.toLongOrNull()
                        )
                    }

                    BookFilterType.FilterSeries -> {
                        addCategoryCondition(
                            "series",
                            db.contains("${DBContract.SeriesTable.TABLE_NAME}.${DBContract.SeriesTable.COLUMN_NAME_NAME}", listOf(filter.filterValue))
                        )
                    }

                    BookFilterType.FilterSeriesId -> {
                        addCategoryCondition(
                            "series",
                            "${DBContract.SeriesTable.TABLE_NAME}.${DBContract.ID}=?", filter.filterValue.toLongOrNull()
                        )
                    }

                    BookFilterType.FilterGenreId -> {
                        val genreId = try {
                            filter.filterValue.toInt()
                        } catch (e: Exception) {
                            -1
                        }
                        if (genreId >= UNSUPPORTED_GENRE_ID_BASE) {
                            if (!haveUnsupportedBookGenreJoin) {
                                joinClause.append(" LEFT JOIN ${DBContract.BookUnsupportedGenreTable.TABLE_NAME} ON")
                                joinClause.append(" ${DBContract.BookUnsupportedGenreTable.TABLE_NAME}.${DBContract.BookUnsupportedGenreTable.COLUMN_NAME_BOOK}=${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}")
                                haveUnsupportedBookGenreJoin = true
                            }
                            addCategoryCondition(
                                "genre",
                                "${DBContract.BookUnsupportedGenreTable.TABLE_NAME}.${DBContract.BookUnsupportedGenreTable.COLUMN_NAME_UNSUPPORTED_GENRE}=${genreId - UNSUPPORTED_GENRE_ID_BASE}"
                            )
                        } else {
                            if (!haveBookGenreJoin) {
                                joinClause.append(" LEFT JOIN ${DBContract.BookGenreTable.TABLE_NAME} ON")
                                joinClause.append(" ${DBContract.BookGenreTable.TABLE_NAME}.${DBContract.BookGenreTable.COLUMN_NAME_BOOK}=${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}")
                                haveBookGenreJoin = true
                            }
                            fun getChildGenreIdsList(list: MutableList<Int>, genre: GenreRecord) {
                                list.add(genre.id)
                                if (genre.hasChilds()) {
                                    for (child in genre.childs) {
                                        getChildGenreIdsList(list, child)
                                    }
                                }
                            }

                            val genresIds = mutableListOf<Int>()
                            val genre = GenresCollection.getInstance().byId(genreId)
                            genre?.let { getChildGenreIdsList(genresIds, genre) }
                            if (genresIds.isEmpty())
                                addCategoryCondition(
                                    "genre",
                                    "${DBContract.BookGenreTable.TABLE_NAME}.${DBContract.BookGenreTable.COLUMN_NAME_GENRE}=$genreId"
                                )
                            else {
                                val genresIdsStr = StringBuilder()
                                val iter = genresIds.iterator()
                                while (iter.hasNext()) {
                                    genresIdsStr.append(iter.next().toString())
                                    if (iter.hasNext())
                                        genresIdsStr.append(",")
                                }
                                addCategoryCondition(
                                    "genre",
                                    "${DBContract.BookGenreTable.TABLE_NAME}.${DBContract.BookGenreTable.COLUMN_NAME_GENRE} IN ($genresIdsStr)"
                                )
                            }
                        }
                    }

                    BookFilterType.FilterKeyword -> {
                        insertDistinctClause = true
                        if (!haveBookKeywordJoin) {
                            joinClause.append(" LEFT JOIN ${DBContract.BookKeywordTable.TABLE_NAME} ON")
                            joinClause.append(" ${DBContract.BookKeywordTable.TABLE_NAME}.${DBContract.BookKeywordTable.COLUMN_NAME_BOOK}=${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}")
                            haveBookKeywordJoin = true
                        }
                        if (!haveKeywordJoin) {
                            joinClause.append(" INNER JOIN ${DBContract.KeywordTable.TABLE_NAME} ON")
                            joinClause.append(" ${DBContract.KeywordTable.TABLE_NAME}.${DBContract.ID}=${DBContract.BookKeywordTable.TABLE_NAME}.${DBContract.BookKeywordTable.COLUMN_NAME_KEYWORD}")
                            haveKeywordJoin = true
                        }
                        addCategoryCondition(
                            "keyword",
                            db.contains("${DBContract.KeywordTable.TABLE_NAME}.${DBContract.KeywordTable.COLUMN_NAME_NAME}", listOf(filter.filterValue))
                        )
                    }

                    BookFilterType.FilterKeywordId -> {
                        insertDistinctClause = true
                        if (!haveBookKeywordJoin) {
                            joinClause.append(" LEFT JOIN ${DBContract.BookKeywordTable.TABLE_NAME} ON")
                            joinClause.append(" ${DBContract.BookKeywordTable.TABLE_NAME}.${DBContract.BookKeywordTable.COLUMN_NAME_BOOK}=${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}")
                            haveBookKeywordJoin = true
                        }
                        addCategoryCondition(
                            "keyword",
                            "${DBContract.BookKeywordTable.TABLE_NAME}.${DBContract.BookKeywordTable.COLUMN_NAME_KEYWORD}=?", filter.filterValue.toLongOrNull()
                        )
                    }

                    BookFilterType.FilterLanguage -> {
                        addCategoryCondition(
                            "language",
                            "${DBContract.BookTable.COLUMN_NAME_LANGUAGE}=?", filter.filterValue
                        )
                    }

                    BookFilterType.FilterStatus -> {
                        addCategoryCondition(
                            "status",
                            "${DBContract.BookTable.COLUMN_NAME_STATUS}=?", filter.filterValue.toLongOrNull()
                        )
                    }

                    BookFilterType.FilterRating -> {
                        addCategoryCondition(
                            "rating",
                            "${DBContract.BookTable.COLUMN_NAME_RATING}=?", filter.filterValue.toLongOrNull()
                        )
                    }

                    // 1 for encrypted books, 0 for all others
                    BookFilterType.FilterEncrypted -> {
                        addCategoryCondition(
                            "encrypted",
                            "IFNULL(${DBContract.BookTable.COLUMN_NAME_ENCRYPTION}, 0)${if (filter.filterValue == "1") "!=" else "="}0"
                        )
                    }
                }
            }

            if (categoryConditions.isNotEmpty()) {
                whereClause.append(" AND ")
                whereClause.append(categoryConditions.values.joinToString(" AND ") { conditions ->
                    conditions.flatMapTo(args) { it.args }
                    conditions.singleOrNull()?.sql ?: conditions.joinToString(separator = " OR ", prefix = "(", postfix = ")") { it.sql }
                })
            }
        }
        val books = loadBooks("loadBookList", "$joinClause $whereClause ${orderBy(sorting)}", args, insertDistinctClause)
        loadBookmarksOfAll(books)
        return books
    }

    private fun orderBy(sorting: BooksSorting): String {
        val column = when (sorting.sortType) {
            BookSortType.SortNone -> return ""
            BookSortType.SortByAuthor -> "authors"
            BookSortType.SortByTitle -> DBContract.BookTable.COLUMN_NAME_TITLE
            BookSortType.SortBySeries -> "series_name"
            BookSortType.SortByLastReadTime -> DBContract.BookTable.COLUMN_NAME_LAST_VISITED_TIME
        }
        return "ORDER BY $column" + if (sorting.sortDesc) " DESC" else ""
    }

    /** All books that the query finds. [tail] is what comes after its FROM. */
    private fun loadBooks(caller: String, tail: String, args: List<Any?> = emptyList(), isDistinct: Boolean = false): ArrayList<BookInfo> {
        val books = ArrayList<BookInfo>()
        val query = "${DBContract.BookTable.SQL_QUERY_ALL} $tail"
        try {
            db.query(if (isDistinct) query.replaceFirst("SELECT", "SELECT DISTINCT") else query, args).use { rs ->
                while (rs.next())
                    books.add(BookInfo().also { readBookInfo(it, rs) })
            }
        } catch (e: SqlException) {
            log.error("$caller() error", e)
        }
        return books
    }

    /**
     * Gets the specified handbook
     * @param handbookType type of the handbook
     * @return handbook
     */
    fun getHandbook(handbookType: HandbookType): Handbook {
        val handbook =
            when (handbookType) {
                HandbookType.HandbookAuthor -> Handbook(mAuthorsHandbook)
                HandbookType.HandbookSeries -> Handbook(mSeriesHandbook)
                HandbookType.HandbookReferencedGenre -> {
                    // There is no genre handbook in the database, but only references to some genre identifiers.
                    // This way we only get a list of genre identifiers used.
                    val handbook = Handbook()
                    loadReferencedGenresHandbook(handbook)
                    handbook
                }

                HandbookType.HandbookLanguage -> {
                    // There is no language handbook in the database
                    // This way we only get a list of languages used.
                    val handbook = Handbook()
                    loadReferencedLanguagesHandbook(handbook)
                    handbook
                }

                HandbookType.HandbookKeywords -> Handbook(mKeywordsHandbook)
                HandbookType.HandbookUnsupportedGenres -> Handbook(
                    mUnsupportedGenresHandbook
                )

                HandbookType.HandbookDirectories -> Handbook(mDirectoriesHandbook)
            }
        return handbook
    }

    /**
     * Load book search history
     * @param maxCount maximum items count in result
     * @return search history as collection of items
     */
    fun loadBookSearchHistory(maxCount: Int): Collection<SearchHistoryItem>? {
        val resList = ArrayList<SearchHistoryItem>()
        val query = DBContract.BookSearchHistoryTable.SQL_QUERY_ALL +
                " ORDER BY ${DBContract.BookSearchHistoryTable.COLUMN_NAME_TIMESTAMP} DESC LIMIT $maxCount"
        try {
            db.query(query).use { rs ->
                while (rs.next()) {
                    val hi = SearchHistoryItem(rs.long(0), rs.text(1).orEmpty())
                    resList.add(hi)
                }
            }
        } catch (e: SqlException) {
            log.error("loadBookSearchHistory() error", e)
        }
        return resList
    }

    /**
     * Save new book search history item
     * @param searchItem book search history item
     * @return save operation result
     */
    fun saveBookSearchHistoryItem(searchItem: SearchHistoryItem): Boolean {
        var res = false
        try {
            val values = mapOf(
                DBContract.BookSearchHistoryTable.COLUMN_NAME_TIMESTAMP to searchItem.timeStamp
            ,
                DBContract.BookSearchHistoryTable.COLUMN_NAME_SEARCH_QUERY to searchItem.searchQuery
            ,
            )
            res = db.insert(DBContract.BookSearchHistoryTable.TABLE_NAME, values) >= 0
        } catch (e: SqlException) {
            log.error("saveBookSearchHistoryItem() error", e)
        }
        return res
    }

    /**
     * Remove book search history item
     * @param searchItem book search history item
     * @return remove operation result
     */
    fun removeBookSearchHistoryItem(searchItem: SearchHistoryItem): Boolean {
        var res = false
        try {
            db.delete(
                DBContract.BookSearchHistoryTable.TABLE_NAME,
                "${DBContract.BookSearchHistoryTable.COLUMN_NAME_TIMESTAMP}=?",
                listOf(searchItem.timeStamp)
            )
            res = true
        } catch (e: SqlException) {
            log.error("saveBookSearchHistoryItem() error", e)
        }
        return res
    }

    /**
     * Clear book search history
     * @return remove operation result
     */
    fun clearBookSearchHistoryItem(): Boolean {
        var res = false
        try {
            db.execute("DELETE FROM ${DBContract.BookSearchHistoryTable.TABLE_NAME}")
            res = true
        } catch (e: SqlException) {
            log.error("saveBookSearchHistoryItem() error", e)
        }
        return res
    }

    /**
     * Search books by search query
     * @param searchQuery search query
     * @param sorting book sorting attribute
     * @return BookInfo collection if any books are found, null otherwise
     *
     * Search is carried out only by author, title and series.
     */
    fun searchBooks(searchQuery: String, sorting: BooksSorting): Collection<BookInfo>? {
        val words = searchQuery.split(" ").map { it.trim() }.filter { it.isNotEmpty() }
        val joinClause = StringBuilder()
        val whereClause = StringBuilder()
        val args = ArrayList<Any?>()
        whereClause.append("WHERE ").append(IS_SHOWN)
        if (words.isNotEmpty()) {
            joinClause.append(" LEFT JOIN ${DBContract.BookAuthorTable.TABLE_NAME} ON")
            joinClause.append(" ${DBContract.BookAuthorTable.TABLE_NAME}.${DBContract.BookAuthorTable.COLUMN_NAME_BOOK}=${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}")
            // Books without an author must be found too
            joinClause.append(" LEFT JOIN ${DBContract.AuthorTable.TABLE_NAME} ON")
            joinClause.append(" ${DBContract.AuthorTable.TABLE_NAME}.${DBContract.ID}=${DBContract.BookAuthorTable.TABLE_NAME}.${DBContract.BookAuthorTable.COLUMN_NAME_AUTHOR}")
            val conditions = listOf(
                "${DBContract.AuthorTable.TABLE_NAME}.${DBContract.AuthorTable.COLUMN_NAME_NAME}",
                DBContract.BookTable.COLUMN_NAME_TITLE,
                "${DBContract.SeriesTable.TABLE_NAME}.${DBContract.SeriesTable.COLUMN_NAME_NAME}",
            ).map { db.contains(it, words) }
            whereClause.append(conditions.joinToString(" OR ", " AND (", ")") { it.sql })
            conditions.flatMapTo(args) { it.args }
        }
        val books = loadBooks("searchBooks", "$joinClause $whereClause ${orderBy(sorting)}", args, isDistinct = true)
        loadBookmarksOfAll(books)
        return books
    }

    /**
     * Load text search history (in any book)
     * @param maxCount maximum items count in result
     * @return search history as collection of items
     */
    fun loadTextSearchHistory(maxCount: Int): Collection<SearchHistoryItem>? {
        val resList = ArrayList<SearchHistoryItem>()
        val query = DBContract.TextSearchHistoryTable.SQL_QUERY_ALL +
                " ORDER BY ${DBContract.TextSearchHistoryTable.COLUMN_NAME_TIMESTAMP} DESC LIMIT $maxCount"
        try {
            db.query(query).use { rs ->
                while (rs.next()) {
                    val tshi = SearchHistoryItem(
                        rs.long(0),
                        rs.text(1).orEmpty(),
                        rs.int(2) != 0,
                        rs.int(3) != 0
                    )
                    resList.add(tshi)
                }
            }
        } catch (e: SqlException) {
            log.error("loadTextSearchHistory() error", e)
        }
        return resList
    }

    /**
     * Save new text search history item
     * @param searchItem text search history item
     * @return save operation result
     */
    fun saveTextSearchHistoryItem(searchItem: SearchHistoryItem): Boolean = with(DBContract.TextSearchHistoryTable) {
        saveSearch(
            "saveTextSearchHistoryItem", TABLE_NAME, COLUMN_NAME_SEARCH_QUERY, mapOf(
                COLUMN_NAME_TIMESTAMP to searchItem.timeStamp,
                COLUMN_NAME_SEARCH_QUERY to searchItem.searchQuery,
                COLUMN_NAME_CASE_SENSITIVITY to searchItem.caseSensitivity,
                COLUMN_NAME_WHOLE_WORDS to searchItem.wholeWords,
            )
        )
    }

    /** A search that was made before only gets the new time. */
    private fun saveSearch(caller: String, table: String, queryColumn: String, values: Map<String, Any?>): Boolean = try {
        db.transaction {
            val updated = db.update(table, values, "$queryColumn=?", listOf(values[queryColumn]))
            if (updated == 0) db.insert(table, values)
            (updated <= 1).also { if (it) commit() }
        }
    } catch (e: SqlException) {
        log.error("$caller() error", e)
        false
    }

    /**
     * Remove text search history item
     * @param searchItem text search history item
     * @return remove operation result
     */
    fun removeTextSearchHistoryItem(searchItem: SearchHistoryItem): Boolean {
        var res = false
        try {
            db.delete(
                DBContract.TextSearchHistoryTable.TABLE_NAME,
                "${DBContract.TextSearchHistoryTable.COLUMN_NAME_TIMESTAMP}=?",
                listOf(searchItem.timeStamp)
            )
            res = true
        } catch (e: SqlException) {
            log.error("saveTextSearchHistoryItem() error", e)
        }
        return res
    }

    /**
     * Clear text search history
     * @return remove operation result
     */
    fun clearTextSearchHistoryItem(): Boolean {
        var res = false
        try {
            db.execute("DELETE FROM ${DBContract.TextSearchHistoryTable.TABLE_NAME}")
            res = true
        } catch (e: SqlException) {
            log.error("saveTextSearchHistoryItem() error", e)
        }
        return res
    }

    /**
     * Load definition lookup history
     * @param maxCount maximum items count in result
     * @return lookup history as collection of items
     */
    fun loadDefinitionHistory(maxCount: Int): Collection<SearchHistoryItem>? {
        val resList = ArrayList<SearchHistoryItem>()
        val query = DBContract.DefinitionHistoryTable.SQL_QUERY_ALL +
                " ORDER BY ${DBContract.DefinitionHistoryTable.COLUMN_NAME_TIMESTAMP} DESC LIMIT $maxCount"
        try {
            db.query(query).use { rs ->
                while (rs.next()) {
                    resList.add(
                        SearchHistoryItem(
                            rs.long(0),
                            rs.text(1).orEmpty()
                        )
                    )
                }
            }
        } catch (e: SqlException) {
            log.error("loadDefinitionHistory() error", e)
        }
        return resList
    }

    /**
     * Save definition lookup history item
     * @param searchItem lookup history item
     * @return save operation result
     */
    fun saveDefinitionHistoryItem(searchItem: SearchHistoryItem): Boolean = with(DBContract.DefinitionHistoryTable) {
        saveSearch(
            "saveDefinitionHistoryItem", TABLE_NAME, COLUMN_NAME_SEARCH_QUERY, mapOf(
                COLUMN_NAME_TIMESTAMP to searchItem.timeStamp,
                COLUMN_NAME_SEARCH_QUERY to searchItem.searchQuery,
            )
        )
    }

    /**
     * Remove definition lookup history item
     * @param searchItem lookup history item
     * @return remove operation result
     */
    fun removeDefinitionHistoryItem(searchItem: SearchHistoryItem): Boolean {
        var res = false
        try {
            db.delete(
                DBContract.DefinitionHistoryTable.TABLE_NAME,
                "${DBContract.DefinitionHistoryTable.COLUMN_NAME_TIMESTAMP}=?",
                listOf(searchItem.timeStamp)
            )
            res = true
        } catch (e: SqlException) {
            log.error("removeDefinitionHistoryItem() error", e)
        }
        return res
    }

    /**
     * Clear definition lookup history
     * @return remove operation result
     */
    fun clearDefinitionHistoryItem(): Boolean {
        var res = false
        try {
            db.execute("DELETE FROM ${DBContract.DefinitionHistoryTable.TABLE_NAME}")
            res = true
        } catch (e: SqlException) {
            log.error("clearDefinitionHistoryItem() error", e)
        }
        return res
    }

    /**
     * Gets the currently read book.
     * @return full file path to the currently read book, empty string if no current reading book.
     */
    fun getCurrentBook(): String {
        var filePath = ""
        val query = DBContract.CurrentBookTable.SQL_QUERY_ALL +
                " ORDER BY ${DBContract.CurrentBookTable.COLUMN_NAME_TIME} DESC LIMIT 1"
        try {
            db.query(query).use { rs ->
                while (rs.next()) {
                    filePath = rs.text(0).orEmpty()
                }
            }
        } catch (e: SqlException) {
            log.error("getCurrentBook() error", e)
        }
        return filePath
    }

    /**
     * Sets the currently read book
     * @param filePath full file path to book file
     * @param timestamp file open event timestamp
     * @return operation result
     */
    fun setCurrentBook(filePath: String, timestamp: Long): Boolean {
        var res = false
        val values = mapOf(
            DBContract.CurrentBookTable.COLUMN_NAME_FILEPATH to filePath,
            DBContract.CurrentBookTable.COLUMN_NAME_TIME to timestamp,
        )
        try {
            // Replace on unique filepath conflict so repeated opens update timestamp
            // without emitting SQLITE_CONSTRAINT errors.
            res = db.insert(DBContract.CurrentBookTable.TABLE_NAME, values, OnConflict.REPLACE) >= 0
        } catch (e: SqlException) {
            log.error("setCurrentBook() error", e)
        }
        return res
    }

    /**
     * Unset the currently read book
     * @return operation result
     */
    fun unsetCurrentBook(): Boolean {
        var res = false
        try {
            db.execute(DBContract.CurrentBookTable.SQL_DELETE_ALL)
            res = true
        } catch (e: SqlException) {
            log.error("unsetCurrentBook() error", e)
        }
        return res
    }

    // =======================================================================
    // Private functions (implementation)
    // =======================================================================

    /**
     * The id of a [name] in a table that has nothing but names.
     * @param allowInsert whether a new one gets a row there
     */
    private fun idOf(name: String?, handbook: Handbook, table: String, column: String, allowInsert: Boolean): Long? {
        if (name.isNullOrBlank()) return null
        handbook.getByName(name)?.let { return it.id }
        if (!allowInsert) return null
        return try {
            db.insert(table, mapOf(column to name)).also { handbook.addEntry(it, name) }
        } catch (e: SqlException) {
            log.error("can't add a name to $table", e)
            null
        }
    }

    private fun getDirectoryId(name: String?, allowInsert: Boolean = true): Long? =
        idOf(name, mDirectoriesHandbook, DBContract.DirectoryTable.TABLE_NAME, DBContract.DirectoryTable.COLUMN_NAME_NAME, allowInsert)

    private fun getSeriesId(name: String?, allowInsert: Boolean = true): Long? =
        idOf(name, mSeriesHandbook, DBContract.SeriesTable.TABLE_NAME, DBContract.SeriesTable.COLUMN_NAME_NAME, allowInsert)

    /** To the user, names that only differ in the spaces around them are one series. */
    private fun findSeriesIds(name: String): List<Long> {
        val wanted = name.trim()
        return mSeriesHandbook.filter { it.name.trim() == wanted }.map { it.id }
    }

    private fun changeSeries(what: String, change: () -> Boolean): Boolean {
        val res = try {
            db.transaction { change().also { if (it) commit() } }
        } catch (e: SqlException) {
            log.error("$what() failed", e)
            false
        }
        mSeriesHandbook.clear()
        loadNames(mSeriesHandbook, DBContract.SeriesTable.SQL_QUERY_ALL)
        return res
    }

    /**
     * Give a series another name. If there already is a series of that name, the books are added to it,
     * and it keeps its icon.
     */
    fun renameSeries(name: String, newName: String): Boolean {
        val target = newName.trim()
        if (target.isEmpty()) return false
        if (target == name.trim()) return true
        val sources = findSeriesIds(name)
        val targets = findSeriesIds(target)
        val kept = targets.firstOrNull() ?: sources.firstOrNull() ?: return false
        return changeSeries("renameSeries") {
            // A name can be left over from a series that has no books any more. That one has no say in the icon
            val iconFrom = if (hasBooks(targets)) targets else sources
            val all = sources + targets
            val icon = findSeriesWithIcon(iconFrom)
            db.delete(
                DBContract.SeriesCoverTable.TABLE_NAME,
                "${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES} IN (${all.filter { it != icon }.joinToString()})"
            )
            if (icon != null) {
                val moved = mapOf(DBContract.SeriesCoverTable.COLUMN_NAME_SERIES to kept)
                db.update(
                    DBContract.SeriesCoverTable.TABLE_NAME, moved,
                    "${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES}=$icon"
                )
            }
            val others = all.filter { it != kept }.joinToString()
            db.update(
                DBContract.BookTable.TABLE_NAME,
                mapOf(DBContract.BookTable.COLUMN_NAME_SERIES to kept),
                "${DBContract.BookTable.COLUMN_NAME_SERIES} IN ($others)"
            )
            db.delete(DBContract.SeriesTable.TABLE_NAME, "${DBContract.ID} IN ($others)")
            db.update(
                DBContract.SeriesTable.TABLE_NAME,
                mapOf(DBContract.SeriesTable.COLUMN_NAME_NAME to target),
                "${DBContract.ID}=$kept"
            ) == 1
        }
    }

    /** The books of the series stay, but they don't belong to a series any more. */
    fun disbandSeries(name: String): Boolean {
        val ids = findSeriesIds(name).joinToString()
        if (ids.isEmpty()) return false
        return changeSeries("disbandSeries") {
            db.update(
                DBContract.BookTable.TABLE_NAME,
                mapOf(
                    DBContract.BookTable.COLUMN_NAME_SERIES to null,
                    DBContract.BookTable.COLUMN_NAME_SERIES_NUMBER to null,
                ),
                "${DBContract.BookTable.COLUMN_NAME_SERIES} IN ($ids)"
            )
            // Its icon goes with it
            db.delete(DBContract.SeriesTable.TABLE_NAME, "${DBContract.ID} IN ($ids)") > 0
        }
    }

    /**
     * Choose what stands for a series: the cover of a book or a picture, or its first book again if both are null.
     * @param changed when that was decided, which may have been on another device
     */
    fun saveSeriesIcon(name: String, bookId: Long?, picture: ByteArray?, changed: Long): Boolean {
        val ids = findSeriesIds(name)
        if (ids.isEmpty()) return false
        return changeSeries("saveSeriesIcon") {
            db.delete(
                DBContract.SeriesCoverTable.TABLE_NAME,
                "${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES} IN (${ids.joinToString()})"
            )
            db.insert(DBContract.SeriesCoverTable.TABLE_NAME, mapOf(
                DBContract.SeriesCoverTable.COLUMN_NAME_SERIES to ids.first(),
                DBContract.SeriesCoverTable.COLUMN_NAME_BOOK to bookId,
                DBContract.SeriesCoverTable.COLUMN_NAME_PICTURE to if (bookId == null) picture else null,
                DBContract.SeriesCoverTable.COLUMN_NAME_CHANGED to changed,
            ))
            true
        }
    }

    /**
     * Put books into a series, which is created if there is none of that name.
     *
     * @param numbers the number of each book in the series, by the id of the book
     * @param canMove whether books may leave the series they are in; otherwise those stay there
     */
    fun groupIntoSeries(name: String, numbers: Map<Long, Int?>, canMove: Boolean): Boolean {
        val clean = name.trim()
        if (clean.isEmpty() || numbers.isEmpty()) return false
        val existing = findSeriesIds(clean).firstOrNull()
        return changeSeries("groupIntoSeries") {
            val series = existing ?: db.insert(
                DBContract.SeriesTable.TABLE_NAME,
                mapOf(DBContract.SeriesTable.COLUMN_NAME_NAME to clean)
            )
            for ((book, number) in numbers) {
                db.update(
                    DBContract.BookTable.TABLE_NAME,
                    mapOf(
                        DBContract.BookTable.COLUMN_NAME_SERIES to series,
                        DBContract.BookTable.COLUMN_NAME_SERIES_NUMBER to number,
                    ),
                    "${DBContract.ID}=$book" + if (canMove) "" else " AND ${DBContract.BookTable.COLUMN_NAME_SERIES} IS NULL"
                )
            }
            true
        }
    }

    /**
     * Put books into a series that exists already. They have no number in it, except for those that belong
     * to it anyway.
     */
    fun addBooksToSeries(bookIds: Collection<Long>, name: String): Boolean {
        val ids = findSeriesIds(name)
        if (ids.isEmpty() || bookIds.isEmpty()) return false
        val series = DBContract.BookTable.COLUMN_NAME_SERIES
        return changeSeries("addBooksToSeries") {
            db.update(
                DBContract.BookTable.TABLE_NAME,
                mapOf(
                    series to ids.first(),
                    DBContract.BookTable.COLUMN_NAME_SERIES_NUMBER to null,
                ),
                "${DBContract.ID} IN (${bookIds.joinToString()}) AND ($series IS NULL OR $series NOT IN (${ids.joinToString()}))"
            )
            true
        }
    }

    /** The icons that were chosen, by the name of the series; null if they can't be read. */
    fun loadSeriesIcons(): Map<String, SeriesIcon>? {
        val icons = HashMap<String, SeriesIcon>()
        try {
            db.query(
                "SELECT ${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES}" +
                        ", ${DBContract.SeriesCoverTable.COLUMN_NAME_BOOK}" +
                        ", ${DBContract.SeriesCoverTable.COLUMN_NAME_PICTURE} IS NOT NULL" +
                        ", ${DBContract.SeriesCoverTable.COLUMN_NAME_CHANGED}" +
                        " FROM ${DBContract.SeriesCoverTable.TABLE_NAME}"
            ).use { rs ->
                while (rs.next()) {
                    val name = mSeriesHandbook.getById(rs.long(0))?.name?.trim() ?: continue
                    icons[name] = SeriesIcon(rs.longOrNull(1), rs.int(2) != 0, rs.long(3))
                }
            }
        } catch (e: SqlException) {
            log.error("loadSeriesIcons() failed", e)
            return null
        }
        return icons
    }

    /** The picture that was chosen for a series, null if there is none. */
    fun loadSeriesPicture(name: String): ByteArray? {
        val icon = findSeriesWithIcon(findSeriesIds(name)) ?: return null
        return try {
            db.query(
                "SELECT ${DBContract.SeriesCoverTable.COLUMN_NAME_PICTURE} FROM ${DBContract.SeriesCoverTable.TABLE_NAME}" +
                        " WHERE ${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES}=$icon"
            ).use { rs -> if (rs.next()) rs.blob(0) else null }
        } catch (e: SqlException) {
            log.error("loadSeriesPicture() failed", e)
            null
        }
    }

    /** After books were deleted: if the series is imported again some day, it starts without an icon. */
    fun forgetIconsOfEmptySeries() {
        fun readIds(sql: String) = db.query(sql).use { rs -> buildList { while (rs.next()) add(rs.long(0)) } }
        fun nameOf(id: Long) = mSeriesHandbook.getById(id)?.name?.trim()
        try {
            val withIcon = readIds("SELECT ${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES} FROM ${DBContract.SeriesCoverTable.TABLE_NAME}")
            if (withIcon.isEmpty()) return
            // By name: the books can be in another series whose name only differs in the spaces around it
            val used = readIds(
                "SELECT DISTINCT ${DBContract.BookTable.COLUMN_NAME_SERIES} FROM ${DBContract.BookTable.TABLE_NAME}" +
                        " WHERE ${DBContract.BookTable.COLUMN_NAME_SERIES} IS NOT NULL"
            ).mapTo(HashSet(), ::nameOf)
            val unused = withIcon.filter { id -> nameOf(id)?.let { it !in used } == true }
            if (unused.isNotEmpty()) db.delete(
                DBContract.SeriesCoverTable.TABLE_NAME,
                "${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES} IN (${unused.joinToString()})"
            )
        } catch (e: SqlException) {
            log.error("forgetIconsOfEmptySeries() failed", e)
        }
    }

    private fun hasBooks(seriesIds: List<Long>): Boolean = db.query(
        "SELECT 1 FROM ${DBContract.BookTable.TABLE_NAME}" +
                " WHERE ${DBContract.BookTable.COLUMN_NAME_SERIES} IN (${seriesIds.joinToString()}) LIMIT 1"
    ).use { rs -> rs.next() }

    private fun findSeriesWithIcon(seriesIds: List<Long>): Long? = db.query(
        "SELECT ${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES} FROM ${DBContract.SeriesCoverTable.TABLE_NAME}" +
                " WHERE ${DBContract.SeriesCoverTable.COLUMN_NAME_SERIES} IN (${seriesIds.joinToString()}) LIMIT 1"
    ).use { rs -> if (rs.next()) rs.long(0) else null }

    private fun getAuthorIds(names: Collection<String>?, allowInsert: Boolean = true): List<Long> = names.orEmpty().mapNotNull {
        idOf(it, mAuthorsHandbook, DBContract.AuthorTable.TABLE_NAME, DBContract.AuthorTable.COLUMN_NAME_NAME, allowInsert)
    }

    private fun getKeywordIds(names: Collection<String>?, allowInsert: Boolean = true): List<Long> = names.orEmpty().mapNotNull {
        idOf(it, mKeywordsHandbook, DBContract.KeywordTable.TABLE_NAME, DBContract.KeywordTable.COLUMN_NAME_NAME, allowInsert)
    }

    private fun getUnsupportedGenreIds(codes: Collection<String>?, allowInsert: Boolean = true): List<Long> = codes.orEmpty().mapNotNull {
        idOf(it, mUnsupportedGenresHandbook, DBContract.UnsupportedGenreTable.TABLE_NAME, DBContract.UnsupportedGenreTable.COLUMN_NAME_CODE, allowInsert)
    }

    private fun loadNames(handbook: Handbook, query: String) {
        try {
            db.query(query).use { rs ->
                while (rs.next())
                    handbook.add(Handbook.HandbookItem(rs.long(0), rs.text(1).orEmpty()))
            }
        } catch (e: SqlException) {
            log.error("can't read the names", e)
        }
    }

    private fun loadReferencedGenresHandbook(handbook: Handbook) {
        val genres = GenresCollection.getInstance()
        try {
            db.query("SELECT DISTINCT ${DBContract.BookGenreTable.COLUMN_NAME_GENRE} FROM ${DBContract.BookGenreTable.TABLE_NAME}").use { rs ->
                while (rs.next()) {
                    val id = rs.long(0)
                    handbook.add(Handbook.HandbookItem(id, genres.byId(id.toInt())?.name ?: "id=$id"))
                }
            }
        } catch (e: SqlException) {
            log.error("loadReferencedGenresHandbook: $e")
        }
    }

    private fun loadReferencedLanguagesHandbook(handbook: Handbook) {
        try {
            db.query(
                "SELECT DISTINCT ${DBContract.BookTable.COLUMN_NAME_LANGUAGE} FROM ${DBContract.BookTable.TABLE_NAME}" +
                        " WHERE ${DBContract.BookTable.COLUMN_NAME_LANGUAGE} IS NOT NULL" +
                        " ORDER BY ${DBContract.BookTable.COLUMN_NAME_LANGUAGE}"
            ).use { rs ->
                // They have no ids
                while (rs.next())
                    handbook.add(Handbook.HandbookItem(handbook.size.toLong(), rs.text(0).orEmpty()))
            }
        } catch (e: SqlException) {
            log.error("loadReferencedLanguagesHandbook: $e")
        }
    }

    private fun getBookId(bookInfo: BookInfo): Long? {
        if (null != bookInfo.id)
            return bookInfo.id
        var bookId: Long? = null
        val bi = BookInfo(bookInfo)
        if (loadByPathname(bi))
            bookId = bi.id
        return bookId
    }

    private inner class QueryHelper(private val tableName: String) {

        private var fields = ArrayList<String>()
        private var values = ArrayList<Any?>()

        constructor(
            newValue: BookInfo,
            oldValue: BookInfo
        ) : this(DBContract.BookTable.TABLE_NAME) {
            add(
                DBContract.BookTable.COLUMN_NAME_FILEPATH,
                newValue.fileInfo.pathNameWA,
                oldValue.fileInfo.pathNameWA
            )
            add(
                DBContract.BookTable.COLUMN_NAME_DIRECTORY,
                getDirectoryId(newValue.fileInfo.dirPath),
                getDirectoryId(oldValue.fileInfo.dirPath, false)
            )
            add(
                DBContract.BookTable.COLUMN_NAME_FILENAME,
                newValue.fileInfo.fileName,
                oldValue.fileInfo.fileName
            )
            add(DBContract.BookTable.COLUMN_NAME_TITLE, newValue.title, oldValue.title)
            add(
                DBContract.BookTable.COLUMN_NAME_SERIES,
                getSeriesId(newValue.series),
                getSeriesId(oldValue.series, false)
            )
            add(
                DBContract.BookTable.COLUMN_NAME_SERIES_NUMBER,
                newValue.seriesNumber,
                oldValue.seriesNumber
            )
            add(
                DBContract.BookTable.COLUMN_NAME_FORMAT,
                documentFormatToInt(newValue.format),
                documentFormatToInt(oldValue.format),
                true
            )
            add(
                DBContract.BookTable.COLUMN_NAME_FILESIZE,
                newValue.fileInfo.size,
                oldValue.fileInfo.size,
                true
            )
            add(
                DBContract.BookTable.COLUMN_NAME_ARCSIZE,
                newValue.fileInfo.arcSize,
                oldValue.fileInfo.arcSize
            )
            add(
                DBContract.BookTable.COLUMN_NAME_PACKSIZE,
                newValue.fileInfo.packSize,
                oldValue.fileInfo.packSize
            )
            add(
                DBContract.BookTable.COLUMN_NAME_LAST_VISITED_TIME,
                newValue.fileInfo.lastAccessTime,
                oldValue.fileInfo.lastAccessTime
            )
            add(
                DBContract.BookTable.COLUMN_NAME_MODIFICATION_TIME,
                newValue.fileInfo.modificationTime,
                oldValue.fileInfo.modificationTime
            )
            add(DBContract.BookTable.COLUMN_NAME_FLAGS, newValue.flags, oldValue.flags)
            add(DBContract.BookTable.COLUMN_NAME_LANGUAGE, newValue.language, oldValue.language)
            add(
                DBContract.BookTable.COLUMN_NAME_DESCRIPTION,
                newValue.description,
                oldValue.description
            )
            add(
                DBContract.BookTable.COLUMN_NAME_FINGERPRINT,
                newValue.fileInfo.fingerprint,
                oldValue.fileInfo.fingerprint
            )
            add(
                DBContract.BookTable.COLUMN_NAME_FILE_MISSING,
                if (newValue.isFileMissing) 1 else 0,
                if (oldValue.isFileMissing) 1 else 0,
                true
            )
            add(
                DBContract.BookTable.COLUMN_NAME_DOMVERSION,
                newValue.domVersion,
                oldValue.domVersion
            )
            add(
                DBContract.BookTable.COLUMN_NAME_RENDFLAGS,
                newValue.blockRenderingFlags,
                oldValue.blockRenderingFlags
            )
            add(
                DBContract.BookTable.COLUMN_NAME_STATUS,
                readingStatusToInt(newValue.readingStatus),
                readingStatusToInt(oldValue.readingStatus)
            )
            add(DBContract.BookTable.COLUMN_NAME_RATING, newValue.rating, oldValue.rating)
            add(DBContract.BookTable.COLUMN_NAME_EXTRA, newValue.extraData, oldValue.extraData)
            // Who saves a book without having looked into its file doesn't know better
            add(
                DBContract.BookTable.COLUMN_NAME_ENCRYPTION,
                (newValue.encryption ?: oldValue.encryption)?.id,
                oldValue.encryption?.id
            )
        }

        constructor(newValue: Bookmark, oldValue: Bookmark, bookId: Long) : this("bookmark") {
            add(
                DBContract.BookmarkTable.COLUMN_NAME_BOOK,
                bookId,
                if (oldValue.id != null) bookId else null
            )
            add(DBContract.BookmarkTable.COLUMN_NAME_TYPE, newValue.type, oldValue.type)
            add(DBContract.BookmarkTable.COLUMN_NAME_PERCENT, newValue.percent, oldValue.percent)
            add(
                DBContract.BookmarkTable.COLUMN_NAME_TIME_STAMP,
                newValue.timeStamp,
                oldValue.timeStamp
            )
            add(
                DBContract.BookmarkTable.COLUMN_NAME_START_POS,
                newValue.startPos,
                oldValue.startPos
            )
            add(DBContract.BookmarkTable.COLUMN_NAME_END_POS, newValue.endPos, oldValue.endPos)
            add(
                DBContract.BookmarkTable.COLUMN_NAME_TITLE_TEXT,
                newValue.titleText,
                oldValue.titleText
            )
            add(DBContract.BookmarkTable.COLUMN_NAME_POS_TEXT, newValue.posText, oldValue.posText)
            add(
                DBContract.BookmarkTable.COLUMN_NAME_SNIPPET_TEXT,
                newValue.snippetText,
                oldValue.snippetText
            )
            add(
                DBContract.BookmarkTable.COLUMN_NAME_COMMENT_TEXT,
                newValue.commentText,
                oldValue.commentText
            )
            add(
                DBContract.BookmarkTable.COLUMN_NAME_READING_TIME,
                newValue.readingTime,
                oldValue.readingTime
            )
        }

        fun add(fieldName: String, value: Int?, oldValue: Int?, mandatory: Boolean = false): QueryHelper {
            if (mandatory || oldValue != value) {
                fields.add(fieldName)
                values.add(value)
            }
            return this
        }

        fun add(fieldName: String, value: Long?, oldValue: Long?, mandatory: Boolean = false): QueryHelper {
            if (mandatory || oldValue != value) {
                fields.add(fieldName)
                values.add(value)
            }
            return this
        }

        fun add(fieldName: String, value: String?, oldValue: String?): QueryHelper {
            if (oldValue != value) {
                fields.add(fieldName)
                values.add(value)
            }
            return this
        }

        fun add(fieldName: String, value: Double?, oldValue: Double?): QueryHelper {
            if (oldValue != value) {
                fields.add(fieldName)
                values.add(value)
            }
            return this
        }

        fun add(fieldName: String, value: ByteArray?, oldValue: ByteArray?): QueryHelper {
            if (!Utils.byteArrayIsEquals(value, oldValue)) {
                fields.add(fieldName)
                values.add(value)
            }
            return this
        }

        fun insert(): Long? {
            if (fields.isEmpty()) {
                log.verbose("QueryHelper: no fields to insert")
                return null
            }
            return try {
                db.insert(tableName, fields.zip(values).toMap())
            } catch (e: Exception) {
                log.error("insert into $tableName failed, values: $values", e)
                null
            }
        }

        fun update(id: Long?): Boolean {
            if (fields.isEmpty()) {
                log.verbose("QueryHelper: no fields to update")
                return false
            }
            return try {
                db.update(tableName, fields.zip(values).toMap(), "${DBContract.ID}=?", listOf(id))
                true
            } catch (e: Exception) {
                log.error("update of $tableName failed", e)
                false
            }
        }
    }

    /** [column] has this [value], or none if it is null. */
    private fun equal(column: String, value: Any?) =
        if (value == null) SqlCondition("$column IS NULL", emptyList()) else SqlCondition("$column=?", listOf(value))

    private fun loadByPathname(bookInfo: BookInfo): Boolean {
        if (findBookBy(
                bookInfo,
                DBContract.BookTable.COLUMN_NAME_FILEPATH,
                bookInfo.fileInfo.pathNameWA
            )
        ) {
            return true
        }
        if (bookInfo.fileInfo.fingerprint?.isNotEmpty() == true) {
            if (findBookBy(
                    bookInfo,
                    DBContract.BookTable.COLUMN_NAME_FINGERPRINT,
                    bookInfo.fileInfo.fingerprint
                )
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Find book by any specified field value
     * @param resBookInfo BookInfo to write result
     * @param fieldName field name to search
     * @param fieldValue field value
     * @return true if the book is found, false otherwise
     */
    private fun findBookBy(resBookInfo: BookInfo, fieldName: String, fieldValue: Any?): Boolean {
        val condition = equal(fieldName, fieldValue)
        return try {
            db.query("${DBContract.BookTable.SQL_QUERY_ALL} WHERE ${condition.sql}", condition.args).use { rs ->
                rs.next().also { if (it) readBookInfo(resBookInfo, rs) }
            }
        } catch (e: SqlException) {
            log.error("findBookBy() error", e)
            false
        }
    }

    /**
     * Find books by any specified field value
     * @param fieldName field name to search
     * @param fieldValue field value
     * @return books collection if found, null otherwise
     */
    private fun findBooksBy(fieldName: String, fieldValue: Any?): Collection<BookInfo>? {
        val condition = equal(fieldName, fieldValue)
        return loadBooks("findBooksBy", "WHERE ${condition.sql}", condition.args).ifEmpty { null }
    }

    /**
     * Find books by book's metadata
     * @param bookInfo book metadata
     * @return books collection if found, null otherwise
     */
    private fun findBooksByMetadata(bookInfo: BookInfo): Collection<BookInfo>? {
        val conditions = listOf(
            equal(DBContract.BookTable.COLUMN_NAME_TITLE, bookInfo.title),
            equal(DBContract.BookTable.COLUMN_NAME_SERIES, bookInfo.series),
            equal(DBContract.BookTable.COLUMN_NAME_SERIES_NUMBER, bookInfo.seriesNumber),
            equal(DBContract.BookTable.COLUMN_NAME_FORMAT, documentFormatToInt(bookInfo.format)),
            equal(DBContract.BookTable.COLUMN_NAME_FILESIZE, bookInfo.fileInfo.size),
            equal(DBContract.BookTable.COLUMN_NAME_LANGUAGE, bookInfo.language),
            equal(DBContract.BookTable.COLUMN_NAME_DESCRIPTION, bookInfo.description),
        )
        // TODO: authors, keywords, genresIds
        return loadBooks(
            "findBooksByMetadata", "WHERE " + conditions.joinToString(" AND ") { it.sql }, conditions.flatMap { it.args }
        ).ifEmpty { null }
    }

    private fun findBookmarkBy(bm: Bookmark, condition: String): Boolean {
        var found = false
        try {
            db.query("${DBContract.BookmarkTable.SQL_QUERY_ALL} WHERE $condition")
                .use { rs ->
                    if (rs.next()) {
                        readBookmark(bm, rs)
                        found = true
                    }
                }
        } catch (e: SqlException) {
            log.error("findBookmarkBy() error", e)
        }
        return found
    }

    private fun loadBookmarks(bookInfo: BookInfo): Boolean {
        if (bookInfo.id == null)
            return false // unknown book id
        val bookmarks: ArrayList<Bookmark> = ArrayList()
        if (loadBookmarks(
                bookmarks,
                "${DBContract.BookmarkTable.COLUMN_NAME_BOOK}=${bookInfo.id} ORDER BY" +
                        " ${DBContract.BookmarkTable.COLUMN_NAME_PERCENT}, ${DBContract.BookmarkTable.COLUMN_NAME_TYPE}"
            )
        ) {
            bookInfo.setBookmarks(bookmarks)
            return true
        }
        return false
    }

    private fun loadBookmarksHash(bookInfo: BookInfo): HashMap<String, Bookmark> {
        val map: HashMap<String, Bookmark> = HashMap()
        if (bookInfo.id != null) {
            val bookmarks: ArrayList<Bookmark> = ArrayList()
            if (loadBookmarks(
                    bookmarks,
                    "${DBContract.BookmarkTable.COLUMN_NAME_BOOK}=${bookInfo.id} ORDER BY" +
                            " ${DBContract.BookmarkTable.COLUMN_NAME_TYPE}, ${DBContract.BookmarkTable.COLUMN_NAME_PERCENT}"
                )
            ) {
                for (bm in bookmarks) {
                    // delete non-unique bookmarks
                    val key = bm.uniqueKey
                    if (!map.containsKey(key)) {
                        map[key] = bm
                    } else {
                        log.warn("Removing non-unique bookmark " + bm + " for " + bookInfo.fileInfo.pathNameWA)
                        deleteBookmark(bm)
                    }
                }
            }
        }
        return map
    }

    private fun saveMainBookInfo(bookInfo: BookInfo): Boolean {
        try {
            var authorsChanged = true
            var keywordsChanged = true
            var genresChanged = true
            var unsupportedGenresChanged = true
            val fileInfo = bookInfo.fileInfo
            val oldValue = BookInfo()
            val isStoredBookUnknownToCaller = null == bookInfo.id

            var found = false
            if (null != bookInfo.id) {
                if (findBookBy(
                        oldValue,
                        "${DBContract.BookTable.TABLE_NAME}.${DBContract.ID}",
                        bookInfo.id
                    )
                )
                    found = true
            }
            if (!found && fileInfo.fingerprint?.isNotEmpty() == true) {
                if (findBookBy(
                        oldValue,
                        DBContract.BookTable.COLUMN_NAME_FINGERPRINT,
                        fileInfo.fingerprint
                    )
                ) {
                    found = true
                }
            }
            // There is no need to use findBooksBy() here as there is a chance of overwriting an existing entry
            if (!found && fileInfo.pathNameWA?.isNotEmpty() == true) {
                if (findBookBy(
                        oldValue,
                        DBContract.BookTable.COLUMN_NAME_FILEPATH,
                        fileInfo.pathNameWA
                    )
                )
                    found = true
            }
            if (found) {
                // found, updating
                if (null == bookInfo.id && null != oldValue.id)
                    bookInfo.id = oldValue.id
                if (!isStoredBookUnknownToCaller) keepLeftAddress(bookInfo, oldValue)
                // Somebody has loaded the book before it was completed
                if (fileInfo.fingerprint.isNullOrEmpty() && fileInfo.pathNameWA == oldValue.fileInfo.pathNameWA) fileInfo.fingerprint = oldValue.fileInfo.fingerprint
                // Nobody knew yet that this file is the book that was found
                if (fileInfo.pathNameWA != oldValue.fileInfo.pathNameWA) db.delete(
                    DBContract.BookTable.TABLE_NAME, "${DBContract.BookTable.COLUMN_NAME_FILEPATH}=? AND ${DBContract.ID}!=? AND $IS_ONLY_LISTED",
                    listOf(fileInfo.pathNameWA, oldValue.id)
                )
                if (isStoredBookUnknownToCaller) {
                    log.debug("book is already stored, preserving reading data: '${fileInfo.pathNameWA}'")
                    loadBookmarks(oldValue)
                    keepReadingData(bookInfo, oldValue)
                }
                if (bookInfo != oldValue) {
                    log.debug("updating book '${fileInfo.pathNameWA}'")
                    val h = QueryHelper(bookInfo, oldValue)
                    h.update(bookInfo.id)
                }
                authorsChanged = bookInfo.authors != oldValue.authors
                keywordsChanged = bookInfo.keywords != oldValue.keywords
                genresChanged = bookInfo.genresIds != oldValue.genresIds
                unsupportedGenresChanged = bookInfo.unsupportedGenres != oldValue.unsupportedGenres
            } else {
                // inserting
                log.debug("inserting new file '${fileInfo.pathNameWA}'")
                val h = QueryHelper(bookInfo, BookInfo())
                bookInfo.id = h.insert()
                authorsChanged = true
                keywordsChanged = true
                genresChanged = true
                unsupportedGenresChanged = true
            }
            bookInfo.id?.let { bookId ->
                if (authorsChanged) saveLinks(
                    bookId, DBContract.BookAuthorTable.TABLE_NAME, DBContract.BookAuthorTable.COLUMN_NAME_BOOK, DBContract.BookAuthorTable.COLUMN_NAME_AUTHOR,
                    getAuthorIds(bookInfo.authors), getAuthorIds(oldValue.authors, false)
                )
                if (keywordsChanged) saveLinks(
                    bookId, DBContract.BookKeywordTable.TABLE_NAME, DBContract.BookKeywordTable.COLUMN_NAME_BOOK, DBContract.BookKeywordTable.COLUMN_NAME_KEYWORD,
                    getKeywordIds(bookInfo.keywords), getKeywordIds(oldValue.keywords, false)
                )
                if (genresChanged) saveLinks(
                    bookId, DBContract.BookGenreTable.TABLE_NAME, DBContract.BookGenreTable.COLUMN_NAME_BOOK, DBContract.BookGenreTable.COLUMN_NAME_GENRE,
                    bookInfo.genresIds.orEmpty(), oldValue.genresIds.orEmpty()
                )
                if (unsupportedGenresChanged) saveLinks(
                    bookId, DBContract.BookUnsupportedGenreTable.TABLE_NAME, DBContract.BookUnsupportedGenreTable.COLUMN_NAME_BOOK, DBContract.BookUnsupportedGenreTable.COLUMN_NAME_UNSUPPORTED_GENRE,
                    getUnsupportedGenreIds(bookInfo.unsupportedGenres), getUnsupportedGenreIds(oldValue.unsupportedGenres, false)
                )
                return true
            }
        } catch (e: SqlException) {
            log.error("error while writing to DB", e)
        }
        return false
    }

    /** Somebody has loaded the book, and then the user has chosen another library folder. That must not bring it back. */
    private fun keepLeftAddress(bookInfo: BookInfo, stored: BookInfo) {
        val left = stored.fileInfo.address?.place as? BookAddress.Place.Left ?: return
        val path = bookInfo.fileInfo.pathNameWA ?: return
        if (left.before != "${stored.id}:$path") return
        bookInfo.fileInfo.address = stored.fileInfo.address
        bookInfo.isFileMissing = true
    }

    /**
     * Fill in everything the reader has stored about the book and the new record does not have.
     * Bookmarks missing in the saved record are deleted, so they must be carried over too.
     */
    private fun keepReadingData(bookInfo: BookInfo, stored: BookInfo) {
        if (0 == bookInfo.rating)
            bookInfo.rating = stored.rating
        if (BookInfo.ReadingStatus.NONE == bookInfo.readingStatus)
            bookInfo.readingStatus = stored.readingStatus
        if (null == bookInfo.extraData)
            bookInfo.extraData = stored.extraData
        if (0 == bookInfo.flags)
            bookInfo.flags = stored.flags
        if (0 == bookInfo.domVersion)
            bookInfo.domVersion = stored.domVersion
        if (0 == bookInfo.blockRenderingFlags)
            bookInfo.blockRenderingFlags = stored.blockRenderingFlags
        if (bookInfo.fileInfo.lastAccessTime < stored.fileInfo.lastAccessTime)
            bookInfo.fileInfo.lastAccessTime = stored.fileInfo.lastAccessTime
        if (null == bookInfo.lastPosition)
            stored.lastPosition?.let { bookInfo.setLastPosition(Bookmark(it)) }
        for (i in 0 until stored.bookmarkCount)
            bookInfo.addBookmark(Bookmark(stored.getBookmark(i)))
        bookInfo.keepEditsOf(stored)
    }

    private fun saveBookmark(bookId: Long, bm: Bookmark): Boolean {
        log.debug("saving bookmark id=${bm.id}, bookId=$bookId, pos=${bm.startPos}")
        var oldValue = Bookmark()
        if (bm.id != null) {
            // update
            oldValue.id = bm.id
            if (findBookmarkBy(
                    oldValue,
                    "${DBContract.BookmarkTable.COLUMN_NAME_BOOK}=$bookId AND ${DBContract.ID}=${bm.id}"
                )
            ) {
                // found, updating
                val h = QueryHelper(bm, oldValue, bookId)
                h.update(bm.id)
            } else {
                oldValue = Bookmark()
                val h = QueryHelper(bm, oldValue, bookId)
                bm.id = h.insert()
            }
        } else {
            val h = QueryHelper(bm, oldValue, bookId)
            bm.id = h.insert()
        }
        return true
    }

    private fun deleteBookmark(bm: Bookmark): Boolean {
        return try {
            db.delete(DBContract.BookmarkTable.TABLE_NAME, "${DBContract.ID}=?", listOf(bm.id))
            true
        } catch (e: SqlException) {
            false
        }
    }

    /**
     * Load bookmarks of many books with a single query instead of one query per book.
     */
    private fun loadBookmarksOfAll(books: Collection<BookInfo>) {
        if (books.size < BULK_BOOKMARKS_THRESHOLD) {
            for (bi in books)
                loadBookmarks(bi)
            return
        }
        val bookmarks = HashMap<Long, ArrayList<Bookmark>>()
        try {
            db.query(
                "${DBContract.BookmarkTable.SQL_QUERY_ALL} ORDER BY" +
                        " ${DBContract.BookmarkTable.COLUMN_NAME_PERCENT}," +
                        " ${DBContract.BookmarkTable.COLUMN_NAME_TYPE}"
            ).use { rs ->
                while (rs.next()) {
                    val bm = Bookmark()
                    readBookmark(bm, rs)
                    bookmarks.getOrPut(rs.long(1)) { ArrayList() }.add(bm)
                }
            }
        } catch (e: SqlException) {
            log.error("loadBookmarksOfAll() error", e)
        }
        for (bi in books)
            bookmarks[bi.id]?.let { bi.setBookmarks(it) }
    }

    private fun loadBookmarks(list: ArrayList<Bookmark>, condition: String): Boolean {
        var found = false
        try {
            db.query("${DBContract.BookmarkTable.SQL_QUERY_ALL} WHERE $condition")
                .use { rs ->
                    while (rs.next()) {
                        val bm = Bookmark()
                        readBookmark(bm, rs)
                        list.add(bm)
                        found = true
                    }
                }
        } catch (e: SqlException) {
            log.error("loadBookmarks() error", e)
        }
        return found
    }

    /** Which rows of another table belong to a book. */
    private fun <T> saveLinks(
        bookId: Long, table: String, bookColumn: String, column: String, ids: Collection<T>, oldIds: Collection<T>
    ) {
        for (id in ids.toSet() - oldIds.toSet())
            db.insert(table, mapOf(bookColumn to bookId, column to id), OnConflict.IGNORE)
        for (id in oldIds.toSet() - ids.toSet())
            db.delete(table, "$bookColumn=? AND $column=?", listOf(bookId, id))
    }

    /**
     * Load all books with reading information (status, rating, progress or bookmarks)
     * @return collection of books with reading info
     */
    fun loadAllReadingInfo(): Collection<BookInfo>? {
        val books = loadBooks(
            "loadAllReadingInfo",
            "WHERE ${DBContract.BookTable.COLUMN_NAME_STATUS} > 0 " +
                    "OR ${DBContract.BookTable.COLUMN_NAME_RATING} > 0 " +
                    "OR EXISTS (SELECT 1 FROM ${DBContract.BookmarkTable.TABLE_NAME} B " +
                    "WHERE B.${DBContract.BookmarkTable.COLUMN_NAME_BOOK} = ${DBContract.BookTable.TABLE_NAME}.${DBContract.ID})"
        )
        loadBookmarksOfAll(books)
        return books.ifEmpty { null }
    }

    /**
     * Restore reading information for multiple books.
     * Searches existing books by fingerprint and updates them,
     * or creates a placeholder record if book is not found.
     * @param books collection of books with reading info to restore
     * @param mergeMode if true, merge imported bookmarks with existing ones
     *                  instead of replacing them. Existing bookmarks not present
     *                  in the import are preserved.
     * @return true if at least one book was restored
     */
    fun restoreReadingInfo(
        books: Collection<BookInfo>,
        mergeMode: Boolean = false,
        sessions: Collection<ReadingHistoryEntry> = emptyList()
    ): Boolean {
        val successCount = try {
            db.transaction {
                val restored = books.sumOf { restoreBook(it, mergeMode) }
                restoreReadingSessions(sessions)
                commit()
                restored
            }
        } catch (e: Exception) {
            log.error("restoreReadingInfo() failed", e)
            0
        }
        if (books.isNotEmpty() && successCount == 0) loadHandbooks()
        return successCount > 0
    }

    /** @return how many books of the library have got the data of this one */
    private fun restoreBook(book: BookInfo, mergeMode: Boolean): Int {
        val fingerprint = book.fileInfo.fingerprint
        if (fingerprint.isNullOrEmpty()) return 0
        val existingList = findBooksByFingerprint(fingerprint)
        if (existingList.isNullOrEmpty()) {
            val placeholder = BookInfo(book)
            placeholder.id = null
            placeholder.fileInfo.isRestoredPlaceholder = true
            placeholder.fileInfo.address = BookAddress(BookAddress.Place.Nowhere(fingerprint))
            placeholder.fileInfo.dirPath = null
            return if (saveBookInfo(placeholder)) 1 else 0
        }
        return existingList.count { existing ->
            existing.readingStatus = book.readingStatus
            existing.rating = book.rating
            restoreDescription(existing, book)
            if (mergeMode) {
                mergeBookmarks(existing, book)
            } else {
                existing.setBookmarks(book.allBookmarks)
            }
            saveBookInfo(existing)
        }
    }

    /** What the user may have edited comes from [imported]; an export can also be made without it. */
    private fun restoreDescription(existing: BookInfo, imported: BookInfo) {
        if (!imported.title.isNullOrBlank())
            existing.title = imported.title
        if (!imported.authors.isNullOrEmpty())
            existing.authors = imported.authors
        if (!imported.series.isNullOrBlank()) {
            existing.series = imported.series
            existing.seriesNumber = imported.seriesNumber
        }
        if (existing.language.isNullOrBlank())
            existing.language = imported.language
        if (existing.description.isNullOrBlank())
            existing.description = imported.description
    }

    /** Adds the sessions that are not known yet, or extends ones that grew longer. */
    private fun restoreReadingSessions(sessions: Collection<ReadingHistoryEntry>) {
        if (sessions.isEmpty())
            return
        val known = loadGlobalReadingHistory().associateByTo(HashMap()) { it.bookId to it.startTime }
        var added = 0
        for ((fingerprint, ofBook) in sessions.groupBy { it.fingerprint }) {
            val bookId = findBooksByFingerprint(fingerprint)?.firstOrNull()?.id
            if (bookId == null) {
                log.warn("no book for ${ofBook.size} reading sessions")
                continue
            }
            for (session in ofBook) {
                val key = bookId to session.startTime
                val here = known[key]
                if (here != null && session.duration <= here.duration && session.wordsTime <= here.wordsTime) continue
                val isPaceNewer = session.wordsTime > (here?.wordsTime ?: 0L)
                val longest = ReadingSession(
                    bookId = bookId, startTime = session.startTime, duration = maxOf(session.duration, here?.duration ?: 0L),
                    words = if (isPaceNewer) session.words else here?.words ?: 0,
                    wordsTime = if (isPaceNewer) session.wordsTime else here?.wordsTime ?: 0L,
                )
                if (saveReadingSession(longest)) {
                    known[key] = longest
                    added++
                }
            }
        }
        log.info("restored $added of ${sessions.size} reading sessions")
    }

    /**
     * Merge bookmarks from imported book into existing book.
     * - Imported bookmarks overwrite existing ones with the same uniqueKey
     * - Existing bookmarks not in the import are preserved
     * - For TYPE_LAST_POSITION, keeps the one with higher readingTime/percent
     */
    private fun mergeBookmarks(existing: BookInfo, imported: BookInfo) {
        val existingBookmarks = existing.allBookmarks
        val importedBookmarks = imported.allBookmarks

        val existingByKey = HashMap<String, Bookmark>()
        for (bm in existingBookmarks) {
            existingByKey[bm.uniqueKey] = bm
        }

        val merged = ArrayList<Bookmark>()
        val processedKeys = HashSet<String>()

        for (importedBm in importedBookmarks) {
            val key = importedBm.uniqueKey
            processedKeys.add(key)
            val existingBm = existingByKey[key]
            if (existingBm != null) {
                if (key == "l") {
                    // For last position, keep the one with more progress
                    val importedTime = importedBm.readingTime
                    val existingTime = existingBm.readingTime
                    val importedPct = importedBm.percent
                    val existingPct = existingBm.percent
                    if (importedTime > existingTime || (importedTime == existingTime && importedPct >= existingPct)) {
                        merged.add(importedBm)
                    } else {
                        merged.add(existingBm)
                    }
                } else {
                    // For other bookmarks, imported wins
                    merged.add(importedBm)
                }
            } else {
                // New bookmark from import
                merged.add(importedBm)
            }
        }

        // Keep existing bookmarks not present in the import
        for (existingBm in existingBookmarks) {
            val key = existingBm.uniqueKey
            if (!processedKeys.contains(key)) {
                merged.add(existingBm)
            }
        }

        existing.setBookmarks(merged)
    }

    private fun readBookInfo(bookInfo: BookInfo, rs: SqlRows) {
        val fileInfo = bookInfo.fileInfo
        bookInfo.id = rs.long(0)
        val filePath = rs.text(1)
        fileInfo.dirPath = rs.text(2)
        fileInfo.fileName = rs.text(3)
        bookInfo.title = rs.text(4)
        val authorsRead = rs.text(5)
        val keywordsRead = rs.text(6)
        val genresRead = rs.text(7)
        val unsupportedGenresRead = rs.text(8)
        bookInfo.series = rs.text(9)
        bookInfo.seriesNumber = rs.intOrNull(10)
        bookInfo.format = DocumentFormat.byId(rs.int(11))
        fileInfo.size = rs.long(12)
        fileInfo.arcSize = rs.long(13)
        fileInfo.packSize = rs.long(14)
        fileInfo.lastAccessTime = rs.long(15)
        fileInfo.modificationTime = rs.long(16)
        bookInfo.flags = rs.int(17)
        bookInfo.language = rs.text(18)
        bookInfo.description = htmlToPlainText(rs.text(19), platform::textOfHtml)
        fileInfo.fingerprint = rs.text(20)
        bookInfo.isFileMissing = rs.int(21) != 0
        bookInfo.domVersion = rs.intOrNull(22) ?: ReaderEngines.active.defaultRenderingMode.domVersion
        bookInfo.blockRenderingFlags = rs.intOrNull(23) ?: ReaderEngines.active.defaultRenderingMode.blockRenderingFlags
        bookInfo.readingStatus = BookInfo.ReadingStatus.byOrdinal(rs.int(24))
        bookInfo.rating = rs.int(25)
        bookInfo.extraData = rs.blob(26)
        bookInfo.encryption = BookEncryption.byId(rs.intOrNull(27))

        fileInfo.address = BookAddress.parse(filePath.orEmpty())

        bookInfo.authors = namesIn(authorsRead)
        bookInfo.keywords = namesIn(keywordsRead)
        bookInfo.genresIds = genresRead?.split("|")?.mapNotNullTo(HashSet()) { it.toIntOrNull() }
        bookInfo.unsupportedGenres = namesIn(unsupportedGenresRead)
    }

    private fun namesIn(list: String?): Set<String>? = list?.split("|")?.filterTo(HashSet()) { it.isNotEmpty() }

    private fun readBookmark(bookmark: Bookmark, rs: SqlRows) {
        bookmark.id = rs.long(0)
        bookmark.type = rs.int(2)
        bookmark.percent = rs.int(3)
        bookmark.timeStamp = rs.long(4)
        bookmark.startPos = rs.text(5)
        bookmark.endPos = rs.text(6)
        bookmark.titleText = rs.text(7)
        bookmark.posText = rs.text(8)
        bookmark.snippetText = rs.text(9)
        bookmark.setCommentText(rs.text(10))
        bookmark.readingTime = rs.long(11)
    }

    /** Adds a session, or replaces the one of the same book with the same start: it grows while the user reads. */
    fun saveReadingSession(session: ReadingSession): Boolean = try {
        db.transaction {
            with(DBContract.ReadingSessionTable) {
                val updated = db.update(
                    TABLE_NAME, mapOf(COLUMN_NAME_DURATION to session.duration),
                    "$COLUMN_NAME_BOOK_ID=? AND $COLUMN_NAME_START_TIME=?", listOf(session.bookId, session.startTime)
                )
                if (updated == 0) db.insert(
                    TABLE_NAME,
                    mapOf(COLUMN_NAME_BOOK_ID to session.bookId, COLUMN_NAME_START_TIME to session.startTime, COLUMN_NAME_DURATION to session.duration)
                )
            }
            if (session.wordsTime > 0) with(DBContract.ReadingPaceTable) {
                db.insert(
                    TABLE_NAME,
                    mapOf(
                        COLUMN_NAME_BOOK_ID to session.bookId, COLUMN_NAME_START_TIME to session.startTime,
                        COLUMN_NAME_WORDS to session.words, COLUMN_NAME_WORDS_TIME to session.wordsTime
                    ),
                    OnConflict.REPLACE
                )
            }
            commit()
        }
        true
    } catch (e: Exception) {
        log.error("saveReadingSession() failed", e)
        false
    }

    fun loadGlobalReadingHistory(): List<ReadingSession> = loadReadingSessions("1")

    /** The newest first. */
    private fun loadReadingSessions(where: String, vararg args: Any?): List<ReadingSession> = try {
        val pace = DBContract.ReadingPaceTable
        with(DBContract.ReadingSessionTable) {
            db.query(
                "SELECT s.${DBContract.ID}, s.$COLUMN_NAME_BOOK_ID, s.$COLUMN_NAME_START_TIME, s.$COLUMN_NAME_DURATION," +
                        " p.${pace.COLUMN_NAME_WORDS}, p.${pace.COLUMN_NAME_WORDS_TIME}" +
                        " FROM $TABLE_NAME s LEFT JOIN ${pace.TABLE_NAME} p" +
                        " ON p.${pace.COLUMN_NAME_BOOK_ID}=s.$COLUMN_NAME_BOOK_ID AND p.${pace.COLUMN_NAME_START_TIME}=s.$COLUMN_NAME_START_TIME" +
                        " WHERE $where ORDER BY s.$COLUMN_NAME_START_TIME DESC",
                args.toList()
            ).use { rs ->
                buildList {
                    while (rs.next()) add(
                        ReadingSession(
                            id = rs.long(0), bookId = rs.long(1), startTime = rs.long(2), duration = rs.long(3),
                            words = rs.intOrNull(4) ?: 0, wordsTime = rs.longOrNull(5) ?: 0L
                        )
                    )
                }
            }
        }
    } catch (e: Exception) {
        log.error("loadReadingSessions() failed", e)
        emptyList()
    }

    fun deleteReadingSessionsByBookAndDay(bookId: Long, dayStart: Long, dayEnd: Long): Boolean {
        var res = false
        try {
            with(DBContract.ReadingSessionTable) {
                // Both tables have the same names for these columns
                for (table in listOf(TABLE_NAME, DBContract.ReadingPaceTable.TABLE_NAME)) db.delete(
                    table, "$COLUMN_NAME_BOOK_ID = ? AND $COLUMN_NAME_START_TIME >= ? AND $COLUMN_NAME_START_TIME < ?",
                    listOf(bookId, dayStart, dayEnd)
                )
            }
            res = true
        } catch (e: Exception) {
            log.error("deleteReadingSessionsByBookAndDay() failed", e)
        }
        return res
    }

    fun loadBookReadingHistory(bookId: Long): List<ReadingSession> =
        loadReadingSessions("s.${DBContract.ReadingSessionTable.COLUMN_NAME_BOOK_ID}=?", bookId)

    fun saveAudiobooks(audiobooks: Collection<AudiobookInfo>): Boolean = try {
        db.transaction {
            for (audiobook in audiobooks) {
                val seriesId = audiobook.series?.let { saveAudioSeries(it) }
                val audiobookId = saveAudiobook(audiobook, seriesId)
                if (audiobookId != null) {
                    saveAudioChapters(audiobookId, audiobook.chapters)
                    audiobook.progress?.let { saveAudiobookProgress(it.copy(audiobookId = audiobookId)) }
                }
            }
            commit()
        }
        true
    } catch (e: Exception) {
        log.error("saveAudiobooks() failed", e)
        false
    } finally {
        invalidateAudiobookCache()
    }

    fun loadAudiobooks(): List<AudiobookInfo> {
        mAudiobookCache?.let { return it }
        val audiobooks = mutableListOf<AudiobookInfo>()
        val seriesMap = mutableMapOf<Long, AudioSeries>()
        try {
            db.query(
                "SELECT ${DBContract.ID}, ${DBContract.AudioSeriesTable.COLUMN_NAME_ROOT_PATH}, ${DBContract.AudioSeriesTable.COLUMN_NAME_NAME}, ${DBContract.AudioSeriesTable.COLUMN_NAME_DISPLAY_NAME}, ${DBContract.AudioSeriesTable.COLUMN_NAME_SCANNER_DISPLAY_NAME}, ${DBContract.AudioSeriesTable.COLUMN_NAME_LAST_SCAN_TIME} FROM ${DBContract.AudioSeriesTable.TABLE_NAME}"
            ).use { cursor ->
                val idCol = cursor.column(DBContract.ID)
                val rootPathCol = cursor.column(DBContract.AudioSeriesTable.COLUMN_NAME_ROOT_PATH)
                val nameCol = cursor.column(DBContract.AudioSeriesTable.COLUMN_NAME_NAME)
                val displayNameCol = cursor.column(DBContract.AudioSeriesTable.COLUMN_NAME_DISPLAY_NAME)
                val scannerDisplayNameCol = cursor.column(DBContract.AudioSeriesTable.COLUMN_NAME_SCANNER_DISPLAY_NAME)
                val lastScanCol = cursor.column(DBContract.AudioSeriesTable.COLUMN_NAME_LAST_SCAN_TIME)
                while (cursor.next()) {
                    val series = AudioSeries(
                        id = cursor.long(idCol),
                        rootPath = cursor.text(rootPathCol).orEmpty(),
                        name = cursor.text(nameCol).orEmpty(),
                        displayName = cursor.text(displayNameCol),
                        scannerDisplayName = cursor.text(scannerDisplayNameCol),
                        lastScanTime = cursor.long(lastScanCol)
                    )
                    seriesMap[series.id!!] = series
                }
            }

            db.query(
                "SELECT ${DBContract.ID}, ${DBContract.AudiobookTable.COLUMN_NAME_FOLDER_PATH}, ${DBContract.AudiobookTable.COLUMN_NAME_FOLDER_NAME}, ${DBContract.AudiobookTable.COLUMN_NAME_TITLE}, ${DBContract.AudiobookTable.COLUMN_NAME_DESCRIPTION}, ${DBContract.AudiobookTable.COLUMN_NAME_COVER_URI}, ${DBContract.AudiobookTable.COLUMN_NAME_SCANNER_TITLE}, ${DBContract.AudiobookTable.COLUMN_NAME_SCANNER_DESCRIPTION}, ${DBContract.AudiobookTable.COLUMN_NAME_SCANNER_COVER_URI}, ${DBContract.AudiobookTable.COLUMN_NAME_SERIES}, ${DBContract.AudiobookTable.COLUMN_NAME_ARTIST}, ${DBContract.AudiobookTable.COLUMN_NAME_SCANNER_ARTIST}, ${DBContract.AudiobookTable.COLUMN_NAME_ALBUM}, ${DBContract.AudiobookTable.COLUMN_NAME_SCANNER_ALBUM}, ${DBContract.AudiobookTable.COLUMN_NAME_TOTAL_DURATION_MS}, ${DBContract.AudiobookTable.COLUMN_NAME_LAST_SCAN_TIME} FROM ${DBContract.AudiobookTable.TABLE_NAME} ORDER BY ${DBContract.AudiobookTable.COLUMN_NAME_TITLE} COLLATE NOCASE"
            ).use { cursor ->
                val idCol = cursor.column(DBContract.ID)
                val folderPathCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_FOLDER_PATH)
                val folderNameCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_FOLDER_NAME)
                val titleCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_TITLE)
                val descriptionCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_DESCRIPTION)
                val coverUriCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_COVER_URI)
                val scannerTitleCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_SCANNER_TITLE)
                val scannerDescriptionCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_SCANNER_DESCRIPTION)
                val scannerCoverUriCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_SCANNER_COVER_URI)
                val seriesCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_SERIES)
                val artistCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_ARTIST)
                val scannerArtistCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_SCANNER_ARTIST)
                val albumCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_ALBUM)
                val scannerAlbumCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_SCANNER_ALBUM)
                val totalDurationCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_TOTAL_DURATION_MS)
                val lastScanCol = cursor.column(DBContract.AudiobookTable.COLUMN_NAME_LAST_SCAN_TIME)
                while (cursor.next()) {
                    val audiobookId = cursor.long(idCol)
                    val seriesId = cursor.longOrNull(seriesCol)
                    val audiobookSeries = seriesId?.let { seriesMap[it] }
                    val audiobook = AudiobookInfo(
                        id = audiobookId,
                        folderPath = cursor.text(folderPathCol).orEmpty(),
                        folderName = cursor.text(folderNameCol).orEmpty(),
                        title = cursor.text(titleCol).orEmpty(),
                        scannerTitle = cursor.text(scannerTitleCol),
                        description = htmlToPlainText(cursor.text(descriptionCol), platform::textOfHtml),
                        scannerDescription = htmlToPlainText(cursor.text(scannerDescriptionCol), platform::textOfHtml),
                        coverUri = cursor.text(coverUriCol),
                        scannerCoverUri = cursor.text(scannerCoverUriCol),
                        series = audiobookSeries,
                        scannerSeries = audiobookSeries?.copy(displayName = audiobookSeries.scannerDisplayName),
                        artist = cursor.text(artistCol),
                        scannerArtist = cursor.text(scannerArtistCol),
                        album = cursor.text(albumCol),
                        scannerAlbum = cursor.text(scannerAlbumCol),
                        totalDurationMs = cursor.long(totalDurationCol),
                        chapters = loadAudioChapters(audiobookId),
                        progress = loadAudiobookProgress(audiobookId),
                        lastScanTime = cursor.long(lastScanCol)
                    )
                    audiobooks.add(audiobook)
                }
            }
        } catch (e: Exception) {
            log.error("loadAudiobooks() failed", e)
        }
        cacheAudiobooks(audiobooks)
        return audiobooks
    }

    fun loadAudiobookById(audiobookId: Long): AudiobookInfo? {
        mAudiobookCacheById[audiobookId]?.let { return it }
        return loadAudiobooks().firstOrNull { it.id == audiobookId }
    }

    fun saveAudiobookProgress(progress: AudiobookProgress): Boolean {
        try {
            val cv = mapOf(
                DBContract.AudiobookProgressTable.COLUMN_NAME_AUDIOBOOK to progress.audiobookId,
                DBContract.AudiobookProgressTable.COLUMN_NAME_CHAPTER_INDEX to progress.chapterIndex,
                DBContract.AudiobookProgressTable.COLUMN_NAME_POSITION_MS to progress.positionMs,
                DBContract.AudiobookProgressTable.COLUMN_NAME_UPDATED_AT to progress.updatedAt,
            )
            db.insert(DBContract.AudiobookProgressTable.TABLE_NAME, cv, OnConflict.REPLACE)
            invalidateAudiobookCache()
            return true
        } catch (e: Exception) {
            log.error("saveAudiobookProgress() failed", e)
        }
        return false
    }

    fun loadAudiobookProgress(audiobookId: Long): AudiobookProgress? {
        mAudiobookCacheById[audiobookId]?.progress?.let { return it }
        return try {
            with(DBContract.AudiobookProgressTable) {
                db.query(
                    "SELECT $COLUMN_NAME_CHAPTER_INDEX, $COLUMN_NAME_POSITION_MS, $COLUMN_NAME_UPDATED_AT" +
                            " FROM $TABLE_NAME WHERE $COLUMN_NAME_AUDIOBOOK=?",
                    listOf(audiobookId)
                ).use { rs -> if (rs.next()) AudiobookProgress(audiobookId, rs.int(0), rs.long(1), rs.long(2)) else null }
            }
        } catch (e: Exception) {
            log.error("loadAudiobookProgress() failed", e)
            null
        }
    }

    fun saveAudiobookSeries(series: AudioSeries): Long? {
        val result = saveAudioSeries(series)
        if (result != null) invalidateAudiobookCache()
        return result
    }

    private fun saveAudioSeries(series: AudioSeries): Long? {
        try {
            val existing = findAudioSeriesId(series.rootPath)
            val cv = mapOf(
                DBContract.AudioSeriesTable.COLUMN_NAME_ROOT_PATH to series.rootPath,
                DBContract.AudioSeriesTable.COLUMN_NAME_NAME to series.name,
                DBContract.AudioSeriesTable.COLUMN_NAME_DISPLAY_NAME to series.displayName,
                DBContract.AudioSeriesTable.COLUMN_NAME_SCANNER_DISPLAY_NAME to series.scannerDisplayName,
                DBContract.AudioSeriesTable.COLUMN_NAME_LAST_SCAN_TIME to series.lastScanTime,
            )
            return if (existing == null) {
                db.insert(DBContract.AudioSeriesTable.TABLE_NAME, cv)
            } else {
                db.update(DBContract.AudioSeriesTable.TABLE_NAME, cv, "${DBContract.ID} = ?", listOf(existing))
                existing
            }
        } catch (e: Exception) {
            log.error("saveAudioSeries() failed", e)
        }
        return null
    }

    private fun saveAudiobook(audiobook: AudiobookInfo, seriesId: Long?): Long? {
        try {
            val existing = findAudiobookId(audiobook.folderPath)
            val cv = mapOf(
                DBContract.AudiobookTable.COLUMN_NAME_FOLDER_PATH to audiobook.folderPath,
                DBContract.AudiobookTable.COLUMN_NAME_FOLDER_NAME to audiobook.folderName,
                DBContract.AudiobookTable.COLUMN_NAME_TITLE to audiobook.title,
                DBContract.AudiobookTable.COLUMN_NAME_DESCRIPTION to audiobook.description,
                DBContract.AudiobookTable.COLUMN_NAME_COVER_URI to audiobook.coverUri,
                DBContract.AudiobookTable.COLUMN_NAME_SCANNER_TITLE to audiobook.scannerTitle,
                DBContract.AudiobookTable.COLUMN_NAME_SCANNER_DESCRIPTION to audiobook.scannerDescription,
                DBContract.AudiobookTable.COLUMN_NAME_SCANNER_COVER_URI to audiobook.scannerCoverUri,
                DBContract.AudiobookTable.COLUMN_NAME_SERIES to seriesId,
                DBContract.AudiobookTable.COLUMN_NAME_ARTIST to audiobook.artist,
                DBContract.AudiobookTable.COLUMN_NAME_SCANNER_ARTIST to audiobook.scannerArtist,
                DBContract.AudiobookTable.COLUMN_NAME_ALBUM to audiobook.album,
                DBContract.AudiobookTable.COLUMN_NAME_SCANNER_ALBUM to audiobook.scannerAlbum,
                DBContract.AudiobookTable.COLUMN_NAME_TOTAL_DURATION_MS to audiobook.totalDurationMs,
                DBContract.AudiobookTable.COLUMN_NAME_LAST_SCAN_TIME to audiobook.lastScanTime,
            )
            return if (existing == null) {
                db.insert(DBContract.AudiobookTable.TABLE_NAME, cv)
            } else {
                db.update(DBContract.AudiobookTable.TABLE_NAME, cv, "${DBContract.ID} = ?", listOf(existing))
                existing
            }
        } catch (e: Exception) {
            log.error("saveAudiobook() failed", e)
        }
        return null
    }

    private fun saveAudioChapters(audiobookId: Long, chapters: List<AudioChapter>) {
        try {
            db.delete(
                DBContract.AudioChapterTable.TABLE_NAME,
                "${DBContract.AudioChapterTable.COLUMN_NAME_AUDIOBOOK} = ?",
                listOf(audiobookId)
            )
            for (chapter in chapters) {
                val cv = mapOf(
                    DBContract.AudioChapterTable.COLUMN_NAME_AUDIOBOOK to audiobookId,
                    DBContract.AudioChapterTable.COLUMN_NAME_TITLE to chapter.title,
                    DBContract.AudioChapterTable.COLUMN_NAME_FILE_NAME to chapter.fileName,
                    DBContract.AudioChapterTable.COLUMN_NAME_URI to chapter.uri,
                    DBContract.AudioChapterTable.COLUMN_NAME_SORT_ORDER to chapter.sortOrder,
                    DBContract.AudioChapterTable.COLUMN_NAME_TRACK_NUMBER to chapter.trackNumber,
                    DBContract.AudioChapterTable.COLUMN_NAME_ARTIST to chapter.artist,
                    DBContract.AudioChapterTable.COLUMN_NAME_ALBUM to chapter.album,
                    DBContract.AudioChapterTable.COLUMN_NAME_DURATION_MS to chapter.durationMs,
                )
                db.insert(DBContract.AudioChapterTable.TABLE_NAME, cv)
            }
        } catch (e: Exception) {
            log.error("saveAudioChapters() failed", e)
        }
    }

    private fun loadAudioChapters(audiobookId: Long): List<AudioChapter> {
        val chapters = mutableListOf<AudioChapter>()
        try {
            db.query(
                "SELECT * FROM ${DBContract.AudioChapterTable.TABLE_NAME} WHERE ${DBContract.AudioChapterTable.COLUMN_NAME_AUDIOBOOK} = ? ORDER BY ${DBContract.AudioChapterTable.COLUMN_NAME_SORT_ORDER} ASC, ${DBContract.AudioChapterTable.COLUMN_NAME_FILE_NAME} COLLATE NOCASE",
                listOf(audiobookId)
            ).use { cursor ->
                val idCol = cursor.column(DBContract.ID)
                val titleCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_TITLE)
                val fileNameCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_FILE_NAME)
                val uriCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_URI)
                val sortOrderCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_SORT_ORDER)
                val trackNumberCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_TRACK_NUMBER)
                val artistCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_ARTIST)
                val albumCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_ALBUM)
                val durationCol = cursor.column(DBContract.AudioChapterTable.COLUMN_NAME_DURATION_MS)
                while (cursor.next()) {
                    chapters.add(
                        AudioChapter(
                            id = cursor.long(idCol),
                            audiobookId = audiobookId,
                            title = cursor.text(titleCol).orEmpty(),
                            fileName = cursor.text(fileNameCol).orEmpty(),
                            uri = cursor.text(uriCol).orEmpty(),
                            sortOrder = cursor.int(sortOrderCol),
                            trackNumber = cursor.intOrNull(trackNumberCol),
                            artist = cursor.text(artistCol),
                            album = cursor.text(albumCol),
                            durationMs = cursor.long(durationCol)
                        )
                    )
                }
            }
        } catch (e: Exception) {
            log.error("loadAudioChapters() failed", e)
        }
        return chapters
    }

    private fun findId(table: String, column: String, value: String): Long? = try {
        db.query("SELECT ${DBContract.ID} FROM $table WHERE $column=?", listOf(value)).use { rs -> if (rs.next()) rs.long(0) else null }
    } catch (e: Exception) {
        log.error("findId() failed for $table", e)
        null
    }

    private fun findAudioSeriesId(rootPath: String): Long? =
        findId(DBContract.AudioSeriesTable.TABLE_NAME, DBContract.AudioSeriesTable.COLUMN_NAME_ROOT_PATH, rootPath)

    private fun findAudiobookId(folderPath: String): Long? =
        findId(DBContract.AudiobookTable.TABLE_NAME, DBContract.AudiobookTable.COLUMN_NAME_FOLDER_PATH, folderPath)

    /** Also needed after a transaction was undone: names added in it have ids that don't exist any more. */
    private fun loadHandbooks() {
        val handbooks = listOf(
            mAuthorsHandbook, mSeriesHandbook, mKeywordsHandbook, mDirectoriesHandbook, mUnsupportedGenresHandbook
        )
        handbooks.forEach { it.clear() }
        loadNames(mAuthorsHandbook, DBContract.AuthorTable.SQL_QUERY_ALL)
        loadNames(mSeriesHandbook, DBContract.SeriesTable.SQL_QUERY_ALL)
        loadNames(mKeywordsHandbook, DBContract.KeywordTable.SQL_QUERY_ALL)
        loadNames(mDirectoriesHandbook, DBContract.DirectoryTable.SQL_QUERY_ALL)
        loadNames(mUnsupportedGenresHandbook, DBContract.UnsupportedGenreTable.SQL_QUERY_ALL)
    }

    init {
        loadHandbooks()
    }

    companion object {
        private const val BULK_BOOKMARKS_THRESHOLD = 10

        /** See [BookInfo.isOnlyListed]. Nobody has done anything with the book either. */
        private val IS_ONLY_LISTED = with(DBContract.BookTable) {
            "(IFNULL($COLUMN_NAME_TITLE, '')='' AND IFNULL($COLUMN_NAME_FINGERPRINT, '')='' AND " +
                    listOf(COLUMN_NAME_LAST_VISITED_TIME, COLUMN_NAME_STATUS, COLUMN_NAME_RATING).joinToString(" AND ") { "IFNULL($it, 0)=0" } + ")"
        }

        private fun inLibraryFolder(path: String) = listOf(BookAddress.LIBRARY, "/${BookAddress.LIBRARY}")
            .joinToString(" OR ", "(", ")") { "substr($path, 1, ${it.length})='$it'" }

        private val IS_IN_LIBRARY_FOLDER = inLibraryFolder(DBContract.BookTable.COLUMN_NAME_FILEPATH)

        /** Not one of the books that [useLibraryFolder] has taken out of sight. */
        private val IS_SHOWN = with(DBContract.BookTable) {
            "(IFNULL($TABLE_NAME.$COLUMN_NAME_FILE_MISSING, 0)=0 OR $TABLE_NAME.${DBContract.ID} NOT IN " +
                    "(SELECT ${DBContract.LeftBookTable.COLUMN_NAME_BOOK} FROM ${DBContract.LeftBookTable.TABLE_NAME}))"
        }
        private val log = SRLog.create("dbwrapper")

    private fun documentFormatToInt(format: DocumentFormat): Int {
            return format.ordinal
        }

    private fun readingStatusToInt(status: BookInfo.ReadingStatus): Int {
            return status.ordinal
        }
    }
}
