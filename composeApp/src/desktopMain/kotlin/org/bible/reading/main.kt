package org.bible.reading

import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import org.bible.reading.ui.PlanState

fun main() = application {
    val planState = remember { PlanState() }
    Window(
        onCloseRequest = {
            planState.shutdown()
            exitApplication()
        },
        title = "Bible Reading Plan Generator",
        state = rememberWindowState(width = 1200.dp, height = 850.dp)
    ) {
        App(state = planState)
    }
}
