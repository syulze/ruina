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

package org.eu.nl.syu.yareader.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.eu.nl.syu.genrescollection.GenresCollection
import org.eu.nl.syu.yareader.image.CoverSize
import org.eu.nl.syu.yareader.library.entryToOpen
import org.eu.nl.syu.yareader.library.setLoaded
import org.eu.nl.syu.yareader.library.updateBookInfo
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.models.BookInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What [ReaderEngineProvider.readDetails] finds has to be what an [EngineDocument] finds in the same file. */
class EpubDetailsTest {

    private class Found(val info: BookInfo, val cover: ByteArray?)

    private fun quickly(file: File): Found? {
        val address = BookAddress.parse(file.path)
        val info = BookInfo(address.toText())
        val details = ReaderEngines.active.readDetails(EngineInput.OnDisk(file, FINGERPRINT), file.name, info) ?: return null
        info.fileInfo.setLoaded(address, file.name, details.file)
        return Found(info, details.cover)
    }

    private fun thoroughly(document: EngineDocument, file: File): Found? {
        val address = BookAddress.parse(file.path)
        if (!document.loadDocument(EngineInput.OnDisk(file, FINGERPRINT), file.name, address.entryToOpen, true)) return null
        val info = BookInfo(address.toText())
        document.updateBookInfo(info, address.file, file.name, GenresCollection.getInstance())
        return Found(info, document.getBookCoverData()?.let { data -> CoverSize.limit(data) { null } })
    }

    private fun fingerprintOf(file: File) = "sha256:" + MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun describe(found: Found?) = found?.info?.run {
        listOf(
            "title" to title, "authors" to authors, "series" to series, "number" to seriesNumber, "language" to language,
            "keywords" to keywords, "description" to description, "format" to format, "genres" to genresIds.orEmpty(),
            "other genres" to unsupportedGenres.orEmpty(), "flags" to flags, "version" to domVersion, "rendering" to blockRenderingFlags,
            "extra" to extraData, "fingerprint" to fileInfo.fingerprint, "name" to fileInfo.fileName, "path" to fileInfo.pathNameWA,
            "size" to fileInfo.size, "archive" to fileInfo.archiveName, "archive size" to fileInfo.arcSize,
            "packed" to fileInfo.packSize, "cover" to found.cover?.let { "${it.size} ${CRC32().apply { update(it) }.value}" },
        ).joinToString("\n") { (name, value) -> "$name: $value" }
    }

    /** @return of which files the details were found quickly */
    private fun compare(files: List<File>): Set<String> = TestEngine.run {
        val document = ReaderEngines.active.createDocument().apply { createDocView() }
        try {
            files.filter { file ->
                val quick = quickly(file) ?: return@filter false
                val thorough = thoroughly(document, file)
                assertEquals(file.name, describe(thorough), describe(quick))
                assertEquals(file.name, thorough!!.info, quick.info)
                // Not every processor can do that quickly
                val found = BookInfo(BookAddress.parse(file.path).toText())
                if (ReaderEngines.active.readDetails(EngineInput.OnDisk(file, null), file.name, found) != null) {
                    assertEquals(file.name, fingerprintOf(file), found.fileInfo.fingerprint)
                    assertEquals(file.name, quick.info.title, found.title)
                }
                true
            }.mapTo(LinkedHashSet()) { it.name }
        } finally {
            document.recycle()
        }
    }

    private val picture by lazy { TestEngine.asset("books/dot.png") }

    private fun epub(
        metadata: String = TITLE,
        version: String = "2.0",
        head: String = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n",
        items: String = ITEMS,
        root: String = "OEBPS/content.opf",
        encode: (String) -> ByteArray = { it.encodeToByteArray() },
        more: Map<String, ByteArray> = emptyMap(),
        cover: ByteArray = picture,
    ): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            fun add(name: String, content: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
            add("mimetype", "application/epub+zip".encodeToByteArray())
            add(
                "META-INF/container.xml", ("<?xml version=\"1.0\"?>\n<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">" +
                        "<rootfiles><rootfile full-path=\"$root\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").encodeToByteArray()
            )
            add(
                root, encode("$head<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"$version\" unique-identifier=\"id\">\n" +
                        "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:opf=\"http://www.idpf.org/2007/opf\">\n" +
                        "<dc:identifier id=\"id\">x</dc:identifier>\n$metadata\n</metadata>\n<manifest>\n$items\n</manifest>\n" +
                        "<spine><itemref idref=\"a\"/></spine>\n</package>\n")
            )
            val folder = root.substringBeforeLast('/', "").let { if (it.isEmpty()) it else "$it/" }
            add("${folder}a.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>t</title></head><body><p>Text</p></body></html>".encodeToByteArray())
            add("${folder}images/c.png", cover)
            for ((name, content) in more) add(name, content)
        }
    }.toByteArray()

    private fun compareMade(books: Map<String, ByteArray>): Set<String> =
        compare(books.map { (name, content) -> TestEngine.file("details-$name.epub", content) })
            .mapTo(LinkedHashSet()) { it.removePrefix("details-").removeSuffix(".epub") }

    @Test
    fun ordinaryBooksAreReadWithoutTheEngine() {
        val books = mapOf(
            "plain" to epub(),
            "details" to epub("$TITLE\n<dc:creator opf:role=\"aut\">Anna Ö.</dc:creator>\n<dc:creator>Борис, the 2nd</dc:creator><dc:creator> C  D </dc:creator>" +
                    "<dc:language>ru</dc:language><dc:subject>One</dc:subject><dc:subject>Two, three</dc:subject><dc:description>A\n  long\t text</dc:description>"),
            "references" to epub("<dc:title>A &amp; B &lt;i&gt; &#8212; &#x1F600; &quot;q&quot; &apos;</dc:title><dc:description>&lt;p&gt;Hi &amp;amp; bye&lt;/p&gt;</dc:description>$COVER"),
            "spaces" to epub("<dc:title>\n   A \r\n   title\t of   many \n</dc:title><dc:creator>\n A \n</dc:creator>$COVER"),
            "series" to epub("$TITLE<meta name=\"calibre:series\" content=\"The  Row\"/><meta name=\"calibre:series_index\" content=\"3\"/>"),
            "part" to epub("$TITLE<meta name=\"calibre:series\" content=\"Row\"/><meta name=\"calibre:series_index\" content=\"1.0\"/>"),
            "number first" to epub("$TITLE<meta name=\"calibre:series_index\" content=\"4\"/><meta name=\"calibre:series\" content=\"Row\"/>"),
            "late cover" to epub("<dc:title>x</dc:title><meta name=\"calibre:series\" content=\"Row\"/><meta content=\"c\" name=\"cover\"/><meta name=\"calibre:series_index\" content=\"4\"/>"),
            "two titles" to epub("$TITLE<dc:title>Another</dc:title>"),
            "no title" to epub("<dc:creator>A</dc:creator>$COVER"),
            "comments" to epub("<!-- <dc:title>No</dc:title> -->$TITLE<!-- a - b -->"),
            "third" to epub("<dc:title>x</dc:title><meta property=\"belongs-to-collection\" id=\"s\">Row &amp;amp; co</meta><meta refines=\"#s\" property=\"collection-type\">series</meta>" +
                    "<meta refines=\"#s\" property=\"group-position\">7</meta>", "3.0", items = ITEMS.replace("id=\"c\"", "id=\"c\" properties=\"cover-image\"")),
            "third other" to epub("$TITLE<meta property=\"belongs-to-collection\" id=\"s\">Row</meta><meta refines=\"#t\" property=\"group-position\">7</meta>", "3.0"),
            "marked" to epub(encode = { "\uFEFF$it".encodeToByteArray() }),
            "single quotes" to epub(head = "<?xml version='1.0' encoding='utf-8' standalone='yes'?>"),
            "at the top" to epub(root = "content.opf"),
            "no spine item" to epub(items = ITEMS.replace("id=\"a\"", "id=\"b\"")),
            "empty" to epub("$TITLE<dc:creator></dc:creator><dc:language/><dc:subject></dc:subject><dc:description></dc:description>"),
            "many" to epub(TITLE + (1..60).joinToString("") { "<dc:subject>k$it</dc:subject>" } + (1..60).joinToString("") { "<dc:creator>a$it</dc:creator>" }),
            "late meta" to epub("<dc:title>x</dc:title>" + "<meta name=\"n\" content=\"v\"/>".repeat(40) + COVER),
        )
        val quick = compareMade(books)
        assertEquals("these needed the engine", emptySet<String>(), books.keys - quick - setOf("references", "third"))
        assertTrue("plain" in quick)
    }

    @Test
    fun whatIsUnusualIsNeverReadInAnotherWay() {
        val windows = charset("windows-1251")
        val books = mapOf(
            "other encoding" to epub("<dc:title>Книга</dc:title>$COVER", head = "<?xml version=\"1.0\" encoding=\"windows-1251\"?>", encode = { it.toByteArray(windows) }),
            "wrong encoding" to epub("<dc:title>Книга</dc:title>$COVER", encode = { it.toByteArray(windows) }),
            "utf-16" to epub(encode = { it.toByteArray(Charsets.UTF_16) }),
            "no head" to epub(head = ""),
            "cdata" to epub("<dc:title><![CDATA[A & B]]></dc:title>$COVER"),
            "inner" to epub("<dc:title>A <b>bold</b> title</dc:title>$COVER"),
            "torn" to epub("<dc:title>A<!-- x -->B</dc:title>$COVER"),
            "named" to epub("<dc:title>A&nbsp;B &hellip;</dc:title>$COVER"),
            "windows character" to epub("<dc:title>A&#150;B</dc:title>$COVER"),
            "lonely ampersand" to epub("<dc:title>A & B</dc:title>$COVER"),
            "doctype" to epub(head = "<?xml version=\"1.0\"?><!DOCTYPE package [<!ENTITY a \"b\">]>"),
            "prefix" to epub("<opf:title>P</opf:title>$COVER"),
            "capitals" to epub("<DC:TITLE>P</DC:TITLE>$COVER"),
            "spaces only" to epub("<dc:title>   </dc:title>$COVER"),
            "long" to epub("$TITLE<dc:description>${"word  word\n".repeat(4000)}</dc:description>"),
            "strange number" to epub("$TITLE<meta name=\"calibre:series\" content=\"Row\"/><meta name=\"calibre:series_index\" content=\" -2,5x\"/>"),
            "series twice encoded" to epub("$TITLE<meta name=\"calibre:series\" content=\"A &amp;amp; B\"/>"),
            "no cover" to epub("<dc:title>x</dc:title><dc:language>en</dc:language>"),
            "missing cover" to epub("<dc:title>x</dc:title><meta name=\"cover\" content=\"nothing\"/>"),
            "cover by address" to epub("<dc:title>x</dc:title><meta name=\"cover\" content=\"images/c.png\"/>"),
            "cover is no picture" to epub(cover = "no picture at all, only text".encodeToByteArray()),
            "torn cover" to epub(cover = picture.copyOf(picture.size / 2)),
            "escaped path" to epub(items = ITEMS.replace("images/c.png", "images/%63.png")),
            "path upwards" to epub(items = ITEMS.replace("images/c.png", "../OEBPS/images/c.png")),
            "few details" to epub(""),
            "two covers" to epub(items = ITEMS + "<item id=\"c\" href=\"a.xhtml\" media-type=\"application/xhtml+xml\"/>"),
        )
        compareMade(books)
    }

    @Test
    fun whoeverIsEncryptedIsLeftToOthers() {
        val rights = "<encryption/>".encodeToByteArray()
        for (name in listOf("META-INF/encryption.xml", "META-INF/rights.xml", "META-INF/license.lcpl"))
            assertNull(name, TestEngine.run { quickly(TestEngine.file("details-locked.epub", epub(more = mapOf(name to rights)))) })
    }

    @Test
    fun damagedFilesAreLeftToTheEngine() = TestEngine.run {
        val good = epub()
        for (length in listOf(0, 3, 30, good.size / 2, good.size - 30, good.size - 1))
            assertNull("$length", quickly(TestEngine.file("details-short.epub", good.copyOf(length))))
        // Nothing of what is written in the file may lead out of it
        val random = java.util.Random(1)
        repeat(3000) {
            val bad = good.clone()
            repeat(1 + random.nextInt(4)) { bad[if (random.nextBoolean()) bad.size - 1 - random.nextInt(600) else random.nextInt(bad.size)] = random.nextInt(256).toByte() }
            quickly(TestEngine.file("details-bad.epub", bad))
        }
    }

    @Test
    fun manyAtOnceFindTheSame() {
        val file = TestEngine.file("details-many.epub", epub("$TITLE<dc:creator>Anna</dc:creator>"))
        val expected = TestEngine.run { describe(quickly(file)) }!!
        val found = java.util.concurrent.ConcurrentLinkedQueue<String?>()
        List(4) { Thread { repeat(200) { found.add(describe(quickly(file))) } }.apply { start() } }.forEach { it.join() }
        assertEquals(setOf(expected), found.toSet())
        assertEquals(800, found.size)
    }

    @Test
    fun itsHashIsThatOfJava() {
        TestEngine.engine
        val data = ByteArray(200_001) { (it * 31 shr 3).toByte() }
        val own = ReaderEngines.newSha256()
        fun java(size: Int) = MessageDigest.getInstance("SHA-256").apply { update(data, 0, size) }.digest().toList()
        for (size in listOf(0, 1, 55, 56, 63, 64, 65, 119, 128, 16_384, 16_385, data.size)) {
            own.update(data, 0, size)
            assertEquals("$size", java(size), own.digest().toList())
        }
        // In pieces
        var done = 0
        var step = 1
        while (done < data.size) {
            own.update(data, done, minOf(step, data.size - done))
            done += step
            step = step * 7 % 20_011
        }
        assertEquals(java(data.size), own.digest().toList())
        own.update(1)
        own.reset()
        for (i in 0 until 100) own.update(data[i])
        assertEquals(java(100), own.digest().toList())
    }

    @Test
    fun realBooks() {
        compare(listOf(TestEngine.book("test.epub")))
        // For a look at many more: -Druina.compare=<folder>
        val folder = System.getProperty("ruina.compare")?.let(::File) ?: return
        val files = folder.walk().filter { it.isFile && it.extension.equals("epub", ignoreCase = true) }.toList()
        val quick = compare(files)
        println("$folder: ${quick.size} of ${files.size} without the engine")
        files.filter { it.name !in quick }.take(20).forEach { println("  ${it.name}") }
    }

    private companion object {
        const val FINGERPRINT = "sha256:0123"
        const val COVER = "<meta name=\"cover\" content=\"c\"/>"
        const val TITLE = "<dc:title>A title</dc:title>$COVER"
        const val ITEMS = "<item id=\"a\" href=\"a.xhtml\" media-type=\"application/xhtml+xml\"/>\n<item id=\"c\" href=\"images/c.png\" media-type=\"image/png\"/>"
    }
}
