package org.bible.reading.tts

import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guards that the System TTS engine never speaks on its own.
 *
 * Regression: on Linux without espeak-ng/espeak the engine used to fall back to `spd-say`, which
 * talks straight to speech-dispatcher. That audio bypassed AudioBiblePlayer, so it played on top
 * of an audio-Bible track that was already playing and could not be paused/stopped/shown.
 */
class SystemTtsEngineTest {

    private class FakeProcess(private val onStdin: ByteArrayOutputStream = ByteArrayOutputStream()) : Process() {
        val stdin: ByteArrayOutputStream get() = onStdin
        override fun getOutputStream(): OutputStream = onStdin
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {}
        override fun isAlive(): Boolean = false
    }

    private fun tempWav(): File =
        File(Files.createTempDirectory("sys_tts").toFile().apply { deleteOnExit() }, "out.wav")

    @Test
    fun `linux without espeak never launches any process and fails with an actionable message`() = runBlocking {
        val launched = mutableListOf<List<String>>()
        val engine = SystemTtsEngine(
            osNameProvider = { "Linux" },
            commandAvailable = { cmd -> cmd == "spd-say" }, // only spd-say is installed
            processStarter = { cmd -> launched += cmd; FakeProcess() },
        )

        val result = engine.synthesize("In the beginning", tempWav())

        assertTrue(result.isFailure)
        assertTrue(launched.isEmpty(), "No process may be started (spd-say would speak outside the player): $launched")
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertTrue("espeak-ng" in message, message)
        assertTrue("Piper" in message, message)
    }

    @Test
    fun `spd-say is never selected as the linux wav command`() {
        val engine = SystemTtsEngine(
            osNameProvider = { "Linux" },
            commandAvailable = { true }, // everything "installed", including spd-say
        )
        assertEquals("espeak-ng", engine.linuxWavCommand())
    }

    @Test
    fun `linux prefers espeak-ng then espeak then nothing`() {
        fun cmd(vararg available: String) = SystemTtsEngine(
            osNameProvider = { "Linux" },
            commandAvailable = { it in available },
        ).linuxWavCommand()

        assertEquals("espeak-ng", cmd("espeak-ng", "espeak"))
        assertEquals("espeak", cmd("espeak"))
        assertNull(cmd("spd-say"))
        assertNull(cmd())
    }

    @Test
    fun `linux with espeak-ng writes a wav file and feeds the text on stdin`() = runBlocking {
        val out = tempWav()
        val launched = mutableListOf<List<String>>()
        val process = FakeProcess()
        val engine = SystemTtsEngine(
            osNameProvider = { "Linux" },
            commandAvailable = { it == "espeak-ng" },
            processStarter = { cmd ->
                launched += cmd
                // Simulate espeak-ng producing the file requested via -w.
                File(cmd[cmd.indexOf("-w") + 1]).writeBytes(ByteArray(64) { 1 })
                process
            },
        )

        val result = engine.synthesize("In the beginning", out, speechRate = 1.0f)

        assertTrue(result.isSuccess, result.exceptionOrNull()?.message)
        assertEquals(1, launched.size)
        assertEquals("espeak-ng", launched.single().first())
        assertTrue("-w" in launched.single())
        assertEquals("In the beginning", process.stdin.toString(Charsets.UTF_8))
        assertTrue(out.exists() && out.length() > 0)
    }
}
