package com.tracewayapp.traceway.internal

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Which process is the app's main one: the one its manifest names, which is its package unless `android:process` says otherwise. */
@RunWith(RobolectricTestRunner::class)
class ProcessNameTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val declared = app.applicationInfo.processName

    @After
    fun tearDown() {
        ProcessName.override = null
        app.applicationInfo.processName = declared
    }

    @Test
    fun theProcessNamedAfterThePackageIsTheMainOne() {
        ProcessName.override = app.packageName
        assertTrue(ProcessName.isMain(app))
        assertEquals("traceway_v2", ProcessName.stateDirectoryName(app, "traceway_v2"))
        ProcessName.override = "${app.packageName}:sync"
        assertFalse(ProcessName.isMain(app))
        assertEquals("traceway_v2-sync", ProcessName.stateDirectoryName(app, "traceway_v2"))
    }

    @Test
    fun anAppWhoseManifestNamesItsProcessHasThatOneAsItsMainProcess() {
        // <application android:process="com.example.core">: every component runs there, and none in a process
        // named after the package.
        app.applicationInfo.processName = "com.example.core"
        ProcessName.override = "com.example.core"
        assertTrue("the process the manifest names for the application", ProcessName.isMain(app))
        assertEquals("traceway_v2", ProcessName.stateDirectoryName(app, "traceway_v2"))
        ProcessName.override = "com.example.core:sync"
        assertFalse(ProcessName.isMain(app))
        assertEquals("traceway_v2-sync", ProcessName.stateDirectoryName(app, "traceway_v2"))
        // A component with a process of its own in such an app.
        ProcessName.override = app.packageName
        assertFalse("not the application's process", ProcessName.isMain(app))
    }

    @Test
    fun aColonProcessOfTheApplicationIsItsMainProcess() {
        // <application android:process=":app">.
        app.applicationInfo.processName = "${app.packageName}:app"
        ProcessName.override = "${app.packageName}:app"
        assertTrue(ProcessName.isMain(app))
        assertEquals("traceway_v2", ProcessName.stateDirectoryName(app, "traceway_v2"))
    }
}
