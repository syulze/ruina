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

import java.security.MessageDigest
import java.util.zip.ZipEntry
import org.eu.nl.syu.yareader.image.CoverSize
import org.eu.nl.syu.yareader.models.BookInfo

/**
 * Entry point of a reader engine.
 *
 * Exactly one engine is compiled into the app, chosen by the Gradle property `readerEngine`.
 * Its sources are in `app/src/engines/<readerEngine>/kotlin` and must define, in this package:
 *
 *     val activeReaderEngine: ReaderEngineProvider
 *
 * Only the start of the app uses that name, to fill [ReaderEngines]. All other code asks [ReaderEngines].
 *
 * Reading positions and bookmarks are saved as the engine made them. An engine that can't read those
 * of another engine must reject them ([EngineDocument.goToPosition] returns false), not fail.
 */
interface ReaderEngineProvider {

    fun createEngine(): ReaderEngine

    /**
     * Create a document object. Can be called on any thread;
     * [EngineDocument.createDocView] must follow on the 'BackgroundThread' thread.
     */
    fun createDocument(): EngineDocument

    /**
     * Finds out what an import has to know of a book without opening it, where that can be done. Called on any thread, for
     * many books at once: only that makes an import fast. Books that are in an archive or encrypted are never asked for.
     *
     * [info] gets the same as from [EngineDocument.updateBookInfo], exactly, and the cover has to be that of
     * [EngineDocument.getBookCoverData], or what [shrinkCover] makes of it if it is above [CoverSize.MAX_UNCHANGED_SIZE].
     *
     * @param input if it has no fingerprint, [info] gets that of the file all the same: it is faster to read the file only once
     * @return null if the book has to be opened for it, or if the fingerprint is missing and can't be found out quickly. [info]
     * must not be used then
     * @param isBrief the cover and the fingerprint are left out. Then only a small part of the file may be read
     */
    fun readDetails(input: EngineInput, name: String, info: BookInfo, isBrief: Boolean = false): BookDetails? = null

    /**
     * Makes a cover smaller, if the engine can do that faster than the system. On any thread.
     *
     * @param side the longest side, in pixels. It may be longer afterwards, but not shorter, unless it was before
     * @param quality of the JPEG that this returns, 1..100
     * @return null if the system has to do it
     */
    fun shrinkCover(data: ByteArray, side: Int, quality: Int): ByteArray? = null

    /**
     * For the fingerprints of books, see [ReaderEngines.newSha256]. An engine that has a faster one than Java can give that. On any thread.
     */
    fun createSha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

    /** Rendering mode for books that are opened for the first time */
    val defaultRenderingMode: EngineRenderingMode

    /** Rendering mode compatible with old versions of the engine, null if there is none */
    val legacyRenderingMode: EngineRenderingMode?

    fun isLegacyRenderingMode(mode: EngineRenderingMode): Boolean

    /** Files in an archive. The engine may support more formats than zip. */
    fun getArchiveItems(archivePath: String?): List<ZipEntry>

    fun getAvailableFontWeight(fontFace: String): IntArray

    fun getAvailableSynthFontWeight(): IntArray

    /** Name of the language for the user, empty if unknown. */
    fun getHumanReadableLocaleName(langTag: String): String
}

/**
 * Where the native library of the engine is. Set before the engine is used for the first time. Null where the system finds it
 * by its name, as Android does.
 */
@Volatile
var libraryFile: java.io.File? = null

/** The engine in use. It is set once at the start of the app, so that shared code doesn't depend on an engine's sources. */
object ReaderEngines {
    lateinit var active: ReaderEngineProvider

    /** See [ReaderEngineProvider.shrinkCover]. */
    fun shrinkCover(data: ByteArray, side: Int, quality: Int): ByteArray? = if (::active.isInitialized) active.shrinkCover(data, side, quality) else null

    /** The fastest there is for the contents of whole files. */
    fun newSha256(): MessageDigest = if (::active.isInitialized) active.createSha256() else MessageDigest.getInstance("SHA-256")
}
