package org.bible.reading.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.bible.reading.audio.service.AudioBibleService
import org.bible.reading.dto.Reading
import org.bible.reading.jsword.ChapterPassage
import org.bible.reading.jsword.ModuleBook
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
    }

    @Test
    fun testPlanStateTabSwitching() {
        val state = PlanState()
        assertEquals(MainAppTab.READING_PLAN, state.currentTab)

        state.currentTab = MainAppTab.FURTHER_STUDY
        assertEquals(MainAppTab.FURTHER_STUDY, state.currentTab)

        state.currentTab = MainAppTab.MANAGE_NOTES
        assertEquals(MainAppTab.MANAGE_NOTES, state.currentTab)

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
        val appDir = Files.createTempDirectory("further_study_audio_app").toFile().apply { deleteOnExit() }
        val audioDir = Files.createTempDirectory("further_study_audio_files").toFile().apply { deleteOnExit() }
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

        val appDirNoAudio = Files.createTempDirectory("further_study_ui_no_audio").toFile().apply { deleteOnExit() }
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
        val appDir = Files.createTempDirectory("further_study_ui_audio").toFile().apply { deleteOnExit() }
        val audioDir = Files.createTempDirectory("further_study_ui_wavs").toFile().apply { deleteOnExit() }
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
}
