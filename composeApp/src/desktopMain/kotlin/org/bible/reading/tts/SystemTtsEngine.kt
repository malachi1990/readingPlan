package org.bible.reading.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Synthesises speech to a WAV file using the operating system's speech engine.
 *
 * Every path must produce a file that the app's audio player then plays. An engine must never
 * speak on its own (e.g. `spd-say` talking straight to speech-dispatcher): such audio bypasses
 * [org.bible.reading.audio.player.AudioBiblePlayer], so it plays on top of whatever the player
 * is already playing and cannot be paused, stopped or shown in the player bar.
 *
 * @param osNameProvider overridable for tests.
 * @param commandAvailable overridable for tests; checks whether an executable is on the PATH.
 * @param processStarter overridable for tests; starts the given command line.
 */
class SystemTtsEngine(
    osNameProvider: () -> String = { System.getProperty("os.name") },
    private val commandAvailable: ((String) -> Boolean)? = null,
    private val processStarter: (List<String>) -> Process = { cmd ->
        ProcessBuilder(cmd)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    },
) {

    private val commandAvailableCache = ConcurrentHashMap<String, Boolean>()
    private val osName = osNameProvider().lowercase()
    private val isWindows = osName.contains("win")
    private val isMac = osName.contains("mac") || osName.contains("darwin")
    private val isLinux = osName.contains("linux") || osName.contains("nix")

    suspend fun synthesize(
        text: String,
        outputWav: File,
        speechRate: Float = 1.0f
    ): Result<File> = withContext(Dispatchers.IO) {
        outputWav.parentFile?.mkdirs()
        if (outputWav.exists()) outputWav.delete()

        try {
            when {
                isMac -> {
                    val rate = (175 * speechRate).toInt()
                    val p = processStarter(
                        listOf(
                            "say",
                            "-r", rate.toString(),
                            "-o", outputWav.absolutePath,
                            "--data-format=LEI16@22050",
                            text
                        )
                    )
                    awaitProcessInterruptibly(p)
                }
                isLinux -> {
                    val command = linuxWavCommand()
                        ?: return@withContext Result.failure(
                            IllegalStateException(LINUX_NO_WAV_ENGINE_MESSAGE)
                        )
                    val speed = (160 * speechRate).toInt()
                    val p = processStarter(
                        listOf(command, "-s", speed.toString(), "-w", outputWav.absolutePath)
                    )
                    awaitProcessInterruptibly(p) {
                        p.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                            writer.write(text)
                            writer.flush()
                        }
                    }
                }
                isWindows -> {
                    val psScript = """
Add-Type -AssemblyName System.Speech
${'$'}synth = New-Object System.Speech.Synthesis.SpeechSynthesizer
${'$'}synth.Rate = ${((speechRate - 1.0f) * 5).toInt().coerceIn(-10, 10)}
${'$'}synth.SetOutputToWaveFile('${outputWav.absolutePath.replace("'", "''")}')
${'$'}synth.Speak('${text.replace("'", "''")}')
${'$'}synth.Dispose()
                    """.trimIndent()

                    val p = processStarter(listOf("powershell", "-NoProfile", "-Command", psScript))
                    awaitProcessInterruptibly(p)
                }
            }

            if (outputWav.exists() && outputWav.length() > 0) {
                Result.success(outputWav)
            } else {
                Result.failure(RuntimeException("System TTS could not generate audio file."))
            }
        } catch (ce: CancellationException) {
            if (outputWav.exists()) outputWav.delete()
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun awaitProcessInterruptibly(
        process: Process,
        beforeWait: (() -> Unit)? = null
    ): Int {
        return try {
            runInterruptible {
                beforeWait?.invoke()
                process.waitFor()
            }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    /**
     * The Linux command that can write speech to a WAV file, or null if none is installed.
     * `spd-say` is deliberately not an option: it cannot write a file and speaks directly.
     */
    internal fun linuxWavCommand(): String? = when {
        isCommandAvailable("espeak-ng") -> "espeak-ng"
        isCommandAvailable("espeak") -> "espeak"
        else -> null
    }

    private fun isCommandAvailable(cmd: String): Boolean {
        commandAvailable?.let { return it(cmd) }
        return commandAvailableCache.computeIfAbsent(cmd) {
            try {
                val p = ProcessBuilder("which", cmd)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                try {
                    p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
                } finally {
                    if (p.isAlive) p.destroyForcibly()
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    companion object {
        const val LINUX_NO_WAV_ENGINE_MESSAGE =
            "System speech on Linux needs espeak-ng (or espeak) installed so audio can be played in the app. " +
                "Install it (e.g. `sudo apt install espeak-ng`) or switch to Piper TTS in TTS settings."
    }
}
