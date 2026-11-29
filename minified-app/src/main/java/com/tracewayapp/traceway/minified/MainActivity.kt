package com.tracewayapp.traceway.minified

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.tracewayapp.traceway.Traceway

/**
 * One of each signal, then everything sent: the CI job checks what reached its collector. And one tap on the
 * overflow button of the platform's action bar: Android then calls the window's callback, which the SDK wraps to see
 * taps, with a null menu (`onMenuOpened(FEATURE_ACTION_BAR, null)`), and the wrapper must pass that on. It used to
 * crash the app there.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // The platform's action bar, not AppCompat's.
        setTheme(android.R.style.Theme_Material_Light_DarkActionBar)
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "Traceway minified check" })
        Traceway.captureMessage("minified check: a log record")
        Traceway.metric("minified.check", 1.0)
        Traceway.captureException(IllegalStateException("minified check: an exception"))
        Thread {
            // flush waits until the SDK has started. An interaction records nothing in the first moments after
            // Traceway.init, while the SDK starts on its own thread, and whether this activity is created before
            // or after that is a race: the span of the check is made once it is over.
            Traceway.flush(20_000)
            Traceway.startInteraction("minified check").end()
            Traceway.flush(20_000)
            Log.i(TAG, "flushed")
        }.start()
        window.decorView.postDelayed({ tapOverflow() }, 1500)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        for (title in listOf("Settings", "Help")) menu.add(title).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    private fun tapOverflow() {
        val overflow = find(window.decorView) { it.javaClass.name.endsWith("OverflowMenuButton") }
        if (overflow == null) {
            Log.e(TAG, "no overflow button in the action bar")
            return
        }
        overflow.performClick()
        // Reached only when the tap did not throw; the menu is showing by then.
        window.decorView.postDelayed({ Log.i(TAG, "overflow menu opened") }, 500)
    }

    private fun find(view: View, match: (View) -> Boolean): View? {
        if (match(view)) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), match)?.let { return it }
        return null
    }

    private companion object {
        const val TAG = "MinifiedCheck"
    }
}
