package com.tracewayapp.traceway.wireframe

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.Base64
import com.tracewayapp.traceway.TracewayImagePolicy
import java.io.ByteArrayOutputStream
import java.util.WeakHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.max

/**
 * Whether a session's replay image budget has room for a new picture; asked on the main thread. The budget
 * counts a picture when a clip that carries it is taken for upload ([com.tracewayapp.traceway.replay.CollectionBudget]),
 * not when it is encoded here.
 */
internal interface ImageBudget {
    fun hasRoom(): Boolean
}

/**
 * The pictures image views show, recorded into the wireframe as the
 * replay image policy allows (`replay.images`, capped by
 * `TracewayOptions.replayImages`): the bitmap of an `ImageView`'s
 * `BitmapDrawable` (the top bitmap of a layer drawable, as a crossfade
 * shows it) and bitmap backgrounds, never a screenshot of the window, never
 * under a mask.
 *
 * A picture is copied at the size it shows (one pixel per dp, at most
 * [MAX_SIDE_PX] on its longest side, [ALPHA_MAX_SIDE_PX] for one with
 * transparency, never larger than the bitmap) on the
 * main thread, while the capture looks at it: the app's image loader may
 * recycle or reuse its bitmap at any time after, so only that copy goes to
 * the encoder (a recycled bitmap read on another thread aborts the
 * process). The copy is encoded off the main thread: JPEG at quality 0.45,
 * always PNG when it has transparency (JPEG would replay its clear pixels
 * black). One that still
 * takes more than [MAX_BYTES] at half that size is left out, and so is one
 * that cannot be copied (out of memory; a hardware bitmap before API 28).
 * At most [MAX_COPIES_PER_FRAME] copies per frame, none started once the
 * frame's copies took [MAX_COPY_NANOS_PER_FRAME], and [MAX_PENDING_BYTES]
 * of copies waiting for the encoder; past any of them, a picture waits for a
 * later frame. Until it is ready its view
 * shows the `im` placeholder; then it is a style node first in the screen,
 * `.im.p<N>{background:url(data:…) center/cover no-repeat}`, that the view's
 * node names with the classes `im p<N>`. The same bitmap at the same size
 * is one picture however many views show it.
 *
 * At most [maxImages] pictures are kept: past that, those not shown for
 * [LINGER_MS] (whose styles are off the page) make room, else the one shown
 * longest ago (its style leaves the page; shown again, it is a new
 * picture), and a new session starts the set again ([newSession]).
 * Once a session uploaded its [ImageBudget] of pictures, new ones are
 * placeholders. Whether a frame may record pictures
 * is decided when it is captured ([beginCapture]): a picture recorded on
 * Wi-Fi stays in that clip.
 */
internal class WireframeImages(
    private val onReady: () -> Unit,
    private val maxImages: Int = MAX_IMAGES,
    private val encoder: Executor? = null,
    /** The most bytes one encoded picture may take ([MAX_BYTES]; a test lowers it). */
    private val maxBytes: Int = MAX_BYTES,
    /** What a frame's copies are timed with; a test's clock. */
    private val nanos: () -> Long = System::nanoTime,
) {
    class Image(
        val cls: String,
        internal val generation: Int,
        val wPx: Int,
        val hPx: Int,
        /** When it was first seen, on the capture clock: a picture still encoding is not one that lingers. */
        internal val addedMs: Long = 0L,
    ) {
        /** `im <cls>`: the classes of a view showing it. */
        val imageClass = "im $cls"

        /** The rule that shows it, once encoded. */
        @Volatile
        var css: String? = null

        /** Encoding failed or it was too big: a placeholder for good. */
        @Volatile
        var failed = false

        /** The encoded size in bytes, once encoded. */
        @Volatile
        var bytes = 0
        var node: VNode? = null
        var lastShownMs = Long.MIN_VALUE / 2
    }

    /** The policy now: set by the client from the collection settings. */
    @Volatile
    var policy: TracewayImagePolicy = TracewayImagePolicy.OFF

    /** Whether the connection is unmetered, for [TracewayImagePolicy.WIFI]. */
    @Volatile
    var unmetered: () -> Boolean = { false }

    /** The session's image budget; null records pictures without one (tests). */
    @Volatile
    var budget: ImageBudget? = null

    private val bySource = WeakHashMap<Bitmap, ArrayList<Image>>()
    val all = ArrayList<Image>()

    /** Pictures on the screen being captured. */
    val shown = ArrayList<Image>()

    /** Whether the frame being captured may record pictures; see [beginCapture]. */
    var allowed = false
        private set

    /** The capture clock of the frame being captured. */
    private var nowMs = 0L

    /** The number in the class of the next new picture: never reused, so a class always names one picture. */
    private var nextIndex = 0
    private var copiesThisFrame = 0

    /** The main-thread time this frame's copies took so far. */
    private var copyNanosThisFrame = 0L

    /** Bytes of copies waiting for the encoder; decreased on its thread. */
    private val pendingBytes = AtomicLong()

    @Volatile
    private var newSession = false

    @Volatile
    private var executorStarted = false

    private val executor: Executor by lazy {
        executorStarted = true
        encoder ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "TracewayImages").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
    }

    /** A new session: its pictures are recorded again, against its own budget. Any thread; applied at the next frame. */
    fun newSession() {
        newSession = true
    }

    /**
     * Decides, once per frame, whether this frame records pictures: the
     * policy, and the connection for Wi-Fi. [nowMs] is the frame's time on
     * the capture clock. Main thread.
     */
    fun beginCapture(nowMs: Long = System.currentTimeMillis()) {
        this.nowMs = nowMs
        copiesThisFrame = 0
        copyNanosThisFrame = 0L
        if (newSession) {
            newSession = false
            all.clear()
            bySource.clear()
        }
        shown.clear()
        allowed = try {
            when (policy) {
                TracewayImagePolicy.OFF -> false
                TracewayImagePolicy.WIFI -> unmetered()
                TracewayImagePolicy.ALWAYS -> true
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * The picture of [bitmap] shown [wDp] x [hDp], to use in this frame: its
     * class once encoded, null while it is being encoded or when it cannot
     * be recorded. Starts encoding a picture seen for the first time. Main
     * thread, inside a capture that [allowed] pictures.
     */
    fun lookup(bitmap: Bitmap, wDp: Float, hDp: Float): Image? {
        // A box of no size, or of a NaN or infinite one, shows no picture.
        if (!allowed || !(wDp > 0f && wDp < Float.POSITIVE_INFINITY && hDp > 0f && hDp < Float.POSITIVE_INFINITY)) return null
        val generation = try {
            if (bitmap.isRecycled) return null
            bitmap.generationId
        } catch (_: Throwable) {
            return null
        }
        // A picture with transparency is never JPEG (its clear pixels would replay black): PNG, at most 192 px.
        val alpha = try {
            bitmap.hasAlpha()
        } catch (_: Throwable) {
            true
        }
        val maxSide = if (alpha) ALPHA_MAX_SIDE_PX else MAX_SIDE_PX
        val tw = target(wDp, hDp, bitmap.width, bitmap.height, true, maxSide)
        val th = target(wDp, hDp, bitmap.width, bitmap.height, false, maxSide)
        if (tw <= 0 || th <= 0) return null
        val known = bySource.getOrPut(bitmap) { ArrayList(1) }
        var image = known.firstOrNull { it.generation == generation && it.wPx == tw && it.hPx == th }
        if (image == null) {
            // A picture already encoded costs nothing more; a new one is copied and encoded only while the session's
            // budget has room (what it counts is what was uploaded: encoding uses none of it).
            if (budget?.hasRoom() == false) return null
            // Copies are bounded per frame and while the encoder is behind: this picture waits for a later frame.
            val bytes = tw.toLong() * th * 4
            if (copiesThisFrame >= MAX_COPIES_PER_FRAME || copyNanosThisFrame >= MAX_COPY_NANOS_PER_FRAME ||
                pendingBytes.get() + bytes > MAX_PENDING_BYTES
            ) {
                return null
            }
            // Only make room once we can actually start the replacement.
            if (all.size >= maxImages && !evictLingering() && !evictOldest()) return null
            copiesThisFrame++
            image = Image("p${nextIndex++}", generation, tw, th, nowMs)
            all.add(image)
            // A pooled bitmap that now holds another picture is a new one.
            known.removeAll { it.generation != generation }
            known.add(image)
            val t0 = nanos()
            val copy = copyOf(bitmap, tw, th)
            copyNanosThisFrame += nanos() - t0
            if (copy == null) {
                image.failed = true
            } else {
                encode(image, copy, alpha, bytes)
            }
            return null
        }
        if (image.failed || image.css == null) return null
        shown.add(image)
        return image
    }

    /** A side of the copy: the shown size at one pixel per dp, the longest side at most [maxSide], no larger than the bitmap. */
    private fun target(wDp: Float, hDp: Float, bw: Int, bh: Int, width: Boolean, maxSide: Float): Int {
        var w = wDp * SCALE
        var h = hDp * SCALE
        val longest = max(w, h)
        if (longest > maxSide) {
            w *= maxSide / longest
            h *= maxSide / longest
        }
        if (w > bw || h > bh) {
            val f = minOf(bw / w, bh / h)
            w *= f
            h *= f
        }
        // Never more pixels than the bitmap has, float rounding (60.000004) included.
        return max(1, minOf(if (width) bw else bh, ceil((if (width) w else h) - 0.001f).toInt()))
    }

    /**
     * Forgets the pictures not shown for [LINGER_MS] (their styles are no
     * longer on the page), to make room for a new one; false when none
     * lingers. Main thread.
     */
    private fun evictLingering(): Boolean {
        val cutoff = nowMs - LINGER_MS
        val gone = HashSet<Image>()
        for (image in all) {
            if (maxOf(image.lastShownMs, image.addedMs) < cutoff && image !in shown) gone.add(image)
        }
        if (gone.isEmpty()) return false
        all.removeAll(gone)
        for (list in bySource.values) list.removeAll(gone)
        return true
    }

    /**
     * Forgets the picture shown longest ago, to make room for a new one, when
     * none lingers: not one on the screen being captured, nor one still
     * encoding. False when every picture is one of those. Main thread.
     */
    private fun evictOldest(): Boolean {
        var oldest: Image? = null
        for (image in all) {
            if (image in shown || (image.css == null && !image.failed)) continue
            val o = oldest
            if (o == null || maxOf(image.lastShownMs, image.addedMs) < maxOf(o.lastShownMs, o.addedMs)) oldest = image
        }
        val gone = oldest ?: return false
        all.remove(gone)
        for (list in bySource.values) list.remove(gone)
        return true
    }

    /**
     * The app's [source] drawn at [w] x [h] into a bitmap of the SDK's own,
     * on the calling (main) thread; null when it cannot be (out of memory, a
     * hardware bitmap before API 28): the picture is left out, never the app.
     */
    private fun copyOf(source: Bitmap, w: Int, h: Int): Bitmap? = try {
        when {
            source.isRecycled -> null
            Build.VERSION.SDK_INT >= 26 && source.config == Bitmap.Config.HARDWARE ->
                if (Build.VERSION.SDK_INT >= 28) hardwareCopy(source, w, h) else null
            else -> {
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(out).drawBitmap(source, null, Rect(0, 0, w, h), FILTER)
                out
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** A hardware bitmap cannot be drawn into a software canvas: it is drawn into a picture, rendered at [w] x [h]. */
    @androidx.annotation.RequiresApi(28)
    private fun hardwareCopy(source: Bitmap, w: Int, h: Int): Bitmap? {
        val picture = Picture()
        picture.beginRecording(w, h).drawBitmap(source, null, Rect(0, 0, w, h), FILTER)
        picture.endRecording()
        return Bitmap.createBitmap(picture, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Encodes [copy], the SDK's own bitmap, off the main thread, and recycles it. */
    private fun encode(image: Image, copy: Bitmap, alpha: Boolean, bytes: Long) {
        pendingBytes.addAndGet(bytes)
        try {
            executor.execute {
                try {
                    val encoded = encoded(copy, alpha, image.wPx, image.hPx)
                        ?: encoded(copy, alpha, max(1, image.wPx / 2), max(1, image.hPx / 2))
                    if (encoded == null) {
                        image.failed = true
                        return@execute
                    }
                    image.bytes = encoded.second.size
                    val data = Base64.encodeToString(encoded.second, Base64.NO_WRAP)
                    image.css = ".im.${image.cls}{background:url(data:${encoded.first};base64,$data) center/cover no-repeat}"
                    onReady()
                } catch (_: Throwable) {
                    image.failed = true
                } finally {
                    release(copy, bytes)
                }
            }
        } catch (_: Throwable) {
            image.failed = true
            release(copy, bytes)
        }
    }

    private fun release(copy: Bitmap, bytes: Long) {
        pendingBytes.addAndGet(-bytes)
        try {
            copy.recycle()
        } catch (_: Throwable) {
        }
    }

    /**
     * [copy] at [w] x [h], as its MIME type and bytes: PNG when it has
     * transparency, else JPEG; null when it takes more than [maxBytes] or
     * cannot be encoded.
     */
    private fun encoded(copy: Bitmap, alpha: Boolean, w: Int, h: Int): Pair<String, ByteArray>? {
        val scaled = if (copy.width == w && copy.height == h) copy else Bitmap.createScaledBitmap(copy, w, h, true)
        try {
            val png = alpha
            val out = ByteArrayOutputStream(16 * 1024)
            if (!scaled.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, if (png) 100 else JPEG_QUALITY, out)) {
                return null
            }
            if (out.size() > maxBytes) return null
            return (if (png) "image/png" else "image/jpeg") to out.toByteArray()
        } finally {
            if (scaled !== copy) scaled.recycle()
        }
    }

    /** Stops the encoder thread; pictures looked up later are left out. */
    fun dispose() {
        try {
            if (encoder == null && executorStarted) (executor as? java.util.concurrent.ExecutorService)?.shutdown()
        } catch (_: Throwable) {
        }
    }

    companion object {
        /** Pixels per dp of a picture's copy. */
        const val SCALE = 1f
        const val MAX_SIDE_PX = 384f

        /** The longest side of a picture with transparency, always PNG: smaller, as PNG takes more bytes than JPEG. */
        const val ALPHA_MAX_SIDE_PX = 192f
        const val JPEG_QUALITY = 45
        const val MAX_BYTES = 48 * 1024

        /** Pictures kept per capture instance; past it the one shown longest ago makes room. */
        const val MAX_IMAGES = 128

        /** New copies one frame makes at most, so a screen full of new pictures does not hold up the main thread. */
        const val MAX_COPIES_PER_FRAME = 8

        /**
         * The main-thread time one frame's copies may take (half a 60 Hz frame): once they have, the pictures
         * left wait for a later frame. A count alone does not bound it: the copy of a hardware bitmap (what Coil
         * and Glide decode to by default) is drawn by the GPU and read back, which takes as long as the device does.
         */
        const val MAX_COPY_NANOS_PER_FRAME = 8_000_000L

        /** Bytes of copies waiting for the encoder at most (seven of the largest). */
        const val MAX_PENDING_BYTES = 4L * 1024 * 1024

        private val FILTER = Paint(Paint.FILTER_BITMAP_FLAG)

        /** How long a picture's style stays on the page after its view left the screen. */
        const val LINGER_MS = 30_000L

        /**
         * The bitmap [d] shows: a `BitmapDrawable`'s, or the top one in a
         * layer drawable (the new picture of a crossfade). Null for anything
         * else (vectors, shapes, animated images).
         */
        fun bitmapOf(d: Drawable, depth: Int = 0): Bitmap? {
            val leaf = WireframeCapture.unwrap(d) ?: return null
            if (leaf is BitmapDrawable) return leaf.bitmap
            if (leaf is LayerDrawable && leaf !is RippleDrawable && depth < 3) {
                for (i in leaf.numberOfLayers - 1 downTo 0) {
                    val layer = leaf.getDrawable(i) ?: continue
                    bitmapOf(layer, depth + 1)?.let { return it }
                }
            }
            return null
        }
    }
}
