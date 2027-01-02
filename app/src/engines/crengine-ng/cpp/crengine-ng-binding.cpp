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

#include "crengine-ng-binding.h"
#include "epubdetails.h"
#include "smallcover.h"

#include <crhyphman.h>
#include <crlocaledata.h>
#include <crlog.h>
#include <ldomdoccache.h>
#include <lvcontaineriteminfo.h>
#include <lvdocview.h>
#include <lvfasthash.h>
#include <lvfnt.h>
#include <lvfntman.h>
#include <lvgraydrawbuf.h>
#include <lvstreamutils.h>
#include <lvtinydom_common.h>

#include <cstdio>
#include <fcntl.h>
#include <new>
#include <string>
#include <type_traits>
#include <unistd.h>
#include <vector>

#ifdef CR_HAS_POPPLER
#include "lvpdfview.h"
#endif

#include "crengine-ng-jni.h"
#include "crjni-accessors.h"
#include "bookinput.h"
#include "crjnienv.h"
#include "crlog-jnibridge.h"
#include "hyphdataloaderproxy.h"
#include "jnigraphicslib.h"
#include "platform.h"

bool InitFontsFromDir(const lString32 &fontDir);

bool getDirectoryFonts(const lString32 &fontDir, lString32Collection &ext,
                       lString32Collection &fonts, bool absPath,
                       bool recursively);

void myFatalErrorHandler(int errorCode, const char *errorText);

#ifdef __cplusplus
extern "C" {
#endif
/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    engineInit_native
 * Signature: (ILjava/lang/String;)V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_engineInit_1native(
    JNIEnv *env_, jobject, jint log_level, jstring system_font_dir) {
#ifdef __ANDROID__
  // to catch crashes and remove current cache file on crash (SIGSEGV, etc.)
  // Not on the computer: its Java uses SIGSEGV itself, to find null pointers.
  crSetSignalHandler();
#endif
  // set fatal error handler
  crSetFatalErrorHandler(&myFatalErrorHandler);
  CRLog::setLogger(new CRLogJNIBridge);
  CRLog::setLogLevel(static_cast<CRLog::log_level>(log_level));
  // init engine: font manager, etc
  // Don't enumerate installed system fonts.
  InitFontManager(lString8::empty_str, false);
  if (system_font_dir != nullptr) {
    CRJNIEnv env(env_);
    if (!InitFontsFromDir(env.fromJavaString(system_font_dir)))
      CRLog::error("Cannot init crengine-ng (fonts)\n");
  }
  // Initializing hyphenation manager without any dictionaries
  CRLog::info("initializing hyphenation manager");
  HyphMan::initDictionaries(lString32::empty_str); // don't look for
                                                   // dictionaries
  HyphMan::activateDictionary(lString32(HYPH_DICT_ID_NONE));
}

JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setLogLevel_1native(
    JNIEnv *, jobject, jint level) {
  CRLog::setLogLevel(static_cast<CRLog::log_level>(level));
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    engineCleanup_native
 * Signature: ()V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_engineCleanup_1native(
    JNIEnv *, jobject) {
  HyphMan::uninit();
  ShutdownFontManager();
  CRLog::debug("engineCleanup_native(): resources released");
  CRLog::setLogger(nullptr);
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    setCacheDir_native
 * Signature: (Ljava/lang/String;J)Z
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setCacheDir_1native(
    JNIEnv *env_, jobject, jstring path, jlong size) {
  CRJNIEnv env(env_);
  return ldomDocCache::init(env.fromJavaString(path), size);
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    setupHyphenations_native
 * Signature: ([Lorg.eu.nl.syu.yareader/HyphenationDict;)Z
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setupHyphenations_1native(
    JNIEnv *env_, jobject creEnv, jobjectArray dictArray) {
  CRJNIEnv env(env_);
  jclass pjcHyphDict = env->FindClass(DICTIONARY_PACKAGE_SIG "/HyphenationDict");
  if (nullptr == pjcHyphDict)
    return JNI_FALSE;
  jclass pjcLanguageItem = env->FindClass(DICTIONARY_PACKAGE_SIG "/LanguageItem");
  if (nullptr == pjcLanguageItem)
    return JNI_FALSE;
  jfieldID pjfHyphDict_code =
      env->GetFieldID(pjcHyphDict, "code", "Ljava/lang/String;");
  if (nullptr == pjfHyphDict_code)
    return JNI_FALSE;
  jfieldID pjfHyphDict_type = env->GetFieldID(pjcHyphDict, "type", "I");
  if (nullptr == pjfHyphDict_type)
    return JNI_FALSE;
  jfieldID pjfHyphDict_languages = env->GetFieldID(
      pjcHyphDict, "languages", "[L" DICTIONARY_PACKAGE_SIG "/LanguageItem;");
  if (nullptr == pjfHyphDict_languages)
    return JNI_FALSE;
  jfieldID pjfLanguageItem_langTag =
      env->GetFieldID(pjcLanguageItem, "langTag", "Ljava/lang/String;");
  if (nullptr == pjfLanguageItem_langTag)
    return JNI_FALSE;

  int len = env->GetArrayLength(dictArray);
  HyphDictionary *dict;
  HyphDictType dict_type;
  for (int i = 0; i < len; i++) {
    jobject obj = env->GetObjectArrayElement(dictArray, i);
    int type = env->GetIntField(obj, pjfHyphDict_type);
    auto code = (jstring)env->GetObjectField(obj, pjfHyphDict_code);
    auto languages =
        (jobjectArray)env->GetObjectField(obj, pjfHyphDict_languages);
    auto languages_size = env->GetArrayLength(languages);
    lString32 dict_langTags;
    for (int j = 0; j < languages_size; j++) {
      jobject lang = env->GetObjectArrayElement(languages, j);
      auto jLangTag =
          (jstring)env->GetObjectField(lang, pjfLanguageItem_langTag);
      lString32 langTag = env.fromJavaString(jLangTag);
      if (dict_langTags.empty())
        dict_langTags = langTag;
      else
        dict_langTags = dict_langTags + "," + langTag;
      env->DeleteLocalRef(lang);
    }
    switch (type) { // convert HyphenationDict.m_type into HyphDictType
    case 0:         // HyphenationDict$HYPH_NONE
      dict_type = HDT_NONE;
      break;
    case 1: // HyphenationDict$HYPH_ALGO
      dict_type = HDT_ALGORITHM;
      break;
    case 3: // HyphenationDict$HYPH_DICT
      dict_type = HDT_DICT_TEX;
      break;
    default:
      dict_type = HDT_NONE;
      break;
    }
    lString32 dict_code = env.fromJavaString(code);
    dict = new HyphDictionary(dict_type, dict_code, dict_code, dict_langTags,
                              dict_code);
    if (!HyphMan::addDictionaryItem(dict))
      delete dict;
    env->DeleteLocalRef(obj);
  }
  JavaVM *jvm;
  env->GetJavaVM(&jvm);
  HyphMan::setDataLoader(new HyphDataLoaderProxy(jvm, creEnv));
  return JNI_TRUE;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    initFontsFromDir_native
 * Signature: (Ljava/lang/String;)Z
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_initFontsFromDir_1native(
    JNIEnv *env_, jobject, jstring jdir) {
  CRJNIEnv env(env_);
  return InitFontsFromDir(env.fromJavaString(jdir)) ? JNI_TRUE : JNI_FALSE;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    registerSystemFonts_native
 * Signature: ([Ljava/lang/String;)Z
 *
 * Found by its name and not listed in crengine-ng-jni.cpp, where a function
 * that is missing in Kotlin would keep the library from loading.
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_registerSystemFonts_1native(
    JNIEnv *env_, jobject, jobjectArray jexceptFaces) {
  CRJNIEnv env(env_);
  lString32Collection names;
  env.fromJavaStringArray(jexceptFaces, names);
  lString8Collection exceptFaces;
  for (int i = 0; i < names.length(); i++)
    exceptFaces.add(UnicodeToUtf8(names[i]));
  return fontMan->RegisterSystemFonts(exceptFaces) ? JNI_TRUE : JNI_FALSE;
}

#ifdef CR_HAS_POPPLER
/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    drawPdfCover_native
 * Signature: (Ljava/lang/String;[BILjava/lang/String;IILorg/eu/nl/syu/yareader/engine/PixelAllocator;)Lorg/eu/nl/syu/yareader/engine/PixelTarget;
 */
JNIEXPORT jobject JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_drawPdfCover_1native(
    JNIEnv *env_, jobject, jstring jpath, jbyteArray jbytes, jint descriptor,
    jstring jname, jint maxWidth, jint maxHeight, jobject allocator) {
  CRJNIEnv env(env_);
  int width = maxWidth > 0 ? maxWidth : 300;
  int height = maxHeight > 0 ? maxHeight : 450;
  lString32 name = env.fromJavaString(jname);

  LVPdfView pdfView;
  pdfView.Resize(width, height);
  bool res = jpath != nullptr
                 ? pdfView.LoadDocument(env.fromJavaString(jpath))
                 : pdfView.LoadDocument(
                       openBookInput(env, nullptr, jbytes, descriptor), name);
  if (!res) {
    CRLog::warn("drawPdfCover_native(): failed to load PDF %s",
                LCSTR(name));
    return nullptr;
  }

  jobject target = PixelTargetLock::allocate(env_, allocator, width, height);
  PixelTargetLock lock(env_, target);
  if (lock.buf() == nullptr || !pdfView.DrawPageThumbnail(*lock.buf(), 0, false))
    return nullptr;
  return target;
}
#else
JNIEXPORT jobject JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_drawPdfCover_1native(
    JNIEnv *, jobject, jstring, jbyteArray, jint, jstring, jint, jint, jobject) {
  return nullptr;
}
#endif

JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_isPdfSupportEnabled_1native(
    JNIEnv *, jobject) {
#ifdef CR_HAS_POPPLER
  return JNI_TRUE;
#else
  return JNI_FALSE;
#endif
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    setPdfFontDir_native
 * Signature: (Ljava/lang/String;)V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setPdfFontDir_1native(
    JNIEnv *_env, jobject, jstring jdir) {
#ifdef CR_HAS_POPPLER
  CRJNIEnv env(_env);
  LVPdfView::SetFontDir(env.fromJavaString(jdir));
#endif
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    drawBookCover_native
 * Signature:
 * ([BIIZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ILorg/eu/nl/syu/yareader/engine/PixelAllocator;)Lorg/eu/nl/syu/yareader/engine/PixelTarget;
 */
JNIEXPORT jobject JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_drawBookCover_1native(
    JNIEnv *env_, jobject, jbyteArray jdata, jint maxWidth, jint maxHeight,
    jboolean respectAspectRatio, jstring jfontFace, jstring jtitle,
    jstring jauthors, jstring jseriesName, jint seriesNumber,
    jobject allocator) {
  CRJNIEnv env(env_);
  CRLog::debug("drawBookCover_native() called");
  lString8 fontFace = UnicodeToUtf8(env.fromJavaString(jfontFace));
  lString32 title = env.fromJavaString(jtitle);
  lString32 authors = env.fromJavaString(jauthors);
  lString32 seriesName = env.fromJavaString(jseriesName);
  LVStreamRef stream;

  // Create image
  LVImageSourceRef image;
  int width;
  int height;
  if (jdata != nullptr && env->GetArrayLength(jdata) > 0) {
    CRLog::debug("drawBookCover_native(): cover image from array");
    stream = env.jbyteArrayToStream(jdata);
    if (!stream.isNull()) {
      // Null for a damaged image, then a cover with the title is drawn
      image = LVCreateStreamImageSource(stream);
      if (!image.isNull()) {
        width = image->GetWidth();
        height = image->GetHeight();
        if (width <= 0 || height <= 0)
          image.Clear();
      }
    }
  }
  if (image.isNull()) {
    // TODO: move to function arguments
    width = 300;
    height = 450;
  }

  // Limit size with max size
  if (respectAspectRatio) {
    if (width > maxWidth || height > maxHeight) {
      // TODO: rewrite without floating point calculations
      double k;
      if (maxWidth < width)
        k = ((double)maxWidth) / (double)width;
      else
        k = ((double)maxHeight) / (double)height;
      width = (int)(((double)width) * k);
      height = (int)(((double)height) * k);
    }
  } else {
    if (width > maxWidth)
      width = maxWidth;
    if (height > maxHeight)
      height = maxHeight;
  }

  jobject target = PixelTargetLock::allocate(env_, allocator, width, height);
  PixelTargetLock lock(env_, target);
  if (lock.buf() == nullptr) {
    CRLog::error("drawBookCover_native(): no picture to draw into");
    return nullptr;
  }
  lock.buf()->setSmoothScalingImages(true);
  LVDrawBookCover(*lock.buf(), image, respectAspectRatio, fontFace, title,
                  authors, seriesName, seriesNumber);
  CRLog::debug("drawBookCover_native() finished");
  return target;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getArchiveItems_native
 * Signature: (Ljava/lang/String;)[Lorg.eu.nl.syu.yareader/Triplet;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getArchiveItems_1native(
    JNIEnv *env_, jclass, jstring jarcName) {
  CRJNIEnv env(env_);
  lString32 arcName = env.fromJavaString(jarcName);
  jobjectArray jarray = nullptr;

  jclass pjcTriplet = env->FindClass(CORE_PACKAGE_SIG "/Triplet");
  if (nullptr == pjcTriplet)
    return nullptr;
  // Getting Triplet<String, Long, Long>(String, Long, Long) constructor method
  // id Note: the generics are erased in JNI signature (replaced with
  // java.lang.Object)
  jmethodID pjmTriplet_Ctor = env->GetMethodID(
      pjcTriplet, "<init>",
      "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V");
  if (nullptr == pjmTriplet_Ctor)
    return nullptr;

  LVStreamRef stream = LVOpenFileStream(arcName.c_str(), LVOM_READ);
  if (!stream.isNull()) {
    LVContainerRef arc = LVOpenArchieve(stream);
    if (!arc.isNull()) {
      jarray = env->NewObjectArray(arc->GetObjectCount(), pjcTriplet, nullptr);
      if (nullptr != jarray) {
        // convert
        for (int i = 0; i < arc->GetObjectCount(); i++) {
          const LVContainerItemInfo *item = arc->GetObjectInfo(i);
          // if ( item->IsContainer())
          //     continue;
          if (nullptr != item && item->GetName()) {
            lString32 fileName = item->GetName();
            jstring jFileName = env.toJavaString(fileName);
            jobject jSize = env.toJavaLong((lInt64)item->GetSize());
            jobject jPackSize = env.toJavaLong((lInt64)item->GetPackSize());
            if (nullptr != jFileName) {
              // TODO: uncomment exceptions handling after testing...
              // env->ExceptionClear();
              jobject jtriplet = env->NewObject(pjcTriplet, pjmTriplet_Ctor,
                                                jFileName, jSize, jPackSize);
              // if (env->ExceptionCheck() == JNI_TRUE)
              //     env->ExceptionClear();
              // else {
              if (nullptr != jtriplet) {
                env->SetObjectArrayElement(jarray, i, jtriplet);
                env->DeleteLocalRef(jtriplet);
              }
              //}
              env->DeleteLocalRef(jFileName);
              env->DeleteLocalRef(jSize);
              env->DeleteLocalRef(jPackSize);
            }
          }
        }
      }
    }
  }
  return jarray;
}

/// Not with CRJNIEnv: this must not touch the strings of the engine, see readDetails_native()
static jstring javaString(JNIEnv *env, const std::string &utf8) {
  std::vector<jchar> chars;
  chars.reserve(utf8.size() + 1);
  for (size_t i = 0; i < utf8.size();) {
    const auto c = (unsigned char)utf8[i];
    const int more = c < 0x80 ? 0 : c < 0xE0 ? 1 : c < 0xF0 ? 2 : 3;
    lUInt32 code = more == 0 ? c : c & (0x3F >> more);
    for (int k = 1; k <= more; k++)
      code = code << 6 | ((unsigned char)utf8[i + k] & 0x3F);
    if (code < 0x10000) {
      chars.push_back((jchar)code);
    } else {
      chars.push_back((jchar)(0xD800 + ((code - 0x10000) >> 10)));
      chars.push_back((jchar)(0xDC00 + ((code - 0x10000) & 0x3FF)));
    }
    i += more + 1;
  }
  return env->NewString(chars.data(), (jsize)chars.size());
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    readDetails_native
 * Signature: (Ljava/lang/String;IZZ[Ljava/lang/String;[J)[B
 *
 * The only one that many threads may call at once, and the only one that does not use the engine: its strings are not made for
 * that.
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_readDetails_1native(
    JNIEnv *env, jclass, jstring jpath, jint descriptor, jboolean withHash, jboolean withCover, jobjectArray texts, jlongArray numbers) {
  int file = descriptor;
  if (jpath != nullptr) {
    // (Java writes a few characters in a way of its own here. Then the file isn't found, and the engine reads it)
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    if (path == nullptr)
      return nullptr;
    file = open(path, O_RDONLY | O_CLOEXEC);
    env->ReleaseStringUTFChars(jpath, path);
  }
  if (file < 0)
    return nullptr;
  jlong wanted[3] = {0, 0, 0};
  env->GetLongArrayRegion(numbers, 2, 3, wanted);
  const CoverLimit limit = {(size_t)wanted[0], (int)wanted[1], (int)wanted[2]};
  EpubDetails details;
  bool isRead = false;
  try {
    isRead = readEpubDetails(file, withHash, withCover, limit, details);
  } catch (const std::bad_alloc &) {
    // The engine may manage with less
  }
  if (jpath != nullptr)
    close(file);
  if (!isRead)
    return nullptr;
  const std::string *values[] = {&details.title, &details.authors, &details.series, &details.language, &details.keywords, &details.description, &details.hash};
  for (jsize i = 0; i < 7; i++) {
    jstring text = javaString(env, *values[i]);
    if (text == nullptr)
      return nullptr;
    env->SetObjectArrayElement(texts, i, text);
    env->DeleteLocalRef(text);
  }
  const jlong both[] = {(jlong)details.seriesNumber, (jlong)details.size};
  env->SetLongArrayRegion(numbers, 0, 2, both);
  jbyteArray cover = env->NewByteArray((jsize)details.cover.size());
  if (cover != nullptr)
    env->SetByteArrayRegion(cover, 0, (jsize)details.cover.size(), (const jbyte *)details.cover.data());
  return cover;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    shrinkJpeg_native
 * Signature: ([BII)[B
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_shrinkJpeg_1native(JNIEnv *env, jclass, jbyteArray data, jint side, jint quality) {
  std::vector<uint8_t> small;
  const jsize size = env->GetArrayLength(data);
  jbyte *bytes = env->GetByteArrayElements(data, nullptr);
  if (bytes == nullptr)
    return nullptr;
  bool isSmaller = false;
  try {
    isSmaller = shrinkJpeg((const uint8_t *)bytes, (size_t)size, side, quality, small);
  } catch (const std::bad_alloc &) {
    // Something else may manage with less
  }
  env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
  if (!isSmaller)
    return nullptr;
  jbyteArray result = env->NewByteArray((jsize)small.size());
  if (result != nullptr)
    env->SetByteArrayRegion(result, 0, (jsize)small.size(), (const jbyte *)small.data());
  return result;
}

// A hash that is being calculated lives in an array of Java, so that nobody has to release it
static_assert(std::is_trivially_copyable<LVFastSha256>::value, "it is copied");

static LVFastSha256 readHash(JNIEnv *env, jbyteArray state) {
  LVFastSha256 hash;
  if (env->GetArrayLength(state) == (jsize)sizeof(hash))
    env->GetByteArrayRegion(state, 0, sizeof(hash), (jbyte *)&hash);
  return hash;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    startHash_native
 * Signature: ()[B
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_startHash_1native(JNIEnv *env, jclass) {
  if (!LVFastSha256::isSupported())
    return nullptr;
  const LVFastSha256 hash;
  jbyteArray state = env->NewByteArray(sizeof(hash));
  if (state != nullptr)
    env->SetByteArrayRegion(state, 0, sizeof(hash), (const jbyte *)&hash);
  return state;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    updateHash_native
 * Signature: ([B[BII)V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_updateHash_1native(
    JNIEnv *env, jclass, jbyteArray state, jbyteArray data, jint offset, jint length) {
  LVFastSha256 hash = readHash(env, state);
  uint8_t part[16 * 1024];
  while (length > 0) {
    const jint count = length < (jint)sizeof(part) ? length : (jint)sizeof(part);
    env->GetByteArrayRegion(data, offset, count, (jbyte *)part);
    if (env->ExceptionCheck())
      return;
    hash.update(part, (size_t)count);
    offset += count;
    length -= count;
  }
  env->SetByteArrayRegion(state, 0, sizeof(hash), (const jbyte *)&hash);
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    finishHash_native
 * Signature: ([B)[B
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_finishHash_1native(JNIEnv *env, jclass, jbyteArray state) {
  uint8_t digest[32];
  readHash(env, state).finish(digest);
  jbyteArray result = env->NewByteArray(sizeof(digest));
  if (result != nullptr)
    env->SetByteArrayRegion(result, 0, sizeof(digest), (const jbyte *)digest);
  return result;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getFontFaceList_native
 * Signature: ()[Ljava/lang/String;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getFontFaceList_1native(
    JNIEnv *env_, jobject) {
  CRJNIEnv env(env_);
  lString32Collection faceList;
  fontMan->getFaceList(faceList);
  return env.toJavaStringArray(faceList);
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getFontFaceListFiltered_native
 * Signature:
 * (Lorg.eu.nl.syu.yareader/CREngineNGBinding$FontFamily;Ljava/lang/String;)Ljava/lang/String;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getFontFaceListFiltered_1native(
    JNIEnv *env_, jobject, jobject jFontFamily, jstring jLangTag) {
  CRJNIEnv env(env_);
  jclass pjcFontFamily = env->GetObjectClass(jFontFamily);
  if (nullptr == pjcFontFamily)
    return nullptr;
  jfieldID pjfFontFamily_code = env->GetFieldID(pjcFontFamily, "code", "I");
  jint familyCode = env->GetIntField(jFontFamily, pjfFontFamily_code);
  css_font_family_t family;
  switch (familyCode) {
  case 0: // CREngineNGBinding$FontFamily.ANY
    family = css_ff_inherit;
    break;
  case 1: // CREngineNGBinding$FontFamily.SERIF
    family = css_ff_serif;
    break;
  case 2: // CREngineNGBinding$FontFamily.SANS_SERIF
    family = css_ff_sans_serif;
    break;
  case 3: // CREngineNGBinding$FontFamily.CURSIVE
    family = css_ff_cursive;
    break;
  case 4: // CREngineNGBinding$FontFamily.FANTASY
    family = css_ff_fantasy;
    break;
  case 5: // CREngineNGBinding$FontFamily.MONOSPACE
    family = css_ff_monospace;
    break;
  default:
    // invalid
    family = css_ff_inherit;
  }
  lString8 langTag = UnicodeToLocal(env.fromJavaString(jLangTag));
  lString32Collection faceList;
  if (css_ff_inherit == family) {
    // Assume 'any' font family
    if (langTag.empty()) {
      fontMan->getFaceList(faceList);
    } else {
#if USE_LOCALE_DATA == 1
      CRLocaleData loc(langTag);
      if (loc.isValid()) {
        lString32Collection tmpList;
        fontMan->getFaceList(tmpList);
        for (int i = 0; i < tmpList.length(); i++) {
          if (font_lang_compat_full ==
              fontMan->checkFontLangCompat(UnicodeToUtf8(tmpList[i]), langTag))
            faceList.add(tmpList[i]);
        }
      }
#else
      fontMan->getFaceList(faceList);
#endif
    }
  } else {
    fontMan->getFaceListFiltered(faceList, family, langTag);
  }
  return env.toJavaStringArray(faceList);
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getDOMVersionCurrent_native
 * Signature: ()I
 */
JNIEXPORT jint JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getDOMVersionCurrent_1native(
    JNIEnv *, jclass) {
  return gDOMVersionCurrent;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    hyphenateWord_native
 * Signature: (Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
 */
JNIEXPORT jstring JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_hyphenateWord_1native(
    JNIEnv *env_, jclass, jstring jLangTag, jstring jWord) {
  CRJNIEnv env(env_);
  lString32 langTag = env.fromJavaString(jLangTag);
  lString32 word = env.fromJavaString(jWord);
  HyphMethod *method = HyphMan::getHyphMethodForLang(langTag);
  if (nullptr != method && method->getPatternsCount() > 0) {
    // the hyphenation method is a patterns dictionary and is not empty
#define MAX_WORD_SIZE 64
    lUInt16 widths[MAX_WORD_SIZE + 1];
    lUInt16 flags[MAX_WORD_SIZE + 1];
    const lUInt16 hyphCharWidth = 5;
    const lUInt16 maxWidth = 10000;
    memset(widths, 0, sizeof(widths));
    memset(flags, 0, sizeof(flags));

    int len = word.length();
    if (len <= MAX_WORD_SIZE) {
      for (int i = 0; i < len; i++) {
        widths[i] = 5;
        flags[i] = 0;
      }
      if (method->hyphenate(word.c_str(), len, widths, (lUInt8 *)flags,
                            hyphCharWidth, maxWidth, 2)) {
        lChar32 hyphenated[MAX_WORD_SIZE * 2 + 1];
        memset(hyphenated, 0, sizeof(hyphenated));
        int idx = 0;
        for (int i = 0; i < len; i++) {
          hyphenated[idx] = word[i];
          idx++;
          if (flags[i] & LCHAR_ALLOW_HYPH_WRAP_AFTER) {
            hyphenated[idx] = UNICODE_SOFT_HYPHEN_CODE;
            idx++;
          }
        }
        hyphenated[idx] = 0;
        return env.toJavaString(hyphenated);
      }
      return env.toJavaString(word);
    }
  }
  return nullptr;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getAvailableFontWeight_native
 * Signature: (Ljava/lang/String;)[I
 */
JNIEXPORT jintArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getAvailableFontWeight_1native(
    JNIEnv *env_, jclass clazz, jstring font_face) {
  CRJNIEnv env(env_);
  lString32 fontFace32 = env.fromJavaString(font_face);
  LVArray<int> weights;
  fontMan->GetAvailableFontWeights(weights, UnicodeToUtf8(fontFace32));
  int len = weights.length();
  jintArray array = env->NewIntArray(len);
  if (nullptr != array)
    env->SetIntArrayRegion(array, 0, len, weights.get());
  return array;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getAvailableSynthFontWeight_native
 * Signature: ()[I
 */
JNIEXPORT jintArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getAvailableSynthFontWeight_1native(
    JNIEnv *env_, jclass clazz) {
  CRJNIEnv env(env_);
#if USE_FT_EMBOLDEN
  int available_synth_weight[] = {300, 400, 450, 500, 550, 600, 700, 800, 900};
#else
  int available_synth_weight[] = {600};
#endif
  int len = sizeof(available_synth_weight) / sizeof(int);
  jintArray array = env->NewIntArray(len);
  if (nullptr != array)
    env->SetIntArrayRegion(array, 0, len, available_synth_weight);
  return array;
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getHumanReadableLocaleName_native
 * Signature: (Ljava/lang/String;)Ljava/lang/String;
 */
JNIEXPORT jstring JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getHumanReadableLocaleName_1native(
    JNIEnv *env_, jclass, jstring lang_tag) {
  CRJNIEnv env(env_);
  lString32 res;
#if USE_LOCALE_DATA == 1
  CRLocaleData loc(UnicodeToUtf8(env.fromJavaString(lang_tag)));
  if (loc.isValid()) {
    res = loc.langName().c_str();
    if (loc.scriptNumeric() > 0) {
      res.append("-");
      res.append(loc.scriptName().c_str());
    }
    if (loc.regionNumeric() > 0) {
      res.append(" (");
      res.append(loc.regionAlpha3().c_str());
      res.append(")");
    }
  }
#else
  res = cs32("Undetermined");
#endif
  return env.toJavaString(res);
}

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    listFiles_native
 * Signature: (Ljava/io/File;)[Ljava/io/File;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_listFiles_1native(
    JNIEnv *env_, jobject, jobject jdir) {
  CRJNIEnv env(env_);
  if (nullptr == jdir)
    return nullptr;
  jclass pjcFile = env->GetObjectClass(jdir);
  if (nullptr == pjcFile)
    return nullptr;
  jmethodID pjmFile_GetAbsolutePath =
      env->GetMethodID(pjcFile, "getAbsolutePath", "()Ljava/lang/String;");
  if (nullptr == pjmFile_GetAbsolutePath)
    return nullptr;
  jmethodID pjmFile_ctor =
      env->GetMethodID(pjcFile, "<init>", "(Ljava/lang/String;)V");
  if (nullptr == pjmFile_ctor)
    return nullptr;
  auto jpathname =
      (jstring)env->CallObjectMethod(jdir, pjmFile_GetAbsolutePath);
  if (nullptr == jpathname)
    return nullptr;
  lString32 path = env.fromJavaString(jpathname);
  jobjectArray jarray = nullptr;
  LVContainerRef dir = LVOpenDirectory(path);
  if (!dir.isNull()) {
    jstring emptyString = env->NewStringUTF("");
    jobject emptyFile = env->NewObject(pjcFile, pjmFile_ctor, emptyString);
    jarray = env->NewObjectArray(dir->GetObjectCount(), pjcFile, emptyFile);
    if (nullptr != jarray) {
      for (int i = 0; i < dir->GetObjectCount(); i++) {
        const LVContainerItemInfo *item = dir->GetObjectInfo(i);
        if (item && item->GetName()) {
          lString32 fileName = path + "/" + item->GetName();
          jstring jfilename = env.toJavaString(fileName);
          if (nullptr != jfilename) {
            env->ExceptionClear();
            jobject jfile = env->NewObject(pjcFile, pjmFile_ctor, jfilename);
            if (JNI_TRUE == env->ExceptionCheck())
              env->ExceptionClear();
            else {
              if (nullptr != jfile)
                env->SetObjectArrayElement(jarray, i, jfile);
            }
            env->DeleteLocalRef(jfile);
            env->DeleteLocalRef(jfilename);
          }
        }
      }
    }
  }
  return jarray;
}

#ifdef __cplusplus
}
#endif

bool InitFontsFromDir(const lString32 &fontDir) {
  CRLog::trace("InitFontsFromDir()");
  // Load font definitions into font manager
#if USE_FREETYPE == 1
  lString32Collection fontExt;
  fontExt.add(cs32(".ttf"));
  fontExt.add(cs32(".ttc"));
  fontExt.add(cs32(".otf"));
  fontExt.add(cs32(".pfa"));
  fontExt.add(cs32(".pfb"));

  lString32Collection fonts;
  getDirectoryFonts(fontDir, fontExt, fonts, true, true);

  // load fonts from file
  CRLog::debug("%d font files found in '%s'", fonts.length(), LCSTR(fontDir));
  for (int fi = 0; fi < fonts.length(); fi++) {
    lString8 fn = UnicodeToLocal(fonts[fi]);
    CRLog::trace("loading font: %s", fn.c_str());
    if (!fontMan->RegisterFont(fn)) {
      CRLog::trace("    failed\n");
    }
  }
#endif // USE_FREETYPE==1
  if (!fontMan->GetFontCount()) {
    // error
#if (USE_FREETYPE == 1)
    CRLog::error("Fatal Error: Cannot open font file(s) .ttf \nCannot work "
                 "without font");
#else
    CRLog::error(
        "Fatal Error: Cannot open font file(s) font#.lbf \nCannot work without "
        "font\nUse FontConv utility to generate .lbf fonts from TTF\n");
#endif
    return false;
  }
  CRLog::info("%d fonts loaded.\n", fontMan->GetFontCount());
  return true;
}

#if USE_FREETYPE == 1

bool getDirectoryFonts(const lString32 &fontDir, lString32Collection &ext,
                       lString32Collection &fonts, bool absPath,
                       bool recursively) {
  int foundCount = 0;
  LVContainerRef dir = LVOpenDirectory(fontDir.c_str());
  if (!dir.isNull()) {
    CRLog::trace("Checking directory %s", UnicodeToUtf8(fontDir).c_str());
    for (int i = 0; i < dir->GetObjectCount(); i++) {
      const LVContainerItemInfo *item = dir->GetObjectInfo(i);
      // lString8 fn = UnicodeToLocal(fileName);
      // printf(" test(%s) ", fn.c_str() );
      if (item->IsContainer()) {
        if (recursively) {
          lString32 childDir = fontDir;
          childDir = LVCombinePaths(childDir, item->GetName());
          getDirectoryFonts(childDir, ext, fonts, absPath, recursively);
        }
      } else {
        lString32 fileName = item->GetName();
        bool found = false;
        lString32 lc = fileName;
        lc.lowercase();
        for (int j = 0; j < ext.length(); j++) {
          if (lc.endsWith(ext[j])) {
            found = true;
            break;
          }
        }
        if (!found)
          continue;
        lString32 fn;
        if (absPath) {
          fn = fontDir;
          LVAppendPathDelimiter(fn);
        }
        fn << fileName;
        foundCount++;
        fonts.add(fn);
      }
    }
  }
  return foundCount > 0;
}

void myFatalErrorHandler(int errorCode, const char *errorText) {
  char text[1024];
  snprintf(text, sizeof(text), "program fatal error #%d: %s", errorCode,
           errorText);
  platformAbort(text);
}

#endif // USE_FREETYPE == 1
