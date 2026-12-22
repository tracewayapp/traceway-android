package com.tracewayapp.traceway.wireframe

import android.app.Activity
import com.tracewayapp.traceway.internal.ManualScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The recorder follows the app's activities: it records while one is
 * started and shows "App in the background" once none is, whether the SDK
 * started before the first activity (a cold start) or while one was
 * already on screen (Traceway started after a consent screen, or again).
 */
@RunWith(RobolectricTestRunner::class)
class ForegroundTrackerTest {
    private val scheduler = ManualScheduler()
    private val source = FakeSource().apply { screen = RowScreens().screen(1) }
    private val recorder = WireframeRecorder(50, 10, source, ManualMainThread(scheduler), scheduler::now)
    private val app = RuntimeEnvironment.getApplication()
    private var callbacks: android.app.Application.ActivityLifecycleCallbacks? = null

    @After
    fun tearDown() {
        callbacks?.let { app.unregisterActivityLifecycleCallbacks(it) }
    }

    private fun attach() {
        recorder.start()
        callbacks = recorder.attach(app)
        scheduler.runDue()
    }

    /** What the replay shows at the end of the recording. */
    private fun showing(): List<String> {
        scheduler.advance(1000)
        source.draw()
        scheduler.advance(1000)
        val clip = recorder.captureRecording("c", null, scheduler.now())!!
        return Mirror().apply { play(clip.events) }.texts()
    }

    @Test
    fun afterAColdStartTheBackgroundShowsWhenTheLastActivityStops() {
        attach()
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals(listOf("row 0", "row 1"), showing())
        activity.pause().stop()
        assertEquals(listOf("App in the background"), showing())
    }

    @Test
    fun anActivityShownBeforeTheRecorderKeepsItRecordingUntilTheLastActivityStops() {
        val before = Robolectric.buildActivity(Activity::class.java).setup()
        attach()
        assertEquals(listOf("row 0", "row 1"), showing())
        before.pause()
        val next = Robolectric.buildActivity(Activity::class.java).setup()
        before.stop()
        assertEquals(listOf("row 0", "row 1"), showing())
        next.pause().stop()
        assertEquals(listOf("App in the background"), showing())
    }

    @Test
    fun reflectionFailureDuringColdStartDoesNotStickForegroundTrue() {
        recorder.start()
        val tracker = ForegroundTracker(recorder, app, ManualMainThread(scheduler), anyShowing = { null })
        app.registerActivityLifecycleCallbacks(tracker)
        callbacks = tracker
        scheduler.runDue()

        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals(listOf("row 0", "row 1"), showing())
        activity.pause().stop()
        assertEquals(listOf("App in the background"), showing())
    }

    @Test
    fun rotationToBackgroundTransitionsToBackgroundAfterDeferredCheck() {
        attach()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals(listOf("row 0", "row 1"), showing())

        // Simulate stopping for a configuration change (rotation) with no recreated activity starting.
        val activity = controller.get()
        val rotating = object : Activity() {
            override fun isChangingConfigurations(): Boolean = true
        }
        // Track rotating activity starting, stop the initial activity, then stop rotating with isChangingConfigurations=true.
        callbacks!!.onActivityStarted(rotating)
        controller.pause().stop()
        assertEquals(listOf("row 0", "row 1"), showing())

        callbacks!!.onActivityStopped(rotating)
        // Still foreground right away while waiting for the recreated activity.
        scheduler.advance(500)
        source.draw()
        scheduler.advance(200)
        val midClip = recorder.captureRecording("mid", null, scheduler.now())!!
        assertEquals(listOf("row 0", "row 1"), Mirror().apply { play(midClip.events) }.texts())

        // Past the 1000 ms config-change grace period with no restart -> transitions to background.
        scheduler.advance(500)
        assertEquals(listOf("App in the background"), showing())
    }

    @Test
    fun normalRotationCancelsDeferredBackgroundCheck() {
        attach()
        val rotating = object : Activity() {
            override fun isChangingConfigurations(): Boolean = true
        }
        val recreated = Activity()
        callbacks!!.onActivityStarted(rotating)
        assertEquals(listOf("row 0", "row 1"), showing())

        callbacks!!.onActivityStopped(rotating)
        scheduler.advance(400)
        callbacks!!.onActivityStarted(recreated)
        // Even well past 1000 ms, the cancelled deferred check must not blank the screen.
        scheduler.advance(2000)
        assertEquals(listOf("row 0", "row 1"), showing())
        callbacks!!.onActivityStopped(recreated)
        assertEquals(listOf("App in the background"), showing())
    }
}
