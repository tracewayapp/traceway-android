package com.tracewayapp.traceway.minified

import android.annotation.TargetApi
import android.app.Application
import android.os.Build
import android.os.StrictMode
import android.util.Log
import com.tracewayapp.traceway.Traceway
import com.tracewayapp.traceway.TracewayOptions
import java.util.concurrent.Executor

class MinifiedApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // The strictest debug setup an app can have, reporting instead of killing: the CI job fails on any report.
        if (Build.VERSION.SDK_INT >= 28) watchStrictMode()
        Traceway.init(
            this,
            TracewayOptions(
                token = "minified-check",
                baseUrl = BuildConfig.COLLECTOR_URL,
                version = "minified-check",
                environment = "ci",
                // The SDK's own problems in logcat, where the CI job looks for them.
                debug = true,
                remoteConfig = false,
                // Everything is sent as it happens, not kept for an error.
                recordAllSessions = true,
                exportDelayMs = 200,
            ),
        )
        // What an app does right after it: recorded on this thread before the SDK's start thread has run.
        Traceway.setAttribute("check", "minified")
        Traceway.log("minified check: logged right after init")
        // Only the SDK's calls here are held to the thread policy: what Android reads on the main thread while it
        // starts the activity is not the SDK's. The listener stays, since a violation is reported after the call
        // it timed.
        if (Build.VERSION.SDK_INT >= 28) stopWatchingThisThread()
    }

    /**
     * Every thread violation of the main thread (disk reads and writes, network, slow calls) from here on, and
     * every socket the process opens without a traffic stats tag, as a logcat line of this app's tag.
     */
    @TargetApi(28)
    private fun watchStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder().detectAll()
                .penaltyListener(DIRECT) { v -> Log.e(TAG, "StrictMode violation on the thread of Traceway.init: ${v.javaClass.name}", v) }
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder().detectUntaggedSockets()
                .penaltyListener(DIRECT) { v -> Log.e(TAG, "StrictMode violation: ${v.javaClass.name}", v) }
                .build(),
        )
    }

    @TargetApi(28)
    private fun stopWatchingThisThread() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder().permitAll()
                .penaltyListener(DIRECT) { v -> Log.e(TAG, "StrictMode violation on the thread of Traceway.init: ${v.javaClass.name}", v) }
                .build(),
        )
    }

    private companion object {
        const val TAG = "MinifiedCheck"
        val DIRECT = Executor { it.run() }
    }
}
