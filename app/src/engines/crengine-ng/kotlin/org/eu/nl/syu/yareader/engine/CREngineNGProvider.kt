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
import org.eu.nl.syu.yareader.models.BookInfo

/** The engine compiled into the app, see [ReaderEngineProvider]. */
val activeReaderEngine: ReaderEngineProvider = CREngineNGProvider

/** crengine-ng, the default engine. */
object CREngineNGProvider : ReaderEngineProvider {

    // Older DOM versions do not support the enhanced block rendering
    private const val FIRST_ENHANCED_DOM_VERSION = 20180524

    override fun createEngine(): ReaderEngine = CREngineNGBinding()

    override fun createDocument(): EngineDocument = LVDocViewWrapper()

    override fun readDetails(input: EngineInput, name: String, info: BookInfo, isBrief: Boolean): BookDetails? =
        if (name.endsWith(".epub", ignoreCase = true)) CREngineNGBinding.readDetails(input, info, isBrief) else null

    override fun shrinkCover(data: ByteArray, side: Int, quality: Int): ByteArray? = CREngineNGBinding.shrinkJpeg(data, side, quality)

    override fun createSha256(): MessageDigest = EngineSha256.create() ?: super.createSha256()

    // Not in the constructor: reading the version loads the native library
    override val defaultRenderingMode by lazy {
        EngineRenderingMode(
            CREngineNGBinding.DOM_VERSION_CURRENT,
            CREngineNGBinding.BLOCK_RENDERING_FLAGS_WEB
        )
    }

    override val legacyRenderingMode = EngineRenderingMode(
        CREngineNGBinding.DOM_VERSION_LEGACY,
        CREngineNGBinding.BLOCK_RENDERING_FLAGS_LEGACY
    )

    override fun isLegacyRenderingMode(mode: EngineRenderingMode): Boolean =
        mode.blockRenderingFlags == CREngineNGBinding.BLOCK_RENDERING_FLAGS_LEGACY ||
                mode.domVersion < FIRST_ENHANCED_DOM_VERSION

    override fun getArchiveItems(archivePath: String?): List<ZipEntry> =
        CREngineNGBinding.getArchiveItems(archivePath)

    override fun getAvailableFontWeight(fontFace: String): IntArray =
        CREngineNGBinding.getAvailableFontWeight(fontFace)

    override fun getAvailableSynthFontWeight(): IntArray =
        CREngineNGBinding.getAvailableSynthFontWeight()

    override fun getHumanReadableLocaleName(langTag: String): String =
        CREngineNGBinding.getHumanReadableLocaleName(langTag)
}
