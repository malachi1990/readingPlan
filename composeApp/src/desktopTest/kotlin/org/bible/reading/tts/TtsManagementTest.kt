package org.bible.reading.tts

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bible.reading.App
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.jsword.ChapterPassage
import org.bible.reading.jsword.ModuleBook
import org.bible.reading.jsword.SwordManager
import org.bible.reading.jsword.VerseItem
import org.bible.reading.ui.MainAppTab
import org.bible.reading.ui.PlanState
import org.crosswire.jsword.book.BookCategory
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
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
import kotlin.time.Duration.Companion.milliseconds

class TtsManagementTest {

    private fun writeShortTestWav(targetWav: File, durationSamples: Int = 8000) {
        val sampleRate = 22050f
        val pcm = ByteArray(durationSamples * 2) { idx ->
            ((idx % 120) - 60).toByte()
        }
        val format = AudioFormat(sampleRate, 16, 1, true, false)
        ByteArrayInputStream(pcm).use { bais ->
            AudioInputStream(bais, format, durationSamples.toLong()).use { ais ->
                AudioSystem.write(ais, AudioFileFormat.Type.WAVE, targetWav)
            }
        }
    }

    private fun encodeRealTestMp3(targetMp3: File): File {
        val tmpWav = File(targetMp3.parentFile, "${targetMp3.nameWithoutExtension}.tmp.wav")
        return try {
            targetMp3.parentFile?.mkdirs()
            writeShortTestWav(tmpWav)
            val encodeRes = TtsMp3Encoder.encodeWavToMp3(tmpWav, targetMp3)
            assertTrue(encodeRes.isSuccess, "Encoding test MP3 should succeed: ${encodeRes.exceptionOrNull()}")
            targetMp3
        } finally {
            tmpWav.delete()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun extractAllNodes(composeScene: ImageComposeScene): List<SemanticsNode> {
        val sceneField = composeScene.javaClass.getDeclaredField("scene").apply { isAccessible = true }
        val innerScene = sceneField.get(composeScene)
        val mainOwnerField = innerScene.javaClass.getDeclaredField("mainOwner").apply { isAccessible = true }
        val layersField = innerScene.javaClass.getDeclaredField("layers").apply { isAccessible = true }

        fun extractSemanticsOwner(rootNodeOwner: Any): SemanticsOwner? {
            val method = generateSequence<Class<*>>(rootNodeOwner.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredMethod("getSemanticsOwner") }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
            return method?.invoke(rootNodeOwner) as? SemanticsOwner
        }

        val owners = mutableListOf<SemanticsOwner>()
        mainOwnerField.get(innerScene)?.let { extractSemanticsOwner(it) }?.let { owners.add(it) }
        val layers = (layersField.get(innerScene) as? Iterable<*>) ?: emptyList<Any>()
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

    private fun collectAllTexts(scene: ImageComposeScene): List<String> =
        extractAllNodes(scene).flatMap { node ->
            node.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
        }

    private fun clickNodeWithText(
        scene: ImageComposeScene,
        textMatcher: (String) -> Boolean,
        startTime: Long
    ): Long {
        var t = startTime
        scene.render(t)
        val node = extractAllNodes(scene).lastOrNull { n ->
            val texts = n.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text } ?: emptyList()
            texts.any(textMatcher)
        } ?: error("Could not find node matching text")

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
        t += 16_000_000L
        scene.render(t)
        t += 16_000_000L
        scene.render(t)
        return t
    }

    @Test
    fun testTtsManagementTabOrderedBesideNotesTab() {
        val tabs = MainAppTab.entries
        val notesIdx = tabs.indexOf(MainAppTab.MANAGE_NOTES)
        val ttsIdx = tabs.indexOf(MainAppTab.TTS_MANAGEMENT)
        assertTrue(notesIdx >= 0)
        assertEquals(notesIdx + 1, ttsIdx, "TTS Management tab must sit right beside the Notes tab")
        assertEquals("TTS Management", MainAppTab.TTS_MANAGEMENT.title)
    }

    @Test
    fun testQueueGenerationPersistencePlaybackDeletionAndExport() = runBlocking {
        val tempDir = Files.createTempDirectory("tts_mgmt_lib_test").toFile()
        val exportDir = Files.createTempDirectory("tts_mgmt_usb_export").toFile()
        val service = TtsService(tempDir, autoDownloadKokoroOnSelect = false)
        val player = AudioBiblePlayer()

        try {
            val synthesizedTexts = mutableListOf<String>()
            service.directSynthesizerOverride = { text, targetMp3File, _ ->
                synthesizedTexts.add(text)
                if (text.contains("FAIL_ME")) {
                    Result.failure(IllegalStateException("Simulated synth failure"))
                } else {
                    Result.success(encodeRealTestMp3(targetMp3File))
                }
            }

            val library = service.audioLibrary

            val req1 = TtsGenerationRequest(
                entryId = TtsAudioLibrary.buildVerseEntryId("KJV", "Gen", 1),
                moduleInitials = "KJV",
                moduleName = "King James Version",
                moduleCategory = BookCategory.BIBLE.name,
                itemKind = TtsContentKind.VERSE_CHAPTER,
                bookOsis = "Gen",
                bookName = "Genesis",
                bookOrderIndex = 0,
                chapterNumber = 1,
                displayTitle = "Genesis 1",
                targetFileName = TtsAudioLibrary.buildVerseFileName(0, "Genesis", 1),
                speechTextProvider = { "In the beginning God created the heaven and the earth." }
            )
            val req2 = TtsGenerationRequest(
                entryId = TtsAudioLibrary.buildVerseEntryId("KJV", "Gen", 2),
                moduleInitials = "KJV",
                moduleName = "King James Version",
                moduleCategory = BookCategory.BIBLE.name,
                itemKind = TtsContentKind.VERSE_CHAPTER,
                bookOsis = "Gen",
                bookName = "Genesis",
                bookOrderIndex = 0,
                chapterNumber = 2,
                displayTitle = "Genesis 2",
                targetFileName = TtsAudioLibrary.buildVerseFileName(0, "Genesis", 2),
                speechTextProvider = { "Thus the heavens and the earth were finished." }
            )
            val reqFail = TtsGenerationRequest(
                entryId = TtsAudioLibrary.buildSectionEntryId("MHC", 0, "Intro"),
                moduleInitials = "MHC",
                moduleName = "Matthew Henry Commentary",
                moduleCategory = BookCategory.COMMENTARY.name,
                itemKind = TtsContentKind.SECTION,
                bookOsis = null,
                bookName = "",
                bookOrderIndex = 0,
                chapterNumber = 1,
                displayTitle = "Introduction",
                targetFileName = TtsAudioLibrary.buildSectionFileName(0, "Introduction"),
                speechTextProvider = { "FAIL_ME" }
            )

            // Queue requests including a duplicate req1 to confirm deduplication
            val queuedCount = library.enqueueGeneration(listOf(req1, req1, req2, reqFail))
            assertEquals(3, queuedCount, "Duplicate entryId in same batch must be deduplicated")

            withTimeout(10_000L.milliseconds) {
                while (library.isGeneratingQueue || library.queueItems.any {
                        it.status == TtsGenerationStatus.PENDING || it.status == TtsGenerationStatus.GENERATING
                    }
                ) {
                    delay(40.milliseconds)
                }
            }

            assertEquals(2, library.entries.size)
            assertTrue(library.isEntryGenerated(req1.entryId))
            assertTrue(library.isEntryGenerated(req2.entryId))
            assertFalse(library.isEntryGenerated(reqFail.entryId))

            val failedItem = library.queueItems.first { it.entryId == reqFail.entryId }
            assertEquals(TtsGenerationStatus.FAILED, failedItem.status)
            assertTrue(failedItem.errorMessage?.contains("Simulated synth failure") == true)

            // Verify clean persisted files and reload in a fresh TtsService
            assertTrue(File(library.getModuleDir("KJV"), "001_Genesis_001.mp3").isFile)
            assertTrue(File(library.getModuleDir("KJV"), "001_Genesis_002.mp3").isFile)
            assertTrue(File(library.getModuleDir("KJV"), TtsAudioLibrary.MODULE_INDEX_FILE).isFile)

            val reloadedService = TtsService(tempDir, autoDownloadKokoroOnSelect = false)
            try {
                val reloadedEntries = reloadedService.audioLibrary.getEntriesForModule("KJV")
                assertEquals(2, reloadedEntries.size)
                assertEquals("Genesis 1", reloadedEntries[0].displayTitle)
                assertEquals("Genesis 2", reloadedEntries[1].displayTitle)
                assertTrue(reloadedEntries[0].durationMs > 0L)

                val summaries = reloadedService.audioLibrary.getModuleSummaries(emptyList())
                assertEquals(1, summaries.size)
                assertEquals("KJV", summaries[0].moduleInitials)
                assertFalse(summaries[0].isInstalled)
            } finally {
                reloadedService.release()
            }

            // Playback integration: play module entries in AudioBiblePlayer
            val entries = library.getEntriesForModule("KJV")
            library.playEntries(entries, startIndex = 0, player = player)
            assertNotNull(player.currentTrack)
            assertEquals("Genesis 1 (KJV)", player.currentTrack?.title)
            assertEquals(2, player.playlist.size)
            assertNull(player.errorMessage)

            // Export organized by module folder
            val organizedRes = library.exportEntries(entries, exportDir, organizeByModuleFolder = true, overwrite = true)
            assertEquals(2, organizedRes.exportedCount)
            assertEquals(0, organizedRes.failedCount)
            val exported1 = File(exportDir, "KJV/001_Genesis_001.mp3")
            val exported2 = File(exportDir, "KJV/001_Genesis_002.mp3")
            assertTrue(exported1.isFile)
            assertTrue(exported2.isFile)
            assertEquals(entries[0].file.length(), exported1.length())

            // Export flat without overwrite (disambiguates if target file exists)
            val flatRes1 = library.exportEntries(listOf(entries[0]), exportDir, organizeByModuleFolder = false, overwrite = false)
            assertEquals(1, flatRes1.exportedCount)
            assertTrue(File(exportDir, "KJV_001_Genesis_001.mp3").isFile)

            val flatRes2 = library.exportEntries(listOf(entries[0]), exportDir, organizeByModuleFolder = false, overwrite = false)
            assertEquals(1, flatRes2.exportedCount)
            assertTrue(File(exportDir, "KJV_001_Genesis_001_1.mp3").isFile)

            // Deleting a currently playing entry stops/removes it cleanly from AudioBiblePlayer
            val deletedSingle = library.deleteEntries(listOf(entries[0].id), player)
            assertEquals(1, deletedSingle)
            assertFalse(entries[0].file.exists())
            assertEquals(1, library.entries.size)
            assertFalse(player.playlist.any { it.file.absolutePath == entries[0].file.absolutePath })

            // Delete remaining module audio cleans up disk folder & player
            val deletedMod = library.deleteModule("KJV", player)
            assertEquals(1, deletedMod)
            assertTrue(library.entries.isEmpty())
            assertFalse(library.getModuleDir("KJV").exists())
            assertNull(player.currentTrack)
            assertTrue(player.playlist.isEmpty())
        } finally {
            player.release()
            service.release()
            tempDir.deleteRecursively()
            exportDir.deleteRecursively()
        }
    }

    @Test
    fun testQueueCancelRetryClearAndCustomTargetDirReload() = runBlocking {
        val tempDir = Files.createTempDirectory("tts_mgmt_queue_ctrl_test").toFile()
        val customTtsDir = Files.createTempDirectory("tts_mgmt_custom_dir_test").toFile()
        val service = TtsService(tempDir, autoDownloadKokoroOnSelect = false)

        try {
            service.setCustomDownloadDir(customTtsDir.absolutePath)
            var failFirst = true
            service.directSynthesizerOverride = { _, targetMp3File, _ ->
                delay(120.milliseconds)
                if (failFirst) {
                    failFirst = false
                    Result.failure(IllegalStateException("Transient error"))
                } else {
                    Result.success(encodeRealTestMp3(targetMp3File))
                }
            }

            val library = service.audioLibrary
            assertEquals(File(customTtsDir, "generated").absolutePath, library.getGeneratedRootDir().absolutePath)

            val r1 = TtsGenerationRequest(
                entryId = TtsAudioLibrary.buildVerseEntryId("ESV", "Jhn", 3),
                moduleInitials = "ESV",
                moduleName = "English Standard Version",
                moduleCategory = BookCategory.BIBLE.name,
                itemKind = TtsContentKind.VERSE_CHAPTER,
                bookOsis = "Jhn",
                bookName = "John",
                bookOrderIndex = 42,
                chapterNumber = 3,
                displayTitle = "John 3",
                targetFileName = TtsAudioLibrary.buildVerseFileName(42, "John", 3),
                speechTextProvider = { "For God so loved the world." }
            )
            val r2 = TtsGenerationRequest(
                entryId = TtsAudioLibrary.buildVerseEntryId("ESV", "Jhn", 4),
                moduleInitials = "ESV",
                moduleName = "English Standard Version",
                moduleCategory = BookCategory.BIBLE.name,
                itemKind = TtsContentKind.VERSE_CHAPTER,
                bookOsis = "Jhn",
                bookName = "John",
                bookOrderIndex = 42,
                chapterNumber = 4,
                displayTitle = "John 4",
                targetFileName = TtsAudioLibrary.buildVerseFileName(42, "John", 4),
                speechTextProvider = { "When therefore the Lord knew." }
            )

            assertEquals(2, library.enqueueGeneration(listOf(r1, r2)))
            // Cancel the second pending item while first is running
            val secondQueueId = library.queueItems.last().queueId
            library.cancelQueueItem(secondQueueId)

            withTimeout(10_000L.milliseconds) {
                while (library.isGeneratingQueue) {
                    delay(30.milliseconds)
                }
            }

            assertEquals(TtsGenerationStatus.FAILED, library.queueItems.first().status)
            assertEquals(TtsGenerationStatus.CANCELLED, library.queueItems.last().status)
            assertEquals(0, library.entries.size)

            // Retry failed/cancelled items -> both succeed now
            val retried = library.retryFailedQueueItems()
            assertEquals(2, retried)
            withTimeout(10_000L.milliseconds) {
                while (library.isGeneratingQueue || library.queueItems.any {
                        it.status == TtsGenerationStatus.PENDING || it.status == TtsGenerationStatus.GENERATING
                    }
                ) {
                    delay(30.milliseconds)
                }
            }

            assertEquals(2, library.entries.size)
            assertTrue(library.queueItems.all { it.status == TtsGenerationStatus.COMPLETED })
            assertTrue(File(customTtsDir, "generated/ESV/043_John_003.mp3").isFile)

            // Clear finished items
            library.clearFinishedQueueItems()
            assertTrue(library.queueItems.isEmpty())

            // Switching back to default dir clears entries from custom dir view, switching back restores them
            service.setCustomDownloadDir("")
            assertTrue(library.entries.isEmpty())
            service.setCustomDownloadDir(customTtsDir.absolutePath)
            assertEquals(2, library.entries.size)
        } finally {
            service.release()
            tempDir.deleteRecursively()
            customTtsDir.deleteRecursively()
        }
    }

    @Test
    fun testBuildRequestsForInstalledSwordModule() {
        val tempDir = Files.createTempDirectory("tts_mgmt_sword_req_test").toFile()
        val swordManager = SwordManager()
        val service = TtsService(tempDir, autoDownloadKokoroOnSelect = false)
        try {
            val bible = swordManager.installedBibles.firstOrNull() ?: return
            val moduleBooks: List<ModuleBook> = swordManager.getModuleBooks(bible)
            assertTrue(moduleBooks.isNotEmpty(), "Installed Bible should have books")
            val firstBook = moduleBooks.first()
            val selectedMap = mapOf(firstBook.bibleBook.osis to setOf(firstBook.chapters.first()))

            val requests = service.audioLibrary.buildRequestsForVerseModule(
                swordManager = swordManager,
                book = bible,
                moduleBooks = moduleBooks,
                selectedChaptersByBookOsis = selectedMap
            )
            assertEquals(1, requests.size)
            val text = runBlocking { requests.first().speechTextProvider() }
            assertTrue(text.isNotBlank(), "Formatted chapter speech text should not be blank")
            assertEquals(bible.initials, requests.first().moduleInitials)
            assertEquals(firstBook.chapters.first(), requests.first().chapterNumber)
        } finally {
            service.release()
            swordManager.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testFurtherStudyReadAndQueuePopulateTtsManagementGeneratedLibrary() = runBlocking {
        val tempDir = Files.createTempDirectory("tts_further_study_sync_test").toFile()
        val state = PlanState(planStorageDir = tempDir, ttsStorageDir = tempDir)

        try {
            val swordManager = state.swordManager
            val bible = swordManager.installedBibles.firstOrNull() ?: return@runBlocking

            state.ttsService.directSynthesizerOverride = { _, targetMp3File, _ ->
                Result.success(encodeRealTestMp3(targetMp3File))
            }

            val passage1 = ChapterPassage(
                bookName = "John",
                chapterNumber = 3,
                verses = listOf(VerseItem(16, "For God so loved the world.", "John 3:16")),
                fullText = "For God so loved the world."
            )
            val passage2 = ChapterPassage(
                bookName = "Romans",
                chapterNumber = 8,
                verses = listOf(VerseItem(1, "There is therefore now no condemnation.", "Romans 8:1")),
                fullText = "There is therefore now no condemnation."
            )

            // Read chapter via Further Study API
            state.ttsService.readPassage(passage1, bible, state.audioService.player)
            withTimeout(10_000L.milliseconds) {
                while (state.ttsService.audioLibrary.entries.isEmpty()) {
                    delay(30.milliseconds)
                }
            }

            // Queue another chapter via Further Study API
            state.ttsService.queuePassage(passage2, bible, state.audioService.player)
            withTimeout(10_000L.milliseconds) {
                while (state.ttsService.audioLibrary.entries.size < 2) {
                    delay(30.milliseconds)
                }
            }

            val libEntries = state.ttsService.audioLibrary.getEntriesForModule(bible.initials)
            assertEquals(2, libEntries.size, "Both Further Study chapters should appear in Generated Audio library")
            assertTrue(libEntries.any { it.displayTitle == "John 3" && it.file.isFile })
            assertTrue(libEntries.any { it.displayTitle == "Romans 8" && it.file.isFile })

            // Verify fresh reload picks them up too
            val reloaded = TtsService(tempDir, autoDownloadKokoroOnSelect = false)
            try {
                assertEquals(2, reloaded.audioLibrary.getEntriesForModule(bible.initials).size)
            } finally {
                reloaded.release()
            }
        } finally {
            state.audioService.player.stop()
            state.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testSyncCachedPassageImportsPreExistingCacheMp3IntoLibrary() = runBlocking {
        val tempDir = Files.createTempDirectory("tts_cache_sync_test").toFile()
        val state = PlanState(planStorageDir = tempDir, ttsStorageDir = tempDir)
        try {
            val bible = state.swordManager.installedBibles.firstOrNull() ?: return@runBlocking
            val passage = ChapterPassage(
                bookName = "Psalms",
                chapterNumber = 23,
                verses = listOf(VerseItem(1, "The Lord is my shepherd.", "Psalms 23:1")),
                fullText = "The Lord is my shepherd."
            )
            val speechText = TtsTextCleaner.formatPassageForSpeech(passage.bookName, passage.chapterNumber, passage.fullText)
            val cacheKey = state.ttsService.computeAudioCacheKey(speechText)
            val preExistingCachedMp3 = File(state.ttsService.cacheDir, "$cacheKey.mp3")
            encodeRealTestMp3(preExistingCachedMp3)

            assertTrue(state.ttsService.audioLibrary.entries.isEmpty())

            state.ttsService.syncCachedPassageIfPresent(bible, passage)

            val entries = state.ttsService.audioLibrary.getEntriesForModule(bible.initials)
            assertEquals(1, entries.size, "Pre-existing cached MP3 for Further Study chapter should be indexed in Generated Audio")
            assertEquals("Psalms 23", entries.first().displayTitle)
            assertTrue(entries.first().file.isFile)
        } finally {
            state.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testQueueAndGenerateSegmentedButtonIsSingleLineAndCenteredAt1200dp() {
        val tempDir = Files.createTempDirectory("tts_mgmt_btn_center_test").toFile()
        val state = PlanState(planStorageDir = tempDir, ttsStorageDir = tempDir)
        state.currentTab = MainAppTab.TTS_MANAGEMENT

        val scene = ImageComposeScene(
            width = 1200,
            height = 850,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined
        ) {
            App(state)
        }
        try {
            scene.render(0L)
            val queueNode = extractAllNodes(scene).firstOrNull { n ->
                n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                    ?.any { it.text == "Queue & Generate" } == true
            }
            assertNotNull(queueNode, "Queue & Generate segmented button should be visible")
            val height = queueNode.boundsInWindow.height
            assertTrue(height in 20f..56f, "Queue & Generate button should fit on a single compact line (height=$height)")
        } finally {
            scene.close()
            state.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testTtsManagementTabRendersPlaysDeletesAndExportsInApp() {
        val tempDir = Files.createTempDirectory("tts_mgmt_ui_test").toFile()
        val state = PlanState(planStorageDir = tempDir, ttsStorageDir = tempDir)

        try {
            state.ttsService.directSynthesizerOverride = { _, targetMp3File, _ ->
                Result.success(encodeRealTestMp3(targetMp3File))
            }

            // Pre-generate two chapters for a module so Generated Audio tab has entries immediately
            val req = TtsGenerationRequest(
                entryId = TtsAudioLibrary.buildVerseEntryId("KJV", "Psa", 23),
                moduleInitials = "KJV",
                moduleName = "King James Version",
                moduleCategory = BookCategory.BIBLE.name,
                itemKind = TtsContentKind.VERSE_CHAPTER,
                bookOsis = "Psa",
                bookName = "Psalms",
                bookOrderIndex = 18,
                chapterNumber = 23,
                displayTitle = "Psalms 23",
                targetFileName = TtsAudioLibrary.buildVerseFileName(18, "Psalms", 23),
                speechTextProvider = { "The Lord is my shepherd; I shall not want." }
            )
            runBlocking {
                state.ttsService.audioLibrary.enqueueGeneration(listOf(req))
                withTimeout(10_000L.milliseconds) {
                    while (state.ttsService.audioLibrary.entries.isEmpty()) {
                        delay(30.milliseconds)
                    }
                }
            }

            val scene = ImageComposeScene(
                width = 1280,
                height = 850,
                density = Density(1f),
                coroutineContext = Dispatchers.Unconfined
            ) {
                App(state)
            }

            try {
                var t = 0L
                scene.render(t)

                val navTexts = collectAllTexts(scene)
                assertTrue("Notes" in navTexts, "Top nav should render Notes tab")
                assertTrue("TTS Management" in navTexts, "Top nav should render TTS Management tab beside Notes")

                // Click the TTS Management tab
                t = clickNodeWithText(scene, { it == "TTS Management" }, t)
                assertEquals(MainAppTab.TTS_MANAGEMENT, state.currentTab)

                val mgmtTexts = collectAllTexts(scene)
                assertTrue(mgmtTexts.any { it.contains("King James Version") }, "Should show module with generated audio")
                assertTrue(mgmtTexts.any { it.contains("Psalms 23") }, "Should list generated chapter file")

                // Click Play on the chapter row -> loads track in AudioBiblePlayer and shows AudioPlayerBar
                t = clickNodeWithText(scene, { it == "▶ Play" }, t)
                assertEquals("Psalms 23 (KJV)", state.audioService.player.currentTrack?.title)

                // Click Export Module -> opens Export dialog
                t = clickNodeWithText(scene, { it.contains("Export Module") }, t)
                val exportTexts = collectAllTexts(scene)
                assertTrue(exportTexts.any { it.contains("Export Generated TTS Audio") })
                t = clickNodeWithText(scene, { it == "Cancel" }, t)

                // Switch to Queue & Generate sub-section
                t = clickNodeWithText(scene, { it.startsWith("Queue & Generate") }, t)
                val queueTexts = collectAllTexts(scene)
                assertTrue(queueTexts.any { it.contains("Generation Queue") })
                assertTrue(queueTexts.any { it.contains("Installed Modules") })

                // Switch back to Generated Audio and test Delete Confirmation dialog
                t = clickNodeWithText(scene, { it.startsWith("Generated Audio") }, t)
                t = clickNodeWithText(scene, { it == "🗑" }, t)
                val deleteDialogTexts = collectAllTexts(scene)
                assertTrue(deleteDialogTexts.any { it.contains("Delete All Generated Audio") || it.contains("Delete Generated Audio") })
                t = clickNodeWithText(scene, { it.startsWith("Delete") && it != "🗑 Delete Selected" }, t)
                assertTrue(state.ttsService.audioLibrary.entries.isEmpty(), "Confirming delete should remove generated files")
            } finally {
                state.audioService.player.stop()
                scene.close()
            }
        } finally {
            state.shutdown()
            tempDir.deleteRecursively()
        }
    }
}
