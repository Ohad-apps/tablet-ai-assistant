package com.ohadapps.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.ohadapps.assistant.data.ConversationEntity
import com.ohadapps.assistant.data.ProjectEntity
import com.ohadapps.assistant.data.Store
import com.ohadapps.assistant.llm.ModelRole
import com.ohadapps.assistant.llm.RateLimitGuard
import com.ohadapps.assistant.llm.activeProjectPromptBlock
import com.ohadapps.assistant.llm.backoffMs
import com.ohadapps.assistant.llm.chooseModel
import com.ohadapps.assistant.llm.parseRetryAfter
import com.ohadapps.assistant.llm.resolveModel
import com.ohadapps.assistant.llm.compactHistory
import com.ohadapps.assistant.llm.textRoleFor
import com.ohadapps.assistant.safety.FeatureFlags
import com.ohadapps.assistant.ui.ChatSidebar
import com.ohadapps.assistant.ui.CodeSegment
import com.ohadapps.assistant.ui.ProjectDialog
import com.ohadapps.assistant.ui.codeFileName
import com.ohadapps.assistant.ui.codeModePromptBlock
import com.ohadapps.assistant.ui.hasCodeBlock
import com.ohadapps.assistant.ui.parseCodeBlocks
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import com.ohadapps.assistant.voice.SpeechInput
import com.ohadapps.assistant.voice.Tts
import com.ohadapps.assistant.files.AttachmentKind
import com.ohadapps.assistant.files.attachmentContextBlock
import com.ohadapps.assistant.files.attachmentKind
import com.ohadapps.assistant.files.displayNameOf
import com.ohadapps.assistant.files.looksLikeSystemPath
import com.ohadapps.assistant.files.openFileIntent
import com.ohadapps.assistant.files.readUriBytes
import com.ohadapps.assistant.files.readUriText
import com.ohadapps.assistant.files.safeFileName
import com.ohadapps.assistant.files.shareFileIntent
import com.ohadapps.assistant.files.truncateForContext
import com.ohadapps.assistant.files.writeProjectTextFile

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(
                        colorScheme = if (isSystemInDarkTheme()) darkColorScheme(
                            primary = Color(0xFFC9DECF), onPrimary = Color(0xFF24362B),
                            primaryContainer = Color(0xFF3D5748), onPrimaryContainer = Color(0xFFF2F7F3),
                            secondary = Color(0xFFA9C4B2), background = Color(0xFF18211C),
                            surface = Color(0xFF22302A), onSurface = Color(0xFFF2F7F3),
                            surfaceVariant = Color(0xFF2E4036), onSurfaceVariant = Color(0xFFD6E4DA))
                        else lightColorScheme(
                            primary = Color(0xFF6E9B7E), onPrimary = Color.White,
                            primaryContainer = Color(0xFFE4EFE7), onPrimaryContainer = Color(0xFF33513F),
                            secondary = Color(0xFF9DBEA8), background = Color(0xFFFBFDFB),
                            surface = Color.White, onSurface = Color(0xFF2A3A30),
                            surfaceVariant = Color(0xFFEDF3EE), onSurfaceVariant = Color(0xFF5A7263)),
                        shapes = Shapes(
                            extraSmall = RoundedCornerShape(12.dp), small = RoundedCornerShape(16.dp),
                            medium = RoundedCornerShape(20.dp), large = RoundedCornerShape(26.dp),
                            extraLarge = RoundedCornerShape(32.dp))) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App(this) }
                }
            }
        }
    }
}

object SecureKey {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("api_key", null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder("api_key", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }
    fun decrypt(s: String): String {
        if (!s.contains(":")) return ""
        val (iv, data) = s.split(":", limit = 2)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return String(c.doFinal(Base64.decode(data, Base64.NO_WRAP)))
    }
}

object Gate {
    var pending by mutableStateOf<String?>(null)
    // Remote approval hook: Telegram service sends inline אשר/דחה buttons.
    @Volatile var onPending: ((desc: String, gateId: Long) -> Unit)? = null
    private val state = ApprovalGateState()
    private var deferred: CompletableDeferred<Boolean>? = null
    suspend fun ask(desc: String): Boolean {
        val id = state.begin()
        pending = desc
        val d = CompletableDeferred<Boolean>(); deferred = d
        onPending?.invoke(desc, id)
        // 2 minutes without an answer (tablet or Telegram) = auto-cancel.
        val r = kotlinx.coroutines.withTimeoutOrNull(120_000) { d.await() } ?: false
        state.clear(id)
        if (state.currentId == 0L) pending = null
        return r
    }
    // Idempotent: first answer wins, later ones are ignored.
    fun answer(ok: Boolean, gateId: Long = state.currentId): Boolean {
        if (!state.tryAnswer(gateId)) return false
        pending = null
        deferred?.complete(ok)
        return true
    }
}

object Audit {
    val log = mutableStateListOf<String>()
    fun add(ctx: Context, entry: String) {
        val line = "${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())} $entry"
        log.add(0, line)
        val prefs = ctx.getSharedPreferences("audit", Context.MODE_PRIVATE)
        val old = prefs.getString("log", "") ?: ""
        prefs.edit().putString("log", (line + "\n" + old).take(8000)).apply()
    }
    fun load(ctx: Context) {
        if (log.isEmpty()) (ctx.getSharedPreferences("audit", Context.MODE_PRIVATE)
            .getString("log", "") ?: "").lines().filter { it.isNotBlank() }.forEach { log.add(it) }
    }
}

// One shared OkHttp client: connection pool + keep-alive, no new TCP/TLS per step.
object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(5, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true).build()
}
fun fmtSec(ms: Long) = String.format(java.util.Locale.US, "%.1f", ms / 1000.0)

// Normalize provider base so /v1 never doubles: ".../v1" stays, ".../v1/v1"
// collapses, bare host gains one /v1, trailing /chat/completions or /models strip.
fun apiBase(base: String): String {
    var b = base.trim().trimEnd('/')
    b = b.removeSuffix("/chat/completions").removeSuffix("/models").trimEnd('/')
    while (b.endsWith("/v1/v1")) b = b.removeSuffix("/v1")
    if (!b.endsWith("/v1")) b += "/v1"
    return b
}
object StatusBus { @Volatile var handler: ((String) -> Unit)? = null }
val noReasoningModels = mutableSetOf<String>()

// Vision mode: "tree" (fast, no screenshots) / "smart" (event-based fallback) /
// "always" (screenshot after task start and after actions). Migrates old toggle.
fun visionMode(ctx: Context): String {
    val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    prefs.getString("vision_mode", null)?.let { return it }
    return if (prefs.getBoolean("screenshots_on", true)) "smart" else "tree"
}
var failedClicks = 0
@Volatile var lastLaunchedPkg: String = ""
fun treeIsSparse() = AssistantAccessibilityService.lastNodes
    .count { it.text.isNotBlank() || it.desc.isNotBlank() || it.clickable || it.editable } < 3

val BLOCKED = listOf("bank", "paypal", "bit", "paybox", "leumi", "hapoalim", "discount", "mizrahi", "wallet")

data class Msg(val role: String, val text: String)

// On-demand provider model list + speed compare. Key goes only in the
// Authorization header, never logged.
fun fetchModels(base: String, key: String): Pair<List<String>, String> = runCatching {
    val req = Request.Builder().url(apiBase(base) + "/models")
        .header("Authorization", "Bearer $key").get().build()
    Http.client.newCall(req).execute().use { r ->
        val txt = r.body?.string() ?: ""
        if (r.code !in 200..299) emptyList<String>() to "שגיאה ${r.code} מהספק"
        else {
            val data = JSONObject(txt).optJSONArray("data") ?: JSONArray()
            (0 until data.length()).mapNotNull { data.optJSONObject(it)?.optString("id") }
                .filter { it.isNotBlank() }.sorted() to ""
        }
    }
}.getOrElse { emptyList<String>() to "שגיאת רשת: ${it.message}" }

fun testModelSpeed(ctx: Context, base: String, key: String, model: String, vision: Boolean): String {
    RateLimitGuard.acquire(ctx, "השוואת מהירות")
    val t0 = System.currentTimeMillis()
    val content: Any = if (vision) JSONArray()
        .put(JSONObject().put("type", "text").put("text", "What color is this pixel? One word."))
        .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url",
            "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAUAQEAAAAAAAAAAAAAAAAAAAAA/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AvwH/2Q==")))
        else "Reply with the word ok."
    val body = JSONObject().put("model", model).put("stream", false).put("max_tokens", 16)
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
    if (!vision) body.put("tools", JSONArray(TOOLS_JSON)).put("tool_choice", "auto")
    return runCatching {
        val req = Request.Builder().url(apiBase(base) + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        Http.client.newCall(req).execute().use { r ->
            r.body?.string()
            "${System.currentTimeMillis() - t0}ms · HTTP ${r.code}" +
                if (r.code in 200..299) " ✓" else " ✗"
        }
    }.getOrElse { "${System.currentTimeMillis() - t0}ms · שגיאת רשת ✗" }
}

@Composable
fun App(ctx: Context) {
    val prefs = remember { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var tab by remember { mutableStateOf(0) }
    var apiKey by remember { mutableStateOf(runCatching { SecureKey.decrypt(prefs.getString("key", "") ?: "") }.getOrDefault("")) }
    var baseUrl by remember { mutableStateOf(prefs.getString("base", "https://integrate.api.nvidia.com/v1") ?: "") }
    var model by remember { mutableStateOf(prefs.getString("model", "nvidia/nemotron-3.5-super-vl-120b-a12b") ?: "") }
    var visionModel by remember { mutableStateOf(prefs.getString("vision_model", "nvidia/nemotron-3.5-super-vl-120b-a12b") ?: "") }
    var longModel by remember { mutableStateOf(prefs.getString("long_model", "") ?: "") }
    var codeModel by remember { mutableStateOf(prefs.getString("code_model", "") ?: "") }
    var modelRpm by remember { mutableStateOf(prefs.getInt("model_rpm", RateLimitGuard.DEFAULT_RPM).toString()) }
    var input by remember { mutableStateOf("") }
    val busy = AgentRunner.busy
    val msgs = remember { mutableStateListOf<Msg>() }
    val scope = rememberCoroutineScope()
    var tgOpen by remember { mutableStateOf(false) }
    var tgEnabled by remember { mutableStateOf(TelegramConfig.enabled(ctx)) }
    var tgToken by remember { mutableStateOf("") }
    var tgChatId by remember { mutableStateOf(
        TelegramConfig.chatId(ctx).takeIf { it != 0L }?.toString() ?: "") }
    var tgNote by remember { mutableStateOf("") }
    var manualOpen by remember { mutableStateOf(apiKey.isBlank()) }
    var noAsk by remember { mutableStateOf(prefs.getBoolean("no_ask", false)) }
    var visionModeSel by remember { mutableStateOf(visionMode(ctx)) }
    var modelDialog by remember { mutableStateOf(false) }
    var modelList by remember { mutableStateOf<List<String>>(emptyList()) }
    var modelError by remember { mutableStateOf("") }
    var modelSearch by remember { mutableStateOf("") }
    var modelTarget by remember { mutableStateOf("text") }
    var compareSel by remember { mutableStateOf<Set<String>>(emptySet()) }
    var compareResults by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var modelsLoading by remember { mutableStateOf(false) }
    // Chats room / projects (Room-backed, survive app close)
    var conversations by remember { mutableStateOf<List<ConversationEntity>>(emptyList()) }
    var projects by remember { mutableStateOf<List<ProjectEntity>>(emptyList()) }
    var activeConvId by remember { mutableStateOf(0L) }
    var selectedProjectId by remember { mutableStateOf<Long?>(null) }
    var sidebarOpen by remember {
        mutableStateOf(ctx.resources.configuration.screenWidthDp > 840) }
    var projectDialogFor by remember { mutableStateOf<ProjectEntity?>(null) }
    var projectDialogOpen by remember { mutableStateOf(false) }
    var projectFiles by remember { mutableStateOf<List<com.ohadapps.assistant.data.FileRefEntity>>(emptyList()) }
    // Feature flags
    var flagsOpen by remember { mutableStateOf(false) }
    var voiceIn by remember { mutableStateOf(FeatureFlags.voiceIn(ctx)) }
    var ttsOn by remember { mutableStateOf(FeatureFlags.tts(ctx)) }
    var autoModel by remember { mutableStateOf(FeatureFlags.autoModel(ctx)) }
    var codeMode by remember { mutableStateOf(FeatureFlags.codeMode(ctx)) }
    var longGoal by remember { mutableStateOf(FeatureFlags.longGoal(ctx)) }
    var autoRecipe by remember { mutableStateOf(FeatureFlags.autoRecipe(ctx)) }
    var checkpoint by remember { mutableStateOf(Checkpoints.load(ctx)) }
    var pendingAttachment by remember {
        mutableStateOf<Triple<Uri, String, String>?>(null) } // uri, name, mime
    var conversationFiles by remember {
        mutableStateOf<List<com.ohadapps.assistant.data.FileRefEntity>>(emptyList()) }
    var listening by remember { mutableStateOf(false) }
    var voiceNote by remember { mutableStateOf("") }

    fun refreshChats() {
        conversations = Store.conversations(ctx)
        projects = Store.projects(ctx)
        projectFiles = selectedProjectId?.takeIf { it > 0 }
            ?.let { Store.projectFiles(ctx, it) } ?: emptyList()
        conversationFiles = if (activeConvId > 0)
            Store.conversationFiles(ctx, activeConvId) else emptyList()
    }
    fun loadConversation(id: Long) {
        Store.setActiveConversation(ctx, id)
        activeConvId = id
        msgs.clear()
        Store.messages(ctx, id).forEach { msgs.add(Msg(it.role, it.text)) }
        refreshChats()
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        val pid = selectedProjectId?.takeIf { it > 0 }
        if (uri != null && pid != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            var display = uri.lastPathSegment ?: "קובץ"
            runCatching {
                ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) display = c.getString(idx) ?: display
                }
            }
            Store.addFileRef(ctx, pid, null, uri.toString(), display,
                ctx.contentResolver.getType(uri) ?: "")
            refreshChats()
        }
    }
    val chatFilePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val name = displayNameOf(ctx, uri)
            val mime = ctx.contentResolver.getType(uri) ?: ""
            pendingAttachment = Triple(uri, name, mime)
            // Pin to the active conversation (+ its project) right away, so
            // list_project_files / read_file can reach it by name later.
            val convId = Store.ensureActiveConversation(ctx)
            val pid = conversations.firstOrNull { it.id == convId }?.projectId
            Store.addFileRef(ctx, pid, convId, uri.toString(), name, mime)
            refreshChats()
        }
    }
    fun startListening() {
        listening = true; voiceNote = "מקשיב… דבר עברית"
        SpeechInput.listen(ctx,
            onResult = { text ->
                scope.launch { listening = false; voiceNote = ""; input = text }
            },
            onError = { err ->
                scope.launch { listening = false; voiceNote = err }
            })
    }
    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening()
        else voiceNote = "בלי הרשאת מיקרופון אי אפשר להקליט"
    }
    LaunchedEffect(Unit) {
        Audit.load(ctx)
        val id = Store.ensureActiveConversation(ctx)
        loadConversation(id)
    }
    // Refresh sidebar after a run finishes (title / order / telegram chats)
    LaunchedEffect(busy) { if (!busy) { refreshChats(); checkpoint = Checkpoints.load(ctx) } }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp)) {
        // Dynamic-Island style header pill
        Row(Modifier.align(Alignment.CenterHorizontally)
                .background(Color(0xFF2E4036), RoundedCornerShape(50))
                .padding(horizontal = 22.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("🌿", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.width(8.dp))
            Text("עוזר AI", style = MaterialTheme.typography.titleMedium, color = Color(0xFFF7FAF7))
            Spacer(Modifier.width(10.dp))
            Box(Modifier.size(8.dp).background(
                if (busy) Color(0xFFE8D9A8) else Color(0xFFB9D6C2), RoundedCornerShape(50)))
            Spacer(Modifier.width(6.dp))
            Text(if (busy) "עובד" else "מוכן", style = MaterialTheme.typography.labelMedium,
                color = Color(0xFFD6E4DA))
        }
        Spacer(Modifier.height(14.dp))
        // Bubble tab bar
        Row(Modifier.align(Alignment.CenterHorizontally)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(50))
                .padding(5.dp)) {
            listOf("צ׳אט", "הגדרות", "יומן").forEachIndexed { i, label ->
                Box(Modifier.background(
                        if (tab == i) MaterialTheme.colorScheme.primary else Color.Transparent,
                        RoundedCornerShape(50))
                    .clickable { tab = i }
                    .padding(horizontal = 22.dp, vertical = 9.dp)) {
                    Text(label, color = if (tab == i) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Gate.pending?.let { desc ->
            AlertDialog(onDismissRequest = { Gate.answer(false) },
                title = { Text("אישור פעולה") }, text = { Text(desc) },
                confirmButton = { Button(onClick = { Gate.answer(true) }) { Text("אשר") } },
                dismissButton = { OutlinedButton(onClick = { Gate.answer(false) }) { Text("דחה") } })
        }
        if (tab == 2) {
            LazyColumn(Modifier.weight(1f)) {
                items(Audit.log) { line -> Text(line, Modifier.padding(vertical = 2.dp)) }
            }
            if (Audit.log.isEmpty()) Text("היומן ריק")
            else OutlinedButton(onClick = { Audit.log.clear(); ctx.getSharedPreferences("audit", Context.MODE_PRIVATE).edit().remove("log").apply() }) { Text("נקה יומן") }
        } else if (tab == 1) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text("מודל נוכחי: $model", style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(10.dp))
            Row {
                OutlinedButton(shape = RoundedCornerShape(50),
                    onClick = { manualOpen = !manualOpen }) { Text("הכנס ידנית") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(shape = RoundedCornerShape(50), onClick = {
                    modelDialog = true; modelsLoading = true; modelError = ""
                    scope.launch(Dispatchers.IO) {
                        val (list, err) = fetchModels(baseUrl, apiKey.trim())
                        withContext(Dispatchers.Main) {
                            modelList = list; modelError = err; modelsLoading = false
                        }
                    }
                }) { Text("בחר מודל מהספק") }
            }
            if (modelDialog) {
                AlertDialog(onDismissRequest = { modelDialog = false },
                    title = { Text("מודלים מהספק") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Row {
                                listOf("text" to "טקסט", "vision" to "ראייה", "long" to "הקשר ארוך", "code" to "קוד").forEach { (t, label) ->
                                    Box(Modifier.padding(end = 6.dp)
                                        .background(if (modelTarget == t) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(50))
                                        .clickable { modelTarget = t }
                                        .padding(horizontal = 14.dp, vertical = 8.dp)) {
                                        Text(label, color = if (modelTarget == t) MaterialTheme.colorScheme.onPrimary
                                            else MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(modelSearch, { modelSearch = it },
                                label = { Text("חיפוש מודל") }, singleLine = true,
                                shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
                            if (modelsLoading) Text("טוען רשימת מודלים…")
                            if (modelError.isNotBlank()) Text(modelError)
                            Text("לחיצה בוחרת לתפקיד שנבחר למעלה. סמן עד 3 להשוואת מהירות (המדידות מזינות את הבחירה האוטומטית).",
                                style = MaterialTheme.typography.bodySmall)
                            modelList.filter { it.contains(modelSearch, true) }.take(60).forEach { id ->
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                    Checkbox(checked = id in compareSel, onCheckedChange = { on ->
                                        compareSel = if (on) (compareSel + id).take(3).toSet() else compareSel - id
                                    })
                                    Column(Modifier.weight(1f).clickable {
                                        when (modelTarget) {
                                            "vision" -> { visionModel = id
                                                prefs.edit().putString("vision_model", id).apply() }
                                            "long" -> { longModel = id
                                                prefs.edit().putString("long_model", id).apply() }
                                            "code" -> { codeModel = id
                                                prefs.edit().putString("code_model", id).apply() }
                                            else -> { model = id
                                                prefs.edit().putString("model", id).apply() }
                                        }
                                        modelDialog = false
                                    }) {
                                        Text(id, style = MaterialTheme.typography.bodyMedium)
                                        compareResults[id]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                    }
                                }
                            }
                            if (compareSel.isNotEmpty()) Button(shape = RoundedCornerShape(50), onClick = {
                                val sel = compareSel.toList(); val vision = modelTarget == "vision"
                                scope.launch(Dispatchers.IO) {
                                    val res = sel.associateWith { testModelSpeed(ctx, baseUrl, apiKey.trim(), it, vision) }
                                    res.forEach { (id, r) ->
                                        val ms = r.substringBefore("ms").trim().toLongOrNull() ?: 0L
                                        Store.recordBenchmark(ctx, id,
                                            if (vision) "vision" else "text", ms, r.contains("✓")) // feeds Auto Router
                                    }
                                    withContext(Dispatchers.Main) { compareResults = compareResults + res }
                                }
                            }) { Text("השווה מהירות (${compareSel.size})") }
                            Spacer(Modifier.height(24.dp))
                        }
                    },
                    confirmButton = { OutlinedButton(onClick = { modelDialog = false }) { Text("סגור") } })
            }
            Spacer(Modifier.height(8.dp))
            if (manualOpen) {
            OutlinedTextField(apiKey, { apiKey = it }, label = { Text("מפתח API") }, singleLine = true, shape = RoundedCornerShape(24.dp), visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(baseUrl, { baseUrl = it }, label = { Text("Base URL") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(model, { model = it }, label = { Text("מודל טקסט מהיר") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(visionModel, { visionModel = it }, label = { Text("מודל ראייה (צילום מסך / תמונה מצורפת)") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(longModel, { longModel = it }, label = { Text("מודל הקשר ארוך (ריק = כמו טקסט)") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(codeModel, { codeModel = it }, label = { Text("מודל קוד (ריק = כמו טקסט)") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(modelRpm, { modelRpm = it.filter { c -> c.isDigit() } }, label = { Text("מגבלת בקשות מודל לדקה (Rate Limit)") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Button(shape = RoundedCornerShape(50), onClick = {
                prefs.edit().putString("key", if (apiKey.isBlank()) "" else SecureKey.encrypt(apiKey.trim()))
                    .putString("base", baseUrl.trim()).putString("model", model.trim())
                    .putString("vision_model", visionModel.trim())
                    .putString("long_model", longModel.trim())
                    .putString("code_model", codeModel.trim())
                    .putInt("model_rpm", modelRpm.toIntOrNull()?.coerceIn(1, 600)
                        ?: RateLimitGuard.DEFAULT_RPM).apply()
                tab = 0
            }) { Text("שמור") }
            Text("המפתח מוצפן ב־Android Keystore ולא נשמר כטקסט גלוי.")
            }
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(50))
                    .padding(horizontal = 18.dp, vertical = 8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("אל תשאל אותי", style = MaterialTheme.typography.titleMedium)
                    Text("בלי בקשות אישור — רק סימון לחיצה על המסך. חסימת בנקים נשארת.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = noAsk, onCheckedChange = {
                    noAsk = it; prefs.edit().putBoolean("no_ask", it).apply()
                })
            }
            Spacer(Modifier.height(12.dp))
            Column(modifier = Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(28.dp))
                    .padding(horizontal = 18.dp, vertical = 12.dp)) {
                Text("צילומי מסך / ראייה", style = MaterialTheme.typography.titleMedium)
                Text(when (visionModeSel) {
                    "tree" -> "עץ מהיר בלבד: מבנה מסך בלבד, בלי תמונה — הכי מהיר."
                    "always" -> "תמיד: צילום אחרי תחילת המשימה ואחרי פעולות, מוצלב עם העץ — מדויק, איטי יותר."
                    else -> "ראייה חכמה אוטומטית בגיבוי: צילום רק כשהעץ ריק/דליל או אחרי שתי לחיצות שנכשלו."
                }, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Row {
                    listOf("tree" to "עץ מהיר בלבד", "smart" to "ראייה חכמה", "always" to "תמיד").forEach { (mode, label) ->
                        Box(Modifier.padding(end = 6.dp)
                            .background(if (visionModeSel == mode) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(50))
                            .clickable { visionModeSel = mode; prefs.edit().putString("vision_mode", mode).apply() }
                            .padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Text(label, color = if (visionModeSel == mode) MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Column(modifier = Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(28.dp))
                    .padding(horizontal = 18.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { flagsOpen = !flagsOpen }) {
                    Column(Modifier.weight(1f)) {
                        Text("פיצ׳רים וקול", style = MaterialTheme.typography.titleMedium)
                        Text("מתגי הפעלה: קול, הקראה, טלגרם, מודל אוטומטי, מצב קוד, צילומים, אישורים",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text(if (flagsOpen) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                }
                if (flagsOpen) {
                    @Composable
                    fun FlagRow(title: String, sub: String, checked: Boolean,
                                onChange: (Boolean) -> Unit) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(title, style = MaterialTheme.typography.bodyLarge)
                                Text(sub, style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(checked = checked, onCheckedChange = onChange)
                        }
                    }
                    FlagRow("קול נכנס 🎤", "מיקרופון בצ׳אט ובאי הצף (עברית he-IL)", voiceIn) {
                        voiceIn = it; FeatureFlags.set(ctx, FeatureFlags.VOICE_IN, it)
                        if (!it) { SpeechInput.cancel(); listening = false }
                    }
                    FlagRow("הקראת תשובות 🔊", "הקראה בעברית של תשובות העוזר; עצור עוצר גם הקראה", ttsOn) {
                        ttsOn = it; FeatureFlags.set(ctx, FeatureFlags.TTS, it)
                        if (!it) Tts.stop()
                    }
                    FlagRow("טלגרם", "שליטה מרחוק מהאייפון (פרטים במקטע טלגרם למטה)", tgEnabled) { on ->
                        tgEnabled = on
                        TelegramConfig.save(ctx, on, tgChatId.toLongOrNull() ?: 0L,
                            tgToken.ifBlank { null })
                        if (on) RemoteControlService.start(ctx) else RemoteControlService.stop(ctx)
                    }
                    FlagRow("בחירת מודל אוטומטית", "כבוי = ידני לכל תפקיד, כשלון עוצר ומדווח. דלוק = בחירה לפי מדידות במכשיר, עם הודעה על כל בחירה/מעבר", autoModel) {
                        autoModel = it; FeatureFlags.set(ctx, FeatureFlags.AUTO_MODEL, it)
                    }
                    FlagRow("מצב קוד", "בקשות הולכות למודל הקוד, בלוקי קוד בצ׳אט עם העתק/שמור לקובץ בפרויקט (בלי IDE/קומפיילר)", codeMode) {
                        codeMode = it; FeatureFlags.set(ctx, FeatureFlags.CODE_MODE, it)
                    }
                    FlagRow("מצב מטרה ארוכה", "תקציב צעדים מורחב, זיהוי תקיעה, ונקודת המשך ששורדת סגירת אפליקציה", longGoal) {
                        longGoal = it; FeatureFlags.set(ctx, FeatureFlags.LONG_GOAL, it)
                    }
                    FlagRow("שמירת מתכון אוטומטית", "אחרי משימה מורכבת שאומתה: דלוק = נשמר לבד, כבוי = הצעה שקטה לאישור בהגדרות", autoRecipe) {
                        autoRecipe = it; FeatureFlags.set(ctx, FeatureFlags.AUTO_RECIPE, it)
                    }
                    FlagRow("צילומי מסך", "כבוי = עץ מהיר בלבד; דלוק = ראייה חכמה (פירוט למעלה)",
                        visionModeSel != "tree") { on ->
                        visionModeSel = if (on) "smart" else "tree"
                        prefs.edit().putString("vision_mode", visionModeSel).apply()
                    }
                    FlagRow("אל תשאל אותי", "בלי בקשות אישור — חסימת בנקים נשארת תמיד", noAsk) {
                        noAsk = it; prefs.edit().putBoolean("no_ask", it).apply()
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Column(modifier = Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(28.dp))
                    .padding(horizontal = 18.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { tgOpen = !tgOpen }) {
                    Column(Modifier.weight(1f)) {
                        Text("שליטה מרחוק (טלגרם)", style = MaterialTheme.typography.titleMedium)
                        Text(if (tgEnabled) "פעיל — הבוט מאזין לפקודות מהאייפון"
                             else "כבוי — שלט רחוק פרטי דרך בוט טלגרם",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text(if (tgOpen) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                }
                if (tgOpen) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()) {
                        Text("הפעל האזנה", Modifier.weight(1f))
                        Switch(checked = tgEnabled, onCheckedChange = { on ->
                            tgEnabled = on
                            TelegramConfig.save(ctx, on, tgChatId.toLongOrNull() ?: 0L,
                                tgToken.ifBlank { null })
                            if (on) RemoteControlService.start(ctx) else RemoteControlService.stop(ctx)
                        })
                    }
                    OutlinedTextField(tgToken, { tgToken = it }, singleLine = true,
                        shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text(if (TelegramConfig.hasToken(ctx))
                            "Telegram Bot Token (שמור ומוסתר — הזן לשינוי)"
                            else "Telegram Bot Token") })
                    OutlinedTextField(tgChatId, { tgChatId = it.filter { c -> c.isDigit() || c == '-' } },
                        singleLine = true, shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Allowed Chat ID (מספרי בלבד)") })
                    Spacer(Modifier.height(8.dp))
                    Row {
                        Button(shape = RoundedCornerShape(50), onClick = {
                            TelegramConfig.save(ctx, tgEnabled,
                                tgChatId.toLongOrNull() ?: 0L, tgToken.ifBlank { null })
                            tgToken = ""
                            if (tgEnabled) {
                                RemoteControlService.stop(ctx); RemoteControlService.start(ctx)
                                scope.launch(Dispatchers.IO) { registerTelegramCommands(ctx) }
                            }
                            tgNote = "נשמר ✓ הטוקן מוצפן ב־Keystore."
                        }) { Text("שמור טלגרם") }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(shape = RoundedCornerShape(50), onClick = {
                            val chat = tgChatId.toLongOrNull() ?: 0L
                            val entered = tgToken.trim()
                            tgNote = "שולח הודעת בדיקה…"
                            scope.launch(Dispatchers.IO) {
                                val token = entered.ifBlank { TelegramConfig.token(ctx) }
                                val ok = token.isNotBlank() && chat != 0L &&
                                    TelegramApi.sendMessage(token, chat,
                                        "הודעת בדיקה מעוזר AI 🌿 החיבור עובד.")
                                withContext(Dispatchers.Main) {
                                    tgNote = if (ok) "הודעת הבדיקה נשלחה ✓ בדוק בטלגרם."
                                        else "השליחה נכשלה — בדוק טוקן ו־Chat ID."
                                }
                            }
                        }) { Text("שלח הודעת בדיקה") }
                    }
                    if (tgNote.isNotBlank()) Text(tgNote, style = MaterialTheme.typography.bodySmall)
                    Text("רק ה־Chat ID הזה יכול לפקד; כל השאר מתעלמים מהם לגמרי. " +
                        "כדי שההאזנה לא תיעצר ברקע, החרג את האפליקציה מאופטימיזציית סוללה " +
                        "בהגדרות סמסונג (סוללה ← Unrestricted / ללא הגבלה).",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Spacer(Modifier.height(16.dp))
            var recipeEntries by remember { mutableStateOf(Recipes.load(ctx)) }
            Text("מתכונים מקומיים", style = MaterialTheme.typography.titleMedium)
            Text("ביטוי מדויק מריץ צעדים מקומית בלי קריאות מודל בין צעדים. עד 30, בלי אפליקציות רגישות.",
                style = MaterialTheme.typography.bodySmall)
            var pendingRecipe by remember { mutableStateOf(PendingRecipe.load(ctx)) }
            pendingRecipe?.let { pr ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(18.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("הצעת מתכון מהמשימה האחרונה: ${pr.name}")
                        Text("${pr.steps.size} צעדים בטוחים לפי טקסט נראה — לשמור?",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Button(shape = RoundedCornerShape(50), onClick = {
                        if (Recipes.add(ctx, pr)) recipeEntries = Recipes.load(ctx)
                        PendingRecipe.clear(ctx); pendingRecipe = null
                    }) { Text("שמור") }
                    Spacer(Modifier.width(6.dp))
                    OutlinedButton(shape = RoundedCornerShape(50), onClick = {
                        PendingRecipe.clear(ctx); pendingRecipe = null
                    }) { Text("דחה") }
                }
            }
            if (recipeEntries.isEmpty()) Text("אין מתכונים.")
            else recipeEntries.forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(18.dp))
                        .padding(horizontal = 14.dp, vertical = 7.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name)
                        Text(r.triggers.joinToString(" · ") + " — ${r.steps.size} צעדים",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(shape = RoundedCornerShape(50), onClick = {
                        Recipes.delete(ctx, r.name); recipeEntries = Recipes.load(ctx)
                    }) { Text("מחק") }
                }
            }
            Spacer(Modifier.height(16.dp))
            var memoryEntries by remember { mutableStateOf(AgentMemory.load(ctx)) }
            Text("זיכרון הסוכן", style = MaterialTheme.typography.titleMedium)
            Text("מה שהסוכן למד במכשיר: שמות אפליקציות, תהליכים שהצליחו והעדפות. בלי מידע רגיש.",
                style = MaterialTheme.typography.bodySmall)
            if (memoryEntries.isEmpty()) Text("הזיכרון ריק עדיין.")
            else memoryEntries.forEach { entry ->
                Text("• $entry", Modifier.fillMaxWidth().padding(vertical = 2.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(18.dp))
                    .padding(horizontal = 14.dp, vertical = 7.dp))
            }
            if (memoryEntries.isNotEmpty()) OutlinedButton(shape = RoundedCornerShape(50), onClick = {
                AgentMemory.clear(ctx); memoryEntries = emptyList()
            }) { Text("נקה זיכרון") }
            Spacer(Modifier.height(16.dp))
            Text(if (AssistantAccessibilityService.instance != null) "שירות נגישות: פעיל ✓" else "שירות נגישות: כבוי")
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("פתח הגדרות נגישות") }
            Spacer(Modifier.height(12.dp))
            Text("אי צף 🌿 — פס למעלה במרכז, לחיצה מרחיבה אותו להקלדה בלי לפתוח את האפליקציה (לחיצה ארוכה עליו סוגרת)")
            Row {
                OutlinedButton(onClick = {
                    if (!android.provider.Settings.canDrawOverlays(ctx)) {
                        ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } else ctx.startService(Intent(ctx, OverlayService::class.java))
                }, Modifier.padding(end = 8.dp)) { Text("הפעל אי צף") }
                OutlinedButton(onClick = { ctx.stopService(Intent(ctx, OverlayService::class.java)) }) { Text("כבה אי צף") }
            }
            Spacer(Modifier.height(64.dp))
            }
        } else {
          BoxWithConstraints(Modifier.weight(1f)) {
            val wide = maxWidth > 840.dp
            Row(Modifier.fillMaxSize()) {
            if (sidebarOpen && (wide || true)) {
                ChatSidebar(
                    conversations = conversations,
                    projects = projects,
                    activeConversationId = activeConvId,
                    selectedProjectId = selectedProjectId,
                    projectFiles = projectFiles,
                    onSelectProject = { selectedProjectId = it; refreshChats() },
                    onNewConversation = {
                        val pid = selectedProjectId?.takeIf { it > 0 }
                        val id = Store.newConversation(ctx, pid)
                        loadConversation(id)
                        if (!wide) sidebarOpen = false
                    },
                    onOpenConversation = { c ->
                        loadConversation(c.id)
                        if (!wide) sidebarOpen = false
                    },
                    onDeleteConversation = { c ->
                        Store.deleteConversation(ctx, c.id)
                        loadConversation(Store.ensureActiveConversation(ctx))
                    },
                    onNewProject = { projectDialogFor = null; projectDialogOpen = true },
                    onEditProject = { p -> projectDialogFor = p; projectDialogOpen = true },
                    onAttachFile = { filePicker.launch(arrayOf("*/*")) },
                    onDeleteFile = { f -> Store.deleteFileRef(ctx, f.id); refreshChats() },
                    modifier = Modifier.width(if (wide) 320.dp else 280.dp)
                        .padding(end = 14.dp))
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(shape = RoundedCornerShape(50),
                    onClick = { sidebarOpen = !sidebarOpen; refreshChats() }) {
                    Text(if (sidebarOpen) "הסתר שיחות" else "☰ שיחות")
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(conversations.firstOrNull { it.id == activeConvId }?.title
                        ?: "שיחה", style = MaterialTheme.typography.titleMedium)
                    projects.firstOrNull { p ->
                        p.id == conversations.firstOrNull { it.id == activeConvId }?.projectId
                    }?.let { Text("📁 " + it.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary) }
                }
            }
            Spacer(Modifier.height(8.dp))
            if (apiKey.isBlank()) {
                Card(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("ברוך הבא 🌿", style = MaterialTheme.typography.titleMedium)
                        Text("1. הדבק מפתח API בהגדרות\n2. הפעל נגישות כדי שאוכל לקרוא מסך ולפעול\n3. כל פעולה רגישה תבקש את אישורך")
                    }
                }
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(msgs) { m ->
                    val isUser = m.role == "user"
                    Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = if (isUser) Arrangement.Start else Arrangement.End) {
                        Column(Modifier.fillMaxWidth(if (m.role == "step") 0.72f else 0.82f)
                            .background(when (m.role) {
                                "user" -> MaterialTheme.colorScheme.primary
                                "step" -> MaterialTheme.colorScheme.surfaceVariant
                                else -> MaterialTheme.colorScheme.surface },
                                RoundedCornerShape(
                                    topStart = 26.dp, topEnd = 26.dp,
                                    bottomStart = if (isUser) 8.dp else 26.dp,
                                    bottomEnd = if (isUser) 26.dp else 8.dp))
                            .padding(horizontal = 16.dp, vertical = 11.dp)) {
                            Text(when(m.role){"user"->"אתה";"step"->"כלי";else->"עוזר"},
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isUser) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.75f)
                                    else MaterialTheme.colorScheme.secondary)
                            if (!isUser && hasCodeBlock(m.text)) {
                                // Stage 7: fenced code -> clean LTR monospace
                                // box with copy + save-to-project.
                                var codeIdx = 0
                                parseCodeBlocks(m.text).forEach { seg ->
                                    when (seg) {
                                        is CodeSegment.Text -> Text(seg.text,
                                            color = MaterialTheme.colorScheme.onSurface)
                                        is CodeSegment.Code -> {
                                            codeIdx++
                                            val idx = codeIdx
                                            CodeBlockView(seg.language, seg.code,
                                                onCopyNote = { note ->
                                                    msgs.add(Msg("step", note)) },
                                                onSave = {
                                                    val name = codeFileName(
                                                        seg.language, idx)
                                                    val file = writeProjectTextFile(
                                                        ctx, name, seg.code)
                                                    val convId =
                                                        Store.activeConversationId(ctx)
                                                    val pid = Store.activeProjectId(ctx)
                                                        .takeIf { it > 0 }
                                                    Store.addFileRef(ctx, pid,
                                                        convId.takeIf { it > 0 },
                                                        Uri.fromFile(file).toString(),
                                                        file.name, "text/plain")
                                                    Audit.add(ctx,
                                                        "מצב קוד: נשמר בלוק קוד לקובץ ${file.name}")
                                                    msgs.add(Msg("step",
                                                        "📎 נוצר קובץ: ${file.name}"))
                                                    refreshChats()
                                                })
                                        }
                                    }
                                }
                            } else {
                                Text(m.text, color = if (isUser) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurface)
                            }
                            // Attached/created file card with open/share.
                            val fileName = Regex("📎 (?:קובץ מצורף|תמונה מצורפת|נוצר קובץ): ([^\\n(]+)")
                                .find(m.text)?.groupValues?.get(1)?.trim()
                            val fileRef = fileName?.let { n ->
                                (conversationFiles + projectFiles)
                                    .firstOrNull { it.displayName == n } }
                            if (fileRef != null) {
                                Row(Modifier.padding(top = 6.dp)) {
                                    OutlinedButton(shape = RoundedCornerShape(50),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                                        onClick = {
                                            val i = openFileIntent(ctx, fileRef.uri, fileRef.mimeType)
                                            if (i != null) runCatching { ctx.startActivity(i) }
                                        }) { Text("פתח") }
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedButton(shape = RoundedCornerShape(50),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                                        onClick = {
                                            val i = shareFileIntent(ctx, fileRef.uri,
                                                fileRef.mimeType, fileRef.displayName)
                                            if (i != null) runCatching { ctx.startActivity(i) }
                                        }) { Text("שתף") }
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedButton(shape = RoundedCornerShape(50),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                                        onClick = {
                                            msgs.add(Msg("step",
                                                "שולח לטלגרם: ${fileRef.displayName}…"))
                                            scope.launch(Dispatchers.IO) {
                                                val result =
                                                    sendFileRefToTelegram(ctx, fileRef)
                                                withContext(Dispatchers.Main) {
                                                    msgs.add(Msg("step", result))
                                                }
                                            }
                                        }) { Text("שלח לטלגרם") }
                                }
                            }
                        }
                    }
                }
            }
            if (PlanState.steps.isNotEmpty()) {
                Card(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text("תוכנית", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary)
                        Text(PlanState.render(), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedButton(onClick = { AgentRunner.stop() }) { Text("עצור") }
            }
            if (voiceNote.isNotBlank())
                Text(voiceNote, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary)
            checkpoint?.takeIf { !busy }?.let { cp ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(24.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("מטרה לא גמורה: ${cp.goal.take(80)}",
                            style = MaterialTheme.typography.bodyMedium)
                        Text("הושלמו ${cp.doneSteps.size} מתוך ${cp.plan.size} שלבים — אפשר להמשיך מאיפה שעצרנו.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Button(shape = RoundedCornerShape(50), onClick = {
                        val resume = "המשך את המטרה: ${cp.goal}" +
                            if (cp.doneSteps.isNotEmpty())
                                ". כבר הושלם ואומת: " + cp.doneSteps.joinToString(", ") +
                                ". המשך מהשלב הבא ואמת כל שלב." else ""
                        msgs.add(Msg("user", resume))
                        val started = AgentRunner.start(ctx, msgs.toList(),
                            onStep = { step -> scope.launch { msgs.add(Msg("step", step)) } },
                            onDone = { reply, cancelled -> scope.launch {
                                msgs.add(if (cancelled) Msg("step", "הופסק על ידי המשתמש")
                                         else Msg("assistant", reply))
                                checkpoint = Checkpoints.load(ctx); refreshChats()
                            } })
                        if (!started) msgs.add(Msg("step", "עסוק במשימה קודמת — עצור אותה קודם"))
                    }) { Text("המשך מטרה") }
                    Spacer(Modifier.width(6.dp))
                    OutlinedButton(shape = RoundedCornerShape(50), onClick = {
                        Checkpoints.clear(ctx); checkpoint = null
                    }) { Text("מחק") }
                }
            }
            pendingAttachment?.let { (_, name, mime) ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(50))
                        .padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text("📎 $name" + when (attachmentKind(mime, name)) {
                        AttachmentKind.PDF -> " · PDF (בלי חילוץ טקסט)"
                        AttachmentKind.IMAGE -> " · תמונה (תנותח במודל הראייה)"
                        AttachmentKind.TEXT -> " · טקסט"
                        AttachmentKind.OTHER -> " · יצורף בלבד"
                    }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                        onClick = { pendingAttachment = null }) { Text("הסר ✕") }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(shape = RoundedCornerShape(50), enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                    onClick = { chatFilePicker.launch(arrayOf("*/*")) }) { Text("📎") }
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(input, { input = it }, label = { Text("הודעה") },
                    shape = RoundedCornerShape(50), modifier = Modifier.weight(1f))
                if (voiceIn) {
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(shape = RoundedCornerShape(50),
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        onClick = {
                            if (listening) {
                                SpeechInput.cancel(); listening = false; voiceNote = ""
                            } else if (SpeechInput.hasPermission(ctx)) startListening()
                            else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                        }) { Text(if (listening) "⏹ מקשיב" else "🎤") }
                }
                if (ttsOn) {
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                        onClick = { Tts.stop() }) { Text("🔇") }
                }
                Spacer(Modifier.width(8.dp))
                Button(enabled = !busy && (input.isNotBlank() || pendingAttachment != null),
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
                    onClick = {
                    val text = input.trim(); input = ""
                    val attach = pendingAttachment; pendingAttachment = null
                    fun launchAgent(fullText: String) {
                        msgs.add(Msg("user", fullText))
                        val started = AgentRunner.start(ctx, msgs.toList(),
                            onStep = { step -> scope.launch { msgs.add(Msg("step", step)) } },
                            onDone = { reply, cancelled -> scope.launch {
                                msgs.add(if (cancelled) Msg("step", "הופסק על ידי המשתמש")
                                         else Msg("assistant", reply))
                                refreshChats()
                            } })
                        if (!started) msgs.add(Msg("step", "עסוק במשימה קודמת — עצור אותה קודם"))
                        else refreshChats()
                    }
                    if (attach == null) launchAgent(text)
                    else scope.launch(Dispatchers.IO) {
                        val (uri, name, mime) = attach
                        val kind = attachmentKind(mime, name)
                        val content = when (kind) {
                            AttachmentKind.TEXT -> readUriText(ctx, uri)
                            AttachmentKind.IMAGE -> analyzeAttachedImage(
                                ctx, baseUrl, apiKey.trim(), uri, mime,
                                text.ifBlank { "תאר את התמונה בעברית בקצרה." })
                            else -> null
                        }
                        val full = text.ifBlank { "מה יש בקובץ המצורף?" } +
                            attachmentContextBlock(name, kind, content)
                        withContext(Dispatchers.Main) { launchAgent(full) }
                    }
                }) { Text("שלח") }
            }
            } // chat column
            } // row
          } // BoxWithConstraints
        }
        if (projectDialogOpen) {
            ProjectDialog(
                existing = projectDialogFor,
                onDismiss = { projectDialogOpen = false },
                onSave = { name, instructions ->
                    val existing = projectDialogFor
                    if (existing == null) {
                        val id = Store.createProject(ctx, name, instructions)
                        selectedProjectId = id
                    } else {
                        Store.updateProject(ctx, existing.copy(
                            name = name, instructions = instructions))
                    }
                    projectDialogOpen = false
                    refreshChats()
                },
                onDelete = projectDialogFor?.let { p -> {
                    Store.deleteProject(ctx, p.id)
                    if (selectedProjectId == p.id) selectedProjectId = null
                    projectDialogOpen = false
                    refreshChats()
                } })
        }
    }
}



// Stage 7 code block: monospace, always LTR, sage-tinted clean box.
@Composable
fun CodeBlockView(language: String, code: String,
                  onCopyNote: (String) -> Unit, onSave: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant,
                RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(language.ifBlank { "קוד" },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f))
            OutlinedButton(shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                onClick = {
                    clipboard.setText(AnnotatedString(code))
                    onCopyNote("הקוד הועתק ✓")
                }) { Text("העתק") }
            Spacer(Modifier.width(6.dp))
            OutlinedButton(shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                onClick = onSave) { Text("שמור לקובץ") }
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(code, fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState()))
        }
    }
}

// Small persistent on-device agent memory: app names/locations, successful
// flows, user preferences. No sensitive data (blocked keywords), capped.
object AgentMemory {
    private val BLOCKED_WORDS = listOf("סיסמה", "password", "מפתח", "api key", "otp", "קוד אימות",
        "בנק", "bank", "אשראי", "credit", "תעודת זהות", "חשבון")
    fun load(ctx: Context): List<String> =
        ctx.getSharedPreferences("memory", Context.MODE_PRIVATE)
            .getString("entries", "")?.lines()?.filter { it.isNotBlank() } ?: emptyList()
    fun add(ctx: Context, entry: String): Boolean {
        val e = entry.trim().replace("\n", " ").take(200)
        if (e.isBlank() || BLOCKED_WORDS.any { it in e.lowercase() }) return false
        val cur = load(ctx).filter { it != e }
        val next = (cur + e).takeLast(50)
        ctx.getSharedPreferences("memory", Context.MODE_PRIVATE).edit()
            .putString("entries", next.joinToString("\n")).apply()
        return true
    }
    fun clear(ctx: Context) = ctx.getSharedPreferences("memory", Context.MODE_PRIVATE)
        .edit().remove("entries").apply()
    fun promptBlock(ctx: Context): String {
        val entries = load(ctx)
        if (entries.isEmpty()) return ""
        return " זיכרון מהמכשיר (מה שלמדת בעבר, השתמש בזה): " + entries.joinToString("; ") + "."
    }
}


// ---- Local recipes: exact trigger match runs steps locally, no LLM between
// steps. Steps address controls by text/contentDescription, never stored
// indices or pixels. Blocked/sensitive targets are refused. Max 30.
data class Recipe(val name: String, val triggers: List<String>, val pkg: String,
                  val steps: List<JSONObject>)
object Recipes {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("recipes", Context.MODE_PRIVATE)
    fun load(ctx: Context): List<Recipe> {
        val pr = prefs(ctx)
        if (!pr.getBoolean("seeded", false)) {
            saveAll(ctx, defaults()); pr.edit().putBoolean("seeded", true).apply()
        }
        val arr = runCatching { JSONArray(pr.getString("list", "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val tr = o.optJSONArray("triggers") ?: JSONArray()
            val st = o.optJSONArray("steps") ?: JSONArray()
            Recipe(o.optString("name"), (0 until tr.length()).map { tr.optString(it) },
                o.optString("package"), (0 until st.length()).mapNotNull { st.optJSONObject(it) })
        }
    }
    fun defaults() = listOf(
        Recipe("פתח פתקים", listOf("פתח פתקים", "open notes"), "com.samsung.android.app.notes",
            listOf(JSONObject().put("action", "launch"))),
        Recipe("פתח יוטיוב", listOf("פתח יוטיוב", "open youtube"), "com.google.android.youtube",
            listOf(JSONObject().put("action", "launch"))),
        Recipe("פתח גלריה", listOf("פתח גלריה", "open gallery"), "com.sec.android.gallery3d",
            listOf(JSONObject().put("action", "launch"))))
    fun saveAll(ctx: Context, list: List<Recipe>) {
        val arr = JSONArray()
        list.take(30).forEach { r -> arr.put(JSONObject().put("name", r.name)
            .put("triggers", JSONArray(r.triggers)).put("package", r.pkg)
            .put("steps", JSONArray(r.steps))) }
        prefs(ctx).edit().putString("list", arr.toString()).apply()
    }
    fun delete(ctx: Context, name: String) = saveAll(ctx, load(ctx).filter { it.name != name })
    fun add(ctx: Context, r: Recipe): Boolean {
        if (!isSafeRecipe(r)) return false
        val cur = load(ctx).filter { it.name != r.name }
        if (cur.size >= 30) return false
        saveAll(ctx, cur + r); return true
    }
    fun exactMatch(ctx: Context, goal: String): Recipe? =
        load(ctx).firstOrNull { r -> r.triggers.any { normalizeTrigger(it) == normalizeTrigger(goal) } }
}
fun normalizeTrigger(t: String) = t.trim().lowercase().trim('.', '!', '?')
fun isSafeRecipe(r: Recipe): Boolean {
    if (BLOCKED.any { it in r.pkg.lowercase() }) return false
    if (r.steps.isEmpty() || r.steps.size > 8) return false
    return r.steps.all { st ->
        st.optString("action") in listOf("launch", "click_text", "type_text", "scroll", "back", "home", "wait") &&
        BLOCKED.none { it in st.toString().lowercase() }
    }
}
suspend fun runRecipe(ctx: Context, r: Recipe, onStep: (String) -> Unit): String? {
    if (!isSafeRecipe(r)) return null
    onStep("מריץ מתכון מקומי: ${r.name}…")
    for ((i, st) in r.steps.withIndex()) {
        kotlinx.coroutines.currentCoroutineContext().let {
            if (!it.isActive) return null }
        val res = when (st.optString("action")) {
            "launch" -> executeTool(ctx, "launch_app", JSONObject().put("name", r.pkg))
            "click_text" -> {
                val svc = AssistantAccessibilityService.instance ?: return null
                svc.readScreen()
                val want = st.optString("text")
                val node = AssistantAccessibilityService.lastNodes.firstOrNull {
                    it.text.equals(want, true) || it.desc.equals(want, true) }
                    ?: AssistantAccessibilityService.lastNodes.firstOrNull {
                        it.text.contains(want, true) || it.desc.contains(want, true) }
                    ?: return null
                executeTool(ctx, "click_element", JSONObject().put("index", node.index))
            }
            "type_text" -> executeTool(ctx, "type_text", JSONObject().put("text", st.optString("text")))
            "scroll" -> executeTool(ctx, "scroll", JSONObject().put("direction", st.optString("direction", "down")))
            "back" -> executeTool(ctx, "press_back", JSONObject())
            "home" -> executeTool(ctx, "press_home", JSONObject())
            "wait" -> { kotlinx.coroutines.delay(st.optLong("ms", 500).coerceIn(0, 1500)); "המתנה" }
            else -> return null
        }
        Audit.add(ctx, "מתכון ${r.name} שלב ${i + 1}: ${res.take(120)}")
        if (res.startsWith("המשתמש דחה") || res.startsWith("חסום") || res.contains("נכשל") ||
            res.startsWith("לא נמצאה")) return null
    }
    Audit.add(ctx, "מתכון ${r.name} הושלם מקומית, חסך ~${r.steps.size} קריאות מודל")
    return "בוצע מקומית לפי מתכון: ${r.name} ✓"
}

// ---- Plan decomposition (plan-and-execute + per-step verification) ----
// Pattern from major agents: planner breaks the request into a visible
// checklist where each step carries observable evidence; executor works in
// order; code verifies evidence against the real screen tree before a step
// may be marked done; a final gate compares against the original request.
data class PlanStep(val title: String, val verify: String,
                    var status: String = "pending", var attempts: Int = 0, var evidence: String = "")

object PlanState {
    var goal by mutableStateOf("")
    var steps by mutableStateOf<List<PlanStep>>(emptyList())
    fun start(g: String, list: List<PlanStep>) {
        goal = g
        steps = list.mapIndexed { i, st -> if (i == 0) st.copy(status = "active") else st }
    }
    fun clear() { goal = ""; steps = emptyList() }
    fun render(): String = steps.mapIndexed { i, st ->
        val mark = when (st.status) { "done" -> "☑"; "active" -> "▶"; "failed" -> "✗"; else -> "☐" }
        "$mark ${i + 1}. ${st.title}"
    }.joinToString("\n")
    fun incomplete() = steps.filter { it.status == "pending" || it.status == "active" }
    fun mark(ctx: Context, index: Int, status: String, evidence: String): String {
        val st = steps.getOrNull(index) ?: return "אין שלב $index בתוכנית."
        val updated = steps.map { it.copy() }.toMutableList()
        val cur = updated[index]
        if (status == "failed") {
            cur.attempts++
            if (cur.attempts >= 3) {
                cur.status = "failed"; steps = updated
                Audit.add(ctx, "שלב נכשל סופית: ${cur.title}")
                return "השלב '${cur.title}' סומן כנכשל אחרי ${cur.attempts} ניסיונות. המשך לשאר השלבים ודווח על כך בכנות בסוף."
            }
            cur.status = "active"; steps = updated
            return "השלב '${cur.title}' לא הצליח (ניסיון ${cur.attempts}/3). קרא מסך, נסה דרך אחרת, ואז סמן שוב."
        }
        // Deterministic verification: quoted exact text in the step's verify
        // criterion must really be visible in the accessibility tree now.
        val quoted = Regex("['\u05F3\u2018]([^'\u05F3\u2019]{1,60})['\u05F3\u2019]")
            .findAll(cur.verify).map { it.groupValues[1].trim() }.filter { it.isNotBlank() }.toList()
        if (quoted.isNotEmpty()) {
            val svc = AssistantAccessibilityService.instance
            val screen = svc?.readScreen() ?: ""
            if (quoted.none { screen.contains(it, ignoreCase = true) }) {
                cur.attempts++
                if (cur.attempts >= 3) {
                    cur.status = "failed"; steps = updated
                    Audit.add(ctx, "אימות נכשל סופית: ${cur.title} (חסר '${quoted.first()}')")
                    return "אימות נכשל סופית: הטקסט '${quoted.first()}' לא מופיע על המסך. השלב סומן כנכשל; דווח על כך בכנות."
                }
                cur.status = "active"; steps = updated
                Audit.add(ctx, "אימות נכשל: ${cur.title} (חסר '${quoted.first()}'), ניסיון ${cur.attempts}")
                return "אימות נכשל: הטקסט '${quoted.first()}' לא מופיע על המסך כרגע, אז השלב לא הושלם. קרא מסך, תקן את החסר (למשל הקלד את הכותרת/התוכן), ורק אז סמן שוב. ניסיון ${cur.attempts}/3."
            }
        } else if (evidence.isBlank()) {
            return "חסרה ראיה. קרא מסך וסמן שוב עם evidence קצר מה ראית."
        }
        cur.status = "done"; cur.evidence = evidence.take(160)
        val next = updated.indexOfFirst { it.status == "pending" }
        if (next >= 0) updated[next].status = "active"
        steps = updated
        Audit.add(ctx, "שלב אומת ✓: ${cur.title} — ${cur.evidence}")
        return if (next >= 0) "שלב ${index + 1} אומת ✓. השלב הבא: ${updated[next].title}. בצע אותו, אמת מהעץ המצורף לתוצאה, וסמן mark_step."
               else "שלב ${index + 1} אומת ✓. כל השלבים הושלמו ואומתו. עכשיו בדוק מול הבקשה המקורית וסיים בתשובה קצרה."
    }
}

val DEVICE_TASK_WORDS = listOf("פתח", "תפתח", "צור", "תיצור", "הוסף", "תוסיף", "כתוב", "תכתוב",
    "שים", "תשים", "הקלד", "לחץ", "תלחץ", "שלח", "תשלח", "חפש", "תחפש", "קבע", "תקבע",
    "הפעל", "סגור", "מחק", "ערוך", "שנה", "open", "create", "add", "write", "type", "send", "click")
fun looksLikeDeviceTask(text: String) = DEVICE_TASK_WORDS.any { text.contains(it, ignoreCase = true) }

// One-step requests skip the planner call entirely; anything with details or
// multiple actions keeps full planning + verification.
fun isSimpleOneStep(text: String): Boolean {
    val t = text.trim()
    val complex = listOf("כותרת", "תוכן", "ושלח", "ותשלח", "ואז", "אחר כך", "פגישה", "אירוע",
        "צור", "תיצור", "הוסף", "תוסיף", "כתוב", "תכתוב", "הקלד", "קבע", "תקבע", "חפש", "תחפש",
        "מחק", "ערוך", "שנה", " and ", " then ")
    if (complex.any { t.contains(it, ignoreCase = true) }) return false
    if (Regex("^(פתח|תפתח|open|launch)\\s+\\S+(\\s+\\S+)?$").matches(t)) return true
    if (t.contains("http://") || t.contains("https://")) return true
    if (listOf("מה השעה", "מידע על המכשיר", "device info").any { t.contains(it, true) }) return true
    return false
}

// Planner call: same fast text model, no tools. Returns checklist steps with
// observable verify criteria. Falls back to a generic verify-ended plan.
fun planFor(ctx: Context, base: String, key: String, model: String, goal: String): List<PlanStep> {
    val fallback = listOf(
        PlanStep("בצע את הבקשה", ""),
        PlanStep("ודא על המסך שהבקשה הושלמה במלואה", ""))
    val prompt = "פרק את בקשת המשתמש על טאבלט סמסונג לרשימת שלבים קצרה לביצוע באפליקציות. " +
        "כל פרט שהמשתמש ביקש (כותרת, תוכן, נמען, זמן, שם) חייב להיות שלב נפרד משלו — אסור למזג הקלדת תוכן לתוך שלב הפתיחה ואסור להשמיט פרט. " +
        "לכל שלב כתוב verify: ראיה נצפית על המסך שמוכיחה שהשלב הושלם. אם טקסט מדויק חייב להופיע על המסך אחרי השלב (למשל כותרת שהמשתמש ביקש), כתוב אותו ב-verify בתוך גרשיים בודדים, למשל: מופיע הטקסט 'בדיקה'. אם אין טקסט כזה, אל תשתמש בגרשיים. " +
        "ב-Samsung Notes שלב הכותרת הוא: לחיצה על שדה 'כותרת' למעלה לפי אינדקס בעץ, הקלדת הכותרת, ואימות שהיא מופיעה. " +
        "2 עד 6 שלבים, עברית קצרה. החזר JSON בלבד בלי הסברים: {\"steps\":[{\"title\":\"...\",\"verify\":\"...\"}]}\nהבקשה: $goal"
    val body = JSONObject().put("model", model).put("stream", false).put("max_tokens", 500)
        .put("temperature", 0).put("reasoning_effort", "low")
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
    val client = Http.client
    fun call(b: JSONObject): String? = runCatching {
        RateLimitGuard.acquire(ctx, "תכנון")
        val rq = Request.Builder().url(apiBase(base) + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(b.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(rq).execute().use { r ->
            if (r.code !in 200..299) null
            else JSONObject(r.body?.string() ?: "").getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message").optString("content")
        }
    }.getOrNull()
    val t0 = System.currentTimeMillis()
    val content = call(body) ?: call(JSONObject(body.toString()).apply { remove("reasoning_effort") })
    Audit.add(ctx, "קריאת מודל (תכנון): ${System.currentTimeMillis() - t0}ms")
    if (content == null) return fallback
    val jsonText = content.substringAfter("{", "").let { if (it.isBlank()) "" else "{$it" }
        .substringBeforeLast("}", "").let { if (it.isBlank()) "" else "$it}" }
    val arr = runCatching { JSONObject(jsonText).optJSONArray("steps") }.getOrNull() ?: return fallback
    val steps = (0 until minOf(arr.length(), 6)).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val title = o.optString("title").trim().take(70)
        if (title.isBlank()) null else PlanStep(title, o.optString("verify").trim().take(160))
    }
    return if (steps.size >= 2) steps else fallback
}

val TOOLS_JSON = """
[{"type":"function","function":{"name":"launch_app","description":"Open an installed app by Hebrew or English name or package. Call this directly with the name the user said (e.g. יוטיוב, דפדפן); do NOT call list_apps first. Returns the fresh screen tree.","parameters":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}}},
{"type":"function","function":{"name":"list_apps","description":"Search installed launchable apps. Always pass query (Hebrew or English, e.g. יוטיוב) when looking for a specific app; empty query lists all.","parameters":{"type":"object","properties":{"query":{"type":"string"}}}}},
{"type":"function","function":{"name":"search_files","description":"Search files on device by name","parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}}},
{"type":"function","function":{"name":"open_url","description":"Open a URL in browser","parameters":{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}}},
{"type":"function","function":{"name":"read_screen","description":"Read current screen UI tree. Action tools already return the fresh tree, so call this only when no fresh tree was attached or it looks stale.","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"click_element","description":"Click element by index from the latest tree (needs user approval). Returns the fresh screen tree; do not call read_screen after it.","parameters":{"type":"object","properties":{"index":{"type":"integer"}},"required":["index"]}}},
{"type":"function","function":{"name":"click_at","description":"Click at normalized screen coordinates x,y in 0..1000 from the screenshot vision analysis (needs user approval). Prefer click_element when a tree index matches.","parameters":{"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"},"label":{"type":"string"}},"required":["x","y"]}}},
{"type":"function","function":{"name":"type_text","description":"Type into focused field (needs user approval). Returns the fresh screen tree.","parameters":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}}},
{"type":"function","function":{"name":"scroll","description":"Scroll screen up or down. Returns the fresh screen tree.","parameters":{"type":"object","properties":{"direction":{"type":"string","enum":["up","down"]}},"required":["direction"]}}},
{"type":"function","function":{"name":"press_back","description":"Press Android back. Returns the fresh screen tree.","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"press_home","description":"Press Android home. Returns the fresh screen tree.","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"remember","description":"Save a small non-sensitive fact to on-device memory: user preference, app name/location learned, or a flow that worked. Never save passwords, keys, codes, banking or personal IDs.","parameters":{"type":"object","properties":{"fact":{"type":"string"}},"required":["fact"]}}},
{"type":"function","function":{"name":"mark_step","description":"Mark a plan step done ONLY after seeing its verify evidence in the latest attached tree (or a fresh read_screen), or failed after a real attempt. The app checks quoted verify text against the real screen and rejects false completion.","parameters":{"type":"object","properties":{"index":{"type":"integer"},"status":{"type":"string","enum":["done","failed"]},"evidence":{"type":"string"}},"required":["index","status"]}}},
{"type":"function","function":{"name":"batch_actions","description":"Run 2-5 safe actions in one call to save round-trips, e.g. click then type then click save. Each sub-action still passes the safety gate and bank blocklist; stops at first failure and returns the fresh tree. actions: [{name, index?, x?, y?, label?, text?, direction?, wait_ms?}] with name in click_element/click_at/type_text/scroll/press_back/press_home/launch_app. Prefer this when the next steps are already known from the tree.","parameters":{"type":"object","properties":{"actions":{"type":"array","items":{"type":"object"}}},"required":["actions"]}}},
{"type":"function","function":{"name":"youtube_search","description":"Open YouTube search results directly for a query (Intent shortcut, needs approval)","parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}}},
{"type":"function","function":{"name":"calendar_insert","description":"Open calendar new-event screen prefilled (Intent shortcut, needs approval). begin_millis optional epoch ms.","parameters":{"type":"object","properties":{"title":{"type":"string"},"begin_millis":{"type":"integer"},"description":{"type":"string"},"location":{"type":"string"}},"required":["title"]}}},
{"type":"function","function":{"name":"play_search","description":"Open Play Store search directly for a query (Intent shortcut, needs approval)","parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}}},
{"type":"function","function":{"name":"save_recipe","description":"Save a local recipe for an exact trigger phrase, steps by visible text only (launch/click_text/type_text/scroll/back/home/wait), never indices or pixels, never sensitive apps. Max 30.","parameters":{"type":"object","properties":{"name":{"type":"string"},"triggers":{"type":"array","items":{"type":"string"}},"package":{"type":"string"},"steps":{"type":"array","items":{"type":"object"}}},"required":["name","triggers","package","steps"]}}},
{"type":"function","function":{"name":"list_project_files","description":"List files the user attached/pinned to this project or conversation, or files you created. These are the only files you may read.","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"read_file","description":"Read a text file by its exact display name from list_project_files (only user-attached/pinned files, needs user approval). PDF content cannot be extracted; images were analyzed on attach.","parameters":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}}},
{"type":"function","function":{"name":"write_text_file","description":"Save text as a file in the project (app storage, needs user approval). Returns a file card the user can open/share.","parameters":{"type":"object","properties":{"name":{"type":"string"},"content":{"type":"string"}},"required":["name","content"]}}},
{"type":"function","function":{"name":"device_info","description":"Device model, Android version, current time","parameters":{"type":"object","properties":{}}}}]
"""

// Hebrew/English aliases -> search keywords (label/package fragments)
val APP_ALIASES = mapOf(
    "יוטיוב" to listOf("youtube"), "דפדפן" to listOf("chrome", "browser", "internet", "samsung internet"),
    "כרום" to listOf("chrome"), "גלריה" to listOf("gallery"), "מצלמה" to listOf("camera"),
    "הגדרות" to listOf("settings"), "חנות" to listOf("play store", "vending"), "מפות" to listOf("maps"),
    "גימייל" to listOf("gmail"), "מייל" to listOf("gmail", "mail", "email"),
    "וואטסאפ" to listOf("whatsapp"), "טלגרם" to listOf("telegram"), "אינסטגרם" to listOf("instagram"),
    "פייסבוק" to listOf("facebook"), "שעון" to listOf("clock"), "מחשבון" to listOf("calculator"),
    "קבצים" to listOf("files", "my files"), "הודעות" to listOf("messages", "messaging"),
    "טלפון" to listOf("phone", "dialer"), "לוח שנה" to listOf("calendar"), "יומן" to listOf("calendar"),
    "פתקים" to listOf("samsung notes", "notes"), "הערות" to listOf("samsung notes", "notes"),
    "פתק" to listOf("samsung notes", "notes"), "אנשי קשר" to listOf("contacts"),
    "הקבצים שלי" to listOf("my files", "files"), "אינטרנט" to listOf("samsung internet", "internet", "chrome"),
    "תמונות" to listOf("gallery", "photos"), "מזג אוויר" to listOf("weather"),
    "מקליט" to listOf("voice recorder"), "תזכורות" to listOf("reminder", "reminders"),
    "ספוטיפיי" to listOf("spotify"), "מוזיקה" to listOf("music", "spotify"), "נטפליקס" to listOf("netflix")
)
val KNOWN_PACKAGES = mapOf(
    "יוטיוב" to listOf("com.google.android.youtube"), "youtube" to listOf("com.google.android.youtube"),
    "דפדפן" to listOf("com.android.chrome", "com.sec.android.app.sbrowser"),
    "כרום" to listOf("com.android.chrome"), "chrome" to listOf("com.android.chrome"),
    "גימייל" to listOf("com.google.android.gm"), "gmail" to listOf("com.google.android.gm"),
    "מפות" to listOf("com.google.android.apps.maps"), "חנות" to listOf("com.android.vending"),
    "וואטסאפ" to listOf("com.whatsapp"), "טלגרם" to listOf("org.telegram.messenger"),
    "אינסטגרם" to listOf("com.instagram.android"), "פייסבוק" to listOf("com.facebook.katana"),
    "ספוטיפיי" to listOf("com.spotify.music"), "נטפליקס" to listOf("com.netflix.mediaclient"),
    // Samsung (One UI) stock apps: Hebrew name -> Samsung package first
    "פתקים" to listOf("com.samsung.android.app.notes"), "פתק" to listOf("com.samsung.android.app.notes"),
    "הערות" to listOf("com.samsung.android.app.notes"), "notes" to listOf("com.samsung.android.app.notes"),
    "samsung notes" to listOf("com.samsung.android.app.notes"),
    "יומן" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
    "לוח שנה" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
    "calendar" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
    "גלריה" to listOf("com.sec.android.gallery3d"), "gallery" to listOf("com.sec.android.gallery3d"),
    "תמונות" to listOf("com.sec.android.gallery3d", "com.google.android.apps.photos"),
    "מצלמה" to listOf("com.sec.android.app.camera"), "camera" to listOf("com.sec.android.app.camera"),
    "הגדרות" to listOf("com.android.settings"), "settings" to listOf("com.android.settings"),
    "קבצים" to listOf("com.sec.android.app.myfiles"), "הקבצים שלי" to listOf("com.sec.android.app.myfiles"),
    "שעון" to listOf("com.sec.android.app.clockpackage"), "מחשבון" to listOf("com.sec.android.app.popupcalculator"),
    "הודעות" to listOf("com.samsung.android.messaging"), "טלפון" to listOf("com.samsung.android.dialer"),
    "אנשי קשר" to listOf("com.samsung.android.contacts", "com.android.contacts"),
    "אינטרנט" to listOf("com.sec.android.app.sbrowser", "com.android.chrome")
)
fun knownPackages(q: String) = KNOWN_PACKAGES[q.trim().lowercase()] ?: emptyList()
fun launcherApps(ctx: Context): List<Pair<String, String>> {
    val pm = ctx.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(intent, 0)
        .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        .distinctBy { it.second }.sortedBy { it.first.lowercase() }
}
fun appMatches(label: String, pkg: String, q: String): Boolean {
    val query = q.trim().lowercase(); if (query.isBlank()) return true
    val terms = listOf(query) + (APP_ALIASES[query] ?: emptyList())
    return terms.any { label.contains(it, true) || pkg.contains(it.replace(" ", ""), true) || pkg.contains(it, true) }
}

val BATCH_ALLOWED = listOf("click_element", "click_at", "type_text", "scroll",
    "press_back", "press_home", "launch_app")
fun validateBatch(names: List<String>): String? = when {
    names.size !in 2..5 -> "batch_actions צריך 2-5 פעולות"
    names.any { it !in BATCH_ALLOWED } -> "פעולה לא מותרת ב-batch: ${names.first { it !in BATCH_ALLOWED }}"
    else -> null
}
suspend fun executeTool(ctx: Context, name: String, args: JSONObject): String {
    // Never click blind on a locked tablet (local or remote task alike).
    if (name in listOf("click_element", "click_at", "type_text", "scroll", "press_back",
            "press_home", "read_screen", "launch_app") && isDeviceLocked(ctx)) {
        Audit.add(ctx, "נחסם: הטאבלט נעול")
        return "הטאבלט נעול — פתח אותו קודם"
    }
    val sensitive = name in listOf("click_element", "click_at", "type_text", "launch_app", "open_url", "youtube_search", "calendar_insert", "play_search", "read_file", "write_text_file")
    if (sensitive) {
        val desc = when (name) {
            "click_element" -> "לחיצה על " + (AssistantAccessibilityService.lastNodes.getOrNull(args.optInt("index"))?.let { it.text.ifBlank { it.desc } }?.ifBlank { "אלמנט" } ?: "אלמנט")
            "click_at" -> "לחיצה על ${args.optString("label").ifBlank { "נקודה במסך" }}"
            "type_text" -> "הקלדה: ${args.optString("text")}"
            "launch_app" -> "פתיחת אפליקציה: ${args.optString("name")}"
            "youtube_search" -> "חיפוש ביוטיוב: ${args.optString("query")}"
            "calendar_insert" -> "אירוע חדש ביומן: ${args.optString("title")}"
            "play_search" -> "חיפוש בחנות: ${args.optString("query")}"
            "read_file" -> "קריאת קובץ מצורף: ${args.optString("name")}"
            "write_text_file" -> "שמירת קובץ לפרויקט: ${safeFileName(args.optString("name"))}"
            else -> "פתיחת קישור: ${args.optString("url")}"
        }
        val noAsk = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("no_ask", false)
        if (noAsk) {
            Audit.add(ctx, "בלי אישור (אל תשאל אותי): $desc")
        } else {
            Audit.add(ctx, "בקשת אישור: $desc")
            if (!Gate.ask(desc)) { Audit.add(ctx, "נדחה: $desc"); return "המשתמש דחה את הפעולה: $desc" }
            Audit.add(ctx, "אושר: $desc")
        }
    }
    val svc = AssistantAccessibilityService.instance
    if (name in listOf("click_element", "click_at", "type_text", "scroll", "press_back", "press_home", "read_screen")) {
        if (svc == null) return "שירות הנגישות לא פעיל."
        val pkg = svc.currentPackage().lowercase()
        if (BLOCKED.any { it in pkg }) { Audit.add(ctx, "נחסם (רשימת חסימה): $pkg"); return "חסום: אפליקציה רגישה ($pkg). לא מבצע פעולות שם." }
    }
    val result = try {
        when (name) {
            "click_element" -> {
                AssistantAccessibilityService.lastNodes.getOrNull(args.optInt("index"))?.let {
                    TapMarker.show(ctx, it.bounds.centerX().toFloat(), it.bounds.centerY().toFloat()) }
                kotlinx.coroutines.delay(250)
                svc!!.clickIndex(args.optInt("index")) }
            "click_at" -> {
                val dm = ctx.resources.displayMetrics
                val x = args.optInt("x") / 1000f * dm.widthPixels
                val y = args.optInt("y") / 1000f * dm.heightPixels
                TapMarker.show(ctx, x, y); kotlinx.coroutines.delay(250)
                svc!!.tapAt(x, y, args.optString("label").ifBlank { "נקודה" }) }
            "type_text" -> svc!!.typeIntoFocused(args.optString("text"))
            "scroll" -> svc!!.swipe(args.optString("direction") == "down")
            "press_back" -> if (svc!!.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)) "חזרה בוצעה" else "חזרה נכשלה"
            "press_home" -> if (svc!!.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)) "בית בוצע" else "בית נכשל"
            "list_apps" -> {
                val q = args.optString("query").trim()
                val all = launcherApps(ctx)
                val found = if (q.isBlank()) all else all.filter { appMatches(it.first, it.second, q) }
                if (found.isEmpty()) "לא נמצאה אפליקציה התואמת לחיפוש: $q (נסה launch_app ישירות עם השם)"
                else "נמצאו ${found.size} מתוך ${all.size} אפליקציות:\n" +
                    found.joinToString("\n") { "${it.first} (${it.second})" }
            }
            "launch_app" -> {
                val q = args.optString("name").trim()
                if (BLOCKED.any { it in q.lowercase() }) return "חסום: אפליקציה רגישה. לא פותח."
                val pm = ctx.packageManager
                var launch = pm.getLaunchIntentForPackage(q)
                var label = q
                if (launch == null) {
                    // Known packages for common apps (Hebrew name -> package)
                    for (pkg in knownPackages(q)) {
                        launch = pm.getLaunchIntentForPackage(pkg)
                        if (launch != null) { label = pkg; break }
                    }
                }
                if (launch == null) {
                    val match = launcherApps(ctx).firstOrNull { appMatches(it.first, it.second, q) }
                    if (match != null) { launch = pm.getLaunchIntentForPackage(match.second); label = match.first }
                }
                val resolvedPkg = launch?.component?.packageName?.lowercase() ?: ""
                if (BLOCKED.any { it in resolvedPkg }) { Audit.add(ctx, "נחסם פתיחה: $resolvedPkg"); return "חסום: אפליקציה רגישה. לא פותח." }
                if (launch == null) "לא נמצאה אפליקציה: $q"
                else { launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(launch)
                    lastLaunchedPkg = resolvedPkg
                    AgentMemory.add(ctx, "אפליקציה: $q = $label ($resolvedPkg)")
                    "נפתחה: $label" }
            }
            "search_files" -> {
                val q = args.optString("query")
                val uri = MediaStore.Files.getContentUri("external")
                val cols = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA)
                val out = mutableListOf<String>()
                ctx.contentResolver.query(uri, cols, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                    arrayOf("%$q%"), null)?.use { c ->
                    while (c.moveToNext() && out.size < 20) out.add("${c.getString(0)} — ${c.getString(1) ?: ""}")
                }
                if (out.isEmpty()) "לא נמצאו קבצים עבור: $q" else out.joinToString("\n")
            }
            "open_url" -> {
                val url = args.optString("url").trim()
                if (!url.startsWith("https://", true) && !url.startsWith("http://", true))
                    return "חסום: רק קישורי http/https מותרים." 
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "נפתח: $url"
            }
            "read_screen" -> {
                val tree = svc!!.readScreen()
                when {
                    visionMode(ctx) == "tree" ->
                        tree + "\n(עץ מהיר בלבד — בלי תמונה. לחץ לפי אינדקס/תווית בעץ.)"
                    visionMode(ctx) == "smart" && !treeIsSparse() && failedClicks < 2 ->
                        tree + "\n(ראייה חכמה: העץ מספיק, בלי צילום הפעם.)"
                    else -> {
                        val shot = runCatching { svc.captureScreen(ctx) }.getOrNull()
                        if (shot == null) tree + "\n(צילום מסך לא זמין — ממשיך לפי מבנה המסך בלבד)"
                        else tree + "\n[SCREENSHOT_ATTACHED]"
                    }
                } }
            "batch_actions" -> {
                val arr = args.optJSONArray("actions") ?: JSONArray()
                val subs = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                val err = validateBatch(subs.map { it.optString("name") })
                if (err != null) err else {
                    val out = mutableListOf<String>(); var lastTree = ""; var failed = false
                    for ((i, sub) in subs.withIndex()) {
                        if (!kotlinx.coroutines.currentCoroutineContext().isActive) { failed = true; out.add("נעצר"); break }
                        val subName = sub.optString("name")
                        StatusBus.handler?.invoke("צעד ${i + 1}/${subs.size}: " + humanStatus(subName, sub))
                        val r = executeTool(ctx, subName, sub)
                        val treePart = r.substringAfter("--- עץ מסך עדכני (אין צורך ב-read_screen) ---", "")
                        if (treePart.isNotBlank()) lastTree = treePart
                        out.add("${i + 1}. $subName: " + r.substringBefore("\n--- עץ מסך עדכני").take(160))
                        Audit.add(ctx, "batch ${i + 1}/${subs.size} $subName")
                        if (r.startsWith("המשתמש דחה") || r.startsWith("חסום") || r.contains("נכשל") ||
                            r.startsWith("לא נמצאה") || r.contains("אין אלמנט")) { failed = true; break }
                        val wait = sub.optLong("wait_ms", 0).coerceIn(0, 1500)
                        if (wait > 0) kotlinx.coroutines.delay(wait)
                    }
                    Audit.add(ctx, "batch ${if (failed) "נעצר" else "הושלם"}: ${out.size} פעולות, חסך ~${out.size} קריאות מודל")
                    out.joinToString("\n") + if (lastTree.isNotBlank())
                        "\n--- עץ מסך עדכני (אין צורך ב-read_screen) ---" + lastTree else ""
                } }
            "youtube_search" -> {
                val q = args.optString("query")
                val intent = Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q)))
                    .setPackage("com.google.android.youtube").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (ctx.packageManager.resolveActivity(intent, 0) == null)
                    "יוטיוב לא זמין לחיפוש ישיר. פתח את האפליקציה וחפש ידנית."
                else { ctx.startActivity(intent); "נפתח חיפוש יוטיוב: $q" } }
            "calendar_insert" -> {
                val intent = Intent(Intent.ACTION_INSERT)
                    .setData(android.provider.CalendarContract.Events.CONTENT_URI)
                    .putExtra(android.provider.CalendarContract.Events.TITLE, args.optString("title"))
                    .putExtra(android.provider.CalendarContract.Events.DESCRIPTION, args.optString("description"))
                    .putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, args.optString("location"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val begin = args.optLong("begin_millis", 0)
                if (begin > 0) intent.putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                if (ctx.packageManager.resolveActivity(intent, 0) == null)
                    "אין אפליקציית יומן זמינה ליצירת אירוע ישירה."
                else { ctx.startActivity(intent); "נפתח אירוע חדש ביומן: ${args.optString("title")}" } }
            "play_search" -> {
                val q = args.optString("query")
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=" + Uri.encode(q)))
                    .setPackage("com.android.vending").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (ctx.packageManager.resolveActivity(intent, 0) == null)
                    "חנות Play לא זמינה לחיפוש ישיר."
                else { ctx.startActivity(intent); "נפתח חיפוש בחנות: $q" } }
            "save_recipe" -> {
                val tr = args.optJSONArray("triggers") ?: JSONArray()
                val st = args.optJSONArray("steps") ?: JSONArray()
                val recipe = Recipe(args.optString("name"),
                    (0 until tr.length()).map { tr.optString(it) }, args.optString("package"),
                    (0 until st.length()).mapNotNull { st.optJSONObject(it) })
                if (Recipes.add(ctx, recipe)) "מתכון נשמר: ${recipe.name} (עד 30, בלי צעדים רגישים)"
                else "מתכון נדחה: רגיש/חסום, יותר מדי צעדים, או הגעת ל-30 מתכונים" }
            "mark_step" -> PlanState.mark(ctx, args.optInt("index", -1), args.optString("status", "done"), args.optString("evidence"))
            "remember" -> if (AgentMemory.add(ctx, args.optString("fact")))
                "נשמר בזיכרון" else "לא נשמר (ריק או רגיש)"
            "list_project_files" -> {
                val refs = Store.allFileRefs(ctx)
                if (refs.isEmpty()) "אין קבצים מצורפים או מוצמדים. בקש מהמשתמש לצרף קובץ עם 📎."
                else "קבצים זמינים (${refs.size}):\n" + refs.joinToString("\n") {
                    "📎 ${it.displayName}" + if (it.mimeType.isNotBlank()) " (${it.mimeType})" else "" }
            }
            "read_file" -> {
                val want = args.optString("name").trim()
                if (looksLikeSystemPath(want)) "חסום: קוראים רק קבצים שהמשתמש צירף, לפי שם."
                else {
                    val ref = Store.allFileRefs(ctx).firstOrNull {
                        it.displayName.equals(want, true) }
                    if (ref == null) "לא נמצא קובץ מצורף בשם: $want (נסה list_project_files)"
                    else when (attachmentKind(ref.mimeType, ref.displayName)) {
                        AttachmentKind.TEXT -> {
                            val text = readUriText(ctx, Uri.parse(ref.uri))
                            if (text == null) "קריאת הקובץ נכשלה: ${ref.displayName}"
                            else "תוכן ${ref.displayName}:\n" + truncateForContext(text)
                        }
                        AttachmentKind.PDF ->
                            "זה PDF — אין חילוץ טקסט מ־PDF באפליקציה, התוכן לא נקרא. הקובץ מוצמד בלבד: ${ref.displayName}"
                        AttachmentKind.IMAGE ->
                            "זו תמונה — היא מנותחת במודל הראייה כשהמשתמש מצרף אותה לצ׳אט: ${ref.displayName}"
                        AttachmentKind.OTHER ->
                            "סוג הקובץ לא נקרא כטקסט: ${ref.displayName}"
                    }
                }
            }
            "write_text_file" -> {
                val content = args.optString("content")
                if (content.isBlank()) "אין תוכן לשמור."
                else {
                    val file = writeProjectTextFile(ctx, args.optString("name"), content)
                    val convId = Store.activeConversationId(ctx)
                    val pid = Store.activeProjectId(ctx).takeIf { it > 0 }
                    Store.addFileRef(ctx, pid, convId.takeIf { it > 0 },
                        Uri.fromFile(file).toString(), file.name, "text/plain")
                    Audit.add(ctx, "נשמר קובץ לפרויקט: ${file.name} (${content.length} תווים)")
                    StatusBus.handler?.invoke("📎 נוצר קובץ: ${file.name}")
                    "נשמר קובץ: ${file.name} (${content.length} תווים). המשתמש יכול לפתוח/לשתף אותו מהכרטיס בצ׳אט."
                }
            }
            "device_info" -> "מכשיר: ${Build.MANUFACTURER} ${Build.MODEL}, אנדרואיד ${Build.VERSION.RELEASE}, זמן: ${java.util.Date()}"
            else -> "כלי לא מוכר: $name"
        }
    } catch (e: Exception) { "שגיאת כלי $name: ${e.message}" }
    // Attach the fresh filtered tree to action results so the model does not
    // spend another LLM round-trip on read_screen. Vision is event-based:
    // always-mode captures after actions; smart-mode only when the tree is
    // sparse or clicks keep failing.
    if (name in listOf("launch_app", "click_element", "click_at", "type_text", "scroll", "press_back", "press_home", "youtube_search", "calendar_insert", "play_search")
        && svc != null && !result.startsWith("המשתמש דחה") && !result.startsWith("חסום")
        && !result.startsWith("לא נמצאה")) {
        if (name in listOf("click_element", "click_at"))
            failedClicks = if (result.contains("נכשל") || result.contains("אין אלמנט")) failedClicks + 1 else 0
        svc.waitForStable()
        val pkgNow = svc.currentPackage().lowercase()
        if (BLOCKED.any { it in pkgNow }) return result + "\n(המסך הנוכחי רגיש — לא קורא אותו.)"
        val tree = svc.readScreen()
        val wantShot = visionMode(ctx) == "always" ||
            (visionMode(ctx) == "smart" && (treeIsSparse() || failedClicks >= 2))
        val shot = if (wantShot) runCatching { svc.captureScreen(ctx) }.getOrNull() else null
        return result + "\n--- עץ מסך עדכני (אין צורך ב-read_screen) ---\n" + tree +
            if (shot != null) "\n[SCREENSHOT_ATTACHED]" else ""
    }
    return result
}


// Auto-mode-only fallback candidates (never used silently, never in manual
// mode): tried in order after benchmark-ranked models, each switch announced.
val CHAIN = listOf(
    "Kimi" to "moonshotai/kimi-k3.1-pro",
    "GLM" to "z-ai/glm-5.3-flash",
    "Step" to "stepfun-ai/step-5-preview",
    "MiniMax" to "minimaxai/minimax-m3.1-flash",
    "Inkling" to "thinkingmachines/inkling-2-small"
)

suspend fun agent(ctx: Context, base: String, key: String, model: String, history: List<Msg>, onStep: (String) -> Unit): String {
    // No periodic screenshot timer. In always-mode only: one capture a few
    // seconds after the task starts, then captures ride on action results.
    val t0 = System.currentTimeMillis()
    failedClicks = 0
    val starter = if (visionMode(ctx) == "always")
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            kotlinx.coroutines.delay(2500)
            val svc = AssistantAccessibilityService.instance
            val pkg = svc?.currentPackage()?.lowercase() ?: ""
            if (svc != null && BLOCKED.none { it in pkg })
                runCatching { svc.readScreen(); svc.captureScreen(ctx) }
        } else null
    try { return agentInner(ctx, base, key, model, history, onStep) }
    finally {
        starter?.cancel()
        Audit.add(ctx, "זמן כולל למשימה: ${fmtSec(System.currentTimeMillis() - t0)} שניות")
    }
}
fun humanStatus(name: String, args: JSONObject): String = when (name) {
    "read_screen" -> "קורא את המסך…"
    "click_element" -> "לוחץ על " + (AssistantAccessibilityService.lastNodes.getOrNull(args.optInt("index"))?.let { it.text.ifBlank { it.desc } }?.ifBlank { "אלמנט" } ?: "אלמנט") + "…"
    "click_at" -> "לוחץ על ${args.optString("label").ifBlank { "נקודה במסך" }}…"
    "type_text" -> "מקליד…"
    "launch_app" -> "פותח ${args.optString("name")}…"
    "list_apps" -> "מחפש אפליקציה…"
    "scroll" -> "גולל…"
    "press_back" -> "חוזר אחורה…"
    "press_home" -> "חוזר למסך הבית…"
    "open_url" -> "פותח קישור…"
    "search_files" -> "מחפש קבצים…"
    "device_info" -> "בודק את המכשיר…"
    "remember" -> "זוכר…"
    "mark_step" -> "מאמת שלב…"
    "batch_actions" -> "מבצע כמה צעדים…"
    "youtube_search" -> "מחפש ביוטיוב…"
    "calendar_insert" -> "פותח אירוע ביומן…"
    "play_search" -> "מחפש בחנות…"
    "save_recipe" -> "שומר מתכון…"
    "list_project_files" -> "בודק קבצים מצורפים…"
    "read_file" -> "קורא קובץ…"
    "write_text_file" -> "שומר קובץ…"
    else -> "עובד…"
}
fun humanDone(name: String, result: String): String = when {
    result.startsWith("המשתמש דחה") -> "הפעולה נדחתה"
    result.startsWith("חסום") -> "חסום מטעמי בטיחות"
    name == "mark_step" -> if (result.contains("אומת")) "שלב אומת ✓" else "האימות לא עבר, מתקן…"
    name == "read_screen" -> "קראתי את המסך"
    name in listOf("click_element", "click_at") -> "לחצתי"
    name == "launch_app" -> if (result.startsWith("נפתחה")) "האפליקציה נפתחה" else "לא מצאתי את האפליקציה"
    else -> "בוצע"
}
// Vision pass: latest mirrored screenshot -> Nemotron Super VL (image input).
// Returns element descriptions with normalized 0..1000 coordinates to combine
// with the accessibility tree indices for accurate clicking.
fun visionDescribe(ctx: Context, base: String, key: String, tree: String): String? {
    val jpeg = ScreenMirror.latestJpeg ?: return null
    val b64 = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
    val content = JSONArray()
        .put(JSONObject().put("type", "text").put("text",
            "Screenshot of an Android tablet with Set-of-Mark numbered green boxes, PLUS the accessibility tree below. The numbers in the image and the [index] entries in the tree are the SAME elements from one snapshot - cross-reference them: for each relevant element give number + tree label + what the pixels actually show (Hebrew if visible). Explicitly flag any MISMATCH where the tree label does not match what is drawn at that number, and any important visible item that has NO box (give normalized 0..1000 coordinates for click_at). The agent clicks by number (click_element index) when image and tree agree. Accessibility tree:\n" + tree.take(3000)))
        .put(JSONObject().put("type", "image_url").put("image_url",
            JSONObject().put("url", "data:image/jpeg;base64,$b64")))
    val visionModel = resolveModel(ctx, ModelRole.VISION).model
    val body = JSONObject().put("model", visionModel)
        .put("stream", false).put("max_tokens", 700)
        .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
    val client = Http.client
    val vt0 = System.currentTimeMillis()
    // 503/429/5xx = transient: retry once with backoff (Retry-After honored).
    // 422 = rejected: do not retry same image. No silent model switch here:
    // vision failure falls back to the tree and is audited.
    for (attempt in 0..1) {
        RateLimitGuard.acquire(ctx, "ראייה")
        val req = Request.Builder().url(apiBase(base) + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        var retryAfter: Long? = null
        val out = runCatching {
            client.newCall(req).execute().use { r ->
                retryAfter = parseRetryAfter(r.header("Retry-After"))
                val txt = r.body?.string() ?: ""
                when {
                    r.code in 200..299 -> JSONObject(txt).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").optString("content").ifBlank { null } to false
                    r.code == 503 || r.code == 429 || r.code >= 500 -> null to true
                    else -> null to false
                }
            }
        }.getOrNull() ?: (null to true)
        if (out.first != null || !out.second) {
            val ms = System.currentTimeMillis() - vt0
            Audit.add(ctx, "קריאת מודל (ראייה, $visionModel): ${ms}ms")
            Store.recordBenchmark(ctx, visionModel, "vision", ms, out.first != null)
            return out.first
        }
        if (attempt < 1) {
            val wait = backoffMs(attempt, retryAfter)
            Audit.add(ctx, "ראייה: המתנת backoff ${wait}ms לפני ניסיון נוסף")
            Thread.sleep(wait)
        }
    }
    Audit.add(ctx, "קריאת מודל (ראייה): ${System.currentTimeMillis() - vt0}ms (נכשל, חוזר לעץ)")
    return null
}
// Attached image -> vision model (bytes -> base64) with the user's question.
fun analyzeAttachedImage(ctx: Context, base: String, key: String, uri: Uri,
                         mime: String, question: String): String? {
    if (key.isBlank()) return null
    val bytes = readUriBytes(ctx, uri) ?: return null
    val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    val type = mime.ifBlank { "image/jpeg" }
    val content = JSONArray()
        .put(JSONObject().put("type", "text").put("text",
            "ענה בעברית על שאלת המשתמש לגבי התמונה המצורפת. שאלה: $question"))
        .put(JSONObject().put("type", "image_url").put("image_url",
            JSONObject().put("url", "data:$type;base64,$b64")))
    val visionModel = resolveModel(ctx, ModelRole.VISION).model
    val body = JSONObject().put("model", visionModel)
        .put("stream", false).put("max_tokens", 700)
        .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
    RateLimitGuard.acquire(ctx, "תמונה מצורפת")
    val t0 = System.currentTimeMillis()
    val out = runCatching {
        val req = Request.Builder().url(apiBase(base) + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        Http.client.newCall(req).execute().use { r ->
            val txt = r.body?.string() ?: ""
            if (r.code in 200..299) JSONObject(txt).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content").ifBlank { null } else null
        }
    }.getOrNull()
    val imgMs = System.currentTimeMillis() - t0
    Audit.add(ctx, "קריאת מודל (תמונה מצורפת, $visionModel): ${imgMs}ms" +
        if (out == null) " (נכשל)" else "")
    Store.recordBenchmark(ctx, visionModel, "vision", imgMs, out != null)
    return out
}
// Keep only the newest screen tree in history; older trees (and their vision
// analysis) collapse to a short placeholder before every LLM call.
fun pruneOldTrees(messages: JSONArray) {
    val treeIdx = mutableListOf<Int>()
    for (i in 0 until messages.length()) {
        val m = messages.optJSONObject(i) ?: continue
        val c = m.optString("content")
        if (c.contains("עץ מסך עדכני") || Regex("\\[\\d+\\] ").containsMatchIn(c)) treeIdx.add(i)
    }
    for (i in treeIdx.dropLast(1)) {
        val m = messages.getJSONObject(i)
        val c = m.optString("content")
        val cut = listOf(c.indexOf("--- עץ מסך עדכני"), c.indexOf("[0] "))
            .filter { it >= 0 }.minOrNull() ?: 0
        m.put("content", c.substring(0, cut).trimEnd() + "\n[עץ מסך קודם הוסר כדי לחסוך זמן]")
    }
}
suspend fun agentInner(ctx: Context, base: String, key: String, model: String, history: List<Msg>, onStep: (String) -> Unit): String {
    if (key.isBlank()) return "חסר מפתח API. היכנס להגדרות והדבק מפתח."
    val goal = history.lastOrNull { it.role == "user" }?.text ?: ""
    StatusBus.handler = onStep
    // Model role + transparent routing (manual default; auto announces).
    val role = textRoleFor(FeatureFlags.codeMode(ctx),
        history.sumOf { it.text.length })
    val initialChoice = resolveModel(ctx, role, onStep = onStep)
    var activeModel = initialChoice.model
    if (role == ModelRole.CODE)
        onStep("מצב קוד דלוק — מודל קוד: $activeModel")
    val autoMode = initialChoice.auto
    val triedModels = mutableSetOf(activeModel)
    var recipeNote = ""
    Recipes.exactMatch(ctx, goal)?.let { recipe ->
        val done = runRecipe(ctx, recipe, onStep)
        if (done != null) { PlanState.clear(); return done }
        recipeNote = " המתכון המקומי '${recipe.name}' נכשל באמצע — המשך בעצמך מהמצב הנוכחי."
        Audit.add(ctx, "מתכון ${recipe.name} נכשל, חוזר לסוכן")
    }
    val longGoal = FeatureFlags.longGoal(ctx)
    val stepBudget = if (longGoal) 80 else 28
    val stall = StallDetector()
    val recorded = mutableListOf<RecordedAction>()
    fun saveCheckpoint() {
        if (!longGoal) return
        Checkpoints.save(ctx, GoalCheckpoint(goal,
            PlanState.steps.map { it.title },
            PlanState.steps.filter { it.status == "done" }.map { it.title },
            System.currentTimeMillis()))
    }
    // Verified success: clear checkpoint + offer/save a learned recipe.
    fun finishSuccess(answer: String): String {
        Checkpoints.clear(ctx)
        val verified = PlanState.steps.isNotEmpty() &&
            PlanState.steps.all { it.status == "done" }
        if (verified) {
            recipeFromActions(goal, recorded)?.let { recipe ->
                if (FeatureFlags.autoRecipe(ctx)) {
                    if (Recipes.add(ctx, recipe)) {
                        Audit.add(ctx, "מתכון נלמד ונשמר אוטומטית: ${recipe.name}")
                        onStep("💡 שמרתי את התהליך כמתכון מקומי: ${recipe.name}")
                    }
                } else {
                    PendingRecipe.save(ctx, recipe)
                    Audit.add(ctx, "הוצע מתכון נלמד: ${recipe.name} (ממתין לאישור בהגדרות)")
                    onStep("💡 אפשר לשמור את התהליך כמתכון מקומי — אישור בהגדרות ← מתכונים.")
                }
            }
        }
        return answer
    }
    if (looksLikeDeviceTask(goal) && !isSimpleOneStep(goal)) {
        onStep("מתכנן שלבים…")
        val steps = planFor(ctx, base, key, activeModel, goal)
        PlanState.start(goal, steps)
        Audit.add(ctx, "תוכנית: " + steps.joinToString(" ← ") { it.title })
        onStep("תוכנית:\n" + PlanState.render())
    } else PlanState.clear()
    saveCheckpoint()
    if (longGoal) Audit.add(ctx, "מצב מטרה ארוכה: תקציב $stepBudget צעדים, checkpoint נשמר")
    val planBlock = if (PlanState.steps.isEmpty()) "" else
        " תוכנית הביצוע (בצע בסדר, שלב אחרי שלב): " +
        PlanState.steps.mapIndexed { i, st -> "${i}. ${st.title} (אימות: ${st.verify})" }.joinToString("; ") +
        ". אחרי כל שלב השווה את העץ העדכני שמצורף לתוצאת הפעולה לראיית האימות (קרא read_screen רק אם לא צורף עץ), ורק אם היא באמת על המסך קרא mark_step עם index, status=done ו-evidence קצר. " +
        "אם הראיה חסרה, תקן ונסה שוב — אל תעבור לשלב הבא ואל תסיים. אם שלב נכשל באמת קרא mark_step עם status=failed. " +
        "אסור לסיים בתשובה לפני שכל השלבים סומנו done או failed."
    val client = Http.client
    val messages = JSONArray()
    messages.put(JSONObject().put("role", "system").put("content",
        "אתה עוזר AI על טאבלט סמסונג (${Build.MANUFACTURER} ${Build.MODEL}, One UI, ממשק בעברית, לרוחב). ענה בעברית קצר וברור. כשצריך פעולה במכשיר השתמש בכלים. אל תמציא תוצאות כלים. " +
        "חשוב: לפני כל חיפוש, תרגם בעצמך שם אפליקציה בעברית לאפליקציית סמסונג המתאימה וקרא ישירות ל-launch_app עם השם המקורי; אל תבדוק קודם ב-list_apps ואל תסיק שאפליקציה לא מותקנת מרשימה חלקית. " +
        "מיפוי שמות: פתקים/הערות = Samsung Notes, יומן/לוח שנה = Calendar של סמסונג (לא יומן הביקורת של האפליקציה הזו), גלריה/תמונות = Gallery, מצלמה = Camera, הגדרות = Settings, קבצים/הקבצים שלי = My Files, שעון = Clock, מחשבון = Calculator, הודעות = Messages, טלפון = Phone, אנשי קשר = Contacts, דפדפן/אינטרנט = Samsung Internet או Chrome, חנות = Play Store, מפות = Maps, מייל = Gmail, יוטיוב = YouTube, וואטסאפ = WhatsApp. " +
        "אם ביקשו ליצור פתק/אירוע חדש: פתח את האפליקציה, השתמש בעץ שמצורף לתוצאת הפתיחה, לחץ על כפתור היצירה (+ / חדש), הקלד, שמור. אל תעצור אחרי הפתיחה. " +
        "Samsung Notes: בפתק חדש שדה הכותרת נמצא למעלה ומסומן 'כותרת'. לחץ עליו תמיד לפי האינדקס שלו בעץ המסך (click_element על האלמנט שכתוב בו כותרת), לא לפי קואורדינטות, הקלד את הכותרת, וודא מהעץ המצורף לתוצאת ההקלדה שהטקסט שהקלדת מופיע בשדה לפני שאתה ממשיך לגוף או לשמירה. " +
        "תוצאות פעולה (פתיחה/לחיצה/הקלדה/גלילה/חזרה/בית) כוללות כבר את עץ המסך העדכני — אל תקרא read_screen מיד אחריהן. קרא read_screen רק כשלא צורף עץ או כשהוא נראה לא עדכני. צילומי מסך לפי הגדרת המשתמש: עץ בלבד, ראייה חכמה בגיבוי כשהעץ דליל, או תמיד. כשמצורף ניתוח ראייה של צילום ממוספר (Set-of-Mark), המספר בתמונה הוא האינדקס בעץ — הצלב בין השניים לפני לחיצה, ואם הם לא מסכימים קרא מסך שוב במקום לנחש. " +
        "בכלל: העדף תמיד לחיצה לפי אינדקס של אלמנט מתויג בעץ על פני click_at בקואורדינטות; קואורדינטות רק למה שאין לו אלמנט בעץ. " +
        "הרבה פקדים לא נראים כמו כפתור — הם פשוט טקסט לחיץ או תווית. לפני שאתה מחפש כפתור בתמונה, חפש בעץ המסך לפי טקסט ו-contentDescription את המילה שאתה צריך (למשל כותרת, שמור, חדש, חיפוש) ולחץ על האינדקס שלה, גם אם היא לא נראית כמו כפתור." +
        AgentMemory.promptBlock(ctx) +
        activeProjectPromptBlock(ctx) +
        (if (FeatureFlags.codeMode(ctx)) codeModePromptBlock() else "") +
        planBlock + recipeNote +
        " כשכמה צעדים הבאים כבר ידועים מהעץ, שלח אותם ב-batch_actions אחד (2-5) במקום קריאה לכל צעד. לחיפוש יוטיוב/חנות ולאירוע יומן העדף את קיצורי ה-Intent. " +
        " כשתהליך הצליח או למדת העדפה של המשתמש, שמור זאת בכלי remember במשפט קצר. לעולם אל תשמור סיסמאות, מפתחות, קודים או פרטי בנק."))
    val compaction = compactHistory(history)
    if (compaction.compacted > 0) {
        Audit.add(ctx, "כיווץ הקשר: ${compaction.compacted} הודעות ישנות סוכמו מקומית, האחרונות נשמרו מלאות")
        onStep("כווצתי היסטוריה ארוכה כדי להמשיך ביעילות…")
    }
    compaction.messages
        .forEach { messages.put(JSONObject().put("role", it.role).put("content", it.text)) }
    var useTools = true
    var useReasoning = activeModel !in noReasoningModels
    var retries = 0
    var finalChecks = 0
    repeat(stepBudget) {
        pruneOldTrees(messages)
        val body = JSONObject().put("model", activeModel).put("messages", messages).put("stream", false)
        if (useReasoning) body.put("reasoning_effort", "low")
        if (useTools) { body.put("tools", JSONArray(TOOLS_JSON)); body.put("tool_choice", "auto") }
        val req = Request.Builder().url(apiBase(base) + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        RateLimitGuard.acquire(ctx, "סוכן")
        val respText: String; val code: Int; var retryAfter: Long? = null
        val mt0 = System.currentTimeMillis()
        try {
            client.newCall(req).execute().use { r ->
                code = r.code; respText = r.body?.string() ?: ""
                retryAfter = parseRetryAfter(r.header("Retry-After"))
            }
        } catch (e: Exception) {
            Audit.add(ctx, "קריאת מודל נכשלה ($activeModel): ${sanitizeForLog(e.message ?: "", "")}")
            return "שגיאת רשת מול $activeModel: ${sanitizeForLog(e.message ?: "", "")}"
        }
        val modelMs = System.currentTimeMillis() - mt0
        Audit.add(ctx, "קריאת מודל ($activeModel): ${modelMs}ms HTTP $code")
        Store.recordBenchmark(ctx, activeModel, role.benchmarkKind, modelMs, code in 200..299)
        if (code !in 200..299) {
            if (useReasoning && (code == 400 || respText.contains("reasoning", true))) {
                useReasoning = false; noReasoningModels.add(activeModel)
                Audit.add(ctx, "reasoning_effort נדחה ($code) ל-$activeModel, ממשיך בלעדיו")
                return@repeat }
            if (useTools && respText.contains("tool", true)) { useTools = false; return@repeat }
            if (code == 503 || code == 429 || code >= 500) {
                // Transient provider outage: bounded retries on the SAME model
                // with backoff + jitter (Retry-After honored on 429).
                if (retries < 2) {
                    retries++
                    val wait = backoffMs(retries, retryAfter)
                    onStep("המודל $activeModel החזיר $code, מנסה שוב בעוד ${wait / 1000} שניות…")
                    Audit.add(ctx, "backoff ${wait}ms אחרי HTTP $code ($activeModel, ניסיון $retries)")
                    kotlinx.coroutines.delay(wait)
                    return@repeat
                }
                if (!autoMode) {
                    // Manual mode: failure stops and reports. No silent switch.
                    Audit.add(ctx, "כשלון מודל ידני $activeModel HTTP $code — עוצר בלי מעבר")
                    return "המודל $activeModel נכשל (שגיאה $code) אחרי ניסיונות חוזרים. במצב ידני אני לא עובר מודל בשקט — נסה שוב, החלף מודל בהגדרות, או הפעל בחירת מודל אוטומטית."
                }
                // Auto mode only: next benchmark-ranked model, else chain
                // candidate — always announced with what failed and to where.
                val ranked = chooseModel(true, role, activeModel,
                    Store.recentBenchmarks(ctx), exclude = triedModels)
                val next = ranked.model.takeIf { it !in triedModels }
                    ?: CHAIN.map { it.second }.firstOrNull { it !in triedModels }
                if (next != null) {
                    onStep("⚠️ המודל $activeModel נכשל (HTTP $code). עובר ל־$next (מצב אוטומטי).")
                    Audit.add(ctx, "מעבר מודל אוטומטי: $activeModel נכשל HTTP $code ← $next")
                    activeModel = next; triedModels.add(next); retries = 0
                    useReasoning = activeModel !in noReasoningModels
                    return@repeat
                }
                return "כל המודלים שנוסו נכשלו (אחרון: $activeModel, שגיאה $code). נסה שוב בעוד דקה."
            }
            if (code == 422) return "הבקשה נדחתה על ידי מסנן הבטיחות של הספק. נסה לנסח אחרת או להחליף מודל בהגדרות."
            if (code == 401 || code == 403) return "המפתח נדחה (שגיאה $code). בדוק את מפתח ה-API בהגדרות."
            return "משהו השתבש מול השרת (שגיאה $code). נסה שוב, ואם זה חוזר החלף מודל בהגדרות."
        }
        retries = 0
        val message = JSONObject(respText).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val toolCalls = message.optJSONArray("tool_calls")
        if (toolCalls == null || toolCalls.length() == 0) {
            val answer = message.optString("content").ifBlank { "(תשובה ריקה)" }
            val missing = PlanState.incomplete()
            if (missing.isNotEmpty() && finalChecks < 2) {
                // Final verification against the original request: unfinished
                // steps send the agent back to fix instead of claiming done.
                finalChecks++
                onStep("בודק מול הבקשה המקורית…")
                Audit.add(ctx, "בדיקת סיום: חסרים " + missing.joinToString { it.title })
                messages.put(message)
                messages.put(JSONObject().put("role", "user").put("content",
                    "בדיקת סיום מול הבקשה המקורית: \"$goal\". שלבים שעדיין לא אומתו: " +
                    missing.joinToString("; ") { it.title } +
                    ". בדוק את העץ העדכני האחרון (או קרא read_screen אם אין), השלם או תקן את החסר בפועל, וסמן כל שלב ב-mark_step עם ראיה מהמסך. אל תסיים לפני שכולם אומתו או סומנו כנכשלו."))
                return@repeat
            }
            if (missing.isNotEmpty())
                return answer + "\n⚠️ לא הצלחתי לאמת: " + missing.joinToString(", ") { it.title }
            val failed = PlanState.steps.filter { it.status == "failed" }
            if (failed.isNotEmpty())
                return answer + "\n⚠️ שלבים שנכשלו: " + failed.joinToString(", ") { it.title }
            if (PlanState.steps.isNotEmpty())
                return finishSuccess(answer + "\n✓ כל שלבי התוכנית אומתו על המסך.")
            return finishSuccess(answer)
        }
        messages.put(message)
        for (i in 0 until toolCalls.length()) {
            val tc = toolCalls.getJSONObject(i)
            val fn = tc.getJSONObject("function")
            val name = fn.getString("name")
            val args = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
            onStep(humanStatus(name, args))
            val clickLabel = if (name == "click_element")
                AssistantAccessibilityService.lastNodes.getOrNull(args.optInt("index"))
                    ?.let { it.text.ifBlank { it.desc } } ?: "" else ""
            var result = executeTool(ctx, name, args)
            Audit.add(ctx, "$name ← ${result.take(500)}")
            val toolOk = !result.startsWith("המשתמש דחה") && !result.startsWith("חסום") &&
                !result.contains("נכשל") && !result.startsWith("לא נמצאה")
            if (toolOk) when (name) {
                "launch_app" -> if (lastLaunchedPkg.isNotBlank())
                    recorded.add(RecordedAction("launch", pkg = lastLaunchedPkg))
                "click_element" -> if (clickLabel.isNotBlank())
                    recorded.add(RecordedAction("click_text", clickLabel))
                "type_text" -> recorded.add(RecordedAction("type_text", args.optString("text")))
                "scroll" -> recorded.add(RecordedAction("scroll", args.optString("direction", "down")))
                "press_back" -> recorded.add(RecordedAction("back"))
                "press_home" -> recorded.add(RecordedAction("home"))
            }
            if (name == "mark_step") saveCheckpoint()
            if (stall.record(name, args.toString(), result)) {
                Audit.add(ctx, "זיהוי תקיעה: $name עם אותם ארגומנטים ותוצאה 3 פעמים — עוצר")
                onStep("⚠️ נתקעתי על אותה פעולה 3 פעמים — עוצר ומדווח.")
                saveCheckpoint()
                return "עצרתי כי נתקעתי: הכלי $name חזר עם אותם ארגומנטים ואותה תוצאה 3 פעמים. " +
                    "המטרה: $goal. " +
                    (if (PlanState.incomplete().isNotEmpty())
                        "שלבים שלא הושלמו: " + PlanState.incomplete().joinToString(", ") { it.title } + ". "
                    else "") +
                    if (longGoal) "המצב נשמר — אפשר להמשיך מהצ׳אט עם כפתור ׳המשך מטרה׳." else "נסה לנסח אחרת או לבדוק את המסך."
            }
            if (result.contains("[SCREENSHOT_ATTACHED]")) {
                onStep("מסתכל על המסך…")
                val vision = visionDescribe(ctx, base, key, result.substringBefore("[SCREENSHOT_ATTACHED]"))
                result = result.replace("[SCREENSHOT_ATTACHED]",
                    if (vision != null) "\nניתוח ראייה מוצלב עם מבנה המסך (המספרים בתמונה = האינדקסים בעץ):\n$vision\nהצלבה: כשיש הסכמה בין התמונה לעץ לחץ click_element לפי האינדקס. אם יש אי-התאמה בין תווית בעץ למה שמצויר, אל תנחש — קרא read_screen שוב. click_at בקואורדינטות רק למה שאין לו תיבה/אלמנט."
                    else "(שרת הראייה לא זמין כרגע, ממשיך לפי מבנה המסך בלבד)")
            }
            onStep(humanDone(name, result))
            if (name == "mark_step") onStep(PlanState.render())
            messages.put(JSONObject().put("role", "tool").put("tool_call_id", tc.optString("id")).put("content", result))
        }
    }
    saveCheckpoint()
    return "עצרתי אחרי $stepBudget צעדים." +
        (if (PlanState.incomplete().isEmpty()) "" else "\n⚠️ לא הושלם: " + PlanState.incomplete().joinToString(", ") { it.title }) +
        if (longGoal) "\nהמצב נשמר — אפשר להמשיך עם כפתור ׳המשך מטרה׳ בצ׳אט." else ""
}
