package org.bible.reading.notes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.bible.reading.notes.NoteExportFormat
import org.bible.reading.notes.NotesRepository
import org.bible.reading.notes.StudyNote
import org.crosswire.jsword.book.Book
import java.awt.Desktop
import java.io.File
import javax.swing.JFileChooser
import kotlin.time.Duration.Companion.seconds

data class ResolvedNoteModule(
    val moduleKey: String,
    val displayName: String,
    val categoryLabel: String?,
    val isInstalled: Boolean,
    val book: Book? = null
)

data class NoteModuleFilterOption(
    val moduleKey: String,
    val displayName: String,
    val noteCount: Int,
    val isInstalled: Boolean
)

enum class NoteBatchExportMode(val displayName: String) {
    SEPARATE_FILES("Individual files (one per note)"),
    COMBINED_FILE("Single combined file")
}

private fun buildBookLookupMaps(installedBooks: List<Book>): Pair<Map<String, Book>, Map<String, Book>> {
    val exact = HashMap<String, Book>(installedBooks.size * 2)
    val lower = HashMap<String, Book>(installedBooks.size * 2)
    for (b in installedBooks) {
        exact.putIfAbsent(b.initials, b)
        lower.putIfAbsent(b.initials.lowercase(), b)
    }
    return exact to lower
}

private fun resolveNoteModuleIndexed(
    moduleKey: String,
    exactMap: Map<String, Book>,
    lowerMap: Map<String, Book>
): ResolvedNoteModule {
    val book = exactMap[moduleKey] ?: lowerMap[moduleKey.lowercase()]
    return if (book != null) {
        val display = if (book.name.equals(book.initials, ignoreCase = true)) {
            book.name
        } else {
            "${book.name} (${book.initials})"
        }
        val category = book.bookCategory?.name
            ?.lowercase()
            ?.replace('_', ' ')
            ?.replaceFirstChar { it.uppercase() }
        ResolvedNoteModule(
            moduleKey = moduleKey,
            displayName = display,
            categoryLabel = category,
            isInstalled = true,
            book = book
        )
    } else {
        ResolvedNoteModule(
            moduleKey = moduleKey,
            displayName = "$moduleKey (Not installed)",
            categoryLabel = null,
            isInstalled = false,
            book = null
        )
    }
}

internal fun resolveNoteModule(
    moduleKey: String,
    installedBooks: List<Book>
): ResolvedNoteModule {
    val (exact, lower) = buildBookLookupMaps(installedBooks)
    return resolveNoteModuleIndexed(moduleKey, exact, lower)
}

internal fun distinctNoteModuleFilters(
    notes: List<StudyNote>,
    installedBooks: List<Book>
): List<NoteModuleFilterOption> {
    val (exact, lower) = buildBookLookupMaps(installedBooks)
    return notes
        .groupBy { it.moduleKey }
        .map { (key, groupNotes) ->
            val resolved = resolveNoteModuleIndexed(key, exact, lower)
            NoteModuleFilterOption(
                moduleKey = key,
                displayName = resolved.displayName,
                noteCount = groupNotes.size,
                isInstalled = resolved.isInstalled
            )
        }
        .sortedBy { it.displayName.lowercase() }
}

internal fun filterManagedNotes(
    notes: List<StudyNote>,
    searchQuery: String,
    moduleFilterKey: String?,
    installedBooks: List<Book>
): List<StudyNote> {
    val trimmedQuery = searchQuery.trim()
    val moduleFiltered = if (moduleFilterKey.isNullOrBlank()) {
        notes
    } else {
        notes.filter { it.moduleKey == moduleFilterKey }
    }
    val searched = if (trimmedQuery.isEmpty()) {
        moduleFiltered
    } else {
        val (exact, lower) = buildBookLookupMaps(installedBooks)
        moduleFiltered.filter { note ->
            val resolved = resolveNoteModuleIndexed(note.moduleKey, exact, lower)
            note.title.contains(trimmedQuery, ignoreCase = true) ||
                note.body.contains(trimmedQuery, ignoreCase = true) ||
                note.moduleKey.contains(trimmedQuery, ignoreCase = true) ||
                resolved.displayName.contains(trimmedQuery, ignoreCase = true)
        }
    }
    return searched.sortedByDescending { it.updatedAt }
}

internal fun toggleNoteSelection(selectedIds: Set<String>, noteId: String): Set<String> =
    if (noteId in selectedIds) selectedIds - noteId else selectedIds + noteId

internal fun selectAllVisibleNotes(selectedIds: Set<String>, visibleNotes: List<StudyNote>): Set<String> =
    selectedIds + visibleNotes.map { it.id }

@Composable
fun ManageNotesView(
    notesRepository: NotesRepository,
    installedBooks: List<Book>,
    onOpenInFurtherStudy: (Book) -> Unit = {},
    onGoToFurtherStudy: () -> Unit = {}
) {
    val coroutineScope = rememberCoroutineScope()
    val allNotes = notesRepository.notes

    var searchQuery by remember { mutableStateOf("") }
    var selectedModuleFilter by remember { mutableStateOf<String?>(null) }
    var selectedNoteIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var focusedNoteId by remember { mutableStateOf<String?>(null) }

    var pendingExportNotes by remember { mutableStateOf<List<StudyNote>?>(null) }
    var pendingDeleteNotes by remember { mutableStateOf<List<StudyNote>?>(null) }
    var bannerMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(bannerMessage) {
        if (bannerMessage != null) {
            delay(4.seconds)
            bannerMessage = null
        }
    }

    val bookLookupMaps by remember(installedBooks) {
        derivedStateOf { buildBookLookupMaps(installedBooks) }
    }
    val moduleFilters by remember(notesRepository, installedBooks) {
        derivedStateOf { distinctNoteModuleFilters(notesRepository.notes, installedBooks) }
    }

    // Clear module filter if all notes for that module were deleted
    LaunchedEffect(moduleFilters) {
        if (selectedModuleFilter != null && moduleFilters.none { it.moduleKey == selectedModuleFilter }) {
            selectedModuleFilter = null
        }
    }

    val filteredNotes by remember(notesRepository, searchQuery, selectedModuleFilter, installedBooks) {
        derivedStateOf { filterManagedNotes(notesRepository.notes, searchQuery, selectedModuleFilter, installedBooks) }
    }

    // Prune deleted IDs from selection and keep focusedNoteId valid
    val noteCount = allNotes.size
    LaunchedEffect(noteCount, filteredNotes) {
        val existingIds = allNotes.mapTo(mutableSetOf()) { it.id }
        val cleanedSelection = selectedNoteIds.filterTo(mutableSetOf()) { it in existingIds }
        if (cleanedSelection != selectedNoteIds) {
            selectedNoteIds = cleanedSelection
        }
        if (focusedNoteId == null || focusedNoteId !in existingIds) {
            focusedNoteId = filteredNotes.firstOrNull()?.id ?: allNotes.firstOrNull()?.id
        }
    }

    val focusedNote = filteredNotes.firstOrNull { it.id == focusedNoteId }
        ?: allNotes.firstOrNull { it.id == focusedNoteId }
    val selectedNotesList by remember(notesRepository, selectedNoteIds) {
        derivedStateOf {
            notesRepository.notes.filter { it.id in selectedNoteIds }.sortedByDescending { it.updatedAt }
        }
    }
    val allVisibleSelected = filteredNotes.isNotEmpty() && filteredNotes.all { it.id in selectedNoteIds }

    pendingExportNotes?.let { notesToExport ->
        NotesExportDialog(
            notes = notesToExport,
            repository = notesRepository,
            installedBooks = installedBooks,
            onExportSuccess = { summary -> bannerMessage = summary },
            onDismiss = { pendingExportNotes = null }
        )
    }

    pendingDeleteNotes?.let { notesToDelete ->
        AlertDialog(
            onDismissRequest = { pendingDeleteNotes = null },
            title = {
                Text(
                    text = if (notesToDelete.size == 1) "Delete Note?" else "Delete ${notesToDelete.size} Notes?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (notesToDelete.size == 1) {
                        val n = notesToDelete.first()
                        val resolved = resolveNoteModule(n.moduleKey, installedBooks)
                        Text("Are you sure you want to delete \"${n.title.ifBlank { "Untitled Note" }}\" (${resolved.displayName})?")
                    } else {
                        Text("Are you sure you want to delete these ${notesToDelete.size} selected notes?")
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            notesToDelete.take(5).forEach { n ->
                                val resolved = resolveNoteModule(n.moduleKey, installedBooks)
                                Text(
                                    text = "• ${n.title.ifBlank { "Untitled Note" }} (${resolved.displayName})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (notesToDelete.size > 5) {
                                Text(
                                    text = "• ...and ${notesToDelete.size - 5} more",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Text(
                        text = "This action cannot be undone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val idsToDelete = notesToDelete.map { it.id }
                        pendingDeleteNotes = null
                        coroutineScope.launch {
                            val deletedCount = notesRepository.deleteNotesAsync(idsToDelete)
                            selectedNoteIds = selectedNoteIds - idsToDelete.toSet()
                            bannerMessage = if (deletedCount == 1) "Deleted 1 note" else "Deleted $deletedCount notes"
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(if (notesToDelete.size == 1) "Delete" else "Delete (${notesToDelete.size})")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingDeleteNotes = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header Bar
            Surface(
                tonalElevation = 2.dp,
                shadowElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "Notes",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer
                                ) {
                                    Text(
                                        text = "${allNotes.size} ${if (allNotes.size == 1) "Note" else "Notes"} • ${moduleFilters.size} ${if (moduleFilters.size == 1) "Book" else "Books"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Text(
                                text = "View all saved study notes, see their associated books, and export or delete notes individually or in bulk",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        // Batch selection & actions
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = {
                                    selectedNoteIds = if (allVisibleSelected) {
                                        selectedNoteIds - filteredNotes.map { it.id }.toSet()
                                    } else {
                                        selectAllVisibleNotes(selectedNoteIds, filteredNotes)
                                    }
                                },
                                enabled = filteredNotes.isNotEmpty()
                            ) {
                                Text(
                                    text = if (allVisibleSelected) "Deselect All" else "Select All",
                                    fontSize = 13.sp
                                )
                            }

                            if (selectedNoteIds.isNotEmpty()) {
                                TextButton(onClick = { selectedNoteIds = emptySet() }) {
                                    Text("Clear (${selectedNoteIds.size})", fontSize = 12.sp)
                                }
                            }

                            Button(
                                onClick = { pendingExportNotes = selectedNotesList },
                                enabled = selectedNotesList.isNotEmpty()
                            ) {
                                Text(
                                    text = if (selectedNotesList.isEmpty()) "Export Selected" else "Export Selected (${selectedNotesList.size})",
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            OutlinedButton(
                                onClick = { pendingDeleteNotes = selectedNotesList },
                                enabled = selectedNotesList.isNotEmpty(),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    if (selectedNotesList.isNotEmpty()) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                                )
                            ) {
                                Text(
                                    text = if (selectedNotesList.isEmpty()) "Delete Selected" else "Delete Selected (${selectedNotesList.size})",
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    // Search & Book Filter Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Search notes by title, content, or book...", fontSize = 13.sp) },
                            trailingIcon = if (searchQuery.isNotEmpty()) {
                                {
                                    TextButton(
                                        onClick = { searchQuery = "" },
                                        contentPadding = PaddingValues(0.dp),
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Text("✕", fontSize = 12.sp)
                                    }
                                }
                            } else null,
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )

                        // Book / Module Filter Dropdown
                        var bookFilterExpanded by remember { mutableStateOf(false) }
                        val currentFilterLabel = selectedModuleFilter?.let { key ->
                            moduleFilters.firstOrNull { it.moduleKey == key }?.displayName ?: key
                        } ?: "All Books (${allNotes.size})"

                        Box {
                            OutlinedButton(
                                onClick = { bookFilterExpanded = true },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.height(40.dp)
                            ) {
                                Text(
                                    text = "Book: $currentFilterLabel ▼",
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 280.dp)
                                )
                            }

                            if (bookFilterExpanded) {
                                val density = LocalDensity.current
                                val filterListState = rememberLazyListState()
                                Popup(
                                    alignment = Alignment.TopEnd,
                                    offset = IntOffset(0, with(density) { 44.dp.roundToPx() }),
                                    onDismissRequest = { bookFilterExpanded = false },
                                    properties = PopupProperties(focusable = true)
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        tonalElevation = 3.dp,
                                        shadowElevation = 8.dp,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier
                                            .width(320.dp)
                                            .heightIn(max = 360.dp)
                                    ) {
                                        Box {
                                            LazyColumn(
                                                state = filterListState,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = 4.dp, bottom = 4.dp, end = 10.dp)
                                            ) {
                                                item(key = "__ALL__") {
                                                    val isSelected = selectedModuleFilter == null
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .background(
                                                                if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                                                else Color.Transparent
                                                            )
                                                            .clickable {
                                                                selectedModuleFilter = null
                                                                bookFilterExpanded = false
                                                            }
                                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Text(
                                                            text = "All Books",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                                        )
                                                        Text(
                                                            text = "${allNotes.size}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                                items(moduleFilters, key = { it.moduleKey }) { option ->
                                                    val isSelected = selectedModuleFilter == option.moduleKey
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .background(
                                                                if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                                                else Color.Transparent
                                                            )
                                                            .clickable {
                                                                selectedModuleFilter = option.moduleKey
                                                                bookFilterExpanded = false
                                                            }
                                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Text(
                                                            text = option.displayName,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                        Spacer(Modifier.width(8.dp))
                                                        Text(
                                                            text = "${option.noteCount}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            }
                                            VerticalScrollbar(
                                                adapter = rememberScrollbarAdapter(filterListState),
                                                modifier = Modifier
                                                    .align(Alignment.CenterEnd)
                                                    .fillMaxHeight()
                                                    .padding(vertical = 4.dp, horizontal = 2.dp),
                                                style = defaultScrollbarStyle().copy(
                                                    thickness = 6.dp,
                                                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                                                    hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Status Banner
            bannerMessage?.let { msg ->
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { bannerMessage = null },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(24.dp)
                        ) {
                            Text("Dismiss", fontSize = 11.sp)
                        }
                    }
                }
            }

            // Main Content Area
            if (allNotes.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        modifier = Modifier.widthIn(max = 480.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("📝", fontSize = 44.sp)
                            Text(
                                text = "No Study Notes Yet",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Create study notes while reading in the Further Study tab, then return here to view, export, or manage them.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(onClick = onGoToFurtherStudy) {
                                Text("Go to Further Study")
                            }
                        }
                    }
                }
            } else if (filteredNotes.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "No notes match the current filter",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedButton(
                            onClick = {
                                searchQuery = ""
                                selectedModuleFilter = null
                            }
                        ) {
                            Text("Clear Filters")
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Left Pane: Notes List
                    Card(
                        modifier = Modifier
                            .weight(0.46f)
                            .fillMaxHeight(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        val listState = rememberLazyListState()
                        Box(modifier = Modifier.fillMaxSize()) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 18.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(filteredNotes, key = { it.id }) { note ->
                                    val resolvedModule = remember(note.moduleKey, bookLookupMaps) {
                                        val (exact, lower) = bookLookupMaps
                                        resolveNoteModuleIndexed(note.moduleKey, exact, lower)
                                    }
                                    val isChecked = note.id in selectedNoteIds
                                    val isFocused = note.id == focusedNote?.id

                                    ManagedNoteListCard(
                                        note = note,
                                        resolvedModule = resolvedModule,
                                        isChecked = isChecked,
                                        isFocused = isFocused,
                                        onToggleChecked = {
                                            selectedNoteIds = toggleNoteSelection(selectedNoteIds, note.id)
                                        },
                                        onFocus = { focusedNoteId = note.id },
                                        onExportSingle = { pendingExportNotes = listOf(note) },
                                        onDeleteSingle = { pendingDeleteNotes = listOf(note) }
                                    )
                                }
                            }

                            VerticalScrollbar(
                                adapter = rememberScrollbarAdapter(listState),
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .fillMaxHeight()
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                style = defaultScrollbarStyle().copy(
                                    thickness = 8.dp,
                                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                                    hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                                )
                            )
                        }
                    }

                    // Right Pane: Focused Note Preview & Actions
                    Card(
                        modifier = Modifier
                            .weight(0.54f)
                            .fillMaxHeight(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f)
                        )
                    ) {
                        val activeNote = focusedNote
                        if (activeNote == null) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Select a note to view its full content",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            val resolvedModule = remember(activeNote.moduleKey, bookLookupMaps) {
                                val (exact, lower) = bookLookupMaps
                                resolveNoteModuleIndexed(activeNote.moduleKey, exact, lower)
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                // Note Title + Action Buttons
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = activeNote.title.ifBlank { "Untitled Note" },
                                            style = MaterialTheme.typography.headlineSmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = if (resolvedModule.isInstalled)
                                                    MaterialTheme.colorScheme.secondaryContainer
                                                else
                                                    MaterialTheme.colorScheme.surfaceVariant
                                            ) {
                                                Text(
                                                    text = "📖 Book: ${resolvedModule.displayName}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = if (resolvedModule.isInstalled)
                                                        MaterialTheme.colorScheme.onSecondaryContainer
                                                    else
                                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                )
                                            }
                                            resolvedModule.categoryLabel?.let { cat ->
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = MaterialTheme.colorScheme.surface
                                                ) {
                                                    Text(
                                                        text = cat,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                    )
                                                }
                                            }
                                            if (activeNote.isDefault) {
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = MaterialTheme.colorScheme.primaryContainer
                                                ) {
                                                    Text(
                                                        text = "★ Default Note",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        resolvedModule.book?.let { targetBook ->
                                            OutlinedButton(
                                                onClick = { onOpenInFurtherStudy(targetBook) }
                                            ) {
                                                Text("Open in Study", fontSize = 12.sp)
                                            }
                                        }
                                        FilledTonalButton(
                                            onClick = { pendingExportNotes = listOf(activeNote) }
                                        ) {
                                            Text("Export", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                        OutlinedButton(
                                            onClick = { pendingDeleteNotes = listOf(activeNote) },
                                            colors = ButtonDefaults.outlinedButtonColors(
                                                contentColor = MaterialTheme.colorScheme.error
                                            ),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                                        ) {
                                            Text("Delete", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }

                                // Metadata timestamps
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                                ) {
                                    Text(
                                        text = "Created: ${formatNoteTimestamp(activeNote.createdAt)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "Last updated: ${formatNoteTimestamp(activeNote.updatedAt)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                HorizontalDivider()

                                // Full Note Body
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                ) {
                                    val bodyScroll = rememberScrollState()
                                    Box(modifier = Modifier.fillMaxSize()) {
                                        SelectionContainer {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .verticalScroll(bodyScroll)
                                                    .padding(start = 16.dp, top = 16.dp, bottom = 16.dp, end = 24.dp)
                                            ) {
                                                if (activeNote.body.isBlank()) {
                                                    Text(
                                                        text = "(This note has no body text yet.)",
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                } else {
                                                    Text(
                                                        text = activeNote.body,
                                                        style = MaterialTheme.typography.bodyMedium.copy(
                                                            lineHeight = 22.sp
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurface
                                                    )
                                                }
                                            }
                                        }
                                        VerticalScrollbar(
                                            adapter = rememberScrollbarAdapter(bodyScroll),
                                            modifier = Modifier
                                                .align(Alignment.CenterEnd)
                                                .fillMaxHeight()
                                                .padding(vertical = 8.dp, horizontal = 4.dp),
                                            style = defaultScrollbarStyle().copy(
                                                thickness = 8.dp,
                                                unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                                                hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ManagedNoteListCard(
    note: StudyNote,
    resolvedModule: ResolvedNoteModule,
    isChecked: Boolean,
    isFocused: Boolean,
    onToggleChecked: () -> Unit,
    onFocus: () -> Unit,
    onExportSingle: () -> Unit,
    onDeleteSingle: () -> Unit
) {
    val bgColor = when {
        isFocused -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        isChecked -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
    }
    val borderColor = if (isFocused) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .border(
                width = if (isFocused) 1.5.dp else 1.dp,
                color = borderColor,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable { onFocus() }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Checkbox(
            checked = isChecked,
            onCheckedChange = { onToggleChecked() },
            modifier = Modifier.size(22.dp).padding(top = 2.dp)
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (note.isDefault) {
                    Text("★", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = note.title.ifBlank { "Untitled Note" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }

            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (resolvedModule.isInstalled)
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                else
                    MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = "📖 ${resolvedModule.displayName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (resolvedModule.isInstalled)
                        MaterialTheme.colorScheme.onSecondaryContainer
                    else
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            val snippet = remember(note.body) {
                note.body.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() }
                    ?: "Empty note"
            }
            Text(
                text = snippet,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Text(
                text = "Updated: ${formatNoteTimestamp(note.updatedAt)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            TextButton(
                onClick = onExportSingle,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                modifier = Modifier.height(26.dp)
            ) {
                Text("Export", fontSize = 11.sp)
            }
            TextButton(
                onClick = onDeleteSingle,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                modifier = Modifier.height(26.dp)
            ) {
                Text("Delete", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun NotesExportDialog(
    notes: List<StudyNote>,
    repository: NotesRepository,
    installedBooks: List<Book>,
    onExportSuccess: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val exportScope = rememberCoroutineScope()
    var exportDir by remember { mutableStateOf("~/downloads") }
    var exportFormat by remember { mutableStateOf(NoteExportFormat.MARKDOWN) }
    var exportMode by remember { mutableStateOf(NoteBatchExportMode.SEPARATE_FILES) }
    var combinedFileName by remember { mutableStateOf("study_notes") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isSuccess by remember { mutableStateOf(true) }
    var openTarget by remember { mutableStateOf<File?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (notes.size == 1) "Export Note" else "Export ${notes.size} Notes",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (notes.size == 1) {
                        "Export \"${notes.first().title.ifBlank { "Untitled Note" }}\" to a file."
                    } else {
                        "Export ${notes.size} selected notes to your chosen directory."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = exportDir,
                        onValueChange = { exportDir = it },
                        label = { Text("Directory (default: ~/downloads)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            openNotesExportDirectoryChooser(exportDir) { chosen ->
                                exportDir = chosen.absolutePath
                            }
                        },
                        modifier = Modifier.padding(top = 6.dp)
                    ) {
                        Text("Browse...")
                    }
                }

                // Format chips
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Format:",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                    NoteExportFormat.entries.forEach { format ->
                        FilterChip(
                            selected = exportFormat == format,
                            onClick = { exportFormat = format },
                            label = { Text(format.displayName, fontSize = 12.sp) }
                        )
                    }
                }

                // Multi-note export mode
                if (notes.size > 1) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Multi-note Output:",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            NoteBatchExportMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = exportMode == mode,
                                    onClick = { exportMode = mode },
                                    label = { Text(mode.displayName, fontSize = 11.sp) }
                                )
                            }
                        }

                        if (exportMode == NoteBatchExportMode.COMBINED_FILE) {
                            OutlinedTextField(
                                value = combinedFileName,
                                onValueChange = { combinedFileName = it },
                                label = { Text("Combined Filename") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                // Status feedback
                statusMessage?.let { msg ->
                    val bgColor = if (isSuccess)
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                    else
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
                    val textColor = if (isSuccess)
                        MaterialTheme.colorScheme.onPrimaryContainer
                    else
                        MaterialTheme.colorScheme.onErrorContainer

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(bgColor, RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = textColor,
                            modifier = Modifier.weight(1f)
                        )
                        if (isSuccess && openTarget != null) {
                            TextButton(
                                onClick = {
                                    val target = openTarget ?: return@TextButton
                                    exportScope.launch(Dispatchers.IO) {
                                        try {
                                            if (Desktop.isDesktopSupported()) {
                                                Desktop.getDesktop().open(target)
                                            }
                                        } catch (_: Exception) {}
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = if (openTarget?.isDirectory == true) "Open Folder" else "Open",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    exportScope.launch {
                        try {
                            val bookResolver: (String) -> String = { key ->
                                resolveNoteModule(key, installedBooks).displayName
                            }
                            if (notes.size == 1) {
                                val files = repository.exportNotesSeparatelyAsync(
                                    notesToExport = notes,
                                    directory = exportDir,
                                    format = exportFormat,
                                    moduleDisplayNameResolver = bookResolver
                                )
                                val file = files.first()
                                openTarget = file
                                isSuccess = true
                                val msg = "Saved to ${file.absolutePath}"
                                statusMessage = msg
                                onExportSuccess(msg)
                            } else if (exportMode == NoteBatchExportMode.COMBINED_FILE) {
                                val file = repository.exportNotesCombinedAsync(
                                    notesToExport = notes,
                                    directory = exportDir,
                                    fileName = combinedFileName,
                                    format = exportFormat,
                                    moduleDisplayNameResolver = bookResolver
                                )
                                openTarget = file
                                isSuccess = true
                                val msg = "Exported ${notes.size} notes to ${file.absolutePath}"
                                statusMessage = msg
                                onExportSuccess(msg)
                            } else {
                                val files = repository.exportNotesSeparatelyAsync(
                                    notesToExport = notes,
                                    directory = exportDir,
                                    format = exportFormat,
                                    moduleDisplayNameResolver = bookResolver
                                )
                                val dir = files.firstOrNull()?.parentFile
                                openTarget = dir
                                isSuccess = true
                                val msg = "Exported ${files.size} files to ${dir?.absolutePath ?: exportDir}"
                                statusMessage = msg
                                onExportSuccess(msg)
                            }
                        } catch (e: Exception) {
                            isSuccess = false
                            statusMessage = "Export failed: ${e.message}"
                            openTarget = null
                        }
                    }
                }
            ) {
                Text("Export", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

private fun openNotesExportDirectoryChooser(
    currentPath: String,
    onDirectorySelected: (File) -> Unit
) {
    try {
        val expanded = if (currentPath.startsWith("~")) {
            System.getProperty("user.home") + currentPath.drop(1)
        } else {
            currentPath
        }
        val initialDir = File(expanded).takeIf { it.exists() && it.isDirectory }
        val chooser = JFileChooser().apply {
            dialogTitle = "Select Export Directory"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
            if (initialDir != null) {
                currentDirectory = initialDir
            }
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION && chooser.selectedFile != null) {
            onDirectorySelected(chooser.selectedFile)
        }
    } catch (_: Exception) {
    }
}

private fun formatNoteTimestamp(iso: String): String =
    iso.take(16).replace("T", " at ")
