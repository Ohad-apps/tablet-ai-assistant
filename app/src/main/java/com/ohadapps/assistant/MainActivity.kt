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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
                MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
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

data class Msg(val role: String, val text: String)

@Composable
fun App(ctx: Context) {
    val prefs = remember { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var tab by remember { mutableStateOf(0) }
    var apiKey by remember { mutableStateOf(runCatching { SecureKey.decrypt(prefs.getString("key", "") ?: "") }.getOrDefault("")) }
    var baseUrl by remember { mutableStateOf(prefs.getString("base", "https://integrate.api.nvidia.com/v1") ?: "") }
    var model by remember { mutableStateOf(prefs.getString("model", "nvidia/nemotron-3.5-super-vl-120b-a12b") ?: "") }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val msgs = remember { mutableStateListOf<Msg>() }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("עוזר AI לטאבלט", style = MaterialTheme.typography.headlineMedium)
        Row {
            Button(onClick = { tab = 0 }, Modifier.padding(end = 8.dp)) { Text("צ׳אט") }
            OutlinedButton(onClick = { tab = 1 }) { Text("הגדרות") }
        }
        Spacer(Modifier.height(12.dp))
        if (tab == 1) {
            OutlinedTextField(apiKey, { apiKey = it }, label = { Text("מפתח API") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(baseUrl, { baseUrl = it }, label = { Text("Base URL") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(model, { model = it }, label = { Text("מודל") }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Button(onClick = {
                prefs.edit().putString("key", if (apiKey.isBlank()) "" else SecureKey.encrypt(apiKey.trim()))
                    .putString("base", baseUrl.trim()).putString("model", model.trim()).apply()
                tab = 0
            }) { Text("שמור") }
            Text("המפתח מוצפן ב־Android Keystore ולא נשמר כטקסט גלוי.")
            Spacer(Modifier.height(16.dp))
            Text(if (AssistantAccessibilityService.instance != null) "שירות נגישות: פעיל ✓" else "שירות נגישות: כבוי")
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("פתח הגדרות נגישות") }
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(msgs) { m ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.padding(10.dp)) {
                            Text(when(m.role){"user"->"אתה";"step"->"כלי";else->"עוזר"}, style = MaterialTheme.typography.labelMedium)
                            Text(m.text)
                        }
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row {
                OutlinedTextField(input, { input = it }, label = { Text("הודעה") }, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Button(enabled = !busy && input.isNotBlank(), onClick = {
                    val text = input.trim(); input = ""; msgs.add(Msg("user", text)); busy = true
                    scope.launch {
                        val history = msgs.toList()
                        val reply = withContext(Dispatchers.IO) {
                            agent(ctx, baseUrl, apiKey, model, history) { step ->
                                scope.launch { msgs.add(Msg("step", step)) }
                            }
                        }
                        msgs.add(Msg("assistant", reply)); busy = false
                    }
                }) { Text("שלח") }
            }
        }
    }
}


val TOOLS_JSON = """
[{"type":"function","function":{"name":"launch_app","description":"Open an installed app by name or package","parameters":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}}},
{"type":"function","function":{"name":"list_apps","description":"List installed launchable apps","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"search_files","description":"Search files on device by name","parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}}},
{"type":"function","function":{"name":"open_url","description":"Open a URL in browser","parameters":{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}}},
{"type":"function","function":{"name":"read_screen","description":"Read current screen UI tree (accessibility). Use before clicking.","parameters":{"type":"object","properties":{}}}},
{"type":"function","function":{"name":"device_info","description":"Device model, Android version, current time","parameters":{"type":"object","properties":{}}}}]
"""

fun executeTool(ctx: Context, name: String, args: JSONObject): String {
    return try {
        when (name) {
            "list_apps" -> {
                val pm = ctx.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(intent, 0).take(80)
                    .joinToString("\n") { "${it.loadLabel(pm)} (${it.activityInfo.packageName})" }
                    .ifBlank { "לא נמצאו אפליקציות" }
            }
            "launch_app" -> {
                val q = args.optString("name").trim()
                val pm = ctx.packageManager
                var launch = pm.getLaunchIntentForPackage(q)
                if (launch == null) {
                    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    val match = pm.queryIntentActivities(intent, 0).firstOrNull {
                        it.loadLabel(pm).toString().contains(q, true) || it.activityInfo.packageName.contains(q, true)
                    }
                    if (match != null) launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
                }
                if (launch == null) "לא נמצאה אפליקציה: $q"
                else { launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(launch); "נפתחה: $q" }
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
                val url = args.optString("url")
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "נפתח: $url"
            }
            "read_screen" -> AssistantAccessibilityService.instance?.readScreen()
                ?: "שירות הנגישות לא פעיל. בקש מהמשתמש להפעיל אותו בהגדרות האפליקציה."
            "device_info" -> "מכשיר: ${Build.MANUFACTURER} ${Build.MODEL}, אנדרואיד ${Build.VERSION.RELEASE}, זמן: ${java.util.Date()}"
            else -> "כלי לא מוכר: $name"
        }
    } catch (e: Exception) { "שגיאת כלי $name: ${e.message}" }
}

fun agent(ctx: Context, base: String, key: String, model: String, history: List<Msg>, onStep: (String) -> Unit): String {
    if (key.isBlank()) return "חסר מפתח API. היכנס להגדרות והדבק מפתח."
    val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    val messages = JSONArray()
    messages.put(JSONObject().put("role", "system").put("content",
        "אתה עוזר AI על טאבלט אנדרואיד. ענה בעברית קצר וברור. כשצריך פעולה במכשיר השתמש בכלים. אל תמציא תוצאות כלים."))
    history.filter { it.role == "user" || it.role == "assistant" }
        .forEach { messages.put(JSONObject().put("role", it.role).put("content", it.text)) }
    var useTools = true
    repeat(8) {
        val body = JSONObject().put("model", model).put("messages", messages).put("stream", false)
        if (useTools) { body.put("tools", JSONArray(TOOLS_JSON)); body.put("tool_choice", "auto") }
        val req = Request.Builder().url(base.trimEnd('/') + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val respText: String; val code: Int
        try {
            client.newCall(req).execute().use { r -> code = r.code; respText = r.body?.string() ?: "" }
        } catch (e: Exception) { return "שגיאת רשת: ${e.message}" }
        if (code !in 200..299) {
            if (useTools && respText.contains("tool", true)) { useTools = false; return@repeat }
            return "שגיאה $code: ${respText.take(500)}"
        }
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
            onStep("מפעיל כלי: $name $args")
            val result = executeTool(ctx, name, args)
            onStep("$name ← ${result.take(300)}")
            messages.put(JSONObject().put("role", "tool").put("tool_call_id", tc.optString("id")).put("content", result))
        }
    }
    return "עצרתי אחרי 8 צעדי כלים."
}
