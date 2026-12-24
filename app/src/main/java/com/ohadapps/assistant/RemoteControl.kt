package com.ohadapps.assistant

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// ---------- Pure helpers (unit-tested) ----------

// Hard filter: only the one configured chat may command the tablet.
fun isAllowedChat(allowedChatId: Long, chatId: Long): Boolean =
    allowedChatId != 0L && allowedChatId == chatId

// Offset only ever moves forward, so a restart never replays old commands.
fun nextOffset(current: Long, updateId: Long): Long = maxOf(current, updateId + 1)

// The bot token lives in request URLs; it must never reach logs or errors.
fun sanitizeForLog(text: String, token: String): String {
    var out = text
    if (token.isNotBlank()) out = out.replace(token, "***")
    return out.replace(Regex("bot[0-9]+:[A-Za-z0-9_\\-]+"), "bot***")
}

// Idempotent approval closing: whoever answers first (tablet or Telegram)
// closes the wait; later answers for the same request are ignored.
class ApprovalGateState {
    private var seq = 0L
    @Volatile var currentId: Long = 0L
        private set
    @Synchronized fun begin(): Long { seq++; currentId = seq; return seq }
    @Synchronized fun tryAnswer(id: Long): Boolean {
        if (id == 0L || id != currentId) return false
        currentId = 0L
        return true
    }
    @Synchronized fun clear(id: Long) { if (id == currentId) currentId = 0L }
}

fun isDeviceLocked(ctx: Context): Boolean =
    (ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceLocked == true

// ---------- One shared agent runner ----------
// App chat, Dynamic Island and Telegram all start/stop through here, so
// exactly one task runs at a time and every surface shows the same state.
object AgentRunner {
    var busy by mutableStateOf(false)
        private set
    var status by mutableStateOf("מוכן")
        private set
    var lastReply by mutableStateOf("")
        private set
    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Synchronized
    fun start(ctx: Context, history: List<Msg>,
              onStep: (String) -> Unit = {},
              onDone: (reply: String, cancelled: Boolean) -> Unit = { _, _ -> },
              source: String = "chat"): Boolean {
        if (busy) return false
        busy = true
        status = "חושב…"
        val appCtx = ctx.applicationContext
        // Persist to the active Room conversation (chat / island / telegram
        // all land in the same chats room and survive app close).
        com.ohadapps.assistant.data.Store.syncActiveProjectPrefs(appCtx)
        history.lastOrNull { it.role == "user" }?.let {
            com.ohadapps.assistant.data.Store.appendToActive(appCtx, "user", it.text, source)
        }
        val prefs = appCtx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val key = runCatching { SecureKey.decrypt(prefs.getString("key", "") ?: "") }.getOrDefault("")
        val base = prefs.getString("base", "https://integrate.api.nvidia.com/v1") ?: ""
        val model = prefs.getString("model", "nvidia/nemotron-3.5-super-vl-120b-a12b") ?: ""
        job = scope.launch {
            try {
                val reply = agent(appCtx, base, key, model, history) { step ->
                    val first = step.lineSequence().firstOrNull { it.isNotBlank() }?.take(90)
                    if (!first.isNullOrBlank()) status = first
                    onStep(step)
                }
                lastReply = reply
                com.ohadapps.assistant.data.Store.appendToActive(appCtx, "assistant", reply, source)
                com.ohadapps.assistant.voice.Tts.speak(appCtx, reply)
                onDone(reply, false)
            } catch (e: CancellationException) {
                com.ohadapps.assistant.data.Store.appendToActive(
                    appCtx, "step", "הופסק על ידי המשתמש", source)
                onDone("הופסק על ידי המשתמש", true)
            } catch (e: Exception) {
                val msg = "שגיאה: ${sanitizeForLog(e.message ?: "", "")}"
                lastReply = msg
                com.ohadapps.assistant.data.Store.appendToActive(appCtx, "assistant", msg, source)
                onDone(msg, false)
            } finally {
                synchronized(this@AgentRunner) { busy = false; job = null }
                status = "מוכן"
            }
        }
        return true
    }

    fun stop() {
        job?.cancel()
        Gate.answer(false)
        com.ohadapps.assistant.voice.Tts.stop()
        com.ohadapps.assistant.voice.SpeechInput.cancel()
    }
}

// ---------- Telegram config (token encrypted in Keystore only) ----------
object TelegramConfig {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("tg_enabled", false)
    fun chatId(ctx: Context) = prefs(ctx).getLong("tg_chat_id", 0L)
    fun token(ctx: Context): String = runCatching {
        SecureKey.decrypt(prefs(ctx).getString("tg_token_enc", "") ?: "")
    }.getOrDefault("")
    fun hasToken(ctx: Context) = !(prefs(ctx).getString("tg_token_enc", "") ?: "").isBlank()
    fun save(ctx: Context, enabled: Boolean, chatId: Long, newToken: String?) {
        val e = prefs(ctx).edit().putBoolean("tg_enabled", enabled).putLong("tg_chat_id", chatId)
        if (!newToken.isNullOrBlank()) e.putString("tg_token_enc", SecureKey.encrypt(newToken.trim()))
        e.apply()
    }
    fun offset(ctx: Context) = prefs(ctx).getLong("tg_offset", 0L)
    fun saveOffset(ctx: Context, offset: Long) =
        prefs(ctx).edit().putLong("tg_offset", offset).apply()
}

// ---------- Telegram Bot API over the existing OkHttp ----------
// No external Telegram library. The token is only ever in the request URL
// and is stripped from every error string before it can be shown or logged.
object TelegramApi {
    private val client: OkHttpClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS) // long-poll timeout=25 + margin
            .build()
    }
    private fun url(token: String, method: String) =
        "https://api.telegram.org/bot$token/$method"

    fun getUpdates(token: String, offset: Long): JSONArray? = runCatching {
        val req = Request.Builder()
            .url(url(token, "getUpdates") + "?timeout=25&offset=$offset")
            .get().build()
        client.newCall(req).execute().use { r ->
            if (r.code !in 200..299) null
            else JSONObject(r.body?.string() ?: "").optJSONArray("result")
        }
    }.getOrNull()

    private fun post(token: String, method: String, body: JSONObject): Boolean = runCatching {
        val req = Request.Builder().url(url(token, method))
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use { r -> r.body?.string(); r.code in 200..299 }
    }.getOrDefault(false)

    fun sendMessage(token: String, chatId: Long, text: String,
                    replyMarkup: JSONObject? = null): Boolean {
        var ok = true
        // Telegram caps messages at 4096 chars; send long replies in chunks.
        for (chunk in text.chunked(3900).ifEmpty { listOf("") }) {
            val body = JSONObject().put("chat_id", chatId).put("text", chunk)
            if (replyMarkup != null) body.put("reply_markup", replyMarkup)
            ok = post(token, "sendMessage", body) && ok
        }
        return ok
    }

    fun sendApproval(token: String, chatId: Long, desc: String, gateId: Long): Boolean {
        val markup = JSONObject().put("inline_keyboard", JSONArray().put(JSONArray()
            .put(JSONObject().put("text", "✅ אשר").put("callback_data", "gate:$gateId:1"))
            .put(JSONObject().put("text", "❌ דחה").put("callback_data", "gate:$gateId:0"))))
        return sendMessage(token, chatId,
            "אישור פעולה:\n$desc\n(אין תשובה תוך 2 דקות = ביטול)", markup)
    }

    fun answerCallback(token: String, callbackId: String, text: String): Boolean =
        post(token, "answerCallbackQuery",
            JSONObject().put("callback_query_id", callbackId).put("text", text))

    fun sendPhoto(token: String, chatId: Long, jpeg: ByteArray): Boolean = runCatching {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId.toString())
            .addFormDataPart("photo", "screen.jpg",
                jpeg.toRequestBody("image/jpeg".toMediaType()))
            .build()
        val req = Request.Builder().url(url(token, "sendPhoto")).post(body).build()
        client.newCall(req).execute().use { r -> r.body?.string(); r.code in 200..299 }
    }.getOrDefault(false)
}

// ---------- Foreground service: long-polling listener ----------
class RemoteControlService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    @Volatile private var lastStatusSent = ""
    @Volatile private var lastStatusAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification()
        // SafetyGate approvals also go to Telegram with inline buttons.
        Gate.onPending = { desc, gateId ->
            val token = TelegramConfig.token(this)
            val chat = TelegramConfig.chatId(this)
            if (TelegramConfig.enabled(this) && token.isNotBlank() && chat != 0L) {
                scope.launch { TelegramApi.sendApproval(token, chat, desc, gateId) }
            }
        }
        pollJob = scope.launch { pollLoop() }
        Audit.add(this, "שליטה מרחוק (טלגרם): שירות הופעל")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_TASK) {
            AgentRunner.stop()
            Audit.add(this, "שליטה מרחוק: עצירה מהתראה")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Gate.onPending = null
        pollJob?.cancel()
        scope.cancel()
        Audit.add(this, "שליטה מרחוק (טלגרם): שירות כובה")
        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL, "שליטה מרחוק", NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(this, 1,
            Intent(this, RemoteControlService::class.java).setAction(ACTION_STOP_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = PendingIntent.getActivity(this, 2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notif = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("עוזר AI — שליטה מרחוק 🌿")
            .setContentText("מאזין לפקודות טלגרם")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "עצור משימה", stopIntent).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private suspend fun pollLoop() {
        var backoffMs = 2_000L
        while (scope.isActive) {
            val token = TelegramConfig.token(this)
            val chat = TelegramConfig.chatId(this)
            if (!TelegramConfig.enabled(this) || token.isBlank() || chat == 0L) {
                delay(3_000); continue
            }
            val updates = TelegramApi.getUpdates(token, TelegramConfig.offset(this))
            if (updates == null) {
                // Network error / 429 / 5xx: back off, never crash the service.
                delay(backoffMs)
                backoffMs = minOf(backoffMs * 2, 30_000L)
                continue
            }
            backoffMs = 2_000L
            for (i in 0 until updates.length()) {
                val upd = updates.optJSONObject(i) ?: continue
                val updateId = upd.optLong("update_id", -1)
                if (updateId >= 0) {
                    TelegramConfig.saveOffset(this,
                        nextOffset(TelegramConfig.offset(this), updateId))
                }
                runCatching { handleUpdate(token, chat, upd) }
            }
        }
    }

    private fun handleUpdate(token: String, allowedChat: Long, upd: JSONObject) {
        upd.optJSONObject("callback_query")?.let { cb ->
            val chatId = cb.optJSONObject("message")?.optJSONObject("chat")?.optLong("id", 0L) ?: 0L
            if (!isAllowedChat(allowedChat, chatId)) return // total silence
            val parts = cb.optString("data").split(":")
            if (parts.size == 3 && parts[0] == "gate") {
                val gateId = parts[1].toLongOrNull() ?: return
                val ok = parts[2] == "1"
                val closed = Gate.answer(ok, gateId)
                TelegramApi.answerCallback(token, cb.optString("id"),
                    if (closed) (if (ok) "אושר ✓" else "נדחה ✗") else "כבר טופל")
                if (closed) Audit.add(this, "אישור מרחוק מטלגרם: ${if (ok) "אושר" else "נדחה"}")
            }
            return
        }
        val msg = upd.optJSONObject("message") ?: return
        val chatId = msg.optJSONObject("chat")?.optLong("id", 0L) ?: 0L
        if (!isAllowedChat(allowedChat, chatId)) return // total silence, no content logged
        val text = msg.optString("text").trim()
        if (text.isBlank()) return
        val command = text.substringBefore(" ").substringBefore("@").lowercase()
        when {
            command == "/stop" -> {
                AgentRunner.stop()
                TelegramApi.sendMessage(token, chatId, "עוצר את המשימה ⏹")
            }
            command == "/status" -> TelegramApi.sendMessage(token, chatId, statusText())
            command == "/screen" -> scope.launch { sendScreen(token, chatId) }
            command == "/start" || command == "/help" -> TelegramApi.sendMessage(token, chatId,
                "עוזר AI מחובר 🌿\nשלח בקשה בעברית חופשית, או:\n/status — מצב\n/screen — צילום מסך\n/stop — עצירת משימה")
            command.startsWith("/") ->
                TelegramApi.sendMessage(token, chatId, "פקודה לא מוכרת. נסה /status, /screen, /stop או בקשה חופשית.")
            else -> startRemoteTask(token, chatId, text)
        }
    }

    private fun statusText(): String {
        val bm = getSystemService(BatteryManager::class.java)
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val activeStep = PlanState.steps.firstOrNull { it.status == "active" }?.title
        return buildString {
            append(if (AgentRunner.busy) "עסוק: ${AgentRunner.status}" else "פנוי 🌿")
            if (activeStep != null) append("\nשלב נוכחי: $activeStep")
            if (battery >= 0) append("\nסוללה: $battery%")
            append(if (isDeviceLocked(this@RemoteControlService)) "\nהמסך נעול 🔒" else "\nהמסך פתוח")
        }
    }

    private suspend fun sendScreen(token: String, chatId: Long) {
        when {
            isDeviceLocked(this) ->
                TelegramApi.sendMessage(token, chatId, "הטאבלט נעול — פתח אותו קודם 🔒")
            visionMode(this) == "tree" ->
                TelegramApi.sendMessage(token, chatId,
                    "צילומי מסך כבויים בהגדרות (מצב עץ מהיר בלבד).")
            else -> {
                val svc = AssistantAccessibilityService.instance
                val pkg = svc?.currentPackage()?.lowercase() ?: ""
                when {
                    svc == null -> TelegramApi.sendMessage(token, chatId,
                        "שירות הנגישות לא פעיל, אי אפשר לצלם.")
                    BLOCKED.any { it in pkg } -> TelegramApi.sendMessage(token, chatId,
                        "המסך הנוכחי רגיש — לא מצלם אותו.")
                    else -> {
                        svc.readScreen()
                        val jpeg = runCatching { svc.captureScreen(this) }.getOrNull()
                        if (jpeg == null) TelegramApi.sendMessage(token, chatId, "הצילום נכשל.")
                        else TelegramApi.sendPhoto(token, chatId, jpeg)
                    }
                }
            }
        }
    }

    private fun startRemoteTask(token: String, chatId: Long, text: String) {
        if (isDeviceLocked(this)) {
            TelegramApi.sendMessage(token, chatId, "הטאבלט נעול — פתח אותו קודם 🔒")
            return
        }
        if (AgentRunner.busy) {
            TelegramApi.sendMessage(token, chatId, "עסוק במשימה קודמת — שלח /stop לעצירה")
            return
        }
        Audit.add(this, "משימה מטלגרם: ${text.take(120)}")
        lastStatusSent = ""; lastStatusAt = 0L
        val started = AgentRunner.start(this, listOf(Msg("user", text)),
            onStep = { step -> relayStatus(token, chatId, step) },
            onDone = { reply, cancelled ->
                TelegramApi.sendMessage(token, chatId,
                    if (cancelled) "המשימה הופסקה ⏹" else reply)
            }, source = "telegram")
        if (!started) {
            TelegramApi.sendMessage(token, chatId, "עסוק במשימה קודמת — שלח /stop לעצירה")
        } else {
            TelegramApi.sendMessage(token, chatId, "מתחיל… 🌿")
        }
    }

    // Short Hebrew status only — never raw JSON or accessibility trees.
    private fun relayStatus(token: String, chatId: Long, step: String) {
        val clean = step.trim()
        if (clean.isBlank() || clean.contains("[") && clean.contains("] (")) return
        val isPlan = clean.startsWith("תוכנית:")
        val line = if (isPlan) clean else clean.lineSequence().firstOrNull()?.take(160) ?: return
        val now = System.currentTimeMillis()
        if (!isPlan && (line == lastStatusSent || now - lastStatusAt < 2_000)) return
        lastStatusSent = line; lastStatusAt = now
        TelegramApi.sendMessage(token, chatId, line)
    }

    companion object {
        private const val CHANNEL = "remote_control"
        private const val NOTIF_ID = 42
        const val ACTION_STOP_TASK = "com.ohadapps.assistant.STOP_TASK"
        fun start(ctx: Context) {
            val intent = Intent(ctx, RemoteControlService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, RemoteControlService::class.java))
        }
    }
}
