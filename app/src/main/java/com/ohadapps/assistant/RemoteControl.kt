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
import android.net.Uri
import com.ohadapps.assistant.data.FileRefEntity
import com.ohadapps.assistant.data.Store
import com.ohadapps.assistant.files.AttachmentKind
import com.ohadapps.assistant.files.attachmentContextBlock
import com.ohadapps.assistant.files.attachmentKind
import com.ohadapps.assistant.files.readUriBytes
import com.ohadapps.assistant.files.readUriText
import com.ohadapps.assistant.files.safeFileName
import com.ohadapps.assistant.files.writeIncomingTelegramFile
import com.ohadapps.assistant.llm.ModelRole
import com.ohadapps.assistant.llm.manualModelFor
import com.ohadapps.assistant.safety.FeatureFlags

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

    fun sendDocument(token: String, chatId: Long, fileName: String,
                     mimeType: String, bytes: ByteArray): Boolean = runCatching {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId.toString())
            .addFormDataPart("document", safeFileName(fileName),
                bytes.toRequestBody(
                    mimeType.ifBlank { "application/octet-stream" }.toMediaType()))
            .build()
        val req = Request.Builder().url(url(token, "sendDocument")).post(body).build()
        client.newCall(req).execute().use { r -> r.body?.string(); r.code in 200..299 }
    }.getOrDefault(false)

    // file_id -> server file_path (then downloadFile). Null on any failure.
    fun getFilePath(token: String, fileId: String): String? = runCatching {
        val req = Request.Builder()
            .url(url(token, "getFile") + "?file_id=" +
                java.net.URLEncoder.encode(fileId, "UTF-8"))
            .get().build()
        client.newCall(req).execute().use { r ->
            if (r.code !in 200..299) null
            else JSONObject(r.body?.string() ?: "")
                .optJSONObject("result")?.optString("file_path")?.ifBlank { null }
        }
    }.getOrNull()

    // Bounded download: aborts (null) past maxBytes, never streams unbounded.
    fun downloadFile(token: String, filePath: String, maxBytes: Long): ByteArray? =
        runCatching {
            val req = Request.Builder()
                .url("https://api.telegram.org/file/bot$token/$filePath").get().build()
            client.newCall(req).execute().use { r ->
                if (r.code !in 200..299) return@use null
                val input = r.body?.byteStream() ?: return@use null
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > maxBytes) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrNull()

    fun setMyCommands(token: String): Boolean {
        val commands = JSONArray()
        TELEGRAM_COMMANDS.forEach { (cmd, desc) ->
            commands.put(JSONObject().put("command", cmd).put("description", desc))
        }
        return post(token, "setMyCommands", JSONObject().put("commands", commands))
    }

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

// Register the Hebrew command menu. No-op when Telegram is off / no token —
// a disabled feature flag means no listening and no sending, period.
// Blocking network: call on IO.
fun registerTelegramCommands(ctx: Context): Boolean {
    if (!TelegramConfig.enabled(ctx)) return false
    val token = TelegramConfig.token(ctx)
    if (token.isBlank()) return false
    val ok = TelegramApi.setMyCommands(token)
    Audit.add(ctx, "טלגרם: רישום פקודות (setMyCommands) " + if (ok) "הצליח ✓" else "נכשל")
    return ok
}

// Tablet -> iPhone: send one pinned/attached file as a Telegram document.
// Returns a Hebrew result line for the chat card / Telegram reply.
// Blocking: call on IO. Respects the feature flag and size cap.
fun sendFileRefToTelegram(ctx: Context, ref: FileRefEntity): String {
    if (!TelegramConfig.enabled(ctx))
        return "טלגרם כבוי בהגדרות — לא שולח."
    val token = TelegramConfig.token(ctx)
    val chat = TelegramConfig.chatId(ctx)
    if (token.isBlank() || chat == 0L)
        return "חסר טוקן בוט או Chat ID בהגדרות טלגרם — לא שולח."
    val bytes = readUriBytes(ctx, Uri.parse(ref.uri),
        (MAX_TG_UPLOAD_BYTES + 1).toInt())
        ?: return "אי אפשר לקרוא את ${ref.displayName} (אולי גדול מ־50MB או שההרשאה פגה)."
    uploadRejection(bytes.size.toLong())?.let { return it }
    val ok = TelegramApi.sendDocument(token, chat, ref.displayName, ref.mimeType, bytes)
    Audit.add(ctx, "טלגרם: שליחת קובץ ${ref.displayName} (${bytes.size} בתים) " +
        if (ok) "הצליחה ✓" else "נכשלה")
    return if (ok) "נשלח לטלגרם ✓ ${ref.displayName}"
           else "שליחת ${ref.displayName} לטלגרם נכשלה — בדוק חיבור וטוקן."
}

// Provider base+key from settings (key decrypted from Keystore, never logged).
fun providerConfig(ctx: Context): Pair<String, String> {
    val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val key = runCatching {
        SecureKey.decrypt(prefs.getString("key", "") ?: "") }.getOrDefault("")
    return (prefs.getString("base", "https://integrate.api.nvidia.com/v1") ?: "") to key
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
        scope.launch { registerTelegramCommands(this@RemoteControlService) }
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
            when {
                parts.size == 3 && parts[0] == "gate" -> {
                    val gateId = parts[1].toLongOrNull() ?: return
                    val ok = parts[2] == "1"
                    val closed = Gate.answer(ok, gateId)
                    TelegramApi.answerCallback(token, cb.optString("id"),
                        if (closed) (if (ok) "אושר ✓" else "נדחה ✗") else "כבר טופל")
                    if (closed) Audit.add(this, "אישור מרחוק מטלגרם: ${if (ok) "אושר" else "נדחה"}")
                }
                parts.size == 2 && parts[0] == "proj" -> {
                    val pid = parts[1].toLongOrNull() ?: return
                    TelegramApi.answerCallback(token, cb.optString("id"), "עובר פרויקט…")
                    scope.launch { selectProject(token, chatId, pid) }
                }
                parts.size == 2 && parts[0] == "file" -> {
                    val fid = parts[1].toLongOrNull() ?: return
                    TelegramApi.answerCallback(token, cb.optString("id"), "שולח קובץ…")
                    scope.launch { sendFileById(token, chatId, fid) }
                }
            }
            return
        }
        val msg = upd.optJSONObject("message") ?: return
        val chatId = msg.optJSONObject("chat")?.optLong("id", 0L) ?: 0L
        if (!isAllowedChat(allowedChat, chatId)) return // total silence, no content logged
        // Voice notes: honest refusal, audio is never forwarded anywhere.
        if (msg.has("voice") || msg.has("audio")) {
            TelegramApi.sendMessage(token, chatId, VOICE_UNSUPPORTED_TEXT)
            return
        }
        // Incoming document / photo from the one allowed chat only.
        val document = msg.optJSONObject("document")
        val photos = msg.optJSONArray("photo")
        if (document != null || (photos != null && photos.length() > 0)) {
            scope.launch { handleIncomingFile(token, chatId, msg, document, photos) }
            return
        }
        val text = msg.optString("text").trim()
        if (text.isBlank()) return
        val parsed = parseTelegramCommand(text)
        if (parsed == null) {
            // "תשלח לי את הקובץ X" — handled locally, no model round-trip.
            val wanted = parseSendFileRequest(text)
            if (wanted != null) scope.launch { sendFileByName(token, chatId, wanted) }
            else startRemoteTask(token, chatId, text)
            return
        }
        val (command, args) = parsed
        when (command) {
            "stop" -> {
                AgentRunner.stop()
                TelegramApi.sendMessage(token, chatId, "עוצר את המשימה ⏹")
            }
            "status" -> TelegramApi.sendMessage(token, chatId, statusText())
            "screen" -> scope.launch { sendScreen(token, chatId) }
            "start", "help" -> TelegramApi.sendMessage(token, chatId, telegramHelpText())
            "files" -> scope.launch { sendFilesList(token, chatId) }
            "projects" -> scope.launch { handleProjects(token, chatId, args) }
            "newchat" -> scope.launch { handleNewChat(token, chatId) }
            "models" -> TelegramApi.sendMessage(token, chatId, modelsText())
            "auto" -> TelegramApi.sendMessage(token, chatId, handleAuto(args))
            else -> TelegramApi.sendMessage(token, chatId,
                "פקודה לא מוכרת. שלח /help לרשימה, או בקשה חופשית בעברית.")
        }
    }

    // ---- Stage 6 commands ----

    private fun activeFiles(): List<FileRefEntity> {
        val convId = Store.ensureActiveConversation(this, "telegram")
        val pid = Store.activeProjectId(this)
        val all = Store.conversationFiles(this, convId) +
            if (pid > 0) Store.projectFiles(this, pid) else emptyList()
        return all.distinctBy { it.id }
    }

    private fun sendFilesList(token: String, chatId: Long) {
        val files = activeFiles()
        if (files.isEmpty()) {
            TelegramApi.sendMessage(token, chatId,
                "אין קבצים בשיחה/בפרויקט הפעיל. צרף קובץ בטאבלט (📎) או שלח לי קובץ לכאן.")
            return
        }
        val rows = JSONArray()
        files.take(20).forEach { f ->
            rows.put(JSONArray().put(JSONObject()
                .put("text", "📎 ${f.displayName.take(40)}")
                .put("callback_data", "file:${f.id}")))
        }
        val markup = JSONObject().put("inline_keyboard", rows)
        TelegramApi.sendMessage(token, chatId,
            "קבצי השיחה והפרויקט (${files.size}) — לחיצה שולחת אלייך:", markup)
    }

    private fun sendFileById(token: String, chatId: Long, fileId: Long) {
        val ref = Store.allFileRefs(this).firstOrNull { it.id == fileId }
        if (ref == null) {
            TelegramApi.sendMessage(token, chatId, "הקובץ כבר לא קיים. שלח /files לרשימה עדכנית.")
            return
        }
        TelegramApi.sendMessage(token, chatId, sendFileRefToTelegram(this, ref))
    }

    private fun sendFileByName(token: String, chatId: Long, wanted: String) {
        val refs = activeFiles().ifEmpty { Store.allFileRefs(this) }
        val ref = refs.firstOrNull { it.displayName.equals(wanted, ignoreCase = true) }
            ?: refs.firstOrNull { it.displayName.contains(wanted, ignoreCase = true) }
        if (ref == null) {
            TelegramApi.sendMessage(token, chatId,
                "לא מצאתי קובץ בשם \"$wanted\" בשיחה/בפרויקט. שלח /files לרשימה.")
            return
        }
        TelegramApi.sendMessage(token, chatId, sendFileRefToTelegram(this, ref))
    }

    private fun handleProjects(token: String, chatId: Long, args: String) {
        val projects = Store.projects(this)
        if (projects.isEmpty()) {
            TelegramApi.sendMessage(token, chatId,
                "אין עדיין פרויקטים. צור פרויקט בטאבלט (סרגל השיחות ← פרויקט חדש).")
            return
        }
        if (args.isNotBlank()) {
            when (val idx = findProjectIndex(projects.map { it.name }, args)) {
                -1 -> TelegramApi.sendMessage(token, chatId,
                    "לא מצאתי פרויקט בשם \"$args\". שלח /projects לרשימה.")
                -2 -> TelegramApi.sendMessage(token, chatId,
                    "יש כמה פרויקטים שמתאימים ל\"$args\" — כתוב שם מדויק יותר או בחר מהרשימה: /projects")
                else -> selectProject(token, chatId, projects[idx].id)
            }
            return
        }
        val activePid = Store.activeProjectId(this)
        val rows = JSONArray()
        projects.take(20).forEach { p ->
            rows.put(JSONArray().put(JSONObject()
                .put("text", (if (p.id == activePid) "✓ " else "📁 ") + p.name.take(40))
                .put("callback_data", "proj:${p.id}")))
        }
        TelegramApi.sendMessage(token, chatId, "בחר פרויקט פעיל:",
            JSONObject().put("inline_keyboard", rows))
    }

    // The active project follows the active conversation: open its newest
    // conversation, or start one inside it. Subsequent tasks/files land there.
    private fun selectProject(token: String, chatId: Long, projectId: Long) {
        val project = Store.projects(this).firstOrNull { it.id == projectId }
        if (project == null) {
            TelegramApi.sendMessage(token, chatId, "הפרויקט כבר לא קיים. שלח /projects.")
            return
        }
        val existing = Store.conversations(this).firstOrNull { it.projectId == projectId }
        if (existing != null) Store.setActiveConversation(this, existing.id)
        else Store.newConversation(this, projectId, "telegram")
        Audit.add(this, "טלגרם: פרויקט פעיל הוחלף ל־${project.name}")
        TelegramApi.sendMessage(token, chatId,
            "הפרויקט הפעיל עכשיו: 📁 ${project.name}\n" +
            "בקשות וקבצים ייכנסו לשיחה שלו. /newchat לשיחה חדשה בו.")
    }

    private fun handleNewChat(token: String, chatId: Long) {
        val pid = Store.activeProjectId(this).takeIf { it > 0 }
        Store.newConversation(this, pid, "telegram")
        val projectName = pid?.let { id ->
            Store.projects(this).firstOrNull { it.id == id }?.name }
        Audit.add(this, "טלגרם: שיחה חדשה" +
            (projectName?.let { " בפרויקט $it" } ?: ""))
        TelegramApi.sendMessage(token, chatId,
            "שיחה חדשה נפתחה 🌿" +
            (projectName?.let { " בפרויקט 📁 $it" } ?: "") +
            "\nשלח בקשה בעברית חופשית.")
    }

    private fun modelsText(): String = modelsStatusText(
        auto = FeatureFlags.autoModel(this),
        codeMode = FeatureFlags.codeMode(this),
        roles = ModelRole.values().map { it.label to manualModelFor(this, it) })

    private fun handleAuto(args: String): String {
        val want = when (args.trim().lowercase()) {
            "on", "דלוק", "הפעל", "כן", "1" -> true
            "off", "כבוי", "כבה", "לא", "0" -> false
            "" -> !FeatureFlags.autoModel(this) // bare /auto toggles
            else -> return "שימוש: /auto on להפעלה, /auto off לכיבוי, /auto לבד להחלפה."
        }
        FeatureFlags.set(this, FeatureFlags.AUTO_MODEL, want)
        Audit.add(this, "טלגרם: בחירת מודל אוטומטית " + if (want) "הופעלה" else "כובתה")
        return if (want)
            "בחירת מודל אוטומטית הופעלה ✓\nהמודל ייבחר לפי מדידות במכשיר, וכל בחירה/מעבר יוכרזו. /models למצב."
        else
            "בחירת מודל אוטומטית כובתה ✓\nנשאר עם המודל הידני לכל תפקיד, כשלון עוצר ומדווח. /models למצב."
    }

    // ---- Stage 6: incoming files (iPhone -> tablet), allowed chat only ----
    // Saved to app-private storage, pinned as FileRef to the active
    // conversation/project, never executed. Text is read into context,
    // images go to the vision model with the caption as the question,
    // PDF is pinned only with an honest no-extraction note.
    private fun handleIncomingFile(token: String, chatId: Long, msg: JSONObject,
                                   document: JSONObject?, photos: JSONArray?) {
        val caption = msg.optString("caption").trim()
        val fileId: String
        val rawName: String
        val mime: String
        val declaredSize: Long
        if (document != null) {
            fileId = document.optString("file_id")
            rawName = document.optString("file_name").ifBlank { "קובץ" }
            mime = document.optString("mime_type")
            declaredSize = document.optLong("file_size", 0L)
        } else {
            val sizes = (0 until (photos?.length() ?: 0)).mapNotNull { i ->
                photos?.optJSONObject(i)?.let {
                    Triple(it.optInt("width"), it.optInt("height"),
                        it.optLong("file_size", 0L)) }
            }
            val idx = largestPhotoIndex(sizes)
            val photo = if (idx >= 0) photos?.optJSONObject(idx) else null
            if (photo == null) {
                TelegramApi.sendMessage(token, chatId, "לא הצלחתי לקרוא את התמונה.")
                return
            }
            fileId = photo.optString("file_id")
            rawName = "telegram-photo-${System.currentTimeMillis() / 1000}.jpg"
            mime = "image/jpeg"
            declaredSize = photo.optLong("file_size", 0L)
        }
        incomingFileRejection(rawName, declaredSize)?.let {
            TelegramApi.sendMessage(token, chatId, it)
            return
        }
        if (fileId.isBlank()) {
            TelegramApi.sendMessage(token, chatId, "הקובץ הגיע בלי מזהה — נסה לשלוח שוב.")
            return
        }
        TelegramApi.sendMessage(token, chatId, "מקבל קובץ… 📎")
        val path = TelegramApi.getFilePath(token, fileId)
        val bytes = path?.let {
            TelegramApi.downloadFile(token, it, MAX_TG_DOWNLOAD_BYTES) }
        if (bytes == null) {
            TelegramApi.sendMessage(token, chatId,
                "הורדת הקובץ נכשלה (אולי גדול מ־20MB או בעיית רשת).")
            return
        }
        incomingFileRejection(rawName, bytes.size.toLong())?.let {
            TelegramApi.sendMessage(token, chatId, it)
            return
        }
        val saved = runCatching {
            writeIncomingTelegramFile(this, rawName, bytes) }.getOrNull()
        if (saved == null) {
            TelegramApi.sendMessage(token, chatId, "שמירת הקובץ בטאבלט נכשלה.")
            return
        }
        val convId = Store.ensureActiveConversation(this, "telegram")
        val pid = Store.activeProjectId(this).takeIf { it > 0 }
        Store.addFileRef(this, pid, convId, Uri.fromFile(saved).toString(),
            saved.name, mime)
        val kind = attachmentKind(mime, saved.name)
        Audit.add(this, "טלגרם: התקבל קובץ ${saved.name} (${bytes.size} בתים, $kind)")
        when (kind) {
            AttachmentKind.PDF -> {
                Store.appendToActive(this, "user",
                    (caption.ifBlank { "קובץ מהטלגרם" }) +
                    attachmentContextBlock(saved.name, kind, null), "telegram")
                TelegramApi.sendMessage(token, chatId,
                    "📎 ${saved.name} נשמר והוצמד לשיחה/לפרויקט.\n" +
                    "אין באפליקציה חילוץ טקסט מ־PDF, אז התוכן לא נקרא — " +
                    "אפשר לפתוח אותו מהכרטיס בצ׳אט בטאבלט.")
            }
            AttachmentKind.OTHER -> {
                Store.appendToActive(this, "user",
                    (caption.ifBlank { "קובץ מהטלגרם" }) +
                    attachmentContextBlock(saved.name, kind, null), "telegram")
                TelegramApi.sendMessage(token, chatId,
                    "📎 ${saved.name} נשמר והוצמד לשיחה/לפרויקט. " +
                    "סוג הקובץ לא נקרא כטקסט.")
            }
            AttachmentKind.IMAGE -> {
                if (isDeviceLocked(this)) {
                    TelegramApi.sendMessage(token, chatId,
                        "📎 ${saved.name} נשמר והוצמד. הטאבלט נעול — " +
                        "הניתוח יחכה שתפתח אותו ותשאל בצ׳אט.")
                    return
                }
                val (base, key) = providerConfig(this)
                val analysis = analyzeAttachedImage(this, base, key,
                    Uri.fromFile(saved), mime,
                    caption.ifBlank { "תאר את התמונה בעברית בקצרה." })
                Store.appendToActive(this, "user",
                    (caption.ifBlank { "מה יש בתמונה?" }) +
                    attachmentContextBlock(saved.name, kind, analysis), "telegram")
                if (analysis != null)
                    Store.appendToActive(this, "assistant", analysis, "telegram")
                TelegramApi.sendMessage(token, chatId,
                    "📎 ${saved.name} נשמר והוצמד.\n" +
                    (analysis ?: "ניתוח התמונה לא זמין כרגע (מודל ראייה/מפתח) — התמונה שמורה בצ׳אט."))
            }
            AttachmentKind.TEXT -> {
                val text = readUriText(this, Uri.fromFile(saved))
                val prompt = caption.ifBlank { "מה יש בקובץ המצורף? סכם בעברית." } +
                    attachmentContextBlock(saved.name, kind, text)
                TelegramApi.sendMessage(token, chatId,
                    "📎 ${saved.name} נשמר והוצמד לשיחה/לפרויקט.")
                startRemoteTask(token, chatId, prompt)
            }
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
