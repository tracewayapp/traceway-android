package com.tracewayapp.fieldmart.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class PrngTest {
    private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    /** Against an independent JavaScript implementation of 02-APP-SPEC.md §3.4 (prng-selfref.json, made with Node). */
    @Test
    fun matchesJavaScriptReference() {
        val ref = Json.parseToJsonElement(resource("prng-selfref.json")).jsonObject
        val p = Prng(Prng.BASE_SEED)
        for (v in ref["first10Seed20261128"]!!.jsonArray) assertEquals(v.jsonPrimitiveDouble(), p.next(), 0.0)
        for ((k, s) in ref["symbols"]!!.jsonObject) {
            val o = s.jsonObject
            val t = SymbolTicker(k.toInt(), o["startCents"]!!.jsonPrimitiveLong())
            for ((i, c) in o["ticks"]!!.jsonArray.withIndex()) assertEquals("symbol $k tick $i", c.jsonPrimitiveLong(), t.tick())
        }
    }

    /**
     * Against the campaign's reference ticks (fixtures/reference/ticks.json, 02-APP-SPEC.md §3.4): skipped until the
     * shared files are there. Accepts `{ "<symbol index>": { "startCents", "ticks": [...] } }`, under a top-level
     * `symbols` key or not, with ticks as cents or as `{ "n", "cents" }`.
     */
    @Test
    fun matchesCampaignReference() {
        val shared = System.getProperty("fm.shared") ?: ""
        val file = listOf(System.getProperty("fm.ticks"), "$shared/reference/ticks.json", "$shared/fixtures/reference/ticks.json")
            .filterNotNull().map(::File).firstOrNull { it.isFile }
        assumeTrue("no reference ticks.json yet", file != null)
        val root = Json.parseToJsonElement(file!!.readText()).jsonObject
        // Shared version 2: {"symbols": [{"k", "symbol", "startCents", "ticks": [...]}]}; also an object keyed by index.
        val entries: List<Pair<String, JsonElement>> = when (val sy = root["symbols"]) {
            is JsonArray -> sy.map { e -> ((e as JsonObject)["k"]!!.jsonPrimitiveLong().toString()) to e }
            is JsonObject -> sy.entries.map { it.key to it.value }
            else -> root.entries.map { it.key to it.value }
        }
        var checked = 0
        for ((k, s) in entries) {
            val index = k.toIntOrNull() ?: (s as? JsonObject)?.get("index")?.jsonPrimitiveLong()?.toInt() ?: continue
            val o = s as? JsonObject ?: continue
            val start = (o["startCents"] ?: o["start"])!!.jsonPrimitiveLong()
            val t = SymbolTicker(index, start)
            for ((i, c) in (o["ticks"] as JsonArray).withIndex()) {
                val expected = if (c is JsonObject) (c["cents"] ?: c["c"])!!.jsonPrimitiveLong() else c.jsonPrimitiveLong()
                assertEquals("symbol $index tick $i", expected, t.tick())
                checked++
            }
        }
        assertTrue("reference had no ticks", checked > 0)
    }

    @Test
    fun clockMovesSelectedEveryTickAndThirtyOthers() {
        val clock = MarketClock(LongArray(300) { 10000L + it }, selected = 0)
        clock.advanceTo(0)
        assertEquals(30, clock.changed.size)
        clock.advanceTo(9)
        assertEquals(10, clock.n)
        assertEquals(10, clock.symbols[0].ticks)
        // Symbols 30..59 are the second group: one tick each so far.
        assertEquals(1, clock.symbols[45].ticks)
        assertEquals("123.45", MarketClock.price(12345))
        assertEquals("0.05", MarketClock.price(5))
        assertEquals("+1.00%", MarketClock.changePercent(10100, 10000))
        assertEquals("-0.50%", MarketClock.changePercent(9950, 10000))
    }

    private fun JsonElement.jsonPrimitiveDouble() = (this as JsonPrimitive).double
    private fun JsonElement.jsonPrimitiveLong() = (this as JsonPrimitive).long
}

class JourneyParserTest {
    private val journey = Journey.parse(javaClass.classLoader!!.getResource("journey-sample.json")!!.readText())

    @Test
    fun readsTheSpecShape() {
        assertEquals(1, journey.version)
        assertEquals(412, journey.viewportWidth)
        val s = journey.scenario("S5")
        assertEquals("S5-checkout", s.id)
        assertEquals(90000, s.durationMs)
        assertEquals(11, s.steps.size)
        assertEquals(listOf("s5-form-empty", "s5-name-typed"), s.checkpoints.map { it.name })
        val typed = s.steps[4]
        assertEquals("type", typed.action)
        assertEquals(13 * 120L, typed.ownDurationMs())
        assertEquals(listOf("fm-checkout-name"), s.steps[5].masked)
        assertEquals(0.05 to 0.5, s.steps[8].from)
        assertEquals("Norway", s.steps[7].value)
        assertEquals(emptyList<String>(), validate(s))
    }

    @Test
    fun reportsWhatItCannotPlay() {
        val problems = validate(journey.scenario("S9-bad"))
        assertTrue(problems.joinToString("\n"), problems.any { it.contains("unknown action 'teleport'") })
        assertTrue(problems.any { it.contains("before the previous step") })
        assertTrue(problems.any { it.contains("is not fm-<screen>-<element>") })
        assertTrue(problems.any { it.contains("after durationMs") })
    }

    @Test
    fun typingStopsWhenTheFieldOrTheAppLosesFocus() {
        val pkg = "com.tracewayapp.fieldmart"
        val target = TextTarget(pkg, "fm-checkout-name")
        assertTrue(target.matches(pkg, "$pkg:id/fm_checkout_name"))
        assertFalse(target.matches(pkg, "$pkg:id/fm_checkout_email"))
        assertFalse(target.matches(pkg, null))
        assertFalse(target.matches(null, null))
        val search = TextTarget(pkg, "fm-search-field")
        assertTrue(search.matches(pkg, "fm-search-field"))
        assertFalse(search.matches("com.android.launcher3", "fm-search-field"))
        assertFalse(TextTarget(pkg, null).matches("com.android.launcher3", null))
    }

    @Test
    fun composeTypingNeedsTheFocusedTagWhenTheHostHasNoResourceName() {
        val pkg = "com.tracewayapp.fieldmart"
        val search = TextTarget(pkg, "fm-search-field")
        assertTrue(search.hasFocus(pkg, null) { it == "fm-search-field" })
        assertTrue(search.hasFocus(null, null) { it == "fm-search-field" })
        assertFalse(search.hasFocus(pkg, null) { it == "fm-checkout-name" })
        assertFalse(search.hasFocus(null, null) { false })
        assertFalse(search.hasFocus("com.android.launcher3", null) { error("different app") })
        assertFalse(search.hasFocus(pkg, "fm-checkout-name") { error("different field") })
        assertTrue(search.hasFocus(pkg, "fm-search-field") { error("already matched") })
    }

    @Test
    fun aKeyboardSuggestionCanBrieflyTakeFocusBetweenLetters() {
        val pkg = "com.tracewayapp.fieldmart"
        val search = TextTarget(pkg, "fm-search-field")
        val button = TextTarget.Focus("keyboard", "keyboard:id/suggestions_strip_voice_key", inputMethod = true)
        val editor = TextTarget.Focus(pkg, "fm-search-field")
        val sequence = listOf(button, button, editor).iterator()
        var pauses = 0
        assertTrue(search.awaitFocus(sequence::next, { pauses++ }) { error("named editor") })
        assertEquals(2, pauses)
        assertFalse(search.awaitFocus({ button }, { pauses++ }) { error("still on the keyboard") })
        assertEquals(8, pauses)
    }

    @Test
    fun aChangeOfFocusAfterTheKeyboardStillStopsTyping() {
        val pkg = "com.tracewayapp.fieldmart"
        val search = TextTarget(pkg, "fm-search-field")
        val button = TextTarget.Focus("keyboard", null, inputMethod = true)
        for (next in listOf(TextTarget.Focus("launcher", null), TextTarget.Focus(pkg, "fm-checkout-name"))) {
            val sequence = listOf(button, next).iterator()
            assertFalse(search.awaitFocus(sequence::next, {}) { error("wrong app or field") })
            assertFalse(sequence.hasNext())
            assertFalse(search.awaitFocus({ next }, { error("must stop immediately") }) { true })
        }
        assertFalse(TextTarget(pkg, null).awaitFocus({ button }, { error("no named target") }) { true })
    }

    @Test
    fun cardAtTheKeyboardEdgeStillNeedsAReveal() {
        val card = "fm-checkout-card"
        val row = setOf("fm-checkout-expiry", "fm-checkout-cvv")
        val group = row + card
        assertFalse(revealComplete(card) { it == card })
        for (missing in group) assertFalse(revealComplete(card) { it != missing })
        assertTrue(revealComplete(card) { it in group })
        assertTrue(revealComplete("fm-checkout-cardname") { it == "fm-checkout-cardname" })
    }

    @Test
    fun resourcePatternsMatchViewsAndCompose() {
        val p = Regex(resourcePattern("fm-home-product-17"))
        assertTrue(p.matches("com.tracewayapp.fieldmart:id/fm_home_product_17"))
        assertTrue(p.matches("fm-home-product-17"))
        assertTrue(!p.matches("com.tracewayapp.fieldmart:id/fm_home_product_170"))
        assertTrue(!p.matches("fm-home-product-1"))
    }

    @Test
    fun productOptionsAreAboveTheExpandedDescriptionAndReviews() {
        for (target in listOf("fm-product-size-2", "fm-product-colour-5", "fm-product-qty-plus")) {
            assertEquals(-1, productOptionHint(target) { it == "fm-product-readmore" })
            assertEquals(-1, productOptionHint(target) { it == "fm-product-reviews-title" })
            assertEquals(null, productOptionHint(target) { it == "fm-product-gallery" })
        }
        assertEquals(null, productOptionHint("fm-product-helpful-r17-0") { true })
        assertEquals(null, productOptionHint("fm-home-product-17") { true })
    }

    @Test
    fun pinnedWeekHeadingDoesNotHideThatTheFeedHasScrolledPastTheTarget() {
        val seen = listOf(5006, 5007, 5008, 5000)
        assertEquals(-2, numberedHint("fm-feed-row-", 5004, seen))
        assertEquals(5, numberedHint("fm-feed-row-", 5013, seen))
        assertEquals(null, numberedHint("fm-feed-row-", 5000, seen))
        assertEquals(null, numberedHint("fm-feed-row-", 5007, seen))
        assertEquals(null, numberedHint("fm-home-product-", 5004, seen))
        assertEquals(null, numberedHint("fm-feed-row-", 5004, emptyList()))
    }

    @Test
    fun failedGestureIsAttributedToTheOriginalStepEvenAfterACheckpoint() {
        val tap = Step(13, Json.parseToJsonElement("""{"do":"tap","id":"fm-product-size-2","t":17300}""").jsonObject)
        val checkpoint = Step(16, Json.parseToJsonElement("""{"do":"checkpoint","name":"s2-options"}""").jsonObject)
        val log = StepLog()
        log.record(tap, 18000, 5, "started")
        log.record(checkpoint, 21000, 0, "checkpoint")
        assertTrue(!log.hasFailures)
        log.fail(tap, "not revealed in time")
        val steps = log.toJson()
        assertTrue(log.hasFailures)
        assertEquals(JsonPrimitive(false), steps[0].jsonObject["ok"])
        assertEquals(JsonPrimitive("not revealed in time"), steps[0].jsonObject["detail"])
        assertEquals(JsonPrimitive(5), steps[0].jsonObject["lateMs"])
        assertEquals(JsonPrimitive(true), steps[1].jsonObject["ok"])
        assertEquals(JsonPrimitive("s2-options"), steps[1].jsonObject["name"])
    }

    @Test
    fun failureBeforeTheStepIsLoggedStillInvalidatesTheRun() {
        val wait = Step(0, Json.parseToJsonElement("""{"do":"waitFor","id":"fm-home-grid"}""").jsonObject)
        val log = StepLog()
        log.fail(wait, "not found")
        log.record(wait, 1000, 0, "waitFor")
        assertTrue(log.hasFailures)
        assertEquals(JsonPrimitive(false), log.toJson().single().jsonObject["ok"])
        assertEquals(JsonPrimitive("not found"), log.toJson().single().jsonObject["detail"])
    }
}

/**
 * The dry run of the driver's journey parser on the campaign's `shared/journey.json` (skipped until the shared files
 * are there): every scenario parses, validates, and is printed as the timeline the driver will play
 * (core/build/journey-dry-run.txt).
 */
class JourneyDryRunTest {
    @Test
    fun campaignJourneyPlays() {
        val file = File(System.getProperty("fm.shared") ?: "", "journey.json")
        assumeTrue("no shared/journey.json yet", file.isFile)
        val journey = Journey.parse(file.readText())
        val report = StringBuilder()
        val problems = ArrayList<String>()
        for ((id, s) in journey.scenarios) {
            report.append(describe(s))
            for (p in validate(s)) {
                report.append("  ! ").append(p).append('\n')
                problems += "$id: $p"
            }
        }
        report.append("${journey.scenarios.size} scenarios, ${journey.scenarios.values.sumOf { it.checkpoints.size }} checkpoints\n")
        File("build").mkdirs()
        File("build/journey-dry-run.txt").writeText(report.toString())
        assertTrue(journey.scenarios.isNotEmpty())
        assertEquals(problems.joinToString("\n"), 0, problems.size)
    }
}
