package org.bible.reading.tts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bible.reading.audio.model.AudioTrack
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.jsword.ModuleBook
import org.bible.reading.jsword.ChapterPassage
import org.bible.reading.jsword.SwordManager
import org.crosswire.jsword.book.Book
import org.crosswire.jsword.book.BookCategory
import org.crosswire.jsword.book.basic.AbstractPassageBook
import org.crosswire.jsword.passage.Key
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

enum class TtsContentKind {
    VERSE_CHAPTER,
    SECTION
}

enum class TtsGenerationStatus {
    PENDING,
    GENERATING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class GeneratedAudioEntry(
    val id: String,
    val moduleInitials: String,
    val moduleName: String,
    val moduleCategory: String,
    val itemKind: TtsContentKind,
    val bookOsis: String? = null,
    val bookName: String = "",
    val bookOrderIndex: Int = 0,
    val chapterNumber: Int = 0,
    val displayTitle: String,
    val relativeFileName: String,
    val file: File,
    val fileSizeBytes: Long,
    val durationMs: Long,
    val engineId: String,
    val voiceId: String,
    val voiceName: String,
    val createdAtEpochMs: Long
)

data class GeneratedModuleSummary(
    val moduleInitials: String,
    val moduleName: String,
    val moduleCategory: String,
    val entries: List<GeneratedAudioEntry>,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val isInstalled: Boolean,
    val installedBook: Book? = null
)

data class TtsGenerationRequest(
    val entryId: String,
    val moduleInitials: String,
    val moduleName: String,
    val moduleCategory: String,
    val itemKind: TtsContentKind,
    val bookOsis: String? = null,
    val bookName: String = "",
    val bookOrderIndex: Int = 0,
    val chapterNumber: Int = 0,
    val displayTitle: String,
    val targetFileName: String,
    val speechTextProvider: suspend () -> String
)

data class TtsGenerationQueueItem(
    val queueId: String,
    val entryId: String,
    val moduleInitials: String,
    val moduleName: String,
    val displayTitle: String,
    val status: TtsGenerationStatus,
    val errorMessage: String? = null,
    val outputFile: File? = null,
    val enqueuedAtEpochMs: Long = System.currentTimeMillis()
)

data class AudioExportResult(
    val exportedCount: Int,
    val failedCount: Int,
    val totalBytes: Long,
    val targetDirectory: File,
    val errorMessages: List<String> = emptyList()
)

/**
 * Persistent library and batch generation queue for module TTS audio files.
 *
 * Files are stored under `<ttsDownloadDir>/generated/<moduleInitials>/` with a
 * UTF-8 metadata index (`module_library.properties`) so generated audio is never
 * evicted by the 300 MB playback cache and retains clean titles, chapter order,
 * duration, and voice metadata even across restarts or module updates.
 */
class TtsAudioLibrary(
    private val ttsService: TtsService,
    scope: CoroutineScope? = null
) {
    private val ownsScope: Boolean = scope == null
    private val scope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = Any()

    val entries = mutableStateListOf<GeneratedAudioEntry>()
    val queueItems = mutableStateListOf<TtsGenerationQueueItem>()

    var isGeneratingQueue by mutableStateOf(false)
        private set

    var activeQueueProgress by mutableStateOf<String?>(null)
        private set

    private val requestsByQueueId = HashMap<String, TtsGenerationRequest>()
    private var workerJob: Job? = null
    private var activeItemJob: Job? = null
    private var activeGeneratingQueueId: String? = null

    init {
        reloadFromStorage()
    }

    companion object {
        const val GENERATED_DIR_NAME = "generated"
        const val MODULE_INDEX_FILE = "module_library.properties"
        private val SAFE_PATH_REGEX = Regex("[^A-Za-z0-9._-]")
        private val SAFE_EXPORT_PART_REGEX = Regex("[^A-Za-z0-9._\\- ]")

        fun sanitizePathSegment(raw: String, fallback: String = "module"): String {
            val cleaned = raw.trim().replace(SAFE_PATH_REGEX, "_").trim('_')
            return cleaned.ifBlank { fallback }
        }

        fun sanitizeFilenamePart(raw: String, fallback: String = "audio"): String {
            val cleaned = raw.trim()
                .replace(SAFE_EXPORT_PART_REGEX, "_")
                .replace(Regex("\\s+"), "_")
                .replace(Regex("_+"), "_")
                .trim('_')
            return cleaned.ifBlank { fallback }
        }

        fun isVerseBasedModule(book: Book): Boolean {
            return book.bookCategory == BookCategory.BIBLE ||
                (book.bookCategory == BookCategory.COMMENTARY && book is AbstractPassageBook) ||
                (book.bookCategory == BookCategory.DAILY_DEVOTIONS && book is AbstractPassageBook)
        }

        fun buildVerseEntryId(moduleInitials: String, bookOsis: String, chapter: Int): String =
            "$moduleInitials|ch|$bookOsis|$chapter"

        fun buildSectionEntryId(moduleInitials: String, sectionKeyIndex: Int, keyName: String): String =
            "$moduleInitials|sec|$sectionKeyIndex|${shortHash(keyName)}"

        fun buildVerseFileName(bookOrderIndex: Int, bookName: String, chapter: Int): String {
            val bookPart = sanitizeFilenamePart(bookName, "Book").take(40)
            return "%03d_%s_%03d.mp3".format(bookOrderIndex + 1, bookPart, chapter)
        }

        fun buildSectionFileName(sectionIndex: Int, sectionTitle: String): String {
            val titlePart = sanitizeFilenamePart(sectionTitle, "Section").take(60)
            return "%04d_%s.mp3".format(sectionIndex + 1, titlePart)
        }

        private fun shortHash(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(10)
        }
    }

    fun getGeneratedRootDir(): File = File(ttsService.resolveTtsDownloadDir(), GENERATED_DIR_NAME)

    fun getModuleDir(moduleInitials: String): File =
        File(getGeneratedRootDir(), sanitizePathSegment(moduleInitials))

    fun isEntryGenerated(entryId: String): Boolean = synchronized(stateLock) {
        entries.any { it.id == entryId && it.file.exists() }
    }

    fun isEntryQueuedOrGenerating(entryId: String): Boolean = synchronized(stateLock) {
        queueItems.any {
            it.entryId == entryId &&
                (it.status == TtsGenerationStatus.PENDING || it.status == TtsGenerationStatus.GENERATING)
        }
    }

    fun getEntriesForModule(moduleInitials: String): List<GeneratedAudioEntry> = synchronized(stateLock) {
        entries.filter { it.moduleInitials.equals(moduleInitials, ignoreCase = true) }
            .sortedWith(ENTRY_ORDER_COMPARATOR)
    }

    fun getModuleSummaries(installedBooks: List<Book>): List<GeneratedModuleSummary> {
        val booksByInitials = HashMap<String, Book>(installedBooks.size * 2)
        for (book in installedBooks) {
            booksByInitials.putIfAbsent(book.initials.lowercase(), book)
        }

        val grouped = synchronized(stateLock) {
            entries.groupBy { it.moduleInitials }
        }

        return grouped.map { (initials, rawList) ->
            val sortedEntries = rawList.sortedWith(ENTRY_ORDER_COMPARATOR)
            val matchedBook = booksByInitials[initials.lowercase()]
            val sample = sortedEntries.first()
            GeneratedModuleSummary(
                moduleInitials = matchedBook?.initials ?: sample.moduleInitials,
                moduleName = matchedBook?.name ?: sample.moduleName.ifBlank { initials },
                moduleCategory = matchedBook?.bookCategory?.name ?: sample.moduleCategory,
                entries = sortedEntries,
                totalSizeBytes = sortedEntries.sumOf { it.fileSizeBytes },
                totalDurationMs = sortedEntries.sumOf { it.durationMs.coerceAtLeast(0L) },
                isInstalled = matchedBook != null,
                installedBook = matchedBook
            )
        }.sortedBy { it.moduleName.lowercase() }
    }

    fun reloadFromStorage() {
        val rootDir = getGeneratedRootDir()
        if (!rootDir.exists() || !rootDir.isDirectory) {
            synchronized(stateLock) {
                entries.clear()
            }
            return
        }

        val loaded = mutableListOf<GeneratedAudioEntry>()
        val subDirs = rootDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        for (moduleDir in subDirs) {
            loaded.addAll(loadModuleEntriesFromDir(moduleDir))
        }
        loaded.sortWith(ENTRY_ORDER_COMPARATOR)

        synchronized(stateLock) {
            entries.clear()
            entries.addAll(loaded)
        }
    }

    private fun loadModuleEntriesFromDir(moduleDir: File): List<GeneratedAudioEntry> {
        val indexFile = File(moduleDir, MODULE_INDEX_FILE)
        val result = mutableListOf<GeneratedAudioEntry>()
        val referencedNames = HashSet<String>()

        if (indexFile.isFile) {
            val props = Properties()
            try {
                FileInputStream(indexFile).use { fis ->
                    InputStreamReader(fis, Charsets.UTF_8).use { reader ->
                        props.load(reader)
                    }
                }
            } catch (_: Exception) {
                // Fall back to MP3 scan below
            }

            val modInitials = props.getProperty("module.initials", moduleDir.name).ifBlank { moduleDir.name }
            val modName = props.getProperty("module.name", modInitials).ifBlank { modInitials }
            val modCategory = props.getProperty("module.category", "BOOK").ifBlank { "BOOK" }
            val count = props.getProperty("entry.count", "0").toIntOrNull() ?: 0

            for (i in 0 until count) {
                val fileName = props.getProperty("entry.$i.fileName", "").trim()
                if (fileName.isEmpty()) continue
                val audioFile = File(moduleDir, fileName)
                if (!audioFile.isFile || audioFile.length() <= 0L) continue

                referencedNames.add(audioFile.name)
                val id = props.getProperty("entry.$i.id", "$modInitials|file|${audioFile.name}")
                val kindStr = props.getProperty("entry.$i.kind", TtsContentKind.VERSE_CHAPTER.name)
                val kind = runCatching { TtsContentKind.valueOf(kindStr) }.getOrDefault(TtsContentKind.VERSE_CHAPTER)
                val bookOsis = props.getProperty("entry.$i.bookOsis", "").ifBlank { null }
                val bookName = props.getProperty("entry.$i.bookName", "")
                val bookOrder = props.getProperty("entry.$i.bookOrder", "0").toIntOrNull() ?: 0
                val chapter = props.getProperty("entry.$i.chapter", "0").toIntOrNull() ?: 0
                val title = props.getProperty("entry.$i.title", audioFile.nameWithoutExtension)
                    .ifBlank { audioFile.nameWithoutExtension }
                val durationMs = props.getProperty("entry.$i.durationMs", "-1").toLongOrNull()
                    ?.takeIf { it > 0L } ?: ttsService.computeDurationMs(audioFile)
                val engineId = props.getProperty("entry.$i.engineId", TtsEngineType.PIPER.id)
                val voiceId = props.getProperty("entry.$i.voiceId", "")
                val voiceName = props.getProperty("entry.$i.voiceName", voiceId.ifBlank { "TTS" })
                val createdAt = props.getProperty("entry.$i.createdAt", audioFile.lastModified().toString())
                    .toLongOrNull() ?: audioFile.lastModified()

                result.add(
                    GeneratedAudioEntry(
                        id = id,
                        moduleInitials = modInitials,
                        moduleName = modName,
                        moduleCategory = modCategory,
                        itemKind = kind,
                        bookOsis = bookOsis,
                        bookName = bookName,
                        bookOrderIndex = bookOrder,
                        chapterNumber = chapter,
                        displayTitle = title,
                        relativeFileName = audioFile.name,
                        file = audioFile,
                        fileSizeBytes = audioFile.length(),
                        durationMs = durationMs,
                        engineId = engineId,
                        voiceId = voiceId,
                        voiceName = voiceName,
                        createdAtEpochMs = createdAt
                    )
                )
            }
        }

        // Recover any stray MP3 files present in the module directory not listed in index
        val mp3Files = moduleDir.listFiles { file ->
            file.isFile &&
                file.extension.equals("mp3", ignoreCase = true) &&
                !file.name.contains(".tmp.")
        }?.sortedBy { it.name.lowercase() } ?: emptyList()

        val modInitials = result.firstOrNull()?.moduleInitials ?: moduleDir.name
        val modName = result.firstOrNull()?.moduleName ?: modInitials
        val modCategory = result.firstOrNull()?.moduleCategory ?: "BOOK"

        for ((idx, mp3) in mp3Files.withIndex()) {
            if (mp3.name in referencedNames || mp3.length() <= 0L) continue
            result.add(
                GeneratedAudioEntry(
                    id = "$modInitials|file|${mp3.name}",
                    moduleInitials = modInitials,
                    moduleName = modName,
                    moduleCategory = modCategory,
                    itemKind = TtsContentKind.SECTION,
                    bookOsis = null,
                    bookName = "",
                    bookOrderIndex = 10_000 + idx,
                    chapterNumber = idx + 1,
                    displayTitle = mp3.nameWithoutExtension.replace('_', ' '),
                    relativeFileName = mp3.name,
                    file = mp3,
                    fileSizeBytes = mp3.length(),
                    durationMs = ttsService.computeDurationMs(mp3),
                    engineId = TtsEngineType.PIPER.id,
                    voiceId = "",
                    voiceName = "Generated MP3",
                    createdAtEpochMs = mp3.lastModified()
                )
            )
        }

        return result
    }

    private fun persistModuleIndex(moduleInitials: String) {
        val moduleEntries = synchronized(stateLock) {
            entries.filter { it.moduleInitials.equals(moduleInitials, ignoreCase = true) }
                .sortedWith(ENTRY_ORDER_COMPARATOR)
        }
        val moduleDir = getModuleDir(moduleInitials)
        val indexFile = File(moduleDir, MODULE_INDEX_FILE)

        if (moduleEntries.isEmpty()) {
            if (indexFile.exists()) indexFile.delete()
            if (moduleDir.exists() && (moduleDir.listFiles()?.isEmpty() == true)) {
                moduleDir.delete()
            }
            return
        }

        moduleDir.mkdirs()
        val first = moduleEntries.first()
        val props = Properties()
        props.setProperty("module.initials", first.moduleInitials)
        props.setProperty("module.name", first.moduleName)
        props.setProperty("module.category", first.moduleCategory)
        props.setProperty("entry.count", moduleEntries.size.toString())

        moduleEntries.forEachIndexed { idx, entry ->
            props.setProperty("entry.$idx.id", entry.id)
            props.setProperty("entry.$idx.kind", entry.itemKind.name)
            props.setProperty("entry.$idx.bookOsis", entry.bookOsis ?: "")
            props.setProperty("entry.$idx.bookName", entry.bookName)
            props.setProperty("entry.$idx.bookOrder", entry.bookOrderIndex.toString())
            props.setProperty("entry.$idx.chapter", entry.chapterNumber.toString())
            props.setProperty("entry.$idx.title", entry.displayTitle)
            props.setProperty("entry.$idx.fileName", entry.relativeFileName)
            props.setProperty("entry.$idx.durationMs", entry.durationMs.toString())
            props.setProperty("entry.$idx.engineId", entry.engineId)
            props.setProperty("entry.$idx.voiceId", entry.voiceId)
            props.setProperty("entry.$idx.voiceName", entry.voiceName)
            props.setProperty("entry.$idx.createdAt", entry.createdAtEpochMs.toString())
        }

        try {
            FileOutputStream(indexFile).use { fos ->
                OutputStreamWriter(fos, Charsets.UTF_8).use { writer ->
                    props.store(writer, "Bible Reading Plan Generated TTS Audio Index")
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Builds batch TTS requests for selected chapters across books in a verse-based Sword module.
     */
    fun buildRequestsForVerseModule(
        swordManager: SwordManager,
        book: Book,
        moduleBooks: List<ModuleBook>,
        selectedChaptersByBookOsis: Map<String, Set<Int>>
    ): List<TtsGenerationRequest> {
        val requests = mutableListOf<TtsGenerationRequest>()
        val categoryName = book.bookCategory?.name ?: "BIBLE"

        moduleBooks.forEachIndexed { bookOrderIdx, moduleBook ->
            val selectedChapters = selectedChaptersByBookOsis[moduleBook.bibleBook.osis] ?: return@forEachIndexed
            if (selectedChapters.isEmpty()) return@forEachIndexed

            for (chapter in moduleBook.chapters) {
                if (chapter !in selectedChapters) continue
                val entryId = buildVerseEntryId(book.initials, moduleBook.bibleBook.osis, chapter)
                val title = "${moduleBook.displayName} $chapter"
                val fileName = buildVerseFileName(bookOrderIdx, moduleBook.displayName, chapter)

                requests.add(
                    TtsGenerationRequest(
                        entryId = entryId,
                        moduleInitials = book.initials,
                        moduleName = book.name,
                        moduleCategory = categoryName,
                        itemKind = TtsContentKind.VERSE_CHAPTER,
                        bookOsis = moduleBook.bibleBook.osis,
                        bookName = moduleBook.displayName,
                        bookOrderIndex = bookOrderIdx,
                        chapterNumber = chapter,
                        displayTitle = title,
                        targetFileName = fileName,
                        speechTextProvider = {
                            val passage = swordManager.readChapter(moduleBook, chapter, book)
                            if (passage.error != null && passage.fullText.isBlank()) {
                                throw IllegalStateException(passage.error)
                            }
                            TtsTextCleaner.formatPassageForSpeech(moduleBook.displayName, chapter, passage.fullText)
                        }
                    )
                )
            }
        }
        return requests
    }

    /**
     * Builds batch TTS requests for selected sections/keys in a general book, dictionary, or non-passage module.
     */
    fun buildRequestsForSectionModule(
        swordManager: SwordManager,
        book: Book,
        keys: List<Key>,
        selectedIndices: Set<Int>
    ): List<TtsGenerationRequest> {
        val requests = mutableListOf<TtsGenerationRequest>()
        val categoryName = book.bookCategory?.name ?: "GENERAL_BOOK"

        for (idx in selectedIndices.sorted()) {
            val key = keys.getOrNull(idx) ?: continue
            val sectionTitle = key.name.ifBlank { "Section ${idx + 1}" }
            val entryId = buildSectionEntryId(book.initials, idx, key.name)
            val fileName = buildSectionFileName(idx, sectionTitle)

            requests.add(
                TtsGenerationRequest(
                    entryId = entryId,
                    moduleInitials = book.initials,
                    moduleName = book.name,
                    moduleCategory = categoryName,
                    itemKind = TtsContentKind.SECTION,
                    bookOsis = null,
                    bookName = "",
                    bookOrderIndex = idx,
                    chapterNumber = idx + 1,
                    displayTitle = sectionTitle,
                    targetFileName = fileName,
                    speechTextProvider = {
                        val content = swordManager.readKeyContent(book, key, stripDuplicateTitle = true)
                        TtsTextCleaner.formatSectionForSpeech(sectionTitle, book.name, content)
                    }
                )
            )
        }
        return requests
    }

    /**
     * Enqueues TTS generation requests on the background queue worker.
     * Skips items that are already [TtsGenerationStatus.PENDING] or [TtsGenerationStatus.GENERATING].
     * Returns the count of newly queued items.
     */
    fun enqueueGeneration(requests: List<TtsGenerationRequest>): Int {
        if (requests.isEmpty()) return 0
        var addedCount = 0

        synchronized(stateLock) {
            val alreadyQueuedEntryIds = queueItems
                .filter { it.status == TtsGenerationStatus.PENDING || it.status == TtsGenerationStatus.GENERATING }
                .mapTo(HashSet()) { it.entryId }

            for (req in requests) {
                if (req.entryId in alreadyQueuedEntryIds) continue
                alreadyQueuedEntryIds.add(req.entryId)
                val queueId = UUID.randomUUID().toString()
                requestsByQueueId[queueId] = req
                queueItems.add(
                    TtsGenerationQueueItem(
                        queueId = queueId,
                        entryId = req.entryId,
                        moduleInitials = req.moduleInitials,
                        moduleName = req.moduleName,
                        displayTitle = req.displayTitle,
                        status = TtsGenerationStatus.PENDING
                    )
                )
                addedCount++
            }

            if (addedCount > 0) {
                ensureQueueWorkerRunningLocked()
            }
        }
        return addedCount
    }

    /**
     * Resolves canonical `(bookOsis, bookOrderIndex)` for a passage book name within [book].
     */
    private fun resolveVerseBookInfo(book: Book, bookName: String): Pair<String, Int> {
        val passageBook = book as? AbstractPassageBook
        if (passageBook != null) {
            val v11n = passageBook.versification
            if (v11n != null) {
                var orderIdx = 0
                val iter = v11n.bookIterator
                while (iter.hasNext()) {
                    val bb = iter.next()
                    if (bb.name == "INTRO_BIBLE" || bb.name == "INTRO_OT" || bb.name == "INTRO_NT") continue
                    if (v11n.getLastChapter(bb) < 1) continue
                    val longName = runCatching { v11n.getBookName(bb)?.longName }.getOrNull()
                    val shortName = runCatching { v11n.getBookName(bb)?.shortName }.getOrNull()
                    if (longName.equals(bookName, ignoreCase = true) ||
                        shortName.equals(bookName, ignoreCase = true) ||
                        bb.osis.equals(bookName, ignoreCase = true)
                    ) {
                        return bb.osis to orderIdx
                    }
                    orderIdx++
                }
            }
        }
        return sanitizePathSegment(bookName, "Book") to 0
    }

    private fun insertOrReplaceEntryLocked(entry: GeneratedAudioEntry) {
        val existingIdx = entries.indexOfFirst { it.id == entry.id }
        if (existingIdx >= 0) {
            entries[existingIdx] = entry
            return
        }
        val insertIdx = entries.indexOfFirst { ENTRY_ORDER_COMPARATOR.compare(entry, it) < 0 }
        if (insertIdx >= 0) {
            entries.add(insertIdx, entry)
        } else {
            entries.add(entry)
        }
    }

    /**
     * Registers a synthesized Bible/commentary chapter MP3 (e.g. from Further Study) into the
     * persistent generated library so it is visible, playable, deletable, and exportable in TTS Management.
     */
    fun recordPassageAudio(
        book: Book,
        passage: ChapterPassage,
        synthesizedFile: File,
        voice: TtsVoice,
        onlyIfMissing: Boolean = false
    ): GeneratedAudioEntry? {
        if (!synthesizedFile.isFile || synthesizedFile.length() <= 0L || passage.chapterNumber <= 0) return null
        return try {
            val (bookOsis, bookOrderIndex) = resolveVerseBookInfo(book, passage.bookName)
            val entryId = buildVerseEntryId(book.initials, bookOsis, passage.chapterNumber)
            if (onlyIfMissing) {
                val existing = synchronized(stateLock) {
                    entries.firstOrNull { it.id == entryId && it.file.isFile && it.file.length() > 0L }
                }
                if (existing != null) return existing
            }
            val displayTitle = "${passage.bookName} ${passage.chapterNumber}"
            val fileName = buildVerseFileName(bookOrderIndex, passage.bookName, passage.chapterNumber)
            val moduleDir = getModuleDir(book.initials).apply { mkdirs() }
            val targetFile = File(moduleDir, fileName)
            if (synthesizedFile.absolutePath != targetFile.absolutePath) {
                synthesizedFile.copyTo(targetFile, overwrite = true)
            }

            val entry = GeneratedAudioEntry(
                id = entryId,
                moduleInitials = book.initials,
                moduleName = book.name,
                moduleCategory = book.bookCategory?.name ?: "BIBLE",
                itemKind = TtsContentKind.VERSE_CHAPTER,
                bookOsis = bookOsis,
                bookName = passage.bookName,
                bookOrderIndex = bookOrderIndex,
                chapterNumber = passage.chapterNumber,
                displayTitle = displayTitle,
                relativeFileName = targetFile.name,
                file = targetFile,
                fileSizeBytes = targetFile.length(),
                durationMs = ttsService.computeDurationMs(targetFile),
                engineId = voice.engineType.id,
                voiceId = voice.id,
                voiceName = voice.name,
                createdAtEpochMs = System.currentTimeMillis()
            )
            synchronized(stateLock) {
                insertOrReplaceEntryLocked(entry)
            }
            persistModuleIndex(book.initials)
            entry
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Registers a synthesized general book / dictionary section MP3 (e.g. from Further Study)
     * into the persistent generated library.
     */
    fun recordSectionAudio(
        book: Book,
        sectionTitle: String,
        sectionIndex: Int,
        synthesizedFile: File,
        voice: TtsVoice,
        onlyIfMissing: Boolean = false
    ): GeneratedAudioEntry? {
        if (!synthesizedFile.isFile || synthesizedFile.length() <= 0L) return null
        return try {
            val resolvedIdx = if (sectionIndex >= 0) sectionIndex else (kotlin.math.abs(sectionTitle.hashCode()) % 9000) + 1000
            val cleanTitle = sectionTitle.ifBlank { "Section ${resolvedIdx + 1}" }
            val entryId = buildSectionEntryId(book.initials, resolvedIdx, cleanTitle)
            if (onlyIfMissing) {
                val existing = synchronized(stateLock) {
                    entries.firstOrNull { it.id == entryId && it.file.isFile && it.file.length() > 0L }
                }
                if (existing != null) return existing
            }
            val fileName = buildSectionFileName(resolvedIdx, cleanTitle)
            val moduleDir = getModuleDir(book.initials).apply { mkdirs() }
            val targetFile = File(moduleDir, fileName)
            if (synthesizedFile.absolutePath != targetFile.absolutePath) {
                synthesizedFile.copyTo(targetFile, overwrite = true)
            }

            val entry = GeneratedAudioEntry(
                id = entryId,
                moduleInitials = book.initials,
                moduleName = book.name,
                moduleCategory = book.bookCategory?.name ?: "GENERAL_BOOK",
                itemKind = TtsContentKind.SECTION,
                bookOsis = null,
                bookName = "",
                bookOrderIndex = resolvedIdx,
                chapterNumber = resolvedIdx + 1,
                displayTitle = cleanTitle,
                relativeFileName = targetFile.name,
                file = targetFile,
                fileSizeBytes = targetFile.length(),
                durationMs = ttsService.computeDurationMs(targetFile),
                engineId = voice.engineType.id,
                voiceId = voice.id,
                voiceName = voice.name,
                createdAtEpochMs = System.currentTimeMillis()
            )
            synchronized(stateLock) {
                insertOrReplaceEntryLocked(entry)
            }
            persistModuleIndex(book.initials)
            entry
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureQueueWorkerRunningLocked() {
        if (workerJob?.isActive == true) return
        isGeneratingQueue = true
        workerJob = scope.launch {
            runQueueWorkerLoop()
        }
    }

    private suspend fun runQueueWorkerLoop() {
        try {
            while (scope.isActive) {
                val nextItem: TtsGenerationQueueItem?
                val req: TtsGenerationRequest?

                synchronized(stateLock) {
                    val pendingIdx = queueItems.indexOfFirst { it.status == TtsGenerationStatus.PENDING }
                    if (pendingIdx < 0) {
                        isGeneratingQueue = false
                        activeQueueProgress = null
                        activeGeneratingQueueId = null
                        workerJob = null
                        return
                    }
                    val item = queueItems[pendingIdx]
                    val updated = item.copy(status = TtsGenerationStatus.GENERATING, errorMessage = null)
                    queueItems[pendingIdx] = updated
                    activeGeneratingQueueId = updated.queueId
                    isGeneratingQueue = true

                    val activeOrDone = queueItems.count {
                        it.status == TtsGenerationStatus.PENDING ||
                            it.status == TtsGenerationStatus.GENERATING ||
                            it.status == TtsGenerationStatus.COMPLETED
                    }.coerceAtLeast(1)
                    val completedCount = queueItems.count { it.status == TtsGenerationStatus.COMPLETED }
                    activeQueueProgress = "Generating ${updated.moduleInitials}: ${updated.displayTitle} (${completedCount + 1}/$activeOrDone)"

                    nextItem = updated
                    req = requestsByQueueId[updated.queueId]
                }

                val item = nextItem ?: break
                if (req == null) {
                    updateQueueItemStatus(item.queueId, TtsGenerationStatus.FAILED, "Missing generation request")
                    continue
                }

                val itemJob = Job(workerJob)
                synchronized(stateLock) {
                    activeItemJob = itemJob
                }

                try {
                    withContext(Dispatchers.IO + itemJob) {
                        val speechText = req.speechTextProvider()
                        if (speechText.isBlank()) {
                            throw IllegalStateException("No speakable text available for ${req.displayTitle}.")
                        }

                        val voice = ttsService.getActiveVoice()
                        val moduleDir = getModuleDir(req.moduleInitials).apply { mkdirs() }
                        val targetMp3 = File(moduleDir, req.targetFileName)

                        val synthRes = ttsService.synthesizeToDirectMp3File(
                            textToSpeak = speechText,
                            targetMp3File = targetMp3,
                            voiceOverride = voice
                        )
                        if (synthRes.isFailure) {
                            throw synthRes.exceptionOrNull() ?: RuntimeException("TTS synthesis failed")
                        }

                        val generatedFile = synthRes.getOrThrow()
                        val durationMs = ttsService.computeDurationMs(generatedFile)
                        val newEntry = GeneratedAudioEntry(
                            id = req.entryId,
                            moduleInitials = req.moduleInitials,
                            moduleName = req.moduleName,
                            moduleCategory = req.moduleCategory,
                            itemKind = req.itemKind,
                            bookOsis = req.bookOsis,
                            bookName = req.bookName,
                            bookOrderIndex = req.bookOrderIndex,
                            chapterNumber = req.chapterNumber,
                            displayTitle = req.displayTitle,
                            relativeFileName = generatedFile.name,
                            file = generatedFile,
                            fileSizeBytes = generatedFile.length(),
                            durationMs = durationMs,
                            engineId = voice.engineType.id,
                            voiceId = voice.id,
                            voiceName = voice.name,
                            createdAtEpochMs = System.currentTimeMillis()
                        )

                        synchronized(stateLock) {
                            entries.removeAll { it.id == newEntry.id }
                            entries.add(newEntry)
                            entries.sortWith(ENTRY_ORDER_COMPARATOR)
                        }
                        persistModuleIndex(req.moduleInitials)

                        synchronized(stateLock) {
                            val idx = queueItems.indexOfFirst { it.queueId == item.queueId }
                            if (idx >= 0) {
                                queueItems[idx] = queueItems[idx].copy(
                                    status = TtsGenerationStatus.COMPLETED,
                                    errorMessage = null,
                                    outputFile = generatedFile
                                )
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    if (workerJob?.isCancelled == true) {
                        updateQueueItemStatus(item.queueId, TtsGenerationStatus.CANCELLED, "Cancelled")
                        throw ce
                    }
                    // Single item cancelled — mark it cancelled and move on to the next pending item
                    updateQueueItemStatus(item.queueId, TtsGenerationStatus.CANCELLED, "Cancelled")
                } catch (e: Exception) {
                    updateQueueItemStatus(
                        item.queueId,
                        TtsGenerationStatus.FAILED,
                        e.message ?: "Synthesis failed"
                    )
                } finally {
                    synchronized(stateLock) {
                        if (activeItemJob === itemJob) {
                            activeItemJob = null
                        }
                        if (activeGeneratingQueueId == item.queueId) {
                            activeGeneratingQueueId = null
                        }
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                isGeneratingQueue = false
                activeQueueProgress = null
                activeItemJob = null
                activeGeneratingQueueId = null
                workerJob = null
            }
        }
    }

    private fun updateQueueItemStatus(queueId: String, status: TtsGenerationStatus, error: String?) {
        synchronized(stateLock) {
            val idx = queueItems.indexOfFirst { it.queueId == queueId }
            if (idx >= 0) {
                queueItems[idx] = queueItems[idx].copy(status = status, errorMessage = error)
            }
        }
    }

    fun cancelQueueItem(queueId: String) {
        val jobToCancel: Job?
        synchronized(stateLock) {
            val idx = queueItems.indexOfFirst { it.queueId == queueId }
            if (idx < 0) return
            val item = queueItems[idx]
            when (item.status) {
                TtsGenerationStatus.PENDING -> {
                    queueItems[idx] = item.copy(status = TtsGenerationStatus.CANCELLED, errorMessage = "Cancelled")
                    return
                }
                TtsGenerationStatus.GENERATING -> {
                    jobToCancel = activeItemJob
                }
                else -> return
            }
        }
        jobToCancel?.cancel()
    }

    fun cancelAllPendingAndActive() {
        val jobsToCancel = mutableListOf<Job>()
        synchronized(stateLock) {
            for (i in queueItems.indices) {
                val item = queueItems[i]
                if (item.status == TtsGenerationStatus.PENDING || item.status == TtsGenerationStatus.GENERATING) {
                    queueItems[i] = item.copy(status = TtsGenerationStatus.CANCELLED, errorMessage = "Cancelled")
                }
            }
            activeItemJob?.let { jobsToCancel.add(it) }
            workerJob?.let { jobsToCancel.add(it) }
            isGeneratingQueue = false
            activeQueueProgress = null
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun retryFailedQueueItems(): Int {
        var retried = 0
        synchronized(stateLock) {
            val activeIds = queueItems
                .filter { it.status == TtsGenerationStatus.PENDING || it.status == TtsGenerationStatus.GENERATING }
                .mapTo(HashSet()) { it.entryId }

            for (i in queueItems.indices) {
                val item = queueItems[i]
                if ((item.status == TtsGenerationStatus.FAILED || item.status == TtsGenerationStatus.CANCELLED) &&
                    requestsByQueueId.containsKey(item.queueId) &&
                    item.entryId !in activeIds
                ) {
                    queueItems[i] = item.copy(status = TtsGenerationStatus.PENDING, errorMessage = null)
                    activeIds.add(item.entryId)
                    retried++
                }
            }
            if (retried > 0) {
                ensureQueueWorkerRunningLocked()
            }
        }
        return retried
    }

    fun clearFinishedQueueItems() {
        synchronized(stateLock) {
            val removed = queueItems.filter {
                it.status == TtsGenerationStatus.COMPLETED ||
                    it.status == TtsGenerationStatus.FAILED ||
                    it.status == TtsGenerationStatus.CANCELLED
            }
            queueItems.removeAll(removed.toSet())
            removed.forEach { requestsByQueueId.remove(it.queueId) }
        }
    }

    // ── Playback integration ───────────────────────────────────────────────────

    fun toAudioTrack(entry: GeneratedAudioEntry): AudioTrack {
        val title = when (entry.itemKind) {
            TtsContentKind.VERSE_CHAPTER -> "${entry.displayTitle} (${entry.moduleInitials})"
            TtsContentKind.SECTION -> "${entry.displayTitle} • ${entry.moduleInitials}"
        }
        val subtitle = buildString {
            append(entry.moduleName.ifBlank { entry.moduleInitials })
            if (entry.voiceName.isNotBlank()) {
                append(" • ")
                append(entry.voiceName)
            }
        }
        return AudioTrack(
            file = entry.file,
            title = title,
            subtitle = subtitle,
            chapter = entry.chapterNumber,
            durationMs = entry.durationMs
        )
    }

    fun playEntry(entry: GeneratedAudioEntry, player: AudioBiblePlayer) {
        if (!entry.file.exists()) return
        val track = toAudioTrack(entry)
        if (player.isTrackActive(track.title)) {
            player.togglePlayPause()
        } else {
            player.playTrack(track)
        }
    }

    fun playEntries(entriesToPlay: List<GeneratedAudioEntry>, startIndex: Int = 0, player: AudioBiblePlayer) {
        val valid = entriesToPlay.filter { it.file.exists() }
        if (valid.isEmpty()) return
        val tracks = valid.map { toAudioTrack(it) }
        player.playTracks(tracks, startIndex.coerceIn(tracks.indices))
    }

    fun enqueueEntry(entry: GeneratedAudioEntry, player: AudioBiblePlayer) {
        if (!entry.file.exists()) return
        player.enqueueTrack(toAudioTrack(entry))
    }

    fun enqueueEntries(entriesToQueue: List<GeneratedAudioEntry>, player: AudioBiblePlayer) {
        val tracks = entriesToQueue.filter { it.file.exists() }.map { toAudioTrack(it) }
        if (tracks.isEmpty()) return
        player.enqueueTracks(tracks)
    }

    // ── Deletion ───────────────────────────────────────────────────────────────

    fun deleteEntries(entryIds: Collection<String>, player: AudioBiblePlayer? = null): Int {
        val idSet = entryIds.toSet()
        if (idSet.isEmpty()) return 0

        val toDelete: List<GeneratedAudioEntry>
        synchronized(stateLock) {
            toDelete = entries.filter { it.id in idSet }
            if (toDelete.isEmpty()) return 0
        }

        // Stop/remove matching tracks from player before deleting files on disk
        player?.removeTracksByFiles(toDelete.map { it.file })

        val deletedEntries = mutableListOf<GeneratedAudioEntry>()
        for (entry in toDelete) {
            val fileRemoved = !entry.file.exists() || entry.file.delete()
            if (fileRemoved) {
                deletedEntries.add(entry)
            }
        }
        if (deletedEntries.isEmpty()) return 0

        val deletedIds = deletedEntries.mapTo(HashSet()) { it.id }
        val affectedModules = deletedEntries.map { it.moduleInitials }.distinct()

        synchronized(stateLock) {
            entries.removeAll { it.id in deletedIds }
        }
        affectedModules.forEach { persistModuleIndex(it) }
        return deletedEntries.size
    }

    fun deleteModule(moduleInitials: String, player: AudioBiblePlayer? = null): Int {
        val matchingIds = synchronized(stateLock) {
            entries.filter { it.moduleInitials.equals(moduleInitials, ignoreCase = true) }.map { it.id }
        }
        return deleteEntries(matchingIds, player)
    }

    // ── Export (USB / External Drive / Folder) ─────────────────────────────────

    suspend fun exportEntries(
        entriesToExport: List<GeneratedAudioEntry>,
        targetDirectory: File,
        organizeByModuleFolder: Boolean = true,
        overwrite: Boolean = true
    ): AudioExportResult = withContext(Dispatchers.IO) {
        if (entriesToExport.isEmpty()) {
            return@withContext AudioExportResult(0, 0, 0L, targetDirectory, listOf("No audio files selected for export."))
        }

        if (!targetDirectory.exists()) {
            if (!targetDirectory.mkdirs()) {
                return@withContext AudioExportResult(
                    exportedCount = 0,
                    failedCount = entriesToExport.size,
                    totalBytes = 0L,
                    targetDirectory = targetDirectory,
                    errorMessages = listOf("Could not create destination directory: ${targetDirectory.absolutePath}")
                )
            }
        }
        if (!targetDirectory.isDirectory || !targetDirectory.canWrite()) {
            return@withContext AudioExportResult(
                exportedCount = 0,
                failedCount = entriesToExport.size,
                totalBytes = 0L,
                targetDirectory = targetDirectory,
                errorMessages = listOf("Destination is not a writable directory: ${targetDirectory.absolutePath}")
            )
        }

        var exportedCount = 0
        var failedCount = 0
        var totalBytes = 0L
        val errors = mutableListOf<String>()

        for (entry in entriesToExport) {
            if (!entry.file.exists() || !entry.file.isFile) {
                failedCount++
                errors.add("Missing source file for ${entry.displayTitle}")
                continue
            }

            try {
                val modFolderName = sanitizePathSegment(entry.moduleInitials)
                val destParent = if (organizeByModuleFolder) {
                    File(targetDirectory, modFolderName).apply { mkdirs() }
                } else {
                    targetDirectory
                }
                val baseFileName = if (organizeByModuleFolder) {
                    entry.relativeFileName
                } else {
                    "${modFolderName}_${entry.relativeFileName}"
                }

                val destFile = resolveExportDestinationFile(destParent, baseFileName, overwrite)
                entry.file.copyTo(destFile, overwrite = true)
                exportedCount++
                totalBytes += destFile.length()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                failedCount++
                errors.add("${entry.displayTitle}: ${e.message ?: "Copy failed"}")
            }
        }

        AudioExportResult(
            exportedCount = exportedCount,
            failedCount = failedCount,
            totalBytes = totalBytes,
            targetDirectory = targetDirectory,
            errorMessages = errors
        )
    }

    private fun resolveExportDestinationFile(parentDir: File, fileName: String, overwrite: Boolean): File {
        val candidate = File(parentDir, fileName)
        if (overwrite || !candidate.exists()) {
            return candidate
        }
        val base = candidate.nameWithoutExtension
        val ext = candidate.extension.let { if (it.isNotEmpty()) ".$it" else "" }
        var counter = 1
        while (true) {
            val disambiguated = File(parentDir, "${base}_$counter$ext")
            if (!disambiguated.exists()) return disambiguated
            counter++
        }
    }

    fun release() {
        cancelAllPendingAndActive()
        if (ownsScope) {
            scope.cancel()
        }
    }
}

private val ENTRY_ORDER_COMPARATOR = compareBy<GeneratedAudioEntry>(
    { it.moduleInitials.lowercase() },
    { it.bookOrderIndex },
    { it.chapterNumber },
    { it.relativeFileName.lowercase() }
)

fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format("%.2f GB", gb)
}

fun formatDurationSummary(durationMs: Long): String {
    if (durationMs <= 0L) return "0:00"
    val totalSeconds = durationMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format("%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format("%d:%02d", minutes, seconds)
    }
}
