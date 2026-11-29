package com.tracewayapp.traceway.interaction

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.tracewayapp.traceway.wireframe.RealScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowViewConfiguration
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Duration

/**
 * The callbacks the SDK hands to the Android framework take what the
 * framework passes, nulls included. Kotlin checks every non-null parameter
 * of a public method on entry and throws; in a callback of the app's window
 * that takes the app down. Android passes null where its own annotations say
 * it does not: opening the overflow menu of a platform action bar calls
 * `Window.Callback.onMenuOpened(FEATURE_ACTION_BAR, null)`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp-mdpi")
class FrameworkNullsTest {
    private val tracker = TouchTracker()

    @After
    fun tearDown() {
        tracker.uninstall()
        idle()
    }

    private fun idle(ms: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun find(view: View, match: (View) -> Boolean): View? {
        if (match(view)) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), match)?.let { return it }
        return null
    }

    @Test
    fun theOverflowMenuOfAPlatformActionBarOpensWithTheTrackerInstalled() {
        RealScreen.framesAt60Hz()
        tracker.install(RuntimeEnvironment.getApplication())
        // A phone without a menu key shows the overflow button.
        ShadowViewConfiguration.setHasPermanentMenuKey(false)
        val activity = Robolectric.buildActivity(PlatformActivity::class.java).setup().get()
        repeat(5) { idle() }
        assertTrue("the tracker wraps the window's callback", activity.window.callback is TracewayWindowCallback)
        assertNotNull("the platform action bar", activity.actionBar)
        val overflow = find(activity.window.decorView) { it.javaClass.name.endsWith("OverflowMenuButton") }
        assertNotNull("the action bar's overflow button", overflow)
        // The user taps "⋮": ActionMenuPresenter.showOverflowMenu() tells the window's callback with a null menu.
        overflow!!.performClick()
        repeat(5) { idle() }
        assertEquals("the app was told its overflow menu is opening, as Android tells it: without a menu", "${Window.FEATURE_ACTION_BAR}:null", activity.opened.firstOrNull())
    }

    @Test
    fun everyWindowCallbackIsPassedOnWithTheNullsItCameWith() {
        val seen = ArrayList<String>()
        val delegate = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Window.Callback::class.java)) { _, method, args ->
            seen.add(method.name + "(" + (args ?: emptyArray()).joinToString(",") { it?.toString() ?: "null" } + ")")
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                else -> null
            }
        } as Window.Callback
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val wrapper = TracewayWindowCallback(delegate, tracker, activity.window, WindowState())
        val failed = ArrayList<String>()
        val methods = Window.Callback::class.java.methods.sortedBy { it.name + it.parameterTypes.size }
        for (method in methods) {
            val args = method.parameterTypes.map { type ->
                when (type) {
                    java.lang.Integer.TYPE -> 0
                    java.lang.Boolean.TYPE -> false
                    else -> null
                }
            }.toTypedArray()
            val before = seen.size
            try {
                method.invoke(wrapper, *args)
            } catch (e: InvocationTargetException) {
                failed.add("${method.name}: ${e.targetException}")
                continue
            }
            assertEquals("${method.name} reaches the app's callback once", before + 1, seen.size)
            assertTrue(seen.last(), seen.last().startsWith(method.name + "("))
        }
        assertEquals("callbacks that threw when the framework passed null", emptyList<String>(), failed)
        assertEquals(methods.size, seen.size)
    }

    @Test
    fun aFrameMetricsCallbackWithoutItsWindowIsNotACrash() {
        // FrameMetricsObserver reads its WeakReference to the window twice and checks only the first read: a
        // window collected in between arrives here as null.
        val cls = Class.forName("com.tracewayapp.traceway.metrics.FrameMetricsWatcher")
        val constructor = cls.declaredConstructors.single().apply { isAccessible = true }
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val frames = ArrayList<Any?>()
        val onFrame: (Any?) -> Unit = { frames.add(it) }
        val watcher = constructor.newInstance(activity.window, Handler(Looper.getMainLooper()), 16_666_667L, onFrame)
            as Window.OnFrameMetricsAvailableListener
        val method = Window.OnFrameMetricsAvailableListener::class.java.methods.single { it.name == "onFrameMetricsAvailable" }
        try {
            method.invoke(watcher, null, null, 0)
        } catch (e: InvocationTargetException) {
            throw AssertionError("onFrameMetricsAvailable(null, null, 0) threw ${e.targetException}", e.targetException)
        }
        assertTrue("no frame is counted without its metrics", frames.isEmpty())
    }
}
