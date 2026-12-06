package org.bible.reading.diagnostics

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import java.awt.Button
import java.awt.Canvas
import java.awt.Frame
import java.awt.event.ComponentEvent
import java.awt.event.FocusEvent
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import java.io.File
import java.nio.file.Files
import javax.swing.JPanel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiDiagnosticsTest {

    private lateinit var dir: File

    private companion object {
        // UiDiagnostics is a process-wide singleton: the first install() wins, so its directory
        // must outlive every test (the per-test `dir` is deleted after each test).
        val installDir: File = Files.createTempDirectory("ui_diag_install").toFile().apply { deleteOnExit() }
    }

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("ui_diag").toFile().apply { deleteOnExit() }
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    // ---- DiagnosticsLog ---------------------------------------------------------------------

    @Test
    fun `log writes timestamped tagged thread-stamped lines asynchronously`() {
        val file = File(dir, "logs/diag.log")
        val log = DiagnosticsLog(file, clock = { 0L })
        log.log("awt", "MOUSE_PRESSED pos=(1,2)")
        log.log("player", "stop")
        log.close()

        val lines = file.readLines()
        assertEquals(2, lines.size)
        assertTrue(Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} \[awt] \[[^]]+] MOUSE_PRESSED pos=\(1,2\)$""").matches(lines[0]), lines[0])
        assertTrue(lines[1].contains("[player]") && lines[1].endsWith("stop"), lines[1])
    }

    @Test
    fun `log is appended across sessions and creates parent directories`() {
        val file = File(dir, "a/b/c.log")
        DiagnosticsLog(file).also { it.log("t", "one"); it.close() }
        DiagnosticsLog(file).also { it.log("t", "two"); it.close() }
        assertEquals(listOf("one", "two"), file.readLines().map { it.substringAfterLast("] ") })
    }

    @Test
    fun `oversized log is rotated to a single backup at startup`() {
        val file = File(dir, "diag.log")
        file.writeText("x".repeat(500))
        DiagnosticsLog(file, maxBytes = 100).also { it.log("t", "fresh"); it.close() }

        assertEquals("x".repeat(500), File(dir, "diag.log.1").readText())
        assertEquals(1, file.readLines().size)
        assertTrue(file.readText().contains("fresh"))
    }

    @Test
    fun `log never blocks or throws when the queue is full and reports dropped lines`() {
        val file = File(dir, "diag.log")
        val log = DiagnosticsLog(file, queueCapacity = 1)
        repeat(5_000) { log.log("t", "line $it") }
        val dropped = log.droppedCount
        log.close()
        assertTrue(dropped > 0, "tiny queue must overflow under a burst")
        assertTrue(file.readText().contains("lines dropped"))
    }

    @Test
    fun `logging after close is ignored`() {
        val file = File(dir, "diag.log")
        val log = DiagnosticsLog(file)
        log.close()
        log.log("t", "late")
        assertFalse(file.exists() && file.readText().contains("late"))
    }

    // ---- RateLimiter ------------------------------------------------------------------------

    @Test
    fun `rate limiter allows one event per interval per key`() {
        var now = 1_000L
        val limiter = RateLimiter(500L) { now }
        assertTrue(limiter.tryAcquire("a"))
        assertFalse(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("b"), "other keys are independent")
        now += 499
        assertFalse(limiter.tryAcquire("a"))
        now += 1
        assertTrue(limiter.tryAcquire("a"))
    }

    // ---- AwtEventDescriber ------------------------------------------------------------------

    private fun describer(now: () -> Long = { 0L }) =
        AwtEventDescriber(RateLimiter(500L, now)) { "focusOwner=Fake activeWindow=Fake" }

    private fun mouse(source: java.awt.Component, id: Int, x: Int = 10, y: Int = 20) =
        MouseEvent(source, id, 0L, 0, x, y, x, y, 1, false, MouseEvent.BUTTON1)

    @Test
    fun `describer logs presses with position and focus owner`() {
        val text = describer().describe(mouse(Button("b"), MouseEvent.MOUSE_PRESSED))
        assertNotNull(text)
        assertTrue(text.startsWith("MOUSE_PRESSED"), text)
        assertTrue("pos=(10,20)" in text && "button=1" in text, text)
        assertTrue("focusOwner=Fake" in text, "press/release must record who has focus: $text")
    }

    @Test
    fun `describer rate limits mouse moves per source but never presses`() {
        var now = 0L
        val d = describer { now }
        val a = Button("a")
        val b = Button("b")
        assertNotNull(d.describe(mouse(a, MouseEvent.MOUSE_MOVED)))
        assertNull(d.describe(mouse(a, MouseEvent.MOUSE_MOVED)), "second move within 500ms is dropped")
        assertNotNull(d.describe(mouse(b, MouseEvent.MOUSE_MOVED)), "first move over a new component is kept")
        repeat(3) { assertNotNull(d.describe(mouse(a, MouseEvent.MOUSE_PRESSED))) }
        now += 500
        assertNotNull(d.describe(mouse(a, MouseEvent.MOUSE_MOVED)))
    }

    @Test
    fun `describer skips mouse wheel and logs focus and window events`() {
        val d = describer()
        val c = Button("c")
        assertNull(d.describe(mouse(c, MouseEvent.MOUSE_WHEEL)))

        val focus = d.describe(FocusEvent(c, FocusEvent.FOCUS_GAINED, false, null))
        assertNotNull(focus)
        assertTrue(focus.startsWith("FOCUS_GAINED"), focus)

        val activated = d.describe(WindowEvent(Frame(), WindowEvent.WINDOW_ACTIVATED))
        assertNotNull(activated)
        assertTrue(activated.startsWith("WINDOW_ACTIVATED"), activated)
    }

    @Test
    fun `describer logs geometry for windows and canvases and skips ordinary controls`() {
        val d = describer()

        val frame = Frame().apply { setBounds(100, 200, 1200, 850) }
        val winResized = d.describe(ComponentEvent(frame, ComponentEvent.COMPONENT_RESIZED))
        assertNotNull(winResized)
        assertTrue(winResized.startsWith("COMPONENT_RESIZED"), winResized)
        assertTrue("bounds=java.awt.Rectangle[x=100,y=200,width=1200,height=850]" in winResized, winResized)
        assertTrue("insets=" in winResized && "screenPos=" in winResized, winResized)

        val canvas = Canvas().apply {
            name = "canvas0"
            setBounds(0, 0, 1190, 820)
        }
        val canvasMoved = d.describe(ComponentEvent(canvas, ComponentEvent.COMPONENT_MOVED))
        assertNotNull(canvasMoved)
        assertTrue(canvasMoved.startsWith("COMPONENT_MOVED src=Canvas(canvas0)"), canvasMoved)
        assertTrue("width=1190,height=820" in canvasMoved, canvasMoved)

        assertNull(d.describe(ComponentEvent(Button("btn"), ComponentEvent.COMPONENT_RESIZED)))
        assertNull(d.describe(ComponentEvent(JPanel(), ComponentEvent.COMPONENT_MOVED)))

        frame.add(canvas)
        val opened = d.describe(WindowEvent(frame, WindowEvent.WINDOW_OPENED))
        assertNotNull(opened)
        assertTrue(opened.startsWith("WINDOW_OPENED"), opened)
        assertTrue("canvases=[Canvas(canvas0):bounds=" in opened, opened)
    }

    @Test
    fun `formatWindowSnapshot reports window geometry insets and nested canvases`() {
        val frame = Frame().apply { setBounds(10, 20, 800, 600) }
        val canvas = Canvas().apply {
            name = "canvas0"
            setBounds(0, 0, 790, 570)
        }
        frame.add(canvas)

        val snapshot = UiDiagnostics.formatWindowSnapshot(frame, renderApi = "OPENGL", phase = "opened")
        assertTrue("phase=opened" in snapshot, snapshot)
        assertTrue("bounds=java.awt.Rectangle[x=10,y=20,width=800,height=600]" in snapshot, snapshot)
        assertTrue("insets=" in snapshot && "screenPos=hidden" in snapshot, snapshot)
        assertTrue("renderApi=OPENGL" in snapshot, snapshot)
        assertTrue("Canvas(canvas0):bounds=java.awt.Rectangle[x=0,y=0,width=790,height=570]" in snapshot, snapshot)
    }

    // ---- config -----------------------------------------------------------------------------

    @Test
    fun `diagnostics are off by default and can be enabled by property or environment`() {
        assertFalse(UiDiagnostics.isEnabledByConfig(property = null, env = null))
        assertFalse(UiDiagnostics.isEnabledByConfig(property = "false", env = null))
        assertFalse(UiDiagnostics.isEnabledByConfig(property = "FALSE", env = null))
        assertFalse(UiDiagnostics.isEnabledByConfig(property = null, env = "0"))
        assertFalse(UiDiagnostics.isEnabledByConfig(property = null, env = "false"))
        assertTrue(UiDiagnostics.isEnabledByConfig(property = "true", env = null))
        assertTrue(UiDiagnostics.isEnabledByConfig(property = "TRUE", env = null))
        assertTrue(UiDiagnostics.isEnabledByConfig(property = "1", env = null))
        assertTrue(UiDiagnostics.isEnabledByConfig(property = null, env = "1"))
        assertTrue(UiDiagnostics.isEnabledByConfig(property = null, env = "true"))
        assertFalse(UiDiagnostics.isEnabledByConfig(property = "false", env = "1"))
        assertTrue(UiDiagnostics.isEnabledByConfig(property = "true", env = "0"))
        assertTrue(UiDiagnostics.isEnabledByConfig(property = "true", env = "1"))
    }

    @Test
    fun `install does nothing when disabled`() {
        // Only meaningful if no earlier test installed the process-wide singleton.
        if (UiDiagnostics.isActive) return
        UiDiagnostics.install(dir, enabled = false)
        assertFalse(UiDiagnostics.isActive)
        UiDiagnostics.event("t", "ignored")
        assertFalse(File(dir, "logs").exists())
    }

    // ---- install + Compose modifier ---------------------------------------------------------

    private fun installedLogText(timeoutMs: Long = 5_000, ready: (String) -> Boolean): String {
        val file = UiDiagnostics.logFile ?: error("diagnostics not installed")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val text = if (file.exists()) file.readText() else ""
            if (ready(text)) return text
            Thread.sleep(50)
        }
        return if (file.exists()) file.readText() else ""
    }

    private fun installedLogText(waitFor: String, timeoutMs: Long = 5_000): String =
        installedLogText(timeoutMs) { waitFor in it }

    @Test
    fun `install writes a session header with the runtime environment`() {
        UiDiagnostics.install(installDir, enabled = true)
        assertTrue(UiDiagnostics.isActive)
        val text = installedLogText("app start")
        assertTrue("app start" in text, text)
        assertTrue("XDG_SESSION_TYPE=" in text && "java=" in text && "skiko.renderApi=" in text, text)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `compose modifier records pointer events and whether a child consumed the click`() {
        UiDiagnostics.install(installDir, enabled = true)
        val tag = "probe-" + System.nanoTime()
        var clicks by mutableStateOf(0)

        val scene = ImageComposeScene(
            width = 200,
            height = 200,
            density = Density(1f),
            coroutineContext = Dispatchers.Unconfined,
        ) {
            Box(Modifier.size(200.dp).uiDiagnostics(tag)) {
                Box(Modifier.size(100.dp).clickable { clicks++ })
            }
        }
        try {
            scene.render(16_000_000L)
            val inButton = Offset(50f, 50f)
            val outsideButton = Offset(150f, 150f)

            fun click(at: Offset) {
                scene.sendPointerEvent(PointerEventType.Move, at)
                scene.sendPointerEvent(
                    PointerEventType.Press, at,
                    buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary,
                )
                scene.sendPointerEvent(
                    PointerEventType.Release, at,
                    buttons = PointerButtons(isPrimaryPressed = false), button = PointerButton.Primary,
                )
            }
            click(inButton)
            click(outsideButton)
            scene.render(32_000_000L)
            assertEquals(1, clicks, "only the click on the button counts")

            val text = installedLogText { t -> t.lines().count { "[$tag]" in it && "consumed=" in it } >= 4 }
            val lines = text.lines().filter { "[$tag]" in it }
            val ctx = "file=${UiDiagnostics.logFile} active=${UiDiagnostics.isActive}\n" + lines.joinToString("\n")
            assertTrue(lines.any { "entered composition" in it }, ctx)
            assertTrue(lines.any { "bounds in window" in it }, ctx)
            assertTrue(lines.count { "recv Press" in it } == 2, "both presses are received:\n$ctx")
            assertTrue(lines.any { "consumed=true" in it && "Release" in it }, "button release is consumed:\n$ctx")
            assertTrue(lines.any { "consumed=false" in it && "Release" in it }, "click outside the button is not consumed:\n$ctx")
        } finally {
            scene.close()
        }
    }
}
