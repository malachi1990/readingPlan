package org.bible.reading.ui

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bible.reading.audio.service.AudioBibleService
import org.bible.reading.dto.Reading
import org.bible.reading.importer.model.ImportedBook
import org.bible.reading.importer.model.ImportedBookMetadata
import org.bible.reading.importer.model.ImportedChapter
import org.bible.reading.importer.sword.SwordGenBookWriter
import org.bible.reading.jsword.ChapterPassage
import org.bible.reading.jsword.ModuleBook
import org.bible.reading.jsword.RichParagraph
import org.bible.reading.jsword.RichTextSpan
import org.bible.reading.jsword.SwordManager
import org.bible.reading.notes.NotesRepository
import org.bible.reading.tts.TtsService
import org.crosswire.common.util.Language
import org.crosswire.jsword.book.BookCategory
import org.crosswire.jsword.book.BookMetaData
import org.crosswire.jsword.book.basic.AbstractPassageBook
import org.crosswire.jsword.book.basic.DefaultBookMetaData
import org.crosswire.jsword.book.filter.SourceFilter
import org.crosswire.jsword.book.sword.SwordBookDriver
import org.crosswire.jsword.book.sword.processing.RawTextToXmlProcessor
import org.crosswire.jsword.passage.DefaultKeyList
import org.crosswire.jsword.passage.Key
import org.crosswire.jsword.passage.PassageKeyFactory
import org.crosswire.jsword.versification.BibleBook
import org.crosswire.jsword.versification.system.Versifications
import org.jdom2.Content
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FurtherStudyTest {

    @Test
    fun testTabNames() {
        assertEquals("Bible Reading plan", MainAppTab.READING_PLAN.title)
        assertEquals("Further Study", MainAppTab.FURTHER_STUDY.title)
        assertEquals("Notes", MainAppTab.MANAGE_NOTES.title)
        assertEquals("TTS Management", MainAppTab.TTS_MANAGEMENT.title)
    }

    @Test
    fun testPlanStateTabSwitching() {
        val state = PlanState()
        assertEquals(MainAppTab.READING_PLAN, state.currentTab)

        state.currentTab = MainAppTab.FURTHER_STUDY
        assertEquals(MainAppTab.FURTHER_STUDY, state.currentTab)

        state.currentTab = MainAppTab.MANAGE_NOTES
        assertEquals(MainAppTab.MANAGE_NOTES, state.currentTab)

        state.currentTab = MainAppTab.TTS_MANAGEMENT
        assertEquals(MainAppTab.TTS_MANAGEMENT, state.currentTab)

        state.currentTab = MainAppTab.READING_PLAN
        assertEquals(MainAppTab.READING_PLAN, state.currentTab)
    }

    @Test
    fun testSwordModulesAvailableForFurtherStudy() {
        val manager = SwordManager()
        val allModules = manager.installedBooks
        assertTrue(allModules.isNotEmpty(), "Should have installed Sword modules")

        // Check Bibles
        val bibles = manager.getInstalledBooksByCategory(BookCategory.BIBLE)
        assertTrue(bibles.isNotEmpty(), "Should have installed Bibles")

        // Test reading chapter in Bible
        val bible = bibles.first()
        val biblePassage = manager.readChapter(Reading("John", 3), bible)
        assertNotNull(biblePassage)
        assertTrue(biblePassage.verses.isNotEmpty() || biblePassage.fullText.isNotEmpty())

        // Check Commentaries if available
        val commentaries = manager.getInstalledBooksByCategory(BookCategory.COMMENTARY)
        if (commentaries.isNotEmpty()) {
            val commentary = commentaries.first()
            val commPassage = manager.readChapter(Reading("John", 3), commentary)
            assertNotNull(commPassage)
        }
    }

    @Test
    fun testParallelModuleStudy() {
        val manager = SwordManager()
        val bibles = manager.installedBibles
        if (bibles.size >= 2) {
            val primary = bibles[0]
            val secondary = bibles[1]

            val pass1 = manager.readChapter(Reading("Genesis", 1), primary)
            val pass2 = manager.readChapter(Reading("Genesis", 1), secondary)

            assertNotNull(pass1)
            assertNotNull(pass2)
            assertEquals("Genesis", pass1.bookName)
            assertEquals(1, pass1.chapterNumber)
            assertEquals("Genesis", pass2.bookName)
            assertEquals(1, pass2.chapterNumber)
        }
    }

    @Test
    fun testLocationLabel() {
        val manager = SwordManager()
        manager.installedBooks.firstOrNull()?.let { book ->
            val label = manager.getBookLocationLabel(book)
            assertTrue(label.contains("~/.sword") || label.contains("~/.bibleReadingPlan"))
        }
    }

    private fun createDummyBook(
        initials: String,
        name: String,
        langCode: String,
        category: BookCategory = BookCategory.BIBLE
    ): org.crosswire.jsword.book.Book {
        val bmd = object : DefaultBookMetaData(SwordBookDriver.instance(), name, category) {
            override fun getInitials(): String = initials
            override fun getName(): String = name
            override fun getLanguage(): Language = Language(langCode)
        }.apply {
            putProperty(BookMetaData.KEY_VERSIFICATION, "KJV")
        }
        val v11n = Versifications.instance().getVersification("KJV")
        val emptyKey = PassageKeyFactory.instance().createEmptyKeyList(v11n)
        return object : AbstractPassageBook(bmd, null) {
            override fun getGlobalKeyList(): Key = emptyKey
            override fun contains(key: Key): Boolean = false
            override fun getRawText(key: Key): String = ""
            override fun getFilter(): SourceFilter? = null
            override fun getOsis(key: Key, processor: RawTextToXmlProcessor): MutableList<Content> = mutableListOf()
            override fun setRawText(key: Key, rawData: String) {}
            override fun setAliasKey(alias: Key, source: Key) {}
        }
    }

    @Test
    fun testFilterBooksByQueryMatchesTitleInitialsAndLanguage() {
        val kjv = createDummyBook("KJV", "King James Version", "en")
        val rvr = createDummyBook("RVR1960", "Reina-Valera 1960", "es")
        val luther = createDummyBook("GerLut", "Lutherbibel 1912", "de")
        val books = listOf(kjv, rvr, luther)

        assertEquals("RVR1960", rvr.initials)
        assertTrue(luther.language?.name?.contains("German") == true)

        assertEquals(books, filterBooksByQuery(books, "   "))
        assertEquals(listOf(kjv), filterBooksByQuery(books, "james"))
        assertEquals(listOf(rvr), filterBooksByQuery(books, "  rvr1960 "))
        assertEquals(listOf(luther), filterBooksByQuery(books, "german"))
        assertTrue(filterBooksByQuery(books, "nonexistent").isEmpty())
    }

    @Test
    fun testSessionReadingStateTracksModulesChaptersAndSectionScrolls() {
        val state = PlanState()
        val session = state.sessionReadingState

        assertNull(session.furtherStudySelectedModuleInitials)
        assertNull(session.furtherStudyCategoryTabName)
        assertEquals(16, session.furtherStudyFontSizeSp)

        // Track top-level UI selections
        session.furtherStudyCategoryTabName = ModuleCategoryTab.COMMENTARIES.name
        session.furtherStudySelectedModuleInitials = "MHC"
        session.furtherStudyIsParallelMode = true
        session.furtherStudySecondaryModuleInitials = "KJV"
        session.furtherStudyIsNotesMode = true
        session.furtherStudyFontSizeSp = 18
        session.furtherStudyGenBookSearchQuery = "grace"

        // Track verse-based position per module independently
        session.saveVersePosition("MHC", bookOsis = "Rom", chapter = 8, verseFilter = 28)
        session.saveVersePosition("KJV", bookOsis = "John", chapter = 3, verseFilter = 0)

        val mhcPos = session.getModulePosition("MHC")
        assertNotNull(mhcPos)
        assertEquals("Rom", mhcPos.bookOsis)
        assertEquals(8, mhcPos.chapter)
        assertEquals(28, mhcPos.selectedVerseFilter)

        val kjvPos = session.getModulePosition("KJV")
        assertNotNull(kjvPos)
        assertEquals("John", kjvPos.bookOsis)
        assertEquals(3, kjvPos.chapter)
        assertEquals(0, kjvPos.selectedVerseFilter)

        // Track general book / dictionary section independently
        session.saveGenBookPosition("Institutes", keyIndex = 12, keyName = "Book 2 Chapter 1")
        val genPos = session.getModulePosition("Institutes")
        assertNotNull(genPos)
        assertEquals(12, genPos.selectedKeyIndex)
        assertEquals("Book 2 Chapter 1", genPos.selectedKeyName)

        // Track exact scroll positions per section independently
        val mhcSection = session.verseSectionKey("primary", "MHC", "Rom", 8, 28)
        val kjvSection = session.verseSectionKey("secondary", "KJV", "Rom", 8, 28)
        val genBookSection = session.genBookSectionKey("Institutes", 12, "Book 2 Chapter 1")

        session.saveSectionLazyScroll("$mhcSection|paras", index = 5, offset = 140)
        session.saveSectionLazyScroll("$kjvSection|verses", index = 12, offset = 45)
        session.saveSectionVerticalScroll("$genBookSection|text", value = 620)

        assertEquals(SessionScrollPosition(firstVisibleItemIndex = 5, firstVisibleItemScrollOffset = 140), session.getSectionScrollPosition("$mhcSection|paras"))
        assertEquals(SessionScrollPosition(firstVisibleItemIndex = 12, firstVisibleItemScrollOffset = 45), session.getSectionScrollPosition("$kjvSection|verses"))
        assertEquals(SessionScrollPosition(verticalScrollValue = 620), session.getSectionScrollPosition("$genBookSection|text"))
        assertEquals(SessionScrollPosition(), session.getSectionScrollPosition("unknown_section"))
    }

    @Test
    fun testSessionReadingStateTracksDailyAndReadingPlanScrolls() {
        val session = SessionReadingState()
        val day1 = LocalDate.of(2026, 3, 15)
        val day2 = LocalDate.of(2026, 3, 16)

        assertEquals(-1, session.getDailySelectedIndex(day1))
        session.saveDailySelectedIndex(day1, 1)
        session.saveDailySelectedIndex(day2, 0)
        assertEquals(1, session.getDailySelectedIndex(day1))
        assertEquals(0, session.getDailySelectedIndex(day2))

        session.saveDailyScrollPosition(day1, readingIndex = 1, index = 0, offset = 380)
        session.saveDailyScrollPosition(day1, readingIndex = -1, index = 2, offset = 95)
        assertEquals(SessionScrollPosition(0, 380), session.getDailyScrollPosition(day1, 1))
        assertEquals(SessionScrollPosition(2, 95), session.getDailyScrollPosition(day1, -1))
        assertEquals(SessionScrollPosition(), session.getDailyScrollPosition(day2, 0))

        session.readingPlanConfigScrollValue = 250
        session.readingPlanResultsScrollPosition = SessionScrollPosition(firstVisibleItemIndex = 14, firstVisibleItemScrollOffset = 60)
        assertEquals(250, session.readingPlanConfigScrollValue)
        assertEquals(SessionScrollPosition(14, 60), session.readingPlanResultsScrollPosition)
    }

    @Test
    fun testParseQuickReferenceResolvesBookChapterAndVerse() {
        val moduleBooks = listOf(
            ModuleBook(BibleBook.GEN, "Genesis", 50, (1..50).toList()),
            ModuleBook(BibleBook.JOHN, "John", 21, (1..21).toList()),
            ModuleBook(BibleBook.ROM, "Romans", 16, (1..16).toList())
        )

        assertEquals(Triple(2, 8, 28), parseQuickReference("Rom 8:28", moduleBooks))
        assertEquals(Triple(1, 3, 0), parseQuickReference("John 3", moduleBooks))
        assertEquals(Triple(0, 1, 0), parseQuickReference("Genesis", moduleBooks))
        assertNull(parseQuickReference("NonexistentBook 1:1", moduleBooks))
    }

    @Test
    fun testStripDuplicateLeadingTitleParagraph() {
        assertEquals(
            listOf("First body paragraph.", "Second body paragraph."),
            stripDuplicateLeadingTitleParagraph(
                listOf("Chapter 1:   The Den", "First body paragraph.", "Second body paragraph."),
                "Chapter 1: The Den"
            )
        )

        assertEquals(
            listOf("Opening paragraph.", "Next paragraph."),
            stripDuplicateLeadingTitleParagraph(
                listOf("Opening paragraph.", "Next paragraph."),
                "Chapter 1: The Den"
            )
        )

        // Preserve single-paragraph content even if it matches the title
        val single = listOf("Preface")
        assertEquals(single, stripDuplicateLeadingTitleParagraph(single, "Preface"))

        val flavelParas = listOf(
            "CHAPTER IV",
            "Wherein the spring and causes of sinful fear are searched out, and the evils of such fears thence discovered",
            "Sect. 1. Having shewed the nature of fear..."
        )
        val truncatedTitle =
            "CHAP. IV: Wherein the spring and causes of sinful fear are searched out, and the evils of such fears"
        assertEquals(
            listOf("Sect. 1. Having shewed the nature of fear..."),
            stripDuplicateLeadingTitleParagraph(flavelParas, truncatedTitle)
        )
        val richParas = flavelParas.map { RichParagraph(spans = listOf(RichTextSpan(text = it))) }
        assertEquals(
            listOf("Sect. 1. Having shewed the nature of fear..."),
            stripDuplicateLeadingRichTitleParagraph(richParas, truncatedTitle).map { it.plainText }
        )
    }

    @Test
    fun testFilterIndexedSectionsSupportsLargeWorksWithoutTruncation() {
        val totalSections = 2500
        val sections = (1..totalSections).map { "Chapter $it" }

        // Blank / whitespace queries return every entry without an 80/100/1000 cap
        val allEntries = filterIndexedSections(sections, "") { it }
        assertEquals(totalSections, allEntries.size)
        assertEquals(IndexedValue(0, "Chapter 1"), allEntries.first())
        assertEquals(IndexedValue(totalSections - 1, "Chapter $totalSections"), allEntries.last())

        val whitespaceEntries = filterIndexedSections(sections, "   ") { it }
        assertEquals(totalSections, whitespaceEntries.size)

        // Filtered results preserve original 0-based indices for direct selection
        val filtered = filterIndexedSections(sections, "  chapter 249 ") { it }
        assertEquals(11, filtered.size) // Chapter 249, Chapter 2490..2499
        assertEquals(IndexedValue(248, "Chapter 249"), filtered.first())
        assertEquals(IndexedValue(2498, "Chapter 2499"), filtered.last())

        // Entries beyond 1,000 remain searchable and retain their true index
        val tailMatch = filterIndexedSections(sections, "2500") { it }
        assertEquals(listOf(IndexedValue(2499, "Chapter 2500")), tailMatch)

        // Large verse-based chapter lists also remain intact
        val largeModuleBook = ModuleBook(BibleBook.PS, "Psalms", 150, (1..150).toList())
        assertEquals(150, largeModuleBook.chapters.size)
        assertEquals(150, largeModuleBook.chapters.last())
    }

    private fun writeTinyWav(file: File, sampleRate: Float = 8000f) {
        val numFrames = (sampleRate * 0.5f).toInt()
        val format = AudioFormat(sampleRate, 16, 1, true, false)
        val pcmData = ByteArray(numFrames * 2)
        val ais = AudioInputStream(ByteArrayInputStream(pcmData), format, numFrames.toLong())
        AudioSystem.write(ais, AudioFileFormat.Type.WAVE, file)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun extractAllNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val sceneField = scene.javaClass.getDeclaredField("scene").apply { isAccessible = true }
        val composeScene = sceneField.get(scene)
        val mainOwnerField = composeScene.javaClass.getDeclaredField("mainOwner").apply { isAccessible = true }
        val layersField = composeScene.javaClass.getDeclaredField("layers").apply { isAccessible = true }

        fun extractSemanticsOwner(rootNodeOwner: Any): SemanticsOwner? {
            val method = generateSequence<Class<*>>(rootNodeOwner.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredMethod("getSemanticsOwner") }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
            return method?.invoke(rootNodeOwner) as? SemanticsOwner
        }

        val owners = mutableListOf<SemanticsOwner>()
        mainOwnerField.get(composeScene)?.let { extractSemanticsOwner(it) }?.let { owners.add(it) }
        val layers = (layersField.get(composeScene) as? Iterable<*>) ?: emptyList<Any>()
        for (layer in layers) {
            if (layer == null) continue
            val ownerField = generateSequence<Class<*>>(layer.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredField("owner") }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
            val layerOwner = ownerField?.get(layer) ?: continue
            extractSemanticsOwner(layerOwner)?.let { owners.add(it) }
        }
        return owners.flatMap { it.getAllSemanticsNodes(false) }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun clickNodeWithText(scene: ImageComposeScene, text: String, currentTimeNs: Long): Long {
        val node = extractAllNodes(scene).first { n ->
            n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                ?.any { it.text == text } == true
        }
        val bounds = node.boundsInWindow
        val center = Offset((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
        scene.sendPointerEvent(PointerEventType.Move, center)
        scene.sendPointerEvent(
            PointerEventType.Press,
            center,
            buttons = PointerButtons(isPrimaryPressed = true),
            button = PointerButton.Primary
        )
        scene.sendPointerEvent(
            PointerEventType.Release,
            center,
            buttons = PointerButtons(isPrimaryPressed = false),
            button = PointerButton.Primary
        )
        var t = currentTimeNs + 16_000_000L
        scene.render(t)
        t += 16_000_000L
        scene.render(t)
        return t
    }

    @Test
    fun testBibleListenModeHelpersAndTrackMatching() = runBlocking {
        val appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_audio_app")
        }.toFile().apply { deleteOnExit() }
        val audioDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_audio_files")
        }.toFile().apply { deleteOnExit() }
        writeTinyWav(File(audioDir, "01_Genesis_01.wav"))
        writeTinyWav(File(audioDir, "09_1Samuel_03.wav"))

        val audioService = AudioBibleService(appDir)
        val bibleBook = createDummyBook("KJV", "King James Version", "en", BookCategory.BIBLE)
        val commentaryBook = createDummyBook("MHC", "Matthew Henry Commentary", "en", BookCategory.COMMENTARY)

        // Before configuration, audio Bible is not available
        assertFalse(audioService.isConfigured)
        assertFalse(isAudioBibleAvailableForModule(bibleBook, audioService))
        assertFalse(isAudioBibleAvailableForModule(bibleBook, null))
        assertFalse(shouldUseAudioBibleForBook(bibleBook, audioService, BibleChapterListenMode.AUDIO_BIBLE))

        // Configure and scan audio files
        audioService.setAudioDirectory(audioDir.absolutePath)
        audioService.rescan()
        assertTrue(audioService.isConfigured)

        assertTrue(isAudioBibleAvailableForModule(bibleBook, audioService))
        assertFalse(isAudioBibleAvailableForModule(commentaryBook, audioService))

        assertFalse(shouldUseAudioBibleForBook(bibleBook, audioService, BibleChapterListenMode.TEXT_TO_SPEECH))
        assertTrue(shouldUseAudioBibleForBook(bibleBook, audioService, BibleChapterListenMode.AUDIO_BIBLE))
        assertFalse(shouldUseAudioBibleForBook(commentaryBook, audioService, BibleChapterListenMode.AUDIO_BIBLE))

        // Direct book name match
        val genPassage = ChapterPassage("Genesis", 1, emptyList(), "In the beginning...")
        val genTrack = findAudioTrackForPassage(audioService, genPassage, ModuleBook(BibleBook.GEN, "Genesis", 50, (1..50).toList()))
        assertNotNull(genTrack)
        assertEquals("Genesis 1", genTrack.title)

        // Roman-numeral book name falls back to OSIS ("1Sam")
        val samPassage = ChapterPassage("I Samuel", 3, emptyList(), "And the child Samuel...")
        val samTrack = findAudioTrackForPassage(audioService, samPassage, ModuleBook(BibleBook.SAM1, "I Samuel", 31, (1..31).toList()))
        assertNotNull(samTrack)
        assertEquals("1 Samuel 3", samTrack.title)

        // Missing chapter returns null
        val missingPassage = ChapterPassage("Exodus", 2, emptyList(), "And there went a man...")
        assertNull(findAudioTrackForPassage(audioService, missingPassage, ModuleBook(BibleBook.EXOD, "Exodus", 40, (1..40).toList())))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testFurtherStudyListenModeUiTogglesVerseTtsAndPlaysAudioBible() = runBlocking {
        val manager = SwordManager()
        val bible = manager.installedBibles.firstOrNull() ?: return@runBlocking
        val firstBook = manager.getModuleBooks(bible).firstOrNull() ?: return@runBlocking
        val firstChapter = firstBook.chapters.firstOrNull() ?: 1

        val appDirNoAudio = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_ui_no_audio")
        }.toFile().apply { deleteOnExit() }
        val unconfiguredAudioService = AudioBibleService(appDirNoAudio)
        val ttsServiceNoAudio = TtsService(appDirNoAudio)
        val notesRepoNoAudio = NotesRepository(appDirNoAudio)
        val sessionNoAudio = SessionReadingState().apply {
            furtherStudySelectedModuleInitials = bible.initials
        }

        // 1. Without configured audio Bible, the Listen selector is not displayed
        val noAudioScene = ImageComposeScene(
            width = 1280,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            FurtherStudyView(
                manager = manager,
                ttsService = ttsServiceNoAudio,
                audioPlayer = unconfiguredAudioService.player,
                audioService = unconfiguredAudioService,
                sessionState = sessionNoAudio,
                notesRepository = notesRepoNoAudio,
                onOpenDownload = {},
                onOpenTtsSettings = {}
            )
        }
        try {
            noAudioScene.render(0L)
            val texts = extractAllNodes(noAudioScene).flatMap { node ->
                node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
            }
            assertFalse(texts.any { it.contains("Audio Bible") })
        } finally {
            noAudioScene.close()
        }

        // 2. With configured audio Bible, verify toggle, verse TTS button removal, and Audio Bible playback
        val appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_ui_audio")
        }.toFile().apply { deleteOnExit() }
        val audioDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_ui_wavs")
        }.toFile().apply { deleteOnExit() }
        writeTinyWav(File(audioDir, "${firstBook.bibleBook.osis}_$firstChapter.wav"))

        val audioService = AudioBibleService(appDir)
        audioService.setAudioDirectory(audioDir.absolutePath)
        audioService.rescan()
        assertTrue(audioService.isConfigured)

        val ttsService = TtsService(appDir)
        val notesRepo = NotesRepository(appDir)
        val sessionState = SessionReadingState().apply {
            furtherStudySelectedModuleInitials = bible.initials
        }

        val scene = ImageComposeScene(
            width = 1280,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            FurtherStudyView(
                manager = manager,
                ttsService = ttsService,
                audioPlayer = audioService.player,
                audioService = audioService,
                sessionState = sessionState,
                notesRepository = notesRepo,
                onOpenDownload = {},
                onOpenTtsSettings = {}
            )
        }
        try {
            var t = 0L
            // Pump frames until async IO loads the Bible module's first chapter
            repeat(40) {
                scene.render(t)
                val currentTexts = extractAllNodes(scene).flatMap { node ->
                    node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
                }
                if ("🔊 Read Chapter" in currentTexts) return@repeat
                Thread.sleep(50)
                t += 50_000_000L
            }

            fun allTexts(): List<String> = extractAllNodes(scene).flatMap { node ->
                node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
            }

            val initialTexts = allTexts()
            assertTrue("🎧 Audio Bible" in initialTexts, "Listen mode selector should display Audio Bible option")
            assertTrue("🔊 Text to Speech" in initialTexts, "Listen mode selector should display Text to Speech option")
            assertTrue(initialTexts.count { it == "🔊" } > 0, "Verse-by-verse TTS buttons should appear in TTS mode")
            assertTrue("💾 Save" in initialTexts, "Save TTS button should appear in TTS mode")

            // Switch to Audio Bible mode
            t = clickNodeWithText(scene, "🎧 Audio Bible", t)
            assertEquals(BibleChapterListenMode.AUDIO_BIBLE, sessionState.furtherStudyListenMode)

            val audioModeTexts = allTexts()
            assertEquals(0, audioModeTexts.count { it == "🔊" }, "Verse-by-verse TTS buttons must be removed in Audio Bible mode")
            assertFalse("💾 Save" in audioModeTexts, "Save TTS button should be hidden in Audio Bible mode")
            assertTrue("🔊 Read Chapter" in audioModeTexts, "Read Chapter button should remain visible in Audio Bible mode")

            // Click Read Chapter -> should play Audio Bible track instead of TTS
            t = clickNodeWithText(scene, "🔊 Read Chapter", t)
            val expectedTitle = audioService.findTrackForReading(Reading(firstBook.bibleBook.osis, firstChapter))?.title
            assertNotNull(expectedTitle)
            assertEquals(expectedTitle, audioService.player.currentTrack?.title)
            assertFalse(ttsService.isSynthesizing)

            audioService.player.stop()

            // Switch back to Text to Speech mode -> verse TTS buttons return
            t = clickNodeWithText(scene, "🔊 Text to Speech", t)
            assertEquals(BibleChapterListenMode.TEXT_TO_SPEECH, sessionState.furtherStudyListenMode)
            val ttsModeTexts = allTexts()
            assertTrue(ttsModeTexts.count { it == "🔊" } > 0, "Verse-by-verse TTS buttons should return in TTS mode")
            assertTrue("💾 Save" in ttsModeTexts)
        } finally {
            audioService.player.stop()
            scene.close()
        }
    }

    @Test
    fun testKeyTreeDepthOnHierarchicalGenBook() = runBlocking {
        val tempAppDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_tree_depth")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempAppDir)
        val book = ImportedBook(
            metadata = ImportedBookMetadata(title = "Tree Hierarchy Test", author = "Tester"),
            chapters = listOf(
                ImportedChapter(id = "c1", title = "Council I", rawContent = "Council I", order = 0, parentId = null),
                ImportedChapter(id = "c1_intro", title = "Historical Introduction", rawContent = "Intro", order = 1, parentId = "c1"),
                ImportedChapter(id = "c1_canons", title = "The Canons", rawContent = "Canons", order = 2, parentId = "c1"),
                ImportedChapter(id = "c1_can1", title = "Canon I", rawContent = "Canon I body", order = 3, parentId = "c1_canons"),
                ImportedChapter(id = "c1_can2", title = "Canon II", rawContent = "Canon II body", order = 4, parentId = "c1_canons"),
                ImportedChapter(id = "c2", title = "Council II", rawContent = "Council II", order = 5, parentId = null),
                ImportedChapter(id = "c2_canons", title = "Canons of Constantinople", rawContent = "Constantinople", order = 6, parentId = "c2"),
                ImportedChapter(id = "c2_can1", title = "Canon I (Council II)", rawContent = "Canon I body", order = 7, parentId = "c2_canons")
            )
        )
        val compiled = SwordGenBookWriter.write(tempAppDir, book, preferredInitials = "TreeHierTest")
        manager.refreshInstalledBooks()
        val installed = manager.installedBooks.firstOrNull { it.initials.equals(compiled.initials, ignoreCase = true) }
        assertNotNull(installed, "Expected compiled GenBook ${compiled.initials} to be loaded by SwordManager")

        val keys = manager.getBookKeys(installed)
        assertEquals(
            listOf(
                "Council I",
                "Historical Introduction",
                "The Canons",
                "Canon I",
                "Canon II",
                "Council II",
                "Canons of Constantinople",
                "Canon I (Council II)"
            ),
            keys.map { it.name }
        )
        assertEquals(listOf(0, 1, 1, 2, 2, 0, 1, 2), keys.map { keyTreeDepth(it) })
        assertEquals(2, keys[0].childCount)
        assertEquals(0, keys[1].childCount)
        assertEquals(2, keys[2].childCount)
    }

    @Test
    fun testKeyTreeDepthGuardsCyclesAndWriterSanitizesParentCycles() = runBlocking {
        // 1. Cyclic Key.parent chain must terminate safely via guard in keyTreeDepth
        lateinit var nodeA: Key
        lateinit var nodeB: Key
        nodeA = object : DefaultKeyList(null, "Node A") {
            override fun getParent(): Key = nodeB
        }
        nodeB = object : DefaultKeyList(null, "Node B") {
            override fun getParent(): Key = nodeA
        }
        val depth = keyTreeDepth(nodeA)
        assertTrue(depth in 1..16, "keyTreeDepth must terminate via cycle guard, got $depth")

        // 2. Cyclic / self-referencing parentId values in ImportedBook fall back to root cleanly in SwordGenBookWriter
        val tempAppDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_cycle_writer")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempAppDir)
        val cyclicBook = ImportedBook(
            metadata = ImportedBookMetadata(title = "Cyclic Parent Safety", author = "Tester"),
            chapters = listOf(
                ImportedChapter(id = "self", title = "Self Parent", rawContent = "<p>Self body</p>", order = 1, parentId = "self"),
                ImportedChapter(id = "cycA", title = "Cycle A", rawContent = "<p>A body</p>", order = 2, parentId = "cycB"),
                ImportedChapter(id = "cycB", title = "Cycle B", rawContent = "<p>B body</p>", order = 3, parentId = "cycA")
            )
        )
        val compiled = SwordGenBookWriter.write(tempAppDir, cyclicBook, preferredInitials = "CycleSafe")
        manager.refreshInstalledBooks()
        val installed = manager.installedBooks.firstOrNull { it.initials.equals(compiled.initials, ignoreCase = true) }
        assertNotNull(installed)
        val keys = manager.getBookKeys(installed)
        assertEquals(listOf("Self Parent", "Cycle A", "Cycle B"), keys.map { it.name })
        assertEquals(listOf(0, 0, 0), keys.map { keyTreeDepth(it) })
    }

    @Test
    fun testFilterStudyModulesMatchesNameInitialsLanguageAndCategory() {
        val kjv = createDummyBook("KJV", "King James Version", "en", BookCategory.BIBLE)
        val mhc = createDummyBook("MHC", "Matthew Henry Commentary", "en", BookCategory.COMMENTARY)
        val councils = createDummyBook("SEVEN", "The Seven Ecumenical Councils", "en", BookCategory.GENERAL_BOOK)
        val luther = createDummyBook("GerLut", "Lutherbibel 1912", "de", BookCategory.BIBLE)
        val all = listOf(kjv, mhc, councils, luther)

        assertEquals(all, filterStudyModules(all, ""))
        assertEquals(all, filterStudyModules(all, "   "))
        assertEquals(listOf(kjv), filterStudyModules(all, "james"))
        assertEquals(listOf(mhc), filterStudyModules(all, "  mhc "))
        assertEquals(listOf(luther), filterStudyModules(all, "german"))
        assertEquals(listOf(councils), filterStudyModules(all, "general book"))
        assertEquals(listOf(mhc), filterStudyModules(all, "commentary"))
        assertTrue(filterStudyModules(all, "nonexistent_module_xyz").isEmpty())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testFurtherStudyModuleDropdownFiltersAndSelectsModule() = runBlocking {
        val appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_module_filter")
        }.toFile().apply { deleteOnExit() }
        val modA = SwordGenBookWriter.write(
            appDir,
            ImportedBook(
                metadata = ImportedBookMetadata(title = "Calvin Sermons FilterTokenA", author = "Calvin"),
                chapters = listOf(ImportedChapter(id = "a1", title = "Sermon 1", rawContent = "<p>Alpha content</p>", order = 1))
            ),
            preferredInitials = "FILTERMODA"
        )
        val modB = SwordGenBookWriter.write(
            appDir,
            ImportedBook(
                metadata = ImportedBookMetadata(title = "Geneva Catechism FilterTokenB", author = "Calvin"),
                chapters = listOf(ImportedChapter(id = "b1", title = "Question 1", rawContent = "<p>Beta content</p>", order = 1))
            ),
            preferredInitials = "FILTERMODB"
        )
        val modC = SwordGenBookWriter.write(
            appDir,
            ImportedBook(
                metadata = ImportedBookMetadata(title = "Augustine Confessions FilterTokenC", author = "Augustine"),
                chapters = listOf(ImportedChapter(id = "c1", title = "Book 1", rawContent = "<p>Gamma content</p>", order = 1))
            ),
            preferredInitials = "FILTERMODC"
        )
        val manager = SwordManager(appDir = appDir)
        val ttsService = TtsService(appDir)
        val audioService = AudioBibleService(appDir)
        val notesRepo = NotesRepository(appDir)
        val sessionState = SessionReadingState().apply {
            furtherStudySelectedModuleInitials = modA.initials
        }

        val scene = ImageComposeScene(
            width = 1280,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            FurtherStudyView(
                manager = manager,
                ttsService = ttsService,
                audioPlayer = audioService.player,
                audioService = audioService,
                sessionState = sessionState,
                notesRepository = notesRepo,
                onOpenDownload = {},
                onOpenTtsSettings = {}
            )
        }
        try {
            var t = 0L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            fun allTexts(): List<String> = extractAllNodes(scene)
                .filter { it.layoutInfo.isPlaced }
                .flatMap { node ->
                    node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
                }

            // Open primary module dropdown card
            t = clickNodeWithText(scene, "Module: Calvin Sermons FilterTokenA", t)

            val totalModules = manager.installedBooks.size
            val openedTexts = allTexts()
            assertTrue(
                openedTexts.any { it.contains("$totalModules module") },
                "Filter popup should show total module count ($totalModules) in: $openedTexts"
            )

            fun findFilterField(): SemanticsNode = extractAllNodes(scene).last { n ->
                n.config.getOrElseNullable(SemanticsProperties.EditableText) { null } != null &&
                    SemanticsActions.SetText in n.config
            }

            // Type filter query into the popup's OutlinedTextField
            val setFirstResult = findFilterField().config[SemanticsActions.SetText].action?.invoke(AnnotatedString("FilterToken"))
            assertEquals(true, setFirstResult, "First SetText should succeed")
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            val groupTexts = allTexts()
            assertTrue(
                "3 of $totalModules modules" in groupTexts,
                "Expected filtered count '3 of $totalModules modules' in: $groupTexts"
            )
            assertTrue("Geneva Catechism FilterTokenB" in groupTexts)
            assertTrue("Augustine Confessions FilterTokenC" in groupTexts)

            // Clear filter via "✕" button, then filter by module initials (FILTERMODB)
            val clearTextNode = extractAllNodes(scene).first { n ->
                n.config.getOrElseNullable(SemanticsProperties.Text) { null }?.any { it.text == "✕" } == true
            }
            val clearNode = generateSequence(clearTextNode) { it.parent }.first { SemanticsActions.OnClick in it.config }
            assertEquals(true, clearNode.config[SemanticsActions.OnClick].action?.invoke())
            Snapshot.sendApplyNotifications()
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)
            assertTrue("$totalModules modules" in allTexts(), "Clicking clear should restore full module count in: ${allTexts()}")

            val setSecondResult = findFilterField().config[SemanticsActions.SetText].action?.invoke(AnnotatedString(modB.initials))
            Snapshot.sendApplyNotifications()
            assertEquals(true, setSecondResult, "Second SetText should succeed")
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            val filteredTexts = allTexts()
            assertTrue(
                "1 of $totalModules modules" in filteredTexts,
                "Expected filtered count '1 of $totalModules modules' in: $filteredTexts"
            )
            assertTrue(
                "Geneva Catechism FilterTokenB" in filteredTexts,
                "Matching module should appear when filtering by initials (${modB.initials})"
            )
            // Verify non-matching module node is deactivated/removed from active semantics tree
            val activeItemCount = extractAllNodes(scene)
                .filter { n ->
                    n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                        ?.any { it.text == "Augustine Confessions FilterTokenC" } == true
                }
            assertTrue(
                activeItemCount.isEmpty() || activeItemCount.none { it.boundsInWindow.height > 0f && it.config.contains(SemanticsActions.OnClick) },
                "Non-matching module should not be clickable/active after narrowing filter"
            )

            // Click filtered module to select it and close popup
            val targetTextNode = extractAllNodes(scene).first { n ->
                n.layoutInfo.isPlaced &&
                    n.config.getOrElseNullable(SemanticsProperties.Text) { null }?.any { it.text == "Geneva Catechism FilterTokenB" } == true
            }
            val targetRow = generateSequence(targetTextNode) { it.parent }.first { SemanticsActions.OnClick in it.config }
            assertEquals(true, targetRow.config[SemanticsActions.OnClick].action?.invoke())
            Snapshot.sendApplyNotifications()
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)
            assertEquals(modB.initials, sessionState.furtherStudySelectedModuleInitials)
            val afterSelectTexts = allTexts()
            assertTrue(
                "Module: Geneva Catechism FilterTokenB" in afterSelectTexts,
                "Selected module label should update in header bar"
            )
        } finally {
            scene.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    @Test
    fun testFurtherStudyTtsStatusBarTextIsSelectable() = runBlocking {
        val appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_tts_status_sel")
        }.toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = appDir)
        val ttsService = TtsService(appDir)
        val audioService = AudioBibleService(appDir)
        ttsService.readParagraph("Sec", "Sub", 0, "", audioService.player)
        val expectedMsg = assertNotNull(ttsService.statusMessage)
        val notesRepo = NotesRepository(appDir)
        val sessionState = SessionReadingState()
        var copiedEntry: ClipEntry? = null
        val fakeClipboard = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = copiedEntry
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                copiedEntry = clipEntry
            }
            override val nativeClipboard: NativeClipboard
                get() = throw UnsupportedOperationException("not needed")
        }

        val scene = ImageComposeScene(
            width = 1280,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            CompositionLocalProvider(LocalClipboard provides fakeClipboard) {
                FurtherStudyView(
                    manager = manager,
                    ttsService = ttsService,
                    audioPlayer = audioService.player,
                    audioService = audioService,
                    sessionState = sessionState,
                    notesRepository = notesRepo,
                    onOpenDownload = {},
                    onOpenTtsSettings = {}
                )
            }
        }
        try {
            var t = 0L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            val statusNode = extractAllNodes(scene).first { n ->
                n.layoutInfo.isPlaced &&
                    n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                        ?.any { it.text == expectedMsg } == true
            }
            val bounds = statusNode.boundsInWindow
            val y = (bounds.top + bounds.bottom) / 2f
            val start = Offset(bounds.left + 1f, y)
            val end = Offset(bounds.right - 1f, y)

            scene.sendPointerEvent(PointerEventType.Move, start)
            scene.sendPointerEvent(PointerEventType.Press, start, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(bounds.left + 30f, y), buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, end, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, end, buttons = PointerButtons(isPrimaryPressed = false), button = PointerButton.Primary)
            t += 16_000_000L
            scene.render(t)

            scene.sendKeyEvent(KeyEvent(ComposeKey.C, KeyEventType.KeyDown, isCtrlPressed = true))
            scene.sendKeyEvent(KeyEvent(ComposeKey.C, KeyEventType.KeyUp, isCtrlPressed = true))
            t += 16_000_000L
            scene.render(t)

            val transferable = copiedEntry?.nativeClipEntry as? java.awt.datatransfer.Transferable
            val copiedText = transferable?.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
            assertEquals(expectedMsg, copiedText)
        } finally {
            scene.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testFurtherStudyTextAreaDisplaysAndScrollsWithScrollbar() = runBlocking {
        // 1. General Book rich paragraph text area displays scrollbar and scrolls when dragged
        val genBookAppDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_genbook_scrollbar")
        }.toFile().apply { deleteOnExit() }
        val longBody = (1..40).joinToString("") { idx ->
            "<p>Paragraph $idx: Verily this is a long test paragraph to guarantee vertical overflow in the reading pane.</p>"
        }
        val genBook = SwordGenBookWriter.write(
            genBookAppDir,
            ImportedBook(
                metadata = ImportedBookMetadata(title = "Scrollbar GenBook Test", author = "Tester"),
                chapters = listOf(ImportedChapter(id = "ch1", title = "Long Chapter", rawContent = longBody, order = 1))
            ),
            preferredInitials = "SCRLGEN"
        )
        val genManager = SwordManager(appDir = genBookAppDir)
        val genTtsService = TtsService(genBookAppDir)
        val genAudioService = AudioBibleService(genBookAppDir)
        val genNotesRepo = NotesRepository(genBookAppDir)
        val genSession = SessionReadingState().apply {
            furtherStudySelectedModuleInitials = genBook.initials
        }

        val genScene = ImageComposeScene(
            width = 1280,
            height = 520,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            FurtherStudyView(
                manager = genManager,
                ttsService = genTtsService,
                audioPlayer = genAudioService.player,
                audioService = genAudioService,
                sessionState = genSession,
                notesRepository = genNotesRepo,
                onOpenDownload = {},
                onOpenTtsSettings = {}
            )
        }
        try {
            var t = 0L
            repeat(40) {
                genScene.render(t)
                val hasPara1 = extractAllNodes(genScene).any { node ->
                    node.layoutInfo.isPlaced &&
                        node.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { it.text.contains("Paragraph 1:") } == true
                }
                if (hasPara1) return@repeat
                Thread.sleep(50)
                t += 50_000_000L
            }

            val scrollbarNode = extractAllNodes(genScene).firstOrNull { n ->
                n.layoutInfo.isPlaced &&
                    n.config.getOrElseNullable(SemanticsProperties.TestTag) { null } == "further_study_text_scrollbar"
            }
            assertNotNull(scrollbarNode, "Expected further_study_text_scrollbar in General Book reading pane")
            val sbBounds = scrollbarNode.boundsInWindow
            assertTrue(sbBounds.width > 0f && sbBounds.height > 100f, "Scrollbar bounds should be non-trivial: $sbBounds")

            val dragX = (sbBounds.left + sbBounds.right) / 2f
            val startY = sbBounds.top + 12f
            val endY = sbBounds.bottom - 12f
            genScene.sendPointerEvent(PointerEventType.Move, Offset(dragX, startY))
            genScene.sendPointerEvent(
                PointerEventType.Press,
                Offset(dragX, startY),
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary
            )
            genScene.sendPointerEvent(
                PointerEventType.Move,
                Offset(dragX, endY),
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary
            )
            genScene.sendPointerEvent(
                PointerEventType.Release,
                Offset(dragX, endY),
                buttons = PointerButtons(isPrimaryPressed = false),
                button = PointerButton.Primary
            )
            t += 16_000_000L
            genScene.render(t)
            t += 16_000_000L
            genScene.render(t)

            val sectionKey = "${genSession.genBookSectionKey(genBook.initials, 0, "Long Chapter")}|paras"
            val savedPos = genSession.getSectionScrollPosition(sectionKey)
            assertTrue(
                savedPos.firstVisibleItemIndex > 0 || savedPos.firstVisibleItemScrollOffset > 0,
                "Dragging General Book scrollbar should scroll content (pos=$savedPos)"
            )
        } finally {
            genScene.close()
        }

        // 2. Verse-based Bible reading pane displays scrollbar and scrolls when dragged (when a Bible is installed)
        val bibleManager = SwordManager()
        val bible = bibleManager.installedBibles.firstOrNull() ?: return@runBlocking
        val firstBook = bibleManager.getModuleBooks(bible).firstOrNull() ?: return@runBlocking
        val firstChapter = firstBook.chapters.firstOrNull() ?: 1
        val bibleAppDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_bible_scrollbar")
        }.toFile().apply { deleteOnExit() }
        val bibleTts = TtsService(bibleAppDir)
        val bibleAudio = AudioBibleService(bibleAppDir)
        val bibleNotes = NotesRepository(bibleAppDir)
        val bibleSession = SessionReadingState().apply {
            furtherStudySelectedModuleInitials = bible.initials
        }

        val bibleScene = ImageComposeScene(
            width = 1280,
            height = 480,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            FurtherStudyView(
                manager = bibleManager,
                ttsService = bibleTts,
                audioPlayer = bibleAudio.player,
                audioService = bibleAudio,
                sessionState = bibleSession,
                notesRepository = bibleNotes,
                onOpenDownload = {},
                onOpenTtsSettings = {}
            )
        }
        try {
            var t = 0L
            repeat(40) {
                bibleScene.render(t)
                val loaded = extractAllNodes(bibleScene).any { node ->
                    node.layoutInfo.isPlaced &&
                        node.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { it.text == "🔊 Read Chapter" } == true
                }
                if (loaded) return@repeat
                Thread.sleep(50)
                t += 50_000_000L
            }

            val bibleScrollbar = extractAllNodes(bibleScene).firstOrNull { n ->
                n.layoutInfo.isPlaced &&
                    n.config.getOrElseNullable(SemanticsProperties.TestTag) { null } == "further_study_text_scrollbar"
            }
            assertNotNull(bibleScrollbar, "Expected further_study_text_scrollbar in Bible passage reading pane")
            val sbBounds = bibleScrollbar.boundsInWindow
            assertTrue(sbBounds.width > 0f && sbBounds.height > 80f, "Bible scrollbar bounds should be non-trivial: $sbBounds")

            val dragX = (sbBounds.left + sbBounds.right) / 2f
            val startY = sbBounds.top + 10f
            val endY = sbBounds.bottom - 10f
            bibleScene.sendPointerEvent(PointerEventType.Move, Offset(dragX, startY))
            bibleScene.sendPointerEvent(
                PointerEventType.Press,
                Offset(dragX, startY),
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary
            )
            bibleScene.sendPointerEvent(
                PointerEventType.Move,
                Offset(dragX, endY),
                buttons = PointerButtons(isPrimaryPressed = true),
                button = PointerButton.Primary
            )
            bibleScene.sendPointerEvent(
                PointerEventType.Release,
                Offset(dragX, endY),
                buttons = PointerButtons(isPrimaryPressed = false),
                button = PointerButton.Primary
            )
            t += 16_000_000L
            bibleScene.render(t)
            t += 16_000_000L
            bibleScene.render(t)

            val bibleSectionKey = "${bibleSession.verseSectionKey("primary", bible.initials, firstBook.bibleBook.osis, firstChapter, 0)}|verses"
            val bibleSavedPos = bibleSession.getSectionScrollPosition(bibleSectionKey)
            assertTrue(
                bibleSavedPos.firstVisibleItemIndex > 0 || bibleSavedPos.firstVisibleItemScrollOffset > 0,
                "Dragging Bible scrollbar should scroll verses (pos=$bibleSavedPos)"
            )
        } finally {
            bibleScene.close()
        }
    }

    @Test
    fun testResolveFurtherStudyFallbackModulePrefersSelectedBibleOrFirstInstalled() {
        val tempDir = Files.createTempDirectory("further_study_fallback_unit").toFile().apply { deleteOnExit() }
        val manager = SwordManager(appDir = tempDir)

        val bible1 = createDummyBook("B1", "Bible One", "en", BookCategory.BIBLE)
        val bible2 = createDummyBook("B2", "Bible Two", "en", BookCategory.BIBLE)
        val gen1 = createDummyBook("GEN1", "General One", "en", BookCategory.GENERAL_BOOK)

        // 1. Default Bible selected and present in installed list -> selects default Bible
        manager.selectedBible = bible2
        assertEquals(
            "B2",
            resolveFurtherStudyFallbackModule(manager, listOf(gen1, bible1, bible2))?.initials
        )

        // 2. Selected Bible missing from installed list -> falls back to first installed module
        assertEquals(
            "GEN1",
            resolveFurtherStudyFallbackModule(manager, listOf(gen1, bible1))?.initials
        )

        // 3. No default Bible selected (null) -> falls back to first installed module
        manager.selectedBible = null
        assertEquals(
            "GEN1",
            resolveFurtherStudyFallbackModule(manager, listOf(gen1, bible1, bible2))?.initials
        )

        // 4. No modules installed -> returns null
        assertNull(resolveFurtherStudyFallbackModule(manager, emptyList()))
    }

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    @Test
    fun testFurtherStudyRegeneratesDropdownOnInstallAndUninstallAndMovesToDefaultBible(): Unit = runBlocking {
        val appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_install_uninstall_ui")
        }.toFile().apply { deleteOnExit() }

        val firstCompiled = SwordGenBookWriter.write(
            appDir,
            ImportedBook(
                metadata = ImportedBookMetadata(title = "Initial Study Book Alpha", author = "Author A"),
                chapters = listOf(ImportedChapter(id = "a1", title = "Part 1", rawContent = "<p>Alpha</p>", order = 1))
            ),
            preferredInitials = "INSTMODA"
        )
        val manager = SwordManager(appDir = appDir)
        val initialInstalled = manager.installedBooks.firstOrNull {
            it.initials.equals(firstCompiled.initials, ignoreCase = true)
        }
        assertNotNull(initialInstalled)

        val ttsService = TtsService(appDir)
        val audioService = AudioBibleService(appDir)
        val notesRepo = NotesRepository(appDir)
        val sessionState = SessionReadingState().apply {
            furtherStudySelectedModuleInitials = initialInstalled.initials
        }

        val scene = ImageComposeScene(
            width = 1280,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            FurtherStudyView(
                manager = manager,
                ttsService = ttsService,
                audioPlayer = audioService.player,
                audioService = audioService,
                sessionState = sessionState,
                notesRepository = notesRepo,
                onOpenDownload = {},
                onOpenTtsSettings = {}
            )
        }

        try {
            var t = 0L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            fun allTexts(): List<String> = extractAllNodes(scene)
                .filter { it.layoutInfo.isPlaced }
                .flatMap { node ->
                    node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
                }

            val initialCount = manager.installedBooks.size
            assertTrue("$initialCount Modules Installed" in allTexts())

            // Install a second module while FurtherStudyView is active
            val secondCompiled = SwordGenBookWriter.write(
                appDir,
                ImportedBook(
                    metadata = ImportedBookMetadata(title = "Newly Installed Book Beta", author = "Author B"),
                    chapters = listOf(ImportedChapter(id = "b1", title = "Chapter 1", rawContent = "<p>Beta</p>", order = 1))
                ),
                preferredInitials = "INSTMODB"
            )
            manager.refreshInstalledBooksAsync()
            Snapshot.sendApplyNotifications()
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            val afterInstallCount = manager.installedBooks.size
            assertEquals(initialCount + 1, afterInstallCount)
            assertTrue(
                "$afterInstallCount Modules Installed" in allTexts(),
                "Header count should update after install: ${allTexts()}"
            )

            // Filter to General Books so all installed GenBooks fit cleanly in dropdown viewport
            val genTabText = allTexts().first { it.startsWith("General Books (") }
            t = clickNodeWithText(scene, genTabText, t)

            // Open primary dropdown and verify newly installed module appears
            t = clickNodeWithText(scene, "Module: Initial Study Book Alpha", t)
            val popupTextsAfterInstall = allTexts()
            assertTrue(
                "Newly Installed Book Beta" in popupTextsAfterInstall,
                "Regenerated dropdown must include newly installed module: $popupTextsAfterInstall"
            )

            // Select the newly installed module
            t = clickNodeWithText(scene, "Newly Installed Book Beta", t)
            assertEquals(secondCompiled.initials, sessionState.furtherStudySelectedModuleInitials)
            assertTrue("Module: Newly Installed Book Beta" in allTexts())

            // Uninstall the newly installed module
            val secondBook = manager.installedBooks.first {
                it.initials.equals(secondCompiled.initials, ignoreCase = true)
            }
            assertTrue(manager.uninstallBook(secondBook))
            Snapshot.sendApplyNotifications()
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            val expectedFallback = manager.selectedBible ?: manager.installedBooks.first()
            val afterUninstallCount = manager.installedBooks.size
            assertEquals(initialCount, afterUninstallCount)
            assertEquals(
                expectedFallback.initials,
                sessionState.furtherStudySelectedModuleInitials,
                "Uninstalling a module must move user to default Bible (or first installed module)"
            )
            val afterUninstallTexts = allTexts()
            assertTrue(
                "Module: ${expectedFallback.name}" in afterUninstallTexts,
                "Expected 'Module: ${expectedFallback.name}' in: $afterUninstallTexts"
            )
            assertFalse(
                "Module: Newly Installed Book Beta" in afterUninstallTexts,
                "Uninstalled module must no longer be selected"
            )

            // Re-open dropdown and confirm regenerated list has decremented count and excludes uninstalled module
            t = clickNodeWithText(scene, "Module: ${expectedFallback.name}", t)
            val popupAfterUninstall = allTexts()
            assertTrue(
                popupAfterUninstall.any { it.contains("$afterUninstallCount module") },
                "Popup count must reflect $afterUninstallCount modules after uninstall: $popupAfterUninstall"
            )
            fun findFilterField(): SemanticsNode = extractAllNodes(scene).last { n ->
                n.config.getOrElseNullable(SemanticsProperties.EditableText) { null } != null &&
                    SemanticsActions.SetText in n.config
            }
            assertEquals(true, findFilterField().config[SemanticsActions.SetText].action?.invoke(AnnotatedString(expectedFallback.initials)))
            Snapshot.sendApplyNotifications()
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)
            assertTrue(
                expectedFallback.name in allTexts(),
                "Regenerated dropdown must include fallback module '${expectedFallback.name}'"
            )
            assertEquals(true, findFilterField().config[SemanticsActions.SetText].action?.invoke(AnnotatedString(secondCompiled.initials)))
            Snapshot.sendApplyNotifications()
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)
            assertTrue(
                "No matching modules" in allTexts(),
                "Regenerated dropdown must omit uninstalled module '${secondCompiled.initials}': ${allTexts()}"
            )

            // Dismiss popup cleanly
            scene.sendKeyEvent(KeyEvent(ComposeKey.Escape, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(ComposeKey.Escape, KeyEventType.KeyUp))
            t += 16_000_000L
            scene.render(t)
            Unit
        } finally {
            manager.installedBooks
                .firstOrNull { it.initials.equals("INSTMODB", ignoreCase = true) }
                ?.let { manager.uninstallBook(it) }
            manager.installedBooks
                .firstOrNull { it.initials.equals("INSTMODA", ignoreCase = true) }
                ?.let { manager.uninstallBook(it) }
            manager.close()
            scene.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testFurtherStudyMovesToFirstInstalledModuleWhenNoDefaultBibleSelected(): Unit = runBlocking {
        val appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("further_study_no_default_bible")
        }.toFile().apply { deleteOnExit() }

        val manager = SwordManager(appDir = appDir)
        val firstBook = createDummyBook("FIRSTMOD", "First Installed Fallback", "en", BookCategory.GENERAL_BOOK)
        val secondBook = createDummyBook("SECONDMOD", "Second Installed Active", "en", BookCategory.GENERAL_BOOK)
        val extraBook = createDummyBook("EXTRAMOD", "Extra Removed Module", "en", BookCategory.GENERAL_BOOK)

        manager.installedBooks.clear()
        manager.installedBooks.addAll(listOf(firstBook, secondBook, extraBook))
        manager.selectedBible = null

        val ttsService = TtsService(appDir)
        val audioService = AudioBibleService(appDir)
        val notesRepo = NotesRepository(appDir)
        val sessionState = SessionReadingState().apply {
            furtherStudySelectedModuleInitials = secondBook.initials
        }

        val scene = ImageComposeScene(
            width = 1280,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            FurtherStudyView(
                manager = manager,
                ttsService = ttsService,
                audioPlayer = audioService.player,
                audioService = audioService,
                sessionState = sessionState,
                notesRepository = notesRepo,
                onOpenDownload = {},
                onOpenTtsSettings = {}
            )
        }

        try {
            var t = 0L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            fun allTexts(): List<String> = extractAllNodes(scene)
                .filter { it.layoutInfo.isPlaced }
                .flatMap { node ->
                    node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
                }

            assertTrue("Module: Second Installed Active" in allTexts())

            // Remove the active module while selectedBible is null -> falls back to first installed module
            manager.installedBooks.remove(secondBook)
            Snapshot.sendApplyNotifications()
            t += 16_000_000L
            scene.render(t)
            t += 16_000_000L
            scene.render(t)

            assertEquals("FIRSTMOD", sessionState.furtherStudySelectedModuleInitials)
            assertTrue(
                "Module: First Installed Fallback" in allTexts(),
                "Expected fallback to first installed module when no default Bible is selected: ${allTexts()}"
            )

            // Open dropdown and verify regenerated entries match remaining modules
            t = clickNodeWithText(scene, "Module: First Installed Fallback", t)
            val dropdownTexts = allTexts()
            assertTrue("First Installed Fallback" in dropdownTexts)
            assertTrue("Extra Removed Module" in dropdownTexts)
            assertFalse("Second Installed Active" in dropdownTexts)
            Unit
        } finally {
            manager.close()
            scene.close()
        }
    }
}
