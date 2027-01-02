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

#ifndef SMALLCOVER_H
#define SMALLCOVER_H

#include <cstddef>
#include <cstdint>
#include <vector>

/**
 * Makes a JPEG smaller, for the covers of an import. Reading, scaling and writing are one: libjpeg can leave out what a smaller
 * picture doesn't show, and never more than a few lines are in memory. That is several times faster than to draw it.
 *
 * Shares nothing, so many threads can do it at once.
 *
 * @param side the longest side won't get shorter than this, and not much longer
 * @param quality 1..100
 * @return false if it is no JPEG, damaged, or of an unusual kind. Something else has to try it then
 */
bool shrinkJpeg(const uint8_t *data, size_t size, int side, int quality, std::vector<uint8_t> &result);

#endif // SMALLCOVER_H
