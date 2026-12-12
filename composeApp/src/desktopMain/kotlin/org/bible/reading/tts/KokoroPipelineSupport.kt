package org.bible.reading.tts

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.math.abs

internal data class KokoroVoiceTable(
    val numFrames: Int,
    val dim: Int,
    val data: FloatArray
) {
    fun styleFor(unpaddedTokenCount: Int): FloatArray {
        val frame = unpaddedTokenCount.coerceIn(0, (numFrames - 1).coerceAtLeast(0))
        val offset = frame * dim
        return data.copyOfRange(offset, offset + dim)
    }
}

internal object KokoroNpyReader {
    private val NPY_MAGIC = byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte())
    private val SHAPE_REGEX = Regex(""""?'shape'?"?\s*:\s*\(([^)]*)\)""")
    private val DESCR_REGEX = Regex(""""?'descr'?"?\s*:\s*['"]([^'"]+)['"]""")

    fun loadVoice(voicesFile: File, voiceId: String): KokoroVoiceTable {
        if (!voicesFile.exists() || !voicesFile.isFile) {
            throw IllegalStateException("Kokoro voices file not found: ${voicesFile.absolutePath}")
        }
        val normalized = voiceId.trim()
        return ZipFile(voicesFile).use { zip ->
            val entry = zip.getEntry("$normalized.npy")
                ?: zip.entries().asSequence().firstOrNull {
                    !it.isDirectory && it.name.substringAfterLast('/') == "$normalized.npy"
                }
                ?: throw IllegalArgumentException("Voice '$voiceId' not found inside ${voicesFile.name}")
            zip.getInputStream(entry).use { input ->
                parseNpy(input.readBytes())
            }
        }
    }

    fun parseNpy(bytes: ByteArray): KokoroVoiceTable {
        if (bytes.size < 10) throw IllegalArgumentException("Invalid .npy buffer (too small: ${bytes.size})")
        for (i in NPY_MAGIC.indices) {
            if (bytes[i] != NPY_MAGIC[i]) {
                throw IllegalArgumentException("Invalid .npy magic header")
            }
        }
        val major = bytes[6].toInt() and 0xFF
        val headerLen: Int
        val headerStart: Int
        if (major == 1) {
            val lenLow = bytes[8].toInt() and 0xFF
            val lenHigh = bytes[9].toInt() and 0xFF
            headerLen = lenLow or (lenHigh shl 8)
            headerStart = 10
        } else {
            if (bytes.size < 12) throw IllegalArgumentException("Truncated .npy v2+ header")
            headerLen = ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            headerStart = 12
        }
        val dataOffset = headerStart + headerLen
        if (dataOffset > bytes.size) throw IllegalArgumentException("Truncated .npy header payload")

        val headerStr = String(bytes, headerStart, headerLen, Charsets.US_ASCII)
        val descr = DESCR_REGEX.find(headerStr)?.groupValues?.get(1) ?: "<f4"
        val order = if (descr.startsWith(">")) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN

        val shapeStr = SHAPE_REGEX.find(headerStr)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("Missing shape in .npy header: $headerStr")
        val dims = shapeStr.split(',').mapNotNull { it.trim().toIntOrNull() }
        val (numFrames, dim) = when (dims.size) {
            3 -> dims[0] to dims[2]
            2 -> dims[0] to dims[1]
            else -> throw IllegalArgumentException("Unsupported voice tensor shape: $dims")
        }

        val expectedFloats = numFrames * dim
        val availableBytes = bytes.size - dataOffset
        if (availableBytes < expectedFloats * 4) {
            throw IllegalArgumentException("Truncated .npy float payload: expected ${expectedFloats * 4}, got $availableBytes")
        }

        val floatBuffer = ByteBuffer.wrap(bytes, dataOffset, expectedFloats * 4)
            .order(order)
            .asFloatBuffer()
        val floats = FloatArray(expectedFloats)
        floatBuffer.get(floats)
        return KokoroVoiceTable(numFrames = numFrames, dim = dim, data = floats)
    }
}

internal object KokoroTokenizer {
    const val MAX_PHONEME_LENGTH = 510
    const val DEFAULT_CHUNK_MAX_LENGTH = 250
    private const val SENTENCE_MARKS = ".!?…"
    private const val CLAUSE_MARKS = ",;:"

    private val BOUNDARIES = listOf(
        Regex("(?<=[${Regex.escape(SENTENCE_MARKS)}])\\s+"),
        Regex("(?<=[${Regex.escape(CLAUSE_MARKS)}])\\s+"),
        Regex("\\s+")
    )

    // Exact Kokoro-82M v1.0 vocabulary from kokoro_onnx/config.json
    val VOCAB: Map<Char, Long> = mapOf(
        ';' to 1L, ':' to 2L, ',' to 3L, '.' to 4L, '!' to 5L, '?' to 6L,
        '—' to 9L, '…' to 10L, '"' to 11L, '(' to 12L, ')' to 13L, '“' to 14L, '”' to 15L,
        ' ' to 16L, '\u0303' to 17L,
        'ʣ' to 18L, 'ʥ' to 19L, 'ʦ' to 20L, 'ʨ' to 21L, 'ᵝ' to 22L, '\uAB67' to 23L,
        'A' to 24L, 'I' to 25L, 'O' to 31L, 'Q' to 33L, 'S' to 35L, 'T' to 36L,
        'W' to 39L, 'Y' to 41L, 'ᵊ' to 42L,
        'a' to 43L, 'b' to 44L, 'c' to 45L, 'd' to 46L, 'e' to 47L, 'f' to 48L,
        'h' to 50L, 'i' to 51L, 'j' to 52L, 'k' to 53L, 'l' to 54L, 'm' to 55L,
        'n' to 56L, 'o' to 57L, 'p' to 58L, 'q' to 59L, 'r' to 60L, 's' to 61L,
        't' to 62L, 'u' to 63L, 'v' to 64L, 'w' to 65L, 'x' to 66L, 'y' to 67L, 'z' to 68L,
        'ɑ' to 69L, 'ɐ' to 70L, 'ɒ' to 71L, 'æ' to 72L, 'β' to 75L, 'ɔ' to 76L,
        'ɕ' to 77L, 'ç' to 78L, 'ɖ' to 80L, 'ð' to 81L, 'ʤ' to 82L, 'ə' to 83L,
        'ɚ' to 85L, 'ɛ' to 86L, 'ɜ' to 87L, 'ɟ' to 90L, 'ɡ' to 92L, 'ɥ' to 99L,
        'ɨ' to 101L, 'ɪ' to 102L, 'ʝ' to 103L, 'ɯ' to 110L, 'ɰ' to 111L, 'ŋ' to 112L,
        'ɳ' to 113L, 'ɲ' to 114L, 'ɴ' to 115L, 'ø' to 116L, 'ɸ' to 118L, 'θ' to 119L,
        'œ' to 120L, 'ɹ' to 123L, 'ɾ' to 125L, 'ɻ' to 126L, 'ʁ' to 128L, 'ɽ' to 129L,
        'ʂ' to 130L, 'ʃ' to 131L, 'ʈ' to 132L, 'ʧ' to 133L, 'ʊ' to 135L, 'ʋ' to 136L,
        'ʌ' to 138L, 'ɣ' to 139L, 'ɤ' to 140L, 'χ' to 142L, 'ʎ' to 143L, 'ʒ' to 147L,
        'ʔ' to 148L, 'ˈ' to 156L, 'ˌ' to 157L, 'ː' to 158L, 'ʰ' to 162L, 'ʲ' to 164L,
        '↓' to 169L, '→' to 171L, '↗' to 172L, '↘' to 173L, 'ᵻ' to 177L
    )

    fun filterKnown(phonemes: String): String = buildString(phonemes.length) {
        for (ch in phonemes) {
            if (ch in VOCAB) append(ch)
        }
    }

    fun tokenizeUnpadded(phonemes: String, maxLength: Int = MAX_PHONEME_LENGTH): LongArray {
        val known = filterKnown(phonemes)
        require(known.length <= maxLength) {
            "Phoneme sequence length ${known.length} exceeds limit $maxLength"
        }
        return LongArray(known.length) { idx -> VOCAB.getValue(known[idx]) }
    }

    fun padWithBosEos(unpaddedTokens: LongArray): LongArray {
        val out = LongArray(unpaddedTokens.size + 2)
        System.arraycopy(unpaddedTokens, 0, out, 1, unpaddedTokens.size)
        return out
    }

    fun splitPhonemes(phonemes: String, maxLength: Int = DEFAULT_CHUNK_MAX_LENGTH): List<String> {
        val trimmed = phonemes.trim()
        if (trimmed.isEmpty()) return emptyList()
        val atoms = mutableListOf<String>()
        collectAtoms(trimmed, maxLength, 0, atoms)
        if (atoms.isEmpty()) return emptyList()

        val lengths = atoms.map { it.length }
        val fewest = packRanges(lengths, maxLength).size
        var low = lengths.max()
        var high = maxLength
        while (low < high) {
            val mid = (low + high) / 2
            if (packRanges(lengths, mid).size <= fewest) {
                high = mid
            } else {
                low = mid + 1
            }
        }
        return packRanges(lengths, low).map { (start, end) ->
            atoms.subList(start, end).joinToString(" ")
        }
    }

    fun pauseAfter(phonemes: String, sentencePause: Float, clausePause: Float): Float {
        val mark = phonemes.trimEnd().lastOrNull() ?: return 0f
        return when (mark) {
            in SENTENCE_MARKS -> sentencePause
            in CLAUSE_MARKS -> clausePause
            else -> 0f
        }
    }

    private fun collectAtoms(text: String, maxLength: Int, level: Int, out: MutableList<String>) {
        if (text.length <= maxLength) {
            if (text.isNotEmpty()) out.add(text)
            return
        }
        for (idx in level until BOUNDARIES.size) {
            val pieces = BOUNDARIES[idx].split(text)
            if (pieces.size > 1) {
                for (piece in pieces) {
                    collectAtoms(piece.trim(), maxLength, idx + 1, out)
                }
                return
            }
        }
        var start = 0
        while (start < text.length) {
            val end = (start + maxLength).coerceAtMost(text.length)
            out.add(text.substring(start, end))
            start = end
        }
    }

    private fun packRanges(lengths: List<Int>, limit: Int): List<Pair<Int, Int>> {
        val batches = mutableListOf<Pair<Int, Int>>()
        var start = 0
        var size = 0
        for (i in lengths.indices) {
            val len = lengths[i]
            val candidate = if (i == start) len else size + 1 + len
            if (candidate > limit && i > start) {
                batches.add(start to i)
                start = i
                size = len
            } else {
                size = candidate
            }
        }
        if (lengths.isNotEmpty()) {
            batches.add(start to lengths.size)
        }
        return batches
    }
}

internal class KokoroPhonemizer(
    private val appDir: File,
    private val ttsDirProvider: () -> File = { File(appDir, "tts") }
) {
    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    sealed class Backend {
        data class PiperPhonemize(val executable: File, val espeakDataDir: File?, val libDir: File?) : Backend()
        data class EspeakNg(val executable: File, val espeakDataDir: File?, val libDir: File?) : Backend()
    }

    internal fun normalizeVoiceForPiperPhonemize(lang: String): String {
        val normalized = lang.trim().lowercase()
        return when (normalized) {
            // Piper's bundled espeak-ng-data/lang uses `gmw/en` for Great Britain and `roa/fr` for French,
            // so `espeak_SetVoiceByName` throws `Failed to set eSpeak-ng voice` for `en-gb` / `fr-fr`.
            "en-gb", "en_gb" -> "en"
            "fr-fr", "fr_fr" -> "fr"
            "zh", "zh-cn", "zh_cn" -> "cmn"
            else -> normalized
        }
    }

    fun resolveBackend(): Backend? {
        val candidateDirs = listOf(
            File(ttsDirProvider(), "piper"),
            File(File(appDir, "tts"), "piper")
        ).distinctBy { it.absolutePath }

        val piperPhonemizeName = if (isWindows) "piper_phonemize.exe" else "piper_phonemize"
        for (piperDir in candidateDirs) {
            val piperEspeakData = File(piperDir, "espeak-ng-data").takeIf { it.exists() && it.isDirectory }
            val localPiperPhonemize = File(piperDir, piperPhonemizeName)
            if (localPiperPhonemize.exists() && localPiperPhonemize.isFile) {
                if (!isWindows && !localPiperPhonemize.canExecute()) {
                    localPiperPhonemize.setExecutable(true, false)
                }
                if (localPiperPhonemize.canExecute()) {
                    return Backend.PiperPhonemize(localPiperPhonemize, piperEspeakData, piperDir)
                }
            }
        }

        val primaryEspeakData = candidateDirs
            .map { File(it, "espeak-ng-data") }
            .firstOrNull { it.exists() && it.isDirectory }
        findOnPath(piperPhonemizeName)?.let { onPath ->
            return Backend.PiperPhonemize(onPath, primaryEspeakData, onPath.parentFile)
        }

        findOnPath(if (isWindows) "espeak-ng.exe" else "espeak-ng")?.let { onPath ->
            return Backend.EspeakNg(onPath, null, null)
        }

        val localEspeakName = if (isWindows) "espeak-ng.exe" else "espeak-ng"
        for (piperDir in candidateDirs) {
            val piperEspeakData = File(piperDir, "espeak-ng-data").takeIf { it.exists() && it.isDirectory }
            val localEspeak = File(piperDir, localEspeakName)
            if (localEspeak.exists() && localEspeak.isFile) {
                if (!isWindows && !localEspeak.canExecute()) {
                    localEspeak.setExecutable(true, false)
                }
                if (localEspeak.canExecute()) {
                    return Backend.EspeakNg(localEspeak, piperEspeakData, piperDir)
                }
            }
        }

        findOnPath(if (isWindows) "espeak.exe" else "espeak")?.let { onPath ->
            return Backend.EspeakNg(onPath, null, null)
        }
        return null
    }

    fun phonemize(text: String, lang: String): String {
        val backend = resolveBackend() ?: throw IllegalStateException(
            "No phonemizer found (need piper_phonemize from Piper TTS or espeak-ng on PATH)."
        )
        val cleanInput = text.trim()
        if (cleanInput.isEmpty()) return ""

        val raw = when (backend) {
            is Backend.PiperPhonemize -> runPiperPhonemize(backend, cleanInput, lang)
            is Backend.EspeakNg -> runEspeakNg(backend, cleanInput, lang)
        }
        return KokoroTokenizer.filterKnown(raw).trim()
    }

    private fun runPiperPhonemize(backend: Backend.PiperPhonemize, text: String, lang: String): String {
        val primaryVoice = normalizeVoiceForPiperPhonemize(lang)
        val stdout = try {
            executePiperPhonemize(backend, text, primaryVoice)
        } catch (e: IllegalStateException) {
            val baseVoice = primaryVoice.substringBefore('-').substringBefore('_')
            val isVoiceError = e.message?.contains("Failed to set eSpeak-ng voice", ignoreCase = true) == true
            if (isVoiceError && baseVoice.isNotBlank() && baseVoice != primaryVoice) {
                executePiperPhonemize(backend, text, baseVoice)
            } else {
                throw e
            }
        }

        return stdout.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { parsePiperPhonemizeLine(it) }
            .joinToString(" ")
    }

    private fun executePiperPhonemize(backend: Backend.PiperPhonemize, text: String, voice: String): String {
        val cmd = mutableListOf(backend.executable.absolutePath, "-l", voice)
        if (backend.espeakDataDir != null) {
            cmd.add("--espeak_data")
            cmd.add(backend.espeakDataDir.absolutePath)
        }
        val pb = ProcessBuilder(cmd)
        backend.libDir?.let { libDir ->
            val env = pb.environment()
            val libPath = libDir.absolutePath
            env["LD_LIBRARY_PATH"] = env["LD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() }?.let { "$libPath:$it" } ?: libPath
            env["DYLD_LIBRARY_PATH"] = env["DYLD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() }?.let { "$libPath:$it" } ?: libPath
        }
        val proc = pb.start()
        val stdout: String
        val stderr: String
        try {
            proc.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(text.replace('\r', ' '))
                writer.newLine()
                writer.flush()
            }
            stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            stderr = proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
            val completed = proc.waitFor(30, TimeUnit.SECONDS)
            if (!completed || proc.exitValue() != 0) {
                throw IllegalStateException("piper_phonemize failed: $stderr")
            }
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
        return stdout
    }

    internal fun parsePiperPhonemizeLine(jsonLine: String): String? {
        val keyIdx = jsonLine.indexOf("\"phonemes\"")
        if (keyIdx < 0) return null
        val arrStart = jsonLine.indexOf('[', keyIdx)
        if (arrStart < 0) return null
        val sb = StringBuilder()
        var pos = arrStart + 1
        while (pos < jsonLine.length) {
            val ch = jsonLine[pos++]
            if (ch == ']') break
            if (ch == '"') {
                while (pos < jsonLine.length) {
                    val c = jsonLine[pos++]
                    if (c == '"') break
                    if (c == '\\' && pos < jsonLine.length) {
                        when (val esc = jsonLine[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'n' -> sb.append(' ')
                            'r' -> sb.append(' ')
                            't' -> sb.append(' ')
                            'u' -> {
                                if (pos + 4 <= jsonLine.length) {
                                    jsonLine.substring(pos, pos + 4).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                    pos += 4
                                }
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun runEspeakNg(backend: Backend.EspeakNg, text: String, lang: String): String {
        val stdout = try {
            executeEspeakNg(backend, text, lang)
        } catch (e: IllegalStateException) {
            val fallback = normalizeVoiceForPiperPhonemize(lang)
            if (fallback.isNotBlank() && fallback != lang.trim().lowercase()) {
                executeEspeakNg(backend, text, fallback)
            } else {
                throw e
            }
        }
        return stdout.replace("_", "").replace(Regex("\\s+"), " ").trim()
    }

    private fun executeEspeakNg(backend: Backend.EspeakNg, text: String, lang: String): String {
        val cmd = mutableListOf(backend.executable.absolutePath, "-q", "-v", lang, "--ipa=3", "--stdin")
        if (backend.espeakDataDir != null) {
            cmd.add("--path=${backend.espeakDataDir.parentFile?.absolutePath ?: backend.espeakDataDir.absolutePath}")
        }
        val pb = ProcessBuilder(cmd)
        backend.libDir?.let { libDir ->
            val env = pb.environment()
            val libPath = libDir.absolutePath
            env["LD_LIBRARY_PATH"] = env["LD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() }?.let { "$libPath:$it" } ?: libPath
            env["DYLD_LIBRARY_PATH"] = env["DYLD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() }?.let { "$libPath:$it" } ?: libPath
        }
        val proc = pb.start()
        val stdout: String
        val stderr: String
        try {
            proc.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(text)
                writer.flush()
            }
            stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            stderr = proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
            val completed = proc.waitFor(30, TimeUnit.SECONDS)
            if (!completed || proc.exitValue() != 0) {
                throw IllegalStateException("espeak-ng failed: $stderr")
            }
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
        return stdout
    }

    private fun findOnPath(binaryName: String): File? {
        val pathDirs = System.getenv("PATH")?.split(File.pathSeparator).orEmpty()
        for (dir in pathDirs) {
            val f = File(dir, binaryName)
            if (f.exists() && f.canExecute()) return f
        }
        return null
    }
}

internal object KokoroAudioUtils {
    const val SAMPLE_RATE = 24_000

    fun trimSilence(samples: FloatArray, threshold: Float = 0.004f, padSamples: Int = 240): FloatArray {
        if (samples.isEmpty()) return samples
        var start = 0
        while (start < samples.size && abs(samples[start]) < threshold) {
            start++
        }
        if (start >= samples.size) return FloatArray(0)
        var end = samples.size - 1
        while (end > start && abs(samples[end]) < threshold) {
            end--
        }
        val s = (start - padSamples).coerceAtLeast(0)
        val e = (end + 1 + padSamples).coerceAtMost(samples.size)
        return samples.copyOfRange(s, e)
    }

    fun concatWithPauses(chunks: List<Pair<FloatArray, Float>>, sampleRate: Int = SAMPLE_RATE): FloatArray {
        if (chunks.isEmpty()) return FloatArray(0)
        var totalSamples = 0
        val silences = IntArray(chunks.size)
        for (i in chunks.indices) {
            totalSamples += chunks[i].first.size
            val pauseSec = if (i < chunks.lastIndex) chunks[i].second else 0f
            val silenceLen = (pauseSec * sampleRate).toInt().coerceAtLeast(0)
            silences[i] = silenceLen
            totalSamples += silenceLen
        }
        val out = FloatArray(totalSamples)
        var offset = 0
        for (i in chunks.indices) {
            val chunk = chunks[i].first
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size + silences[i]
        }
        return out
    }

    fun writePcm16Wav(samples: FloatArray, sampleRate: Int = SAMPLE_RATE, outputWav: File) {
        outputWav.parentFile?.mkdirs()
        val dataBytes = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // Mono
            putInt(sampleRate)
            putInt(sampleRate * 2) // Byte rate
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        FileOutputStream(outputWav).buffered().use { out ->
            out.write(header)
            val pcmBuf = ByteArray(16_384)
            var bufPos = 0
            for (sample in samples) {
                val clamped = sample.coerceIn(-1.0f, 1.0f)
                val s = (clamped * 32767.0f).toInt().toShort()
                pcmBuf[bufPos++] = (s.toInt() and 0xFF).toByte()
                pcmBuf[bufPos++] = ((s.toInt() shr 8) and 0xFF).toByte()
                if (bufPos == pcmBuf.size) {
                    out.write(pcmBuf, 0, bufPos)
                    bufPos = 0
                }
            }
            if (bufPos > 0) {
                out.write(pcmBuf, 0, bufPos)
            }
            out.flush()
        }
    }
}
