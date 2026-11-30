package com.tracewayapp.traceway.replay

/**
 * One screen-recording clip as a recorder produced it: the rrweb events of a
 * wireframe recording, from a full snapshot to the end of the window.
 */
internal class SessionRecordingPayload(
    /** Names the clip while it is assembled; not sent. */
    val clipId: String,
    /** rrweb events (`type`, `data`, `timestamp`), JSON values. */
    val events: List<Map<String, Any?>>,
    /** Wall-clock time (epoch ms) of the first frame in this recording. */
    val startedAtMs: Long?,
    /** Wall-clock time (epoch ms) of the end of this recording. */
    val endedAtMs: Long?,
    /** About how many bytes the events take as JSON, when the recorder measured it. */
    val approxBytes: Int? = null,
)

/**
 * What the replay controller needs from a screen recorder (the wireframe
 * recorder), so tests can stand in for it. Every method may be called from
 * any thread; implementations synchronize themselves.
 */
internal interface ReplaySource {
    val isRunning: Boolean
    fun start()
    fun stop()
    fun clearBuffer()

    /** Whether any frame was captured at or after [sinceMs] and before [untilMs] (null: unbounded). */
    fun hasFrames(sinceMs: Long? = null, untilMs: Long? = null): Boolean

    /**
     * Whether anything was recorded at or after [sinceMs] and before [untilMs]: a frame (the screen changed, or
     * the app left) or a touch. False for a window the screen sat still in, which [hasFrames] is not: the frame
     * showing when the window starts counts there. A streamed segment is uploaded only for a window with changes.
     */
    fun hasChanges(sinceMs: Long, untilMs: Long): Boolean = hasFrames(sinceMs, untilMs)

    /**
     * Makes one clip of what was on screen at or after [sinceMs] and before
     * [untilMs], or null when nothing was. The frames are chosen when this
     * is called; assembling may take a few milliseconds, so call it off the
     * main thread.
     */
    fun captureRecording(clipId: String, sinceMs: Long? = null, untilMs: Long? = null): SessionRecordingPayload?

    /**
     * [captureRecording] for a clip that counts against a session's image
     * budget: the clip carries the [pictures] that budget has room for and
     * notes the new ones in it, and shows a placeholder for the others. A
     * source without pictures makes the clip as it always does.
     */
    fun captureRecording(clipId: String, sinceMs: Long?, untilMs: Long?, pictures: ClipPictures?): SessionRecordingPayload? =
        captureRecording(clipId, sinceMs, untilMs)
}
