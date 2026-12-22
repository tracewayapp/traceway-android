package com.tracewayapp.traceway.replay

import com.tracewayapp.traceway.TracewayImagePolicy
import com.tracewayapp.traceway.internal.Cancellable
import com.tracewayapp.traceway.internal.HttpTransport
import com.tracewayapp.traceway.internal.Json
import com.tracewayapp.traceway.internal.RefusalGate
import com.tracewayapp.traceway.internal.Rfc3339
import com.tracewayapp.traceway.internal.TaskScheduler
import com.tracewayapp.traceway.internal.gzip
import com.tracewayapp.traceway.persistence.SingleFlight
import com.tracewayapp.traceway.persistence.await
import io.opentelemetry.sdk.common.CompletableResultCode
import java.io.File
import java.io.FileOutputStream

/** Privacy settings at capture time. A crash can postpone the upload until a stricter launch. */
internal data class ReplayPrivacy(
    val maskAllInputs: Boolean = true,
    val images: TracewayImagePolicy = TracewayImagePolicy.OFF,
) {
    fun permits(recorded: ReplayPrivacy): Boolean =
        (!maskAllInputs || recorded.maskAllInputs) && images >= recorded.images
}

internal class RecordingSegment(
    /** The `traceway.exception.id` of the exception this segment is a clip of. */
    val exceptionId: String? = null,
    val sessionId: String? = null,
    val segmentIndex: Int? = null,
    /** rrweb events, JSON values. */
    val events: List<Map<String, Any?>>,
    val startedAtMs: Long? = null,
    val endedAtMs: Long? = null,
    /** Size of the events as JSON when known; see [SessionRecordingPayload.approxBytes]. */
    val approxBytes: Int? = null,
) {
    /** What the segment weighs in the upload queue. */
    val bytes: Long
        get() {
            approxBytes?.let { return it.toLong() }
            var total = 0L
            for (event in events) {
                val data = event["data"]
                if (data is String) total += data.length
            }
            return total
        }

    fun toJson(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        if (exceptionId != null) out["exceptionId"] = exceptionId
        if (sessionId != null) out["sessionId"] = sessionId
        if (segmentIndex != null) out["segmentIndex"] = segmentIndex
        out["events"] = events
        if (startedAtMs != null) out["startedAt"] = Rfc3339.format(startedAtMs)
        if (endedAtMs != null) out["endedAt"] = Rfc3339.format(endedAtMs)
        return out
    }
}

/**
 * Sends replay clips to the dedicated, non-OpenTelemetry recordings
 * endpoint as gzipped `{"segments": [...]}` JSON. Failed batches are
 * retried a few times with growing delays and then dropped, so a server
 * that keeps rejecting them cannot grow memory. What waits is bounded by
 * [maxQueuedBytes] too: a device that streams while offline drops its
 * oldest segments.
 *
 * After a 401, 403 or 404 the transport pauses ([RefusalGate]): what waits
 * in memory only is given up with the refused batch, and so is what is
 * handed over during the pause, at once and without a request. A batch
 * that is in the spool as well waits on, in the spool and here: it is
 * tried after the pause, or by the next start.
 *
 * A process about to die writes what waits to [spoolDirectory] ([spool]);
 * the next start sends it ([loadSpooled]). Thread-safe; requests run on
 * the I/O pool.
 */
internal class RecordingsTransport(
    val url: String,
    private val token: String,
    private val http: HttpTransport,
    private val scheduler: TaskScheduler,
    retryDelaysMs: List<Long>? = null,
    val maxQueuedBytes: Long = DEFAULT_MAX_QUEUED_BYTES,
    /** Where [spool] keeps batches for the next start; null keeps nothing. */
    private val spoolDirectory: File? = null,
    /** What is known about a server that refuses [url]. */
    private val gate: RefusalGate = RefusalGate(),
) {
    companion object {
        val DEFAULT_RETRY_DELAYS_MS: List<Long> = listOf(5_000L, 30_000L, 120_000L)
        val PERMANENT_FAILURES: Set<Int> = setOf(400, 401, 403, 404, 413, 422)
        const val DEFAULT_MAX_QUEUED_BYTES = 10L * 1024 * 1024
        const val TIMEOUT_MS = 30_000

        /** Spooled batches older than this are not sent any more. */
        const val SPOOL_MAX_AGE_MS = 24L * 60 * 60 * 1000
        private const val SPOOL_SUFFIX = ".json.gz"

        fun encode(segments: List<RecordingSegment>): ByteArray =
            gzip(Json.stringify(mapOf("segments" to segments.map { it.toJson() })).toByteArray(Charsets.UTF_8))
    }

    private class Batch(
        var segments: List<RecordingSegment>?,
        /** The gzipped request body, once encoded or as read from the spool. */
        var body: ByteArray?,
        val count: Int,
        val bytes: Long,
        val privacy: ReplayPrivacy,
        var spoolFile: File? = null,
    ) {
        var attempts = 0
    }

    private val retryDelaysMs: List<Long> = retryDelaysMs ?: DEFAULT_RETRY_DELAYS_MS
    private val lock = Any()
    private val queue = ArrayDeque<Batch>()
    private var queuedBytes = 0L
    private var inFlight: Batch? = null
    private class Retry(val delayMs: Long, val fromServer: Boolean, val requeue: Boolean) {
        var timer: Cancellable? = null
    }

    private var retry: Retry? = null
    private var stopped = false
    private var generation = 0
    private var spoolSequence = 0
    private var spoolLoaded = false

    /** What an earlier run spooled was discarded before [loadSpooled] read it. */
    private var spoolDiscarded = false
    private var failed = 0
    private var sent = 0
    private val drainer = SingleFlight(scheduler) { drainNow() }

    val failedSegments: Int get() = synchronized(lock) { failed }

    /**
     * A process about to die is handing over its last clips. Keep them through a pause and, when there is a
     * spool, let the crash handler save them before it decides whether this process can wait for an upload.
     */
    @Volatile
    var keepForSpool = false

    /** A full or unwritable disk can leave some of the crash's batches without a recovery file. */
    val hasUnspooled: Boolean get() = synchronized(lock) {
        inFlight?.let { it.spoolFile == null } == true || queue.any { it.spoolFile == null }
    }

    private val holdingForDisk get() = keepForSpool && spoolDirectory != null

    /** Called (without the transport's lock) after segments were given up: evicted, refused or out of retries. */
    @Volatile
    var onFailed: (() -> Unit)? = null

    private fun failedNow() {
        try {
            onFailed?.invoke()
        } catch (_: Throwable) {
        }
    }
    val sentSegments: Int get() = synchronized(lock) { sent }

    /** Segments waiting to be sent. */
    val pending: Int get() = synchronized(lock) { queue.sumOf { it.count } }

    /** How many times [discard] ran: a clip assembled before one is not sent after it. */
    val discards: Int get() = synchronized(lock) { generation }

    /** Queues [segments]; with [ifDiscards], only when nothing was discarded since [discards] had that value. */
    fun send(segments: List<RecordingSegment>, ifDiscards: Int? = null, privacy: ReplayPrivacy = ReplayPrivacy()) {
        if (segments.isEmpty()) return
        // The server refused the token or the address a moment ago: the segments are given up as refused ones are.
        if (!keepForSpool && gate.paused(scheduler.now())) {
            val counted = synchronized(lock) {
                val wanted = ifDiscards == null || ifDiscards == generation
                if (wanted) failed += segments.size
                wanted
            }
            if (counted) failedNow()
            return
        }
        var bytes = 0L
        for (s in segments) bytes += s.bytes
        enqueue(Batch(segments, null, segments.size, bytes, privacy), ifDiscards)
        kick()
    }

    private fun enqueue(batch: Batch, fromGeneration: Int? = null) {
        val evicted = ArrayList<Batch>()
        synchronized(lock) {
            if (fromGeneration != null && fromGeneration != generation) {
                batch.spoolFile?.delete()
                return
            }
            queue.addLast(batch)
            queuedBytes += batch.bytes
            while (true) evicted.add(evictOldestIfFull() ?: break)
        }
        for (b in evicted) b.spoolFile?.delete()
        if (evicted.isNotEmpty()) failedNow()
    }

    /** Under lock. Keep at least the newest batch, even when it alone is over the limit. */
    private fun evictOldestIfFull(): Batch? {
        if (queuedBytes <= maxQueuedBytes || queue.size <= 1) return null
        val dropped = queue.removeFirst()
        queuedBytes -= dropped.bytes
        failed += dropped.count
        return dropped
    }

    /** Starts a drain unless one waits for a retry delay. */
    private fun kick() {
        synchronized(lock) { if (retry != null || holdingForDisk) return }
        drainer.run()
    }

    /**
     * Drops everything waiting, spooled batches included: replay was
     * switched off, or what was recorded may not go up any more. With
     * [unloadedSpool], what an earlier run spooled and [loadSpooled] has not
     * read yet is removed as well, when it is read.
     */
    fun discard(unloadedSpool: Boolean = false) {
        val dropped: List<Batch>
        synchronized(lock) {
            generation++
            if (unloadedSpool && !spoolLoaded) spoolDiscarded = true
            dropped = ArrayList(queue)
            // An HTTP request in progress may not return before the process dies.
            // Remove its disk copy now, and keep a later crash from rewriting it.
            inFlight?.let { dropped.add(it) }
            inFlight = null
            queue.clear()
            queuedBytes = 0
            // Retry-After covers the endpoint, including newly masked recordings.
            if (retry?.fromServer != true) {
                retry?.timer?.cancel()
                retry = null
            }
        }
        for (b in dropped) b.spoolFile?.delete()
    }

    /** Stops retry timers and prevents further network uploads after shutdown. */
    fun stop() {
        synchronized(lock) {
            stopped = true
            retry?.timer?.cancel()
            retry = null
        }
    }

    /** Skips local backoff, while respecting the server's Retry-After. */
    fun flush(): CompletableResultCode {
        synchronized(lock) {
            if (stopped || retry?.fromServer == true) return CompletableResultCode.ofSuccess()
            retry?.timer?.cancel()
            retry = null
        }
        return drainer.runFresh()
    }

    /** [flush] and waits up to [timeoutMs]; true when it finished. */
    fun flushBlocking(timeoutMs: Long): Boolean = flush().await(timeoutMs)

    /** Install the delay under the same lock as the batch it covers. */
    private fun scheduleRetry(next: Retry) {
        if (stopped) return
        retry = next
        next.timer = scheduler.schedule(next.delayMs) {
            synchronized(lock) {
                if (stopped || retry !== next) return@schedule
                retry = null
            }
            drainer.run()
        }
    }

    private fun drainNow() {
        while (true) {
            // The server refused the token or the address a moment ago: what waits would be refused as well.
            if (gate.paused(scheduler.now())) {
                if (!keepForSpool) dropUnspooled()
                return
            }
            val batch: Batch
            val gen: Int
            synchronized(lock) {
                // A drain that started earlier can still reach a retry or the crash's last clips.
                if (stopped || retry != null || holdingForDisk) return
                batch = queue.removeFirstOrNull() ?: return
                queuedBytes -= batch.bytes
                inFlight = batch
                gen = generation
            }
            val next = post(batch)
            var evicted = false
            val done = synchronized(lock) {
                inFlight = null
                val discarded = gen != generation
                if (next != null && (!discarded || next.fromServer)) {
                    // A late response can still delay uploads. Never restore a revoked batch.
                    val requeue = !discarded && next.requeue
                    if (requeue) {
                        queue.addFirst(batch)
                        queuedBytes += batch.bytes
                        // Newer batches may have filled the queue during this request.
                        // The retry is the oldest, so only it can need eviction.
                        evicted = evictOldestIfFull() != null
                    }
                    scheduleRetry(next)
                    if (requeue && !evicted) return
                }
                batch.spoolFile
            }
            done?.delete()
            if (evicted) failedNow()
        }
    }

    /**
     * Gives up what waits in memory only, counted like a batch the server refused. A batch that is in the spool
     * too is on disk, which a refusal does not delete: it waits on, and a [discard] still removes it.
     */
    private fun dropUnspooled() {
        var dropped = 0
        synchronized(lock) {
            val waiting = queue.iterator()
            while (waiting.hasNext()) {
                val batch = waiting.next()
                if (batch.spoolFile != null) continue
                waiting.remove()
                queuedBytes -= batch.bytes
                dropped += batch.count
            }
            failed += dropped
        }
        if (dropped > 0) failedNow()
    }

    /** Returns the delay before the next request, if any. */
    private fun post(batch: Batch): Retry? {
        batch.attempts++
        val body = try {
            bodyOf(batch)
        } catch (_: Throwable) {
            // Cannot be encoded: it never will be.
            synchronized(lock) { failed += batch.count }
            failedNow()
            return null
        }
        // Compression runs outside the lock. The user can revoke capture while it runs.
        synchronized(lock) { if (inFlight !== batch) return null }
        val response = try {
            http.post(
                url,
                mapOf(
                    "Content-Type" to "application/json",
                    "Content-Encoding" to "gzip",
                    "Authorization" to "Bearer $token",
                ),
                body,
                TIMEOUT_MS,
            )
        } catch (_: Throwable) {
            null
        }
        val status = response?.status ?: 0
        gate.answered(status, scheduler.now())
        if (status in 200..299) {
            synchronized(lock) { sent += batch.count }
            return null
        }
        if (status in PERMANENT_FAILURES) {
            synchronized(lock) { failed += batch.count }
            failedNow()
            return null
        }
        return retryDelay(batch, response?.retryAfterMs)
    }

    private fun bodyOf(batch: Batch): ByteArray {
        batch.body?.let { return it }
        val encoded = encode(batch.segments ?: emptyList())
        synchronized(lock) {
            batch.body = encoded
            // The compressed body is all a retry needs, and smaller.
            batch.segments = null
        }
        return encoded
    }

    private fun retryDelay(batch: Batch, requestedMs: Long?): Retry? {
        // Retry-After also covers the next batch if this was the last attempt.
        val requeue = batch.attempts <= retryDelaysMs.size
        if (!requeue) {
            synchronized(lock) { failed += batch.count }
            failedNow()
            if (requestedMs == null) return null
        }
        return Retry(requestedMs ?: retryDelaysMs[batch.attempts - 1], fromServer = requestedMs != null, requeue = requeue)
    }

    /**
     * Writes every batch that waits or is on its way to [spoolDirectory], on
     * the calling thread, for a process about to die. A spooled batch that
     * is delivered later in this run is removed from the spool. Returns how
     * many batches were written.
     */
    fun spool(): Int {
        val dir = spoolDirectory ?: return 0
        var written = 0
        synchronized(lock) {
            val batches = ArrayList<Batch>(queue.size + 1)
            inFlight?.let { batches.add(it) }
            batches.addAll(queue)
            if (batches.none { it.spoolFile == null }) return 0
            try {
                dir.mkdirs()
            } catch (_: Throwable) {
                return 0
            }
            for (batch in batches) {
                if (batch.spoolFile != null) continue
                try {
                    val body = batch.body ?: encode(batch.segments ?: emptyList())
                    val mask = if (batch.privacy.maskAllInputs) "masked" else "unmasked"
                    val name = "${scheduler.now()}-${spoolSequence++}-${batch.count}-$mask-${batch.privacy.images.wire}"
                    val file = File(dir, name + SPOOL_SUFFIX)
                    val tmp = File(file.path + ".tmp")
                    FileOutputStream(tmp).use { out ->
                        out.write(body)
                        try {
                            out.fd.sync()
                        } catch (_: Throwable) {
                        }
                    }
                    if (tmp.renameTo(file)) {
                        batch.spoolFile = file
                        written++
                    } else {
                        tmp.delete()
                    }
                } catch (_: Throwable) {
                    // The next batch may still fit.
                }
            }
        }
        return written
    }

    /**
     * Queues what an earlier run spooled and starts sending it. Expired and
     * half-written files are removed. Blocks on disk; runs once per
     * transport.
     */
    fun loadSpooled(allowed: (ReplayPrivacy) -> Boolean = { true }) {
        val dir = spoolDirectory ?: return
        val discarded: Boolean
        val fromGeneration = synchronized(lock) {
            if (spoolLoaded) return
            spoolLoaded = true
            discarded = spoolDiscarded
            generation
        }
        val files = try {
            dir.listFiles()
        } catch (_: Throwable) {
            null
        } ?: return
        val now = scheduler.now()
        class Spooled(val file: File, val timeMs: Long, val seq: Long, val count: Int, val privacy: ReplayPrivacy)

        val found = ArrayList<Spooled>()
        for (file in files) {
            val name = file.name
            if (name.endsWith(".tmp")) {
                file.delete()
                continue
            }
            if (!name.endsWith(SPOOL_SUFFIX)) continue
            val parts = name.removeSuffix(SPOOL_SUFFIX).split('-')
            val t = parts.getOrNull(0)?.toLongOrNull()
            val seq = parts.getOrNull(1)?.toLongOrNull()
            val count = parts.getOrNull(2)?.toIntOrNull()
            if (t == null || seq == null || count == null || count <= 0 ||
                t < now - SPOOL_MAX_AGE_MS || t > now + SPOOL_MAX_AGE_MS
            ) {
                file.delete()
                continue
            }
            val privacy = when (parts.size) {
                // Older versions saved no policy. The clip could contain both text and pictures.
                3 -> ReplayPrivacy(false, TracewayImagePolicy.ALWAYS)
                5 -> {
                    val images = TracewayImagePolicy.from(parts[4])
                    if (images != null && (parts[3] == "masked" || parts[3] == "unmasked")) {
                        ReplayPrivacy(parts[3] == "masked", images)
                    } else null
                }
                else -> null
            }
            if (privacy == null) {
                file.delete()
                continue
            }
            found.add(Spooled(file, t, seq, count, privacy))
        }
        found.sortWith(compareBy<Spooled>({ it.timeMs }, { it.seq }))
        for (s in found) {
            if (discarded || !allowed(s.privacy)) {
                s.file.delete()
                continue
            }
            val body = try {
                s.file.readBytes()
            } catch (_: Throwable) {
                continue
            }
            if (body.isEmpty()) {
                s.file.delete()
                continue
            }
            enqueue(Batch(null, body, s.count, body.size.toLong(), s.privacy, s.file), fromGeneration)
        }
        if (found.isNotEmpty()) kick()
    }
}
