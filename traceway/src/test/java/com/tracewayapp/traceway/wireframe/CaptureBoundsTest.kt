package com.tracewayapp.traceway.wireframe

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.ref.WeakReference

/**
 * What a capture may hold and how much of the screen one read walks, whatever the app shows: the icon cache does
 * not keep drawables alive, a text node has a longest length, and a read stops at a number of views and Compose
 * nodes (the frame is still made, cut short).
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptureBoundsTest {
    /** An icon with a constant state of its own, as `mutate()` (a tint, an alpha, a color filter) gives each instance. */
    private class TintedIcon(private val state: State) : Drawable() {
        /** [ballast] stands for what a real state holds (a vector's path tree and its render cache). */
        class State(val ballast: ByteArray) : ConstantState() {
            override fun newDrawable(): Drawable = TintedIcon(this)
            override fun getChangingConfigurations(): Int = 0
        }

        private val paint = Paint().apply { color = Color.BLACK }
        override fun getConstantState(): ConstantState = state
        override fun draw(canvas: Canvas) {
            val b = bounds
            canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), b.width() / 4f, paint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun collected(refs: List<WeakReference<*>>): Int {
        repeat(20) {
            System.gc()
            System.runFinalization()
            if (refs.all { it.get() == null }) return refs.size
            Thread.sleep(20)
        }
        return refs.count { it.get() == null }
    }

    @Test
    fun theIconCacheDoesNotKeepDrawableStatesAlive() {
        val glyphs = WireframeGlyphs(onReady = {})
        val states = ArrayList<WeakReference<*>>()
        val count = 400
        val ballast = 64 * 1024
        // A list binds a tinted icon 400 times: the same shape, a new drawable with a state of its own each time.
        for (i in 0 until count) {
            val state = TintedIcon.State(ByteArray(ballast))
            val icon = TintedIcon(state).apply { setBounds(0, 0, 24, 24) }
            assertNotNull(glyphs.lookup(icon, 24, 24, 1f))
            states.add(WeakReference(state))
        }
        assertEquals("one shape, one glyph", 1, glyphs.all.size)
        val freed = collected(states)
        assertTrue("${count - freed} of $count drawable states are still held by the icon cache", count - freed <= 8)
        glyphs.dispose()
    }

    @Test
    fun aTextNodeHasALongestLength() {
        val long = "log line ".repeat(12_000)
        lateinit var text: TextView
        val s = RealScreen.open { a ->
            text = TextView(a).apply { this.text = long }
            FrameLayout(a).apply { addView(text, FrameLayout.LayoutParams(400, 800)) }
        }
        // A console whose 108,000 characters change with every capture, held as the ring of the last frames holds
        // them: each frame has a text node of its own.
        val frames = 40
        var held = 0L
        val seen = java.util.IdentityHashMap<VNode, Boolean>()
        var last: VNode? = null
        for (i in 0 until frames) {
            text.text = "$i $long"
            val screen = s.screen()
            for (n in allNodes(screen)) {
                if (n.isText && seen.put(n, true) == null) held += n.text!!.length
            }
            last = screen
        }
        val longest = allNodes(last!!).filter { it.isText }.maxOf { it.text!!.length }
        assertEquals("the longest text node", WireframeCapture.MAX_TEXT_CHARS, longest)
        assertTrue("the start of the text is kept", texts(last).any { it.startsWith("39 log line") })
        assertTrue("$held characters held by $frames frames", held <= frames.toLong() * WireframeCapture.MAX_TEXT_CHARS)
    }

    @Test
    fun aReadStopsAtThreeThousandComposeNodes() {
        val count = 4000
        val s = RealScreen.open { a ->
            ComposeView(a).recomposingOnTestFrames().apply {
                setContent {
                    MaterialTheme {
                        Box {
                            Text("Catalogue")
                            // Each is a semantics node of its own, as the rows and icons of a very long (non-lazy) list are.
                            repeat(count) { i -> Box(Modifier.size(4.dp).semantics { contentDescription = "item $i" }) }
                        }
                    }
                }
            }
        }
        val screen = s.screen()
        val nodes = allNodes(screen).count()
        assertEquals("views and Compose nodes one read walked", WireframeCapture.MAX_VIEWS, s.capture.lastViewCount)
        assertTrue("the frame is still made, of what was walked", texts(screen).contains("Catalogue"))
        assertTrue("the frame has $nodes nodes", nodes in 2900..WireframeCapture.MAX_VIEWS + 8)
    }
}
