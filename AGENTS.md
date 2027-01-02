# AGENTS.md

## Project Overview

Ruina is an Android e-book reader app built with Kotlin, Jetpack Compose, and Material3. It uses crengine-ng as the native rendering engine.

The app was called YAReader until December 2026. **These keep the old name on purpose:** the application id and package `org.eu.nl.syu.yareader` (another id would be another app, without the user's library), the status folder `.yareader` of the sync, the id of the notification channel, the alias `.StartupActivity` of the default icon, and old names of backups and folders that must still be found.

## Build Commands

```bash
# Build full debug APK (default flavor)
./gradlew assembleDefaultDebug

# Compile only kotlin-useful if only kotlin code has been modified
./gradelw compileDefaultDebugKotlin

# Build release APK (should not be used unless explicitly specified)
./gradlew assembleDefaultRelease

# Build other flavors (should not be used unless explicitly specified)
./gradlew :app:assembleGplayDebug
./gradlew :app:assembleFdroidDebug

# Clean build
./gradlew clean

# Build all modules
./gradlew build
```

### Which build to use

- Testing UI and logic changes: `tools/dev-build.sh` (`fast` build type, no R8).
- `tools/dev-build.sh --release` only for measuring smoothness, checking R8 problems, or publishing a beta. It skips lintVital.
- Stable releases: `tools/dev-build.sh --release --lint`. lintVital is required there, and only there.
- Published APKs are release builds signed with Ruina's key ("Signing" in `BUILDING.md`), betas too. Never publish one signed with a debug key.
- Tests that need Android are in `app/src/androidTest`: `tools/device-tests.sh -s emulator-5554`. It uses an app of its own.
  To look at the screens by hand, `PrepareLook` fills that app with a few books.
  **Never run Gradle's `connected…AndroidTest`** (it is blocked): it installs on every connected phone and then removes the app with its library.
- Add `--no-install` when no device should be touched. Never build next to a running emulator (memory).
- Read "Build speed" in `BUILDING.md` before trying to make builds faster; it lists what was measured and what did not help.

## Build Configuration

- **SDK versions**: `compileSdk = 36`, `targetSdk = 35`, `minSdk = 23`
- **JVM Target**: Java 25
- **Build flavors**: `default`, `gplay`, `fdroid`
  - `default` and `fdroid` include internal file manager (`ENABLE_INT_FM = true`)
  - `gplay` disables internal file manager (`ENABLE_INT_FM = false`)
- **Crengine-NG**: Uses the CREngine-NG native library for book rendering, built from `vendor/crengine-ng`
- **Key dependencies**: Jetpack Compose, Material3, Navigation Compose, Media3 (ExoPlayer)

## Major Features & Services

### Text-to-Speech (TTS)

- Full-featured TTS system with sentence-by-sentence navigation
- Foreground MediaSession-aware playback service
- Volume and speech rate control
- Integrated into reader screens for real-time paragraph highlighting

### Audiobook Playback

- Complete audiobook browser and player
- Audio metadata and chapter handling
- `AudiobookScanner` and `AudioLibrary` in `:core` find and keep the books, the screens in `:ui` control an `AudiobookPlayer`: Media3 on
  Android (`AudioPlayer`), mpv on Linux (`DesktopAudioPlayer`)
- **Books and chapters are known by their addresses**: on Android those of `DocumentFolder`, on Linux the paths below the folder `audio`.
  Another address would be another book, without the user's progress
- To test on Linux without sound: `-Druina.audio.output=null`
- Dedicated screens and ViewModels for audiobook management

### Page Animation

- `PaperTurn` of `:core` knows how a sheet of paper lies while it is turned. `NaturalPageFlipAnimation` draws it on Android, `BookPage` on Linux
- Linux has all page animations of Android. How long they take is in `BookPage`

### Opening scenes

- `ui/screens/startup` of `:ui` has the scenes: the book of the start, `FirstStartScene`, the book that is opened from the shelf. They only draw a moment of time, on a canvas
- What plays them is `StartupOpening` on Android and `WindowOpening` on Linux. Any key or click ends them early

### Extensions

- User-installed `.yarx` packages add settings, buttons, speech changes, book decryption, and the
  redeeming of download tickets such as Adobe `.acsm`
- Scripts run in a sandboxed WebView, on Linux in the process of `script-host`; see `EXTENSIONS.md`
- **No code for any particular DRM scheme or shop belongs in the app.** The app detects that a book
  is encrypted and asks the extensions to remove it. Extensions for a scheme or a shop are not a part of this repository
- The app holds `android.permission.INTERNET` so that an extension declaring `network` can
  use it, and for the direct connection to the user's other devices (`sync/direct/`), which is off until they connect one.
  Nothing else in the app makes a request. `runtime.js` strips the browser's own
  interfaces from the page, because WebRTC ignores `blockNetworkLoads`
- An extension must declare what it uses — `decrypts`, `fulfills`, `hosts`, `downloads` — and the
  app enforces the declaration, so never add a fallback that treats an empty list as "everything"

### Dictionary & Language Support

- Hyphenation support for multiple languages
- Multilingual text processing

### App Icons

- The drawings are in `icons_src/ruina`; `make.py` there makes all icon files of the app from them. Do not edit those by hand
- `cover.py` there makes the cover of the opening book, `animate.py` moving banners for web pages. In the app, `RuinaBanner` draws the moving banner of the chosen icon
- `FirstStartScene` breaks the book of the icon at the very first start. It takes the parts of the drawing by their order in the banner file of the default icon
- Each icon has an entry in `AppIcon.kt` of `:ui`, colours in `IconColors.kt` there, and an `activity-alias` in the manifest (`LauncherIcon.kt` of `:app`). **Never remove or rename an alias**: who has chosen it would lose the app from the home screen
- The alias is only changed when the user leaves the app, because Android closes an app whose alias is disabled

## Book Info Navigation

When navigating to BookInfo screen, prefer database id lookup over path lookup.

Routes:

- `BookInfoRoute(filePath: String, fromReader: Boolean = false, bookId: Long? = null)`

`AppScreens.findBook(id, path)` does this: the id first, then the path. Use it for every screen that gets a book by its route.

Call sites that create `BookInfoRoute` must pass `bookId = bookInfo.id` whenever available.

## Code Style

### Kotlin Conventions

- Use **Kotlin official code style** (`kotlin.code.style=official` in gradle.properties)
- Target JVM 25 (`compileSdk = 36`, `minSdk = 23`)

### Imports

- Group imports: Android framework → AndroidX → Compose → Kotlin stdlib → Project packages
- Use wildcard imports sparingly; prefer specific imports
- Alphabetize imports within groups

### Naming Conventions

- Classes: PascalCase (`LibraryViewModel`, `BookInfo`)
- Functions/properties: camelCase (`loadRecentBooks`, `catalogBooks`)
- Constants: SCREAMING_SNAKE_CASE (`EXTRA_ORIGINAL_FILENAME`)
- Composables: PascalCase ending with "Screen" or "Sheet" (`LibraryScreen`, `ReaderTocSheet`)
- Private backing fields: `_underscore` prefix for StateFlow (`_recentBooks`)

### Compose Patterns

- Use `@Composable` functions for UI components
- Expose public `StateFlow`/`State` properties, keep `MutableStateFlow` private
- Use `collectAsState()` in composables to observe state
- Prefer Material3 components from `androidx.compose.material3`
- Use `@file:OptIn()` for experimental APIs at file level

### Architecture

- A ViewModel in `:ui` is a plain `ViewModel`. What it needs of the program it gets from `AppServices` (`AndroidServices`, `DesktopServices`); make it on the main thread
- ViewModels that only Android has are in `:app` and extend `AndroidViewModel`
- Use `viewModelScope` for coroutine launching
- Database access via `LibraryAccess` (on Android `DBServiceAccessor`), see "Database"
- Navigation uses Jetpack Navigation Compose with type-safe routes (`@Serializable`)

### Error Handling

- Use `try-catch` for IO operations and JNI interactions
- Log errors via `SRLog` (custom logging wrapper): `SRLog.create("tag")`
- Return sensible defaults on error (empty lists, null)

### File Headers

- License header required: GPL v3 for original code
- Include attribution comment for derived code (e.g., CoolReader)

## Modules

| Module | Contains | Never contains |
|---|---|---|
| `:core` (plain Kotlin) | Models, settings, engine interfaces, files of books, rules of sync and extensions: all that Android and Linux share | Android, Compose, Swing, `java.nio.file`, `java.util.Base64`, texts for users |
| `:engine` (plain Kotlin) | The adapter of the engine, from `app/src/engines/<id>/kotlin` | What a second engine would share |
| `:ui` (Compose Multiplatform) | Texts, icons, theme, and all of the interface that Android and Linux share | `android.*`, Swing |
| `:app` | What only Android has | Shared logic |
| `:desktop` | What only the app for Linux has | Shared logic |

`:core` and `:engine` keep the packages of `:app`, so a file can move without changing its package. `animalsnifferMain` finds what Android 6 lacks.

## Package Structure

```txt
org.eu.nl.syu.yareader/
├── animation/             # Page flip and UI animations
├── audio/                 # Audiobook infrastructure and models
├── backup/                # Backup/restore functionality
├── db/                    # Database services and contracts
├── dictionary/            # Hyphenation and language support
├── extensions/            # Extension system, see EXTENSIONS.md
├── playback/              # Audio playback service (Media3/ExoPlayer)
├── reader/
│   ├── helpers/           # Reader helper classes
│   └── jni/               # JNI bindings to CREngine-NG
├── sync/                  # Sync between devices: one status file per device in <book folder>/files/.yareader
├── tts/                   # Text-to-Speech service and UI
├── ui/
│   ├── screens/
│   │   ├── audiobooks/    # Audiobook browsing and playback screens
│   │   ├── debug/         # Debug screens
│   │   ├── history/       # Reading stats and the look back on a year
│   │   ├── importexport/  # Import/export functionality UI
│   │   ├── library/       # Library/book management screens
│   │   ├── loading/       # Loading screen
│   │   ├── onboarding/    # First-run screens
│   │   ├── reader/        # Reader view screens (with TTS/audiobook integration)
│   │   ├── settings/      # Settings screen
│   │   └── startup/       # Startup flow screens
│   └── components/        # Shared UI components
└── viewmodel/             # ViewModel classes

eu.nl.syu.genrescollection/  # Genre data module, plain Kotlin
mygesturedetector/           # Custom gesture detection library
```

## Key Patterns

### StateFlow Pattern in ViewModels

```kotlin
private val _items = MutableStateFlow<List<T>>(emptyList())
val items: StateFlow<List<T>> = _items.asStateFlow()
```

### Screens and Navigation

- `AppRoot` in `:ui` is what is around all screens: theme, status strip, transitions, dialogs. Each group of screens has a file: `LibraryGraph.kt`, `AudiobookGraph.kt`, `SettingsGraph.kt`, `DebugGraph.kt`. Add a screen there, not in `LibraryActivity`
- They get everything from `AppScreens`, and ask the window through `AppWindow` (`openBook`, `applySettings`). Read `AppScreens.settings` inside of a screen, never while the graph is built
- `ReaderScreen` of `:ui` is everything around the page of a book; the page itself is its slot `page`. On Android `LibraryActivity` (`ReaderPage`) fills it with `ReaderView`
- On Linux `DesktopReader` fills it: `OpenBook` is one book in the window with its mouse and keys (`PageInput.kt`), `BookPage` shows its pages. The book is closed as soon as another screen is shown, and opened again on the way back
- What is around the page opens in a `PanelSheet` of our own, because the sheet of Material takes a tenth of a second to appear. With a mouse, the menu and its submenu *Style* are a `MenuPopup` at the pointer
- What the panels of the reader want to know or change is in `ReaderPanels`, for both systems
- On Linux `LibraryWindow` holds the screens. `MainWindow` is the window around it: place, full screen, scale, keys that work everywhere, errors
- The size of the interface on Linux is the scale of the screen (`ScreenScale`, Java doesn't know it) times the setting `INTERFACE_SCALE`, as `LocalDensity`. So measure with `isWideWindow` or `LocalDensity`, never with `containerDpSize`
- On Linux `SpareMemory` gives memory back when the program rests. Java wouldn't: it keeps what an import needed. Big pictures are handled with Skia, not with `BufferedImage`, whose memory stays until Java cleans up
- On Android `PictureMemory` is emptied in the background. Add each new cache of pictures to it
- What Escape does before it goes back is an `EscapeHandler`. It is nothing on Android
- What the systems do in their own way is in `ui/platform` of `:ui`: file dialogs, times, full windows, whether the desktop is dark (`LocalSystemIsDark`, on Linux from `DesktopPreferences`). The way back is `androidx.compose.ui.backhandler`
- `viewModel()` needs a block that makes the model: without it, it only works on Android
- Routes are in `:ui`, those without values in `LibraryRoutes`. Never rename or move a route class: Android keeps its name when it closes the app to bring it back
- A question or an error is a `MessageDialog`; a short notice is `AppServices.current.showMessage(text)`

### The reader

- `ReaderSession` in `:core` is everything about the open book: loading, pages, commands, place, selection, bookmarks, reading time. It knows no view; what it shows is in `state`, and it draws on a `PageSurface`. Put logic there, not in a view
- It is used on the main thread and works on the thread of the engine. Changes of title, series or bookmarks made elsewhere while the book is open have to be told to it (`onBookEdited`, `onSeriesChanged`)
- `ReaderView` of `:app` shows the pages on Android and has the gestures, keys and the voice. What it wants of the window is in `ReaderHost`: navigation, messages, device
- The page isn't drawn again while text is selected: `TextSelection` only asks the engine for the places of the lines, and the surface draws them over the page in the colour of `SelectionTint`. The engine draws only search results and what is read aloud
- `QuoteScreen` shares selected text as a picture (`QuotePicture`) or as text. Giving something to other apps or the clipboard is `AppServices.sharing`
- After a change of the style, the page is drawn at once with `renderPageAhead`, and the book is laid out behind it. Until then the number of pages isn't known. Don't ask the engine for a place in between: it would lay out the whole book first
- `PageMotion` moves a page by the time that has passed. Never move it by a number of pixels per frame, screens differ
- `ReaderSessionTest` runs with the real engine on both systems
- `ReadingClock` counts the reading time by pages: skimmed pages, short looks into a book and hours on one page don't count. A sitting is one `ReadingSession` that grows; `words` and `wordsTime` of it give the reading speed. Never count time by how long a book is open
- `ReadingStats` in `:core` counts what the page *Reading stats* and the look back on a year (`RewindScreen`) show. Speed leaves out what is much faster or slower than usual for this user. When a book was finished isn't stored: it is the last time it was read
- Links, pictures and bookmarks in the text answer to a long press. On Linux links and bookmarks to a click, pictures to holding
- Tap zones are only for fingers. With a mouse the left and right third turn pages, a click between them and the right or middle button anywhere open the menu
- On Linux a click that turns pages or opens a panel acts when the button is let go, and doesn't wait for a second one. Text is selected by dragging or holding, and by a double click where a click doesn't turn pages
- A picture in front of the page is `OpenPicture` in `ReaderViewModel`, shown by `PictureView`. The page keeps the keys and passes them on
- A file that Linux opens from anywhere is looked for in the library by its contents, and copied if it isn't there: `isFromOutside` of `ReaderSession.load`
- Emoji with outlines and gradients (COLR version 1) are drawn by `lvcolrv1.cpp` of the engine. `EmojiTest` compares them with pictures of a browser

### Covers and drawing

- `BookCovers` loads covers, `BookLooks` adds colours and page edges. Pictures are `ImageBitmap`; what each system does in its own way is in `Pictures.kt`
- Text in a picture that is drawn away from the screen: `AppServices.current.printedText`
- `swatchesOf` finds the same colours as Palette of AndroidX. `BookDrawingTest` has values from a phone: a change there changes how every book looks
- `LibraryWindowTest` of `:desktop` uses the pages of the library in a window that nobody sees. Add new pages to it
- Tests in `:ui` that draw need Skia, which exists for Linux on x86-64 and ARM, but not for Termux

### Navigation Route Pattern

```kotlin
@Serializable
data class MyRoute(val id: Long, val param: String = "")
```

### Database Access Pattern

```kotlin
val books = dbServiceAccessor.awaitRecentBooks(10)       // in a coroutine, see LibraryCalls.kt

dbServiceAccessor.withLibrary { library ->               // elsewhere
    library.loadRecentBooks(10) { books -> … }
}
```

## Texts

All texts are in `ui/src/commonMain/composeResources/values` and `values-ru`, not in `res/values` of the app.

- In a screen `stringResource(Res.string.x)` of `org.jetbrains.compose.resources`, elsewhere `textOf(Res.string.x)`.
- Values only as `%1$s` or `%1$d`. Anything else, such as `%s` or `%.2f`, is shown as it is; `TextFormatsTest` finds it. A single `%` is just a percent sign.
- No escapes for quotes: write `'`, not `\'`.
- A text without a translation is shown in English.
- `textOf` keeps its dispatcher (`Dispatchers.Unconfined`): without it, the cache of the texts holds the thread that asked first, and with it the window.
- Icons are in `Icons.kt` of `:ui`, one line each. Its comment says where to get another one.

## Database

`DBWrapper` (all queries), `LibrarySchema` and `LibraryDatabase` (its queue) are in `:core`. They use `SqlDatabase`: `AndroidDatabase` over the SQLite of the device, `DesktopDatabase` over a bundled one.

- **Only SQL that SQLite 3.8 can read**: no `STRICT`, generated columns or indexes on expressions. Android 6 deletes a database that it can't read.
- On Linux the database has a log (WAL), which is moved into the file a moment after saving. `withoutWaiting` is for what the next import would find again: it doesn't wait for the disk. What an import does for every book or at its start belongs there too: a busy disk can take seconds for a single wait.
- Values are arguments, never a part of the SQL. Searches use `SqlDatabase.contains`.
- No row may be above 2 MB, Android can't read it again. `CoverSize` keeps covers small.
- An upgrade adds only what is missing, and lets errors out. Never catch them in `LibrarySchema`.
- Tests in `app/src/sharedTest` run on a device and on Linux.

## Import

`ImportJob` in `:core` copies, links and searches for books; `BookImporter` reads one file; the files of the next few books are opened, copied and hashed at the same time (`prepare`), while the engine reads one after the other; `LibraryProcessingService` only runs it on Android and shows it. It waits for the engine, the database and extensions, so never start it on one of the `TaskQueues`. On Linux `LibraryImports` does the same, and also looks for new books by itself. `ImportTest` runs on both systems.

- New files are in the library at once, before any of them is read: such a book `isOnlyListed` and has no title, cover or hash until the import has read it. If the import is stopped, they are taken out again; if the app was closed, the next import reads them.
- The library shows the books of the chosen folder only. Books of the folder before get an address that begins with `left:` and come back with their places and notes when their folder is chosen again. `awaitAllBooks` has them too: use it for backup and sync, never to show books.
- The page of an import follows it at a pace that can be read, `ImportPlayback`. The import never waits for the page; the button to close it is there as soon as the import is over.
- Files that are no books are remembered in `refused_file`, and only read again when they have changed.
- `readDetails` of the engine reads simple EPUBs without opening them, on many threads; only books that it gives back as null go through the one thread of the engine. Saving runs beside reading, in groups (`ImportJob.Saving`). A thousand books take less than half a second on Linux: measure after changing anything here
- Fingerprints of whole files come from `ReaderEngines.newSha256()`. Java's own is ten times slower on Linux, where only its quick compiler is used (`-XX:TieredStopAtLevel=1`)
- Covers are made small once, by the import (`awaitLimitedCover`). `saveNewBooks` expects them like that. JPEGs are made smaller by the engine (`shrinkCover`), which needs no memory for the whole picture.
- Big books (`BookCompletion.MIN_SIZE`) are read briefly: they are in the library without cover and fingerprint, and `BookCompletion` adds both in the background. So a fingerprint can be missing (`KnownFile.hasFingerprint`). Files of the same size are never read briefly, otherwise a copy would be a second book.
- Never ask the database once per book: what is known is loaded once per import. Each question would wait behind those of the window.
- On Android a `DocumentFolder` opens books by the ids of a listing that is a few seconds old (`RecentFolders`). Without it, other apps list their whole folder again for each book. Only device storage can do without, and is fastest where the app may use paths (`PlainFolder`).

## Backup

`Backup` in `:core` makes and restores backups, `BackupFile` is their format, `BackupSettings` decides what of the settings may go to another device.

- Released apps must be able to read new files: never change what is there, only add sections. `ReleasedAppReadsBackupTest` checks it.
- Every setting needs a `SettingKind`. One without it never leaves the device.
- An old backup never replaces the icon of a series that was chosen later. Icons whose books aren't there yet wait in a file and are tried again after each import.

## Sync between devices

`sync/direct/` connects devices without another app. iroh is only used through `Carrier.kt` and is not trusted: everything goes through `SealedPipe` first, and nothing but its output may ever be given to a `Pipe`.

Read "For developers" in `docs/device-sync.md` before changing anything in `sync/`, or anything that saves a whole `BookInfo` it has loaded earlier.

## The engine

The app uses the reader engine only through the contracts in the `engine` package of `:core`, so it can be swapped at build time.
Exactly one engine is compiled into the app:

- `ReaderEngineProvider`: entry point of an engine; `ReaderEngine`: fonts, metadata, covers; `EngineDocument`: one open book.
- Each engine has a folder `app/src/engines/<id>/`: `kotlin/`, and if needed `cpp/CMakeLists.txt` and `proguard-rules.pro`.
- App code uses `ReaderEngines.active`, which `RuinaApplication` sets at the start. Never name classes of an engine (`CREngineNGBinding`, `LVDocViewWrapper`) outside of the engine's folder.
- To add an engine, follow [`ENGINES.md`](ENGINES.md). Update it when an interface or its use changes.
- To build with it: `-PreaderEngine=<id>`, or `ORG_GRADLE_PROJECT_readerEngine=<id>` for `tools/dev-build.sh`. Default: `crengine-ng`.
- Saved positions, bookmarks and rendering modes belong to the engine that made them; they are not converted, and the database does not record which engine that was.

The source of the default engine, crengine-ng, is in `vendor/crengine-ng`, a copy of upstream with changes of our own. Edit it there; see
`vendor/README.md` for the upstream commit, how to update it, and how to run its tests.

After a change in it, build it before the app (Gradle only links the result):

```bash
cd tools/engine-build && ARCH_LIST=arm64-v8a ./build-all.sh release
```
