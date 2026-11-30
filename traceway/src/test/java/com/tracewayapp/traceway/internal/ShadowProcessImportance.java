package com.tracewayapp.traceway.internal;

import android.app.ActivityManager;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivityManager;

/**
 * What Android says about the importance of this process, set by a test: Robolectric's own
 * `getMyMemoryState` leaves the foreground importance a new `RunningAppProcessInfo` has.
 */
@Implements(ActivityManager.class)
public class ShadowProcessImportance extends ShadowActivityManager {
    /** The importance the next read gets. */
    public static volatile int importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;

    /** Makes the read throw. */
    public static volatile boolean failing = false;

    public static void reset() {
        importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
        failing = false;
    }

    @Implementation
    protected static void getMyMemoryState(ActivityManager.RunningAppProcessInfo info) {
        if (failing) throw new SecurityException("no memory state for this caller");
        info.importance = importance;
    }
}
