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
            assertEquals("", defaultPrefs.kokoroBinaryPath)
            assertEquals("", defaultPrefs.kokoroVoicesPath)
            assertFalse(defaultPrefs.kokoroUseCuda)
            assertEquals("", defaultPrefs.customDownloadDir)
            assertEquals("", defaultPrefs.piperBinaryDownloadUrl)
            assertEquals("", defaultPrefs.piperVoicesBaseUrl)
            assertEquals("", defaultPrefs.kokoroModelUrl)
            assertEquals("", defaultPrefs.kokoroVoicesUrl)
            assertEquals("", defaultPrefs.kokoroCpuRuntimeUrl)
            assertEquals("", defaultPrefs.kokoroCudaRuntimeUrl)

            val updated = TtsPreferences(
                selectedEngine = TtsEngineType.KOKORO,
                selectedVoiceId = "af_bella",
                speechRate = 1.2f,
                sentenceSilence = 0.3f,
                autoDownloadVoice = false,
                kokoroBinaryPath = "/models/kokoro.onnx",
                kokoroVoicesPath = "/models/voices.bin",
                kokoroUseCuda = true,
                customDownloadDir = "/custom/tts-downloads",
                piperBinaryDownloadUrl = "https://mirror.example.com/piper.tar.gz",
                piperVoicesBaseUrl = "https://mirror.example.com/piper-voices",
                kokoroModelUrl = "https://mirror.example.com/kokoro.onnx",
                kokoroVoicesUrl = "https://mirror.example.com/voices.bin",
                kokoroCpuRuntimeUrl = "https://mirror.example.com/ort-cpu.jar",
                kokoroCudaRuntimeUrl = "https://mirror.example.com/ort-gpu.jar"
            )
            prefMgr.savePreferences(updated)

            val reloaded = prefMgr.loadPreferences()
            assertEquals(TtsEngineType.KOKORO, reloaded.selectedEngine)
            assertEquals("af_bella", reloaded.selectedVoiceId)
            assertEquals(1.2f, reloaded.speechRate, 0.01f)
            assertEquals(0.3f, reloaded.sentenceSilence, 0.01f)
            assertFalse(reloaded.autoDownloadVoice)
            assertEquals("/models/kokoro.onnx", reloaded.kokoroBinaryPath)
            assertEquals("/models/voices.bin", reloaded.kokoroVoicesPath)
            assertTrue(reloaded.kokoroUseCuda)
            assertEquals("/custom/tts-downloads", reloaded.customDownloadDir)
            assertEquals("https://mirror.example.com/piper.tar.gz", reloaded.piperBinaryDownloadUrl)
            assertEquals("https://mirror.example.com/piper-voices", reloaded.piperVoicesBaseUrl)
            assertEquals("https://mirror.example.com/kokoro.onnx", reloaded.kokoroModelUrl)
            assertEquals("https://mirror.example.com/voices.bin", reloaded.kokoroVoicesUrl)
            assertEquals("https://mirror.example.com/ort-cpu.jar", reloaded.kokoroCpuRuntimeUrl)
            assertEquals("https://mirror.example.com/ort-gpu.jar", reloaded.kokoroCudaRuntimeUrl)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testKokoroPathResolutionAndCustomConfiguration() {
        val tempDir = Files.createTempDirectory("kokoro_path_test").toFile()
        try {
            val kokoroMgr = KokoroManager(tempDir, phonemizerOverride = { _, _ -> "həloʊ" })
            assertFalse(kokoroMgr.isAvailable())

            // Test custom model path resolution
            val fakeModel = File(tempDir, "custom_kokoro.onnx").apply { writeBytes(ByteArray(2048)) }
            val resolvedModel = kokoroMgr.resolveModelFile(fakeModel.absolutePath)
            assertEquals(fakeModel.absolutePath, resolvedModel.absolutePath)

            // Test custom voices path resolution
            val fakeVoices = File(tempDir, "custom_voices.bin").apply { writeBytes(ByteArray(2048)) }
            val resolvedVoices = kokoroMgr.resolveVoicesFile(fakeVoices.absolutePath)
            assertEquals(fakeVoices.absolutePath, resolvedVoices.absolutePath)

            // Without a downloaded runtime JAR, Kokoro is still not available
            assertFalse(kokoroMgr.isAvailable(fakeModel.absolutePath, fakeVoices.absolutePath, useCuda = false))

            // Install mock CPU ORT JAR with expected class entry
            val cpuRuntimeJar = kokoroMgr.runtimeJarFile(useCuda = false).apply { parentFile.mkdirs() }
            ZipOutputStream(cpuRuntimeJar.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("ai/onnxruntime/OrtEnvironment.class"))
                zos.write(ByteArray(4096) { idx -> ((idx * 31) xor (idx ushr 3)).toByte() })
                zos.closeEntry()
            }
            kokoroMgr.invalidateCache()
            assertTrue(kokoroMgr.isAvailable(fakeModel.absolutePath, fakeVoices.absolutePath, useCuda = false))
            assertFalse(kokoroMgr.isAvailable(fakeModel.absolutePath, fakeVoices.absolutePath, useCuda = true))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testNvidiaGpuDetectionFallbacks() {
        val tempDir = Files.createTempDirectory("nvidia_detect_test").toFile()
        try {
            val mgr = KokoroManager(tempDir, phonemizerOverride = { _, _ -> "həloʊ" })

            fun newRoot(): File = Files.createTempDirectory(tempDir.toPath(), "root").toFile()

            // Nothing present
            val emptyRoot = newRoot()
            assertFalse(mgr.isNvidiaGpuPresent(osName = "Linux", pathEnv = "", rootPrefix = emptyRoot))

            // Device node fallback (/dev/nvidia0)
            val devRoot = newRoot()
            File(devRoot, "dev/nvidia0").apply { parentFile.mkdirs(); createNewFile() }
            assertTrue(mgr.isNvidiaGpuPresent(osName = "Linux", pathEnv = "", rootPrefix = devRoot))

            // libcuda.so.1 fallback
            val libRoot = newRoot()
            File(libRoot, "usr/lib/x86_64-linux-gnu/libcuda.so.1").apply { parentFile.mkdirs(); createNewFile() }
            assertTrue(mgr.isNvidiaGpuPresent(osName = "Linux", pathEnv = "", rootPrefix = libRoot))

            // /proc/driver/nvidia/version fallback
            val procRoot = newRoot()
            File(procRoot, "proc/driver/nvidia/version").apply { parentFile.mkdirs(); createNewFile() }
            assertTrue(mgr.isNvidiaGpuPresent(osName = "Linux", pathEnv = "", rootPrefix = procRoot))

            // Flatpak NVIDIA GL extension fallback
            val flatpakRoot = newRoot()
            File(flatpakRoot, "usr/lib/x86_64-linux-gnu/GL/nvidia-560-35-03/extra/libcuda.so.1")
                .apply { parentFile.mkdirs(); createNewFile() }
            assertTrue(mgr.isNvidiaGpuPresent(osName = "Linux", pathEnv = "", rootPrefix = flatpakRoot))

            // PATH lookup fallback
            val binDir = File(newRoot(), "custom/bin").apply { mkdirs() }
            File(binDir, "nvidia-smi").createNewFile()
            assertTrue(mgr.isNvidiaGpuPresent(osName = "Linux", pathEnv = binDir.absolutePath, rootPrefix = emptyRoot))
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
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("kokoro_ort_engine_test").toFile()
        }
        val kokoroDir = File(tempDir, "tts/kokoro").apply { mkdirs() }
        File(kokoroDir, "kokoro.onnx").writeBytes(ByteArray(2048))
        val voicesFile = File(kokoroDir, "voices-v1.0.bin")
        writeMockVoicesZip(voicesFile, listOf("af_bella", "bf_emma"))

        var engineCreations = 0
        var engineCloses = 0
        val capturedTokenLengths = mutableListOf<Int>()

        val kokoroMgr = KokoroManager(
            appDir = tempDir,
            workerIdleTimeoutMs = 350L,
            phonemizerOverride = { text, _ ->
                if (text.contains("First")) "fˈɜːst vˈɜːs." else "sˈɛkənd vˈɜːs."
            },
            engineFactory = { _ ->
                engineCreations++
                object : KokoroManager.KokoroOnnxEngine {
                    override fun infer(paddedTokens: LongArray, style: FloatArray, speed: Float): FloatArray {
                        assertEquals(0L, paddedTokens.first())
                        assertEquals(0L, paddedTokens.last())
                        assertEquals(256, style.size)
                        capturedTokenLengths.add(paddedTokens.size)
                        return FloatArray(2400) { idx -> sin(idx * 0.1).toFloat() * 0.5f }
                    }

                    override fun close() {
                        engineCloses++
                    }
                }
            }
        )

        try {
            val voice = TtsVoiceCatalog.findVoice("af_bella")
            val out1 = File(tempDir, "out1.wav")
            val out2 = File(tempDir, "out2.wav")

            val res1 = kokoroMgr.synthesize("First verse.", out1, voice)
            assertTrue(res1.isSuccess, "First synthesis failed: ${res1.exceptionOrNull()?.message}")
            assertTrue(out1.exists() && out1.length() > 44)

            val res2 = kokoroMgr.synthesize("Second verse.", out2, voice)
            assertTrue(res2.isSuccess, "Second synthesis failed: ${res2.exceptionOrNull()?.message}")
            assertTrue(out2.exists() && out2.length() > 44)

            assertEquals(1, engineCreations, "ORT session should be created once across requests")
            assertEquals(2, capturedTokenLengths.size)
            assertTrue(kokoroMgr.isWorkerRunning, "ORT session should stay active right after synthesis")

            delay(650.milliseconds)
            assertFalse(kokoroMgr.isWorkerRunning, "ORT session should close automatically after idle timeout")
            assertEquals(1, engineCloses)
        } finally {
            kokoroMgr.release()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testKokoroCUDAandNonCUDASynthesisIfAvailable() = runBlocking {
        val userHome = System.getProperty("user.home")
        val appDir = File(userHome, ".bibleReadingPlan")
        val service = TtsService(appDir)

        val kokoroVoice = TtsVoiceCatalog.KOKORO_VOICES.first()
        if (service.kokoroManager.isAvailable(useCuda = false)) {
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

            // 2. CUDA synthesis (only when CUDA runtime JAR is installed)
            val cudaOut = File(service.cacheDir, "test_cuda.wav")
            if (service.kokoroManager.isAvailable(useCuda = true)) {
                service.setKokoroUseCuda(true)
                val cudaRes = service.kokoroManager.synthesize(
                    text = sampleText,
                    outputWav = cudaOut,
                    voice = kokoroVoice,
                    useCuda = true
                )
                assertTrue(cudaRes.isSuccess, "CUDA synthesis should succeed or fallback gracefully: ${cudaRes.exceptionOrNull()?.message}")
                assertTrue(cudaOut.exists() && cudaOut.length() > 1024)
            }

            // 3. British English (en-gb -> en) and French (fr-fr -> fr) voice phonemization
            val ukVoice = TtsVoiceCatalog.findVoice("bf_emma")
            val ukOut = File(service.cacheDir, "test_uk.wav")
            val ukRes = service.kokoroManager.synthesize(
                text = sampleText,
                outputWav = ukOut,
                voice = ukVoice,
                useCuda = false
            )
            assertTrue(ukRes.isSuccess, "UK Kokoro synthesis (bf_emma) should succeed: ${ukRes.exceptionOrNull()?.message}")
            assertTrue(ukOut.exists() && ukOut.length() > 1024)

            val frVoice = TtsVoiceCatalog.findVoice("ff_siwis")
            val frOut = File(service.cacheDir, "test_fr.wav")
            val frRes = service.kokoroManager.synthesize(
                text = "Bonjour le monde.",
                outputWav = frOut,
                voice = frVoice,
                useCuda = false
            )
            assertTrue(frRes.isSuccess, "French Kokoro synthesis (ff_siwis) should succeed: ${frRes.exceptionOrNull()?.message}")
            assertTrue(frOut.exists() && frOut.length() > 1024)

            nonCudaOut.delete()
            cudaOut.delete()
            ukOut.delete()
            frOut.delete()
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

        // Verify tokenizer and chunking
        val tokens = KokoroTokenizer.tokenizeUnpadded("həloʊ.")
        assertTrue(tokens.isNotEmpty())
        val padded = KokoroTokenizer.padWithBosEos(tokens)
        assertEquals(0L, padded.first())
        assertEquals(0L, padded.last())
        assertEquals(tokens.size + 2, padded.size)

        val longPhonemes = List(20) { "ɪn ðə bɪɡˈɪnɪŋ." }.joinToString(" ")
        val chunks = KokoroTokenizer.splitPhonemes(longPhonemes, maxLength = 80)
        assertTrue(chunks.size >= 4)
        assertTrue(chunks.all { it.length <= 80 })

        // Verify piper_phonemize voice normalization and JSON parser
        val phonemizer = KokoroPhonemizer(File("."))
        assertEquals("en", phonemizer.normalizeVoiceForPiperPhonemize("en-gb"))
        assertEquals("fr", phonemizer.normalizeVoiceForPiperPhonemize("fr-fr"))
        assertEquals("cmn", phonemizer.normalizeVoiceForPiperPhonemize("zh"))
        assertEquals("en-us", phonemizer.normalizeVoiceForPiperPhonemize("en-us"))
        assertEquals("pt-br", phonemizer.normalizeVoiceForPiperPhonemize("pt-br"))
        val parsed = phonemizer.parsePiperPhonemizeLine(
            """{"phonemes":["ɪ","n"," ","ð","ə","."]}"""
        )
        assertEquals("ɪn ðə.", parsed)

        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("kokoro_bin_test")
        }.toFile()
        try {
            val capturedLangs = mutableListOf<String>()
            val mgr = KokoroManager(
                appDir = tempDir,
                phonemizerOverride = { _, lang ->
                    capturedLangs.add(lang)
                    "ɪn ðə bɪɡˈɪnɪŋ."
                },
                engineFactory = { _ ->
                    object : KokoroManager.KokoroOnnxEngine {
                        override fun infer(paddedTokens: LongArray, style: FloatArray, speed: Float): FloatArray =
                            FloatArray(1200) { 0.25f }
                        override fun close() {}
                    }
                }
            )
            val modelFile = File(mgr.kokoroDir, "kokoro.onnx").apply { writeBytes(ByteArray(2048)) }
            val binFile = File(tempDir, "custom_voices.bin")
            writeMockVoicesZip(binFile, listOf("af_heart", "bf_emma", "bm_custom"))

            val discovered = mgr.listVoiceIdsFromBin(binFile.absolutePath)
            assertEquals(setOf("af_heart", "bf_emma", "bm_custom"), discovered)

            // Verify NpyReader loads exact frame slice
            val voiceTable = KokoroNpyReader.loadVoice(binFile, "bf_emma")
            assertEquals(510, voiceTable.numFrames)
            assertEquals(256, voiceTable.dim)
            assertEquals(1000.0f, voiceTable.styleFor(0)[0], 0.0001f)
            assertEquals(1005.0f, voiceTable.styleFor(5)[0], 0.0001f)

            val ukVoice = TtsVoiceCatalog.findVoice("bf_emma")
            val outWav = File(tempDir, "uk.wav")
            val res = mgr.synthesize(
                "In the beginning",
                outWav,
                ukVoice,
                configuredModel = modelFile.absolutePath,
                configuredVoices = binFile.absolutePath
            )
            assertTrue(res.isSuccess, "Synthesis failed: ${res.exceptionOrNull()?.message}")
            assertEquals(listOf("en-gb"), capturedLangs)
            mgr.shutdownWorker()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testKokoroRuntimeSelectionAvailabilityAndChildWorker() = runBlocking {
        val tempDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("kokoro_runtime_test")
        }.toFile()
        try {
            val mgr = KokoroManager(
                appDir = tempDir,
                phonemizerOverride = { _, _ -> "həloʊ." }
            )
            assertEquals(KokoroManager.DEFAULT_CPU_RUNTIME_URL, mgr.runtimeDownloadUrl(useCuda = false))
            assertEquals(KokoroManager.DEFAULT_CUDA_RUNTIME_URL, mgr.runtimeDownloadUrl(useCuda = true))
            assertTrue(mgr.runtimeJarFile(useCuda = false).name.contains("onnxruntime-"))
            assertTrue(mgr.runtimeJarFile(useCuda = true).name.contains("onnxruntime_gpu-"))

            File(mgr.kokoroDir, "kokoro-v1.0.int8.onnx").writeBytes(ByteArray(2048))
            val voicesFile = File(mgr.kokoroDir, "voices-v1.0.bin")
            writeMockVoicesZip(voicesFile, listOf("af_heart"))

            // Neither CPU nor CUDA runtime installed yet -> unavailable for both modes
            assertFalse(mgr.isRuntimeInstalled(useCuda = false))
            assertFalse(mgr.isRuntimeInstalled(useCuda = true))
            assertFalse(mgr.isAvailable(useCuda = false))
            assertFalse(mgr.isAvailable(useCuda = true))

            // Install CPU runtime JAR (real ORT JAR from desktopTest classpath)
            val testOrtJar = File(ai.onnxruntime.OrtEnvironment::class.java.protectionDomain.codeSource.location.toURI())
            assertTrue(testOrtJar.exists() && testOrtJar.isFile)
            val cpuJarTarget = mgr.runtimeJarFile(useCuda = false).apply { parentFile.mkdirs() }
            Files.copy(testOrtJar.toPath(), cpuJarTarget.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            mgr.invalidateCache()

            assertTrue(mgr.isRuntimeInstalled(useCuda = false))
            assertFalse(mgr.isRuntimeInstalled(useCuda = true))
            assertTrue(mgr.isAvailable(useCuda = false))
            assertFalse(mgr.isAvailable(useCuda = true))

            // Requesting CUDA synthesis without CUDA runtime fails clearly
            val voice = TtsVoiceCatalog.findVoice("af_heart")
            val missingCudaRes = mgr.synthesize("Hello", File(tempDir, "cuda_missing.wav"), voice, useCuda = true)
            assertTrue(missingCudaRes.isFailure)
            assertTrue(missingCudaRes.exceptionOrNull()?.message?.contains("CUDA", ignoreCase = true) == true)

            // Launching ChildProcessOrtEngine against dummy model proves child JVM + KokoroOrtWorker + ORT init work end-to-end
            val workerInitRes = mgr.synthesize("Hello", File(tempDir, "dummy.wav"), voice, useCuda = false)
            assertTrue(workerInitRes.isFailure)
            val errMsg = workerInitRes.exceptionOrNull()?.message.orEmpty()
            assertTrue(
                errMsg.contains("Kokoro worker initialization failed", ignoreCase = true) ||
                    errMsg.contains("Protobuf", ignoreCase = true) ||
                    errMsg.contains("Load model", ignoreCase = true),
                "Expected structured ORT worker model error, got: $errMsg"
            )
            assertFalse(mgr.isWorkerRunning)

            // Verify TtsService kokoroUseCuda preference toggling
            val svc = TtsService(tempDir)
            svc.setKokoroUseCuda(false, autoDownloadIfKokoroSelected = false)
            assertFalse(svc.preferences.kokoroUseCuda)
            svc.setKokoroUseCuda(true, autoDownloadIfKokoroSelected = false)
            assertTrue(svc.preferences.kokoroUseCuda)
            svc.release()

            // If real Kokoro model & voices exist in user home, verify full child JVM synthesis end-to-end
            val realKokoroDir = File(System.getProperty("user.home"), ".bibleReadingPlan/tts/kokoro")
            val realModel = File(realKokoroDir, "kokoro-v1.0.int8.onnx")
            val realVoices = File(realKokoroDir, "voices-v1.0.bin")
            if (realModel.exists() && realVoices.exists()) {
                val realOut = File(tempDir, "real_child_worker.wav")
                val realRes = mgr.synthesize(
                    text = "Hello world.",
                    outputWav = realOut,
                    voice = voice,
                    configuredModel = realModel.absolutePath,
                    configuredVoices = realVoices.absolutePath,
                    useCuda = false
                )
                assertTrue(realRes.isSuccess, "Child JVM worker synthesis failed: ${realRes.exceptionOrNull()?.message}")
                assertTrue(realOut.exists() && realOut.length() > 1024)
                assertTrue(mgr.isWorkerRunning)
                mgr.shutdownWorker()
                assertFalse(mgr.isWorkerRunning)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testCustomDownloadDirectoryAndDownloadSourceConfiguration() = runBlocking {
        val appDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("tts_custom_dir_app").toFile()
        }
        val customDir = withContext(Dispatchers.IO) {
            Files.createTempDirectory("tts_custom_dir_target").toFile()
        }
        try {
            val service = TtsService(appDir, autoDownloadKokoroOnSelect = false)
            try {
                val defaultTtsDir = File(appDir, "tts")
                assertEquals(defaultTtsDir.absolutePath, service.resolveTtsDownloadDir().absolutePath)
                assertEquals(File(defaultTtsDir, "piper").absolutePath, service.piperManager.piperDir.absolutePath)
                assertEquals(File(defaultTtsDir, "voices").absolutePath, service.piperManager.voicesDir.absolutePath)
                assertEquals(File(defaultTtsDir, "kokoro").absolutePath, service.kokoroManager.kokoroDir.absolutePath)

                // Verify Piper voice URL rewriting with custom base URL
                val lessac = TtsVoiceCatalog.findVoice("en_US-lessac-medium")
                val (defaultModelUrl, defaultConfigUrl) = service.piperManager.resolveVoiceDownloadUrls(lessac, "")
                assertEquals(lessac.downloadUrl, defaultModelUrl)
                assertEquals(lessac.configDownloadUrl, defaultConfigUrl)

                val (mirrorModelUrl, mirrorConfigUrl) = service.piperManager.resolveVoiceDownloadUrls(
                    lessac,
                    "https://mirror.example.com/piper-voices/"
                )
                assertTrue(mirrorModelUrl.startsWith("https://mirror.example.com/piper-voices/en/en_US/"))
                assertTrue(mirrorConfigUrl.endsWith(".onnx.json"))

                // Switch target download directory
                service.setCustomDownloadDir(customDir.absolutePath)
                assertEquals(customDir.absolutePath, service.resolveTtsDownloadDir().absolutePath)
                assertEquals(File(customDir, "piper").absolutePath, service.piperManager.piperDir.absolutePath)
                assertEquals(File(customDir, "voices").absolutePath, service.piperManager.voicesDir.absolutePath)
                assertEquals(File(customDir, "kokoro").absolutePath, service.kokoroManager.kokoroDir.absolutePath)
                assertEquals(File(defaultTtsDir, "cache").absolutePath, service.cacheDir.absolutePath)

                // Place Kokoro files into custom download directory + configure custom URLs
                val kokoroSubDir = File(customDir, "kokoro").apply { mkdirs() }
                val modelBytes = ByteArray(2048) { idx -> (idx % 251).toByte() }
                val voicesFile = File(kokoroSubDir, "voices-v1.0.bin")
                writeMockVoicesZip(voicesFile, listOf("af_heart"))
                val modelFile = File(kokoroSubDir, "kokoro-v1.0.int8.onnx").apply { writeBytes(modelBytes) }
                assertTrue(modelFile.exists())

                val resolvedModel = service.kokoroManager.resolveModelFile()
                val resolvedVoices = service.kokoroManager.resolveVoicesFile()
                assertEquals(modelFile.absolutePath, resolvedModel.absolutePath)
                assertEquals(voicesFile.absolutePath, resolvedVoices.absolutePath)

                // Verify local HTTP server 1-click download into custom directory
                val downloadedRuntimeDir = Files.createTempDirectory("kokoro_dl_target").toFile()
                val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
                try {
                    val mockJarBytes = java.io.ByteArrayOutputStream().use { baos ->
                        ZipOutputStream(baos).use { zos ->
                            zos.putNextEntry(ZipEntry("ai/onnxruntime/OrtEnvironment.class"))
                            zos.write(ByteArray(4096) { idx -> ((idx * 31) xor (idx ushr 3)).toByte() })
                            zos.closeEntry()
                        }
                        baos.toByteArray()
                    }
                    val mockVoicesBytes = File(kokoroSubDir, "voices-v1.0.bin").readBytes()
                    server.createContext("/kokoro.onnx") { ex ->
                        ex.sendResponseHeaders(200, modelBytes.size.toLong())
                        ex.responseBody.use { it.write(modelBytes) }
                    }
                    server.createContext("/voices.bin") { ex ->
                        ex.sendResponseHeaders(200, mockVoicesBytes.size.toLong())
                        ex.responseBody.use { it.write(mockVoicesBytes) }
                    }
                    server.createContext("/ort-cpu.jar") { ex ->
                        ex.sendResponseHeaders(200, mockJarBytes.size.toLong())
                        ex.responseBody.use { it.write(mockJarBytes) }
                    }
                    server.start()
                    val baseUrl = "http://127.0.0.1:${server.address.port}"

                    val dlMgr = KokoroManager(
                        appDir = downloadedRuntimeDir,
                        phonemizerOverride = { _, _ -> "həloʊ." }
                    )
                    val dlRes = dlMgr.downloadModelAndVoices(
                        useCuda = false,
                        customModelUrl = "$baseUrl/kokoro.onnx",
                        customVoicesUrl = "$baseUrl/voices.bin",
                        customCpuRuntimeUrl = "$baseUrl/ort-cpu.jar"
                    )
                    assertTrue(dlRes.isSuccess, "1-click download failed: ${dlRes.exceptionOrNull()?.message}")
                    assertTrue(dlMgr.isRuntimeInstalled(useCuda = false))
                    assertTrue(dlMgr.isAvailable(useCuda = false))
                } finally {
                    server.stop(0)
                    downloadedRuntimeDir.deleteRecursively()
                }

                // Verify custom URL setters + resetAdvancedDownloadSettings
                service.setPiperBinaryDownloadUrl("https://mirror.example.com/piper.tar.gz")
                service.setPiperVoicesBaseUrl("https://mirror.example.com/voices")
                service.setKokoroModelUrl("https://mirror.example.com/model.onnx")
                service.setKokoroVoicesUrl("https://mirror.example.com/voices.bin")
                service.setKokoroCpuRuntimeUrl("https://mirror.example.com/cpu.jar")
                service.setKokoroCudaRuntimeUrl("https://mirror.example.com/cuda.jar")
                service.setKokoroBinaryPath("/tmp/custom.onnx")
                service.setKokoroVoicesPath("/tmp/custom.bin")
                assertEquals("https://mirror.example.com/model.onnx", service.preferences.kokoroModelUrl)

                service.resetAdvancedDownloadSettings()
                assertEquals("", service.preferences.customDownloadDir)
                assertEquals("", service.preferences.piperBinaryDownloadUrl)
                assertEquals("", service.preferences.piperVoicesBaseUrl)
                assertEquals("", service.preferences.kokoroModelUrl)
                assertEquals("", service.preferences.kokoroVoicesUrl)
                assertEquals("", service.preferences.kokoroCpuRuntimeUrl)
                assertEquals("", service.preferences.kokoroCudaRuntimeUrl)
                assertEquals("", service.preferences.kokoroBinaryPath)
                assertEquals("", service.preferences.kokoroVoicesPath)
                assertEquals(defaultTtsDir.absolutePath, service.resolveTtsDownloadDir().absolutePath)
            } finally {
                service.release()
            }
        } finally {
            appDir.deleteRecursively()
            customDir.deleteRecursively()
        }
    }

    private fun writeMockVoicesZip(zipFile: File, voiceIds: List<String>) {
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            voiceIds.forEachIndexed { vIdx, id ->
                zos.putNextEntry(ZipEntry("$id.npy"))
                val headerText = "{'descr': '<f4', 'fortran_order': False, 'shape': (510, 1, 256), }"
                var headerBytes = headerText.toByteArray(Charsets.US_ASCII)
                val padLen = (16 - ((10 + headerBytes.size + 1) % 16)) % 16
                headerBytes = headerBytes + ByteArray(padLen) { ' '.code.toByte() } + byteArrayOf('\n'.code.toByte())
                val buf = java.nio.ByteBuffer.allocate(10 + headerBytes.size + 510 * 256 * 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                buf.put(byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte()))
                buf.put(1.toByte())
                buf.put(0.toByte())
                buf.putShort(headerBytes.size.toShort())
                buf.put(headerBytes)
                for (frame in 0 until 510) {
                    val value = (vIdx * 1000 + frame).toFloat()
                    for (dim in 0 until 256) {
                        buf.putFloat(value)
                    }
                }
                zos.write(buf.array())
                zos.closeEntry()
            }
        }
    }
}
