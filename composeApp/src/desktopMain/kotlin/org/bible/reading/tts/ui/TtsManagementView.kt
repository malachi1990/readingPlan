package org.bible.reading.tts.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.jsword.ModuleBook
import org.bible.reading.jsword.SwordManager
import org.bible.reading.tts.GeneratedAudioEntry
import org.bible.reading.tts.GeneratedModuleSummary
import org.bible.reading.tts.TtsAudioLibrary
import org.bible.reading.tts.TtsGenerationQueueItem
import org.bible.reading.tts.TtsGenerationStatus
import org.bible.reading.tts.TtsService
import org.bible.reading.tts.formatByteSize
import org.bible.reading.tts.formatDurationSummary
import org.crosswire.jsword.book.Book
import org.crosswire.jsword.book.BookCategory
import org.crosswire.jsword.passage.Key
import java.awt.Desktop
import java.io.File
import kotlin.time.Duration.Companion.seconds

enum class TtsManagementSection(val label: String) {
    QUEUE_GENERATE("Queue & Generate"),
    GENERATED_LIBRARY("Generated Audio")
}

private enum class InstalledModuleFilter(val label: String, val category: BookCategory?) {
    ALL("All", null),
    BIBLES("Bibles", BookCategory.BIBLE),
    COMMENTARIES("Commentaries", BookCategory.COMMENTARY),
    GENERAL_BOOKS("Books", BookCategory.GENERAL_BOOK),
    DICTIONARIES("Dictionaries", BookCategory.DICTIONARY)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TtsManagementView(
    swordManager: SwordManager,
    ttsService: TtsService,
    audioPlayer: AudioBiblePlayer,
    onOpenManageBooks: () -> Unit = {},
    onOpenTtsSettings: () -> Unit = {}
) {
    val audioLibrary = ttsService.audioLibrary
    val coroutineScope = rememberCoroutineScope()
    val installedBooks = swordManager.installedBooks
    val revision = swordManager.installedModulesRevision

    val allEntries = audioLibrary.entries
    val queueItems = audioLibrary.queueItems

    val moduleSummaries by remember(allEntries.size, installedBooks, revision) {
        derivedStateOf { audioLibrary.getModuleSummaries(installedBooks.toList()) }
    }

    var activeSection by remember {
        mutableStateOf(
            if (audioLibrary.entries.isNotEmpty()) TtsManagementSection.GENERATED_LIBRARY
            else TtsManagementSection.QUEUE_GENERATE
        )
    }

    var bannerMessage by remember { mutableStateOf<String?>(null) }
    var lastExportedDir by remember { mutableStateOf<File?>(null) }
    var pendingDeleteEntries by remember { mutableStateOf<List<GeneratedAudioEntry>?>(null) }
    var pendingDeleteLabel by remember { mutableStateOf<String?>(null) }
    var pendingExportEntries by remember { mutableStateOf<List<GeneratedAudioEntry>?>(null) }

    LaunchedEffect(bannerMessage) {
        if (bannerMessage != null) {
            delay(6.seconds)
            bannerMessage = null
        }
    }

    pendingDeleteEntries?.let { toDelete ->
        val totalBytes = toDelete.sumOf { it.fileSizeBytes }
        AlertDialog(
            onDismissRequest = {
                pendingDeleteEntries = null
                pendingDeleteLabel = null
            },
            title = {
                Text(
                    text = pendingDeleteLabel
                        ?: if (toDelete.size == 1) "Delete Generated Audio File?" else "Delete ${toDelete.size} Generated Audio Files?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (toDelete.size == 1) {
                            "Delete \"${toDelete.first().displayTitle}\" (${toDelete.first().moduleInitials}, ${formatByteSize(totalBytes)})?"
                        } else {
                            "Delete ${toDelete.size} generated MP3 file(s) totaling ${formatByteSize(totalBytes)}?"
                        }
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        toDelete.take(5).forEach { entry ->
                            Text(
                                text = "• ${entry.displayTitle} (${entry.moduleInitials} • ${entry.relativeFileName})",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (toDelete.size > 5) {
                            Text(
                                text = "• ...and ${toDelete.size - 5} more",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text(
                        text = "The MP3 file(s) will be permanently removed from disk.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val ids = toDelete.map { it.id }
                        pendingDeleteEntries = null
                        pendingDeleteLabel = null
                        val deleted = audioLibrary.deleteEntries(ids, audioPlayer)
                        bannerMessage = if (deleted == 1) "Deleted 1 generated audio file." else "Deleted $deleted generated audio files."
                        lastExportedDir = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(if (toDelete.size == 1) "Delete File" else "Delete (${toDelete.size})")
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = {
                        pendingDeleteEntries = null
                        pendingDeleteLabel = null
                    }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    pendingExportEntries?.let { toExport ->
        TtsAudioExportDialog(
            entriesToExport = toExport,
            audioLibrary = audioLibrary,
            onExportSuccess = { result ->
                lastExportedDir = result.targetDirectory
                bannerMessage = if (result.failedCount == 0) {
                    "Exported ${result.exportedCount} MP3 file(s) (${formatByteSize(result.totalBytes)}) to ${result.targetDirectory.absolutePath}"
                } else {
                    "Exported ${result.exportedCount} file(s), ${result.failedCount} failed: ${result.errorMessages.firstOrNull() ?: ""}"
                }
            },
            onDismiss = { pendingExportEntries = null }
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Header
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
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "TTS Management",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                val totalBytes = allEntries.sumOf { it.fileSizeBytes }
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer
                                ) {
                                    Text(
                                        text = "${moduleSummaries.size} ${if (moduleSummaries.size == 1) "Module" else "Modules"} • ${allEntries.size} ${if (allEntries.size == 1) "File" else "Files"} • ${formatByteSize(totalBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Text(
                                text = "Queue chapters from installed modules, play generated audio, delete files, or export MP3s to a USB drive.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val activeVoice = ttsService.getActiveVoice()
                            OutlinedButton(
                                onClick = onOpenTtsSettings,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "🎙 ${activeVoice.name} (${activeVoice.engineType.id})",
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }

                            // Section Switcher
                            SingleChoiceSegmentedButtonRow(
                                modifier = Modifier.widthIn(min = 360.dp)
                            ) {
                                TtsManagementSection.entries.forEachIndexed { index, section ->
                                    val label = when (section) {
                                        TtsManagementSection.QUEUE_GENERATE -> {
                                            val activeQ = queueItems.count {
                                                it.status == TtsGenerationStatus.PENDING ||
                                                    it.status == TtsGenerationStatus.GENERATING
                                            }
                                            if (activeQ > 0) "Queue & Generate ($activeQ)" else section.label
                                        }
                                        TtsManagementSection.GENERATED_LIBRARY -> "Generated Audio (${moduleSummaries.size})"
                                    }
                                    SegmentedButton(
                                        selected = activeSection == section,
                                        onClick = { activeSection = section },
                                        icon = {},
                                        shape = SegmentedButtonDefaults.itemShape(
                                            index = index,
                                            count = TtsManagementSection.entries.size
                                        )
                                    ) {
                                        Box(
                                            modifier = Modifier.fillMaxWidth(),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = label,
                                                fontSize = 13.sp,
                                                fontWeight = if (activeSection == section) FontWeight.Bold else FontWeight.Medium,
                                                textAlign = TextAlign.Center,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Active Queue Progress Strip when browsing Generated Audio
                    val progressText = audioLibrary.activeQueueProgress
                    if (activeSection == TtsManagementSection.GENERATED_LIBRARY && progressText != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Text(
                                        text = progressText,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                TextButton(
                                    onClick = { activeSection = TtsManagementSection.QUEUE_GENERATE },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text("View Queue", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }

                    // Feedback Banner
                    bannerMessage?.let { msg ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    lastExportedDir?.let { dir ->
                                        if (dir.exists() && Desktop.isDesktopSupported()) {
                                            TextButton(
                                                onClick = {
                                                    coroutineScope.launch(Dispatchers.IO) {
                                                        runCatching { Desktop.getDesktop().open(dir) }
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Text("Open Folder", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                            }
                                        }
                                    }
                                    TextButton(
                                        onClick = { bannerMessage = null },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text("✕", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Active Body
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                when (activeSection) {
                    TtsManagementSection.QUEUE_GENERATE -> {
                        QueueAndGenerateSection(
                            swordManager = swordManager,
                            audioLibrary = audioLibrary,
                            audioPlayer = audioPlayer,
                            installedBooks = installedBooks.toList(),
                            onQueued = { count, moduleInitials ->
                                bannerMessage = "Queued $count chapter(s)/section(s) from $moduleInitials for TTS generation."
                                lastExportedDir = null
                            },
                            onOpenManageBooks = onOpenManageBooks
                        )
                    }
                    TtsManagementSection.GENERATED_LIBRARY -> {
                        GeneratedAudioLibrarySection(
                            moduleSummaries = moduleSummaries,
                            audioLibrary = audioLibrary,
                            audioPlayer = audioPlayer,
                            onRequestDelete = { entries, label ->
                                pendingDeleteEntries = entries
                                pendingDeleteLabel = label
                            },
                            onRequestExport = { entries ->
                                pendingExportEntries = entries
                            },
                            onGoToGenerate = {
                                activeSection = TtsManagementSection.QUEUE_GENERATE
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueueAndGenerateSection(
    swordManager: SwordManager,
    audioLibrary: TtsAudioLibrary,
    audioPlayer: AudioBiblePlayer,
    installedBooks: List<Book>,
    onQueued: (Int, String) -> Unit,
    onOpenManageBooks: () -> Unit
) {
    var moduleSearchQuery by remember { mutableStateOf("") }
    var moduleCategoryFilter by remember { mutableStateOf(InstalledModuleFilter.ALL) }
    var selectedModule by remember { mutableStateOf<Book?>(null) }

    val generatedCountByModule by remember(audioLibrary.entries.size) {
        derivedStateOf {
            audioLibrary.entries.groupingBy { it.moduleInitials.lowercase() }.eachCount()
        }
    }

    val filteredModules by remember(installedBooks, moduleSearchQuery, moduleCategoryFilter) {
        derivedStateOf {
            val q = moduleSearchQuery.trim()
            installedBooks.filter { book ->
                val catOk = moduleCategoryFilter.category == null || book.bookCategory == moduleCategoryFilter.category
                val queryOk = q.isEmpty() ||
                    book.name.contains(q, ignoreCase = true) ||
                    book.initials.contains(q, ignoreCase = true)
                catOk && queryOk
            }.sortedWith(compareBy<Book> { it.bookCategory?.ordinal ?: 99 }.thenBy { it.name.lowercase() })
        }
    }

    LaunchedEffect(installedBooks, filteredModules) {
        val current = selectedModule
        val matched = current?.let { c -> installedBooks.firstOrNull { it.initials.equals(c.initials, ignoreCase = true) } }
        if (matched == null) {
            selectedModule = swordManager.selectedBible
                ?: filteredModules.firstOrNull()
                ?: installedBooks.firstOrNull()
        } else if (matched !== current) {
            selectedModule = matched
        }
    }

    val currentModule = selectedModule
    val isVerseBased = remember(currentModule) {
        currentModule != null && TtsAudioLibrary.isVerseBasedModule(currentModule)
    }

    var moduleBooks by remember(currentModule) { mutableStateOf<List<ModuleBook>>(emptyList()) }
    var isLoadingBooks by remember(currentModule) { mutableStateOf(currentModule != null && isVerseBased) }
    var focusedBookOsis by remember(currentModule) { mutableStateOf<String?>(null) }
    var selectedChaptersByBook by remember(currentModule) { mutableStateOf<Map<String, Set<Int>>>(emptyMap()) }

    var sectionKeys by remember(currentModule) { mutableStateOf<List<Key>>(emptyList()) }
    var isLoadingKeys by remember(currentModule) { mutableStateOf(currentModule != null && !isVerseBased) }
    var selectedKeyIndices by remember(currentModule) { mutableStateOf<Set<Int>>(emptySet()) }

    var chapterOrSectionFilter by remember(currentModule) { mutableStateOf("") }
    var rangeFromInput by remember(currentModule) { mutableStateOf("") }
    var rangeToInput by remember(currentModule) { mutableStateOf("") }

    LaunchedEffect(currentModule, swordManager.installedModulesRevision) {
        val mod = currentModule
        if (mod == null) {
            moduleBooks = emptyList()
            sectionKeys = emptyList()
            return@LaunchedEffect
        }
        if (TtsAudioLibrary.isVerseBasedModule(mod)) {
            isLoadingBooks = true
            isLoadingKeys = false
            val loaded = withContext(Dispatchers.IO) { swordManager.getModuleBooks(mod) }
            moduleBooks = loaded
            focusedBookOsis = loaded.firstOrNull()?.bibleBook?.osis
            selectedChaptersByBook = emptyMap()
            isLoadingBooks = false
        } else {
            isLoadingKeys = true
            isLoadingBooks = false
            val loadedKeys = withContext(Dispatchers.IO) { swordManager.getBookKeys(mod) }
            sectionKeys = loadedKeys
            selectedKeyIndices = emptySet()
            isLoadingKeys = false
        }
    }

    val totalSelectedCount by remember(isVerseBased, selectedChaptersByBook, selectedKeyIndices) {
        derivedStateOf {
            if (isVerseBased) {
                selectedChaptersByBook.values.sumOf { it.size }
            } else {
                selectedKeyIndices.size
            }
        }
    }

    Row(modifier = Modifier.fillMaxSize()) {
        // Left Pane: Installed Modules
        Surface(
            modifier = Modifier.width(280.dp).fillMaxHeight(),
            tonalElevation = 1.dp
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Installed Modules (${installedBooks.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )

                OutlinedTextField(
                    value = moduleSearchQuery,
                    onValueChange = { moduleSearchQuery = it },
                    placeholder = { Text("Filter modules...", fontSize = 12.sp) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    trailingIcon = if (moduleSearchQuery.isNotEmpty()) {
                        {
                            TextButton(
                                onClick = { moduleSearchQuery = "" },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(24.dp)
                            ) { Text("✕", fontSize = 11.sp) }
                        }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    InstalledModuleFilter.entries.forEach { f ->
                        FilterChip(
                            selected = moduleCategoryFilter == f,
                            onClick = { moduleCategoryFilter = f },
                            label = { Text(f.label, fontSize = 11.sp) },
                            modifier = Modifier.height(28.dp)
                        )
                    }
                }

                if (installedBooks.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(12.dp)
                        ) {
                            Text(
                                text = "No Sword modules installed.",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            OutlinedButton(onClick = onOpenManageBooks) {
                                Text("Manage / Download Books")
                            }
                        }
                    }
                } else {
                    val listState = rememberLazyListState()
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        LazyColumn(
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize().padding(end = 10.dp)
                        ) {
                            items(filteredModules, key = { "${it.initials}_${it.bookCategory?.name}" }) { book ->
                                val isSelected = currentModule?.initials.equals(book.initials, ignoreCase = true)
                                val genCount = generatedCountByModule[book.initials.lowercase()] ?: 0
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(
                                        1.dp,
                                        if (isSelected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.outlineVariant
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { selectedModule = book }
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = book.initials,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                                else MaterialTheme.colorScheme.primary
                                            )
                                            if (genCount > 0) {
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = MaterialTheme.colorScheme.secondaryContainer
                                                ) {
                                                    Text(
                                                        text = "$genCount MP3",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontSize = 10.sp,
                                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = book.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = book.bookCategory?.name?.lowercase()?.replace('_', ' ')
                                                ?.replaceFirstChar { it.uppercase() } ?: "Book",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                        VerticalScrollbar(
                            adapter = rememberScrollbarAdapter(listState),
                            style = defaultScrollbarStyle(),
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        )
                    }
                }
            }
        }

        VerticalDivider()

        // Center Pane: Chapter / Section Selection
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (currentModule == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Select an installed module on the left to choose chapters for TTS.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                // Module Selection Header & Bulk Tools
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${currentModule.name} (${currentModule.initials})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (isVerseBased) {
                                "${moduleBooks.size} books • Select books or specific chapters to synthesize"
                            } else {
                                "${sectionKeys.size} sections • Select sections to synthesize"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (isVerseBased) {
                                    selectedChaptersByBook = moduleBooks.associate { mb ->
                                        mb.bibleBook.osis to mb.chapters.toSet()
                                    }
                                } else {
                                    selectedKeyIndices = sectionKeys.indices.toSet()
                                }
                            },
                            enabled = if (isVerseBased) moduleBooks.isNotEmpty() else sectionKeys.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Select All", fontSize = 12.sp)
                        }

                        OutlinedButton(
                            onClick = {
                                if (isVerseBased) {
                                    selectedChaptersByBook = moduleBooks.mapNotNull { mb ->
                                        val missing = mb.chapters.filter { ch ->
                                            val entryId = TtsAudioLibrary.buildVerseEntryId(currentModule.initials, mb.bibleBook.osis, ch)
                                            !audioLibrary.isEntryGenerated(entryId)
                                        }.toSet()
                                        if (missing.isEmpty()) null else mb.bibleBook.osis to missing
                                    }.toMap()
                                } else {
                                    selectedKeyIndices = sectionKeys.indices.filter { idx ->
                                        val entryId = TtsAudioLibrary.buildSectionEntryId(currentModule.initials, idx, sectionKeys[idx].name)
                                        !audioLibrary.isEntryGenerated(entryId)
                                    }.toSet()
                                }
                            },
                            enabled = if (isVerseBased) moduleBooks.isNotEmpty() else sectionKeys.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Select Missing", fontSize = 12.sp)
                        }

                        TextButton(
                            onClick = {
                                selectedChaptersByBook = emptyMap()
                                selectedKeyIndices = emptySet()
                            },
                            enabled = totalSelectedCount > 0,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text("Clear", fontSize = 12.sp)
                        }
                    }
                }

                OutlinedTextField(
                    value = chapterOrSectionFilter,
                    onValueChange = { chapterOrSectionFilter = it },
                    placeholder = {
                        Text(
                            if (isVerseBased) "Filter books (e.g. Psalms, John)..." else "Filter sections...",
                            fontSize = 12.sp
                        )
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    trailingIcon = if (chapterOrSectionFilter.isNotEmpty()) {
                        {
                            TextButton(
                                onClick = { chapterOrSectionFilter = "" },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(24.dp)
                            ) { Text("✕", fontSize = 11.sp) }
                        }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )

                // Content Selector Body
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    if (isVerseBased) {
                        if (isLoadingBooks) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        } else if (moduleBooks.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("No chapters found in ${currentModule.initials}.")
                            }
                        } else {
                            val q = chapterOrSectionFilter.trim()
                            val visibleBooks = remember(moduleBooks, q) {
                                if (q.isEmpty()) moduleBooks
                                else moduleBooks.filter {
                                    it.displayName.contains(q, ignoreCase = true) ||
                                        it.bibleBook.osis.contains(q, ignoreCase = true)
                                }
                            }
                            val focusedBook = visibleBooks.firstOrNull { it.bibleBook.osis == focusedBookOsis }
                                ?: visibleBooks.firstOrNull()

                            Row(
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                // Books Column
                                val booksListState = rememberLazyListState()
                                Box(
                                    modifier = Modifier
                                        .width(210.dp)
                                        .fillMaxHeight()
                                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                                        .padding(6.dp)
                                ) {
                                    LazyColumn(
                                        state = booksListState,
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier.fillMaxSize().padding(end = 10.dp)
                                    ) {
                                        items(visibleBooks, key = { it.bibleBook.osis }) { mb ->
                                            val osis = mb.bibleBook.osis
                                            val selectedForBook = selectedChaptersByBook[osis] ?: emptySet()
                                            val allSelectedForBook = mb.chapters.isNotEmpty() && selectedForBook.size == mb.chapters.size
                                            val isFocused = focusedBook?.bibleBook?.osis == osis
                                            val generatedInBook = mb.chapters.count { ch ->
                                                audioLibrary.isEntryGenerated(
                                                    TtsAudioLibrary.buildVerseEntryId(currentModule.initials, osis, ch)
                                                )
                                            }

                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = if (isFocused) MaterialTheme.colorScheme.secondaryContainer
                                                else MaterialTheme.colorScheme.surface,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable { focusedBookOsis = osis }
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Checkbox(
                                                        checked = allSelectedForBook,
                                                        onCheckedChange = { checked ->
                                                            selectedChaptersByBook = if (checked) {
                                                                selectedChaptersByBook + (osis to mb.chapters.toSet())
                                                            } else {
                                                                selectedChaptersByBook - osis
                                                            }
                                                            focusedBookOsis = osis
                                                        },
                                                        modifier = Modifier.size(28.dp)
                                                    )
                                                    Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                                                        Text(
                                                            text = mb.displayName,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            fontWeight = if (isFocused || selectedForBook.isNotEmpty()) FontWeight.Bold else FontWeight.Normal,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        Text(
                                                            text = buildString {
                                                                append("${selectedForBook.size}/${mb.chapters.size}")
                                                                if (generatedInBook > 0) {
                                                                    append(" • $generatedInBook✓")
                                                                }
                                                            },
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontSize = 10.sp,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    VerticalScrollbar(
                                        adapter = rememberScrollbarAdapter(booksListState),
                                        style = defaultScrollbarStyle(),
                                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                                    )
                                }

                                // Chapter Grid for Focused Book
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (focusedBook == null) {
                                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            Text("No matching books.")
                                        }
                                    } else {
                                        val osis = focusedBook.bibleBook.osis
                                        val selectedChapters = selectedChaptersByBook[osis] ?: emptySet()

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column {
                                                Text(
                                                    text = "${focusedBook.displayName} (${focusedBook.chapters.size} chapters)",
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Text(
                                                    text = "${selectedChapters.size} selected • ✓ Already generated • ⏳ Queued",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }

                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                TextButton(
                                                    onClick = {
                                                        selectedChaptersByBook = selectedChaptersByBook + (osis to focusedBook.chapters.toSet())
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                                ) { Text("All", fontSize = 12.sp) }

                                                TextButton(
                                                    onClick = {
                                                        val missing = focusedBook.chapters.filter { ch ->
                                                            !audioLibrary.isEntryGenerated(
                                                                TtsAudioLibrary.buildVerseEntryId(currentModule.initials, osis, ch)
                                                            )
                                                        }.toSet()
                                                        selectedChaptersByBook = if (missing.isEmpty()) {
                                                            selectedChaptersByBook - osis
                                                        } else {
                                                            selectedChaptersByBook + (osis to missing)
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                                ) { Text("Missing", fontSize = 12.sp) }

                                                TextButton(
                                                    onClick = {
                                                        selectedChaptersByBook = selectedChaptersByBook - osis
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                                ) { Text("None", fontSize = 12.sp) }
                                            }
                                        }

                                        // Quick Range Selector (useful for Psalms 150 chapters, etc.)
                                        if (focusedBook.chapters.size > 5) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text("Range:", style = MaterialTheme.typography.labelSmall)
                                                OutlinedTextField(
                                                    value = rangeFromInput,
                                                    onValueChange = { v -> if (v.all { it.isDigit() }) rangeFromInput = v },
                                                    placeholder = { Text("From", fontSize = 11.sp) },
                                                    singleLine = true,
                                                    textStyle = MaterialTheme.typography.bodySmall,
                                                    modifier = Modifier.width(68.dp)
                                                )
                                                Text("–", style = MaterialTheme.typography.labelSmall)
                                                OutlinedTextField(
                                                    value = rangeToInput,
                                                    onValueChange = { v -> if (v.all { it.isDigit() }) rangeToInput = v },
                                                    placeholder = { Text("To", fontSize = 11.sp) },
                                                    singleLine = true,
                                                    textStyle = MaterialTheme.typography.bodySmall,
                                                    modifier = Modifier.width(68.dp)
                                                )
                                                OutlinedButton(
                                                    onClick = {
                                                        val start = rangeFromInput.toIntOrNull() ?: focusedBook.chapters.first()
                                                        val end = rangeToInput.toIntOrNull() ?: focusedBook.chapters.last()
                                                        val lo = minOf(start, end)
                                                        val hi = maxOf(start, end)
                                                        val rangeChapters = focusedBook.chapters.filter { it in lo..hi }.toSet()
                                                        if (rangeChapters.isNotEmpty()) {
                                                            selectedChaptersByBook = selectedChaptersByBook + (osis to (selectedChapters + rangeChapters))
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                                ) {
                                                    Text("Select Range", fontSize = 11.sp)
                                                }
                                            }
                                        }

                                        val gridState = rememberLazyGridState()
                                        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                            LazyVerticalGrid(
                                                state = gridState,
                                                columns = GridCells.Adaptive(minSize = 60.dp),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.fillMaxSize().padding(end = 10.dp)
                                            ) {
                                                items(focusedBook.chapters, key = { it }) { ch ->
                                                    val entryId = TtsAudioLibrary.buildVerseEntryId(currentModule.initials, osis, ch)
                                                    val isSelected = ch in selectedChapters
                                                    val isGenerated = audioLibrary.isEntryGenerated(entryId)
                                                    val isQueued = audioLibrary.isEntryQueuedOrGenerating(entryId)

                                                    val bgColor = when {
                                                        isSelected -> MaterialTheme.colorScheme.primaryContainer
                                                        isGenerated -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
                                                        else -> MaterialTheme.colorScheme.surface
                                                    }
                                                    val borderColor = when {
                                                        isSelected -> MaterialTheme.colorScheme.primary
                                                        isGenerated -> MaterialTheme.colorScheme.tertiary
                                                        else -> MaterialTheme.colorScheme.outlineVariant
                                                    }

                                                    Surface(
                                                        shape = RoundedCornerShape(8.dp),
                                                        color = bgColor,
                                                        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor),
                                                        modifier = Modifier
                                                            .height(40.dp)
                                                            .clip(RoundedCornerShape(8.dp))
                                                            .clickable {
                                                                val next = if (isSelected) selectedChapters - ch else selectedChapters + ch
                                                                selectedChaptersByBook = if (next.isEmpty()) {
                                                                    selectedChaptersByBook - osis
                                                                } else {
                                                                    selectedChaptersByBook + (osis to next)
                                                                }
                                                            }
                                                    ) {
                                                        Box(contentAlignment = Alignment.Center) {
                                                            Text(
                                                                text = buildString {
                                                                    append(ch)
                                                                    if (isQueued) append(" ⏳")
                                                                    else if (isGenerated) append(" ✓")
                                                                },
                                                                style = MaterialTheme.typography.labelMedium,
                                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                                color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                                                else MaterialTheme.colorScheme.onSurface
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                            VerticalScrollbar(
                                                adapter = rememberScrollbarAdapter(gridState),
                                                style = defaultScrollbarStyle(),
                                                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        // Key-based Module Section Picker (General Books, Dictionaries, etc.)
                        if (isLoadingKeys) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        } else if (sectionKeys.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("No readable sections found in ${currentModule.initials}.")
                            }
                        } else {
                            val q = chapterOrSectionFilter.trim()
                            val filteredIndexedKeys = remember(sectionKeys, q) {
                                sectionKeys.mapIndexed { idx, key -> idx to key }
                                    .filter { (_, k) -> q.isEmpty() || k.name.contains(q, ignoreCase = true) }
                            }
                            val keysListState = rememberLazyListState()
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                                    .padding(8.dp)
                            ) {
                                LazyColumn(
                                    state = keysListState,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.fillMaxSize().padding(end = 10.dp)
                                ) {
                                    items(filteredIndexedKeys, key = { it.first }) { (idx, key) ->
                                        val isSelected = idx in selectedKeyIndices
                                        val entryId = TtsAudioLibrary.buildSectionEntryId(currentModule.initials, idx, key.name)
                                        val isGenerated = audioLibrary.isEntryGenerated(entryId)
                                        val isQueued = audioLibrary.isEntryQueuedOrGenerating(entryId)

                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                                            else MaterialTheme.colorScheme.surface,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable {
                                                    selectedKeyIndices = if (isSelected) selectedKeyIndices - idx else selectedKeyIndices + idx
                                                }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Checkbox(
                                                    checked = isSelected,
                                                    onCheckedChange = { checked ->
                                                        selectedKeyIndices = if (checked) selectedKeyIndices + idx else selectedKeyIndices - idx
                                                    },
                                                    modifier = Modifier.size(24.dp)
                                                )
                                                Text(
                                                    text = "${idx + 1}. ${key.name}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                    modifier = Modifier.weight(1f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (isQueued) {
                                                    Text("⏳ Queued", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                                } else if (isGenerated) {
                                                    Text("✓ Generated", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                                                }
                                            }
                                        }
                                    }
                                }
                                VerticalScrollbar(
                                    adapter = rememberScrollbarAdapter(keysListState),
                                    style = defaultScrollbarStyle(),
                                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                                )
                            }
                        }
                    }
                }

                // Bottom Queue Action Bar
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (totalSelectedCount == 0) {
                                "Select one or more chapters/sections above to queue TTS generation."
                            } else {
                                "Selected: $totalSelectedCount ${if (totalSelectedCount == 1) "chapter" else "chapters"}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Button(
                            onClick = {
                                val mod = currentModule ?: return@Button
                                val requests = if (isVerseBased) {
                                    audioLibrary.buildRequestsForVerseModule(
                                        swordManager = swordManager,
                                        book = mod,
                                        moduleBooks = moduleBooks,
                                        selectedChaptersByBookOsis = selectedChaptersByBook
                                    )
                                } else {
                                    audioLibrary.buildRequestsForSectionModule(
                                        swordManager = swordManager,
                                        book = mod,
                                        keys = sectionKeys,
                                        selectedIndices = selectedKeyIndices
                                    )
                                }
                                val added = audioLibrary.enqueueGeneration(requests)
                                selectedChaptersByBook = emptyMap()
                                selectedKeyIndices = emptySet()
                                onQueued(added, mod.initials)
                            },
                            enabled = totalSelectedCount > 0
                        ) {
                            Text(
                                text = if (totalSelectedCount > 0) "Queue TTS ($totalSelectedCount)" else "Queue TTS",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        VerticalDivider()

        // Right Pane: Generation Queue
        Surface(
            modifier = Modifier.width(300.dp).fillMaxHeight(),
            tonalElevation = 1.dp
        ) {
            GenerationQueuePanel(
                audioLibrary = audioLibrary,
                audioPlayer = audioPlayer
            )
        }
    }
}

@Composable
private fun GenerationQueuePanel(
    audioLibrary: TtsAudioLibrary,
    audioPlayer: AudioBiblePlayer
) {
    val queueItems = audioLibrary.queueItems
    val hasActive = queueItems.any {
        it.status == TtsGenerationStatus.PENDING || it.status == TtsGenerationStatus.GENERATING
    }
    val hasRetryable = queueItems.any {
        it.status == TtsGenerationStatus.FAILED || it.status == TtsGenerationStatus.CANCELLED
    }
    val hasFinished = queueItems.any {
        it.status == TtsGenerationStatus.COMPLETED ||
            it.status == TtsGenerationStatus.FAILED ||
            it.status == TtsGenerationStatus.CANCELLED
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Generation Queue (${queueItems.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
        }

        audioLibrary.activeQueueProgress?.let { progress ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        text = progress,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        if (hasActive || hasRetryable || hasFinished) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (hasActive) {
                    OutlinedButton(
                        onClick = { audioLibrary.cancelAllPendingAndActive() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("Cancel All", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (hasRetryable) {
                    OutlinedButton(
                        onClick = { audioLibrary.retryFailedQueueItems() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("Retry", fontSize = 11.sp)
                    }
                }
                if (hasFinished) {
                    TextButton(
                        onClick = { audioLibrary.clearFinishedQueueItems() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("Clear Done", fontSize = 11.sp)
                    }
                }
            }
        }

        if (queueItems.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Queue is empty.\nSelect chapters and click \"Queue TTS\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val queueListState = rememberLazyListState()
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(
                    state = queueListState,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize().padding(end = 10.dp)
                ) {
                    items(queueItems, key = { it.queueId }) { item ->
                        QueueItemCard(
                            item = item,
                            onCancel = { audioLibrary.cancelQueueItem(item.queueId) },
                            onPlayCompleted = {
                                val entry = audioLibrary.entries.firstOrNull { it.id == item.entryId }
                                if (entry != null) {
                                    audioLibrary.playEntry(entry, audioPlayer)
                                }
                            }
                        )
                    }
                }
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(queueListState),
                    style = defaultScrollbarStyle(),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                )
            }
        }
    }
}

@Composable
private fun QueueItemCard(
    item: TtsGenerationQueueItem,
    onCancel: () -> Unit,
    onPlayCompleted: () -> Unit
) {
    val bgColor = when (item.status) {
        TtsGenerationStatus.GENERATING -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        TtsGenerationStatus.COMPLETED -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
        TtsGenerationStatus.FAILED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.surface
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bgColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (item.status) {
                TtsGenerationStatus.GENERATING -> CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
                TtsGenerationStatus.PENDING -> Text("⏳", fontSize = 13.sp)
                TtsGenerationStatus.COMPLETED -> Text("✓", color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.Bold)
                TtsGenerationStatus.FAILED -> Text("✕", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                TtsGenerationStatus.CANCELLED -> Text("⊘", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayTitle,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(item.moduleInitials)
                        append(" • ")
                        append(
                            when (item.status) {
                                TtsGenerationStatus.PENDING -> "Pending"
                                TtsGenerationStatus.GENERATING -> "Generating..."
                                TtsGenerationStatus.COMPLETED -> "Ready"
                                TtsGenerationStatus.FAILED -> item.errorMessage ?: "Failed"
                                TtsGenerationStatus.CANCELLED -> "Cancelled"
                            }
                        )
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 10.sp,
                    color = if (item.status == TtsGenerationStatus.FAILED) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (item.status == TtsGenerationStatus.PENDING || item.status == TtsGenerationStatus.GENERATING) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.size(24.dp)
                ) {
                    Text("✕", fontSize = 11.sp)
                }
            } else if (item.status == TtsGenerationStatus.COMPLETED) {
                IconButton(
                    onClick = onPlayCompleted,
                    modifier = Modifier.size(26.dp)
                ) {
                    Text("▶", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GeneratedAudioLibrarySection(
    moduleSummaries: List<GeneratedModuleSummary>,
    audioLibrary: TtsAudioLibrary,
    audioPlayer: AudioBiblePlayer,
    onRequestDelete: (List<GeneratedAudioEntry>, String?) -> Unit,
    onRequestExport: (List<GeneratedAudioEntry>) -> Unit,
    onGoToGenerate: () -> Unit
) {
    var moduleSearchQuery by remember { mutableStateOf("") }
    var selectedModuleInitials by remember { mutableStateOf<String?>(null) }
    var trackSearchQuery by remember { mutableStateOf("") }
    var selectedEntryIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    val filteredSummaries by remember(moduleSummaries, moduleSearchQuery) {
        derivedStateOf {
            val q = moduleSearchQuery.trim()
            if (q.isEmpty()) moduleSummaries
            else moduleSummaries.filter {
                it.moduleName.contains(q, ignoreCase = true) ||
                    it.moduleInitials.contains(q, ignoreCase = true)
            }
        }
    }

    LaunchedEffect(moduleSummaries, filteredSummaries) {
        if (selectedModuleInitials == null ||
            moduleSummaries.none { it.moduleInitials.equals(selectedModuleInitials, ignoreCase = true) }
        ) {
            selectedModuleInitials = filteredSummaries.firstOrNull()?.moduleInitials
                ?: moduleSummaries.firstOrNull()?.moduleInitials
        }
    }

    val selectedSummary = moduleSummaries.firstOrNull {
        it.moduleInitials.equals(selectedModuleInitials, ignoreCase = true)
    } ?: filteredSummaries.firstOrNull()

    // Prune deleted IDs from selection
    LaunchedEffect(audioLibrary.entries.size) {
        val validIds = audioLibrary.entries.mapTo(HashSet()) { it.id }
        val cleaned = selectedEntryIds.filterTo(HashSet()) { it in validIds }
        if (cleaned != selectedEntryIds) {
            selectedEntryIds = cleaned
        }
    }

    if (moduleSummaries.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(24.dp)
            ) {
                Text(
                    text = "No TTS Generated Audio Yet",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Queue chapters from any installed module to generate offline MP3 audio files.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = onGoToGenerate) {
                    Text("Queue Chapters to Generate Audio", fontWeight = FontWeight.SemiBold)
                }
            }
        }
        return
    }

    Row(modifier = Modifier.fillMaxSize()) {
        // Left Pane: Modules that have Generated TTS Audio
        Surface(
            modifier = Modifier.width(330.dp).fillMaxHeight(),
            tonalElevation = 1.dp
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Modules with Generated Audio (${moduleSummaries.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )

                OutlinedTextField(
                    value = moduleSearchQuery,
                    onValueChange = { moduleSearchQuery = it },
                    placeholder = { Text("Filter generated modules...", fontSize = 12.sp) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    trailingIcon = if (moduleSearchQuery.isNotEmpty()) {
                        {
                            TextButton(
                                onClick = { moduleSearchQuery = "" },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(24.dp)
                            ) { Text("✕", fontSize = 11.sp) }
                        }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )

                val modListState = rememberLazyListState()
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    LazyColumn(
                        state = modListState,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize().padding(end = 10.dp)
                    ) {
                        items(filteredSummaries, key = { it.moduleInitials }) { summary ->
                            val isSelected = selectedSummary?.moduleInitials.equals(summary.moduleInitials, ignoreCase = true)
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surface,
                                border = BorderStroke(
                                    if (isSelected) 1.5.dp else 1.dp,
                                    if (isSelected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        selectedModuleInitials = summary.moduleInitials
                                        trackSearchQuery = ""
                                    }
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = summary.moduleInitials,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.primary
                                        )
                                        if (!summary.isInstalled) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.errorContainer
                                            ) {
                                                Text(
                                                    text = "Not installed",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontSize = 10.sp,
                                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }

                                    Text(
                                        text = summary.moduleName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )

                                    Text(
                                        text = "${summary.entries.size} ${if (summary.entries.size == 1) "file" else "files"} • ${formatDurationSummary(summary.totalDurationMs)} • ${formatByteSize(summary.totalSizeBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )

                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedButton(
                                            onClick = { audioLibrary.playEntries(summary.entries, 0, audioPlayer) },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                            modifier = Modifier.height(28.dp)
                                        ) {
                                            Text("▶ Play All", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        }

                                        OutlinedButton(
                                            onClick = { onRequestExport(summary.entries) },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                            modifier = Modifier.height(28.dp)
                                        ) {
                                            Text("💾 Export", fontSize = 11.sp)
                                        }

                                        OutlinedButton(
                                            onClick = {
                                                onRequestDelete(
                                                    summary.entries,
                                                    "Delete All Generated Audio for ${summary.moduleInitials}?"
                                                )
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.height(28.dp)
                                        ) {
                                            Text("🗑", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(modListState),
                        style = defaultScrollbarStyle(),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                    )
                }
            }
        }

        VerticalDivider()

        // Right Pane: Chapters / Files for Selected Generated Module
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (selectedSummary == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Select a module on the left to manage its generated audio.")
                }
            } else {
                val visibleEntries by remember(selectedSummary, trackSearchQuery) {
                    derivedStateOf {
                        val q = trackSearchQuery.trim()
                        if (q.isEmpty()) selectedSummary.entries
                        else selectedSummary.entries.filter {
                            it.displayTitle.contains(q, ignoreCase = true) ||
                                it.relativeFileName.contains(q, ignoreCase = true) ||
                                it.voiceName.contains(q, ignoreCase = true)
                        }
                    }
                }

                val selectedModuleEntries = remember(selectedSummary, selectedEntryIds) {
                    selectedSummary.entries.filter { it.id in selectedEntryIds }
                }
                val allVisibleChecked = visibleEntries.isNotEmpty() && visibleEntries.all { it.id in selectedEntryIds }

                // Module Action Header
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${selectedSummary.moduleName} (${selectedSummary.moduleInitials})",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${selectedSummary.entries.size} files • ${formatDurationSummary(selectedSummary.totalDurationMs)} • ${formatByteSize(selectedSummary.totalSizeBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Button(
                                onClick = { audioLibrary.playEntries(visibleEntries, 0, audioPlayer) },
                                enabled = visibleEntries.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("▶ Play All", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }

                            OutlinedButton(
                                onClick = { audioLibrary.enqueueEntries(visibleEntries, audioPlayer) },
                                enabled = visibleEntries.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("+ Queue All", fontSize = 12.sp)
                            }

                            val exportTargets = if (selectedModuleEntries.isNotEmpty()) selectedModuleEntries else visibleEntries
                            OutlinedButton(
                                onClick = { onRequestExport(exportTargets) },
                                enabled = exportTargets.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = if (selectedModuleEntries.isNotEmpty()) {
                                        "💾 Export Selected (${selectedModuleEntries.size})"
                                    } else {
                                        "💾 Export Module (${visibleEntries.size})"
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    onRequestDelete(selectedModuleEntries, null)
                                },
                                enabled = selectedModuleEntries.isNotEmpty(),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    if (selectedModuleEntries.isNotEmpty()) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = if (selectedModuleEntries.isEmpty()) "🗑 Delete Selected" else "🗑 Delete (${selectedModuleEntries.size})",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = trackSearchQuery,
                            onValueChange = { trackSearchQuery = it },
                            placeholder = { Text("Search generated chapters or files...", fontSize = 12.sp) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            trailingIcon = if (trackSearchQuery.isNotEmpty()) {
                                {
                                    TextButton(
                                        onClick = { trackSearchQuery = "" },
                                        contentPadding = PaddingValues(0.dp),
                                        modifier = Modifier.size(24.dp)
                                    ) { Text("✕", fontSize = 11.sp) }
                                }
                            } else null,
                            modifier = Modifier.weight(1f)
                        )

                        OutlinedButton(
                            onClick = {
                                selectedEntryIds = if (allVisibleChecked) {
                                    selectedEntryIds - visibleEntries.map { it.id }.toSet()
                                } else {
                                    selectedEntryIds + visibleEntries.map { it.id }
                                }
                            },
                            enabled = visibleEntries.isNotEmpty()
                        ) {
                            Text(if (allVisibleChecked) "Deselect All" else "Select All", fontSize = 12.sp)
                        }

                        if (selectedEntryIds.isNotEmpty()) {
                            TextButton(onClick = { selectedEntryIds = emptySet() }) {
                                Text("Clear (${selectedEntryIds.size})", fontSize = 12.sp)
                            }
                        }
                    }
                }

                // Entries List
                val entriesListState = rememberLazyListState()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    LazyColumn(
                        state = entriesListState,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize().padding(end = 10.dp)
                    ) {
                        itemsIndexed(visibleEntries, key = { _, e -> e.id }) { idx, entry ->
                            val track = remember(entry) { audioLibrary.toAudioTrack(entry) }
                            val isActiveTrack = audioPlayer.isTrackActive(track.title)
                            val isPlayingTrack = audioPlayer.isActivelyPlaying(track.title)
                            val isChecked = entry.id in selectedEntryIds

                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = when {
                                    isActiveTrack -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                                    isChecked -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                                    else -> MaterialTheme.colorScheme.surface
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (isActiveTrack) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Checkbox(
                                        checked = isChecked,
                                        onCheckedChange = { checked ->
                                            selectedEntryIds = if (checked) selectedEntryIds + entry.id else selectedEntryIds - entry.id
                                        },
                                        modifier = Modifier.size(24.dp)
                                    )

                                    Text(
                                        text = "${idx + 1}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.width(28.dp)
                                    )

                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = entry.displayTitle,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (isActiveTrack) {
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = MaterialTheme.colorScheme.primary
                                                ) {
                                                    Text(
                                                        text = if (isPlayingTrack) "Playing" else "Paused",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontSize = 10.sp,
                                                        color = MaterialTheme.colorScheme.onPrimary,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = "${entry.voiceName} • ${formatDurationSummary(entry.durationMs)} • ${formatByteSize(entry.fileSizeBytes)} • ${entry.relativeFileName}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(
                                            onClick = { audioLibrary.playEntry(entry, audioPlayer) },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(30.dp)
                                        ) {
                                            Text(
                                                text = if (isPlayingTrack) "⏸ Pause" else "▶ Play",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }

                                        OutlinedButton(
                                            onClick = { audioLibrary.enqueueEntry(entry, audioPlayer) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            modifier = Modifier.height(30.dp)
                                        ) {
                                            Text("+ Queue", fontSize = 11.sp)
                                        }

                                        IconButton(
                                            onClick = { onRequestDelete(listOf(entry), null) },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Text("🗑", fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(entriesListState),
                        style = defaultScrollbarStyle(),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                    )
                }
            }
        }
    }
}

@Composable
private fun TtsAudioExportDialog(
    entriesToExport: List<GeneratedAudioEntry>,
    audioLibrary: TtsAudioLibrary,
    onExportSuccess: (org.bible.reading.tts.AudioExportResult) -> Unit,
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    var destinationPath by remember { mutableStateOf("") }
    var organizeByModule by remember { mutableStateOf(true) }
    var overwriteExisting by remember { mutableStateOf(true) }
    var isExporting by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val totalBytes = remember(entriesToExport) { entriesToExport.sumOf { it.fileSizeBytes } }

    AlertDialog(
        onDismissRequest = { if (!isExporting) onDismiss() },
        title = {
            Text(
                text = "Export Generated TTS Audio (${entriesToExport.size} ${if (entriesToExport.size == 1) "file" else "files"})",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier.widthIn(min = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Copy ${entriesToExport.size} MP3 file(s) (${formatByteSize(totalBytes)}) to a USB drive or external folder.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = destinationPath,
                        onValueChange = {
                            destinationPath = it
                            errorText = null
                        },
                        label = { Text("Destination Folder / USB Mount") },
                        placeholder = { Text("/media/usb/BibleAudio or D:\\BibleAudio") },
                        singleLine = true,
                        enabled = !isExporting,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            val initial = destinationPath.trim().takeIf { it.isNotEmpty() }?.let(::File)
                            TtsFileUtils.openDirectoryChooser(
                                title = "Select USB Drive or Export Folder",
                                initialDir = initial
                            ) { chosen ->
                                destinationPath = chosen.absolutePath
                                errorText = null
                            }
                        },
                        enabled = !isExporting
                    ) {
                        Text("Browse...")
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = !isExporting) { organizeByModule = !organizeByModule }
                        .padding(vertical = 2.dp)
                ) {
                    Checkbox(
                        checked = organizeByModule,
                        onCheckedChange = { if (!isExporting) organizeByModule = it },
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "Create subfolder per module (e.g. KJV/001_Genesis_001.mp3)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = !isExporting) { overwriteExisting = !overwriteExisting }
                        .padding(vertical = 2.dp)
                ) {
                    Checkbox(
                        checked = overwriteExisting,
                        onCheckedChange = { if (!isExporting) overwriteExisting = it },
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "Overwrite existing MP3 files with the same name",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                errorText?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (isExporting) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("Exporting MP3 files...", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = destinationPath.trim()
                    if (trimmed.isEmpty()) {
                        errorText = "Please enter or browse to a destination folder."
                        return@Button
                    }
                    isExporting = true
                    errorText = null
                    coroutineScope.launch {
                        val res = audioLibrary.exportEntries(
                            entriesToExport = entriesToExport,
                            targetDirectory = File(trimmed),
                            organizeByModuleFolder = organizeByModule,
                            overwrite = overwriteExisting
                        )
                        isExporting = false
                        if (res.exportedCount > 0) {
                            onExportSuccess(res)
                            onDismiss()
                        } else {
                            errorText = res.errorMessages.firstOrNull() ?: "Export failed."
                        }
                    }
                },
                enabled = !isExporting && destinationPath.isNotBlank()
            ) {
                Text("Export MP3 Files")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                enabled = !isExporting
            ) {
                Text("Cancel")
            }
        }
    )
}
