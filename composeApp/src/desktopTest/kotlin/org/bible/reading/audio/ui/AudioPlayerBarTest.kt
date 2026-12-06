package org.bible.reading.audio.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import org.bible.reading.audio.model.AudioTrack
import org.bible.reading.audio.player.AudioBiblePlayer
import org.bible.reading.audio.player.AudioCodec
import org.bible.reading.audio.player.AudioCodecRegistry
import org.bible.reading.audio.player.AudioStreamSession
import org.bible.reading.ui.theme.AppThemeMode
import org.bible.reading.ui.theme.AppearancePreferences
import org.bible.reading.ui.theme.BibleReadingPlanTheme
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioPlayerBarTest {

    private class NoopSession(override val file: File) : AudioStreamSession {
        override var isPlaying: Boolean = false
        override var isPaused: Boolean = false
        override val durationMs: Long = 60_000L
        override val currentPositionMs: Long = 0L
        override fun play() { isPlaying = true; isPaused = false }
        override fun pause() { isPaused = true }
        override fun resume() { isPaused = false }
        override fun stop() { isPlaying = false; isPaused = false }
        override fun seekTo(positionMs: Long) {}
        override fun setVolume(volume: Float) {}
        override fun release() { stop() }
        override fun setOnCompletionListener(listener: () -> Unit) {}
        override fun setOnErrorListener(listener: (Throwable) -> Unit) {}
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun extractAllNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val sceneField = scene.javaClass.getDeclaredField("scene").apply { isAccessible = true }
        val composeScene = sceneField.get(scene)
        val mainOwnerField = composeScene.javaClass.getDeclaredField("mainOwner").apply { isAccessible = true }
        val owner = mainOwnerField.get(composeScene) ?: return emptyList()
        val getOwner = generateSequence<Class<*>>(owner.javaClass) { it.superclass }
            .mapNotNull { cls -> runCatching { cls.getDeclaredMethod("getSemanticsOwner") }.getOrNull() }
            .firstOrNull()
            ?.apply { isAccessible = true }
            ?: return emptyList()
        val semanticsOwner = getOwner.invoke(owner) as? SemanticsOwner ?: return emptyList()
        return semanticsOwner.getAllSemanticsNodes(false)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun clickFirstButtonWithText(scene: ImageComposeScene, label: String, timestampNs: Long): Long {
        var t = timestampNs + 16_000_000L
        scene.render(t)
        val nodes = extractAllNodes(scene)
        val target = nodes.firstOrNull { n ->
            n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                ?.any { it.text == label } == true &&
                n.config.contains(SemanticsActions.OnClick)
        } ?: nodes.firstOrNull { n ->
            n.config.getOrElseNullable(SemanticsProperties.Text) { null }
                ?.any { it.text == label } == true
        }
        assertNotNull(target, "Expected semantics node with text '$label'")
        val bounds = target.boundsInWindow
        val center = Offset((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
        scene.sendPointerEvent(PointerEventType.Enter, center)
        scene.sendPointerEvent(PointerEventType.Move, center)
        scene.sendPointerEvent(
            PointerEventType.Press,
            center,
            buttons = PointerButtons(isPrimaryPressed = true),
            button = PointerButton.Primary
        )
        scene.sendPointerEvent(
            PointerEventType.Release,
            center,
            buttons = PointerButtons(isPrimaryPressed = false),
            button = PointerButton.Primary
        )
        t += 16_000_000L
        scene.render(t)
        return t
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `first click on speed next and stop buttons works immediately when AudioPlayerBar appears`() {
        val tempDir = Files.createTempDirectory("audio_bar_test").toFile()
        val ext = "bartest" + UUID.randomUUID().toString().replace("-", "")
        AudioCodecRegistry.register(object : AudioCodec {
            override val name = "BAR_TEST"
            override val supportedExtensions = listOf(ext)
            override fun createSession(file: File): AudioStreamSession = NoopSession(file)
        })
        val fakeAudio = File(tempDir, "Genesis_01.$ext").apply { writeBytes(ByteArray(4)) }
        val player = AudioBiblePlayer()
        try {
            val prefs = AppearancePreferences(themeMode = AppThemeMode.DARK)
            val tracks = listOf(
                AudioTrack(file = fakeAudio, title = "Genesis 1", subtitle = "KJV"),
                AudioTrack(file = fakeAudio, title = "Genesis 2", subtitle = "KJV"),
            )

            // Guard both compositor-constrained (1190x662) and full (1190x820) canvas heights.
            for (canvasHeight in listOf(662, 820)) {
                player.playTracks(tracks, startIndex = 0)
                player.resetPlaybackSpeed()
                assertNotNull(player.currentTrack)
                val scene = ImageComposeScene(
                    width = 1190,
                    height = canvasHeight,
                    density = Density(1f),
                    coroutineContext = Dispatchers.Unconfined
                ) {
                    BibleReadingPlanTheme(
                        themeMode = prefs.themeMode,
                        fontSelection = prefs.fontSelection,
                        customColors = prefs.customColors
                    ) {
                        Column(modifier = Modifier.fillMaxSize()) {
                            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                Text("Reading Content")
                            }
                            AudioPlayerBar(player = player)
                        }
                    }
                }
                try {
                    var t = 16_000_000L
                    scene.render(t)

                    // First interaction directly on a bar button without focusing anything else first.
                    t = clickFirstButtonWithText(scene, "+", t)
                    assertEquals(1.05f, player.playbackSpeed, 0.001f)

                    // First click on Next track works immediately.
                    t = clickFirstButtonWithText(scene, "⏭", t)
                    assertEquals("Genesis 2", player.currentTrack?.title)

                    // First click on Stop dismisses the bar cleanly.
                    t = clickFirstButtonWithText(scene, "⏹", t)
                    assertNull(player.currentTrack)
                    assertTrue(t > 0L)
                } finally {
                    scene.close()
                }
            }
        } finally {
            player.release()
            tempDir.deleteRecursively()
        }
    }
}
