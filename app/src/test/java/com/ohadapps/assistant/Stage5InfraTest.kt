package com.ohadapps.assistant

import com.ohadapps.assistant.llm.compactHistory
import com.ohadapps.assistant.safety.FeatureFlags
import org.junit.Assert.*
import org.junit.Test

class Stage5InfraTest {
    @Test fun compactionKeepsRecentVerbatim() {
        val history = (1..40).map { i ->
            Msg(if (i % 2 == 1) "user" else "assistant", "הודעה $i " + "x".repeat(50)) }
        val r = compactHistory(history)
        assertTrue(r.compacted > 0)
        assertEquals(11, r.messages.size) // summary + 10 recent
        assertTrue(r.messages.first().text.contains("סיכום שיחה קודמת"))
        assertEquals(history.last().text, r.messages.last().text)
        assertEquals(history[35].text, r.messages[6].text)
    }
    @Test fun shortHistoryUntouched() {
        val history = listOf(Msg("user", "שלום"), Msg("assistant", "היי"),
            Msg("step", "כלי"))
        val r = compactHistory(history)
        assertEquals(0, r.compacted)
        assertEquals(2, r.messages.size) // step filtered out
    }
    @Test fun hugeMessagesTrimmed() {
        val history = listOf(Msg("user", "א".repeat(30_000)), Msg("user", "קצר"))
        val r = compactHistory(history)
        assertTrue(r.messages.first().text.length < 3_000)
        assertEquals("קצר", r.messages.last().text)
    }
    @Test fun stallAfterThreeIdentical() {
        val d = StallDetector()
        assertFalse(d.record("click_element", "{\"index\":3}", "נכשל"))
        assertFalse(d.record("click_element", "{\"index\":3}", "נכשל"))
        assertTrue(d.record("click_element", "{\"index\":3}", "נכשל"))
        val d2 = StallDetector()
        assertFalse(d2.record("scroll", "{}", "ok"))
        assertFalse(d2.record("scroll", "{}", "ok2")) // different result resets
        assertFalse(d2.record("scroll", "{}", "ok2"))
        assertTrue(d2.record("scroll", "{}", "ok2"))
    }
    @Test fun checkpointRoundTrip() {
        val cp = GoalCheckpoint("צור פתק", listOf("פתח", "כתוב"), listOf("פתח"), 123L)
        val back = GoalCheckpoint.fromJson(cp.toJson())!!
        assertEquals(cp.goal, back.goal)
        assertEquals(cp.plan, back.plan)
        assertEquals(cp.doneSteps, back.doneSteps)
        assertNull(GoalCheckpoint.fromJson("not json"))
        assertNull(GoalCheckpoint.fromJson("{}"))
    }
    @Test fun recipeLearningSafeOnly() {
        val good = recipeFromActions("פתח פתקים וכתוב שלום", listOf(
            RecordedAction("launch", pkg = "com.samsung.android.app.notes"),
            RecordedAction("click_text", "חדש"),
            RecordedAction("type_text", "שלום")))
        assertNotNull(good)
        assertEquals(3, good!!.steps.size)
        // too short
        assertNull(recipeFromActions("פתח יוטיוב", listOf(
            RecordedAction("launch", pkg = "com.google.android.youtube"))))
        // sensitive package refused
        assertNull(recipeFromActions("bank stuff", listOf(
            RecordedAction("launch", pkg = "com.bank.app"),
            RecordedAction("click_text", "login"),
            RecordedAction("type_text", "x"))))
        // no launch -> no recipe
        assertNull(recipeFromActions("x y z", listOf(
            RecordedAction("click_text", "a"),
            RecordedAction("click_text", "b"),
            RecordedAction("click_text", "c"))))
    }
    @Test fun stage5FlagDefaultsOff() {
        assertFalse(FeatureFlags.defaultFor(FeatureFlags.LONG_GOAL))
        assertFalse(FeatureFlags.defaultFor(FeatureFlags.AUTO_RECIPE))
    }
}
