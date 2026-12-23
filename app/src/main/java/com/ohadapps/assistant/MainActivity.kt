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
    private var deferred: CompletableDeferred<Boolean>? = null
    suspend fun ask(desc: String): Boolean {
        pending = desc
        val d = CompletableDeferred<Boolean>(); deferred = d
        val r = d.await(); pending = null; return r
    }
    fun answer(ok: Boolean) { deferred?.complete(ok) }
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

val BLOCKED = listOf("bank", "paypal", "bit", "paybox", "leumi", "hapoalim", "discount", "mizrahi", "wallet")

data class Msg(val role: String, val text: String)

@Composable
fun App(ctx: Context) {
    val prefs = remember { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var tab by remember { mutableStateOf(0) }
    var apiKey by remember { mutableStateOf(runCatching { SecureKey.decrypt(prefs.getString("key", "") ?: "") }.getOrDefault("")) }
    var baseUrl by remember { mutableStateOf(prefs.getString("base", "https://integrate.api.nvidia.com/v1") ?: "") }
    var model by remember { mutableStateOf(prefs.getString("model", "nvidia/nemotron-3.5-super-vl-120b-a12b") ?: "") }
    var visionModel by remember { mutableStateOf(prefs.getString("vision_model", "nvidia/nemotron-3.5-super-vl-120b-a12b") ?: "") }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val msgs = remember { mutableStateListOf<Msg>() }
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var manualOpen by remember { mutableStateOf(apiKey.isBlank()) }
    var checking by remember { mutableStateOf(false) }
    var noAsk by remember { mutableStateOf(prefs.getBoolean("no_ask", false)) }
    val availability = remember { mutableStateListOf<Pair<String, String>>() }
    LaunchedEffect(Unit) { Audit.load(ctx) }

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
            Button(enabled = !checking, shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 13.dp),
                onClick = {
                    checking = true; availability.clear()
                    scope.launch {
                        val results = withContext(Dispatchers.IO) { pingChain(baseUrl, apiKey) }
                        availability.addAll(results.map { it.first to it.second })
                        val best = results.firstOrNull { it.third }
                        if (best != null) {
                            model = best.first.substringAfter("· ").trim()
                            prefs.edit().putString("model", model)
                                .putString("base", baseUrl.trim())
                                .putString("key", if (apiKey.isBlank()) "" else SecureKey.encrypt(apiKey.trim()))
                                .apply()
                        }
                        checking = false
                    }
                }) { Text(if (checking) "בודק זמינות…" else "בדיקת זמינות סוכנים — רשימה סטנדרטית") }
            if (checking) { Spacer(Modifier.height(8.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }
            availability.forEach { (name, status) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(50))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (status.startsWith("✓")) "🟢" else "🔴")
                    Spacer(Modifier.width(8.dp))
                    Text(name, Modifier.weight(1f))
                    Text(status, style = MaterialTheme.typography.labelMedium)
                }
            }
            if (availability.isNotEmpty())
                Text("נבחר אוטומטית הזמין הגבוה ביותר ברשימה.",
                    style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(12.dp))
            OutlinedButton(shape = RoundedCornerShape(50),
                onClick = { manualOpen = !manualOpen }) { Text("הכנס ידנית") }
            Spacer(Modifier.height(8.dp))
            if (manualOpen) {
            OutlinedTextField(apiKey, { apiKey = it }, label = { Text("מפתח API") }, singleLine = true, shape = RoundedCornerShape(24.dp), visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(baseUrl, { baseUrl = it }, label = { Text("Base URL") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(model, { model = it }, label = { Text("מודל טקסט מהיר") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(visionModel, { visionModel = it }, label = { Text("מודל ראייה (רק עם צילום מסך)") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Button(shape = RoundedCornerShape(50), onClick = {
                prefs.edit().putString("key", if (apiKey.isBlank()) "" else SecureKey.encrypt(apiKey.trim()))
                    .putString("base", baseUrl.trim()).putString("model", model.trim())
                    .putString("vision_model", visionModel.trim()).apply()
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
            }
        } else {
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
                            Text(m.text, color = if (isUser) MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedButton(onClick = { job?.cancel(); Gate.answer(false); busy = false }) { Text("עצור") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(input, { input = it }, label = { Text("הודעה") },
                    shape = RoundedCornerShape(50), modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Button(enabled = !busy && input.isNotBlank(),
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
                    onClick = {
                    val text = input.trim(); input = ""; msgs.add(Msg("user", text)); busy = true
                    job = scope.launch {
                        try {
                            val history = msgs.toList()
                            val reply = withContext(Dispatchers.IO) {
                                agent(ctx, baseUrl, apiKey, model, history) { step ->
                                    scope.launch { msgs.add(Msg("step", step)) }
                                }
                            }
                            msgs.add(Msg("assistant", reply))
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            msgs.add(Msg("step", "הופסק על ידי המשתמש"))
                        } finally { busy = false }
                    }
                }) { Text("שלח") }
            }
        }
    }
}


val TOOLS_JSON = """
[{"type":"function","function":{"name":"launch_app","description":"Open an installed app by Hebrew or English name or package. Call this directly with the name the user said (e.g. יוטיוב, דפדפן); do NOT call list_apps first to check if it exists.","parameters":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}}},
{"type":"function","function":{"name":"list_apps","description":"Search installed launchable apps. Always pass query (Hebrew or English, e.g. יוטיוב) when looking for a specific app; empty query lists all.","parameters":{"type":"object","properties":{"query":{"type":"string"}}}}},
{"type":"function","function":{"name":"search_files","description":"Search files on device by name","parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}}},
{"type":"function","function":{"name":"open_url","description":"Open a URL in browser","parameters":{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}}},
{"type":"function","function":{"name":"read_screen","description":"Read current screen UI tree (accessibility). Use before clicking.","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"click_element","description":"Click element by index from read_screen (needs user approval)","parameters":{"type":"object","properties":{"index":{"type":"integer"}},"required":["index"]}}},
{"type":"function","function":{"name":"click_at","description":"Click at normalized screen coordinates x,y in 0..1000 from the screenshot vision analysis (needs user approval). Prefer click_element when a tree index matches.","parameters":{"type":"object","properties":{"x":{"type":"integer"},"y":{"type":"integer"},"label":{"type":"string"}},"required":["x","y"]}}},
{"type":"function","function":{"name":"type_text","description":"Type into focused field (needs user approval)","parameters":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}}},
{"type":"function","function":{"name":"scroll","description":"Scroll screen up or down","parameters":{"type":"object","properties":{"direction":{"type":"string","enum":["up","down"]}},"required":["direction"]}}},
{"type":"function","function":{"name":"press_back","description":"Press Android back","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"press_home","description":"Press Android home","parameters":{"type":"object","properties":{}}}},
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

suspend fun executeTool(ctx: Context, name: String, args: JSONObject): String {
    val sensitive = name in listOf("click_element", "click_at", "type_text", "launch_app", "open_url")
    if (sensitive) {
        val desc = when (name) {
            "click_element" -> "לחיצה על " + (AssistantAccessibilityService.lastNodes.getOrNull(args.optInt("index"))?.let { it.text.ifBlank { it.desc } }?.ifBlank { "אלמנט" } ?: "אלמנט")
            "click_at" -> "לחיצה על ${args.optString("label").ifBlank { "נקודה במסך" }}"
            "type_text" -> "הקלדה: ${args.optString("text")}"
            "launch_app" -> "פתיחת אפליקציה: ${args.optString("name")}"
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
    return try {
        when (name) {
            "click_element" -> {
                AssistantAccessibilityService.lastNodes.getOrNull(args.optInt("index"))?.let {
                    TapMarker.show(ctx, it.bounds.centerX().toFloat(), it.bounds.centerY().toFloat()) }
                kotlinx.coroutines.delay(750)
                svc!!.clickIndex(args.optInt("index")) }
            "click_at" -> {
                val dm = ctx.resources.displayMetrics
                val x = args.optInt("x") / 1000f * dm.widthPixels
                val y = args.optInt("y") / 1000f * dm.heightPixels
                TapMarker.show(ctx, x, y); kotlinx.coroutines.delay(750)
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
                else { launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(launch); "נפתחה: $label" }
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
                val shot = runCatching { svc.captureScreen(ctx) }.getOrNull()
                if (shot == null) tree + "\n(צילום מסך לא זמין)"
                else tree + "\n[SCREENSHOT_ATTACHED]" }
            "device_info" -> "מכשיר: ${Build.MANUFACTURER} ${Build.MODEL}, אנדרואיד ${Build.VERSION.RELEASE}, זמן: ${java.util.Date()}"
            else -> "כלי לא מוכר: $name"
        }
    } catch (e: Exception) { "שגיאת כלי $name: ${e.message}" }
}


// Standard chain: highest first. Ping = streaming "hi", no thinking,
// available only if first token arrives within 5 seconds.
val CHAIN = listOf(
    "Kimi" to "moonshotai/kimi-k3.1-pro",
    "GLM" to "z-ai/glm-5.3-flash",
    "Step" to "stepfun-ai/step-5-preview",
    "MiniMax" to "minimaxai/minimax-m3.1-flash",
    "Inkling" to "thinkingmachines/inkling-2-small"
)
fun pingChain(base: String, key: String): List<Triple<String, String, Boolean>> {
    if (key.isBlank()) return CHAIN.map { Triple("${it.first} · ${it.second}", "✗ חסר מפתח", false) }
    val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS).build()
    return CHAIN.map { (name, modelId) ->
        val label = "$name · $modelId"
        val started = System.currentTimeMillis()
        try {
            val body = JSONObject().put("model", modelId).put("stream", true)
                .put("max_tokens", 8)
                .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                .put("messages", JSONArray().put(
                    JSONObject().put("role", "user").put("content", "hi")))
            val req = Request.Builder().url(base.trimEnd('/') + "/chat/completions")
                .header("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            client.newCall(req).execute().use { r ->
                if (r.code !in 200..299) return@map Triple(label, "✗ HTTP ${r.code}", false)
                val src = r.body?.source() ?: return@map Triple(label, "✗ ריק", false)
                // first SSE data line with content/reasoning = first token
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (System.currentTimeMillis() - started > 5000)
                        return@map Triple(label, "✗ אין טוקן ראשון תוך 5 שניות", false)
                    if (line.startsWith("data:") && line.length > 12 && !line.contains("[DONE]")) {
                        val secs = (System.currentTimeMillis() - started) / 1000.0
                        return@map Triple(label, "✓ זמין (${"%.1f".format(secs)} שנ׳)", true)
                    }
                }
                Triple(label, "✗ אין טוקן ראשון", false)
            }
        } catch (e: Exception) {
            Triple(label, "✗ ${e.javaClass.simpleName}", false)
        }
    }
}

suspend fun agent(ctx: Context, base: String, key: String, model: String, history: List<Msg>, onStep: (String) -> Unit): String {
    // Active screen mirroring during the run: capture every 4s, overwrite the
    // single local copy. Skips sensitive apps. Never stored in any cloud.
    val mirror = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        while (true) {
            val svc = AssistantAccessibilityService.instance
            val pkg = svc?.currentPackage()?.lowercase() ?: ""
            if (svc != null && BLOCKED.none { it in pkg })
                runCatching { svc.captureScreen(ctx) }
            kotlinx.coroutines.delay(4000)
        }
    }
    try { return agentInner(ctx, base, key, model, history, onStep) }
    finally { mirror.cancel() }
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
    else -> "עובד…"
}
fun humanDone(name: String, result: String): String = when {
    result.startsWith("המשתמש דחה") -> "הפעולה נדחתה"
    result.startsWith("חסום") -> "חסום מטעמי בטיחות"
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
            "Screenshot of an Android tablet with Set-of-Mark numbered green boxes. Each number is an element index. List relevant numbered elements: number + what it is (Hebrew if visible). The agent will click by number (click_element index). Also note important visible items without a box with normalized 0..1000 coordinates for click_at. Accessibility tree:\n" + tree.take(3000)))
        .put(JSONObject().put("type", "image_url").put("image_url",
            JSONObject().put("url", "data:image/jpeg;base64,$b64")))
    val visionModel = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        .getString("vision_model", "nvidia/nemotron-3.5-super-vl-120b-a12b")
    val body = JSONObject().put("model", visionModel)
        .put("stream", false).put("max_tokens", 700)
        .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
    val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
    val req = Request.Builder().url(base.trimEnd('/') + "/chat/completions")
        .header("Authorization", "Bearer $key")
        .post(body.toString().toRequestBody("application/json".toMediaType())).build()
    // 503 "content safety screening temporarily unavailable" = NVIDIA screening
    // outage (transient): retry with backoff. 422 = rejected: do not retry same image.
    for (attempt in 0..2) {
        val out = runCatching {
            client.newCall(req).execute().use { r ->
                val txt = r.body?.string() ?: ""
                when {
                    r.code in 200..299 -> JSONObject(txt).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").optString("content").ifBlank { null } to false
                    r.code == 503 || r.code == 429 || r.code >= 500 -> null to true
                    else -> null to false
                }
            }
        }.getOrNull() ?: (null to true)
        if (out.first != null || !out.second) return out.first
        if (attempt < 2) Thread.sleep(2000L * (attempt + 1) * (attempt + 1))
    }
    return null
}
suspend fun agentInner(ctx: Context, base: String, key: String, model: String, history: List<Msg>, onStep: (String) -> Unit): String {
    if (key.isBlank()) return "חסר מפתח API. היכנס להגדרות והדבק מפתח."
    val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    val messages = JSONArray()
    messages.put(JSONObject().put("role", "system").put("content",
        "אתה עוזר AI על טאבלט סמסונג (${Build.MANUFACTURER} ${Build.MODEL}, One UI, ממשק בעברית, לרוחב). ענה בעברית קצר וברור. כשצריך פעולה במכשיר השתמש בכלים. אל תמציא תוצאות כלים. " +
        "חשוב: לפני כל חיפוש, תרגם בעצמך שם אפליקציה בעברית לאפליקציית סמסונג המתאימה וקרא ישירות ל-launch_app עם השם המקורי; אל תבדוק קודם ב-list_apps ואל תסיק שאפליקציה לא מותקנת מרשימה חלקית. " +
        "מיפוי שמות: פתקים/הערות = Samsung Notes, יומן/לוח שנה = Calendar של סמסונג (לא יומן הביקורת של האפליקציה הזו), גלריה/תמונות = Gallery, מצלמה = Camera, הגדרות = Settings, קבצים/הקבצים שלי = My Files, שעון = Clock, מחשבון = Calculator, הודעות = Messages, טלפון = Phone, אנשי קשר = Contacts, דפדפן/אינטרנט = Samsung Internet או Chrome, חנות = Play Store, מפות = Maps, מייל = Gmail, יוטיוב = YouTube, וואטסאפ = WhatsApp. " +
        "אם ביקשו ליצור פתק/אירוע חדש: פתח את האפליקציה, קרא מסך, לחץ על כפתור היצירה (+ / חדש), הקלד, שמור. אל תעצור אחרי הפתיחה."))
    history.filter { it.role == "user" || it.role == "assistant" }
        .forEach { messages.put(JSONObject().put("role", it.role).put("content", it.text)) }
    var useTools = true
    var useReasoning = true
    var activeModel = model
    var retries = 0
    repeat(16) {
        val body = JSONObject().put("model", activeModel).put("messages", messages).put("stream", false)
        if (useReasoning) body.put("reasoning_effort", "low")
        if (useTools) { body.put("tools", JSONArray(TOOLS_JSON)); body.put("tool_choice", "auto") }
        val req = Request.Builder().url(base.trimEnd('/') + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val respText: String; val code: Int
        try {
            client.newCall(req).execute().use { r -> code = r.code; respText = r.body?.string() ?: "" }
        } catch (e: Exception) { return "שגיאת רשת: ${e.message}" }
        if (code !in 200..299) {
            if (useReasoning && respText.contains("reasoning", true)) { useReasoning = false; return@repeat }
            if (useTools && respText.contains("tool", true)) { useTools = false; return@repeat }
            if (code == 503 || code == 429 || code >= 500) {
                // Transient provider outage (e.g. NVIDIA safety screening down):
                // retry with backoff, then fall back to next chain model.
                if (retries < 2) {
                    retries++
                    onStep("השרת עמוס כרגע, מנסה שוב…")
                    kotlinx.coroutines.delay(2000L * retries * retries)
                    return@repeat
                }
                val idx = CHAIN.indexOfFirst { it.second == activeModel }
                val next = CHAIN.getOrNull(idx + 1)?.second
                if (next != null) {
                    activeModel = next; retries = 0
                    onStep("המודל לא עונה, עובר למודל הבא…")
                    Audit.add(ctx, "מעבר מודל בגלל $code: $next")
                    return@repeat
                }
                return "השרת של המודל לא זמין כרגע (שגיאה $code). זה לא המכשיר שלך. נסה שוב בעוד דקה, או בדוק זמינות סוכנים בהגדרות."
            }
            if (code == 422) return "הבקשה נדחתה על ידי מסנן הבטיחות של הספק. נסה לנסח אחרת או להחליף מודל בהגדרות."
            if (code == 401 || code == 403) return "המפתח נדחה (שגיאה $code). בדוק את מפתח ה-API בהגדרות."
            return "משהו השתבש מול השרת (שגיאה $code). נסה שוב, ואם זה חוזר החלף מודל בהגדרות."
        }
        retries = 0
        val message = JSONObject(respText).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val toolCalls = message.optJSONArray("tool_calls")
        if (toolCalls == null || toolCalls.length() == 0) {
            return message.optString("content").ifBlank { "(תשובה ריקה)" }
        }
        messages.put(message)
        for (i in 0 until toolCalls.length()) {
            val tc = toolCalls.getJSONObject(i)
            val fn = tc.getJSONObject("function")
            val name = fn.getString("name")
            val args = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
            onStep(humanStatus(name, args))
            var result = executeTool(ctx, name, args)
            Audit.add(ctx, "$name ← ${result.take(500)}")
            if (result.contains("[SCREENSHOT_ATTACHED]")) {
                onStep("מסתכל על המסך…")
                val vision = visionDescribe(ctx, base, key, result.substringBefore("[SCREENSHOT_ATTACHED]"))
                result = result.replace("[SCREENSHOT_ATTACHED]",
                    if (vision != null) "\nניתוח ראייה (צילום מסך):\n$vision" else "(שרת הראייה לא זמין כרגע, ממשיך לפי מבנה המסך בלבד)")
            }
            onStep(humanDone(name, result))
            messages.put(JSONObject().put("role", "tool").put("tool_call_id", tc.optString("id")).put("content", result))
        }
    }
    return "עצרתי אחרי 8 צעדי כלים."
}
