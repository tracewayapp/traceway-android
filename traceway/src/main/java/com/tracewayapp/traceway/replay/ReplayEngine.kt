package com.tracewayapp.traceway.replay

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.View
import com.tracewayapp.traceway.TracewayImagePolicy
import com.tracewayapp.traceway.TracewayReplay
import com.tracewayapp.traceway.TracewayTap
import com.tracewayapp.traceway.core.Mode
import com.tracewayapp.traceway.guarded
import com.tracewayapp.traceway.interaction.TapListener
import com.tracewayapp.traceway.interaction.TouchTracker
import com.tracewayapp.traceway.interaction.ViewPath
import com.tracewayapp.traceway.interaction.describeTap
import com.tracewayapp.traceway.internal.AppLifecycle
import com.tracewayapp.traceway.internal.DiskScheduler
import com.tracewayapp.traceway.internal.HttpTransport
import com.tracewayapp.traceway.internal.NetworkState
import com.tracewayapp.traceway.internal.TaskScheduler
import com.tracewayapp.traceway.internal.asJsonObject
import com.tracewayapp.traceway.persistence.StateStore
import com.tracewayapp.traceway.session.restoredSegmentIndex
import com.tracewayapp.traceway.wireframe.CapturePacer
import com.tracewayapp.traceway.wireframe.CaptureThread
import com.tracewayapp.traceway.wireframe.ImageBudget
import com.tracewayapp.traceway.wireframe.MainThread
import com.tracewayapp.traceway.wireframe.WireframeRecorder
import com.tracewayapp.traceway.wireframe.attach
import com.tracewayapp.traceway.wireframe.logDebug
import java.io.File

/**
 * Session replay without the rest of the SDK, behind [TracewayReplay]: the
 * wireframe recorder, the replay controller and the recordings transport,
 * wired as [com.tracewayapp.traceway.TracewayClient] wires them, for an SDK
 * that decides sessions, modes and triggers itself and only tells this
 * engine about them.
 *
 * The session is whatever [setSession] last named. Its segment counter is
 * kept in the engine's own [StateStore], so a session the caller resumes
 * after a restart goes on counting where it stopped. Everything on disk is
 * under [directory], which belongs to one token and server.
 *
 * Making the engine touches no disk: the state is read on the disk thread,
 * and what the caller says meanwhile ([setSession], [apply]) is done, in
 * its order, once it is read. A [flush] before that makes no clip.
 *
 * Thread-safe: the controller is only called under [lock], and its segment
 * timer takes it.
 */
internal class ReplayEngine(
    recordingsUrl: String,
    token: String,
    private val fps: Int,
    private val maxBufferFrames: Int,
    private val debug: Boolean,
    private val scheduler: TaskScheduler,
    http: HttpTransport,
    /** Where the state and the spooled clips are kept; null keeps nothing between runs. */
    private val directory: File?,
    /** The recorder's capture thread, when it is not the process's own (a test's). */
    private val captureThread: MainThread? = null,
) {
    private val lock = Any()
    private val store = StateStore(directory, DiskScheduler(scheduler))
    private val recordings = RecordingsTransport(
        url = recordingsUrl,
        token = token,
        http = http,
        scheduler = scheduler,
        spoolDirectory = directory?.let { File(it, "recordings") },
    )
    private val replay: ReplayController

    /** The session recorded now, readable without the lock (the image budget asks on the capture's threads). */
    @Volatile
    private var sessionId: String? = null
    private var segmentIndex = 0

    @Volatile
    private var screenName: String? = null

    // What the recorder records with, kept for a recorder attached after the settings came.
    private var maskAllInputs = true
    private var images = TracewayImagePolicy.OFF

    private var source: ReplaySource? = null
    private var spoolLoaded = false

    /** Whether the state was read from disk; until then [setSession] and [apply] wait in [waiting]. */
    private var loaded = false
    private val waiting = ArrayList<() -> Unit>()

    @Volatile
    private var stopped = false

    // Installed on the main thread by [instrument].
    private var application: Application? = null
    private var recorderCallbacks: Application.ActivityLifecycleCallbacks? = null
    private var touchTracker: TouchTracker? = null
    private var lifecycle: AppLifecycle? = null
    private var networkState: NetworkState? = null

    private val imageBudget = object : ImageBudget {
        override fun hasRoom(): Boolean = replay.budget.hasImageRoom(sessionId)
    }

    init {
        // A streamed segment must leave before the frame ring wraps.
        val ringMs = maxOf(1, maxBufferFrames) * 1000L / CapturePacer.clampFps(fps)
        replay = ReplayController(
            transport = recordings,
            sessionId = { sessionId },
            nextSegmentIndex = { nextSegmentIndex() },
            scheduler = scheduler,
            segmentMs = (ringMs * 0.8).toLong().coerceIn(200L, 10_000L),
            budget = CollectionBudget(store = store),
            locked = { block -> synchronized(lock) { block() } },
        )
        // Before any write of the store: they are all on this thread.
        scheduler.disk {
            store.load()
            synchronized(lock) {
                loaded = true
                val queued = ArrayList(waiting)
                waiting.clear()
                for (action in queued) guarded("replay start") { action() }
            }
        }
    }

    /** Runs [action] under the lock: now, or once the state is read. Nothing after [stop]. */
    private fun whenLoaded(action: () -> Unit) {
        synchronized(lock) {
            if (stopped) return
            if (loaded) action() else waiting.add { if (!stopped) action() }
        }
    }

    /** Called under the lock, by the controller. Kept with the session on every step, as the session manager does. */
    private fun nextSegmentIndex(): Int {
        val index = segmentIndex++
        saveSession()
        return index
    }

    private fun saveSession() {
        val id = sessionId ?: return
        store.set(KEY_SESSION, linkedMapOf("id" to id, "segmentIndex" to segmentIndex))
    }

    // ---- hooks ------------------------------------------------------------------

    /**
     * Records [app]'s windows: the wireframe recorder, the touches it draws,
     * the taps for [TracewayReplay.tapListener] and the trip to the
     * background. On the main thread.
     */
    fun instrument(app: Application) {
        if (stopped) return
        application = app
        var recorder: WireframeRecorder? = null
        step("replay") {
            if (fps > CapturePacer.MAX_FPS) {
                debugLog("fps $fps is clamped: the wireframe captures at most ${CapturePacer.MAX_FPS} times a second")
            }
            val created = WireframeRecorder.create(
                app,
                maxFrames = maxBufferFrames,
                fps = CapturePacer.clampFps(fps),
                debug = debug,
                clock = scheduler::now,
                captureThread = captureThread ?: CaptureThread,
            )
            created.screenName = { screenName }
            created.images?.let { images ->
                val network = NetworkState(app)
                networkState = network
                images.unmetered = { network.unmetered }
                images.budget = imageBudget
            }
            // The recorder follows the activities and the foreground itself.
            recorderCallbacks = created.attach(app)
            recorder = created
            attach(created)
        }
        step("taps") {
            val tracker = TouchTracker()
            touchTracker = tracker
            recorder?.let { tracker.addPointerListener(it) }
            tracker.addTapListener(object : TapListener {
                override fun onTap(root: View, xPx: Float, yPx: Float, xDp: Float, yDp: Float) = reportTap(root, xPx, yPx, xDp, yDp)
            })
            tracker.install(app)
        }
        step("lifecycle") {
            val life = AppLifecycle(app)
            lifecycle = life
            life.addListener(object : AppLifecycle.Listener {
                override fun onBackground() = leftForeground()
            })
            life.install()
        }
    }

    /** One step of [instrument]: a failure leaves the others in place. */
    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            debugLog("could not install $name: $e")
        }
    }

    /** Uses [source] as the origin of clips: the wireframe recorder, or a test's. */
    fun attach(source: ReplaySource?) {
        synchronized(lock) {
            if (stopped) return
            this.source = source
            (source as? WireframeRecorder)?.let {
                it.maskAllInputs = maskAllInputs
                it.images?.policy = images
            }
            replay.attach(source)
        }
    }

    /** A tap, as the full client records one: the control that handled it, without its text under a mask. */
    private fun reportTap(root: View, xPx: Float, yPx: Float, xDp: Float, yDp: Float) {
        val listener = TracewayReplay.tapListener ?: return
        if (stopped) return
        val target = guarded("replay tap lookup", null) { ViewPath.pathAt(root, xPx, yPx)?.let { describeTap(it) } }
        guarded("TracewayReplay.tapListener") {
            listener.onTap(TracewayTap(xDp, yDp, target?.selector, target?.tag, target?.id, target?.text, target?.label))
        }
    }

    /** The app left the foreground and may be killed there: a streaming session uploads what it has. On the main thread. */
    private fun leftForeground() {
        if (stopped) return
        guarded("replay background") {
            synchronized(lock) { replay.onPaused() }
            scheduler.disk { store.flush() }
        }
    }

    // ---- what the caller decides ------------------------------------------------

    fun setSession(id: String?) = whenLoaded {
        val next = id?.takeIf { it.isNotEmpty() }
        val previous = sessionId
        if (next != previous) {
            // Cut while the counter is still the ended session's.
            if (previous != null) replay.onSessionEnd(previous)
            sessionId = null
            if (next != null) startSession(next)
        }
    }

    private fun startSession(id: String) {
        val stored = store.get(KEY_SESSION).asJsonObject()
        segmentIndex = if (stored != null && stored["id"] == id) {
            restoredSegmentIndex(stored) ?: return
        } else {
            0
        }
        sessionId = id
        saveSession()
        // Its pictures are recorded again, against its own image budget.
        (source as? WireframeRecorder)?.let {
            it.images?.newSession()
            it.pacer.resetStats()
        }
        replay.onSessionStart()
        // The budget counts for this session from here on, with what an earlier run counted for it.
        replay.budget.use(id)
    }

    fun apply(mode: Mode, maxAgeMs: Long, sessionSampled: Boolean, maskAllInputs: Boolean, images: TracewayImagePolicy) = whenLoaded {
        this.maskAllInputs = maskAllInputs
        this.images = images
        // The recorder first: when a setting became stricter the controller has it capture again, masked already.
        (source as? WireframeRecorder)?.let {
            it.maskAllInputs = maskAllInputs
            it.images?.policy = images
        }
        replay.apply(mode, maxAgeMs = maxAgeMs, sessionSampled = sessionSampled, maskAllInputs = maskAllInputs, images = images)
        if (!spoolLoaded) {
            spoolLoaded = true
            // Read even when replay is off so the revoked files are gone at the next start.
            scheduler.io {
                if (!stopped) recordings.loadSpooled { recordedWith ->
                    synchronized(lock) {
                        !stopped && replay.mode != Mode.OFF && replay.permitsRecovery(recordedWith)
                    }
                }
            }
        }
    }

    fun flush(lookbackMs: Long, exceptionId: String?, sync: Boolean): Boolean {
        // A clip for a process about to die is written to disk below, whatever the server answered last.
        if (sync) recordings.keepForSpool = true
        val flushed = try {
            val made = synchronized(lock) {
                if (stopped || !loaded) return false
                replay.flush(lookbackMs, exceptionId?.takeIf { it.isNotEmpty() }, sync = sync)
            }
            if (made && sync) recordings.spool()
            made
        } finally {
            if (sync) recordings.keepForSpool = false
        }
        // A failed disk write leaves no copy for the next run. Give the worker a chance to send it.
        if (sync && flushed && directory != null && recordings.hasUnspooled) recordings.flush()
        return flushed
    }

    fun setScreenName(name: String?) {
        screenName = name?.takeIf { it.isNotEmpty() }
    }

    fun stats(): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        out.putAll(replay.budget.snapshot(sessionId))
        out["traceway.replay.failed_segments"] = recordings.failedSegments.toLong()
        (source as? WireframeRecorder)?.captureReport()?.let { report ->
            for ((key, value) in report) {
                if (value is Number) out[key] = if (value is Double || value is Float) value.toDouble() else value.toLong()
            }
        }
        return out
    }

    fun drain(timeoutMs: Long): Boolean = replay.drainBlocking(timeoutMs)

    // ---- the end ----------------------------------------------------------------

    /**
     * Stops recording and gives back everything [instrument] installed. A
     * streaming session's last seconds are cut into a segment first; the
     * transport then tries once to send what waits, writes the rest to its
     * spool for the next start, and the threads end. Nothing here waits.
     */
    fun stop() {
        synchronized(lock) {
            if (stopped) return
            guarded("replay last segment") { replay.cutNow() }
            stopped = true
            guarded("replay stop") { replay.stop() }
        }
        val main = Looper.getMainLooper()
        if (main == null || Looper.myLooper() == main) uninstall() else Handler(main).post { uninstall() }
        guarded("replay close") {
            scheduler.disk { store.flush() }
            replay.whenEncoded {
                recordings.flush().whenComplete {
                    guarded("replay transport stop") { recordings.stop() }
                    guarded("replay spool") { recordings.spool() }
                    guarded("replay shutdown") { scheduler.shutdown() }
                }
            }
        }
    }

    /** Removes the hooks, each on its own; on the main thread. */
    private fun uninstall() {
        guarded("uninstall replay taps") { touchTracker?.uninstall() }
        guarded("uninstall replay lifecycle") { lifecycle?.uninstall() }
        guarded("uninstall replay recorder") {
            recorderCallbacks?.let { application?.unregisterActivityLifecycleCallbacks(it) }
            recorderCallbacks = null
            (source as? WireframeRecorder)?.dispose()
        }
        guarded("uninstall replay network state") { networkState?.close() }
    }

    /**
     * Removes what an earlier run kept for another token or server once
     * nothing in it was written for a day: it waits that long for its own
     * destination to come back, and is never sent anywhere else. On the I/O
     * pool.
     */
    fun pruneOtherDestinations() {
        val own = directory ?: return
        val cutoff = scheduler.now() - RecordingsTransport.SPOOL_MAX_AGE_MS
        for (dir in own.parentFile?.listFiles() ?: return) {
            if (!dir.isDirectory || dir.name == own.name) continue
            val newest = dir.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L
            if (newest < cutoff) dir.deleteRecursively()
        }
    }

    private fun debugLog(message: String) {
        if (debug) logDebug("Traceway: replay: $message")
    }

    private companion object {
        const val KEY_SESSION = "session"
    }
}
