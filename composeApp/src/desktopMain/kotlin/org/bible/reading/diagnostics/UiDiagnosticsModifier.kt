package org.bible.reading.diagnostics

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned

/**
 * Passive diagnostics for a Compose layout node; a no-op unless [UiDiagnostics] is active.
 * Never consumes events or changes layout.
 *
 * Logs under [tag]:
 *  - `entered composition` / `left composition`
 *  - `bounds` whenever the node's bounds in the window change
 *  - `recv ...`      pointer Enter/Exit/Press/Release (Move is rate limited) seen on the
 *                    *Initial* pass, i.e. the node was hit-tested and received the event
 *  - `consumed ...`  Press/Release on the *Final* pass with whether a descendant (e.g. a
 *                    button) consumed it. A click that is `recv` but never `consumed=true`
 *                    was not handled by any child.
 */
fun Modifier.uiDiagnostics(tag: String): Modifier {
    if (!UiDiagnostics.isActive) return this
    return composed {
        val moveLimiter = remember { RateLimiter(500L) }
        val lastBounds = remember { arrayOfNulls<Rect>(1) }

        DisposableEffect(tag) {
            UiDiagnostics.event(tag, "entered composition")
            onDispose { UiDiagnostics.event(tag, "left composition") }
        }

        this
            .onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInWindow()
                if (bounds != lastBounds[0]) {
                    lastBounds[0] = bounds
                    UiDiagnostics.event(tag) { "bounds in window: $bounds" }
                }
            }
            .pointerInput(tag, "diag-initial") {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.shouldLog(moveLimiter)) {
                            UiDiagnostics.event(tag) { "recv ${event.describe()}" }
                        }
                    }
                }
            }
            .pointerInput(tag, "diag-final") {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        if (event.type == PointerEventType.Press || event.type == PointerEventType.Release) {
                            UiDiagnostics.event(tag) {
                                "consumed=${event.changes.any { it.isConsumed }} ${event.describe()}"
                            }
                        }
                    }
                }
            }
    }
}

private fun PointerEvent.shouldLog(moveLimiter: RateLimiter): Boolean = when (type) {
    PointerEventType.Move -> moveLimiter.tryAcquire()
    PointerEventType.Scroll -> false
    else -> true
}

private fun PointerEvent.describe(): String {
    val first = changes.firstOrNull()
    val pos = first?.position
    val typeName = when (type) {
        PointerEventType.Press -> "Press"
        PointerEventType.Release -> "Release"
        PointerEventType.Move -> "Move"
        PointerEventType.Enter -> "Enter"
        PointerEventType.Exit -> "Exit"
        else -> "Other($type)"
    }
    return "$typeName pos=(${pos?.x?.toInt()},${pos?.y?.toInt()}) primaryPressed=${buttons.isPrimaryPressed} pointers=${changes.size}"
}
