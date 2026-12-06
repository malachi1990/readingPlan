package org.bible.reading.audio.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.bible.reading.audio.model.AudioTrack
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guards the invariant that an [AudioBiblePlayer] never has more than one live
 * [AudioStreamSession], even when track changes arrive from several threads at once
 * (e.g. TTS finishing on a background dispatcher while an audio-Bible chapter ends or the
 * user clicks in the UI). A leaked session keeps playing with nothing referencing it, which
 * is heard as two tracks playing simultaneously.
 */
class AudioBiblePlayerConcurrencyTest {

    private class FakeSession(
        override val file: File,
        private val live: CopyOnWriteArrayList<FakeSession>,
        private val maxLive: AtomicInteger,
        private val startDelayNanos: Long,
    ) : AudioStreamSession {
        @Volatile override var isPlaying = false
        @Volatile override var isPaused = false
        override val durationMs: Long = 60_000L
        override val currentPositionMs: Long = 0L
        private var onCompletion: (() -> Unit)? = null

        override fun play() {
            // Widen the window between "session created" and "session registered as active"
            // so that unsynchronised callers reliably interleave.
            if (startDelayNanos > 0) java.util.concurrent.locks.LockSupport.parkNanos(startDelayNanos)
            isPlaying = true
            live.add(this)
            maxLive.accumulateAndGet(live.size) { a, b -> maxOf(a, b) }
        }

        override fun pause() { isPaused = true }
        override fun resume() { isPaused = false }
        override fun stop() { isPlaying = false; isPaused = false; live.remove(this) }
        override fun seekTo(positionMs: Long) {}
        override fun setVolume(volume: Float) {}
        override fun release() { stop() }
        override fun setOnCompletionListener(listener: () -> Unit) { onCompletion = listener }
        override fun setOnErrorListener(listener: (Throwable) -> Unit) {}
        fun finish() { live.remove(this); onCompletion?.invoke() }
    }

    private val live = CopyOnWriteArrayList<FakeSession>()
    private val maxLive = AtomicInteger(0)
    private val sessions = CopyOnWriteArrayList<FakeSession>()
    private var startDelayNanos = 0L
    private lateinit var dir: File
    private lateinit var scope: CoroutineScope

    // AudioCodecRegistry is a process-wide singleton; use an extension unique to this test
    // instance so codecs registered by other test instances can never claim our files.
    private val ext = "fake" + java.util.UUID.randomUUID().toString().replace("-", "")

    private val codec = object : AudioCodec {
        override val name = "FAKE"
        override val supportedExtensions = listOf(ext)
        override fun createSession(file: File): AudioStreamSession =
            FakeSession(file, live, maxLive, startDelayNanos).also { sessions.add(it) }
    }

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("player_conc").toFile().apply { deleteOnExit() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        AudioCodecRegistry.register(codec)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun track(name: String): AudioTrack {
        val f = File(dir, "$name.$ext").apply { writeText("x") }
        return AudioTrack(file = f, title = name, subtitle = "", durationMs = 60_000L)
    }

    @Test
    fun `playing a new track stops the previous session`() {
        val player = AudioBiblePlayer(scope = scope)
        player.playTrack(track("bible"))
        player.playTrack(track("tts"))
        assertEquals(1, live.size)
        assertEquals("tts", player.currentTrack?.title)
        player.release()
        assertTrue(live.isEmpty())
    }

    @Test
    fun `concurrent playTrack calls never leave more than one live session`() {
        startDelayNanos = 200_000L
        val player = AudioBiblePlayer(scope = scope)
        player.playTrack(track("bible"))

        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(200) { round ->
                val start = CountDownLatch(1)
                val done = CountDownLatch(4)
                repeat(4) { t ->
                    val tr = track("t$round-$t")
                    pool.execute {
                        start.await()
                        player.playTrack(tr)
                        done.countDown()
                    }
                }
                start.countDown()
                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertEquals(1, live.size, "round $round leaked a playing session")
            }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, maxLive.get(), "two sessions were playing at the same time")
        player.release()
        assertTrue(live.isEmpty())
    }

    @Test
    fun `track completion racing with playTrack does not leak a session`() {
        startDelayNanos = 200_000L
        val player = AudioBiblePlayer(scope = scope)
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(100) { round ->
                player.playTracks(listOf(track("a$round"), track("b$round")), 0)
                val current = sessions.last()
                val start = CountDownLatch(1)
                val done = CountDownLatch(2)
                val replacement = track("tts$round")
                pool.execute { start.await(); current.finish(); done.countDown() }
                pool.execute { start.await(); player.playTrack(replacement); done.countDown() }
                start.countDown()
                assertTrue(done.await(10, TimeUnit.SECONDS))
                // Let the completion handler (scope.launch) run.
                Thread.sleep(5)
                assertTrue(live.size <= 1, "round $round: ${live.size} sessions live")
            }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, maxLive.get().coerceAtLeast(1), "sanity")
        assertTrue(maxLive.get() <= 1, "two sessions were playing at the same time (max=${maxLive.get()})")
        player.release()
    }

    @Test
    fun `stop leaves no live session and clears the current track`() {
        val player = AudioBiblePlayer(scope = scope)
        player.playTrack(track("x"))
        player.stop()
        assertTrue(live.isEmpty())
        assertNull(player.currentTrack)
    }
}
