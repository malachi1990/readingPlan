package org.bible.reading.diagnostics

import java.awt.AWTEvent
import java.awt.Canvas
import java.awt.Component
import java.awt.Container
import java.awt.EventQueue
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.ComponentEvent
import java.awt.event.FocusEvent
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Lightweight, opt-in diagnostics for UI interaction problems that only show up in the real
 * packaged app (e.g. the audio player bar ignoring clicks/hover the first time it appears).
 *
 * Everything is written to `<appDir>/logs/ui-diagnostics.log` (rotated at ~2 MB, one backup,
 * `ui-diagnostics.log.1`). Writing is done on a background thread, and noisy events (mouse
 * moves) are rate limited, so overhead is negligible.
 *
 * The log is designed to answer "where did the click get lost?" by recording the same pointer
 * event at every layer:
 *  1. `awt`   - the OS/AWT delivered a mouse event to a component (and who owns keyboard focus)
 *  2. `root`  - Compose's root received the pointer event
 *  3. `audio-bar` (`recv`/`consumed`) - the player bar received it / a child button consumed it
 *  4. `player`/`tts` - the action actually reached the player / TTS service
 *
 * It also records EDT stalls (with the EDT stack when blocked), window focus/activation/geometry
 * events, uncaught exceptions and the runtime environment (display server, render API).
 *
 * Disabled by default. Enable with `-Dbrp.uiDiag=true` or the environment variable `BRP_UI_DIAG=1` (or `true`).
 * Before [install] is called every call here is a no-op, so unit tests never write files.
 */
object UiDiagnostics {
    const val LOG_FILE_NAME = "ui-diagnostics.log"

    @Volatile
    private var log: DiagnosticsLog? = null

    /** True once [install] has enabled logging. */
    val isActive: Boolean get() = log != null

    @Volatile
    private var logFileRef: File? = null

    /** The active log file, or null when diagnostics are not installed. */
    val logFile: File? get() = logFileRef

    fun event(tag: String, message: String) {
        log?.log(tag, message)
    }

    fun event(tag: String, message: () -> String) {
        val l = log ?: return
        l.log(tag, message())
    }

    /** Whether diagnostics should run according to system property / environment (off by default). */
    fun isEnabledByConfig(
        property: String? = System.getProperty("brp.uiDiag"),
        env: String? = System.getenv("BRP_UI_DIAG"),
    ): Boolean {
        if (!property.isNullOrBlank()) {
            return property.equals("true", ignoreCase = true) || property == "1"
        }
        return env == "1" || env.equals("true", ignoreCase = true)
    }

    @Synchronized
    fun install(appDir: File, enabled: Boolean = isEnabledByConfig()) {
        if (!enabled || log != null) return
        val file = File(File(appDir, "logs"), LOG_FILE_NAME)
        val newLog = try {
            DiagnosticsLog(file)
        } catch (_: Exception) {
            return
        }
        log = newLog
        logFileRef = file

        logSessionHeader()
        installAwtListener()
        installUncaughtExceptionLogging()
        startEdtWatchdog()
        Runtime.getRuntime().addShutdownHook(Thread({
            newLog.log("session", "shutdown")
            newLog.close()
        }, "ui-diagnostics-shutdown"))
    }

    /**
     * Logs size/focus/render API/canvas geometry of [window]. If called before [window] is
     * showing, also logs again once `WINDOW_OPENED` fires so post-placement bounds are captured.
     */
    fun describeWindow(window: Window, renderApi: String? = null) {
        if (!isActive) return
        event("window") { formatWindowSnapshot(window, renderApi, phase = "init") }
        if (!window.isShowing) {
            window.addWindowListener(object : WindowAdapter() {
                override fun windowOpened(e: WindowEvent) {
                    window.removeWindowListener(this)
                    event("window") { formatWindowSnapshot(window, renderApi, phase = "opened") }
                }
            })
        }
    }

    internal fun formatWindowSnapshot(window: Window, renderApi: String? = null, phase: String? = null): String {
        val canvases = collectCanvases(window).joinToString("; ") { c ->
            "${componentName(c)}:bounds=${c.bounds},screenPos=${safeLocationOnScreen(c)},showing=${c.isShowing}"
        }
        val phasePrefix = if (phase != null) "phase=$phase " else ""
        return "${phasePrefix}bounds=${window.bounds} insets=${window.insets} " +
            "screenPos=${safeLocationOnScreen(window)} gcBounds=${window.graphicsConfiguration?.bounds} " +
            "isShowing=${window.isShowing} isFocused=${window.isFocused} " +
            "isActive=${window.isActive} renderApi=${renderApi ?: "n/a"} ${focusSnapshot()}" +
            if (canvases.isNotEmpty()) " canvases=[$canvases]" else ""
    }

    private fun collectCanvases(root: Container): List<Canvas> {
        val result = ArrayList<Canvas>()
        fun walk(c: Container) {
            for (child in c.components) {
                if (child is Canvas) result.add(child)
                if (child is Container) walk(child)
            }
        }
        walk(root)
        return result
    }

    // ---------------------------------------------------------------------------------------

    private fun logSessionHeader() {
        event("session") { "================ app start ================" }
        event("session") {
            "java=${System.getProperty("java.version")} vm=${System.getProperty("java.vm.name")} " +
                "os=${System.getProperty("os.name")} ${System.getProperty("os.version")}"
        }
        event("session") {
            "XDG_SESSION_TYPE=${System.getenv("XDG_SESSION_TYPE")} DISPLAY=${System.getenv("DISPLAY")} " +
                "WAYLAND_DISPLAY=${System.getenv("WAYLAND_DISPLAY")} " +
                "XDG_CURRENT_DESKTOP=${System.getenv("XDG_CURRENT_DESKTOP")}"
        }
        event("session") {
            "skiko.renderApi=${System.getProperty("skiko.renderApi")} " +
                "skiko.library.path=${System.getProperty("skiko.library.path")} " +
                "compose.swing.globals=${System.getProperty("compose.application.configure.swing.globals")} " +
                "sun.java2d.uiScale=${System.getProperty("sun.java2d.uiScale")} " +
                "GDK_SCALE=${System.getenv("GDK_SCALE")}"
        }
    }

    private fun installAwtListener() {
        val describer = AwtEventDescriber(
            moveLimiter = RateLimiter(500L),
            focusInfo = ::focusSnapshot,
        )
        val mask = AWTEvent.MOUSE_EVENT_MASK or
            AWTEvent.MOUSE_MOTION_EVENT_MASK or
            AWTEvent.FOCUS_EVENT_MASK or
            AWTEvent.WINDOW_EVENT_MASK or
            AWTEvent.WINDOW_FOCUS_EVENT_MASK or
            AWTEvent.COMPONENT_EVENT_MASK
        try {
            Toolkit.getDefaultToolkit().addAWTEventListener({ e ->
                describer.describe(e)?.let { event("awt", it) }
            }, mask)
        } catch (t: Throwable) {
            event("session") { "could not install AWT event listener: $t" }
        }
    }

    private fun installUncaughtExceptionLogging() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            event("error") {
                "uncaught in ${thread.name}: ${throwable.stackTraceToString().take(4000)}"
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun startEdtWatchdog() {
        thread(isDaemon = true, name = "ui-diagnostics-edt-watchdog") {
            var beats = 0
            while (true) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    return@thread
                }
                val startNanos = System.nanoTime()
                val latch = CountDownLatch(1)
                try {
                    EventQueue.invokeLater { latch.countDown() }
                } catch (_: Throwable) {
                    return@thread
                }
                var warned = false
                while (!latch.await(1, TimeUnit.SECONDS)) {
                    if (!warned) {
                        warned = true
                        event("edt") { "EDT BLOCKED >1s. Stack:\n${edtStack()}" }
                    }
                }
                val latencyMs = (System.nanoTime() - startNanos) / 1_000_000
                if (warned || latencyMs > EDT_LATENCY_WARN_MS) {
                    event("edt") { "EDT latency ${latencyMs}ms" }
                }
                beats++
                if (beats % HEARTBEAT_EVERY == 0) {
                    event("heartbeat") { "alive ${focusSnapshot()}" }
                }
            }
        }
    }

    private fun edtStack(): String {
        val entry = Thread.getAllStackTraces().entries
            .firstOrNull { it.key.name.startsWith("AWT-EventQueue") }
            ?: return "(EDT thread not found)"
        return entry.value.take(30).joinToString("\n") { "    at $it" }
    }

    private fun focusSnapshot(): String = try {
        val fm = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        "focusOwner=${componentName(fm.focusOwner)} activeWindow=${componentName(fm.activeWindow)}"
    } catch (_: Throwable) {
        "focus=n/a"
    }

    private const val EDT_LATENCY_WARN_MS = 150L
    private const val HEARTBEAT_EVERY = 60
}

internal fun componentName(any: Any?): String {
    if (any == null) return "null"
    val cls = any.javaClass
    val simple = cls.simpleName
    val name = if (simple.isNotEmpty()) simple else cls.name.substringAfterLast('.')
    return if (any is Component && any.name != null && any.name.isNotBlank()) "$name(${any.name})" else name
}

internal fun safeLocationOnScreen(c: Component): String = try {
    if (!c.isShowing) "hidden"
    else c.locationOnScreen.let { "(${it.x},${it.y})" }
} catch (_: Throwable) {
    "n/a"
}

/** Allows an action for a key at most once per [minIntervalMs]. Thread-safe. */
internal class RateLimiter(
    private val minIntervalMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val last = HashMap<Any, Long>()

    @Synchronized
    fun tryAcquire(key: Any = Unit): Boolean {
        val now = clock()
        val previous = last[key]
        return if (previous == null || now - previous >= minIntervalMs) {
            last[key] = now
            true
        } else {
            false
        }
    }
}

/**
 * Turns AWT events into single-line log text, or null when the event should be skipped
 * (wheel events, internal lightweight component resizes, and mouse moves that are rate limited
 * per source component).
 */
internal class AwtEventDescriber(
    private val moveLimiter: RateLimiter,
    private val focusInfo: () -> String,
) {
    fun describe(event: AWTEvent): String? = when (event) {
        is MouseEvent -> describeMouse(event)
        is FocusEvent -> {
            val kind = if (event.id == FocusEvent.FOCUS_GAINED) "FOCUS_GAINED" else "FOCUS_LOST"
            "$kind src=${componentName(event.source)} opposite=${componentName(event.oppositeComponent)} " +
                "temporary=${event.isTemporary} cause=${event.cause}"
        }
        is WindowEvent -> describeWindow(event)
        is ComponentEvent -> describeComponent(event)
        else -> null
    }

    private fun describeMouse(e: MouseEvent): String? {
        val name = mouseEventName(e.id) ?: return null
        val isMove = e.id == MouseEvent.MOUSE_MOVED || e.id == MouseEvent.MOUSE_DRAGGED
        if (isMove && !moveLimiter.tryAcquire(componentName(e.source))) return null
        val base = "$name src=${componentName(e.source)} pos=(${e.x},${e.y}) screen=(${e.xOnScreen},${e.yOnScreen}) " +
            "button=${e.button} clicks=${e.clickCount} modsEx=${e.modifiersEx}"
        return if (isMove) base else "$base ${focusInfo()}"
    }

    private fun describeWindow(e: WindowEvent): String {
        val name = windowEventName(e.id)
        val w = e.window
        return if (e.id == WindowEvent.WINDOW_OPENED || e.id == WindowEvent.WINDOW_STATE_CHANGED) {
            "$name src=${componentName(e.source)} ${UiDiagnostics.formatWindowSnapshot(w)}"
        } else {
            "$name src=${componentName(e.source)}"
        }
    }

    private fun describeComponent(e: ComponentEvent): String? {
        val name = componentEventName(e.id) ?: return null
        val c = e.component ?: return null
        val srcName = componentName(c)
        val isTrackedSurface = c is Window || c is Canvas || srcName.contains("SkiaLayer")
        if (!isTrackedSurface) return null
        val extras = if (c is Window) {
            " insets=${c.insets} gcBounds=${c.graphicsConfiguration?.bounds}"
        } else {
            ""
        }
        return "$name src=$srcName bounds=${c.bounds} screenPos=${safeLocationOnScreen(c)} showing=${c.isShowing}$extras"
    }

    private fun mouseEventName(id: Int): String? = when (id) {
        MouseEvent.MOUSE_PRESSED -> "MOUSE_PRESSED"
        MouseEvent.MOUSE_RELEASED -> "MOUSE_RELEASED"
        MouseEvent.MOUSE_CLICKED -> "MOUSE_CLICKED"
        MouseEvent.MOUSE_ENTERED -> "MOUSE_ENTERED"
        MouseEvent.MOUSE_EXITED -> "MOUSE_EXITED"
        MouseEvent.MOUSE_MOVED -> "MOUSE_MOVED"
        MouseEvent.MOUSE_DRAGGED -> "MOUSE_DRAGGED"
        else -> null // wheel etc. are too noisy to be useful
    }

    private fun windowEventName(id: Int): String = when (id) {
        WindowEvent.WINDOW_OPENED -> "WINDOW_OPENED"
        WindowEvent.WINDOW_CLOSING -> "WINDOW_CLOSING"
        WindowEvent.WINDOW_CLOSED -> "WINDOW_CLOSED"
        WindowEvent.WINDOW_ICONIFIED -> "WINDOW_ICONIFIED"
        WindowEvent.WINDOW_DEICONIFIED -> "WINDOW_DEICONIFIED"
        WindowEvent.WINDOW_ACTIVATED -> "WINDOW_ACTIVATED"
        WindowEvent.WINDOW_DEACTIVATED -> "WINDOW_DEACTIVATED"
        WindowEvent.WINDOW_GAINED_FOCUS -> "WINDOW_GAINED_FOCUS"
        WindowEvent.WINDOW_LOST_FOCUS -> "WINDOW_LOST_FOCUS"
        WindowEvent.WINDOW_STATE_CHANGED -> "WINDOW_STATE_CHANGED"
        else -> "WINDOW_EVENT($id)"
    }

    private fun componentEventName(id: Int): String? = when (id) {
        ComponentEvent.COMPONENT_RESIZED -> "COMPONENT_RESIZED"
        ComponentEvent.COMPONENT_MOVED -> "COMPONENT_MOVED"
        ComponentEvent.COMPONENT_SHOWN -> "COMPONENT_SHOWN"
        ComponentEvent.COMPONENT_HIDDEN -> "COMPONENT_HIDDEN"
        else -> null
    }
}

/**
 * Asynchronous, size-bounded line logger. [log] never blocks the caller: lines are queued and a
 * daemon thread appends them to [file]. If the queue is full the line is dropped and counted.
 */
internal class DiagnosticsLog(
    private val file: File,
    private val maxBytes: Long = 2_000_000L,
    private val clock: () -> Long = System::currentTimeMillis,
    queueCapacity: Int = 10_000,
) : AutoCloseable {
    private val queue = LinkedBlockingQueue<String>(queueCapacity)
    private val dropped = AtomicInteger(0)

    @Volatile
    private var closed = false

    val droppedCount: Int get() = dropped.get()

    private val writerThread: Thread

    init {
        file.parentFile?.mkdirs()
        rotateIfNeeded()
        writerThread = thread(isDaemon = true, name = "ui-diagnostics-writer") { writeLoop() }
    }

    fun log(tag: String, message: String) {
        if (closed) return
        val line = "${TIME_FORMAT.format(Instant.ofEpochMilli(clock()))} [$tag] [${Thread.currentThread().name}] $message"
        if (!queue.offer(line)) dropped.incrementAndGet()
    }

    /** Flushes everything queued so far and stops the writer thread. */
    override fun close() {
        if (closed) return
        closed = true
        writerThread.join(3000)
    }

    private fun rotateIfNeeded() {
        if (file.exists() && file.length() > maxBytes) {
            val backup = File(file.parentFile, file.name + ".1")
            backup.delete()
            file.renameTo(backup)
        }
    }

    private fun writeLoop() {
        try {
            BufferedWriter(FileWriter(file, true)).use { writer ->
                val batch = ArrayList<String>()
                while (true) {
                    val first = queue.poll(200, TimeUnit.MILLISECONDS)
                    if (first != null) {
                        batch.add(first)
                        queue.drainTo(batch, 500)
                    }
                    if (batch.isNotEmpty()) {
                        for (line in batch) {
                            writer.write(line)
                            writer.newLine()
                        }
                        writer.flush()
                        batch.clear()
                    }
                    if (closed && queue.isEmpty()) break
                }
                val lost = dropped.get()
                if (lost > 0) {
                    writer.write("${TIME_FORMAT.format(Instant.ofEpochMilli(clock()))} [diagnostics] $lost lines dropped (queue full)")
                    writer.newLine()
                }
            }
        } catch (_: Exception) {
            // Diagnostics must never affect the app.
        }
    }

    private companion object {
        val TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    }
}
