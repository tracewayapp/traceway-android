package com.tracewayapp.traceway.session

import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.persistence.StateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scheduler = ManualScheduler(nowMs = 1_000_000)
    private val events = ArrayList<String>()

    private fun manager(store: StateStore, locked: (() -> Unit) -> Unit = { it() }) = SessionManager(
        store = store,
        scheduler = scheduler,
        onStart = { s, resumed -> events.add("${if (resumed) "resume" else "start"}:${s.id}") },
        onEnd = { s, endedAt -> events.add("end:${s.id}@$endedAt") },
        locked = locked,
    )

    @Test
    fun waitsForActivityAfterTimeoutEvenAcrossAnIdleHour() {
        val m = manager(StateStore(null)).apply { start() }
        val first = m.currentId!!
        scheduler.nowMs += 60_000
        m.markActivity()
        val lastActivity = scheduler.nowMs
        scheduler.nowMs += SessionManager.DEFAULT_INACTIVITY_MS
        m.check()
        repeat(120) {
            scheduler.nowMs += 30_000
            m.check()
        }
        assertNull(m.currentId)
        assertEquals(listOf("start:$first", "end:$first@$lastActivity"), events)
        m.markActivity()
        assertNotEquals(first, m.currentId)
        assertEquals(listOf("start:$first", "end:$first@$lastActivity", "start:${m.currentId}"), events)
        m.stop()
    }

    @Test
    fun endsAtTheMaximumDurationEvenWithActivity() {
        val m = manager(StateStore(null)).apply { start() }
        val first = m.currentId!!
        repeat(13) {
            scheduler.nowMs += 5 * 60_000
            m.markActivity()
        }
        assertNotEquals(first, m.currentId)
        assertEquals("end:$first@${1_000_000 + SessionManager.DEFAULT_MAX_DURATION_MS}", events[1])
        m.stop()
    }

    @Test
    fun aLateCheckStillEndsAnActiveSessionAtItsDurationLimit() {
        val m = manager(StateStore(null)).apply { start() }
        val first = m.currentId!!
        val limit = scheduler.nowMs + SessionManager.DEFAULT_MAX_DURATION_MS
        repeat(11) {
            scheduler.nowMs += 5 * 60_000
            m.markActivity()
        }
        scheduler.nowMs = limit + 20_000
        m.markActivity()
        assertEquals(listOf("start:$first", "end:$first@$limit", "start:${m.currentId}"), events)
        assertEquals(scheduler.nowMs, m.current?.startedAtMs)
        m.stop()
    }

    @Test
    fun aSessionSavedAheadOfTheClockIsNotResumed() {
        val store = StateStore(null)
        val first = manager(store).apply { start() }
        val id = first.currentId!!
        first.nextSegmentIndex()
        first.stop()
        scheduler.nowMs -= 600_000
        val second = manager(store).apply { start() }
        assertNotEquals(id, second.currentId)
        assertEquals(0, second.nextSegmentIndex())
        assertEquals(listOf("start:$id", "start:${second.currentId}"), events)
        second.stop()
    }

    @Test
    fun aDamagedSegmentCounterCannotOverwriteASavedRecording() {
        for (index in listOf(-1L, 0x100000000L, "broken", 1.5, null)) {
            val store = StateStore(null)
            val saved = mutableMapOf<String, Any>(
                "id" to "earlier", "startedAtMs" to scheduler.nowMs - 1000,
                "lastActivityMs" to scheduler.nowMs - 100,
            )
            if (index != null) saved["segmentIndex"] = index
            store.set("session", saved)
            val m = manager(store).apply { start() }
            assertNotEquals("saved index $index", "earlier", m.currentId)
            assertEquals(0, m.nextSegmentIndex())
            assertEquals("start:${m.currentId}", events.last())
            m.stop()
        }
    }

    @Test
    fun aRestartInsideTheInactivityWindowResumesTheSession() {
        val store = StateStore(null)
        val a = manager(store).apply { start() }
        val id = a.currentId!!
        assertEquals(0, a.nextSegmentIndex())
        a.stop()
        scheduler.nowMs += 60_000
        val b = manager(store).apply { start() }
        assertEquals(id, b.currentId)
        assertEquals(1, b.nextSegmentIndex())
        assertEquals("resume:$id", events.last())
        b.stop()
        scheduler.nowMs += SessionManager.DEFAULT_INACTIVITY_MS
        val c = manager(store).apply { start() }
        assertNotEquals(id, c.currentId)
        assertEquals(0, c.nextSegmentIndex())
        c.stop()
    }

    @Test
    fun theSessionIsResumedFromDiskAfterAProcessRestart() {
        val dir = tmp.newFolder("state")
        val first = StateStore(dir).apply { load() }
        val a = manager(first).apply { start() }
        val id = a.currentId!!
        a.nextSegmentIndex()
        a.nextSegmentIndex()
        first.flush()
        // The process dies without stop().
        scheduler.nowMs += 120_000
        val second = StateStore(dir).apply { load() }
        val b = manager(second).apply { start() }
        assertEquals(id, b.currentId)
        assertEquals(2, b.nextSegmentIndex())
    }

    @Test
    fun aKilledAppsExpiredSessionIsEndedAtItsLastActivityBeforeTheNextStarts() {
        val dir = tmp.newFolder("state")
        val first = StateStore(dir).apply { load() }
        val a = manager(first).apply { start() }
        val id = a.currentId!!
        scheduler.nowMs += 40_000
        a.markActivity()
        val lastActivity = scheduler.nowMs
        first.flush()
        // Android kills the process in the background: no stop(), and no check() ever runs in it again.
        scheduler.nowMs += SessionManager.DEFAULT_INACTIVITY_MS + 60_000
        val second = StateStore(dir).apply { load() }
        val b = manager(second).apply { start() }
        val next = b.currentId!!
        assertNotEquals(id, next)
        assertEquals(listOf("start:$id", "end:$id@$lastActivity", "start:$next"), events)
        b.stop()
    }

    @Test
    fun aStartInTheBackgroundContinuesAnOpenSessionWithoutBeingActivity() {
        val dir = tmp.newFolder("state")
        val first = StateStore(dir).apply { load() }
        val a = manager(first).apply { start() }
        val id = a.currentId!!
        scheduler.nowMs += 40_000
        a.markActivity()
        val lastActivity = scheduler.nowMs
        a.nextSegmentIndex()
        first.flush()
        // The process is killed; ten minutes later Android starts it for a push.
        scheduler.nowMs += 10 * 60_000
        val second = StateStore(dir).apply { load() }
        val b = manager(second).apply { start(background = true) }
        assertEquals(id, b.currentId)
        assertEquals("resume:$id", events.last())
        assertEquals(1, b.nextSegmentIndex())
        // Its window still counts from when the user was last there.
        scheduler.nowMs = lastActivity + SessionManager.DEFAULT_INACTIVITY_MS - 1
        b.check()
        assertEquals(id, b.currentId)
        scheduler.nowMs += 1
        b.check()
        assertNull(b.currentId)
        assertEquals(listOf("start:$id", "resume:$id", "end:$id@$lastActivity"), events)
        b.stop()
    }

    @Test
    fun activityAfterAStartInTheBackgroundIsTheSessionsAgain() {
        val store = StateStore(null)
        val a = manager(store).apply { start() }
        val id = a.currentId!!
        a.stop()
        scheduler.nowMs += 10 * 60_000
        val b = manager(store).apply { start(background = true) }
        // The user opens the app a minute later: from then on the session counts from that.
        scheduler.nowMs += 60_000
        b.markActivity()
        scheduler.nowMs += SessionManager.DEFAULT_INACTIVITY_MS - 1
        b.check()
        assertEquals(id, b.currentId)
        b.stop()
    }

    @Test
    fun aStartInTheBackgroundStartsNoSessionUntilTheNextActivity() {
        val m = manager(StateStore(null)).apply { start(background = true) }
        assertNull(m.currentId)
        assertEquals(emptyList<String>(), events)
        scheduler.advance(10 * 60_000)
        assertNull("the periodic check starts none either", m.currentId)
        m.markActivity()
        val id = m.currentId
        assertNotNull(id)
        assertEquals(listOf("start:$id"), events)
        m.stop()
    }

    @Test
    fun aStartInTheBackgroundEndsASessionThatIsOverAndStartsNone() {
        val dir = tmp.newFolder("state")
        val first = StateStore(dir).apply { load() }
        val a = manager(first).apply { start() }
        val id = a.currentId!!
        first.flush()
        scheduler.nowMs += SessionManager.DEFAULT_INACTIVITY_MS + 60_000
        val second = StateStore(dir).apply { load() }
        val b = manager(second).apply { start(background = true) }
        assertNull(b.currentId)
        assertEquals(listOf("start:$id", "end:$id@1000000"), events)
        b.markActivity()
        assertNotEquals(id, b.currentId)
        assertEquals("start:${b.currentId}", events.last())
        b.stop()
    }

    @Test
    fun leavingTheAppIsTheSessionsLastActivityAndStartsNone() {
        val m = manager(StateStore(null)).apply { start() }
        val first = m.currentId!!
        scheduler.nowMs += 60_000
        m.leave()
        val left = scheduler.nowMs
        scheduler.nowMs += SessionManager.DEFAULT_INACTIVITY_MS - 1
        m.check()
        assertEquals("still inside the window counted from leaving", first, m.currentId)
        scheduler.nowMs += 1
        m.check()
        assertEquals("end:$first@$left", events.last())
        // Leaving once the session is over ends it and starts none.
        m.leave()
        assertNull(m.currentId)
        m.stop()
    }

    @Test
    fun thePeriodicCheckEndsAnIdleSessionThroughTheLock() {
        var lockedRuns = 0
        val m = manager(StateStore(null)) { block ->
            lockedRuns++
            block()
        }.apply { start() }
        val first = m.currentId!!
        scheduler.advance(SessionManager.DEFAULT_INACTIVITY_MS + 30_000)
        assertNull(m.currentId)
        assertEquals("end:$first@1000000", events.last())
        assertEquals(((SessionManager.DEFAULT_INACTIVITY_MS + 30_000) / SessionManager.CHECK_INTERVAL_MS).toInt(), lockedRuns)
        m.stop()
        scheduler.advance(10 * 60_000)
        assertEquals(((SessionManager.DEFAULT_INACTIVITY_MS + 30_000) / SessionManager.CHECK_INTERVAL_MS).toInt(), lockedRuns)
        assertEquals(0, scheduler.pendingTimers)
    }

    @Test
    fun activityBeforeStartIsIgnored() {
        val m = manager(StateStore(null))
        m.markActivity()
        assertNull(m.currentId)
        m.start()
        assertNotNull(m.currentId)
        m.start()
        assertEquals(1, events.size)
        m.stop()
    }

    @Test
    fun aBackgroundLaunchDoesNotResurrectACleanlyEndedSession() {
        val store = StateStore(null)
        val first = manager(store).apply { start() }
        val id = first.currentId!!
        // Clean shutdown persists ended = true.
        first.stop(ended = true)

        scheduler.nowMs += 60_000
        val bg = manager(store).apply { start(background = true) }
        assertNull("background launch must not resurrect an ended session", bg.currentId)
        assertEquals(listOf("start:$id"), events)
        bg.stop()
    }
}
