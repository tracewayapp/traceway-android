package com.tracewayapp.traceway.replay

import com.tracewayapp.traceway.TracewayImagePolicy
import com.tracewayapp.traceway.core.Mode
import com.tracewayapp.traceway.internal.Cancellable
import com.tracewayapp.traceway.internal.TaskScheduler
import com.tracewayapp.traceway.persistence.await
import io.opentelemetry.sdk.common.CompletableResultCode

/**
 * Runs the screen recording according to the replay mode, like the browser
 * SDK runs rrweb:
 *
 * - `OFF` stops recording and forgets the frames.
 * - `BUFFER` keeps the last frames in the recorder's ring buffer and
 *   uploads a clip only when a trigger or capture flushes it.
 * - `STREAM` (a capture or trigger that asks for replay, or a rule)
 *   uploads the session as consecutive segments, one every [segmentMs].
 *   A window in which nothing was recorded (the screen sat still and
 *   nothing touched it) uploads nothing, as the browser SDK sends nothing
 *   for an idle page; the first segment of a stream always goes, so the
 *   replay has the screen the stream started on. Every segment starts
 *   with a full snapshot, so the one after a gap plays on its own.
 *
 * When masking or the image policy becomes stricter, what was recorded
 * before is dropped, as the browser SDK does: the frames held, the clips
 * being assembled and the clips not sent yet.
 *
 * The session's segments never overlap: each starts where the previous one
 * uploaded for the session ended, so the dashboard plays them in a row.
 *
 * Not thread-safe: the client calls it under its lock, and the segment
 * timer runs through [locked], which takes that lock. Clips are assembled
 * ([ReplaySource.captureRecording]) on the I/O pool.
 */
internal class ReplayController(
    val transport: RecordingsTransport,
    private val sessionId: () -> String?,
    private val nextSegmentIndex: () -> Int,
    private val scheduler: TaskScheduler,
    /**
     * How long a streamed segment is. Must stay below the frame ring
     * buffer's length, or frames are evicted before they are uploaded.
     */
    var segmentMs: Long = 8000,
    val budget: CollectionBudget = CollectionBudget(),
    /** Runs the segment timer; the client passes one that takes its lock. */
    private val locked: (() -> Unit) -> Unit = { it() },
) {
    private var source: ReplaySource? = null

    @Volatile
    var mode: Mode = Mode.OFF
        private set
    private var maxAgeMs = 600_000L

    /** What the frames held were recorded with: the strictest until [apply] says otherwise. */
    private var privacy = ReplayPrivacy()
    private var initialPrivacy: ReplayPrivacy? = null

    /** A later relaxation while the disk reader waits cannot reinstate clips refused at startup. */
    fun permitsRecovery(recordedWith: ReplayPrivacy): Boolean =
        (initialPrivacy ?: privacy).permits(recordedWith) && privacy.permits(recordedWith)

    private var segmentTimer: Cancellable? = null
    private var timerGeneration = 0

    /** The end of the last frames uploaded as part of the current session. */
    private var sessionCursor: Long? = null

    /** A segment of the stream was cut since it started: from then on only windows with changes are uploaded. */
    private var streamed = false

    /**
     * The session the stream runs for: the one current when stream mode was applied, or the first to start after.
     * A session that starts while the one before it streamed is not streaming until [apply] says so.
     */
    private var streamSession: String? = null

    private val encodeLock = Object()
    private var encoding = 0
    private val idleWaiters = ArrayList<() -> Unit>()

    fun attach(source: ReplaySource?) {
        val previous = this.source
        if (previous != null && previous !== source) {
            // A detached recorder can miss a policy change before it returns.
            previous.stop()
            previous.clearBuffer()
        }
        if (source == null) stopTimer()
        this.source = source
        sync()
    }

    /**
     * [sessionSampled] is whether the session falls inside
     * `replay.sessionSampleRate`; sessions outside it never stream.
     * [maskAllInputs] and [images] are the settings the source records with
     * from now on (`replay.maskAllInputs`, `replay.images`), already set on
     * it: when one is stricter than before, nothing recorded until now is
     * uploaded and the source takes the screen again.
     */
    fun apply(
        mode: Mode,
        maxAgeMs: Long,
        sessionSampled: Boolean = true,
        maskAllInputs: Boolean = true,
        images: TracewayImagePolicy = TracewayImagePolicy.OFF,
    ) {
        this.maxAgeMs = maxAgeMs
        val next = ReplayPrivacy(maskAllInputs, images)
        if (initialPrivacy == null) initialPrivacy = next
        val stricter = !next.permits(privacy)
        privacy = next
        if (stricter || mode == Mode.OFF) {
            // Revoke pending clips even if the disk reader has not started yet. Attaching
            // a source before the first policy arrives is not itself a revocation.
            transport.discard(unloadedSpool = true)
            if (mode != Mode.OFF) source?.clearBuffer()
        }
        val effective = if (mode == Mode.STREAM && !sessionSampled) Mode.BUFFER else mode
        val previous = this.mode
        if (previous == Mode.STREAM && effective == Mode.BUFFER && sessionId() == streamSession) {
            // What was recorded since the last segment still belongs to the
            // session that was streaming. A session that started since, and
            // does not stream (it is outside the sample), uploads nothing.
            cutSegment()
        }
        this.mode = effective
        streamSession = if (effective == Mode.STREAM) sessionId() else null
        if (effective == Mode.STREAM && previous != Mode.STREAM) {
            val now = scheduler.now()
            val cursor = sessionCursor
            // Right after a lookback flush (a capture), streaming continues
            // where the flushed clip ended; otherwise it starts now.
            if (cursor == null || now - cursor > 1000) {
                sessionCursor = now
                streamed = false
            }
        }
        sync()
    }

    private fun sync() {
        val source = source
        if (mode != Mode.STREAM) stopTimer()
        if (mode == Mode.OFF) {
            if (source?.isRunning == true) source.stop()
            source?.clearBuffer()
            sessionCursor = null
            streamed = false
            return
        }
        if (source == null) return
        if (!source.isRunning) source.start()
        if (mode == Mode.STREAM) startTimer()
    }

    private fun startTimer() {
        if (segmentTimer != null) return
        tick(++timerGeneration)
    }

    private fun tick(gen: Int) {
        segmentTimer = scheduler.schedule(segmentMs) {
            locked {
                if (gen == timerGeneration && segmentTimer != null) {
                    cutSegment(timed = true)
                    if (gen == timerGeneration && segmentTimer != null) tick(gen)
                }
            }
        }
    }

    private fun stopTimer() {
        timerGeneration++
        segmentTimer?.cancel()
        segmentTimer = null
    }

    /**
     * Uploads the frames of the last [lookbackMs]. With [exceptionId] the
     * clip is that exception's; without, it is part of the session (a
     * capture's lookback). Returns false when no clip can be made. [sync]
     * assembles the clip on the calling thread, for a process about to die.
     */
    fun flush(lookbackMs: Long, exceptionId: String?, sync: Boolean = false): Boolean {
        val source = source
        if (mode == Mode.OFF || source == null) return false
        val until = scheduler.now()
        val windowMs = minOf(lookbackMs, maxAgeMs)
        val since = until - windowMs
        val hasException = !exceptionId.isNullOrEmpty()

        if (mode == Mode.STREAM) {
            if (!hasException) {
                // The session already streams; a capture's lookback adds nothing.
                cutSegment()
                return true
            }
            // The exception gets a clip of its own. It is not part of the
            // session, whose segments are streamed anyway.
            if (!source.hasFrames(since, until)) return false
            encode(since, until, exceptionId = exceptionId, sync = sync)
            return true
        }

        val session = sessionId()
        if (session == null && !hasException) return false
        var from = since
        // A cursor after now is from before the wall clock was set back: nothing of this window went up yet.
        val cursor = sessionCursor?.takeIf { it <= until }
        if (session != null && cursor != null && cursor > from) from = cursor
        var clipped = false
        if (hasException && from != since) {
            // Part of the window already went up with the session: the
            // exception still gets a clip of the whole window, outside it.
            if (!source.hasFrames(since, until)) return false
            encode(since, until, exceptionId = exceptionId, sync = sync)
            clipped = true
        }
        if (!source.hasFrames(from, until)) return clipped
        encode(
            from,
            until,
            exceptionId = if (hasException && !clipped) exceptionId else null,
            session = session,
            index = if (session == null) null else nextSegmentIndex(),
            sync = sync,
        )
        if (session != null) {
            sessionCursor = until
            // A stream that starts right after continues this clip.
            streamed = true
        }
        return true
    }

    /**
     * Streams what was recorded since the last segment of the session.
     * [session] overrides the current session, for the one that just ended.
     * A [timed] cut waits while an earlier clip is still being assembled: on
     * a device too slow to keep up the next segment covers more instead of
     * clips piling up in memory. [sync] assembles the segment on the calling
     * thread.
     */
    private fun cutSegment(session: String? = null, timed: Boolean = false, sync: Boolean = false) {
        val source = source
        val id = session ?: sessionId()
        if (source == null || id == null || mode != Mode.STREAM) return
        if (timed && synchronized(encodeLock) { encoding > 0 }) return
        val until = scheduler.now()
        val since = sessionCursor ?: (until - segmentMs)
        sessionCursor = until
        if (since >= until || !source.hasFrames(since, until)) return
        // A still screen: the frame showing is the one the last segment ended on, and uploading it again every
        // window would send the same full snapshot (pictures included) for as long as the session lasts.
        if (streamed && !source.hasChanges(since, until)) return
        streamed = true
        encode(since, until, session = id, index = nextSegmentIndex(), sync = sync)
    }

    private fun encode(
        since: Long,
        until: Long,
        exceptionId: String? = null,
        session: String? = null,
        index: Int? = null,
        sync: Boolean = false,
    ) {
        val source = source ?: return
        val clipId = exceptionId ?: "${session}_$index"
        // An exception's clip outside the session still counts against the
        // budget of the session it happened in.
        val budgetSession = session ?: sessionId()
        val discards = transport.discards
        val recordedWith = privacy
        synchronized(encodeLock) { encoding++ }
        val work = {
            try {
                // The pictures the session's image budget lets this clip carry; the new ones are counted with it below.
                val pictures = budget.pictures(budgetSession)
                val clip = source.captureRecording(clipId, since, until, pictures)
                if (clip != null && clip.events.isNotEmpty() && mode != Mode.OFF && transport.discards == discards) {
                    val segment = RecordingSegment(
                        exceptionId = exceptionId,
                        sessionId = session,
                        segmentIndex = index,
                        events = clip.events,
                        startedAtMs = clip.startedAtMs,
                        endedAtMs = clip.endedAtMs,
                        approxBytes = clip.approxBytes,
                    )
                    if (budget.admit(budgetSession, 256 + segment.bytes, clip.events.size, pictures)) {
                        // Persist the next index before uploading or spooling this segment. If the process
                        // dies before the delayed state write, the next run could overwrite it.
                        if (index != null) budget.store?.flush()
                        // Not queued when what was recorded was discarded while it was assembled.
                        transport.send(listOf(segment), discards, recordedWith)
                    }
                }
            } catch (_: Throwable) {
                // A failed clip loses the clip, never the app.
            } finally {
                encoded()
            }
        }
        if (sync) work() else scheduler.io(work)
    }

    private fun encoded() {
        val waiters: List<() -> Unit>
        synchronized(encodeLock) {
            encoding--
            if (encoding > 0) return
            encodeLock.notifyAll()
            waiters = ArrayList(idleWaiters)
            idleWaiters.clear()
        }
        for (w in waiters) {
            try {
                w()
            } catch (_: Throwable) {
            }
        }
    }

    private fun whenIdle(action: () -> Unit) {
        val now = synchronized(encodeLock) {
            if (encoding == 0) true else {
                idleWaiters.add(action)
                false
            }
        }
        if (now) action()
    }

    /**
     * Runs [action] once no clip is being assembled: at once when none is,
     * else on the thread that finishes the last one. The budget has counted
     * every clip cut before this call by then.
     */
    fun whenEncoded(action: () -> Unit) = whenIdle(action)

    /** The session ended: a streaming one uploads its last segment under the session it belongs to. */
    fun onSessionEnd(endedSessionId: String) {
        cutSegment(session = endedSessionId)
        sessionCursor = null
        streamed = false
    }

    fun onSessionStart() {
        sessionCursor = if (mode == Mode.STREAM) scheduler.now() else null
        streamed = false
        // Stream mode applied before there was a session is this one's.
        if (mode == Mode.STREAM && streamSession == null) streamSession = sessionId()
    }

    /** The app went to the background and may be killed there: a streaming session uploads what it has. */
    fun onPaused() = cutSegment()

    /**
     * The SDK stops or the process is about to die: a streaming session's
     * seconds since its last segment become a segment now, assembled on the
     * calling thread, so that it is counted and can be sent or spooled
     * before the caller goes on.
     */
    fun cutNow() = cutSegment(sync = true)

    /** Completes once the clips being assembled are and the transport tried to send them. */
    fun drain(): CompletableResultCode {
        val result = CompletableResultCode()
        whenIdle { transport.flush().whenComplete { result.succeed() } }
        return result
    }

    /** [drain] and waits up to [timeoutMs]; true when it finished. Do not call it on an I/O thread. */
    fun drainBlocking(timeoutMs: Long): Boolean = drain().await(timeoutMs)

    /**
     * For a process about to die: waits up to [waitForClipsMs] for clips
     * still being assembled, then writes every clip waiting to be sent to
     * the transport's spool. Returns how many batches were written.
     */
    fun spool(waitForClipsMs: Long = 0): Int {
        val deadline = System.currentTimeMillis() + waitForClipsMs
        synchronized(encodeLock) {
            while (encoding > 0) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                try {
                    encodeLock.wait(left)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return transport.spool()
    }

    fun stop() {
        stopTimer()
        source?.stop()
    }
}
