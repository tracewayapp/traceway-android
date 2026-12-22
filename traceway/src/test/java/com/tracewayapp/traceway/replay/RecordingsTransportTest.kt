package com.tracewayapp.traceway.replay

import com.tracewayapp.traceway.internal.HttpResponse
import com.tracewayapp.traceway.internal.Json
import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.internal.Rfc3339
import com.tracewayapp.traceway.internal.asJsonList
import com.tracewayapp.traceway.internal.asJsonObject
import com.tracewayapp.traceway.otel.FakeHttp
import com.tracewayapp.traceway.otel.SeenRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal fun segmentsOf(request: SeenRequest): List<Map<String, Any?>> =
    Json.parse(request.plain.toString(Charsets.UTF_8)).asJsonObject()!!["segments"].asJsonList()!!
        .map { it.asJsonObject()!! }

class RecordingsTransportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val url = "https://h/api/recordings"
    private val scheduler = ManualScheduler()

    private fun segment(exceptionId: String? = "e1") = RecordingSegment(
        exceptionId = exceptionId,
        events = listOf(linkedMapOf("type" to 2, "data" to "AAAA", "timestamp" to 1L)),
        startedAtMs = Rfc3339.parse("2026-01-01T00:00:00Z"),
        endedAtMs = Rfc3339.parse("2026-01-01T00:00:10Z"),
    )

    @Test
    fun postsGzippedJsonWithTheBearerToken() {
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, scheduler)
        transport.send(listOf(segment()))
        assertTrue(transport.flushBlocking(1000))
        val seen = http.requests.single()
        assertEquals(url, seen.url)
        assertEquals("Bearer tok", seen.headers["Authorization"])
        assertEquals("gzip", seen.headers["Content-Encoding"])
        assertEquals("application/json", seen.headers["Content-Type"])
        val sent = segmentsOf(seen).single()
        assertEquals("e1", sent["exceptionId"])
        assertEquals("2026-01-01T00:00:00.000Z", sent["startedAt"])
        assertEquals("2026-01-01T00:00:10.000Z", sent["endedAt"])
        assertFalse(sent.containsKey("sessionId"))
        assertEquals(1, transport.sentSegments)
    }

    @Test
    fun retriesATransientFailureAndThenDelivers() {
        var calls = 0
        val http = FakeHttp { HttpResponse(if (++calls < 3) 503 else 200) }
        val transport = RecordingsTransport(url, "tok", http, scheduler, retryDelaysMs = listOf(1, 1, 1))
        transport.send(listOf(segment()))
        assertEquals(1, calls)
        scheduler.advance(1)
        scheduler.advance(1)
        assertEquals(3, calls)
        assertEquals(1, transport.sentSegments)
        assertEquals(0, transport.pending)
    }

    @Test
    fun honoursRetryAfter() {
        var calls = 0
        val http = FakeHttp { HttpResponse(if (++calls < 2) 429 else 200, mapOf("retry-after" to "7")) }
        val transport = RecordingsTransport(url, "tok", http, scheduler)
        transport.send(listOf(segment()))
        // Even a lifecycle flush with new segments must respect the server's delay.
        transport.send(listOf(segment("e2")))
        assertTrue(transport.flushBlocking(1000))
        assertEquals(1, calls)
        scheduler.advance(6999)
        assertEquals(1, calls)
        scheduler.advance(1)
        assertEquals(3, calls)
        assertEquals(2, transport.sentSegments)
    }

    @Test
    fun retryAfterOutlastsTheFinalAttemptOfAFailedBatch() {
        var calls = 0
        val http = FakeHttp { if (++calls == 1) HttpResponse(503, mapOf("retry-after" to "7")) else HttpResponse(200) }
        val transport = RecordingsTransport(url, "tok", http, scheduler, retryDelaysMs = emptyList())
        transport.send(listOf(segment()))
        assertEquals(1, transport.failedSegments)
        assertEquals(0, transport.pending)
        transport.send(listOf(segment("e2")))
        assertTrue(transport.flushBlocking(1000))
        scheduler.advance(6999)
        assertEquals(1, calls)
        scheduler.advance(1)
        assertEquals(2, calls)
        assertEquals(1, transport.sentSegments)
        assertEquals(0, transport.pending)
    }

    @Test
    fun anExhaustedRecoveryFileIsDeletedWhileTheNextWaitsForRetryAfter() {
        val spool = tmp.newFolder("recordings")
        val dying = RecordingsTransport(url, "tok", FakeHttp(), scheduler, spoolDirectory = spool)
        dying.keepForSpool = true
        dying.send(listOf(segment()))
        dying.send(listOf(segment("e2")))
        assertEquals(2, dying.spool())

        var calls = 0
        val http = FakeHttp { if (++calls == 1) HttpResponse(429, mapOf("retry-after" to "2")) else HttpResponse(200) }
        val next = RecordingsTransport(url, "tok", http, scheduler, retryDelaysMs = emptyList(), spoolDirectory = spool)
        next.loadSpooled()
        assertTrue(next.flushBlocking(1000))
        assertEquals(1, next.failedSegments)
        assertEquals(1, next.pending)
        assertEquals(1, spool.listFiles()!!.size)
        scheduler.advance(2000)
        assertEquals(1, next.sentSegments)
        assertEquals(listOf("e1", "e2"), http.requests.map { segmentsOf(it).single()["exceptionId"] })
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun aFlushDuringAnUploadRespectsTheRetryAfterInItsResponse() {
        val io = ManualScheduler(ioInline = false)
        val http = FakeHttp { HttpResponse(503, mapOf("retry-after" to "60")) }
        val transport = RecordingsTransport(url, "tok", http, io)
        transport.send(listOf(segment()))
        val flush = transport.flush()
        io.runIo()
        assertTrue(flush.isDone)
        assertEquals(1, http.requests.size)
        io.advance(60_000)
        io.runIo()
        assertEquals(2, http.requests.size)
    }

    @Test
    fun keepsAtMostMaxQueuedBytesWaitingDroppingTheOldest() {
        val io = ManualScheduler(ioInline = false)
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, io, maxQueuedBytes = 10)
        repeat(5) { transport.send(listOf(segment())) }
        assertEquals(2, transport.pending)
        assertEquals(3, transport.failedSegments)
        transport.flush()
        io.runIo()
        assertEquals(2, transport.sentSegments)
    }

    @Test
    fun anInFlightRetryOverTheQueueLimitIsDroppedFromMemoryAndDisk() {
        val spool = tmp.newFolder("recordings")
        lateinit var transport: RecordingsTransport
        var calls = 0
        val http = FakeHttp {
            if (++calls == 1) {
                transport.send(listOf(segment("new")))
                transport.spool()
                HttpResponse(503, mapOf("retry-after" to "2"))
            } else HttpResponse(200)
        }
        transport = RecordingsTransport(url, "tok", http, scheduler, maxQueuedBytes = 10, spoolDirectory = spool)
        transport.send(listOf(segment("a"), segment("b")))
        assertEquals(1, transport.pending)
        assertEquals(2, transport.failedSegments)
        assertEquals(1, spool.listFiles()!!.size)
        scheduler.advance(1999)
        assertEquals(1, calls)
        scheduler.advance(1)
        assertEquals(listOf("a", "b", "new"), http.requests.flatMap(::segmentsOf).map { it["exceptionId"] })
        assertEquals(1, transport.sentSegments)
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun givesUpAfterTheRetryBudgetAndAtOnceOnAPermanentError() {
        var calls = 0
        val failing = RecordingsTransport(url, "tok", FakeHttp { calls++; HttpResponse(500) }, scheduler, retryDelaysMs = listOf(1, 1, 1))
        failing.send(listOf(segment()))
        repeat(5) { scheduler.advance(1) }
        assertEquals(4, calls)
        assertEquals(1, failing.failedSegments)
        assertEquals(0, failing.pending)

        calls = 0
        val rejected = RecordingsTransport(url, "tok", FakeHttp { calls++; HttpResponse(413) }, scheduler)
        rejected.send(listOf(segment()))
        rejected.flushBlocking(1000)
        assertEquals(1, calls)
        assertEquals(1, rejected.failedSegments)
    }

    @Test
    fun discardDropsWhatWaits() {
        val http = FakeHttp { HttpResponse(503) }
        val transport = RecordingsTransport(url, "tok", http, scheduler)
        transport.send(listOf(segment()))
        assertEquals(1, transport.pending)
        transport.discard()
        assertEquals(0, transport.pending)
        scheduler.advance(10_000)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun discardKeepsARetryAfterAlreadyReceived() = checkDiscardDuringBackoff(inFlight = false)

    @Test
    fun discardKeepsARetryAfterFromTheInFlightBatch() = checkDiscardDuringBackoff(inFlight = true)

    private fun checkDiscardDuringBackoff(inFlight: Boolean) {
        lateinit var transport: RecordingsTransport
        var calls = 0
        val http = FakeHttp {
            if (++calls == 1) {
                if (inFlight) transport.discard()
                HttpResponse(503, mapOf("retry-after" to "7"))
            } else {
                HttpResponse(200)
            }
        }
        transport = RecordingsTransport(url, "tok", http, scheduler)
        transport.send(listOf(segment("before")))
        if (!inFlight) transport.discard()
        assertEquals(0, transport.pending)
        transport.send(listOf(segment("after")))
        assertTrue(transport.flushBlocking(1000))
        scheduler.advance(6999)
        assertEquals(1, calls)
        scheduler.advance(1)
        assertEquals(listOf("before", "after"), http.requests.flatMap(::segmentsOf).map { it["exceptionId"] })
        assertEquals(1, transport.sentSegments)
        assertEquals(0, transport.pending)
    }

    @Test
    fun aSpooledQueueIsSentByTheNextStart() {
        val spool = tmp.newFolder("recordings")
        val down = FakeHttp { HttpResponse(0) }
        val crashed = RecordingsTransport(url, "tok", down, scheduler, spoolDirectory = spool)
        crashed.send(listOf(segment("e1")))
        crashed.send(listOf(segment("e2"), segment("e3")))
        assertEquals(2, crashed.spool())
        // Spooling twice writes nothing new.
        assertEquals(0, crashed.spool())
        assertEquals(2, spool.listFiles()!!.size)

        val http = FakeHttp()
        val next = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        next.loadSpooled()
        next.loadSpooled()
        assertTrue(next.flushBlocking(1000))
        assertEquals(listOf(listOf("e1"), listOf("e2", "e3")), http.requests.map { r -> segmentsOf(r).map { it["exceptionId"] } })
        assertEquals(3, next.sentSegments)
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun aCrashClipWaitsForDiskInsteadOfRacingTheNextStart() {
        val spool = tmp.newFolder("recordings")
        val http = FakeHttp()
        val dying = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        dying.keepForSpool = true
        dying.send(listOf(segment("fatal")))
        // A drain can already be scheduled when the crash starts.
        assertTrue(dying.flushBlocking(1000))
        assertTrue("the dying process must not race recovery", http.requests.isEmpty())
        assertEquals(1, dying.spool())

        val next = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        next.loadSpooled()
        assertTrue(next.flushBlocking(1000))
        assertEquals("fatal", segmentsOf(http.requests.single()).single()["exceptionId"])
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun aDrainAlreadyPostingWhenACrashStartsLeavesTheCrashClipForDisk() {
        val spool = tmp.newFolder("recordings")
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        http.handler = {
            if (!transport.keepForSpool) {
                transport.keepForSpool = true
                transport.send(listOf(segment("fatal")))
            }
            HttpResponse(200)
        }
        transport.send(listOf(segment("previous")))
        assertEquals("previous", segmentsOf(http.requests.single()).single()["exceptionId"])
        assertEquals(1, transport.spool())
        // A surviving app or a crash off the main thread can still flush after saving.
        transport.keepForSpool = false
        http.handler = { HttpResponse(200) }
        assertTrue(transport.flushBlocking(1000))
        assertEquals("fatal", segmentsOf(http.requests.last()).single()["exceptionId"])
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun aClipOfAProcessAboutToDieIsSpooledWhileTheEndpointIsPausedAndNotPosted() {
        val spool = tmp.newFolder("recordings")
        val http = FakeHttp { HttpResponse(401) }
        val transport = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        transport.send(listOf(segment("refused")))
        // A crash during the pause: its clip is handed over and spooled, as without a pause.
        transport.keepForSpool = true
        transport.send(listOf(segment("crash")))
        assertEquals(1, transport.spool())
        transport.keepForSpool = false
        assertTrue(transport.flushBlocking(0))
        assertEquals("no request to the paused endpoint", 1, http.requests.size)
        assertEquals("the clip is not given up", 1, transport.failedSegments)
        assertEquals(1, spool.listFiles()!!.size)
        // Without the spool to write to, it is given up like anything handed over during a pause.
        val memoryOnly = RecordingsTransport(url, "tok", http, scheduler)
        memoryOnly.send(listOf(segment("refused")))
        memoryOnly.keepForSpool = true
        memoryOnly.send(listOf(segment("crash")))
        assertEquals(0, memoryOnly.spool())
        memoryOnly.keepForSpool = false
        assertTrue(memoryOnly.flushBlocking(0))
        assertEquals(2, memoryOnly.failedSegments)
        assertEquals(0, memoryOnly.pending)
        assertEquals(2, http.requests.size)

        // The app lived on: once the pause is over the spooled clip goes up, and leaves the spool.
        http.handler = { HttpResponse(200) }
        scheduler.advance(60_000)
        assertTrue(transport.flushBlocking(0))
        assertEquals("crash", segmentsOf(http.requests.last()).single()["exceptionId"])
        assertEquals(0, spool.listFiles()!!.size)
    }

    @Test
    fun aSpooledBatchDeliveredInTheSameRunLeavesTheSpool() {
        val spool = tmp.newFolder("recordings")
        var status = 503
        val http = FakeHttp { HttpResponse(status) }
        val transport = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        transport.send(listOf(segment()))
        assertEquals(1, transport.spool())
        status = 200
        transport.flushBlocking(1000)
        assertEquals(1, transport.sentSegments)
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun oldAndHalfWrittenSpoolFilesAreRemoved() {
        val spool = tmp.newFolder("recordings")
        val old = File(spool, "${scheduler.now() - RecordingsTransport.SPOOL_MAX_AGE_MS - 1}-0-1.json.gz").apply { writeBytes(byteArrayOf(1)) }
        val partial = File(spool, "${scheduler.now()}-1-1.json.gz.tmp").apply { writeBytes(byteArrayOf(1)) }
        val odd = File(spool, "garbage.json.gz").apply { writeBytes(byteArrayOf(1)) }
        val http = FakeHttp()
        RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool).loadSpooled()
        assertFalse(old.exists())
        assertFalse(partial.exists())
        assertFalse(odd.exists())
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun invalidPrivacyTagsCannotBeMistakenForLegacyFiles() {
        val spool = tmp.newFolder("recordings")
        val body = RecordingsTransport.encode(listOf(segment()))
        for ((i, tag) in listOf("private-off", "masked-any", "masked", "unmasked-wifi-extra").withIndex()) {
            File(spool, "${scheduler.now()}-$i-1-$tag.json.gz").writeBytes(body)
        }
        val http = FakeHttp()
        RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool).loadSpooled()
        assertTrue(http.requests.isEmpty())
        assertTrue(spool.listFiles()!!.isEmpty())
    }

    @Test
    fun aDiscardDuringCompressionPreventsTheRequest() {
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, scheduler)
        // Reading the events for JSON is the last expensive step before posting.
        val events = object : AbstractList<Map<String, Any?>>() {
            override val size = 1
            override fun get(index: Int): Map<String, Any?> {
                transport.discard()
                return mapOf("type" to 2, "data" to "earlier input")
            }
        }
        transport.send(listOf(RecordingSegment(events = events, approxBytes = 30)))
        assertTrue(transport.discards > 0)
        assertTrue("the discarded body must not leave the device", http.requests.isEmpty())
    }

    @Test
    fun aCrashCannotSpoolAnUploadDiscardedWhileAwaitingTheServer() {
        val spool = tmp.newFolder("recordings")
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        var saved = -1
        http.handler = {
            // The request is already on the wire, but a crash must not hand it to the next start.
            transport.discard()
            saved = transport.spool()
            HttpResponse(503)
        }
        transport.send(listOf(segment()))
        assertEquals(0, saved)
        assertEquals(0, transport.pending)
    }

    @Test
    fun aDiscardRemovesTheDiskCopyOfAnUploadInProgressImmediately() {
        val spool = tmp.newFolder("recordings")
        val file = File(spool, "${scheduler.now()}-0-1.json.gz")
        file.writeBytes(RecordingsTransport.encode(listOf(segment())))
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        var survived = true
        http.handler = {
            transport.discard()
            survived = file.exists()
            HttpResponse(503)
        }
        transport.loadSpooled()
        assertFalse("a process death before the HTTP response must not bring the file back", survived)
    }

    @Test
    fun whatWasRecordedBeforeADiscardIsNeverQueuedAfterIt() {
        val spool = tmp.newFolder("recordings")
        val left = File(spool, "${scheduler.now()}-0-1.json.gz").apply { writeBytes(byteArrayOf(1)) }
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        // A clip was being assembled when the discard came.
        val before = transport.discards
        transport.discard(unloadedSpool = true)
        transport.send(listOf(segment("assembled before")), ifDiscards = before)
        assertEquals(0, transport.pending)
        // What an earlier run spooled is from before it too, read or not.
        transport.loadSpooled()
        assertFalse(left.exists())
        transport.send(listOf(segment("recorded after")), ifDiscards = transport.discards)
        assertTrue(transport.flushBlocking(1000))
        assertEquals(listOf("recorded after"), http.requests.flatMap { r -> segmentsOf(r).map { it["exceptionId"] } })
    }

    @Test
    fun switchingReplayOffKeepsWhatAnEarlierRunSpooledForLoadSpooledToDecide() {
        val spool = tmp.newFolder("recordings")
        File(spool, "${scheduler.now()}-0-1.json.gz").writeBytes(RecordingsTransport.encode(listOf(segment("spooled"))))
        val http = FakeHttp()
        val transport = RecordingsTransport(url, "tok", http, scheduler, spoolDirectory = spool)
        transport.discard()
        transport.loadSpooled()
        assertTrue(transport.flushBlocking(1000))
        assertEquals(listOf("spooled"), http.requests.flatMap { r -> segmentsOf(r).map { it["exceptionId"] } })
    }

    @Test
    fun stopCancelsPendingRetryTimerAndBlocksFurtherUploads() {
        val http = FakeHttp()
        http.handler = { HttpResponse(429, headers = mapOf("Retry-After" to "2")) }
        val transport = RecordingsTransport(url, "tok", http, scheduler)
        transport.send(listOf(segment("throttled")))
        assertEquals(1, http.requests.size)
        assertEquals(1, scheduler.pendingTimers)

        transport.stop()
        assertEquals(0, scheduler.pendingTimers)
        http.handler = { HttpResponse(200) }
        scheduler.advance(10_000)
        assertTrue(transport.flushBlocking(1000))
        assertEquals("stopped transport must not retry after shutdown", 1, http.requests.size)
    }
}
