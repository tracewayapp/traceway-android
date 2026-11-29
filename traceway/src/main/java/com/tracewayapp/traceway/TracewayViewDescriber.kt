package com.tracewayapp.traceway

import android.graphics.Bitmap
import android.graphics.RectF
import android.text.Layout
import android.view.View
import android.widget.ImageView

/**
 * Tells the wireframe recording what the views of another UI toolkit show,
 * where the recorder cannot read it from the view itself: React Native
 * draws its text, backgrounds and images through classes of its own. Set
 * one on [TracewayReplay.viewDescriber]; the recorder of a client started
 * with [Traceway.init] uses it too.
 *
 * Every method is called on the main thread while a frame is captured, at
 * most 5 times a second, for the views named below ([mask] also when a tap
 * is recorded); keep them cheap. A null answer leaves the view to the
 * recorder's own rules, and a method that throws loses that one detail of
 * that one view. What a describer returns is recorded under the same rules
 * as everything else: masks ([tracewayMask], `traceway-mask`,
 * `traceway-blank`, [mask]) hide it, pictures follow the image policy and
 * the image budgets.
 */
interface TracewayViewDescriber {
    /**
     * The text [view] draws itself from a [Layout], for a view that is not
     * a `TextView`. Asked for every such view.
     */
    fun textLayout(view: View): TracewayTextLayout? = null

    /**
     * The bitmap [view] shows, when its drawable is not a `BitmapDrawable`
     * the recorder reads itself (an image pipeline's own drawable). [bounds]
     * is where the whole bitmap lands in the view, in pixels of the view,
     * before the view clips it: it holds the drawable's bounds, and the
     * describer changes it when the bitmap is scaled or cropped inside them.
     * The recorder copies the bitmap during this capture and keeps no
     * reference to it.
     */
    fun bitmap(view: ImageView, bounds: RectF): Bitmap? = null

    /**
     * What [view] paints behind its content, in place of its background
     * drawable, and whether it clips its content. Asked for every view.
     */
    fun box(view: View): TracewayBoxStyle? = null

    /**
     * The weight and slant a text span gives its text, for a span that is
     * not one of Android's own (`StyleSpan`, `ForegroundColorSpan`, ...).
     */
    fun spanStyle(span: Any): TracewaySpanStyle? = null

    /**
     * The mask the toolkit puts on [view] by a marker of its own (React
     * Native's `nativeID`), for a view without [tracewayMask] and without
     * a `traceway-mask` or `traceway-blank` tag. It covers the view and
     * everything inside it, in recordings and in tap records.
     */
    fun mask(view: View): TracewayMaskMode? = null
}

/**
 * A text a view draws itself: its [layout], and where the layout's top-left
 * corner is in the view ([left], [top], pixels).
 */
class TracewayTextLayout(val layout: Layout, val left: Float, val top: Float)

/**
 * What a view paints behind its content. Lengths are pixels, colors ARGB.
 *
 * - [fillColor]: the background color; 0 for none.
 * - [cornerRadii]: eight values, the x and y radius of the top-left,
 *   top-right, bottom-right and bottom-left corner, as
 *   `GradientDrawable.setCornerRadii` takes them; null for square corners.
 * - [borderWidths] and [borderColors]: four values each, for the left, top,
 *   right and bottom edge; null for no border. Borders are drawn inside the
 *   view's bounds.
 * - [clipsContent]: the view clips its children (and an image view its
 *   picture) to its bounds and corners, as CSS `overflow: hidden` does.
 */
class TracewayBoxStyle @JvmOverloads constructor(
    val fillColor: Int = 0,
    val cornerRadii: FloatArray? = null,
    val borderWidths: FloatArray? = null,
    val borderColors: IntArray? = null,
    val clipsContent: Boolean = false,
)

/**
 * What a text span changes: [weight] is the font weight it sets (100 to
 * 900; 0 leaves the text's own), [italic] whether it slants the text (null
 * leaves the text's own).
 */
class TracewaySpanStyle @JvmOverloads constructor(val weight: Int = 0, val italic: Boolean? = null)

/** The one describer of the process, read by every wireframe capture at the start of a frame. */
internal object TracewayViewDescribers {
    @Volatile
    @JvmField
    var current: TracewayViewDescriber? = null
}
