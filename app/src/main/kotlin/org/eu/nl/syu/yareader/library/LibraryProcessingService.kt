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

package org.eu.nl.syu.yareader.library

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.eu.nl.syu.yareader.R
import org.eu.nl.syu.yareader.backup.backup
import org.eu.nl.syu.yareader.core.BackgroundThread
import org.eu.nl.syu.yareader.core.SRLog
import org.eu.nl.syu.yareader.core.TaskQueue
import org.eu.nl.syu.yareader.core.Utils
import org.eu.nl.syu.yareader.db.DBServiceAccessor
import org.eu.nl.syu.yareader.engine.ReaderEngine
import org.eu.nl.syu.yareader.extensions.AndroidExtensions
import org.eu.nl.syu.yareader.models.BookAddress
import org.eu.nl.syu.yareader.reader.ReaderEngineObjectsAccessor
import org.eu.nl.syu.yareader.sync.DeviceSync
import org.eu.nl.syu.yareader.ui.resources.*
import org.eu.nl.syu.yareader.ui.textOf

/** Runs the imports, one at a time, and shows them as notifications. What an import does is in [ImportJob]. */
class LibraryProcessingService : Service() {
    private val binder = LibraryProcessingBinder(this)
    private val database = DBServiceAccessor(this)
    private lateinit var notifications: NotificationManagerCompat

    // Not on a thread with a queue: the database would deliver its answers to the thread that is waiting for them
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val progress = ImportProgress()

    /** What is going on in the background, see [BookCompletion]. */
    @Volatile
    private var completion: Job? = null

    private val cancelReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            log.debug("received action: ${intent.action}")
            if (LIB_ACTION_CANCEL == intent.action) progress.requestStop()
        }
    }

    override fun onCreate() {
        super.onCreate()
        log.debug("library processing service created")
        database.bind()
        notifications = NotificationManagerCompat.from(this)
        // Register the channel with the system
        // You can't change the importance or other notification behaviors after this (excluding channel ID change)
        notifications.createNotificationChannel(
            NotificationChannelCompat.Builder(NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("LtReader Library")
                .setDescription("LtReader Library processing")
                .build()
        )
        ContextCompat.registerReceiver(this, cancelReceiver, IntentFilter(LIB_ACTION_CANCEL), ContextCompat.RECEIVER_EXPORTED)
        // The app may have been closed before they were
        completeBooks()
    }

    // If the system kills the service, it is made again, but it doesn't get the last intent once more
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        log.debug("LibraryProcessingService.Destroy()")
        progress.requestStop()
        scope.cancel()
        try {
            unregisterReceiver(cancelReceiver)
        } catch (_: Exception) {
        }
        database.unbind()
        notifications.cancel(NOTIFICATION_PROGRESS_ID)
        notifications.deleteNotificationChannel(NOTIFICATION_CHANNEL_ID)
        super.onDestroy()
    }

    // service functions

    internal fun copyFolder(folderUri: Uri) = start(ImportKind.FolderCopy, folderUri.path.orEmpty()) { engine ->
        job(engine).copyBooks(filesIn(folderUri))
    }

    internal fun copyFile(fileUri: Uri) = start(ImportKind.FileCopy, fileUri.path.orEmpty()) { engine ->
        val name = nameOf(applicationContext, fileUri)
        job(engine).copyBooks(listOf(ImportItem(addressOf(fileUri), name, name)))
    }

    internal fun indexFolder(folderPath: String) = start(ImportKind.FolderLink, folderPath) { engine ->
        job(engine).linkBooks(File(folderPath))
    }

    internal fun syncFolder(treeUri: Uri, forceImport: Boolean) {
        if (progress.isBusy && progress.kind == ImportKind.LibraryFolder) {
            // If this is another search of the folder, its progress and results are what the caller needs
            if (treeUri == searchedFolder) return
            // Nobody wants the books of the last one any more
            nextFolder = treeUri to forceImport
            progress.requestStop()
            return
        }
        // Another import is in the way, but the library would go on showing the last folder
        if (progress.isBusy) nextFolder = treeUri to forceImport else searchedFolder = treeUri
        start(ImportKind.LibraryFolder, treeUri.lastPathSegment?.substringAfterLast(':') ?: "$treeUri") { engine ->
            // The user can choose another folder while this runs
            val result = job(engine, bookStorageIn(treeUri)).searchLibraryFolder(treeUri.toString(), forceImport)
            if (result.isComplete && !result.isCanceled) SyncFolder.rememberSignature(applicationContext, result.signature)
            changedBooks = result.missingChanged
        }
    }

    internal fun importFonts(folderUri: Uri) = start(ImportKind.ImportFonts, folderUri.path.orEmpty()) { engine ->
        val folder = File(filesDir, "fonts")
        if (FontImport(bookStorage, folder, progress).copyFonts(filesIn(folderUri)) > 0) {
            val isDone = BackgroundThread.await { engine?.initFontsFromDir(folder) }
            log.info("registration of the new fonts: $isDone")
        }
    }

    internal fun enumAppStorage(storageType: LibraryProcessingBinder.AppStorageType, queue: TaskQueue, onResult: (Collection<String>) -> Unit) {
        scope.launch {
            val folder = when (storageType) {
                LibraryProcessingBinder.AppStorageType.AppLibrary -> getDir("books", MODE_PRIVATE)
                LibraryProcessingBinder.AppStorageType.AppFonts -> File(filesDir, "fonts")
            }
            val data = PlainFolder(folder).allFiles().files.map { it.path }
            queue.post { onResult(data) }
        }
    }

    // private implementation

    /** The folder whose books are searched now, and the one that was chosen in the meantime. */
    @Volatile
    private var searchedFolder: Uri? = null

    @Volatile
    private var nextFolder: Pair<Uri, Boolean>? = null

    private class Running {
        /** Besides those that were added. */
        var changedBooks = 0
    }

    private fun start(kind: ImportKind, subject: String, work: suspend Running.(ReaderEngine?) -> Unit) {
        if (!progress.begin(kind)) return progress.refuse()
        val isQuiet = kind == ImportKind.LibraryFolder
        progress.onEachFinished = { status, count, total ->
            // Nobody needs to hear about books that were there before
            if (!isQuiet || status != ItemStatus.SkippedCopy) show(NOTIFICATION_PROGRESS_ID) { buildProgressNotification(subject, kind, count, total) }
        }
        progress.onNewBooks = { mLibraryChanges.tryEmit(1) }
        scope.launch {
            if (!isQuiet) show(NOTIFICATION_PROGRESS_ID) { buildProgressNotification(subject, kind, -1, -1) }
            // It goes on afterwards
            completion?.cancelAndJoin()
            val running = Running()
            // An import can be requested before the main screen has started the engine
            val engine = ReaderEngineObjectsAccessor.leaseEngineObjects()
            try {
                running.work(engine.engine)
            } catch (e: CancellationException) {
                log.info("the import is canceled, the service is being destroyed")
                throw e
            } catch (e: Exception) {
                log.error("the import has failed", e)
                progress.onError(ImportError.ReadDataFailed)
            } finally {
                ReaderEngineObjectsAccessor.releaseEngineObject(engine)
                notifications.cancel(NOTIFICATION_PROGRESS_ID)
            }
            val result = progress.status
            log.debug("total files - ${result.totalFiles}; added - ${result.addedCount}; skipped - ${result.skippedCount}")
            if (kind != ImportKind.ImportFonts && result.addedCount > 0) backup(applicationContext, database).addPendingIcons()
            if (kind != ImportKind.ImportFonts) notifyLibraryChanged(result.addedCount + running.changedBooks)
            if (!isQuiet) show(NOTIFICATION_RESULT_ID) { buildResultNotification(subject, kind) }
            progress.end()
            val next = nextFolder
            nextFolder = null
            if (next != null) syncFolder(next.first, next.second) else completeBooks()
        }
    }

    private fun completeBooks() {
        completion = scope.launch { notifyLibraryChanged(BookCompletion(bookStorage, database).completeAll()) }
    }

    private fun job(engine: ReaderEngine?, storage: BookStorage = bookStorage) = ImportJob(
        storage,
        database,
        AndroidExtensions.get(applicationContext),
        bookDecryption(applicationContext),
        decryptedSources(applicationContext),
        temporary = File(cacheDir, "import"),
        isPdfSupported = engine?.isPdfSupportEnabled() ?: false,
        listener = progress,
    )

    /** All files in the folder that the user has chosen, or those that can be read. What can't is reported. */
    private fun filesIn(folderUri: Uri): List<ImportItem> {
        val folder = folderAt(this, folderUri)
        val found = folder.allFiles(progress::isStopRequested)
        if (!found.isComplete) progress.onError(ImportError.NoPermissions)
        log.info("${found.files.size} files found")
        val folderName = folderUri.lastPathSegment.orEmpty().substringAfterLast(':').trim('/').substringAfterLast('/')
        return found.files.mapNotNull { entry ->
            val address = entry.platformId?.let { addressOf(Uri.parse(it)) }
                ?: folder.localFile(entry.path)?.let { BookAddress(BookAddress.Place.OnDevice(it.absolutePath)) }
            address?.let { ImportItem(it, "$folderName/${entry.path}".trimStart('/'), entry.name, entry.size) }
        }
    }

    private fun notifyLibraryChanged(changedBooksCount: Int) {
        if (changedBooksCount > 0) {
            mLibraryChanges.tryEmit(changedBooksCount)
            // Another device may already know something about the new books
            DeviceSync.current.request()
        }
    }

    @SuppressLint("MissingPermission")
    private fun show(id: Int, build: () -> Notification) {
        val isAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (isAllowed) notifications.notify(id, build())
    }

    private fun buildProgressNotification(
        subject: String,
        kind: ImportKind,
        current: Int,
        total: Int
    ): Notification {
        val title = textOf(Res.string.app_name)
        var builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
        builder = builder.setDefaults(0)
        builder = builder.setSmallIcon(R.drawable.ic_logo)
        builder = builder.setContentTitle(title)
        val contextText = when (kind) {
            ImportKind.None -> ""
            ImportKind.FolderCopy -> textOf(
                Res.string.copying_folder___to_the_program_library,
                subject
            )

            ImportKind.FileCopy -> textOf(
                Res.string.copying_file___to_the_program_library,
                subject
            )

            ImportKind.FolderLink, ImportKind.LibraryFolder -> textOf(
                Res.string.indexing_folder_,
                subject
            )

            ImportKind.ImportFonts -> textOf(
                Res.string.import_fonts_from_folder_,
                subject
            )
        }
        builder = builder.setContentText(contextText)
        builder = if (current >= 0 && total > 0)
            builder.setProgress(total, current, false)
        else
            builder.setProgress(total, current, true)
        builder = builder.setOngoing(true)
        builder = builder.setAutoCancel(false)
        builder = builder.setPriority(NotificationCompat.PRIORITY_LOW)
        builder = builder.setShowWhen(false)
        builder = builder.setLocalOnly(false)
        //  add actions
        // cancel
        val cancelIntent = PendingIntent.getBroadcast(
            this,
            0,
            Intent(LIB_ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE
        )
        val actionBld = NotificationCompat.Action.Builder(
            R.drawable.ic_action_cancel,
            textOf(Res.string.cancel),
            cancelIntent
        )
        builder = builder.addAction(actionBld.build())
        builder = builder.setColor(Color.GRAY)
        builder = builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        // delete intent (no-op)
        val delPendingIntent = PendingIntent.getBroadcast(
            this,
            0,
            Intent(LIB_ACTION_NOOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        builder = builder.setDeleteIntent(delPendingIntent)
        return builder.build()
    }

    private fun buildResultNotification(
        subject: String,
        kind: ImportKind
    ): Notification {
        val title = textOf(Res.string.app_name)
        var builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
        builder = builder.setDefaults(0)
        builder = builder.setSmallIcon(R.drawable.ic_logo)
        builder = builder.setContentTitle(title)
        val contextText = when (kind) {
            ImportKind.None -> ""
            ImportKind.FolderCopy -> textOf(
                Res.string.copying_the_folder___to_the_program_library_is_complete,
                subject
            )

            ImportKind.FileCopy -> textOf(
                Res.string.copying_file___to_the_program_library_is_complete,
                subject
            )

            ImportKind.FolderLink, ImportKind.LibraryFolder -> textOf(
                Res.string.indexing_of_folder___is_complete,
                subject
            )

            ImportKind.ImportFonts -> textOf(
                Res.string.import_fonts_from_folder___is_complete,
                subject
            )
        }
        builder = builder.setContentText(contextText)
        builder = builder.setOngoing(false)
        builder = builder.setAutoCancel(true)
        builder = builder.setPriority(NotificationCompat.PRIORITY_LOW)
        builder = builder.setShowWhen(true).setWhen(Utils.timeStamp())
        builder = builder.setLocalOnly(false)
        return builder.build()
    }

    companion object {
        const val LIB_ACTION_NOOP = "ltreader.library.progress.noop";
        private const val LIB_ACTION_CANCEL = "ltreader.library.progress.cancel";

        private val log = SRLog.create("libsvc")
        private const val NOTIFICATION_PROGRESS_ID = 1
        private const val NOTIFICATION_RESULT_ID = 2
        private const val NOTIFICATION_CHANNEL_ID = "LtReader Lib C1";

        private val mLibraryChanges = MutableSharedFlow<Int>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        /** Emits the number of added or updated books when an import has changed the library. */
        val libraryChanges: SharedFlow<Int> = mLibraryChanges.asSharedFlow()
    }
}
