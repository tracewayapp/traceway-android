package com.tracewayapp.traceway

import com.tracewayapp.traceway.diagnostics.AppHangs
import com.tracewayapp.traceway.diagnostics.ExitReasons
import com.tracewayapp.traceway.diagnostics.ExitRecord
import com.tracewayapp.traceway.diagnostics.ExitSource
import com.tracewayapp.traceway.diagnostics.fixture
import com.tracewayapp.traceway.internal.ExecutorScheduler
import com.tracewayapp.traceway.internal.HttpResponse
import com.tracewayapp.traceway.internal.Json
import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.internal.gunzip
import com.tracewayapp.traceway.opamp.AgentConfigObject
import com.tracewayapp.traceway.opamp.RemoteConfig
import com.tracewayapp.traceway.opamp.encodeServerToAgent
import com.tracewayapp.traceway.otel.FakeHttp
import com.tracewayapp.traceway.otel.Otlp
import com.tracewayapp.traceway.otel.SeenRequest
import com.tracewayapp.traceway.replay.FakeReplaySource
import com.tracewayapp.traceway.wireframe.FakeSource
import com.tracewayapp.traceway.wireframe.ManualMainThread
import com.tracewayapp.traceway.wireframe.VNode
import com.tracewayapp.traceway.wireframe.WireframeRecorder
import com.tracewayapp.traceway.wireframe.screenNodeId
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.logs.Severity
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

private const val CONNECTION = "tok@https://traceway.test"
private const val OPAMP_URL = "https://traceway.test/api/otel/v1/opamp"
private const val RECORDINGS_URL = "https://traceway.test/api/recordings"
private const val LOGS_URL = "https://traceway.test/api/otel/v1/logs"

/** Collects exported logs and survives shutdown, unlike the SDK's in-memory exporter, so a test can restart the client. */
private class KeptLogs : LogRecordExporter {
    private val items = ArrayList<LogRecordData>()
    val finishedLogRecordItems: List<LogRecordData> get() = synchronized(items) { ArrayList(items) }
    fun reset() = synchronized(items) { items.clear() }
    override fun export(logs: Collection<LogRecordData>): CompletableResultCode {
        synchronized(items) { items.addAll(logs) }
        return CompletableResultCode.ofSuccess()
    }
    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

private class KeptSpans : SpanExporter {
    private val items = ArrayList<SpanData>()
    val finishedSpanItems: List<SpanData> get() = synchronized(items) { ArrayList(items) }
    override fun export(spans: Collection<SpanData>): CompletableResultCode {
        synchronized(items) { items.addAll(spans) }
        return CompletableResultCode.ofSuccess()
    }
    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

/** The client end to end: OpenTelemetry records in memory, a fake Traceway server, a manual clock. */
class TracewayClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scheduler = ManualScheduler(ioInline = true)
    private val logs = KeptLogs()
    private val spans = KeptSpans()

    /** The settings document the fake OpAMP server serves, or null for none. */
    private var remoteDocument: String? = null
    private var opampStatus = 200
    private val http = FakeHttp { request -> serve(request) }

    private fun serve(request: SeenRequest): HttpResponse = when (request.url) {
        OPAMP_URL -> {
            if (opampStatus != 200) {
                HttpResponse(opampStatus)
            } else {
                val doc = remoteDocument
                val config = doc?.let {
                    RemoteConfig().apply {
                        configMap["traceway"] = AgentConfigObject(it.toByteArray(), "application/json")
                        configHash = MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
                    }
                }
                HttpResponse(200, body = encodeServerToAgent(remoteConfig = config, heartbeatIntervalSeconds = 300))
            }
        }
        else -> HttpResponse(200)
    }

    private fun start(
        options: TracewayOptions = TracewayOptions(),
        stateDir: File? = null,
        inMemory: Boolean = true,
        connectionString: String? = CONNECTION,
        exitSource: ExitSource? = null,
        pid: Int? = null,
        scheduler: ManualScheduler = this.scheduler,
    ): TracewayClient = TracewayClient.initializeForTest(
        connectionString,
        options,
        TracewayTestOverrides(
            logExporter = if (inMemory) logs else null,
            spanExporter = if (inMemory) spans else null,
            http = http,
            scheduler = scheduler,
            stateDirectory = stateDir,
            random = { 0.5 },
            exitSource = exitSource,
            sdkInt = 34,
            pid = pid,
        ),
    )

    @After
    fun tearDown() {
        TracewayClient.resetForTest()
    }

    private fun exported(): List<LogRecordData> = logs.finishedLogRecordItems
    private fun named(name: String?): List<LogRecordData> = exported().filter { it.eventName == name }
    private fun LogRecordData.attr(key: String): Any? {
        var found: Any? = null
        attributes.forEach { k, v -> if (k.key == key) found = v }
        return found
    }

    private fun exportedSpans(): List<SpanData> = spans.finishedSpanItems

    // ---------------------------------------------------------------- ring buffer

    @Test
    fun breadcrumbsStayOnTheDeviceUntilAnExceptionFlushesThem() {
        val client = start()
        client.log("opening checkout")
        client.recordAction("cart", "add_item", mapOf("sku" to "A1"))
        client.recordNavigation("/checkout")
        client.flush(2000)
        assertTrue(named(null).isEmpty())
        assertTrue(named("traceway.action").isEmpty())
        assertEquals(3, client.bufferedCount)

        client.captureException(IllegalStateException("boom"))
        client.flush(2000)
        assertEquals(1, named("exception").size)
        assertEquals("opening checkout", named(null).single().bodyValue?.asString())
        assertEquals(1, named("traceway.action").size)
        assertEquals(1, named("browser.navigation").size)
        assertEquals(0, client.bufferedCount)
        assertEquals(1, named("traceway.trigger.fired").size)
    }

    @Test
    fun theExceptionRecordCarriesWhatTheServerNeeds() {
        val client = start(TracewayOptions(screenCapture = false))
        client.setAttribute("user.id", "u-1")
        client.captureException(IllegalArgumentException("bad input"))
        client.flush(2000)
        val record = named("exception").single()
        assertEquals("java.lang.IllegalArgumentException", record.attr("exception.type"))
        assertEquals("bad input", record.attr("exception.message"))
        val stack = record.attr("exception.stacktrace") as String
        assertTrue(stack, stack.startsWith("java.lang.IllegalArgumentException: bad input\n\tat "))
        assertNotNull(record.attr("traceway.exception.id"))
        assertEquals(client.currentSessionId, record.attr("session.id"))
        assertNull("only session events carry the start, as in the browser SDK", record.attr("traceway.session.started_at"))
        assertEquals("u-1", record.attr("user.id"))
        // No screen recording in this app: the clip status says why there is none.
        assertEquals("disabled", record.attr("traceway.replay.status"))
        val resource = record.resource.attributes
        assertEquals("traceway-android", resource.get(AttributeKey.stringKey("traceway.sdk.name")))
        assertEquals("unknown", resource.get(AttributeKey.stringKey("service.version")))
        assertEquals(client.getInstanceId(), resource.get(AttributeKey.stringKey("service.instance.id")))
        assertEquals("traceway-android", record.instrumentationScopeInfo.name)
    }

    @Test
    fun messagesAreSentAtOnceAndDoNotFlushTheBuffer() {
        val client = start()
        client.log("a breadcrumb")
        client.captureMessage("hello")
        client.flush(2000)
        assertEquals("hello", named("traceway.message").single().bodyValue?.asString())
        assertTrue(named(null).isEmpty())
        assertEquals(1, client.bufferedCount)
    }

    @Test
    fun repeatedIdenticalErrorsCollapseAndAreCounted() {
        val client = start()
        repeat(3) { client.captureException(IllegalStateException("same")) }
        scheduler.advance(1500)
        client.captureException(IllegalStateException("same"))
        client.flush(2000)
        val errors = named("exception")
        assertEquals(2, errors.size)
        assertEquals(2L, errors[1].attr("traceway.error.suppressed_count"))
    }

    @Test
    fun sampleRateZeroDropsErrorsAndTheirBreadcrumbs() {
        val client = start(TracewayOptions(sampleRate = 0.0))
        client.log("context")
        client.captureException(IllegalStateException("dropped"))
        client.flush(2000)
        assertTrue(named("exception").isEmpty())
        assertTrue(named(null).isEmpty())
        assertEquals(1, client.bufferedCount)
    }

    @Test
    fun captureFlagsAreCeilings() {
        val client = start(
            TracewayOptions(
                captureLogs = false,
                collection = mapOf("signals" to mapOf("console" to mapOf("mode" to "stream"), "custom" to mapOf("mode" to "stream"))),
            ),
        )
        client.log("never")
        client.track("checkout_failed")
        client.flush(2000)
        assertTrue(named(null).isEmpty())
        assertEquals(1, named("checkout_failed").size)
    }

    @Test
    fun recordAllSessionsStreamsBreadcrumbs() {
        val client = start(TracewayOptions(recordAllSessions = true))
        client.log("streamed")
        client.flush(2000)
        assertEquals(1, named(null).size)
        assertEquals(0, client.bufferedCount)
    }

    @Test
    fun localTriggersRunFromTheCollectionDocument() {
        val client = start(
            TracewayOptions(
                remoteConfig = false,
                collection = mapOf(
                    "triggers" to listOf(
                        mapOf(
                            "id" to "checkout-failed-twice",
                            "steps" to listOf(
                                mapOf(
                                    "match" to mapOf("key" to "event.name", "op" to "eq", "value" to "checkout_failed"),
                                    "count" to 2,
                                    "periodSeconds" to 60,
                                ),
                            ),
                            "actions" to listOf(mapOf("type" to "flush", "lookbackSeconds" to 120, "signals" to listOf("*"))),
                        ),
                    ),
                ),
            ),
        )
        client.log("before")
        client.track("checkout_failed")
        client.flush(2000)
        assertTrue(named(null).isEmpty())
        client.track("checkout_failed")
        client.flush(2000)
        assertEquals(1, named(null).size)
        assertEquals(2, named("checkout_failed").size)
        assertEquals("checkout-failed-twice", named("traceway.trigger.fired").single().attr("traceway.trigger.id"))
    }

    // ---------------------------------------------------------------- logs, screens, filters

    @Test
    fun logLinesCarryTheirLevelAndSourceButNoEventName() {
        val client = start(TracewayOptions(recordAllSessions = true))
        Traceway.log("payment declined", TracewayLogLevel.WARN, mapOf("order.id" to "o-1"))
        @Suppress("DEPRECATION")
        client.recordLog("the old way", "error")
        client.log("Traceway: the SDK's own line")
        client.flush(2000)
        val lines = named(null)
        assertEquals(listOf("payment declined", "the old way"), lines.map { it.bodyValue?.asString() })
        val first = lines[0]
        assertEquals(Severity.WARN, first.severity)
        assertEquals("WARN", first.severityText)
        assertEquals("api", first.attr("log.source"))
        assertEquals("o-1", first.attr("order.id"))
        assertEquals(Severity.ERROR, lines[1].severity)
        assertEquals("ERROR", lines[1].severityText)
    }

    @Test
    fun issuesAndNavigationsCarryTheScreenTheyHappenedOn() {
        val client = start()
        Traceway.recordNavigation("/cart")
        scheduler.advance(500)
        Traceway.recordNavigation("/orders/8841", "push", from = "/cart")
        Traceway.setRoute("orders/:id")
        scheduler.advance(1200)
        client.captureException(IllegalStateException("x"))
        client.captureMessage("hello", mapOf("app.screen.name" to "/the-callers"))
        Traceway.recordNavigation("/orders/8841", "replace")
        Traceway.recordNavigation("/home")
        client.captureException(IllegalStateException("y"))
        client.flush(2000)
        val exception = named("exception").first()
        assertEquals("/orders/8841", exception.attr("app.screen.name"))
        assertEquals("/orders/:id", exception.attr("app.screen.route"))
        assertEquals("/cart", exception.attr("app.screen.previous"))
        assertEquals(1200L, exception.attr("app.screen.duration_ms"))
        val message = named("traceway.message").single()
        assertEquals("the caller's attributes win", "/the-callers", message.attr("app.screen.name"))
        assertEquals("/orders/:id", message.attr("app.screen.route"))
        val navigations = named("browser.navigation")
        assertEquals("/cart", navigations[1].attr("navigation.from"))
        assertNull("set after the navigation", navigations[1].attr("app.screen.route"))
        assertEquals("/orders/:id", navigations[2].attr("app.screen.route"))
        assertNull("another screen has a route of its own", navigations[3].attr("app.screen.route"))
        assertNull(named("exception").last().attr("app.screen.route"))
        assertEquals("/orders/8841", named("exception").last().attr("app.screen.previous"))
    }

    @Test
    fun aNavigationCanNameItsRouteTemplate() {
        val client = start()
        Traceway.recordNavigation("/orders/8841", from = "/cart", route = "orders/{id}")
        client.captureException(IllegalStateException("x"))
        Traceway.recordNavigation("/home")
        client.captureException(IllegalStateException("y"))
        client.flush(2000)
        val navigations = named("browser.navigation")
        assertEquals("/orders/{id}", navigations[0].attr("app.screen.route"))
        assertEquals("/orders/{id}", named("exception").first().attr("app.screen.route"))
        assertNull("the next screen starts without one", navigations[1].attr("app.screen.route"))
    }

    @Test
    fun ignoredErrorsAndBeforeCaptureDropIssues() {
        val seen = ArrayList<TracewayCapturedError>()
        val client = start(TracewayOptions(beforeCapture = { seen.add(it); it.attributes["drop"] != "yes" }))
        client.captureException(java.net.UnknownHostException("Unable to resolve host \"api.example.com\""))
        client.captureException(RuntimeException("Request timeout after 30s"))
        client.captureException(RuntimeException("Request failed: 404"))
        client.captureException(IllegalStateException("kept"))
        client.captureException(IllegalStateException("dropped by the callback"), mapOf("drop" to "yes"))
        client.captureMessage("message dropped", mapOf("drop" to "yes"))
        client.captureMessage("message kept")
        client.flush(2000)
        assertEquals(listOf("kept"), named("exception").map { it.attr("exception.message") })
        assertEquals(listOf("message kept"), named("traceway.message").map { it.bodyValue?.asString() })
        // The callback sees only what the patterns let through.
        assertEquals(4, seen.size)
        val first = seen[0]
        assertEquals("java.lang.IllegalStateException", first.type)
        assertEquals("kept", first.message)
        assertFalse(first.isMessage)
        assertTrue(first.error is IllegalStateException)
        assertTrue(first.stackTrace!!.startsWith("java.lang.IllegalStateException: kept"))
        val message = seen.last()
        assertTrue(message.isMessage)
        assertNull(message.type)
        assertEquals("message kept", message.message)
        assertTrue(TracewayOptions.DEFAULT_IGNORE_ERRORS.contains("UnknownHostException"))
    }

    @Test
    fun customPatternsReplaceTheDefaultsAndAThrowingCallbackKeepsTheRecord() {
        val client = start(
            TracewayOptions(
                ignoreErrors = listOf("Flaky", Regex("^java\\.io\\.")),
                beforeCapture = { throw IllegalStateException("a bug in the callback") },
            ),
        )
        client.captureException(java.net.UnknownHostException("no network"))
        client.captureException(RuntimeException("Flaky backend"))
        client.captureException(java.io.IOException("disk full"))
        client.captureException(RuntimeException("line one\nFlaky only below"))
        client.flush(2000)
        assertEquals(
            listOf("no network", "line one\nFlaky only below"),
            named("exception").map { it.attr("exception.message") },
        )
    }

    @Test
    fun anInteractionTracesItsRequestsAndTheExceptionThatFailedIt() {
        val client = start()
        val checkout = Traceway.startInteraction("checkout", mapOf("cart.items" to 3))
        assertNotNull(checkout.traceId)
        val answer = checkout.run {
            val request = client.startRequest("POST", "https://api.example.com/orders")!!
            client.endRequest(request, 500, 10, 20, null)
            client.log("placing the order")
            42
        }
        assertEquals(42, answer)
        checkout.setAttribute("payment.method", "card")
        checkout.captureException(IllegalStateException("payment failed"))
        checkout.end()
        assertTrue(checkout.isEnded)
        client.flush(2000)

        val exception = named("exception").single()
        assertEquals(checkout.traceId, exception.spanContext.traceId)
        assertEquals(checkout.spanId, exception.spanContext.spanId)
        assertEquals(checkout.traceId, named(null).single().spanContext.traceId)
        val interaction = exportedSpans().single { it.name == "checkout" }
        assertEquals(true, interaction.attributes.get(AttributeKey.booleanKey("traceway.interaction")))
        assertEquals(3L, interaction.attributes.get(AttributeKey.longKey("cart.items")))
        assertEquals("card", interaction.attributes.get(AttributeKey.stringKey("payment.method")))
        assertEquals(StatusCode.ERROR, interaction.status.statusCode)
        val request = exportedSpans().single { it.name == "POST" }
        assertEquals(checkout.traceId, request.traceId)
        assertEquals(checkout.spanId, request.parentSpanId)

        // A request outside it starts a trace of its own; one that ends well stays with the breadcrumbs.
        val outside = client.startRequest("GET", "https://api.example.com/health")!!
        client.endRequest(outside, 200, 0, 2, null)
        val search = Traceway.startInteraction("search")
        search.end()
        search.end(failed = true)
        client.flush(2000)
        assertTrue(exportedSpans().none { it.name == "search" || it.name == "GET" })
    }

    @Test
    fun anInteractionBeforeTheSdkStartsRecordsNothingButRuns() {
        TracewayClient.resetForTest()
        val idle = Traceway.startInteraction("checkout")
        assertNull(idle.traceId)
        assertEquals("ran", idle.run { "ran" })
        idle.captureException(IllegalStateException("nowhere to go"))
        idle.end()
        assertTrue(idle.isEnded)
    }

    @Test
    fun theFacadeNamesTheSession() {
        val client = start()
        assertNotNull(Traceway.currentSessionId)
        assertEquals(client.currentSessionId, Traceway.currentSessionId)
    }

    @Test
    fun droppedDataIsReportedAsCollectionHealthLessAndLessOften() {
        val client = start()
        repeat(3) { client.captureException(IllegalStateException("same")) }
        client.flush(2000)
        assertTrue(named("traceway.collection.health").isEmpty())
        scheduler.advance(1000)
        client.flush(2000)
        val health = named("traceway.collection.health").single()
        assertEquals(2L, health.attr("traceway.error.suppressed_total"))
        assertNotNull(health.attr("traceway.collection.bytes"))
        assertNotNull(health.attr("traceway.replay.failed_segments"))
        assertEquals(client.currentSessionId, health.attr("session.id"))
        // The session's row learns it once.
        assertEquals(1, named("traceway.session.update").size)

        repeat(2) { client.captureException(IllegalStateException("again")) }
        scheduler.advance(1000)
        client.flush(2000)
        assertEquals("the next one waits twice as long", 1, named("traceway.collection.health").size)
        scheduler.advance(1000)
        client.flush(2000)
        assertEquals(2, named("traceway.collection.health").size)
        assertEquals(3L, named("traceway.collection.health").last().attr("traceway.error.suppressed_total"))
        assertEquals(1, named("traceway.session.update").size)
    }

    @Test
    fun sessionEventsCarryTheErrorsHeldBackSoFar() {
        val client = start()
        client.flush(2000)
        assertEquals(0L, named("session.start").single().attr("traceway.error.suppressed_total"))
        repeat(3) { client.captureException(IllegalStateException("same")) }
        scheduler.advance(1000)
        client.flush(2000)
        assertEquals(2L, named("traceway.session.update").single().attr("traceway.error.suppressed_total"))
        client.shutdown(2000)
        assertEquals(2L, named("session.end").single().attr("traceway.error.suppressed_total"))
    }

    @Test
    fun sessionEventsReportTheReplayImagePolicy() {
        start(
            TracewayOptions(
                screenCapture = true,
                replayImages = TracewayImagePolicy.WIFI,
                collection = mapOf("replay" to mapOf("images" to "always")),
            ),
        ).flush(2000)
        val session = named("session.start").single()
        assertEquals("the app's ceiling", "wifi", session.attr("traceway.replay.images"))
        assertEquals(0L, session.attr("traceway.replay.image_bytes"))

        TracewayClient.resetForTest()
        logs.reset()
        start(TracewayOptions(screenCapture = true)).flush(2000)
        assertEquals("the default setting", "wifi", named("session.start").single().attr("traceway.replay.images"))

        TracewayClient.resetForTest()
        logs.reset()
        start(TracewayOptions()).flush(2000)
        assertEquals("replay is on by default", "wifi", named("session.start").single().attr("traceway.replay.images"))

        TracewayClient.resetForTest()
        logs.reset()
        start(TracewayOptions(screenCapture = false, collection = mapOf("replay" to mapOf("images" to "always")))).flush(2000)
        assertEquals("no screen capture, no pictures", "off", named("session.start").single().attr("traceway.replay.images"))
    }

    @Test
    fun screenCaptureIsOnByDefault() {
        assertTrue(TracewayOptions().screenCapture)
        assertTrue(TracewayOptions.builder().build().screenCapture)
        assertTrue(TracewayOptions.builder().screenCapture(null).build().screenCapture)
        assertTrue(start().recordsScreen)
    }

    // ---------------------------------------------------------------- network

    @Test
    fun requestsAreClientSpansAndTheSdkOwnRequestsAreNot() {
        val client = start(TracewayOptions(propagateTraceHeaderUrls = listOf("https://api.example.com/")))
        assertNull(client.startRequest("POST", LOGS_URL))
        assertNull(client.startRequest("POST", RECORDINGS_URL))

        val propagated = client.startRequest("get", "https://api.example.com/users")!!
        val header = propagated.traceparent!!
        assertTrue(header, Regex("^00-[0-9a-f]{32}-[0-9a-f]{16}-01$").matches(header))
        scheduler.advance(120)
        client.endRequest(propagated, 503, 10, 20, null)

        val plain = client.startRequest("GET", "https://cdn.example.com/a.png")!!
        assertNull(plain.traceparent)
        client.endRequest(plain, null, null, null, "UnknownHostException")
        // Network is buffered by default: an error brings the spans up.
        client.captureException(RuntimeException("x"))
        client.flush(2000)

        val recorded = exportedSpans()
        assertEquals(2, recorded.size)
        val first = recorded.first { it.attributes.get(AttributeKey.stringKey("url.full")) == "https://api.example.com/users" }
        assertEquals("GET", first.name)
        assertEquals(header.split("-")[1], first.traceId)
        assertEquals(header.split("-")[2], first.spanId)
        assertEquals(503L, first.attributes.get(AttributeKey.longKey("http.response.status_code")))
        assertEquals("503", first.attributes.get(AttributeKey.stringKey("error.type")))
        assertEquals(client.currentSessionId, first.attributes.get(AttributeKey.stringKey("session.id")))
        assertEquals(120_000_000L, first.endEpochNanos - first.startEpochNanos)
        val failed = recorded.first { it != first }
        assertEquals("UnknownHostException", failed.attributes.get(AttributeKey.stringKey("error.type")))
    }

    /** Whether a request to [url] gets a `traceparent` header when [entry] is the only string in `propagateTraceHeaderUrls`. */
    private fun propagatesTo(entry: String, url: String): Boolean {
        TracewayClient.resetForTest()
        val client = start(TracewayOptions(propagateTraceHeaderUrls = listOf(entry)))
        return client.startRequest("GET", url)!!.traceparent != null
    }

    @Test
    fun aTraceHeaderEntryThatNamesAHostMatchesThatHostOnly() {
        val host = "https://api.example.com"
        val expected = listOf(
            "https://api.example.com" to true,
            "https://api.example.com/x" to true,
            "https://api.example.com?x=1" to true,
            "https://api.example.com#top" to true,
            "https://api.example.com:8443/x" to true,
            "https://api.example.com:8443" to true,
            "https://API.example.com/x" to true,
            "https://api.example.com.other.net/x" to false,
            "https://api.example.com@other.host/x" to false,
            "https://api.example.com:pass@other.host/x" to false,
            "https://api.example.com:443@other.host/x" to false,
            "https://api.example.community/x" to false,
            "https://api.example.com-other.net/x" to false,
            "http://api.example.com/x" to false,
        )
        val got = expected.map { (url, _) -> url to propagatesTo(host, url) }
        assertEquals(expected.joinToString("\n"), got.joinToString("\n"))
    }

    @Test
    fun aTraceHeaderEntryIsStillAPrefixAndItsHostComparesWithoutCase() {
        val expected = listOf(
            // A path prefix on the right host.
            Triple("https://api.example.com/", "https://api.example.com/x", true),
            Triple("https://api.example.com/", "https://api.example.com.other.net/", false),
            Triple("https://api.example.com/", "https://api.example.com", false),
            Triple("https://api.example.com/v1", "https://api.example.com/v1/users", true),
            Triple("https://api.example.com/v1", "https://api.example.com/v1beta", true),
            Triple("https://api.example.com/v1", "https://API.example.com/v1/users", true),
            Triple("https://api.example.com/v1", "https://api.example.com/V1/users", false),
            // An entry with a port names that port.
            Triple("https://api.example.com:8443", "https://api.example.com:8443/x", true),
            Triple("https://api.example.com:8443", "https://api.example.com:8443", true),
            Triple("https://api.example.com:8443", "https://api.example.com:84430/x", false),
            Triple("https://api.example.com:8443", "https://api.example.com:8443@h/", false),
            Triple("https://api.example.com:8443", "https://api.example.com/x", false),
            Triple("https://[::1]", "https://[::1]:8443/x", true),
            Triple("https://[::1]", "https://[::1]@other.host/x", false),
            Triple("https://[::1]:8443", "https://[::1]:84430/x", false),
            // The scheme and the host compare without case, in ASCII only; the rest compares exactly.
            Triple("HTTPS://API.EXAMPLE.COM", "https://api.example.com/x", true),
            Triple("https://api.example.com", "HTTPS://API.EXAMPLE.COM/x", true),
            Triple("https://api.example.com", "https://ap\u0131.example.com/x", false),
            Triple("https://kiosk.example.com", "https://\u212Aiosk.example.com/x", false),
            // No host named: a plain prefix, as before.
            Triple("https://", "https://anything.example.net/x", true),
            Triple("https://", "http://anything.example.net/x", false),
            Triple("https://", "HTTPS://anything.example.net/x", false),
            Triple("http", "https://api.example.com/x", true),
            Triple("http", "http://api.example.com.other.net/x", true),
            Triple("api.example.com", "api.example.com.other.net/x", true),
            Triple("", "https://api.example.com/x", true),
        )
        val got = expected.map { (entry, url, _) -> Triple(entry, url, propagatesTo(entry, url)) }
        assertEquals(expected.joinToString("\n"), got.joinToString("\n"))
    }

    @Test
    fun aTraceHeaderEntryMatchesTheUrlAsOkHttpWritesIt() {
        // OkHttp writes the host in lower case, leaves out the scheme's own port and adds the "/" of an empty path.
        fun okHttp(url: String): String = okhttp3.Request.Builder().url(url).build().url.toString()
        assertEquals("https://api.example.com/x", okHttp("https://API.example.com:443/x"))
        val expected = listOf(
            Triple("https://API.example.com", "https://api.example.com", true),
            Triple("https://api.example.com", "https://API.example.com:443/x", true),
            Triple("https://api.example.com", "https://api.example.com?x=1", true),
            Triple("https://api.example.com", "https://api.example.com:8443/x", true),
            Triple("https://api.example.com", "https://api.example.com.other.net/x", false),
            Triple("https://api.example.com", "https://api.example.com@other.host/x", false),
            Triple("https://api.example.com", "https://api.example.com:pass@other.host/x", false),
            Triple("https://api.example.com", "https://api.example.com:443@other.host/x", false),
            Triple("https://api.example.com", "https://api.example.community/x", false),
        )
        val got = expected.map { (entry, url, _) -> Triple(entry, url, propagatesTo(entry, okHttp(url))) }
        assertEquals(expected.joinToString("\n"), got.joinToString("\n"))
    }

    // ---------------------------------------------------------------- replay

    @Test
    fun aClipIsUploadedOnlyForAnExceptionLinkedByItsId() {
        val client = start(TracewayOptions(screenCapture = true))
        val source = FakeReplaySource()
        client.setReplaySource(source)
        assertTrue(source.running)
        client.log("no clip for this")
        client.captureMessage("nor this")
        client.flush(2000)
        assertTrue(http.to(RECORDINGS_URL).isEmpty())

        client.captureException(IllegalStateException("with clip"))
        client.flush(2000)
        val exception = named("exception").single()
        assertEquals("requested", exception.attr("traceway.replay.status"))
        val upload = http.to(RECORDINGS_URL).single()
        @Suppress("UNCHECKED_CAST")
        val body = Json.parse(String(gunzip(upload.body))) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val segment = (body["segments"] as List<Map<String, Any?>>).single()
        assertEquals(exception.attr("traceway.exception.id"), segment["exceptionId"])
        assertEquals("Bearer tok", upload.headers["Authorization"])
    }

    @Test
    fun aSecondErrorInsideTheCooldownGetsBreadcrumbsButNoClip() {
        val client = start(TracewayOptions(screenCapture = true))
        client.setReplaySource(FakeReplaySource())
        client.captureException(IllegalStateException("one"))
        client.flush(2000)
        scheduler.advance(2000)
        client.log("between the errors")
        client.captureException(IllegalStateException("two"))
        client.flush(2000)
        assertEquals(1, http.to(RECORDINGS_URL).size)
        val second = named("exception").last()
        assertEquals("cooldown", second.attr("traceway.replay.status"))
        assertEquals(1, named(null).size)
    }

    // ---------------------------------------------------------------- replay: stricter masking

    private val unmasked = mapOf("replay" to mapOf("maskAllInputs" to false))
    private val maskedDocument = """{"schemaVersion":1,"replay":{"maskAllInputs":true}}"""

    private fun screenShowing(text: String): VNode =
        VNode.element(screenNodeId, "div", mapOf("id" to "tw"), listOf(VNode.text(900, text)))

    private fun uploadedClips(): String = http.to(RECORDINGS_URL).joinToString("\n") { String(gunzip(it.body)) }

    @Test
    fun stricterMaskingDropsTheFramesHeldAndCapturesTheScreenAgain() {
        val client = start(TracewayOptions(screenCapture = true, collection = unmasked))
        val frames = FakeSource()
        val recorder = WireframeRecorder(50, 10, frames, ManualMainThread(scheduler), scheduler::now)
        client.setReplaySource(recorder)
        frames.screen = screenShowing("4111 1111")
        scheduler.advance(100)
        frames.screen = screenShowing("4111 1111 1111 1111")
        frames.draw()
        scheduler.advance(200)
        assertFalse("the settings switched masking off", frames.maskAllInputs)
        assertEquals(2, recorder.bufferedFrameCount)
        val captures = frames.captures
        val resets = frames.resets

        // What a capture gives once typed text is masked.
        frames.screen = screenShowing("**** **** **** ****")
        remoteDocument = maskedDocument
        client.refreshConfig()
        scheduler.runDue()
        assertTrue(frames.maskAllInputs)
        assertEquals("the screen is captured again at once, though nothing drew", captures + 1, frames.captures)
        assertEquals("sharing nothing with the frames dropped", resets + 1, frames.resets)
        assertEquals("only the masked frame is held", 1, recorder.bufferedFrameCount)

        scheduler.advance(50)
        client.captureException(IllegalStateException("after the change"))
        client.flush(2000)
        val uploaded = uploadedClips()
        assertTrue(uploaded, uploaded.contains("**** **** **** ****"))
        assertFalse("what was typed before masking never goes up", uploaded.contains("4111"))
    }

    @Test
    fun removingMaskingDuringStartupCannotRestoreASavedClipRefusedAtLaunch() {
        val state = tmp.newFolder("replay")
        val spool = File(recoveryDirectory(state), "recordings").apply { mkdirs() }
        val file = File(spool, "${scheduler.now()}-0-1-unmasked-off.json.gz").apply { writeBytes(byteArrayOf(1)) }
        scheduler.ioInline = false
        val client = start(TracewayOptions(screenCapture = true), stateDir = state)
        remoteDocument = """{"schemaVersion":1,"replay":{"maskAllInputs":false}}"""
        scheduler.ioInline = true
        client.refreshConfig()
        scheduler.runIo()
        client.flush(2000)
        assertTrue(http.to(RECORDINGS_URL).isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun stricterMaskingDropsTheClipsNotSentYetSpooledOnesIncluded() {
        val state = tmp.newFolder("replay")
        val spool = File(recoveryDirectory(state), "recordings").apply { mkdirs() }
        val spooled = File(spool, "${scheduler.now()}-0-1-unmasked-wifi.json.gz").apply { writeBytes(byteArrayOf(1)) }
        // The server is down for replays: clips wait for a retry.
        http.handler = { request -> if (request.url == RECORDINGS_URL) HttpResponse(503) else serve(request) }
        val client = start(TracewayOptions(screenCapture = true, collection = unmasked), stateDir = state)
        client.setReplaySource(FakeReplaySource())
        client.captureException(IllegalStateException("typed"))
        val tried = http.to(RECORDINGS_URL).size
        assertTrue("the spooled clip was tried and waits", tried >= 1)
        assertTrue(spooled.exists())

        remoteDocument = maskedDocument
        client.refreshConfig()
        assertFalse("the spooled clip is removed", spooled.exists())
        http.handler = { request -> serve(request) }
        scheduler.advance(6000)
        client.flush(2000)
        assertEquals("neither clip goes up once the server answers", tried, http.to(RECORDINGS_URL).size)
    }

    @Test
    fun aClipStillBeingAssembledWhenMaskingBecomesStricterIsNotSent() {
        val client = start(TracewayOptions(screenCapture = true, collection = unmasked))
        client.setReplaySource(FakeReplaySource())
        scheduler.ioInline = false
        client.captureException(IllegalStateException("typed"))
        scheduler.ioInline = true
        remoteDocument = maskedDocument
        client.refreshConfig()
        scheduler.runIo()
        client.flush(2000)
        assertTrue(http.to(RECORDINGS_URL).isEmpty())
    }

    @Test
    fun aStricterImagePolicyDropsWhatWasRecordedAndALooserSettingNothing() {
        val client = start(
            TracewayOptions(screenCapture = true, collection = mapOf("replay" to mapOf("images" to "always", "maskAllInputs" to true))),
        )
        val source = FakeReplaySource()
        client.setReplaySource(source)
        val before = source.clears
        fun apply(replay: String) {
            remoteDocument = """{"schemaVersion":1,"replay":$replay}"""
            client.refreshConfig()
        }
        apply("""{"images":"wifi"}""")
        assertEquals("always to wifi", before + 1, source.clears)
        apply("""{"images":"off"}""")
        assertEquals("wifi to off", before + 2, source.clears)
        apply("""{"images":"always","maskAllInputs":false}""")
        assertEquals("looser: nothing is dropped", before + 2, source.clears)
        apply("""{"images":"always","maskAllInputs":false}""")
        assertEquals("unchanged: nothing is dropped", before + 2, source.clears)
        apply("""{"images":"off","maskAllInputs":false}""")
        assertEquals("always to off", before + 3, source.clears)
        assertTrue("the recorder keeps running", source.running)
    }

    // ---------------------------------------------------------------- an issue goes before its breadcrumbs

    @Test
    fun theIssueThatFlushesTheBufferReachesTheExporterBeforeItsBreadcrumbs() {
        val client = start(TracewayOptions(screenCapture = false))
        repeat(3) { client.log("breadcrumb $it") }
        client.captureException(IllegalStateException("boom"))
        client.flush(2000)
        val order = exported().filter { it.eventName == "exception" || it.eventName == null }
            .map { if (it.eventName == "exception") "exception" else it.bodyValue?.asString() }
        assertEquals(listOf("exception", "breadcrumb 0", "breadcrumb 1", "breadcrumb 2"), order)
        val issue = named("exception").single()
        assertEquals("what its triggers found is on it", "disabled", issue.attr("traceway.replay.status"))
        assertEquals(600.0, issue.attr("traceway.context.lookback_seconds"))
    }

    @Test
    fun theIssueIsWrittenToTheOutboxAndPostedBeforeItsBreadcrumbs() {
        val dir = tmp.newFolder("state")
        val onDiskWhenPosted = ArrayList<Boolean>()
        http.handler = { request ->
            if (request.url == LOGS_URL && Otlp.logs(request.plain).any { it.eventName == "exception" }) {
                onDiskWhenPosted.add(File(dir, "outbox").listFiles().orEmpty().any { it.name.endsWith(".logs.pb") })
            }
            serve(request)
        }
        val client = start(stateDir = dir, inMemory = false)
        repeat(3) { client.log("breadcrumb $it") }
        client.captureException(IllegalStateException("boom"))
        client.flush(2000)
        val posts = http.to(LOGS_URL).map { request -> Otlp.logs(request.plain) }
        val issueAt = posts.indexOfFirst { records -> records.any { it.eventName == "exception" } }
        val breadcrumbsAt = posts.indexOfFirst { records -> records.any { it.body == "breadcrumb 0" } }
        assertTrue("both were posted: $issueAt, $breadcrumbsAt", issueAt >= 0 && breadcrumbsAt >= 0)
        assertTrue("the issue's request ($issueAt) comes before its breadcrumbs' ($breadcrumbsAt)", issueAt < breadcrumbsAt)
        assertEquals("sent once", 1, posts.flatten().count { it.eventName == "exception" })
        assertEquals("each breadcrumb once", 3, posts.flatten().count { it.body?.startsWith("breadcrumb") == true })
        assertEquals("it was on disk before it was sent", listOf(true), onDiskWhenPosted)
    }

    // ---------------------------------------------------------------- remote config

    @Test
    fun remoteConfigIsAppliedReportedAndCachedForTheNextStart() {
        val dir = tmp.newFolder("state")
        remoteDocument = """{"schemaVersion":1,"signals":{"console":{"mode":"stream"}}}"""
        var client = start(stateDir = dir)
        assertTrue(http.to(OPAMP_URL).isNotEmpty())
        assertEquals("application/x-protobuf", http.to(OPAMP_URL).first().headers["Content-Type"])
        client.log("streams now")
        client.flush(2000)
        assertEquals(1, named(null).size)
        assertEquals(1, named("traceway.config.applied").size)

        // The next start applies the cached document before the server answers.
        client.shutdown(2000)
        remoteDocument = null
        opampStatus = 503
        logs.reset()
        client = start(stateDir = dir)
        client.log("still streams")
        client.flush(2000)
        assertEquals(1, named(null).size)
    }

    @Test
    fun anInvalidDocumentIsRejectedAndTheDefaultsStay() {
        remoteDocument = """{"schemaVersion":2}"""
        val client = start()
        client.log("buffered")
        client.flush(2000)
        assertTrue(named(null).isEmpty())
        assertTrue(named("traceway.config.applied").isEmpty())
        assertEquals(1, client.bufferedCount)
    }

    @Test
    fun aForbiddenAnswerStopsPollingAndLeavesTheDefaults() {
        opampStatus = 403
        val client = start()
        val polls = http.to(OPAMP_URL).size
        scheduler.advance(30 * 60_000L)
        assertEquals(polls, http.to(OPAMP_URL).size)
        client.captureException(RuntimeException("still reported"))
        client.flush(2000)
        assertEquals(1, named("exception").size)
    }

    @Test
    fun theKillSwitchStopsEverythingButThePoll() {
        remoteDocument = """{"enabled":false}"""
        val client = start()
        client.captureException(RuntimeException("not sent"))
        client.captureMessage("not sent")
        client.flush(2000)
        assertTrue(exported().none { it.eventName == "exception" || it.eventName == "traceway.message" })
    }

    @Test
    fun aDashboardCaptureUploadsItsLookbackAndThenStreams() {
        val until = com.tracewayapp.traceway.internal.Rfc3339.format(scheduler.now() + 60 * 60_000L)
        val client = start()
        client.log("before the capture")
        remoteDocument = """{"captures":[{"id":"cap-1","until":"$until","lookbackSeconds":600,"signals":["*"]}]}"""
        client.refreshConfig()
        client.flush(2000)
        assertEquals(1, named(null).size)
        assertEquals("cap-1", named("traceway.capture.started").single().attr("traceway.capture.id"))
        client.log("during the capture")
        client.flush(2000)
        assertEquals(2, named(null).size)
        assertEquals("[\"cap-1\"]", named(null).last().attr("traceway.capture.ids"))
    }

    @Test
    fun theAgentDescriptionNamesThisInstallationAndItsAttributes() {
        val client = start(TracewayOptions(attributes = mapOf("tier" to "gold")))
        val body = http.to(OPAMP_URL).first().body
        val text = String(body, Charsets.ISO_8859_1)
        assertTrue(text.contains(client.getInstanceId()!!))
        assertTrue(text.contains("tier"))
        assertTrue(text.contains("gold"))
    }

    // ---------------------------------------------------------------- emit chains

    @Test
    fun aRuleThatEmitsWhatItMatchesStopsAfterAFewRounds() {
        val client = start(
            TracewayOptions(
                remoteConfig = false,
                collection = mapOf(
                    "signals" to mapOf("custom" to mapOf("mode" to "stream")),
                    "triggers" to listOf(
                        mapOf(
                            "id" to "loop",
                            "steps" to listOf(mapOf("match" to mapOf("key" to "event.name", "op" to "eq", "value" to "ping"))),
                            "actions" to listOf(mapOf("type" to "emit", "eventName" to "ping")),
                        ),
                    ),
                ),
            ),
        )
        client.track("ping")
        client.flush(2000)
        val pings = named("ping").size
        assertTrue("$pings pings", pings in 2..6)
    }

    // ---------------------------------------------------------------- lifecycle

    @Test
    fun initializeReturnsTheRunningClientAndShutdownEndsTheSession() {
        val client = start()
        assertSame(client, TracewayClient.instance)
        val session = client.currentSessionId
        assertNotNull(session)
        client.shutdown(2000)
        assertNull(TracewayClient.instance)
        assertEquals(1, named("session.start").size)
        assertEquals(session, named("session.end").single().attr("session.id"))
    }

    @Test
    fun theSessionStartComesFirstAndCarriesItsStart() {
        start().flush(2000)
        val first = exported().first()
        assertEquals("session.start", first.eventName)
        assertNotNull(first.attr("traceway.session.started_at"))
    }

    @Test
    fun sessionsFalseKeepsTheSessionIdWithoutSessionRecords() {
        val client = start(TracewayOptions(sessions = false))
        client.captureException(RuntimeException("x"))
        client.flush(2000)
        assertTrue(named("session.start").isEmpty())
        assertEquals(client.currentSessionId, named("exception").single().attr("session.id"))
    }

    @Test
    fun aRestartInsideTheSessionKeepsItsIdAndBuffer() {
        val dir = tmp.newFolder("state")
        var client = start(stateDir = dir, inMemory = false)
        val session = client.currentSessionId
        client.log("before the restart")
        client.simulateLifecycle(foreground = false)
        client.flush(2000)
        client.shutdown(2000)

        http.clear()
        client = start(stateDir = dir, inMemory = false)
        assertEquals(session, client.currentSessionId)
        client.captureException(IllegalStateException("after the restart"))
        client.flush(2000)
        val sent = http.to(LOGS_URL).flatMap { Otlp.logs(it.plain) }
        assertTrue(sent.map { it.body }.toString(), sent.any { it.body == "before the restart" })
        assertTrue(sent.any { it.eventName == "exception" })
        assertTrue(sent.any { it.eventName == "traceway.session.update" })
    }

    /** The replay events of [sessionId] the server received, as the budget counts them. */
    private fun uploadedEvents(sessionId: String?): Long = http.to(RECORDINGS_URL).sumOf { request ->
        @Suppress("UNCHECKED_CAST")
        val segments = (Json.parse(String(gunzip(request.body))) as Map<String, Any?>)["segments"] as List<Map<String, Any?>>
        segments.filter { it["sessionId"] == sessionId }.sumOf { (it["events"] as List<*>).size.toLong() }
    }

    @Test
    fun goingToTheBackgroundSendsWhatTheSessionUsedSoFar() {
        val client = start(TracewayOptions(screenCapture = true, recordAllSessions = true))
        client.setReplaySource(FakeReplaySource())
        scheduler.advance(25_000)
        client.simulateLifecycle(foreground = false)
        client.flush(2000)
        val session = client.currentSessionId
        val update = named("traceway.session.update").lastOrNull { it.attr("session.id") == session }
        assertNotNull("the background reports the session's counts: an app that is not opened again sends nothing more", update)
        val uploaded = uploadedEvents(session)
        assertTrue("replay was uploaded: $uploaded events", uploaded > 0)
        assertEquals("every event uploaded, the last segment's too", uploaded, update!!.attr("traceway.collection.events"))
        assertNotNull(update.attr("traceway.collection.bytes"))
        assertNotNull(update.attr("traceway.replay.image_bytes"))
    }

    private fun uploadedSegments() = http.to(RECORDINGS_URL).flatMap { com.tracewayapp.traceway.replay.segmentsOf(it) }

    @Test
    fun backgroundRetriesQueuedReplayAfterTheNetworkRecovers() {
        val client = start(TracewayOptions(screenCapture = true, recordAllSessions = true))
        client.setReplaySource(FakeReplaySource())
        scheduler.advance(21_000)
        val first = uploadedSegments()
        assertEquals(2, first.size)

        // The next segment and its 5- and 30-second retries all hit the outage.
        // The two-minute retry would be too late if the app dies after Home.
        http.handler = { request -> if (request.url == RECORDINGS_URL) HttpResponse(0) else serve(request) }
        scheduler.advance(45_000)
        assertEquals(5, http.to(RECORDINGS_URL).size)
        http.clear()
        http.handler = { request -> serve(request) }
        scheduler.advance(60_000)
        client.simulateLifecycle(foreground = false)

        // No explicit client.flush() or shutdown. Only the lifecycle can send these.
        val delivered = first + uploadedSegments()
        assertEquals((0L..12L).toList(), delivered.map { it["segmentIndex"] })
        assertEquals(com.tracewayapp.traceway.internal.Rfc3339.format(scheduler.now()), delivered.last()["endedAt"])
    }

    @Test
    fun shutdownUploadsAStreamingSessionsLastSeconds() {
        val client = start(TracewayOptions(screenCapture = true, recordAllSessions = true))
        val source = FakeReplaySource()
        client.setReplaySource(source)
        // Three seconds after the last segment was cut.
        scheduler.advance(13_000)
        val session = client.currentSessionId
        val end = scheduler.now()
        client.shutdown(2000)
        assertEquals("the session is recorded up to the shutdown", end, source.captures.lastOrNull()?.until)
        val last = uploadedSegments().last { it["sessionId"] == session }
        assertEquals(com.tracewayapp.traceway.internal.Rfc3339.format(end), last["endedAt"])
    }

    @Test
    fun shutdownKeepsTheSegmentsNotSentYetForTheNextStart() {
        val state = tmp.newFolder("replay")
        // The server is down for replays: segments wait for a retry.
        http.handler = { request -> if (request.url == RECORDINGS_URL) HttpResponse(503) else serve(request) }
        val options = TracewayOptions(screenCapture = true, recordAllSessions = true)
        val client = start(options, stateDir = state)
        client.setReplaySource(FakeReplaySource())
        scheduler.advance(13_000)
        val session = client.currentSessionId
        client.shutdown(2000)
        val spool = File(recoveryDirectory(state), "recordings")
        assertTrue("they wait on disk", spool.listFiles().orEmpty().isNotEmpty())

        http.handler = { request -> serve(request) }
        http.clear()
        val next = start(options, stateDir = state, scheduler = ManualScheduler(nowMs = scheduler.now() + 1000))
        next.setReplaySource(FakeReplaySource())
        next.flush(2000)
        assertTrue("and go up at the next start", uploadedEvents(session) > 0)
    }

    @Test
    fun aCrashClipRecordedWithUnmaskedInputsDoesNotSurviveStricterSettingsAtLaunch() {
        checkCrashRecoveryPrivacy(mapOf("maskAllInputs" to false), mapOf("maskAllInputs" to true))
    }

    @Test
    fun aCrashClipRecordedWithPicturesDoesNotSurviveStricterSettingsAtLaunch() {
        checkCrashRecoveryPrivacy(mapOf("images" to "always"), mapOf("images" to "off"))
    }

    private fun checkCrashRecoveryPrivacy(before: Map<String, Any>, after: Map<String, Any>) {
        fun options(settings: Map<String, Any>) =
            TracewayOptions(screenCapture = true, collection = mapOf("replay" to settings))
        val state = tmp.newFolder("replay")
        val client = start(options(before), stateDir = state)
        client.setReplaySource(FakeReplaySource())
        scheduler.advance(1000)
        http.handler = { HttpResponse(0) }
        client.simulateCrash(Thread.currentThread(), IllegalStateException("before settings changed"))
        TracewayClient.killForTest()
        val spool = File(recoveryDirectory(state), "recordings")
        assertTrue("the crash saved the clip", spool.listFiles().orEmpty().isNotEmpty())

        http.handler = { request -> serve(request) }
        http.clear()
        val next = start(options(after), stateDir = state, scheduler = ManualScheduler(nowMs = scheduler.now() + 1000))
        next.flush(2000)
        assertTrue("a previous clip is subject to the new policy", http.to(RECORDINGS_URL).isEmpty())
        assertTrue("discarded clips cannot be retried", spool.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun aCrashSendsItsClipWhenTheRecordingDirectoryIsUnwritable() {
        val state = tmp.newFolder("replay")
        val client = start(TracewayOptions(screenCapture = true), stateDir = state, inMemory = false)
        val spool = File(recoveryDirectory(state), "recordings")
        spool.deleteRecursively()
        spool.parentFile!!.mkdirs()
        spool.writeText("a file where the directory should be")
        client.setReplaySource(FakeReplaySource())
        scheduler.advance(1000)
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        assertEquals(1, uploadedSegments().count { it.containsKey("exceptionId") })
    }

    @Test
    fun aCrashKeepsAStreamingSessionsLastSecondsForTheNextStart() {
        val state = tmp.newFolder("replay")
        val options = TracewayOptions(screenCapture = true, recordAllSessions = true)
        val client = start(options, stateDir = state)
        client.setReplaySource(FakeReplaySource())
        scheduler.advance(13_000)
        val session = client.currentSessionId
        val crashedAt = scheduler.now()
        // Nothing leaves the device any more.
        http.handler = { HttpResponse(0) }
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        TracewayClient.killForTest()

        http.handler = { request -> serve(request) }
        http.clear()
        val next = start(options, stateDir = state, scheduler = ManualScheduler(nowMs = scheduler.now() + 1000))
        next.setReplaySource(FakeReplaySource())
        next.flush(2000)
        val segments = uploadedSegments()
        assertTrue("the crash's own clip: $segments", segments.any { it.containsKey("exceptionId") })
        val ended = com.tracewayapp.traceway.internal.Rfc3339.format(crashedAt)
        assertTrue(
            "and the session's last segment, up to the crash: ${segments.map { it["sessionId"] to it["endedAt"] }}",
            segments.any { it["sessionId"] == session && !it.containsKey("exceptionId") && it["endedAt"] == ended },
        )
    }

    @Test
    fun theWayAnEarlierRunEndedIsCountedThoughTheRunThatFoundItDiedBeforeItsMetricsWereSent() {
        val dir = tmp.newFolder("state")
        val exits = ArrayList<ExitRecord>()
        val source = ExitSource { exits.sortedByDescending { it.timestampMs } }
        start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 4321).shutdown(2000)
        scheduler.advance(20 * 60_000L)
        exits.add(ExitRecord(ExitReasons.REASON_ANR, scheduler.nowMs - 20_000, 4321, "shop", "Input dispatching timed out") { java.io.ByteArrayInputStream(fixture("anr_blocked.txt")) })
        exits.add(ExitRecord(ExitReasons.REASON_LOW_MEMORY, scheduler.nowMs - 10_000, 6000, "shop", null))
        // The run that reads them is killed a second later (a crash loop, a push), long before the metrics timer,
        // and without a network.
        http.handler = { HttpResponse(0) }
        start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 9999)
        scheduler.advance(1000)
        TracewayClient.killForTest()

        http.handler = { request -> serve(request) }
        http.clear()
        val later = ManualScheduler(nowMs = scheduler.now() + 60_000)
        val third = start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 10_000, scheduler = later)
        third.flush(2000)
        val sums = metricSums()
        assertEquals("the ANR is counted once: $sums", 1.0, sums["app.anr"])
        assertEquals(1.0, sums["app.oom"])
        assertEquals(1.0, sums["app.user.affected|issue=anr"])
    }

    @Test
    fun sessionEventsReportTheCaptureRateAndTheDroppedCaptures() {
        val client = start(TracewayOptions(screenCapture = true, recordAllSessions = true))
        val frames = FakeSource()
        val recorder = WireframeRecorder(50, 10, frames, ManualMainThread(scheduler), scheduler::now)
        client.setReplaySource(recorder)
        val rows = com.tracewayapp.traceway.wireframe.RowScreens()
        // Three seconds of a screen that changes on every frame.
        for (i in 0 until 190) {
            frames.screen = rows.screen(i % 5)
            frames.draw()
            scheduler.advance(16)
        }
        client.simulateLifecycle(foreground = false)
        client.flush(2000)
        val update = named("traceway.session.update").last { it.attr("session.id") == client.currentSessionId }
        assertEquals("the median captures a second, at most 5", 5.0, update.attr("traceway.replay.capture_rate"))
        assertEquals(0L, update.attr("traceway.replay.dropped_captures"))
    }

    @Test
    fun shutdownEndsAnExpiredSessionAtItsLastActivityBeforeTheNextTimerTick() {
        val client = start(TracewayOptions(sessionTimeoutMs = 1000, remoteConfig = false))
        val session = client.currentSessionId!!
        val lastActivity = scheduler.now()
        scheduler.advance(1500)
        client.shutdown(2000)
        val end = named("session.end").single()
        assertEquals(session, end.attr("session.id"))
        assertEquals(lastActivity, end.timestampEpochNanos / 1_000_000)
    }

    @Test
    fun aCleanShutdownDoesNotReportTheSessionEndAgainOnALaterLaunch() {
        val dir = tmp.newFolder("state")
        val first = start(stateDir = dir)
        val session = first.currentSessionId!!
        first.shutdown(2000)
        assertEquals(session, named("session.end").single().attr("session.id"))

        val later = ManualScheduler(nowMs = scheduler.now() + 16 * 60_000)
        val second = start(stateDir = dir, scheduler = later)
        second.flush(2000)
        assertTrue(second.currentSessionId != session)
        assertEquals(1, named("session.end").count { it.attr("session.id") == session })
    }

    @Test
    fun flushingUpdatesTheSessionWhenOnlyTheUserChanged() {
        val client = start(TracewayOptions(screenCapture = false, remoteConfig = false))
        val session = client.currentSessionId!!
        client.setAttribute("user.id", "ada")
        client.setAttribute("plan", "basic")
        client.flush(2000)
        client.flush(2000)
        val signedIn = named("traceway.session.update").single()
        assertEquals(session, signedIn.attr("session.id"))
        assertEquals("ada", signedIn.attr("user.id"))
        assertEquals("basic", signedIn.attr("plan"))

        client.removeAttribute("user.id")
        client.flush(2000)
        val updates = named("traceway.session.update")
        assertEquals(2, updates.size)
        assertNull(updates.last().attr("user.id"))
        assertEquals("basic", updates.last().attr("plan"))
    }

    @Test
    fun enablingSessionRecordsDoesNotReportAnEarlierOptedOutSession() {
        val dir = tmp.newFolder("no-session-records")
        val first = start(TracewayOptions(sessions = false, remoteConfig = false), stateDir = dir)
        val unreported = first.currentSessionId!!
        first.flush(2000)
        TracewayClient.killForTest()

        val later = ManualScheduler(nowMs = scheduler.now() + 16 * 60_000)
        start(TracewayOptions(remoteConfig = false), stateDir = dir, scheduler = later).flush(2000)
        assertTrue(named("session.end").none { it.attr("session.id") == unreported })
        assertEquals(1, named("session.start").size)
    }

    @Test
    fun resumingWithReportingOffDoesNotLaterReportTheOptedOutActivity() {
        val dir = tmp.newFolder("resumed-without-session-records")
        val options = TracewayOptions(remoteConfig = false, attributes = mapOf("user.id" to "ada"))
        val first = start(options, stateDir = dir)
        val session = first.currentSessionId!!
        first.flush(2000)
        TracewayClient.killForTest()

        val soon = ManualScheduler(nowMs = scheduler.now() + 60_000)
        val second = start(TracewayOptions(sessions = false, remoteConfig = false), stateDir = dir, scheduler = soon)
        assertEquals(session, second.currentSessionId)
        second.flush(2000)
        TracewayClient.killForTest()

        val later = ManualScheduler(nowMs = soon.now() + 16 * 60_000)
        val third = start(TracewayOptions(remoteConfig = false), stateDir = dir, scheduler = later)
        third.flush(2000)
        assertTrue(third.currentSessionId != session)
        assertTrue(named("session.end").isEmpty())
        assertTrue(named("traceway.session.update").isEmpty())
        assertEquals(2, named("session.start").size)
    }

    @Test
    fun enablingSessionRecordsOnAQuickRestartStartsAtOptIn() {
        val dir = tmp.newFolder("quick-opt-in")
        val disabled = TracewayOptions(sessions = false, remoteConfig = false)
        val first = start(disabled, stateDir = dir)
        val unreported = first.currentSessionId!!
        first.shutdown(2000)
        val second = start(disabled, stateDir = dir)
        assertEquals(unreported, second.currentSessionId)
        second.shutdown(2000)

        val soon = ManualScheduler(nowMs = scheduler.now() + 60_000)
        val enabledAt = soon.now()
        val next = start(TracewayOptions(remoteConfig = false), stateDir = dir, scheduler = soon)
        next.flush(2000)
        assertTrue(next.currentSessionId != unreported)
        val start = named("session.start").single()
        assertEquals(enabledAt, start.timestampEpochNanos / 1_000_000)
        assertEquals(next.currentSessionId, start.attr("session.id"))
        assertTrue(named("session.end").isEmpty())
        assertTrue(named("traceway.session.update").isEmpty())
    }

    @Test
    fun aProcessKilledBeforeItsFirstPauseKeepsTheSessionStartAttributes() {
        val dir = tmp.newFolder("sudden-exit")
        val options = TracewayOptions(screenCapture = false, remoteConfig = false, attributes = mapOf("user.id" to "ada"))
        val session = start(options, stateDir = dir).currentSessionId!!
        scheduler.advance(1000) // Allow the state write, without a pause or a flush.
        TracewayClient.killForTest()
        val later = ManualScheduler(nowMs = scheduler.now() + 16 * 60_000)
        start(options.copy(attributes = mapOf("user.id" to "grace")), stateDir = dir, scheduler = later).flush(2000)
        val end = named("session.end").single { it.attr("session.id") == session }
        assertEquals("ada", end.attr("user.id"))
    }

    @Test
    fun aKilledAppsSessionIsEndedAtTheNextLaunchWithWhatItUsed() {
        val dir = tmp.newFolder("state")
        val options = TracewayOptions(screenCapture = true, recordAllSessions = true, attributes = mapOf("user.id" to "ada"))
        val first = start(options, stateDir = dir)
        first.setReplaySource(FakeReplaySource())
        val session = first.currentSessionId!!
        scheduler.advance(25_000)
        first.markActivity()
        scheduler.advance(3_000)
        // The user leaves the app: the session's last activity.
        val left = scheduler.now()
        first.simulateLifecycle(foreground = false)
        scheduler.advance(5_000)
        val uploaded = uploadedEvents(session)
        assertTrue(uploaded > 0)
        // Android kills the process in the background: no shutdown, and nothing runs in it any more.
        TracewayClient.killForTest()

        val later = ManualScheduler(nowMs = scheduler.now() + 16 * 60_000)
        val second = start(
            options.copy(attributes = mapOf("user.id" to "grace", "user.email" to "grace@example.com")),
            stateDir = dir, scheduler = later,
        )
        second.flush(2000)
        val next = second.currentSessionId
        assertTrue(next != session)
        val end = named("session.end").singleOrNull { it.attr("session.id") == session }
        assertNotNull("the earlier run's session is ended by the SDK at the next launch", end)
        assertEquals("when the user left the app, its last activity", left, end!!.timestampEpochNanos / 1_000_000)
        assertEquals("with what it used", uploaded, end.attr("traceway.collection.events"))
        assertNotNull(end.attr("traceway.replay.image_bytes"))
        // The server takes a session's attributes from its latest record: the end keeps the session's own.
        assertEquals("ada", end.attr("user.id"))
        assertNull(end.attr("user.email"))
        assertEquals("grace", named("session.start").single { it.attr("session.id") == next }.attr("user.id"))
        val order = exported().map { it.eventName to it.attr("session.id") }
        assertTrue("before its successor starts: $order", order.indexOf("session.end" to session) < order.indexOf("session.start" to next))
    }

    @Test
    fun standaloneSendsEverythingToTheCollectorAndNeverPolls() {
        val collector = "https://collector.example.com/otlp"
        val client = start(
            TracewayOptions(telemetry = TracewayTelemetry(url = collector)),
            inMemory = false,
            connectionString = null,
        )
        client.captureException(RuntimeException("standalone"))
        client.flush(2000)
        assertTrue(http.to(OPAMP_URL).isEmpty())
        val sent = http.requests.filter { it.url == "$collector/v1/logs" }
        assertTrue(sent.isNotEmpty())
        assertFalse(sent.any { it.headers.containsKey("Authorization") })
        assertTrue(http.requests.none { it.url.startsWith("https://traceway.test") })
    }

    // ---------------------------------------------------------------- bounds

    @Test
    fun aRemoteBufferSizeIsAppliedUpToWhatTheDeviceCanHold() {
        remoteDocument = """{"schemaVersion":1,"buffer":{"maxBytes":67108864}}"""
        val client = TracewayClient.initializeForTest(
            CONNECTION,
            TracewayOptions(),
            TracewayTestOverrides(logExporter = logs, spanExporter = spans, http = http, scheduler = scheduler, maxHeapBytes = 256L * 1024 * 1024),
        )
        assertEquals("the server's value is taken", 64L * 1024 * 1024, client.settings.bufferMaxBytes)
        assertEquals("a sixteenth of a 256 MB heap", 16L * 1024 * 1024, client.bufferLimitBytes)
        assertEquals(64L * 1024 * 1024, deviceBufferCapBytes(4096L * 1024 * 1024))
        remoteDocument = null
        assertEquals("the built-in 2 MiB is below every cap", 2L * 1024 * 1024, start().bufferLimitBytes)
    }

    @Test
    fun flushAfterShutdownDoesNotWaitItsWholeTimeout() {
        val client = TracewayClient.initializeForTest(
            CONNECTION,
            TracewayOptions(),
            TracewayTestOverrides(logExporter = logs, spanExporter = spans, http = http, scheduler = ExecutorScheduler()),
        )
        assertTrue(client.awaitReady())
        client.shutdown(2000)
        val started = System.nanoTime()
        client.flush(3000)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 1000)
    }

    // ---------------------------------------------------------------- crashes

    @Test
    fun aCrashIsWrittenToDiskWithItsBreadcrumbsAndSentAtTheNextStart() {
        val dir = tmp.newFolder("state")
        var client = start(stateDir = dir, inMemory = false)
        client.log("right before the crash")
        client.flush(2000)
        // The network is gone: nothing can leave before the process dies.
        http.handler = { HttpResponse(0) }
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        client.shutdown(2000)

        http.handler = { request -> serve(request) }
        http.clear()
        client = start(stateDir = dir, inMemory = false)
        client.flush(5000)
        val sent = http.to(LOGS_URL).flatMap { Otlp.logs(it.plain) }
        val crash = sent.single { it.eventName == "exception" }
        assertEquals("true", crash.attributes["exception.unhandled"])
        assertEquals("fatal", crash.attributes["exception.message"])
        assertTrue(sent.map { it.body }.toString(), sent.any { it.body == "right before the crash" })
    }

    @Test
    fun aCrashIsSentWhenNothingIsKeptOnDisk() {
        // persistToDisk = false, or no usable state directory: there is no outbox to write the crash to.
        val client = start(TracewayOptions(persistToDisk = false), stateDir = null, inMemory = false)
        client.log("right before the crash")
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        // The process would end here: what was not sent by now is lost.
        val sent = http.to(LOGS_URL).flatMap { Otlp.logs(it.plain) }
        val crash = sent.singleOrNull { it.eventName == "exception" }
        assertNotNull("the crash left before the process ended: ${sent.map { it.eventName }}", crash)
        assertEquals("true", crash!!.attributes["exception.unhandled"])
        assertEquals("fatal", crash.attributes["exception.message"])
        assertTrue("with its breadcrumbs", sent.any { it.body == "right before the crash" })
    }

    @Test
    fun aCrashTheDiskCannotKeepIsSentInstead() {
        val dir = tmp.newFolder("state")
        val client = start(stateDir = dir, inMemory = false)
        client.log("right before the crash")
        client.flush(2000)
        http.clear()
        // The outbox was usable when the app started; then the disk fails (it is full, or the directory is gone).
        val outbox = dir.walkTopDown().first { it.isDirectory && it.name == "outbox" }
        assertTrue(outbox.deleteRecursively())
        outbox.writeText("not a directory")
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        // The process would end here: what is neither on disk nor sent by now is lost.
        val sent = http.to(LOGS_URL).flatMap { Otlp.logs(it.plain) }
        val crash = sent.singleOrNull { it.eventName == "exception" }
        assertNotNull("the crash left before the process ended: ${sent.map { it.eventName }}", crash)
        assertEquals("fatal", crash!!.attributes["exception.message"])
        assertTrue("with its breadcrumbs", sent.any { it.body == "right before the crash" })
    }

    @Test
    fun aCrashTheDiskCannotKeepIsWaitedForUntilItIsSent() {
        // Real threads: the send is on the I/O pool, and the crashing thread is the one that has to wait for it.
        val dir = tmp.newFolder("state")
        val answered = java.util.concurrent.atomic.AtomicBoolean(false)
        val slow = FakeHttp { request ->
            if (request.url == LOGS_URL) {
                java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L)
                answered.set(true)
            }
            serve(request)
        }
        val client = TracewayClient.initializeForTest(
            CONNECTION,
            TracewayOptions(remoteConfig = false),
            TracewayTestOverrides(http = slow, scheduler = ExecutorScheduler(), stateDirectory = dir),
        )
        assertTrue(client.awaitReady())
        client.flush(5000)
        val outbox = dir.walkTopDown().first { it.isDirectory && it.name == "outbox" }
        assertTrue(outbox.deleteRecursively())
        outbox.writeText("not a directory")
        answered.set(false)
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        assertTrue("the crash handler returned before the server had the crash", answered.get())
        val sent = slow.to(LOGS_URL).flatMap { Otlp.logs(it.plain) }
        assertEquals(1, sent.count { it.eventName == "exception" })
    }

    @Test
    fun aCrashWithAnEndlessStackTraceIsKeptWithItsFirstAndLastFrames() {
        val dir = tmp.newFolder("state")
        var client = start(stateDir = dir, inMemory = false)
        http.handler = { HttpResponse(0) }
        // A StackOverflowError: over a hundred thousand frames, megabytes of text.
        val overflow = StackOverflowError("stack size 8MB")
        overflow.stackTrace = Array(120_000) { i ->
            when {
                i == 0 -> StackTraceElement("com.example.Tree", "deepest", "Tree.kt", 7)
                i == 119_999 -> StackTraceElement("com.example.Main", "main", "Main.kt", 3)
                else -> StackTraceElement("com.example.Tree", "descend", "Tree.kt", 12)
            }
        }
        client.simulateCrash(Thread.currentThread(), overflow)
        client.shutdown(2000)

        http.handler = { request -> serve(request) }
        http.clear()
        client = start(stateDir = dir, inMemory = false)
        client.flush(5000)
        val sent = http.to(LOGS_URL).flatMap { Otlp.logs(it.plain) }
        val crash = sent.singleOrNull { it.eventName == "exception" }
        assertNotNull("the crash was kept and sent at the next start: ${sent.map { it.eventName }}", crash)
        val trace = crash!!.attributes["exception.stacktrace"]!!
        assertTrue("${trace.length} characters", trace.length <= 100 * 1024)
        val lines = trace.split('\n')
        assertEquals("java.lang.StackOverflowError: stack size 8MB", lines.first())
        assertEquals("\tat com.example.Tree.deepest(Tree.kt:7)", lines[1])
        assertEquals("the frames that led there", "\tat com.example.Main.main(Main.kt:3)", lines.last())
        // Every line kept is a whole frame, but the one that says how many were left out.
        val left = lines.drop(1).single { !it.startsWith("\tat ") }
        val kept = lines.count { it.startsWith("\tat ") }
        assertEquals("\t... ${120_000 - kept} frames left out ...", left)
        assertTrue("frames from both ends: $kept", kept in 500..3000)
    }

    @Test
    fun aCrashIsNotCollapsedIntoTheReportJustBeforeIt() {
        val client = start()
        val error = IllegalStateException("report and rethrow")
        client.captureException(error)
        client.simulateCrash(Thread.currentThread(), error)
        client.flush(2000)
        val errors = named("exception")
        assertEquals(2, errors.size)
        assertEquals(true, errors[1].attr("exception.unhandled"))
    }

    private fun recoveryDirectory(root: File, token: String = "tok"): File {
        val key = com.tracewayapp.traceway.core.OtlpDestination(
            "https://traceway.test/api/otel/v1/logs", mapOf("Authorization" to "Bearer $token"),
        ).key
        return File(root, "recovery/$key").apply { mkdirs() }
    }

    @Test
    fun aLegacyCrashClipCannotProveItsInputOrImagePolicy() {
        val state = tmp.newFolder("legacy")
        val dir = File(recoveryDirectory(state), "recordings").apply { mkdirs() }
        fun legacy() = File(dir, "${scheduler.now()}-0-1.json.gz").apply { writeBytes(byteArrayOf(1)) }
        val saved = legacy()
        start(TracewayOptions(screenCapture = true), stateDir = state).shutdown(2000)
        assertTrue("the default masks inputs", http.to(RECORDINGS_URL).isEmpty())
        assertFalse(saved.exists())

        legacy()
        val policy = mapOf("replay" to mapOf("maskAllInputs" to false, "images" to "always"))
        start(TracewayOptions(screenCapture = true, collection = policy), stateDir = state).shutdown(2000)
        assertEquals("a launch that permits both can recover it", 1, http.to(RECORDINGS_URL).size)
    }

    @Test
    fun replaySpoolsRequireTheOriginalDestinationAndCurrentConsent() {
        val state = tmp.newFolder("replay")
        val dir = File(recoveryDirectory(state), "recordings").apply { mkdirs() }
        fun spool(parent: File) = File(parent, "${scheduler.now()}-0-1-masked-off.json.gz").apply { writeBytes(byteArrayOf(1)) }
        val saved = spool(dir)
        val unscoped = spool(File(state, "recordings").apply { mkdir() })
        fun restart(token: String, server: String, enabled: Boolean) {
            start(TracewayOptions(screenCapture = enabled), stateDir = state, connectionString = "$token@$server").shutdown(2000)
        }
        restart("other", "https://traceway.test", true)
        restart("tok", "https://elsewhere.test", true)
        assertTrue(saved.exists())
        assertFalse(unscoped.exists())
        assertFalse(http.requests.any { it.url.endsWith("/api/recordings") })
        restart("tok", "https://traceway.test", true)
        assertFalse(saved.exists())
        assertEquals("Bearer tok", http.requests.single { it.url.endsWith("/api/recordings") }.headers["Authorization"])
        spool(dir)
        restart("tok", "https://traceway.test", false)
        restart("tok", "https://traceway.test", true)
        assertFalse(saved.exists())
        assertEquals(1, http.requests.count { it.url.endsWith("/api/recordings") })
    }

    @Test
    fun recoveryDirectoriesOfOtherDestinationsExpireUnsent() {
        val state = tmp.newFolder("recovery-expiry")
        val day = 24 * 60 * 60_000L
        fun leftBy(token: String, ageMs: Long): File {
            val dir = recoveryDirectory(state, token)
            val files = listOf(
                File(File(dir, "recordings").apply { mkdirs() }, "${scheduler.now() - ageMs}-0-1.json.gz").apply { writeBytes(byteArrayOf(1)) },
                File(File(dir, "hangs").apply { mkdirs() }, "run.json").apply { writeText("{}") },
                File(dir, "crash.json").apply { writeText("{}") },
            )
            for (f in files + listOf(File(dir, "recordings"), File(dir, "hangs"), dir)) f.setLastModified(scheduler.now() - ageMs)
            return dir
        }
        val stale = leftBy("rotated-out", day + 60_000)
        val recent = leftBy("rotated-yesterday", day - 60_000)
        start(TracewayOptions(screenCapture = true), stateDir = state).shutdown(2000)
        assertFalse("kept for a day after its last write, then removed", stale.exists())
        assertTrue("within the day it waits for its own project", File(recent, "crash.json").exists())
        assertTrue(File(recent, "recordings").listFiles()!!.isNotEmpty())
        assertTrue("nothing of another destination is delivered", http.to(RECORDINGS_URL).isEmpty())
        assertTrue(named("exception").isEmpty())
    }

    @Test
    fun aCrashFromBeforeTheStartIsReportedAtTheNextOne() {
        val dir = tmp.newFolder("state")
        val crashFile = File(recoveryDirectory(dir), "crash.json")
        crashFile.writeText(
            Json.stringify(
                mapOf(
                    "timeMs" to scheduler.now() - 5000,
                    "type" to "java.lang.NullPointerException",
                    "message" to "early",
                    "stacktrace" to "java.lang.NullPointerException: early\n\tat com.example.App.onCreate(App.kt:10)",
                    "thread" to "main",
                ),
            ),
        )
        start(stateDir = dir, connectionString = "another@https://traceway.test").shutdown(2000)
        assertTrue(crashFile.exists())
        assertTrue(named("exception").isEmpty())
        val client = start(TracewayOptions(attributes = mapOf("user.id" to "new-user")), stateDir = dir)
        client.flush(2000)
        val crash = named("exception").single()
        assertEquals("early", crash.attr("exception.message"))
        assertNull(crash.attr("user.id"))
        assertEquals(true, crash.attr("traceway.crash.before_start"))
        assertFalse(crashFile.exists())
        assertEquals(true, crash.attr("traceway.previous_run"))
        assertNull(crash.attr("session.id"))
        assertEquals("buffer_unavailable", crash.attr("traceway.replay.status"))
    }

    // ------------------------------------------- §14: exits, hangs, logcat, the tracer

    private fun metricSums(): Map<String, Double> =
        com.tracewayapp.traceway.metrics.Decoded(http.to("https://traceway.test/api/otel/v1/metrics").map { it.plain }).sums

    private fun LogRecordData.timeMs(): Long = timestampEpochNanos / 1_000_000

    @Test
    fun theWayEarlierRunsEndedIsReportedOnceInTheirSessions() {
        val dir = tmp.newFolder("state")
        val exits = ArrayList<ExitRecord>()
        val source = ExitSource { exits.sortedByDescending { it.timestampMs } }
        // Android's history from before the SDK: a first start reports none of it.
        exits.add(ExitRecord(ExitReasons.REASON_ANR, scheduler.nowMs - 600_000, 11, "shop", "before the SDK"))
        val first = start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 4321)
        first.flush(2000)
        val firstSession = first.currentSessionId!!
        assertTrue(named("exception").isEmpty())
        first.shutdown(2000)

        // The process died; the next start is after the session timed out.
        scheduler.advance(20 * 60_000L)
        val crashedAt = scheduler.nowMs - 30_000
        exits.add(ExitRecord(ExitReasons.REASON_CRASH_NATIVE, crashedAt, 4321, "shop", "crash") { java.io.ByteArrayInputStream(fixture("tombstone_segv_arm64.pb")) })
        exits.add(ExitRecord(ExitReasons.REASON_ANR, scheduler.nowMs - 20_000, 5555, "shop", "Input dispatching timed out") { java.io.ByteArrayInputStream(fixture("anr_blocked.txt")) })
        exits.add(ExitRecord(ExitReasons.REASON_LOW_MEMORY, scheduler.nowMs - 10_000, 6000, "shop", null))
        exits.add(ExitRecord(ExitReasons.REASON_CRASH, scheduler.nowMs - 5_000, 7000, "shop", "its handler reported it"))
        repeat(ExitReasons.MAX_REPORTS + 1) {
            exits.add(ExitRecord(1, scheduler.nowMs - it, 8000 + it, "shop", "routine exit"))
        }
        logs.reset()
        http.clear()
        val second = start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 9999)
        second.flush(2000)
        val now = second.currentSessionId
        assertTrue(now != firstSession)

        val issues = named("exception")
        assertEquals(listOf("NativeCrash", "ApplicationNotResponding"), issues.map { it.attr("exception.type") })
        val native = issues[0]
        assertEquals("SIGSEGV (SEGV_MAPERR), fault addr 0x0: null pointer dereference", native.attr("exception.message"))
        assertTrue((native.attr("exception.stacktrace") as String).startsWith("NativeCrash: SIGSEGV (SEGV_MAPERR)"))
        assertEquals("the dead process's session", firstSession, native.attr("session.id"))
        assertEquals("ImageDecoder", native.attr("thread.name"))
        assertEquals("crash_native", native.attr("app.exit.reason"))
        assertEquals(4321L, native.attr("process.pid"))
        assertEquals(true, native.attr("exception.unhandled"))
        assertEquals(true, native.attr("traceway.previous_run"))
        assertEquals("this run's replay is not its context", "buffer_unavailable", native.attr("traceway.replay.status"))
        assertEquals(Severity.FATAL, native.severity)
        assertEquals("when the process died", crashedAt, native.timeMs())

        val anr = issues[1]
        assertTrue((anr.attr("exception.message") as String).startsWith("Input dispatching timed out (8d3c1a2"))
        assertTrue((anr.attr("exception.stacktrace") as String).contains("\n\tat com.example.shop.cart.CartRepository.total(CartRepository.kt:88)\n"))
        assertEquals("anr", anr.attr("app.exit.reason"))
        assertNull("an unknown prior session stays unknown", anr.attr("session.id"))

        val sums = metricSums()
        assertEquals(1.0, sums["app.anr"])
        assertEquals(1.0, sums["app.oom"])
        assertEquals("the native crash", 1.0, sums["app.crash"])

        // The next start has nothing new.
        second.shutdown(2000)
        logs.reset()
        start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 10_000).flush(2000)
        assertTrue(named("exception").isEmpty())
    }

    @Test
    fun exitReasonsCanBeTurnedOff() {
        val dir = tmp.newFolder("state")
        val exits = ArrayList<ExitRecord>()
        val source = ExitSource { exits.toList() }
        start(TracewayOptions(captureExitReasons = false), stateDir = dir, exitSource = source).shutdown(2000)
        exits.add(ExitRecord(ExitReasons.REASON_ANR, scheduler.nowMs + 1, 1, "shop", "ANR"))
        scheduler.advance(1000)
        start(TracewayOptions(captureExitReasons = false), stateDir = dir, exitSource = source).flush(2000)
        assertTrue(named("exception").isEmpty())
    }

    @Test
    fun aFatalHangWaitsForTheProjectThatCapturedIt() {
        val dir = tmp.newFolder("hang-state")
        val first = start(stateDir = dir, pid = 123)
        first.hangsForTest!!.stalled(4000)
        first.shutdown(2000)
        val files = File(recoveryDirectory(dir), "hangs")
        assertEquals(1, files.listFiles()!!.size)
        start(stateDir = dir, connectionString = "other@https://traceway.test").shutdown(2000)
        assertTrue(named("exception").isEmpty())
        assertEquals(1, files.listFiles()!!.size)
        start(stateDir = dir).flush(2000)
        assertEquals("AppHang", named("exception").single().attr("exception.type"))
    }

    @Test
    fun aHangAfterTheSessionExpiredDoesNotReopenItOnTheNextLaunch() {
        val dir = tmp.newFolder("hang-after-timeout")
        val first = start(stateDir = dir, pid = 123)
        val expired = first.currentSessionId!!
        scheduler.advance(16 * 60_000)
        assertNull(first.currentSessionId)
        first.hangsForTest!!.stalled(4000)
        TracewayClient.killForTest()

        start(stateDir = dir, pid = 124).flush(2000)
        val hang = named("exception").single { it.attr("exception.type") == "AppHang" }
        assertNull("the hang happened after $expired ended", hang.attr("session.id"))
    }

    @Test
    fun aHangTheProcessDidNotSurviveIsReportedAtTheNextStartUnlessAndroidRecordedItsAnr() {
        val dir = tmp.newFolder("state")
        val exits = ArrayList<ExitRecord>()
        val source = ExitSource { exits.sortedByDescending { it.timestampMs } }
        start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 1).shutdown(2000)
        // Two runs hung and died: Android recorded one as an ANR, not the other (swiped away while frozen).
        fun leftBehind(pid: Int, blockedMs: Long) = AppHangs(
            thresholdMs = 2000,
            directory = File(recoveryDirectory(dir), "hangs"),
            pid = pid,
            mainStack = { arrayOf(StackTraceElement("com.example.shop.Cart", "total", "Cart.kt", 88)) },
            screen = { mapOf("app.screen.name" to "/cart") },
            sessionId = { "session-$pid" },
            now = { scheduler.nowMs },
            background = { it() },
            report = { },
        ).stalled(blockedMs)
        leftBehind(4321, 5000)
        leftBehind(5555, 3000)
        exits.add(ExitRecord(ExitReasons.REASON_ANR, scheduler.nowMs + 2_000, 5555, "shop", "Input dispatching timed out"))
        scheduler.advance(10_000)
        logs.reset()
        start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 9999).flush(2000)

        val issues = named("exception")
        assertEquals(listOf("ApplicationNotResponding", "AppHang"), issues.map { it.attr("exception.type") })
        val anr = issues[0]
        assertEquals(
            "no dump: the frames the watchdog saw",
            "ApplicationNotResponding: Input dispatching timed out\n\tat com.example.shop.Cart.total(Cart.kt:88)",
            anr.attr("exception.stacktrace"),
        )
        assertEquals("session-5555", anr.attr("session.id"))
        assertEquals("/cart", anr.attr("app.screen.name"))
        val hang = issues[1]
        assertEquals("Main thread blocked for 5.0 s", hang.attr("exception.message"))
        assertEquals("AppHang: Main thread blocked for 5.0 s\n\tat com.example.shop.Cart.total(Cart.kt:88)", hang.attr("exception.stacktrace"))
        assertEquals(true, hang.attr("app.hang.fatal"))
        assertEquals(5000L, hang.attr("app.hang.duration_ms"))
        assertEquals("session-4321", hang.attr("session.id"))
        assertEquals(true, hang.attr("exception.unhandled"))
        assertEquals(Severity.FATAL, hang.severity)
        assertEquals("taken once", 0, File(recoveryDirectory(dir), "hangs").listFiles()?.size ?: 0)
    }

    private fun leftBehindHang(dir: File, pid: Int, blockedMs: Long) = AppHangs(
        thresholdMs = 2000,
        directory = File(recoveryDirectory(dir), "hangs"),
        pid = pid,
        mainStack = { arrayOf(StackTraceElement("com.example.shop.Cart", "total", "Cart.kt", 88)) },
        screen = { mapOf("app.screen.name" to "/cart") },
        sessionId = { "session-$pid" },
        now = { scheduler.nowMs },
        background = { it() },
        report = { },
    ).stalled(blockedMs)

    @Test
    fun aCrashThatFollowsABlockIsNotAlsoAFatalHangAtTheNextStart() {
        val dir = tmp.newFolder("state")
        val first = start(stateDir = dir, pid = 123)
        val hangs = first.hangsForTest!!
        val files = File(recoveryDirectory(dir), "hangs")
        // The main thread blocks for 2.1 s in a call that then throws.
        hangs.stalled(2100)
        assertEquals(1, files.listFiles()!!.size)
        first.simulateCrash(Thread.currentThread(), IllegalStateException("after the block"))
        assertEquals("the crash is how the run ended", 0, files.listFiles().orEmpty().size)
        // The watchdog still sees the main thread busy, now in the crash handlers.
        hangs.stalled(2600)
        assertEquals(0, files.listFiles().orEmpty().size)
        first.flush(2000)
        assertEquals(listOf("java.lang.IllegalStateException"), named("exception").map { it.attr("exception.type") })
        first.shutdown(2000)

        logs.reset()
        start(stateDir = dir, pid = 124).flush(2000)
        assertEquals("no second issue for the crash", emptyList<Any?>(), named("exception").map { it.attr("exception.type") })
    }

    @Test
    fun aProcessThatSurvivedItsCrashReportsItsNextHang() {
        val client = start()
        val hangs = client.hangsForTest!!
        hangs.stalled(2100)
        client.simulateCrash(Thread.currentThread(), IllegalStateException("swallowed by the app's handler"))
        // The main thread answered again: the block during the crash is over, unreported.
        hangs.stalled(2600)
        hangs.ended(2700, report = true)
        hangs.stalled(2400)
        hangs.ended(3000, report = true)
        client.flush(2000)
        assertEquals(
            listOf("java.lang.IllegalStateException", "AppHang"),
            named("exception").map { it.attr("exception.type") },
        )
        assertEquals("Main thread blocked for 3.0 s", named("exception").last().attr("exception.message"))
    }

    @Test
    fun aLeftoverHangOfARunAndroidRecordedAsACrashIsNotAFatalHang() {
        val dir = tmp.newFolder("state")
        val exits = ArrayList<ExitRecord>()
        val source = ExitSource { exits.sortedByDescending { it.timestampMs } }
        start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 1).shutdown(2000)
        // Three runs left a hang behind: one died of a Java crash, one of a native crash, one was killed frozen.
        leftBehindHang(dir, 4321, 2100)
        leftBehindHang(dir, 5555, 2600)
        leftBehindHang(dir, 6666, 5000)
        exits.add(ExitRecord(ExitReasons.REASON_CRASH, scheduler.nowMs + 1_000, 4321, "shop", "its handler reported it"))
        exits.add(ExitRecord(ExitReasons.REASON_CRASH_NATIVE, scheduler.nowMs + 2_000, 5555, "shop", "Segmentation fault"))
        scheduler.advance(10_000)
        logs.reset()
        start(TracewayOptions(), stateDir = dir, exitSource = source, pid = 9999).flush(2000)

        val issues = named("exception")
        assertEquals(listOf("NativeCrash", "AppHang"), issues.map { it.attr("exception.type") })
        assertEquals("the run nothing explains is still a fatal hang", "session-6666", issues[1].attr("session.id"))
        assertEquals(true, issues[1].attr("app.hang.fatal"))
        assertEquals("taken once", 0, File(recoveryDirectory(dir), "hangs").listFiles().orEmpty().size)
    }

    @Test
    fun aFatalHangPassesIgnoreErrorsAndBeforeCaptureLikeOneThatEnded() {
        val dir = tmp.newFolder("state")
        start(stateDir = dir, pid = 1).shutdown(2000)

        leftBehindHang(dir, 2, 5000)
        start(TracewayOptions(ignoreErrors = listOf("AppHang: Main thread blocked")), stateDir = dir, pid = 3).flush(2000)
        assertEquals("ignoreErrors", emptyList<Any?>(), named("exception").map { it.attr("exception.type") })

        leftBehindHang(dir, 4, 5000)
        val seen = ArrayList<TracewayCapturedError>()
        start(TracewayOptions(beforeCapture = { seen.add(it); false }), stateDir = dir, pid = 5).flush(2000)
        assertEquals("beforeCapture", emptyList<Any?>(), named("exception").map { it.attr("exception.type") })
        val captured = seen.single()
        assertEquals("AppHang", captured.type)
        assertEquals("Main thread blocked for 5.0 s", captured.message)
        assertEquals(true, captured.attributes["app.hang.fatal"])
        assertEquals("/cart", captured.attributes["app.screen.name"])
        assertTrue(captured.stackTrace!!.contains("at com.example.shop.Cart.total(Cart.kt:88)"))

        // A dropped hang is gone; one that is kept is reported as before.
        leftBehindHang(dir, 6, 5000)
        start(TracewayOptions(beforeCapture = { true }), stateDir = dir, pid = 7).flush(2000)
        val hang = named("exception").single()
        assertEquals("AppHang", hang.attr("exception.type"))
        assertEquals(true, hang.attr("app.hang.fatal"))
        assertEquals(Severity.FATAL, hang.severity)
    }

    @Test
    fun aHangThatEndsIsAnAppHangIssueOfThisRunWithItsScreen() {
        var keep = true
        val client = start(TracewayOptions(beforeCapture = { keep }))
        client.recordNavigation("/checkout", route = "/checkout")
        val hangs = client.hangsForTest!!
        hangs.stalled(2400)
        hangs.ended(3240, report = true)
        client.flush(2000)
        val hang = named("exception").single()
        assertEquals("AppHang", hang.attr("exception.type"))
        assertEquals("Main thread blocked for 3.2 s", hang.attr("exception.message"))
        assertEquals(false, hang.attr("app.hang.fatal"))
        assertEquals(3240L, hang.attr("app.hang.duration_ms"))
        assertEquals("/checkout", hang.attr("app.screen.name"))
        assertEquals("main", hang.attr("thread.name"))
        assertEquals(Severity.ERROR, hang.severity)
        assertNull(hang.attr("traceway.previous_run"))
        assertEquals(client.currentSessionId, hang.attr("session.id"))

        // beforeCapture sees it like an exception, and can drop it.
        keep = false
        hangs.stalled(2400)
        hangs.ended(2500, report = true)
        client.flush(2000)
        assertEquals(1, named("exception").size)
        assertNull("off", start(TracewayOptions(captureAppHangs = false)).hangsForTest)
    }

    @Test
    fun logcatLinesTheGradlePluginRewroteAreConsoleRecords() {
        val client = start(TracewayOptions(collection = mapOf("signals" to mapOf("console" to mapOf("mode" to "stream")))))
        assertEquals("what Log returned", 0, TracewayLogcat.i("Shop", "cart opened"))
        TracewayLogcat.d("Shop", "below the console's minimum severity")
        TracewayLogcat.e("Shop", "checkout failed", IllegalStateException("declined"))
        TracewayLogcat.w("Shop", IllegalArgumentException("bad sku"))
        TracewayLogcat.wtf("Shop", "impossible")
        TracewayLogcat.println(android.util.Log.WARN, "Timber", "from a tree", android.util.Log.INFO)
        TracewayLogcat.println(android.util.Log.INFO, "Timber", "below the plugin's minimum", android.util.Log.WARN)
        TracewayLogcat.v(null, null)
        client.flush(2000)
        val lines = named(null)
        val bodies = lines.map { it.bodyValue?.asString() ?: "" }
        assertEquals(5, lines.size)
        assertEquals("cart opened", bodies[0])
        assertTrue(bodies[1], bodies[1].startsWith("checkout failed\njava.lang.IllegalStateException: declined\n\tat "))
        assertTrue(bodies[2], bodies[2].startsWith("java.lang.IllegalArgumentException: bad sku\n"))
        assertEquals(listOf("impossible", "from a tree"), bodies.drop(3))
        assertEquals(listOf("INFO", "ERROR", "WARN", "FATAL", "WARN"), lines.map { it.severityText })
        assertTrue(lines.all { it.attr("log.source") == "logcat" })
        assertEquals(listOf("Shop", "Shop", "Shop", "Shop", "Timber"), lines.map { it.attr("log.tag") })

        // The collection settings' minimum severity, from the server or the app.
        logs.reset()
        val debug = start(
            TracewayOptions(collection = mapOf("signals" to mapOf("console" to mapOf("mode" to "stream", "minSeverity" to "debug")))),
        )
        TracewayLogcat.d("Shop", "now it counts")
        debug.flush(2000)
        assertEquals(listOf("now it counts"), named(null).map { it.bodyValue?.asString() })

        // Off: the console mode, captureLogs, and after shutdown.
        logs.reset()
        start(TracewayOptions(collection = mapOf("signals" to mapOf("console" to mapOf("mode" to "off"))))).also {
            TracewayLogcat.e("Shop", "off")
            it.flush(2000)
        }
        start(TracewayOptions(captureLogs = false, collection = mapOf("signals" to mapOf("console" to mapOf("mode" to "stream"))))).also {
            TracewayLogcat.e("Shop", "not captured")
            it.flush(2000)
            it.shutdown(2000)
        }
        assertEquals(0, TracewayLogcat.e("Shop", "after shutdown"))
        assertTrue(named(null).isEmpty())
    }

    @Test
    fun theTracerGivesTheAppsOwnSpansTheSessionAndTheInteraction() {
        TracewayClient.resetForTest()
        assertNull("before init", Traceway.tracer)
        io.opentelemetry.api.GlobalOpenTelemetry.resetForTest()
        val ownPropagators = io.opentelemetry.context.propagation.ContextPropagators.create(
            io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator.getInstance(),
        )
        io.opentelemetry.api.GlobalOpenTelemetry.set(io.opentelemetry.api.OpenTelemetry.propagating(ownPropagators))
        try {
            val client = start(TracewayOptions(collection = mapOf("signals" to mapOf("network" to mapOf("mode" to "stream")))))
            val tracer = Traceway.tracer!!
            assertSame(tracer, client.tracer)
            // GlobalOpenTelemetry.get() wraps what was set: its propagators say whose it is.
            assertSame("the app's own OpenTelemetry stays the global one", ownPropagators, io.opentelemetry.api.GlobalOpenTelemetry.getPropagators())

            tracer.spanBuilder("decode-image").startSpan().end()
            val checkout = Traceway.startInteraction("checkout")
            checkout.run { tracer.spanBuilder("load-cart").startSpan().end() }
            checkout.end()
            client.flush(2000)

            val decode = exportedSpans().single { it.name == "decode-image" }
            assertEquals(client.currentSessionId, decode.attributes.get(AttributeKey.stringKey("session.id")))
            assertFalse("outside an interaction: a trace of its own", decode.parentSpanContext.isValid)
            val load = exportedSpans().single { it.name == "load-cart" }
            assertEquals(checkout.traceId, load.traceId)
            assertEquals(checkout.spanId, load.parentSpanId)
            assertEquals(client.currentSessionId, load.attributes.get(AttributeKey.stringKey("session.id")))

            client.shutdown(2000)
            assertNull("after shutdown", Traceway.tracer)
            assertNull(client.tracer)
        } finally {
            io.opentelemetry.api.GlobalOpenTelemetry.resetForTest()
        }
        // Without an OpenTelemetry of the app's, none is registered either.
        start()
        assertFalse(io.opentelemetry.api.GlobalOpenTelemetry.get().getTracer("app").spanBuilder("x").startSpan().spanContext.isValid)
        io.opentelemetry.api.GlobalOpenTelemetry.resetForTest()
    }

    @Test
    fun asyncPersistedIssuesAreNeverDroppedByImmediateFlushOrShutdown() {
        val dir = tmp.newFolder("state-async-issue")
        val realScheduler = ExecutorScheduler()
        val postedBodies = java.util.Collections.synchronizedList(ArrayList<String>())
        val asyncHttp = FakeHttp { request ->
            if (request.url == LOGS_URL) {
                for (r in Otlp.logs(request.plain)) {
                    r.body?.let { postedBodies.add(it) }
                    if (r.eventName == "exception") postedBodies.add("exception:" + r.attributes["exception.message"])
                }
            }
            HttpResponse(200)
        }
        try {
            val client = TracewayClient.initializeForTest(
                CONNECTION,
                TracewayOptions(remoteConfig = false, screenCapture = false),
                TracewayTestOverrides(
                    http = asyncHttp,
                    scheduler = realScheduler,
                    stateDirectory = dir,
                ),
            )
            // Delay disk thread slightly so captureMessage's async persist is guaranteed not done before flush().
            val gate = java.util.concurrent.CountDownLatch(1)
            realScheduler.disk { gate.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            client.captureMessage("hello-flush")
            Thread {
                Thread.sleep(30)
                gate.countDown()
            }.start()
            client.flush(5000)
            assertTrue("flush waited for async disk persistence + outbox drain: $postedBodies", "hello-flush" in postedBodies)

            // Now test immediate shutdown() with a blocked disk task before captureException.
            val shutdownGate = java.util.concurrent.CountDownLatch(1)
            realScheduler.disk { shutdownGate.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            client.captureException(IllegalStateException("boom-shutdown"))
            Thread {
                Thread.sleep(30)
                shutdownGate.countDown()
            }.start()
            client.shutdown(5000)
            assertTrue(
                "shutdown waited for async disk persistence + outbox drain: $postedBodies",
                "exception:boom-shutdown" in postedBodies,
            )
        } finally {
            TracewayClient.resetForTest()
            realScheduler.shutdown()
        }
    }

    @Test
    fun replaySessionSampleRateZeroDoesNotSuppressDashboardCaptureOrTriggerReplay() {
        val until = com.tracewayapp.traceway.internal.Rfc3339.format(scheduler.now() + 60 * 60_000L)
        val source = FakeReplaySource()
        remoteDocument = """{"replay":{"mode":"stream","sessionSampleRate":0.0},"captures":[{"id":"cap-r1","until":"$until","lookbackSeconds":0,"signals":["*"],"replay":true}]}"""
        val client = start(TracewayOptions(screenCapture = true))
        client.setReplaySource(source)
        scheduler.advance(10_000)
        client.flush(2000)
        assertTrue(
            "dashboard capture with replay=true must stream even when sessionSampleRate=0",
            uploadedSegments().isNotEmpty(),
        )

        // Now test trigger startReplay with sessionSampleRate=0.0.
        client.shutdown(2000)
        http.clear()
        val triggerSource = FakeReplaySource()
        val client2 = start(
            TracewayOptions(
                screenCapture = true,
                remoteConfig = false,
                collection = mapOf(
                    "replay" to mapOf("mode" to "buffer", "sessionSampleRate" to 0.0),
                    "triggers" to listOf(
                        mapOf(
                            "id" to "start-replay-trigger",
                            "steps" to listOf(mapOf("match" to mapOf("key" to "event.name", "op" to "eq", "value" to "vip_checkout"))),
                            "actions" to listOf(mapOf("type" to "startReplay", "durationSeconds" to 60)),
                        ),
                    ),
                ),
            ),
        )
        client2.setReplaySource(triggerSource)
        client2.track("vip_checkout")
        scheduler.advance(10_000)
        client2.flush(2000)
        assertTrue(
            "trigger startReplay must stream even when sessionSampleRate=0",
            uploadedSegments().isNotEmpty(),
        )
    }

    @Test
    fun cachedCapturesAreNotConfirmedWhenInitialOpampPollFailsAndConfirmOnLaterSuccess() {
        val dir = tmp.newFolder("state-cached-capture")
        val until = com.tracewayapp.traceway.internal.Rfc3339.format(scheduler.now() + 60 * 60_000L)
        // First run caches a config with a dashboard capture, then shuts down after a clean run.
        // Pre-populate state.json with a cached config holding a capture not yet marked done.
        val cachedDoc = """{"schemaVersion":1,"captures":[{"id":"cap-cached","until":"$until","lookbackSeconds":600,"signals":["*"]}]}"""
        val hashHex = com.tracewayapp.traceway.core.Ids.bytesToHex(
            MessageDigest.getInstance("SHA-256").digest(cachedDoc.toByteArray()),
        )
        File(dir, "state.json").writeText(
            Json.stringify(
                mapOf(
                    "config" to mapOf("hash" to hashHex, "body" to cachedDoc),
                ),
            ),
        )

        // Test offline (0), 503, 401, 403 — none of them may confirm the cached capture.
        for (failCode in listOf(0, 503, 401, 403)) {
            logs.reset()
            opampStatus = failCode
            val c = start(stateDir = dir)
            c.flush(2000)
            assertTrue(
                "status $failCode must NOT confirm cached captures, got ${named("traceway.capture.started")}",
                named("traceway.capture.started").isEmpty(),
            )
            c.shutdown(2000)
        }

        // Now start with 503 (unconfirmed), then recover to 200 on the retry poll -> cached capture confirms & runs!
        logs.reset()
        opampStatus = 503
        remoteDocument = cachedDoc
        val c = start(stateDir = dir)
        c.flush(2000)
        assertTrue(named("traceway.capture.started").isEmpty())

        opampStatus = 200
        scheduler.advance(30_000)
        c.flush(2000)
        assertEquals(listOf("cap-cached"), named("traceway.capture.started").map { it.attr("traceway.capture.id") })
    }

    @Test
    fun opampNewInstanceUidUpdatesResourceServiceInstanceId() {
        val newUid = ByteArray(16) { (0x10 + it).toByte() }
        val expectedUuid = com.tracewayapp.traceway.core.Ids.bytesToUuid(newUid)
        val doc = """{"triggers":[{"id":"match-uid","steps":[{"match":{"all":[{"key":"event.name","op":"eq","value":"check_uid"},{"key":"resource.service.instance.id","op":"eq","value":"$expectedUuid"}]}}],"actions":[{"type":"emit","eventName":"uid_matched"}]}]}"""
        http.handler = { request ->
            if (request.url == OPAMP_URL) {
                val cfg = RemoteConfig().apply {
                    configMap["traceway"] = AgentConfigObject(doc.toByteArray(), "application/json")
                    configHash = MessageDigest.getInstance("SHA-256").digest(doc.toByteArray())
                }
                HttpResponse(
                    200,
                    body = encodeServerToAgent(
                        newInstanceUid = newUid,
                        remoteConfig = cfg,
                        heartbeatIntervalSeconds = 300,
                    ),
                )
            } else {
                HttpResponse(200)
            }
        }
        val client = start(TracewayOptions(collection = mapOf("signals" to mapOf("custom" to mapOf("mode" to "stream")))))
        assertEquals(expectedUuid, client.getInstanceId())
        client.track("check_uid")
        client.flush(2000)
        assertEquals(1, named("uid_matched").size)
    }
}
