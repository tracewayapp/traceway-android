package com.tracewayapp.fieldmart.app

import com.tracewayapp.fieldmart.LaunchSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TracewayTelemetryTest {
    private fun options(variant: String) = TracewayTelemetry.options(
        LaunchSettings(
            run = "test", variant = variant, scenario = "S6", baseUrl = LaunchSettings.DEFAULT_BASE,
            fixtures = "/fx", token = "test", evidence = false, fps = null, toolkit = "views",
            remote = false, target = "android", campaign = "local",
        ),
    )

    @Test
    fun coreDoesNotCaptureEvenWhenTheSdkDefaultIsOn() {
        assertFalse(options("core").screenCapture)
        assertFalse(options("core-fps2").screenCapture)
    }

    @Test
    fun onlyStreamingVariantsRecordTheWholeSession() {
        val buffer = options("buffer")
        assertTrue(buffer.screenCapture)
        assertFalse(buffer.recordAllSessions)
        for ((variant, images) in mapOf("stream-img" to "always", "stream-noimg" to "off")) {
            val stream = options(variant)
            assertTrue(stream.screenCapture)
            assertTrue(stream.recordAllSessions)
            assertEquals(mapOf("images" to images), stream.collection?.get("replay"))
        }
    }
}
