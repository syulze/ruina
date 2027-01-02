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

#ifndef EPUBDETAILS_H
#define EPUBDETAILS_H

#include <cstdint>
#include <string>
#include <vector>

/**
 * What an import wants to know of an EPUB, without the engine: that can only read one book after the other, and builds whole
 * documents for a few lines. This uses nothing that is shared, so many threads can read at once.
 *
 * It must find exactly what the engine finds. So it only reads books that are made as simply as most are, and leaves all
 * others to the engine. Never teach it to guess. EpubDetailsTest compares both.
 */
struct EpubDetails {
  /// UTF-8, as the engine has them: authors and keywords are still to be split at the commas
  std::string title, authors, series, language, keywords, description;
  int seriesNumber = 0;
  std::vector<uint8_t> cover;
  int64_t size = 0;
  /// SHA-256 of the whole file as hexadecimal digits, if it was asked for
  std::string hash;
};

/// Which covers are made smaller, see shrinkJpeg(). None is if maxSize is 0
struct CoverLimit {
  size_t maxSize = 0;
  int side = 0;
  int quality = 0;
};

/// @param descriptor of the file; neither closed nor moved
/// @param withHash not for very big files, and only if the processor is fast at it
/// @param withCover otherwise the cover is not even looked for
/// @return false if the engine has to read the book
bool readEpubDetails(int descriptor, bool withHash, bool withCover, const CoverLimit &limit, EpubDetails &details);

#endif // EPUBDETAILS_H
