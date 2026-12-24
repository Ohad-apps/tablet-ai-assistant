package com.ohadapps.assistant.safety

import android.content.Context

// Feature switches (stage 1.0). Stored in the existing "settings" prefs.
// All switches are wired: voice/TTS, auto-model router, code-mode role,
// long-goal mode and auto recipe learning.
// Telegram, screenshots/vision and "אל תשאל אותי" keep their existing keys.
object FeatureFlags {
    const val VOICE_IN = "flag_voice_in"
    const val TTS = "flag_tts"
    const val AUTO_MODEL = "flag_auto_model"
    const val CODE_MODE = "flag_code_mode"
    const val LONG_GOAL = "flag_long_goal"
    const val AUTO_RECIPE = "flag_auto_recipe"

    val DEFAULTS: Map<String, Boolean> = mapOf(
        VOICE_IN to true,
        TTS to false,
        AUTO_MODEL to false,
        CODE_MODE to false,
        LONG_GOAL to false,
        AUTO_RECIPE to false
    )

    fun defaultFor(key: String): Boolean = DEFAULTS[key] ?: false

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun isOn(ctx: Context, key: String): Boolean =
        prefs(ctx).getBoolean(key, defaultFor(key))

    fun set(ctx: Context, key: String, on: Boolean) =
        prefs(ctx).edit().putBoolean(key, on).apply()

    fun voiceIn(ctx: Context) = isOn(ctx, VOICE_IN)
    fun tts(ctx: Context) = isOn(ctx, TTS)
    fun autoModel(ctx: Context) = isOn(ctx, AUTO_MODEL)
    fun codeMode(ctx: Context) = isOn(ctx, CODE_MODE)
    fun longGoal(ctx: Context) = isOn(ctx, LONG_GOAL)
    fun autoRecipe(ctx: Context) = isOn(ctx, AUTO_RECIPE)
}
