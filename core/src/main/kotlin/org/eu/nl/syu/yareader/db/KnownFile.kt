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

import org.eu.nl.syu.yareader.models.BookInfo

/**
 * What the library knows about the file of a book.
 *
 * @property path its address in the database
 * @property isOnlyListed see [BookInfo.isOnlyListed]
 * @property isMissing see [BookInfo.isFileMissing]
 * @property hasFingerprint the import of a big book leaves it out at first, see [org.eu.nl.syu.yareader.library.BookCompletion]
 */
class KnownFile(
    val bookId: Long, val path: String, val size: Long, val isOnlyListed: Boolean, val isMissing: Boolean, val hasFingerprint: Boolean
)

/** What a book gets after its import. [path] is the one of the file that was read: it may be another one by now. */
class CompletedBook(val bookId: Long, val path: String, val fingerprint: String, val cover: ByteArray?)
