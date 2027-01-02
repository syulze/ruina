# Adding a reader engine

A reader engine opens books, lays out the text and draws the pages. The app knows it only through three Kotlin interfaces, so it can be replaced. The engine is chosen when the app is built, and **exactly one is compiled into it**. The default is crengine-ng.

- [Quick start](#quick-start)
- [Folder of an engine](#folder-of-an-engine)
- [The interfaces](#the-interfaces)
- [What the app expects](#what-the-app-expects)
- [Engines in other languages](#engines-in-other-languages)
- [Building](#building)
- [Changing the engine of an existing library](#changing-the-engine-of-an-existing-library)
- [Checklist](#checklist)

## Quick start

1. Create `app/src/engines/my-engine/kotlin/org/eu/nl/syu/yareader/engine/`. The name of the folder in `engines` is the id of the engine.
2. Add `MyEngineProvider.kt`:

   ```kotlin
   package org.eu.nl.syu.yareader.engine

   import java.util.zip.ZipEntry
   import java.util.zip.ZipFile

   /** The start of the app (`RuinaApplication`) looks for exactly this name in this package. */
   val activeReaderEngine: ReaderEngineProvider = MyEngineProvider

   object MyEngineProvider : ReaderEngineProvider {

       override fun createEngine(): ReaderEngine = MyEngine()

       override fun createDocument(): EngineDocument = MyDocument()

       // Do not use 0 for domVersion, it is reserved. Change the number when positions
       // in books would move, and keep supporting the old one.
       override val defaultRenderingMode = EngineRenderingMode(domVersion = 1, blockRenderingFlags = 1)

       // null hides the switch "legacy rendering"
       override val legacyRenderingMode: EngineRenderingMode? = null

       override fun isLegacyRenderingMode(mode: EngineRenderingMode) = false

       override fun getArchiveItems(archivePath: String?): List<ZipEntry> = try {
           ZipFile(archivePath).use { it.entries().toList() }
       } catch (_: Exception) {
           emptyList()
       }

       override fun getAvailableFontWeight(fontFace: String) = intArrayOf(400, 700)

       override fun getAvailableSynthFontWeight() = intArrayOf()

       override fun getHumanReadableLocaleName(langTag: String): String =
           java.util.Locale.forLanguageTag(langTag).displayName
   }
   ```

3. Add `class MyEngine : ReaderEngine` and `class MyDocument : EngineDocument`. Let the IDE generate the functions ("Implement members") and fill them in.
4. Build it: `./gradlew assembleDefaultDebug -PreaderEngine=my-engine`

A good order for the work: open a book and draw the first page, turn pages, save and restore the position, contents, settings, then selection, search and text-to-speech.

## Folder of an engine

```txt
app/src/engines/<id>/
├── kotlin/                # Required. Defines activeReaderEngine
├── cpp/CMakeLists.txt     # Optional. Native code, built only if this file exists
└── proguard-rules.pro     # Optional. R8 rules, added to those of the app
```

The folder `kotlin` is compiled by the module `:engine`, for Android and for Linux. It sees `:core` and nothing of Android, and the build fails if it uses a function that Android 6 doesn't have.

Other folders (`java/`, `jniLibs/`, `assets/`, `res/`) are not picked up. If an engine needs one, add it to `sourceSets` in `app/build.gradle.kts`.

Nothing in `app/src/main`, `core` or `desktop` may name a class of an engine: it would not compile with another one. If the app needs something new from the engine, add it to an interface and implement it in every engine.

## The interfaces

They are in `core/src/main/kotlin/org/eu/nl/syu/yareader/engine/`. The comments there describe each function.

| Interface | What it is | How many |
|---|---|---|
| `ReaderEngineProvider` | Entry point, and questions that need no open book | One |
| `ReaderEngine` | Fonts, metadata and covers of books that are not open | One per process |
| `EngineDocument` | One book: layout, drawing, navigation, selection, search | Several at the same time: the reader, imports and the book overview each have their own |

`EngineTypes.kt` has the small types they use. Results are returned in classes of the app: `PositionProperties`, `DocumentTOCItem`, `Bookmark`, `Selection`, `SearchResultItem`, `DocumentImage`, `BookInfo`.

## What the app expects

### Threads and life cycle

- Functions of `EngineDocument` are called on one thread, the `BackgroundThread`, and must finish before they return: there are no asynchronous results. Slow work blocks everything else that uses the engine.
- `cancelLongCachingOperation()` and `stopLayout()` are the exceptions. They are called from other threads while `updateCache()` or `layOut()` runs, so they must not wait for it.
- `createDocument()` can be called on any thread, the reader does it on the UI thread. It must be cheap; allocate in `createDocView()`.
- Before `createDocView()` and after `recycle()`, functions must do nothing and return `false`, `null` or an empty value. The same goes for anything the engine does not support.
- Imports can open documents before `setup()` was called. Metadata and covers must work without it.

### Opening and drawing a page

The reader does this, in this order:

1. `processCommand(DCMD_CLOSE_BOOK)`, then `resize()`.
2. `processCommand()` with `DCMD_SET_INTERNAL_STYLES`, `DCMD_SET_DOC_FONTS`, `DCMD_SET_TEXT_FORMAT`, `DCMD_SET_REQUESTED_DOM_VERSION` and `DCMD_SET_RENDER_BLOCK_RENDERING_FLAGS`. They are skipped when the book comes from another app as a stream.
3. `loadForPage()` for a book of the library. An engine that doesn't have it loads all of the book there. If it returns `PART`, the settings are applied and the wanted page is drawn at once; then steps 2 and 3 follow again, now with `loadDocument()`, while the user is already looking at that page. Other books only get `loadDocument()`. If nothing can be loaded, the reader shows an error.
4. `setBookmarks()`, `updateBookInfo()`, `applySettings()`, `requestRender()`, `getTOC()`.
5. `goToPosition()` with the saved position.
6. `getPositionProps(null)`, then `renderPage()` into a `PixelTarget` of the size given to `resize()`.

Nothing is drawn while `getPositionProps(null)` returns `null`. Before a book is open, and after an error, the reader calls `createDefaultDocument()` to show a message instead of a book.

When the style changes, the reader calls `renderPageAhead()`, shows that page, and then calls `layOut()`. If the style changes again meanwhile, it ends that with `stopLayout()`. An engine that lays out a long book within a few hundredths of a second doesn't need any of them: without them the reader lays out the book first, and then draws.

To prepare the next page, the reader sends `DCMD_PAGEDOWN`, draws, and goes back with `DCMD_PAGEUP`. So the two must be exact opposites. Images are cached by `PositionProperties`: it must be equal for the same page and different for another one.

### Positions

| Value | Meaning |
|---|---|
| `PositionProperties.pageMode` | `1` or `2` pages on the screen, `0` for scrolling |
| `pageNo`, `DocumentTOCItem.page` | Start from 0 |
| `y`, `fullHeight`, `pageHeight` | Pixels. The progress in percent is computed from them, so they are needed in page mode too |
| `percent` everywhere | 0 to 10000, where 10000 is the end |
| `Bookmark.startPos`, `Selection.startXPtr` and other position strings | Any text the engine can find again after the font or the screen has changed. Not a page number, unless the format has fixed pages |

`getTOC()` returns a root without a title; the chapters are its children, added with `addEmptyChild()`.

### Commands

`processCommand()` returns `false` if nothing happened, for example at the last page.

| Command | Parameter |
|---|---|
| `DCMD_PAGEDOWN`, `DCMD_PAGEUP` | Number of pages |
| `DCMD_GO_PAGE` | Page, from 0 |
| `DCMD_GO_POS`, `DCMD_SCROLL_BY` | Pixels: absolute, relative |
| `DCMD_BEGIN`, `DCMD_END` | - |
| `DCMD_MOVE_BY_CHAPTER` | `1` or `-1` |
| `DCMD_LINK_BACK`, `DCMD_LINK_FORWARD` | -, history of followed links |
| `DCMD_ZOOM_IN`, `DCMD_ZOOM_OUT` | Text size |
| `DCMD_REQUEST_RENDER` | - |
| `DCMD_SELECT_FIRST_SENTENCE`, `..._NEXT_SENTENCE`, `..._PREV_SENTENCE` | Needed for text-to-speech. With `DCMD_SELECT_FLAG_DONT_CHANGE_POS` the page must not change |
| `DCMD_CLOSE_BOOK` and the `DCMD_SET_...` above | See [Opening](#opening-and-drawing-a-page) |

Other `ReaderCommand` values are handled by the app or unused; `nativeId` values are crengine-ng–specific and can be ignored.

### Settings

`applySettings()` gets the keys of `PropNames.Engine`. They are named after crengine-ng (`crengine.font.size`), but every engine gets the same ones. Ignore those you don't know. `getSettings()` writes the current values into the object it is given.

### Callbacks

`DocViewCallback` reports progress. What the app does with it:

- `onLoadFileStart`, `onLoadFileProgress`, `onFormatStart`, `onFormatProgress`: shows the progress.
- `onLoadFileFormatDetected`: returns the CSS for the format, which the engine should apply.
- `onFormatEnd`: hides the progress, draws the page and reads the contents again. Call it after every new layout.
- `onImageCacheClear`: throws away the images of pages. Call it when something on the page has changed.

The others are only logged or do nothing.

### Imports

`updateBookInfo()` must set `format` and `fileInfo.fingerprint`, which is `sha256:` and the hash of the file. Without the fingerprint, copies and moved books are not recognised. `updateBookInfo()` must call `info.reApplyExtraData()` at the end. For FB2 it also turns genre codes into `genresIds`, see `LVDocViewWrapper.updateBookInfo()`.

Two functions of `ReaderEngineProvider` make imports fast. Both are optional, and both are called on many threads at once:

- `readDetails()` gives the details, the cover and, if it is missing, the fingerprint of a book without opening it. They must be exactly the same as those of an open document, only a cover above `CoverSize.MAX_UNCHANGED_SIZE` may be made smaller already. With `isBrief` it leaves out cover and fingerprint and reads only a small part of the file: that is how an import reads big books. For everything unusual it returns null, and the book is opened as always. The default engine does it for simple EPUBs (`epubdetails.cpp`). Test: `EpubDetailsTest`; with `-Druina.compare=<folder>` it compares both ways for books of your own.
- `shrinkCover()` is optional: it makes a cover smaller without needing memory for the whole picture. Where it returns null, the system does it. The default engine does it for JPEGs (`smallcover.cpp`). Test: `SmallCoverTest`.
- `createSha256()` gives a faster SHA-256 than that of Java, if the engine has one.

### Files

The app decides where a book is; the engine only gets its file, its bytes, or the number of a file that is open already (`EngineInput`), the name of the file, and for an archive maybe the entry that is wanted. If `EngineInput.fingerprint` isn't null, the app has calculated the hash of the whole file already, and the engine can use it instead of reading everything once more. After loading it says in `getLoadedFile()` which entry it has opened and how big everything is. It must never put a path into `BookInfo`.

### Pictures

An engine must not use Android's `Bitmap`: the same interfaces are meant for the desktop too. It draws into a `PixelTarget`, which has a size and a `platformObject` for the native code; on Android that is a `Bitmap`. For a page the app makes the target. For covers and pictures in a book only the engine knows the size, so it asks the `PixelAllocator` it was given. Covers are bitmaps with 16 bits for each pixel (`RGB_565`), everything else has 32.

### Fonts and hyphenation

`setup()` must register the fonts in the folder `fonts` of `EngineFolders.data` and those in `fontFolders`, and add the dictionaries of the user with `LanguagesRegistry.addFromDir(File(folders.data, "hyph"))`. The dictionaries of the app are read through `AppResources`. `initFontsFromDir()` is called again after the user has added fonts.

## Engines in other languages

The interfaces must be implemented in Kotlin, but this can be a thin adapter that calls the real engine through JNI. crengine-ng works like that: `LVDocViewWrapper` and `CREngineNGBinding` are the adapter, the rest is C++.

`kotlin/org/eu/nl/syu/yareader/engine/MyNative.kt`:

```kotlin
package org.eu.nl.syu.yareader.engine

internal object MyNative {
    init {
        System.loadLibrary("my_engine")
    }

    /**
     * @param document address of the native document
     * @param bitmap the `platformObject` of the `PixelTarget`
     */
    @JvmStatic
    external fun renderPage(document: Long, bitmap: Any): Boolean
}
```

`cpp/my_engine.cpp`:

```cpp
#include <android/bitmap.h>
#include <jni.h>

#include <cstring>

extern "C" JNIEXPORT jboolean JNICALL
Java_org_eu_nl_syu_yareader_engine_MyNative_renderPage(JNIEnv *env, jclass, jlong document, jobject bitmap) {
    AndroidBitmapInfo info;
    void *pixels = nullptr;
    if (document == 0 || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS)
        return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return JNI_FALSE;
    // Draw here: info.height rows of info.stride bytes, 4 bytes per pixel (RGBA)
    memset(pixels, 0xFF, static_cast<size_t>(info.stride) * info.height);
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}
```

`cpp/CMakeLists.txt`:

```cmake
cmake_minimum_required(VERSION 3.22)
project(my_engine CXX)

add_library(my_engine SHARED my_engine.cpp)
target_link_libraries(my_engine jnigraphics)
```

Things to know:

- **Load the library late**, as above, and not when `activeReaderEngine` is created.
- **Names and R8.** Release builds rename classes. Native methods keep their names. Every other class, field or method that native code looks up by name must be marked `@UsedInJNI` or kept in `proguard-rules.pro`. The model classes of the app are already marked.
- **Other compiled languages** (Rust, Go, Zig) work the same way: they only have to produce a `.so` file with JNI functions. The build starts CMake and nothing else, so either let CMake run the other compiler, or add `jniLibs/` to the build for finished `.so` files. No engine here does this yet.
- **JavaScript in a `WebView`** is a poor fit: calls are asynchronous and each page would need to be captured to a bitmap.
- The build also passes `CRENGINE_NG_COMMON_PREFIX_PATH` to CMake. Other engines can ignore it, CMake only warns that it is not used.
- The license of the engine must be compatible with GPL v3.

## Building

```bash
./gradlew assembleDefaultDebug -PreaderEngine=my-engine
ORG_GRADLE_PROJECT_readerEngine=my-engine tools/dev-build.sh
```

To use it for every build on your computer, put `readerEngine=my-engine` in `~/.gradle/gradle.properties`. An unknown name stops the build and lists the engines there are.

## Changing the engine of an existing library

Positions, bookmarks and rendering modes are saved as the engine made them. They are not converted, and the database does not record which engine that was. After installing a build with another engine over an existing library:

- `goToPosition()` gets positions of the old engine. It must return `false` for them. The book then opens at the beginning, and this replaces the saved position.
- `DCMD_SET_REQUESTED_DOM_VERSION` and `DCMD_SET_RENDER_BLOCK_RENDERING_FLAGS` get numbers of the old engine. Treat unknown ones like `defaultRenderingMode`.

Test a new engine with an empty library, or make a backup first.

## Checklist

- [ ] Builds with `-PreaderEngine=<id>`, and the app still builds without it
- [ ] Opens every format it claims, and returns `false` for damaged files
- [ ] Pages forward and back show the same pages; the first and the last page stop
- [ ] The position survives closing the book, another font size and rotation
- [ ] Contents, links and "back", search, selection, bookmarks, text-to-speech
- [ ] Day and night colors, fonts, margins, status bar
- [ ] Importing several books at once, and the same book twice
- [ ] A release build (`tools/dev-build.sh --release`) works on a device: R8 problems show up only there
- [ ] Source files have the GPL v3 header
