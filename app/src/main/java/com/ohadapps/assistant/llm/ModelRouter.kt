package com.ohadapps.assistant.llm

import android.content.Context
import com.ohadapps.assistant.Audit
import com.ohadapps.assistant.data.ModelBenchmarkEntity
import com.ohadapps.assistant.data.Store
import com.ohadapps.assistant.safety.FeatureFlags
import kotlin.math.min
import kotlin.random.Random

// ---- Stage 4: transparent Auto Model Router + Rate-Limit Guard ----
// Manual by default (flag off): the user's per-role model is used and a
// failure stops with a report — never a silent switch. Auto mode picks from
// on-device benchmarks (speed + success) and announces every choice/switch.

enum class ModelRole(val benchmarkKind: String, val label: String) {
    TEXT("text", "טקסט מהיר"),
    VISION("vision", "ראייה"),
    LONG("text", "הקשר ארוך"),
    CODE("text", "קוד")
}

data class ModelChoice(val model: String, val reason: String, val auto: Boolean)

// Score = average latency of successful runs, penalized by failure rate.
// Lower is better. Pure + unit-tested.
fun modelScore(rows: List<ModelBenchmarkEntity>): Double? {
    if (rows.isEmpty()) return null
    val ok = rows.filter { it.ok }
    if (ok.isEmpty()) return null
    val avg = ok.map { it.latencyMs }.average()
    val failRate = 1.0 - ok.size.toDouble() / rows.size
    return avg * (1.0 + 3.0 * failRate)
}

// Rank candidate models for a role from benchmark rows, best first.
fun rankModels(benchmarks: List<ModelBenchmarkEntity>,
               role: ModelRole): List<Pair<String, Double>> =
    benchmarks.filter { it.kind == role.benchmarkKind }
        .groupBy { it.model }
        .mapNotNull { (model, rows) -> modelScore(rows)?.let { model to it } }
        .sortedBy { it.second }

// Choose a model. Manual mode always returns the manual pick. Auto mode
// returns the best benchmarked model for the role, or the manual pick when
// there is no usable benchmark yet (saying so in the reason).
fun chooseModel(auto: Boolean, role: ModelRole, manualModel: String,
                benchmarks: List<ModelBenchmarkEntity>,
                exclude: Set<String> = emptySet()): ModelChoice {
    if (!auto) return ModelChoice(manualModel, "ידני (${role.label})", false)
    val ranked = rankModels(benchmarks, role).filter { it.first !in exclude }
    val best = ranked.firstOrNull()
        ?: return ModelChoice(manualModel,
            "אוטומטי: אין עדיין מדידות ל${role.label}, נשאר עם הידני", true)
    val rows = benchmarks.count { it.model == best.first && it.kind == role.benchmarkKind }
    return ModelChoice(best.first,
        "אוטומטי (${role.label}): הכי מהיר ואמין במדידות במכשיר " +
            "(ציון ${best.second.toLong()}ms, $rows מדידות)", true)
}

// Which text role fits this run: code mode > long history > fast text.
fun textRoleFor(codeMode: Boolean, historyChars: Int,
                longThreshold: Int = 12_000): ModelRole = when {
    codeMode -> ModelRole.CODE
    historyChars > longThreshold -> ModelRole.LONG
    else -> ModelRole.TEXT
}

fun manualModelFor(ctx: Context, role: ModelRole): String {
    val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val fallback = "nvidia/nemotron-3.5-super-vl-120b-a12b"
    return when (role) {
        ModelRole.TEXT -> prefs.getString("model", fallback)
        ModelRole.VISION -> prefs.getString("vision_model", fallback)
        ModelRole.LONG -> prefs.getString("long_model", "")
            ?.ifBlank { prefs.getString("model", fallback) }
        ModelRole.CODE -> prefs.getString("code_model", "")
            ?.ifBlank { prefs.getString("model", fallback) }
    }?.ifBlank { fallback } ?: fallback
}

// Resolve + announce (status step + audit). Returns the model to call.
fun resolveModel(ctx: Context, role: ModelRole,
                 exclude: Set<String> = emptySet(),
                 onStep: ((String) -> Unit)? = null): ModelChoice {
    val auto = FeatureFlags.autoModel(ctx)
    val choice = chooseModel(auto, role, manualModelFor(ctx, role),
        if (auto) Store.recentBenchmarks(ctx) else emptyList(), exclude)
    Audit.add(ctx, "מודל נבחר [${role.label}]: ${choice.model} — ${choice.reason}")
    if (auto) onStep?.invoke("מודל: ${choice.model} (${choice.reason})")
    return choice
}

// ---- Rate-Limit Guard: sliding window before every model request ----
// Pure core (unit-tested): given past request timestamps, how long to wait.
fun rateLimitWaitMs(now: Long, past: List<Long>, rpm: Int,
                    windowMs: Long = 60_000): Long {
    if (rpm <= 0) return 0
    val inWindow = past.filter { now - it < windowMs }.sorted()
    if (inWindow.size < rpm) return 0
    val oldestBlocking = inWindow[inWindow.size - rpm]
    return (oldestBlocking + windowMs - now).coerceAtLeast(0)
}

// Backoff with jitter for 429/5xx retries. Honors Retry-After when present.
// Bounded: attempt is capped by callers, delay capped here. Pure.
fun backoffMs(attempt: Int, retryAfterSec: Long? = null,
              jitterMs: Long = Random.nextLong(0, 500)): Long {
    if (retryAfterSec != null && retryAfterSec > 0)
        return min(retryAfterSec * 1000 + jitterMs, 120_000)
    val base = min(1_000L shl min(attempt, 5), 30_000L)
    return base + jitterMs
}

fun parseRetryAfter(header: String?): Long? =
    header?.trim()?.toLongOrNull()?.takeIf { it in 0..600 }

object RateLimitGuard {
    private val stamps = ArrayDeque<Long>()
    const val DEFAULT_RPM = 40

    fun rpm(ctx: Context): Int = ctx
        .getSharedPreferences("settings", Context.MODE_PRIVATE)
        .getInt("model_rpm", DEFAULT_RPM).coerceIn(1, 600)

    // Blocking acquire (all model calls run on IO threads). Waits in the
    // sliding window instead of firing and eating a 429. Audited when it waits.
    fun acquire(ctx: Context, what: String) {
        val limit = rpm(ctx)
        var waited = 0L
        while (true) {
            val wait = synchronized(stamps) {
                val now = System.currentTimeMillis()
                while (stamps.isNotEmpty() && now - stamps.first() >= 60_000)
                    stamps.removeFirst()
                val w = rateLimitWaitMs(now, stamps.toList(), limit)
                if (w == 0L) stamps.addLast(now)
                w
            }
            if (wait == 0L) break
            val chunk = min(wait, 5_000L)
            Thread.sleep(chunk)
            waited += chunk
            if (waited > 180_000) break // never wait forever; provider decides
        }
        if (waited > 0) Audit.add(ctx,
            "מגבלת קצב: המתנה ${waited}ms לפני בקשת $what (עד $limit לדקה)")
    }
}
