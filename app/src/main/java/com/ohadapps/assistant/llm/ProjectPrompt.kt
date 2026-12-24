package com.ohadapps.assistant.llm

import android.content.Context

// Pure: system-prompt block for the active project's standing instructions.
fun projectPromptBlock(instructions: String): String {
    val t = instructions.trim()
    if (t.isBlank()) return ""
    return " הנחיות קבועות לפרויקט הנוכחי (חובה לעקוב אחריהן בכל תשובה בשיחה זו): " +
        t.replace("\n", "; ") + "."
}

fun activeProjectPromptBlock(ctx: Context): String = projectPromptBlock(
    ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        .getString("active_project_instructions", "") ?: "")
