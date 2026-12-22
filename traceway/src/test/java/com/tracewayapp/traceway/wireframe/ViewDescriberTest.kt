package com.tracewayapp.traceway.wireframe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.tracewayapp.traceway.TracewayBoxStyle
import com.tracewayapp.traceway.TracewayImagePolicy
import com.tracewayapp.traceway.TracewayMaskMode
import com.tracewayapp.traceway.TracewayReplay
import com.tracewayapp.traceway.TracewaySpanStyle
import com.tracewayapp.traceway.TracewayTextLayout
import com.tracewayapp.traceway.TracewayViewDescriber
import com.tracewayapp.traceway.tracewayMask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A view that draws a text itself, as React Native's text view does: no `TextView`, a [Layout] it keeps. */
private class DrawnTextView(context: Context, val layout: Layout, val textLeft: Float, val textTop: Float) : View(context) {
    override fun onDraw(canvas: Canvas) {
        canvas.translate(textLeft, textTop)
        layout.draw(canvas)
    }
}

/** A group that draws a text itself and holds children, as React Native's newer text view does. */
private class DrawnTextGroup(context: Context, val layout: Layout) : FrameLayout(context) {
    init {
        setWillNotDraw(false)
    }
}

/** A drawable of an image pipeline: it shows [bitmap], but is no `BitmapDrawable`. */
private class PipelineDrawable(val bitmap: Bitmap?) : Drawable() {
    override fun draw(canvas: Canvas) {
        bitmap?.let { canvas.drawBitmap(it, null, bounds, null) }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** A span of another toolkit: it makes its text bold through the paint, as React Native's style span does. */
private class ToolkitStyleSpan(val weight: Int, val italic: Boolean) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) = updateMeasureState(tp)
    override fun updateMeasureState(tp: TextPaint) {
        tp.typeface = Typeface.create(Typeface.DEFAULT, if (weight >= 600) Typeface.BOLD else Typeface.NORMAL)
    }
}

/** Answers from maps the test fills; counts what it was asked. */
private class FakeDescriber : TracewayViewDescriber {
    val boxes = HashMap<View, TracewayBoxStyle>()
    val bitmaps = HashMap<View, Pair<Bitmap, RectF?>>()
    val masks = HashMap<View, TracewayMaskMode>()
    var failing = false
    var asked = 0

    override fun textLayout(view: View): TracewayTextLayout? {
        asked++
        if (failing) throw IllegalStateException("describer")
        return when (view) {
            is DrawnTextView -> TracewayTextLayout(view.layout, view.textLeft, view.textTop)
            is DrawnTextGroup -> TracewayTextLayout(view.layout, 0f, 0f)
            else -> null
        }
    }

    override fun bitmap(view: ImageView, bounds: RectF): Bitmap? {
        asked++
        if (failing) throw OutOfMemoryError("describer")
        val (bitmap, at) = bitmaps[view] ?: return null
        if (at != null) bounds.set(at)
        return bitmap
    }

    override fun box(view: View): TracewayBoxStyle? {
        asked++
        if (failing) throw IllegalStateException("describer")
        return boxes[view]
    }

    override fun spanStyle(span: Any): TracewaySpanStyle? {
        asked++
        if (failing) throw IllegalStateException("describer")
        return (span as? ToolkitStyleSpan)?.let { TracewaySpanStyle(it.weight, it.italic) }
    }

    override fun mask(view: View): TracewayMaskMode? {
        asked++
        if (failing) throw IllegalStateException("describer")
        return masks[view]
    }
}

/**
 * [TracewayViewDescriber]: what the capture makes of views it cannot read
 * by itself once the app describes them, and that it changes nothing
 * without a describer. The screen is 400 x 800 dp at 1 px per dp.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewDescriberTest {
    private val describer = FakeDescriber()

    @After
    fun tearDown() {
        TracewayReplay.viewDescriber = null
    }

    private fun layoutOf(text: CharSequence, width: Int = 200, size: Float = 16f, color: Int = Color.rgb(20, 30, 40)): StaticLayout {
        val paint = TextPaint().apply {
            textSize = size
            this.color = color
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width).build()
    }

    private fun photo(w: Int = 400, h: Int = 200, color: Int = Color.rgb(200, 40, 40)): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
            setHasAlpha(false)
        }

    private fun column(a: Context, vararg views: View): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        for (v in views) addView(v)
    }

    private fun sized(v: View, w: Int, h: Int): View = v.apply { layoutParams = LinearLayout.LayoutParams(w, h) }

    private fun RealScreen.settled(): VNode {
        screen()
        val deadline = System.currentTimeMillis() + 5000
        while (capture.images.all.any { it.css == null && !it.failed } && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        return screen()
    }

    private fun classes(screen: VNode): List<String> =
        allNodes(screen).mapNotNull { it.attributes["class"] }.filter { it == "im" || it.startsWith("im ") }.toList()

    private fun dump(screen: VNode): String = dumpVNode(screen)

    // ---- text ---------------------------------------------------------------------

    @Test
    fun aTextAViewDrawsItselfIsRecordedAsText() {
        TracewayReplay.viewDescriber = describer
        lateinit var drawn: View
        val s = RealScreen.open { a ->
            drawn = sized(DrawnTextView(a, layoutOf("Order 1042 shipped"), 12f, 8f), 300, 60)
            column(a, sized(View(a), 300, 40), drawn)
        }
        val screen = s.screen()
        val box = withText(screen, "Order 1042 shipped")
        assertNotNull(dump(screen), box)
        // Where the layout is drawn: the view's corner plus the describer's offset.
        val (x, y) = position(screen, box!!)
        val at = IntArray(2)
        drawn.getLocationOnScreen(at)
        assertEquals(at[0] + 12f, x, 0.5f)
        assertEquals(at[1] + 8f, y, 0.5f)
        assertEquals(200f, styleNumber(box, "width"))
        assertEquals(16f, styleNumber(box, "font-size"))
        assertTrue(style(box), style(box).contains("color:#141e28;"))
        assertEquals("t n", box.attributes["class"])
        // It is not an unknown custom drawing any more.
        assertTrue(allNodes(screen).none { it.attributes["class"] == "cp" })
    }

    @Test
    fun aDescribedTextIsMaskedUnderAMaskAndGoneUnderABlank() {
        TracewayReplay.viewDescriber = describer
        lateinit var masked: View
        lateinit var blank: View
        val s = RealScreen.open { a ->
            masked = FrameLayout(a).apply {
                tracewayMask = TracewayMaskMode.blur()
                addView(sized(DrawnTextView(a, layoutOf("4111 1111 1111 1111"), 0f, 0f), 300, 40))
            }
            blank = FrameLayout(a).apply {
                tag = "traceway-blank"
                addView(sized(DrawnTextView(a, layoutOf("secret balance"), 0f, 0f), 300, 40))
            }
            column(a, sized(masked, 300, 40), sized(blank, 300, 40), sized(DrawnTextView(a, layoutOf("visible"), 0f, 0f), 300, 40))
        }
        val texts = texts(s.screen())
        assertTrue(texts.toString(), texts.contains("**** **** **** ****"))
        assertTrue(texts.contains("visible"))
        assertTrue(texts.none { it.contains("4111") || it.contains("secret") })
        // `android:tag="traceway-mask"`, as a React Native testID sets it, masks the same way.
        masked.tracewayMask = null
        masked.tag = "traceway-mask"
        assertTrue(texts(s.screen()).contains("**** **** **** ****"))
    }

    @Test
    fun aGroupThatDrawsATextKeepsItsChildrenAndItsSpans() {
        TracewayReplay.viewDescriber = describer
        val rich = SpannableString("Total due today").apply {
            setSpan(ToolkitStyleSpan(700, true), 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Color.RED), 6, 9, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val s = RealScreen.open { a ->
            column(
                a,
                sized(
                    DrawnTextGroup(a, layoutOf(rich)).apply {
                        addView(TextView(a).apply { text = "inline child" }, FrameLayout.LayoutParams(120, 20).apply { topMargin = 30 })
                    },
                    300, 60,
                ),
            )
        }
        val screen = s.screen()
        assertEquals(listOf("Total", " ", "due", " today", "inline child"), texts(screen))
        val bold = withText(screen, "Total")!!
        assertEquals("span", bold.tag)
        assertTrue(style(bold), style(bold).contains("font-weight:700;"))
        assertTrue(style(bold), style(bold).contains("font-style:italic;"))
        assertFalse(style(withText(screen, " today")!!).contains("font-weight"))
    }

    @Test
    fun aMaskTheDescriberReadsCoversTheViewAndWhatIsInIt() {
        TracewayReplay.viewDescriber = describer
        lateinit var card: FrameLayout
        lateinit var hidden: FrameLayout
        lateinit var number: TextView
        val s = RealScreen.open { a ->
            number = TextView(a).apply { text = "4111 1111" }
            card = FrameLayout(a).apply {
                addView(number)
                addView(sized(DrawnTextView(a, layoutOf("exp 12 27"), 0f, 0f), 200, 30).apply { translationY = 30f })
            }
            hidden = FrameLayout(a).apply { addView(TextView(a).apply { text = "balance 9000" }) }
            column(a, sized(card, 300, 70), sized(hidden, 300, 30), TextView(a).apply { text = "visible" })
        }
        assertTrue(texts(s.screen()).containsAll(listOf("4111 1111", "exp 12 27", "balance 9000", "visible")))
        val at = IntArray(2)
        number.getLocationInWindow(at)
        fun tapText(): String? {
            val path = com.tracewayapp.traceway.interaction.ViewPath.pathAt(s.activity.window.decorView, at[0] + 5f, at[1] + 5f)
            return com.tracewayapp.traceway.interaction.describeTap(path!!)?.text
        }
        assertEquals("4111 1111", tapText())

        // As React Native's nativeID marks a view: nothing is set on the view itself.
        describer.masks[card] = TracewayMaskMode.blur()
        describer.masks[hidden] = TracewayMaskMode.blank()
        val screen = s.screen()
        assertEquals(listOf("**** ****", "*** ** **", "visible"), texts(screen))
        assertTrue(allNodes(screen).any { it.attributes["class"] == "mk" && style(it).contains("width:300px;height:30px;") })
        assertEquals(TracewayMaskMode.blur(), card.tracewayMask)
        // A tap inside it is recorded without its text.
        assertNull(tapText())

        // The marker gone, the next frame shows it again.
        describer.masks.clear()
        assertTrue(texts(s.screen()).contains("4111 1111"))
    }

    // ---- spans --------------------------------------------------------------------

    @Test
    fun aSpanTheDescriberKnowsGivesItsWeightToATextView() {
        val rich = SpannableString("Pay now or later").apply {
            setSpan(ToolkitStyleSpan(800, false), 0, 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val s = RealScreen.open { a -> column(a, TextView(a).apply { text = rich }) }
        // Without a describer the span is unknown: one plain text.
        assertEquals(listOf("Pay now or later"), texts(s.screen()))

        TracewayReplay.viewDescriber = describer
        val screen = s.screen()
        assertEquals(listOf("Pay now", " or later"), texts(screen))
        assertTrue(style(withText(screen, "Pay now")!!).contains("font-weight:800;"))
        assertFalse(style(withText(screen, " or later")!!).contains("font-weight"))
    }

    // ---- pictures -----------------------------------------------------------------

    private fun pipelineImage(a: Context, bitmap: Bitmap, w: Int, h: Int, at: RectF? = null): ImageView = ImageView(a).apply {
        setImageDrawable(PipelineDrawable(bitmap))
        scaleType = ImageView.ScaleType.FIT_XY
        layoutParams = LinearLayout.LayoutParams(w, h)
        describer.bitmaps[this] = bitmap to at
    }

    @Test
    fun aDescribedBitmapIsAPictureWhenThePolicyAllowsIt() {
        TracewayReplay.viewDescriber = describer
        val s = RealScreen.open { a ->
            column(
                a,
                pipelineImage(a, photo(), 200, 100),
                // Cover: the bitmap is drawn wider than the view, centered.
                pipelineImage(a, photo(color = Color.GREEN), 100, 100, RectF(-50f, 0f, 150f, 100f)),
                // An avatar: small, and still a picture, not an icon.
                pipelineImage(a, photo(96, 96, Color.BLUE), 48, 48),
            )
        }
        s.capture.images.policy = TracewayImagePolicy.ALWAYS
        assertEquals("placeholders while the pictures are encoded", listOf("im", "im", "im"), classes(s.screen()))

        val screen = s.settled()
        val pictures = allNodes(screen).filter { (it.attributes["class"] ?: "").startsWith("im p") }.toList()
        assertEquals(listOf("im p0", "im p1", "im p2"), pictures.map { it.attributes["class"] })
        assertTrue(style(pictures[0]), style(pictures[0]).contains("background-size:200px 100px;background-position:0px 0px;"))
        // Sized and offset by where the describer said the whole bitmap lands; the view shows its middle.
        assertTrue(style(pictures[1]), style(pictures[1]).contains("background-size:200px 100px;background-position:-50px 0px;"))
        assertEquals(100f, styleNumber(pictures[1], "width"))
        val styles = screen.children.filter { it.tag == "style" }.mapNotNull { it.attributes["_cssText"] }.filter { it.startsWith(".im.") }
        assertEquals(3, styles.size)
        assertTrue(styles[0], styles[0].startsWith(".im.p0{background:url(data:image/jpeg;base64,"))
        // The same encoder path: one pixel per dp of where it shows.
        assertEquals(listOf(200 to 100, 200 to 100, 48 to 48), s.capture.images.all.map { it.wPx to it.hPx })
    }

    @Test
    fun aDescribedBitmapIsAPlaceholderWhenPicturesMayNotBeRecorded() {
        TracewayReplay.viewDescriber = describer
        lateinit var masked: ImageView
        val s = RealScreen.open { a ->
            masked = pipelineImage(a, photo(color = Color.BLUE), 48, 48)
            column(a, pipelineImage(a, photo(), 200, 100), masked)
        }
        // Off.
        assertEquals(listOf("im", "im"), classes(s.settled()))
        assertTrue("nothing is even copied", s.capture.images.all.isEmpty())
        // Wi-Fi only, on a metered connection.
        s.capture.images.policy = TracewayImagePolicy.WIFI
        s.capture.images.unmetered = { false }
        assertEquals(listOf("im", "im"), classes(s.settled()))
        assertTrue(s.capture.images.all.isEmpty())
        // Allowed, but one is under a mask.
        s.capture.images.policy = TracewayImagePolicy.ALWAYS
        masked.tracewayMask = TracewayMaskMode.blur()
        assertEquals(listOf("im p0", "im"), classes(s.settled()))
        assertEquals(1, s.capture.images.all.size)
    }

    @Test
    fun describedBitmapsKeepToTheSessionsImageBudget() {
        TracewayReplay.viewDescriber = describer
        val s = RealScreen.open { a ->
            column(a, pipelineImage(a, photo(), 200, 100), pipelineImage(a, photo(color = Color.GREEN), 200, 100))
        }
        s.capture.images.policy = TracewayImagePolicy.ALWAYS
        // Room for one new picture, then none: the session uploaded its 4 MiB.
        var room = 1
        s.capture.images.budget = object : ImageBudget {
            override fun hasRoom(): Boolean = room-- > 0
        }
        val shown = classes(s.settled())
        assertEquals(1, shown.count { it.startsWith("im p") })
        assertEquals(1, shown.count { it == "im" })
    }

    @Test
    fun withoutABitmapTheViewIsReadAsBefore() {
        val s = RealScreen.open { a ->
            column(a, ImageView(a).apply {
                setImageDrawable(PipelineDrawable(null))
                layoutParams = LinearLayout.LayoutParams(200, 100)
            })
        }
        s.capture.images.policy = TracewayImagePolicy.ALWAYS
        val before = dump(s.settled())
        TracewayReplay.viewDescriber = describer
        assertEquals(before, dump(s.settled()))
    }

    // ---- boxes --------------------------------------------------------------------

    @Test
    fun aDescribedBoxGivesFillCornersAndBorder() {
        TracewayReplay.viewDescriber = describer
        lateinit var card: View
        lateinit var edges: View
        lateinit var plain: View
        val s = RealScreen.open { a ->
            card = sized(View(a), 200, 80)
            edges = sized(View(a), 200, 40)
            // A background drawable the describer overrides, and one it leaves alone.
            card.background = ColorDrawable(Color.MAGENTA)
            plain = sized(View(a).apply { background = ColorDrawable(Color.CYAN) }, 200, 20)
            column(a, card, edges, plain)
        }
        describer.boxes[card] = TracewayBoxStyle(
            fillColor = Color.rgb(250, 240, 230),
            cornerRadii = floatArrayOf(12f, 12f, 12f, 12f, 12f, 12f, 12f, 12f),
            borderWidths = floatArrayOf(2f, 2f, 2f, 2f),
            borderColors = intArrayOf(Color.BLACK, Color.BLACK, Color.BLACK, Color.BLACK),
        )
        describer.boxes[edges] = TracewayBoxStyle(
            cornerRadii = floatArrayOf(8f, 8f, 8f, 8f, 0f, 0f, 0f, 0f),
            borderWidths = floatArrayOf(0f, 0f, 0f, 3f),
            borderColors = intArrayOf(0, 0, 0, Color.RED),
        )
        val screen = s.screen()
        val styles = styles(screen)
        val cardStyle = styles.single { it.contains(";height:80px;") }
        assertTrue(cardStyle, cardStyle.contains("background-color:#faf0e6;"))
        assertTrue(cardStyle, cardStyle.contains("border-radius:12px;"))
        assertTrue(cardStyle, cardStyle.contains("box-shadow:inset 0 0 0 2px #000000;"))
        assertFalse("the drawable is not read", cardStyle.contains("#ff00ff"))
        val edgeStyle = styles.single { it.contains(";height:40px;") }
        assertTrue(edgeStyle, edgeStyle.contains("border-radius:8px 8px 0px 0px;"))
        assertTrue(edgeStyle, edgeStyle.contains("box-shadow:inset 0 -3px 0 0 #ff0000;"))
        assertFalse(edgeStyle, edgeStyle.contains("background-color"))
        assertTrue(styles.single { it.contains(";height:20px;") }.contains("background-color:#00ffff;"))

        // The describer is asked again every frame: a color the toolkit changed in place is the new one.
        describer.boxes[card] = TracewayBoxStyle(fillColor = Color.rgb(1, 2, 3))
        assertTrue(styles(s.screen()).single { it.contains(";height:80px;") }.contains("background-color:#010203;"))
    }

    @Test
    fun aBoxThatClipsHidesWhatSpillsOutOfIt() {
        lateinit var avatar: FrameLayout
        lateinit var spilling: View
        val s = RealScreen.open { a ->
            spilling = View(a).apply { background = ColorDrawable(Color.BLUE) }
            avatar = FrameLayout(a).apply {
                clipChildren = false
                addView(spilling, FrameLayout.LayoutParams(120, 120))
            }
            // The parent does not clip its children either, as React Native's views do not.
            FrameLayout(a).apply {
                clipChildren = false
                addView(avatar, FrameLayout.LayoutParams(60, 60))
            }
        }
        val before = styles(s.screen())
        assertTrue("nothing clips", before.none { it.contains("overflow:hidden") && it.contains("width:60px") })

        TracewayReplay.viewDescriber = describer
        describer.boxes[avatar] = TracewayBoxStyle(cornerRadii = FloatArray(8) { 30f }, clipsContent = true)
        val screen = s.screen()
        val clip = allNodes(screen).single { style(it).contains("width:60px") && style(it).contains("overflow:hidden") }
        assertTrue(style(clip), style(clip).contains("border-radius:30px;"))
        assertEquals(1, clip.children.size)
        assertTrue(style(clip.children[0]).contains("width:120px"))
    }

    @Test
    fun aClippingBoxRoundsAnImageViewsPicture() {
        TracewayReplay.viewDescriber = describer
        lateinit var image: ImageView
        val s = RealScreen.open { a ->
            image = pipelineImage(a, photo(96, 96, Color.BLUE), 48, 48)
            column(a, image)
        }
        describer.boxes[image] = TracewayBoxStyle(cornerRadii = FloatArray(8) { 24f }, clipsContent = true)
        s.capture.images.policy = TracewayImagePolicy.ALWAYS
        val screen = s.settled()
        val picture = allNodes(screen).single { (it.attributes["class"] ?: "").startsWith("im p") }
        val holder = ancestors(screen, picture).first()
        assertTrue(style(holder), style(holder).contains("overflow:hidden;border-radius:24px;"))
        assertEquals(48f, styleNumber(holder, "width"))
    }

    // ---- without one, and with one that fails ---------------------------------------

    private fun assorted(a: Context): View = column(
        a,
        TextView(a).apply {
            text = SpannableString("Rich text").apply { setSpan(ToolkitStyleSpan(700, false), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        },
        EditText(a).apply { setText("typed") },
        sized(View(a).apply { background = ColorDrawable(Color.YELLOW) }, 120, 30),
        ImageView(a).apply {
            setImageDrawable(PipelineDrawable(null))
            layoutParams = LinearLayout.LayoutParams(100, 100)
        },
        sized(DrawnTextView(a, layoutOf("drawn"), 0f, 0f), 200, 30),
        FrameLayout(a).apply {
            clipChildren = false
            addView(View(a).apply { background = ColorDrawable(Color.GREEN) }, FrameLayout.LayoutParams(500, 10))
        },
    )

    /** The screen as a capture that has seen nothing before reads it: the same node ids every time. */
    private fun RealScreen.fresh(): Pair<String, WireframeCapture> {
        val capture = WireframeCapture(activity)
        now += 100
        val frame = capture.capture(windows(), now, "/test")
        return dump(frame!!.screen!!) to capture
    }

    @Test
    fun aDescriberThatSaysNothingChangesNothing() {
        val s = RealScreen.open { a -> assorted(a) }
        val without = s.fresh().first
        assertTrue(without.contains("Rich text"))
        assertFalse(without.contains("drawn"))

        TracewayReplay.viewDescriber = object : TracewayViewDescriber {}
        assertEquals(without, s.fresh().first)
        TracewayReplay.viewDescriber = describer
        describer.boxes.clear()
        assertNotEquals(without, s.fresh().first)
        TracewayReplay.viewDescriber = null
        assertEquals(without, s.fresh().first)
    }

    @Test
    fun aDescriberThatThrowsLosesItsDetailsOnly() {
        val s = RealScreen.open { a -> assorted(a) }
        val without = s.fresh().first

        TracewayReplay.viewDescriber = describer
        describer.failing = true
        val (failed, capture) = s.fresh()
        assertNull(capture.lastError)
        assertTrue(describer.asked > 0)
        // Every view is still there, read by the recorder's own rules.
        assertEquals(without, failed)

        describer.failing = false
        assertTrue(s.fresh().first.contains("drawn"))
    }

    @Test
    fun aGarbageBoxIsDrawnAsFarAsItMakesSense() {
        TracewayReplay.viewDescriber = describer
        lateinit var odd: View
        val s = RealScreen.open { a ->
            odd = sized(View(a), 100, 50)
            column(a, odd)
        }
        describer.boxes[odd] = TracewayBoxStyle(
            fillColor = Color.WHITE,
            cornerRadii = floatArrayOf(Float.NaN, -4f, Float.POSITIVE_INFINITY),
            borderWidths = floatArrayOf(Float.NaN),
            borderColors = intArrayOf(),
        )
        val style = styles(s.screen()).single { it.contains(";height:50px;") }
        assertTrue(style, style.contains("background-color:#ffffff;"))
        assertFalse(style, style.contains("border-radius"))
        assertFalse(style, style.contains("box-shadow"))
        assertNull(s.capture.lastError)
    }

    @Test
    fun drawnTextCapsVeryLongSpannedAndMaskedTextAtMaxTextChars() {
        TracewayReplay.viewDescriber = describer
        val huge = "a".repeat(WireframeCapture.MAX_TEXT_CHARS + 5_000)
        val rich = SpannableString(huge).apply {
            setSpan(ForegroundColorSpan(Color.RED), 0, 100, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Color.BLUE), WireframeCapture.MAX_TEXT_CHARS, huge.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val s = RealScreen.open { a ->
            column(
                a,
                sized(DrawnTextView(a, layoutOf(rich), 0f, 0f), 300, 60),
                FrameLayout(a).apply {
                    tracewayMask = TracewayMaskMode.blur()
                    addView(sized(DrawnTextView(a, layoutOf(huge), 0f, 0f), 300, 60))
                },
            )
        }
        val screen = s.screen()
        val allTexts = texts(screen)
        val unmaskedLen = allTexts.filter { it.startsWith("a") }.sumOf { it.length }
        val maskedLen = allTexts.filter { it.startsWith("*") }.sumOf { it.length }
        assertEquals(WireframeCapture.MAX_TEXT_CHARS, unmaskedLen)
        assertEquals(WireframeCapture.MAX_TEXT_CHARS, maskedLen)
    }
}
