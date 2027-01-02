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

package org.eu.nl.syu.yareader.engine

import java.io.File
import java.util.regex.Pattern
import java.util.zip.ZipEntry
import org.eu.nl.syu.yareader.core.AppResources
import org.eu.nl.syu.yareader.core.BackgroundThread
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.core.Triplet
import org.eu.nl.syu.yareader.core.Utils
import org.eu.nl.syu.yareader.core.ProgramLogging
import org.eu.nl.syu.yareader.dictionary.HyphenationDict
import org.eu.nl.syu.yareader.dictionary.LanguagesRegistry
import org.eu.nl.syu.yareader.image.CoverSize
import org.eu.nl.syu.yareader.models.BookInfo
import org.eu.nl.syu.yareader.models.DocumentFormat

@org.eu.nl.syu.yareader.engine.UsedInJNI
class CREngineNGBinding : ReaderEngine {

    enum class FontFamily(@org.eu.nl.syu.yareader.engine.UsedInJNI private val code: Int) {
        // In JNI, we cannot access the hidden "ordinal" field on all platforms,
        //  so we introduce our own "code" field to distinguish the values from each other.
        ANY(0),
        SERIF(1),
        SANS_SERIF(2),
        CURSIVE(3),
        FANTASY(4),
        MONOSPACE(5)
    }

    private var mEngineDataReady = false
    private var mResources: AppResources? = null
    private var mDataDir: File = File(".")
    private val mSyncObject = Any()

    /**
     * Set up dictionaries, fonts and the cache of the engine. Does nothing if this is already done.
     *
     * Runs in the background thread as everything that uses the engine: its font manager is shared.
     *
     * @param fontFolders folders with fonts besides the one of the user
     */
    override fun setup(folders: EngineFolders, resources: AppResources, fontFolders: List<File>) {
        BackgroundThread.ensureBackground()
        if (mEngineDataReady)
            return
        mResources = resources
        if (setupAppDataDir(folders.data)) {
            // add hyphenation dictionaries found in application directory
            val added = LanguagesRegistry.addFromDir(File(mDataDir, "hyph"))
            log.verbose("added $added extra hyphenation dictionaries")
            // register hyphenation dictionaries (both files & builtins)
            setupHyphenations_native(LanguagesRegistry.dictionaries())
            // register the fonts of the user
            initFontsFromDir(File(mDataDir, "fonts"))
        } else {
            log.error("Failed to initialize application data directory!")
        }
        // init cache directory
        if (!setupEngineCacheDir(folders.cache)) {
            log.error("Failed to initialize engine cache directory!")
        }
        for (dir in fontFolders)
            initFontsFromDir(dir)
        if (isPdfSupportEnabled())
            folders.pdfFonts()?.let { setPdfFontDir_native(it.absolutePath) }
        mEngineDataReady = true
    }

    override fun initFontsFromDir(dir: File): Boolean {
        return initFontsFromDir(dir.absolutePath)
    }

    override fun initFontsFromDir(dir: String): Boolean {
        synchronized(mSyncObject) {
            return initFontsFromDir_native(dir)
        }
    }

    override fun addSystemFonts(): Boolean = synchronized(mSyncObject) { registerSystemFonts_native(getFontFaceList_native()) }

    override fun getFontFaceList(): Array<String> {
        synchronized(mSyncObject) {
            return getFontFaceList_native()
        }
    }

    override fun getFontFaceListFiltered(family: EngineFontFamily, langTag: String): Array<String> {
        synchronized(mSyncObject) {
            return getFontFaceListFiltered_native(FontFamily.valueOf(family.name), langTag)
        }
    }

    private fun setupAppDataDir(dir: File): Boolean {
        mDataDir = dir
        var res = mDataDir.canRead() && mDataDir.canWrite()
        if (res) {
            val extra_css = File(mDataDir, "css")
            res = extra_css.exists() || extra_css.mkdirs()
        }
        if (res) {
            val extra_hyph = File(mDataDir, "hyph")
            res = extra_hyph.exists() || extra_hyph.mkdirs()
        }
        if (res) {
            val extra_backgrounds = File(mDataDir, "backgrounds")
            res = extra_backgrounds.exists() || extra_backgrounds.mkdirs()
        }
        if (res) {
            val extra_fonts = File(mDataDir, "fonts")
            res = extra_fonts.exists() || extra_fonts.mkdirs()
        }
        if (res) {
            val logs_dir = File(mDataDir, "logs")
            res = logs_dir.exists() || logs_dir.mkdirs()
        }
        if (res) {
            val tts_dir = File(mDataDir, "tts")
            res = tts_dir.exists() || tts_dir.mkdirs()
        }
        return res
    }

    private fun setupEngineCacheDir(cache: File): Boolean {
        val dir = File(cache, "engineCache")
        return (dir.exists() || dir.mkdirs()) && dir.canRead() && dir.canWrite() &&
            setCacheDir_native(dir.absolutePath, CACHE_DIR_SIZE)
    }

    @org.eu.nl.syu.yareader.engine.UsedInJNI
    @SuppressWarnings("unused")        // used in jni
    fun loadHyphDictData(code: String?): ByteArray? {
        var data: ByteArray? = null
        val dict = LanguagesRegistry.byCode(code)
        if (HyphenationDict.HYPH_DICT == dict.type) {
            val resource = dict.resource
            val file = dict.file
            if (null != resource) {
                data = mResources?.read(resource)
            } else if (null != file) {
                data = Utils.readFromFile(file)
            }
        }
        return data
    }

    override fun getBookCoverData(input: EngineInput, name: String, entryInArchive: String?): ByteArray? {
        BackgroundThread.ensureBackground()
        val document = LVDocViewWrapper()
        document.createDocView()
        try {
            return if (document.loadDocument(input, name, entryInArchive, true)) document.getBookCoverData() else null
        } finally {
            document.recycle()
        }
    }

    override fun drawPdfCover(input: EngineInput, name: String, maxWidth: Int, maxHeight: Int, allocator: PixelAllocator): PixelTarget? {
        BackgroundThread.ensureBackground()
        synchronized(mSyncObject) {
            return drawPdfCover_native(input.path, input.bytes, input.descriptor, name, maxWidth, maxHeight, allocator)
        }
    }

    override fun isPdfSupportEnabled(): Boolean {
        return isPdfSupportEnabled_native()
    }

    /**
     * Draw book cover into bitmap buffer.
     * If cover image specified, this image will be drawn (resized to buffer size).
     * If no cover image, default cover will be drawn, with author, title, series.
     *
     * @param data         is coverpage image data bytes, or null or empty array if no cover image
     * @param maxSize      is maximum cover size
     * @param respectAspectRatio specify to respect aspect ration
     * @param fontFace     is font face to use.
     * @param title        is book title.
     * @param authors      is book authors list
     * @param seriesName   is series name
     * @param seriesNumber is series number
     * @param allocator    makes the memory for the cover
     * @return the cover, null if it could not be drawn
     */
    override fun drawBookCover(
        data: ByteArray?,
        maxWidth: Int,
        maxHeight: Int,
        respectAspectRatio: Boolean,
        fontFace: String?,
        title: String?,
        authors: String?,
        seriesName: String?,
        seriesNumber: Int,
        allocator: PixelAllocator
    ): PixelTarget? {
        BackgroundThread.ensureBackground()
        synchronized(mSyncObject) {
            return drawBookCover_native(
                data,
                maxWidth,
                maxHeight,
                respectAspectRatio,
                fontFace,
                title,
                authors,
                seriesName,
                seriesNumber,
                allocator
            )
        }
    }

    fun listFiles(dir: File): Array<File?>? {
        return listFiles_native(dir)
    }

    fun recycle() {
        engineCleanup_native()
    }

    override fun setLogLevel(level: Int) {
        setLogLevel_native(level)
    }

    /** @param exceptFaces names of fonts that are known already */
    private external fun registerSystemFonts_native(exceptFaces: Array<String>): Boolean

    private external fun engineInit_native(logLevel: Int, systemFontDir: String?)
    private external fun engineCleanup_native()
    private external fun setLogLevel_native(level: Int)
    private external fun setCacheDir_native(path: String, size: Long): Boolean
    private external fun setupHyphenations_native(values: Array<HyphenationDict>): Boolean
    private external fun getFontFaceList_native(): Array<String>
    private external fun getFontFaceListFiltered_native(
        family: FontFamily,
        langTag: String
    ): Array<String>

    private external fun initFontsFromDir_native(dir: String): Boolean
    private external fun drawPdfCover_native(
        path: String?,
        bytes: ByteArray?,
        descriptor: Int,
        name: String,
        maxWidth: Int,
        maxHeight: Int,
        allocator: PixelAllocator
    ): PixelTarget?
    private external fun isPdfSupportEnabled_native(): Boolean

    /** The folder with the standard fonts, which a PDF may use without having them in it. */
    private external fun setPdfFontDir_native(dir: String)
    private external fun drawBookCover_native(
        data: ByteArray?,
        maxWidth: Int,
        maxHeight: Int,
        respectAspectRatio: Boolean,
        fontFace: String?,
        title: String?,
        authors: String?,
        seriesName: String?,
        seriesNumber: Int,
        allocator: PixelAllocator
    ): PixelTarget?
    private external fun listFiles_native(dir: File): Array<File?>?

    companion object {
        private val log = SRLog.create("crbind")
        private const val CACHE_DIR_SIZE: Long = 524288000 // 500Mb
        private val mSyncObject: Any = Any()

        /**
         * Where the system has its fonts; null to use only those of the app, or where the system is asked instead
         * ([addSystemFonts]). Tests need that: otherwise the layout would depend on the device. Read when the engine is made.
         */
        var systemFontDir: String? = "/system/fonts/".takeIf { File(it).isDirectory }

        // See <crengine-ng>/include/lvrend.h
        const val BLOCK_RENDERING_FLAGS_LEGACY = 0
        const val BLOCK_RENDERING_FLAGS_WEB = 0x7FFFFFFF

        const val DOM_VERSION_LEGACY = 0

        // Current version of DOM parsing engine (See <crengine-ng>/include/lvtinydom_common.h)
        val DOM_VERSION_CURRENT: Int

        @org.eu.nl.syu.yareader.engine.UsedInJNI
        @JvmStatic
        fun getArchiveItems(zipFileName: String?): ArrayList<ZipEntry> {
            var array: Array<Triplet<String?, Long?, Long?>?>?
            synchronized(mSyncObject) {
                array = getArchiveItems_native(zipFileName)
            }
            val list: ArrayList<ZipEntry> = ArrayList()
            array?.let {
                for (item in it) {
                    if (item?.field1 != null) {
                        val e = ZipEntry(item.field1)
                        e.size = item.field2 ?: 0
                        e.compressedSize = item.field3 ?: 0
                        list.add(e)
                    }
                }
            }
            return list
        }

        /** See [ReaderEngineProvider.readDetails]. Not synchronized: the native code for it shares nothing. */
        internal fun readDetails(input: EngineInput, info: BookInfo, isBrief: Boolean): BookDetails? {
            val texts = arrayOfNulls<String>(7)
            val isHashWanted = input.fingerprint == null && !isBrief
            // The first two are for the results: the number in the series, and the size of the file
            val numbers = longArrayOf(0, 0, CoverSize.MAX_UNCHANGED_SIZE.toLong(), CoverSize.MIN_DIMENSION.toLong(), CoverSize.JPEG_QUALITY.toLong())
            val cover = when (input) {
                is EngineInput.OnDisk -> readDetails_native(input.file.path, -1, isHashWanted, !isBrief, texts, numbers)
                is EngineInput.Opened -> readDetails_native(null, input.descriptor, isHashWanted, !isBrief, texts, numbers)
                is EngineInput.InMemory -> null
            } ?: return null
            val (title, authors, series, language, keywords) = texts
            info.title = title
            info.authors = namesIn(authors)
            info.series = series?.ifEmpty { null }
            info.seriesNumber = numbers[0].toInt().takeIf { it != 0 && info.series != null }
            info.language = language
            info.keywords = namesIn(keywords)
            info.description = texts[5]
            info.format = DocumentFormat.EPUB
            info.fileInfo.fingerprint = input.fingerprint ?: if (isHashWanted) "sha256:${texts[6]}" else null
            info.reApplyExtraData()
            return BookDetails(LoadedFile().apply { size = numbers[1] }, cover.takeUnless { isBrief })
        }

        // For EngineSha256. The state of a hash is in the array
        internal fun startHash(): ByteArray? = startHash_native()
        internal fun updateHash(state: ByteArray, data: ByteArray, offset: Int, length: Int) = updateHash_native(state, data, offset, length)
        internal fun finishHash(state: ByteArray): ByteArray = finishHash_native(state)

        /** As CRJNIEnv::updateBookInfo() does it. */
        private fun namesIn(list: String?): Set<String>? =
            list.orEmpty().split(',').mapNotNullTo(HashSet()) { name -> name.trim(' ', '\t').ifEmpty { null } }.ifEmpty { null }

        /**
         * Adds hyphens to the specified string using a soft hyphen for the specified language
         * @param langTag language tag (ISO-639)
         * @param src source string
         * @return string with spaced hyphens if successful, null if the specified language is not supported
         */
        @JvmStatic
        fun hyphenate(langTag: String, src: String): String? {
            var startPos: Int
            var endPos: Int
            val delimiterPattern = Pattern.compile("(\\p{Punct}*[\\h\\s]+\\p{Punct}*|\\p{Punct}+)")
            var tail = src
            var word: String
            var hyphenated = ""
            var hyphenatedWord: String?
            var delimiter: String?
            var invalid = false
            while (tail.isNotEmpty()) {
                val matcher = delimiterPattern.matcher(tail)
                if (matcher.find()) {
                    startPos = matcher.start(1)
                    endPos = matcher.end(1)
                    if (startPos in 0..<endPos) {
                        delimiter = matcher.group(1)
                        if (!delimiter.isNullOrEmpty()) {
                            word = tail.substring(0, startPos)
                            if (word.isEmpty()) {
                                hyphenated += delimiter
                                tail = tail.substring(endPos)
                                continue
                            }
                            hyphenatedWord = hyphenateWord_native(langTag, word)
                            if (null != hyphenatedWord) {
                                hyphenated += hyphenatedWord + delimiter
                                tail = tail.substring(endPos)
                                continue
                            } else {
                                invalid = true
                            }
                        }
                    }
                }
                break
            }
            if (!invalid && tail.isNotEmpty()) {
                // hyphenate string tail
                hyphenatedWord = hyphenateWord_native(langTag, tail)
                if (null != hyphenatedWord) {
                    hyphenated += hyphenatedWord
                } else {
                    invalid = true
                }
            }
            return if (!invalid) hyphenated else null
        }

        @JvmStatic
        fun getAvailableFontWeight(fontFace: String): IntArray {
            synchronized(mSyncObject) {
                return getAvailableFontWeight_native(fontFace)
            }
        }

        @JvmStatic
        fun getAvailableSynthFontWeight(): IntArray {
            synchronized(mSyncObject) {
                return getAvailableSynthFontWeight_native()
            }
        }

        @JvmStatic
        fun getHumanReadableLocaleName(langTag: String): String {
            synchronized(mSyncObject) {
                return getHumanReadableLocaleName_native(langTag)
            }
        }

        /**
         * @param texts gets title, authors, series, language, keywords, description, and the hash of the file if it [isHashWanted]
         * @param numbers gets the number in the series and the size of the file. Says from which size on covers are made smaller, and their new side and quality
         * @return the cover; null if the engine has to read the book
         */
        @JvmStatic
        private external fun readDetails_native(
            path: String?, descriptor: Int, isHashWanted: Boolean, isCoverWanted: Boolean, texts: Array<String?>, numbers: LongArray
        ): ByteArray?

        /** See [ReaderEngineProvider.shrinkCover]. On any thread. */
        internal fun shrinkJpeg(data: ByteArray, side: Int, quality: Int): ByteArray? = shrinkJpeg_native(data, side, quality)

        @JvmStatic
        private external fun shrinkJpeg_native(data: ByteArray, side: Int, quality: Int): ByteArray?

        @JvmStatic
        private external fun startHash_native(): ByteArray?

        @JvmStatic
        private external fun updateHash_native(state: ByteArray, data: ByteArray, offset: Int, length: Int)

        @JvmStatic
        private external fun finishHash_native(state: ByteArray): ByteArray

        @JvmStatic
        private external fun getArchiveItems_native(arcName: String?): Array<Triplet<String?, Long?, Long?>?>?

        @JvmStatic
        private external fun getDOMVersionCurrent_native(): Int

        /**
         * Adds hyphens to the specified word using a soft hyphen for the specified language
         * @param langTag language tag (ISO-639)
         * @param word source string
         * @return string with spaced hyphens if successful, null if the specified language is not supported
         */
        @JvmStatic
        private external fun hyphenateWord_native(langTag: String, word: String): String?

        @JvmStatic
        private external fun getAvailableFontWeight_native(fontFace: String): IntArray

        @JvmStatic
        private external fun getAvailableSynthFontWeight_native(): IntArray

        @JvmStatic
        private external fun getHumanReadableLocaleName_native(langTag: String): String

        init {
            libraryFile?.let { System.load(it.absolutePath) } ?: System.loadLibrary("crengine_ng_jni")
            DOM_VERSION_CURRENT = getDOMVersionCurrent_native()
        }
    }

    init {
        engineInit_native(ProgramLogging.currentEngineLevel().engineLevel, systemFontDir)
    }
}
