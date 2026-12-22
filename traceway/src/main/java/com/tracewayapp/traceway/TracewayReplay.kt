package com.tracewayapp.traceway

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.tracewayapp.traceway.core.Mode
import com.tracewayapp.traceway.core.destinationDigest
import com.tracewayapp.traceway.core.resolveEndpoints
import com.tracewayapp.traceway.internal.DeviceInfoCollector
import com.tracewayapp.traceway.internal.ExecutorScheduler
import com.tracewayapp.traceway.internal.HttpTransport
import com.tracewayapp.traceway.internal.ProcessName
import com.tracewayapp.traceway.internal.TaskScheduler
import com.tracewayapp.traceway.internal.UrlConnectionTransport
import com.tracewayapp.traceway.replay.ReplayEngine
import com.tracewayapp.traceway.replay.ReplaySource
import com.tracewayapp.traceway.wireframe.MainThread
import java.io.File

/**
 * What [TracewayReplay.start] needs: the project's [token] and, for a
 * self-hosted server, its [baseUrl] (`https://traceway.mycompany.com`;
 * null or blank is Traceway Cloud). Clips are posted to
 * `<baseUrl>/api/recordings`.
 *
 * [fps] is the most captures a second (5 at most) and [maxBufferFrames] the
 * frames kept on the device, as in [TracewayOptions]. With [persistToDisk]
 * the segment counter of the session and the clips a dying process could
 * not send are kept under `no_backup/traceway_replay`; without it nothing
 * is written.
 */
class TracewayReplayOptions @JvmOverloads constructor(
    val token: String?,
    val baseUrl: String? = null,
    val fps: Int = 5,
    val maxBufferFrames: Int = 150,
    val debug: Boolean = false,
    val persistToDisk: Boolean = true,
)

/** Receives the taps of [TracewayReplay.tapListener], on the main thread. */
fun interface TracewayTapListener {
    fun onTap(tap: TracewayTap)
}

/**
 * A tap, as a client started with [Traceway.init] records one: where
 * ([x], [y], dp from the screen's top-left) and on what: the control that
 * handled it, as a CSS-like [selector], its type ([tag]), its [id], the
 * [text] it shows and its [label] (content description). Inside a mask
 * [text] and [label] are null; all five are when the tap landed on nothing
 * that can be named.
 */
class TracewayTap(
    val x: Float,
    val y: Float,
    val selector: String?,
    val tag: String?,
    val id: String?,
    val text: String?,
    val label: String?,
)

/**
 * Session replay on its own, for an SDK that brings its own telemetry
 * (React Native): the wireframe recorder of this SDK and the upload of its
 * clips, without anything else of it. No OpenTelemetry providers, no remote
 * settings, no crash or ANR handlers, no metrics and no sessions are
 * started; the caller names the session ([setSession]), says how to record
 * ([apply]) and when to upload a clip ([flush]).
 *
 * One engine per process. It must not run next to a client started with
 * [Traceway.init] that records the screen ([TracewayOptions.screenCapture],
 * on by default): that client records the screen already, and [start] then
 * returns false. An app that starts both passes `screenCapture = false` to
 * [Traceway.init].
 *
 * Every method is a no-op before [start] and after [stop], may be called
 * from any thread, and never throws into the app.
 */
object TracewayReplay {
    private const val TAG = "Traceway"

    @Volatile
    private var engine: ReplayEngine? = null

    /**
     * Starts recording [application]'s windows; replay stays off until
     * [apply] turns it on. Returns true when the engine runs (it was
     * running already included: the first call's options stay), false when
     * it cannot: no token, an invalid [TracewayReplayOptions.baseUrl], a
     * null argument, or a client started with [Traceway.init] that records
     * the screen itself.
     *
     * The call itself touches no disk: the engine reads its state on a
     * thread of its own, and does what [setSession] and [apply] say in the
     * meantime once it has. Off the main thread, the recorder's hooks are
     * installed by a task posted to it.
     */
    @JvmStatic
    fun start(application: Application?, options: TracewayReplayOptions?): Boolean =
        guarded("TracewayReplay.start", false) { startEngine(application, options, null) }

    /** [start] against [overrides], for tests. */
    @VisibleForTesting
    internal fun start(application: Application?, options: TracewayReplayOptions, overrides: TracewayReplayOverrides): Boolean =
        guarded("TracewayReplay.start", false) { startEngine(application, options, overrides) }

    private fun startEngine(application: Application?, options: TracewayReplayOptions?, overrides: TracewayReplayOverrides?): Boolean {
        synchronized(this) {
            if (engine != null) return true
            if (options == null || (application == null && overrides == null)) return false
            if (options.debug) Guard.debug = true
            val token = options.token?.trim().orEmpty()
            if (token.isEmpty()) {
                warn("Traceway replay is not running: TracewayReplayOptions has no token")
                return false
            }
            if (TracewayClient.instance?.recordsScreen == true) {
                // Two recorders would read the screen twice on the main thread and upload it twice.
                if (options.debug) debug("Traceway replay is not running: Traceway.init already records the screen (screenCapture)")
                return false
            }
            val recordings = try {
                resolveEndpoints(options.baseUrl?.takeIf { it.isNotBlank() } ?: TracewayOptions.DEFAULT_BASE_URL).recordings
            } catch (e: IllegalArgumentException) {
                warn("Traceway replay is not running: ${e.message}")
                return false
            }
            val directory = when {
                overrides != null -> overrides.stateDirectory
                options.persistToDisk && application != null -> stateDirectory(application, destinationDigest(listOf("replay", recordings, token)))
                else -> null
            }
            val scheduler = overrides?.scheduler ?: ExecutorScheduler()
            val created = try {
                ReplayEngine(
                    recordingsUrl = recordings,
                    token = token,
                    fps = options.fps,
                    maxBufferFrames = options.maxBufferFrames,
                    debug = options.debug,
                    scheduler = scheduler,
                    http = overrides?.http ?: UrlConnectionTransport,
                    directory = directory,
                    captureThread = overrides?.captureThread,
                )
            } catch (e: Throwable) {
                if (overrides?.scheduler == null) guarded("TracewayReplay.start") { scheduler.shutdown() }
                throw e
            }
            engine = created
            val source = overrides?.source
            if (source != null) {
                guarded("TracewayReplay source") { created.attach(source) }
            } else if (application != null && overrides?.instrument != false) {
                onMain { created.instrument(application) }
            }
            // Only under the SDK's own directory: a directory a test gave has neighbours that are not the engine's.
            if (overrides == null) scheduler.io { guarded("replay expiry") { created.pruneOtherDestinations() } }
            return true
        }
    }

    /** Whether [start] succeeded and [stop] was not called since. */
    @JvmStatic
    val isRunning: Boolean
        get() = engine != null

    /**
     * The session whose screen is recorded from now on; null when there is
     * none (the previous one ended). When the id changes, a streaming
     * session's last seconds are uploaded as its last segment. The segments
     * of a session are numbered from 0, and go on where they stopped when
     * the same id is set again after a restart of the app. If that
     * counter is damaged, streaming waits for a new id.
     */
    @JvmStatic
    fun setSession(sessionId: String?) = guarded("TracewayReplay.setSession") { engine?.setSession(sessionId) }

    /**
     * How to record from now on. [mode] is `"off"` (nothing is recorded or
     * kept), `"buffer"` (the last frames are kept on the device and uploaded
     * only by [flush]) or `"stream"` (the session is uploaded as consecutive
     * segments); [maxAgeMs] caps how far back a [flush] reaches; a session
     * that is not [sessionSampled] buffers where it would stream.
     * [maskAllInputs] masks what is typed into text fields; [images] is
     * `"off"`, `"wifi"` or `"always"`: when pictures are recorded rather
     * than placeholders. An unknown [mode] or [images] is `"off"`. When
     * masking or the image policy becomes stricter, what was recorded
     * before is dropped.
     */
    @JvmStatic
    fun apply(mode: String?, maxAgeMs: Long, sessionSampled: Boolean, maskAllInputs: Boolean, images: String?) =
        guarded("TracewayReplay.apply") {
            engine?.apply(
                Mode.from(mode) ?: Mode.OFF,
                maxAgeMs = maxOf(0L, maxAgeMs),
                sessionSampled = sessionSampled,
                maskAllInputs = maskAllInputs,
                images = TracewayImagePolicy.from(images) ?: TracewayImagePolicy.OFF,
            )
        }

    /**
     * Uploads the last [lookbackMs] as a clip: the clip of [exceptionId]
     * when one is given, else part of the session. Returns false when no
     * clip can be made (replay is off, nothing was recorded, or neither a
     * session nor an exception to attach it to). With [sync] the clip is
     * assembled on the calling thread and saved for the next [start].
     * The next call to [apply] determines which saved clips can be sent.
     * If the clip cannot be saved, the engine tries a live upload. In
     * the first moments after [start], while the engine's state is being
     * read, no clip is made.
     */
    @JvmStatic
    @JvmOverloads
    fun flush(lookbackMs: Long, exceptionId: String?, sync: Boolean = false): Boolean =
        guarded("TracewayReplay.flush", false) { engine?.flush(lookbackMs, exceptionId, sync) ?: false }

    /** The name of the screen on top, the address (`href`) of the frames recorded from now on. */
    @JvmStatic
    fun setScreenName(name: String?) = guarded("TracewayReplay.setScreenName") { engine?.setScreenName(name) }

    /**
     * Counters for the session's events, as a full client reports them: how
     * much of its replay budget the session used and what was dropped
     * (`traceway.collection.bytes`, `.events`, `.dropped`, `.max_bytes`,
     * `.max_events`, `traceway.replay.image_bytes`), the segments given up
     * (`traceway.replay.failed_segments`) and how the recorder captured
     * (`traceway.replay.capture_rate`, `traceway.replay.dropped_captures`).
     * Values are `Long` or `Double`. Empty when the engine does not run.
     */
    @JvmStatic
    fun stats(): Map<String, Any> = guarded("TracewayReplay.stats", emptyMap()) { engine?.stats() ?: emptyMap() }

    /**
     * Waits up to [timeoutMs] until the clips being assembled were sent or
     * given up; true when that happened in time. It blocks: not for the
     * main thread.
     */
    @JvmStatic
    fun drain(timeoutMs: Long): Boolean = guarded("TracewayReplay.drain", false) { engine?.drain(timeoutMs) ?: false }

    /**
     * Stops recording and removes every hook. A streaming session's last
     * seconds are still uploaded; what cannot be sent now is kept for the
     * next [start]. [start] may be called again afterwards.
     */
    @JvmStatic
    fun stop() = guarded("TracewayReplay.stop") {
        val stopping = synchronized(this) { engine.also { engine = null } }
        stopping?.stop()
    }

    /**
     * The device and OS as the resource attributes every Traceway SDK sends
     * (`os.name`, `os.version`, `device.model.identifier`, ...), for the
     * caller's own telemetry. Works without [start].
     */
    @JvmStatic
    fun deviceAttributes(context: Context?): Map<String, String> =
        guarded("TracewayReplay.deviceAttributes", emptyMap()) {
            if (context == null) emptyMap() else DeviceInfoCollector.collect(context)
        }

    /**
     * Called on the main thread for every tap while the engine runs,
     * whatever the replay mode. Null by default.
     */
    @JvmStatic
    @Volatile
    var tapListener: TracewayTapListener? = null

    /**
     * Describes views the recorder cannot read by itself; see
     * [TracewayViewDescriber]. One for the process: it applies to this
     * engine and to the recorder of a client started with [Traceway.init].
     */
    @JvmStatic
    var viewDescriber: TracewayViewDescriber?
        get() = TracewayViewDescribers.current
        set(value) {
            TracewayViewDescribers.current = value
        }

    /**
     * Where the engine keeps its state: `no_backup/traceway_replay/<key>`,
     * one directory per token and server, apart from `traceway_v2`, which a
     * full client prunes. Only the path: it is made by the first write, on
     * the engine's threads.
     */
    private fun stateDirectory(app: Application, key: String): File? = try {
        val name = ProcessName.stateDirectoryName(app, "traceway_replay")
        val dataDir = app.applicationInfo?.dataDir
        val root = if (dataDir != null) File(File(dataDir, "no_backup"), name) else File(app.noBackupFilesDir ?: app.filesDir, name)
        File(root, key)
    } catch (_: Throwable) {
        null
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        val main = Looper.getMainLooper()
        if (main == null || Looper.myLooper() == main) {
            guarded("TracewayReplay hooks") { block() }
        } else {
            Handler(main).post { guarded("TracewayReplay hooks") { block() } }
        }
    }

    private fun warn(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: Throwable) {
        }
    }

    private fun debug(message: String) {
        try {
            Log.d(TAG, message)
        } catch (_: Throwable) {
        }
    }

    /** Forgets the engine as when Android kills the process: nothing is cut, flushed or stopped. */
    @VisibleForTesting
    internal fun killForTest() {
        synchronized(this) { engine = null }
    }
}

/** Replaces what the replay engine takes from the platform and the network, so tests run it on their own clock. */
@VisibleForTesting
internal class TracewayReplayOverrides(
    val scheduler: TaskScheduler? = null,
    val http: HttpTransport? = null,
    /** The origin of clips instead of the wireframe recorder; no hook is installed then. */
    val source: ReplaySource? = null,
    /** `null` keeps state in memory only. */
    val stateDirectory: File? = null,
    /** Whether the recorder, the touch tracker and the lifecycle callbacks are installed (when there is no [source]). */
    val instrument: Boolean = true,
    /** The recorder's capture thread instead of the process's own, which does not outlive a Robolectric test. */
    val captureThread: MainThread? = null,
)
