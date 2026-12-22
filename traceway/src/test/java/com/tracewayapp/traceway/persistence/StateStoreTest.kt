package com.tracewayapp.traceway.persistence

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class StateStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun aDelayedWriteCannotUndoAnImmediateFlush() {
        val dir = tmp.newFolder()
        val store = StateStore(dir)
        store.set("index", 0)
        fun disk() = StateStore(dir).apply { load() }.get("index")

        // Hold the writer at the file boundary so a second flush can
        // overtake it without relying on a slow disk or the scheduler.
        val field = StateStore::class.java.getDeclaredField("fileLock").apply { isAccessible = true }
        val fileLock = checkNotNull(field.get(store))
        val delayed = FutureTask { store.flush() }
        synchronized(fileLock) {
            val writer = thread(isDaemon = true) { delayed.run() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (writer.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals(Thread.State.BLOCKED, writer.state)
            store.set("index", 1)
            store.flush()
            assertEquals(1L, disk())
        }
        delayed.get(5, TimeUnit.SECONDS)
        assertEquals(1L, disk())
    }
}
