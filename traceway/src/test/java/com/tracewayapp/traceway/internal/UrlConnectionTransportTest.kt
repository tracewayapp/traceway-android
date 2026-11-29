package com.tracewayapp.traceway.internal

import android.net.TrafficStats
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/** The SDK's own HTTP transport, against a local server. */
@RunWith(RobolectricTestRunner::class)
class UrlConnectionTransportTest {
    /** "TW" and 1: the traffic stats tag of the SDK's sockets. */
    private val statsTag = 0x54570001

    /** Posts to a local server and returns the response's status and the thread's stats tag as each connection was opened. */
    private fun post(): Pair<Int, List<Int>> {
        val server = MockWebServer()
        // Whatever asks is answered: nothing is queued for one request only.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(200)
        }
        server.start()
        val tags = ArrayList<Int>()
        val selector = ProxySelector.getDefault()
        // The connection asks for its proxy on the thread that opens the socket, just before it does.
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> {
                tags.add(TrafficStats.getThreadStatsTag())
                return listOf(Proxy.NO_PROXY)
            }

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
        })
        try {
            val response = UrlConnectionTransport.post(server.url("/api/otel/v1/logs").toString(), emptyMap(), byteArrayOf(1, 2, 3), 5000)
            return response.status to tags
        } finally {
            ProxySelector.setDefault(selector)
            server.shutdown()
        }
    }

    @Test
    fun theSocketOfAnUploadIsTaggedAndTheTagClearedAfter() {
        // An untagged socket is a StrictMode violation (VmPolicy.detectUntaggedSockets, part of detectAll): with
        // penaltyDeath it ends the app.
        assertEquals("no tag on this thread before", -1, TrafficStats.getThreadStatsTag())
        val (status, tags) = post()
        assertEquals(200, status)
        assertTrue("the connection was opened", tags.isNotEmpty())
        assertEquals("the thread's tag as the socket was opened", listOf(statsTag), tags.distinct())
        assertEquals("cleared once the request is over", -1, TrafficStats.getThreadStatsTag())
    }

    @Test
    fun aTagTheCallerSetIsLeftAlone() {
        TrafficStats.setThreadStatsTag(42)
        try {
            val (status, tags) = post()
            assertEquals(200, status)
            assertEquals(listOf(42), tags.distinct())
            assertEquals(42, TrafficStats.getThreadStatsTag())
        } finally {
            TrafficStats.clearThreadStatsTag()
        }
    }
}
