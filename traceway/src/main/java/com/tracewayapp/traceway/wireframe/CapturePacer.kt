package com.tracewayapp.traceway.wireframe

import kotlin.math.max
import kotlin.math.min

/**
 * When the wireframe captures, the same rules on every Traceway SDK:
 *
 * - at most [MAX_FPS] captures a second: a capture starts no sooner than
 *   [minIntervalMs] after the previous one;
 * - only when the screen changed (the caller says whether it is dirty);
 * - never two at once: a tick that comes while a capture runs is dropped,
 *   not queued;
 * - the main-thread reads have a bank of [bankMs] a second: a capture
 *   starts only while the reads of the last second add up to less, and
 *   ticks are dropped until then. A read that alone took longer than the
 *   bank is carried: it counts until it is paid back at the bank's rate
 *   (300 ms of reading holds captures off for 3 s), so slow reads average
 *   out at the bank too. A read is never cut short by the clock; what
 *   bounds one read is the size of the screen (the capture's node cap);
 * - what drives the backoff is the bank and "still processing when the next
 *   tick comes": a tick dropped for either, or a capture slower in all than
 *   the interval, doubles the interval, down to one capture a second
 *   ([maxIntervalMs]);
 * - a main-thread read over [slowReadMs] is only one step down (to twice
 *   the shortest interval), never a reason to stay at the floor: a CI
 *   emulator's reads take 9 to 30 ms;
 * - captures within the bank bring the interval back a quarter at a time.
 *
 * It also keeps what the session reports: the median captures per second
 * (over the seconds the screen was changing) and the ticks dropped. All
 * times come from the caller, so a test runs it on a fake clock; the
 * recorder gives it a clock that only goes forward, not the wall clock.
 * Thread-safe.
 */
internal class CapturePacer(
    val minIntervalMs: Long = 1000L / MAX_FPS,
    val maxIntervalMs: Long = MAX_INTERVAL_MS,
    val bankMs: Long = MAIN_BANK_MS,
    val slowReadMs: Double = SLOW_READ_MS,
) {
    enum class Tick {
        /** Capture now. */
        CAPTURE,

        /** Nothing changed: no capture, and no need to look again until something does. */
        CLEAN,

        /** A capture is still running: this tick is dropped. */
        BUSY,

        /** The main thread's capture time of the last second is spent: this tick is dropped. */
        BANK,
    }

    /** How long after a capture's start the next one may start, now. */
    @get:Synchronized
    var intervalMs: Long = minIntervalMs
        private set

    @get:Synchronized
    var captures = 0L
        private set

    /** Ticks dropped (a capture still running, or the main-thread bank spent) since the last [resetStats]. */
    @get:Synchronized
    var dropped = 0L
        private set

    private var mainNanosSum = 0L
    private var totalNanosSum = 0L

    /** The main-thread reads that still count against the bank: until when (ms) and their time (ns). */
    private val readEnds = ArrayDeque<Long>()
    private val readNanos = ArrayDeque<Long>()

    /** How many seconds had each number of captures (index), over the seconds with a change. */
    private val seconds = LongArray(MAX_PER_SECOND + 1)
    private var second = Long.MIN_VALUE
    private var secondCaptures = 0

    /** A tick at [nowMs]: whether to capture, and if not, why. */
    @Synchronized
    fun tick(nowMs: Long, dirty: Boolean, busy: Boolean): Tick {
        if (!dirty) return Tick.CLEAN
        note(nowMs, captured = false)
        if (busy) {
            dropped++
            backOff()
            return Tick.BUSY
        }
        if (bankUsedNanos(nowMs) >= bankMs * 1_000_000) {
            dropped++
            backOff()
            return Tick.BANK
        }
        return Tick.CAPTURE
    }

    /**
     * The capture that started at [startMs] is done: its main-thread read
     * took [mainNanos], all of it (waiting for the main thread included)
     * [totalNanos]. Lengthens or shortens the interval.
     */
    @Synchronized
    fun captured(startMs: Long, mainNanos: Long, totalNanos: Long) {
        captures++
        mainNanosSum += max(0L, mainNanos)
        totalNanosSum += max(0L, totalNanos)
        val read = max(0L, mainNanos)
        // A read counts for a second, or, over the bank, for as long as the bank takes to pay it back.
        readEnds.addLast(startMs + max(BANK_WINDOW_MS, read / max(1L, bankMs * 1_000_000 / BANK_WINDOW_MS)))
        readNanos.addLast(read)
        note(startMs, captured = true)
        // A slow read is one step down, no more; the bank and late captures are what back off further.
        val floor = if (mainNanos > slowReadMs * 1_000_000) min(maxIntervalMs, minIntervalMs * 2) else minIntervalMs
        intervalMs = when {
            totalNanos > intervalMs * 1_000_000 -> min(maxIntervalMs, intervalMs * 2)
            bankUsedNanos(startMs) < bankMs * 1_000_000 -> max(floor, intervalMs * 3 / 4)
            else -> max(floor, intervalMs)
        }
    }

    /** Still processing at a tick, or the bank spent: twice the interval, down to the floor. */
    private fun backOff() {
        intervalMs = min(maxIntervalMs, intervalMs * 2)
    }

    /** The main-thread time of the reads that count at [nowMs]: those of the second before, and longer ones not paid back yet. */
    private fun bankUsedNanos(nowMs: Long): Long {
        var sum = 0L
        var i = 0
        while (i < readEnds.size) {
            if (readEnds[i] <= nowMs) {
                readEnds.removeAt(i)
                readNanos.removeAt(i)
            } else {
                sum += readNanos[i]
                i++
            }
        }
        return sum
    }

    /** Counts the second of [atMs] as one the screen changed in, and a capture in it when [captured]. */
    private fun note(atMs: Long, captured: Boolean) {
        val s = atMs.floorDiv(1000L)
        if (s != second) {
            closeSecond()
            second = s
            secondCaptures = 0
        }
        if (captured) secondCaptures++
    }

    private fun closeSecond() {
        if (second != Long.MIN_VALUE) seconds[min(secondCaptures, MAX_PER_SECOND)]++
    }

    /** The median captures per second over the seconds the screen changed in, or 0 before any. */
    @Synchronized
    fun medianRate(): Double {
        val counts = seconds.copyOf()
        if (second != Long.MIN_VALUE) counts[min(secondCaptures, MAX_PER_SECOND)]++
        val n = counts.sum()
        if (n == 0L) return 0.0
        fun at(index: Long): Int {
            var seen = 0L
            for (k in counts.indices) {
                seen += counts[k]
                if (seen > index) return k
            }
            return counts.size - 1
        }
        return if (n % 2 == 1L) at(n / 2).toDouble() else (at(n / 2 - 1) + at(n / 2)) / 2.0
    }

    /** The average main-thread read and whole capture, in ms. */
    @Synchronized
    fun averagesMs(): Pair<Double, Double> =
        if (captures == 0L) 0.0 to 0.0 else (mainNanosSum / 1e6 / captures) to (totalNanosSum / 1e6 / captures)

    /** A new session: its rate and drops start from nothing. The interval and the bank go on. */
    @Synchronized
    fun resetStats() {
        captures = 0
        dropped = 0
        mainNanosSum = 0
        totalNanosSum = 0
        seconds.fill(0)
        second = Long.MIN_VALUE
        secondCaptures = 0
    }

    companion object {
        /** The most captures a second, whatever `fps` says. */
        const val MAX_FPS = 5

        /** The slowest the pacer goes when captures fall behind: one a second. */
        const val MAX_INTERVAL_MS = 1000L

        /** Main-thread capture time allowed in any rolling second: 10 % of the main thread. */
        const val MAIN_BANK_MS = 100L
        const val BANK_WINDOW_MS = 1000L

        /** A main-thread read longer than this (half a 60 Hz frame) is falling behind. */
        const val SLOW_READ_MS = 8.0

        private const val MAX_PER_SECOND = 10

        /** `fps` as the recorder takes it: 1 to [MAX_FPS]; 0 or less is the default, [MAX_FPS]. */
        fun clampFps(fps: Int): Int = if (fps <= 0) MAX_FPS else min(fps, MAX_FPS)
    }
}
