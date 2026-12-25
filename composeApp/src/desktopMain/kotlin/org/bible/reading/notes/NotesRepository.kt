package org.bible.reading.notes

import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime

/**
 * Observable, disk-backed repository for [StudyNote]s.
 *
 * Notes are stored as individual JSON-like text files under:
 *   <appDir>/notes/<moduleKey>/<noteId>.note
 *
 * The format is a simple property file to avoid adding a JSON library dependency:
 *   id=<uuid>
 *   moduleKey=<initials>
 *   title=<title (first line only, pipe-encoded)>
 *   isDefault=<true|false>
 *   createdAt=<iso>
 *   updatedAt=<iso>
 *   ---BODY---
 *   <rest of file is the body>
 */
class NotesRepository(
    private val appDir: File,
    deferInitialLoad: Boolean = false
) {

    companion object {
        private val SAFE_EXPORT_NAME_REGEX = Regex("[^A-Za-z0-9_\\- ]")
        private val SANITIZE_MODULE_KEY_REGEX = Regex("[^A-Za-z0-9_\\-]")
    }

    private val notesDir = File(appDir, "notes")
    private val loadLock = Any()
    @Volatile private var loaded = false
    private val persistLock = Any()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val writeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val ioScope = CoroutineScope(SupervisorJob() + writeDispatcher)

    /** All notes in memory, observable via Compose state. */
    val notes = mutableStateListOf<StudyNote>()

    init {
        if (!deferInitialLoad) {
            loadAll()
        }
    }

    /**
     * Loads notes from disk on [Dispatchers.IO] if not yet loaded, then populates [notes] on [Dispatchers.Main].
     */
    suspend fun ensureLoadedAsync() {
        if (loaded) return
        val loadedNotes = withContext(Dispatchers.IO) {
            synchronized(loadLock) {
                if (loaded) return@withContext null
                readAllNotesFromDisk()
            }
        } ?: return
        withContext(Dispatchers.Main) {
            synchronized(loadLock) {
                if (loaded) return@withContext
                // Preserve any notes created in-memory before the initial disk load finished
                val existingIds = notes.mapTo(HashSet()) { it.id }
                val merged = (loadedNotes.filter { it.id !in existingIds } + notes)
                    .sortedBy { it.createdAt }
                notes.clear()
                notes.addAll(merged)
                loaded = true
            }
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /** Returns all notes associated with [moduleKey]. */
    fun notesFor(moduleKey: String): List<StudyNote> =
        notes.filter { it.moduleKey == moduleKey }

    /** Returns the default note for [moduleKey], or the first note if none is marked default. */
    fun defaultNoteFor(moduleKey: String): StudyNote? {
        val moduleNotes = notesFor(moduleKey)
        return moduleNotes.firstOrNull { it.isDefault } ?: moduleNotes.firstOrNull()
    }

    /** Creates a new note for [moduleKey] with [defaultTitle] and saves it. */
    fun createNote(moduleKey: String, defaultTitle: String): StudyNote {
        val note = createNoteInMemory(moduleKey, defaultTitle)
        persist(note)
        return note
    }

    fun createNoteInMemory(moduleKey: String, defaultTitle: String): StudyNote {
        val existing = notesFor(moduleKey)
        val note = StudyNote(
            moduleKey = moduleKey,
            title = defaultTitle,
            body = "",
            isDefault = existing.isEmpty()   // first note for a module is auto-default
        )
        notes.add(note)
        return note
    }

    suspend fun createNoteAndPersistAsync(moduleKey: String, defaultTitle: String): StudyNote {
        val note = createNoteInMemory(moduleKey, defaultTitle)
        persistNoteAsync(note)
        return note
    }

    /** Updates a note by id in memory without performing disk I/O. */
    fun updateNoteInMemory(id: String, title: String, body: String): StudyNote? {
        val idx = notes.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = notes[idx].withTitle(title).withBody(body)
        notes[idx] = updated
        return updated
    }

    /** Updates a note by id and saves it synchronously. Returns the updated note. */
    fun updateNote(id: String, title: String, body: String): StudyNote? {
        val updated = updateNoteInMemory(id, title, body) ?: return null
        persist(updated)
        return updated
    }

    /** Updates a note by id in memory and persists it on [Dispatchers.IO]. */
    suspend fun updateNoteAsync(id: String, title: String, body: String): StudyNote? {
        val updated = updateNoteInMemory(id, title, body) ?: return null
        persistNoteAsync(updated)
        return updated
    }

    suspend fun persistNoteAsync(note: StudyNote) = withContext(Dispatchers.IO) {
        persist(note)
    }

    fun persistNoteInBackground(note: StudyNote) {
        ioScope.launch {
            persist(note)
        }
    }

    /**
     * Marks [noteId] as default for its module and unmarks all siblings.
     */
    fun setDefault(noteId: String) {
        val affected = setDefaultInMemory(noteId)
        affected.forEach { persist(it) }
    }

    fun setDefaultAsync(noteId: String) {
        val affected = setDefaultInMemory(noteId)
        if (affected.isNotEmpty()) {
            ioScope.launch {
                affected.forEach { persist(it) }
            }
        }
    }

    private fun setDefaultInMemory(noteId: String): List<StudyNote> {
        val target = notes.firstOrNull { it.id == noteId } ?: return emptyList()
        val changed = mutableListOf<StudyNote>()
        for (i in notes.indices) {
            val n = notes[i]
            if (n.moduleKey != target.moduleKey) continue
            val desiredDefault = n.id == noteId
            if (n.isDefault != desiredDefault) {
                val updated = n.withDefault(desiredDefault)
                notes[i] = updated
                changed.add(updated)
            }
        }
        return changed
    }

    fun close() {
        ioScope.cancel()
    }

    /** Deletes a note by id. */
    fun deleteNote(id: String) {
        deleteNotes(listOf(id))
    }

    fun deleteNoteAsync(id: String) {
        val (deletedNotes, defaultAffected) = deleteNotesInMemory(listOf(id))
        if (deletedNotes.isEmpty()) return
        ioScope.launch {
            persistNoteDeletions(deletedNotes, defaultAffected)
        }
    }

    /** Deletes one or more notes by id synchronously, preserving module default invariants. */
    fun deleteNotes(ids: Collection<String>): Int {
        val (deletedNotes, defaultAffected) = deleteNotesInMemory(ids)
        if (deletedNotes.isEmpty()) return 0
        persistNoteDeletions(deletedNotes, defaultAffected)
        return deletedNotes.size
    }

    /** Deletes one or more notes by id in memory immediately and removes files on [Dispatchers.IO]. */
    suspend fun deleteNotesAsync(ids: Collection<String>): Int {
        val (deletedNotes, defaultAffected) = deleteNotesInMemory(ids)
        if (deletedNotes.isEmpty()) return 0
        withContext(Dispatchers.IO) {
            persistNoteDeletions(deletedNotes, defaultAffected)
        }
        return deletedNotes.size
    }

    private fun deleteNotesInMemory(ids: Collection<String>): Pair<List<StudyNote>, List<StudyNote>> {
        val idSet = ids.toSet()
        if (idSet.isEmpty()) return emptyList<StudyNote>() to emptyList()

        val deletedNotes = notes.filter { it.id in idSet }
        if (deletedNotes.isEmpty()) return emptyList<StudyNote>() to emptyList()

        notes.removeAll { it.id in idSet }

        val modulesNeedingDefault = deletedNotes
            .filter { it.isDefault }
            .map { it.moduleKey }
            .distinct()

        val defaultAffected = mutableListOf<StudyNote>()
        for (moduleKey in modulesNeedingDefault) {
            val siblings = notesFor(moduleKey)
            if (siblings.isNotEmpty() && siblings.none { it.isDefault }) {
                defaultAffected.addAll(setDefaultInMemory(siblings.first().id))
            }
        }
        return deletedNotes to defaultAffected
    }

    private fun persistNoteDeletions(deletedNotes: List<StudyNote>, defaultAffected: List<StudyNote>) {
        synchronized(persistLock) {
            deletedNotes.forEach { noteFile(it).delete() }
        }
        defaultAffected.forEach { persist(it) }
    }

    /** Exports a note to a file. Returns the written [File]. */
    fun exportNote(note: StudyNote, directory: String, format: NoteExportFormat): File {
        val dir = resolveDir(directory)
        val ext = format.extension
        val safeName = safeExportBaseName(note)
        val file = File(dir, "$safeName.$ext")
        file.writeText(formatSingleNote(note, format))
        return file
    }

    suspend fun exportNoteAsync(note: StudyNote, directory: String, format: NoteExportFormat): File =
        withContext(Dispatchers.IO) {
            exportNote(note, directory, format)
        }

    /**
     * Exports multiple notes as separate files in [directory], automatically deduplicating
     * filenames so notes sharing the same title do not overwrite one another.
     */
    fun exportNotesSeparately(
        notesToExport: List<StudyNote>,
        directory: String,
        format: NoteExportFormat,
        moduleDisplayNameResolver: (String) -> String = { it }
    ): List<File> {
        if (notesToExport.isEmpty()) return emptyList()
        val dir = resolveDir(directory)
        val ext = format.extension
        val usedFileNames = mutableSetOf<String>()
        return notesToExport.map { note ->
            val baseName = safeExportBaseName(note)
            var candidate = "$baseName.$ext"
            var counter = 2
            while (!usedFileNames.add(candidate.lowercase())) {
                candidate = "${baseName}_$counter.$ext"
                counter++
            }
            val file = File(dir, candidate)
            val resolvedBook = moduleDisplayNameResolver(note.moduleKey)
            file.writeText(formatSingleNote(note, format, resolvedBook))
            file
        }
    }

    suspend fun exportNotesSeparatelyAsync(
        notesToExport: List<StudyNote>,
        directory: String,
        format: NoteExportFormat,
        moduleDisplayNameResolver: (String) -> String = { it }
    ): List<File> = withContext(Dispatchers.IO) {
        exportNotesSeparately(notesToExport, directory, format, moduleDisplayNameResolver)
    }

    /**
     * Exports one or more notes into a single combined file in [directory].
     */
    fun exportNotesCombined(
        notesToExport: List<StudyNote>,
        directory: String,
        fileName: String,
        format: NoteExportFormat,
        moduleDisplayNameResolver: (String) -> String = { it }
    ): File {
        require(notesToExport.isNotEmpty()) { "No notes selected for export." }
        val dir = resolveDir(directory)
        val ext = format.extension
        val rawBase = fileName.trim()
            .removeSuffix(".$ext")
            .removeSuffix(".md")
            .removeSuffix(".txt")
            .replace(SAFE_EXPORT_NAME_REGEX, "_")
            .trim()
            .ifBlank { "study_notes" }
        val file = File(dir, "$rawBase.$ext")
        val content = when (format) {
            NoteExportFormat.MARKDOWN -> buildString {
                appendLine("# Exported Study Notes")
                appendLine()
                appendLine("> Exported: ${LocalDateTime.now().toString().take(16).replace('T', ' ')}")
                appendLine("> Notes: ${notesToExport.size}")
                appendLine()
                notesToExport.forEachIndexed { idx, note ->
                    if (idx > 0) {
                        appendLine()
                        appendLine("---")
                        appendLine()
                    }
                    val bookLabel = moduleDisplayNameResolver(note.moduleKey)
                    appendLine("## ${note.title.ifBlank { "Untitled Note" }}")
                    appendLine()
                    appendLine("> Book / Module: $bookLabel")
                    appendLine("> Created: ${note.createdAt}")
                    appendLine("> Updated: ${note.updatedAt}")
                    appendLine()
                    appendLine(note.body)
                }
            }
            NoteExportFormat.PLAIN_TEXT -> buildString {
                appendLine("=".repeat(60))
                appendLine("Exported Study Notes (${notesToExport.size})")
                appendLine("Exported: ${LocalDateTime.now().toString().take(16).replace('T', ' ')}")
                appendLine("=".repeat(60))
                notesToExport.forEachIndexed { idx, note ->
                    if (idx > 0) appendLine()
                    val bookLabel = moduleDisplayNameResolver(note.moduleKey)
                    append(formatSingleNote(note, NoteExportFormat.PLAIN_TEXT, bookLabel))
                }
            }
        }
        file.writeText(content)
        return file
    }

    suspend fun exportNotesCombinedAsync(
        notesToExport: List<StudyNote>,
        directory: String,
        fileName: String,
        format: NoteExportFormat,
        moduleDisplayNameResolver: (String) -> String = { it }
    ): File = withContext(Dispatchers.IO) {
        exportNotesCombined(notesToExport, directory, fileName, format, moduleDisplayNameResolver)
    }

    private fun safeExportBaseName(note: StudyNote): String =
        note.title.replace(SAFE_EXPORT_NAME_REGEX, "_").trim()
            .ifBlank { "note_${note.id.take(8)}" }

    private fun formatSingleNote(
        note: StudyNote,
        format: NoteExportFormat,
        moduleDisplayLabel: String? = null
    ): String {
        val label = moduleDisplayLabel?.takeIf { it.isNotBlank() } ?: note.moduleKey
        return when (format) {
            NoteExportFormat.MARKDOWN -> if (label == note.moduleKey) {
                note.toMarkdown()
            } else {
                buildString {
                    appendLine("# ${note.title}")
                    appendLine()
                    appendLine("> Module: $label")
                    appendLine("> Created: ${note.createdAt}")
                    appendLine()
                    appendLine(note.body)
                }
            }
            NoteExportFormat.PLAIN_TEXT -> if (label == note.moduleKey) {
                note.toPlainText()
            } else {
                buildString {
                    appendLine("=".repeat(60))
                    appendLine("Title: ${note.title}")
                    appendLine("Module: $label")
                    appendLine("Created: ${note.createdAt}")
                    appendLine("=".repeat(60))
                    appendLine()
                    appendLine(note.body)
                }
            }
        }
    }

    // ── Persistence helpers ───────────────────────────────────────────────────

    private fun moduleDir(moduleKey: String): File =
        File(notesDir, sanitize(moduleKey)).apply { mkdirs() }

    private fun noteFile(note: StudyNote): File =
        File(moduleDir(note.moduleKey), "${note.id}.note")

    private fun persist(note: StudyNote) {
        synchronized(persistLock) {
            val f = noteFile(note)
            f.parentFile?.mkdirs()
            val encodedTitle = note.title.replace("\n", "\\n").replace("|", "\\|")
            f.writeText(buildString {
                appendLine("id=${note.id}")
                appendLine("moduleKey=${note.moduleKey}")
                appendLine("title=$encodedTitle")
                appendLine("isDefault=${note.isDefault}")
                appendLine("createdAt=${note.createdAt}")
                appendLine("updatedAt=${note.updatedAt}")
                appendLine("---BODY---")
                append(note.body)
            })
        }
    }

    private fun readAllNotesFromDisk(): List<StudyNote> {
        if (!notesDir.exists()) return emptyList()
        val parsed = mutableListOf<StudyNote>()
        notesDir.listFiles()?.forEach { moduleFolder ->
            if (moduleFolder.isDirectory) {
                moduleFolder.listFiles { f -> f.extension == "note" }?.forEach { noteFile ->
                    parseNote(noteFile)?.let { parsed.add(it) }
                }
            }
        }
        return parsed.sortedBy { it.createdAt }
    }

    private fun loadAll() {
        synchronized(loadLock) {
            notes.clear()
            notes.addAll(readAllNotesFromDisk())
            loaded = true
        }
    }

    private fun parseNote(file: File): StudyNote? {
        return try {
            val text = file.readText()
            val separatorIndex = text.indexOf("---BODY---")
            val header = if (separatorIndex >= 0) text.substring(0, separatorIndex) else text
            val body = if (separatorIndex >= 0) text.substring(separatorIndex + "---BODY---".length).trimStart('\n') else ""

            val props = header.lines().mapNotNull { line ->
                val eqIdx = line.indexOf('=')
                if (eqIdx > 0) line.substring(0, eqIdx) to line.substring(eqIdx + 1) else null
            }.toMap()

            val id = props["id"] ?: return null
            val moduleKey = props["moduleKey"] ?: return null
            val title = props["title"]?.replace("\\n", "\n")?.replace("\\|", "|") ?: "Untitled"
            val isDefault = props["isDefault"]?.toBooleanStrictOrNull() ?: false
            val createdAt = props["createdAt"] ?: LocalDateTime.now().toString()
            val updatedAt = props["updatedAt"] ?: createdAt

            StudyNote(id, moduleKey, title, body, isDefault, createdAt, updatedAt)
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitize(s: String) = s.replace(SANITIZE_MODULE_KEY_REGEX, "_")

    private fun resolveDir(path: String): File {
        val expanded = if (path.startsWith("~")) {
            System.getProperty("user.home") + path.drop(1)
        } else path
        return File(expanded).also { it.mkdirs() }
    }
}

enum class NoteExportFormat(val extension: String, val displayName: String) {
    MARKDOWN("md", "Markdown (.md)"),
    PLAIN_TEXT("txt", "Plain Text (.txt)")
}
