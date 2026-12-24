package com.ohadapps.assistant

import com.ohadapps.assistant.data.ConversationEntity
import com.ohadapps.assistant.data.conversationTitleFrom
import com.ohadapps.assistant.data.dateGroupLabel
import com.ohadapps.assistant.data.groupByDate
import com.ohadapps.assistant.data.matchesSearch
import com.ohadapps.assistant.llm.projectPromptBlock
import com.ohadapps.assistant.safety.FeatureFlags
import com.ohadapps.assistant.voice.cleanForSpeech
import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class StageV1Test {
    private fun ts(daysAgo: Int, hour: Int = 12): Long =
        Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 24, hour, 0, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -daysAgo)
        }.timeInMillis

    @Test fun dateGroups() {
        val now = ts(0, 15)
        assertEquals("היום", dateGroupLabel(ts(0, 9), now))
        assertEquals("אתמול", dateGroupLabel(ts(1), now))
        assertEquals("השבוע", dateGroupLabel(ts(3), now))
        assertEquals("החודש", dateGroupLabel(ts(14), now))
        assertEquals("קודם", dateGroupLabel(ts(60), now))
        val convs = listOf(
            ConversationEntity(id = 1, updatedAt = ts(60)),
            ConversationEntity(id = 2, updatedAt = ts(0)),
            ConversationEntity(id = 3, updatedAt = ts(1)))
        assertEquals(listOf("היום", "אתמול", "קודם"),
            groupByDate(convs, now).map { it.first })
    }

    @Test fun titlesAndSearch() {
        assertEquals("שיחה חדשה", conversationTitleFrom("  "))
        assertEquals("פתח יוטיוב", conversationTitleFrom("  פתח   יוטיוב "))
        assertTrue(conversationTitleFrom("א".repeat(80)).length <= 42)
        assertTrue(matchesSearch("מתכון לפסטה", "בישול", "פסטה"))
        assertTrue(matchesSearch("מתכון", "בישול", "בישול"))
        assertTrue(matchesSearch("מתכון", null, ""))
        assertFalse(matchesSearch("מתכון", "בישול", "רכב"))
    }

    @Test fun featureFlagDefaults() {
        assertTrue(FeatureFlags.defaultFor(FeatureFlags.VOICE_IN))
        assertFalse(FeatureFlags.defaultFor(FeatureFlags.TTS))
        assertFalse(FeatureFlags.defaultFor(FeatureFlags.AUTO_MODEL))
        assertFalse(FeatureFlags.defaultFor(FeatureFlags.CODE_MODE))
        assertFalse(FeatureFlags.defaultFor("unknown_key"))
    }

    @Test fun speechCleaningAndProjectBlock() {
        val clean = cleanForSpeech("**שלום** ראה https://example.com/x\n```code```")
        assertFalse(clean.contains("**"))
        assertFalse(clean.contains("example.com"))
        assertTrue(clean.contains("שלום"))
        assertEquals("", projectPromptBlock("  "))
        assertTrue(projectPromptBlock("ענה קצר").contains("ענה קצר"))
        assertTrue(projectPromptBlock("פרויקט: בישול\nבלי חריף").contains("בישול"))
    }
}
