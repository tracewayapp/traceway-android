package com.tracewayapp.traceway

import com.tracewayapp.traceway.core.OtlpDestination
import com.tracewayapp.traceway.internal.HttpResponse
import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.internal.Rfc3339
import com.tracewayapp.traceway.metrics.Decoded
import com.tracewayapp.traceway.metrics.recorder
import com.tracewayapp.traceway.otel.Events
import com.tracewayapp.traceway.otel.FakeHttp
import com.tracewayapp.traceway.otel.Otlp
import com.tracewayapp.traceway.otel.OtlpEncoding
import com.tracewayapp.traceway.otel.OtlpLogExporter
import com.tracewayapp.traceway.otel.OtlpSpanExporter
import com.tracewayapp.traceway.otel.TestLog
import com.tracewayapp.traceway.otel.testSpan
import com.tracewayapp.traceway.persistence.Outbox
import com.tracewayapp.traceway.replay.FakeReplaySource
import com.tracewayapp.traceway.replay.RecordingSegment
import com.tracewayapp.traceway.replay.RecordingsTransport
import com.tracewayapp.traceway.replay.segmentsOf
import io.opentelemetry.sdk.common.CompletableResultCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val CONNECTION = "tok@https://traceway.test"
private const val LOGS_URL = "https://traceway.test/api/otel/v1/logs"
private const val TRACES_URL = "https://traceway.test/api/otel/v1/traces"
private const val METRICS_URL = "https://traceway.test/api/otel/v1/metrics"
private const val RECORDINGS_URL = "https://traceway.test/api/recordings"

/** A batch every 10 seconds for 100 minutes. */
private const val EVERY_MS = 10_000L
private const val FOR_MS = 6_000_000L

/**
 * When, in seconds, a server that keeps refusing is asked: at once, then after a pause of 1, 2, 4, 8, 16, 30
 * and 30 minutes.
 */
private val ASKED_AT = listOf(0L, 60, 180, 420, 900, 1860, 3660, 5460)

/**
 * A server that refuses the token or the address (401, 403, 404) is not asked again with every batch: each
 * endpoint pauses for a minute, then two, doubling to 30 minutes, and the first upload the server takes ends it.
 * Every sender on a manual clock against a fake server: the live log and span exporters, the outbox that sends
 * what was kept on disk, the metrics recorder, the recordings transport, and the client that wires them.
 */
class RefusedTokenBackoffTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scheduler = ManualScheduler()
    private val start = scheduler.nowMs
    private val logs = OtlpDestination(LOGS_URL, mapOf("Authorization" to "Bearer tok"))
    private val traces = OtlpDestination(TRACES_URL, mapOf("Authorization" to "Bearer tok"))

    /** When each request came, in seconds since the test began. */
    private val at = ArrayList<Long>()

    /** Answers with what [status] gives for the request's number (from 0) and notes when it came. */
    private fun server(status: (Int) -> Int): FakeHttp = FakeHttp {
        val n = synchronized(at) {
            at.add((scheduler.nowMs - start) / 1000)
            at.size - 1
        }
        HttpResponse(status(n))
    }

    /** Answers [statuses] in turn, then 200. */
    private fun answering(vararg statuses: Int): FakeHttp = server { n -> statuses.getOrElse(n) { 200 } }

    private fun queued(dir: File): List<File> = dir.listFiles()!!.filter { it.name.endsWith(".pb") }

    private fun logBatch(text: String) = OtlpEncoding.logsRequest(listOf(TestLog(text)))

    private fun segment(id: String) = RecordingSegment(
        exceptionId = id,
        events = listOf(linkedMapOf("type" to 2, "data" to "AAAA", "timestamp" to 1L)),
        startedAtMs = Rfc3339.parse("2026-01-01T00:00:00Z"),
        endedAtMs = Rfc3339.parse("2026-01-01T00:00:10Z"),
    )

    /** Calls [batch] with its number every 10 seconds for 100 minutes; returns how many there were. */
    private fun everyTenSeconds(batch: (Int) -> Unit): Int {
        var batches = 0
        while (scheduler.nowMs - start < FOR_MS) {
            batch(batches++)
            scheduler.advance(EVERY_MS)
        }
        return batches
    }

    @After
    fun tearDown() {
        TracewayClient.resetForTest()
    }

    // ---- logs and spans, live ---------------------------------------------------------------

    @Test
    fun logsUnderA401AreAskedAgainAfterOneMinuteThenTwoFourEightSixteenThirtyAndThirty() {
        val dir = tmp.newFolder("outbox")
        val http = server { 401 }
        val outbox = Outbox(dir, mapOf("logs" to logs, "traces" to traces), http, scheduler).apply { claim() }
        val exporter = OtlpLogExporter(logs, outbox, http, scheduler)
        val results = ArrayList<CompletableResultCode>()
        val batches = everyTenSeconds { results.add(exporter.export(listOf(TestLog("batch $it")))) }
        assertEquals(ASKED_AT, at)
        assertEquals(600, batches)
        assertTrue("every batch is dropped as a refused one is: its result fails, at once", results.all { it.isDone && !it.isSuccess })
        assertTrue("nothing is written to disk for them", queued(dir).isEmpty())
        assertTrue("and a flush has nothing to wait for", exporter.flush().isDone)
    }

    @Test
    fun spansUnderA401AreAskedAgainAfterOneMinuteThenTwoFourEightSixteenThirtyAndThirty() {
        val http = server { 401 }
        val exporter = OtlpSpanExporter(traces, null, http, scheduler)
        val results = ArrayList<CompletableResultCode>()
        everyTenSeconds { results.add(exporter.export(listOf(testSpan("span $it")))) }
        assertEquals(ASKED_AT, at)
        assertTrue(results.all { it.isDone && !it.isSuccess })
    }

    @Test
    fun aLiveBatchAfterA401A403OrA404IsNotPostedForAMinute() {
        for (status in listOf(401, 403, 404)) {
            val http = FakeHttp { HttpResponse(status) }
            val exporter = OtlpLogExporter(logs, null, http, scheduler)
            exporter.export(listOf(TestLog("refused")))
            scheduler.advance(59_999)
            val during = exporter.export(listOf(TestLog("during the pause")))
            assertEquals("$status: no request during the pause", 1, http.requests.size)
            assertTrue("$status: the batch is dropped at once", during.isDone && !during.isSuccess)
            scheduler.advance(1)
            exporter.export(listOf(TestLog("after the pause")))
            assertEquals("$status: the first batch after the pause is sent", 2, http.requests.size)
            assertEquals(listOf("after the pause"), Otlp.logs(http.requests[1].plain).map { it.body })
        }
    }

    @Test
    fun aLiveBatchThatWaitsForItsNextAttemptGoesWithTheRefusedOne() {
        val dir = tmp.newFolder("outbox")
        val http = answering(503, 401)
        val outbox = Outbox(dir, mapOf("logs" to logs, "traces" to traces), http, scheduler).apply { claim() }
        val exporter = OtlpLogExporter(logs, outbox, http, scheduler)
        val waiting = exporter.export(listOf(TestLog("answered 503, tried again in 200 ms")))
        assertFalse(waiting.isDone)
        val refused = exporter.export(listOf(TestLog("answered 401")))
        assertTrue(refused.isDone && !refused.isSuccess)
        assertTrue("what waited would be refused as well: it is dropped with it", waiting.isDone && !waiting.isSuccess)
        scheduler.advance(5_000)
        assertEquals("and never posted again", 2, at.size)
        assertTrue("nor written to disk", queued(dir).isEmpty())
    }

    @Test
    fun a2xxAfterAPauseEndsTheBackoffForLiveBatches() {
        val http = answering(401, 401, 200, 200, 401, 401)
        val exporter = OtlpLogExporter(logs, null, http, scheduler)
        // 401 at 0 pauses until 60, 401 at 60 until 180, where the server takes the batch.
        repeat(20) {
            exporter.export(listOf(TestLog("batch $it")))
            scheduler.advance(EVERY_MS)
        }
        assertEquals(listOf(0L, 60, 180, 190), at)
        // Refused again at 200: one minute, not four.
        repeat(7) {
            exporter.export(listOf(TestLog("batch ${20 + it}")))
            scheduler.advance(EVERY_MS)
        }
        assertEquals(listOf(0L, 60, 180, 190, 200, 260), at)
    }

    @Test
    fun aProbeAnswered503IsRetriedAsUsualAndKeepsTheBackoffWhereItWas() {
        val http = answering(401, 503, 401)
        val exporter = OtlpLogExporter(logs, null, http, scheduler)
        exporter.export(listOf(TestLog("first")))
        scheduler.advance(60_000)
        // The probe: a 503, tried again 200 ms later as any batch is, then the second refusal: two minutes.
        val probe = exporter.export(listOf(TestLog("probe")))
        assertEquals(2, http.requests.size)
        scheduler.advance(200)
        assertEquals(3, http.requests.size)
        assertTrue(probe.isDone && !probe.isSuccess)
        scheduler.advance(119_999)
        assertFalse(exporter.export(listOf(TestLog("too early"))).isSuccess)
        assertEquals(3, http.requests.size)
        scheduler.advance(1)
        assertTrue(exporter.export(listOf(TestLog("second probe"))).isSuccess)
        assertEquals(4, http.requests.size)
    }

    @Test
    fun aClockSetBackDuringAPauseDoesNotMakeItLongerThan30Minutes() {
        val http = FakeHttp { HttpResponse(401) }
        val exporter = OtlpLogExporter(logs, null, http, scheduler)
        exporter.export(listOf(TestLog("first")))
        // The user sets the date back a day: by the clock, the pause would end a day and a minute from now.
        scheduler.nowMs -= 24 * 3_600_000L
        exporter.export(listOf(TestLog("second")))
        assertEquals(2, http.requests.size)
    }

    @Test
    fun aRefusedLogsEndpointDoesNotPauseTheSpans() {
        val http = FakeHttp { request -> HttpResponse(if (request.url == LOGS_URL) 401 else 200) }
        val logExporter = OtlpLogExporter(logs, null, http, scheduler)
        val spanExporter = OtlpSpanExporter(traces, null, http, scheduler)
        repeat(3) {
            logExporter.export(listOf(TestLog("log $it")))
            assertTrue(spanExporter.export(listOf(testSpan("span $it"))).isSuccess)
        }
        assertEquals(listOf(LOGS_URL, TRACES_URL, TRACES_URL, TRACES_URL), http.requests.map { it.url })
    }

    // ---- what is rejected for itself --------------------------------------------------------

    @Test
    fun a400A413OrA422DropsThatBatchOnlyOnEverySender() {
        for (status in listOf(400, 413, 422)) {
            val http = FakeHttp { HttpResponse(status) }
            val exporter = OtlpLogExporter(logs, null, http, scheduler)
            repeat(2) { assertFalse(exporter.export(listOf(TestLog("log $it"))).isSuccess) }
            assertEquals("$status, live logs", 2, http.requests.size)

            http.clear()
            val dir = tmp.newFolder("outbox-$status")
            val outbox = Outbox(dir, mapOf("logs" to logs, "traces" to traces), http, scheduler).apply { claim() }
            repeat(2) { outbox.add("logs", logBatch("kept $it")) }
            outbox.drain()
            assertEquals("$status, the outbox", 2, http.requests.size)
            assertTrue(queued(dir).isEmpty())

            val metrics = recorder(statuses = listOf(status, status), scheduler = scheduler)
            metrics.recorder.sessionStarted("session-a")
            metrics.recorder.flush()
            metrics.recorder.crash()
            metrics.recorder.flush()
            assertEquals("$status, metrics", 2, metrics.bodies.size)

            http.clear()
            val recordings = RecordingsTransport(RECORDINGS_URL, "tok", http, scheduler)
            repeat(2) { recordings.send(listOf(segment("e$it"))) }
            assertEquals("$status, recordings", 2, http.requests.size)
            assertEquals(2, recordings.failedSegments)
        }
    }

    // ---- the outbox: logs and spans kept on disk --------------------------------------------

    @Test
    fun theOutboxUnderA401AsksAgainAfterEachPauseAndKeepsTheRestOnDisk() {
        val dir = tmp.newFolder("outbox")
        val http = server { 401 }
        val outbox = Outbox(dir, mapOf("logs" to logs, "traces" to traces), http, scheduler).apply { claim() }
        // A batch is written to the outbox and sent from there: one every 10 seconds, and a drain after each.
        everyTenSeconds {
            assertTrue(outbox.add("logs", logBatch("batch $it")))
            outbox.drain()
        }
        assertEquals(ASKED_AT, at)
        assertEquals("what was not posted is still on disk, within the outbox's bounds", Outbox.MAX_BATCHES, queued(dir).size)
    }

    @Test
    fun aRefusedBatchFromDiskIsDeletedTheOthersForThatEndpointStayUntilThePauseIsOver() {
        val dir = tmp.newFolder("outbox")
        val http = FakeHttp { request -> HttpResponse(if (request.url == LOGS_URL) 401 else 200) }
        val outbox = Outbox(dir, mapOf("logs" to logs, "traces" to traces), http, scheduler).apply { claim() }
        outbox.add("logs", logBatch("one"))
        outbox.add("logs", logBatch("two"))
        outbox.add("traces", OtlpEncoding.tracesRequest(listOf(testSpan("a span"))))
        outbox.add("logs", logBatch("three"))
        outbox.drain()
        assertEquals("one log batch is refused, the spans go to their own endpoint", listOf(LOGS_URL, TRACES_URL), http.requests.map { it.url })
        assertEquals(
            "the refused batch is deleted, as before; the two behind it stay on disk",
            listOf("two", "three"),
            queued(dir).sortedBy { it.name.substringBeforeLast(".logs.pb").substringAfterLast('-').toLong() }
                .flatMap { file -> Otlp.logs(file.readBytes()).map { it.body } },
        )
        // The drain the outbox schedules for itself, and one asked for, during the pause.
        scheduler.advance(59_999)
        outbox.drain()
        assertEquals(2, http.requests.size)
        // The token is valid again: the first drain after the pause sends what waited.
        http.handler = { HttpResponse(200) }
        scheduler.advance(1)
        outbox.drain()
        assertEquals(listOf("two", "three"), http.requests.drop(2).flatMap { request -> Otlp.logs(request.plain).map { it.body } })
        assertTrue(queued(dir).isEmpty())
    }

    // ---- metrics ----------------------------------------------------------------------------

    @Test
    fun metricsUnderA401AreAskedAgainAfterOneMinuteThenTwoFourEightSixteenThirtyAndThirty() {
        val r = recorder(
            statuses = List(1000) { 401 },
            scheduler = scheduler,
            onSend = { at.add((scheduler.nowMs - start) / 1000) },
        )
        r.recorder.sessionStarted("session-a")
        everyTenSeconds {
            r.recorder.crash()
            r.recorder.flush()
        }
        assertEquals(ASKED_AT, at)
        assertNull("nothing is kept for later", r.store.get("metricsPending"))
    }

    @Test
    fun aMetricsPayloadAfterA401A403OrA404IsNotPostedForAMinute() {
        for (status in listOf(401, 403, 404)) {
            val r = recorder(statuses = listOf(status, status), scheduler = scheduler)
            r.recorder.sessionStarted("session-a")
            r.recorder.flush()
            scheduler.advance(59_999)
            r.recorder.crash()
            r.recorder.flush()
            assertEquals("$status: no request during the pause", 1, r.bodies.size)
            assertNull("$status: and nothing stored for it", r.store.get("metricsPending"))
            scheduler.advance(1)
            r.recorder.crash()
            r.recorder.flush()
            assertEquals("$status: the first payload after the pause is sent", 2, r.bodies.size)
        }
    }

    @Test
    fun a404IsNotAMetricsUploadThatWorkedTheWaitingPayloadIsNotSentAfterIt() {
        val r = recorder(statuses = listOf(0, 404), scheduler = scheduler)
        r.recorder.sessionStarted("session-a")
        // No answer: the payload stays in the store for its one resend, after the next upload that works.
        r.recorder.flush()
        r.recorder.crash()
        r.recorder.flush()
        assertEquals("the payload that got no answer, the one answered 404, and no resend", 2, r.bodies.size)
        assertEquals("the waiting payload is still in the store", 1, (r.store.get("metricsPending") as List<*>).size)
    }

    @Test
    fun a2xxAfterAPauseEndsTheBackoffForMetrics() {
        val r = recorder(statuses = listOf(401, 401, 200, 401), scheduler = scheduler)
        r.recorder.sessionStarted("session-a")
        fun flush() {
            r.recorder.crash()
            r.recorder.flush()
        }
        flush()
        scheduler.advance(60_000)
        flush()
        scheduler.advance(119_999)
        flush()
        assertEquals("the second refusal pauses for two minutes", 2, r.bodies.size)
        scheduler.advance(1)
        flush()
        flush()
        assertEquals("a 2xx, then a refusal", 4, r.bodies.size)
        scheduler.advance(59_999)
        flush()
        assertEquals("which pauses for one minute again, not four", 4, r.bodies.size)
        scheduler.advance(1)
        flush()
        assertEquals(5, r.bodies.size)
    }

    @Test
    fun aMetricsPayloadOfAnAppThatLeavesDuringAPauseIsStoredAndNotPosted() {
        val r = recorder(statuses = listOf(401), scheduler = scheduler)
        r.recorder.sessionStarted("session-a")
        r.recorder.flush()
        // The app goes to the background, or crashes: the payload is written to the store, where the next start finds it.
        r.recorder.crash()
        r.recorder.flush(final = true)
        assertEquals("no request to the paused endpoint", 1, r.bodies.size)
        assertEquals("the write to the store is as before", 1, (r.store.get("metricsPending") as List<*>).size)
        // After the pause the server takes the next payload, and the stored one is resent after it.
        scheduler.advance(60_000)
        r.recorder.anr()
        r.recorder.flush()
        assertEquals(3, r.bodies.size)
        assertEquals(true, r.decoded.resource(2)["traceway.retry"])
        assertEquals(mapOf("app.crash" to 1.0), Decoded(listOf(r.bodies[2])).sums)
        assertNull(r.store.get("metricsPending"))
    }

    // ---- recordings -------------------------------------------------------------------------

    @Test
    fun recordingsUnderA401AreAskedAgainAfterOneMinuteThenTwoFourEightSixteenThirtyAndThirty() {
        val transport = RecordingsTransport(RECORDINGS_URL, "tok", server { 401 }, scheduler)
        val batches = everyTenSeconds { transport.send(listOf(segment("e$it"))) }
        assertEquals(ASKED_AT, at)
        assertEquals("every segment is counted as a refused one is", batches, transport.failedSegments)
        assertEquals(0, transport.pending)
        assertTrue("and a flush has nothing to send", transport.flushBlocking(0))
    }

    @Test
    fun afterA401A403OrA404WhatWaitsBehindARecordingIsDroppedAndNothingIsPostedForAMinute() {
        for (status in listOf(401, 403, 404)) {
            val io = ManualScheduler(ioInline = false)
            val http = FakeHttp { HttpResponse(status) }
            val transport = RecordingsTransport(RECORDINGS_URL, "tok", http, io)
            repeat(3) { transport.send(listOf(segment("e$it"))) }
            assertEquals(3, transport.pending)
            io.runIo()
            assertEquals("$status: the two behind the refused one are not posted", 1, http.requests.size)
            assertEquals(0, transport.pending)
            assertEquals(3, transport.failedSegments)
            io.advance(59_999)
            transport.send(listOf(segment("during the pause")))
            transport.flush()
            io.runIo()
            assertEquals("$status: no request during the pause", 1, http.requests.size)
            assertEquals(4, transport.failedSegments)
            assertEquals(0, transport.pending)
            io.advance(1)
            transport.send(listOf(segment("after the pause")))
            io.runIo()
            assertEquals("$status: the first segment after the pause is sent", 2, http.requests.size)
        }
    }

    @Test
    fun a2xxAfterAPauseEndsTheBackoffForRecordings() {
        val transport = RecordingsTransport(RECORDINGS_URL, "tok", answering(401, 401, 200, 200, 401, 401), scheduler)
        repeat(27) {
            transport.send(listOf(segment("e$it")))
            scheduler.advance(EVERY_MS)
        }
        assertEquals(listOf(0L, 60, 180, 190, 200, 260), at)
        assertEquals(2, transport.sentSegments)
        assertEquals(25, transport.failedSegments)
    }

    @Test
    fun aRecordingsProbeAnswered503IsRetriedAsUsualAndKeepsTheBackoffWhereItWas() {
        val transport = RecordingsTransport(RECORDINGS_URL, "tok", answering(401, 503, 401), scheduler)
        transport.send(listOf(segment("first")))
        scheduler.advance(60_000)
        // The probe: a 503, tried again 5 seconds later as any batch is, then the second refusal: two minutes.
        transport.send(listOf(segment("probe")))
        scheduler.advance(5_000)
        assertEquals(listOf(0L, 60, 65), at)
        scheduler.advance(119_999)
        transport.send(listOf(segment("too early")))
        assertEquals(3, at.size)
        scheduler.advance(1)
        transport.send(listOf(segment("second probe")))
        assertEquals(listOf(0L, 60, 65, 185), at)
        assertEquals(1, transport.sentSegments)
    }

    @Test
    fun spooledRecordingsBehindARefusedOneStayOnDiskForTheNextStart() {
        val spool = tmp.newFolder("recordings")
        val crashed = RecordingsTransport(RECORDINGS_URL, "tok", FakeHttp { HttpResponse(0) }, ManualScheduler(), spoolDirectory = spool)
        repeat(3) { crashed.send(listOf(segment("e$it"))) }
        assertEquals(3, crashed.spool())

        // The next start, with a token the server refuses: the first clip is refused and removed, as before.
        val refusing = FakeHttp { HttpResponse(401) }
        val second = RecordingsTransport(RECORDINGS_URL, "tok", refusing, ManualScheduler(), spoolDirectory = spool)
        second.loadSpooled()
        assertEquals("the two behind it are not posted", 1, refusing.requests.size)
        assertEquals("and stay in the spool", 2, spool.listFiles()!!.size)
        assertEquals("only the refused clip was given up", 1, second.failedSegments)
        assertEquals("the others wait for the end of the pause as well", 2, second.pending)

        // The start after it, with the token valid again, sends them.
        val accepting = FakeHttp()
        val third = RecordingsTransport(RECORDINGS_URL, "tok", accepting, ManualScheduler(), spoolDirectory = spool)
        third.loadSpooled()
        assertEquals(2, accepting.requests.size)
        assertEquals(2, third.sentSegments)
        assertEquals(0, spool.listFiles()!!.size)
    }

    @Test
    fun spooledRecordingsBehindARefusedOneAreSentByTheSameRunOnceThePauseIsOver() {
        val spool = tmp.newFolder("recordings")
        val crashed = RecordingsTransport(RECORDINGS_URL, "tok", FakeHttp { HttpResponse(0) }, ManualScheduler(), spoolDirectory = spool)
        repeat(3) { crashed.send(listOf(segment("e$it"))) }
        assertEquals(3, crashed.spool())

        val transport = RecordingsTransport(RECORDINGS_URL, "tok", answering(401), scheduler, spoolDirectory = spool)
        transport.loadSpooled()
        scheduler.advance(59_999)
        assertTrue(transport.flushBlocking(0))
        assertEquals("the two behind the refused clip are not posted during the pause", 1, at.size)
        assertEquals(2, spool.listFiles()!!.size)
        scheduler.advance(1)
        assertTrue(transport.flushBlocking(0))
        assertEquals(listOf(0L, 60, 60), at)
        assertEquals(2, transport.sentSegments)
        assertEquals(0, spool.listFiles()!!.size)
    }

    // ---- the client -------------------------------------------------------------------------

    private fun client(
        dir: File,
        http: FakeHttp,
        options: TracewayOptions = TracewayOptions(),
        scheduler: ManualScheduler = this.scheduler,
    ): TracewayClient = TracewayClient.initializeForTest(
        CONNECTION,
        options,
        TracewayTestOverrides(http = http, scheduler = scheduler, stateDirectory = dir, random = { 0.5 }, sdkInt = 34),
    )

    private fun outboxFiles(dir: File): Int = dir.walkTopDown().count { it.isFile && it.name.endsWith(".logs.pb") }

    @Test
    fun theClientsLiveLogsAndItsOutboxPauseTogetherAndItsOtherEndpointsGoOn() {
        val dir = tmp.newFolder("state")
        val http = FakeHttp { request -> HttpResponse(if (request.url == LOGS_URL) 401 else 200) }
        val client = client(dir, http)
        repeat(3) {
            client.log("breadcrumb $it")
            client.captureException(IllegalStateException("error $it"))
            client.recordCount("checkout.done")
            client.flush(2000)
        }
        assertEquals(
            "one request to the logs endpoint, live or from the outbox, then none (to metrics: ${http.to(METRICS_URL).size})",
            1,
            http.to(LOGS_URL).size,
        )
        assertEquals("the metrics endpoint is not paused: a payload with each flush", 3, http.to(METRICS_URL).size)
        scheduler.advance(59_999)
        client.captureException(IllegalStateException("still paused"))
        client.flush(2000)
        assertEquals(1, http.to(LOGS_URL).size)
        scheduler.advance(1)
        client.captureException(IllegalStateException("after the pause"))
        client.flush(2000)
        assertEquals("one request after the pause; refused again, the rest wait two minutes", 2, http.to(LOGS_URL).size)
    }

    /** The exceptions and messages in the outbox under [dir], by their text. */
    private fun issuesOnDisk(dir: File): List<String> = dir.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".logs.pb") }
        .flatMap { Otlp.logs(it.readBytes()) }
        .filter { it.eventName == Events.EXCEPTION || it.eventName == Events.MESSAGE }
        .map { (if (it.attributes["exception.unhandled"] == "true") "crash: " else "") + (it.attributes["exception.message"] ?: it.body) }
        .toList()
        .sorted()

    /** A client whose logs endpoint answered 401 a moment ago, and what its outbox held when the pause began. */
    private fun pausedClient(dir: File, http: FakeHttp): Pair<TracewayClient, List<String>> {
        val client = client(dir, http)
        client.captureException(IllegalStateException("refused"))
        client.flush(2000)
        assertEquals("the logs endpoint is paused", 1, http.to(LOGS_URL).size)
        return client to issuesOnDisk(dir)
    }

    @Test
    fun anExceptionOrAMessageDuringAPauseIsDroppedNotWrittenToTheOutbox() {
        val dir = tmp.newFolder("state")
        val http = FakeHttp { request -> HttpResponse(if (request.url == LOGS_URL) 401 else 200) }
        val (client, before) = pausedClient(dir, http)
        client.captureException(IllegalStateException("an exception during the pause"))
        client.captureMessage("a message during the pause")
        client.flush(2000)
        assertEquals("nothing is written to disk for what is collected during the pause", before, issuesOnDisk(dir))
        assertEquals("nor posted", 1, http.to(LOGS_URL).size)
        // Once the pause is over an exception is written to disk first again, and sent from there.
        scheduler.advance(60_000)
        http.handler = { HttpResponse(200) }
        client.captureException(IllegalStateException("after the pause"))
        client.flush(2000)
        val sent = http.to(LOGS_URL).drop(1).flatMap { Otlp.logs(it.plain) }.mapNotNull { it.attributes["exception.message"] }
        assertTrue("$sent", "after the pause" in sent)
        assertFalse("what the pause dropped is gone: $sent", "an exception during the pause" in sent)
        assertEquals(emptyList<String>(), issuesOnDisk(dir))
    }

    @Test
    fun aCrashDuringAPauseIsStillWrittenToTheOutbox() {
        val dir = tmp.newFolder("state")
        val http = FakeHttp { request -> HttpResponse(if (request.url == LOGS_URL) 401 else 200) }
        val (client, before) = pausedClient(dir, http)
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        assertEquals("the crash is on disk, with what was there", (before + "crash: fatal").sorted(), issuesOnDisk(dir))
        assertEquals("and not posted", 1, http.to(LOGS_URL).size)
    }

    @Test
    fun theClientsMetricsPauseOnTheirOwn() {
        val dir = tmp.newFolder("state")
        val http = FakeHttp { request -> HttpResponse(if (request.url == METRICS_URL) 401 else 200) }
        val client = client(dir, http)
        repeat(3) {
            client.captureException(IllegalStateException("error $it"))
            client.recordCount("checkout.done")
            client.flush(2000)
        }
        assertEquals("one request to the metrics endpoint, then none", 1, http.to(METRICS_URL).size)
        assertTrue("the logs endpoint is not paused", http.to(LOGS_URL).size >= 3)
    }

    @Test
    fun aCrashDuringAPauseIsWrittenToDiskNotPostedAndSentAtTheNextStart() {
        val dir = tmp.newFolder("state")
        val http = FakeHttp { request -> HttpResponse(if (request.url == LOGS_URL) 401 else 200) }
        var client = client(dir, http)
        client.captureException(IllegalStateException("refused"))
        client.flush(2000)
        val before = http.to(LOGS_URL).size
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        client.shutdown(2000)
        assertEquals("the crash is not posted to the paused endpoint", before, http.to(LOGS_URL).size)
        assertTrue("it is on disk", outboxFiles(dir) >= 1)

        // The next start: the server takes the token again.
        http.handler = { HttpResponse(200) }
        http.clear()
        client = client(dir, http)
        client.flush(5000)
        val sent = http.to(LOGS_URL).flatMap { Otlp.logs(it.plain) }
        assertEquals("the crash arrives", 1, sent.count { it.eventName == "exception" && it.attributes["exception.unhandled"] == "true" })
    }

    @Test
    fun aCrashesReplayClipIsSpooledDuringAPauseNotPostedAndSentAtTheNextStart() {
        val dir = tmp.newFolder("state")
        val http = FakeHttp { request -> HttpResponse(if (request.url == RECORDINGS_URL) 401 else 200) }
        val options = TracewayOptions(screenCapture = true)
        val client = client(dir, http, options)
        client.setReplaySource(FakeReplaySource())
        client.captureException(IllegalStateException("its clip is refused"))
        client.flush(2000)
        assertEquals(1, http.to(RECORDINGS_URL).size)
        // Past the five seconds between two clips, well inside the pause.
        scheduler.advance(6_000)
        client.simulateCrash(Thread.currentThread(), IllegalStateException("fatal"))
        TracewayClient.killForTest()
        assertEquals("the crash's clip is not posted to the paused endpoint", 1, http.to(RECORDINGS_URL).size)

        // The next start: the server takes the token again.
        http.handler = { HttpResponse(200) }
        http.clear()
        val next = client(dir, http, options, ManualScheduler(nowMs = scheduler.now() + 1000))
        next.setReplaySource(FakeReplaySource())
        next.flush(2000)
        val clips = http.to(RECORDINGS_URL).flatMap { segmentsOf(it) }
        assertEquals("the crash's clip was written to disk as without a pause, and arrives: $clips", 1, clips.count { it.containsKey("exceptionId") })
    }
}
