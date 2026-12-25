package org.bible.reading

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bible.reading.diagnostics.UiDiagnostics
import org.bible.reading.tts.KokoroManager
import org.bible.reading.tts.TtsEngineType
import org.bible.reading.ui.LinuxWindowGeometrySync
import org.bible.reading.ui.PlanState
import java.io.File

fun main() {
    // Writes ~/.bibleReadingPlan/logs/ui-diagnostics.log when enabled (-Dbrp.uiDiag=true or BRP_UI_DIAG=1)
    UiDiagnostics.install(File(System.getProperty("user.home"), ".bibleReadingPlan"))
    application {
        val planState = remember { PlanState(deferInitialLoad = true) }
        Window(
            onCloseRequest = {
                planState.shutdown()
                exitApplication()
            },
            title = "Bible Reading Plan Generator",
            state = rememberWindowState(width = 1200.dp, height = 850.dp)
        ) {
            var geometrySync by remember(window) { mutableStateOf<AutoCloseable?>(null) }
            LaunchedEffect(window) {
                UiDiagnostics.describeWindow(window, renderApi = window.renderApi.toString())
                geometrySync = LinuxWindowGeometrySync.installIfLinux(window)
            }
            LaunchedEffect(planState) {
                planState.initializeDeferredState()
                if (planState.ttsService.preferences.selectedEngine == TtsEngineType.KOKORO) {
                    withContext(Dispatchers.IO) {
                        KokoroManager.preloadNativeRuntimeOnLinux()
                    }
                }
            }
            DisposableEffect(window) {
                onDispose {
                    geometrySync?.close()
                    geometrySync = null
                }
            }
            App(state = planState)
        }
    }
}
