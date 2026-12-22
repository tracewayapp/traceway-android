package com.tracewayapp.traceway.wireframe

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import com.tracewayapp.traceway.interaction.PointerListener
import com.tracewayapp.traceway.internal.Cancellable
import com.tracewayapp.traceway.internal.Json
import com.tracewayapp.traceway.replay.ClipPictures
import com.tracewayapp.traceway.replay.ReplaySource
import com.tracewayapp.traceway.replay.SessionRecordingPayload
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where frames come from: the app's windows on a device, or frames a test
 * makes. Every method but [maskAllInputs] runs on the main thread.
 */
internal interface WireframeFrameSource {
    /** Masks what is typed into text fields; may be set from any thread. */
    var maskAllInputs: Boolean

    /** Calls [onDraw] after the app draws, until [stopObserving]. */
    fun observe(onDraw: () -> Unit)
    fun stopObserving()

    /** The screen now, or null when nothing is on it. */
    fun capture(timestampMs: Long, href: String?): WireframeFrame?

    /** Forgets the previous frame, so the next capture shares nothing with it. */
    fun reset()
}

/** The thread that owns the views. Tests run it on a manual clock. */
internal interface MainThread {
    fun isCurrent(): Boolean

    /** Runs [task] on the main thread after [delayMs]. */
    fun post(delayMs: Long, task: () -> Unit): Cancellable
}

internal object AndroidMainThread : LooperThread({ Looper.getMainLooper() })

/**
 * The capture thread: it owns the capture schedule and does the work after
 * the main thread's read (CAPTURE-RULES). One for the process.
 */
internal object CaptureThread : LooperThread({
    HandlerThread("TracewayCapture", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper
})

/** A thread with a [Looper], as a [MainThread]: its tasks run there, and none can throw out of it. */
internal open class LooperThread(looper: () -> Looper) : MainThread {
    private val handler by lazy { Handler(looper()) }

    override fun isCurrent(): Boolean = Looper.myLooper() == handler.looper

    override fun post(delayMs: Long, task: () -> Unit): Cancellable {
        val runnable = Runnable {
            try {
                task()
            } catch (_: Throwable) {
                // A capture error costs one frame, never the app.
            }
        }
        handler.postDelayed(runnable, if (delayMs < 0) 0 else delayMs)
        return Cancellable { handler.removeCallbacks(runnable) }
    }
}

internal fun logDebug(message: String) {
    try {
        Log.d("Traceway", message)
    } catch (_: Throwable) {
    }
}

/**
 * Records the screen as a wireframe in rrweb's format instead of as video:
 * the app's view tree (and Jetpack Compose semantics) becomes an HTML
 * document, and what changes from frame to frame becomes rrweb mutations.
 * The dashboard replays it with the same player as a browser session.
 *
 * Capturing follows the rules every Traceway SDK shares ([CapturePacer]):
 * a draw only marks the screen dirty; the capture thread looks at most [fps]
 * times a second (5 at most) and captures only a dirty screen, through one
 * short read of the view tree on the main thread, posted after the frame;
 * a tick that comes while a capture runs is dropped, slow captures lower
 * the rate down to one a second, and the main thread's reads may use 100 ms
 * in any second. Nothing is captured while nothing draws or the app is in
 * the background. Frames share the nodes that did not change, so the
 * ring of the last `maxFrames` frames stays small. A clip is assembled when
 * it is asked for, on any thread: a full snapshot of the screen as it was
 * when the clip starts, then the mutations and touches up to its end, so
 * every clip and segment plays on its own.
 *
 * Touches come in as a [PointerListener], in dp from the screen's top-left.
 */
internal class WireframeRecorder(
    maxFrames: Int,
    fps: Int = CapturePacer.MAX_FPS,
    private val source: WireframeFrameSource,
    internal val mainThread: MainThread = AndroidMainThread,
    private val clock: () -> Long = System::currentTimeMillis,
    private val debug: Boolean = false,
    private val log: (String) -> Unit = ::logDebug,
    /** The capture thread; a test's main thread is its capture thread too, so it runs on the test's clock. */
    captureThread: MainThread? = null,
    /** What captures are timed with: the device's nanoTime, or a test's clock. */
    nanos: (() -> Long)? = null,
) : ReplaySource, PointerListener {

    val fps: Int = CapturePacer.clampFps(fps)
    private val maxFrames = if (maxFrames < 2) 2 else maxFrames
    private val captureThread: MainThread = captureThread ?: if (mainThread === AndroidMainThread) CaptureThread else mainThread
    private val nanos: () -> Long = nanos ?: if (mainThread === AndroidMainThread) System::nanoTime else { { clock() * 1_000_000L } }

    /**
     * The time captures are paced on, in ms: [nanos], which only goes forward. [clock] is the wall clock, which
     * stamps frames and touches and may be set back (a time sync, the user): paced on it, no capture would start
     * until it caught up.
     */
    private fun paceMs(): Long = nanos() / 1_000_000L

    /** When to capture; owned by the capture thread, read by the session's reports. */
    val pacer = CapturePacer(minIntervalMs = 1000L / this.fps)

    private val lock = Any()
    private val frames = ArrayList<WireframeFrame>()
    private val pointers = ArrayList<WireframePointer>()

    /** [clearBuffer]s whose reset has not run yet: a frame captured meanwhile may share nodes with the ones dropped. */
    private var pendingResets = 0

    /**
     * Counts what makes a read under way void: a reset that ran, the recorder stopped, the app gone to the
     * background. A read notes it on the main thread before it looks at the screen, and its frame is kept only
     * when it is still the same: the frame reaches the ring later, from the capture thread.
     */
    private var epoch = 0

    /** The wall clock ([clock]) and the pacing clock ([paceMs]) when the ring was last used. */
    private var lastWallMs = Long.MIN_VALUE
    private var lastPaceMs = 0L

    @Volatile
    private var running = false

    /** In the background: nothing is on screen. */
    @Volatile
    private var paused = false

    // Main thread only.
    private var observing = false
    private val lastMoveMs = HashMap<Int, Long>()

    /** Something was drawn (or touched) since the last capture: set from any thread, cleared by the capture thread. */
    @Volatile
    private var dirty = false

    /** A tick is planned on the capture thread: the dirty flag needs no other wake-up. */
    private val tickPlanned = AtomicBoolean(false)

    /** When the screen was last marked dirty ([paceMs]): it is at rest once nothing has marked it for [SETTLE_MS]. */
    @Volatile
    private var lastDirtyMs = 0L

    /**
     * A touch moved the screen (a scroll, a fling) since it was last captured at rest: the next rest earns one
     * capture at once. A screen that redraws on its own (a ticking chart) never earns one.
     */
    @Volatile
    private var settleArmed = false

    // Capture thread only.
    private var tickTimer: Cancellable? = null
    private var busy = false
    private var lastStartMs = Long.MIN_VALUE / 2

    /**
     * When the pacer last dropped a tick with the interval at its longest: the next tick is due an interval after
     * it. (While the interval still doubles, each dropped tick moves the next one out by itself.)
     */
    private var lastDropMs = Long.MIN_VALUE / 2

    /** The screen on top (activity, fragment or route), the replay's address. */
    @Volatile
    var screenName: (() -> String?)? = null

    /**
     * Masks what is typed into text fields, as rrweb's `maskAllInputs` does.
     * On by default; remote settings can switch it off (`replay.maskAllInputs`).
     * Password fields are masked either way.
     */
    var maskAllInputs: Boolean
        get() = source.maskAllInputs
        set(value) {
            source.maskAllInputs = value
        }

    /** Number of distinct screens held; never more than the ring's capacity. */
    val bufferedFrameCount: Int
        get() = synchronized(lock) { frames.size }

    /** The pictures the wireframe records; null with a test's frame source. */
    val images: WireframeImages?
        get() = (source as? ViewFrameSource)?.images

    /** The windows recorded on a device; null with a test's frame source. */
    val roots: WireframeRoots?
        get() = (source as? ViewFrameSource)?.roots

    override val isRunning: Boolean
        get() = running

    override fun start() {
        synchronized(lock) {
            if (running) return
            running = true
        }
        onMain { if (running && !paused) resume() }
        if (debug) log("Traceway: wireframe recorder started (up to ${this.fps} captures a second)")
    }

    override fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            epoch++
        }
        onMain { halt() }
        pushBlank()
    }

    /** Stops for good ([TracewayClient.shutdown]): the encoder threads end too. */
    fun dispose() {
        stop()
        onMain { (source as? ViewFrameSource)?.dispose() }
    }

    /**
     * Forgets the frames and touches held. While recording, the screen is
     * captured again at once, without waiting for the app to draw, in a
     * frame that shares nothing with the ones dropped: the caller changed
     * what a capture may show (masking, pictures) before calling this.
     */
    override fun clearBuffer() {
        synchronized(lock) {
            frames.clear()
            pointers.clear()
            pendingResets++
        }
        onMain {
            try {
                source.reset()
            } finally {
                synchronized(lock) {
                    pendingResets--
                    // A frame read before this reset shows what was dropped, whenever it arrives.
                    epoch++
                }
            }
            if (running && !paused) captureSoon()
        }
    }

    /**
     * Whether the app can be seen. In the background nothing is captured and
     * the replay shows a blank "App in the background" screen; back in the
     * foreground the screen is captured at once.
     */
    fun setForeground(foreground: Boolean) {
        val pause = !foreground
        synchronized(lock) {
            if (pause == paused) return
            paused = pause
            if (pause) epoch++
        }
        if (pause) {
            pushBlank()
            onMain { halt() }
        } else {
            onMain { if (running && !paused) resume() }
        }
    }

    /** Adds [activity]'s windows when the window list cannot be read. */
    fun addActivity(activity: Activity) {
        roots?.addActivity(activity)
    }

    fun removeActivity(activity: Activity) {
        roots?.removeActivity(activity)
    }

    // ---- capturing ----------------------------------------------------------

    private fun onMain(task: () -> Unit) {
        if (mainThread.isCurrent()) {
            try {
                task()
            } catch (_: Throwable) {
            }
        } else {
            mainThread.post(0, task)
        }
    }

    private fun resume() {
        if (!observing) {
            observing = true
            source.observe(::onDraw)
        }
        captureSoon()
    }

    private fun halt() {
        captureThread.post(0) {
            tickTimer?.cancel()
            tickTimer = null
            tickPlanned.set(false)
        }
        if (observing) {
            observing = false
            source.stopObserving()
        }
    }

    /**
     * Called on the main thread after the app drew, or when a window
     * appeared: marks the screen dirty, nothing more (a wake-up of the
     * capture thread when it is not looking already).
     */
    fun onDraw() {
        if (running && !paused) markDirty()
    }

    private fun markDirty() {
        lastDirtyMs = paceMs()
        dirty = true
        if (tickPlanned.compareAndSet(false, true)) captureThread.post(0) { tick() }
    }

    /** A capture as soon as the capture thread can (back from the background, a reset): the screen is dirty. */
    private fun captureSoon() {
        dirty = true
        tickPlanned.set(true)
        captureThread.post(0) { tick(force = true) }
    }

    /** Capture thread: the next look in [delayMs], in place of any planned. */
    private fun plan(delayMs: Long) {
        tickPlanned.set(true)
        tickTimer?.cancel()
        tickTimer = captureThread.post(delayMs) { tick() }
    }

    /**
     * Capture thread: captures a dirty screen, or drops the tick, or stops
     * looking while nothing changes. A capture starts no sooner than the
     * interval after the last one, unless [force]d (back from the
     * background, a reset).
     */
    private fun tick(force: Boolean = false) {
        tickTimer?.cancel()
        tickTimer = null
        // Cleared before the dirty flag is read: a draw from now on wakes the thread again.
        tickPlanned.set(false)
        if (!running || paused) return
        val now = paceMs()
        if (!force) {
            // A tick is due an interval after the last capture started, or after the last tick dropped at the
            // longest interval: the looks in between (every SETTLE_MS while the interval is a long one) are not
            // ticks, and are not counted as dropped.
            val last = maxOf(lastStartMs, lastDropMs)
            val wait = last + pacer.intervalMs - now
            if (wait > 0) {
                // Backed off while the screen moved (a fling): once it has come to rest, one capture shows where,
                // at the full rate's spacing, rather than up to a second later.
                val atRest = settleArmed && dirty && now - lastDirtyMs >= SETTLE_MS && now - last >= pacer.minIntervalMs
                if (!atRest) {
                    // Nothing to capture: a draw wakes the thread again.
                    if (dirty) plan(minOf(wait, SETTLE_MS))
                    return
                }
            }
        }
        val interval = pacer.intervalMs
        val decision = pacer.tick(now, dirty, busy)
        if (decision == CapturePacer.Tick.CLEAN) return
        if (decision == CapturePacer.Tick.CAPTURE) {
            // Captured at rest: the motion a touch started is recorded where it ended.
            if (now - lastDirtyMs >= SETTLE_MS) settleArmed = false
            dirty = false
            busy = true
            lastStartMs = now
            val startNanos = nanos()
            // The one main-thread hop of a capture, after the frame the main thread is in.
            mainThread.post(0) { read(now, startNanos) }
        } else if (pacer.intervalMs == interval) {
            // Dropped, and the interval can grow no further.
            lastDropMs = now
        }
        // A capture running, or a tick dropped while the screen is still dirty: look again after the interval,
        // or sooner while it is a long one, for the moment the screen comes to rest.
        plan(minOf(pacer.intervalMs, SETTLE_MS))
    }

    /** Main thread: reads the screen as it is now into a frame (immutable); the rest is the capture thread's. */
    private fun read(startMs: Long, startNanos: Long) {
        var frame: WireframeFrame? = null
        var readNanos = 0L
        val epoch = synchronized(lock) { epoch }
        if (running && !paused) {
            val t0 = nanos()
            try {
                frame = source.capture(clock(), screenName?.invoke())
            } catch (t: Throwable) {
                // A view the walk does not expect costs this frame, never the app.
                try {
                    source.reset()
                } catch (_: Throwable) {
                }
                if (debug) log("Traceway: wireframe capture error: $t")
            }
            readNanos = nanos() - t0
        }
        captureThread.post(0) { finish(frame, epoch, startMs, readNanos, startNanos) }
    }

    /** Capture thread: keeps the frame, unless what it was read under is over, and times the capture. */
    private fun finish(frame: WireframeFrame?, epoch: Int, startMs: Long, readNanos: Long, startNanos: Long) {
        busy = false
        if (frame != null) push(frame, epoch)
        pacer.captured(startMs, readNanos, nanos() - startNanos)
        if (debug && pacer.captures % 200 == 0L) {
            val (main, total) = pacer.averagesMs()
            log(
                "Traceway: wireframe pacing: main thread ${"%.2f".format(java.util.Locale.US, main)} ms, " +
                    "total ${"%.2f".format(java.util.Locale.US, total)} ms per capture on average; " +
                    "${pacer.medianRate()} captures a second (median), ${pacer.dropped} ticks dropped, " +
                    "every ${pacer.intervalMs} ms now",
            )
        }
    }

    /** The session's capture report: the median captures a second and the ticks dropped. */
    fun captureReport(): Map<String, Any> = linkedMapOf(
        "traceway.replay.capture_rate" to pacer.medianRate(),
        "traceway.replay.dropped_captures" to pacer.dropped,
    )

    /**
     * Under the lock, before frames or touches are added or read. The wall clock stamps them and clips read them
     * in time order: once it is set back (a time sync, the user), what was stamped before lies in the future,
     * hides every newer frame from the clips and would replay its touches again when the clock gets there. So
     * when the wall clock reads less than at the last use of the ring, everything held moves back by as much as
     * it fell (the pacing clock, which only goes forward, says how long it really was) and stays as old as it is.
     */
    private fun followClockLocked() {
        val wall = clock()
        val pace = paceMs()
        val step = if (wall < lastWallMs) lastWallMs + maxOf(0L, pace - lastPaceMs) - wall else 0L
        lastWallMs = wall
        lastPaceMs = pace
        if (step <= 0L) return
        for (i in frames.indices) {
            val f = frames[i]
            frames[i] = WireframeFrame(f.screen, f.width, f.height, f.timestampMs - step, f.href).also { it.keptAtMs = f.keptAtMs - step }
        }
        for (i in pointers.indices) {
            val p = pointers[i]
            pointers[i] = WireframePointer(p.kind, p.x, p.y, p.timestampMs - step, p.touch)
        }
    }

    /** Adds a frame the source made; tests call it with frames of their own. */
    fun push(frame: WireframeFrame) = push(frame, synchronized(lock) { epoch })

    /** Adds a frame read while [epoch] was the recorder's. */
    private fun push(frame: WireframeFrame, epoch: Int) {
        synchronized(lock) {
            // Captured across a clearBuffer: it may show what the frames dropped showed. Read before a reset that
            // ran since, or before the blank screen of a stop or of the background: it is not what comes after them.
            if (pendingResets > 0 || epoch != this.epoch) return
            followClockLocked()
            val last = frames.lastOrNull()
            if (last != null && last.screen === frame.screen && last.sameSize(frame)) return
            frame.keptAtMs = maxOf(frame.timestampMs, clock())
            frames.add(frame)
            if (frames.size > maxFrames) frames.removeAt(0)
        }
    }

    /** Nothing is on screen from now on: the app went to the background or the recorder stopped. */
    private fun pushBlank() {
        synchronized(lock) {
            followClockLocked()
            val last = frames.lastOrNull() ?: return
            if (last.screen == null) return
            frames.add(WireframeFrame(null, last.width, last.height, clock(), last.href))
            if (frames.size > maxFrames) frames.removeAt(0)
        }
    }

    // ---- pointers -----------------------------------------------------------

    override fun pointerDown(pointerId: Int, xDp: Float, yDp: Float, touch: Boolean) {
        addPointer(WireframePointer(WireframePointer.Kind.DOWN, xDp, yDp, clock(), touch))
        // A touch usually changes the screen, and what it moves deserves a capture where it comes to rest.
        if (running && !paused) {
            settleArmed = true
            markDirty()
        }
    }

    override fun pointerMove(pointerId: Int, xDp: Float, yDp: Float, touch: Boolean) {
        val now = clock()
        val last = lastMoveMs[pointerId]
        // A clock set back since the last move thins nothing.
        if (last != null && now >= last && now - last < MOVE_INTERVAL_MS) return
        lastMoveMs[pointerId] = now
        addPointer(WireframePointer(WireframePointer.Kind.MOVE, xDp, yDp, now, touch))
    }

    override fun pointerUp(pointerId: Int, xDp: Float, yDp: Float, touch: Boolean, tap: Boolean) {
        lastMoveMs.remove(pointerId)
        addPointer(WireframePointer(if (tap) WireframePointer.Kind.TAP else WireframePointer.Kind.UP, xDp, yDp, clock(), touch))
        if (running && !paused) {
            settleArmed = true
            markDirty()
        }
    }

    override fun pointerCancel(pointerId: Int, xDp: Float, yDp: Float, touch: Boolean) {
        lastMoveMs.remove(pointerId)
        addPointer(WireframePointer(WireframePointer.Kind.CANCEL, xDp, yDp, clock(), touch))
    }

    private fun addPointer(pointer: WireframePointer) {
        if (!running || paused) return
        synchronized(lock) {
            followClockLocked()
            pointers.add(pointer)
            if (pointers.size > MAX_POINTERS) pointers.subList(0, pointers.size - MAX_POINTERS).clear()
        }
    }

    // ---- clips --------------------------------------------------------------

    override fun hasFrames(sinceMs: Long?, untilMs: Long?): Boolean {
        if (sinceMs != null && untilMs != null && sinceMs >= untilMs) return false
        synchronized(lock) {
            followClockLocked()
            if (sinceMs != null) {
                val at = frameAt(frames, sinceMs)
                if (at >= 0 && frames[at].screen != null) return true
            }
            return frames.any {
                it.screen != null &&
                    (sinceMs == null || it.timestampMs >= sinceMs) &&
                    (untilMs == null || it.timestampMs < untilMs)
            }
        }
    }

    override fun hasChanges(sinceMs: Long, untilMs: Long): Boolean {
        if (sinceMs >= untilMs) return false
        synchronized(lock) {
            followClockLocked()
            // A frame is stamped when it is read and kept a moment later: one read before the window and kept
            // inside it was not there for the window before, so it is this window's change.
            return frames.any {
                (it.timestampMs >= sinceMs && it.timestampMs < untilMs) || (it.keptAtMs >= sinceMs && it.keptAtMs < untilMs)
            } || pointers.any { it.timestampMs >= sinceMs && it.timestampMs < untilMs }
        }
    }

    override fun captureRecording(clipId: String, sinceMs: Long?, untilMs: Long?): SessionRecordingPayload? =
        captureRecording(clipId, sinceMs, untilMs, null)

    override fun captureRecording(clipId: String, sinceMs: Long?, untilMs: Long?, pictures: ClipPictures?): SessionRecordingPayload? {
        val frames: List<WireframeFrame>
        val pointers: List<WireframePointer>
        synchronized(lock) {
            followClockLocked()
            frames = ArrayList(this.frames)
            pointers = ArrayList(this.pointers)
        }
        val end = untilMs ?: clock()
        if (sinceMs != null && sinceMs >= end) return null
        var index = if (sinceMs == null) -1 else frameAt(frames, sinceMs)
        val start: Long
        if (index >= 0 && frames[index].screen != null) {
            start = sinceMs!!
        } else {
            index = -1
            for (i in frames.indices) {
                val f = frames[i]
                if (f.screen == null) continue
                if (sinceMs != null && f.timestampMs < sinceMs) continue
                if (f.timestampMs >= end) break
                index = i
                break
            }
            if (index < 0) return null
            start = frames[index].timestampMs
        }

        val images = ClipImageBudget(pictures)
        val screenEvents = ArrayList<Map<String, Any?>>()
        fun snapshot(frame: WireframeFrame, at: Long) {
            screenEvents.add(
                event(
                    4,
                    linkedMapOf(
                        "href" to (frame.href ?: "/"),
                        "width" to Math.round(frame.width),
                        "height" to Math.round(frame.height),
                    ),
                    at,
                ),
            )
            screenEvents.add(
                event(
                    2,
                    linkedMapOf(
                        "node" to serializeDocument(frame.screen ?: awayScreen(frame.width, frame.height), images),
                        "initialOffset" to linkedMapOf("left" to 0, "top" to 0),
                    ),
                    at,
                ),
            )
        }

        var previous = frames[index]
        snapshot(previous, start)
        for (i in index + 1 until frames.size) {
            val frame = frames[i]
            if (frame.timestampMs >= end) break
            val before = previous.screen
            val after = frame.screen
            if (before == null || after == null || !previous.sameSize(frame)) {
                snapshot(frame, frame.timestampMs)
            } else {
                val mutation = diffScreens(before, after, images)
                if (mutation != null) screenEvents.add(event(3, mutation, frame.timestampMs))
            }
            previous = frame
        }

        val pointerEvents = ArrayList<Map<String, Any?>>()
        for (p in pointers) {
            if (p.timestampMs >= start && p.timestampMs < end) pointerEvents(p, pointerEvents)
        }
        val events = merge(screenEvents, pointerEvents)
        if ((events.last()["timestamp"] as Long) < end) {
            // The screen stayed as it was until the clip ends: the replay's
            // timeline runs to then.
            events.add(event(5, linkedMapOf("tag" to "traceway.end", "payload" to emptyMap<String, Any?>()), end))
        }
        val bytes = Json.stringify(events).length
        if (debug) {
            val (main, total) = pacer.averagesMs()
            log(
                "Traceway: wireframe clip of ${events.size} events, ${bytes / 1024}KB, " +
                    "${(end - start) / 1000.0}s (${String.format(java.util.Locale.US, "%.2f", main)} ms on the main thread, " +
                    "${String.format(java.util.Locale.US, "%.2f", total)} ms in all per capture over ${pacer.captures})",
            )
        }
        return SessionRecordingPayload(
            clipId = clipId,
            events = events,
            startedAtMs = start,
            endedAtMs = end,
            approxBytes = bytes,
        )
    }

    /** Average main-thread time of a capture, in milliseconds; for the debug log and tests. */
    val averageCaptureMs: Double
        get() = pacer.averagesMs().first

    companion object {
        private const val MAX_POINTERS = 4000
        private const val MOVE_INTERVAL_MS = 50L

        /** A screen nothing marked dirty for this long is at rest (a scroll that settled). */
        const val SETTLE_MS = 150L

        /**
         * The recorder of this app's windows on the device. Call [attach]
         * with the application to follow activities and the foreground, or
         * call [setForeground] and [addActivity] from your own lifecycle
         * callbacks.
         */
        fun create(
            context: Context,
            maxFrames: Int,
            fps: Int,
            debug: Boolean = false,
            clock: () -> Long = System::currentTimeMillis,
            captureThread: MainThread = CaptureThread,
        ): WireframeRecorder {
            val source = ViewFrameSource(WireframeRoots(), context.applicationContext ?: context, debug)
            return WireframeRecorder(maxFrames, fps, source, AndroidMainThread, clock, debug, captureThread = captureThread)
        }

        private fun event(type: Int, data: Map<String, Any?>, timestamp: Long): Map<String, Any?> =
            linkedMapOf("type" to type, "data" to data, "timestamp" to timestamp)

        /** The index of the frame showing at [at]: the last one taken at or before it, or -1. */
        private fun frameAt(frames: List<WireframeFrame>, at: Long): Int {
            for (i in frames.indices.reversed()) {
                if (frames[i].timestampMs <= at) return i
            }
            return -1
        }

        private fun merge(a: List<Map<String, Any?>>, b: List<Map<String, Any?>>): ArrayList<Map<String, Any?>> {
            val out = ArrayList<Map<String, Any?>>(a.size + b.size)
            var i = 0
            var j = 0
            while (i < a.size || j < b.size) {
                if (j >= b.size || (i < a.size && (a[i]["timestamp"] as Long) <= (b[j]["timestamp"] as Long))) {
                    out.add(a[i++])
                } else {
                    out.add(b[j++])
                }
            }
            return out
        }

        private fun pointerEvents(p: WireframePointer, out: MutableList<Map<String, Any?>>) {
            val ms = p.timestampMs
            val x = Math.round(p.x)
            val y = Math.round(p.y)
            fun interaction(type: Int): Map<String, Any?> = event(
                3,
                linkedMapOf(
                    "source" to 2,
                    "type" to type,
                    "id" to screenNodeId,
                    "x" to x,
                    "y" to y,
                    "pointerType" to if (p.touch) 2 else 0,
                ),
                ms,
            )
            when (p.kind) {
                WireframePointer.Kind.DOWN -> out.add(interaction(if (p.touch) 7 else 1))
                WireframePointer.Kind.MOVE -> out.add(
                    event(
                        3,
                        linkedMapOf(
                            "source" to if (p.touch) 6 else 1,
                            "positions" to listOf(linkedMapOf("x" to x, "y" to y, "id" to screenNodeId, "timeOffset" to 0)),
                        ),
                        ms,
                    ),
                )
                WireframePointer.Kind.UP -> out.add(interaction(if (p.touch) 9 else 0))
                WireframePointer.Kind.TAP -> {
                    out.add(interaction(if (p.touch) 9 else 0))
                    out.add(interaction(2))
                }
                WireframePointer.Kind.CANCEL -> out.add(interaction(if (p.touch) 10 else 0))
            }
        }

        /** What the replay shows while the app is in the background. */
        internal fun awayScreen(width: Float, height: Float): VNode = VNode.element(
            screenNodeId,
            "div",
            linkedMapOf(
                "id" to "tw",
                "style" to "width:${Math.round(width)}px;height:${Math.round(height)}px;font-family:$SCREEN_FONT;background:#1e1e1e",
            ),
            listOf(
                VNode.element(
                    awayScreenTextBoxId,
                    "div",
                    mapOf("style" to "left:0;top:45%;width:100%;text-align:center;color:#9e9e9e;font-size:14px"),
                    listOf(VNode.text(awayScreenTextId, "App in the background")),
                ),
            ),
        )
    }
}

/**
 * One pointer event kept for clips: where (dp from the screen's top-left)
 * and when a finger or the mouse went down, moved, went up (a [Kind.TAP]
 * when that ended a tap) or was cancelled.
 */
internal class WireframePointer(val kind: Kind, val x: Float, val y: Float, val timestampMs: Long, val touch: Boolean) {
    enum class Kind { DOWN, MOVE, UP, TAP, CANCEL }
}

/**
 * Follows [application]'s activities for [recorder]: their windows are
 * recorded, and the recorder pauses while none is started (the app is in the
 * background). Returns the callbacks, to unregister them.
 */
internal fun WireframeRecorder.attach(application: Application): Application.ActivityLifecycleCallbacks {
    val callbacks = ForegroundTracker(this, application, mainThread)
    application.registerActivityLifecycleCallbacks(callbacks)
    return callbacks
}
