package com.ohadapps.assistant.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File

// ---- Stage 3: chat attachments + project files (SAF only) ----
// No MANAGE_EXTERNAL_STORAGE, no broad storage permission. The agent can only
// read files the user attached/pinned (FileRef rows), by display name.

const val MAX_TEXT_BYTES = 200_000          // hard read cap for text files
const val MAX_CONTEXT_CHARS = 20_000        // what actually enters the prompt
const val MAX_IMAGE_BYTES = 4_000_000       // vision attachment cap

enum class AttachmentKind { TEXT, IMAGE, PDF, OTHER }

private val TEXT_EXTENSIONS = setOf(
    "txt", "md", "markdown", "json", "csv", "tsv", "xml", "html", "htm", "log",
    "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "css", "sh", "yml",
    "yaml", "toml", "ini", "cfg", "properties", "gradle", "sql", "c", "h",
    "cpp", "rs", "go", "rb", "php", "swift", "env.example", "gitignore")
private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

fun attachmentKind(mimeType: String, displayName: String): AttachmentKind {
    val mime = mimeType.lowercase().substringBefore(";").trim()
    val ext = displayName.substringAfterLast(".", "").lowercase()
    return when {
        mime == "application/pdf" || ext == "pdf" -> AttachmentKind.PDF
        mime.startsWith("image/") || ext in IMAGE_EXTENSIONS -> AttachmentKind.IMAGE
        mime.startsWith("text/") || mime in setOf(
            "application/json", "application/xml", "application/javascript",
            "application/x-yaml", "application/toml") || ext in TEXT_EXTENSIONS ->
            AttachmentKind.TEXT
        else -> AttachmentKind.OTHER
    }
}

// Strip path separators / traversal / control chars from a model- or
// user-supplied file name. Never returns blank or a dot-file.
fun safeFileName(raw: String): String {
    var name = raw.trim().replace('\\', '/').substringAfterLast('/')
    name = name.replace(Regex("[\\u0000-\\u001F<>:\"|?*]"), "_")
        .trim().trim('.').take(80).trim()
    if (name.isBlank()) name = "קובץ.txt"
    if (!name.contains('.')) name += ".txt"
    return name
}

// Truncate file text for the prompt, saying so honestly when cut.
fun truncateForContext(text: String, maxChars: Int = MAX_CONTEXT_CHARS): String =
    if (text.length <= maxChars) text
    else text.take(maxChars) + "\n…[הטקסט נחתך: מוצגים $maxChars מתוך ${text.length} תווים]"

// The block that rides inside the user message so the model sees the file.
// PDF/other: honest note, no invented extraction.
fun attachmentContextBlock(displayName: String, kind: AttachmentKind,
                           textContent: String?): String = when (kind) {
    AttachmentKind.TEXT ->
        "\n\n📎 קובץ מצורף: $displayName\n--- תוכן הקובץ ---\n" +
            truncateForContext(textContent ?: "") + "\n--- סוף קובץ ---"
    AttachmentKind.PDF ->
        "\n\n📎 קובץ מצורף: $displayName (PDF). אין באפליקציה חילוץ טקסט מ־PDF, " +
            "אז התוכן לא נקרא — הקובץ רק מוצמד לשיחה/לפרויקט. אמור זאת בכנות אם שואלים על תוכנו."
    AttachmentKind.IMAGE ->
        "\n\n📎 תמונה מצורפת: $displayName" +
            (textContent?.takeIf { it.isNotBlank() }?.let { "\nניתוח התמונה: $it" }
                ?: "\n(ניתוח התמונה לא זמין כרגע)")
    AttachmentKind.OTHER ->
        "\n\n📎 קובץ מצורף: $displayName. סוג הקובץ לא נקרא כטקסט — הוא רק מוצמד לשיחה/לפרויקט."
}

// Refuse anything that looks like a system path; agent file access is by
// display name against FileRef rows only, this is a second belt.
fun looksLikeSystemPath(name: String): Boolean {
    val n = name.trim().lowercase()
    return n.startsWith("/") || n.contains("..") ||
        listOf("/system", "/data/", "/proc", "/sys", "android/data")
            .any { it in n }
}

fun displayNameOf(ctx: Context, uri: Uri): String {
    var display = uri.lastPathSegment?.substringAfterLast('/') ?: "קובץ"
    runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.let { display = it }
        }
    }
    return display
}

// Bounded text read: at most MAX_TEXT_BYTES, decoded leniently as UTF-8.
fun readUriText(ctx: Context, uri: Uri): String? = runCatching {
    ctx.contentResolver.openInputStream(uri)?.use { input ->
        val buf = ByteArray(MAX_TEXT_BYTES + 1)
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        val over = total > MAX_TEXT_BYTES
        val text = String(buf, 0, minOf(total, MAX_TEXT_BYTES), Charsets.UTF_8)
        if (over) text + "\n…[הקובץ גדול מ־200KB, נקראו רק תחילתו]" else text
    }
}.getOrNull()

fun readUriBytes(ctx: Context, uri: Uri, maxBytes: Int = MAX_IMAGE_BYTES): ByteArray? =
    runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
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

// App-private project files dir (write_text_file target). No external storage.
fun projectFilesDir(ctx: Context): File =
    File(ctx.filesDir, "project_files").apply { mkdirs() }

fun writeProjectTextFile(ctx: Context, rawName: String, content: String): File {
    val file = File(projectFilesDir(ctx), safeFileName(rawName))
    file.writeText(content.take(500_000), Charsets.UTF_8)
    return file
}

// Files received over Telegram land in app-private storage (never executed,
// name sanitized, collisions get a timestamp suffix instead of overwriting).
fun writeIncomingTelegramFile(ctx: Context, rawName: String, bytes: ByteArray): File {
    val dir = File(ctx.filesDir, "telegram_files").apply { mkdirs() }
    var file = File(dir, safeFileName(rawName))
    if (file.exists()) {
        val stem = file.nameWithoutExtension
        val ext = file.extension
        file = File(dir, "$stem-${System.currentTimeMillis() / 1000}.$ext")
    }
    file.writeBytes(bytes)
    return file
}

// Resolve a stored FileRef uri for open/share: SAF content:// passes through,
// app-private file:// goes through FileProvider.
fun shareableUri(ctx: Context, stored: String): Uri? = runCatching {
    val uri = Uri.parse(stored)
    if (uri.scheme == "file") {
        val f = File(uri.path ?: return null)
        if (!f.exists()) return null
        FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
    } else uri
}.getOrNull()

fun openFileIntent(ctx: Context, stored: String, mimeType: String): Intent? {
    val uri = shareableUri(ctx, stored) ?: return null
    return Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, mimeType.ifBlank { "*/*" })
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
}

fun shareFileIntent(ctx: Context, stored: String, mimeType: String,
                    displayName: String): Intent? {
    val uri = shareableUri(ctx, stored) ?: return null
    val send = Intent(Intent.ACTION_SEND)
        .setType(mimeType.ifBlank { "*/*" })
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, displayName)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return Intent.createChooser(send, "שתף קובץ")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
