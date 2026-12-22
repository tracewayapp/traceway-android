package com.tracewayapp.traceway.session

import com.tracewayapp.traceway.core.Ids
import com.tracewayapp.traceway.internal.Cancellable
import com.tracewayapp.traceway.internal.TaskScheduler
import com.tracewayapp.traceway.internal.asJsonObject
import com.tracewayapp.traceway.internal.asLongExact
import com.tracewayapp.traceway.persistence.StateStore

/** Recordings are keyed by session and int32 index. Guessing zero for a damaged counter overwrites the first file. */
internal fun restoredSegmentIndex(stored: Map<String, Any?>): Int? {
    val index = stored["segmentIndex"].asLongExact() ?: return null
    return if (index in 0L until Int.MAX_VALUE.toLong()) index.toInt() else null
}

internal class SessionInfo(
    val id: String,
    val startedAtMs: Long,
    /** A session an earlier run of the app left open, found over at this start: it is only ended. */
    val earlierRun: Boolean = false,
    /** What [SessionManager.save] kept with it, for an earlier run's session. */
    val saved: Map<String, Any?>? = null,
)

/**
 * One session per app run, ended after [inactivityMs] without user activity
 * or [maxDurationMs] in total. A restart or a return from the background
 * inside the inactivity window continues the same session. A session an
 * earlier run left open (the app was killed in the background, as most
 * mobile sessions end) and that is over by the next start is ended first,
 * at its last activity, with what was [save]d with it; then the next one
 * starts. A start in the background (a process Android started for a push,
 * a job or a broadcast) is not the user: it continues a session still open
 * without counting as activity, and starts none.
 *
 * Not thread-safe: the client calls it under its lock, and the 30 s check
 * runs through [locked], which takes that lock. The callbacks run on the
 * caller's thread, inside that lock.
 */
internal class SessionManager(
    private val store: StateStore,
    private val scheduler: TaskScheduler,
    private val onStart: (session: SessionInfo, resumed: Boolean) -> Unit,
    private val onEnd: (session: SessionInfo, endedAtMs: Long) -> Unit,
    val inactivityMs: Long = DEFAULT_INACTIVITY_MS,
    val maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    /** Runs the periodic check; the client passes one that takes its lock. */
    private val locked: (() -> Unit) -> Unit = { it() },
    private val reportingEnabled: () -> Boolean = { true },
    private val now: () -> Long = scheduler::now,
) {
    companion object {
        const val DEFAULT_INACTIVITY_MS = 15L * 60 * 1000
        const val DEFAULT_MAX_DURATION_MS = 60L * 60 * 1000
        const val CHECK_INTERVAL_MS = 30_000L
        private const val STORE_KEY = "session"
    }

    @Volatile
    private var session: SessionInfo? = null
    private var saved: Map<String, Any?>? = null
    private var lastActivityMs = 0L
    private var segmentIndex = 0
    private var lastPersistMs = 0L
    private var timer: Cancellable? = null
    private var generation = 0
    private var started = false
    private var unreported = false

    val current: SessionInfo? get() = session
    val currentId: String? get() = session?.id

    /**
     * [background] when the app is known to be in the background as the SDK
     * starts: nobody is in it, so the start is not activity. A stored
     * session still inside its window goes on with the last activity it was
     * stored with (the check ends it when that window is over), and no
     * session is started: the next activity ([markActivity]) starts one.
     */
    fun start(background: Boolean = false) {
        if (started) return
        started = true
        open(background)
        scheduleCheck(++generation)
    }

    /** A clean shutdown has already reported the end, but a quick restart can still resume. */
    fun stop(ended: Boolean = false) {
        started = false
        generation++
        timer?.cancel()
        timer = null
        persist(ended)
        session = null
    }

    private fun scheduleCheck(gen: Int) {
        timer = scheduler.schedule(CHECK_INTERVAL_MS) {
            locked {
                if (started && gen == generation) {
                    check()
                    scheduleCheck(gen)
                }
            }
        }
    }

    /**
     * Keeps the session as it is now (its last activity, and [attributes]
     * when given) in the store, where a later run finds it if this process
     * is killed.
     */
    fun save(attributes: Map<String, Any?>? = null) {
        if (attributes != null) saved = attributes
        persist()
    }

    /**
     * The app went to the background: the user was in it until now, which
     * is the session's last activity (and, if it is not opened again in
     * time, its end). An expired session is ended; none is started.
     */
    fun leave() {
        if (!started) return
        check()
        if (session == null) return
        lastActivityMs = now()
        persist()
    }

    /** Next index for a replay segment of this session. */
    fun nextSegmentIndex(): Int {
        val index = segmentIndex++
        persist()
        return index
    }

    /** Notes user activity; an expired session is replaced first. */
    fun markActivity() {
        if (!started) return
        check()
        if (session == null) open()
        lastActivityMs = now()
        if (lastActivityMs - lastPersistMs > 5000) persist()
    }

    /** Ends an expired session. The next activity starts its successor. */
    fun check() {
        val current = session ?: return
        val now = now()
        val idle = now - lastActivityMs >= inactivityMs
        val tooLong = now - current.startedAtMs >= maxDurationMs
        if (!idle && !tooLong) return
        val endedAt = if (idle) lastActivityMs else current.startedAtMs + maxDurationMs
        session = null
        saved = null
        store.set(STORE_KEY, null)
        onEnd(current, endedAt)
    }

    private fun open(background: Boolean = false) {
        val now = now()
        unreported = !reportingEnabled()
        val stored = store.get(STORE_KEY).asJsonObject()
        var resumed: SessionInfo? = null
        var resumedActivity = now
        // onStart saves a fresh event when reporting is enabled. Reusing the
        // old event on resume could close it later with opted-out activity.
        saved = null
        // Keep correlation while reporting is off, but never backdate a
        // newly reported session to a launch that did not send a start.
        if (stored != null && (unreported || stored["unreported"] != true)) {
            val id = stored["id"] as? String
            val startedAt = stored["startedAtMs"].asLongExact()
            val lastActivity = stored["lastActivityMs"].asLongExact()
            // After a clock correction a stored session may be in the future.
            if (!id.isNullOrEmpty() && startedAt != null && startedAt >= 0 &&
                lastActivity != null && lastActivity in startedAt..now
            ) {
                val index = restoredSegmentIndex(stored)
                if ((!background || stored["ended"] != true) && index != null && now - lastActivity < inactivityMs && now - startedAt < maxDurationMs) {
                    resumed = SessionInfo(id, startedAt)
                    resumedActivity = lastActivity
                    segmentIndex = index
                } else {
                    // Left open by a run that was killed: it ends where it stopped, before its successor starts.
                    store.set(STORE_KEY, null)
                    if (stored["ended"] != true) {
                        val ended = SessionInfo(id, startedAt, earlierRun = true, saved = stored["attributes"].asJsonObject())
                        onEnd(ended, minOf(lastActivity, startedAt + maxDurationMs))
                    }
                }
            }
        }
        if (resumed == null) segmentIndex = 0
        // Started in the background, nobody is in the app: no session starts, and the one still open stays as the
        // user left it.
        if (background && resumed == null) return
        val next = resumed ?: SessionInfo(Ids.uuidv4(), now)
        session = next
        lastActivityMs = if (background) resumedActivity else now
        persist()
        onStart(next, resumed != null)
    }

    private fun persist(ended: Boolean = false) {
        val current = session ?: return
        lastPersistMs = now()
        store.set(
            STORE_KEY,
            linkedMapOf(
                "id" to current.id,
                "startedAtMs" to current.startedAtMs,
                "lastActivityMs" to lastActivityMs,
                "segmentIndex" to segmentIndex,
                "attributes" to saved,
                "ended" to ended,
                "unreported" to unreported,
            ),
        )
    }
}
