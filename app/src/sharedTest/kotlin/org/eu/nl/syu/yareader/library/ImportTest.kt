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

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.eu.nl.syu.yareader.core.TaskQueues
import org.eu.nl.syu.yareader.db.BookFilters
import org.eu.nl.syu.yareader.db.BooksSorting
import org.eu.nl.syu.yareader.db.LibraryAccess
import org.eu.nl.syu.yareader.db.awaitAllBooks
import org.eu.nl.syu.yareader.db.awaitBookList
import org.eu.nl.syu.yareader.db.awaitCurrentBook
import org.eu.nl.syu.yareader.db.awaitFindBooks
import org.eu.nl.syu.yareader.db.awaitListFiles
import org.eu.nl.syu.yareader.db.awaitLoadMissingBooks
import org.eu.nl.syu.yareader.db.awaitRecentBooks
import org.eu.nl.syu.yareader.db.awaitRemoveMultipleBookInfo
import org.eu.nl.syu.yareader.db.awaitSaveBookInfo
import org.eu.nl.syu.yareader.db.awaitSearchBooks
import org.eu.nl.syu.yareader.db.awaitSetCurrentBook
import org.eu.nl.syu.yareader.engine.TestEngine
import org.eu.nl.syu.yareader.extensions.BookExtensions
import org.eu.nl.syu.yareader.extensions.ExtensionDecryptResult
import org.eu.nl.syu.yareader.extensions.ExtensionFulfillResult
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.models.BookEncryption
import org.eu.nl.syu.yareader.models.BookInfo
import org.eu.nl.syu.yareader.models.FileInfo
import org.eu.nl.syu.yareader.reader.Bookmark
import org.eu.nl.syu.yareader.settings.PropNames
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What an import does to the library. */
class ImportTest {

    private lateinit var place: ImportPlace
    private val folder get() = place.folder
    private val database: LibraryAccess get() = place.database

    /** What the last import has said about each file. */
    private val results = sortedMapOf<String, ItemStatus>()
    private val encrypted = sortedMapOf<String, BookEncryption>()
    private val errors = ArrayList<ImportError>()

    /** What the library had each time the import has said that there are new books. */
    private val news = ArrayList<List<BookInfo>>()

    @Before
    fun prepare() {
        place = ImportPlace()
        // The one of the test before may have been open still when its file was deleted
        await { database.awaitRemoveMultipleBookInfo(books()) }
    }

    @After
    fun cleanUp() = place.close()

    /** Not on a thread with a queue, see [ImportJob]. */
    private fun <T> await(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

    private fun books(): List<BookInfo> = await { database.awaitBookList(BooksSorting(), BookFilters()) }.toList()

    private fun paths() = books().map { it.fileInfo.pathNameWA }.sortedBy { it }

    private fun book() = await { database.awaitFindBooks(BookInfo().apply { id = books().single().id }) }.single()

    private fun <T> run(extensions: BookExtensions, stopAfter: Int, work: suspend ImportJob.() -> T): T {
        results.clear()
        encrypted.clear()
        errors.clear()
        news.clear()
        var startedCount = 0
        val listener = object : ImportListener {
            override fun isStopRequested() = startedCount >= stopAfter
            override fun onFound(count: Int) = Unit
            override fun onStarted(item: String) { startedCount++ }
            override fun onEncrypted(item: String, encryption: BookEncryption) { encrypted[item] = encryption }
            override fun onFinished(item: String, status: ItemStatus) {
                assertNull("$item was finished before", results.put(item, status))
            }
            override fun onError(error: ImportError) { errors.add(error) }
            override fun onLibraryChanged() { news += books() }
        }
        val decryption = BookDecryption(extensions, place.settings, place.sources, place.temporary)
        val job = ImportJob(place.storage, database, extensions, decryption, place.sources, place.temporary, isPdfSupported = false, listener)
        return await { job.work() }.also { assertEquals("nothing is left behind", emptyList<File>(), place.temporary.listFiles().orEmpty().toList()) }
    }

    private fun import(
        isForced: Boolean = false,
        stopAfter: Int = Int.MAX_VALUE,
        extensions: BookExtensions = BookExtensions.None,
        folderId: String = "the folder",
        isBeingWritten: (FolderEntry) -> Boolean = { false },
    ): ImportJob.LibraryResult = run(extensions, stopAfter) { searchLibraryFolder(folderId, isForced, isBeingWritten) }

    /** Copies files of the folder, as from another place. */
    private fun copy(vararg names: String, stopAfter: Int = Int.MAX_VALUE, extensions: BookExtensions = BookExtensions.None) =
        run(extensions, stopAfter) { copyBooks(names.map { ImportItem(BookAddress.parse(folder.address(it)), it, it.substringAfterLast('/')) }) }

    private fun fb2(title: String, text: String = "Text") = """<?xml version="1.0" encoding="utf-8"?>
        <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"><description><title-info><author><first-name>Nora</first-name>
        <last-name>Example</last-name></author><book-title>$title</book-title><lang>en</lang></title-info></description>
        <body><section><p>$text</p></section></body></FictionBook>""".toByteArray()

    private fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    /** The book was read, and all its details edited. */
    private fun readAndEdit() {
        val book = book()
        book.title = "My title"
        book.authors = setOf("My author")
        book.series = "My series"
        book.seriesNumber = 3
        book.keywords = setOf("mine")
        book.genresIds = setOf(1001)
        book.language = "de"
        book.description = "My words"
        book.setLastPosition(Bookmark().apply { type = Bookmark.TYPE_LAST_POSITION; startPos = "/body/p[7]"; percent = 4200 })
        assertTrue(await { database.awaitSaveBookInfo(book) })
        await { database.awaitSetCurrentBook(book.fileInfo.pathNameWA!!) }
    }

    private fun assertStillReadAndEdited(path: String) {
        val book = book()
        assertEquals(path, book.fileInfo.pathNameWA)
        assertEquals("My title", book.title)
        assertEquals(setOf("My author"), book.authors?.toSet())
        assertEquals("My series" to 3, book.series to book.seriesNumber)
        assertEquals(setOf("mine"), book.keywords?.toSet())
        assertEquals(setOf(1001), book.genresIds?.toSet())
        assertEquals("de", book.language)
        assertEquals("My words", book.description)
        assertEquals("/body/p[7]", book.lastPosition?.startPos)
        assertFalse(book.isFileMissing)
    }

    @Test
    fun newBooks() {
        folder.write("files/test.epub", TestEngine.asset("books/test.epub"))
        folder.write("files/novels/one.fb2", fb2("One"))
        folder.write("files/two.fb2.zip", zip("inner.fb2" to fb2("Two")))
        folder.write("files/damaged.epub", ByteArray(500) { it.toByte() })
        folder.write("beside.fb2", fb2("Beside the folder files"))
        // None of these is a book of the library
        for (name in listOf("files/pack.zip", "files/picture.jpg", "files/readme.txt", "files/.hidden.fb2", "files/.trash/x.fb2", "removed/gone.fb2", "backup/b.fb2"))
            folder.write(name, fb2("Not a book"))

        val result = import()
        assertTrue(result.isComplete)
        assertEquals(
            mapOf(
                "stream:/beside.fb2" to ItemStatus.Ok, "stream:/files/damaged.epub" to ItemStatus.Failed,
                "stream:/files/novels/one.fb2" to ItemStatus.Ok, "stream:/files/test.epub" to ItemStatus.Ok,
                "stream:/files/two.fb2.zip" to ItemStatus.Ok,
            ),
            results.toMap(),
        )
        val found = books().associateBy { it.fileInfo.pathNameWA }
        assertEquals(
            setOf("stream:/beside.fb2", "stream:/files/novels/one.fb2", "stream:/files/test.epub", "stream:/files/two.fb2.zip@/inner.fb2"),
            found.keys,
        )
        found.getValue("stream:/files/novels/one.fb2").run {
            assertEquals("One", title)
            assertEquals(setOf("Nora Example"), authors?.toSet())
            assertEquals(listOf("stream:/files/novels", "one.fb2"), listOf(fileInfo.dirPath, fileInfo.fileName))
            assertEquals(fb2("One").size.toLong(), fileInfo.size)
            assertFalse(isFileMissing)
        }
    }

    @Test
    fun knownFilesAreNotReadAgain() {
        folder.write("files/one.fb2", fb2("One"))
        import()
        readAndEdit()
        // Not even if they have changed
        folder.write("files/one.fb2", fb2("Changed"), replace = true)
        import()
        assertEquals(mapOf("stream:/files/one.fb2" to ItemStatus.SkippedCopy), results.toMap())
        assertStillReadAndEdited("stream:/files/one.fb2")
    }

    /** The user asks for it, or chooses the folder once more. */
    @Test
    fun readingAllBooksAgainUndoesNoEdits() {
        folder.write("files/one.fb2", fb2("One"))
        import()
        readAndEdit()
        import(isForced = true)
        assertEquals(mapOf("stream:/files/one.fb2" to ItemStatus.Updated), results.toMap())
        assertStillReadAndEdited("stream:/files/one.fb2")

        // Nor if the file has other contents by now
        folder.write("files/one.fb2", fb2("Second edition"), replace = true)
        import(isForced = true)
        assertStillReadAndEdited("stream:/files/one.fb2")
        assertEquals(fb2("Second edition").size.toLong(), book().fileInfo.size)
    }

    @Test
    fun aFileThatWasMovedIsTheSameBook() {
        folder.write("files/one.fb2", fb2("One"))
        import()
        readAndEdit()
        folder.delete("files/one.fb2")
        folder.write("files/read/better name.fb2", fb2("One"))
        import()
        assertEquals(mapOf("stream:/files/read/better name.fb2" to ItemStatus.Updated), results.toMap())
        assertStillReadAndEdited("stream:/files/read/better name.fb2")
        assertEquals("stream:/files/read/better name.fb2", await { database.awaitCurrentBook() })
    }

    @Test
    fun aSecondCopyIsNoSecondBook() {
        folder.write("files/one.fb2", fb2("One"))
        import()
        folder.write("files/copy.fb2", fb2("One"))
        import()
        assertEquals(mapOf("stream:/files/copy.fb2" to ItemStatus.SkippedCopy, "stream:/files/one.fb2" to ItemStatus.SkippedCopy), results.toMap())
        assertEquals(listOf("stream:/files/one.fb2"), paths())
    }

    /** Only the one that the engine opens by itself. */
    @Test
    fun anArchiveWithTwoBooksIsOneBook() {
        folder.write("files/pack.fb2.zip", zip("one.fb2" to fb2("One"), "two.fb2" to fb2("Two")))
        repeat(2) {
            import()
            assertEquals(listOf("stream:/files/pack.fb2.zip@/one.fb2"), paths())
        }
        assertEquals(setOf(ItemStatus.SkippedCopy), results.values.toSet())
    }

    @Test
    fun aBookWhoseFileIsGoneIsMissingUntilItIsBack() {
        folder.write("files/one.fb2", fb2("One"))
        folder.write("files/two.fb2", fb2("Two"))
        import()
        folder.delete("files/one.fb2")
        assertEquals(1, import().missingChanged)
        fun missing() = books().filter { it.isFileMissing }.map { it.title }
        assertEquals(listOf("One"), missing())
        folder.write("files/one.fb2", fb2("One"))
        assertEquals(1, import().missingChanged)
        assertEquals(emptyList<String>(), missing())
        assertEquals(2, books().size)
    }

    /** A folder that can't be read, or in which nothing is, says nothing about the books. */
    @Test
    fun withoutTheFolderNoBookIsMissing() {
        folder.write("files/one.fb2", fb2("One"))
        import()
        folder.forbid()
        assertFalse(import().isComplete)
        assertFalse(book().isFileMissing)
        folder.allow()
        folder.empty()
        assertTrue(import().isComplete)
        assertFalse(book().isFileMissing)
    }

    /** What it hasn't got to can't be told from what is gone. */
    @Test
    fun anImportThatIsStoppedMarksNoBookAsMissing() {
        for (n in 1..3) folder.write("files/book$n.fb2", fb2("Book $n"))
        import()
        folder.delete("files/book3.fb2")
        assertEquals(0, import(stopAfter = 0).missingChanged)
        assertEquals(emptyList<String>(), books().filter { it.isFileMissing }.map { it.title })
        import()
        assertEquals(listOf("Book 3"), books().filter { it.isFileMissing }.map { it.title })
    }

    /** The second one has the contents of the first by now, and is still the second one. */
    @Test
    fun readingAgainMakesNoTwoBooksOfTheSameContents() {
        folder.write("files/one.fb2", fb2("One"))
        folder.write("files/two.fb2", fb2("Two"))
        import()
        val before = books().associate { it.id to (it.title to it.fileInfo.fingerprint) }
        folder.write("files/two.fb2", fb2("One"), replace = true)
        import(isForced = true)
        assertEquals(before, books().associate { it.id to (it.title to it.fileInfo.fingerprint) })
    }

    @Test
    fun anImportThatIsStoppedKeepsWhatItHas() {
        for (n in 1..4) folder.write("files/book$n.fb2", fb2("Book $n"))
        val result = import(stopAfter = 2)
        assertTrue(result.isCanceled)
        assertEquals(2, books().size)
        import()
        assertEquals(4, books().size)
        assertEquals(2, results.values.count { it == ItemStatus.Ok })
    }

    /** It is a book when it is complete, and the next search must look for it. */
    @Test
    fun aFileThatIsStillBeingWrittenWaits() {
        folder.write("files/one.fb2", fb2("One"))
        folder.write("files/two.fb2", fb2("Two"))
        val result = import(isBeingWritten = { it.name == "two.fb2" })
        assertEquals("", result.signature)
        assertEquals(listOf("stream:/files/one.fb2"), paths())
        assertTrue(import().signature.isNotEmpty())
        assertEquals(2, books().size)
    }

    // Books that are listed before they are read

    @Test
    fun allNewFilesAreInTheLibraryBeforeTheFirstIsRead() {
        for (n in 1..60) folder.write("files/book$n.fb2", fb2("Book $n", "Text ".repeat(n)))
        import()
        val listed = news.first()
        assertEquals((1..60).map { "book$it.fb2" }.toSet(), listed.map { it.fileInfo.fileName }.toSet())
        assertTrue(listed.all { it.isOnlyListed && it.fileInfo.size > 0 && !it.isFileMissing })
        val read = books()
        assertEquals((1..60).map { "Book $it" }.toSet(), read.map { it.title }.toSet())
        assertEquals(emptyList<BookInfo>(), read.filter { it.isOnlyListed })
        // They are the same books, for whoever has seen them already
        assertEquals(listed.associate { it.id to it.fileInfo.pathNameWA }, read.associate { it.id to it.fileInfo.pathNameWA })
        import()
        assertEquals("nothing is new", emptyList<List<BookInfo>>(), news)
    }

    /** Shown and then taken away again would be worse than shown later. */
    @Test
    fun whatMayBeNoNewBookIsNotListed() {
        folder.write("files/one.fb2", fb2("One"))
        folder.write("files/damaged.epub", ByteArray(500) { it.toByte() })
        folder.write("files/empty.fb2", ByteArray(0))
        import()
        assertEquals(setOf("one.fb2", "damaged.epub"), news.first().map { it.fileInfo.fileName }.toSet())
        assertEquals(listOf("stream:/files/one.fb2"), paths())
        // Moved, a copy, and nothing new about the others
        folder.write("files/copy.fb2", fb2("One"))
        import()
        assertEquals(emptyList<List<BookInfo>>(), news)
        assertEquals(ItemStatus.Failed, results["stream:/files/damaged.epub"])
        // It was still being copied the last time, and is complete now
        folder.write("files/damaged.epub", TestEngine.asset("books/test.epub"), replace = true)
        import()
        assertTrue("damaged.epub" in news.first().map { it.fileInfo.fileName })
        assertEquals(listOf("stream:/files/damaged.epub", "stream:/files/one.fb2"), paths())
    }

    @Test
    fun whatAStoppedImportHasOnlyListedIsNoBook() {
        for (n in 1..5) folder.write("files/book$n.fb2", fb2("Book $n", "Text ".repeat(n)))
        assertTrue(import(stopAfter = 2).isCanceled)
        assertEquals(5, news.first().size)
        assertEquals(2, books().size)
        assertEquals(emptyList<BookInfo>(), books().filter { it.isOnlyListed })
    }

    /** Android can end the app at any time. */
    @Test
    fun whatAnImportThatWasKilledHasListedIsReadByTheNext() {
        folder.write("files/one.fb2", fb2("One"))
        val files = listOf("one.fb2", "gone.fb2").map { name -> FileInfo("stream:/files/$name").apply { size = 100 } }
        assertEquals(2, await { database.awaitListFiles(files) })
        assertEquals(0, await { database.awaitListFiles(files) })
        import()
        assertEquals(mapOf("stream:/files/one.fb2" to ItemStatus.Ok), results.toMap().mapValues { if (it.value.isInLibrary) ItemStatus.Ok else it.value })
        assertEquals("One", book().title)
    }

    // Another folder for the library

    /** It is the same folder for the system, but the import only knows what it is told. */
    private fun fill(vararg files: Pair<String, ByteArray>) {
        folder.empty()
        for ((name, content) in files) folder.write(name, content)
    }

    @Test
    fun anotherFolderHasOtherBooks() {
        val first = arrayOf("files/one.fb2" to fb2("One"), "files/lost.fb2" to fb2("Lost"))
        fill(*first)
        import(folderId = "first")
        folder.delete("files/lost.fb2")
        import(folderId = "first")
        assertEquals(listOf("Lost"), await { database.awaitLoadMissingBooks() }.map { it.title })

        fill("files/one.fb2" to fb2("Eins", "Another book at the same place"), "files/two.fb2" to fb2("Zwei"))
        import(folderId = "second")
        fun titles(books: List<BookInfo>) = books.map { it.title }.toSet()
        assertEquals(setOf("Eins", "Zwei"), titles(books()))
        assertEquals("not even for a moment", emptyList<BookInfo>(), news.flatten().filter { it.title == "One" || it.isFileMissing })
        assertEquals(emptyList<BookInfo>(), await { database.awaitLoadMissingBooks() })
        assertEquals(setOf("Eins"), titles(await { database.awaitSearchBooks("ein", BooksSorting()) }))
        // Nothing is forgotten about the others
        assertEquals(setOf("Eins", "Zwei", "One", "Lost"), titles(await { database.awaitAllBooks() }))
        // And it stays like that
        import(folderId = "second")
        assertEquals(setOf("Eins", "Zwei"), titles(books()))

        fill(first[0])
        import(folderId = "first")
        assertEquals("they are there before anything is read", setOf("One"), titles(news.first()))
        assertEquals(setOf("One"), titles(books()))
        assertEquals(mapOf("stream:/files/one.fb2" to ItemStatus.SkippedCopy), results.toMap())
        assertEquals(listOf("stream:/files/one.fb2"), paths())
    }

    @Test
    fun aBookThatIsBackInItsFolderIsStillReadAndEdited() {
        fill("files/one.fb2" to fb2("One"))
        import(folderId = "first")
        readAndEdit()
        fill("files/one.fb2" to fb2("Eins"))
        import(folderId = "second")
        assertEquals("Eins", book().title)
        assertEquals(listOf("Eins"), await { database.awaitRecentBooks(10) + books() }.map { it.title }.distinct())
        assertEquals("the same path is another book", "", await { database.awaitCurrentBook() })
        fill("files/one.fb2" to fb2("One"))
        import(folderId = "first")
        assertStillReadAndEdited("stream:/files/one.fb2")
    }

    /** The user has moved all books there. */
    @Test
    fun aBookThatIsInTheOtherFolderAsWellIsStillReadAndEdited() {
        fill("files/one.fb2" to fb2("One"))
        import(folderId = "first")
        readAndEdit()
        fill("read/the same.fb2" to fb2("One"))
        import(folderId = "second")
        assertEquals(listOf("stream:/read/the same.fb2"), paths())
        assertStillReadAndEdited("stream:/read/the same.fb2")
        assertEquals(1, await { database.awaitAllBooks() }.size)
    }

    /** The reader, or a page of the book, has loaded it before the user has chosen another folder. */
    @Test
    fun savingABookOfTheOtherFolderDoesNotBringItBack() {
        fill("files/one.fb2" to fb2("One"))
        import(folderId = "first")
        val open = book()
        fill("files/one.fb2" to fb2("Eins"))
        import(folderId = "second")
        open.title = "Read until now"
        assertTrue(await { database.awaitSaveBookInfo(open) })
        assertEquals("Eins", book().title)
        fill("files/one.fb2" to fb2("One"))
        import(folderId = "first")
        assertEquals("Read until now", book().title)
    }

    // Copies

    @Test
    fun copiesBelongToTheApp() {
        folder.write("one.fb2", fb2("One"))
        folder.write("same.fb2", fb2("One"))
        folder.write("two.fb2.zip", zip("inner.fb2" to fb2("Two")))
        folder.write("again.fb2", fb2("Two"))
        folder.write("damaged.epub", ByteArray(500) { it.toByte() })
        folder.write("readme.txt", "x".toByteArray())
        folder.write("a.jpg", "x".toByteArray())
        folder.write("a.pdf", "x".toByteArray())
        val files = arrayOf("one.fb2", "same.fb2", "two.fb2.zip", "again.fb2", "damaged.epub", "readme.txt", "a.jpg", "a.pdf")
        copy(*files)
        assertEquals(
            mapOf(
                "one.fb2" to ItemStatus.Ok, "same.fb2" to ItemStatus.SkippedCopy, "two.fb2.zip" to ItemStatus.Ok, "again.fb2" to ItemStatus.SkippedCopy,
                "damaged.epub" to ItemStatus.Failed, "readme.txt" to ItemStatus.Excluded, "a.jpg" to ItemStatus.UnsupportedType, "a.pdf" to ItemStatus.PdfNotSupported,
            ),
            results.toMap(),
        )
        assertEquals(setOf("One", "Two"), books().map { it.title }.toSet())
        assertEquals(place.ownFiles().map { it.path }.toSet(), books().map { it.fileInfo.address!!.file.toText() }.toSet())
        assertEquals(setOf(fb2("One").size, zip("inner.fb2" to fb2("Two")).size), place.ownFiles().map { it.length().toInt() }.toSet())
        // Called by the beginning of its checksum, as always
        val one = books().single { it.title == "One" }.fileInfo
        assertEquals(one.fingerprint!!.substringAfter(':').take(7) + ".fb2", one.fileName)

        copy(*files)
        assertEquals(setOf(ItemStatus.SkippedCopy), files.take(4).map { results[it] }.toSet())
        assertEquals(2, place.ownFiles().size)
    }

    @Test
    fun aCopyTakesThePlaceOfALostFile() {
        folder.write("one.fb2", fb2("One"))
        copy("one.fb2")
        readAndEdit()
        val lost = place.ownFiles().single()
        assertTrue(lost.renameTo(File(lost.path + ".gone")))
        copy("one.fb2")
        assertEquals(ItemStatus.Updated, results["one.fb2"])
        assertStillReadAndEdited(lost.path)
    }

    @Test
    fun aStoppedCopyKeepsWhatItHas() {
        for (n in 1..4) folder.write("book$n.fb2", fb2("Book $n"))
        copy("book1.fb2", "book2.fb2", "book3.fb2", "book4.fb2", stopAfter = 3)
        assertEquals(listOf(ImportError.Canceled), errors)
        assertEquals(3, books().size)
        assertEquals(3, place.ownFiles().size)
    }

    @Test
    fun aFileThatIsGoneDoesNotStopTheOthers() {
        folder.write("one.fb2", fb2("One"))
        folder.write("two.fb2", fb2("Two"))
        val gone = folder.address("one.fb2")
        folder.delete("one.fb2")
        run(BookExtensions.None, Int.MAX_VALUE) {
            copyBooks(listOf(ImportItem(BookAddress.parse(gone), "one", "one.fb2"), ImportItem(BookAddress.parse(folder.address("two.fb2")), "two", "two.fb2")))
        }
        assertEquals(mapOf("one" to ItemStatus.ReadFailed, "two" to ItemStatus.Ok), results.toMap())
    }

    /** More than one group. */
    @Test
    fun manyBooks() {
        val names = (1..25).map { "book$it.fb2" }
        for (name in names) folder.write(name, fb2(name))
        copy(*names.toTypedArray())
        assertEquals(setOf(ItemStatus.Ok), results.values.toSet())
        assertEquals(names.toSet(), books().map { it.title }.toSet())
    }

    // Links

    @Test
    fun linkedBooksStayWhereTheyAre() {
        val linked = File(place.temporary.parentFile, "linked-books").apply { deleteRecursively(); mkdirs() }
        try {
            File(linked, "one.fb2").writeBytes(fb2("One"))
            File(linked, "pack.zip").writeBytes(zip("two.fb2" to fb2("Two"), "deep/three.fb2" to fb2("Three"), "a.jpg" to ByteArray(3)))
            repeat(2) { round ->
                run(BookExtensions.None, Int.MAX_VALUE) { linkBooks(linked) }
                val expected = if (round == 0) ItemStatus.Ok else ItemStatus.SkippedCopy
                assertEquals(
                    mapOf(
                        "$linked/one.fb2" to expected, "$linked/pack.zip@/two.fb2" to expected, "$linked/pack.zip@/deep/three.fb2" to expected,
                        "$linked/pack.zip@/a.jpg" to ItemStatus.UnsupportedType,
                    ),
                    results.toMap(),
                )
                assertEquals(setOf("One", "Two", "Three"), books().map { it.title }.toSet())
                assertEquals(listOf("$linked/one.fb2", "$linked/pack.zip@/deep/three.fb2", "$linked/pack.zip@/two.fb2"), paths())
            }
            assertEquals(emptyList<File>(), place.ownFiles())
        } finally {
            linked.deleteRecursively()
        }
    }

    // Extensions

    private val plain by lazy { TestEngine.asset("books/test.epub") }

    /** The book itself is readable, it only says that it is encrypted. */
    private val locked by lazy {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(plain.inputStream()).use { zip -> generateSequence { zip.nextEntry }.forEach { if (!it.isDirectory) entries[it.name] = zip.readBytes() } }
        entries["META-INF/encryption.xml"] = """<encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container" xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
            <enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/><enc:CipherData>
            <enc:CipherReference URI="text.xhtml"/></enc:CipherData></enc:EncryptedData></encryption>""".toByteArray()
        entries["META-INF/rights.xml"] = """<adept:rights xmlns:adept="http://ns.adobe.com/adept"/>""".toByteArray()
        zip(*entries.toList().toTypedArray())
    }

    /** @param answer what it writes as the book, null if it can't */
    private class TestExtension(private val answer: ByteArray?) : BookExtensions {
        var count = 0
        override suspend fun awaitLoaded() = Unit
        override fun decryptableSchemes() = setOf("adobeAdept")
        override fun fulfillableKinds() = setOf("ticket")
        override suspend fun decryptBook(encryption: String, input: File, output: File, book: BookInfo?): ExtensionDecryptResult {
            count++
            output.writeBytes(answer ?: return ExtensionDecryptResult.Failed("test", "missingKey"))
            return ExtensionDecryptResult.Success("test")
        }

        override suspend fun fulfillBook(kind: String, input: File, output: File): ExtensionFulfillResult {
            assertEquals("a ticket", input.readText())
            output.writeBytes(answer ?: return ExtensionFulfillResult.Failed("test", "expired"))
            return ExtensionFulfillResult.Success("test", "A name.epub")
        }
    }

    private fun decryptWhenImported() = place.settings.change(PropNames.App.AUTO_DECRYPT_BOOKS to "1")

    @Test
    fun encryptedBooksAreAddedUnlessTheUserDoesNotWantThem() {
        folder.write("files/locked.epub", locked)
        place.settings.change(PropNames.App.IMPORT_SKIP_ENCRYPTED to "1")
        import()
        assertEquals(mapOf("stream:/files/locked.epub" to ItemStatus.Encrypted), results.toMap())
        assertEquals(mapOf("stream:/files/locked.epub" to BookEncryption.AdobeAdept), encrypted.toMap())
        copy("files/locked.epub")
        assertEquals(ItemStatus.Encrypted, results["files/locked.epub"])
        assertEquals(emptyList<File>(), place.ownFiles())
        assertEquals(0, books().size)

        // While an extension could decrypt it, the setting isn't shown and doesn't count
        import(extensions = TestExtension(null))
        assertEquals(BookEncryption.AdobeAdept, book().encryption)
    }

    @Test
    fun aDecryptedBookIsOneBook() {
        folder.write("files/locked.epub", locked)
        decryptWhenImported()
        val extension = TestExtension(plain)
        import(extensions = extension)
        assertEquals(ItemStatus.Ok, results["stream:/files/locked.epub"])
        assertEquals(BookEncryption.None, book().encryption)
        assertArrayEquals(plain, place.ownFiles().single().readBytes())
        assertEquals(place.ownFiles().single().path, paths().single())

        // Its source isn't decrypted once more, not even when everything is read again
        import(isForced = true, extensions = extension)
        assertEquals(ItemStatus.SkippedCopy, results["stream:/files/locked.epub"])
        copy("files/locked.epub", extensions = extension)
        assertEquals(ItemStatus.SkippedCopy, results["files/locked.epub"])
        assertEquals(2, extension.count)
        assertEquals(1, books().size)
        assertEquals(1, place.ownFiles().size)
    }

    /** An extension was installed after the book had been added, and read. */
    @Test
    fun aKnownBookIsDecryptedWhenItIsReadAgain() {
        folder.write("files/locked.epub", locked)
        import()
        readAndEdit()
        decryptWhenImported()
        import(isForced = true, extensions = TestExtension(null))
        assertEquals(ItemStatus.SkippedCopy, results["stream:/files/locked.epub"])
        assertStillReadAndEdited("stream:/files/locked.epub")
        import(isForced = true, extensions = TestExtension(plain))
        assertEquals(ItemStatus.Updated, results["stream:/files/locked.epub"])
        assertStillReadAndEdited(place.ownFiles().single().path)
        assertEquals(book().fileInfo.pathNameWA, await { database.awaitCurrentBook() })
    }

    @Test
    fun whatAnExtensionWritesIsChecked() {
        decryptWhenImported()
        folder.write("files/locked.epub", locked)
        for (answer in listOf(null, ByteArray(0), "no book".toByteArray(), locked)) {
            copy("files/locked.epub", extensions = TestExtension(answer))
            // It is added as it is
            assertEquals(ItemStatus.Ok, results["files/locked.epub"])
            assertEquals(BookEncryption.AdobeAdept, book().encryption)
            assertArrayEquals(locked, place.ownFiles().single().readBytes())
            await { database.awaitRemoveMultipleBookInfo(books()) }
            place.ownFiles().forEach { it.delete() }
        }
    }

    @Test
    fun aTicketBecomesItsBook() {
        folder.write("one.ticket", "a ticket".toByteArray())
        copy("one.ticket")
        assertEquals(mapOf("one.ticket" to ItemStatus.UnsupportedType), results.toMap())
        copy("one.ticket", extensions = TestExtension(null))
        assertEquals(mapOf("one.ticket" to ItemStatus.TicketFailed), results.toMap())
        copy("one.ticket", extensions = TestExtension(plain))
        assertEquals(mapOf("one.ticket" to ItemStatus.Ok), results.toMap())
        assertArrayEquals(plain, place.ownFiles().single().readBytes())
        assertEquals(1, books().size)
    }

    @Test
    fun aFontIsCopiedOnce() {
        val fonts = File(place.temporary.parentFile, "test-import-fonts").apply { deleteRecursively() }
        try {
            folder.write("a.ttf", ByteArray(100) { 1 })
            folder.write("deep/a.ttf", ByteArray(100) { 2 })
            folder.write("same.otf", ByteArray(100) { 1 })
            folder.write("a.txt", ByteArray(100) { 1 })
            val progress = ImportProgress()
            progress.observe(object : ImportObserver {}, TaskQueues.main)
            repeat(2) { round ->
                assertTrue(progress.begin(ImportKind.ImportFonts))
                assertFalse(progress.begin(ImportKind.FileCopy))
                val items = listOf("a.ttf", "deep/a.ttf", "same.otf", "a.txt").map { ImportItem(BookAddress.parse(folder.address(it)), it, it.substringAfterLast('/')) }
                assertEquals(if (round == 0) 2 else 0, FontImport(place.storage, fonts, progress).copyFonts(items))
                progress.end()
                assertEquals(listOf("a (2).ttf", "a.ttf"), fonts.list()!!.sorted())
            }
            progress.status.run {
                assertEquals(listOf(0, 4, 4, 100), listOf(addedCount, skippedCount, totalFiles, percent))
                assertEquals(ItemStatus.UnsupportedType, processedItems["a.txt"])
                assertTrue(completed && !isBusy)
            }
            progress.stopObserving()
            assertEquals("nobody looks at it any more", emptyMap<String, ItemStatus>(), progress.status.processedItems)
            assertEquals(4, progress.status.skippedCount)
        } finally {
            fonts.deleteRecursively()
        }
    }

    /** So big that its import reads only what it needs. */
    private fun bigBook(): ByteArray {
        val container = """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>
            <rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        val details = """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:title>Big</dc:title><dc:creator>Nora Example</dc:creator><dc:language>en</dc:language></metadata>
            <manifest><item id="c" href="c.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c"/></spine></package>"""
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.setMethod(ZipOutputStream.STORED)
            fun add(name: String, content: ByteArray) {
                val entry = ZipEntry(name).apply { size = content.size.toLong(); crc = CRC32().apply { update(content) }.value }
                // Otherwise it is the time of now, and the same book made two seconds later would be another one
                entry.time = 1_000_000_000_000
                zip.putNextEntry(entry)
                zip.write(content)
                zip.closeEntry()
            }
            add("mimetype", "application/epub+zip".toByteArray())
            add("META-INF/container.xml", container.toByteArray())
            add("book.opf", details.toByteArray())
            add("c.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Text</p></body></html>".toByteArray())
            add("picture.jpg", Random(1).nextBytes(BookCompletion.MIN_SIZE.toInt()))
        }
        return out.toByteArray()
    }

    private fun complete() = await { BookCompletion(place.storage, database).completeAll() }

    private fun sha256(data: ByteArray) = "sha256:" + MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    @Test
    fun aBigBookIsThereBeforeAllOfItWasRead() {
        val content = bigBook()
        folder.write("files/big.epub", content)
        import()
        assertEquals(mapOf("stream:/files/big.epub" to ItemStatus.Ok), results.toMap())
        val loaded = book()
        assertFalse(loaded.title.isNullOrBlank() || loaded.isOnlyListed)
        assertNull(loaded.fileInfo.fingerprint)
        assertEquals(content.size.toLong(), loaded.fileInfo.size)
        readAndEdit()

        assertEquals(1, complete())
        assertEquals(sha256(content), book().fileInfo.fingerprint)
        assertStillReadAndEdited("stream:/files/big.epub")
        assertEquals("only once", 0, complete())
        // Somebody has it open since before
        assertTrue(await { database.awaitSaveBookInfo(loaded) })
        assertEquals(sha256(content), book().fileInfo.fingerprint)
        import()
        assertEquals(mapOf("stream:/files/big.epub" to ItemStatus.SkippedCopy), results.toMap())
    }

    @Test
    fun aCopyOfABigBookIsNoSecondBook() {
        folder.write("files/big.epub", bigBook())
        import()
        folder.write("files/copy.epub", bigBook())
        import()
        assertEquals(mapOf("stream:/files/big.epub" to ItemStatus.SkippedCopy, "stream:/files/copy.epub" to ItemStatus.SkippedCopy), results.toMap())
        assertEquals(listOf("stream:/files/big.epub"), paths())
    }

    @Test
    fun twoCopiesOfABigBookAreOneBook() {
        folder.write("files/big.epub", bigBook())
        folder.write("files/copy.epub", bigBook())
        import()
        assertEquals(setOf(ItemStatus.Ok, ItemStatus.SkippedCopy), results.values.toSet())
        assertEquals(1, paths().size)
    }

    @Test
    fun aBigBookThatWasMovedIsTheSameBook() {
        folder.write("files/big.epub", bigBook())
        import()
        readAndEdit()
        complete()
        folder.delete("files/big.epub")
        folder.write("files/read/big.epub", bigBook())
        import()
        assertEquals(mapOf("stream:/files/read/big.epub" to ItemStatus.Updated), results.toMap())
        assertStillReadAndEdited("stream:/files/read/big.epub")
    }

    /** With their places, and without asking for each of them. */
    @Test
    fun manyMovedBooksAreTheSameBooks() {
        for (i in 1..120) folder.write("files/$i.fb2", fb2("Book $i"))
        import()
        val ids = books().associate { it.title to it.id }
        await { database.awaitSetCurrentBook("stream:/files/77.fb2") }
        for (i in 1..120) {
            folder.delete("files/$i.fb2")
            folder.write("files/read/$i.fb2", fb2("Book $i"))
        }
        // One of them twice
        folder.write("files/read/again.fb2", fb2("Book 5"))
        import()
        assertEquals(120, results.values.count { it == ItemStatus.Updated })
        assertEquals(1, results.values.count { it == ItemStatus.SkippedCopy })
        assertEquals(ids, books().associate { it.title to it.id })
        assertEquals("stream:/files/read/77.fb2", await { database.awaitCurrentBook() })
    }
}
