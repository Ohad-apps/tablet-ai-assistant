package com.ohadapps.assistant

import com.ohadapps.assistant.data.ModelBenchmarkEntity
import com.ohadapps.assistant.llm.ModelRole
import com.ohadapps.assistant.llm.backoffMs
import com.ohadapps.assistant.llm.chooseModel
import com.ohadapps.assistant.llm.modelScore
import com.ohadapps.assistant.llm.parseRetryAfter
import com.ohadapps.assistant.llm.rankModels
import com.ohadapps.assistant.llm.rateLimitWaitMs
import com.ohadapps.assistant.llm.textRoleFor
import org.junit.Assert.*
import org.junit.Test

class Stage4ModelsTest {
    private fun bench(model: String, kind: String, ms: Long, ok: Boolean = true) =
        ModelBenchmarkEntity(model = model, kind = kind, latencyMs = ms, ok = ok)

    @Test fun manualNeverSwitches() {
        val rows = listOf(bench("fast", "text", 100), bench("slow", "text", 9000))
        val c = chooseModel(false, ModelRole.TEXT, "slow", rows)
        assertEquals("slow", c.model); assertFalse(c.auto)
    }
    @Test fun autoPicksFastestReliable() {
        val rows = listOf(
            bench("fast", "text", 500), bench("fast", "text", 700),
            bench("slow", "text", 4000),
            bench("flaky", "text", 200), bench("flaky", "text", 200, ok = false),
            bench("flaky", "text", 200, ok = false),
            bench("vision-only", "vision", 100))
        val c = chooseModel(true, ModelRole.TEXT, "slow", rows)
        assertEquals("fast", c.model); assertTrue(c.auto)
        assertTrue(c.reason.contains("אוטומטי"))
        // excluded (already failed) models are skipped
        val c2 = chooseModel(true, ModelRole.TEXT, "slow", rows, exclude = setOf("fast"))
        assertNotEquals("fast", c2.model)
    }
    @Test fun autoWithoutBenchmarksStaysManualAndSaysSo() {
        val c = chooseModel(true, ModelRole.VISION, "manual-v", emptyList())
        assertEquals("manual-v", c.model)
        assertTrue(c.reason.contains("אין עדיין מדידות"))
    }
    @Test fun scorePenalizesFailures() {
        assertNull(modelScore(emptyList()))
        assertNull(modelScore(listOf(bench("x", "text", 100, ok = false))))
        val reliable = modelScore(listOf(bench("a", "text", 1000)))!!
        val flaky = modelScore(listOf(bench("b", "text", 1000),
            bench("b", "text", 1000, ok = false)))!!
        assertTrue(flaky > reliable)
        assertEquals(listOf("a", "b"),
            rankModels(listOf(bench("b", "text", 1000), bench("b", "text", 1, false),
                bench("a", "text", 1000)), ModelRole.TEXT).map { it.first })
    }
    @Test fun roles() {
        assertEquals(ModelRole.CODE, textRoleFor(true, 999_999))
        assertEquals(ModelRole.LONG, textRoleFor(false, 50_000))
        assertEquals(ModelRole.TEXT, textRoleFor(false, 100))
    }
    @Test fun rateLimitSlidingWindow() {
        val now = 100_000L
        assertEquals(0L, rateLimitWaitMs(now, emptyList(), 40))
        assertEquals(0L, rateLimitWaitMs(now, List(39) { now - 1000 }, 40))
        // 40 in window, oldest 10s ago -> wait ~50s
        val past = listOf(now - 10_000) + List(39) { now - 1000 }
        assertEquals(50_000L, rateLimitWaitMs(now, past, 40))
        // old stamps outside window don't block
        assertEquals(0L, rateLimitWaitMs(now, List(50) { now - 61_000 }, 40))
    }
    @Test fun backoffHonorsRetryAfterAndCaps() {
        assertEquals(5_000L, backoffMs(0, retryAfterSec = 5, jitterMs = 0))
        assertTrue(backoffMs(0, retryAfterSec = 9999, jitterMs = 0) <= 120_000)
        assertEquals(1_000L, backoffMs(0, jitterMs = 0))
        assertEquals(4_000L, backoffMs(2, jitterMs = 0))
        assertTrue(backoffMs(20, jitterMs = 0) <= 30_000)
        assertEquals(7L, parseRetryAfter("7"))
        assertNull(parseRetryAfter("soon"))
        assertNull(parseRetryAfter(null))
    }
}
