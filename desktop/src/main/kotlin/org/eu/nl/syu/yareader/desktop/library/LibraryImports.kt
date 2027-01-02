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

package org.eu.nl.syu.yareader.desktop.library

import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.eu.nl.syu.yareader.core.BackgroundThread
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.desktop.DesktopProgram
import org.eu.nl.syu.yareader.desktop.platform.LibraryFolderWatcher
import org.eu.nl.syu.yareader.desktop.platform.WatchedFiles
import org.eu.nl.syu.yareader.library.BookCompletion
import org.eu.nl.syu.yareader.library.FontImport
import org.eu.nl.syu.yareader.library.ImportError
import org.eu.nl.syu.yareader.library.ImportItem
import org.eu.nl.syu.yareader.library.ImportJob
import org.eu.nl.syu.yareader.library.ImportKind
import org.eu.nl.syu.yareader.library.ImportProgress
import org.eu.nl.syu.yareader.library.PlainFolder
import org.eu.nl.syu.yareader.library.SyncFolder
import org.eu.nl.syu.yareader.library.SyncFolderRules
import org.eu.nl.syu.yareader.library.allFiles
import org.eu.nl.syu.yareader.library.signature
import org.eu.nl.syu.yareader.reader.ReaderEngineObjectsAccessor
import org.eu.nl.syu.yareader.settings.KeyValueStore
import org.eu.nl.syu.yareader.settings.PropNames

/**
 * Runs the imports, one at a time, and looks for new books by itself unless the user has turned that off. What an
 * import does is in [ImportJob].
 *
 * @param memory keeps what is only true for this computer
 */
class LibraryImports(private val program: DesktopProgram, private val memory: KeyValueStore) {
    val progress = ImportProgress()

    // Not on a thread with a queue: the database would deliver its answers to the thread that is waiting for them
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watched = MutableStateFlow<Watched?>(null)

    @Volatile
    private var watcher: LibraryFolderWatcher? = null

    /** What is going on in the background, see [BookCompletion]. */
    @Volatile
    private var completion: Job? = null

    private data class Watched(val folder: File?, val isAutomatic: Boolean)

    fun copyFiles(files: List<File>) = start(ImportKind.FileCopy) { job.copyBooks(files.map { itemOf(it, it.name) }) }

    fun copyFolder(folder: File) = start(ImportKind.FolderCopy) { job.copyBooks(filesIn(folder)) }

    /** The books stay where they are. */
    fun linkFolder(folder: File) = start(ImportKind.FolderLink) { job.linkBooks(folder) }

    fun importFonts(folder: File) = start(ImportKind.ImportFonts) {
        val own = File(program.folders.data, "fonts")
        if (FontImport(program.storage, own, progress).copyFonts(filesIn(folder)) > 0) {
            BackgroundThread.await { ReaderEngineObjectsAccessor.peekEngineObjects()?.engine?.initFontsFromDir(own) }
        }
    }

    /**
     * Looks for new, moved and lost books in the folder of the library, and watches it from then on. For a folder that
     * was just chosen it has to be this order: otherwise the watching may find the books first, and this would tell the
     * user that there are none.
     *
     * @param isForced reads again those that are known
     */
    fun searchLibrary(isForced: Boolean = false) = start(ImportKind.LibraryFolder) {
        val folder = program.libraryFolder ?: return@start
        val watcher = watcher
        try {
            val result = job.searchLibraryFolder(folder.path, isForced) { watcher?.isBeingWritten(File(folder, it.path)) == true }
            if (result.isComplete && !result.isCanceled) memory.change(SIGNATURE to result.signature)
            changedBooks = result.missingChanged
        } finally {
            watch()
        }
    }

    /** How many books or fonts there are in the program's own folders. */
    fun countOwn(): Pair<Int, Int> = countFiles(program.folders.books) to countFiles(File(program.folders.data, "fonts"))

    private fun countFiles(folder: File) = if (folder.isDirectory) PlainFolder(folder).allFiles().files.size else 0

    private fun itemOf(file: File, label: String) = ImportItem(program.storage.addressOf(file.absoluteFile), label, file.name, file.length())

    private fun filesIn(folder: File): List<ImportItem> {
        val found = PlainFolder(folder).allFiles(progress::isStopRequested)
        if (!found.isComplete) progress.onError(ImportError.NoPermissions)
        return found.files.map { itemOf(File(folder, it.path), "${folder.name}/${it.path}") }
    }

    private class Running(val job: ImportJob) {
        /** Besides those that were added. */
        var changedBooks = 0
    }

    /** @return false if another import is running, or something could not be read */
    private fun start(kind: ImportKind, work: suspend Running.() -> Unit): Deferred<Boolean> {
        val hasBegun = progress.begin(kind)
        if (!hasBegun) progress.refuse()
        return scope.async {
            if (!hasBegun) {
                // For a folder that was chosen while another import runs
                watch()
                return@async false
            }
            // It goes on afterwards
            completion?.cancelAndJoin()
            progress.onNewBooks = { program.services.libraryImports.tryEmit(Unit) }
            val running = Running(program.importJob(progress))
            val start = TimeSource.Monotonic.markNow()
            try {
                running.work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("the import has failed", e)
                progress.onError(ImportError.ReadDataFailed)
            }
            val result = progress.status
            log.info("${result.totalFiles} files in ${start.elapsedNow()}, ${result.addedCount} are in the library now")
            if (kind != ImportKind.ImportFonts) {
                if (result.addedCount > 0) program.backup.addPendingIcons()
                if (result.addedCount + running.changedBooks > 0) {
                    program.services.libraryImports.emit(Unit)
                    // Another device may already know something about the new books
                    program.sync.request()
                }
            }
            progress.end()
            completeBooks()
            result.lastError == ImportError.None
        }
    }

    private fun completeBooks() {
        completion = scope.launch {
            if (BookCompletion(program.storage, program.library).completeAll() == 0) return@launch
            program.services.libraryImports.emit(Unit)
            program.sync.request()
        }
    }

    /** Looks for new books by itself from now on, as the settings say. Call it again when they have changed. */
    fun watch() {
        val isAutomatic = program.settings.getString(PropNames.App.SYNC_AUTO_IMPORT) != "0"
        val isFirst = watched.value == null
        watched.value = Watched(program.libraryFolder, isAutomatic)
        if (isFirst) scope.launch { watched.collectLatest { if (it?.folder != null) watch(it.folder, it.isAutomatic) } }
    }

    private suspend fun watch(folder: File, isAutomatic: Boolean) {
        program.storage.run { trash?.clean(this) }
        // The program may have been closed before they were
        if (!progress.isBusy && completion?.isActive != true) completeBooks()
        val changes = MutableSharedFlow<Unit>(replay = 1)
        val watcher = try {
            LibraryFolderWatcher.start(folder, BookFolders) {
                if (it == LibraryFolderWatcher.Change.STATUS_FILES) program.sync.request() else changes.tryEmit(Unit)
            }
        } catch (e: IOException) {
            log.warn("'$folder' can't be watched", e)
            null
        }
        this.watcher = watcher
        try {
            if (isAutomatic) coroutineScope {
                launch {
                    changes.collectLatest {
                        // More often comes at once
                        delay(CHANGE_DELAY)
                        while (progress.isBusy) delay(CHANGE_DELAY)
                        searchIfChanged(folder)
                    }
                }
                // Not every change is reported, and none is while the program is closed
                while (true) {
                    changes.emit(Unit)
                    delay(CHECK_INTERVAL)
                }
            }
            // Books that the user got from another device are wanted all the same
            else program.sync.direct.arrivedBooks.collect {
                while (progress.isBusy) delay(CHANGE_DELAY)
                searchLibrary().await()
            }
        } finally {
            this.watcher = null
            watcher?.close()
        }
    }

    private suspend fun searchIfChanged(folder: File) {
        val scan = program.storage.scan() ?: return
        if (scan.isComplete && scan.signature(folder.path) != memory.getString(SIGNATURE)) searchLibrary().await()
    }

    /** The import that is running is not finished, but what it has done stays. */
    fun close() {
        progress.requestStop()
        scope.cancel()
    }

    private object BookFolders : WatchedFiles {
        override fun isBookFolder(name: String, isTopLevel: Boolean) = SyncFolderRules.shouldScanFolder(name, isTopLevel)
        override fun isBook(name: String) = SyncFolderRules.isBook(name)
        override val statusFolder = SyncFolder.STATUS
    }

    private companion object {
        val log = SRLog.create("imports")
        const val SIGNATURE = "library.signature"
        val CHANGE_DELAY = 500.milliseconds
        val CHECK_INTERVAL = 5.minutes
    }
}
