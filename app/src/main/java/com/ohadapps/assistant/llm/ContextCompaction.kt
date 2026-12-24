package com.ohadapps.assistant.llm

import com.ohadapps.assistant.Msg

// ---- Stage 5: context compaction (pure, unit-tested) ----
// Long histories: older turns collapse into one local summary message,
// recent turns stay verbatim. No extra model call, nothing invented beyond
// quoting the user's own earlier requests and the assistant's conclusions.

data class CompactionResult(val messages: List<Msg>, val compacted: Int)

fun compactHistory(history: List<Msg>,
                   maxMessages: Int = 24,
                   maxChars: Int = 24_000,
                   keepRecent: Int = 10): CompactionResult {
    val turns = history.filter { it.role == "user" || it.role == "assistant" }
    val totalChars = turns.sumOf { it.text.length }
    if (turns.size <= maxMessages && totalChars <= maxChars)
        return CompactionResult(turns, 0)
    if (turns.size <= keepRecent) {
        // Few but huge messages: trim each old one, keep the last verbatim.
        val trimmed = turns.mapIndexed { i, m ->
            if (i == turns.lastIndex || m.text.length <= 2_000) m
            else m.copy(text = m.text.take(2_000) + "…[קוצץ]")
        }
        return CompactionResult(trimmed, turns.size - 1)
    }
    val old = turns.dropLast(keepRecent)
    val recent = turns.takeLast(keepRecent)
    val summary = buildString {
        append("סיכום שיחה קודמת (${old.size} הודעות כווצו מקומית):")
        for (m in old) {
            val who = if (m.role == "user") "משתמש" else "עוזר"
            val line = m.text.replace(Regex("\\s+"), " ").trim().take(160)
            if (line.isNotBlank()) append("\n• $who: $line")
        }
    }.take(4_000)
    return CompactionResult(listOf(Msg("user", summary)) + recent, old.size)
}
