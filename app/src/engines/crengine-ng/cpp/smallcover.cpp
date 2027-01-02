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

#include "smallcover.h"

#include <algorithm>
#include <csetjmp>
#include <cstdio>
#include <cstdlib>

#include <jpeglib.h>

namespace {

const int MAX_SIDE = 20000;
/// For a progressive picture, which is in memory as a whole
const int64_t MAX_PIXELS = 40 * 1000 * 1000;
const int LINES = 16;

struct Failure {
  jpeg_error_mgr manager;
  jmp_buf place;
};

[[noreturn]] void fail(j_common_ptr info) {
  longjmp(reinterpret_cast<Failure *>(info->err)->place, 1);
}

void ignore(j_common_ptr) {
}

/// All that has to be released, outside of the function that longjmp returns to
struct Work {
  jpeg_decompress_struct in{};
  jpeg_compress_struct out{};
  Failure failure{};
  unsigned char *written = nullptr;
  unsigned long writtenSize = 0;
  std::vector<uint8_t> lines;

  ~Work() {
    jpeg_destroy_compress(&out);
    jpeg_destroy_decompress(&in);
    free(written);
  }
};

// No object with a destructor may be made in here: longjmp would leave it behind
bool run(Work &work, const uint8_t *data, size_t size, int side, int quality) {
  jpeg_decompress_struct &in = work.in;
  jpeg_compress_struct &out = work.out;
  if (setjmp(work.failure.place) != 0)
    return false;
  jpeg_create_decompress(&in);
  jpeg_create_compress(&out);
  jpeg_mem_src(&in, data, size);
  if (jpeg_read_header(&in, TRUE) != JPEG_HEADER_OK)
    return false;
  const int longest = std::max(in.image_width, in.image_height);
  if (longest > MAX_SIDE || (int64_t)in.image_width * in.image_height > MAX_PIXELS)
    return false;
  const bool isGray = in.jpeg_color_space == JCS_GRAYSCALE;
  if (!isGray && in.jpeg_color_space != JCS_YCbCr)
    return false;
  // Not to RGB and back
  in.out_color_space = in.jpeg_color_space;
  in.scale_denom = 8;
  in.scale_num = 1;
  while (in.scale_num < 8 && (int64_t)longest * in.scale_num < (int64_t)side * 8)
    in.scale_num++;
  if (!jpeg_start_decompress(&in))
    return false;

  jpeg_mem_dest(&out, &work.written, &work.writtenSize);
  out.image_width = in.output_width;
  out.image_height = in.output_height;
  out.input_components = in.output_components;
  out.in_color_space = in.out_color_space;
  jpeg_set_defaults(&out);
  jpeg_set_quality(&out, quality, TRUE);
  jpeg_start_compress(&out, TRUE);

  const size_t width = (size_t)in.output_width * in.output_components;
  work.lines.resize(width * LINES);
  JSAMPROW rows[LINES];
  for (int i = 0; i < LINES; i++)
    rows[i] = work.lines.data() + width * i;
  while (in.output_scanline < in.output_height) {
    const JDIMENSION count = jpeg_read_scanlines(&in, rows, LINES);
    if (count == 0)
      return false;
    jpeg_write_scanlines(&out, rows, count);
  }
  jpeg_finish_compress(&out);
  jpeg_finish_decompress(&in);
  // A damaged one is completed with grey. Whoever draws it then should decide about it
  return in.err->num_warnings == 0;
}

} // namespace

bool shrinkJpeg(const uint8_t *data, size_t size, int side, int quality, std::vector<uint8_t> &result) {
  if (size < 4 || data[0] != 0xFF || data[1] != 0xD8)
    return false;
  Work work;
  work.in.err = work.out.err = jpeg_std_error(&work.failure.manager);
  work.failure.manager.error_exit = fail;
  work.failure.manager.output_message = ignore;
  if (!run(work, data, size, side, quality))
    return false;
  result.assign(work.written, work.written + work.writtenSize);
  return true;
}
