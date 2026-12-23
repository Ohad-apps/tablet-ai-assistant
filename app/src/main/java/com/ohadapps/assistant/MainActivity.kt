package com.ohadapps.assistant

import android.content.Context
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
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(msgs) { m ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.padding(10.dp)) {
                            Text(if (m.role == "user") "אתה" else "עוזר", style = MaterialTheme.typography.labelMedium)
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
                        val reply = withContext(Dispatchers.IO) { chat(baseUrl, apiKey, model, msgs.toList()) }
                        msgs.add(Msg("assistant", reply)); busy = false
                    }
                }) { Text("שלח") }
            }
        }
    }
}

fun chat(base: String, key: String, model: String, history: List<Msg>): String {
    if (key.isBlank()) return "חסר מפתח API. היכנס להגדרות והדבק מפתח."
    return try {
        val arr = JSONArray()
        history.forEach { arr.put(JSONObject().put("role", it.role).put("content", it.text)) }
        val body = JSONObject().put("model", model).put("messages", arr).put("stream", false).toString()
        val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
        val req = Request.Builder().url(base.trimEnd('/') + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use { r ->
            val s = r.body?.string() ?: ""
            if (!r.isSuccessful) return "שגיאה ${r.code}: ${s.take(500)}"
            JSONObject(s).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        }
    } catch (e: Exception) { "שגיאת רשת: ${e.message}" }
}
