package org.bible.reading.ui

import java.awt.Rectangle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowGeometrySyncTest {

    private class FakeWindowTarget(
        initialBounds: Rectangle = Rectangle(1968, 48, 1200, 850),
        showing: Boolean = false,
        override var isDisplayable: Boolean = true,
        override var isFloatingState: Boolean = true,
    ) : WindowGeometryTarget {
        override var bounds: Rectangle = Rectangle(initialBounds)
        override var isShowing: Boolean = showing

        val setSizeCalls = mutableListOf<Pair<Int, Int>>()
        var compositorResizeOnNudge: ((width: Int, height: Int) -> Unit)? = null

        private val openedListeners = mutableListOf<() -> Unit>()
        private val moveListeners = mutableListOf<() -> Unit>()
        private val resizeListeners = mutableListOf<() -> Unit>()

        val hasOpenedListener: Boolean get() = openedListeners.isNotEmpty()
        val hasBoundsListener: Boolean get() = moveListeners.isNotEmpty() || resizeListeners.isNotEmpty()

        override fun setSize(width: Int, height: Int) {
            setSizeCalls += width to height
            val custom = compositorResizeOnNudge
            if (custom != null) {
                custom(width, height)
            } else {
                bounds = Rectangle(bounds.x, bounds.y, width, height)
                fireResized()
            }
        }

        override fun addOpenedListener(onOpened: () -> Unit): () -> Unit {
            openedListeners += onOpened
            return { openedListeners.remove(onOpened) }
        }

        override fun addBoundsChangeListener(onMoved: () -> Unit, onResized: () -> Unit): () -> Unit {
            moveListeners += onMoved
            resizeListeners += onResized
            return {
                moveListeners.remove(onMoved)
                resizeListeners.remove(onResized)
            }
        }

        fun fireOpened() {
            isShowing = true
            openedListeners.toList().forEach { it() }
        }

        fun fireMoved(newBounds: Rectangle = bounds) {
            bounds = Rectangle(newBounds)
            moveListeners.toList().forEach { it() }
        }

        fun fireResized(newBounds: Rectangle = bounds) {
            bounds = Rectangle(newBounds)
            resizeListeners.toList().forEach { it() }
        }
    }

    private class FakeScheduler : SyncScheduler {
        data class Entry(val delayMs: Int, val action: () -> Unit, var cancelled: Boolean = false, var ran: Boolean = false)

        val entries = mutableListOf<Entry>()

        override fun schedule(delayMs: Int, action: () -> Unit): SyncTaskHandle {
            val entry = Entry(delayMs, action)
            entries += entry
            return SyncTaskHandle { entry.cancelled = true }
        }

        fun runNext(): Boolean {
            val next = entries.firstOrNull { !it.cancelled && !it.ran } ?: return false
            next.ran = true
            next.action()
            return true
        }
    }

    @Test
    fun `isLinuxOs matches Linux variants and installIfLinux ignores macOS and Windows`() {
        assertTrue(LinuxWindowGeometrySync.isLinuxOs("Linux"))
        assertTrue(LinuxWindowGeometrySync.isLinuxOs("linux"))
        assertFalse(LinuxWindowGeometrySync.isLinuxOs("Mac OS X"))
        assertFalse(LinuxWindowGeometrySync.isLinuxOs("Windows 11"))

        val frame = java.awt.Frame()
        try {
            assertNull(LinuxWindowGeometrySync.installIfLinux(frame, osName = "Mac OS X"))
            assertNull(LinuxWindowGeometrySync.installIfLinux(frame, osName = "Windows 11"))
        } finally {
            frame.dispose()
        }
    }

    @Test
    fun `skips nudge when compositor already updated bounds before windowOpened`() {
        val target = FakeWindowTarget(initialBounds = Rectangle(0, 0, 0, 0))
        val scheduler = FakeScheduler()
        val sync = LinuxWindowGeometrySync(target, scheduler)

        // Compose Desktop UpdateEffect sizes/positions the window while showing == false.
        target.fireMoved(Rectangle(1968, 48, 0, 0))
        target.fireResized(Rectangle(1968, 48, 1200, 850))

        // Compositor (e.g. COSMIC) places and constrains window on map.
        target.isShowing = true
        target.fireResized(Rectangle(2269, 222, 1200, 692))
        target.fireOpened()

        assertTrue(scheduler.entries.isEmpty(), "must not schedule nudge when compositor already configured window")
        assertTrue(target.setSizeCalls.isEmpty())
        assertFalse(target.hasOpenedListener)
        assertFalse(target.hasBoundsListener)
        sync.close()
    }

    @Test
    fun `skips nudge when compositor configures bounds shortly after windowOpened`() {
        val target = FakeWindowTarget(initialBounds = Rectangle(0, 0, 0, 0))
        val scheduler = FakeScheduler()
        val sync = LinuxWindowGeometrySync(target, scheduler)

        target.fireResized(Rectangle(1968, 48, 1200, 850))
        target.fireOpened()
        assertEquals(1, scheduler.entries.size)
        assertEquals(LinuxWindowGeometrySync.DEFAULT_SETTLE_DELAY_MS, scheduler.entries[0].delayMs)

        // 19ms later, compositor delivers ConfigureNotify (as seen in healthy COSMIC runs).
        target.fireResized(Rectangle(2269, 222, 1200, 692))

        assertTrue(scheduler.entries[0].cancelled)
        assertFalse(scheduler.runNext())
        assertTrue(target.setSizeCalls.isEmpty())
        assertFalse(target.hasBoundsListener)
        sync.close()
    }

    @Test
    fun `nudges size and restores original height when compositor misses initial configure after UpdateEffect`() {
        // Reproduces Session 20: bounds start at 0x0 during DisposableEffect, then UpdateEffect
        // applies 1968,48,1200x850 while showing=false, and windowOpened fires with stale bounds.
        val target = FakeWindowTarget(initialBounds = Rectangle(0, 0, 0, 0))
        val scheduler = FakeScheduler()
        val sync = LinuxWindowGeometrySync(target, scheduler)

        target.fireMoved(Rectangle(1968, 48, 0, 0))
        target.fireResized(Rectangle(1968, 48, 1200, 850))
        target.fireOpened()

        assertEquals(1, scheduler.entries.size)
        assertTrue(scheduler.runNext())

        // Nudged by +1px height, without touching (x, y).
        assertEquals(listOf(1200 to 851), target.setSizeCalls)
        assertEquals(2, scheduler.entries.size)
        assertEquals(LinuxWindowGeometrySync.DEFAULT_RESTORE_DELAY_MS, scheduler.entries[1].delayMs)

        // Compositor synced the window cleanly at 1200x851 -> restore back to 1200x850.
        target.bounds = Rectangle(2269, 222, 1200, 851)
        assertTrue(scheduler.runNext())
        assertEquals(listOf(1200 to 851, 1200 to 850), target.setSizeCalls)
        assertEquals(Rectangle(2269, 222, 1200, 850), target.bounds)
        assertFalse(target.hasBoundsListener)
        sync.close()
    }

    @Test
    fun `preserves compositor constrained size if compositor shrinks window in response to nudge`() {
        val target = FakeWindowTarget(initialBounds = Rectangle(0, 0, 0, 0))
        target.compositorResizeOnNudge = { _, _ ->
            // COSMIC replies to XConfigureWindow by clamping to its 1200x692 layout slot.
            target.fireResized(Rectangle(2269, 222, 1200, 692))
        }
        val scheduler = FakeScheduler()
        val sync = LinuxWindowGeometrySync(target, scheduler)

        target.fireResized(Rectangle(1968, 48, 1200, 850))
        target.fireOpened()
        assertTrue(scheduler.runNext()) // triggers nudge -> COSMIC answers 1200x692
        assertEquals(listOf(1200 to 851), target.setSizeCalls)

        // Restore timeout runs and must NOT fight COSMIC's 1200x692 size back to 850.
        assertTrue(scheduler.runNext())
        assertEquals(listOf(1200 to 851), target.setSizeCalls)
        assertEquals(Rectangle(2269, 222, 1200, 692), target.bounds)
        sync.close()
    }

    @Test
    fun `does not nudge minimized or maximized windows and cancels timers on close`() {
        val maximized = FakeWindowTarget(isFloatingState = false)
        val sched1 = FakeScheduler()
        val sync1 = LinuxWindowGeometrySync(maximized, sched1)
        maximized.fireOpened()
        assertTrue(sched1.runNext())
        assertTrue(maximized.setSizeCalls.isEmpty())
        sync1.close()

        val target = FakeWindowTarget()
        val sched2 = FakeScheduler()
        val sync2 = LinuxWindowGeometrySync(target, sched2)
        target.fireOpened()
        sync2.close()
        assertTrue(sched2.entries[0].cancelled)
        assertFalse(target.hasOpenedListener)
        assertFalse(target.hasBoundsListener)
        assertFalse(sched2.runNext())
    }
}
