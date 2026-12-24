package com.ohadapps.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

// ---- Stage 5: long-goal mode, stall detection, checkpoints, recipe learning ----

// Same tool + same args + same result N times in a row = stalled. Pure.
class StallDetector(private val limit: Int = 3) {
    private var lastKey: String? = null
    private var count = 0
    // Returns true when this call completes a stall streak.
    fun record(tool: String, argsJson: String, result: String): Boolean {
        val key = tool + "|" + argsJson + "|" + result.take(300)
        count = if (key == lastKey) count + 1 else 1
        lastKey = key
        return count >= limit
    }
    fun reset() { lastKey = null; count = 0 }
}

// Checkpoint that survives process death (prefs). Goal + plan + stage.
data class GoalCheckpoint(val goal: String, val plan: List<String>,
                          val doneSteps: List<String>, val savedAt: Long) {
    fun toJson(): String = JSONObject()
        .put("goal", goal).put("plan", JSONArray(plan))
        .put("done", JSONArray(doneSteps)).put("at", savedAt).toString()
    companion object {
        fun fromJson(s: String): GoalCheckpoint? = runCatching {
            val o = JSONObject(s)
            fun arr(k: String): List<String> {
                val a = o.optJSONArray(k) ?: JSONArray()
                return (0 until a.length()).map { a.optString(it) }
            }
            GoalCheckpoint(o.optString("goal"), arr("plan"), arr("done"),
                o.optLong("at")).takeIf { it.goal.isNotBlank() }
        }.getOrNull()
    }
}

object Checkpoints {
    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun save(ctx: Context, cp: GoalCheckpoint) =
        prefs(ctx).edit().putString("goal_checkpoint", cp.toJson()).apply()
    fun load(ctx: Context): GoalCheckpoint? =
        prefs(ctx).getString("goal_checkpoint", null)?.let { GoalCheckpoint.fromJson(it) }
    fun clear(ctx: Context) =
        prefs(ctx).edit().remove("goal_checkpoint").apply()
}

// One executed action, recorded for recipe learning. Visible text only —
// never indices, pixels or sensitive targets.
data class RecordedAction(val kind: String, val text: String = "",
                          val pkg: String = "")

// Build a safe local recipe from a verified successful run, or null when the
// run is not recipe-shaped (too short/long, no launch, sensitive text).
// Pure except isSafeRecipe (also pure). Unit-tested.
fun recipeFromActions(goal: String, actions: List<RecordedAction>): Recipe? {
    val launch = actions.firstOrNull { it.kind == "launch" && it.pkg.isNotBlank() }
        ?: return null
    val steps = mutableListOf<JSONObject>()
    for (a in actions) {
        when (a.kind) {
            "launch" -> if (steps.isEmpty())
                steps.add(JSONObject().put("action", "launch"))
            "click_text" -> if (a.text.isNotBlank())
                steps.add(JSONObject().put("action", "click_text").put("text", a.text.take(60)))
            "type_text" -> if (a.text.isNotBlank())
                steps.add(JSONObject().put("action", "type_text").put("text", a.text.take(200)))
            "scroll" -> steps.add(JSONObject().put("action", "scroll")
                .put("direction", if (a.text == "up") "up" else "down"))
            "back" -> steps.add(JSONObject().put("action", "back"))
            "home" -> steps.add(JSONObject().put("action", "home"))
        }
        if (steps.size > 8) return null
    }
    if (steps.size < 3) return null
    val name = goal.trim().replace(Regex("\\s+"), " ").take(40)
    if (name.isBlank()) return null
    val recipe = Recipe(name, listOf(goal.trim()), launch.pkg, steps)
    return recipe.takeIf { isSafeRecipe(it) }
}

// Pending learned recipe awaiting the user's tap in Settings (when the
// auto-save switch is off). Stored as JSON in prefs; no sensitive content
// (recipeFromActions + isSafeRecipe already filtered it).
object PendingRecipe {
    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun save(ctx: Context, r: Recipe) {
        val o = JSONObject().put("name", r.name)
            .put("triggers", JSONArray(r.triggers)).put("package", r.pkg)
            .put("steps", JSONArray(r.steps))
        prefs(ctx).edit().putString("pending_recipe", o.toString()).apply()
    }
    fun load(ctx: Context): Recipe? = runCatching {
        val o = JSONObject(prefs(ctx).getString("pending_recipe", "") ?: "")
        val tr = o.optJSONArray("triggers") ?: JSONArray()
        val st = o.optJSONArray("steps") ?: JSONArray()
        Recipe(o.optString("name"), (0 until tr.length()).map { tr.optString(it) },
            o.optString("package"),
            (0 until st.length()).mapNotNull { st.optJSONObject(it) })
            .takeIf { it.name.isNotBlank() && isSafeRecipe(it) }
    }.getOrNull()
    fun clear(ctx: Context) = prefs(ctx).edit().remove("pending_recipe").apply()
}
