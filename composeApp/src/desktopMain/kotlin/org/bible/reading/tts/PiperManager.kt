package org.bible.reading.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

class PiperManager(
    private val appDir: File,
    private val ttsDirProvider: () -> File = { File(appDir, "tts") }
) {

    val ttsDir: File
        get() = ttsDirProvider().apply { mkdirs() }
    val piperDir: File
        get() = File(ttsDir, "piper").apply { mkdirs() }
    val voicesDir: File
        get() = File(ttsDir, "voices").apply { mkdirs() }
    val cacheDir: File = File(File(appDir, "tts"), "cache").apply { mkdirs() }

    private val osName = System.getProperty("os.name").lowercase()
    private val osArch = System.getProperty("os.arch").lowercase()

    val isWindows = osName.contains("win")
    val isMac = osName.contains("mac") || osName.contains("darwin")
    val isLinux = osName.contains("linux") || osName.contains("nix")

    val isArm64 = osArch.contains("aarch64") || osArch.contains("arm64")

    @Volatile
    private var cachedPathResult: File? = null
    @Volatile
    private var cachedPathCheckedAtMs: Long = 0L

    private val binaryDownloadMutex = Mutex()
    private val voiceDownloadMutexes = ConcurrentHashMap<String, Mutex>()

    fun invalidateCache() {
        cachedPathResult = null
        cachedPathCheckedAtMs = 0L
    }

    /**
     * Resolves the executable binary for Piper:
     * 1. Check configured tts download dir (e.g. ~/.bibleReadingPlan/tts/piper/piper)
     * 2. Check system PATH ('piper') with a short-lived cache to avoid repeated PATH scans.
     */
    fun findExecutable(): File? {
        val binaryName = if (isWindows) "piper.exe" else "piper"

        // 1. Configured TTS directory (plus default appDir/tts/piper fallback)
        val candidateDirs = listOf(piperDir, File(File(appDir, "tts"), "piper")).distinctBy { it.absolutePath }
        for (dir in candidateDirs) {
            val localBinary = File(dir, binaryName)
            if (localBinary.exists() && localBinary.canExecute()) {
                return localBinary
            }
            val nestedBinary = File(File(dir, "piper"), binaryName)
            if (nestedBinary.exists() && nestedBinary.canExecute()) {
                return nestedBinary
            }
        }

        // 2. Check PATH (cached for 15s to keep repeated UI readiness checks cheap)
        val now = System.currentTimeMillis()
        if (now - cachedPathCheckedAtMs < 15_000L) {
            val cached = cachedPathResult
            if (cached == null || (cached.exists() && cached.canExecute())) {
                return cached
            }
        }

        var foundOnPath: File? = null
        val pathDirs = System.getenv("PATH")?.split(File.pathSeparator) ?: emptyList()
        for (dir in pathDirs) {
            val f = File(dir, binaryName)
            if (f.exists() && f.canExecute()) {
                foundOnPath = f
                break
            }
        }
        cachedPathResult = foundOnPath
        cachedPathCheckedAtMs = now
        return foundOnPath
    }

    fun isBinaryInstalled(): Boolean = findExecutable() != null

    /**
     * Returns the release download URL for Piper standalone binary on this platform.
     */
    fun getBinaryDownloadUrl(): String? {
        return when {
            isLinux && !isArm64 -> "https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_linux_x86_64.tar.gz"
            isLinux && isArm64 -> "https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_linux_aarch64.tar.gz"
            isMac && isArm64 -> "https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_macos_aarch64.tar.gz"
            isMac && !isArm64 -> "https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_macos_x64.tar.gz"
            isWindows -> "https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_windows_amd64.zip"
            else -> null
        }
    }

    /**
     * Downloads and extracts Piper standalone binary into the configured TTS piper directory.
     */
    suspend fun downloadBinary(
        customUrl: String? = null,
        onProgress: (Float) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        binaryDownloadMutex.withLock {
            findExecutable()?.let { return@withLock Result.success(it) }
            val downloadUrl = customUrl?.trim()?.takeIf { it.isNotBlank() }
                ?: getBinaryDownloadUrl()
                ?: return@withLock Result.failure(IllegalStateException("Unsupported OS/architecture: $osName $osArch"))

            val isZip = downloadUrl.lowercase().substringBefore('?').endsWith(".zip")
            val tempArchive = File(ttsDir, "piper_download_temp" + (if (isZip) ".zip" else ".tar.gz"))

            try {
                downloadWithProgress(downloadUrl, tempArchive, onProgress)

                if (isZip) {
                    extractZip(tempArchive, piperDir)
                } else {
                    extractTarGz(tempArchive, piperDir)
                }

                // Invalidate cached PATH lookup after installing local binary
                cachedPathCheckedAtMs = 0L

                // Set executable permission on binaries
                val binary = findExecutable()
                if (binary != null && !isWindows) {
                    binary.setExecutable(true, false)
                    val phonemize = File(binary.parentFile, "piper_phonemize")
                    if (phonemize.exists()) phonemize.setExecutable(true, false)
                }

                tempArchive.delete()

                val resolved = findExecutable()
                if (resolved != null) {
                    Result.success(resolved)
                } else {
                    Result.failure(IllegalStateException("Piper extracted successfully but executable not found."))
                }
            } catch (ce: CancellationException) {
                tempArchive.delete()
                throw ce
            } catch (e: Exception) {
                tempArchive.delete()
                Result.failure(e)
            }
        }
    }

    /**
     * Checks if a voice model and its configuration file are fully downloaded and compatible
     * with the standalone Piper binary.
     */
    fun isVoiceDownloaded(voice: TtsVoice): Boolean {
        if (voice.modelFileName.isBlank() || voice.configFileName.isBlank()) return false
        val model = File(voicesDir, voice.modelFileName)
        val config = File(voicesDir, voice.configFileName)
        if (!model.exists() || model.length() <= 1024 || !config.exists() || config.length() <= 10) {
            return false
        }
        return isVoiceConfigCompatible(config)
    }

    fun resolveVoiceDownloadUrls(voice: TtsVoice, customVoicesBaseUrl: String? = null): Pair<String, String> {
        val base = customVoicesBaseUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        val defaultBase = TtsVoiceCatalog.DEFAULT_PIPER_V1_BASE_URL
        val modelUrl = if (base != null && voice.downloadUrl.startsWith(defaultBase)) {
            base + voice.downloadUrl.removePrefix(defaultBase)
        } else {
            voice.downloadUrl
        }
        val configUrl = if (base != null && voice.configDownloadUrl.startsWith(defaultBase)) {
            base + voice.configDownloadUrl.removePrefix(defaultBase)
        } else {
            voice.configDownloadUrl
        }
        return modelUrl to configUrl
    }

    /**
     * Downloads voice model .onnx and .onnx.json into the configured TTS voices directory.
     */
    suspend fun downloadVoice(
        voice: TtsVoice,
        customVoicesBaseUrl: String? = null,
        onProgress: (Float) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val voiceMutex = voiceDownloadMutexes.computeIfAbsent(voice.id) { Mutex() }
        voiceMutex.withLock {
            if (isVoiceDownloaded(voice)) {
                onProgress(1.0f)
                return@withLock Result.success(Unit)
            }
            val (modelDownloadUrl, configDownloadUrl) = resolveVoiceDownloadUrls(voice, customVoicesBaseUrl)
            if (modelDownloadUrl.isBlank()) {
                return@withLock Result.failure(IllegalArgumentException("Voice has no download URL"))
            }

            val modelFile = File(voicesDir, voice.modelFileName)
            val configFile = File(voicesDir, voice.configFileName)
            val tempModel = File(voicesDir, "${voice.modelFileName}.tmp")
            val tempConfig = File(voicesDir, "${voice.configFileName}.tmp")

            try {
                // Download model (accounts for 95% of progress)
                downloadWithProgress(modelDownloadUrl, tempModel) { frac ->
                    onProgress(frac * 0.95f)
                }

                // Download config (remaining 5%)
                if (configDownloadUrl.isNotBlank()) {
                    downloadWithProgress(configDownloadUrl, tempConfig) { frac ->
                        onProgress(0.95f + (frac * 0.05f))
                    }
                }

                if (tempConfig.exists()) {
                    if (!isVoiceConfigCompatible(tempConfig)) {
                        tempModel.delete()
                        tempConfig.delete()
                        return@withLock Result.failure(
                            IllegalStateException("Downloaded config for ${voice.name} uses multi-codepoint phonemes incompatible with this Piper binary.")
                        )
                    }
                    if (!replaceFile(tempConfig, configFile)) {
                        throw IllegalStateException("Failed to install downloaded voice config ${configFile.name}")
                    }
                }
                if (!replaceFile(tempModel, modelFile)) {
                    throw IllegalStateException("Failed to install downloaded voice model ${modelFile.name}")
                }

                onProgress(1.0f)
                Result.success(Unit)
            } catch (ce: CancellationException) {
                tempModel.delete()
                tempConfig.delete()
                throw ce
            } catch (e: Exception) {
                tempModel.delete()
                tempConfig.delete()
                Result.failure(e)
            }
        }
    }

    /**
     * Deletes a downloaded voice model.
     */
    fun deleteVoice(voice: TtsVoice): Boolean {
        val model = File(voicesDir, voice.modelFileName)
        val config = File(voicesDir, voice.configFileName)
        val mDel = if (model.exists()) model.delete() else true
        val cDel = if (config.exists()) config.delete() else true
        return mDel && cDel
    }

    /**
     * Synthesizes text into a WAV file using Piper.
     */
    suspend fun synthesize(
        text: String,
        outputWav: File,
        voice: TtsVoice,
        speechRate: Float = 1.0f,
        sentenceSilence: Float = 0.2f
    ): Result<File> = withContext(Dispatchers.IO) {
        val executable = findExecutable()
            ?: return@withContext Result.failure(IllegalStateException("Piper binary not found. Please install or download Piper."))

        val modelFile = File(voicesDir, voice.modelFileName)
        val configFile = File(voicesDir, voice.configFileName)
        if (!modelFile.exists()) {
            return@withContext Result.failure(IllegalStateException("Voice model ${voice.name} is not downloaded."))
        }
        if (configFile.exists() && !isVoiceConfigCompatible(configFile)) {
            return@withContext Result.failure(
                IllegalStateException("Voice ${voice.name} has an incompatible Piper 1.5+ config. Please re-download the voice.")
            )
        }

        outputWav.parentFile?.mkdirs()
        if (outputWav.exists()) outputWav.delete()

        // In Piper, length_scale < 1.0 speeds up speech, > 1.0 slows it down
        val clampedRate = speechRate.coerceIn(0.6f, 2.0f)
        val lengthScale = 1.0f / clampedRate

        val binDir = executable.parentFile
        val espeakDataDir = File(binDir, "espeak-ng-data")

        val cmd = mutableListOf<String>().apply {
            add(executable.absolutePath)
            add("-m")
            add(modelFile.absolutePath)
            if (configFile.exists()) {
                add("-c")
                add(configFile.absolutePath)
            }
            add("-f")
            add(outputWav.absolutePath)
            add("--length_scale")
            add(String.format(java.util.Locale.US, "%.2f", lengthScale))
            add("--sentence_silence")
            add(String.format(java.util.Locale.US, "%.2f", sentenceSilence.coerceIn(0.0f, 1.0f)))
            if (espeakDataDir.exists() && espeakDataDir.isDirectory) {
                add("--espeak_data")
                add(espeakDataDir.absolutePath)
            }
        }

        try {
            val processBuilder = ProcessBuilder(cmd)
            processBuilder.directory(binDir)
            processBuilder.redirectOutput(ProcessBuilder.Redirect.DISCARD)

            // Setup shared library path for onnxruntime and piper_phonemize
            val env = processBuilder.environment()
            val existingLd = env["LD_LIBRARY_PATH"]
            val binDirPath = binDir.absolutePath
            env["LD_LIBRARY_PATH"] = if (existingLd.isNullOrBlank()) binDirPath else "$binDirPath:$existingLd"
            val existingDyld = env["DYLD_LIBRARY_PATH"]
            env["DYLD_LIBRARY_PATH"] = if (existingDyld.isNullOrBlank()) binDirPath else "$binDirPath:$existingDyld"

            val process = processBuilder.start()
            val stderrBuilder = StringBuilder()
            val stderrThread = Thread({
                try {
                    process.errorStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buf = CharArray(1024)
                        var n: Int
                        while (reader.read(buf).also { n = it } != -1) {
                            synchronized(stderrBuilder) {
                                if (stderrBuilder.length < 16_384) {
                                    val remaining = 16_384 - stderrBuilder.length
                                    stderrBuilder.append(buf, 0, minOf(n, remaining))
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }, "PiperStderrDrain").apply {
                isDaemon = true
                start()
            }

            val exitCode = try {
                runInterruptible {
                    // Feed text into stdin
                    process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(text)
                        writer.flush()
                    }
                    process.waitFor()
                }
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }
            try {
                stderrThread.join(1_000L)
            } catch (_: InterruptedException) {}

            if (exitCode != 0) {
                val errText = synchronized(stderrBuilder) { stderrBuilder.toString().trim() }
                return@withContext Result.failure(RuntimeException("Piper exited with code $exitCode: $errText"))
            }

            if (!outputWav.exists() || outputWav.length() == 0L) {
                return@withContext Result.failure(RuntimeException("Piper finished but output audio file is empty or missing."))
            }

            Result.success(outputWav)
        } catch (ce: CancellationException) {
            if (outputWav.exists()) outputWav.delete()
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun downloadWithProgress(
        urlStr: String,
        targetFile: File,
        onProgress: (Float) -> Unit
    ) {
        val url = URL(urlStr)
        var connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 15000
            connection.readTimeout = 30000

            var status = connection.responseCode
            if (status == HttpURLConnection.HTTP_MOVED_TEMP ||
                status == HttpURLConnection.HTTP_MOVED_PERM ||
                status == 307 || status == 308
            ) {
                val newUrl = connection.getHeaderField("Location")
                connection.disconnect()
                connection = URL(newUrl).openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = true
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                status = connection.responseCode
            }

            if (status !in 200..299) {
                throw IllegalStateException("Failed to download: HTTP $status from $urlStr")
            }

            val totalLength = connection.contentLengthLong
            targetFile.parentFile?.mkdirs()

            val ctx = currentCoroutineContext()
            connection.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var bytesRead: Int
                    var totalRead = 0L
                    var lastReportedProgress = -1f
                    var lastReportTimeMs = 0L

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        ctx.ensureActive()
                        output.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        if (totalLength > 0) {
                            val progress = (totalRead.toFloat() / totalLength).coerceIn(0f, 1f)
                            val now = System.currentTimeMillis()
                            if (progress >= 1.0f || progress - lastReportedProgress >= 0.01f || now - lastReportTimeMs >= 100L) {
                                lastReportedProgress = progress
                                lastReportTimeMs = now
                                onProgress(progress)
                            }
                        }
                    }
                    output.flush()
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun extractTarGz(tarGzFile: File, outputDir: File) {
        outputDir.mkdirs()
        GzipCompressorInputStream(BufferedInputStream(tarGzFile.inputStream())).use { gzIn ->
            TarArchiveInputStream(gzIn).use { tarIn ->
                var entry = tarIn.nextEntry
                while (entry != null) {
                    val outputFile = File(outputDir, entry.name)
                    if (entry.isDirectory) {
                        outputFile.mkdirs()
                    } else {
                        outputFile.parentFile?.mkdirs()
                        FileOutputStream(outputFile).use { out ->
                            tarIn.copyTo(out)
                        }
                        if (entry.mode and 0b001001001 != 0) {
                            outputFile.setExecutable(true, false)
                        }
                    }
                    entry = tarIn.nextEntry
                }
            }
        }
    }

    private fun extractZip(zipFile: File, outputDir: File) {
        outputDir.mkdirs()
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zipIn ->
            var entry = zipIn.nextEntry
            while (entry != null) {
                val outputFile = File(outputDir, entry.name)
                if (entry.isDirectory) {
                    outputFile.mkdirs()
                } else {
                    outputFile.parentFile?.mkdirs()
                    FileOutputStream(outputFile).use { out ->
                        zipIn.copyTo(out)
                    }
                }
                zipIn.closeEntry()
                entry = zipIn.nextEntry
            }
        }
    }

    private fun replaceFile(source: File, target: File): Boolean {
        return try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: Exception) {
            if (target.exists() && !target.delete()) return false
            source.renameTo(target)
        }
    }

    fun isVoiceConfigCompatible(configFile: File): Boolean {
        return try {
            isVoiceConfigCompatibleText(configFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            false
        }
    }

    internal companion object {
        /**
         * The standalone C++ Piper binary (2023.11.14-2) requires every key in `phoneme_id_map`
         * to be a single Unicode codepoint and does not support Piper 1.5+ `vowel_clusters`.
         */
        fun isVoiceConfigCompatibleText(configJson: String): Boolean {
            return try {
                PiperConfigCompatibilityParser(configJson).isCompatible()
            } catch (_: Exception) {
                false
            }
        }
    }
}

private class PiperConfigCompatibilityParser(private val s: String) {
    private var pos = 0

    fun isCompatible(): Boolean {
        skipWhitespace()
        expect('{')
        skipWhitespace()
        if (peek() == '}') {
            pos++
            return true
        }
        while (true) {
            skipWhitespace()
            val key = readString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            when (key) {
                "phoneme_id_map" -> if (!checkPhonemeIdMap()) return false
                "vowel_clusters" -> if (isNonEmptyArray()) return false
                else -> skipValue()
            }
            skipWhitespace()
            when (val ch = nextChar()) {
                ',' -> continue
                '}' -> break
                else -> error("Unexpected char '$ch' in root object")
            }
        }
        return true
    }

    private fun checkPhonemeIdMap(): Boolean {
        expect('{')
        skipWhitespace()
        if (peek() == '}') {
            pos++
            return true
        }
        while (true) {
            skipWhitespace()
            val phoneme = readString()
            if (phoneme.codePointCount(0, phoneme.length) != 1) {
                return false
            }
            skipWhitespace()
            expect(':')
            skipWhitespace()
            skipValue()
            skipWhitespace()
            when (val ch = nextChar()) {
                ',' -> continue
                '}' -> return true
                else -> error("Unexpected char '$ch' in phoneme_id_map")
            }
        }
    }

    private fun isNonEmptyArray(): Boolean {
        if (peek() != '[') {
            skipValue()
            return false
        }
        pos++
        skipWhitespace()
        if (peek() == ']') {
            pos++
            return false
        }
        return true
    }

    private fun skipValue() {
        skipWhitespace()
        when (val ch = peek()) {
            '{' -> {
                pos++
                skipWhitespace()
                if (peek() == '}') {
                    pos++
                    return
                }
                while (true) {
                    skipWhitespace()
                    readString()
                    skipWhitespace()
                    expect(':')
                    skipValue()
                    skipWhitespace()
                    when (val sep = nextChar()) {
                        ',' -> continue
                        '}' -> return
                        else -> error("Unexpected char '$sep' in object")
                    }
                }
            }
            '[' -> {
                pos++
                skipWhitespace()
                if (peek() == ']') {
                    pos++
                    return
                }
                while (true) {
                    skipValue()
                    skipWhitespace()
                    when (val sep = nextChar()) {
                        ',' -> continue
                        ']' -> return
                        else -> error("Unexpected char '$sep' in array")
                    }
                }
            }
            '"' -> {
                readString()
            }
            else -> {
                if (ch !in '0'..'9' && ch != '-' && ch != 't' && ch != 'f' && ch != 'n') {
                    error("Unexpected value char '$ch'")
                }
                while (pos < s.length && s[pos] !in charArrayOf(',', '}', ']', ' ', '\t', '\r', '\n')) {
                    pos++
                }
            }
        }
    }

    private fun readString(): String {
        expect('"')
        val sb = StringBuilder()
        while (true) {
            val ch = nextChar()
            if (ch == '"') return sb.toString()
            if (ch == '\\') {
                when (val esc = nextChar()) {
                    '"', '\\', '/' -> sb.append(esc)
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (pos + 4 > s.length) error("Truncated unicode escape")
                        val hex = s.substring(pos, pos + 4)
                        sb.append(hex.toInt(16).toChar())
                        pos += 4
                    }
                    else -> error("Invalid escape '\\$esc'")
                }
            } else {
                sb.append(ch)
            }
        }
    }

    private fun skipWhitespace() {
        while (pos < s.length && s[pos].isWhitespace()) {
            pos++
        }
    }

    private fun peek(): Char {
        if (pos >= s.length) error("Unexpected EOF")
        return s[pos]
    }

    private fun nextChar(): Char {
        if (pos >= s.length) error("Unexpected EOF")
        return s[pos++]
    }

    private fun expect(expected: Char) {
        val actual = nextChar()
        if (actual != expected) error("Expected '$expected' but got '$actual'")
    }
}
