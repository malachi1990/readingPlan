package org.bible.reading.ui

import org.bible.reading.diagnostics.UiDiagnostics
import java.awt.Frame
import java.awt.Rectangle
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.Timer

/**
 * Abstraction over AWT [Window] operations so [LinuxWindowGeometrySync] can be unit tested
 * deterministically without opening native OS windows.
 */
internal interface WindowGeometryTarget {
    val bounds: Rectangle
    val isShowing: Boolean
    val isDisplayable: Boolean
    val isFloatingState: Boolean
    fun setSize(width: Int, height: Int)
    fun addOpenedListener(onOpened: () -> Unit): () -> Unit
    fun addBoundsChangeListener(onMoved: () -> Unit, onResized: () -> Unit): () -> Unit
}

internal fun interface SyncTaskHandle {
    fun cancel()
}

internal fun interface SyncScheduler {
    fun schedule(delayMs: Int, action: () -> Unit): SyncTaskHandle
}

internal class AwtWindowGeometryTarget(
    private val window: Window,
) : WindowGeometryTarget {
    override val bounds: Rectangle
        get() = Rectangle(window.bounds)

    override val isShowing: Boolean
        get() = window.isShowing

    override val isDisplayable: Boolean
        get() = window.isDisplayable

    override val isFloatingState: Boolean
        get() {
            val frame = window as? Frame ?: return true
            val state = frame.extendedState
            return (state and Frame.ICONIFIED) == 0 && (state and Frame.MAXIMIZED_BOTH) == 0
        }

    override fun setSize(width: Int, height: Int) {
        window.setSize(width, height)
    }

    override fun addOpenedListener(onOpened: () -> Unit): () -> Unit {
        val listener = object : WindowAdapter() {
            override fun windowOpened(e: WindowEvent) {
                onOpened()
            }
        }
        window.addWindowListener(listener)
        return { window.removeWindowListener(listener) }
    }

    override fun addBoundsChangeListener(onMoved: () -> Unit, onResized: () -> Unit): () -> Unit {
        val listener = object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent) {
                onMoved()
            }

            override fun componentResized(e: ComponentEvent) {
                onResized()
            }
        }
        window.addComponentListener(listener)
        return { window.removeComponentListener(listener) }
    }
}

internal object SwingSyncScheduler : SyncScheduler {
    override fun schedule(delayMs: Int, action: () -> Unit): SyncTaskHandle {
        val timer = Timer(delayMs) { action() }.apply {
            isRepeats = false
            start()
        }
        return SyncTaskHandle { timer.stop() }
    }
}

/**
 * Guards against a Linux XWayland/compositor map-time race where the window manager (e.g. COSMIC)
 * places/constrains a newly mapped window on screen, but AWT never processes the initial
 * `ConfigureNotify`. When that happens, AWT/Compose keeps laying out bottom controls (such as
 * `AudioPlayerBar`) outside the compositor's active input region until the user manually moves or
 * resizes the window.
 *
 * Pre-show bounds are tracked up until the window becomes visible (because Compose Desktop's
 * `UpdateEffect` applies `setSizeSafely` / `setPositionSafely` after first composition, when the
 * window is still `[0,0,0,0]`). Once opened, if no compositor move/resize changes bounds away
 * from those pre-show bounds shortly after `WINDOW_OPENED`, a 1 px size nudge
 * (`setSize(w, h + 1)`) forces X11/XWayland to exchange a fresh configure round-trip. If the
 * compositor responds with its own constrained size, that size is preserved; otherwise the
 * original height is restored once settled.
 */
internal class LinuxWindowGeometrySync internal constructor(
    private val target: WindowGeometryTarget,
    private val scheduler: SyncScheduler = SwingSyncScheduler,
    private val settleDelayMs: Int = DEFAULT_SETTLE_DELAY_MS,
    private val restoreDelayMs: Int = DEFAULT_RESTORE_DELAY_MS,
) : AutoCloseable {

    private enum class Phase {
        WAITING_OPEN,
        SETTLING,
        AWAITING_NUDGE_SETTLE,
        DONE,
        CLOSED,
    }

    private var preShowBounds: Rectangle = Rectangle(target.bounds)
    private var phase: Phase = Phase.WAITING_OPEN
    private var wmConfiguredWhileShowing: Boolean = false
    private var pendingTask: SyncTaskHandle? = null

    private var removeOpenedListener: (() -> Unit)? = null
    private var removeBoundsListener: (() -> Unit)? = null

    init {
        removeBoundsListener = target.addBoundsChangeListener(
            onMoved = ::onBoundsChanged,
            onResized = ::onBoundsChanged,
        )
        if (target.isShowing) {
            onWindowOpened()
        } else {
            removeOpenedListener = target.addOpenedListener(::onWindowOpened)
        }
    }

    private fun onBoundsChanged() {
        val currentBounds = target.bounds
        if (phase == Phase.WAITING_OPEN && !target.isShowing) {
            // Compose's UpdateEffect applies initial size/position while showing == false.
            preShowBounds = Rectangle(currentBounds)
            return
        }
        if ((phase == Phase.WAITING_OPEN || phase == Phase.SETTLING) && target.isShowing) {
            if (currentBounds != preShowBounds) {
                wmConfiguredWhileShowing = true
                if (phase == Phase.SETTLING) {
                    finishSkipped("compositor configured bounds=$currentBounds preShow=$preShowBounds")
                }
            }
        }
    }

    private fun onWindowOpened() {
        removeOpenedListener?.invoke()
        removeOpenedListener = null
        if (phase != Phase.WAITING_OPEN) return

        val openedBounds = target.bounds
        if (wmConfiguredWhileShowing || openedBounds != preShowBounds) {
            finishSkipped("already configured at open bounds=$openedBounds preShow=$preShowBounds")
            return
        }

        phase = Phase.SETTLING
        pendingTask = scheduler.schedule(settleDelayMs) {
            onSettleTimeout()
        }
    }

    private fun onSettleTimeout() {
        pendingTask = null
        if (phase != Phase.SETTLING) return

        val currentBounds = target.bounds
        if (wmConfiguredWhileShowing || currentBounds != preShowBounds) {
            finishSkipped("configured during settle bounds=$currentBounds preShow=$preShowBounds")
            return
        }
        if (!target.isDisplayable || !target.isShowing || !target.isFloatingState) {
            finishSkipped("window not eligible showing=${target.isShowing} floating=${target.isFloatingState}")
            return
        }

        val origWidth = currentBounds.width
        val origHeight = currentBounds.height
        if (origWidth <= 0 || origHeight <= 0) {
            finishSkipped("non-positive bounds=$currentBounds")
            return
        }

        val nudgedHeight = origHeight + 1
        UiDiagnostics.event("window") {
            "geometry-sync nudging size (${origWidth}x$origHeight -> ${origWidth}x$nudgedHeight) to resync compositor bounds"
        }
        phase = Phase.AWAITING_NUDGE_SETTLE
        target.setSize(origWidth, nudgedHeight)

        if (phase != Phase.AWAITING_NUDGE_SETTLE) return
        pendingTask = scheduler.schedule(restoreDelayMs) {
            onRestoreTimeout(origWidth, origHeight, nudgedHeight)
        }
    }

    private fun onRestoreTimeout(origWidth: Int, origHeight: Int, nudgedHeight: Int) {
        pendingTask = null
        if (phase != Phase.AWAITING_NUDGE_SETTLE) return
        phase = Phase.DONE
        detachListeners()

        val currentBounds = target.bounds
        if (!target.isDisplayable || !target.isShowing || !target.isFloatingState) {
            return
        }
        if (currentBounds.width == origWidth && currentBounds.height == nudgedHeight) {
            UiDiagnostics.event("window") {
                "geometry-sync restoring size (${origWidth}x$nudgedHeight -> ${origWidth}x$origHeight)"
            }
            target.setSize(origWidth, origHeight)
        } else {
            UiDiagnostics.event("window") {
                "geometry-sync kept compositor bounds=$currentBounds"
            }
        }
    }

    private fun finishSkipped(reason: String) {
        phase = Phase.DONE
        pendingTask?.cancel()
        pendingTask = null
        detachListeners()
        UiDiagnostics.event("window") { "geometry-sync skipped: $reason" }
    }

    private fun detachListeners() {
        removeOpenedListener?.invoke()
        removeOpenedListener = null
        removeBoundsListener?.invoke()
        removeBoundsListener = null
    }

    override fun close() {
        if (phase == Phase.CLOSED) return
        phase = Phase.CLOSED
        pendingTask?.cancel()
        pendingTask = null
        detachListeners()
    }

    companion object {
        const val DEFAULT_SETTLE_DELAY_MS = 150
        const val DEFAULT_RESTORE_DELAY_MS = 120

        fun isLinuxOs(osName: String = System.getProperty("os.name") ?: ""): Boolean =
            osName.contains("linux", ignoreCase = true)

        fun installIfLinux(
            window: Window,
            osName: String = System.getProperty("os.name") ?: "",
            scheduler: SyncScheduler = SwingSyncScheduler,
        ): AutoCloseable? {
            if (!isLinuxOs(osName)) return null
            return LinuxWindowGeometrySync(
                target = AwtWindowGeometryTarget(window),
                scheduler = scheduler,
            )
        }
    }
}
