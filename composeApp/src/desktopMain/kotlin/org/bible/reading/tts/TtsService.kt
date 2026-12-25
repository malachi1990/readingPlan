package org.bible.reading.tts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import javazoom.jl.decoder.Bitstream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bible.reading.diagnostics.UiDiagnostics
import org.bible.reading.audio.model.AudioTrack
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.jsword.ChapterPassage
import org.crosswire.jsword.book.Book
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import javax.sound.sampled.AudioSystem

class TtsService(
    val appDir: File,
    scope: CoroutineScope? = null,
    val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val autoDownloadKokoroOnSelect: Boolean = true
) {
    private val ownsScope: Boolean = scope == null
    private val scope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    companion object {
        const val DEFAULT_MAX_CACHE_BYTES = 300L * 1024L * 1024L
        private const val STALE_TEMP_AGE_MS = 60L * 60L * 1000L
        private val CACHED_AUDIO_EXTENSIONS = setOf("mp3", "wav", "ogg", "flac")
    }

    private val preferencesManager = TtsPreferencesManager(appDir)

    var preferences by mutableStateOf(preferencesManager.loadPreferences())
        private set

    fun resolveTtsDownloadDir(customDir: String = preferences.customDownloadDir): File {
        val trimmed = customDir.trim()
        return if (trimmed.isNotBlank()) File(trimmed) else File(appDir, "tts")
    }

    @Volatile private var piperManagerInitialized = false
    val piperManager: PiperManager by lazy {
        piperManagerInitialized = true
        PiperManager(appDir) { resolveTtsDownloadDir() }
    }
    @Volatile private var kokoroManagerInitialized = false
    val kokoroManager: KokoroManager by lazy {
        kokoroManagerInitialized = true
        KokoroManager(appDir, ttsDirProvider = { resolveTtsDownloadDir() })
    }
    val systemTtsEngine: SystemTtsEngine by lazy { SystemTtsEngine() }

    val cacheDir: File by lazy { File(File(appDir, "tts"), "cache").apply { mkdirs() } }
    private val cacheLock = Any()

    internal var directSynthesizerOverride: (suspend (text: String, targetMp3File: File, voice: TtsVoice) -> Result<File>)? = null
    @Volatile private var audioLibraryInitialized = false
    val audioLibrary: TtsAudioLibrary by lazy {
        audioLibraryInitialized = true
        TtsAudioLibrary(this)
    }

    // Observable states for UI feedback
    var isSynthesizing by mutableStateOf(false)
        private set

    var currentReadingTitle by mutableStateOf<String?>(null)
        private set

    var statusMessage by mutableStateOf<String?>(null)
        private set

    var isDownloading by mutableStateOf(false)
        private set

    var downloadingVoiceId by mutableStateOf<String?>(null)
        private set

    var downloadProgress by mutableFloatStateOf(0f)
        private set

    private var activeJob: Job? = null
    private var downloadJob: Job? = null
    private var downloadingEngineType: TtsEngineType? = null
    private val activeQueueJobs = Collections.synchronizedSet(mutableSetOf<Job>())
    private val queueMutex = Mutex()

    fun updatePreferences(newPrefs: TtsPreferences) {
        preferences = newPrefs
        preferencesManager.savePreferences(newPrefs)
    }

    fun setEngine(engine: TtsEngineType, autoDownloadKokoro: Boolean = autoDownloadKokoroOnSelect) {
        val previousEngine = preferences.selectedEngine
        val voices = TtsVoiceCatalog.getVoicesForEngine(engine)
        val newVoice = voices.firstOrNull()?.id ?: preferences.selectedVoiceId
        updatePreferences(preferences.copy(selectedEngine = engine, selectedVoiceId = newVoice))
        if (previousEngine == TtsEngineType.KOKORO && engine != TtsEngineType.KOKORO) {
            if (isDownloading && downloadingEngineType == TtsEngineType.KOKORO) {
                cancelDownload()
            }
            if (kokoroManager.isWorkerRunning) {
                scope.launch {
                    kokoroManager.shutdownWorker()
                }
            }
        }
        if (engine == TtsEngineType.KOKORO && autoDownloadKokoro) {
            val activeVoice = getActiveVoice()
            scope.launch {
                if (!isVoiceReadyAsync(activeVoice) && !isDownloading) {
                    downloadVoiceAsync(activeVoice)
                }
            }
        }
    }

    fun setVoice(voiceId: String) {
        updatePreferences(preferences.copy(selectedVoiceId = voiceId))
    }

    fun setSpeechRate(rate: Float) {
        updatePreferences(preferences.copy(speechRate = rate.coerceIn(0.7f, 1.6f)))
    }

    fun setSentenceSilence(silence: Float) {
        updatePreferences(preferences.copy(sentenceSilence = silence.coerceIn(0.0f, 0.8f)))
    }

    fun setKokoroBinaryPath(path: String) {
        updatePreferences(preferences.copy(kokoroBinaryPath = path.trim()))
        kokoroManager.invalidateCache()
    }

    fun setKokoroVoicesPath(path: String) {
        updatePreferences(preferences.copy(kokoroVoicesPath = path.trim()))
        kokoroManager.invalidateCache()
    }

    fun setKokoroUseCuda(useCuda: Boolean, autoDownloadIfKokoroSelected: Boolean = false) {
        val changed = preferences.kokoroUseCuda != useCuda
        updatePreferences(preferences.copy(kokoroUseCuda = useCuda))
        kokoroManager.invalidateCache()
        if (changed) {
            if (kokoroManager.isWorkerRunning) {
                scope.launch {
                    kokoroManager.shutdownWorker()
                }
            }
            if (autoDownloadIfKokoroSelected && preferences.selectedEngine == TtsEngineType.KOKORO) {
                if (isDownloading && downloadingEngineType == TtsEngineType.KOKORO) {
                    downloadJob?.cancel()
                }
                val activeVoice = getActiveVoice()
                scope.launch {
                    if (!isVoiceReadyAsync(activeVoice) && !isDownloading) {
                        downloadVoiceAsync(activeVoice)
                    }
                }
            }
        }
    }

    fun setCustomDownloadDir(path: String) {
        val trimmed = path.trim()
        val changed = preferences.customDownloadDir != trimmed
        updatePreferences(preferences.copy(customDownloadDir = trimmed))
        if (changed) {
            piperManager.invalidateCache()
            kokoroManager.invalidateCache()
            if (kokoroManager.isWorkerRunning) {
                scope.launch {
                    kokoroManager.shutdownWorker()
                }
            }
            audioLibrary.reloadFromStorage()
        }
    }

    fun setPiperBinaryDownloadUrl(url: String) {
        updatePreferences(preferences.copy(piperBinaryDownloadUrl = url.trim()))
    }

    fun setPiperVoicesBaseUrl(url: String) {
        updatePreferences(preferences.copy(piperVoicesBaseUrl = url.trim()))
    }

    fun setKokoroModelUrl(url: String) {
        updatePreferences(preferences.copy(kokoroModelUrl = url.trim()))
    }

    fun setKokoroVoicesUrl(url: String) {
        updatePreferences(preferences.copy(kokoroVoicesUrl = url.trim()))
    }

    fun setKokoroCpuRuntimeUrl(url: String) {
        updatePreferences(preferences.copy(kokoroCpuRuntimeUrl = url.trim()))
    }

    fun setKokoroCudaRuntimeUrl(url: String) {
        updatePreferences(preferences.copy(kokoroCudaRuntimeUrl = url.trim()))
    }

    fun resetAdvancedDownloadSettings() {
        updatePreferences(
            preferences.copy(
                customDownloadDir = "",
                piperBinaryDownloadUrl = "",
                piperVoicesBaseUrl = "",
                kokoroModelUrl = "",
                kokoroVoicesUrl = "",
                kokoroCpuRuntimeUrl = "",
                kokoroCudaRuntimeUrl = "",
                kokoroBinaryPath = "",
                kokoroVoicesPath = ""
            )
        )
        piperManager.invalidateCache()
        kokoroManager.invalidateCache()
        if (kokoroManager.isWorkerRunning) {
            scope.launch {
                kokoroManager.shutdownWorker()
            }
        }
        audioLibrary.reloadFromStorage()
    }

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    fun getActiveVoice(): TtsVoice {
        TtsVoiceCatalog.findVoiceOrNull(preferences.selectedVoiceId)?.let { return it }
        if (preferences.selectedEngine == TtsEngineType.KOKORO && preferences.selectedVoiceId.isNotBlank()) {
            return TtsVoiceCatalog.buildKokoroVoice(preferences.selectedVoiceId)
        }
        return TtsVoiceCatalog.findVoice(preferences.selectedVoiceId)
    }

    fun isVoiceReady(voice: TtsVoice): Boolean {
        return when (voice.engineType) {
            TtsEngineType.PIPER -> piperManager.isBinaryInstalled() && piperManager.isVoiceDownloaded(voice)
            TtsEngineType.KOKORO -> kokoroManager.isAvailable(
                configuredModel = preferences.kokoroBinaryPath,
                configuredVoices = preferences.kokoroVoicesPath,
                useCuda = preferences.kokoroUseCuda
            )
            TtsEngineType.SYSTEM -> true
        }
    }

    suspend fun isVoiceReadyAsync(voice: TtsVoice): Boolean = withContext(Dispatchers.IO) {
        isVoiceReady(voice)
    }

    /**
     * Downloads Piper engine (if needed) and voice model in background.
     */
    fun downloadVoiceAsync(voice: TtsVoice, onComplete: ((Boolean) -> Unit)? = null): Job {
        downloadJob?.cancel()
        val job = scope.launch {
            isDownloading = true
            downloadingVoiceId = voice.id
            downloadingEngineType = voice.engineType
            downloadProgress = 0f
            statusMessage = "Preparing ${voice.name}..."

            try {
                if (voice.engineType == TtsEngineType.KOKORO) {
                    val useCuda = preferences.kokoroUseCuda
                    val runtimeLabel = if (useCuda) "CUDA GPU runtime" else "CPU runtime"
                    statusMessage = "Downloading Kokoro model, phonemizer & $runtimeLabel..."
                    val modelRes = kokoroManager.downloadModelAndVoices(
                        piperManager = piperManager,
                        useCuda = useCuda,
                        customModelUrl = preferences.kokoroModelUrl,
                        customVoicesUrl = preferences.kokoroVoicesUrl,
                        customCpuRuntimeUrl = preferences.kokoroCpuRuntimeUrl,
                        customCudaRuntimeUrl = preferences.kokoroCudaRuntimeUrl,
                        customPiperBinaryUrl = preferences.piperBinaryDownloadUrl
                    ) { frac ->
                        downloadProgress = frac
                    }
                    if (modelRes.isFailure) {
                        statusMessage = "Failed to download Kokoro: ${modelRes.exceptionOrNull()?.message}"
                        isDownloading = false
                        onComplete?.invoke(false)
                        return@launch
                    }
                } else if (voice.engineType == TtsEngineType.PIPER) {
                    if (!piperManager.isBinaryInstalled()) {
                        statusMessage = "Downloading Piper engine binary..."
                        val binRes = piperManager.downloadBinary(
                            customUrl = preferences.piperBinaryDownloadUrl
                        ) { frac ->
                            downloadProgress = frac * 0.35f
                        }
                        if (binRes.isFailure) {
                            statusMessage = "Failed to download Piper: ${binRes.exceptionOrNull()?.message}"
                            isDownloading = false
                            onComplete?.invoke(false)
                            return@launch
                        }
                    }

                    statusMessage = "Downloading neural voice ${voice.name}..."
                    val voiceRes = piperManager.downloadVoice(
                        voice = voice,
                        customVoicesBaseUrl = preferences.piperVoicesBaseUrl
                    ) { frac ->
                        downloadProgress = 0.35f + (frac * 0.65f)
                    }

                    if (voiceRes.isFailure) {
                        statusMessage = "Failed to download voice: ${voiceRes.exceptionOrNull()?.message}"
                        isDownloading = false
                        onComplete?.invoke(false)
                        return@launch
                    }
                }

                statusMessage = "Voice ${voice.name} is ready!"
                downloadProgress = 1f
                onComplete?.invoke(true)
            } catch (ce: CancellationException) {
                statusMessage = "Download cancelled."
                onComplete?.invoke(false)
                throw ce
            } catch (e: Exception) {
                statusMessage = "Error: ${e.message}"
                onComplete?.invoke(false)
            } finally {
                isDownloading = false
                downloadingVoiceId = null
                downloadingEngineType = null
            }
        }
        downloadJob = job
        return job
    }

    /**
     * Core synthesis logic with disk-based 128kbps MP3 audio caching.
     */
    fun computeAudioCacheKey(textToSpeak: String, voice: TtsVoice = getActiveVoice()): String {
        val speed = preferences.speechRate
        val silence = preferences.sentenceSilence
        return hashText(
            "mp3_${TtsMp3Encoder.DEFAULT_BITRATE_KBPS}:${preferences.selectedEngine.id}:${voice.id}:$speed:$silence:" +
                "${preferences.kokoroUseCuda}:${preferences.kokoroBinaryPath}:$textToSpeak"
        )
    }

    suspend fun synthesizeAudio(
        textToSpeak: String,
        trackTitle: String,
        voiceOverride: TtsVoice? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        val voice = voiceOverride ?: getActiveVoice()
        // Calculate cache key incorporating output format (mp3_128), engine, speed, silence, and kokoro options
        val cacheKey = computeAudioCacheKey(textToSpeak, voice)
        val cachedFile = File(cacheDir, "$cacheKey.mp3")

        synchronized(cacheLock) {
            if (cachedFile.exists() && cachedFile.length() > 256) {
                cachedFile.setLastModified(System.currentTimeMillis())
                return@withContext Result.success(cachedFile)
            }
        }

        val res = synthesizeRawToMp3(
            textToSpeak = textToSpeak,
            targetMp3File = cachedFile,
            voice = voice,
            moveIntoTargetWithCacheLock = true
        )
        res
    }

    /**
     * If [passage] already has a cached MP3 in [cacheDir] (e.g. generated previously in Further Study),
     * registers it in [audioLibrary] if not already present so it appears in TTS Management.
     */
    suspend fun syncCachedPassageIfPresent(book: Book, passage: ChapterPassage) = withContext(Dispatchers.IO) {
        if (passage.fullText.isBlank() || passage.chapterNumber <= 0) return@withContext
        val speechText = TtsTextCleaner.formatPassageForSpeech(passage.bookName, passage.chapterNumber, passage.fullText)
        if (speechText.isBlank()) return@withContext
        val voice = getActiveVoice()
        val cacheKey = computeAudioCacheKey(speechText, voice)
        val cachedFile = File(cacheDir, "$cacheKey.mp3")
        val existsInCache = synchronized(cacheLock) { cachedFile.isFile && cachedFile.length() > 256L }
        if (existsInCache) {
            audioLibrary.recordPassageAudio(book, passage, cachedFile, voice, onlyIfMissing = true)
        }
    }

    /**
     * If a section from [book] already has a cached MP3 in [cacheDir], registers it in [audioLibrary].
     */
    suspend fun syncCachedSectionIfPresent(
        book: Book,
        sectionTitle: String,
        subtitle: String,
        content: String,
        sectionIndex: Int = -1
    ) = withContext(Dispatchers.IO) {
        if (content.isBlank() && sectionTitle.isBlank()) return@withContext
        val speechText = TtsTextCleaner.formatSectionForSpeech(sectionTitle, subtitle, content)
        if (speechText.isBlank()) return@withContext
        val voice = getActiveVoice()
        val cacheKey = computeAudioCacheKey(speechText, voice)
        val cachedFile = File(cacheDir, "$cacheKey.mp3")
        val existsInCache = synchronized(cacheLock) { cachedFile.isFile && cachedFile.length() > 256L }
        if (existsInCache) {
            audioLibrary.recordSectionAudio(book, sectionTitle, sectionIndex, cachedFile, voice, onlyIfMissing = true)
        }
    }

    /**
     * Synthesizes speech directly to [targetMp3File] (128kbps MP3) without storing in or evicting [cacheDir].
     */
    suspend fun synthesizeToDirectMp3File(
        textToSpeak: String,
        targetMp3File: File,
        voiceOverride: TtsVoice? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        val voice = voiceOverride ?: getActiveVoice()
        synthesizeRawToMp3(
            textToSpeak = textToSpeak,
            targetMp3File = targetMp3File,
            voice = voice,
            moveIntoTargetWithCacheLock = false
        )
    }

    private suspend fun synthesizeRawToMp3(
        textToSpeak: String,
        targetMp3File: File,
        voice: TtsVoice,
        moveIntoTargetWithCacheLock: Boolean
    ): Result<File> = withContext(Dispatchers.IO) {
        directSynthesizerOverride?.let { overrideFn ->
            return@withContext overrideFn(textToSpeak, targetMp3File, voice)
        }
        val speed = preferences.speechRate
        val silence = preferences.sentenceSilence
        val uniqueId = UUID.randomUUID().toString().take(8)
        val tempDir = if (moveIntoTargetWithCacheLock) cacheDir else (targetMp3File.parentFile ?: cacheDir).apply { mkdirs() }
        val baseName = targetMp3File.nameWithoutExtension.take(40).ifBlank { "tts" }
        val tempWavFile = File(tempDir, "$baseName.$uniqueId.tmp.wav")
        val tempMp3File = File(tempDir, "$baseName.$uniqueId.tmp.mp3")

        try {
            targetMp3File.parentFile?.mkdirs()
            val result = when (voice.engineType) {
                TtsEngineType.PIPER -> {
                    if (!piperManager.isBinaryInstalled()) {
                        val dlBin = piperManager.downloadBinary(customUrl = preferences.piperBinaryDownloadUrl)
                        if (dlBin.isFailure) {
                            return@withContext Result.failure(dlBin.exceptionOrNull() ?: Exception("Piper binary not ready"))
                        }
                    }
                    if (!piperManager.isVoiceDownloaded(voice)) {
                        val dlVoice = piperManager.downloadVoice(
                            voice = voice,
                            customVoicesBaseUrl = preferences.piperVoicesBaseUrl
                        )
                        if (dlVoice.isFailure) {
                            return@withContext Result.failure(dlVoice.exceptionOrNull() ?: Exception("Voice model not downloaded"))
                        }
                    }
                    piperManager.synthesize(textToSpeak, tempWavFile, voice, speed, silence)
                }
                TtsEngineType.KOKORO -> {
                    val isReady = kokoroManager.isAvailable(
                        configuredModel = preferences.kokoroBinaryPath,
                        configuredVoices = preferences.kokoroVoicesPath,
                        useCuda = preferences.kokoroUseCuda
                    )
                    if (!isReady && preferences.autoDownloadVoice && autoDownloadKokoroOnSelect) {
                        val dlKokoro = kokoroManager.downloadModelAndVoices(
                            piperManager = piperManager,
                            useCuda = preferences.kokoroUseCuda,
                            customModelUrl = preferences.kokoroModelUrl,
                            customVoicesUrl = preferences.kokoroVoicesUrl,
                            customCpuRuntimeUrl = preferences.kokoroCpuRuntimeUrl,
                            customCudaRuntimeUrl = preferences.kokoroCudaRuntimeUrl,
                            customPiperBinaryUrl = preferences.piperBinaryDownloadUrl
                        )
                        if (dlKokoro.isFailure) {
                            return@withContext Result.failure(dlKokoro.exceptionOrNull() ?: Exception("Kokoro assets not ready"))
                        }
                    }
                    kokoroManager.synthesize(
                        text = textToSpeak,
                        outputWav = tempWavFile,
                        voice = voice,
                        speechRate = speed,
                        sentenceSilence = silence,
                        configuredModel = preferences.kokoroBinaryPath,
                        configuredVoices = preferences.kokoroVoicesPath,
                        useCuda = preferences.kokoroUseCuda
                    )
                }
                TtsEngineType.SYSTEM -> {
                    systemTtsEngine.synthesize(textToSpeak, tempWavFile, speed)
                }
            }

            if (result.isSuccess && tempWavFile.exists()) {
                val encodeResult = withContext(Dispatchers.Default) {
                    runInterruptible {
                        TtsMp3Encoder.encodeWavToMp3(
                            sourceWav = tempWavFile,
                            targetMp3 = tempMp3File,
                            bitrateKbps = TtsMp3Encoder.DEFAULT_BITRATE_KBPS
                        )
                    }
                }
                if (encodeResult.isSuccess && tempMp3File.exists()) {
                    if (moveIntoTargetWithCacheLock) {
                        synchronized(cacheLock) {
                            try {
                                Files.move(
                                    tempMp3File.toPath(),
                                    targetMp3File.toPath(),
                                    StandardCopyOption.REPLACE_EXISTING
                                )
                            } catch (_: Exception) {
                                tempMp3File.renameTo(targetMp3File)
                            }
                            targetMp3File.setLastModified(System.currentTimeMillis())
                            enforceCacheLimitLocked(excludeFile = targetMp3File)
                        }
                    } else {
                        try {
                            Files.move(
                                tempMp3File.toPath(),
                                targetMp3File.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                        } catch (_: Exception) {
                            tempMp3File.renameTo(targetMp3File)
                        }
                        targetMp3File.setLastModified(System.currentTimeMillis())
                    }
                    Result.success(targetMp3File)
                } else {
                    tempMp3File.delete()
                    Result.failure(encodeResult.exceptionOrNull() ?: RuntimeException("MP3 encoding failed"))
                }
            } else {
                Result.failure(result.exceptionOrNull() ?: RuntimeException("Audio synthesis failed"))
            }
        } finally {
            tempWavFile.delete()
            if (tempMp3File.exists()) {
                tempMp3File.delete()
            }
        }
    }

    /**
     * Enforces bounded LRU eviction on [cacheDir] so total cached audio never grows
     * beyond [maxCacheBytes]. Protected by [cacheLock].
     */
    fun enforceCacheLimit(excludeFile: File? = null) {
        synchronized(cacheLock) {
            enforceCacheLimitLocked(excludeFile)
        }
    }

    private fun enforceCacheLimitLocked(excludeFile: File? = null) {
        val now = System.currentTimeMillis()
        val files = cacheDir.listFiles() ?: return

        val audioFiles = mutableListOf<File>()
        var totalBytes = 0L

        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (name.contains(".tmp.")) {
                if (now - file.lastModified() > STALE_TEMP_AGE_MS) {
                    file.delete()
                }
                continue
            }
            if (file.extension.lowercase() in CACHED_AUDIO_EXTENSIONS) {
                audioFiles.add(file)
                totalBytes += file.length()
            }
        }

        if (totalBytes <= maxCacheBytes) return

        val excludePath = excludeFile?.absolutePath
        // Evict oldest-accessed entries first (LRU via lastModified timestamp), skipping the newly written file
        val candidates = audioFiles
            .filter { it.absolutePath != excludePath }
            .sortedBy { it.lastModified() }

        for (candidate in candidates) {
            if (totalBytes <= maxCacheBytes) break
            val size = candidate.length()
            if (candidate.delete()) {
                totalBytes -= size
            }
        }
    }

    /**
     * Saves a synthesized audio file to a user-specified destination file.
     */
    fun saveAudioToFile(sourceFile: File, destinationFile: File): Result<File> {
        return try {
            destinationFile.parentFile?.mkdirs()
            sourceFile.copyTo(destinationFile, overwrite = true)
            statusMessage = "Audio saved to ${destinationFile.name}"
            Result.success(destinationFile)
        } catch (e: Exception) {
            val err = "Failed to save audio: ${e.message}"
            statusMessage = err
            Result.failure(e)
        }
    }

    /**
     * Saves an AudioTrack's file to a user-specified destination.
     */
    fun saveTrackToFile(track: AudioTrack, destinationFile: File): Result<File> {
        return saveAudioToFile(track.file, destinationFile)
    }

    /**
     * Synthesizes text directly to a user-specified destination 128kbps MP3 file without playing.
     */
    suspend fun synthesizeToFile(
        textToSpeak: String,
        trackTitle: String,
        destinationFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        statusMessage = "Synthesizing 128kbps MP3 for export..."
        val synthRes = synthesizeAudio(textToSpeak, trackTitle)
        if (synthRes.isFailure) {
            val err = synthRes.exceptionOrNull()?.message ?: "Synthesis failed"
            statusMessage = "Export failed: $err"
            return@withContext synthRes
        }
        val mp3File = synthRes.getOrThrow()
        saveAudioToFile(mp3File, destinationFile)
    }

    /**
     * Reads a full chapter passage from Further Study immediately.
     */
    fun readPassage(
        passage: ChapterPassage,
        book: Book,
        player: AudioBiblePlayer
    ) {
        val trackTitle = "${passage.bookName} ${passage.chapterNumber} (${book.initials})"

        if (player.isTrackActive(trackTitle)) {
            player.togglePlayPause()
            return
        }

        if (passage.fullText.isBlank()) {
            statusMessage = "No text content available to read for this chapter."
            return
        }

        startReadingTrack(
            title = trackTitle,
            subtitle = book.name,
            textProvider = { TtsTextCleaner.formatPassageForSpeech(passage.bookName, passage.chapterNumber, passage.fullText) },
            emptyMessage = "No text content available to read for this chapter.",
            player = player,
            onSynthesizedFile = { synthesizedFile, voice ->
                audioLibrary.recordPassageAudio(book, passage, synthesizedFile, voice)?.file
            }
        )
    }

    /**
     * Queues a scripture chapter passage for TTS playback.
     */
    fun queuePassage(
        passage: ChapterPassage,
        book: Book,
        player: AudioBiblePlayer
    ) {
        val trackTitle = "${passage.bookName} ${passage.chapterNumber} (${book.initials})"

        if (player.isTrackQueued(trackTitle)) {
            statusMessage = "\"$trackTitle\" is already in the playlist queue."
            return
        }

        if (passage.fullText.isBlank()) {
            statusMessage = "No text content available to read."
            return
        }

        if (!player.isPlaying && !player.isPaused && player.currentTrack == null) {
            startReadingTrack(
                title = trackTitle,
                subtitle = book.name,
                textProvider = { TtsTextCleaner.formatPassageForSpeech(passage.bookName, passage.chapterNumber, passage.fullText) },
                emptyMessage = "No text content available to read.",
                player = player,
                onSynthesizedFile = { synthesizedFile, voice ->
                    audioLibrary.recordPassageAudio(book, passage, synthesizedFile, voice)?.file
                }
            )
            return
        }

        launchQueuedTrack(
            trackTitle = trackTitle,
            subtitle = book.name,
            queuingLabel = "\"$trackTitle\"",
            queuedMessage = { count -> "Queued \"$trackTitle\" ($count in queue)" },
            emptyMessage = "No text content available to read.",
            textProvider = { TtsTextCleaner.formatPassageForSpeech(passage.bookName, passage.chapterNumber, passage.fullText) },
            player = player,
            onSynthesizedFile = { synthesizedFile, voice ->
                audioLibrary.recordPassageAudio(book, passage, synthesizedFile, voice)?.file
            }
        )
    }

    /**
     * Reads an individual verse.
     */
    fun readVerse(
        reference: String,
        verseText: String,
        bookInitials: String,
        player: AudioBiblePlayer
    ) {
        val trackTitle = "$reference ($bookInitials)"

        if (player.isTrackActive(trackTitle)) {
            player.togglePlayPause()
            return
        }

        if (verseText.isBlank() && reference.isBlank()) return

        startReadingTrack(
            title = trackTitle,
            subtitle = "Verse $reference",
            textProvider = { TtsTextCleaner.formatVerseForSpeech(reference, verseText) },
            emptyMessage = null,
            player = player
        )
    }

    /**
     * Queues an individual verse for TTS playback.
     */
    fun queueVerse(
        reference: String,
        verseText: String,
        bookInitials: String,
        player: AudioBiblePlayer
    ) {
        val trackTitle = "$reference ($bookInitials)"
        if (player.isTrackQueued(trackTitle)) {
            statusMessage = "\"$trackTitle\" is already in queue."
            return
        }

        if (verseText.isBlank() && reference.isBlank()) return

        if (!player.isPlaying && !player.isPaused && player.currentTrack == null) {
            startReadingTrack(
                title = trackTitle,
                subtitle = "Verse $reference",
                textProvider = { TtsTextCleaner.formatVerseForSpeech(reference, verseText) },
                emptyMessage = null,
                player = player
            )
            return
        }

        launchQueuedTrack(
            trackTitle = trackTitle,
            subtitle = "Verse $reference",
            queuingLabel = "\"$trackTitle\"",
            queuedMessage = { count -> "Queued \"$trackTitle\" ($count in queue)" },
            textProvider = { TtsTextCleaner.formatVerseForSpeech(reference, verseText) },
            player = player
        )
    }

    /**
     * Reads a general book section or dictionary entry immediately.
     */
    fun readSection(
        title: String,
        subtitle: String,
        content: String,
        player: AudioBiblePlayer,
        book: Book? = null,
        sectionIndex: Int = -1
    ) {
        val trackTitle = if (subtitle.isNotBlank()) "$title • $subtitle" else title

        if (player.isTrackActive(trackTitle)) {
            player.togglePlayPause()
            return
        }

        if (content.isBlank() && title.isBlank()) {
            statusMessage = "No content available to read."
            return
        }

        val onRecord: (suspend (File, TtsVoice) -> File?)? = book?.let { mod ->
            { synthesizedFile, voice ->
                audioLibrary.recordSectionAudio(mod, title, sectionIndex, synthesizedFile, voice)?.file
            }
        }

        startReadingTrack(
            title = trackTitle,
            subtitle = subtitle,
            textProvider = { TtsTextCleaner.formatSectionForSpeech(title, subtitle, content) },
            emptyMessage = "No content available to read.",
            player = player,
            onSynthesizedFile = onRecord
        )
    }

    /**
     * Queues a general book section or dictionary entry for TTS playback.
     * If playback is idle, starts playing immediately; otherwise enqueues to playlist.
     */
    fun queueSection(
        title: String,
        subtitle: String,
        content: String,
        player: AudioBiblePlayer,
        book: Book? = null,
        sectionIndex: Int = -1
    ) {
        val trackTitle = if (subtitle.isNotBlank()) "$title • $subtitle" else title

        if (player.isTrackQueued(trackTitle)) {
            statusMessage = "\"$title\" is already in the queue."
            return
        }

        if (content.isBlank() && title.isBlank()) {
            statusMessage = "No content available to read for \"$title\"."
            return
        }

        val onRecord: (suspend (File, TtsVoice) -> File?)? = book?.let { mod ->
            { synthesizedFile, voice ->
                audioLibrary.recordSectionAudio(mod, title, sectionIndex, synthesizedFile, voice)?.file
            }
        }

        if (!player.isPlaying && !player.isPaused && player.currentTrack == null) {
            startReadingTrack(
                title = trackTitle,
                subtitle = subtitle,
                textProvider = { TtsTextCleaner.formatSectionForSpeech(title, subtitle, content) },
                emptyMessage = "No content available to read for \"$title\".",
                player = player,
                onSynthesizedFile = onRecord
            )
            return
        }

        launchQueuedTrack(
            trackTitle = trackTitle,
            subtitle = subtitle,
            queuingLabel = "\"$title\"",
            queuedMessage = { count -> "Added \"$title\" to queue ($count total)" },
            emptyMessage = "No content available to read for \"$title\".",
            textProvider = { TtsTextCleaner.formatSectionForSpeech(title, subtitle, content) },
            player = player,
            onSynthesizedFile = onRecord
        )
    }

    /**
     * Builds the unique, human-readable track title for an individual paragraph in a non-Bible book.
     */
    fun buildParagraphTrackTitle(
        sectionTitle: String,
        subtitle: String,
        paragraphIndex: Int
    ): String {
        val base = sectionTitle.ifBlank { "Section" }
        val paraLabel = "¶${paragraphIndex + 1}"
        return if (subtitle.isNotBlank()) "$base • $paraLabel • $subtitle" else "$base • $paraLabel"
    }

    /**
     * Reads an individual paragraph from a non-Bible book immediately,
     * or toggles play/pause if that paragraph is already active.
     */
    fun readParagraph(
        sectionTitle: String,
        subtitle: String,
        paragraphIndex: Int,
        paragraphText: String,
        player: AudioBiblePlayer
    ) {
        val trackTitle = buildParagraphTrackTitle(sectionTitle, subtitle, paragraphIndex)

        if (player.isTrackActive(trackTitle)) {
            player.togglePlayPause()
            return
        }

        if (!TtsTextCleaner.hasSpeakableText(paragraphText)) {
            statusMessage = "No speakable text available in paragraph ${paragraphIndex + 1}."
            return
        }

        startReadingTrack(
            title = trackTitle,
            subtitle = subtitle,
            textProvider = { TtsTextCleaner.formatParagraphForSpeech(paragraphText) },
            emptyMessage = "No speakable text available in paragraph ${paragraphIndex + 1}.",
            player = player
        )
    }

    /**
     * Queues an individual paragraph from a non-Bible book for TTS playback.
     * If playback is idle, starts playing immediately; otherwise enqueues to playlist.
     */
    fun queueParagraph(
        sectionTitle: String,
        subtitle: String,
        paragraphIndex: Int,
        paragraphText: String,
        player: AudioBiblePlayer
    ) {
        val trackTitle = buildParagraphTrackTitle(sectionTitle, subtitle, paragraphIndex)

        if (player.isTrackQueued(trackTitle)) {
            statusMessage = "\"$trackTitle\" is already in the queue."
            return
        }

        if (!TtsTextCleaner.hasSpeakableText(paragraphText)) {
            statusMessage = "No speakable text available in paragraph ${paragraphIndex + 1}."
            return
        }

        if (!player.isPlaying && !player.isPaused && player.currentTrack == null) {
            startReadingTrack(
                title = trackTitle,
                subtitle = subtitle,
                textProvider = { TtsTextCleaner.formatParagraphForSpeech(paragraphText) },
                emptyMessage = "No speakable text available in paragraph ${paragraphIndex + 1}.",
                player = player
            )
            return
        }

        launchQueuedTrack(
            trackTitle = trackTitle,
            subtitle = subtitle,
            queuingLabel = "paragraph ${paragraphIndex + 1}",
            queuedMessage = { count -> "Added paragraph ${paragraphIndex + 1} to queue ($count total)" },
            emptyMessage = "No speakable text available in paragraph ${paragraphIndex + 1}.",
            textProvider = { TtsTextCleaner.formatParagraphForSpeech(paragraphText) },
            player = player
        )
    }

    /**
     * Tests the currently selected or specified voice with a classic scripture sample.
     */
    fun testVoice(
        voice: TtsVoice = getActiveVoice(),
        player: AudioBiblePlayer
    ) {
        val sampleText = "The Lord is my shepherd; I shall not want. He maketh me to lie down in green pastures: he leadeth me beside the still waters."
        val title = "Sample: ${voice.name}"

        if (player.isTrackActive(title)) {
            player.togglePlayPause()
            return
        }

        startReadingTrack(
            title = title,
            subtitle = "Voice Preview",
            textProvider = { sampleText },
            emptyMessage = null,
            player = player,
            voiceOverride = voice
        )
    }

    private fun launchQueuedTrack(
        trackTitle: String,
        subtitle: String,
        queuingLabel: String,
        queuedMessage: (Int) -> String,
        emptyMessage: String? = null,
        textProvider: () -> String,
        player: AudioBiblePlayer,
        onSynthesizedFile: (suspend (File, TtsVoice) -> File?)? = null
    ) {
        lateinit var job: Job
        job = scope.launch {
            statusMessage = "Queuing $queuingLabel..."
            try {
                val speechText = withContext(Dispatchers.Default) { textProvider() }
                if (speechText.isBlank()) {
                    emptyMessage?.let { statusMessage = it }
                    return@launch
                }
                val usedVoice = getActiveVoice()
                val res = synthesizeAudio(speechText, trackTitle, voiceOverride = usedVoice)
                if (res.isSuccess) {
                    val synthesizedFile = res.getOrThrow()
                    val file = if (onSynthesizedFile != null) {
                        withContext(Dispatchers.IO) { onSynthesizedFile(synthesizedFile, usedVoice) } ?: synthesizedFile
                    } else {
                        synthesizedFile
                    }
                    val durationMs = computeDurationMs(file)
                    val track = AudioTrack(
                        file = file,
                        title = trackTitle,
                        subtitle = subtitle,
                        durationMs = durationMs
                    )
                    queueMutex.withLock {
                        player.enqueueTrack(track)
                    }
                    statusMessage = queuedMessage(player.playlist.size)
                } else {
                    statusMessage = "Failed to queue $queuingLabel: ${res.exceptionOrNull()?.message}"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                statusMessage = "Error queuing $queuingLabel: ${e.message}"
            } finally {
                activeQueueJobs.remove(job)
            }
        }
        activeQueueJobs.add(job)
    }

    private fun startReadingTrack(
        title: String,
        subtitle: String,
        textProvider: () -> String,
        emptyMessage: String?,
        player: AudioBiblePlayer,
        voiceOverride: TtsVoice? = null,
        onSynthesizedFile: (suspend (File, TtsVoice) -> File?)? = null
    ) {
        UiDiagnostics.event("tts") {
            "startReadingTrack title=\"$title\" engine=${preferences.selectedEngine} " +
                "(player: playing=${player.isPlaying} paused=${player.isPaused} track=\"${player.currentTrack?.title}\")"
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            isSynthesizing = true
            currentReadingTitle = title
            statusMessage = "Generating speech for $title..."

            try {
                val text = withContext(Dispatchers.Default) { textProvider() }
                if (text.isBlank()) {
                    emptyMessage?.let { statusMessage = it }
                    return@launch
                }
                val usedVoice = voiceOverride ?: getActiveVoice()
                val res = synthesizeAudio(text, title, voiceOverride = usedVoice)
                if (res.isSuccess) {
                    val synthesizedFile = res.getOrThrow()
                    val file = if (onSynthesizedFile != null) {
                        withContext(Dispatchers.IO) { onSynthesizedFile(synthesizedFile, usedVoice) } ?: synthesizedFile
                    } else {
                        synthesizedFile
                    }
                    val durationMs = computeDurationMs(file)
                    val track = AudioTrack(
                        file = file,
                        title = title,
                        subtitle = subtitle,
                        durationMs = durationMs
                    )
                    UiDiagnostics.event("tts") {
                        "synthesized title=\"$title\" file=${file.name} durationMs=$durationMs -> playTrack"
                    }
                    player.playTrack(track)
                    statusMessage = null
                } else {
                    val err = res.exceptionOrNull()?.message ?: "Unknown error"
                    UiDiagnostics.event("tts") { "synthesis failed title=\"$title\": $err" }
                    statusMessage = "TTS error: $err"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                statusMessage = "TTS error: ${e.message}"
            } finally {
                isSynthesizing = false
                UiDiagnostics.event("tts") { "synthesis finished title=\"$title\"" }
            }
        }
    }

    fun stopReading(player: AudioBiblePlayer) {
        UiDiagnostics.event("tts") { "stopReading" }
        activeJob?.cancel()
        activeJob = null
        cancelAllQueueJobs()
        isSynthesizing = false
        currentReadingTitle = null
        player.stop()
    }

    private fun cancelAllQueueJobs() {
        val snapshot = synchronized(activeQueueJobs) { activeQueueJobs.toList().also { activeQueueJobs.clear() } }
        snapshot.forEach { it.cancel() }
    }

    fun release() {
        activeJob?.cancel()
        activeJob = null
        if (audioLibraryInitialized) {
            audioLibrary.release()
        }
        cancelAllQueueJobs()
        if (kokoroManagerInitialized) {
            kokoroManager.release()
        }
        if (ownsScope) {
            scope.cancel()
        }
    }

    fun computeDurationMs(file: File): Long {
        if (file.extension.equals("mp3", ignoreCase = true)) {
            return try {
                FileInputStream(file).use { fis ->
                    BufferedInputStream(fis).use { bis ->
                        val bitstream = Bitstream(bis)
                        try {
                            val header = bitstream.readFrame() ?: return -1L
                            val maxMs = header.total_ms(file.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                            if (maxMs > 0) {
                                maxMs.toLong()
                            } else {
                                val bitrate = header.bitrate()
                                if (bitrate > 0) {
                                    (file.length() * 8L * 1000L) / bitrate
                                } else {
                                    -1L
                                }
                            }
                        } finally {
                            try {
                                bitstream.close()
                            } catch (_: Exception) {}
                        }
                    }
                }
            } catch (_: Exception) {
                -1L
            }
        }

        return try {
            AudioSystem.getAudioInputStream(file).use { ais ->
                val format = ais.format
                val frames = ais.frameLength
                if (frames > 0 && format.frameRate > 0) {
                    (frames * 1000L / format.frameRate.toLong())
                } else -1L
            }
        } catch (_: Exception) {
            -1L
        }
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    suspend fun clearCacheAsync() = withContext(Dispatchers.IO) {
        clearCache()
    }

    fun getCacheSizeBytes(): Long {
        synchronized(cacheLock) {
            return cacheDir.listFiles()?.sumOf { it.length() } ?: 0L
        }
    }

    suspend fun getCacheSizeBytesAsync(): Long = withContext(Dispatchers.IO) {
        getCacheSizeBytes()
    }

    private fun hashText(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(24)
    }
}
