package com.tracewayapp.traceway.wireframe

import com.tracewayapp.traceway.TracewayOptions
import com.tracewayapp.traceway.internal.Cancellable
import com.tracewayapp.traceway.internal.ManualScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capture rules every Traceway SDK shares (at most 5 captures a second,
 * on the capture thread, only a dirty screen, drop and back off to stay
 * current, a main-thread time bank), on a fake clock: the pacer alone, and
 * the recorder driven by it.
 */
class CapturePacerTest {
    private val scheduler = ManualScheduler()
    private val rows = RowScreens()

    /** A thread of the test whose tasks are counted and tagged, so a test can tell which thread ran what. */
    private inner class TestThread(val name: String) : MainThread {
        var posts = 0
        override fun isCurrent(): Boolean = true
        override fun post(delayMs: Long, task: () -> Unit): Cancellable {
            posts++
            return scheduler.schedule(delayMs) {
                val before = current
                current = name
                try {
                    task()
                } finally {
                    current = before
                }
            }
        }
    }

    private var current: String? = null

    /** A source that is always dirty when the app draws, and notes the thread and time of each read. */
    private inner class Screen : WireframeFrameSource by FakeSource() {
        val reads = ArrayList<Pair<String?, Long>>()
        var onDraw: (() -> Unit)? = null
        var screen = rows.screen(0)
        override fun observe(onDraw: () -> Unit) {
            this.onDraw = onDraw
        }

        override fun stopObserving() {
            onDraw = null
        }

        override fun capture(timestampMs: Long, href: String?): WireframeFrame {
            reads.add(current to timestampMs)
            return WireframeFrame(screen, 400f, 800f, timestampMs, href)
        }

        /** The app draws every frame (60 Hz) for [ms], the screen changing each time. */
        fun drawFor(ms: Long) {
            var left = ms
            var i = 0
            while (left > 0) {
                screen = rows.screen(i++ % 9)
                onDraw?.invoke()
                scheduler.advance(16)
                left -= 16
            }
        }
    }

    @Test
    fun theFpsOptionIsClampedToFive() {
        assertEquals(5, TracewayOptions().fps)
        assertEquals(5, CapturePacer.clampFps(15))
        assertEquals(5, CapturePacer.clampFps(30))
        assertEquals(3, CapturePacer.clampFps(3))
        assertEquals(1, CapturePacer.clampFps(1))
        assertEquals("0 is the default", 5, CapturePacer.clampFps(0))
        assertEquals("a negative value is the default", 5, CapturePacer.clampFps(-2))
        val screen = Screen()
        assertEquals(5, WireframeRecorder(10, 15, screen, ManualMainThread(scheduler), scheduler::now).fps)
    }

    @Test
    fun neverMoreThanFiveCapturesInAnySecond() {
        val screen = Screen()
        val recorder = WireframeRecorder(500, 30, screen, ManualMainThread(scheduler), scheduler::now)
        recorder.start()
        scheduler.runDue()
        screen.drawFor(5000)
        val starts = screen.reads.map { it.second }
        assertTrue("captured ${starts.size} times in 5 s", starts.size in 24..26)
        for (t in starts) {
            val inSecond = starts.count { it >= t && it < t + 1000 }
            assertTrue("$inSecond captures in the second from $t: $starts", inSecond <= 5)
        }
        assertEquals(5.0, recorder.pacer.medianRate(), 0.0)
        assertEquals(0L, recorder.pacer.dropped)
    }

    @Test
    fun nothingIsCapturedWhileTheScreenIsClean() {
        val screen = Screen()
        val recorder = WireframeRecorder(500, 5, screen, ManualMainThread(scheduler), scheduler::now)
        recorder.start()
        scheduler.runDue()
        assertEquals("the screen as it is when recording starts", 1, screen.reads.size)
        scheduler.advance(10_000)
        assertEquals(1, screen.reads.size)
        assertEquals("the capture thread stops looking while nothing changes", 0, scheduler.pendingTimers)
        screen.onDraw?.invoke()
        scheduler.advance(1000)
        assertEquals("one draw, one capture", 2, screen.reads.size)
    }

    @Test
    fun theMainThreadReadsTheScreenOnceACaptureAndTheCaptureThreadDoesTheRest() {
        val main = TestThread("main")
        val capture = TestThread("capture")
        val screen = Screen()
        val recorder = WireframeRecorder(500, 5, screen, main, scheduler::now, captureThread = capture, nanos = { scheduler.now() * 1_000_000L })
        recorder.start()
        scheduler.runDue()
        val mainBefore = main.posts
        val readsBefore = screen.reads.size
        screen.drawFor(3000)
        val reads = screen.reads.size - readsBefore
        assertTrue("$reads captures", reads >= 14)
        assertTrue("every read on the main thread: ${screen.reads}", screen.reads.all { it.first == "main" })
        assertEquals("one main-thread hop per capture, nothing else", reads, main.posts - mainBefore)
        assertTrue("the schedule and the frames are the capture thread's", capture.posts > reads)
        assertEquals(reads + readsBefore, recorder.pacer.captures.toInt())
    }

    @Test
    fun aBusyCaptureDropsTicksInsteadOfQueueingThem() {
        val held = ArrayList<() -> Unit>()
        var holding = false
        val main = object : MainThread {
            override fun isCurrent(): Boolean = true
            override fun post(delayMs: Long, task: () -> Unit): Cancellable {
                if (holding) {
                    held.add(task)
                    return Cancellable {}
                }
                return scheduler.schedule(delayMs, task)
            }
        }
        val screen = Screen()
        val recorder = WireframeRecorder(500, 5, screen, main, scheduler::now, captureThread = ManualMainThread(scheduler))
        recorder.start()
        scheduler.runDue()
        assertEquals(1, screen.reads.size)
        // The main thread is busy for a second: the read posted to it waits, and the ticks meanwhile are dropped.
        holding = true
        screen.drawFor(1000)
        assertEquals("one read waits for the main thread, none queued behind it", 1, held.size)
        assertTrue("dropped ${recorder.pacer.dropped}", recorder.pacer.dropped >= 3)
        holding = false
        held.removeAt(0).invoke()
        scheduler.runDue()
        assertEquals("the read ran once", 2, screen.reads.size)
        assertEquals("on the latest screen", 2, recorder.bufferedFrameCount)
    }

    /** A screen whose reads are slow (60 ms of main-thread time each): the time bank backs the pacer off. */
    private inner class SlowScreen : WireframeFrameSource by FakeSource() {
        var onDraw: (() -> Unit)? = null
        var shown = rows.screen(0)
        val reads = ArrayList<Long>()
        override fun observe(onDraw: () -> Unit) {
            this.onDraw = onDraw
        }

        override fun stopObserving() {
            onDraw = null
        }

        override fun capture(timestampMs: Long, href: String?): WireframeFrame {
            reads.add(timestampMs)
            scheduler.nowMs += 60
            return WireframeFrame(shown, 400f, 800f, timestampMs, href)
        }
    }

    @Test
    fun aScreenThatComesToRestIsCapturedAtOnceEvenWhenTheRateIsLowered() {
        val screen = SlowScreen()
        val recorder = WireframeRecorder(500, 5, screen, ManualMainThread(scheduler), scheduler::now)
        recorder.start()
        scheduler.runDue()
        // A fling: the finger goes down and up, then a new frame every 16 ms for 1.5 s.
        recorder.pointerDown(1, 200f, 600f, touch = true)
        recorder.pointerUp(1, 200f, 200f, touch = true, tap = false)
        var i = 0
        val flingEnds = scheduler.now() + 1500
        while (scheduler.now() < flingEnds) {
            screen.shown = rows.screen(++i % 9)
            screen.onDraw?.invoke()
            scheduler.advance(16)
        }
        assertTrue("backed off: every ${recorder.pacer.intervalMs} ms", recorder.pacer.intervalMs >= 800)
        val stopped = scheduler.now()
        val before = screen.reads.size
        scheduler.advance(2000)
        val settle = screen.reads.drop(before)
        assertEquals("one capture once the list is at rest: $settle", 1, settle.size)
        assertTrue("${settle.first() - stopped} ms after the last frame", settle.first() - stopped in 100L..400L)
    }

    @Test
    fun aScreenThatRedrawsOnItsOwnKeepsTheLoweredRate() {
        val screen = SlowScreen()
        val recorder = WireframeRecorder(500, 5, screen, ManualMainThread(scheduler), scheduler::now)
        recorder.start()
        scheduler.runDue()
        // A price ticks every 400 ms: between ticks nothing draws for longer than the rest a scroll ends in, but
        // nothing was touched, so it is not a scroll coming to rest.
        val start = scheduler.now()
        var i = 0
        while (scheduler.now() < start + 8000) {
            screen.shown = rows.screen(++i % 9)
            screen.onDraw?.invoke()
            scheduler.advance(400)
        }
        // No capture as if at rest: none sooner than the lowered interval (a slow read keeps it at 400 ms at least).
        val gaps = screen.reads.zipWithNext { a, b -> b - a }
        assertTrue("gaps between captures: $gaps", gaps.all { it >= 400 })
    }

    @Test
    fun slowCapturesLowerTheRateToOneASecondAndFastOnesRestoreIt() {
        val pacer = CapturePacer()
        assertEquals(200L, pacer.intervalMs)
        var t = 0L
        // Slower than any interval: each one falls behind.
        val slow = 2000L * 1_000_000
        for (expected in listOf(400L, 800L, 1000L, 1000L)) {
            assertEquals(CapturePacer.Tick.CAPTURE, pacer.tick(t, dirty = true, busy = false))
            pacer.captured(t, mainNanos = 2_000_000, totalNanos = slow)
            assertEquals(expected, pacer.intervalMs)
            t += pacer.intervalMs
        }
        // A main-thread read over 8 ms is one step down, never more: reads of 9 ms (a CI emulator's) keep 2.5 a second.
        val readBound = CapturePacer()
        readBound.captured(0, mainNanos = 9_000_000, totalNanos = 9_000_000)
        assertEquals(400L, readBound.intervalMs)
        for (k in 1..20) readBound.captured(k * 400L, mainNanos = 9_000_000, totalNanos = 9_000_000)
        assertEquals("not the floor", 400L, readBound.intervalMs)
        // The bank and ticks that come while a capture runs are what back off further.
        val bank = CapturePacer()
        bank.captured(0, mainNanos = 60_000_000, totalNanos = 60_000_000)
        bank.captured(200, mainNanos = 60_000_000, totalNanos = 60_000_000)
        assertEquals(CapturePacer.Tick.BANK, bank.tick(400, dirty = true, busy = false))
        assertEquals(800L, bank.intervalMs)
        assertEquals(CapturePacer.Tick.BUSY, bank.tick(1200, dirty = true, busy = true))
        assertEquals(1000L, bank.intervalMs)
        // Fast captures bring it back, a quarter at a time.
        val back = ArrayList<Long>()
        while (pacer.intervalMs > 200) {
            t += 1000
            pacer.captured(t, mainNanos = 1_000_000, totalNanos = 2_000_000)
            back.add(pacer.intervalMs)
        }
        assertEquals(listOf(750L, 562L, 421L, 315L, 236L, 200L), back)
    }

    @Test
    fun theMainThreadMayCaptureForAHundredMillisecondsInAnySecond() {
        val pacer = CapturePacer()
        pacer.captured(0, mainNanos = 60_000_000, totalNanos = 60_000_000)
        pacer.captured(400, mainNanos = 45_000_000, totalNanos = 45_000_000)
        assertEquals("105 ms of the last second spent: the tick is dropped", CapturePacer.Tick.BANK, pacer.tick(800, dirty = true, busy = false))
        assertEquals(CapturePacer.Tick.BANK, pacer.tick(999, dirty = true, busy = false))
        assertEquals("the first read left the window", CapturePacer.Tick.CAPTURE, pacer.tick(1000, dirty = true, busy = false))
        assertEquals(2L, pacer.dropped)
        assertEquals(CapturePacer.Tick.CLEAN, pacer.tick(1100, dirty = false, busy = false))
        assertEquals(CapturePacer.Tick.BUSY, pacer.tick(1200, dirty = true, busy = true))
        assertEquals(3L, pacer.dropped)
    }

    @Test
    fun aReadLongerThanTheBankIsPaidBackBeforeTheNextCapture() {
        val pacer = CapturePacer()
        // One read of 300 ms is three seconds' worth of the bank.
        pacer.captured(0, mainNanos = 300_000_000, totalNanos = 300_000_000)
        assertEquals(CapturePacer.Tick.BANK, pacer.tick(999, dirty = true, busy = false))
        assertEquals("still owed after a second", CapturePacer.Tick.BANK, pacer.tick(1000, dirty = true, busy = false))
        assertEquals(CapturePacer.Tick.BANK, pacer.tick(2999, dirty = true, busy = false))
        assertEquals("paid back", CapturePacer.Tick.CAPTURE, pacer.tick(3000, dirty = true, busy = false))
        // A read within the bank counts for a second, as before.
        val small = CapturePacer()
        small.captured(0, mainNanos = 100_000_000, totalNanos = 100_000_000)
        assertEquals(CapturePacer.Tick.BANK, small.tick(999, dirty = true, busy = false))
        assertEquals(CapturePacer.Tick.CAPTURE, small.tick(1000, dirty = true, busy = false))
    }

    /** A screen whose every read takes [readMs] of main-thread time. */
    private inner class HeavyScreen(private val readMs: Long) : WireframeFrameSource by FakeSource() {
        var onDraw: (() -> Unit)? = null
        val reads = ArrayList<Long>()
        override fun observe(onDraw: () -> Unit) {
            this.onDraw = onDraw
        }

        override fun stopObserving() {
            onDraw = null
        }

        override fun capture(timestampMs: Long, href: String?): WireframeFrame {
            reads.add(scheduler.now())
            scheduler.nowMs += readMs
            return WireframeFrame(rows.screen(reads.size % 9), 400f, 800f, timestampMs, href)
        }
    }

    @Test
    fun slowReadsStayWithinTheBankOverTime() {
        for (readMs in listOf(300L, 150L)) {
            val screen = HeavyScreen(readMs)
            val recorder = WireframeRecorder(500, 5, screen, ManualMainThread(scheduler), scheduler::now)
            recorder.start()
            scheduler.runDue()
            val start = scheduler.now()
            // The screen redraws every 16 ms for 30 s.
            while (scheduler.now() < start + 30_000) {
                screen.onDraw?.invoke()
                scheduler.advance(16)
            }
            val reads = screen.reads.filter { it >= start }
            val used = reads.size * readMs
            assertTrue("$used ms of main-thread reads in 30 s (reads of $readMs ms)", used <= 30 * 100 + readMs)
            recorder.stop()
            scheduler.runDue()
        }
    }

    @Test
    fun aClockSetBackDoesNotStopTheCaptures() {
        // The device's wall clock, which stamps the frames, and the time captures are paced on.
        var wallOffset = 0L
        val screen = Screen()
        val recorder = WireframeRecorder(
            500, 5, screen, ManualMainThread(scheduler), { scheduler.now() + wallOffset },
            nanos = { scheduler.now() * 1_000_000L },
        )
        recorder.start()
        scheduler.runDue()
        screen.drawFor(1000)
        val before = screen.reads.size
        assertTrue("$before captures in the first second", before >= 4)
        // A time sync (or the user) sets the clock back an hour.
        wallOffset = -3_600_000L
        screen.drawFor(3000)
        val after = screen.reads.size - before
        assertTrue("$after captures in the 3 s after the clock went back", after >= 10)
    }

    @Test
    fun theSessionReportsItsMedianRateAndDrops() {
        val pacer = CapturePacer()
        // Three seconds of change at 5, 5 and 2 captures (a tick dropped in the last); quiet seconds are not counted.
        for (s in 0 until 3) {
            val n = if (s == 2) 2 else 5
            for (i in 0 until n) {
                pacer.tick(s * 1000L + i * 200, dirty = true, busy = false)
                pacer.captured(s * 1000L + i * 200, 1_000_000, 1_000_000)
            }
        }
        pacer.tick(2600, dirty = true, busy = true)
        assertEquals(5.0, pacer.medianRate(), 0.0)
        assertEquals(1L, pacer.dropped)
        val (main, total) = pacer.averagesMs()
        assertEquals(1.0, main, 0.001)
        assertEquals(1.0, total, 0.001)
        pacer.resetStats()
        assertEquals(0.0, pacer.medianRate(), 0.0)
        assertEquals(0L, pacer.dropped)
    }
}
