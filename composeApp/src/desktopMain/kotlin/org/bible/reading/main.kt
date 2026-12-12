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
import org.bible.reading.diagnostics.UiDiagnostics
import org.bible.reading.tts.KokoroManager
import org.bible.reading.ui.LinuxWindowGeometrySync
import org.bible.reading.ui.PlanState
import java.io.File

fun main() {
    // Writes ~/.bibleReadingPlan/logs/ui-diagnostics.log when enabled (-Dbrp.uiDiag=true or BRP_UI_DIAG=1)
    KokoroManager.preloadNativeRuntimeOnLinux()
    UiDiagnostics.install(File(System.getProperty("user.home"), ".bibleReadingPlan"))
    application {
        val planState = remember { PlanState() }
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
