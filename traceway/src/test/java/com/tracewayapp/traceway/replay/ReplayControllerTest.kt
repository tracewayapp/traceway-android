package com.tracewayapp.traceway.replay

import com.tracewayapp.traceway.core.Mode
import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.internal.Rfc3339
import com.tracewayapp.traceway.otel.FakeHttp
import com.tracewayapp.traceway.persistence.StateStore
import com.tracewayapp.traceway.wireframe.FakeSource
import com.tracewayapp.traceway.wireframe.ManualMainThread
import com.tracewayapp.traceway.wireframe.RowScreens
import com.tracewayapp.traceway.wireframe.WireframeRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal open class FakeReplaySource : ReplaySource {
    class Capture(val clipId: String, val since: Long?, val until: Long?)

    var running = false
    var clears = 0
    val captures = ArrayList<Capture>()

    /** No frames at all: every clip comes back empty. */
    var empty = false

    override val isRunning: Boolean get() = running
    override fun start() {
        running = true
    }

    override fun stop() {
        running = false
    }

    override fun clearBuffer() {
        clears++
    }

    override fun hasFrames(sinceMs: Long?, untilMs: Long?): Boolean =
        !empty && (sinceMs == null || untilMs == null || sinceMs < untilMs)

    override fun captureRecording(clipId: String, sinceMs: Long?, untilMs: Long?): SessionRecordingPayload? {
        synchronized(captures) { captures.add(Capture(clipId, sinceMs, untilMs)) }
        if (empty) return null
        val end = untilMs ?: 0L
        return SessionRecordingPayload(
            clipId = clipId,
            events = listOf(linkedMapOf("type" to 2, "data" to "AAECAw==", "timestamp" to end)),
            startedAtMs = sinceMs ?: (end - 10_000),
            endedAtMs = end,
        )
    }
}

class ReplayControllerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val http = FakeHttp()
    private var index = 0
    private var session: String? = "s1"

    private fun controller(
        scheduler: ManualScheduler = ManualScheduler(nowMs = Rfc3339.parse("2026-01-01T12:00:00Z")!!),
        segmentMs: Long = 8000,
        budget: CollectionBudget = CollectionBudget(),
    ) = ReplayController(
        transport = RecordingsTransport("https://h/api/recordings", "tok", http, scheduler),
        sessionId = { session },
        nextSegmentIndex = { index++ },
        scheduler = scheduler,
        segmentMs = segmentMs,
        budget = budget,
    )

    private fun segments() = http.requests.flatMap { segmentsOf(it) }

    @Test
    fun aCaptureFlushWithoutAnExceptionIsPartOfTheSession() {
        val c = controller()
        c.attach(FakeReplaySource())
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        assertTrue(c.flush(30_000, null))
        assertTrue(c.drainBlocking(1000))
        val segment = segments().single()
        assertEquals("s1", segment["sessionId"])
        assertEquals(0L, segment["segmentIndex"])
        assertFalse(segment.containsKey("exceptionId"))
    }

    @Test
    fun withoutASessionOrAnExceptionThereIsNothingToAttachTo() {
        session = null
        val source = FakeReplaySource()
        val c = controller()
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        assertFalse(c.flush(30_000, null))
        assertFalse(c.flush(30_000, ""))
        c.drainBlocking(1000)
        assertTrue(source.captures.isEmpty())
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun theWindowIsTheSmallerOfTheLookbackAndTheBufferAge() {
        val scheduler = ManualScheduler()
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 4000)
        assertTrue(c.flush(30_000, "e1"))
        c.drainBlocking(1000)
        val capture = source.captures.single()
        assertEquals(scheduler.now(), capture.until)
        assertEquals(4000L, scheduler.now() - capture.since!!)
        assertEquals("e1", segments().single()["exceptionId"])
    }

    @Test
    fun clipsOfOneSessionNeverOverlapAndEveryExceptionGetsItsWindow() {
        val scheduler = ManualScheduler()
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        c.flush(30_000, "e1")
        val first = scheduler.now()
        scheduler.advance(5000)
        c.flush(30_000, "e2")
        c.drainBlocking(1000)
        val now = scheduler.now()
        val windows = source.captures.associate { it.clipId to (it.since to it.until) }
        assertEquals((now - 30_000) to now, windows["e2"])
        assertEquals(first to now, windows["s1_1"])
        assertEquals(listOf(0L, 1L), segments().filter { it["sessionId"] == "s1" }.map { it["segmentIndex"] })
        val clip = segments().single { it["exceptionId"] == "e2" }
        assertFalse(clip.containsKey("sessionId"))
    }

    @Test
    fun streamUploadsConsecutiveSegmentsThatStartWhereTheLastEnded() {
        val scheduler = ManualScheduler()
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        // A capture: its lookback first, then streaming from there.
        c.flush(30_000, null)
        val flushedUntil = scheduler.now()
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        assertEquals(Mode.STREAM, c.mode)
        scheduler.advance(3 * 8000)
        scheduler.advance(2000)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        c.drainBlocking(1000)
        val windows = source.captures.map { it.since to it.until }
        assertEquals(5, windows.size)
        assertEquals(flushedUntil, windows[1].first)
        for (i in 1 until windows.size) assertEquals("segment $i", windows[i - 1].second, windows[i].first)
        val uploaded = segments()
        assertTrue(uploaded.all { it["sessionId"] == "s1" && !it.containsKey("exceptionId") })
        assertEquals(uploaded.indices.map { it.toLong() }, uploaded.map { it["segmentIndex"] })
        // Back to buffering: no timer is left.
        scheduler.advance(60_000)
        assertEquals(5, source.captures.size)
    }

    @Test
    fun anExceptionWhileStreamingGetsItsOwnClipOutsideTheSession() {
        val scheduler = ManualScheduler()
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        scheduler.nowMs += 3000
        assertTrue(c.flush(30_000, "e1"))
        c.drainBlocking(1000)
        val clip = segments().single()
        assertEquals("e1", clip["exceptionId"])
        assertFalse(clip.containsKey("sessionId"))
        assertEquals(30_000L, scheduler.now() - source.captures.single().since!!)
    }

    @Test
    fun aSlowEncoderMakesTheNextSegmentLongerNotAQueue() {
        val scheduler = ManualScheduler(ioInline = false)
        val source = FakeReplaySource()
        val c = controller(scheduler, segmentMs = 8000)
        c.attach(source)
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        scheduler.advance(5 * 8000)
        // One clip at a time: the timed cuts wait for the first one.
        scheduler.runIo()
        assertEquals(1, source.captures.size)
        scheduler.advance(8000)
        scheduler.runIo()
        val windows = source.captures.map { it.since!! to it.until!! }
        assertEquals(2, windows.size)
        assertEquals(windows[0].second, windows[1].first)
        assertTrue(windows[1].second - windows[1].first > 30_000)
    }

    @Test
    fun aSessionThatIsNotSampledForReplayKeepsBuffering() {
        val c = controller()
        c.apply(Mode.STREAM, maxAgeMs = 600_000, sessionSampled = false)
        assertEquals(Mode.BUFFER, c.mode)
    }

    @Test
    fun theLastStreamedSegmentBelongsToTheSessionThatEnded() {
        val scheduler = ManualScheduler()
        val c = controller(scheduler)
        c.attach(FakeReplaySource())
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        scheduler.nowMs += 4000
        session = null
        c.onSessionEnd("s1")
        c.drainBlocking(1000)
        assertEquals("s1", segments().single()["sessionId"])
    }

    @Test
    fun aSessionStopsUploadingOnceItsBudgetIsUsed() {
        val scheduler = ManualScheduler()
        val c = controller(scheduler, budget = CollectionBudget(maxBytes = 600))
        c.attach(FakeReplaySource())
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        for (i in 0 until 4) {
            c.flush(30_000, "e$i")
            scheduler.nowMs += 60_000
            c.drainBlocking(1000)
        }
        assertEquals(2, segments().size)
        val snapshot = c.budget.snapshot("s1")
        assertEquals(2L, snapshot["traceway.collection.events"])
        assertEquals(2L, snapshot["traceway.collection.dropped"])
        assertEquals(0L, c.budget.snapshot("s2")["traceway.collection.events"])
    }

    @Test
    fun offStopsTheSourceClearsFramesAndRefusesToFlush() {
        val source = FakeReplaySource()
        val c = controller()
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        assertTrue(source.running)
        c.apply(Mode.OFF, maxAgeMs = 600_000)
        assertFalse(source.running)
        assertTrue(source.clears > 0)
        assertFalse(c.flush(30_000, "e1"))
        c.drainBlocking(1000)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun offWhileDetachedClearsFramesAndInvalidatesAnUnfinishedClip() {
        val scheduler = ManualScheduler(ioInline = false)
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        val clears = source.clears
        assertTrue(c.flush(30_000, "before"))
        c.attach(null)
        c.apply(Mode.OFF, maxAgeMs = 600_000)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        c.attach(source)
        scheduler.runIo()
        assertTrue(http.requests.isEmpty())
        assertTrue(source.clears > clears)
        scheduler.ioInline = true
        assertTrue(c.flush(30_000, "after"))
        assertTrue(c.drainBlocking(1000))
        assertEquals("after", segments().single()["exceptionId"])
    }

    @Test
    fun switchingStreamingOffNeverStartsAnotherEncode() {
        val scheduler = ManualScheduler()
        val c = controller(scheduler)
        val source = FakeReplaySource()
        c.attach(source)
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        scheduler.advance(1000)
        c.apply(Mode.OFF, maxAgeMs = 600_000)
        assertTrue(source.captures.isEmpty())
        assertFalse(c.budget.hasUploaded("s1"))
    }

    @Test
    fun clipsAreAssembledOnTheIoPool() {
        val scheduler = ManualScheduler(ioInline = false)
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        assertTrue(c.flush(30_000, "e1"))
        assertTrue(source.captures.isEmpty())
        val drained = c.drain()
        assertFalse(drained.isDone)
        scheduler.runIo()
        assertTrue(drained.isDone)
        assertEquals("e1", segments().single()["exceptionId"])
    }

    @Test
    fun disablingReplayBeforeRecoveryPreventsALaterOptInFromSendingTheOldClip() {
        val spool = tmp.newFolder("recordings")
        val scheduler = ManualScheduler()
        fun transport(clock: ManualScheduler) =
            RecordingsTransport("https://h/api/recordings", "tok", http, clock, spoolDirectory = spool)
        val previous = transport(ManualScheduler(ioInline = false))
        previous.send(listOf(RecordingSegment(exceptionId = "before", events = emptyList())))
        assertEquals(1, previous.spool())

        val next = transport(scheduler)
        val controller = ReplayController(next, { session }, { index++ }, scheduler)
        controller.apply(Mode.BUFFER, maxAgeMs = 600_000)
        // The disk read is still waiting for a worker when the policy changes.
        controller.apply(Mode.OFF, maxAgeMs = 600_000)
        controller.apply(Mode.BUFFER, maxAgeMs = 600_000)
        next.loadSpooled()
        assertTrue("the earlier clip must not leave the device", http.requests.isEmpty())
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun aCrashAssemblesTheClipAtOnceAndSpoolsIt() {
        val scheduler = ManualScheduler(ioInline = false)
        val spool = tmp.newFolder("recordings")
        val source = FakeReplaySource()
        val c = ReplayController(
            transport = RecordingsTransport("https://h/api/recordings", "tok", http, scheduler, spoolDirectory = spool),
            sessionId = { session },
            nextSegmentIndex = { index++ },
            scheduler = scheduler,
        )
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        assertTrue(c.flush(30_000, "e1", sync = true))
        assertEquals(1, source.captures.size)
        assertEquals(1, c.spool(waitForClipsMs = 100))
        assertEquals(1, spool.listFiles()!!.size)
        // Attaching the next recorder before its policy arrives is not an explicit opt-out.
        val clock = ManualScheduler()
        val next = RecordingsTransport("https://h/api/recordings", "tok", http, clock, spoolDirectory = spool)
        val restarted = ReplayController(next, { session }, { index++ }, clock)
        restarted.attach(FakeReplaySource())
        restarted.apply(Mode.BUFFER, maxAgeMs = 600_000)
        next.loadSpooled()
        assertEquals("e1", segments().single()["exceptionId"])
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun theBudgetKeepsCountingAcrossARestartOfTheSession() {
        val store = StateStore(null)
        val a = CollectionBudget(maxBytes = 1000, store = store)
        assertTrue(a.admit("s1", 600))
        val b = CollectionBudget(maxBytes = 1000, store = store)
        assertFalse(b.admit("s1", 600))
        assertTrue(b.hasUploaded("s1"))
        assertTrue(b.admit("s2", 600))
        assertFalse(b.hasUploaded("s3"))
    }

    /** A source whose every clip shows one picture, [pictureBytes] large, that the session has not uploaded yet. */
    private class PictureSource(private val pictureBytes: Long) : FakeReplaySource() {
        val shown = ArrayList<Pair<String, Boolean>>()

        override fun captureRecording(clipId: String, sinceMs: Long?, untilMs: Long?, pictures: ClipPictures?): SessionRecordingPayload? {
            val name = "p${shown.size}"
            shown.add(name to (pictures?.take(name, pictureBytes) {} ?: true))
            return captureRecording(clipId, sinceMs, untilMs)
        }
    }

    @Test
    fun aClipsPicturesAreCountedWhenItIsTakenForUploadAndOnlyThen() {
        val scheduler = ManualScheduler(ioInline = false)
        val source = PictureSource(pictureBytes = 40)
        val c = controller(scheduler, budget = CollectionBudget(maxBytes = 1000, maxImageBytes = 100))
        fun imageBytes() = c.budget.snapshot("s1")["traceway.replay.image_bytes"]
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        // A clip cut, and replay switched off before it is assembled: dropped, nothing counted.
        assertTrue(c.flush(30_000, "e0"))
        c.apply(Mode.OFF, maxAgeMs = 600_000)
        scheduler.runIo()
        assertEquals(listOf("p0" to true), source.shown)
        assertEquals(0L, imageBytes())
        assertTrue(segments().isEmpty())

        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        scheduler.ioInline = true
        assertTrue(c.flush(30_000, "e1"))
        assertEquals(40L, imageBytes())
        scheduler.advance(60_000)
        assertTrue(c.flush(30_000, "e2"))
        assertEquals(80L, imageBytes())
        // No room for a third picture: the clip goes up with a placeholder.
        scheduler.advance(60_000)
        assertTrue(c.flush(30_000, "e3"))
        assertEquals("p3" to false, source.shown.last())
        assertEquals(80L, imageBytes())
        c.drainBlocking(1000)
        assertEquals(listOf("e1", "e2", "e3"), segments().map { it["exceptionId"] })
    }

    @Test
    fun aSegmentTheSessionsBytesRefuseCountsNoPicture() {
        val source = PictureSource(pictureBytes = 40)
        val c = controller(budget = CollectionBudget(maxBytes = 100, maxImageBytes = 100))
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        // A segment weighs more than the 100 bytes the session may upload.
        assertTrue(c.flush(30_000, "e1"))
        c.drainBlocking(1000)
        assertEquals(listOf("p0" to true), source.shown)
        assertTrue(segments().isEmpty())
        assertEquals(0L, c.budget.snapshot("s1")["traceway.replay.image_bytes"])
        assertEquals(1L, c.budget.snapshot("s1")["traceway.collection.dropped"])
    }

    @Test
    fun picturesHaveABudgetOfTheirOwnThatOutlivesARestart() {
        val store = StateStore(null)
        val rejected = ArrayList<String>()
        val a = CollectionBudget(maxBytes = 1000, store = store, maxImageBytes = 100)
        a.onRejected = { rejected.add("segment") }
        assertEquals(4L * 1024 * 1024, CollectionBudget().maxImageBytes)
        assertTrue(a.hasImageRoom("s1"))
        // A segment that carries three new pictures: the one past the image budget is left out of it, alone.
        val pictures = a.pictures("s1")
        val leftOut = ArrayList<String>()
        assertTrue(pictures.take("p0", 60) { leftOut.add("p0") })
        assertFalse("past the image budget", pictures.take("p1", 60) { leftOut.add("p1") })
        assertTrue(pictures.take("p2", 40) { leftOut.add("p2") })
        assertEquals("nothing is counted before the segment is taken for upload", 0L, a.snapshot("s1")["traceway.replay.image_bytes"])
        assertTrue(a.hasImageRoom("s1"))
        // Segment bytes are counted apart.
        assertTrue(a.admit("s1", 900, pictures = pictures))
        assertEquals(emptyList<String>(), leftOut)
        assertFalse(a.hasImageRoom("s1"))
        assertEquals(100L, a.snapshot("s1")["traceway.replay.image_bytes"])
        assertTrue(rejected.isEmpty())
        assertFalse(a.admit("s1", 200))
        assertEquals(listOf("segment"), rejected)

        val b = CollectionBudget(maxBytes = 1000, store = store, maxImageBytes = 100)
        assertFalse("a restart inside the session goes on counting", b.hasImageRoom("s1"))
        assertTrue(b.hasImageRoom("s2"))
        assertEquals(0L, b.snapshot("s2")["traceway.replay.image_bytes"])
    }

    @Test
    fun stricterMaskingOrImagesDropWhatWasRecordedAndLooserOnesNothing() {
        val source = FakeReplaySource()
        val c = controller()
        c.attach(source)
        val always = com.tracewayapp.traceway.TracewayImagePolicy.ALWAYS
        val wifi = com.tracewayapp.traceway.TracewayImagePolicy.WIFI
        val off = com.tracewayapp.traceway.TracewayImagePolicy.OFF
        c.apply(Mode.BUFFER, maxAgeMs = 600_000, maskAllInputs = false, images = always)
        val first = source.clears
        c.apply(Mode.BUFFER, maxAgeMs = 600_000, maskAllInputs = false, images = always)
        assertEquals("unchanged", first, source.clears)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000, maskAllInputs = true, images = always)
        assertEquals("masking on", first + 1, source.clears)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000, maskAllInputs = true, images = wifi)
        assertEquals("always to wifi", first + 2, source.clears)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000, maskAllInputs = false, images = always)
        assertEquals("both looser", first + 2, source.clears)
        c.apply(Mode.STREAM, maxAgeMs = 600_000, maskAllInputs = false, images = off)
        assertEquals("always to off, whatever else changes", first + 3, source.clears)
        assertTrue(source.running)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun aStillScreenStreamsNothingAfterItsFirstSegmentAndAChangeASegmentThatPlaysAlone() {
        val scheduler = ManualScheduler()
        val rows = RowScreens()
        val frames = FakeSource().apply { screen = rows.screen(20) }
        val recorder = WireframeRecorder(150, 5, frames, ManualMainThread(scheduler), scheduler::now)
        val c = controller(scheduler, segmentMs = 10_000)
        c.attach(recorder)
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        // The screen is captured once as streaming starts; then nothing draws for six segment windows.
        scheduler.advance(60_000)
        assertTrue(c.drainBlocking(1000))
        assertEquals("the screen was read once", 1, frames.captures)
        val still = segments()
        assertEquals("only the segment the screen was captured in", 1, still.size)
        assertEquals(0L, still.single()["segmentIndex"])

        // Something changes: the segment of that window goes up, and plays on its own (a full snapshot first).
        scheduler.advance(3_000)
        frames.screen = rows.screen(20) { if (it == 3) "row 3 changed" else "row $it" }
        frames.draw()
        scheduler.advance(7_000)
        assertTrue(c.drainBlocking(1000))
        val after = segments()
        assertEquals(2, after.size)
        assertEquals("segment indexes have no hole", 1L, after[1]["segmentIndex"])
        @Suppress("UNCHECKED_CAST")
        val events = after[1]["events"] as List<Map<String, Any?>>
        assertEquals("meta, then the full snapshot of the screen as it was", listOf(4L, 2L), events.take(2).map { it["type"] })
        assertEquals("then the change, 3 s into the window", 1, events.count { it["type"] == 3L })
        assertEquals("one request more", 2, http.requests.size)
        // A touch that changes nothing on the screen is still something to replay.
        recorder.pointerDown(1, 10f, 10f, touch = true)
        recorder.pointerUp(1, 10f, 10f, touch = true, tap = true)
        scheduler.advance(10_000)
        assertTrue(c.drainBlocking(1000))
        assertEquals("a tap alone", 3, segments().size)
        scheduler.advance(30_000)
        assertTrue(c.drainBlocking(1000))
        assertEquals("still again", 3, segments().size)
        // An exception on a still screen gets its clip all the same.
        assertTrue(c.flush(30_000, "e1"))
        assertTrue(c.drainBlocking(1000))
        assertEquals(1, segments().count { it["exceptionId"] == "e1" })
    }

    @Test
    fun aChangeReadBeforeACutAndKeptAfterItIsStreamedWithTheNextSegment() {
        val scheduler = ManualScheduler()
        val rows = RowScreens()
        val frames = FakeSource().apply { screen = rows.screen(20) }
        val recorder = WireframeRecorder(150, 5, frames, ManualMainThread(scheduler), scheduler::now)
        val c = controller(scheduler, segmentMs = 10_000)
        c.attach(recorder)
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        // The first segment, then a still window: the cut at 20 s uploads nothing.
        scheduler.advance(20_000)
        assertTrue(c.drainBlocking(1000))
        assertEquals(1, segments().size)
        // The screen changed just before that cut: its frame was read (and stamped) before it, and reaches the ring
        // after it, from the capture thread.
        val changed = rows.screen(20) { if (it == 3) "row 3 changed" else "row $it" }
        recorder.push(com.tracewayapp.traceway.wireframe.WireframeFrame(changed, 400f, 800f, scheduler.now() - 1))
        // Nothing changes after it: the user reads the new screen.
        scheduler.advance(10_000)
        assertTrue(c.drainBlocking(1000))
        val after = segments()
        assertEquals("the window the frame arrived in goes up", 2, after.size)
        assertTrue("with the new screen", after[1]["events"].toString().contains("row 3 changed"))
    }

    @Test
    fun aSessionOutsideTheReplaySampleUploadsNothingWhenItFollowsAStreamedOne() {
        val scheduler = ManualScheduler()
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        scheduler.advance(3000)
        // The streamed session ends and the next one starts; that it is outside replay.sessionSampleRate is applied
        // a moment later, while the controller still streams.
        session = null
        c.onSessionEnd("s1")
        session = "s2"
        c.onSessionStart()
        scheduler.advance(1)
        c.apply(Mode.STREAM, maxAgeMs = 600_000, sessionSampled = false)
        assertTrue(c.drainBlocking(1000))
        assertEquals(Mode.BUFFER, c.mode)
        assertEquals("only the streamed session's last segment", listOf("s1_0"), source.captures.map { it.clipId })
        assertTrue(segments().none { it["sessionId"] == "s2" })

        // A session inside the sample streams from its start, and its last seconds go up when streaming ends.
        session = null
        c.onSessionEnd("s2")
        session = "s3"
        index = 0
        c.onSessionStart()
        scheduler.advance(1)
        val started = scheduler.now()
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        scheduler.advance(8000)
        scheduler.advance(2000)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        assertTrue(c.drainBlocking(1000))
        val third = source.captures.filter { it.clipId.startsWith("s3") }
        assertEquals(listOf("s3_0", "s3_1"), third.map { it.clipId })
        assertEquals(started, third.first().since)
        assertEquals(scheduler.now(), third.last().until)
    }

    @Test
    fun leavingAScreenAtRestStillStreamsTheAppGoingAway() {
        val scheduler = ManualScheduler()
        val frames = FakeSource().apply { screen = RowScreens().screen(5) }
        val recorder = WireframeRecorder(150, 5, frames, ManualMainThread(scheduler), scheduler::now)
        val c = controller(scheduler, segmentMs = 10_000)
        c.attach(recorder)
        c.apply(Mode.STREAM, maxAgeMs = 600_000)
        scheduler.advance(25_000)
        assertTrue(c.drainBlocking(1000))
        assertEquals("the first segment, then a screen at rest", 1, segments().size)
        // The user leaves: the recorder's own activity callbacks put the away screen in the ring when the last
        // activity stops, and the SDK hears of the background a moment later (AppLifecycle waits 300 ms).
        recorder.setForeground(false)
        scheduler.advance(300)
        c.onPaused()
        assertTrue(c.drainBlocking(1000))
        val after = segments()
        assertEquals("the cut on the way out is uploaded", 2, after.size)
        assertTrue("with the app going away", after[1]["events"].toString().contains("App in the background"))
    }

    @Test
    fun theWallClockSetBackDoesNotHoldBackASessionsNextClip() {
        val scheduler = ManualScheduler()
        val source = FakeReplaySource()
        val c = controller(scheduler)
        c.attach(source)
        c.apply(Mode.BUFFER, maxAgeMs = 600_000)
        assertTrue(c.flush(30_000, null))
        // Ten minutes back (a time sync, the user); a capture's lookback a little later.
        scheduler.nowMs -= 600_000
        scheduler.advance(5000)
        assertTrue("the session's clip is not held back until the clock catches up", c.flush(30_000, null))
        assertTrue(c.drainBlocking(1000))
        val last = source.captures.last()
        assertEquals("s1_1", last.clipId)
        assertEquals(scheduler.now(), last.until)
        assertEquals(scheduler.now() - 30_000, last.since)
    }

    @Test
    fun theSegmentCutWhenStreamingEndsWithStricterMaskingIsNotUploaded() {
        val scheduler = ManualScheduler()
        val frames = FakeSource().apply {
            maskAllInputs = false
            screen = RowScreens().screen(2)
        }
        val recorder = WireframeRecorder(50, 10, frames, ManualMainThread(scheduler), scheduler::now)
        val c = controller(scheduler)
        c.attach(recorder)
        c.apply(Mode.STREAM, maxAgeMs = 600_000, maskAllInputs = false)
        scheduler.advance(3000)
        assertEquals(1, recorder.bufferedFrameCount)
        // One settings change ends the stream and switches masking on: what the last segment would hold is from before it.
        frames.maskAllInputs = true
        c.apply(Mode.BUFFER, maxAgeMs = 600_000, maskAllInputs = true)
        assertTrue(c.drainBlocking(1000))
        assertTrue(segments().isEmpty())
        scheduler.runDue()
        assertEquals("the screen as it is masked", 1, recorder.bufferedFrameCount)
    }
}
