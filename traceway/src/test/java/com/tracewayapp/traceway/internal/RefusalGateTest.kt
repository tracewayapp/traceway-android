package com.tracewayapp.traceway.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RefusalGateTest {
    private val minute = 60_000L

    /** Refuses at [now], then returns how long the gate stays paused, to the millisecond. */
    private fun pauseAfterRefusal(gate: RefusalGate, now: Long): Long {
        gate.refused(now)
        var ms = 0L
        while (gate.paused(now + ms)) ms += 1_000
        assertTrue("paused until the last millisecond", ms == 0L || gate.paused(now + ms - 1))
        return ms
    }

    @Test
    fun eachRefusalInARowDoublesThePauseUpTo30Minutes() {
        val gate = RefusalGate()
        var now = 1_700_000_000_000L
        val pauses = ArrayList<Long>()
        repeat(9) {
            val pause = pauseAfterRefusal(gate, now)
            pauses.add(pause / minute)
            now += pause
        }
        assertEquals(listOf(1L, 2, 4, 8, 16, 30, 30, 30, 30), pauses)
    }

    @Test
    fun aGateThatWasNeverRefusedIsNotPaused() {
        val gate = RefusalGate()
        assertFalse(gate.paused(0))
        assertFalse(gate.paused(1_700_000_000_000L))
    }

    @Test
    fun aRefusalThatArrivesDuringThePauseIsTheSameRefusal() {
        val gate = RefusalGate()
        val now = 1_700_000_000_000L
        // Two requests were on their way when the token was revoked: both are answered 401.
        gate.refused(now)
        gate.refused(now + 5_000)
        assertTrue(gate.paused(now + minute - 1))
        assertFalse("one minute from the first, not two from the second", gate.paused(now + minute))
        assertEquals("and the next refusal is the second in a row", 2 * minute, pauseAfterRefusal(gate, now + minute))
    }

    @Test
    fun a2xxEndsThePauseAndTheNextRefusalStartsAtAMinute() {
        val gate = RefusalGate()
        var now = 1_700_000_000_000L
        repeat(3) { now += pauseAfterRefusal(gate, now) }
        gate.refused(now)
        gate.answered(204, now + 1)
        assertFalse(gate.paused(now + 2))
        assertEquals(minute, pauseAfterRefusal(gate, now + 2))
    }

    @Test
    fun onlyA401A403OrA404PausesAndOnlyA2xxEndsIt() {
        val now = 1_700_000_000_000L
        for (status in listOf(0, 400, 408, 413, 422, 429, 500, 503)) {
            val gate = RefusalGate()
            gate.answered(status, now)
            assertFalse("$status does not pause", gate.paused(now + 1))
            gate.refused(now)
            gate.answered(status, now + 1)
            assertTrue("$status does not end a pause", gate.paused(now + 2))
            assertEquals("$status keeps the backoff where it was", 2 * minute, pauseAfterRefusal(gate, now + minute))
        }
        for (status in listOf(401, 403, 404)) {
            val gate = RefusalGate()
            gate.answered(status, now)
            assertTrue("$status pauses", gate.paused(now + minute - 1))
        }
    }

    @Test
    fun aPauseThatReadsLongerThan30MinutesIsOver() {
        val gate = RefusalGate()
        val now = 1_700_000_000_000L
        gate.refused(now)
        // The clock was set back a day: by it, the pause would end in a day and a minute.
        assertFalse(gate.paused(now - 24 * 60 * minute))
        assertTrue(gate.paused(now - 29 * minute))
    }

    @Test
    fun thereIsOneGatePerUrl() {
        val gates = RefusalGates()
        val logs = gates.of("https://traceway.test/api/otel/v1/logs")
        assertSame(logs, gates.of("https://traceway.test/api/otel/v1/logs"))
        assertNotSame(logs, gates.of("https://traceway.test/api/otel/v1/traces"))
        logs.refused(0)
        assertFalse(gates.of("https://traceway.test/api/otel/v1/traces").paused(1))
    }
}
