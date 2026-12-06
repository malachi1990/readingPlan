package org.bible.reading.tts

import javazoom.jl.decoder.Bitstream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bible.reading.audio.model.AudioTrack
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.audio.player.AudioCodecRegistry
import org.bible.reading.tts.ui.TtsFileUtils
import org.bible.reading.ui.PlanState
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

class TextToSpeechIntegrationTest {

    @Test
    fun testTextCleanerRemovesStrongsAndTags() {
        val rawSwordText = """
            <w lemma="strong:H7225" morph="oshm:HR/Ncfsa">In the beginning</w> 
            <w lemma="strong:H0430" morph="oshm:HNcmpa">God</w> 
            <w lemma="strong:H1254" morph="oshm:HVqp3ms">created</w> 
            [1] the heaven and the earth. {Heb. bara}
        """.trimIndent()

        val cleaned = TtsTextCleaner.cleanForSpeech(rawSwordText)

        assertFalse(cleaned.contains("strong"), "Should not contain 'strong'")
        assertFalse(cleaned.contains("H7225"), "Should not contain Strong's number H7225")
        assertFalse(cleaned.contains("<w"), "Should not contain opening XML tag")
        assertFalse(cleaned.contains("</w>"), "Should not contain closing XML tag")
        assertFalse(cleaned.contains("[1]"), "Should not contain footnote [1]")
        assertFalse(cleaned.contains("{Heb. bara}"), "Should not contain bracketed annotation")

        assertTrue(cleaned.contains("In the beginning God created the heaven and the earth"))
    }

    @Test
    fun testFormatPassageForSpeech() {
        val formatted = TtsTextCleaner.formatPassageForSpeech("Genesis", 1, "In the beginning God created the heaven and the earth.")
        assertTrue(formatted.startsWith("Genesis, chapter 1."))
        assertTrue(formatted.contains("In the beginning God created the heaven and the earth."))
    }

    @Test
    fun testFormatVerseForSpeech() {
        val formatted = TtsTextCleaner.formatVerseForSpeech("John 3:16", "For God so loved the world...")
        assertTrue(formatted.startsWith("John 3:16."))
        assertTrue(formatted.contains("For God so loved the world"))
    }

    @Test
    fun testFormatSectionForSpeech() {
        val formatted = TtsTextCleaner.formatSectionForSpeech(
            title = "Chapter I - The City of Destruction",
            subtitle = "The Pilgrim's Progress",
            text = "As I walked through the wilderness of this world..."
        )
        assertTrue(formatted.contains("Chapter I - The City of Destruction"))
        assertTrue(formatted.contains("The Pilgrim's Progress"))
        assertTrue(formatted.contains("As I walked through the wilderness"))

        val deduplicated = TtsTextCleaner.formatSectionForSpeech(
            title = "Chapter I - The City of Destruction",
            subtitle = "The Pilgrim's Progress",
            text = "Chapter I - The City of Destruction\n\nAs I walked through the wilderness of this world..."
        )
        assertEquals(formatted, deduplicated)
        assertEquals(1, Regex("Chapter I").findAll(deduplicated).count())
    }

    @Test
    fun testFormatSectionForSpeechDeduplicatesSplitAbbreviatedAndTruncatedHeadings() {
        val body = "Say ye not, A confederacy to all them."
        val subtitle = "Wherein the text and context are opened, the doctrines propounded, and the general method stated"
        val splitContent = "CHAPTER I\n\n$subtitle\n\n$body"

        val fullAbbrevSpeech = TtsTextCleaner.formatSectionForSpeech(
            title = "CHAP. I: $subtitle",
            subtitle = "A Practical Treatise of Fear",
            text = splitContent
        )
        assertFalse(fullAbbrevSpeech.contains("CHAPTER I"), fullAbbrevSpeech)
        assertEquals(1, Regex("Wherein the text").findAll(fullAbbrevSpeech).count(), fullAbbrevSpeech)
        assertTrue(fullAbbrevSpeech.endsWith(body), fullAbbrevSpeech)

        val truncatedTitle = "CHAP. I: Wherein the text and context are opened, the doctrines propounded, and the general method s"
        val truncatedSpeech = TtsTextCleaner.formatSectionForSpeech(
            title = truncatedTitle,
            subtitle = "A Practical Treatise of Fear",
            text = splitContent
        )
        assertFalse(truncatedSpeech.contains("CHAPTER I"), truncatedSpeech)
        assertFalse(truncatedSpeech.contains("general method stated"), truncatedSpeech)
        assertTrue(truncatedSpeech.endsWith(body), truncatedSpeech)

        val graceSpeech = TtsTextCleaner.formatSectionForSpeech(
            title = "Grace",
            subtitle = "Systematic Theology",
            text = "Grace alone saves sinners.\n\nSecond paragraph."
        )
        assertTrue(graceSpeech.contains("Grace alone saves sinners"), graceSpeech)
    }

    @Test
    fun testSplitIntoParagraphsAndFormatParagraphForSpeech() {
        val content = "\n\n\tFirst indented paragraph.\nSecond line of first paragraph.\n\n   \nSecond paragraph [1] with — pause.\r\n\r\n   \r\n\t* List item A\n\t* List item B\n\n"
        val paragraphs = TtsTextCleaner.splitIntoParagraphs(content)

        assertEquals(3, paragraphs.size)
        assertEquals("\tFirst indented paragraph.\nSecond line of first paragraph.", paragraphs[0])
        assertEquals("Second paragraph [1] with — pause.", paragraphs[1])
        assertEquals("\t* List item A\n\t* List item B", paragraphs[2])

        val speech1 = TtsTextCleaner.formatParagraphForSpeech(paragraphs[1])
        assertEquals("Second paragraph with , pause.", speech1)
        assertTrue(TtsTextCleaner.splitIntoParagraphs("   \n\n  \t ").isEmpty())
    }

    @Test
    fun testParagraphTrackTitleAndTtsServiceActions() = runBlocking {
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("tts_paragraph_test")
        }.toFile()
        try {
            val service = TtsService(tempDir)
            val player = AudioBiblePlayer()

            assertEquals(
                "Chapter I • ¶1 • Pilgrim's Progress",
                service.buildParagraphTrackTitle("Chapter I", "Pilgrim's Progress", 0)
            )
            assertEquals(
                "Section • ¶3",
                service.buildParagraphTrackTitle("", "", 2)
            )

            // Non-speakable paragraph updates status without synthesizing
            service.readParagraph(
                sectionTitle = "Chapter I",
                subtitle = "Book",
                paragraphIndex = 1,
                paragraphText = "   ***   ",
                player = player
            )
            assertEquals("No speakable text available in paragraph 2.", service.statusMessage)

            // Queuing when idle triggers read/synthesis status
            service.queueParagraph(
                sectionTitle = "Chapter I",
                subtitle = "Book",
                paragraphIndex = 0,
                paragraphText = "As I walked through the wilderness of this world.",
                player = player
            )
            delay(100.milliseconds)
            assertTrue(service.isSynthesizing || service.statusMessage != null || player.currentTrack != null)
            service.stopReading(player)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testVoiceCatalog() {
        val piperVoices = TtsVoiceCatalog.PIPER_VOICES
        assertTrue(piperVoices.size >= 140, "Expected full Piper v1.0.0 catalog, got ${piperVoices.size}")
        assertEquals(piperVoices.size, piperVoices.map { it.id }.toSet().size, "Piper voice IDs must be unique")
        piperVoices.forEach { voice ->
            assertTrue(voice.downloadUrl.contains("/resolve/v1.0.0/"), "${voice.id} model URL should be pinned to v1.0.0")
            assertTrue(voice.configDownloadUrl.contains("/resolve/v1.0.0/"), "${voice.id} config URL should be pinned to v1.0.0")
        }

        val lessac = TtsVoiceCatalog.findVoice("en_US-lessac-medium")
        assertEquals(TtsEngineType.PIPER, lessac.engineType)
        assertTrue(lessac.downloadUrl.contains("huggingface.co"))
        assertTrue(lessac.modelFileName.endsWith(".onnx"))
        assertTrue(lessac.configFileName.endsWith(".json"))

        val amy = TtsVoiceCatalog.findVoice("en_US-amy-medium")
        assertEquals("Female", amy.gender)
        assertEquals("en_GB-cori-high", TtsVoiceCatalog.findVoice("en_GB-cori-high").id)
        assertEquals("es-ES", TtsVoiceCatalog.findVoice("es_ES-davefx-medium").language)

        val kokoroVoices = TtsVoiceCatalog.KOKORO_VOICES
        assertTrue(kokoroVoices.size >= 54, "Expected full Kokoro v1.0 catalog, got ${kokoroVoices.size}")
        assertEquals(kokoroVoices.size, kokoroVoices.map { it.id }.toSet().size, "Kokoro voice IDs must be unique")
        assertEquals(TtsEngineType.KOKORO, kokoroVoices.first().engineType)
        assertEquals("en-US", TtsVoiceCatalog.findVoice("af_heart").language)
        assertEquals("en-GB", TtsVoiceCatalog.findVoice("bf_emma").language)
        assertEquals("en-GB", TtsVoiceCatalog.findVoice("bm_george").language)
        assertEquals("en-GB", TtsVoiceCatalog.buildKokoroVoice("bm_custom_narrator").language)

        val systemVoice = TtsVoiceCatalog.SYSTEM_VOICE
        assertEquals(TtsEngineType.SYSTEM, systemVoice.engineType)
    }

    @Test
    fun testPreferencesSaveAndLoad() {
        val tempDir = Files.createTempDirectory("tts_pref_test").toFile()
        try {
            val prefMgr = TtsPreferencesManager(tempDir)
            val defaultPrefs = prefMgr.loadPreferences()
            assertEquals(TtsEngineType.PIPER, defaultPrefs.selectedEngine)
            assertEquals("en_US-lessac-medium", defaultPrefs.selectedVoiceId)
            assertEquals("", defaultPrefs.kokoroPythonPath)
            assertEquals("", defaultPrefs.kokoroBinaryPath)
            assertEquals("", defaultPrefs.kokoroVoicesPath)
            assertFalse(defaultPrefs.kokoroUseCuda)

            val updated = TtsPreferences(
                selectedEngine = TtsEngineType.KOKORO,
                selectedVoiceId = "af_bella",
                speechRate = 1.2f,
                sentenceSilence = 0.3f,
                autoDownloadVoice = false,
                kokoroPythonPath = "/usr/bin/python3",
                kokoroBinaryPath = "/models/kokoro.onnx",
                kokoroVoicesPath = "/models/voices.bin",
                kokoroUseCuda = true
            )
            prefMgr.savePreferences(updated)

            val reloaded = prefMgr.loadPreferences()
            assertEquals(TtsEngineType.KOKORO, reloaded.selectedEngine)
            assertEquals("af_bella", reloaded.selectedVoiceId)
            assertEquals(1.2f, reloaded.speechRate, 0.01f)
            assertEquals(0.3f, reloaded.sentenceSilence, 0.01f)
            assertFalse(reloaded.autoDownloadVoice)
            assertEquals("/usr/bin/python3", reloaded.kokoroPythonPath)
            assertEquals("/models/kokoro.onnx", reloaded.kokoroBinaryPath)
            assertEquals("/models/voices.bin", reloaded.kokoroVoicesPath)
            assertTrue(reloaded.kokoroUseCuda)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testKokoroPathResolutionAndCustomConfiguration() {
        val tempDir = Files.createTempDirectory("kokoro_path_test").toFile()
        try {
            val kokoroMgr = KokoroManager(tempDir)

            // Test custom python path resolution
            val fakePython = File(tempDir, "custom_python3").apply { writeText("#!/bin/sh") }
            val resolvedPy = kokoroMgr.resolvePythonPath(fakePython.absolutePath)
            assertEquals(fakePython.absolutePath, resolvedPy)

            // Test default fallback
            val defaultPy = kokoroMgr.resolvePythonPath("")
            assertTrue(defaultPy.isNotBlank())

            // Test custom model path resolution
            val fakeModel = File(tempDir, "custom_kokoro.onnx").apply { writeBytes(ByteArray(10)) }
            val resolvedModel = kokoroMgr.resolveModelFile(fakeModel.absolutePath)
            assertEquals(fakeModel.absolutePath, resolvedModel.absolutePath)

            // Test custom voices path resolution
            val fakeVoices = File(tempDir, "custom_voices.bin").apply { writeBytes(ByteArray(10)) }
            val resolvedVoices = kokoroMgr.resolveVoicesFile(fakeVoices.absolutePath)
            assertEquals(fakeVoices.absolutePath, resolvedVoices.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testAudioTrackGeneralSupport() {
        val tempFile = File.createTempFile("tts_track_test", ".mp3").apply { deleteOnExit() }
        tempFile.writeBytes(ByteArray(100))

        val track = AudioTrack(
            file = tempFile,
            title = "Matthew Henry Commentary - Gen 1:1",
            subtitle = "Commentary",
            durationMs = 54000L
        )

        assertEquals("Matthew Henry Commentary - Gen 1:1", track.title)
        assertEquals("Commentary", track.subtitle)
        assertEquals(54000L, track.durationMs)
        assertEquals(tempFile, track.file)
        assertNull(track.book)
    }

    @Test
    fun testAudioBiblePlayerTitleTrackingAndQueue() {
        val player = AudioBiblePlayer()
        val tempFile1 = File.createTempFile("test_player1", ".mp3").apply { deleteOnExit() }
        val tempFile2 = File.createTempFile("test_player2", ".mp3").apply { deleteOnExit() }
        tempFile1.writeBytes(ByteArray(100))
        tempFile2.writeBytes(ByteArray(100))

        val track1 = AudioTrack(file = tempFile1, title = "John 3:16 (KJV)")
        val track2 = AudioTrack(file = tempFile2, title = "John 3:17 (KJV)")

        assertFalse(player.isTrackActive("John 3:16 (KJV)"))
        assertFalse(player.isTrackQueued("John 3:16 (KJV)"))

        // Enqueue first track
        player.enqueueTrack(track1)
        assertEquals("John 3:16 (KJV)", player.currentTrack?.title)
        assertTrue(player.isTrackQueued("John 3:16 (KJV)"))

        // Enqueue second track to playlist queue
        player.enqueueTrack(track2)
        assertEquals(2, player.playlist.size)
        assertTrue(player.isTrackQueued("John 3:17 (KJV)"))
        assertEquals("John 3:16 (KJV)", player.currentTrack?.title)

        // Remove track
        player.removeTrack(1)
        assertEquals(1, player.playlist.size)
        assertFalse(player.isTrackQueued("John 3:17 (KJV)"))

        player.stop()
        assertFalse(player.isTrackActive("John 3:16 (KJV)"))
    }

    @Test
    fun testSaveGeneratedAudioToFile() = runBlocking {
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("tts_save_test")
        }.toFile()
        try {
            val service = TtsService(tempDir)
            val sourceMp3 = File(tempDir, "source.mp3").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00))
            }
            val destinationMp3 = File(tempDir, "saved/output_narration.mp3")

            val result = service.saveAudioToFile(sourceMp3, destinationMp3)
            assertTrue(result.isSuccess)
            assertTrue(destinationMp3.exists())
            assertEquals(sourceMp3.length(), destinationMp3.length())

            val track = AudioTrack(file = sourceMp3, title = "Genesis 1:1")
            val trackDest = File(tempDir, "saved/track_exported.mp3")
            val trackRes = service.saveTrackToFile(track, trackDest)
            assertTrue(trackRes.isSuccess)
            assertTrue(trackDest.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testTtsMp3EncoderProduces128kbpsMp3ForPiperAndKokoroSampleRates() {
        val tempDir = Files.createTempDirectory("tts_mp3_encode_test").toFile()
        try {
            val service = TtsService(tempDir)
            listOf(22050f, 24000f).forEach { sampleRate ->
                val wavFile = File(tempDir, "sine_${sampleRate.toInt()}.wav")
                val mp3File = File(tempDir, "sine_${sampleRate.toInt()}.mp3")
                writeSineWav(wavFile, sampleRate = sampleRate, durationSeconds = 1.0)

                val encoded = TtsMp3Encoder.encodeWavToMp3(wavFile, mp3File, TtsMp3Encoder.DEFAULT_BITRATE_KBPS)
                assertTrue(
                    encoded.isSuccess,
                    "Encoding WAV at ${sampleRate}Hz should succeed: ${encoded.exceptionOrNull()?.message}"
                )
                assertTrue(mp3File.exists() && mp3File.length() > 1024, "Encoded MP3 should be non-empty")

                // Verify MPEG frame bitrate is 128000 bps (128 kbps)
                val bitrateBps = readFirstMp3FrameBitrate(mp3File)
                assertEquals(128_000, bitrateBps, "Encoded MP3 at ${sampleRate}Hz must be 128 kbps")

                // Verify TtsService computes positive MP3 duration
                val durationMs = service.computeDurationMs(mp3File)
                assertTrue(durationMs in 800L..1300L, "Expected ~1000ms MP3 duration, got ${durationMs}ms")

                // Verify AudioCodecRegistry selects MP3 codec and creates a valid session
                val codec = AudioCodecRegistry.findCodec(mp3File)
                assertNotNull(codec, "AudioCodecRegistry should handle synthesized MP3 file")
                assertEquals("MP3", codec.name)
                val session = codec.createSession(mp3File)
                try {
                    assertTrue(session.durationMs > 0L, "Decoded MP3 session should have positive duration")
                } finally {
                    session.release()
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testTtsFileUtilsNormalizesToMp3() {
        assertEquals("John_3.mp3", TtsFileUtils.normalizeSaveAudioFilename("John_3"))
        assertEquals("John_3.mp3", TtsFileUtils.normalizeSaveAudioFilename("John_3.wav"))
        assertEquals("John_3.mp3", TtsFileUtils.normalizeSaveAudioFilename("John_3.WAV"))
        assertEquals("John_3.mp3", TtsFileUtils.normalizeSaveAudioFilename("John_3.mp3"))
        assertEquals("John_3.MP3", TtsFileUtils.normalizeSaveAudioFilename("John_3.MP3"))
        assertEquals("tts_audio.mp3", TtsFileUtils.normalizeSaveAudioFilename(""))
        assertEquals("tts_audio.mp3", TtsFileUtils.normalizeSaveAudioFilename("   "))
    }

    @Test
    fun testSectionQueuingInTtsService() = runBlocking {
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("tts_queue_test")
        }.toFile()
        try {
            val service = TtsService(tempDir)
            val player = AudioBiblePlayer()

            // Test queuing when idle
            service.queueSection(
                title = "Section I: Introduction",
                subtitle = "Study Guide",
                content = "This is the content of section one.",
                player = player
            )

            delay(100.milliseconds)
            assertTrue(service.isSynthesizing || service.statusMessage != null || player.currentTrack != null)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testPlanStateIncludesTtsService() {
        val state = PlanState()
        assertNotNull(state.ttsService)
        assertNotNull(state.audioService.player)
        assertFalse(state.showTtsSettingsDialog)
        state.showTtsSettingsDialog = true
        assertTrue(state.showTtsSettingsDialog)
        state.showTtsSettingsDialog = false

        state.openAudioTtsSettingsDialog(1)
        assertTrue(state.showTtsSettingsDialog)
        assertEquals(1, state.audioTtsSettingsInitialTab)

        state.openAudioTtsSettingsDialog(99)
        assertEquals(1, state.audioTtsSettingsInitialTab)
        state.openAudioTtsSettingsDialog(-5)
        assertEquals(0, state.audioTtsSettingsInitialTab)
    }

    @Test
    fun testTtsBoundedLruCacheEvictsOldestEntries() {
        val tempDir = Files.createTempDirectory("tts_lru_cache_test").toFile()
        try {
            val service = TtsService(tempDir, maxCacheBytes = 4_000L)
            val f1 = File(service.cacheDir, "oldest.mp3").apply {
                writeBytes(ByteArray(1_500))
                setLastModified(1_000L)
            }
            val f2 = File(service.cacheDir, "middle.mp3").apply {
                writeBytes(ByteArray(1_500))
                setLastModified(2_000L)
            }
            val f3 = File(service.cacheDir, "newer.mp3").apply {
                writeBytes(ByteArray(1_500))
                setLastModified(3_000L)
            }
            val f4 = File(service.cacheDir, "newest.mp3").apply {
                writeBytes(ByteArray(1_500))
                setLastModified(4_000L)
            }

            service.enforceCacheLimit(excludeFile = f4)

            assertFalse(f1.exists(), "Oldest entry should be evicted")
            assertFalse(f2.exists(), "Second oldest entry should be evicted to meet 4000-byte cap")
            assertTrue(f3.exists(), "More recent entry within budget should remain")
            assertTrue(f4.exists(), "Excluded newest entry must remain")
            assertTrue(service.getCacheSizeBytes() <= 4_000L, "Cache size should be bounded <= 4000 bytes")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testTtsCacheEvictsLegacyWavFilesAsWellAsMp3() {
        val tempDir = Files.createTempDirectory("tts_legacy_wav_cache_test").toFile()
        try {
            val service = TtsService(tempDir, maxCacheBytes = 3_000L)
            val legacyWav = File(service.cacheDir, "legacy_old.wav").apply {
                writeBytes(ByteArray(2_000))
                setLastModified(1_000L)
            }
            val recentMp3 = File(service.cacheDir, "recent.mp3").apply {
                writeBytes(ByteArray(2_000))
                setLastModified(5_000L)
            }

            service.enforceCacheLimit(excludeFile = recentMp3)

            assertFalse(legacyWav.exists(), "Legacy cached .wav file should be evicted under cache cap")
            assertTrue(recentMp3.exists(), "Excluded newest .mp3 file must remain")
            assertTrue(service.getCacheSizeBytes() <= 3_000L)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testHasSpeakableTextMatchesCleanForSpeechParity() {
        val samples = listOf(
            "",
            "   \n\t  ",
            "*** --- ... !!!",
            "In the beginning God created the heaven and the earth.",
            "<w lemma=\"strong:H7225\">In</w>",
            "<w lemma=\"strong:H7225\"></w>",
            "[1] [a] {Heb. note}",
            "[1] Hello",
            "H7225 G1234",
            "H7225 Grace",
            "strong:H7225",
            "--- 42 ---",
            "§ ¶ • † ‡",
            "<div><p>   </p></div>",
            "<div><p>Amen.</p></div>",
            "Psalm 119:105 — Thy word is a lamp unto my feet.",
            "   ***   ",
            "Εν αρχη ην ο λογος",
            "בְּרֵאשִׁית"
        )
        for (sample in samples) {
            val expected = TtsTextCleaner.cleanForSpeech(sample).any { it.isLetterOrDigit() }
            assertEquals(
                expected,
                TtsTextCleaner.hasSpeakableText(sample),
                "hasSpeakableText mismatch for input: '$sample'"
            )
        }
    }

    @Test
    fun testKokoroPersistentWorkerReusesProcessAndAutoStopsWhenIdle() = runBlocking {
        if (System.getProperty("os.name").lowercase().contains("win")) return@runBlocking
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("kokoro_worker_test").toFile()
        }
        val startCountFile = File(tempDir, "worker_starts.txt")
        val mockPython = File(tempDir, "mock_python.sh").apply {
            writeText(
                """
                #!/bin/sh
                if [ "${'$'}1" = "-c" ]; then
                    exit 0
                fi
                echo "start" >> "${startCountFile.absolutePath}"
                echo '{"ready": true}'
                while IFS= read -r line; do
                    case "${'$'}line" in
                        *'"cmd":"quit"'*)
                            echo '{"ok": true}'
                            exit 0
                            ;;
                        *)
                            out_path=$(printf '%s\n' "${'$'}line" | sed -n 's/.*"out_path":"\([^"]*\)".*/\1/p')
                            printf 'RIFFmockwav' > "${'$'}out_path"
                            echo '{"ok": true, "provider_info": "Active providers: [CPUExecutionProvider]"}'
                            ;;
                    esac
                done
                """.trimIndent()
            )
            setExecutable(true)
        }

        val kokoroMgr = KokoroManager(tempDir, workerIdleTimeoutMs = 350L)
        try {
            val voice = TtsVoiceCatalog.KOKORO_VOICES.first()
            val out1 = File(tempDir, "out1.wav")
            val out2 = File(tempDir, "out2.wav")

            val res1 = kokoroMgr.synthesize("First verse.", out1, voice, configuredPython = mockPython.absolutePath)
            assertTrue(res1.isSuccess, "First synthesis failed: ${res1.exceptionOrNull()?.message}")
            assertTrue(out1.exists() && out1.length() > 0)

            val res2 = kokoroMgr.synthesize("Second verse.", out2, voice, configuredPython = mockPython.absolutePath)
            assertTrue(res2.isSuccess, "Second synthesis failed: ${res2.exceptionOrNull()?.message}")
            assertTrue(out2.exists() && out2.length() > 0)

            // Persistent worker must be reused across both calls (only 1 process start)
            assertEquals(1, startCountFile.readLines().size, "Worker should be started only once across requests")
            assertTrue(kokoroMgr.isWorkerRunning, "Worker should still be alive right after synthesis")

            // Wait past idle timeout and confirm worker stops automatically
            delay(650.milliseconds)
            assertFalse(kokoroMgr.isWorkerRunning, "Worker should shut down automatically after idle timeout")
        } finally {
            kokoroMgr.shutdownWorker()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testKokoroCUDAandNonCUDASynthesisIfAvailable() = runBlocking {
        val userHome = System.getProperty("user.home")
        val appDir = File(userHome, ".bibleReadingPlan")
        val service = TtsService(appDir)

        val kokoroVoice = TtsVoiceCatalog.KOKORO_VOICES.first()
        if (service.kokoroManager.isAvailable()) {
            val sampleText = "In the beginning was the Word."

            // 1. Non-CUDA synthesis (existing script logic)
            service.setKokoroUseCuda(false)
            val nonCudaOut = File(service.cacheDir, "test_non_cuda.wav")
            val nonCudaRes = service.kokoroManager.synthesize(
                text = sampleText,
                outputWav = nonCudaOut,
                voice = kokoroVoice,
                useCuda = false
            )
            assertTrue(nonCudaRes.isSuccess, "Non-CUDA synthesis should succeed: ${nonCudaRes.exceptionOrNull()?.message}")
            assertTrue(nonCudaOut.exists() && nonCudaOut.length() > 1024)

            // 2. CUDA synthesis
            service.setKokoroUseCuda(true)
            val cudaOut = File(service.cacheDir, "test_cuda.wav")
            val cudaRes = service.kokoroManager.synthesize(
                text = sampleText,
                outputWav = cudaOut,
                voice = kokoroVoice,
                useCuda = true
            )
            assertTrue(cudaRes.isSuccess, "CUDA synthesis should succeed or fallback gracefully: ${cudaRes.exceptionOrNull()?.message}")
            assertTrue(cudaOut.exists() && cudaOut.length() > 1024)

            nonCudaOut.delete()
            cudaOut.delete()
        }
    }

    @Test
    fun testPiperSynthesisAndCachingIfInstalled() = runBlocking {
        val userHome = System.getProperty("user.home")
        val appDir = File(userHome, ".bibleReadingPlan")
        val service = TtsService(appDir)

        val voice = service.getActiveVoice()
        if (service.isVoiceReady(voice) && canSynthesizeToFile(service)) {
            val testSentence = "Let there be light: and there was light."
            val trackTitle = "Test Genesis 1:3"

            // 1. First synthesis
            val result = service.synthesizeAudio(testSentence, trackTitle)
            assertTrue(result.isSuccess, "Synthesis should succeed: ${result.exceptionOrNull()?.message}")
            val audioFile = result.getOrThrow()
            assertTrue(audioFile.exists())
            assertEquals("mp3", audioFile.extension.lowercase(), "Synthesized audio file should be .mp3")
            assertTrue(audioFile.length() > 1024, "Audio file should be non-empty MP3")

            // Verify 128kbps MP3 header and computed duration
            assertEquals(128_000, readFirstMp3FrameBitrate(audioFile))
            assertTrue(service.computeDurationMs(audioFile) > 0L, "MP3 duration should be positive")

            // 2. Second synthesis should be instantaneous cache hit
            val startMs = System.currentTimeMillis()
            val cachedResult = service.synthesizeAudio(testSentence, trackTitle)
            val elapsed = System.currentTimeMillis() - startMs
            assertTrue(cachedResult.isSuccess)
            assertEquals(audioFile.absolutePath, cachedResult.getOrThrow().absolutePath)
            assertTrue(elapsed < 100, "Cached retrieval should take less than 100ms, took ${elapsed}ms")

            // 3. AudioCodecRegistry can decode this MP3 audio file
            val codec = AudioCodecRegistry.findCodec(audioFile)
            assertNotNull(codec, "AudioCodecRegistry should handle synthesized MP3 file")
            assertEquals("MP3", codec.name)
        }
    }

    @Test
    fun testSwordPassageSynthesisAndPlayerIntegration() = runBlocking {
        val userHome = System.getProperty("user.home")
        val appDir = File(userHome, ".bibleReadingPlan")
        val service = TtsService(appDir)
        val player = AudioBiblePlayer()

        val voice = service.getActiveVoice()
        if (service.isVoiceReady(voice) && canSynthesizeToFile(service)) {
            val passageText = "In the beginning was the Word, and the Word was with God, and the Word was God."
            val cleanSpeech = TtsTextCleaner.formatPassageForSpeech("John", 1, passageText)

            val trackTitle = "John 1 (KJV)"
            val result = service.synthesizeAudio(cleanSpeech, trackTitle)
            assertTrue(result.isSuccess)

            val mp3File = result.getOrThrow()
            assertEquals("mp3", mp3File.extension.lowercase())
            val track = AudioTrack(file = mp3File, title = trackTitle)

            player.playTrack(track)
            assertEquals(trackTitle, player.currentTrack?.title)
            assertTrue(player.isPlaying)
            assertTrue(player.isTrackActive(trackTitle))

            // Pause & Resume
            player.pause()
            assertTrue(player.isPaused)
            player.resume()
            assertTrue(player.isPlaying)

            assertNotNull(player.currentTrack, "currentTrack should be populated while playing so AudioPlayerBar displays")

            player.stop()
            assertFalse(player.isPlaying)
            assertNull(player.currentTrack, "currentTrack should be null when stopped to dismiss AudioPlayerBar")
        }
    }

    /**
     * These tests use the developer's real ~/.bibleReadingPlan config. The System engine can only
     * produce an audio file on Linux when espeak-ng/espeak is installed (it must never speak
     * directly, see SystemTtsEngineTest), so skip when the configured engine cannot.
     */
    private fun canSynthesizeToFile(service: TtsService): Boolean {
        if (service.preferences.selectedEngine != TtsEngineType.SYSTEM) return true
        val os = System.getProperty("os.name").lowercase()
        return !os.contains("linux") || service.systemTtsEngine.linuxWavCommand() != null
    }

    private fun readFirstMp3FrameBitrate(mp3File: File): Int {
        FileInputStream(mp3File).use { fis ->
            BufferedInputStream(fis).use { bis ->
                val bitstream = Bitstream(bis)
                try {
                    val header = bitstream.readFrame()
                    assertNotNull(header, "Expected valid MPEG audio frame header in ${mp3File.name}")
                    return header.bitrate()
                } finally {
                    bitstream.close()
                }
            }
        }
    }

    private fun writeSineWav(outputFile: File, sampleRate: Float, durationSeconds: Double) {
        val numFrames = (sampleRate * durationSeconds).toInt()
        val pcmBytes = ByteArray(numFrames * 2)
        val freqHz = 440.0
        for (i in 0 until numFrames) {
            val sample = (sin(2.0 * PI * freqHz * i / sampleRate) * 16000.0).toInt().toShort()
            pcmBytes[i * 2] = (sample.toInt() and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
        }
        val format = AudioFormat(sampleRate, 16, 1, true, false)
        ByteArrayInputStream(pcmBytes).use { bais ->
            AudioInputStream(bais, format, numFrames.toLong()).use { ais ->
                AudioSystem.write(ais, AudioFileFormat.Type.WAVE, outputFile)
            }
        }
    }

    @Test
    fun testPiperVoiceConfigCompatibilityChecksAndRejectsMultiCodepointPhonemes() = runBlocking {
        val legacyConfig = """
            {
              "audio": {"sample_rate": 22050},
              "phoneme_id_map": {
                "_": [0],
                "^": [1],
                "$": [2],
                " ": [3],
                "a": [14],
                "\u026a": [74],
                "\"": [150]
              },
              "piper_version": "1.0.0"
            }
        """.trimIndent()
        assertTrue(PiperManager.isVoiceConfigCompatibleText(legacyConfig))

        val piper15ConfigWithDiphthong = """
            {
              "phoneme_id_map": {
                "_": [0],
                "a": [14],
                "aɪ": [161]
              },
              "piper_version": "1.5.0"
            }
        """.trimIndent()
        assertFalse(PiperManager.isVoiceConfigCompatibleText(piper15ConfigWithDiphthong))

        val piper15ConfigWithEscapedDiphthong = """
            {
              "phoneme_id_map": {
                "a\u026a": [161]
              }
            }
        """.trimIndent()
        assertFalse(PiperManager.isVoiceConfigCompatibleText(piper15ConfigWithEscapedDiphthong))

        val piper15ConfigWithVowelClusters = """
            {
              "phoneme_id_map": { "a": [14] },
              "vowel_clusters": [["a", "ɪ"]]
            }
        """.trimIndent()
        assertFalse(PiperManager.isVoiceConfigCompatibleText(piper15ConfigWithVowelClusters))
        assertFalse(PiperManager.isVoiceConfigCompatibleText("{corrupt"))

        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("piper_compat_test")
        }.toFile()
        try {
            val mgr = PiperManager(tempDir)
            val voice = TtsVoiceCatalog.findVoice("en_US-amy-medium")
            val modelFile = File(mgr.voicesDir, voice.modelFileName).apply { writeBytes(ByteArray(2048)) }
            val configFile = File(mgr.voicesDir, voice.configFileName).apply { writeText(piper15ConfigWithDiphthong) }

            assertFalse(mgr.isVoiceDownloaded(voice), "Incompatible 1.5.0 config should force re-download")

            val fakeExec = File(mgr.piperDir, if (mgr.isWindows) "piper.exe" else "piper").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
            assertTrue(fakeExec.exists())
            val synthRes = mgr.synthesize("Hello", File(tempDir, "out.wav"), voice)
            assertTrue(synthRes.isFailure)
            assertTrue(synthRes.exceptionOrNull()?.message?.contains("incompatible", ignoreCase = true) == true)

            configFile.writeText(legacyConfig)
            assertTrue(mgr.isVoiceDownloaded(voice), "Compatible 1.0.0 config should be accepted")
            assertTrue(modelFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testKokoroLangResolutionAndBinVoiceDiscovery() = runBlocking {
        assertEquals(KokoroManager.resolveKokoroLang("af_heart"), "en-us" to "a")
        assertEquals(KokoroManager.resolveKokoroLang("am_adam"), "en-us" to "a")
        assertEquals(KokoroManager.resolveKokoroLang("bf_emma"), "en-gb" to "b")
        assertEquals(KokoroManager.resolveKokoroLang("bm_george"), "en-gb" to "b")
        assertEquals(KokoroManager.resolveKokoroLang("ef_dora"), "es" to "e")
        assertEquals(KokoroManager.resolveKokoroLang("ff_siwis"), "fr-fr" to "f")

        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("kokoro_bin_test")
        }.toFile()
        try {
            val mgr = KokoroManager(tempDir)
            val binFile = File(tempDir, "custom_voices.bin")
            ZipOutputStream(binFile.outputStream()).use { zos ->
                listOf("af_heart.npy", "bf_emma.npy", "bm_custom.npy").forEach { entryName ->
                    zos.putNextEntry(ZipEntry(entryName))
                    zos.write(byteArrayOf(1, 2, 3, 4))
                    zos.closeEntry()
                }
            }

            val discovered = mgr.listVoiceIdsFromBin(binFile.absolutePath)
            assertEquals(setOf("af_heart", "bf_emma", "bm_custom"), discovered)

            if (!System.getProperty("os.name").lowercase().contains("win")) {
                val capturedReqFile = File(tempDir, "captured_req.txt")
                val mockPython = File(tempDir, "mock_python.sh").apply {
                    writeText(
                        """
                        #!/bin/sh
                        if [ "${'$'}1" = "-c" ]; then exit 0; fi
                        echo '{"ready": true}'
                        while IFS= read -r line; do
                            case "${'$'}line" in
                                *'"cmd":"quit"'*) echo '{"ok": true}'; exit 0 ;;
                                *)
                                    printf '%s\n' "${'$'}line" > "${capturedReqFile.absolutePath}"
                                    out_path=$(printf '%s\n' "${'$'}line" | sed -n 's/.*"out_path":"\([^"]*\)".*/\1/p')
                                    printf 'RIFFmockwav' > "${'$'}out_path"
                                    echo '{"ok": true}'
                                    ;;
                            esac
                        done
                        """.trimIndent()
                    )
                    setExecutable(true)
                }
                val ukVoice = TtsVoiceCatalog.findVoice("bf_emma")
                val outWav = File(tempDir, "uk.wav")
                val res = mgr.synthesize("In the beginning", outWav, ukVoice, configuredPython = mockPython.absolutePath)
                assertTrue(res.isSuccess)
                assertTrue(capturedReqFile.readText().contains("\"lang\":\"en-gb\""))
                mgr.shutdownWorker()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
