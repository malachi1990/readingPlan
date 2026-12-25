package org.bible.reading

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.bible.reading.dto.Bible
import org.bible.reading.dto.BookCollection
import org.bible.reading.dto.ExportFormat
import org.bible.reading.strategy.ContinuationStrategyType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.bible.reading.ui.DailyReadingView
import org.bible.reading.ui.DownloadBibleDialog
import org.bible.reading.ui.FurtherStudyView
import org.bible.reading.notes.ui.ManageNotesView
import org.bible.reading.audio.ui.AudioPlayerBar
import org.bible.reading.diagnostics.UiDiagnostics
import org.bible.reading.diagnostics.uiDiagnostics
import org.bible.reading.tts.ui.TtsManagementView
import org.bible.reading.tts.ui.TtsSettingsDialog
import org.bible.reading.ui.ImportQueueStatusChip
import org.bible.reading.ui.MainAppTab
import org.bible.reading.ui.PlanState
import org.bible.reading.ui.PlanStrategyChoice
import org.bible.reading.ui.rememberTrackedLazyListState
import org.bible.reading.ui.rememberTrackedScrollState
import org.bible.reading.ui.theme.BibleReadingPlanTheme
import java.awt.Desktop
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

private val PLAN_DATE_FORMATTER = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy")

@Composable
fun App(state: PlanState = remember { PlanState() }) {
    LaunchedEffect(state.currentTab) {
        if (state.currentTab == MainAppTab.FURTHER_STUDY || state.currentTab == MainAppTab.MANAGE_NOTES) {
            state.ensureNotesLoadedAsync()
        }
    }
    BibleReadingPlanTheme(
        themeMode = state.appearancePreferences.themeMode,
        fontSelection = state.appearancePreferences.fontSelection,
        customColors = state.appearancePreferences.customColors
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().uiDiagnostics("root"),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top Navigation Bar with Tabs
                Surface(
                    tonalElevation = 3.dp,
                    shadowElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Main Tabs: "Bible Reading plan", "Further Study", "Notes", and "TTS Management"
                        TabRow(
                            selectedTabIndex = MainAppTab.entries.indexOf(state.currentTab),
                            modifier = Modifier.weight(1f, fill = false).widthIn(max = 720.dp),
                            divider = {}
                        ) {
                            MainAppTab.entries.forEach { tab ->
                                Tab(
                                    selected = state.currentTab == tab,
                                    onClick = {
                                        UiDiagnostics.event("ui") { "tab click: $tab" }
                                        state.currentTab = tab
                                    },
                                    text = {
                                        Text(
                                            text = tab.title,
                                            fontWeight = if (state.currentTab == tab) FontWeight.Bold else FontWeight.Medium,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        // Right side controls: Active Bible indicator & Add Books button
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            state.swordManager.selectedBible?.let { activeBible ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable { state.openAddBooksDialog(1) }
                                ) {
                                    Text(
                                        text = "📖 ${activeBible.initials}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = { state.openSettingsDialog(2) }
                            ) {
                                Text("Settings", fontWeight = FontWeight.SemiBold)
                            }

                            if (state.currentTab != MainAppTab.FURTHER_STUDY && state.swordManager.isImportServiceInitialized) {
                                ImportQueueStatusChip(state.swordManager.importService)
                            }

                            OutlinedButton(
                                onClick = { state.openAddBooksDialog(0) }
                            ) {
                                Text("📚 Manage Books", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                // Active Tab Content
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    when (state.currentTab) {
                        MainAppTab.READING_PLAN -> {
                            val activeReading = state.viewingDailyReading
                            if (activeReading != null) {
                                DailyReadingView(
                                    dailyReading = activeReading,
                                    manager = state.swordManager,
                                    audioService = state.audioService,
                                    sessionState = state.sessionReadingState,
                                    onBack = { state.viewingDailyReading = null },
                                    onOpenDownload = { state.openAddBooksDialog(0) },
                                    onOpenAudioSettings = { state.openAudioTtsSettingsDialog(1) },
                                    onPreviousDay = if (state.hasPreviousDailyReading()) { { state.navigateDailyReading(-1) } } else null,
                                    onNextDay = if (state.hasNextDailyReading()) { { state.navigateDailyReading(1) } } else null
                                )
                            } else {
                                BibleReadingPlanView(state)
                            }
                        }
                        MainAppTab.FURTHER_STUDY -> {
                            FurtherStudyView(
                                manager = state.swordManager,
                                ttsService = state.ttsService,
                                audioPlayer = state.audioService.player,
                                audioService = state.audioService,
                                sessionState = state.sessionReadingState,
                                notesRepository = state.notesRepository,
                                onOpenDownload = { state.openAddBooksDialog(0) },
                                onOpenTtsSettings = { state.openAudioTtsSettingsDialog(0) }
                            )
                        }
                        MainAppTab.MANAGE_NOTES -> {
                            ManageNotesView(
                                notesRepository = state.notesRepository,
                                installedBooks = state.swordManager.installedBooks,
                                onOpenInFurtherStudy = { book ->
                                    state.swordManager.pendingStudyModule = book
                                    state.sessionReadingState.furtherStudyIsNotesMode = true
                                    state.currentTab = MainAppTab.FURTHER_STUDY
                                },
                                onGoToFurtherStudy = {
                                    state.currentTab = MainAppTab.FURTHER_STUDY
                                }
                            )
                        }
                        MainAppTab.TTS_MANAGEMENT -> {
                            TtsManagementView(
                                swordManager = state.swordManager,
                                ttsService = state.ttsService,
                                audioPlayer = state.audioService.player,
                                onOpenManageBooks = { state.openAddBooksDialog(0) },
                                onOpenTtsSettings = { state.openAudioTtsSettingsDialog(0) }
                            )
                        }
                    }
                }

                // Global Audio Player Bar pinned to bottom of the window
                val globalAudioPlayer = state.audioService.player
                if (globalAudioPlayer.currentTrack != null || state.ttsService.isSynthesizing) {
                    AudioPlayerBar(
                        player = globalAudioPlayer,
                        modifier = Modifier.uiDiagnostics("audio-bar"),
                        isSynthesizing = state.ttsService.isSynthesizing,
                        synthesizingTitle = state.ttsService.currentReadingTitle,
                        onCancelSynthesis = { state.ttsService.stopReading(globalAudioPlayer) }
                    )
                }
            }

            // Unified Add Books dialog (Install from Remote / Installed Books / Import from Local)
            val isLocalQueueRequested = state.swordManager.isImportServiceInitialized &&
                state.swordManager.importService.isQueueDialogOpen
            if (state.showDownloadDialog || isLocalQueueRequested) {
                DownloadBibleDialog(
                    manager = state.swordManager,
                    initialTab = if (isLocalQueueRequested) 2 else state.addBooksInitialTab,
                    onDismissRequest = {
                        state.showDownloadDialog = false
                        if (state.swordManager.isImportServiceInitialized) {
                            state.swordManager.importService.isQueueDialogOpen = false
                        }
                    },
                    onOpenStudy = { book ->
                        state.swordManager.pendingStudyModule = book
                        state.currentTab = MainAppTab.FURTHER_STUDY
                    }
                )
            }

            // Unified Settings modal (Audio, TTS, Appearance)
            if (state.showTtsSettingsDialog || state.showAudioSettingsDialog) {
                TtsSettingsDialog(
                    ttsService = state.ttsService,
                    player = state.audioService.player,
                    audioService = state.audioService,
                    appearancePreferences = state.appearancePreferences,
                    onThemeModeChange = { state.setThemeMode(it) },
                    onFontSelectionChange = { state.setFontSelection(it) },
                    onCustomThemeColorsChange = { colors, persist -> state.setCustomThemeColors(colors, persist) },
                    onResetAppearance = { state.resetAppearancePreferences() },
                    initialTab = if (state.showAudioSettingsDialog) 1 else state.audioTtsSettingsInitialTab,
                    onDismiss = {
                        state.showTtsSettingsDialog = false
                        state.showAudioSettingsDialog = false
                        state.persistAppearancePreferences()
                    }
                )
            }
        }
    }
}

@Composable
private fun BibleReadingPlanView(state: PlanState) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Header Bar
        Surface(
            tonalElevation = 2.dp,
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "Bible Reading Plan Generator",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Customize book schedules, daily chapter goals, and completion strategies",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { state.openAudioTtsSettingsDialog(1) }
                    ) {
                        Text("🎧 Setup Audio Bible", fontWeight = FontWeight.SemiBold)
                    }

                    Button(
                        onClick = { state.generatePlan() },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Text("Generate Reading Plan", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Main Content: Split View (Settings on Left, Generated Plan on Right)
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Left Column: Configuration Settings
            Card(
                modifier = Modifier
                    .weight(1.05f)
                    .fillMaxHeight(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                val configScrollState = rememberTrackedScrollState(
                    sectionKey = "reading_plan_config",
                    initialValue = { state.sessionReadingState.readingPlanConfigScrollValue },
                    onSaveValue = { v -> state.sessionReadingState.readingPlanConfigScrollValue = v }
                )
                Box(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(configScrollState)
                            .padding(start = 16.dp, top = 16.dp, bottom = 16.dp, end = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                    // Section 1: Strategy Selection
                    StrategySelectionSection(state)

                    HorizontalDivider()

                    // Section 2: Chapters Per Day Configuration
                    ChaptersPerDaySection(state)

                    // Section 3: Day-of-Week Specific Book & Continuation Settings
                    if (state.selectedStrategyChoice == PlanStrategyChoice.DAY_OF_WEEK
                    ) {
                        HorizontalDivider()
                        ContinuationStrategySection(state)

                        HorizontalDivider()
                        BooksByDaySection(state)
                    }

                    HorizontalDivider()

                    // Section 4: Start Date
                    StartDateSection(state)
                    }

                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(scrollState = configScrollState),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        style = defaultScrollbarStyle().copy(
                            thickness = 10.dp,
                            unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.40f),
                            hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                        )
                    )
                }
            }

            // Right Column: Generated Plan View & Export
            Card(
                modifier = Modifier
                    .weight(1.15f)
                    .fillMaxHeight(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            ) {
                PlanResultsSection(state)
            }
        }

    }
}

@Composable
private fun StrategySelectionSection(state: PlanState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "1. Reading Strategy",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        PlanStrategyChoice.entries.forEach { choice ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        state.selectedStrategyChoice = choice
                    }
                    .padding(vertical = 4.dp, horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = state.selectedStrategyChoice == choice,
                    onClick = {
                        state.selectedStrategyChoice = choice
                    }
                )
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        text = choice.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = choice.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // If custom strategy is selected, let user pick from registered custom strategies
//        if (state.selectedStrategyChoice == PlanStrategyChoice.CUSTOM_STRATEGY) {
//            if (customStrategies.isNotEmpty()) {
//                var menuExpanded by remember { mutableStateOf(false) }
//                OutlinedCard(
//                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
//                ) {
//                    Row(
//                        modifier = Modifier
//                            .fillMaxWidth()
//                            .clickable { menuExpanded = true }
//                            .padding(12.dp),
//                        horizontalArrangement = Arrangement.SpaceBetween,
//                        verticalAlignment = Alignment.CenterVertically
//                    ) {
//                        Text(
//                            text = "Selected Custom Strategy: ${state.selectedCustomStrategyName ?: "None"}",
//                            style = MaterialTheme.typography.bodyMedium
//                        )
//                        Text("Change", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
//
//                        DropdownMenu(
//                            expanded = menuExpanded,
//                            onDismissRequest = { menuExpanded = false }
//                        ) {
//                            customStrategies.keys.forEach { name ->
//                                DropdownMenuItem(
//                                    text = { Text(name) },
//                                    onClick = {
//                                        state.selectedCustomStrategyName = name
//                                        menuExpanded = false
//                                    }
//                                )
//                            }
//                        }
//                    }
//                }
//            } else {
//                Text(
//                    text = "No additional custom strategies registered in StrategyRegistry. Using configured Day-of-Week settings.",
//                    style = MaterialTheme.typography.bodySmall,
//                    color = MaterialTheme.colorScheme.onSurfaceVariant,
//                    modifier = Modifier.padding(start = 12.dp)
//                )
//            }
//        }
    }
}

@Composable
private fun ChaptersPerDaySection(state: PlanState) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "2. Chapters Per Day",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "How many chapters are assigned per day. By default, each day is given 3 chapters, except Sunday which has 5 chapters. This makes reading the Bible in a year a breeze!",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NumberStepper(
                label = "Chapters / Day",
                value = state.chaptersPerDay,
                onValueChange = { state.chaptersPerDay = it.coerceAtLeast(1) },
                modifier = Modifier.weight(1f)
            )

            if (state.selectedStrategyChoice != PlanStrategyChoice.WEEKDAY_ONLY) {
                NumberStepper(
                    label = "Sunday Chapters",
                    value = state.chaptersOnSunday,
                    onValueChange = { state.chaptersOnSunday = it.coerceAtLeast(1) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Toggle per-day-of-week custom chapters
        if (state.selectedStrategyChoice == PlanStrategyChoice.DAY_OF_WEEK ||
            state.selectedStrategyChoice == PlanStrategyChoice.SIMPLE_SEQUENTIAL
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { state.useCustomPerDayChapters = !state.useCustomPerDayChapters }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = state.useCustomPerDayChapters,
                    onCheckedChange = { state.useCustomPerDayChapters = it }
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Configure custom chapters for each individual day of the week",
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            if (state.useCustomPerDayChapters) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DayOfWeek.entries.forEach { dow ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = dow.getDisplayName(TextStyle.FULL, Locale.getDefault()),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.width(120.dp)
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(
                                    onClick = {
                                        val current = state.perDayChapters[dow] ?: 3
                                        state.setPerDayChapter(dow, current - 1)
                                    },
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Text("-")
                                }
                                Text(
                                    text = "${state.perDayChapters[dow] ?: 3}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 12.dp)
                                )
                                OutlinedButton(
                                    onClick = {
                                        val current = state.perDayChapters[dow] ?: 3
                                        state.setPerDayChapter(dow, current + 1)
                                    },
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Text("+")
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
private fun ContinuationStrategySection(state: PlanState) {
    var menuExpanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "3. Day Completion Strategy",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "When a day's assigned reading is finished, how should readings continue?",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedCard(
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { menuExpanded = true }
                    .padding(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = state.continuationStrategyType.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text("Select ▼", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.continuationStrategyType.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    ContinuationStrategyType.entries.forEach { type ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(type.displayName, fontWeight = FontWeight.Medium)
                                    Text(
                                        type.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            },
                            onClick = {
                                state.continuationStrategyType = type
                                menuExpanded = false
                            }
                        )
                    }
                }
            }
        }

        // Custom Completion Option 1: By Day Order
        if (state.continuationStrategyType == ContinuationStrategyType.CUSTOM_DAY_ORDER
        ) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Custom Completion: By Day Order",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Configure fallback day order (e.g. if Sunday is complete, select next Wednesday reading; if Friday is done, select next Monday reading):",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    DayOfWeek.entries.forEach { fromDay ->
                        val targetDay = state.customDayOrderMapping[fromDay] ?: DayOfWeek.MONDAY
                        var dayMenuExpanded by remember { mutableStateOf(false) }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "If ${fromDay.getDisplayName(TextStyle.FULL, Locale.getDefault())} is complete →",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )

                            Box {
                                OutlinedButton(
                                    onClick = { dayMenuExpanded = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    Text("Next: ${targetDay.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ▼", fontSize = 12.sp)
                                }

                                DropdownMenu(
                                    expanded = dayMenuExpanded,
                                    onDismissRequest = { dayMenuExpanded = false }
                                ) {
                                    DayOfWeek.entries.forEach { optionDay ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    optionDay.getDisplayName(TextStyle.FULL, Locale.getDefault()),
                                                    fontWeight = if (optionDay == targetDay) FontWeight.Bold else FontWeight.Normal
                                                )
                                            },
                                            onClick = {
                                                state.customDayOrderMapping[fromDay] = optionDay
                                                dayMenuExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Custom Completion Option 2: By Book Collection
        if (state.continuationStrategyType == ContinuationStrategyType.CUSTOM_BOOK_COLLECTION) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Custom Completion: By Book Collection",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Configure fallback collection order (e.g. if Wisdom literature is done, select next reading from Gospels & Acts):",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    BookCollection.entries.forEach { fromColl ->
                        val targetColl = state.customCollectionOrderMapping[fromColl] ?: BookCollection.Gospels_Acts
                        var collMenuExpanded by remember { mutableStateOf(false) }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "If ${fromColl.name.replace("_", " ")} is done →",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )

                            Box {
                                OutlinedButton(
                                    onClick = { collMenuExpanded = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    Text("Next: ${targetColl.name.replace("_", " ")} ▼", fontSize = 12.sp)
                                }

                                DropdownMenu(
                                    expanded = collMenuExpanded,
                                    onDismissRequest = { collMenuExpanded = false }
                                ) {
                                    BookCollection.entries.forEach { optionColl ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    optionColl.name.replace("_", " "),
                                                    fontWeight = if (optionColl == targetColl) FontWeight.Bold else FontWeight.Normal
                                                )
                                            },
                                            onClick = {
                                                state.customCollectionOrderMapping[fromColl] = optionColl
                                                collMenuExpanded = false
                                            }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BooksByDaySection(state: PlanState) {
    var showBookPicker by remember { mutableStateOf(false) }
    var showCollectionPicker by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "4. Books Assigned on Specific Days",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            TextButton(onClick = { state.resetToCanonicalSchedule() }) {
                Text("Reset Canonical", style = MaterialTheme.typography.bodySmall)
            }
        }

        // Day of Week Tabs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            DayOfWeek.entries.forEach { dow ->
                val isSelected = state.activeDayOfWeek == dow
                val booksCount = state.booksByDay[dow]?.size ?: 0

                FilterChip(
                    selected = isSelected,
                    onClick = { state.activeDayOfWeek = dow },
                    label = {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(vertical = 2.dp)
                        ) {
                            Text(
                                text = dow.getDisplayName(TextStyle.SHORT, Locale.getDefault()),
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                            Text(
                                text = "$booksCount bks",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                color = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Active Day Info & Actions
        val activeDow = state.activeDayOfWeek
        val assignedBooks = state.booksByDay[activeDow] ?: emptyList()
        val totalChapters = state.getTotalChaptersForDay(activeDow)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${activeDow.getDisplayName(TextStyle.FULL, Locale.getDefault())}: ${assignedBooks.size} books, $totalChapters chapters",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // Add Collection Button
                Box {
                    OutlinedButton(
                        onClick = { showCollectionPicker = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("+ Collection", style = MaterialTheme.typography.bodySmall)
                    }

                    DropdownMenu(
                        expanded = showCollectionPicker,
                        onDismissRequest = { showCollectionPicker = false }
                    ) {
                        BookCollection.entries.forEach { collection ->
                            DropdownMenuItem(
                                text = { Text(collection.name.replace("_", " ")) },
                                onClick = {
                                    state.addCollectionToDay(activeDow, collection)
                                    showCollectionPicker = false
                                }
                            )
                        }
                    }
                }

                // Add Book Button
                Box {
                    Button(
                        onClick = { showBookPicker = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("+ Book", style = MaterialTheme.typography.bodySmall)
                    }

                    DropdownMenu(
                        expanded = showBookPicker,
                        onDismissRequest = { showBookPicker = false }
                    ) {
                        Bible.getBooksInOrder().forEach { book ->
                            val alreadyAssigned = assignedBooks.contains(book)
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(book.bookName)
                                        Spacer(Modifier.width(12.dp))
                                        Text(
                                            if (alreadyAssigned) "✓ Added" else "${book.chapters} ch",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (alreadyAssigned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                onClick = {
                                    if (alreadyAssigned) {
                                        state.removeBookFromDay(activeDow, book)
                                    } else {
                                        state.addBookToDay(activeDow, book)
                                    }
                                }
                            )
                        }
                    }
                }

                // Clear Day
                OutlinedButton(
                    onClick = { state.clearDay(activeDow) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("Clear", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }

        // Assigned Books Display (Flow of Chips)
        if (assignedBooks.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                    .padding(20.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "No books assigned to ${activeDow.getDisplayName(TextStyle.FULL, Locale.getDefault())}. Use '+ Collection' or '+ Book' to assign books.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                assignedBooks.forEach { book ->
                    key(book) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.padding(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
                            ) {
                                Text(
                                    text = "${book.bookName} (${book.chapters})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Spacer(Modifier.width(6.dp))
                                val iconColor = MaterialTheme.colorScheme.onSecondaryContainer
                                Box(
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clip(CircleShape)
                                        .background(iconColor.copy(alpha = 0.15f))
                                        .clickable(onClickLabel = "Remove ${book.bookName}") {
                                            state.removeBookFromDay(activeDow, book)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Canvas(modifier = Modifier.size(8.dp)) {
                                        val strokeWidth = 1.6.dp.toPx()
                                        drawLine(
                                            color = iconColor,
                                            start = Offset(0f, 0f),
                                            end = Offset(size.width, size.height),
                                            strokeWidth = strokeWidth,
                                            cap = StrokeCap.Round
                                        )
                                        drawLine(
                                            color = iconColor,
                                            start = Offset(size.width, 0f),
                                            end = Offset(0f, size.height),
                                            strokeWidth = strokeWidth,
                                            cap = StrokeCap.Round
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
private fun StartDateSection(state: PlanState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "5. Plan Start Date",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            NumberStepper(
                label = "Year",
                value = state.startDate.year,
                onValueChange = { newYear ->
                    state.startDate = LocalDate.of(newYear, state.startDate.monthValue, state.startDate.dayOfMonth)
                },
                modifier = Modifier.weight(1f)
            )

            NumberStepper(
                label = "Month",
                value = state.startDate.monthValue,
                onValueChange = { newMonth ->
                    val clampedMonth = newMonth.coerceIn(1, 12)
                    val maxDay = LocalDate.of(state.startDate.year, clampedMonth, 1).lengthOfMonth()
                    val clampedDay = state.startDate.dayOfMonth.coerceAtMost(maxDay)
                    state.startDate = LocalDate.of(state.startDate.year, clampedMonth, clampedDay)
                },
                modifier = Modifier.weight(1f)
            )

            NumberStepper(
                label = "Day",
                value = state.startDate.dayOfMonth,
                onValueChange = { newDay ->
                    val maxDay = state.startDate.lengthOfMonth()
                    state.startDate = LocalDate.of(state.startDate.year, state.startDate.monthValue, newDay.coerceIn(1, maxDay))
                },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun PlanResultsSection(state: PlanState) {
    val plan = state.readingPlan
    var showSaveDialog by remember { mutableStateOf(false) }

    // Save-to-file dialog
    if (showSaveDialog) {
        SavePlanToFileDialog(
            state = state,
            onDismiss = { showSaveDialog = false }
        )
    }

    if (plan == null) {
        // Empty-state: no plan generated yet
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "Generated Reading Plan",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "No Reading Plan Generated",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Configure your parameters on the left and click 'Generate Reading Plan' above to view your personalized daily schedule.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp)
                )
            }
        }
    } else {
        val (totalChapters, startDateStr, endDateStr) = remember(plan) {
            val total = plan.readings.sumOf { it.reading.size }
            val start = plan.readings.firstOrNull()?.date?.format(PLAN_DATE_FORMATTER) ?: "N/A"
            val end = plan.readings.lastOrNull()?.date?.format(PLAN_DATE_FORMATTER) ?: "N/A"
            Triple(total, start, end)
        }

        val filteredReadings = remember(plan, state.planSearchQuery) {
            if (state.planSearchQuery.isBlank()) {
                plan.readings
            } else {
                val query = state.planSearchQuery.trim().lowercase()
                plan.readings.filter { daily ->
                    daily.date.toString().lowercase().contains(query) ||
                            daily.reading.any { it.book.lowercase().contains(query) }
                }
            }
        }

        val resultsListState = rememberTrackedLazyListState(
            sectionKey = "reading_plan_results",
            initialPosition = { state.sessionReadingState.readingPlanResultsScrollPosition },
            onSavePosition = { idx, off ->
                state.sessionReadingState.readingPlanResultsScrollPosition =
                    org.bible.reading.ui.SessionScrollPosition(idx, off)
            }
        )
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = resultsListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 16.dp, bottom = 16.dp, end = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
            // ── Header ────────────────────────────────────────────────────────
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Generated Reading Plan",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Click on any day's reading to open Scripture reading view",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = "${plan.readings.size} Total Days",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // ── Summary stat cards ────────────────────────────────────────────
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatCard(
                        title = "Total Days",
                        value = "${plan.readings.size}",
                        modifier = Modifier.weight(1f)
                    )
                    StatCard(
                        title = "Total Chapters",
                        value = "$totalChapters",
                        modifier = Modifier.weight(1f)
                    )
                    StatCard(
                        title = "End Date",
                        value = plan.readings.lastOrNull()?.date?.toString() ?: "",
                        modifier = Modifier.weight(1.3f)
                    )
                }
            }

            // ── Save to File button ───────────────────────────────────────────
            item {
                Button(
                    onClick = { showSaveDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
                ) {
                    Text("💾 Save Reading Plan to File", fontWeight = FontWeight.SemiBold)
                }
            }

            // ── Search filter ─────────────────────────────────────────────────
            item {
                OutlinedTextField(
                    value = state.planSearchQuery,
                    onValueChange = { state.planSearchQuery = it },
                    label = { Text("Filter readings by book or date (e.g. Genesis or 2026-01)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // ── Result count ──────────────────────────────────────────────────
            item {
                Text(
                    text = "Showing ${filteredReadings.size} of ${plan.readings.size} days (Start: $startDateStr • End: $endDateStr)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // ── Daily reading cards ───────────────────────────────────────────
            itemsIndexed(
                items = filteredReadings,
                key = { _, daily -> daily.date }
            ) { _, daily ->
                val formattedDayDate = remember(daily.date) { daily.date.format(PLAN_DATE_FORMATTER) }
                val hasDayAudio = remember(daily, state.audioService.totalChaptersMatched) {
                    state.audioService.hasAudioForDailyReading(daily)
                }
                val groupedText = remember(daily) {
                    daily.reading.groupBy { it.book }
                        .entries.joinToString(" • ") { entry ->
                            val chapters = entry.value.map { it.chapterNumber }
                            "${entry.key} ${formatChapterRanges(chapters)}"
                        }
                }
                ElevatedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { state.viewingDailyReading = daily },
                    colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = formattedDayDate,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "${daily.reading.size} chapters",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (hasDayAudio) {
                                    FilledTonalButton(
                                        onClick = { state.audioService.playDailyReading(daily) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.height(28.dp)
                                    ) {
                                        Text("🎧 Listen", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }

                                FilledTonalButton(
                                    onClick = { state.viewingDailyReading = daily },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) {
                                    Text("Read 📖", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = groupedText,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
            }

            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scrollState = resultsListState),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                style = defaultScrollbarStyle().copy(
                    thickness = 10.dp,
                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.40f),
                    hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)
                )
            )
        }
    }
}

@Composable
private fun SavePlanToFileDialog(state: PlanState, onDismiss: () -> Unit) {
    val coroutineScope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Save Reading Plan to File",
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
                    text = "Choose a directory, file name, and format for your reading plan export.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = state.saveDirectory,
                    onValueChange = { state.saveDirectory = it },
                    label = { Text("Directory (default: ~/downloads)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = state.saveFileName,
                    onValueChange = { state.saveFileName = it },
                    label = { Text("File Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Export format chips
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
                    ExportFormat.entries.forEach { format ->
                        FilterChip(
                            selected = state.saveFormat == format,
                            onClick = { state.saveFormat = format },
                            label = { Text(format.displayName, fontSize = 12.sp) }
                        )
                    }
                }

                // Feedback / Status Message
                state.saveStatusMessage?.let { msg ->
                    val bgColor = if (state.isSaveSuccess) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                    } else {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
                    }
                    val textColor = if (state.isSaveSuccess) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    }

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

                        if (state.isSaveSuccess && state.lastSavedFile != null) {
                            TextButton(
                                onClick = {
                                    val targetFile = state.lastSavedFile ?: return@TextButton
                                    coroutineScope.launch(Dispatchers.IO) {
                                        try {
                                            if (Desktop.isDesktopSupported()) {
                                                Desktop.getDesktop().open(targetFile)
                                            }
                                        } catch (_: Exception) {}
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("Open File", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { state.savePlanToFile() },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
            ) {
                Text("Save to File", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

private fun formatChapterRanges(chapters: List<Int>): String {
    if (chapters.isEmpty()) return ""
    val sorted = chapters.sorted()
    val ranges = mutableListOf<String>()
    var rangeStart = sorted[0]
    var prev = sorted[0]

    for (i in 1 until sorted.size) {
        val curr = sorted[i]
        if (curr == prev + 1) {
            prev = curr
        } else {
            if (rangeStart == prev) ranges.add("$rangeStart") else ranges.add("$rangeStart-$prev")
            rangeStart = curr
            prev = curr
        }
    }
    if (rangeStart == prev) ranges.add("$rangeStart") else ranges.add("$rangeStart-$prev")
    return ranges.joinToString(", ")
}

@Composable
private fun StatCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun NumberStepper(
    label: String,
    value: Int,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = { onValueChange(value - 1) },
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.size(32.dp)
                ) {
                    Text("-", fontWeight = FontWeight.Bold)
                }
                Text(
                    text = "$value",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold
                )
                OutlinedButton(
                    onClick = { onValueChange(value + 1) },
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.size(32.dp)
                ) {
                    Text("+", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
