package org.bible.reading.audio.service

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bible.reading.audio.model.AudioTrack
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.audio.player.AudioCodecRegistry
import org.bible.reading.audio.preferences.AudioPreferences
import org.bible.reading.audio.preferences.AudioPreferencesManager
import org.bible.reading.audio.strategy.AudioFilenameStrategy
import org.bible.reading.audio.strategy.AudioFilenameStrategyRegistry
import org.bible.reading.audio.strategy.BibleBookMatcher
import org.bible.reading.audio.strategy.CustomRegexAudioStrategy
import org.bible.reading.dto.Bible
import org.bible.reading.dto.DailyReading
import org.bible.reading.dto.Reading
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Service coordinating audio Bible preferences, file scanning/indexing according to
 * the selected strategy, and audio playback.
 */
class AudioBibleService(
    val appDir: File,
    scope: CoroutineScope? = null,
    deferInitialScan: Boolean = false
) {
    private val ownsScope: Boolean = scope == null
    private val scope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val preferencesManager = AudioPreferencesManager(appDir)

    var preferences by mutableStateOf(preferencesManager.loadPreferences())
        private set

    val player = AudioBiblePlayer(
        initialVolume = preferences.volume,
        initialPlaybackSpeed = preferences.playbackSpeed
    )

    // Current active strategy
    var currentStrategy: AudioFilenameStrategy by mutableStateOf(
        AudioFilenameStrategyRegistry.getStrategy(preferences.selectedStrategyId)
    )
        private set

    // Audio file index: (Bible, chapter) -> File
    private val audioIndex = mutableMapOf<Pair<Bible, Int>, File>()

    // Observable status for UI
    var isScanning by mutableStateOf(false)
        private set

    var totalAudioFilesFound by mutableIntStateOf(0)
        private set

    var totalChaptersMatched by mutableIntStateOf(0)
        private set

    var totalBooksMatched by mutableIntStateOf(0)
        private set

    val isConfigured: Boolean
        get() = preferences.audioDirectory.isNotBlank() && totalChaptersMatched > 0

    private var rescanJob: Job? = null
    private val scanGeneration = AtomicLong(0L)

    init {
        player.onPlaybackSpeedChanged = { speed ->
            if (preferences.playbackSpeed != speed) {
                val updated = preferences.copy(playbackSpeed = speed)
                preferences = updated
                preferencesManager.savePreferences(updated)
            }
        }
        applyPreferences(preferences, persist = false, triggerScan = !deferInitialScan)
    }

    fun applyPreferences(newPrefs: AudioPreferences, persist: Boolean = true, triggerScan: Boolean = true) {
        preferences = newPrefs
        if (persist) {
            preferencesManager.savePreferences(newPrefs)
        }
        player.setVolumeLevel(newPrefs.volume)
        player.setPlaybackSpeed(newPrefs.playbackSpeed)
        player.autoPlayNext = newPrefs.autoPlayNext

        // If custom regex strategy, configure custom parameters
        val strategy = AudioFilenameStrategyRegistry.getStrategy(newPrefs.selectedStrategyId)
        if (strategy is CustomRegexAudioStrategy) {
            strategy.customPattern = newPrefs.customRegex
            strategy.bookGroupIndex = newPrefs.customBookGroup
            strategy.chapterGroupIndex = newPrefs.customChapterGroup
        }
        currentStrategy = strategy

        if (triggerScan) {
            rescanAsync()
        }
    }

    fun setAudioDirectory(path: String) {
        val updated = preferences.copy(audioDirectory = path.trim())
        applyPreferences(updated)
    }

    fun setStrategy(strategyId: String) {
        val updated = preferences.copy(selectedStrategyId = strategyId)
        applyPreferences(updated)
    }

    fun rescanAsync(): Job {
        rescanJob?.cancel()
        val job = scope.launch {
            rescan()
        }
        rescanJob = job
        return job
    }

    suspend fun rescan() = withContext(Dispatchers.IO) {
        val myGen = scanGeneration.incrementAndGet()
        isScanning = true
        try {
            val dirPath = preferences.audioDirectory
            if (dirPath.isBlank()) {
                synchronized(audioIndex) { audioIndex.clear() }
                totalAudioFilesFound = 0
                totalChaptersMatched = 0
                totalBooksMatched = 0
                return@withContext
            }

            val dir = File(dirPath)
            if (!dir.exists() || !dir.isDirectory) {
                synchronized(audioIndex) { audioIndex.clear() }
                totalAudioFilesFound = 0
                totalChaptersMatched = 0
                totalBooksMatched = 0
                return@withContext
            }

            val supportedExtensions = AudioCodecRegistry.getSupportedExtensions()
            val foundFiles = mutableListOf<File>()
            val visitedDirs = HashSet<String>()

            fun walkDir(current: File) {
                coroutineContext.ensureActive()
                val canonical = try { current.canonicalPath } catch (_: Exception) { current.absolutePath }
                if (!visitedDirs.add(canonical)) return
                val children = current.listFiles() ?: return
                for (child in children) {
                    coroutineContext.ensureActive()
                    if (child.isDirectory) {
                        walkDir(child)
                    } else if (child.isFile) {
                        val ext = child.extension.lowercase()
                        if (supportedExtensions.contains(ext)) {
                            foundFiles.add(child)
                        }
                    }
                }
            }

            walkDir(dir)
            coroutineContext.ensureActive()
            totalAudioFilesFound = foundFiles.size

            val strategy = currentStrategy
            val matchedBooks = mutableSetOf<Bible>()
            val newIndex = mutableMapOf<Pair<Bible, Int>, File>()

            for (file in foundFiles) {
                coroutineContext.ensureActive()
                val match = strategy.parse(file)
                if (match != null) {
                    newIndex[match.book to match.chapter] = match.file
                    matchedBooks.add(match.book)
                }
            }

            synchronized(audioIndex) {
                audioIndex.clear()
                audioIndex.putAll(newIndex)
                totalChaptersMatched = audioIndex.size
                totalBooksMatched = matchedBooks.size
            }
        } finally {
            if (scanGeneration.get() == myGen) {
                isScanning = false
            }
        }
    }

    fun findTrack(book: Bible, chapter: Int): AudioTrack? {
        val file = synchronized(audioIndex) { audioIndex[book to chapter] } ?: return null
        return AudioTrack(
            book = book,
            chapter = chapter,
            file = file,
            title = "${book.bookName} $chapter"
        )
    }

    fun findTrackForReading(reading: Reading): AudioTrack? {
        val book = BibleBookMatcher.matchBook(reading.book) ?: return null
        return findTrack(book, reading.chapterNumber)
    }

    fun findTracksForDailyReading(dailyReading: DailyReading): List<AudioTrack> {
        val tracks = mutableListOf<AudioTrack>()
        for (reading in dailyReading.reading) {
            val track = findTrackForReading(reading)
            if (track != null) {
                tracks.add(track)
            }
        }
        return tracks
    }

    fun hasAudioForReading(reading: Reading): Boolean {
        val book = BibleBookMatcher.matchBook(reading.book) ?: return false
        return synchronized(audioIndex) { audioIndex.containsKey(book to reading.chapterNumber) }
    }

    fun hasAudioForDailyReading(dailyReading: DailyReading): Boolean {
        return dailyReading.reading.any { hasAudioForReading(it) }
    }

    fun playDailyReading(dailyReading: DailyReading, startIndex: Int = 0) {
        val tracks = findTracksForDailyReading(dailyReading)
        if (tracks.isNotEmpty()) {
            player.playTracks(tracks, startIndex)
        }
    }

    fun playReading(reading: Reading) {
        val track = findTrackForReading(reading)
        if (track != null) {
            player.playTrack(track)
        }
    }

    fun release() {
        rescanJob?.cancel()
        rescanJob = null
        player.release()
        if (ownsScope) {
            scope.cancel()
        }
    }
}
