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

#ifndef CRENGINE_NG_BINDING_H
#define CRENGINE_NG_BINDING_H

#include <jni.h>

#ifdef __cplusplus
extern "C" {
#endif

JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_engineInit_1native(
        JNIEnv *, jobject, jint, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    engineCleanup_native
 * Signature: ()V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_engineCleanup_1native(
    JNIEnv *, jobject);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    setLogLevel_native
 * Signature: (I)V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setLogLevel_1native(
    JNIEnv *, jobject, jint);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    setCacheDir_native
 * Signature: (Ljava/lang/String;J)Z
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setCacheDir_1native(
    JNIEnv *, jobject, jstring, jlong);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    setupHyphenations_native
 * Signature: ([Lorg.eu.nl.syu.yareader/HyphenationDict;)Z
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setupHyphenations_1native(
    JNIEnv *, jobject, jobjectArray);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    initFontsFromDir_native
 * Signature: (Ljava/lang/String;)Z
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_initFontsFromDir_1native(
    JNIEnv *, jobject, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    drawPdfCover_native
 * Signature: (Ljava/lang/String;[BILjava/lang/String;IILorg/eu/nl/syu/yareader/engine/PixelAllocator;)Lorg/eu/nl/syu/yareader/engine/PixelTarget;
 */
JNIEXPORT jobject JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_drawPdfCover_1native(
    JNIEnv *, jobject, jstring, jbyteArray, jint, jstring, jint, jint, jobject);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    isPdfSupportEnabled_native
 * Signature: ()Z
 */
JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_isPdfSupportEnabled_1native(
    JNIEnv *, jobject);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    setPdfFontDir_native
 * Signature: (Ljava/lang/String;)V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setPdfFontDir_1native(
    JNIEnv *, jobject, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    drawBookCover_native
 * Signature:
 * ([BIIZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ILorg/eu/nl/syu/yareader/engine/PixelAllocator;)Lorg/eu/nl/syu/yareader/engine/PixelTarget;
 */
JNIEXPORT jobject JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_drawBookCover_1native(
    JNIEnv *, jobject, jbyteArray, jint, jint, jboolean, jstring, jstring,
    jstring, jstring, jint, jobject);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getArchiveItems_native
 * Signature: (Ljava/lang/String;)[Lorg.eu.nl.syu.yareader/Triplet;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getArchiveItems_1native(
    JNIEnv *, jclass, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    readDetails_native
 * Signature: (Ljava/lang/String;IZZ[Ljava/lang/String;[J)[B
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_readDetails_1native(
    JNIEnv *, jclass, jstring, jint, jboolean, jboolean, jobjectArray, jlongArray);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    shrinkJpeg_native
 * Signature: ([BII)[B
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_shrinkJpeg_1native(JNIEnv *, jclass, jbyteArray, jint, jint);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    startHash_native
 * Signature: ()[B
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_startHash_1native(JNIEnv *, jclass);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    updateHash_native
 * Signature: ([B[BII)V
 */
JNIEXPORT void JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_updateHash_1native(JNIEnv *, jclass, jbyteArray, jbyteArray, jint, jint);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    finishHash_native
 * Signature: ([B)[B
 */
JNIEXPORT jbyteArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_finishHash_1native(JNIEnv *, jclass, jbyteArray);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getFontFaceList_native
 * Signature: ()[Ljava/lang/String;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getFontFaceList_1native(
    JNIEnv *, jobject);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getFontFaceListFiltered_native
 * Signature:
 * (Lorg.eu.nl.syu.yareader/CREngineNGBinding$FontFamily;Ljava/lang/String;)Ljava/lang/String;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getFontFaceListFiltered_1native(
    JNIEnv *, jobject, jobject, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getDOMVersionCurrent_native
 * Signature: ()I
 */
JNIEXPORT jint JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getDOMVersionCurrent_1native(
    JNIEnv *, jclass);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    hyphenateWord_native
 * Signature: (Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
 */
JNIEXPORT jstring JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_hyphenateWord_1native(
    JNIEnv *, jclass, jstring, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getAvailableFontWeight_native
 * Signature: (Ljava/lang/String;)[I
 */
JNIEXPORT jintArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getAvailableFontWeight_1native(
    JNIEnv *, jclass, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getAvailableSynthFontWeight_native
 * Signature: ()[I
 */
JNIEXPORT jintArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getAvailableSynthFontWeight_1native(
    JNIEnv *, jclass);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    getHumanReadableLocaleName_native
 * Signature: (Ljava/lang/String;)Ljava/lang/String;
 */
JNIEXPORT jstring JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getHumanReadableLocaleName_1native(
    JNIEnv *, jclass, jstring);

/*
 * Class:     org.eu.nl.syu.yareader.engine_CREngineNGBinding
 * Method:    listFiles_native
 * Signature: (Ljava/io/File;)[Ljava/io/File;
 */
JNIEXPORT jobjectArray JNICALL
Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_listFiles_1native(
    JNIEnv *, jobject, jobject);

#ifdef __cplusplus
}
#endif

#endif // CRENGINE_NG_BINDING_H
