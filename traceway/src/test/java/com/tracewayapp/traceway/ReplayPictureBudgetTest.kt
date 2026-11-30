package com.tracewayapp.traceway

import android.graphics.Bitmap
import android.util.Base64
import com.tracewayapp.traceway.internal.ManualScheduler
import com.tracewayapp.traceway.otel.FakeHttp
import com.tracewayapp.traceway.replay.CollectionBudget
import com.tracewayapp.traceway.replay.segmentsOf
import com.tracewayapp.traceway.wireframe.FakeSource
import com.tracewayapp.traceway.wireframe.ImageBudget
import com.tracewayapp.traceway.wireframe.ManualMainThread
import com.tracewayapp.traceway.wireframe.VNode
import com.tracewayapp.traceway.wireframe.WireframeFrame
import com.tracewayapp.traceway.wireframe.WireframeImages
import com.tracewayapp.traceway.wireframe.WireframeRecorder
import com.tracewayapp.traceway.wireframe.screenNodeId
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.util.Random
import java.util.concurrent.Executor

/**
 * The session's 4 MiB of replay pictures count the pictures that leave the device: a picture is counted when a
 * segment that carries it is taken for upload, once, and not when it is encoded. The client runs on a manual
 * clock against a fake server; the pictures are real (noise, encoded as JPEG on the test's thread) and reach
 * the recorder in frames built the way a capture builds them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReplayPictureBudgetTest {
    private val scheduler = ManualScheduler()
    private val http = FakeHttp()
    private val noise = Random(20261130)
    private val recordingsUrl = "https://traceway.test/api/recordings"
    private val always = mapOf("replay" to mapOf("images" to "always"))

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

    @After
    fun tearDown() {
        TracewayClient.resetForTest()
    }

    private fun start(options: TracewayOptions): TracewayClient = TracewayClient.initializeForTest(
        "tok@https://traceway.test",
        options,
        TracewayTestOverrides(logExporter = logs, http = http, scheduler = scheduler, random = { 0.5 }),
    )

    /**
     * What the screen shows, for [client]'s recorder: pictures looked up as a capture looks them up, encoded
     * on this thread, and frames with a style node for each picture recorded and a box that names it.
     */
    private inner class Gallery(client: TracewayClient) {
        val recorder = WireframeRecorder(50, 5, FakeSource(), ManualMainThread(scheduler), scheduler::now)
        private val images = WireframeImages(onReady = {}, encoder = Executor { it.run() }, nanos = { 0L })
        private var nextId = 1000

        init {
            images.policy = TracewayImagePolicy.ALWAYS
            // The client gives its own recorder's pictures this budget when it installs it (TracewayClient.instrument).
            images.budget = TracewayClient::class.java.getDeclaredField("imageBudget").apply { isAccessible = true }.get(client) as ImageBudget
            client.setReplaySource(recorder)
        }

        /** A screen of [count] pictures never shown before; for each, the picture recorded or null for a placeholder. */
        fun show(count: Int): List<WireframeImages.Image?> {
            val bitmaps = List(count) { photo() }
            // The frame that first sees a picture starts encoding it; the next one shows it.
            images.beginCapture(scheduler.now())
            for (bitmap in bitmaps) images.lookup(bitmap, SIDE.toFloat(), SIDE.toFloat())
            images.beginCapture(scheduler.now())
            val shown = bitmaps.map { images.lookup(it, SIDE.toFloat(), SIDE.toFloat()) }
            val styles = ArrayList<VNode>()
            val boxes = ArrayList<VNode>()
            for (image in shown) {
                if (image != null) {
                    image.lastShownMs = scheduler.now()
                    val style = VNode.element(nextId++, "style", mapOf("_cssText" to image.css!!), emptyList())
                    image.node = style
                    styles.add(style)
                }
                boxes.add(VNode.element(nextId++, "div", mapOf("class" to (image?.imageClass ?: "im")), emptyList()))
            }
            val screen = VNode.element(screenNodeId, "div", mapOf("id" to "tw"), styles + boxes)
            recorder.push(WireframeFrame(screen, 400f, 800f, scheduler.now(), "/gallery"))
            return shown
        }

        private fun photo(): Bitmap {
            val pixels = IntArray(SIDE * SIDE) { noise.nextInt() or 0xFF000000.toInt() }
            return Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
                setHasAlpha(false)
            }
        }
    }

    private fun segments(from: Int = 0): List<Map<String, Any?>> = http.to(recordingsUrl).drop(from).flatMap { segmentsOf(it) }

    private fun styles(value: Any?, out: MutableList<String>) {
        when (value) {
            is Map<*, *> -> for ((k, v) in value) if (k == "_cssText" && v is String) out.add(v) else styles(v, out)
            is List<*> -> for (v in value) styles(v, out)
        }
    }

    /** The pictures [segment] carries: the encoded bytes of each, by its class. */
    private fun picturesIn(segment: Map<String, Any?>): Map<String, Int> {
        val css = ArrayList<String>()
        styles(segment["events"], css)
        return css.mapNotNull { PICTURE.find(it) }.associate { it.groupValues[1] to Base64.decode(it.groupValues[2], Base64.DEFAULT).size }
    }

    private fun LogRecordData.attr(key: String): Any? {
        var found: Any? = null
        attributes.forEach { k, v -> if (k.key == key) found = v }
        return found
    }

    /** `traceway.replay.image_bytes` of the session, as its latest record reports it. */
    private fun reportedImageBytes(client: TracewayClient): Long {
        client.flush(2000)
        return logs.all.last { it.attr("session.id") == client.currentSessionId && it.attr("traceway.replay.image_bytes") != null }
            .attr("traceway.replay.image_bytes") as Long
    }

    @Test
    fun picturesABufferingSessionNeverUploadedDoNotUseItsPictureBudget() {
        val client = start(TracewayOptions(screenCapture = true, collection = always))
        val gallery = Gallery(client)
        // The user scrolls through more than 4 MiB of pictures, eight to a screen. Nothing is uploaded: the session buffers.
        val one = gallery.show(1).single()!!.bytes
        val screens = (5L * 1024 * 1024 / one / 8).toInt() + 1
        assertTrue("$screens screens of 8 pictures of about $one bytes", screens * 8L * one > CollectionBudget.DEFAULT_MAX_IMAGE_BYTES)
        repeat(screens) {
            scheduler.advance(5_000)
            gallery.show(8)
        }
        assertEquals("nothing left the device", emptyList<Any>(), http.to(recordingsUrl))
        // Then a screen with two pictures, and two minutes later an error.
        scheduler.advance(5_000)
        gallery.show(2)
        scheduler.advance(120_000)
        client.captureException(IllegalStateException("after the gallery"))
        val reported = reportedImageBytes(client)

        val clip = segments().single()
        val carried = picturesIn(clip)
        assertEquals(
            "the error's clip carries the two pictures on screen, and the session counts what it carried",
            "pictures in the clip: 2, image_bytes beyond what the clip carried: 0",
            "pictures in the clip: ${carried.size}, image_bytes beyond what the clip carried: ${reported - carried.values.sum()}",
        )
    }

    @Test
    fun aStreamingSessionCountsEachPictureItUploadsOnceUpToFourMebibytes() {
        // A short frame ring, so a segment is cut every 1.6 s.
        val client = start(TracewayOptions(screenCapture = true, recordAllSessions = true, fps = 5, maxBufferFrames = 10, collection = always))
        val gallery = Gallery(client)
        val max = CollectionBudget.DEFAULT_MAX_IMAGE_BYTES
        val carried = LinkedHashMap<String, Int>()
        var seen = 0
        var leftOut = 0
        var screens = 0
        // A new picture every two seconds, each in the segment cut after it, until three in a row were left out.
        while (leftOut < 3) {
            assertTrue("the picture budget is used up within $screens screens", ++screens < 2000)
            val picture = gallery.show(1).single()
            scheduler.advance(2_000)
            client.markActivity()
            for (segment in segments(from = seen)) carried.putAll(picturesIn(segment))
            seen = http.to(recordingsUrl).size
            if (picture != null && picture.cls in carried) leftOut = 0 else leftOut++
        }
        val reported = reportedImageBytes(client)
        assertEquals("each picture a segment carried, once", carried.values.sum().toLong(), reported)
        assertTrue("never past the 4 MiB: $reported", reported <= max)
        assertTrue("and used up to the last picture that fits: $reported", reported > max - WireframeImages.MAX_BYTES)
        assertEquals("every screen before the budget was used up went up with its picture", screens - 3, carried.size)
    }

    private companion object {
        /** A picture's side, in px and in dp: noise of this size encodes to well under [WireframeImages.MAX_BYTES]. */
        const val SIDE = 128
        val PICTURE = Regex("""^\.im\.(p\d+)\{background:url\(data:image/[a-z]+;base64,([A-Za-z0-9+/=]+)\)""")
    }
}
