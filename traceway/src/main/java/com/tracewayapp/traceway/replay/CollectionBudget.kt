package com.tracewayapp.traceway.replay

import com.tracewayapp.traceway.internal.asJsonObject
import com.tracewayapp.traceway.internal.asLongExact
import com.tracewayapp.traceway.persistence.StateStore

/**
 * The pictures one clip carries, against the session's image budget as it
 * stood when the clip was started ([CollectionBudget.pictures]). The
 * clip's builder asks [take] for each picture it is about to include; a
 * picture counted before rides along, a new one only while it fits. The
 * new ones are counted when the clip is taken for upload
 * ([CollectionBudget.admit]), so a clip that is dropped counts nothing.
 * Used by one thread at a time: the one that assembles the clip.
 */
internal class ClipPictures(private val counted: Set<String>, private val room: Long) {
    /** A picture this clip is the first to carry: its encoded bytes, and how to take it out of the clip again. */
    class New(val bytes: Long) {
        val leaveOut = ArrayList<() -> Unit>()
    }

    /** The pictures this clip is the first to carry, by name. */
    val new = LinkedHashMap<String, New>()
    private var newBytes = 0L

    /**
     * Whether the clip may carry the picture [name] of [bytes] encoded
     * bytes: one counted before, one this clip already took, or a new one
     * that fits with what the clip took so far. [leaveOut] takes this copy
     * of a new picture out of the clip, should another clip use the room
     * first.
     */
    fun take(name: String, bytes: Long, leaveOut: () -> Unit): Boolean {
        if (name in counted) return true
        var taken = new[name]
        if (taken == null) {
            if (newBytes + bytes > room) return false
            taken = New(bytes)
            new[name] = taken
            newBytes += bytes
        }
        taken.leaveOut.add(leaveOut)
        return true
    }

    /** The clip carries no picture after all (it went over its own limit of inline image data). */
    fun clear() {
        new.clear()
        newBytes = 0
    }
}

/**
 * Bounds what replay uploads per session, as the browser SDK does: 50 MiB
 * and 10,000 events. A streaming capture that runs for hours stops
 * uploading once a session has used its budget; the counts are reported on
 * the session's lifecycle events. The pictures replay records have a
 * budget of their own inside it, 4 MiB of encoded image data per session,
 * which counts the pictures that leave the device: each once, when the
 * first segment that carries it is admitted ([admit]). A picture that is
 * encoded and never uploaded (a session that buffers) counts nothing. Kept
 * in the [StateStore], so a restart inside the session goes on counting.
 * Thread-safe.
 */
internal class CollectionBudget(
    val maxBytes: Long = 50L * 1024 * 1024,
    val maxEvents: Long = 10_000,
    store: StateStore? = null,
    val maxImageBytes: Long = DEFAULT_MAX_IMAGE_BYTES,
) {
    private class Usage(val id: String?) {
        var bytes = 0L
        var events = 0L
        var dropped = 0L
        var imageBytes = 0L
        val countedPictures = HashSet<String>()
    }

    // The last segment of the previous session can finish after the next
    // one starts. Only the current session owns the persisted counters.
    private var current: Usage? = null
    private var previous: Usage? = null
    private val unscoped = Usage(null)
    private var managed = false

    /** Called (without the budget's lock) when a segment was refused: the session used its budget. */
    @Volatile
    var onRejected: (() -> Unit)? = null

    @Volatile
    var store: StateStore? = store
        set(value) {
            synchronized(this) {
                field = value
                // Counts saved for the session are read from the new store.
                current = null
                previous = null
                managed = false
            }
        }

    /**
     * Counts a segment of [bytes] and [events] that is taken for upload;
     * false when the session has no room for it. With it go the [pictures]
     * the segment is the first to carry, each once per session. One that
     * no longer fits (another segment, admitted while this one was
     * assembled, used the room) is taken out of the segment: the 4 MiB are
     * never passed. A segment that is refused counts no picture.
     */
    fun admit(sessionId: String?, bytes: Long, events: Int = 1, pictures: ClipPictures? = null): Boolean {
        val admitted = synchronized(this) {
            val usage = find(sessionId) ?: if (!managed && sessionId != null) select(sessionId) else null
            if (usage == null) {
                // Older than the previous session: its remaining allowance is unknown.
                false
            } else if (bytes > maxBytes - usage.bytes || events > maxEvents - usage.events) {
                // A corrupt saved counter must never wrap into a negative count.
                if (events <= Long.MAX_VALUE - usage.dropped) usage.dropped += events
                save(usage)
                false
            } else {
                usage.bytes += bytes
                usage.events += events
                if (pictures != null) {
                    for ((name, picture) in pictures.new) {
                        if (name in usage.countedPictures) continue
                        if (picture.bytes > maxImageBytes - usage.imageBytes) {
                            for (leaveOut in picture.leaveOut) leaveOut()
                            continue
                        }
                        usage.countedPictures.add(name)
                        usage.imageBytes += picture.bytes
                    }
                }
                save(usage)
                true
            }
        }
        if (!admitted) {
            try {
                onRejected?.invoke()
            } catch (_: Throwable) {
            }
        }
        return admitted
    }

    /** The session manager selects the active session before any capture. */
    @Synchronized
    fun use(sessionId: String) {
        managed = true
        select(sessionId)
    }

    private fun select(id: String): Usage {
        current?.takeIf { it.id == id }?.let { return it }
        val next = previous?.takeIf { it.id == id } ?: read(id)
        previous = current
        current = next
        return next
    }

    private fun find(id: String?): Usage? = when (id) {
        null -> unscoped
        current?.id -> current
        previous?.id -> previous
        else -> null
    }

    private fun counts(id: String?): Usage = find(id) ?: read(id)

    /** Whether [sessionId] may still record a new picture: the pictures it uploaded are under its image budget. */
    @Synchronized
    fun hasImageRoom(sessionId: String?): Boolean = counts(sessionId).imageBytes < maxImageBytes

    /** What a clip of [sessionId] that is started now may carry in pictures. */
    @Synchronized
    fun pictures(sessionId: String?): ClipPictures {
        val usage = counts(sessionId)
        return ClipPictures(HashSet(usage.countedPictures), maxImageBytes - usage.imageBytes)
    }

    private fun read(id: String?): Usage = saved(id) ?: Usage(id)

    private fun saved(id: String?): Usage? {
        val saved = store?.get(STORE_KEY).asJsonObject() ?: return null
        if (id == null || saved["sessionId"] != id) return null
        fun read(key: String): Long = saved[key].asLongExact()?.takeIf { it >= 0 } ?: 0L
        return Usage(id).apply {
            bytes = read("bytes")
            events = read("events")
            dropped = read("dropped")
            imageBytes = read("imageBytes")
        }
    }

    private fun save(usage: Usage) {
        if (usage !== current) return
        store?.set(
            STORE_KEY,
            linkedMapOf(
                "sessionId" to usage.id, "bytes" to usage.bytes, "events" to usage.events,
                "dropped" to usage.dropped, "imageBytes" to usage.imageBytes,
            ),
        )
    }

    /** Whether [sessionId] has uploaded any replay. */
    @Synchronized
    fun hasUploaded(sessionId: String): Boolean = counts(sessionId).events > 0

    /** Counts an earlier run saved for [sessionId], if any. Does not change the active session. */
    @Synchronized
    fun savedSnapshot(sessionId: String): Map<String, Long>? = saved(sessionId)?.snapshot()

    /** The counts of [sessionId], as session event attributes. */
    @Synchronized
    fun snapshot(sessionId: String?): Map<String, Long> = counts(sessionId).snapshot()

    private fun Usage.snapshot() = linkedMapOf(
        "traceway.collection.bytes" to bytes,
        "traceway.collection.events" to events,
        "traceway.collection.dropped" to dropped,
        "traceway.collection.max_bytes" to maxBytes,
        "traceway.collection.max_events" to maxEvents,
        "traceway.replay.image_bytes" to imageBytes,
    )

    companion object {
        private const val STORE_KEY = "budget"
        const val DEFAULT_MAX_IMAGE_BYTES = 4L * 1024 * 1024
    }
}
