package org.bible.reading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bible.reading.dto.Reading
import org.bible.reading.jsword.ChapterPassage
import org.bible.reading.jsword.ModuleBook
import org.bible.reading.jsword.RichParagraph
import org.bible.reading.jsword.RichTextSpan
import org.bible.reading.jsword.SwordManager
import org.bible.reading.notes.NotesRepository
import org.bible.reading.notes.ui.NotesPanel
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.audio.model.AudioTrack
import org.bible.reading.audio.service.AudioBibleService
import org.bible.reading.tts.TtsService
import org.bible.reading.tts.TtsTextCleaner
import org.bible.reading.tts.ui.TtsFileUtils
import org.crosswire.jsword.book.Book
import org.crosswire.jsword.book.BookCategory
import org.crosswire.jsword.book.basic.AbstractPassageBook
import org.crosswire.jsword.book.sword.SwordBookMetaData
import org.crosswire.jsword.passage.Key
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlin.time.Duration.Companion.milliseconds

private val SAFE_EXPORT_FILENAME_REGEX = Regex("[^a-zA-Z0-9.-]")
private val QUICK_REF_REGEX = Regex("""^([1-3]?\s*[A-Za-z]+(?:\s+[A-Za-z]+)?)\s*(\d+)?(?::(\d+))?""")
private val WHITESPACE_COLLAPSE_REGEX = Regex("""\s+""")

enum class ModuleCategoryTab(val displayName: String, val category: BookCategory?) {
    ALL("All Modules", null),
    BIBLES("Bibles", BookCategory.BIBLE),
    COMMENTARIES("Commentaries", BookCategory.COMMENTARY),
    GENERAL_BOOKS("General Books", BookCategory.GENERAL_BOOK),
    DICTIONARIES("Dictionaries", BookCategory.DICTIONARY),
    DEVOTIONALS("Devotionals", BookCategory.DAILY_DEVOTIONS)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FurtherStudyView(
    manager: SwordManager,
    ttsService: TtsService,
    audioPlayer: AudioBiblePlayer,
    audioService: AudioBibleService? = null,
    sessionState: SessionReadingState? = null,
    notesRepository: NotesRepository = remember { NotesRepository(manager.appDir) },
    onOpenDownload: () -> Unit,
    onOpenTtsSettings: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()

    val installedModulesRevision = manager.installedModulesRevision
    val installedBooksSnapshot by remember(manager, installedModulesRevision) {
        derivedStateOf { manager.installedBooks.toList() }
    }
    val installedBooksKey = remember(installedBooksSnapshot, installedModulesRevision) {
        installedModulesRevision to installedBooksSnapshot.map {
            "${it.initials}|${it.name}|${it.bookCategory.name}"
        }
    }

    // Category filter for module selector
    var categoryTab by remember {
        mutableStateOf(
            sessionState?.furtherStudyCategoryTabName?.let { name ->
                ModuleCategoryTab.entries.firstOrNull { it.name == name }
            } ?: ModuleCategoryTab.ALL
        )
    }
    LaunchedEffect(categoryTab) {
        sessionState?.furtherStudyCategoryTabName = categoryTab.name
    }

    // Selected primary module
    val hasPendingUninstallOnMount =
        (sessionState?.furtherStudyLastHandledUninstallRevision ?: manager.moduleUninstallRevision) < manager.moduleUninstallRevision
    var selectedModule by remember(manager) {
        mutableStateOf<Book?>(
            manager.pendingStudyModule
                ?: if (hasPendingUninstallOnMount) {
                    resolveFurtherStudyFallbackModule(manager, installedBooksSnapshot)
                } else {
                    sessionState?.furtherStudySelectedModuleInitials?.let { init ->
                        installedBooksSnapshot.firstOrNull { it.initials.equals(init, ignoreCase = true) }
                    } ?: resolveFurtherStudyFallbackModule(manager, installedBooksSnapshot)
                }
        )
    }
    var localHandledUninstallRevision by remember(manager) {
        mutableStateOf(sessionState?.furtherStudyLastHandledUninstallRevision ?: manager.moduleUninstallRevision)
    }
    LaunchedEffect(selectedModule) {
        sessionState?.furtherStudySelectedModuleInitials = selectedModule?.initials
    }

    // Honor external requests to open a specific module (e.g. from ImportQueueDialog)
    LaunchedEffect(manager.pendingStudyModule) {
        val target = manager.pendingStudyModule ?: return@LaunchedEffect
        selectedModule = target
        sessionState?.furtherStudySelectedModuleInitials = target.initials
        if (target.bookCategory == BookCategory.GENERAL_BOOK) {
            categoryTab = ModuleCategoryTab.GENERAL_BOOKS
        }
        manager.pendingStudyModule = null
    }

    // Module info dialog state
    var showModuleInfoDialog by remember { mutableStateOf(false) }

    // Parallel comparison mode state
    var isParallelMode by remember { mutableStateOf(sessionState?.furtherStudyIsParallelMode ?: false) }
    LaunchedEffect(isParallelMode) {
        sessionState?.furtherStudyIsParallelMode = isParallelMode
    }
    var secondaryModule by remember(manager) {
        mutableStateOf<Book?>(
            sessionState?.furtherStudySecondaryModuleInitials?.let { init ->
                installedBooksSnapshot.firstOrNull { it.initials.equals(init, ignoreCase = true) }
            }
                ?: installedBooksSnapshot.firstOrNull { it.bookCategory == BookCategory.COMMENTARY }
                ?: installedBooksSnapshot.firstOrNull { !it.initials.equals(selectedModule?.initials, ignoreCase = true) }
        )
    }
    LaunchedEffect(secondaryModule) {
        sessionState?.furtherStudySecondaryModuleInitials = secondaryModule?.initials
    }

    // Keep selectedModule and secondaryModule synchronized when modules are installed or uninstalled
    LaunchedEffect(installedBooksKey, manager.moduleUninstallRevision) {
        val currentUninstallRevision = manager.moduleUninstallRevision
        val uninstallOccurred = currentUninstallRevision > localHandledUninstallRevision

        if (uninstallOccurred) {
            localHandledUninstallRevision = currentUninstallRevision
            sessionState?.furtherStudyLastHandledUninstallRevision = currentUninstallRevision
            if (manager.pendingStudyModule == null) {
                val fallback = resolveFurtherStudyFallbackModule(manager, installedBooksSnapshot)
                selectedModule = fallback
                sessionState?.furtherStudySelectedModuleInitials = fallback?.initials
                if (fallback != null && categoryTab != ModuleCategoryTab.ALL && categoryTab.category != fallback.bookCategory) {
                    categoryTab = ModuleCategoryTab.ALL
                }
            }
        } else {
            val current = selectedModule
            val matchingInstalled = current?.let { sel ->
                installedBooksSnapshot.firstOrNull { it.initials.equals(sel.initials, ignoreCase = true) }
            }
            if (current == null || matchingInstalled == null) {
                val fallback = sessionState?.furtherStudySelectedModuleInitials?.let { init ->
                    installedBooksSnapshot.firstOrNull { it.initials.equals(init, ignoreCase = true) }
                } ?: resolveFurtherStudyFallbackModule(manager, installedBooksSnapshot)
                selectedModule = fallback
                sessionState?.furtherStudySelectedModuleInitials = fallback?.initials
                if (fallback != null && categoryTab != ModuleCategoryTab.ALL && categoryTab.category != fallback.bookCategory) {
                    categoryTab = ModuleCategoryTab.ALL
                }
            } else if (matchingInstalled !== current && matchingInstalled != current) {
                selectedModule = matchingInstalled
            }
        }

        val currentSecondary = secondaryModule
        val matchingSecondary = currentSecondary?.let { sec ->
            installedBooksSnapshot.firstOrNull { it.initials.equals(sec.initials, ignoreCase = true) }
        }
        if (currentSecondary == null || matchingSecondary == null) {
            secondaryModule = installedBooksSnapshot.firstOrNull { it.bookCategory == BookCategory.COMMENTARY }
                ?: installedBooksSnapshot.firstOrNull { !it.initials.equals(selectedModule?.initials, ignoreCase = true) }
                ?: installedBooksSnapshot.firstOrNull()
            sessionState?.furtherStudySecondaryModuleInitials = secondaryModule?.initials
        } else if (matchingSecondary !== currentSecondary && matchingSecondary != currentSecondary) {
            secondaryModule = matchingSecondary
        }
    }

    // Notes panel toggle
    var isNotesMode by remember { mutableStateOf(sessionState?.furtherStudyIsNotesMode ?: false) }
    LaunchedEffect(isNotesMode) {
        sessionState?.furtherStudyIsNotesMode = isNotesMode
    }

    // Check if the current module is verse-based (commentaries/devotionals only if backed by a passage driver)
    val isVerseBasedModule = selectedModule?.bookCategory == BookCategory.BIBLE ||
            (selectedModule?.bookCategory == BookCategory.COMMENTARY && selectedModule is AbstractPassageBook) ||
            (selectedModule?.bookCategory == BookCategory.DAILY_DEVOTIONS && selectedModule is AbstractPassageBook)

    // Module TOC: list of books with populated content for verse-based modules.
    // Recomputed whenever the selected module changes.
    var moduleBooks by remember(selectedModule) {
        mutableStateOf<List<ModuleBook>>(emptyList())
    }
    var isLoadingModuleBooks by remember(selectedModule) {
        mutableStateOf(selectedModule != null && isVerseBasedModule)
    }
    // Verse-based navigation state: index into moduleBooks + chapter number.
    var currentBookIndex by remember(selectedModule) { mutableStateOf(0) }
    var currentChapter by remember(selectedModule) { mutableStateOf(1) }
    var selectedVerseFilter by remember(selectedModule) { mutableStateOf(0) } // 0 means all verses

    LaunchedEffect(selectedModule) {
        val mod = selectedModule
        if (mod != null && isVerseBasedModule) {
            isLoadingModuleBooks = true
            val loadedBooks = withContext(Dispatchers.IO) {
                manager.getModuleBooks(mod)
            }
            val savedPos = sessionState?.getModulePosition(mod.initials)
            val restoredBookIdx = savedPos?.bookOsis?.let { osis ->
                loadedBooks.indexOfFirst { it.bibleBook.osis == osis }.takeIf { it >= 0 }
            } ?: 0
            val mb = loadedBooks.getOrNull(restoredBookIdx)
            val restoredChapter = if (mb != null && savedPos != null && savedPos.chapter in mb.chapters) {
                savedPos.chapter
            } else {
                mb?.chapters?.firstOrNull() ?: 1
            }
            currentBookIndex = restoredBookIdx
            currentChapter = restoredChapter
            selectedVerseFilter = savedPos?.selectedVerseFilter ?: 0
            moduleBooks = loadedBooks
            isLoadingModuleBooks = false
        } else {
            isLoadingModuleBooks = false
            moduleBooks = emptyList()
        }
    }

    val currentModuleBook: ModuleBook? = moduleBooks.getOrNull(currentBookIndex)

    // Snap currentChapter to a populated chapter whenever the book changes
    LaunchedEffect(currentModuleBook) {
        val mb = currentModuleBook ?: return@LaunchedEffect
        if (currentChapter !in mb.chapters) {
            currentChapter = mb.chapters.firstOrNull() ?: 1
        }
    }

    // Persist current verse-based position in session once module TOC is loaded
    LaunchedEffect(selectedModule, currentModuleBook, currentChapter, selectedVerseFilter, isLoadingModuleBooks) {
        val mod = selectedModule ?: return@LaunchedEffect
        val mb = currentModuleBook ?: return@LaunchedEffect
        if (!isLoadingModuleBooks && isVerseBasedModule) {
            sessionState?.saveVersePosition(
                moduleInitials = mod.initials,
                bookOsis = mb.bibleBook.osis,
                chapter = currentChapter,
                verseFilter = selectedVerseFilter
            )
        }
    }

    // Quick reference jump
    var quickRefInput by remember { mutableStateOf("") }
    var quickRefError by remember { mutableStateOf<String?>(null) }

    // General Book navigation state (for tree/key-based books)
    var genBookKeys by remember(selectedModule) {
        mutableStateOf<List<Key>>(emptyList())
    }
    var isLoadingGenBookKeys by remember(selectedModule) {
        mutableStateOf(selectedModule != null && !isVerseBasedModule)
    }
    var selectedKeyIndex by remember(selectedModule) { mutableStateOf(0) }
    var genBookSearchQuery by remember { mutableStateOf(sessionState?.furtherStudyGenBookSearchQuery ?: "") }
    LaunchedEffect(genBookSearchQuery) {
        sessionState?.furtherStudyGenBookSearchQuery = genBookSearchQuery
    }

    // Fetch keys when a non-verse-based module (General Book, Dictionary, Devotional, etc.) is selected
    LaunchedEffect(selectedModule) {
        val mod = selectedModule
        if (mod != null && !isVerseBasedModule) {
            isLoadingGenBookKeys = true
            val loadedKeys = withContext(Dispatchers.IO) { manager.getBookKeys(mod) }
            val savedPos = sessionState?.getModulePosition(mod.initials)
            val restoredIdx = when {
                savedPos == null -> 0
                savedPos.selectedKeyName != null -> {
                    val atSavedIndex = loadedKeys.getOrNull(savedPos.selectedKeyIndex)
                    if (atSavedIndex != null && atSavedIndex.name == savedPos.selectedKeyName) {
                        savedPos.selectedKeyIndex
                    } else {
                        loadedKeys.indexOfFirst { it.name == savedPos.selectedKeyName }
                            .takeIf { it >= 0 }
                            ?: savedPos.selectedKeyIndex.coerceIn(0, (loadedKeys.size - 1).coerceAtLeast(0))
                    }
                }
                loadedKeys.isNotEmpty() -> savedPos.selectedKeyIndex.coerceIn(0, loadedKeys.lastIndex)
                else -> 0
            }
            genBookKeys = loadedKeys
            selectedKeyIndex = restoredIdx
            isLoadingGenBookKeys = false
        } else {
            isLoadingGenBookKeys = false
            genBookKeys = emptyList()
        }
    }

    // Persist current general book / dictionary section in session once keys are loaded
    LaunchedEffect(selectedModule, selectedKeyIndex, genBookKeys, isLoadingGenBookKeys) {
        val mod = selectedModule ?: return@LaunchedEffect
        if (!isLoadingGenBookKeys && !isVerseBasedModule && genBookKeys.isNotEmpty()) {
            val clamped = selectedKeyIndex.coerceIn(0, genBookKeys.lastIndex)
            sessionState?.saveGenBookPosition(
                moduleInitials = mod.initials,
                keyIndex = clamped,
                keyName = genBookKeys.getOrNull(clamped)?.name
            )
        }
    }

    // Content font size zoom
    var fontSizeSp by remember { mutableStateOf(sessionState?.furtherStudyFontSizeSp ?: 16) }
    LaunchedEffect(fontSizeSp) {
        sessionState?.furtherStudyFontSizeSp = fontSizeSp
    }

    // Listen mode selection (Audio Bible vs Text to Speech) when a Bible module and audio Bible are available
    var listenMode by remember {
        mutableStateOf(sessionState?.furtherStudyListenMode ?: BibleChapterListenMode.TEXT_TO_SPEECH)
    }
    LaunchedEffect(listenMode) {
        sessionState?.furtherStudyListenMode = listenMode
    }

    // Copy to clipboard notification
    var copyNotification by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copyNotification) {
        if (copyNotification != null) {
            kotlinx.coroutines.delay(2500.milliseconds)
            copyNotification = null
        }
    }

    // Navigation helpers operating on moduleBooks list
    fun stepToPrevChapter() {
        val mb = currentModuleBook ?: return
        val chIdx = mb.chapters.indexOf(currentChapter)
        if (chIdx > 0) {
            currentChapter = mb.chapters[chIdx - 1]
        } else if (currentBookIndex > 0) {
            currentBookIndex -= 1
            currentChapter = moduleBooks.getOrNull(currentBookIndex)?.chapters?.lastOrNull() ?: 1
        }
        selectedVerseFilter = 0
    }

    fun stepToNextChapter() {
        val mb = currentModuleBook ?: return
        val chIdx = mb.chapters.indexOf(currentChapter)
        if (chIdx >= 0 && chIdx < mb.chapters.lastIndex) {
            currentChapter = mb.chapters[chIdx + 1]
        } else if (chIdx < 0 && mb.chapters.any { it > currentChapter }) {
            currentChapter = mb.chapters.first { it > currentChapter }
        } else if (currentBookIndex < moduleBooks.lastIndex) {
            currentBookIndex += 1
            currentChapter = moduleBooks.getOrNull(currentBookIndex)?.chapters?.firstOrNull() ?: 1
        }
        selectedVerseFilter = 0
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(modifier = Modifier.fillMaxSize()) {

            // Header Bar for Further Study View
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
                    // Title and Downloader Action Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = "Further Study",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer
                                ) {
                                    Text(
                                        text = "${installedBooksSnapshot.size} Modules Installed",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            Text(
                                text = "View, compare, and study Sword modules (Bibles, Commentaries, Dictionaries, General Books)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Import queue status notification placed to the left of Module Info
                            if (manager.isImportServiceInitialized) {
                                ImportQueueStatusChip(manager.importService)
                            }

                            // Module Info button
                            if (selectedModule != null) {
                                OutlinedButton(
                                    onClick = { showModuleInfoDialog = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(36.dp)
                                ) {
                                    Text("ℹ Module Info", fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    // Category Filter Chips
                    val showListenModeSelector = isAudioBibleAvailableForModule(selectedModule, audioService) ||
                        (isParallelMode && isAudioBibleAvailableForModule(secondaryModule, audioService))
                    val categoryCounts = remember(installedBooksKey) {
                        val counts = HashMap<BookCategory, Int>(8)
                        for (book in installedBooksSnapshot) {
                            val cat = book.bookCategory
                            counts[cat] = (counts[cat] ?: 0) + 1
                        }
                        counts
                    }
                    val totalInstalledCount = installedBooksSnapshot.size

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FlowRow(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ModuleCategoryTab.entries.forEach { tab ->
                                val count = when (tab) {
                                    ModuleCategoryTab.ALL -> totalInstalledCount
                                    else -> categoryCounts[tab.category] ?: 0
                                }
                                FilterChip(
                                    selected = categoryTab == tab,
                                    onClick = { categoryTab = tab },
                                    label = { Text("${tab.displayName} ($count)", fontSize = 12.sp) }
                                )
                            }
                        }

                        if (showListenModeSelector) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "Listen:",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                BibleChapterListenMode.entries.forEach { mode ->
                                    FilterChip(
                                        selected = listenMode == mode,
                                        onClick = { listenMode = mode },
                                        label = {
                                            val prefix = if (mode == BibleChapterListenMode.AUDIO_BIBLE) "🎧 " else "🔊 "
                                            Text("$prefix${mode.displayName}", fontSize = 12.sp)
                                        }
                                    )
                                }
                            }
                        }
                    }

                    // Module Selection & Navigation Controls Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Primary Module Dropdown
                        val filteredBooks = remember(installedBooksKey, categoryTab) {
                            when (categoryTab) {
                                ModuleCategoryTab.ALL -> installedBooksSnapshot
                                else -> installedBooksSnapshot.filter { it.bookCategory == categoryTab.category }
                            }
                        }

                        var moduleMenuExpanded by remember { mutableStateOf(false) }
                        var moduleCardWidthPx by remember { mutableStateOf(0) }
                        var moduleCardHeightPx by remember { mutableStateOf(0) }

                        Box(
                            modifier = Modifier
                                .weight(1.3f)
                                .onGloballyPositioned { coords ->
                                    moduleCardWidthPx = coords.size.width
                                    moduleCardHeightPx = coords.size.height
                                }
                        ) {
                            OutlinedCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { moduleMenuExpanded = true }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Module: ${selectedModule?.name ?: "None Selected"}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = "${selectedModule?.initials ?: ""} • ${selectedModule?.bookCategory?.name ?: ""}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text("▼", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                                }
                            }

                            FilterableModuleDropdownPopup(
                                expanded = moduleMenuExpanded,
                                books = filteredBooks,
                                booksRevision = installedBooksKey to categoryTab,
                                selectedBook = selectedModule,
                                anchorWidthPx = moduleCardWidthPx,
                                anchorHeightPx = moduleCardHeightPx,
                                manager = manager,
                                emptyCategoryMessage = "No modules found in this category",
                                onSelect = { book ->
                                    selectedModule = book
                                },
                                onDismissRequest = { moduleMenuExpanded = false }
                            )
                        }

                        // Parallel Mode Toggle (only for verse-based modules)
                        if (isVerseBasedModule) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Switch(
                                    checked = isParallelMode,
                                    onCheckedChange = { isParallelMode = it }
                                )
                                Text("Parallel Study", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            }

                            // Secondary Module Dropdown if Parallel Mode is active
                            if (isParallelMode) {
                                var secondaryMenuExpanded by remember { mutableStateOf(false) }
                                var secondaryCardWidthPx by remember { mutableStateOf(0) }
                                var secondaryCardHeightPx by remember { mutableStateOf(0) }
                                Box(
                                    modifier = Modifier
                                        .weight(1.3f)
                                        .onGloballyPositioned { coords ->
                                            secondaryCardWidthPx = coords.size.width
                                            secondaryCardHeightPx = coords.size.height
                                        }
                                ) {
                                    OutlinedCard(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { secondaryMenuExpanded = true }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "Parallel: ${secondaryModule?.name ?: "None"}",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1
                                                )
                                                Text(
                                                    text = "${secondaryModule?.initials ?: ""} • ${secondaryModule?.bookCategory?.name ?: ""}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Text("▼", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                                        }
                                    }

                                    FilterableModuleDropdownPopup(
                                        expanded = secondaryMenuExpanded,
                                        books = installedBooksSnapshot,
                                        booksRevision = installedBooksKey,
                                        selectedBook = secondaryModule,
                                        anchorWidthPx = secondaryCardWidthPx,
                                        anchorHeightPx = secondaryCardHeightPx,
                                        manager = manager,
                                        emptyCategoryMessage = "No modules installed",
                                        onSelect = { book ->
                                            secondaryModule = book
                                        },
                                        onDismissRequest = { secondaryMenuExpanded = false }
                                    )
                                }
                            }
                        }

                        // Notes Mode Toggle — available for all module types
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Switch(
                                checked = isNotesMode,
                                onCheckedChange = { isNotesMode = it }
                            )
                            Text("📝 Notes", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }

            // Sub-Navigation Bar: Passage Navigation or General Book TOC
            Surface(
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isVerseBasedModule) {
                    // Verse Navigation Bar — driven entirely by the module's own TOC
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Left: Book & Chapter Steppers & Quick Jump
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            val canStepPrev = currentBookIndex > 0 ||
                                (currentModuleBook?.chapters?.indexOf(currentChapter) ?: 0) > 0
                            val canStepNext = currentBookIndex < moduleBooks.lastIndex ||
                                (currentModuleBook?.let { mb ->
                                    val idx = mb.chapters.indexOf(currentChapter)
                                    (idx >= 0 && idx < mb.chapters.lastIndex) || currentChapter < (mb.chapters.lastOrNull() ?: mb.chapterCount)
                                } ?: false)
                            // Previous Chapter Button
                            OutlinedButton(
                                onClick = { stepToPrevChapter() },
                                enabled = canStepPrev,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("◀ Prev", fontSize = 12.sp)
                            }

                            // Book Selector — lists only the books the module actually has
                            if (moduleBooks.isNotEmpty()) {
                                var bookMenuExpanded by remember { mutableStateOf(false) }
                                Box {
                                    OutlinedButton(
                                        onClick = { bookMenuExpanded = true },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.height(34.dp)
                                    ) {
                                        Text(
                                            "${currentModuleBook?.displayName ?: "—"} ▼",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp
                                        )
                                    }

                                    DropdownMenu(
                                        expanded = bookMenuExpanded,
                                        onDismissRequest = { bookMenuExpanded = false }
                                    ) {
                                        moduleBooks.forEachIndexed { idx, mb ->
                                            DropdownMenuItem(
                                                text = {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        horizontalArrangement = Arrangement.SpaceBetween
                                                    ) {
                                                        Text(
                                                            text = mb.displayName,
                                                            fontWeight = if (idx == currentBookIndex) FontWeight.Bold else FontWeight.Normal
                                                        )
                                                        Spacer(Modifier.width(16.dp))
                                                        Text(
                                                            text = "${mb.chapters.size} ch",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    currentBookIndex = idx
                                                    currentChapter = mb.chapters.firstOrNull() ?: 1
                                                    selectedVerseFilter = 0
                                                    bookMenuExpanded = false
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            // Chapter Stepper
                            if (currentModuleBook != null) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedButton(
                                        onClick = { stepToPrevChapter() },
                                        enabled = canStepPrev,
                                        contentPadding = PaddingValues(0.dp),
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Text("-", fontWeight = FontWeight.Bold)
                                    }

                                    var chapterMenuExpanded by remember { mutableStateOf(false) }
                                    Box {
                                        TextButton(
                                            onClick = { chapterMenuExpanded = true },
                                            contentPadding = PaddingValues(horizontal = 8.dp),
                                            modifier = Modifier.height(34.dp)
                                        ) {
                                            Text("Ch $currentChapter", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                        }

                                        if (chapterMenuExpanded) {
                                            val density = LocalDensity.current
                                            val chapterListState = rememberLazyListState()
                                            LaunchedEffect(chapterMenuExpanded, currentModuleBook, currentChapter) {
                                                val selectedIdx = currentModuleBook.chapters.indexOf(currentChapter)
                                                if (selectedIdx >= 0) {
                                                    chapterListState.scrollToItem((selectedIdx - 2).coerceAtLeast(0))
                                                }
                                            }
                                            Popup(
                                                alignment = Alignment.TopStart,
                                                offset = IntOffset(0, with(density) { 38.dp.roundToPx() }),
                                                onDismissRequest = { chapterMenuExpanded = false },
                                                properties = PopupProperties(focusable = true)
                                            ) {
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = MaterialTheme.colorScheme.surface,
                                                    tonalElevation = 3.dp,
                                                    shadowElevation = 8.dp,
                                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                                    modifier = Modifier
                                                        .width(170.dp)
                                                        .heightIn(max = 360.dp)
                                                ) {
                                                    Box {
                                                        LazyColumn(
                                                            state = chapterListState,
                                                            modifier = Modifier.padding(vertical = 4.dp)
                                                        ) {
                                                            items(currentModuleBook.chapters, key = { it }) { ch ->
                                                                val isSelected = ch == currentChapter
                                                                Row(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .background(
                                                                            if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                                                            else Color.Transparent
                                                                        )
                                                                        .clickable {
                                                                            currentChapter = ch
                                                                            selectedVerseFilter = 0
                                                                            chapterMenuExpanded = false
                                                                        }
                                                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                                                    verticalAlignment = Alignment.CenterVertically
                                                                ) {
                                                                    Text(
                                                                        text = "Chapter $ch",
                                                                        style = MaterialTheme.typography.bodyMedium,
                                                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                                                        else MaterialTheme.colorScheme.onSurface
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        VerticalScrollbar(
                                                            adapter = rememberScrollbarAdapter(chapterListState),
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

                                    OutlinedButton(
                                        onClick = { stepToNextChapter() },
                                        enabled = canStepNext,
                                        contentPadding = PaddingValues(0.dp),
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Text("+", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }

                            // Next Chapter Button
                            OutlinedButton(
                                onClick = { stepToNextChapter() },
                                enabled = canStepNext,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Next ▶", fontSize = 12.sp)
                            }
                        }

                        // Right: Quick Reference Search Box (e.g. Rom 8:28, John 3:16)
                        val navigateToQuickRef = {
                            if (quickRefInput.isNotBlank()) {
                                val result = parseQuickReference(quickRefInput.trim(), moduleBooks)
                                if (result != null) {
                                    currentBookIndex = result.first
                                    currentChapter = result.second
                                    selectedVerseFilter = result.third
                                    quickRefError = null
                                } else {
                                    quickRefError = "Could not parse reference '${quickRefInput.trim()}'"
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = quickRefInput,
                                onValueChange = {
                                    quickRefInput = it
                                    quickRefError = null
                                },
                                placeholder = {
                                    Text(
                                        text = "Jump to ref: e.g. Rom 8:28, John 3",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = { navigateToQuickRef() },
                                    onDone = { navigateToQuickRef() }
                                ),
                                modifier = Modifier
                                    .width(260.dp)
                                    .onPreviewKeyEvent { keyEvent ->
                                        if (keyEvent.key == ComposeKey.Enter || keyEvent.key == ComposeKey.NumPadEnter) {
                                            if (keyEvent.type == KeyEventType.KeyDown) {
                                                navigateToQuickRef()
                                            }
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                textStyle = MaterialTheme.typography.bodySmall
                            )

                            Button(
                                onClick = navigateToQuickRef,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Go", fontSize = 12.sp)
                            }

                            // Font size controls
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = { if (fontSizeSp > 12) fontSizeSp -= 2 },
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Text("A-", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                                TextButton(
                                    onClick = { if (fontSizeSp < 32) fontSizeSp += 2 },
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Text("A+", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                } else {
                    // General Book / Dictionary Table of Contents Navigation Bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (selectedKeyIndex > 0) {
                                        selectedKeyIndex -= 1
                                    }
                                },
                                enabled = selectedKeyIndex > 0,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("◀ Prev Section", fontSize = 12.sp)
                            }

                            // Section Dropdown Picker
                            var sectionMenuExpanded by remember { mutableStateOf(false) }
                            val currentKeyName = genBookKeys.getOrNull(selectedKeyIndex)?.name ?: "Select Section"

                            Box {
                                OutlinedButton(
                                    onClick = { sectionMenuExpanded = true },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    modifier = Modifier.height(34.dp)
                                ) {
                                    Text(
                                        text = "$currentKeyName ▼",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 360.dp)
                                    )
                                }

                                if (sectionMenuExpanded) {
                                    val density = LocalDensity.current
                                    val sectionListState = rememberLazyListState()
                                    val hasTreeHierarchy = remember(genBookKeys) { genBookKeys.any { keyTreeDepth(it) > 0 } }
                                    val filteredEntries = remember(genBookKeys, genBookSearchQuery) {
                                        filterIndexedSections(genBookKeys, genBookSearchQuery) { it.name }
                                    }
                                    val selectFirstFilteredSection = {
                                        val firstMatch = filteredEntries.firstOrNull()
                                        if (firstMatch != null) {
                                            selectedKeyIndex = firstMatch.index
                                            sectionMenuExpanded = false
                                        }
                                    }

                                    Popup(
                                        alignment = Alignment.TopStart,
                                        offset = IntOffset(0, with(density) { 38.dp.roundToPx() }),
                                        onDismissRequest = { sectionMenuExpanded = false },
                                        properties = PopupProperties(focusable = true)
                                    ) {
                                        LaunchedEffect(genBookSearchQuery) {
                                            withFrameNanos {}
                                            if (filteredEntries.isNotEmpty()) {
                                                if (genBookSearchQuery.isBlank()) {
                                                    val targetIdx = selectedKeyIndex.coerceIn(0, filteredEntries.lastIndex)
                                                    sectionListState.scrollToItem((targetIdx - 3).coerceAtLeast(0))
                                                } else {
                                                    sectionListState.scrollToItem(0)
                                                }
                                            }
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surface,
                                            tonalElevation = 3.dp,
                                            shadowElevation = 8.dp,
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                            modifier = Modifier
                                                .width(if (hasTreeHierarchy) 440.dp else 380.dp)
                                                .heightIn(max = 460.dp)
                                        ) {
                                            Column {
                                                OutlinedTextField(
                                                    value = genBookSearchQuery,
                                                    onValueChange = { genBookSearchQuery = it },
                                                    placeholder = { Text("Filter sections...", fontSize = 12.sp) },
                                                    trailingIcon = if (genBookSearchQuery.isNotEmpty()) {
                                                        {
                                                            TextButton(
                                                                onClick = { genBookSearchQuery = "" },
                                                                contentPadding = PaddingValues(0.dp),
                                                                modifier = Modifier.size(28.dp)
                                                            ) {
                                                                Text("✕", fontSize = 12.sp)
                                                            }
                                                        }
                                                    } else null,
                                                    singleLine = true,
                                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                                    keyboardActions = KeyboardActions(
                                                        onGo = { selectFirstFilteredSection() },
                                                        onDone = { selectFirstFilteredSection() }
                                                    ),
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                                        .onPreviewKeyEvent { keyEvent ->
                                                            if (keyEvent.key == ComposeKey.Enter || keyEvent.key == ComposeKey.NumPadEnter) {
                                                                if (keyEvent.type == KeyEventType.KeyDown) {
                                                                    selectFirstFilteredSection()
                                                                }
                                                                true
                                                            } else {
                                                                false
                                                            }
                                                        }
                                                )

                                                val countText = if (genBookSearchQuery.isBlank()) {
                                                    "${genBookKeys.size} sections"
                                                } else {
                                                    "${filteredEntries.size} of ${genBookKeys.size} sections"
                                                }
                                                Text(
                                                    text = countText,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                                                )
                                                HorizontalDivider(
                                                    thickness = 0.5.dp,
                                                    color = MaterialTheme.colorScheme.outlineVariant
                                                )

                                                if (filteredEntries.isEmpty()) {
                                                    Text(
                                                        text = "No matching sections",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(16.dp)
                                                    )
                                                } else {
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .heightIn(max = 360.dp)
                                                    ) {
                                                        LazyColumn(
                                                            state = sectionListState,
                                                            modifier = Modifier
                                                                .fillMaxWidth()
                                                                .padding(end = 10.dp)
                                                        ) {
                                                            items(
                                                                items = filteredEntries,
                                                                key = { it.index }
                                                            ) { entry ->
                                                                val isSelected = entry.index == selectedKeyIndex
                                                                val depth = if (hasTreeHierarchy) keyTreeDepth(entry.value) else 0
                                                                val hasChildren = hasTreeHierarchy && try { entry.value.childCount > 0 } catch (_: Exception) { false }
                                                                Row(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .background(
                                                                            if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                                                            else Color.Transparent
                                                                        )
                                                                        .clickable {
                                                                            selectedKeyIndex = entry.index
                                                                            sectionMenuExpanded = false
                                                                        }
                                                                        .padding(start = (12 + depth.coerceAtMost(4) * 14).dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                                                                    verticalAlignment = Alignment.CenterVertically,
                                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                                ) {
                                                                    Text(
                                                                        text = entry.value.name,
                                                                        style = MaterialTheme.typography.bodySmall,
                                                                        fontWeight = if (isSelected) FontWeight.Bold else if (hasChildren) FontWeight.SemiBold else FontWeight.Normal,
                                                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                                                        else MaterialTheme.colorScheme.onSurface,
                                                                        maxLines = 2,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                        modifier = Modifier.weight(1f)
                                                                    )
                                                                    IconButton(
                                                                        onClick = {
                                                                            val mod = selectedModule
                                                                            if (mod != null) {
                                                                                coroutineScope.launch {
                                                                                    val secContent = withContext(Dispatchers.IO) {
                                                                                        manager.readKeyContent(mod, entry.value, stripDuplicateTitle = true)
                                                                                    }
                                                                                    ttsService.queueSection(
                                                                                        title = entry.value.name,
                                                                                        subtitle = mod.name,
                                                                                        content = secContent,
                                                                                        player = audioPlayer,
                                                                                        book = mod,
                                                                                        sectionIndex = entry.index
                                                                                    )
                                                                                }
                                                                            }
                                                                        },
                                                                        modifier = Modifier.size(24.dp)
                                                                    ) {
                                                                        Text("➕", fontSize = 11.sp)
                                                                    }
                                                                }
                                                            }
                                                        }
                                                        VerticalScrollbar(
                                                            adapter = rememberScrollbarAdapter(sectionListState),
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

                            OutlinedButton(
                                onClick = {
                                    if (selectedKeyIndex < genBookKeys.lastIndex) {
                                        selectedKeyIndex += 1
                                    }
                                },
                                enabled = selectedKeyIndex < genBookKeys.lastIndex,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text("Next Section ▶", fontSize = 12.sp)
                            }

                            // Batch queue next 5 sections button (Requirement 4)
                            if (genBookKeys.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = {
                                        val mod = selectedModule
                                        if (mod != null) {
                                            coroutineScope.launch {
                                                val start = selectedKeyIndex.coerceIn(0, genBookKeys.size)
                                                val end = (start + 5).coerceAtMost(genBookKeys.size)
                                                val nextKeys = genBookKeys.subList(start, end)
                                                nextKeys.forEachIndexed { offset, k ->
                                                    val secContent = withContext(Dispatchers.IO) {
                                                        manager.readKeyContent(mod, k, stripDuplicateTitle = true)
                                                    }
                                                    ttsService.queueSection(
                                                        title = k.name,
                                                        subtitle = mod.name,
                                                        content = secContent,
                                                        player = audioPlayer,
                                                        book = mod,
                                                        sectionIndex = start + offset
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    modifier = Modifier.height(34.dp)
                                ) {
                                    Text("➕ Queue Next 5", fontSize = 12.sp)
                                }
                            }

                            Text(
                                text = "Section ${selectedKeyIndex + 1} of ${genBookKeys.size}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        // Font size zoom
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { if (fontSizeSp > 12) fontSizeSp -= 2 },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(32.dp)
                            ) {
                                Text("A-", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            TextButton(
                                onClick = { if (fontSizeSp < 32) fontSizeSp += 2 },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(32.dp)
                            ) {
                                Text("A+", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // Quick error notice if quick ref parse failed
            quickRefError?.let { err ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                    )
                }
            }

            // Notification message when copied
            copyNotification?.let { msg ->
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                    )
                }
            }

            // TTS Status notification if synthesizing or downloading
            ttsService.statusMessage?.let { statusMsg ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (ttsService.isSynthesizing || ttsService.isDownloading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        SelectionContainer(modifier = Modifier.weight(1f)) {
                            Text(
                                text = statusMsg,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (ttsService.isSynthesizing) {
                            TextButton(
                                onClick = { ttsService.stopReading(audioPlayer) },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Text("Cancel", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }

            // Main Reader Content Area
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                if (selectedModule == null) {
                    // Empty state if no modules installed
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Card(
                            modifier = Modifier.widthIn(max = 520.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Text("📚", fontSize = 48.sp)
                                Text(
                                    text = "No Sword Modules Selected",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "Install Bibles, commentaries, dictionaries, or general books to begin further study.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Button(onClick = onOpenDownload) {
                                    Text("Manage Books")
                                }
                            }
                        }
                    }
                } else if (isVerseBasedModule) {
                    // Verse-based Module Reading Surface (Supports Single or Parallel comparison)

                    // Loading state while moduleBooks is still being fetched
                    if (isLoadingModuleBooks) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else if (moduleBooks.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "This module contains no readable chapters.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(24.dp)
                            )
                        }
                    } else {
                        val cachedPrimaryPassage = remember(selectedModule, currentModuleBook, currentChapter) {
                            currentModuleBook?.let { mb ->
                                manager.getCachedChapter(Reading(mb.displayName, currentChapter), selectedModule)
                            }
                        }
                        val primaryPassageState by produceState<ChapterPassage?>(
                            initialValue = cachedPrimaryPassage,
                            key1 = selectedModule,
                            key2 = currentModuleBook,
                            key3 = currentChapter
                        ) {
                            if (cachedPrimaryPassage != null) {
                                value = cachedPrimaryPassage
                                return@produceState
                            }
                            value = if (currentModuleBook != null) {
                                withContext(Dispatchers.IO) {
                                    manager.readChapter(currentModuleBook, currentChapter, selectedModule)
                                }
                            } else {
                                ChapterPassage("", 0, emptyList(), "", error = "No book selected.")
                            }
                        }

                        val cachedSecondaryPassage = remember(isParallelMode, secondaryModule, currentModuleBook, currentChapter) {
                            if (isParallelMode && secondaryModule != null && currentModuleBook != null) {
                                manager.getCachedChapter(Reading(currentModuleBook.displayName, currentChapter), secondaryModule)
                            } else null
                        }
                        val secondaryPassageState by produceState<ChapterPassage?>(
                            initialValue = cachedSecondaryPassage,
                            key1 = isParallelMode,
                            key2 = secondaryModule,
                            key3 = Triple(selectedModule, currentModuleBook, currentChapter)
                        ) {
                            if (cachedSecondaryPassage != null) {
                                value = cachedSecondaryPassage
                                return@produceState
                            }
                            value = if (isParallelMode && secondaryModule != null && currentModuleBook != null) {
                                withContext(Dispatchers.IO) {
                                    manager.readChapter(currentModuleBook, currentChapter, secondaryModule)
                                }
                            } else {
                                null
                            }
                        }

                        val primaryPassage = primaryPassageState
                        val secondaryPassage = secondaryPassageState

                        LaunchedEffect(selectedModule, primaryPassage) {
                            val mod = selectedModule
                            if (mod != null && primaryPassage != null && primaryPassage.error == null) {
                                ttsService.syncCachedPassageIfPresent(mod, primaryPassage)
                            }
                        }
                        LaunchedEffect(isParallelMode, secondaryModule, secondaryPassage) {
                            val mod = secondaryModule
                            if (isParallelMode && mod != null && secondaryPassage != null && secondaryPassage.error == null) {
                                ttsService.syncCachedPassageIfPresent(mod, secondaryPassage)
                            }
                        }

                        if (primaryPassage == null || (isParallelMode && secondaryModule != null && currentModuleBook != null && secondaryPassage == null)) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        } else if (isParallelMode && secondaryPassage != null) {
                            // Split / Parallel View: primary + secondary (+ optional notes)
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                // Left Column: Primary Module
                                StudyPassageCard(
                                    passage = primaryPassage,
                                    book = selectedModule!!,
                                    pane = "primary",
                                    currentModuleBook = currentModuleBook,
                                    currentChapter = currentChapter,
                                    selectedVerseFilter = selectedVerseFilter,
                                    fontSizeSp = fontSizeSp,
                                    sessionState = sessionState,
                                    ttsService = ttsService,
                                    audioPlayer = audioPlayer,
                                    audioService = audioService,
                                    listenMode = listenMode,
                                    onNotify = { copyNotification = it },
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                )

                                // Centre Column: Secondary Module
                                StudyPassageCard(
                                    passage = secondaryPassage,
                                    book = secondaryModule!!,
                                    pane = "secondary",
                                    currentModuleBook = currentModuleBook,
                                    currentChapter = currentChapter,
                                    selectedVerseFilter = selectedVerseFilter,
                                    fontSizeSp = fontSizeSp,
                                    sessionState = sessionState,
                                    ttsService = ttsService,
                                    audioPlayer = audioPlayer,
                                    audioService = audioService,
                                    listenMode = listenMode,
                                    onNotify = { copyNotification = it },
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                )

                                // Right Column: Notes (if enabled)
                                if (isNotesMode && selectedModule != null) {
                                    NotesPanel(
                                        repository = notesRepository,
                                        moduleKey = selectedModule!!.initials,
                                        moduleDisplayName = selectedModule!!.name,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                    )
                                }
                            }
                        } else {
                            // Single Module view (+ optional notes column)
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                StudyPassageCard(
                                    passage = primaryPassage,
                                    book = selectedModule!!,
                                    pane = "primary",
                                    currentModuleBook = currentModuleBook,
                                    currentChapter = currentChapter,
                                    selectedVerseFilter = selectedVerseFilter,
                                    fontSizeSp = fontSizeSp,
                                    sessionState = sessionState,
                                    ttsService = ttsService,
                                    audioPlayer = audioPlayer,
                                    audioService = audioService,
                                    listenMode = listenMode,
                                    onNotify = { copyNotification = it },
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                )

                                // Notes column (if enabled)
                                if (isNotesMode && selectedModule != null) {
                                    NotesPanel(
                                        repository = notesRepository,
                                        moduleKey = selectedModule!!.initials,
                                        moduleDisplayName = selectedModule!!.name,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                    )
                                }
                            }
                        }
                    }
                } else {
                    // General Book / Dictionary Reading Surface
                    val activeKey = genBookKeys.getOrNull(selectedKeyIndex)
                    val hasActiveKeyContent = selectedModule != null && activeKey != null
                    val cachedKeyContentPair = remember(selectedModule, activeKey, selectedKeyIndex, isLoadingGenBookKeys) {
                        if (isLoadingGenBookKeys) {
                            null
                        } else {
                            val cachedText = manager.getCachedKeyContent(selectedModule, activeKey)
                            val cachedRich = manager.getCachedFormattedKeyParagraphs(selectedModule, activeKey)
                            if (cachedText != null && cachedRich != null) {
                                cachedText to stripDuplicateLeadingRichTitleParagraph(cachedRich, activeKey?.name)
                            } else {
                                null
                            }
                        }
                    }
                    val keyContentPairState by produceState<Pair<String, List<RichParagraph>>?>(
                        initialValue = cachedKeyContentPair,
                        key1 = selectedModule,
                        key2 = activeKey to selectedKeyIndex,
                        key3 = isLoadingGenBookKeys
                    ) {
                        if (isLoadingGenBookKeys) {
                            value = null
                        } else if (cachedKeyContentPair != null) {
                            value = cachedKeyContentPair
                        } else if (selectedModule != null && activeKey != null) {
                            val mod = selectedModule!!
                            val (loaded, loadedRich) = withContext(Dispatchers.IO) {
                                manager.readKeyContent(mod, activeKey)
                                    .let { txt -> txt to manager.readFormattedKeyParagraphs(mod, activeKey) }
                            }
                            val split = withContext(Dispatchers.Default) {
                                val rawRich = if (loadedRich.isNotEmpty()) {
                                    loadedRich
                                } else {
                                    TtsTextCleaner.splitIntoParagraphs(loaded)
                                        .map { RichParagraph(spans = listOf(RichTextSpan(text = it))) }
                                }
                                stripDuplicateLeadingRichTitleParagraph(rawRich, activeKey.name)
                            }
                            value = loaded to split
                        } else {
                            value = "No content available for this selection." to emptyList()
                        }
                    }

                    val loadedPair = keyContentPairState
                    if (isLoadingGenBookKeys || loadedPair == null) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        val keyContent = loadedPair.first
                        val paragraphs = loadedPair.second

                        LaunchedEffect(selectedModule, activeKey, selectedKeyIndex, keyContent) {
                            val mod = selectedModule
                            if (mod != null && activeKey != null && keyContent.isNotBlank()) {
                                ttsService.syncCachedSectionIfPresent(
                                    book = mod,
                                    sectionTitle = activeKey.name,
                                    subtitle = mod.name,
                                    content = keyContent,
                                    sectionIndex = selectedKeyIndex
                                )
                            }
                        }

                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Card(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(20.dp)
                            ) {
                                // Header
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = activeKey?.name ?: "Section Content",
                                            style = MaterialTheme.typography.headlineSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = "${selectedModule?.name}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        val sectionTitle = if (!selectedModule?.name.isNullOrBlank()) "${activeKey?.name ?: "Section"} • ${selectedModule?.name}" else activeKey?.name ?: "Section"
                                        val isSectionReading = audioPlayer.isTrackActive(sectionTitle)
                                        val isSectionSynthesizing = ttsService.isSynthesizing && ttsService.currentReadingTitle == sectionTitle
                                        val isSectionQueued = audioPlayer.isTrackQueued(sectionTitle)

                                        FilledTonalButton(
                                            onClick = {
                                                ttsService.readSection(
                                                    title = activeKey?.name ?: "Section",
                                                    subtitle = selectedModule?.name ?: "",
                                                    content = keyContent,
                                                    player = audioPlayer,
                                                    book = selectedModule,
                                                    sectionIndex = selectedKeyIndex
                                                )
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            if (isSectionSynthesizing) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(13.dp),
                                                    strokeWidth = 2.dp,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                Spacer(Modifier.width(6.dp))
                                                Text("Loading...", fontSize = 12.sp)
                                            } else if (isSectionReading) {
                                                Text("⏹ Stop Audio", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                            } else {
                                                Text("🔊 Read Section", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                            }
                                        }

                                        // Queue Section button (Requirement 4)
                                        OutlinedButton(
                                            onClick = {
                                                ttsService.queueSection(
                                                    title = activeKey?.name ?: "Section",
                                                    subtitle = selectedModule?.name ?: "",
                                                    content = keyContent,
                                                    player = audioPlayer,
                                                    book = selectedModule,
                                                    sectionIndex = selectedKeyIndex
                                                )
                                            },
                                            enabled = !isSectionQueued,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text(if (isSectionQueued) "✓ Queued" else "➕ Queue Section", fontSize = 12.sp)
                                        }

                                        // Save Audio to File button (Requirement 3)
                                        OutlinedButton(
                                            onClick = {
                                                val safeName = sectionTitle.replace(SAFE_EXPORT_FILENAME_REGEX, "_")
                                                TtsFileUtils.openSaveAudioFileDialog(defaultFilename = safeName) { destFile ->
                                                    coroutineScope.launch {
                                                        val speechText = withContext(Dispatchers.Default) {
                                                            TtsTextCleaner.formatSectionForSpeech(
                                                                title = activeKey?.name ?: "Section",
                                                                subtitle = selectedModule?.name ?: "",
                                                                text = keyContent
                                                            )
                                                        }
                                                        ttsService.synthesizeToFile(speechText, sectionTitle, destFile)
                                                    }
                                                }
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text("💾 Save Audio", fontSize = 12.sp)
                                        }

                                        OutlinedButton(
                                            onClick = {
                                                copyTextToClipboard(
                                                    paragraphs.joinToString("\n\n") { it.plainText }.ifBlank { keyContent }
                                                )
                                                copyNotification = "Copied ${activeKey?.name} to clipboard!"
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text("📋 Copy", fontSize = 12.sp)
                                        }
                                    }
                                }

                                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                                // Paragraph-by-paragraph text content with per-paragraph TTS options
                                val genBookSectionKey = sessionState?.genBookSectionKey(
                                    moduleInitials = selectedModule?.initials ?: "",
                                    keyIndex = selectedKeyIndex,
                                    keyName = activeKey?.name
                                ) ?: "genbook|${selectedModule?.initials}|$selectedKeyIndex|${activeKey?.name.orEmpty()}"
                                if (!hasActiveKeyContent || paragraphs.isEmpty()) {
                                    val textScrollState = rememberTrackedScrollState(
                                        sectionKey = "$genBookSectionKey|text",
                                        initialValue = { sessionState?.getSectionScrollPosition("$genBookSectionKey|text")?.verticalScrollValue ?: 0 },
                                        onSaveValue = { v -> sessionState?.saveSectionVerticalScroll("$genBookSectionKey|text", v) }
                                    )
                                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .verticalScroll(textScrollState)
                                                .padding(end = 16.dp)
                                        ) {
                                            Text(
                                                text = keyContent,
                                                fontSize = fontSizeSp.sp,
                                                lineHeight = (fontSizeSp + 8).sp,
                                                modifier = Modifier.padding(bottom = 32.dp)
                                            )
                                        }
                                        StudyVerticalScrollbar(
                                            adapter = rememberScrollbarAdapter(textScrollState),
                                            modifier = Modifier.align(Alignment.CenterEnd)
                                        )
                                    }
                                } else {
                                    val sectionTitle = activeKey?.name ?: "Section"
                                    val moduleSubtitle = selectedModule?.name ?: ""
                                    val paragraphListState = rememberTrackedLazyListState(
                                        sectionKey = "$genBookSectionKey|paras",
                                        initialPosition = { sessionState?.getSectionScrollPosition("$genBookSectionKey|paras") ?: SessionScrollPosition() },
                                        onSavePosition = { idx, off -> sessionState?.saveSectionLazyScroll("$genBookSectionKey|paras", idx, off) }
                                    )
                                    val anchorToParagraphIndex = remember(paragraphs) {
                                        buildMap<String, Int> {
                                            paragraphs.forEachIndexed { pIdx, rp ->
                                                rp.osisId?.takeIf { it.isNotBlank() }?.let { put(it, pIdx) }
                                                rp.spans.forEach { span ->
                                                    span.osisId?.takeIf { it.isNotBlank() }?.let { put(it, pIdx) }
                                                }
                                            }
                                        }
                                    }
                                    var highlightedParagraphIndex by remember(selectedModule, activeKey, selectedKeyIndex) {
                                        mutableStateOf<Int?>(null)
                                    }
                                    LaunchedEffect(highlightedParagraphIndex) {
                                        if (highlightedParagraphIndex != null) {
                                            kotlinx.coroutines.delay(2200.milliseconds)
                                            highlightedParagraphIndex = null
                                        }
                                    }

                                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                        SelectionContainer(modifier = Modifier.fillMaxSize()) {
                                            LazyColumn(
                                                state = paragraphListState,
                                                modifier = Modifier.fillMaxSize(),
                                                contentPadding = PaddingValues(end = 16.dp, bottom = 32.dp),
                                                verticalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                itemsIndexed(paragraphs, key = { index, _ -> index }) { index, paragraph ->
                                            val plainParagraph = paragraph.plainText
                                            val trackTitle = ttsService.buildParagraphTrackTitle(
                                                sectionTitle = sectionTitle,
                                                subtitle = moduleSubtitle,
                                                paragraphIndex = index
                                            )
                                            ParagraphTtsRow(
                                                richParagraph = paragraph,
                                                fontSizeSp = fontSizeSp,
                                                trackTitle = trackTitle,
                                                ttsService = ttsService,
                                                audioPlayer = audioPlayer,
                                                isHighlighted = highlightedParagraphIndex == index,
                                                onLinkClick = { targetId ->
                                                    val targetIdx = anchorToParagraphIndex[targetId]
                                                    if (targetIdx != null) {
                                                        coroutineScope.launch {
                                                            highlightedParagraphIndex = targetIdx
                                                            paragraphListState.animateScrollToItem(targetIdx)
                                                        }
                                                    }
                                                },
                                                onReadParagraph = {
                                                    ttsService.readParagraph(
                                                        sectionTitle = sectionTitle,
                                                        subtitle = moduleSubtitle,
                                                        paragraphIndex = index,
                                                        paragraphText = plainParagraph,
                                                        player = audioPlayer
                                                    )
                                                },
                                                onQueueParagraph = {
                                                    ttsService.queueParagraph(
                                                        sectionTitle = sectionTitle,
                                                        subtitle = moduleSubtitle,
                                                        paragraphIndex = index,
                                                        paragraphText = plainParagraph,
                                                        player = audioPlayer
                                                    )
                                                }
                                            )
                                        }
                                            }
                                        }
                                        StudyVerticalScrollbar(
                                            adapter = rememberScrollbarAdapter(paragraphListState),
                                            modifier = Modifier.align(Alignment.CenterEnd)
                                        )
                                    }
                                }
                            }
                        }

                        // Notes column for general book / dictionary view
                        if (isNotesMode && selectedModule != null) {
                            NotesPanel(
                                repository = notesRepository,
                                moduleKey = selectedModule!!.initials,
                                moduleDisplayName = selectedModule!!.name,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            )
                        }
                    }
                    }
                }
            }
        }
    }

    // Module Info Dialog
    if (showModuleInfoDialog && selectedModule != null) {
        ModuleInfoDialog(
            book = selectedModule!!,
            manager = manager,
            onDismiss = { showModuleInfoDialog = false }
        )
    }
}

@Composable
private fun ParagraphTtsRow(
    paragraphText: String,
    fontSizeSp: Int,
    trackTitle: String,
    ttsService: TtsService,
    audioPlayer: AudioBiblePlayer,
    onReadParagraph: () -> Unit,
    onQueueParagraph: () -> Unit,
    modifier: Modifier = Modifier
) {
    val asRich = remember(paragraphText) {
        RichParagraph(spans = listOf(RichTextSpan(text = paragraphText)))
    }
    ParagraphTtsRow(
        richParagraph = asRich,
        fontSizeSp = fontSizeSp,
        trackTitle = trackTitle,
        ttsService = ttsService,
        audioPlayer = audioPlayer,
        onReadParagraph = onReadParagraph,
        onQueueParagraph = onQueueParagraph,
        modifier = modifier
    )
}

@Composable
private fun ParagraphTtsRow(
    richParagraph: RichParagraph,
    fontSizeSp: Int,
    trackTitle: String,
    ttsService: TtsService,
    audioPlayer: AudioBiblePlayer,
    isHighlighted: Boolean = false,
    onLinkClick: (String) -> Unit = {},
    onReadParagraph: () -> Unit,
    onQueueParagraph: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isSynthesizing by remember(trackTitle, ttsService) {
        derivedStateOf { ttsService.isSynthesizing && ttsService.currentReadingTitle == trackTitle }
    }
    val isActive by remember(trackTitle, audioPlayer) {
        derivedStateOf { audioPlayer.isTrackActive(trackTitle) }
    }
    val isActivelyPlaying by remember(trackTitle, audioPlayer) {
        derivedStateOf { audioPlayer.isActivelyPlaying(trackTitle) }
    }
    val isQueued by remember(trackTitle, audioPlayer) {
        derivedStateOf { audioPlayer.isTrackQueued(trackTitle) }
    }
    val plainText = richParagraph.plainText
    val isSpeakable = remember(plainText) {
        TtsTextCleaner.hasSpeakableText(plainText)
    }
    val primaryColor = MaterialTheme.colorScheme.primary
    val annotatedText = remember(richParagraph, fontSizeSp, primaryColor) {
        buildAnnotatedString {
            for (span in richParagraph.spans) {
                val spanStyle = SpanStyle(
                    fontWeight = if (span.isBold || richParagraph.isTitle) FontWeight.Bold else null,
                    fontStyle = if (span.isItalic) FontStyle.Italic else null,
                    textDecoration = if (span.isUnderline) TextDecoration.Underline else null,
                    baselineShift = when {
                        span.isSuperscript -> BaselineShift.Superscript
                        span.isSubscript -> BaselineShift.Subscript
                        else -> null
                    },
                    fontSize = if (span.isSuperscript || span.isSubscript) (fontSizeSp * 0.72f).sp else TextUnit.Unspecified
                )
                val targetId = span.linkTargetId
                if (!targetId.isNullOrBlank()) {
                    withLink(
                        LinkAnnotation.Clickable(
                            tag = targetId,
                            styles = TextLinkStyles(
                                style = spanStyle.copy(
                                    color = primaryColor,
                                    fontWeight = FontWeight.SemiBold
                                )
                            ),
                            linkInteractionListener = { onLinkClick(targetId) }
                        )
                    ) {
                        append(span.text)
                    }
                } else {
                    withStyle(spanStyle) {
                        append(span.text)
                    }
                }
            }
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(6.dp),
        color = when {
            isActive || isSynthesizing -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
            isHighlighted -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.42f)
            else -> Color.Transparent
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(modifier = Modifier.weight(1f)) {
                Text(
                    text = annotatedText,
                    fontSize = fontSizeSp.sp,
                    lineHeight = (fontSizeSp + 8).sp
                )
            }

            if (isSpeakable) {
                DisableSelection {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    IconButton(
                        onClick = onReadParagraph,
                        modifier = Modifier.size(28.dp)
                    ) {
                        when {
                            isSynthesizing -> CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            isActivelyPlaying -> Text("⏸", fontSize = 12.sp)
                            isActive -> Text("▶", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                            else -> Text("🔊", fontSize = 12.sp)
                        }
                    }

                    IconButton(
                        onClick = onQueueParagraph,
                        enabled = !isQueued,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Text(
                            text = if (isQueued) "✓" else "➕",
                            fontSize = 11.sp,
                            color = if (isQueued) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                LocalContentColor.current.copy(alpha = 0.75f)
                            }
                        )
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun StudyPassageCard(
    passage: ChapterPassage,
    book: Book,
    pane: String,
    currentModuleBook: ModuleBook?,
    currentChapter: Int,
    selectedVerseFilter: Int,
    fontSizeSp: Int,
    sessionState: SessionReadingState?,
    ttsService: TtsService,
    audioPlayer: AudioBiblePlayer,
    audioService: AudioBibleService?,
    listenMode: BibleChapterListenMode,
    onNotify: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val coroutineScope = rememberCoroutineScope()
    val useAudioBible = shouldUseAudioBibleForBook(book, audioService, listenMode)
    val audioTrack = remember(
        useAudioBible,
        audioService,
        passage.bookName,
        passage.chapterNumber,
        currentModuleBook,
        audioService?.totalChaptersMatched
    ) {
        if (useAudioBible) {
            findAudioTrackForPassage(audioService, passage, currentModuleBook)
        } else {
            null
        }
    }
    val ttsTrackTitle = "${passage.bookName} ${passage.chapterNumber} (${book.initials})"
    val isReading = if (useAudioBible) {
        audioTrack != null && audioPlayer.isActivelyPlaying(audioTrack.title)
    } else {
        audioPlayer.isTrackActive(ttsTrackTitle)
    }
    val isSynthesizing = !useAudioBible && ttsService.isSynthesizing && ttsService.currentReadingTitle == ttsTrackTitle
    val isQueued = if (useAudioBible) {
        audioTrack != null && audioPlayer.isTrackQueued(audioTrack.title)
    } else {
        audioPlayer.isTrackQueued(ttsTrackTitle)
    }

    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        PassageCardContent(
            passage = passage,
            book = book,
            sectionKey = sessionState?.verseSectionKey(
                pane = pane,
                moduleInitials = book.initials,
                bookOsis = currentModuleBook?.bibleBook?.osis ?: passage.bookName,
                chapter = currentChapter,
                verseFilter = selectedVerseFilter
            ) ?: "verse|$pane|${book.initials}|${passage.bookName}|$currentChapter|$selectedVerseFilter",
            sessionState = sessionState,
            fontSizeSp = fontSizeSp,
            selectedVerseFilter = selectedVerseFilter,
            isReading = isReading,
            isSynthesizing = isSynthesizing,
            isQueued = isQueued,
            showVerseTtsButtons = !useAudioBible,
            ttsService = ttsService,
            audioPlayer = audioPlayer,
            onReadPassage = {
                if (useAudioBible) {
                    if (audioTrack == null) {
                        onNotify("No audio Bible file found for ${passage.bookName} ${passage.chapterNumber}.")
                    } else if (audioPlayer.isActivelyPlaying(audioTrack.title)) {
                        audioPlayer.stop()
                    } else {
                        if (audioPlayer.isPaused && audioPlayer.currentTrack?.title == audioTrack.title && !ttsService.isSynthesizing) {
                            audioPlayer.resume()
                        } else {
                            if (ttsService.isSynthesizing) {
                                ttsService.stopReading(audioPlayer)
                            }
                            audioPlayer.playTrack(audioTrack)
                        }
                    }
                } else {
                    ttsService.readPassage(passage, book, audioPlayer)
                }
            },
            onQueuePassage = if (useAudioBible) {
                if (audioTrack != null) {
                    {
                        if (!audioPlayer.isTrackQueued(audioTrack.title)) {
                            audioPlayer.enqueueTrack(audioTrack)
                        }
                    }
                } else {
                    null
                }
            } else {
                { ttsService.queuePassage(passage, book, audioPlayer) }
            },
            onSavePassageAudio = if (useAudioBible) {
                null
            } else {
                {
                    val safeName = "${passage.bookName}_${passage.chapterNumber}_${book.initials}"
                    TtsFileUtils.openSaveAudioFileDialog(defaultFilename = safeName) { destFile ->
                        coroutineScope.launch {
                            val speechText = withContext(Dispatchers.Default) {
                                TtsTextCleaner.formatPassageForSpeech(
                                    passage.bookName,
                                    passage.chapterNumber,
                                    passage.fullText
                                )
                            }
                            ttsService.synthesizeToFile(speechText, ttsTrackTitle, destFile)
                        }
                    }
                }
            },
            onReadVerse = { vNum, vText ->
                ttsService.readVerse(
                    reference = "${passage.bookName} ${passage.chapterNumber}:$vNum",
                    verseText = vText,
                    bookInitials = book.initials,
                    player = audioPlayer
                )
            },
            onCopy = {
                copyTextToClipboard(passage.fullText)
                onNotify("Copied ${passage.bookName} ${passage.chapterNumber} to clipboard!")
            }
        )
    }
}

@Composable
private fun PassageCardContent(
    passage: ChapterPassage,
    book: Book,
    sectionKey: String,
    sessionState: SessionReadingState?,
    fontSizeSp: Int,
    selectedVerseFilter: Int,
    isReading: Boolean = false,
    isSynthesizing: Boolean = false,
    isQueued: Boolean = false,
    showVerseTtsButtons: Boolean = true,
    ttsService: TtsService? = null,
    audioPlayer: AudioBiblePlayer? = null,
    onReadPassage: () -> Unit = {},
    onQueuePassage: (() -> Unit)? = null,
    onSavePassageAudio: (() -> Unit)? = null,
    onReadVerse: (verseNumber: Int, text: String) -> Unit = { _, _ -> },
    onCopy: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${passage.bookName} ${passage.chapterNumber}",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "${book.name} (${book.initials}) • ${book.bookCategory.name}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onReadPassage,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    if (isSynthesizing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Loading...", fontSize = 12.sp)
                    } else if (isReading) {
                        Text("⏹ Stop Audio", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    } else {
                        Text("🔊 Read Chapter", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }

                if (onQueuePassage != null) {
                    OutlinedButton(
                        onClick = onQueuePassage,
                        enabled = !isQueued,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text(if (isQueued) "✓ Queued" else "➕ Queue", fontSize = 12.sp)
                    }
                }

                if (onSavePassageAudio != null) {
                    OutlinedButton(
                        onClick = onSavePassageAudio,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("💾 Save", fontSize = 12.sp)
                    }
                }

                IconButton(
                    onClick = onCopy,
                    modifier = Modifier.size(32.dp)
                ) {
                    Text("📋", fontSize = 16.sp)
                }
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

        if (passage.error != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                shape = RoundedCornerShape(8.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "Notice",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Text(
                        text = passage.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        } else if (passage.verses.isEmpty()) {
            val fullTextParagraphs = remember(passage.fullText, book.bookCategory) {
                if (book.bookCategory != BookCategory.BIBLE) {
                    TtsTextCleaner.splitIntoParagraphs(passage.fullText)
                } else {
                    emptyList()
                }
            }

            if (book.bookCategory != BookCategory.BIBLE && fullTextParagraphs.isNotEmpty() && ttsService != null && audioPlayer != null) {
                val sectionTitle = "${passage.bookName} ${passage.chapterNumber}"
                val paragraphListState = rememberTrackedLazyListState(
                    sectionKey = "$sectionKey|paras",
                    initialPosition = { sessionState?.getSectionScrollPosition("$sectionKey|paras") ?: SessionScrollPosition() },
                    onSavePosition = { idx, off -> sessionState?.saveSectionLazyScroll("$sectionKey|paras", idx, off) }
                )
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    SelectionContainer(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = paragraphListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(end = 16.dp, bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            itemsIndexed(fullTextParagraphs, key = { index, _ -> index }) { index, paragraph ->
                        val trackTitle = ttsService.buildParagraphTrackTitle(
                            sectionTitle = sectionTitle,
                            subtitle = book.name,
                            paragraphIndex = index
                        )
                        ParagraphTtsRow(
                            paragraphText = paragraph,
                            fontSizeSp = fontSizeSp,
                            trackTitle = trackTitle,
                            ttsService = ttsService,
                            audioPlayer = audioPlayer,
                            onReadParagraph = {
                                ttsService.readParagraph(
                                    sectionTitle = sectionTitle,
                                    subtitle = book.name,
                                    paragraphIndex = index,
                                    paragraphText = paragraph,
                                    player = audioPlayer
                                )
                            },
                            onQueueParagraph = {
                                ttsService.queueParagraph(
                                    sectionTitle = sectionTitle,
                                    subtitle = book.name,
                                    paragraphIndex = index,
                                    paragraphText = paragraph,
                                    player = audioPlayer
                                )
                            }
                        )
                    }
                        }
                    }
                    StudyVerticalScrollbar(
                        adapter = rememberScrollbarAdapter(paragraphListState),
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }
            } else {
                val fallbackScrollState = rememberTrackedScrollState(
                    sectionKey = "$sectionKey|text",
                    initialValue = { sessionState?.getSectionScrollPosition("$sectionKey|text")?.verticalScrollValue ?: 0 },
                    onSaveValue = { v -> sessionState?.saveSectionVerticalScroll("$sectionKey|text", v) }
                )
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(fallbackScrollState)
                            .padding(end = 16.dp)
                    ) {
                        Text(
                            text = passage.fullText.ifBlank { "No text available for this passage." },
                            fontSize = fontSizeSp.sp,
                            lineHeight = (fontSizeSp + 8).sp,
                            modifier = Modifier.padding(bottom = 24.dp)
                        )
                    }
                    StudyVerticalScrollbar(
                        adapter = rememberScrollbarAdapter(fallbackScrollState),
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }
            }
        } else {
            val listState = rememberTrackedLazyListState(
                sectionKey = "$sectionKey|verses",
                initialPosition = { sessionState?.getSectionScrollPosition("$sectionKey|verses") ?: SessionScrollPosition() },
                onSavePosition = { idx, off -> sessionState?.saveSectionLazyScroll("$sectionKey|verses", idx, off) }
            )
            val displayedVerses = remember(passage.verses, selectedVerseFilter) {
                if (selectedVerseFilter > 0) {
                    passage.verses.filter { it.verseNumber == selectedVerseFilter }
                } else {
                    passage.verses
                }
            }

            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(displayedVerses, key = { idx, verse -> "${verse.verseNumber}_$idx" }) { _, verse ->
                    val verseParagraphs = remember(verse.text, book.bookCategory) {
                        if (book.bookCategory != BookCategory.BIBLE) {
                            TtsTextCleaner.splitIntoParagraphs(verse.text)
                        } else {
                            emptyList()
                        }
                    }

                    if (book.bookCategory != BookCategory.BIBLE && verseParagraphs.size > 1 && ttsService != null && audioPlayer != null) {
                        val entryTitle = if (verse.verseNumber > 0) {
                            "${passage.bookName} ${passage.chapterNumber}:${verse.verseNumber}"
                        } else {
                            "${passage.bookName} ${passage.chapterNumber}"
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top
                        ) {
                            if (verse.verseNumber > 0) {
                                Text(
                                    text = "${verse.verseNumber}",
                                    fontSize = (fontSizeSp - 3).sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .width(36.dp)
                                        .padding(top = 6.dp)
                                )
                            } else {
                                Spacer(Modifier.width(36.dp))
                            }

                            SelectionContainer(modifier = Modifier.weight(1f)) {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                verseParagraphs.forEachIndexed { idx, paragraph ->
                                    val trackTitle = ttsService.buildParagraphTrackTitle(
                                        sectionTitle = entryTitle,
                                        subtitle = book.name,
                                        paragraphIndex = idx
                                    )
                                    ParagraphTtsRow(
                                        paragraphText = paragraph,
                                        fontSizeSp = fontSizeSp,
                                        trackTitle = trackTitle,
                                        ttsService = ttsService,
                                        audioPlayer = audioPlayer,
                                        onReadParagraph = {
                                            ttsService.readParagraph(
                                                sectionTitle = entryTitle,
                                                subtitle = book.name,
                                                paragraphIndex = idx,
                                                paragraphText = paragraph,
                                                player = audioPlayer
                                            )
                                        },
                                        onQueueParagraph = {
                                            ttsService.queueParagraph(
                                                sectionTitle = entryTitle,
                                                subtitle = book.name,
                                                paragraphIndex = idx,
                                                paragraphText = paragraph,
                                                player = audioPlayer
                                            )
                                        }
                                    )
                                }
                            }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top
                        ) {
                            if (verse.verseNumber > 0) {
                                Text(
                                    text = "${verse.verseNumber}",
                                    fontSize = (fontSizeSp - 3).sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .width(36.dp)
                                        .padding(top = 2.dp)
                                )
                            } else {
                                Spacer(Modifier.width(36.dp))
                            }

                            Text(
                                text = verse.text,
                                fontSize = fontSizeSp.sp,
                                lineHeight = (fontSizeSp + 8).sp,
                                modifier = Modifier.weight(1f)
                            )

                            if (showVerseTtsButtons) {
                                IconButton(
                                    onClick = { onReadVerse(verse.verseNumber, verse.text) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Text("🔊", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
                }
                StudyVerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier.align(Alignment.CenterEnd)
                )
            }
        }
    }
}

@Composable
private fun StudyVerticalScrollbar(
    adapter: ScrollbarAdapter,
    modifier: Modifier = Modifier
) {
    VerticalScrollbar(
        adapter = adapter,
        modifier = modifier
            .fillMaxHeight()
            .padding(vertical = 4.dp, horizontal = 2.dp)
            .testTag("further_study_text_scrollbar"),
        style = defaultScrollbarStyle().copy(
            thickness = 8.dp,
            unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
            hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
        )
    )
}

@Composable
private fun ModuleInfoDialog(
    book: Book,
    manager: SwordManager,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .widthIn(min = 400.dp, max = 600.dp)
                .clip(RoundedCornerShape(12.dp)),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Module Information",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }

                HorizontalDivider()

                InfoItem(label = "Name", value = book.name)
                InfoItem(label = "Initials / ID", value = book.initials)
                InfoItem(label = "Category", value = book.bookCategory.name)
                InfoItem(label = "Language", value = book.language?.code ?: "Unknown")
                InfoItem(label = "Driver", value = book.driverName ?: "Default")
                InfoItem(label = "Location", value = manager.getBookLocationLabel(book))

                val aboutText = try {
                    (book.bookMetaData as? SwordBookMetaData)?.getProperty("About")
                        ?: book.bookMetaData.getProperty("Description")
                        ?: ""
                } catch (_: Exception) {
                    ""
                }

                if (aboutText.isNotBlank()) {
                    Text(
                        text = "About:",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = aboutText.replace("\\par", "\n").replace("\\pard", "").trim(),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoItem(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text = value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Normal)
    }
}

@Composable
private fun FilterableModuleDropdownPopup(
    expanded: Boolean,
    books: List<Book>,
    booksRevision: Any = books.size,
    selectedBook: Book?,
    anchorWidthPx: Int,
    anchorHeightPx: Int,
    manager: SwordManager,
    emptyCategoryMessage: String,
    onSelect: (Book) -> Unit,
    onDismissRequest: () -> Unit
) {
    if (!expanded) return

    val density = LocalDensity.current
    var searchQuery by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val matchingBooks = remember(books, booksRevision, searchQuery) {
        filterStudyModules(books, searchQuery)
    }
    val selectFirstMatch = {
        val firstMatch = matchingBooks.firstOrNull()
        if (firstMatch != null) {
            onSelect(firstMatch)
            onDismissRequest()
        }
    }

    val popupWidth = with(density) { anchorWidthPx.toDp() }.coerceIn(380.dp, 560.dp)
    val yOffset = if (anchorHeightPx > 0) {
        anchorHeightPx + with(density) { 4.dp.roundToPx() }
    } else {
        with(density) { 58.dp.roundToPx() }
    }

    Popup(
        alignment = Alignment.TopStart,
        offset = IntOffset(0, yOffset),
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true)
    ) {
        LaunchedEffect(Unit) {
            withFrameNanos {}
            runCatching { focusRequester.requestFocus() }
        }
        LaunchedEffect(searchQuery, booksRevision) {
            withFrameNanos {}
            if (matchingBooks.isNotEmpty()) {
                if (searchQuery.isBlank() && selectedBook != null) {
                    val selectedIdx = matchingBooks.indexOfFirst {
                        it == selectedBook || it.initials.equals(selectedBook.initials, ignoreCase = true)
                    }
                    if (selectedIdx >= 0) {
                        listState.scrollToItem((selectedIdx - 2).coerceAtLeast(0))
                    }
                } else {
                    listState.scrollToItem(0)
                }
            }
        }
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 3.dp,
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .width(popupWidth)
                .heightIn(max = 460.dp)
        ) {
            Column {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Filter modules...", fontSize = 12.sp) },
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
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(
                        onGo = { selectFirstMatch() },
                        onDone = { selectFirstMatch() }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { keyEvent ->
                            if (keyEvent.type == KeyEventType.KeyDown) {
                                when (keyEvent.key) {
                                    ComposeKey.Enter, ComposeKey.NumPadEnter -> {
                                        selectFirstMatch()
                                        true
                                    }
                                    ComposeKey.Escape -> {
                                        onDismissRequest()
                                        true
                                    }
                                    else -> false
                                }
                            } else {
                                false
                            }
                        }
                )

                val countText = if (searchQuery.isBlank()) {
                    "${books.size} ${if (books.size == 1) "module" else "modules"}"
                } else {
                    "${matchingBooks.size} of ${books.size} modules"
                }
                Text(
                    text = countText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                )
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                if (matchingBooks.isEmpty()) {
                    Text(
                        text = if (books.isEmpty()) emptyCategoryMessage else "No matching modules",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 10.dp)
                        ) {
                            itemsIndexed(
                                items = matchingBooks,
                                key = { idx, book -> "$idx|${book.initials}|${book.name}|${book.bookCategory.name}" }
                            ) { _, book ->
                                val isSelected = selectedBook != null && (
                                    book == selectedBook ||
                                        book.initials.equals(selectedBook.initials, ignoreCase = true)
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                            else Color.Transparent
                                        )
                                        .clickable {
                                            onSelect(book)
                                            onDismissRequest()
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = book.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${book.initials} • ${book.bookCategory.name} • ${manager.getBookLocationLabel(book)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                        VerticalScrollbar(
                            adapter = rememberScrollbarAdapter(listState),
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

private fun copyTextToClipboard(text: String) {
    try {
        val selection = StringSelection(text)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, null)
    } catch (_: Exception) {}
}

internal fun stripDuplicateLeadingTitleParagraph(
    paragraphs: List<String>,
    sectionTitle: String?
): List<String> {
    return TtsTextCleaner.stripDuplicateLeadingTitleParagraphs(paragraphs, sectionTitle)
}

internal fun stripDuplicateLeadingRichTitleParagraph(
    paragraphs: List<RichParagraph>,
    sectionTitle: String?
): List<RichParagraph> {
    if (paragraphs.size <= 1 || sectionTitle.isNullOrBlank()) return paragraphs
    val dropCount = TtsTextCleaner.countDuplicateLeadingTitleParagraphs(
        paragraphs.map { it.plainText },
        sectionTitle
    )
    return if (dropCount in 1 until paragraphs.size) {
        paragraphs.drop(dropCount)
    } else {
        paragraphs
    }
}

/**
 * Parses a quick-reference string (e.g. "Rom 8:28", "John 3", "Ps 23:1") against
 * the given list of [ModuleBook]s sourced from the active module's versification.
 *
 * Returns a Triple of (bookIndex, chapter, verse) on success, or null if the
 * reference cannot be matched to a book in the module.
 */
internal fun parseQuickReference(input: String, moduleBooks: List<ModuleBook>): Triple<Int, Int, Int>? {
    val clean = input.trim()
    val match = QUICK_REF_REGEX.find(clean) ?: return null
    val bookStr = match.groupValues[1].trim()
    val chapterStr = match.groupValues.getOrNull(2)?.trim()
    val verseStr = match.groupValues.getOrNull(3)?.trim()

    // Find the best matching book within this module's TOC
    val bookIndex = moduleBooks.indexOfFirst { mb ->
        mb.displayName.replace(" ", "").equals(bookStr.replace(" ", ""), ignoreCase = true) ||
                mb.displayName.startsWith(bookStr, ignoreCase = true) ||
                mb.bibleBook.osis.equals(bookStr, ignoreCase = true) ||
                mb.bibleBook.osis.startsWith(bookStr, ignoreCase = true)
    }
    if (bookIndex < 0) return null

    val mb = moduleBooks[bookIndex]
    val requestedChapter = chapterStr?.toIntOrNull()
    val chapter = when {
        requestedChapter == null -> mb.chapters.firstOrNull() ?: 1
        requestedChapter in mb.chapters -> requestedChapter
        else -> mb.chapters.minByOrNull { kotlin.math.abs(it - requestedChapter) }
            ?: requestedChapter.coerceIn(1, mb.chapterCount)
    }
    val verse = verseStr?.toIntOrNull() ?: 0

    return Triple(bookIndex, chapter, verse)
}

internal fun <T> filterIndexedSections(
    sections: List<T>,
    query: String,
    nameSelector: (T) -> String
): List<IndexedValue<T>> {
    val trimmedQuery = query.trim()
    if (trimmedQuery.isEmpty()) {
        return sections.withIndex().toList()
    }
    return sections.withIndex().filter { (_, section) ->
        nameSelector(section).contains(trimmedQuery, ignoreCase = true)
    }
}


internal fun resolveFurtherStudyFallbackModule(
    manager: SwordManager,
    installedBooks: List<Book>
): Book? {
    val defaultBible = manager.selectedBible?.takeIf { candidate ->
        installedBooks.any { it.initials.equals(candidate.initials, ignoreCase = true) }
    }
    return defaultBible ?: installedBooks.firstOrNull()
}

internal fun filterStudyModules(books: List<Book>, query: String): List<Book> {
    if (query.isBlank()) return books
    val q = query.trim()
    return books.filter { b ->
        b.name.contains(q, ignoreCase = true) ||
            b.initials.contains(q, ignoreCase = true) ||
            (b.language?.name?.contains(q, ignoreCase = true) == true) ||
            b.bookCategory.name.replace('_', ' ').contains(q, ignoreCase = true)
    }
}

internal fun keyTreeDepth(key: Key): Int {
    var depth = 0
    var prev: Key? = key
    var parent = try { key.parent } catch (_: Exception) { null }
    var guard = 0
    while (parent != null && parent !== prev && guard < 16) {
        if (parent.name.isNullOrBlank()) break
        depth++
        prev = parent
        parent = try { parent.parent } catch (_: Exception) { null }
        guard++
    }
    return depth
}

internal fun isAudioBibleAvailableForModule(
    book: Book?,
    audioService: AudioBibleService?
): Boolean {
    return book?.bookCategory == BookCategory.BIBLE && audioService?.isConfigured == true
}

internal fun shouldUseAudioBibleForBook(
    book: Book?,
    audioService: AudioBibleService?,
    selectedMode: BibleChapterListenMode
): Boolean {
    return isAudioBibleAvailableForModule(book, audioService) &&
        selectedMode == BibleChapterListenMode.AUDIO_BIBLE
}

internal fun findAudioTrackForPassage(
    audioService: AudioBibleService?,
    passage: ChapterPassage,
    moduleBook: ModuleBook?
): AudioTrack? {
    if (audioService == null || passage.chapterNumber <= 0) return null
    if (passage.bookName.isNotBlank()) {
        audioService.findTrackForReading(Reading(passage.bookName, passage.chapterNumber))?.let { return it }
    }
    val osis = moduleBook?.bibleBook?.osis
    if (!osis.isNullOrBlank()) {
        audioService.findTrackForReading(Reading(osis, passage.chapterNumber))?.let { return it }
    }
    val displayName = moduleBook?.displayName
    if (!displayName.isNullOrBlank()) {
        audioService.findTrackForReading(Reading(displayName, passage.chapterNumber))?.let { return it }
    }
    return null
}
