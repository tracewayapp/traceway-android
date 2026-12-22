package com.tracewayapp.traceway.replay

import com.tracewayapp.traceway.persistence.StateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The replay budget of a session ([CollectionBudget]): bytes, events and
 * pictures, kept with the SDK's state. How the controller stops uploading
 * once it is used, and the counts across a restart, are in
 * [ReplayControllerTest].
 */
class CollectionBudgetTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** What a clip of [session] started now carries of the pictures it shows ([shown]: name to encoded bytes). */
    private fun carrying(budget: CollectionBudget, session: String?, vararg shown: Pair<String, Long>): ClipPictures =
        budget.pictures(session).also { for ((name, bytes) in shown) it.take(name, bytes) {} }

    private fun imageBytes(budget: CollectionBudget, session: String?) = budget.snapshot(session)["traceway.replay.image_bytes"]

    @Test
    fun aPictureIsCountedOnceWhenASegmentThatCarriesItIsAdmitted() {
        val budget = CollectionBudget(maxImageBytes = 100)
        val first = carrying(budget, "s1", "p0" to 40L)
        assertEquals("a clip being assembled counts nothing", 0L, imageBytes(budget, "s1"))
        assertTrue(budget.admit("s1", 10, pictures = first))
        assertEquals(40L, imageBytes(budget, "s1"))
        // The next segment shows it again, next to a new one.
        val second = carrying(budget, "s1", "p0" to 40L, "p1" to 30L)
        assertEquals(setOf("p1"), second.new.keys)
        assertTrue(budget.admit("s1", 10, pictures = second))
        assertEquals(70L, imageBytes(budget, "s1"))
        assertTrue(budget.admit("s1", 10, pictures = second))
        assertEquals("admitted twice, still counted once", 70L, imageBytes(budget, "s1"))
        // A picture that does not fit is left out; a smaller one after it still goes.
        val third = budget.pictures("s1")
        assertFalse(third.take("p2", 31) {})
        assertTrue(third.take("p3", 30) {})
        assertTrue(third.take("p0", 40) {})
        assertFalse("with what this clip already took", third.take("p4", 1) {})
        assertTrue(budget.hasImageRoom("s1"))
        assertTrue(budget.admit("s1", 10, pictures = third))
        assertEquals(100L, imageBytes(budget, "s1"))
        assertFalse(budget.hasImageRoom("s1"))
    }

    @Test
    fun aSegmentThatIsRefusedOrNeverTakenCountsNoPicture() {
        val budget = CollectionBudget(maxBytes = 100, maxImageBytes = 100)
        // Assembled and then dropped (replay switched off, the recording discarded): never admitted.
        carrying(budget, "s1", "p0" to 40L)
        assertFalse("refused by the session's bytes", budget.admit("s1", 101, pictures = carrying(budget, "s1", "p0" to 40L)))
        assertEquals(0L, imageBytes(budget, "s1"))
        assertEquals(setOf("p0"), carrying(budget, "s1", "p0" to 40L).new.keys)
        assertTrue(budget.admit("s1", 50, pictures = carrying(budget, "s1", "p0" to 40L)))
        assertEquals(40L, imageBytes(budget, "s1"))
    }

    @Test
    fun segmentsAssembledAtTheSameTimeNeverPassTheLimit() {
        val budget = CollectionBudget(maxImageBytes = 100)
        // Two clips started before either was admitted: each sees room for its picture.
        val leftOut = ArrayList<String>()
        val a = budget.pictures("s1")
        val b = budget.pictures("s1")
        val c = budget.pictures("s1")
        assertTrue(a.take("p0", 60) { leftOut.add("a:p0") })
        assertTrue(b.take("p1", 60) { leftOut.add("b:p1") })
        assertTrue(b.take("p1", 60) { leftOut.add("b:p1 again") })
        assertTrue(b.take("p2", 30) { leftOut.add("b:p2") })
        assertTrue(c.take("p0", 60) { leftOut.add("c:p0") })
        assertTrue(budget.admit("s1", 10, pictures = a))
        assertTrue(budget.admit("s1", 10, pictures = b))
        assertEquals("the picture the first clip left no room for, every copy of it", listOf("b:p1", "b:p1 again"), leftOut)
        assertEquals(90L, imageBytes(budget, "s1"))
        // The same picture in a clip started before it was counted: carried, not counted again.
        assertTrue(budget.admit("s1", 10, pictures = c))
        assertEquals(listOf("b:p1", "b:p1 again"), leftOut)
        assertEquals(90L, imageBytes(budget, "s1"))
    }

    @Test
    fun aNewSessionCountsItsPicturesAgain() {
        val budget = CollectionBudget(maxImageBytes = 100)
        assertTrue(budget.admit("s1", 10, pictures = carrying(budget, "s1", "p0" to 60L)))
        val next = carrying(budget, "s2", "p0" to 60L)
        assertEquals("a picture still on screen leaves the device again, in the new session's clip", setOf("p0"), next.new.keys)
        assertTrue(budget.admit("s2", 10, pictures = next))
        assertEquals(60L, imageBytes(budget, "s2"))
    }

    @Test
    fun aClipOverItsOwnLimitCarriesAndCountsNothing() {
        val budget = CollectionBudget(maxImageBytes = 100)
        val pictures = carrying(budget, "s1", "p0" to 40L, "p1" to 40L)
        pictures.clear()
        assertTrue(budget.admit("s1", 10, pictures = pictures))
        assertEquals(0L, imageBytes(budget, "s1"))
    }

    @Test
    fun theDefaultsAreTheBrowserSdks() {
        val budget = CollectionBudget()
        assertEquals(50L * 1024 * 1024, budget.maxBytes)
        assertEquals(10_000L, budget.maxEvents)
        assertEquals(4L * 1024 * 1024, budget.maxImageBytes)
        assertEquals(
            mapOf(
                "traceway.collection.bytes" to 0L,
                "traceway.collection.events" to 0L,
                "traceway.collection.dropped" to 0L,
                "traceway.collection.max_bytes" to 50L * 1024 * 1024,
                "traceway.collection.max_events" to 10_000L,
                "traceway.replay.image_bytes" to 0L,
            ),
            budget.snapshot("s1"),
        )
    }

    @Test
    fun eventsAreCountedNotSegments() {
        val budget = CollectionBudget(maxEvents = 10)
        assertTrue(budget.admit("s1", 1, events = 6))
        assertFalse(budget.admit("s1", 1, events = 5))
        assertTrue(budget.admit("s1", 1, events = 4))
        assertFalse(budget.admit("s1", 1, events = 1))
        val snapshot = budget.snapshot("s1")
        assertEquals(10L, snapshot["traceway.collection.events"])
        assertEquals(2L, snapshot["traceway.collection.bytes"])
        assertEquals("the refused segments' events", 6L, snapshot["traceway.collection.dropped"])
    }

    @Test
    fun theCountsAreKeptOnDiskWithTheState() {
        val dir = folder.newFolder("state")
        val first = StateStore(dir, destination = "d1")
        val a = CollectionBudget(maxBytes = 1000, store = first)
        assertTrue(a.admit("s1", 700, pictures = carrying(a, "s1", "p0" to 30L)))
        first.flush()

        val next = StateStore(dir, destination = "d1").also { it.load() }
        val b = CollectionBudget(maxBytes = 1000, store = next, maxImageBytes = 50)
        assertFalse(b.admit("s1", 400))
        assertEquals(700L, b.snapshot("s1")["traceway.collection.bytes"])
        assertEquals(1L, b.snapshot("s1")["traceway.collection.dropped"])
        assertEquals("30 of 50 used before the restart", emptySet<String>(), carrying(b, "s1", "p0" to 30L).new.keys)
        assertEquals(30L, b.snapshot("s1")["traceway.replay.image_bytes"])

        // Another project's state is not read back.
        val other = StateStore(dir, destination = "d2").also { it.load() }
        assertTrue(CollectionBudget(maxBytes = 1000, store = other).admit("s1", 400))
    }

    @Test
    fun withoutASessionNothingIsSaved() {
        val store = StateStore(null)
        val budget = CollectionBudget(maxBytes = 1000, store = store, maxImageBytes = 100)
        assertTrue(budget.admit(null, 10, pictures = carrying(budget, null, "p0" to 60L)))
        assertEquals("pictures without a session still have one allowance", emptySet<String>(), carrying(budget, null, "p1" to 60L).new.keys)
        assertNull(store.get("budget"))
        // A session starts from nothing, and its counts are saved.
        assertTrue(budget.admit("s1", 10, pictures = carrying(budget, "s1", "p2" to 100L)))
        @Suppress("UNCHECKED_CAST")
        val saved = store.get("budget") as Map<String, Any?>
        assertEquals("s1", saved["sessionId"])
        assertEquals(10L, saved["bytes"])
        assertEquals(1L, saved["events"])
        assertEquals(100L, saved["imageBytes"])
    }

    @Test
    fun aLateSegmentCannotResetEitherSessionBudget() {
        val store = StateStore(null)
        val budget = CollectionBudget(maxBytes = 100, store = store)
        budget.use("old")
        assertTrue(budget.admit("old", 90))
        budget.use("new")
        assertTrue(budget.admit("new", 80, pictures = carrying(budget, "new", "p0" to 60L)))
        assertFalse(budget.admit("old", 20))
        assertTrue(budget.admit("old", 10))
        assertEquals(80L, budget.snapshot("new")["traceway.collection.bytes"])
        assertEquals(60L, imageBytes(budget, "new"))
        assertTrue(carrying(budget, "new", "p0" to 60L).new.isEmpty())
        val restored = CollectionBudget(maxBytes = 100, store = store)
        assertFalse(restored.admit("new", 21))
        assertEquals(60L, imageBytes(restored, "new"))
    }

    @Test
    fun aStaleEncodeCannotDisplaceTheActiveSessionWithoutAStore() {
        val budget = CollectionBudget(maxBytes = 100)
        budget.use("first")
        budget.use("second")
        budget.use("active")
        assertTrue(budget.admit("active", 90))
        assertFalse(budget.hasUploaded("first"))
        budget.snapshot(null)
        assertFalse(budget.admit("first", 1))
        assertFalse(budget.admit("active", 11))
        assertTrue(budget.admit("second", 100))
    }

    @Test
    fun oversizedSavedCountersCannotWrapIntoAvailableRoom() {
        val store = StateStore(null)
        store.set("budget", mapOf("sessionId" to "s", "bytes" to Long.MAX_VALUE, "dropped" to Long.MAX_VALUE))
        val budget = CollectionBudget(store = store)
        assertFalse(budget.admit("s", 1))
        assertEquals(Long.MAX_VALUE, budget.snapshot("s")["traceway.collection.bytes"])
        assertEquals(Long.MAX_VALUE, budget.snapshot("s")["traceway.collection.dropped"])
    }

    @Test
    fun aStoreSetLaterIsReadBeforeTheNextCount() {
        val store = StateStore(null)
        store.set("budget", mapOf("sessionId" to "s1", "bytes" to 900L, "events" to 3L, "dropped" to 1L, "imageBytes" to 5L))
        val budget = CollectionBudget(maxBytes = 1000)
        assertTrue(budget.admit("s1", 900))
        budget.store = store
        assertFalse(budget.admit("s1", 200))
        val snapshot = budget.snapshot("s1")
        assertEquals(900L, snapshot["traceway.collection.bytes"])
        assertEquals(3L, snapshot["traceway.collection.events"])
        assertEquals(2L, snapshot["traceway.collection.dropped"])
        assertEquals(5L, snapshot["traceway.replay.image_bytes"])
        // Counts that are not counts are read as none.
        store.set("budget", mapOf("sessionId" to "s2", "bytes" to -5L, "events" to "many", "dropped" to 1.5, "imageBytes" to null))
        budget.store = store
        assertEquals(0L, budget.snapshot("s2")["traceway.collection.bytes"])
        assertEquals(0L, budget.snapshot("s2")["traceway.collection.events"])
        assertEquals(0L, budget.snapshot("s2")["traceway.replay.image_bytes"])
    }
}
