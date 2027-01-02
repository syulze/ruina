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

package org.eu.nl.syu.yareader.image

import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.engine.ReaderEngines

/**
 * How big the cover of a book may be in the database.
 *
 * Android can't read a row of a database that is bigger than 2 MB: such a cover could be written, but never read. That
 * matters on every platform, because databases can travel.
 */
object CoverSize {
    private val log = SRLog.create("coversize")

    /** Covers up to this size are stored as they are. */
    const val MAX_UNCHANGED_SIZE = 512 * 1024

    /** Bigger ones can't be stored at all. */
    const val MAX_STORED_SIZE = 1_900_000

    /** Enough for a full screen preview, pixels. */
    const val MAX_DIMENSION = 2000

    /** A cover that is made smaller keeps at least this many. */
    const val MIN_DIMENSION = MAX_DIMENSION * 3 / 4

    /** Of 100. */
    const val JPEG_QUALITY = 88

    /** @return the same data if it is small or if [shrink] can't make it smaller */
    fun limit(data: ByteArray, shrink: (ByteArray) -> ByteArray?): ByteArray {
        if (data.size <= MAX_UNCHANGED_SIZE)
            return data
        return try {
            (ReaderEngines.shrinkCover(data, MIN_DIMENSION, JPEG_QUALITY) ?: shrink(data))?.takeIf { it.size < data.size } ?: data
        } catch (e: Exception) {
            log.error("cannot shrink a cover of ${data.size} bytes", e)
            data
        } catch (e: OutOfMemoryError) {
            log.error("not enough memory to shrink a cover of ${data.size} bytes")
            data
        }
    }

    /**
     * @return power of two that brings the longest side close to, but not far below, MAX_DIMENSION
     */
    fun sampleSize(longestSide: Int): Int {
        var size = 1
        while (longestSide / (size * 2) >= MIN_DIMENSION)
            size *= 2
        return size
    }
}
