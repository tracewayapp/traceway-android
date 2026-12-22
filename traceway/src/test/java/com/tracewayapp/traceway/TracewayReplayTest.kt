package com.tracewayapp.traceway

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.internal.Rfc3339
import com.tracewayapp.traceway.otel.FakeHttp
import com.tracewayapp.traceway.replay.FakeReplaySource
import com.tracewayapp.traceway.replay.segmentsOf
import com.tracewayapp.traceway.wireframe.LooperThread
import com.tracewayapp.traceway.wireframe.RealScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

/**
 * [TracewayReplay]: session replay on its own, driven by a caller that owns
 * the sessions and the settings (the React Native SDK). The engine runs on
 * a manual clock against a fake server; clips come from a fake source,
 * except where the real recorder and its hooks are the subject.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TracewayReplayTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val http = FakeHttp()
    private var scheduler = ManualScheduler(nowMs = Rfc3339.parse("2026-01-01T12:00:00Z")!!)
    private var source = FakeReplaySource()

    private val recordingsUrl = "https://traceway.test/api/recordings"

    /** How long a streamed segment is with the default options: the frame ring holds 30 s, a segment at most 10. */
    private val segmentMs = 10_000L

    @After
    fun tearDown() {
        TracewayReplay.stop()
        TracewayReplay.tapListener = null
        TracewayReplay.viewDescriber = null
        TracewayClient.resetForTest()
    }

    private fun start(
        directory: File? = null,
        options: TracewayReplayOptions = TracewayReplayOptions(token = "tok", baseUrl = "https://traceway.test"),
    ): Boolean = TracewayReplay.start(
        null,
        options,
        TracewayReplayOverrides(scheduler = scheduler, http = http, source = source, stateDirectory = directory),
    )

    private fun segments() = http.to(recordingsUrl).flatMap { segmentsOf(it) }

    private fun stream() = TracewayReplay.apply("stream", 600_000, true, true, "off")

    private fun buffer() = TracewayReplay.apply("buffer", 600_000, true, true, "off")

    /** A new process on the same disk: nothing of the engine is stopped or flushed, only what it wrote stays. */
    private fun restart(directory: File, waitForWrite: Boolean = true) {
        if (waitForWrite) scheduler.advance(300)
        TracewayReplay.killForTest()
        scheduler = ManualScheduler(nowMs = scheduler.now() + 60_000)
        source = FakeReplaySource()
        assertTrue(start(directory))
    }

    @Test
    fun startStopStart() {
        assertFalse(TracewayReplay.isRunning)
        assertTrue(start())
        assertTrue(TracewayReplay.isRunning)
        // Twice: the engine that runs stays.
        assertTrue(start())
        TracewayReplay.stop()
        assertFalse(TracewayReplay.isRunning)
        assertFalse(source.isRunning)
        TracewayReplay.stop()
        assertTrue(start())
        assertTrue(TracewayReplay.isRunning)
    }

    @Test
    fun nothingIsRecordedUntilApplyTurnsReplayOn() {
        assertTrue(start())
        TracewayReplay.setSession("s1")
        assertFalse(source.isRunning)
        assertFalse(TracewayReplay.flush(30_000, "e1"))
        buffer()
        assertTrue(source.isRunning)
    }

    @Test
    fun streamPostsTheSessionAsConsecutiveSegments() {
        assertTrue(start())
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(3 * segmentMs)
        assertTrue(TracewayReplay.drain(1000))
        val uploaded = segments()
        assertEquals(3, uploaded.size)
        assertTrue(uploaded.all { it["sessionId"] == "s1" && !it.containsKey("exceptionId") })
        assertEquals(listOf(0L, 1L, 2L), uploaded.map { it["segmentIndex"] })
        val request = http.to(recordingsUrl).first()
        assertEquals("Bearer tok", request.headers["Authorization"])
        // Each segment starts where the one before ended.
        val windows = source.captures.map { it.since to it.until }
        for (i in 1 until windows.size) assertEquals(windows[i - 1].second, windows[i].first)
    }

    @Test
    fun aSessionOutsideTheSampleBuffersWhereItWouldStream() {
        assertTrue(start())
        TracewayReplay.setSession("s1")
        TracewayReplay.apply("stream", 600_000, false, true, "off")
        scheduler.advance(3 * segmentMs)
        assertTrue(segments().isEmpty())
        assertTrue(TracewayReplay.flush(30_000, null))
        assertEquals("s1", segments().single()["sessionId"])
    }

    @Test
    fun aFlushInBufferModePostsTheExceptionsClip() {
        assertTrue(start())
        TracewayReplay.setSession("s1")
        buffer()
        scheduler.advance(20_000)
        assertTrue(segments().isEmpty())
        assertTrue(TracewayReplay.flush(10_000, "e1"))
        assertTrue(TracewayReplay.drain(1000))
        val clip = segments().single()
        assertEquals("e1", clip["exceptionId"])
        assertEquals("s1", clip["sessionId"])
        assertEquals(0L, clip["segmentIndex"])
        val capture = source.captures.single()
        assertEquals(10_000L, capture.until!! - capture.since!!)
        // Without a session the exception still gets its clip.
        TracewayReplay.setSession(null)
        scheduler.advance(5000)
        assertTrue(TracewayReplay.flush(10_000, "e2"))
        val orphan = segments().last()
        assertEquals("e2", orphan["exceptionId"])
        assertFalse(orphan.containsKey("sessionId"))
        // And without either there is nothing to attach a clip to.
        assertFalse(TracewayReplay.flush(10_000, null))
        assertFalse(TracewayReplay.flush(10_000, ""))
    }

    private fun restartWithSavedClip(mask: Boolean = true, images: String = "off"): File {
        val dir = tmp.newFolder("state")
        assertTrue(start(dir))
        TracewayReplay.setSession("s1")
        TracewayReplay.apply("buffer", 600_000, true, mask, images)
        assertTrue(TracewayReplay.flush(10_000, "fatal", sync = true))
        assertTrue(http.requests.isEmpty())
        assertEquals(1, File(dir, "recordings").listFiles()!!.count { it.name.endsWith(".json.gz") })
        restart(dir)
        return dir
    }

    @Test
    fun aSyncFlushLetsTheNextProcessSendEvenWithAnIdleWorker() {
        restartWithSavedClip()
        buffer()
        assertEquals("fatal", segments().single()["exceptionId"])
    }

    @Test
    fun aSavedClipWithoutInputMaskingCannotUploadWithMaskingEnabled() {
        val dir = restartWithSavedClip(mask = false)
        buffer()
        assertTrue(http.requests.isEmpty())
        assertTrue(File(dir, "recordings").listFiles()!!.isEmpty())
    }

    @Test
    fun relaxingMaskingWhileTheDiskReaderWaitsCannotRestoreADisallowedClip() {
        val dir = restartWithSavedClip(mask = false)
        scheduler.ioInline = false
        buffer()
        TracewayReplay.apply("buffer", 600_000, true, false, "off")
        scheduler.runIo()
        assertTrue(http.requests.isEmpty())
        assertTrue(File(dir, "recordings").listFiles()!!.isEmpty())
    }

    @Test
    fun aSavedClipWithPicturesCannotUploadUnderAStricterImagePolicy() {
        val dir = restartWithSavedClip(images = "always")
        TracewayReplay.apply("buffer", 600_000, true, true, "wifi")
        assertTrue(http.requests.isEmpty())
        assertTrue(File(dir, "recordings").listFiles()!!.isEmpty())
    }

    @Test
    fun turningReplayOffRemovesASavedClipEvenIfThisRunNeverEnablesIt() {
        val dir = restartWithSavedClip()
        TracewayReplay.apply("off", 600_000, true, true, "off")
        restart(dir)
        buffer()
        assertTrue(http.requests.isEmpty())
        assertTrue(File(dir, "recordings").listFiles()!!.isEmpty())
    }

    @Test
    fun aSyncFlushCanStillSendWithAnUnwritableRecordingDirectory() {
        val dir = tmp.newFolder("state")
        assertTrue(start(dir))
        TracewayReplay.setSession("s1")
        buffer()
        val spool = File(dir, "recordings")
        spool.deleteRecursively()
        spool.writeText("a file where the directory should be")
        assertTrue(TracewayReplay.flush(10_000, "fatal", sync = true))
        assertEquals("fatal", segments().single()["exceptionId"])
    }

    @Test
    fun aSyncFlushIsOnDiskBeforeItReturns() {
        val dir = tmp.newFolder("state")
        scheduler = ManualScheduler(nowMs = scheduler.now(), ioInline = false)
        assertTrue(start(dir))
        TracewayReplay.setSession("s1")
        buffer()
        // The state is not read yet: start touched no disk, and nothing can be flushed.
        assertFalse(source.isRunning)
        assertFalse(TracewayReplay.flush(10_000, "early", sync = true))
        scheduler.runIo()
        assertTrue(source.isRunning)
        assertTrue(TracewayReplay.flush(10_000, "fatal", sync = true))
        // Assembled on this thread, not on the I/O pool, and spooled though nothing was sent.
        assertEquals("fatal", source.captures.single().clipId)
        assertTrue(http.requests.isEmpty())
        val spooled = File(dir, "recordings").listFiles()!!.filter { it.name.endsWith(".json.gz") }
        assertEquals(1, spooled.size)

        // The next run sends it once replay is on.
        TracewayReplay.killForTest()
        scheduler = ManualScheduler(nowMs = scheduler.now() + 5000)
        source = FakeReplaySource()
        assertTrue(start(dir))
        assertTrue(http.requests.isEmpty())
        buffer()
        assertEquals("fatal", segments().single()["exceptionId"])
        assertTrue(File(dir, "recordings").listFiles()!!.none { it.name.endsWith(".json.gz") })
    }

    @Test
    fun aNewSessionCutsTheOldOnesLastSegmentAndCountsFromZero() {
        assertTrue(start())
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        scheduler.advance(3000)
        TracewayReplay.setSession("s2")
        scheduler.advance(segmentMs)
        // The same id again changes nothing.
        TracewayReplay.setSession("s2")
        scheduler.advance(segmentMs)
        val uploaded = segments()
        assertEquals(listOf("s1" to 0L, "s1" to 1L, "s2" to 0L, "s2" to 1L), uploaded.map { it["sessionId"] to it["segmentIndex"] })
        // The last 3 seconds of s1 are its own, and s2 starts where s1 ended.
        val s1Last = source.captures[1]
        assertEquals(3000L, s1Last.until!! - s1Last.since!!)
        assertEquals(s1Last.until, source.captures[2].since)

        // No session: the one that ended gets its last segment, and nothing streams after it.
        scheduler.advance(2000)
        TracewayReplay.setSession(null)
        assertEquals("s2" to 2L, segments().last().let { it["sessionId"] to it["segmentIndex"] })
        val before = segments().size
        scheduler.advance(30_000)
        assertEquals(before, segments().size)
    }

    @Test
    fun theNextSegmentIndexSurvivesAKillAsSoonAsTheUploadFinishes() {
        val dir = tmp.newFolder("state")
        assertTrue(start(dir))
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        assertEquals(listOf(0L), segments().map { it["segmentIndex"] })

        restart(dir, waitForWrite = false)
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        assertEquals(listOf(0L, 1L), segments().map { it["segmentIndex"] })
        assertEquals(2L, TracewayReplay.stats()["traceway.collection.events"])
    }

    @Test
    fun aDamagedCounterDoesNotRestartTheCallersSessionAtZero() {
        val dir = tmp.newFolder("state")
        File(dir, "state.json").writeText("""{"session":{"id":"s1","segmentIndex":4294967296}}""")
        assertTrue(start(dir))
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        TracewayReplay.setSession("s1")
        scheduler.advance(segmentMs)
        assertTrue(segments().isEmpty())

        TracewayReplay.setSession("s2")
        scheduler.advance(segmentMs)
        assertEquals(listOf("s2" to 0L), segments().map { it["sessionId"] to it["segmentIndex"] })
    }

    @Test
    fun theSegmentIndexGoesOnAfterARestartWithTheSameSession() {
        val dir = tmp.newFolder("state")
        assertTrue(start(dir))
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(2 * segmentMs)
        assertEquals(listOf(0L, 1L), segments().map { it["segmentIndex"] })

        restart(dir)
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        assertEquals(listOf(0L, 1L, 2L), segments().filter { it["sessionId"] == "s1" }.map { it["segmentIndex"] })
        // What the session uploaded before the restart still counts against its budget.
        assertEquals(3L, TracewayReplay.stats()["traceway.collection.events"])

        restart(dir)
        TracewayReplay.setSession("s9")
        stream()
        scheduler.advance(segmentMs)
        assertEquals(listOf(0L), segments().filter { it["sessionId"] == "s9" }.map { it["segmentIndex"] })
        assertEquals(1L, TracewayReplay.stats()["traceway.collection.events"])
    }

    @Test
    fun offDiscardsWhatWasRecordedAndWhatWaits() {
        http.handler = { com.tracewayapp.traceway.internal.HttpResponse(503) }
        assertTrue(start())
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        // One segment waits for its retry.
        assertEquals(1, http.to(recordingsUrl).size)
        TracewayReplay.apply("off", 600_000, true, true, "off")
        assertFalse(source.isRunning)
        assertTrue(source.clears > 0)
        http.clear()
        scheduler.advance(10 * 60_000)
        assertTrue(http.requests.isEmpty())
        assertFalse(TracewayReplay.flush(30_000, "e1"))
        // An unknown mode is off too.
        TracewayReplay.apply("stream", 600_000, true, true, "off")
        assertTrue(source.isRunning)
        TracewayReplay.apply("video", 600_000, true, true, "off")
        assertFalse(source.isRunning)
    }

    @Test
    fun stricterSettingsDropWhatWasRecordedBefore() {
        assertTrue(start())
        TracewayReplay.setSession("s1")
        TracewayReplay.apply("buffer", 600_000, true, false, "always")
        val clears = source.clears
        TracewayReplay.apply("buffer", 600_000, true, false, "wifi")
        assertEquals(clears + 1, source.clears)
        TracewayReplay.apply("buffer", 600_000, true, true, "wifi")
        assertEquals(clears + 2, source.clears)
        // An unknown image policy is the strictest.
        TracewayReplay.apply("buffer", 600_000, true, true, "sometimes")
        assertEquals(clears + 3, source.clears)
        TracewayReplay.apply("buffer", 600_000, true, true, "off")
        assertEquals(clears + 3, source.clears)
    }

    @Test
    fun statsCarryTheBudgetAndTheFailedSegments() {
        http.handler = { com.tracewayapp.traceway.internal.HttpResponse(400) }
        assertTrue(start())
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(2 * segmentMs)
        val stats = TracewayReplay.stats()
        assertEquals(2L, stats["traceway.collection.events"])
        assertEquals(0L, stats["traceway.collection.dropped"])
        assertEquals(10_000L, stats["traceway.collection.max_events"])
        assertEquals(2L, stats["traceway.replay.failed_segments"])
        assertTrue(stats.values.all { it is Long || it is Double })
    }

    @Test
    fun stopUploadsAStreamingSessionsLastSeconds() {
        assertTrue(start())
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        scheduler.advance(2500)
        TracewayReplay.stop()
        assertEquals(listOf(0L, 1L), segments().map { it["segmentIndex"] })
        val last = source.captures.last()
        assertEquals(2500L, last.until!! - last.since!!)
        // Stopped: nothing streams, and calls do nothing.
        scheduler.advance(60_000)
        assertEquals(2, segments().size)
    }

    @Test
    fun stopSnapshotsLastSegmentBeforePushBlankCanEvictOldestFrame() {
        val asyncScheduler = ManualScheduler(nowMs = scheduler.now(), ioInline = false)
        val fakeFrameSource = com.tracewayapp.traceway.wireframe.FakeSource()
        val recorder = com.tracewayapp.traceway.wireframe.WireframeRecorder(
            maxFrames = 2,
            fps = 10,
            source = fakeFrameSource,
            mainThread = com.tracewayapp.traceway.wireframe.ManualMainThread(asyncScheduler),
            clock = asyncScheduler::now,
        )
        val engine = com.tracewayapp.traceway.replay.ReplayEngine(
            recordingsUrl = recordingsUrl,
            token = "tok",
            fps = 10,
            maxBufferFrames = 2,
            debug = false,
            scheduler = asyncScheduler,
            http = http,
            directory = null,
        )
        engine.attach(recorder)
        engine.setSession("s-ring")
        engine.apply(com.tracewayapp.traceway.core.Mode.STREAM, 600_000L, true, true, TracewayImagePolicy.OFF)
        asyncScheduler.runIo()

        // Fill the 2-frame ring completely: frame 0 ("first-screen") and frame 1 ("second-screen").
        val rows = com.tracewayapp.traceway.wireframe.RowScreens()
        fakeFrameSource.screen = rows.screen(0)
        asyncScheduler.advance(1000)
        fakeFrameSource.draw()
        asyncScheduler.advance(1000)
        fakeFrameSource.screen = rows.screen(1)
        fakeFrameSource.draw()
        asyncScheduler.advance(1000)
        assertEquals(2, recorder.bufferedFrameCount)

        // stop() must snapshot the last segment BEFORE recorder.stop() calls pushBlank() and evicts frame 0.
        engine.stop()
        asyncScheduler.runIo()

        val uploaded = segments()
        assertEquals(1, uploaded.size)
        val eventsText = uploaded.single()["events"].toString()
        assertTrue("first frame must not be evicted before snapshot: $eventsText", eventsText.contains("row 0"))
        assertTrue("second frame must be present: $eventsText", eventsText.contains("row 1"))
    }

    @Test
    fun whatStopCannotSendWaitsOnDiskForTheNextStart() {
        val dir = tmp.newFolder("state")
        http.handler = { com.tracewayapp.traceway.internal.HttpResponse(0) }
        assertTrue(start(dir))
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        TracewayReplay.stop()
        assertTrue(File(dir, "recordings").listFiles()!!.any { it.name.endsWith(".json.gz") })

        http.handler = { com.tracewayapp.traceway.internal.HttpResponse(200) }
        http.clear()
        scheduler = ManualScheduler(nowMs = scheduler.now() + 1000)
        source = FakeReplaySource()
        assertTrue(start(dir))
        stream()
        assertEquals(listOf("s1"), segments().map { it["sessionId"] })
    }

    @Test
    fun callsBeforeStartAndAfterStopDoNothing() {
        fun everything() {
            TracewayReplay.setSession("s1")
            TracewayReplay.apply("stream", 600_000, true, true, "always")
            assertFalse(TracewayReplay.flush(30_000, "e1"))
            assertFalse(TracewayReplay.flush(30_000, null, sync = true))
            TracewayReplay.setScreenName("/home")
            assertTrue(TracewayReplay.stats().isEmpty())
            assertFalse(TracewayReplay.drain(10))
            TracewayReplay.stop()
            assertFalse(TracewayReplay.isRunning)
        }
        everything()
        assertTrue(start())
        TracewayReplay.stop()
        everything()
        scheduler.advance(60_000)
        assertTrue(http.requests.isEmpty())
        assertTrue(TracewayReplay.deviceAttributes(app).containsKey("os.name"))
    }

    @Test
    fun startNeedsATokenAndAServerUrl() {
        assertFalse(start(options = TracewayReplayOptions(token = "  ")))
        assertFalse(start(options = TracewayReplayOptions(token = null)))
        assertFalse(start(options = TracewayReplayOptions(token = "tok", baseUrl = "ftp://traceway.test")))
        assertFalse(TracewayReplay.start(null, TracewayReplayOptions(token = "tok")))
        assertFalse(TracewayReplay.start(app, null))
        assertFalse(TracewayReplay.isRunning)
        // The server URL is normalized as Traceway.init normalizes it.
        assertTrue(start(options = TracewayReplayOptions(token = " tok ", baseUrl = "traceway.test/api/")))
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(segmentMs)
        assertEquals(1, http.to(recordingsUrl).size)
    }

    @Test
    fun startRefusesWhileAFullClientRecordsTheScreen() {
        TracewayClient.initializeForTest(
            "tok@https://traceway.test",
            TracewayOptions(screenCapture = true, remoteConfig = false),
            TracewayTestOverrides(http = FakeHttp(), scheduler = ManualScheduler()),
        )
        assertFalse(start())
        assertFalse(TracewayReplay.isRunning)

        // A client that does not record the screen is no obstacle, and neither is one that was shut down.
        TracewayClient.initializeForTest(
            "tok@https://traceway.test",
            TracewayOptions(screenCapture = false, remoteConfig = false),
            TracewayTestOverrides(http = FakeHttp(), scheduler = ManualScheduler()),
        )
        assertTrue(start())
        TracewayReplay.stop()
        TracewayClient.resetForTest()
        assertTrue(start())
    }

    // ---- the real recorder and its hooks ------------------------------------------

    private fun lifecycleCallbacks(): Int {
        val field = Application::class.java.getDeclaredField("mActivityLifecycleCallbacks").apply { isAccessible = true }
        return (field.get(app) as java.util.ArrayList<*>).size
    }

    /** The engine with its real recorder, threads and clock; only the server is a fake. */
    private fun startOnDevice(): Boolean = TracewayReplay.start(
        app,
        TracewayReplayOptions(token = "tok", baseUrl = "https://traceway.test"),
        // The capture thread on the main looper: Robolectric ends every other looper after a test.
        TracewayReplayOverrides(http = http, stateDirectory = tmp.newFolder(), captureThread = LooperThread { Looper.getMainLooper() }),
    )

    /** What a device does every frame, for [ms]: draw the windows, then tell their observers. */
    private fun frames(screen: RealScreen, ms: Long) {
        val end = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < end) {
            for (w in screen.windows()) {
                if (w.view.viewTreeObserver.isAlive) w.view.viewTreeObserver.dispatchOnDraw()
            }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            Thread.sleep(20)
        }
    }

    @Test
    fun theHooksAreInstalledByStartAndGoneAfterStop() {
        val before = lifecycleCallbacks()
        assertTrue(startOnDevice())
        // The recorder's foreground tracker, the touch tracker and the lifecycle.
        assertEquals(before + 3, lifecycleCallbacks())
        TracewayReplay.stop()
        assertEquals(before, lifecycleCallbacks())
        assertTrue(startOnDevice())
        assertEquals(before + 3, lifecycleCallbacks())
        TracewayReplay.stop()
        assertEquals(before, lifecycleCallbacks())
    }

    @Test
    fun theRealRecorderUploadsWhatIsOnScreen() {
        assertTrue(startOnDevice())
        TracewayReplay.setSession("s1")
        TracewayReplay.setScreenName("/checkout")
        TracewayReplay.apply("buffer", 600_000, true, true, "off")
        val screen = RealScreen.open { a ->
            FrameLayout(a).apply { addView(TextView(a).apply { text = "Order 1042" }) }
        }
        frames(screen, 1500)
        assertTrue(TracewayReplay.flush(30_000, "e1"))
        assertTrue(TracewayReplay.drain(5000))
        val clip = segments().single { it["exceptionId"] == "e1" }
        val events = clip["events"].toString()
        assertTrue(events.contains("Order 1042"))
        assertTrue(events.contains("/checkout"))
        val stats = TracewayReplay.stats()
        assertTrue(stats.containsKey("traceway.replay.capture_rate"))
        assertTrue(stats.containsKey("traceway.replay.dropped_captures"))
        assertTrue(stats.values.all { it is Long || it is Double })
    }

    @Test
    fun aTapReachesTheTapListenerWithWhatWasTapped() {
        val taps = ArrayList<TracewayTap>()
        TracewayReplay.tapListener = TracewayTapListener { taps.add(it) }
        assertTrue(startOnDevice())
        lateinit var pay: Button
        lateinit var secret: Button
        val screen = RealScreen.open { a ->
            FrameLayout(a).apply {
                pay = Button(a).apply {
                    text = "Pay now"
                    setOnClickListener { }
                }
                secret = Button(a).apply {
                    text = "4111 1111"
                    tracewayMask = TracewayMaskMode.blur()
                    setOnClickListener { }
                }
                addView(pay, FrameLayout.LayoutParams(300, 120))
                addView(secret, FrameLayout.LayoutParams(300, 120).apply { topMargin = 200 })
            }
        }
        screen.idle()

        fun tap(x: Float, y: Float) {
            val window = screen.activity.window
            val at = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            val up = MotionEvent.obtain(at, at + 30, MotionEvent.ACTION_UP, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            window.callback.dispatchTouchEvent(down)
            window.callback.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            shadowOf(Looper.getMainLooper()).idle()
        }

        val at = IntArray(2)
        pay.getLocationInWindow(at)
        tap(at[0] + 20f, at[1] + 20f)
        assertEquals(1, taps.size)
        val tap = taps.single()
        assertEquals("Pay now", tap.text)
        assertEquals("Button", tap.tag)
        assertNotNull(tap.selector)
        assertEquals((at[0] + 20f) / screen.density, tap.x, 1f)

        secret.getLocationInWindow(at)
        tap(at[0] + 20f, at[1] + 20f)
        assertEquals(2, taps.size)
        assertNull("a masked control reports no text", taps.last().text)

        // A listener that throws is the listener's problem, not the app's touch.
        TracewayReplay.tapListener = TracewayTapListener { throw IllegalStateException("listener") }
        pay.getLocationInWindow(at)
        tap(at[0] + 20f, at[1] + 20f)

        TracewayReplay.tapListener = TracewayTapListener { taps.add(it) }
        TracewayReplay.stop()
        tap(at[0] + 20f, at[1] + 20f)
        assertEquals("no taps after stop", 2, taps.size)
    }

    // ---- crash safety ---------------------------------------------------------------

    private fun callWithNulls(): List<String> {
        val thrown = ArrayList<String>()
        val methods = TracewayReplay::class.java.declaredMethods.filter {
            Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name
        }.sortedBy { it.name + it.parameterCount }
        assertTrue(methods.size >= 12)
        for (m in methods) {
            val args = m.parameterTypes.map { type ->
                when (type) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Double.TYPE -> 0.0
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }.toTypedArray()
            try {
                m.invoke(null, *args)
            } catch (e: InvocationTargetException) {
                thrown.add("${m.name}(${m.parameterTypes.joinToString { it.simpleName }}): ${e.targetException}")
            }
        }
        return thrown
    }

    @Test
    fun javaNullsNeverReachTheApp() {
        assertEquals("before start", emptyList<String>(), callWithNulls())
        assertTrue(start())
        assertEquals("while it runs", emptyList<String>(), callWithNulls())
        // stop() was one of the calls.
        assertFalse(TracewayReplay.isRunning)
        assertEquals("after stop", emptyList<String>(), callWithNulls())
    }

    @Test
    fun aSourceAndATransportThatThrowNeverReachTheCaller() {
        source = object : FakeReplaySource() {
            override fun captureRecording(clipId: String, sinceMs: Long?, untilMs: Long?) = throw OutOfMemoryError("clip")
            override fun clearBuffer() = throw IllegalStateException("clear")
            override fun stop() = throw IllegalStateException("stop")
        }
        http.handler = { throw IllegalStateException("transport") }
        assertTrue(start())
        TracewayReplay.setSession("s1")
        stream()
        scheduler.advance(2 * segmentMs)
        assertTrue(TracewayReplay.flush(30_000, "e1"))
        TracewayReplay.flush(30_000, "e2", sync = true)
        TracewayReplay.setSession("s2")
        TracewayReplay.apply("buffer", 600_000, true, true, "off")
        TracewayReplay.apply("off", 600_000, true, true, "off")
        TracewayReplay.drain(100)
        TracewayReplay.stats()
        TracewayReplay.stop()
        assertFalse(TracewayReplay.isRunning)

        // The next engine works.
        source = FakeReplaySource()
        http.handler = { com.tracewayapp.traceway.internal.HttpResponse(200) }
        http.clear()
        assertTrue(start())
        TracewayReplay.setSession("s3")
        stream()
        scheduler.advance(segmentMs)
        assertEquals("s3", segments().single()["sessionId"])
    }

    @Test
    fun concurrentCallsFromManyThreadsNeverThrow() {
        val dir = tmp.newFolder("state")
        val failures = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val threads = (0 until 8).map { n ->
            Thread {
                try {
                    repeat(40) { i ->
                        when ((n + i) % 8) {
                            0 -> TracewayReplay.start(
                                null,
                                TracewayReplayOptions(token = "tok", baseUrl = "https://traceway.test"),
                                TracewayReplayOverrides(http = http, source = FakeReplaySource(), stateDirectory = dir),
                            )
                            1 -> TracewayReplay.setSession("s${i % 3}")
                            2 -> TracewayReplay.apply(if (i % 2 == 0) "stream" else "buffer", 600_000, true, i % 3 == 0, "wifi")
                            3 -> TracewayReplay.flush(30_000, "e$i", sync = i % 5 == 0)
                            4 -> TracewayReplay.stats()
                            5 -> TracewayReplay.setScreenName("/s$i")
                            6 -> TracewayReplay.drain(5)
                            else -> TracewayReplay.stop()
                        }
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(20_000) }
        assertEquals(emptyList<Throwable>(), failures)
    }
}
