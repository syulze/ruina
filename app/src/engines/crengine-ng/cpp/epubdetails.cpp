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

#include "epubdetails.h"
#include "smallcover.h"

#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>

#include <zlib.h>

#include <lvfasthash.h>

namespace {

typedef std::vector<uint8_t> Bytes;

/// More than any sensible book has. The engine can take its time for the others
const uint32_t MAX_DIRECTORY = 8u << 20;
const uint32_t MAX_XML = 4u << 20;
/// Many are in memory at once
const uint32_t MAX_COVER = 4u << 20;

/// Nobody can stop this while it reads
const int64_t MAX_HASHED = 64 << 20;

/// Engine: EPUB_META_MAX_ITER
const size_t MAX_META = 50;

/// The engine divides longer texts (TEXT_SPLIT_SIZE), and then treats the spaces of each part on its own
const size_t MAX_TEXT = 8000;

uint32_t u16(const uint8_t *p) { return p[0] | (uint32_t)p[1] << 8; }
uint32_t u32(const uint8_t *p) { return u16(p) | u16(p + 2) << 16; }
uint32_t be16(const uint8_t *p) { return (uint32_t)p[0] << 8 | p[1]; }
uint32_t be32(const uint8_t *p) { return be16(p) << 16 | be16(p + 2); }

// ---------------------------------------------------------------- The archive

class Zip {
  struct Entry {
    uint32_t nameStart, nameLength, method, packed, size, offset;
    bool isFolder;
  };

  int m_fd;
  int64_t m_size;
  Bytes m_directory;
  std::vector<Entry> m_entries;

  bool readAt(int64_t offset, void *to, size_t count) const {
    if (offset < 0 || offset + (int64_t)count > m_size)
      return false;
    size_t done = 0;
    while (done < count) {
      const ssize_t n = pread64(m_fd, (char *)to + done, count - done, offset + (int64_t)done);
      if (n < 0 && errno == EINTR)
        continue;
      if (n <= 0)
        return false;
      done += (size_t)n;
    }
    return true;
  }

  const Entry *find(const std::string &name) const {
    for (const Entry &e : m_entries)
      if (e.nameLength == name.size() && memcmp(&m_directory[e.nameStart], name.data(), name.size()) == 0)
        return &e;
    return nullptr;
  }

public:
  Zip(int fd, int64_t size) : m_fd(fd), m_size(size) {}

  bool open() {
    uint8_t start[4];
    if (!readAt(0, start, 4) || u32(start) != 0x04034b50)
      return false;
    // Without a comment that is longer than most
    uint8_t tail[1006];
    const size_t count = m_size < (int64_t)sizeof(tail) ? (size_t)m_size : sizeof(tail);
    const int64_t tailStart = m_size - (int64_t)count;
    if (!readAt(tailStart, tail, count))
      return false;
    int end = -1;
    for (int i = (int)count - 4; i >= 0 && end < 0; i--) {
      const uint32_t mark = u32(tail + i);
      if (mark == 0x06064b50) // ZIP64
        return false;
      if (mark == 0x06054b50)
        end = i;
    }
    if (end < 0 || end + 22 > (int)count)
      return false;
    const uint32_t offset = u32(tail + end + 16);
    const int64_t length = tailStart + end - (int64_t)offset;
    if (offset == 0xFFFFFFFF || length < 46 || length > MAX_DIRECTORY)
      return false;
    m_directory.resize((size_t)length);
    if (!readAt(offset, m_directory.data(), m_directory.size()))
      return false;
    size_t pos = 0;
    while (pos < m_directory.size()) {
      if (pos + 46 > m_directory.size())
        return false;
      const uint8_t *h = &m_directory[pos];
      if (u32(h) != 0x02014b50)
        return false;
      Entry e;
      e.method = u16(h + 10);
      e.packed = u32(h + 20);
      e.size = u32(h + 24);
      e.nameLength = u16(h + 28);
      e.nameStart = (uint32_t)pos + 46;
      e.isFolder = (h[38] & 0x10) != 0;
      e.offset = u32(h + 42);
      const size_t next = pos + 46 + e.nameLength + u16(h + 30) + u16(h + 32);
      if (next > m_directory.size() || e.nameLength > 1000 || e.packed == 0xFFFFFFFF || e.size == 0xFFFFFFFF || e.offset == 0xFFFFFFFF)
        return false;
      m_entries.push_back(e);
      pos = next;
    }
    return true;
  }

  bool has(const std::string &name) const { return find(name) != nullptr; }

  bool read(const std::string &name, uint32_t limit, Bytes &to) const {
    const Entry *e = find(name);
    if (e == nullptr || e->isFolder || e->size == 0 || e->size > limit || e->packed > limit + 1024)
      return false;
    uint8_t header[30];
    if (!readAt(e->offset, header, sizeof(header)) || u32(header) != 0x04034b50)
      return false;
    const int64_t start = (int64_t)e->offset + 30 + u16(header + 26) + u16(header + 28);
    if (e->method == 0) {
      if (e->packed != e->size)
        return false;
      to.resize(e->size);
      return readAt(start, to.data(), to.size());
    }
    if (e->method != 8)
      return false;
    Bytes packed(e->packed);
    if (packed.empty() || !readAt(start, packed.data(), packed.size()))
      return false;
    to.resize(e->size);
    z_stream z;
    memset(&z, 0, sizeof(z));
    if (inflateInit2(&z, -MAX_WBITS) != Z_OK)
      return false;
    z.next_in = packed.data();
    z.avail_in = (uInt)packed.size();
    z.next_out = to.data();
    z.avail_out = (uInt)to.size();
    const int result = inflate(&z, Z_FINISH);
    const bool isWhole = result == Z_STREAM_END && z.avail_out == 0;
    inflateEnd(&z);
    return isWhole;
  }
};

// ---------------------------------------------------------------- XML

/// A part of the file
struct Part {
  const char *start = nullptr;
  size_t length = 0;

  bool is(const char *text) const { return strlen(text) == length && memcmp(start, text, length) == 0; }
};

bool isSpace(char c) { return c == ' ' || c == '\t' || c == '\r' || c == '\n'; }
bool isLetter(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }
bool isNamePart(char c) { return isLetter(c) || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.'; }

bool isSameIgnoringCase(const Part &part, const char *lower) {
  if (part.length != strlen(lower))
    return false;
  for (size_t i = 0; i < part.length; i++) {
    const char c = part.start[i];
    if ((c >= 'A' && c <= 'Z' ? (char)(c + 32) : c) != lower[i])
      return false;
  }
  return true;
}

/// Plain text in UTF-8
bool isText(const Bytes &data, size_t from, bool &isAscii) {
  isAscii = true;
  for (size_t i = from; i < data.size();) {
    const uint8_t c = data[i];
    if (c < 0x80) {
      if (c < 0x20 && c != '\t' && c != '\n' && c != '\r')
        return false;
      i++;
      continue;
    }
    isAscii = false;
    const int more = c >= 0xC2 && c < 0xE0 ? 1 : (c & 0xF0) == 0xE0 ? 2 : c >= 0xF0 && c < 0xF5 ? 3 : 0;
    if (more == 0 || i + more >= data.size())
      return false;
    uint32_t code = c & (0x3F >> more);
    for (int k = 1; k <= more; k++) {
      if ((data[i + k] & 0xC0) != 0x80)
        return false;
      code = code << 6 | (data[i + k] & 0x3F);
    }
    if ((more == 2 && code < 0x800) || (more == 3 && (code < 0x10000 || code > 0x10FFFF)) || (code >= 0xD800 && code < 0xE000) || code == 0xFEFF ||
        (code & 0xFFFE) == 0xFFFE)
      return false;
    i += more + 1;
  }
  return true;
}

void addUtf8(std::string &to, uint32_t code) {
  if (code < 0x80) {
    to += (char)code;
  } else if (code < 0x800) {
    to += (char)(0xC0 | code >> 6);
    to += (char)(0x80 | (code & 0x3F));
  } else if (code < 0x10000) {
    to += (char)(0xE0 | code >> 12);
    to += (char)(0x80 | (code >> 6 & 0x3F));
    to += (char)(0x80 | (code & 0x3F));
  } else {
    to += (char)(0xF0 | code >> 18);
    to += (char)(0x80 | (code >> 12 & 0x3F));
    to += (char)(0x80 | (code >> 6 & 0x3F));
    to += (char)(0x80 | (code & 0x3F));
  }
}

/// Spaces and references as PreProcessXmlString() of the engine treats them
bool decode(const Part &part, bool isAttribute, std::string &to) {
  to.clear();
  to.reserve(part.length);
  bool isAfterSpace = false;
  for (size_t i = 0; i < part.length; i++) {
    char c = part.start[i];
    if (!isAttribute && isSpace(c))
      c = ' ';
    if (c == ' ') {
      if (isAttribute || !isAfterSpace)
        to += c;
      isAfterSpace = true;
      continue;
    }
    isAfterSpace = false;
    if (c != '&') {
      to += c;
      continue;
    }
    const size_t from = i + 1;
    size_t end = from;
    while (end < part.length && end - from < 10 && part.start[end] != ';')
      end++;
    if (end >= part.length || part.start[end] != ';')
      return false;
    const Part name = {part.start + from, end - from};
    if (name.is("amp"))
      to += '&';
    else if (name.is("lt"))
      to += '<';
    else if (name.is("gt"))
      to += '>';
    else if (name.is("quot"))
      to += '"';
    else if (name.is("apos"))
      to += '\'';
    else if (name.length > 1 && name.start[0] == '#') {
      const bool isHex = name.start[1] == 'x';
      const size_t digits = isHex ? 2 : 1;
      if (name.length == digits || name.length - digits > 7)
        return false;
      uint32_t code = 0;
      for (size_t k = digits; k < name.length; k++) {
        const char d = name.start[k];
        const int value = d >= '0' && d <= '9' ? d - '0' : isHex && d >= 'a' && d <= 'f' ? d - 'a' + 10 : isHex && d >= 'A' && d <= 'F' ? d - 'A' + 10 : -1;
        if (value < 0)
          return false;
        code = code * (isHex ? 16 : 10) + (uint32_t)value;
      }
      // The engine takes those from 128 to 159 for characters of Windows
      if (code < 0x20 || (code >= 0x7F && code < 0xA0) || (code >= 0xD800 && code < 0xE000) || (code & 0xFFFE) == 0xFFFE || code > 0x10FFFF)
        return false;
      addUtf8(to, code);
    } else {
      return false;
    }
    i = end;
  }
  return true;
}

/// Engine: lString32::trim()
void trim(std::string &text) {
  size_t from = 0, to = text.size();
  while (from < to && (text[from] == ' ' || text[from] == '\t'))
    from++;
  while (to > from && (text[to - 1] == ' ' || text[to - 1] == '\t'))
    to--;
  text = text.substr(from, to - from);
}

class Xml {
  struct Attribute {
    Part prefix, name, value;
  };

  struct Element {
    Part full, name;
    int parent;
    size_t attributes, attributesEnd;
    Part text;
    int texts, children;
  };

  const Bytes &m_data;
  std::vector<Element> m_elements;
  std::vector<Attribute> m_attributes;

  static bool readName(const char *&p, const char *end, Part &full, Part &prefix, Part &name) {
    const char *start = p;
    prefix = Part();
    name.start = p;
    if (p == end || !isLetter(*p))
      return false;
    while (p < end && (isNamePart(*p) || *p == ':')) {
      if (*p == ':') {
        if (prefix.start != nullptr)
          return false;
        prefix.start = start;
        prefix.length = (size_t)(p - start);
        name.start = p + 1;
      }
      p++;
    }
    name.length = (size_t)(p - name.start);
    full.start = start;
    full.length = (size_t)(p - start);
    return name.length > 0;
  }

  /// Names that the engine treats in a way of its own, whatever the file is
  static bool isSpecial(const Part &name) {
    return isSameIgnoringCase(name, "script") || isSameIgnoringCase(name, "style") || isSameIgnoringCase(name, "head") || isSameIgnoringCase(name, "math") ||
           isSameIgnoringCase(name, "svg") || isSameIgnoringCase(name, "body") || isSameIgnoringCase(name, "html") || isSameIgnoringCase(name, "pre") ||
           isSameIgnoringCase(name, "fictionbook");
  }

  bool readDeclaration(const char *&p, const char *end, bool isAscii) const {
    static const char START[] = "<?xml ";
    if ((size_t)(end - p) < 40 || memcmp(p, START, 6) != 0)
      return false;
    const char *close = p + 6;
    while (close + 1 < end && !(close[0] == '?' && close[1] == '>')) {
      if (*close == '<' || *close == '>')
        return false;
      close++;
    }
    if (close + 1 >= end || close - p > 200)
      return false;
    const std::string text(p, (size_t)(close - p));
    p = close + 2;
    if (text.find("version=") == std::string::npos)
      return false;
    const size_t encoding = text.find("encoding");
    if (encoding == std::string::npos)
      return isAscii;
    if (text.size() < encoding + 16 || text[encoding + 8] != '=')
      return false;
    const char quote = text[encoding + 9];
    if ((quote != '"' && quote != '\'') || text[encoding + 15] != quote)
      return false;
    return isSameIgnoringCase(Part{text.data() + encoding + 10, 5}, "utf-8");
  }

public:
  explicit Xml(const Bytes &data) : m_data(data) {}

  bool parse() {
    const bool hasMark = m_data.size() > 3 && m_data[0] == 0xEF && m_data[1] == 0xBB && m_data[2] == 0xBF;
    bool isAscii;
    if (!isText(m_data, hasMark ? 3 : 0, isAscii))
      return false;
    const char *p = (const char *)m_data.data() + (hasMark ? 3 : 0);
    const char *const end = (const char *)m_data.data() + m_data.size();
    if (!readDeclaration(p, end, isAscii))
      return false;
    int current = -1;
    while (p < end) {
      const char *const text = p;
      while (p < end && *p != '<')
        p++;
      if (p > text) {
        if (current >= 0) {
          Element &e = m_elements[current];
          e.text.start = text;
          e.text.length = (size_t)(p - text);
          e.texts++;
        } else {
          for (const char *c = text; c < p; c++)
            if (!isSpace(*c))
              return false;
        }
      }
      if (p == end)
        break;
      p++;
      if (p == end)
        return false;
      if (*p == '!') {
        // Only comments
        if (end - p < 6 || p[1] != '-' || p[2] != '-' || p[3] == '-' || p[3] == '>')
          return false;
        p += 3;
        while (p + 2 < end && !(p[0] == '-' && p[1] == '-'))
          p++;
        if (p + 2 >= end || p[2] != '>')
          return false;
        p += 3;
        continue;
      }
      if (*p == '/') {
        p++;
        if (current < 0)
          return false;
        const Part &open = m_elements[current].full;
        if ((size_t)(end - p) <= open.length || memcmp(p, open.start, open.length) != 0 || p[open.length] != '>')
          return false;
        p += open.length + 1;
        current = m_elements[current].parent;
        continue;
      }
      Element e;
      Part prefix;
      if (!readName(p, end, e.full, prefix, e.name) || isSpecial(e.name))
        return false;
      if (current < 0)
        for (const Element &other : m_elements)
          if (other.parent < 0)
            return false; // two roots
      e.parent = current;
      e.texts = e.children = 0;
      e.attributes = m_attributes.size();
      bool isClosed = false;
      for (;;) {
        const char *const before = p;
        while (p < end && isSpace(*p))
          p++;
        if (p == end)
          return false;
        if (*p == '>') {
          p++;
          break;
        }
        if (*p == '/') {
          if (p + 1 == end || p[1] != '>')
            return false;
          p += 2;
          isClosed = true;
          break;
        }
        // The engine doesn't see the end of a name at a tab
        if (p == before || *before == '\t')
          return false;
        Attribute a;
        Part full;
        if (!readName(p, end, full, a.prefix, a.name) || p + 1 >= end || *p != '=')
          return false;
        const char quote = p[1];
        if (quote != '"' && quote != '\'')
          return false;
        p += 2;
        a.value.start = p;
        while (p < end && *p != quote) {
          if (*p == '<' || *p == '>')
            return false;
          p++;
        }
        if (p == end)
          return false;
        a.value.length = (size_t)(p - a.value.start);
        p++;
        m_attributes.push_back(a);
      }
      e.attributesEnd = m_attributes.size();
      if (current >= 0)
        m_elements[current].children++;
      m_elements.push_back(e);
      if (!isClosed)
        current = (int)m_elements.size() - 1;
    }
    return current < 0 && !m_elements.empty();
  }

  /// @return -1 if there is none
  int child(int parent, const char *name) const {
    for (size_t i = (size_t)(parent + 1); i < m_elements.size(); i++)
      if (m_elements[i].parent == parent && m_elements[i].name.is(name))
        return (int)i;
    return -1;
  }

  std::vector<int> children(int parent, const char *name) const {
    std::vector<int> found;
    if (parent < 0)
      return found;
    for (size_t i = (size_t)(parent + 1); i < m_elements.size(); i++)
      if (m_elements[i].parent == parent && m_elements[i].name.is(name))
        found.push_back((int)i);
    return found;
  }

  int childCount(int element) const { return m_elements[element].children; }

  /// @return false if it isn't clear what the engine would take
  bool text(int element, std::string &to) const {
    to.clear();
    const Element &e = m_elements[element];
    if (e.texts == 0)
      return e.children == 0;
    if (e.texts > 1 || e.children > 0 || e.text.length > MAX_TEXT || !decode(e.text, false, to))
      return false;
    return to.find_first_not_of(' ') != std::string::npos;
  }

  /// Empty if there is none. @return false if it isn't clear what the engine would take
  bool attribute(int element, const char *name, std::string &to) const {
    to.clear();
    const Element &e = m_elements[element];
    bool isFound = false;
    for (size_t i = e.attributes; i < e.attributesEnd; i++) {
      const Attribute &a = m_attributes[i];
      if (!a.name.is(name))
        continue;
      if (isFound || a.prefix.start != nullptr || !decode(a.value, true, to))
        return false;
      isFound = true;
    }
    trim(to);
    return true;
  }
};

// ---------------------------------------------------------------- Pictures

/// Whether the engine can surely read the size of the picture. It leaves out others
bool isGoodJpeg(const Bytes &d) {
  if (d.size() < 4 || d[0] != 0xFF || d[1] != 0xD8)
    return false;
  bool hasSize = false;
  size_t pos = 2;
  for (;;) {
    if (pos + 4 > d.size() || d[pos] != 0xFF)
      return false;
    const uint8_t marker = d[pos + 1];
    if (marker == 0xFF) {
      pos++;
      continue;
    }
    const size_t length = be16(&d[pos + 2]);
    const uint8_t *body = &d[pos] + 4;
    if (length < 2 || pos + 2 + length > d.size())
      return false;
    const size_t count = length - 2;
    if (marker >= 0xC0 && marker <= 0xC2) {
      if (hasSize || count < 6 || body[0] != 8 || be16(body + 1) == 0 || be16(body + 3) == 0 || (body[5] != 1 && body[5] != 3) || count != 6 + 3u * body[5])
        return false;
      hasSize = true;
    } else if (marker == 0xC4) {
      for (size_t i = 0; i < count;) {
        if (i + 17 > count || (body[i] & 0xEF) > 3)
          return false;
        size_t codes = 0;
        for (size_t k = 1; k <= 16; k++)
          codes += body[i + k];
        i += 17 + codes;
        if (codes > 256 || i > count)
          return false;
      }
    } else if (marker == 0xDB) {
      for (size_t i = 0; i < count;) {
        if ((body[i] & 0x0F) > 3 || body[i] >> 4 > 1)
          return false;
        i += 1 + (body[i] >> 4 ? 128 : 64);
        if (i > count)
          return false;
      }
    } else if (marker == 0xDD) {
      if (count != 2)
        return false;
    } else if (marker == 0xDA) {
      return hasSize && count >= 4 && body[0] >= 1 && body[0] <= 3 && count == 4 + 2u * body[0];
    } else if (!(marker >= 0xE0 && marker <= 0xEF) && marker != 0xFE) {
      return false;
    }
    pos += 2 + length;
  }
}

bool isGoodPng(const Bytes &d) {
  static const uint8_t START[] = {0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 13, 'I', 'H', 'D', 'R'};
  if (d.size() < 45 || memcmp(d.data(), START, sizeof(START)) != 0)
    return false;
  const uint8_t *h = &d[16];
  const int depth = h[8], colour = h[9];
  const bool isDepthGood = colour == 0 ? depth == 1 || depth == 2 || depth == 4 || depth == 8 || depth == 16
                           : colour == 3 ? depth == 1 || depth == 2 || depth == 4 || depth == 8
                           : (colour == 2 || colour == 4 || colour == 6) && (depth == 8 || depth == 16);
  if (!isDepthGood || be32(h) == 0 || be32(h) > 20000 || be32(h + 4) == 0 || be32(h + 4) > 20000 || h[10] != 0 || h[11] != 0 || h[12] > 1)
    return false;
  bool hasPalette = false;
  for (size_t pos = 8;;) {
    if (pos + 12 > d.size())
      return false;
    const size_t length = be32(&d[pos]);
    const uint8_t *type = &d[pos + 4];
    if (memcmp(type, "IDAT", 4) == 0)
      return colour != 3 || hasPalette;
    if (length > d.size() || pos + 12 + length > d.size() || crc32(0, type, (uInt)(length + 4)) != be32(&d[pos + 8 + length]))
      return false;
    if (memcmp(type, "PLTE", 4) == 0) {
      if (hasPalette || length == 0 || length % 3 != 0 || length > 768)
        return false;
      hasPalette = true;
    } else if (pos != 8 && (type[0] & 0x20) == 0) {
      return false;
    }
    pos += 12 + length;
  }
}

// ---------------------------------------------------------------- The book

/// Not every way to write a path is understood in the same way
bool isPlainPath(const std::string &path) {
  if (path.empty() || path[0] == '/' || path[0] == '.')
    return false;
  for (size_t i = 0; i < path.size(); i++) {
    const char c = path[i];
    if (c < 0x20 || c > 0x7E || c == '%' || c == '\\' || c == ':' || c == '#' || c == '?' || (c == '/' && i + 1 < path.size() && (path[i + 1] == '.' || path[i + 1] == '/')))
      return false;
  }
  return true;
}

bool hasProperty(const std::string &list, const char *name) {
  size_t start = 0;
  while (start < list.size()) {
    size_t end = start;
    while (end < list.size() && (uint8_t)list[end] > ' ')
      end++;
    if (end > start && list.compare(start, end - start, name) == 0)
      return true;
    start = end + 1;
  }
  return false;
}

/// Engine: lString32::atoi(). @return false if it is none of the simple cases
bool numberOf(const std::string &text, int &number) {
  number = 0;
  if (text.empty())
    return true;
  size_t digits = 0;
  while (digits < text.size() && text[digits] >= '0' && text[digits] <= '9')
    digits++;
  if (digits == 0 || digits > 8)
    return false;
  // "1.5" is no number for the engine
  if (digits == text.size())
    number = atoi(text.c_str());
  return digits == text.size() || text[digits] == '.';
}

/// All elements of this name, one after the other
bool joinTexts(const Xml &opf, int metadata, const char *name, std::string &to) {
  to.clear();
  const std::vector<int> elements = opf.children(metadata, name);
  std::string text;
  for (size_t i = 0; i < elements.size() && i < MAX_META; i++) {
    if (!opf.text(elements[i], text))
      return false;
    trim(text);
    if (!to.empty())
      to += ", ";
    to += text;
  }
  return true;
}

bool firstText(const Xml &opf, int metadata, const char *name, std::string &to) {
  const int element = opf.child(metadata, name);
  to.clear();
  return element < 0 || opf.text(element, to);
}

/// The engine processes the name of a series twice
bool decodeAgain(std::string &text) {
  if (text.find('&') != std::string::npos)
    return false;
  const std::string once = text;
  return decode(Part{once.data(), once.size()}, false, text);
}

/// Here the order matters, so these are the loops of ImportEpubDocument()
bool readSeriesAndCoverId(const Xml &opf, const std::vector<int> &metas, bool isEpub3, EpubDetails &details, std::string &coverId) {
  std::string name, content, number;
  bool hasSeries = false, hasNumber = false;
  for (size_t i = 0; i < metas.size() && i < MAX_META && !(hasNumber && !coverId.empty()); i++) {
    if (!opf.attribute(metas[i], "name", name) || !opf.attribute(metas[i], "content", content))
      return false;
    if (coverId.empty() && name == "cover") {
      coverId = content;
    } else if (!hasSeries && name == "calibre:series") {
      if (!decodeAgain(content))
        return false;
      details.series = content;
      hasSeries = true;
    } else if (hasSeries && name == "calibre:series_index") {
      if (!decodeAgain(content))
        return false;
      number = content;
      hasNumber = true;
    }
  }
  if (isEpub3 && !hasSeries) {
    std::string property, id, refines;
    for (size_t i = 0; i < metas.size() && i < MAX_META; i++) {
      if (!opf.attribute(metas[i], "property", property))
        return false;
      if (!hasSeries && property == "belongs-to-collection") {
        if (!opf.text(metas[i], content) || !opf.attribute(metas[i], "id", id))
          return false;
        trim(content);
        if (!decodeAgain(content))
          return false;
        details.series = content;
        hasSeries = true;
      } else if (hasSeries && property == "group-position") {
        if (!opf.attribute(metas[i], "refines", refines))
          return false;
        if (!refines.empty() && refines[0] == '#')
          refines.erase(0, 1);
        if (refines != id)
          continue;
        if (!opf.text(metas[i], content))
          return false;
        trim(content);
        if (!decodeAgain(content))
          return false;
        number = content;
        break;
      }
    }
  }
  return details.series.empty() || numberOf(number, details.seriesNumber);
}

bool readCover(const Zip &zip, const Xml &opf, const std::vector<int> &items, const std::string &folder, std::string coverId, bool isEpub3, Bytes &cover) {
  std::string id, href, properties;
  if (isEpub3 && coverId.empty()) {
    for (int item : items) {
      if (!opf.attribute(item, "properties", properties) || !opf.attribute(item, "id", id))
        return false;
      if (hasProperty(properties, "cover-image")) {
        coverId = id;
        break;
      }
    }
  }
  // Without it the engine looks at all pictures
  if (coverId.empty())
    return false;
  for (int item : items) {
    if (!opf.attribute(item, "id", id))
      return false;
    if (id != coverId)
      continue;
    return opf.attribute(item, "href", href) && isPlainPath(href) && zip.read(folder + href, MAX_COVER, cover) && (isGoodJpeg(cover) || isGoodPng(cover));
  }
  return false;
}

bool hashOf(int descriptor, int64_t size, std::string &digits) {
  Bytes part((size_t)(size < (256 << 10) ? size : 256 << 10));
  LVFastSha256 sha;
  for (int64_t done = 0; done < size;) {
    const ssize_t n = pread64(descriptor, part.data(), part.size(), done);
    if (n < 0 && errno == EINTR)
      continue;
    if (n <= 0)
      return false;
    sha.update(part.data(), (size_t)n);
    done += n;
  }
  uint8_t digest[32];
  sha.finish(digest);
  digits.clear();
  for (const uint8_t byte : digest) {
    digits += "0123456789abcdef"[byte >> 4];
    digits += "0123456789abcdef"[byte & 15];
  }
  return true;
}

} // namespace

bool readEpubDetails(int descriptor, bool withHash, bool withCover, const CoverLimit &limit, EpubDetails &details) {
  struct stat64 info;
  if (fstat64(descriptor, &info) != 0 || !S_ISREG(info.st_mode))
    return false;
  details.size = info.st_size;
  if (withHash) {
    if (info.st_size > MAX_HASHED || !LVFastSha256::isSupported())
      return false;
    // All of it is going to be read, so not one piece after the other
    posix_fadvise(descriptor, 0, 0, POSIX_FADV_WILLNEED);
  }
  Zip zip(descriptor, info.st_size);
  if (!zip.open())
    return false;
  // Somebody else has to find out whether the book can be read at all
  for (const char *name : {"META-INF/encryption.xml", "META-INF/rights.xml", "META-INF/sinf.xml", "META-INF/license.lcpl"})
    if (zip.has(name))
      return false;

  static const char TYPE[] = "application/epub+zip";
  const size_t typeLength = sizeof(TYPE) - 1;
  Bytes type;
  if (!zip.read("mimetype", 99, type) || type.size() < typeLength || memcmp(type.data(), TYPE, typeLength) != 0 || (type.size() > typeLength && type[typeLength] >= 32))
    return false;

  Bytes containerData;
  if (!zip.read("META-INF/container.xml", MAX_XML, containerData))
    return false;
  Xml containerXml(containerData);
  if (!containerXml.parse())
    return false;
  int root = containerXml.child(-1, "container");
  root = root < 0 ? -1 : containerXml.child(root, "rootfiles");
  root = root < 0 ? -1 : containerXml.child(root, "rootfile");
  std::string path, mediaType;
  if (root < 0 || !containerXml.attribute(root, "full-path", path) || !containerXml.attribute(root, "media-type", mediaType))
    return false;
  if (mediaType != "application/oebps-package+xml" || !isPlainPath(path))
    return false;

  Bytes opfData;
  if (!zip.read(path, MAX_XML, opfData))
    return false;
  Xml opf(opfData);
  if (!opf.parse())
    return false;
  const int package = opf.child(-1, "package");
  const int metadata = package < 0 ? -1 : opf.child(package, "metadata");
  const int manifest = package < 0 ? -1 : opf.child(package, "manifest");
  // The engine looks deeper if there is a single one, as in very old books
  if (metadata < 0 || manifest < 0 || opf.childCount(metadata) < 2 || opf.children(package, "metadata").size() > 1 || opf.children(package, "manifest").size() > 1)
    return false;
  std::string version;
  if (!opf.attribute(package, "version", version))
    return false;
  const bool isEpub3 = !version.empty() && version[0] >= '3';

  if (!firstText(opf, metadata, "title", details.title) || !firstText(opf, metadata, "language", details.language) ||
      !firstText(opf, metadata, "description", details.description) || !joinTexts(opf, metadata, "creator", details.authors) ||
      !joinTexts(opf, metadata, "subject", details.keywords))
    return false;
  std::string coverId;
  if (!readSeriesAndCoverId(opf, opf.children(metadata, "meta"), isEpub3, details, coverId))
    return false;
  const size_t slash = path.rfind('/');
  const std::string folder = slash == std::string::npos ? std::string() : path.substr(0, slash + 1);
  if (withCover && !readCover(zip, opf, opf.children(manifest, "item"), folder, coverId, isEpub3, details.cover))
    return false;
  if (limit.maxSize > 0 && details.cover.size() > limit.maxSize) {
    // Here and not in Java, which would keep the memory of a thousand big covers
    Bytes small;
    if (shrinkJpeg(details.cover.data(), details.cover.size(), limit.side, limit.quality, small) && small.size() < details.cover.size())
      details.cover.swap(small);
  }
  return !withHash || hashOf(descriptor, info.st_size, details.hash);
}
