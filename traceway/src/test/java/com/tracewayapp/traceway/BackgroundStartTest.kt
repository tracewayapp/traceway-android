package com.tracewayapp.traceway

import android.app.Activity
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import android.os.Looper
import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.internal.ShadowProcessImportance
import com.tracewayapp.traceway.metrics.Decoded
import com.tracewayapp.traceway.otel.FakeHttp
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * A process Android starts for a push, a job or a broadcast is not the user in the app: the SDK's start
 * there neither opens a session nor counts as activity of the one the user left. Android tells such a
 * start by the importance of the process, which is "foreground" from `Application.onCreate` on only when
 * the process was started to show an activity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowProcessImportance::class])
class BackgroundStartTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val http = FakeHttp()
    private val options = TracewayOptions(token = "tok", baseUrl = "https://traceway.test", remoteConfig = false)
    private lateinit var state: File

    private class Logs : LogRecordExporter {
        private val items = ArrayList<LogRecordData>()
        val all: List<LogRecordData> get() = synchronized(items) { ArrayList(items) }
        override fun export(logs: Collection<LogRecordData>): CompletableResultCode {
            synchronized(items) { items.addAll(logs) }
            return CompletableResultCode.ofSuccess()
        }
        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    private val logs = Logs()

    @Before
    fun setUp() {
        ShadowProcessImportance.reset()
        state = tmp.newFolder("state")
    }

    @After
    fun tearDown() {
        TracewayClient.resetForTest()
        ShadowProcessImportance.reset()
    }

    private fun overrides(scheduler: ManualScheduler, startThread: (Runnable) -> Unit = { it.run() }) = TracewayTestOverrides(
        logExporter = logs,
        http = http,
        scheduler = scheduler,
        stateDirectory = state,
        startThread = startThread,
        random = { 0.5 },
    )

    /** A start of the SDK in `Application.onCreate` of a process whose importance is [importance]. */
    private fun launch(
        scheduler: ManualScheduler,
        importance: Int,
        startThread: (Runnable) -> Unit = { it.run() },
    ): TracewayClient {
        ShadowProcessImportance.importance = importance
        return TracewayClient.initialize(app, options, overrides(scheduler, startThread))
    }

    /**
     * An earlier run of the app: the user opens it at [scheduler]'s time, leaves it a minute later, and
     * Android kills the process in the background. Returns the session and when the user left.
     */
    private fun earlierRun(scheduler: ManualScheduler): Pair<String, Long> {
        val client = TracewayClient.initializeForTest(null, options, overrides(scheduler))
        val session = client.currentSessionId!!
        scheduler.advance(60_000)
        val left = scheduler.now()
        client.simulateLifecycle(foreground = false)
        client.flush(2000)
        TracewayClient.killForTest()
        return session to left
    }

    private fun LogRecordData.attr(key: String): Any? {
        var found: Any? = null
        attributes.forEach { k, v -> if (k.key == key) found = v }
        return found
    }

    private fun named(name: String): List<LogRecordData> = logs.all.filter { it.eventName == name }

    private fun openTheApp() {
        Robolectric.buildActivity(Activity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun aStartInTheBackgroundOpensNoSessionUntilTheAppIsOpened() {
        val scheduler = ManualScheduler()
        val client = launch(scheduler, RunningAppProcessInfo.IMPORTANCE_SERVICE)
        client.captureMessage("a push arrived")
        client.flush(2000)
        assertNull("nobody is in the app", client.currentSessionId)
        assertEquals(emptyList<LogRecordData>(), named("session.start"))
        assertNull("recorded outside any session", named("traceway.message").single().attr("session.id"))

        // Half an hour later the user opens the app: the session starts then.
        scheduler.advance(30 * 60_000)
        openTheApp()
        client.flush(2000)
        val session = client.currentSessionId
        assertNotNull(session)
        val start = named("session.start").single()
        assertEquals(session, start.attr("session.id"))
        assertEquals(scheduler.now(), start.timestampEpochNanos / 1_000_000)
    }

    @Test
    fun aStartInTheBackgroundIsNotActivityOfTheSessionTheUserLeft() {
        val first = ManualScheduler()
        val (session, left) = earlierRun(first)

        // Ten minutes after the user left, a push starts the process: the session is still open, and stays as it was.
        val scheduler = ManualScheduler(nowMs = left + 10 * 60_000)
        val client = launch(scheduler, RunningAppProcessInfo.IMPORTANCE_SERVICE)
        assertEquals("the same session", session, client.currentSessionId)
        client.captureMessage("a push arrived")
        client.flush(2000)
        assertEquals(session, named("traceway.message").single().attr("session.id"))

        // Fifteen minutes after the user left it is over, whatever started the process in between.
        scheduler.advance(5 * 60_000 + 30_000)
        client.flush(2000)
        val end = named("session.end").singleOrNull { it.attr("session.id") == session }
        assertNotNull("the session ends fifteen minutes after the user left", end)
        assertEquals("at its last activity, when the user left", left, end!!.timestampEpochNanos / 1_000_000)
        assertNull(client.currentSessionId)

        // The user comes back twenty minutes after leaving: a new session.
        scheduler.advance(4 * 60_000 + 30_000)
        openTheApp()
        client.flush(2000)
        assertNotEquals(session, client.currentSessionId)
        assertEquals(listOf(client.currentSessionId), named("session.start").map { it.attr("session.id") }.drop(1))
    }

    @Test
    fun aStartInTheBackgroundEndsASessionThatIsOverAndStartsNone() {
        val first = ManualScheduler()
        val (session, left) = earlierRun(first)

        val scheduler = ManualScheduler(nowMs = left + 16 * 60_000)
        val client = launch(scheduler, RunningAppProcessInfo.IMPORTANCE_CACHED)
        client.flush(2000)
        val end = named("session.end").single { it.attr("session.id") == session }
        assertEquals("at its last activity", left, end.timestampEpochNanos / 1_000_000)
        assertNull("and none is started for the push", client.currentSessionId)
        assertEquals(listOf(session), named("session.start").map { it.attr("session.id") })

        openTheApp()
        assertNotNull(client.currentSessionId)
        assertNotEquals(session, client.currentSessionId)
    }

    @Test
    fun aNormalLaunchStartsItsSessionWithTheSdk() {
        val scheduler = ManualScheduler()
        val client = launch(scheduler, RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        val session = client.currentSessionId
        assertNotNull("before any activity started", session)
        scheduler.advance(400)
        openTheApp()
        client.captureMessage("hello")
        client.flush(2000)
        assertEquals("the activity that follows is the same session", session, client.currentSessionId)
        val start = named("session.start").single()
        assertEquals(scheduler.now() - 400, start.timestampEpochNanos / 1_000_000)
        assertEquals(
            listOf("session.start" to session, "traceway.message" to session),
            logs.all.filter { it.eventName == "session.start" || it.eventName == "traceway.message" }.map { it.eventName to it.attr("session.id") },
        )
    }

    @Test
    fun aRestartInTheForegroundContinuesTheSessionAsActivity() {
        val first = ManualScheduler()
        val (session, left) = earlierRun(first)

        // The user opens the app again ten minutes later: the session goes on, counted from now.
        val scheduler = ManualScheduler(nowMs = left + 10 * 60_000)
        val client = launch(scheduler, RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        assertEquals(session, client.currentSessionId)
        scheduler.advance(14 * 60_000)
        assertEquals("fourteen minutes after the restart it is still open", session, client.currentSessionId)
        scheduler.advance(90_000)
        client.flush(2000)
        val end = named("session.end").single { it.attr("session.id") == session }
        assertEquals("ended at the restart, its last activity", left + 10 * 60_000, end.timestampEpochNanos / 1_000_000)
    }

    @Test
    fun whenTheImportanceCannotBeReadTheStartIsAForegroundOne() {
        ShadowProcessImportance.failing = true
        val client = launch(ManualScheduler(), RunningAppProcessInfo.IMPORTANCE_CACHED)
        assertNotNull(client.currentSessionId)
    }

    @Test
    fun aLateStartWithAnActivityOnScreenIsAForegroundOne() {
        // Traceway.init after a consent screen: the activity is showing, whatever Android says of the process.
        Robolectric.buildActivity(Activity::class.java).setup().visible()
        shadowOf(Looper.getMainLooper()).idle()
        val client = launch(ManualScheduler(), RunningAppProcessInfo.IMPORTANCE_SERVICE)
        assertNotNull(client.currentSessionId)
    }

    @Test
    fun customMetricsImmediatelyAfterInitWaitForTheFirstSession() {
        var start: Runnable? = null
        val client = launch(ManualScheduler(), RunningAppProcessInfo.IMPORTANCE_FOREGROUND, startThread = { start = it })
        val plan = StringBuilder("trial")
        val dims = mapOf("plan" to plan)
        Traceway.metric("checkout.duration", 420.0, dims)
        Traceway.count("cart.add", 2.0, dims)
        plan.append("-expired")
        start!!.run()
        client.flush(2000)
        val metrics = Decoded(http.to("https://traceway.test/api/otel/v1/metrics").map { it.plain })
        assertEquals(420.0, metrics.histograms["checkout.duration|plan=trial"]?.sum)
        assertEquals(2.0, metrics.sums["cart.add|plan=trial"])
    }

    @Test
    fun anActivityThatStartsBeforeTheSdkIsReadyOpensTheSession() {
        // The process was started for a broadcast, and the user opens the app while the SDK still starts.
        var start: Runnable? = null
        val client = launch(ManualScheduler(), RunningAppProcessInfo.IMPORTANCE_SERVICE, startThread = { start = it })
        openTheApp()
        start!!.run()
        assertNotNull(client.currentSessionId)
        client.flush(2000)
        assertEquals(1, named("session.start").size)
    }
}
