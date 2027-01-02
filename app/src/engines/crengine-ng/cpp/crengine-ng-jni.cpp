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

#include <jni.h>

#include "crengine-ng-jni.h"
#include "crengine-ng-binding.h"
#include "lvdocview_wrapper.h"

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    // Most likely all actual versions of Android support JNI 1.6 or higher.
    // https://developer.android.com/training/articles/perf-jni.html#unsupported-featuresbackwards-compatibility
    // Android API 4 (Android 1.6) already support JNI 1.6
    // https://android.googlesource.com/platform/dalvik.git/+/refs/tags/android-1.6_r1/vm/Jni.c
    JNIEnv *env;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    // Registering native methods is not required, but is recommended for
    // "get up-front checking that the symbols exist" and for building
    // "smaller and faster shared libraries".
    // See https://developer.android.com/training/articles/perf-jni#native-libraries

    // Find CREngineNGBinding class. JNI_OnLoad is called from the correct class loader context for this to work.
        jclass clazz1 = env->FindClass(ENGINE_PACKAGE_SIG "/CREngineNGBinding");
    if (clazz1 == nullptr)
        return JNI_ERR;
    // Find LVDocViewWrapper class. JNI_OnLoad is called from the correct class loader context for this to work.
        jclass clazz2 = env->FindClass(ENGINE_PACKAGE_SIG "/LVDocViewWrapper");
    if (clazz2 == nullptr)
        return JNI_ERR;

    // CREngineNGBinding class' native methods.
    static const JNINativeMethod methods1[] = {
            {"engineInit_native",                  "(ILjava/lang/String;)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_engineInit_1native)},
            {"engineCleanup_native",               "()V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_engineCleanup_1native)},
            {"setLogLevel_native",                 "(I)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setLogLevel_1native)},
            {"setCacheDir_native",                 "(Ljava/lang/String;J)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setCacheDir_1native)},
            {"setupHyphenations_native",           "([L" DICTIONARY_PACKAGE_SIG "/HyphenationDict;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_setupHyphenations_1native)},
            {"initFontsFromDir_native",            "(Ljava/lang/String;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_initFontsFromDir_1native)},
            {"drawBookCover_native",               "([BIIZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;IL" ENGINE_PACKAGE_SIG "/PixelAllocator;)L" ENGINE_PACKAGE_SIG "/PixelTarget;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_drawBookCover_1native)},
            {"readDetails_native",                 "(Ljava/lang/String;IZZ[Ljava/lang/String;[J)[B",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_readDetails_1native)},
            {"shrinkJpeg_native",                  "([BII)[B",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_shrinkJpeg_1native)},
            {"startHash_native",                   "()[B",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_startHash_1native)},
            {"updateHash_native",                  "([B[BII)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_updateHash_1native)},
            {"finishHash_native",                  "([B)[B",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_finishHash_1native)},
            {"getArchiveItems_native",             "(Ljava/lang/String;)[L" CORE_PACKAGE_SIG "/Triplet;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getArchiveItems_1native)},
            {"getFontFaceList_native",             "()[Ljava/lang/String;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getFontFaceList_1native)},
            {"getFontFaceListFiltered_native",     "(L" ENGINE_PACKAGE_SIG "/CREngineNGBinding$FontFamily;Ljava/lang/String;)[Ljava/lang/String;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getFontFaceListFiltered_1native)},
            {"getDOMVersionCurrent_native",        "()I",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getDOMVersionCurrent_1native)},
            {"hyphenateWord_native",               "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_hyphenateWord_1native)},
            {"getAvailableFontWeight_native",      "(Ljava/lang/String;)[I",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getAvailableFontWeight_1native)},
            {"getAvailableSynthFontWeight_native", "()[I",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getAvailableSynthFontWeight_1native)},
            {"getHumanReadableLocaleName_native",  "(Ljava/lang/String;)Ljava/lang/String;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_getHumanReadableLocaleName_1native)},
            {"listFiles_native",                   "(Ljava/io/File;)[Ljava/io/File;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_CREngineNGBinding_listFiles_1native)},
    };
    // LVDocViewWrapper class' native methods.
    static const JNINativeMethod methods2[] = {
            {"newLVDocView_native",               "()J",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_newLVDocView_1native)},
            {"deleteLVDocView_native",            "(J)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_deleteLVDocView_1native)},
            {"getLoadedFile_native",              "(JL" ENGINE_PACKAGE_SIG "/LoadedFile;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getLoadedFile_1native)},
            {"loadDocument_native",               "(JLjava/lang/String;[BILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_loadDocument_1native)},
            {"loadForPage_native",                "(JLjava/lang/String;[BILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_loadForPage_1native)},
            {"renderPage_native",                 "(JL" ENGINE_PACKAGE_SIG "/PixelTarget;)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_renderPage_1native)},
            {"renderPageAhead_native",            "(JL" ENGINE_PACKAGE_SIG "/PixelTarget;Ljava/lang/String;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_renderPageAhead_1native)},
            {"layOut_native",                     "(J)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_layOut_1native)},
            {"stopLayout_native",                 "(J)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_stopLayout_1native)},
            {"resize_native",                     "(JII)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_resize_1native)},
            {"processCommand_native",             "(JII)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_processCommand_1native)},
            {"getPageText_native",                "(JI)Ljava/lang/String;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getPageText_1native)},
            {"getCurrentPageBookmark_native",     "(J)L" READER_PACKAGE_SIG "/Bookmark;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getCurrentPageBookmark_1native)},
            {"getPositionProps_native",           "(JLjava/lang/String;Z)L" MODELS_PACKAGE_SIG "/PositionProperties;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getPositionProps_1native)},
            {"getAvgTextLineHeight_native",       "(J)I",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getAvgTextLineHeight_1native)},
            {"checkLink_native",                  "(JIII)Ljava/lang/String;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_checkLink_1native)},
            {"checkBookmark_native",              "(JIIL" READER_PACKAGE_SIG "/Bookmark;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_checkBookmark_1native)},
            {"getEmbeddedImage_native",           "(JIIL" ENGINE_PACKAGE_SIG "/PixelAllocator;)L" ENGINE_PACKAGE_SIG "/PixelTarget;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getEmbeddedImage_1native)},
            {"goLink_native",                     "(JLjava/lang/String;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_goLink_1native)},
            {"goToPosition_native",               "(JLjava/lang/String;Z)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_goToPosition_1native)},
            {"getSettings_native",                "(JLjava/util/Properties;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getSettings_1native)},
            {"applySettings_native",              "(JLjava/util/Properties;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_applySettings_1native)},
            {"setBatteryState_native",            "(JIII)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setBatteryState_1native)},
            {"isTimeChanged_native",              "(J)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_isTimeChanged_1native)},
            {"updateCache_native",                "(JJ)I",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_updateCache_1native)},
            {"cancelLongCachingOperation_native", "(J)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_cancelLongCachingOperation_1native)},
            {"updateBookInfo_native",             "(JL" MODELS_PACKAGE_SIG "/BookInfo;)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_updateBookInfo_1native)},
            {"createDefaultDocument_native",      "(JLjava/lang/String;Ljava/lang/String;)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_createDefaultDocument_1native)},
            {"setPageBackgroundTexture_native",   "(J[BZ)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setPageBackgroundTexture_1native)},
            {"getTOC_native",                     "(J)L" MODELS_PACKAGE_SIG "/DocumentTOCItem;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getTOC_1native)},
            {"canGoBack_native",                  "(J)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_canGoBack_1native)},
            {"getBookCoverData_native",           "(J)[B",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getBookCoverData_1native)},
            {"getSelection_native",               "(JL" READER_PACKAGE_SIG "/Selection;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getSelection_1native)},
            {"selectText_native",                 "(JIIIIZ)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_selectText_1native)},
            {"extendSelection_native",            "(JLjava/lang/String;Ljava/lang/String;IIZ)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_extendSelection_1native)},
            {"getSelectionPlaces_native",         "(J)[I",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getSelectionPlaces_1native)},
            {"getSelectionText_native",           "(JI)Ljava/lang/String;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getSelectionText_1native)},
            {"clearSelection_native",             "(J)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_clearSelection_1native)},
            {"docToWindowPoint_native",           "(JL" ENGINE_PACKAGE_SIG "/PagePoint;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_docToWindowPoint_1native)},
            {"setBookmarks_native",               "(J[Lorg/eu/nl/syu/yareader/reader/Bookmark;)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setBookmarks_1native)},
            {"setForceScrollViewMode_native",     "(JZ)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setForceScrollViewMode_1native)},
            {"setDecimalPointChar_native",        "(JC)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setDecimalPointChar_1native)},
            {"applyPageInsets_native",            "(JIIIIZ)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_applyPageInsets_1native)},
            {"setScreenShape_native",             "(J[I[I)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setScreenShape_1native)},
            {"setShownDetails_native",            "(JLjava/lang/String;Ljava/lang/String;)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setShownDetails_1native)},
            {"setStatusAccentColor_native",       "(JI)V",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_setStatusAccentColor_1native)},
            {"findTextAll_native",                "(JLjava/lang/String;ZI)[Lorg/eu/nl/syu/yareader/reader/SearchResultItem;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_findTextAll_1native)},
            {"selectSearchResult_native",         "(JLorg/eu/nl/syu/yareader/reader/SearchResultItem;)Z",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_selectSearchResult_1native)},
            {"getDocumentImages_native",          "(J)[Lorg/eu/nl/syu/yareader/models/DocumentImage;",
                    reinterpret_cast<void *>(Java_org_eu_nl_syu_yareader_engine_LVDocViewWrapper_getDocumentImages_1native)},
    };
    // Register CREngineNGBinding class' native methods.
    int ret = env->RegisterNatives(clazz1, methods1, sizeof(methods1) / sizeof(JNINativeMethod));
    if (ret != JNI_OK)
        return ret;
    // Register LVDocViewWrapper class' native methods.
    ret = env->RegisterNatives(clazz2, methods2, sizeof(methods2) / sizeof(JNINativeMethod));
    if (ret != JNI_OK)
        return ret;

    return JNI_VERSION_1_6;
}
