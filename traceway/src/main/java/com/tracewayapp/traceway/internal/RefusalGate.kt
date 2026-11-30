package com.tracewayapp.traceway.internal

/** The pause after a refusal: it doubles with each one in a row, up to half an hour. */
internal const val REFUSED_PAUSE_MS = 60_000L
internal const val REFUSED_PAUSE_MAX_MS = 30 * 60_000L

/**
 * The server refuses the token (401, 403) or the address (404), and with it every request to the endpoint, not
 * this one only.
 */
internal fun isRefusal(status: Int): Boolean = status == 401 || status == 403 || status == 404

/**
 * What the senders of one endpoint know about a server that refuses them. After a 401, 403 or 404 nothing is
 * posted to the endpoint for a minute: the next batch would be refused the same way, and an app with a wrong or
 * revoked token asked the server again with every batch, for as long as it ran. The first request after the
 * pause shows whether the server takes them again: each further refusal in a row doubles the pause, up to 30
 * minutes, and a 2xx ends it. Any other answer (none at all, a 429, a 5xx, a 400) changes nothing here.
 *
 * A sender asks [paused] before it posts, drops what it would have posted, and tells the gate every answer it
 * gets ([answered]). Times are the sender's clock, in epoch milliseconds. Thread-safe.
 */
internal class RefusalGate {
    /** Refusals in a row; a 2xx sets it back to none. */
    private var refusals = 0

    /** Until when nothing is posted after a refusal. */
    private var pausedUntil = 0L

    /** Whether nothing may be posted to the endpoint at [now]. */
    @Synchronized
    fun paused(now: Long): Boolean {
        val left = pausedUntil - now
        // A pause longer than the longest there is means the device's clock was set back: it is over.
        return left > 0 && left <= REFUSED_PAUSE_MAX_MS
    }

    /** The server answered 401, 403 or 404 at [now]. */
    @Synchronized
    fun refused(now: Long) {
        // The answer to a request made before the pause began (two can be on their way at once) repeats the
        // refusal that began it: it is one refusal, not two.
        if (paused(now)) return
        pausedUntil = now + minOf(REFUSED_PAUSE_MS shl minOf(refusals, 5), REFUSED_PAUSE_MAX_MS)
        refusals++
    }

    /** The server took a request: the backoff is over, and the next refusal pauses for a minute again. */
    @Synchronized
    fun accepted() {
        refusals = 0
        pausedUntil = 0L
    }

    /** Notes the answer to a request that was posted: [status] at [now]. */
    fun answered(status: Int, now: Long) {
        if (status in 200..299) accepted() else if (isRefusal(status)) refused(now)
    }
}

/**
 * One [RefusalGate] per endpoint URL: whatever posts to a URL (the live exporter, and the outbox that sends what
 * was kept on disk for it) pauses together, and a refusal of one endpoint does not pause another.
 */
internal class RefusalGates {
    private val gates = HashMap<String, RefusalGate>()

    @Synchronized
    fun of(url: String): RefusalGate = gates.getOrPut(url) { RefusalGate() }
}
