package org.bible.reading.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.time.Duration.Companion.milliseconds

class KokoroManager(
    private val appDir: File,
    private val workerIdleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val phonemizerOverride: ((text: String, lang: String) -> String)? = null,
    private val engineFactory: ((EngineKey) -> KokoroOnnxEngine)? = null,
    private val ttsDirProvider: () -> File = { File(appDir, "tts") }
) {

    data class EngineKey(
        val modelPath: String,
        val useCuda: Boolean
    )

    interface KokoroOnnxEngine {
        fun infer(paddedTokens: LongArray, style: FloatArray, speed: Float): FloatArray
        fun close()
    }

    /**
     * Spawns an isolated child JVM running [KokoroOrtWorker] with the downloaded ONNX Runtime JAR
     * (`onnxruntime` for CPU or `onnxruntime_gpu` for CUDA). Using a child JVM keeps ORT natives
     * out of the main app distribution and allows live CPU <-> CUDA switching without restarting.
     */
    private class ChildProcessOrtEngine(
        key: EngineKey,
        runtimeJar: File,
        tmpDir: File
    ) : KokoroOnnxEngine {
        private val serverSocket: ServerSocket
        private val process: Process
        private val socket: Socket
        private val input: DataInputStream
        private val output: DataOutputStream
        private val recentLogs = Collections.synchronizedList(ArrayList<String>())
        private val logThread: Thread

        init {
            tmpDir.mkdirs()
            val javaBin = resolveJavaExecutable()
            val workerCp = buildWorkerClasspath(runtimeJar)
            val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                soTimeout = 30_000
            }
            serverSocket = ss

            val cmd = mutableListOf(
                javaBin.absolutePath,
                "-Djava.io.tmpdir=${tmpDir.absolutePath}",
                "-cp",
                workerCp,
                KokoroOrtWorker::class.java.name,
                "--model",
                key.modelPath,
                "--port",
                ss.localPort.toString()
            )
            if (key.useCuda) {
                cmd.add("--cuda")
            }

            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            findLinuxLibStdCpp()?.let { stdcpp ->
                val env = pb.environment()
                val existing = env["LD_PRELOAD"].orEmpty()
                env["LD_PRELOAD"] = if (existing.isBlank()) stdcpp else "$stdcpp:$existing"
            }

            var startedProcess: Process? = null
            var acceptedSocket: Socket? = null
            try {
                startedProcess = pb.start()
                process = startedProcess
                logThread = Thread({
                    runCatching {
                        startedProcess.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                synchronized(recentLogs) {
                                    if (recentLogs.size >= 40) recentLogs.removeAt(0)
                                    recentLogs.add(line)
                                }
                            }
                        }
                    }
                }, "KokoroOrtWorker-LogReader").apply {
                    isDaemon = true
                    start()
                }

                acceptedSocket = ss.accept().apply {
                    tcpNoDelay = true
                    soTimeout = 30_000
                }
                socket = acceptedSocket
                input = DataInputStream(BufferedInputStream(acceptedSocket.getInputStream()))
                output = DataOutputStream(BufferedOutputStream(acceptedSocket.getOutputStream()))

                val status = input.readByte()
                if (status != KokoroOrtWorker.STATUS_OK) {
                    val err = input.readUTF()
                    val logTail = synchronized(recentLogs) { recentLogs.joinToString("\n") }
                    val detail = if (logTail.isNotBlank()) "$err\nWorker output:\n$logTail" else err
                    throw IllegalStateException("Kokoro worker initialization failed: $detail")
                }
                socket.soTimeout = 180_000
            } catch (t: Throwable) {
                runCatching { acceptedSocket?.close() }
                runCatching { ss.close() }
                runCatching { startedProcess?.destroyForcibly() }
                throw t
            }
        }

        override fun infer(paddedTokens: LongArray, style: FloatArray, speed: Float): FloatArray {
            output.writeByte(KokoroOrtWorker.CMD_INFER.toInt())
            output.writeInt(paddedTokens.size)
            for (tok in paddedTokens) {
                output.writeLong(tok)
            }
            output.writeInt(style.size)
            for (v in style) {
                output.writeFloat(v)
            }
            output.writeFloat(speed)
            output.flush()

            val status = input.readByte()
            if (status != KokoroOrtWorker.STATUS_OK) {
                val err = input.readUTF()
                throw IllegalStateException("Kokoro inference failed: $err")
            }
            val sampleCount = input.readInt()
            val samples = FloatArray(sampleCount)
            for (i in 0 until sampleCount) {
                samples[i] = input.readFloat()
            }
            return samples
        }

        override fun close() {
            runCatching {
                output.writeByte(KokoroOrtWorker.CMD_SHUTDOWN.toInt())
                output.flush()
            }
            runCatching { socket.close() }
            runCatching { serverSocket.close() }
            runCatching {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                }
            }
            runCatching { logThread.interrupt() }
        }

        private fun resolveJavaExecutable(): File {
            val isWin = System.getProperty("os.name").lowercase().contains("win")
            val javaHome = System.getProperty("java.home")
            val candidate = File(javaHome, if (isWin) "bin/java.exe" else "bin/java")
            if (candidate.exists() && candidate.canExecute()) return candidate
            return File(if (isWin) "java.exe" else "java")
        }

        private fun buildWorkerClasspath(runtimeJar: File): String {
            val entries = linkedSetOf<String>()
            runCatching {
                KokoroOrtWorker::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { uri ->
                    entries.add(File(uri).absolutePath)
                }
            }
            runCatching {
                Unit::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { uri ->
                    entries.add(File(uri).absolutePath)
                }
            }
            if (entries.isEmpty()) {
                System.getProperty("java.class.path").orEmpty()
                    .split(File.pathSeparator)
                    .filter { it.isNotBlank() && !File(it).name.startsWith("onnxruntime") }
                    .forEach { entries.add(it) }
            }
            entries.add(runtimeJar.absolutePath)
            return entries.joinToString(File.pathSeparator)
        }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 120_000L
        private const val PROBE_CACHE_TTL_MS = 30_000L
        private const val MAX_PROBE_CACHE_ENTRIES = 64

        const val ORT_VERSION = "1.20.0"
        const val DEFAULT_CPU_RUNTIME_URL =
            "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime/$ORT_VERSION/onnxruntime-$ORT_VERSION.jar"
        const val DEFAULT_CUDA_RUNTIME_URL =
            "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime_gpu/$ORT_VERSION/onnxruntime_gpu-$ORT_VERSION.jar"

        const val DEFAULT_INT8_MODEL_URL =
            "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/kokoro-v1.0.int8.onnx"
        const val DEFAULT_VOICES_URL =
            "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/voices-v1.0.bin"

        private val LINUX_LIBSTDCPP_CANDIDATES = listOf(
            "/lib/x86_64-linux-gnu/libstdc++.so.6",
            "/usr/lib/x86_64-linux-gnu/libstdc++.so.6",
            "/usr/lib64/libstdc++.so.6",
            "/usr/lib/aarch64-linux-gnu/libstdc++.so.6"
        )

        internal fun findLinuxLibStdCpp(): String? {
            if (!System.getProperty("os.name").lowercase().contains("linux")) return null
            return LINUX_LIBSTDCPP_CANDIDATES.firstOrNull { File(it).exists() }
        }

        /**
         * On Linux, preloads system libstdc++ before Skiko initializes so Skiko's statically
         * linked C++ locale facets cannot interpose ahead of native C++ ABI symbols.
         */
        fun preloadNativeRuntimeOnLinux() {
            val stdcpp = findLinuxLibStdCpp() ?: return
            runCatching { System.load(stdcpp) }
        }

        internal fun resolveKokoroLang(voiceId: String): Pair<String, String> {
            val prefix = voiceId.trim().lowercase().take(2)
            return when (prefix) {
                "af", "am" -> "en-us" to "a"
                "bf", "bm" -> "en-gb" to "b"
                "ef", "em" -> "es" to "e"
                "ff", "fm" -> "fr-fr" to "f"
                "hf", "hm" -> "hi" to "h"
                "if", "im" -> "it" to "i"
                "jf", "jm" -> "ja" to "j"
                "pf", "pm" -> "pt-br" to "p"
                "zf", "zm" -> "cmn" to "z"
                else -> "en-us" to "a"
            }
        }
    }

    private data class ProbeCacheEntry<T>(val value: T, val timestampMs: Long)

    private class ActiveSession(
        val engine: KokoroOnnxEngine,
        val key: EngineKey
    ) {
        @Volatile
        var lastUsedAtMs: Long = System.currentTimeMillis()
    }

    val ttsDir: File
        get() = ttsDirProvider().apply { mkdirs() }
    val kokoroDir: File
        get() = File(ttsDir, "kokoro").apply { mkdirs() }
    val runtimeDir: File
        get() = File(kokoroDir, "runtime").apply { mkdirs() }
    val runtimeTmpDir: File
        get() = File(runtimeDir, "tmp").apply { mkdirs() }

    private val phonemizer = KokoroPhonemizer(appDir, ttsDirProvider)
    private val availabilityCache = ConcurrentHashMap<Triple<String, String, Boolean>, ProbeCacheEntry<Boolean>>()
    private val downloadMutex = Mutex()
    private val engineMutex = Mutex()
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var activeSession: ActiveSession? = null
    private var cachedVoiceKey: Pair<String, String>? = null
    private var cachedVoiceTable: KokoroVoiceTable? = null
    private var idleReaperJob: Job? = null

    val isWorkerRunning: Boolean
        get() = activeSession != null

    fun invalidateCache() {
        availabilityCache.clear()
    }

    private fun <K, V> putBounded(map: ConcurrentHashMap<K, ProbeCacheEntry<V>>, key: K, entry: ProbeCacheEntry<V>) {
        if (map.size >= MAX_PROBE_CACHE_ENTRIES && !map.containsKey(key)) {
            map.clear()
        }
        map[key] = entry
    }

    fun runtimeJarFile(useCuda: Boolean): File {
        return if (useCuda) {
            File(File(runtimeDir, "cuda"), "onnxruntime_gpu-$ORT_VERSION.jar")
        } else {
            File(File(runtimeDir, "cpu"), "onnxruntime-$ORT_VERSION.jar")
        }
    }

    fun runtimeDownloadUrl(useCuda: Boolean): String =
        if (useCuda) DEFAULT_CUDA_RUNTIME_URL else DEFAULT_CPU_RUNTIME_URL

    fun isCudaSupportedPlatform(): Boolean {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val isMac = os.contains("mac") || os.contains("darwin")
        val isArm64 = arch.contains("aarch64") || arch.contains("arm64")
        return !isMac && !isArm64
    }

    fun isNvidiaGpuPresent(): Boolean = isNvidiaGpuPresent(
        osName = System.getProperty("os.name").orEmpty(),
        pathEnv = System.getenv("PATH"),
        rootPrefix = File("")
    )

    internal fun isNvidiaGpuPresent(
        osName: String,
        pathEnv: String?,
        rootPrefix: File
    ): Boolean {
        fun resolvePath(path: String): File =
            if (rootPrefix.path.isEmpty()) File(path) else File(rootPrefix, path.trimStart('/', '\\'))

        val isWin = osName.lowercase().contains("win")
        val exeName = if (isWin) "nvidia-smi.exe" else "nvidia-smi"
        val pathDirs = pathEnv?.split(File.pathSeparator).orEmpty().filter { it.isNotBlank() }
        if (pathDirs.any { File(it, exeName).let { f -> f.exists() && f.isFile } }) {
            return true
        }

        val standardCandidates = if (isWin) {
            listOf(
                "C:\\Windows\\System32\\nvidia-smi.exe",
                "C:\\Program Files\\NVIDIA Corporation\\NVSMI\\nvidia-smi.exe",
                "C:\\Windows\\System32\\nvcuda.dll"
            )
        } else {
            listOf(
                "/usr/bin/nvidia-smi",
                "/usr/local/bin/nvidia-smi",
                "/opt/nvidia/bin/nvidia-smi",
                "/run/host/usr/bin/nvidia-smi",
                "/dev/nvidia0",
                "/dev/nvidiactl",
                "/proc/driver/nvidia/version",
                "/usr/lib/x86_64-linux-gnu/libcuda.so.1",
                "/usr/lib64/libcuda.so.1",
                "/usr/lib/libcuda.so.1",
                "/usr/local/cuda/lib64/libcuda.so.1"
            )
        }
        if (standardCandidates.any { resolvePath(it).exists() }) {
            return true
        }

        if (!isWin) {
            // Flatpak mounts NVIDIA GL/CUDA driver extensions under /usr/lib/x86_64-linux-gnu/GL/nvidia-*
            val flatpakGlDir = resolvePath("/usr/lib/x86_64-linux-gnu/GL")
            val hasFlatpakNvidiaLib = flatpakGlDir.listFiles()?.any { dir ->
                dir.isDirectory && dir.name.startsWith("nvidia") &&
                    (File(dir, "extra/libcuda.so.1").exists() || File(dir, "lib/libcuda.so.1").exists())
            } == true
            if (hasFlatpakNvidiaLib) {
                return true
            }
        }

        return false
    }

    fun isRuntimeInstalled(useCuda: Boolean): Boolean {
        val jar = runtimeJarFile(useCuda)
        if (!jar.exists() || !jar.isFile || jar.length() <= 1024L) return false
        return isValidRuntimeJar(jar)
    }

    fun resolveRuntimeJar(useCuda: Boolean): File? =
        runtimeJarFile(useCuda).takeIf { isRuntimeInstalled(useCuda) }

    private fun isValidRuntimeJar(jar: File): Boolean {
        return try {
            ZipFile(jar).use { zip ->
                zip.getEntry("ai/onnxruntime/OrtEnvironment.class") != null
            }
        } catch (_: Exception) {
            false
        }
    }

    fun resolveModelFile(configuredPath: String? = null): File {
        if (!configuredPath.isNullOrBlank()) {
            val f = File(configuredPath.trim())
            if (f.exists()) return f
        }

        val candidates = listOf(
            File(kokoroDir, "kokoro-v1.0.int8.onnx"),
            File(kokoroDir, "kokoro.onnx"),
            File(kokoroDir, "kokoro-v1.0.onnx"),
            File(kokoroDir, "kokoro-v0_19.onnx")
        )
        candidates.firstOrNull { it.exists() }?.let { return it }
        val discoveredOnnx = kokoroDir.listFiles()
            ?.firstOrNull { it.isFile && it.extension.equals("onnx", ignoreCase = true) }
        if (discoveredOnnx != null) return discoveredOnnx
        return File(kokoroDir, "kokoro.onnx")
    }

    fun resolveVoicesFile(configuredPath: String? = null): File {
        if (!configuredPath.isNullOrBlank()) {
            val f = File(configuredPath.trim())
            if (f.exists()) return f
        }

        val candidates = listOf(
            File(kokoroDir, "voices-v1.0.bin"),
            File(kokoroDir, "voices.bin")
        )
        return candidates.firstOrNull { it.exists() } ?: File(kokoroDir, "voices-v1.0.bin")
    }

    fun listVoiceIdsFromBin(configuredVoices: String? = null): Set<String>? {
        val file = resolveVoicesFile(configuredVoices)
        if (!file.exists() || !file.isFile) return null
        return try {
            ZipFile(file).use { zip ->
                val ids = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".npy") }
                    .map { it.name.substringAfterLast('/').removeSuffix(".npy") }
                    .filter { it.isNotBlank() }
                    .toSortedSet()
                ids.ifEmpty { null }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isPhonemizerReady(): Boolean = phonemizerOverride != null || phonemizer.resolveBackend() != null

    fun describePhonemizer(): String {
        if (phonemizerOverride != null) return "Custom"
        return when (val b = phonemizer.resolveBackend()) {
            is KokoroPhonemizer.Backend.PiperPhonemize -> "piper_phonemize (${b.executable.name})"
            is KokoroPhonemizer.Backend.EspeakNg -> "espeak-ng (${b.executable.name})"
            null -> "Missing (download Piper or install espeak-ng)"
        }
    }

    fun isAvailable(
        configuredModel: String? = null,
        configuredVoices: String? = null,
        useCuda: Boolean = false
    ): Boolean {
        val cacheKey = Triple(configuredModel?.trim().orEmpty(), configuredVoices?.trim().orEmpty(), useCuda)
        val now = System.currentTimeMillis()
        availabilityCache[cacheKey]?.let { entry ->
            if (now - entry.timestampMs < PROBE_CACHE_TTL_MS) {
                return entry.value
            }
        }

        val available = computeAvailability(configuredModel, configuredVoices, useCuda)
        putBounded(availabilityCache, cacheKey, ProbeCacheEntry(available, now))
        return available
    }

    suspend fun isAvailableAsync(
        configuredModel: String? = null,
        configuredVoices: String? = null,
        useCuda: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        isAvailable(configuredModel, configuredVoices, useCuda)
    }

    private fun computeAvailability(configuredModel: String?, configuredVoices: String?, useCuda: Boolean): Boolean {
        val model = resolveModelFile(configuredModel)
        val voices = resolveVoicesFile(configuredVoices)
        val runtimeReady = engineFactory != null || isRuntimeInstalled(useCuda)
        return model.exists() && model.isFile && model.length() > 1024L &&
            voices.exists() && voices.isFile && voices.length() > 1024L &&
            isPhonemizerReady() &&
            runtimeReady
    }

    suspend fun isCudaAvailable(): Boolean = withContext(Dispatchers.IO) {
        isCudaSupportedPlatform() && isRuntimeInstalled(useCuda = true) && isNvidiaGpuPresent()
    }

    suspend fun downloadRuntime(
        useCuda: Boolean,
        customRuntimeUrl: String? = null,
        onProgress: (Float) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            try {
                val jar = downloadRuntimeLocked(useCuda, customRuntimeUrl, onProgress)
                invalidateCache()
                onProgress(1.0f)
                Result.success(jar)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    private suspend fun downloadRuntimeLocked(
        useCuda: Boolean,
        customRuntimeUrl: String? = null,
        onProgress: (Float) -> Unit
    ): File {
        resolveRuntimeJar(useCuda)?.let { existing ->
            onProgress(1.0f)
            return existing
        }
        if (useCuda && !isCudaSupportedPlatform()) {
            throw IllegalStateException("Kokoro CUDA GPU runtime is only supported on Linux and Windows x64.")
        }

        val target = runtimeJarFile(useCuda)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            val effectiveUrl = customRuntimeUrl?.trim()?.takeIf { it.isNotBlank() }
                ?: runtimeDownloadUrl(useCuda)
            downloadWithProgress(effectiveUrl, tmp, onProgress)
            if (!isValidRuntimeJar(tmp)) {
                throw IllegalStateException("Downloaded ONNX Runtime archive is invalid or incomplete: ${tmp.name}")
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return target
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    suspend fun downloadModelAndVoices(
        piperManager: PiperManager? = null,
        useCuda: Boolean = false,
        customModelUrl: String? = null,
        customVoicesUrl: String? = null,
        customCpuRuntimeUrl: String? = null,
        customCudaRuntimeUrl: String? = null,
        customPiperBinaryUrl: String? = null,
        onProgress: (Float) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            try {
                val needPhonemizer = !isPhonemizerReady() && piperManager != null
                val needRuntime = !isRuntimeInstalled(useCuda)
                val needModel = !resolveModelFile().let { it.exists() && it.isFile && it.length() > 1024L }
                val needVoices = !resolveVoicesFile().let { it.exists() && it.isFile && it.length() > 1024L }

                val weights = buildList {
                    if (needPhonemizer) add("phonemizer" to 0.10f)
                    if (needRuntime) add("runtime" to 0.45f)
                    if (needModel) add("model" to 0.30f)
                    if (needVoices) add("voices" to 0.15f)
                }
                val totalWeight = weights.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(1e-6f)
                var completedWeight = 0f

                fun stepProgress(weight: Float, frac: Float) {
                    onProgress(((completedWeight + weight * frac.coerceIn(0f, 1f)) / totalWeight).coerceIn(0f, 1f))
                }

                if (needPhonemizer) {
                    val weight = weights.first { it.first == "phonemizer" }.second
                    val binRes = piperManager!!.downloadBinary(customUrl = customPiperBinaryUrl) { frac -> stepProgress(weight, frac) }
                    if (binRes.isFailure) {
                        return@withLock Result.failure(binRes.exceptionOrNull() ?: IllegalStateException("Failed to download phonemizer"))
                    }
                    completedWeight += weight
                }

                if (needRuntime) {
                    val weight = weights.first { it.first == "runtime" }.second
                    val customRuntime = if (useCuda) customCudaRuntimeUrl else customCpuRuntimeUrl
                    downloadRuntimeLocked(
                        useCuda = useCuda,
                        customRuntimeUrl = customRuntime
                    ) { frac -> stepProgress(weight, frac) }
                    completedWeight += weight
                }

                val modelTarget = File(kokoroDir, "kokoro-v1.0.int8.onnx")
                if (needModel) {
                    val weight = weights.first { it.first == "model" }.second
                    val tmp = File(kokoroDir, "kokoro-v1.0.int8.onnx.tmp")
                    try {
                        val effectiveModelUrl = customModelUrl?.trim()?.takeIf { it.isNotBlank() }
                            ?: DEFAULT_INT8_MODEL_URL
                        downloadWithProgress(effectiveModelUrl, tmp) { frac -> stepProgress(weight, frac) }
                        Files.move(tmp.toPath(), modelTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } catch (t: Throwable) {
                        tmp.delete()
                        throw t
                    }
                    completedWeight += weight
                }

                val voicesTarget = File(kokoroDir, "voices-v1.0.bin")
                if (needVoices) {
                    val weight = weights.first { it.first == "voices" }.second
                    val tmp = File(kokoroDir, "voices-v1.0.bin.tmp")
                    try {
                        val effectiveVoicesUrl = customVoicesUrl?.trim()?.takeIf { it.isNotBlank() }
                            ?: DEFAULT_VOICES_URL
                        downloadWithProgress(effectiveVoicesUrl, tmp) { frac -> stepProgress(weight, frac) }
                        Files.move(tmp.toPath(), voicesTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } catch (t: Throwable) {
                        tmp.delete()
                        throw t
                    }
                }

                invalidateCache()
                onProgress(1.0f)
                Result.success(resolveModelFile())
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun shutdownWorker() {
        engineMutex.withLock {
            idleReaperJob?.cancel()
            idleReaperJob = null
            closeSessionLocked(activeSession)
            activeSession = null
            cachedVoiceKey = null
            cachedVoiceTable = null
        }
    }

    fun release() {
        idleReaperJob?.cancel()
        idleReaperJob = null
        val sessionToStop = activeSession
        activeSession = null
        cachedVoiceKey = null
        cachedVoiceTable = null
        closeSessionLocked(sessionToStop)
        workerScope.cancel()
        invalidateCache()
    }

    suspend fun synthesize(
        text: String,
        outputWav: File,
        voice: TtsVoice,
        speechRate: Float = 1.0f,
        sentenceSilence: Float = 0.2f,
        configuredModel: String? = null,
        configuredVoices: String? = null,
        useCuda: Boolean = false
    ): Result<File> = withContext(Dispatchers.IO) {
        val modelFile = resolveModelFile(configuredModel)
        val voicesFile = resolveVoicesFile(configuredVoices)
        val runtimeJar = if (engineFactory == null) resolveRuntimeJar(useCuda) else null

        if (!modelFile.exists() || !voicesFile.exists() || !isPhonemizerReady() || (engineFactory == null && runtimeJar == null)) {
            val modeLabel = if (useCuda) "CUDA" else "CPU"
            return@withContext Result.failure(
                IllegalStateException(
                    "Kokoro ONNX assets or $modeLabel runtime not ready (model=${modelFile.exists()}, voices=${voicesFile.exists()}, runtimeInstalled=${runtimeJar != null}, phonemizer=${describePhonemizer()})."
                )
            )
        }

        val (lang, _) = resolveKokoroLang(voice.id)
        outputWav.parentFile?.mkdirs()
        if (outputWav.exists()) outputWav.delete()

        val targetKey = EngineKey(modelPath = modelFile.absolutePath, useCuda = useCuda)
        engineMutex.withLock {
            try {
                runInterruptible {
                    val phonemes = phonemizerOverride?.invoke(text, lang)
                        ?: phonemizer.phonemize(text, lang)
                    val batches = KokoroTokenizer.splitPhonemes(phonemes, KokoroTokenizer.DEFAULT_CHUNK_MAX_LENGTH)
                    if (batches.isEmpty()) {
                        throw IllegalStateException("No speakable phonemes produced for input text")
                    }

                    val session = ensureSessionLocked(targetKey, runtimeJar)
                    val voiceTable = loadVoiceTableLocked(voicesFile, voice.id)
                    val speed = speechRate.coerceIn(0.5f, 2.0f)

                    val audioChunks = ArrayList<Pair<FloatArray, Float>>(batches.size)
                    for (i in batches.indices) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Kokoro ONNX synthesis interrupted")
                        }
                        val batchPhonemes = batches[i]
                        val unpadded = KokoroTokenizer.tokenizeUnpadded(batchPhonemes)
                        if (unpadded.isEmpty()) continue
                        val padded = KokoroTokenizer.padWithBosEos(unpadded)
                        val style = voiceTable.styleFor(unpadded.size)
                        val rawSamples = session.engine.infer(padded, style, speed)
                        val trimmed = KokoroAudioUtils.trimSilence(rawSamples)
                        val pauseSec = if (i < batches.lastIndex) {
                            KokoroTokenizer.pauseAfter(batchPhonemes, sentenceSilence, sentenceSilence * 0.45f)
                        } else 0f
                        audioChunks.add(trimmed to pauseSec)
                    }

                    val combined = KokoroAudioUtils.concatWithPauses(audioChunks, KokoroAudioUtils.SAMPLE_RATE)
                    if (combined.isEmpty()) {
                        throw IllegalStateException("Kokoro ONNX produced empty audio")
                    }
                    KokoroAudioUtils.writePcm16Wav(combined, KokoroAudioUtils.SAMPLE_RATE, outputWav)
                    session.lastUsedAtMs = System.currentTimeMillis()
                }

                if (outputWav.exists() && outputWav.length() > 0L) {
                    scheduleIdleReaperLocked()
                    Result.success(outputWav)
                } else {
                    Result.failure(RuntimeException("Kokoro ONNX failed to write WAV file."))
                }
            } catch (ce: CancellationException) {
                closeSessionLocked(activeSession)
                activeSession = null
                if (outputWav.exists()) outputWav.delete()
                throw ce
            } catch (e: Exception) {
                closeSessionLocked(activeSession)
                activeSession = null
                Result.failure(e)
            }
        }
    }

    private fun ensureSessionLocked(targetKey: EngineKey, runtimeJar: File?): ActiveSession {
        val current = activeSession
        if (current != null && current.key == targetKey) {
            return current
        }
        if (current != null) {
            closeSessionLocked(current)
            activeSession = null
        }
        val engine = engineFactory?.invoke(targetKey)
            ?: ChildProcessOrtEngine(
                key = targetKey,
                runtimeJar = requireNotNull(runtimeJar) { "Kokoro runtime JAR missing" },
                tmpDir = runtimeTmpDir
            )
        return ActiveSession(engine, targetKey).also { activeSession = it }
    }

    private fun loadVoiceTableLocked(voicesFile: File, voiceId: String): KokoroVoiceTable {
        val key = voicesFile.absolutePath to voiceId.trim()
        val cached = cachedVoiceTable
        if (cached != null && cachedVoiceKey == key) {
            return cached
        }
        val loaded = KokoroNpyReader.loadVoice(voicesFile, voiceId)
        cachedVoiceKey = key
        cachedVoiceTable = loaded
        return loaded
    }

    private fun closeSessionLocked(session: ActiveSession?) {
        if (session == null) return
        try {
            session.engine.close()
        } catch (_: Exception) {}
    }

    private fun scheduleIdleReaperLocked() {
        if (workerIdleTimeoutMs <= 0L) return
        idleReaperJob?.cancel()
        idleReaperJob = workerScope.launch {
            delay(workerIdleTimeoutMs.milliseconds)
            engineMutex.withLock {
                val current = activeSession ?: return@withLock
                if (System.currentTimeMillis() - current.lastUsedAtMs >= workerIdleTimeoutMs) {
                    closeSessionLocked(current)
                    activeSession = null
                    cachedVoiceKey = null
                    cachedVoiceTable = null
                }
            }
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
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000

            var status = connection.responseCode
            if (status == HttpURLConnection.HTTP_MOVED_TEMP ||
                status == HttpURLConnection.HTTP_MOVED_PERM ||
                status == 307 || status == 308
            ) {
                val newUrl = connection.getHeaderField("Location")
                connection.disconnect()
                connection = URL(newUrl).openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = true
                connection.connectTimeout = 15_000
                connection.readTimeout = 60_000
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
                    var lastReported = -1f
                    var lastReportTimeMs = 0L

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        ctx.ensureActive()
                        output.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        if (totalLength > 0) {
                            val progress = (totalRead.toFloat() / totalLength).coerceIn(0f, 1f)
                            val now = System.currentTimeMillis()
                            if (progress >= 1.0f || progress - lastReported >= 0.01f || now - lastReportTimeMs >= 100L) {
                                lastReported = progress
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
}
