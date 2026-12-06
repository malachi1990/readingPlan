package org.bible.reading.importer.service

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bible.reading.importer.BookImportRegistry
import org.bible.reading.importer.BookImporter
import org.bible.reading.importer.sword.SwordGenBookWriter
import org.bible.reading.jsword.SwordManager
import org.crosswire.jsword.book.Book
import org.crosswire.jsword.book.Books
import org.crosswire.jsword.book.sword.SwordBookDriver
import java.io.File

sealed class ImportItemStatus {
    object Pending : ImportItemStatus()
    data class InProgress(val step: String, val fraction: Float = 0.05f) : ImportItemStatus()
    data class Success(val book: Book) : ImportItemStatus()
    data class Failed(val errorMessage: String) : ImportItemStatus()
    object Cancelled : ImportItemStatus()
}

data class ImportQueueItem(
    val id: Long,
    val file: File,
    val status: ImportItemStatus = ImportItemStatus.Pending,
    val canonicalPath: String = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
)

/**
 * Service that orchestrates importing external documents (EPUB, PDF, MOBI, and future formats)
 * and converting them into CrossWire Sword modules, including background queue execution
 * and cooperative cancellation.
 */
class BookImportService(
    private val manager: SwordManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val importerLookup: (File) -> BookImporter? = { BookImportRegistry.findImporter(it) }
) {

    val queueItems = mutableStateListOf<ImportQueueItem>()
    var isProcessing by mutableStateOf(false)
        private set
    var isQueueDialogOpen by mutableStateOf(false)
    var lastImportedBook by mutableStateOf<Book?>(null)
        private set

    private val queueLock = Any()
    private var nextItemId = 1L
    private var workerJob: Job? = null
    private var activeItemId: Long? = null
    private var activeItemJob: Job? = null
    private var activeCancelRequested = false

    /**
     * Adds one or more files to the background import queue and starts processing
     * sequentially on [scope] if not already running. Skips files that are already
     * pending or currently in progress.
     */
    fun enqueueFiles(files: List<File>): List<ImportQueueItem> {
        if (files.isEmpty()) return emptyList()
        // Resolve canonical paths once per incoming file outside queueLock
        val resolvedIncoming = files.map { file ->
            file to runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        }
        val added = mutableListOf<ImportQueueItem>()
        synchronized(queueLock) {
            val activePaths = HashSet<String>(queueItems.size)
            for (item in queueItems) {
                if (item.status is ImportItemStatus.Pending || item.status is ImportItemStatus.InProgress) {
                    activePaths.add(item.canonicalPath)
                }
            }
            for ((file, targetPath) in resolvedIncoming) {
                if (activePaths.add(targetPath)) {
                    val item = ImportQueueItem(id = nextItemId++, file = file, canonicalPath = targetPath)
                    queueItems.add(item)
                    added.add(item)
                }
            }
            if (added.isNotEmpty() || queueItems.any { it.status is ImportItemStatus.Pending }) {
                ensureWorkerLocked()
            }
        }
        return added
    }

    fun enqueueFile(file: File): ImportQueueItem? = enqueueFiles(listOf(file)).firstOrNull()

    fun removeItem(itemId: Long): Boolean {
        synchronized(queueLock) {
            val idx = queueItems.indexOfFirst { it.id == itemId }
            if (idx < 0) return false
            if (queueItems[idx].status is ImportItemStatus.InProgress) return false
            queueItems.removeAt(idx)
            return true
        }
    }

    /**
     * Cancels a queued ([ImportItemStatus.Pending]) or active ([ImportItemStatus.InProgress]) import item.
     * For active items, cooperatively cancels conversion and cleans up any partial module files.
     */
    fun cancelItem(itemId: Long): Boolean {
        synchronized(queueLock) {
            val idx = queueItems.indexOfFirst { it.id == itemId }
            if (idx < 0) return false
            val item = queueItems[idx]
            return when (val status = item.status) {
                is ImportItemStatus.Pending -> {
                    queueItems[idx] = item.copy(status = ImportItemStatus.Cancelled)
                    true
                }
                is ImportItemStatus.InProgress -> {
                    if (activeItemId == itemId) {
                        activeCancelRequested = true
                        updateItemStatusLocked(
                            itemId,
                            ImportItemStatus.InProgress("Cancelling...", status.fraction)
                        )
                        activeItemJob?.cancel(CancellationException("Import cancelled by user"))
                        true
                    } else {
                        false
                    }
                }
                is ImportItemStatus.Success,
                is ImportItemStatus.Failed,
                is ImportItemStatus.Cancelled -> false
            }
        }
    }

    /**
     * Cancels all pending and currently active import items in the queue.
     */
    fun cancelAll(): Boolean {
        var cancelledAny = false
        synchronized(queueLock) {
            for (idx in queueItems.indices) {
                val item = queueItems[idx]
                when (val status = item.status) {
                    is ImportItemStatus.Pending -> {
                        queueItems[idx] = item.copy(status = ImportItemStatus.Cancelled)
                        cancelledAny = true
                    }
                    is ImportItemStatus.InProgress -> {
                        if (activeItemId == item.id) {
                            activeCancelRequested = true
                            queueItems[idx] = item.copy(
                                status = ImportItemStatus.InProgress("Cancelling...", status.fraction)
                            )
                            activeItemJob?.cancel(CancellationException("Import cancelled by user"))
                            cancelledAny = true
                        }
                    }
                    is ImportItemStatus.Success,
                    is ImportItemStatus.Failed,
                    is ImportItemStatus.Cancelled -> {}
                }
            }
        }
        return cancelledAny
    }

    fun retryItem(itemId: Long): Boolean {
        synchronized(queueLock) {
            val idx = queueItems.indexOfFirst { it.id == itemId }
            if (idx < 0) return false
            val item = queueItems[idx]
            if (item.status !is ImportItemStatus.Failed && item.status !is ImportItemStatus.Cancelled) return false
            queueItems[idx] = item.copy(status = ImportItemStatus.Pending)
            ensureWorkerLocked()
            return true
        }
    }

    fun clearFinished() {
        synchronized(queueLock) {
            queueItems.removeAll {
                it.status is ImportItemStatus.Success ||
                    it.status is ImportItemStatus.Failed ||
                    it.status is ImportItemStatus.Cancelled
            }
        }
    }

    suspend fun awaitIdle() {
        while (true) {
            val job = synchronized(queueLock) { workerJob }
            if (job == null || !job.isActive) {
                val stillActive = synchronized(queueLock) {
                    queueItems.any { it.status is ImportItemStatus.Pending || it.status is ImportItemStatus.InProgress }
                }
                if (!stillActive) break
            }
            job?.join()
        }
    }

    private fun updateItemStatusLocked(itemId: Long, newStatus: ImportItemStatus) {
        val idx = queueItems.indexOfFirst { it.id == itemId }
        if (idx >= 0) {
            queueItems[idx] = queueItems[idx].copy(status = newStatus)
        }
    }

    private fun ensureWorkerLocked() {
        if (workerJob?.isActive == true) return
        isProcessing = true
        workerJob = scope.launch {
            try {
                while (true) {
                    val nextItem = synchronized(queueLock) {
                        val item = queueItems.firstOrNull { it.status is ImportItemStatus.Pending }
                        if (item != null) {
                            updateItemStatusLocked(item.id, ImportItemStatus.InProgress("Starting import...", 0.05f))
                            activeItemId = item.id
                            activeItemJob = null
                            activeCancelRequested = false
                            isProcessing = true
                        } else {
                            activeItemId = null
                            activeItemJob = null
                            activeCancelRequested = false
                            isProcessing = false
                        }
                        item
                    } ?: break

                    var result: Result<Book>? = null
                    var compiledResult: SwordGenBookWriter.CompilationResult? = null
                    val itemJob = launch {
                        result = importFileInternal(
                            file = nextItem.file,
                            onProgress = { step, fraction ->
                                synchronized(queueLock) {
                                    if (activeItemId == nextItem.id && !activeCancelRequested) {
                                        updateItemStatusLocked(nextItem.id, ImportItemStatus.InProgress(step, fraction))
                                    }
                                }
                            },
                            onCompiled = { compilation ->
                                compiledResult = compilation
                            }
                        )
                    }

                    synchronized(queueLock) {
                        activeItemJob = itemJob
                        if (activeCancelRequested) {
                            itemJob.cancel(CancellationException("Import cancelled by user"))
                        }
                    }

                    itemJob.join()

                    val wasCancelled = synchronized(queueLock) {
                        activeCancelRequested || itemJob.isCancelled
                    }
                    if (wasCancelled && result?.isSuccess == true && compiledResult != null) {
                        cleanupCompilation(compiledResult)
                        withContext(NonCancellable + Dispatchers.Main) {
                            manager.lastOperationMessage = "Cancelled import of '${nextItem.file.name}'"
                            manager.isOperationSuccess = true
                        }
                    }

                    synchronized(queueLock) {
                        activeItemJob = null
                        activeItemId = null
                        activeCancelRequested = false

                        val currentIdx = queueItems.indexOfFirst { it.id == nextItem.id }
                        if (currentIdx >= 0 && queueItems[currentIdx].status is ImportItemStatus.InProgress) {
                            when {
                                wasCancelled -> {
                                    updateItemStatusLocked(nextItem.id, ImportItemStatus.Cancelled)
                                }
                                result != null -> {
                                    result.fold(
                                        onSuccess = { book ->
                                            updateItemStatusLocked(nextItem.id, ImportItemStatus.Success(book))
                                            lastImportedBook = book
                                        },
                                        onFailure = { err ->
                                            updateItemStatusLocked(
                                                nextItem.id,
                                                ImportItemStatus.Failed(err.message ?: "Unknown import error")
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            } finally {
                synchronized(queueLock) {
                    activeItemJob = null
                    activeItemId = null
                    activeCancelRequested = false
                    for (idx in queueItems.indices) {
                        if (queueItems[idx].status is ImportItemStatus.InProgress) {
                            queueItems[idx] = queueItems[idx].copy(status = ImportItemStatus.Cancelled)
                        }
                    }
                    isProcessing = false
                    workerJob = null
                    if (scope.isActive && queueItems.any { it.status is ImportItemStatus.Pending }) {
                        ensureWorkerLocked()
                    }
                }
            }
        }
    }

    /**
     * Imports a book from a local file, compiles it into a Sword module in `manager.appDir`,
     * refreshes installed books, and returns the imported [Book].
     */
    suspend fun importFile(
        file: File,
        onProgress: ((step: String) -> Unit)? = null
    ): Result<Book> = importFileInternal(file, onProgress = { step, _ ->
        onProgress?.invoke(step)
    })

    private suspend fun importFileInternal(
        file: File,
        onProgress: ((step: String, fraction: Float) -> Unit)? = null,
        onCompiled: ((SwordGenBookWriter.CompilationResult) -> Unit)? = null
    ): Result<Book> = withContext(Dispatchers.IO) {
        var compilation: SwordGenBookWriter.CompilationResult? = null
        try {
            coroutineContext.ensureActive()
            require(file.exists() && file.isFile) { "File does not exist: ${file.absolutePath}" }

            val importer = importerLookup(file)
                ?: return@withContext Result.failure(
                    IllegalArgumentException(
                        "No importer found for file '${file.name}'. Supported formats: " +
                            BookImportRegistry.getSupportedExtensions().joinToString { ".$it" }
                    )
                )

            coroutineContext.ensureActive()
            onProgress?.invoke("Parsing ${importer.formatName} file...", 0.20f)
            val importedBook = importer.parse(file)

            coroutineContext.ensureActive()
            onProgress?.invoke("Compiling into Sword module (${importedBook.chapters.size} sections)...", 0.60f)
            compilation = SwordGenBookWriter.write(
                appDir = manager.appDir,
                book = importedBook
            )
            onCompiled?.invoke(compilation)

            coroutineContext.ensureActive()
            onProgress?.invoke("Refreshing installed modules...", 0.90f)
            manager.refreshInstalledBooksAsync()

            coroutineContext.ensureActive()

            // Look up the newly installed book
            val initials = compilation.initials
            val installedBook = manager.installedBooks.firstOrNull {
                it.initials.equals(initials, ignoreCase = true)
            } ?: try {
                Books.installed().getBook(initials)
            } catch (_: Exception) {
                null
            }

            if (installedBook != null) {
                val loadedKeys = manager.getBookKeys(installedBook)
                val distinctKeyNames = loadedKeys.mapTo(HashSet(loadedKeys.size)) { it.name }
                if (loadedKeys.size != importedBook.chapters.size || distinctKeyNames.size != loadedKeys.size) {
                    cleanupCompilation(compilation)
                    return@withContext Result.failure(
                        IllegalStateException(
                            "Module '$initials' failed integrity verification: expected ${importedBook.chapters.size} unique sections, " +
                                "but JSword loaded ${loadedKeys.size} keys (${distinctKeyNames.size} unique names)."
                        )
                    )
                }
                coroutineContext.ensureActive()
                withContext(Dispatchers.Main) {
                    manager.lastOperationMessage = "Successfully imported '${importedBook.metadata.title}' as Sword module $initials"
                    manager.isOperationSuccess = true
                }
                Result.success(installedBook)
            } else {
                Result.failure(
                    IllegalStateException(
                        "Module '$initials' was written to ${compilation.confFile.absolutePath} but not detected by JSword. Please restart the app."
                    )
                )
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                if (compilation != null) {
                    cleanupCompilation(compilation)
                }
                withContext(Dispatchers.Main) {
                    manager.lastOperationMessage = "Cancelled import of '${file.name}'"
                    manager.isOperationSuccess = true
                }
            }
            throw e
        } catch (e: Exception) {
            if (compilation != null) {
                cleanupCompilation(compilation)
            }
            withContext(Dispatchers.Main) {
                manager.lastOperationMessage = "Import failed: ${e.message}"
                manager.isOperationSuccess = false
            }
            Result.failure(e)
        }
    }

    private suspend fun cleanupCompilation(compilation: SwordGenBookWriter.CompilationResult?) {
        if (compilation == null) return
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching {
                val registered = Books.installed().getBook(compilation.initials)
                if (registered != null) {
                    val driver = Books.installed().getDriversByClass(SwordBookDriver::class.java).firstOrNull()
                    if (driver != null) {
                        driver.delete(registered)
                    } else {
                        Books.installed().removeBook(registered)
                    }
                }
            }
            runCatching { if (compilation.confFile.exists()) compilation.confFile.delete() }
            runCatching { if (compilation.bdtFile.exists()) compilation.bdtFile.delete() }
            runCatching { if (compilation.datFile.exists()) compilation.datFile.delete() }
            runCatching { if (compilation.idxFile.exists()) compilation.idxFile.delete() }
            runCatching { if (compilation.moduleDir.exists()) compilation.moduleDir.deleteRecursively() }
            runCatching { manager.refreshInstalledBooksAsync() }
        }
    }

    /**
     * Imports multiple books sequentially from local files.
     */
    suspend fun importFiles(
        files: List<File>,
        onProgress: ((fileIndex: Int, totalFiles: Int, file: File, step: String) -> Unit)? = null
    ): List<Result<Book>> {
        val results = mutableListOf<Result<Book>>()
        for ((index, file) in files.withIndex()) {
            val result = importFile(file) { step ->
                onProgress?.invoke(index, files.size, file, step)
            }
            results.add(result)
        }
        return results
    }

    fun close() {
        synchronized(queueLock) {
            activeCancelRequested = true
            activeItemJob?.cancel()
            activeItemJob = null
            activeItemId = null
            workerJob?.cancel()
            workerJob = null
            isProcessing = false
        }
        scope.cancel()
    }
}
