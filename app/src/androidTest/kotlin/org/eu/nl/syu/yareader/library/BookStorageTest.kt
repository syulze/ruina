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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.eu.nl.syu.yareader.engine.EngineInput
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.sync.openSyncStore
import org.eu.nl.syu.yareader.testfolder.TestFolder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The same questions to a library folder with a path and to one of Android's document files. */
@RunWith(AndroidJUnit4::class)
class BookStorageTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val documents = TestFolder(context)
    private val files = File(context.cacheDir, "library")
    private val outside = File(context.cacheDir, "outside")
    private val own = context.getDir("books", 0)

    @Before
    fun prepare() {
        documents.make()
        for (folder in listOf(files, outside)) {
            folder.deleteRecursively()
            folder.mkdirs()
        }
    }

    @After
    fun cleanUp() {
        documents.make()
        documents.forget()
        files.deleteRecursively()
        outside.deleteRecursively()
        own.listFiles()?.forEach { it.delete() }
    }

    private fun write(path: String, bytes: ByteArray) {
        documents.write(path, bytes)
        File(files, path).run { parentFile!!.mkdirs(); writeBytes(bytes) }
    }

    private fun onBothFolders(test: (BookStorage) -> Unit) {
        test(BookStorage(own, { PlainFolder(files) }))
        test(context.bookStorage)
    }

    private fun library(path: String) = BookAddress.inLibrary(path)
    private fun device(file: File) = BookAddress(BookAddress.Place.OnDevice(file.path))

    @Test
    fun booksOfTheLibraryFolder() {
        write("files/novels/book.epub", BYTES)
        write("files/deep/er/Книга 1.fb2", BYTES)
        write("beside.epub", BYTES)
        onBothFolders { storage ->
            for (path in listOf("files/novels/book.epub", "files/deep/er/Книга 1.fb2", "beside.epub", "files/beside.epub")) {
                assertEquals(path, FileState.FOUND, storage.find(library(path)))
                val book = (storage.open(library(path)) as OpenResult.Opened).book
                book.use {
                    assertEquals(path.substringAfterLast('/'), it.name)
                    assertArrayEquals(BYTES, it.stream().use { stream -> stream.readBytes() })
                    // Any order, and more than once
                    assertArrayEquals("book".toByteArray(), it.parts().read(2, 4))
                    assertArrayEquals(BYTES, it.parts().read(0, BYTES.size))
                    assertNull(it.parts().read(3, BYTES.size))
                    assertFalse("nothing is copied", it.forEngine() is EngineInput.InMemory)
                }
            }
            for (path in listOf("files/other.epub", "files/novels/other.epub", "files/gone/book.epub", "files/novels", "files")) {
                assertEquals(path, FileState.NOT_THERE, storage.find(library(path)))
                assertEquals(path, OpenResult.NotThere, storage.open(library(path)))
            }
            // Of a book in an archive, the archive is looked for
            assertEquals(FileState.FOUND, storage.find(library("files/novels/book.epub").withEntry("one.fb2")))
        }
    }

    private fun onBothFolderAccesses(test: (FolderAccess) -> Unit) {
        test(PlainFolder(files))
        test(DocumentFolder(context.contentResolver, documents.tree))
    }

    private fun read(folder: FolderAccess, path: String) = folder.open(path).use { book -> book.stream().use { String(it.readBytes()) } }

    private fun names(folder: FolderAccess, path: String) = folder.list(path)?.map { it.name }?.sorted()

    @Test
    fun whatIsInAFolder() {
        write("files/novels/book.epub", BYTES)
        write("files/one.fb2", BYTES)
        onBothFolderAccesses { folder ->
            assertEquals(listOf("files"), names(folder, ""))
            val entries = folder.list("files")!!.associateBy { it.path }
            assertEquals(setOf("files/novels", "files/one.fb2"), entries.keys)
            assertTrue(entries.getValue("files/novels").isFolder)
            assertEquals(BYTES.size.toLong(), entries.getValue("files/one.fb2").size)
            assertFalse(entries.getValue("files/one.fb2").isFolder)
        }
        documents.forbid()
        assertNull(DocumentFolder(context.contentResolver, documents.tree).list("files"))
    }

    @Test
    fun whatHasChangedSinceTheFolderWasRead() {
        write("files/novels/one.epub", BYTES)
        write("files/two.epub", BYTES)
        onBothFolderAccesses { folder ->
            assertEquals(String(BYTES), read(folder, "files/novels/one.epub"))
            assertEquals(listOf("novels", "two.epub"), names(folder, "files"))
        }
        // By another app
        write("files/later.epub", "later".toByteArray())
        onBothFolderAccesses { folder ->
            assertEquals("later", read(folder, "files/later.epub"))
            // By the app itself
            assertTrue(folder.delete("files/later.epub"))
            assertThrows(IOException::class.java) { folder.open("files/later.epub") }
            assertEquals("two.epub", folder.move("files/two.epub", "files/novels", "two.epub"))
            assertThrows(IOException::class.java) { folder.open("files/two.epub") }
            assertEquals(String(BYTES), read(folder, "files/novels/two.epub"))
            assertEquals("two.epub", folder.create("files", "two.epub", "new".byteInputStream(), 3))
            assertEquals("new", read(folder, "files/two.epub"))
        }
    }

    @Test
    fun aNewFileReplacesNothing() {
        write("files/Book.epub", BYTES)
        onBothFolderAccesses { folder ->
            assertEquals("book (2).epub", folder.create("files", "book.epub", "new".byteInputStream(), 3))
            assertEquals("Book (3).epub", folder.create("files", "Book.epub", "third".byteInputStream()))
            assertEquals("one.fb2", folder.create("files/novels/new", "one.fb2", "one".byteInputStream()))
            assertEquals(listOf("Book (3).epub", "Book.epub", "book (2).epub", "novels"), names(folder, "files"))
            assertEquals(String(BYTES), read(folder, "files/Book.epub"))
            assertEquals("new", read(folder, "files/book (2).epub"))
            assertEquals("one", read(folder, "files/novels/new/one.fb2"))
        }
    }

    @Test
    fun aCopyThatFailsLeavesNothing() {
        write("files/book.epub", BYTES)
        val broken = object : InputStream() {
            private var left = 5
            override fun read() = if (left-- > 0) 1 else throw IOException("the card is gone")
        }
        onBothFolderAccesses { folder ->
            for ((source, size) in listOf("short".byteInputStream() to 99L, broken to null)) {
                try {
                    folder.create("files", "new.epub", source, size)
                    fail("it can't be complete")
                } catch (_: IOException) {
                }
            }
            assertEquals(listOf("book.epub"), names(folder, "files"))
        }
    }

    @Test
    fun movedAndDeletedFiles() {
        write("files/book.epub", BYTES)
        write("removed/BOOK.epub", "older".toByteArray())
        onBothFolderAccesses { folder ->
            assertEquals("book (2).epub", folder.move("files/book.epub", "removed", "book.epub"))
            assertEquals(emptyList<String>(), names(folder, "files"))
            assertEquals(listOf("BOOK.epub", "book (2).epub"), names(folder, "removed"))
            assertEquals("older", read(folder, "removed/BOOK.epub"))
            assertEquals(String(BYTES), read(folder, "removed/book (2).epub"))
            assertNull(folder.move("files/book.epub", "removed", "book.epub"))
            assertTrue(folder.delete("removed/BOOK.epub"))
            assertFalse(folder.delete("removed/BOOK.epub"))
            assertEquals(listOf("book (2).epub"), names(folder, "removed"))
        }
    }

    @Test
    fun addingAndUndoing() {
        write("files/novels/book.epub", BYTES)
        onBothFolders { storage ->
            val added = storage.add("new".byteInputStream(), "book.epub", BookStorage.Target.Library("novels"), 3)
            assertEquals(library("files/novels/book (2).epub"), added)
            storage.undoAdd(added)
            assertEquals(FileState.NOT_THERE, storage.find(added))
            assertEquals(FileState.FOUND, storage.find(library("files/novels/book.epub")))
            // Nothing goes to the folder for deleted books
            assertEquals(FileState.NOT_THERE, storage.find(library("removed/book (2).epub")))
        }
        // Without the folder for books, this may be the place of a drive that isn't there
        documents.empty()
        files.deleteRecursively()
        files.mkdirs()
        onBothFolders { storage ->
            try {
                storage.add("new".byteInputStream(), "book.epub", BookStorage.Target.Library())
                fail("there is no folder for books")
            } catch (_: IOException) {
            }
        }
        assertEquals(emptyList<String>(), documents.files())
        assertEquals(0, files.list()!!.size)
        // Sync doesn't make it either
        assertNull(openSyncStore(context, documents.tree))
        documents.write("files/book.epub", BYTES)
        assertNotNull(openSyncStore(context, documents.tree))
    }

    @Test
    fun scans() {
        write("files/a.epub", BYTES)
        write("files/novels/b.fb2", BYTES)
        write("removed/c.epub", BYTES)
        onBothFolders { storage ->
            val scan = storage.scan()!!
            assertEquals(listOf("files/a.epub", "files/novels/b.fb2"), scan.books.map { it.path }.sorted())
            assertTrue(scan.isConclusive)
            assertFalse(storage.scan { true }!!.isConclusive)
        }
        documents.forbid()
        assertFalse(context.bookStorage.scan()!!.isConclusive)
        documents.allow()
        documents.empty()
        assertFalse(context.bookStorage.scan()!!.isConclusive)
        documents.forget()
        assertNull(context.bookStorage.scan())
    }

    /** As the place of a drive that isn't mounted. */
    @Test
    fun anEmptyFolderSaysNothingAboutItsBooks() = onBothFolders { storage ->
        assertEquals(FileState.NO_ACCESS, storage.find(library("files/book.epub")))
        assertEquals(OpenResult.NoAccess, storage.open(library("files/book.epub")))
    }

    @Test
    fun aFolderThatCannotBeRead() {
        write("files/book.epub", BYTES)
        documents.forbid()
        files.deleteRecursively()
        onBothFolders { storage ->
            assertEquals(FileState.NO_ACCESS, storage.find(library("files/book.epub")))
            assertEquals(OpenResult.NoAccess, storage.open(library("files/book.epub")))
        }
        documents.allow()
        assertEquals(FileState.FOUND, context.bookStorage.find(library("files/book.epub")))
        documents.forget()
        assertEquals(FileState.NO_ACCESS, context.bookStorage.find(library("files/book.epub")))
    }

    @Test
    fun booksInOtherPlaces() {
        val file = File(outside, "book.epub").apply { writeBytes(BYTES) }
        val storage = context.bookStorage
        assertEquals(FileState.FOUND, storage.find(device(file)))
        assertArrayEquals(BYTES, storage.read(device(file)) { it.stream().use { stream -> stream.readBytes() } })
        file.delete()
        assertEquals(FileState.NOT_THERE, storage.find(device(file)))
        assertEquals(OpenResult.NotThere, storage.open(device(file)))
        // The card may have been taken out
        outside.deleteRecursively()
        assertEquals(FileState.NO_ACCESS, storage.find(device(file)))

        // Nobody can take the app's own folder away
        assertEquals(FileState.NOT_THERE, storage.find(device(File(own, "gone/book.epub"))))
        assertEquals(FileState.NOT_THERE, storage.find(BookAddress.parse("restored://0123")))
        assertEquals(FileState.NO_ACCESS, storage.find(BookAddress.parse("content://com.example.nobody/12")))
    }

    @Test
    fun withoutPermissionNothingIsKnown() {
        val file = File(outside, "book.epub")
        val storage = BookStorage(own, { null }, mayLookAt = { false })
        assertEquals(FileState.NO_ACCESS, storage.find(device(file)))
        file.writeBytes(BYTES)
        assertEquals(FileState.FOUND, storage.find(device(file)))
    }

    @Test
    fun aFileFromAnotherApp() {
        documents.write("files/book.epub", BYTES)
        val address = BookAddress.parse(documents.address("files/book.epub"))
        assertTrue(address.place is BookAddress.Place.FromOutside)
        assertEquals(FileState.FOUND, context.bookStorage.find(address))
        assertArrayEquals(BYTES, context.bookStorage.read(address) { it.parts().read(0, BYTES.size) })
        documents.forbid()
        assertEquals(OpenResult.NoAccess, context.bookStorage.open(address))
    }

    private companion object {
        val BYTES = "a book".toByteArray()
    }
}
