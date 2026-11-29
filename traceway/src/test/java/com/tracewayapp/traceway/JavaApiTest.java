package com.tracewayapp.traceway;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.RectF;
import android.view.View;
import android.widget.ImageView;
import java.util.Collections;
import java.util.regex.Pattern;
import org.junit.Test;

/**
 * AND2-8, written in Java so that it compiles only while the Java API stays
 * Java-friendly: options built one at a time, nulls that mean the default,
 * an interaction made current in a try-with-resources.
 */
public class JavaApiTest {
    @Test
    public void optionsAreBuiltOneAtATime() {
        TracewayOptions options = TracewayOptions.builder()
                .token("YOUR_TOKEN")
                .screenCapture(true)
                .attributes(Collections.singletonMap("tier", "gold"))
                .ignoreErrors(Collections.singletonList(Pattern.compile("Declined")))
                .propagateTraceHeaderUrlPatterns(Pattern.compile("^https://api\\."))
                .beforeCapture(captured -> !captured.isMessage())
                .telemetry(TracewayTelemetry.builder().url("https://collector.test").build())
                .version(null)
                .replayImages(null)
                .build();
        assertEquals("YOUR_TOKEN", options.getToken());
        assertEquals(TracewayOptions.DEFAULT_BASE_URL, options.getBaseUrl());
        assertTrue(options.getScreenCapture());
        assertNull(options.getVersion());
        assertEquals(TracewayImagePolicy.ALWAYS, options.getReplayImages());
        assertEquals("https://collector.test", options.getTelemetry().getUrl());

        // The token is the constructor's first parameter, for the shortest start.
        assertEquals(new TracewayOptions("YOUR_TOKEN"), TracewayOptions.builder().token("YOUR_TOKEN").build());
        assertEquals(options.toBuilder().debug(true).build().getToken(), "YOUR_TOKEN");
    }

    @Test
    public void startingWithoutAnApplicationReturnsNullAndCallsDoNothing() {
        assertNull(Traceway.init(null, TracewayOptions.builder().token("t").build()));
        TracewayInteraction checkout = Traceway.startInteraction("checkout");
        try (TracewayScope ignored = checkout.makeCurrent()) {
            Traceway.log("inside");
        }
        checkout.end();
    }

    @Test
    public void replayOnItsOwnIsCalledFromJava() {
        // Not started: no application, and Java nulls where Kotlin has defaults.
        assertFalse(TracewayReplay.start(null, new TracewayReplayOptions("YOUR_TOKEN")));
        assertFalse(TracewayReplay.start(null, new TracewayReplayOptions(null, "https://traceway.test", 5, 150, false, true)));
        assertFalse(TracewayReplay.isRunning());
        TracewayReplay.setSession(null);
        TracewayReplay.apply("stream", 600_000L, true, true, "wifi");
        TracewayReplay.setScreenName(null);
        assertFalse(TracewayReplay.flush(30_000L, null));
        assertFalse(TracewayReplay.flush(30_000L, "exception-id", true));
        assertTrue(TracewayReplay.stats().isEmpty());
        assertTrue(TracewayReplay.deviceAttributes(null).isEmpty());

        TracewayReplay.setTapListener(tap -> assertNull(tap.getSelector()));
        TracewayReplay.setTapListener(null);
        TracewayViewDescriber describer = new TracewayViewDescriber() {
            @Override
            public TracewayTextLayout textLayout(View view) {
                return null;
            }

            @Override
            public Bitmap bitmap(ImageView view, RectF bounds) {
                return null;
            }

            @Override
            public TracewayBoxStyle box(View view) {
                return new TracewayBoxStyle(0xFFFFFFFF, null, new float[] {1f, 1f, 1f, 1f}, new int[] {0, 0, 0, 0}, true);
            }

            @Override
            public TracewaySpanStyle spanStyle(Object span) {
                return new TracewaySpanStyle(700, Boolean.TRUE);
            }

            @Override
            public TracewayMaskMode mask(View view) {
                return TracewayMaskMode.blur();
            }
        };
        TracewayReplay.setViewDescriber(describer);
        assertSame(describer, TracewayReplay.getViewDescriber());
        TracewayReplay.setViewDescriber(null);
        assertEquals(0, new TracewayBoxStyle().getFillColor());
        assertNull(new TracewaySpanStyle().getItalic());
        TracewayReplay.stop();
    }
}
