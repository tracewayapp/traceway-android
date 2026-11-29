package com.tracewayapp.traceway.wireframe

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A group that lists views another group holds, as React Native's modal host lists the views of its dialog. The
 * views are captured once, where they are attached; twice, a replay would add nodes that are already on its page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListedChildrenTest {
    private class ListingHost(context: Context) : ViewGroup(context) {
        var listed: ViewGroup? = null

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {}
        override fun getChildCount(): Int = listed?.childCount ?: 0
        override fun getChildAt(index: Int): View? = listed?.getChildAt(index)
    }

    @Test
    fun aViewListedByAGroupThatDoesNotHoldItIsCapturedOnce() {
        val s = RealScreen.open { a ->
            val dialog = FrameLayout(a).apply {
                addView(TextView(a).apply { text = "Confirm payment" }, FrameLayout.LayoutParams(300, 60))
                addView(TextView(a).apply { text = "Cancel"; elevation = 4f }, FrameLayout.LayoutParams(300, 60))
            }
            val host = ListingHost(a).apply { listed = dialog }
            FrameLayout(a).apply {
                addView(TextView(a).apply { text = "Checkout" }, FrameLayout.LayoutParams(300, 60))
                addView(host, FrameLayout.LayoutParams(400, 400))
                addView(dialog, FrameLayout.LayoutParams(400, 400))
            }
        }
        val seen = texts(s.screen())
        assertEquals("Checkout once", 1, seen.count { it == "Checkout" })
        assertEquals("the listed text once: $seen", 1, seen.count { it == "Confirm payment" })
        assertEquals("the listed, lifted text once: $seen", 1, seen.count { it == "Cancel" })
    }
}
