package com.tracewayapp.traceway.core

internal class BufferEntry<T>(
    val timeMs: Long,
    val signal: String,
    val bytes: Int,
    val item: T,
)

/**
 * Telemetry held on the device until a trigger or capture asks for it.
 * Bounded by total size and by age; the oldest entries go first.
 *
 * Not thread-safe: the client calls it under its lock.
 */
internal class RingBuffer<T>(
    private var maxBytes: Long,
    private var maxAgeMs: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Oldest first. A deque: the oldest entries leave from its head without the rest being copied. */
    private var entries = ArrayDeque<BufferEntry<T>>()
    var totalBytes: Long = 0
        private set
    var evictedCount: Int = 0
        private set

    val length: Int get() = entries.size

    /** The most bytes it holds. */
    val limitBytes: Long get() = maxBytes

    fun configure(maxBytes: Long, maxAgeMs: Long) {
        this.maxBytes = maxBytes
        this.maxAgeMs = maxAgeMs
        trim()
    }

    fun push(entry: BufferEntry<T>) {
        entries.add(entry)
        totalBytes += entry.bytes
        trim()
    }

    /** Removes and returns the entries inside the window whose signal is selected, oldest first. `null` selects every signal. */
    fun take(sinceMs: Long, signals: Set<String>?, untilMs: Long? = null): List<BufferEntry<T>> {
        trim()
        val taken = ArrayList<BufferEntry<T>>()
        val kept = ArrayDeque<BufferEntry<T>>()
        for (entry in entries) {
            if (entry.timeMs >= sinceMs &&
                (untilMs == null || entry.timeMs <= untilMs) &&
                (signals == null || entry.signal in signals)
            ) {
                taken.add(entry)
                totalBytes -= entry.bytes
            } else {
                kept.add(entry)
            }
        }
        entries = kept
        return taken
    }

    fun snapshot(): List<BufferEntry<T>> {
        trim()
        return ArrayList(entries)
    }

    fun retain(keep: (BufferEntry<T>) -> Boolean) {
        val kept = ArrayDeque<BufferEntry<T>>()
        var bytes = 0L
        for (entry in entries) {
            if (keep(entry)) {
                kept.add(entry)
                bytes += entry.bytes
            }
        }
        entries = kept
        totalBytes = bytes
    }

    fun clear() {
        entries = ArrayDeque()
        totalBytes = 0
    }

    private fun trim() {
        val cutoff = now() - maxAgeMs
        // A full buffer evicts on nearly every push, on the caller's thread: each eviction takes the head off,
        // whatever the buffer holds (copying the rest took 0.2 ms a push at the 64 MiB a dashboard may set).
        while (entries.isNotEmpty() && (totalBytes > maxBytes || entries.first().timeMs < cutoff)) {
            totalBytes -= entries.removeFirst().bytes
            evictedCount++
        }
    }
}
