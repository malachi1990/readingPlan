package org.bible.reading.tts.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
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
import org.bible.reading.App
import org.bible.reading.audio.service.AudioBibleService
import org.bible.reading.tts.TtsService
import org.bible.reading.ui.PlanState
import org.bible.reading.ui.theme.AppThemeMode
import org.bible.reading.ui.theme.AppearancePreferences
import org.bible.reading.ui.theme.BibleReadingPlanTheme
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TtsSettingsDialogUiTest {

    @OptIn(ExperimentalComposeUiApi::class)
    private fun extractAllNodes(scene: ImageComposeScene): List<SemanticsNode> {
        val sceneField = scene.javaClass.getDeclaredField("scene").apply { isAccessible = true }
        val composeScene = sceneField.get(scene)
        val mainOwnerField = composeScene.javaClass.getDeclaredField("mainOwner").apply { isAccessible = true }
        val layersField = composeScene.javaClass.getDeclaredField("layers").apply { isAccessible = true }

        fun extractSemanticsOwner(rootNodeOwner: Any): SemanticsOwner? {
            val method = generateSequence<Class<*>>(rootNodeOwner.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredMethod("getSemanticsOwner") }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
            return method?.invoke(rootNodeOwner) as? SemanticsOwner
        }

        val owners = mutableListOf<SemanticsOwner>()
        mainOwnerField.get(composeScene)?.let { extractSemanticsOwner(it) }?.let { owners.add(it) }
        val layers = (layersField.get(composeScene) as? Iterable<*>) ?: emptyList<Any>()
        for (layer in layers) {
            if (layer == null) continue
            val ownerField = generateSequence<Class<*>>(layer.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredField("owner") }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
            val layerOwner = ownerField?.get(layer) ?: continue
            extractSemanticsOwner(layerOwner)?.let { owners.add(it) }
        }
        return owners.flatMap { it.getAllSemanticsNodes(false) }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun clickNodeWithText(scene: ImageComposeScene, label: String, timestampNs: Long): Long {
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
        assertTrue(target != null, "Expected semantics node with text '$label'")
        val bounds = target!!.boundsInWindow
        val center = Offset((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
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
    fun testDoneButtonDismissesTtsSettingsDialogAcrossAllTabsAndAppliesAudioDraft() {
        val tempDir = Files.createTempDirectory("tts_dialog_isolated_test").toFile()
        try {
            val ttsService = TtsService(tempDir)
            val audioService = AudioBibleService(tempDir)
            var isOpen by mutableStateOf(true)
            var prefs by mutableStateOf(AppearancePreferences(themeMode = AppThemeMode.CUSTOM))
            var initialTab by mutableStateOf(0)
            var dismissCount = 0

            val scene = ImageComposeScene(
                width = 1200,
                height = 850,
                density = Density(1f),
                coroutineContext = Dispatchers.Unconfined
            ) {
                BibleReadingPlanTheme(
                    themeMode = prefs.themeMode,
                    fontSelection = prefs.fontSelection,
                    customColors = prefs.customColors
                ) {
                    if (isOpen) {
                        TtsSettingsDialog(
                            ttsService = ttsService,
                            player = audioService.player,
                            audioService = audioService,
                            appearancePreferences = prefs,
                            onThemeModeChange = { prefs = prefs.copy(themeMode = it) },
                            onFontSelectionChange = { prefs = prefs.copy(fontSelection = it) },
                            onCustomThemeColorsChange = { colors, _ -> prefs = prefs.copy(customColors = colors) },
                            onResetAppearance = { prefs = AppearancePreferences() },
                            initialTab = initialTab,
                            onDismiss = {
                                dismissCount++
                                isOpen = false
                            }
                        )
                    }
                }
            }

            try {
                var t = 16_000_000L
                for (tab in 0..3) {
                    initialTab = tab
                    isOpen = true
                    t += 16_000_000L
                    scene.render(t)
                    assertTrue(isOpen, "Dialog should be open on tab $tab")

                    t = clickNodeWithText(scene, "Done", t)
                    assertFalse(isOpen, "Clicking Done on tab $tab should dismiss TtsSettingsDialog")
                }
                assertEquals(4, dismissCount)
            } finally {
                audioService.player.stop()
                scene.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testAppSettingsButtonAndDoneButtonDismissSettingsModal() {
        val tempDir = Files.createTempDirectory("tts_app_dialog_test").toFile()
        try {
            val state = PlanState(planStorageDir = tempDir)
            val scene = ImageComposeScene(
                width = 1200,
                height = 850,
                density = Density(1f),
                coroutineContext = Dispatchers.Unconfined
            ) {
                App(state)
            }

            try {
                var t = 16_000_000L
                t = clickNodeWithText(scene, "Settings", t)
                assertTrue(state.showTtsSettingsDialog, "Clicking Settings should open modal")

                t = clickNodeWithText(scene, "Text to Speech", t)
                t = clickNodeWithText(scene, "Done", t)
                assertFalse(
                    state.showTtsSettingsDialog || state.showAudioSettingsDialog,
                    "Clicking Done after switching to Text to Speech should dismiss Settings modal"
                )
            } finally {
                state.audioService.player.stop()
                scene.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testPiperAndKokoroVoiceSelectionInScrollableListKeepsTestButtonAccessible() {
        val tempDir = Files.createTempDirectory("tts_voice_picker_ui_test").toFile()
        try {
            val ttsService = TtsService(tempDir, autoDownloadKokoroOnSelect = false)
            val audioService = AudioBibleService(tempDir)
            val scene = ImageComposeScene(
                width = 1200,
                height = 850,
                density = Density(1f),
                coroutineContext = Dispatchers.Unconfined
            ) {
                val prefs = AppearancePreferences(themeMode = AppThemeMode.CUSTOM)
                BibleReadingPlanTheme(
                    themeMode = prefs.themeMode,
                    fontSelection = prefs.fontSelection,
                    customColors = prefs.customColors
                ) {
                    TtsSettingsDialog(
                        ttsService = ttsService,
                        player = audioService.player,
                        audioService = audioService,
                        initialTab = 0,
                        onDismiss = {}
                    )
                }
            }

            try {
                var t = 16_000_000L
                scene.render(t)

                // Default Piper engine shows full v1.0.0 catalog and accessible Test button
                var nodes = extractAllNodes(scene)
                assertTrue(
                    nodes.any {
                        it.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { s -> s.text.contains("Voice Selection (142)") } == true
                    },
                    "Piper should show all 142 default voices"
                )
                assertTrue(
                    nodes.any {
                        it.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { s -> s.text == "▶ Test" } == true
                    },
                    "Test button should be visible for Piper"
                )

                // Filter to UK Piper voices and select Cori High (UK)
                t = clickNodeWithText(scene, "UK (11)", t)
                t = clickNodeWithText(scene, "Cori High (UK)", t)
                assertEquals("en_GB-cori-high", ttsService.preferences.selectedVoiceId)

                // Test button remains accessible right above the list and tests selected voice
                t = clickNodeWithText(scene, "▶ Test", t)
                val deadline = System.currentTimeMillis() + 1_000L
                while (ttsService.currentReadingTitle == null && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10)
                }
                assertEquals("Sample: Cori High (UK)", ttsService.currentReadingTitle)
                ttsService.stopReading(audioService.player)

                // Switch to Kokoro and confirm full voice catalog + UK selection + Test button
                t = clickNodeWithText(scene, "Kokoro-82M TTS", t)
                nodes = extractAllNodes(scene)
                assertTrue(
                    nodes.any {
                        it.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { s -> s.text.contains("Voice Selection (54)") } == true
                    },
                    "Kokoro should show all 54 default voices"
                )
                assertTrue(
                    nodes.any {
                        it.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { s -> s.text == "▶ Test" } == true
                    },
                    "Test button should remain visible for Kokoro"
                )

                t = clickNodeWithText(scene, "UK (8)", t)
                t = clickNodeWithText(scene, "Emma (UK)", t)
                assertEquals("bf_emma", ttsService.preferences.selectedVoiceId)

                t = clickNodeWithText(scene, "▶ Test", t)
                val kokoroDeadline = System.currentTimeMillis() + 1_000L
                while (ttsService.currentReadingTitle != "Sample: Emma (UK)" && System.currentTimeMillis() < kokoroDeadline) {
                    Thread.sleep(10)
                }
                assertEquals("Sample: Emma (UK)", ttsService.currentReadingTitle)
                ttsService.stopReading(audioService.player)
            } finally {
                ttsService.release()
                audioService.player.stop()
                scene.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun testAdvancedTabAndZeroConfigKokoroUi() {
        val tempDir = Files.createTempDirectory("tts_advanced_tab_ui_test").toFile()
        try {
            val ttsService = TtsService(tempDir, autoDownloadKokoroOnSelect = false)
            val audioService = AudioBibleService(tempDir)
            val scene = ImageComposeScene(
                width = 1200,
                height = 850,
                density = Density(1f),
                coroutineContext = Dispatchers.Unconfined
            ) {
                val prefs = AppearancePreferences(themeMode = AppThemeMode.CUSTOM)
                BibleReadingPlanTheme(
                    themeMode = prefs.themeMode,
                    fontSelection = prefs.fontSelection,
                    customColors = prefs.customColors
                ) {
                    TtsSettingsDialog(
                        ttsService = ttsService,
                        player = audioService.player,
                        audioService = audioService,
                        initialTab = 0,
                        onDismiss = {}
                    )
                }
            }

            try {
                var t = 16_000_000L
                scene.render(t)

                // Switch to Kokoro and verify zero-config wording + 1-click download actions
                t = clickNodeWithText(scene, "Kokoro-82M TTS", t)
                var nodes = extractAllNodes(scene)
                assertTrue(
                    nodes.any {
                        it.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { s -> s.text == "Kokoro: Auto-downloadable" } == true
                    },
                    "Kokoro header status should indicate auto-downloadable"
                )
                assertTrue(
                    nodes.any {
                        it.config.getOrElseNullable(SemanticsProperties.Text) { null }
                            ?.any { s -> s.text == "📥 Download" } == true
                    },
                    "Kokoro should expose 1-click download button"
                )

                // Switch to Advanced tab and confirm download directory & source sections render
                t = clickNodeWithText(scene, "Advanced", t)
                nodes = extractAllNodes(scene)
                val texts = nodes.flatMap { n ->
                    n.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text }.orEmpty()
                }
                assertTrue(texts.any { it == "Download Target Directory" }, "Missing Download Target Directory card")
                assertTrue(texts.any { it == "Piper Download Sources" }, "Missing Piper Download Sources card")
                assertTrue(texts.any { it == "Kokoro Download Sources" }, "Missing Kokoro Download Sources card")

                // Verify Reset All Defaults clears custom advanced settings
                ttsService.setCustomDownloadDir(tempDir.resolve("custom").absolutePath)
                ttsService.setKokoroModelUrl("https://mirror.example.com/kokoro.onnx")
                t += 16_000_000L
                scene.render(t)
                t = clickNodeWithText(scene, "Reset All Defaults", t)
                assertEquals("", ttsService.preferences.customDownloadDir)
                assertEquals("", ttsService.preferences.kokoroModelUrl)

                // Scroll down to verify the Local File Overrides card below the fold
                val scrollCenter = Offset(600f, 450f)
                repeat(10) {
                    scene.sendPointerEvent(PointerEventType.Scroll, scrollCenter, scrollDelta = Offset(0f, 6f))
                    t += 16_000_000L
                    scene.render(t)
                }
                val scrolledTexts = extractAllNodes(scene).flatMap { n ->
                    n.config.getOrElseNullable(SemanticsProperties.Text) { null }?.map { it.text }.orEmpty()
                }
                assertTrue(
                    scrolledTexts.any { it == "Kokoro Local File Overrides (Optional)" },
                    "Missing Local Overrides card after scrolling"
                )
            } finally {
                ttsService.release()
                audioService.player.stop()
                scene.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
