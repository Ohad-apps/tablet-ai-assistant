package com.ohadapps.assistant

// ---- Stage 6: advanced Telegram — pure helpers (unit-tested) ----
// Security unchanged: only allowed_chat_id may command, everyone else gets
// total silence; token stays in Keystore and out of logs (sanitizeForLog).

// Telegram Bot API hard limits: getFile downloads cap at 20MB, sendDocument
// uploads at 50MB. We enforce both with a clear Hebrew error instead of
// letting the API fail opaquely.
const val MAX_TG_DOWNLOAD_BYTES = 20_000_000L
const val MAX_TG_UPLOAD_BYTES = 50_000_000L

// Registered via setMyCommands (Hebrew descriptions) and shown in /help.
val TELEGRAM_COMMANDS: List<Pair<String, String>> = listOf(
    "status" to "מצב הטאבלט והמשימה",
    "screen" to "צילום מסך מהטאבלט",
    "stop" to "עצירת המשימה הנוכחית",
    "files" to "קבצי השיחה והפרויקט — לחיצה שולחת אליי",
    "projects" to "רשימת פרויקטים ובחירת פרויקט פעיל",
    "newchat" to "שיחה חדשה בפרויקט הפעיל",
    "models" to "המודל הפעיל לכל תפקיד",
    "auto" to "הפעלה/כיבוי של בחירת מודל אוטומטית",
    "help" to "עזרה ורשימת פקודות"
)

fun telegramHelpText(): String = buildString {
    append("עוזר AI מחובר 🌿\nשלח בקשה בעברית חופשית, קובץ או תמונה — או פקודה:\n")
    TELEGRAM_COMMANDS.forEach { (cmd, desc) -> append("/$cmd — $desc\n") }
    append("אפשר גם: \"תשלח לי את הקובץ שם.txt\"")
}

// "/projects@MyBot שם פרויקט" -> ("projects", "שם פרויקט"); null if not a command.
fun parseTelegramCommand(text: String): Pair<String, String>? {
    val t = text.trim()
    if (!t.startsWith("/")) return null
    val head = t.substringBefore(" ").substringBefore("\n")
    val cmd = head.removePrefix("/").substringBefore("@").lowercase()
    if (cmd.isBlank() || !cmd.all { it.isLetterOrDigit() || it == '_' }) return null
    return cmd to t.removePrefix(head).trim()
}

// Free-text "send me file X". Deliberately narrow so ordinary requests like
// "שלח לי הודעה לאמא" still go to the agent: needs the word קובץ or a
// file-name-looking token with an extension.
fun parseSendFileRequest(text: String): String? {
    val t = text.trim().trimEnd('.', '!', '?')
    Regex("^(?:תשלח|שלח)(?: לי)? את הקובץ\\s+(.+)$").find(t)?.let {
        return it.groupValues[1].trim().trim('"', '\'', '״').ifBlank { null }
    }
    Regex("^(?:תשלח|שלח)(?: לי)? את\\s+(\\S+\\.\\S+)$").find(t)?.let {
        return it.groupValues[1].trim().trim('"', '\'', '״').ifBlank { null }
    }
    return null
}

// Exact (case-insensitive) match wins; otherwise a unique substring match.
// Returns index, -1 = none, -2 = ambiguous.
fun findProjectIndex(names: List<String>, query: String): Int {
    val q = query.trim()
    if (q.isBlank()) return -1
    val exact = names.indexOfFirst { it.equals(q, ignoreCase = true) }
    if (exact >= 0) return exact
    val partial = names.indices.filter { names[it].contains(q, ignoreCase = true) }
    return when (partial.size) {
        1 -> partial[0]
        0 -> -1
        else -> -2
    }
}

// Executables are never accepted from Telegram (and nothing received is ever
// run). Everything else is pinned; text/image get analyzed, PDF/other not.
private val BLOCKED_INCOMING_EXTENSIONS = setOf(
    "apk", "aab", "exe", "msi", "bat", "cmd", "com", "scr", "jar", "dex",
    "so", "dll", "dylib", "bin", "run", "appimage", "deb", "rpm")

// Null = accept. Otherwise the Hebrew reason to send back.
fun incomingFileRejection(displayName: String, sizeBytes: Long): String? {
    val ext = displayName.substringAfterLast(".", "").lowercase()
    return when {
        sizeBytes > MAX_TG_DOWNLOAD_BYTES ->
            "הקובץ גדול מדי (${sizeBytes / 1_000_000}MB) — טלגרם מאפשר לבוט להוריד עד 20MB."
        ext in BLOCKED_INCOMING_EXTENSIONS ->
            "קבצי הרצה (.$ext) לא מתקבלים מטלגרם מטעמי בטיחות."
        else -> null
    }
}

fun uploadRejection(sizeBytes: Long): String? =
    if (sizeBytes > MAX_TG_UPLOAD_BYTES)
        "הקובץ גדול מדי (${sizeBytes / 1_000_000}MB) — שליחה בטלגרם מוגבלת ל־50MB."
    else null

// Telegram sends a photo in several sizes; pick the largest by file_size,
// falling back to pixel area. Input: (width, height, fileSize) triples.
fun largestPhotoIndex(sizes: List<Triple<Int, Int, Long>>): Int {
    if (sizes.isEmpty()) return -1
    return sizes.indices.maxByOrNull { i ->
        val (w, h, bytes) = sizes[i]
        if (bytes > 0) bytes else w.toLong() * h.toLong()
    } ?: -1
}

fun modelsStatusText(auto: Boolean, codeMode: Boolean,
                     roles: List<Pair<String, String>>): String = buildString {
    append("מודלים פעילים 🤖\n")
    roles.forEach { (label, model) -> append("$label: $model\n") }
    append(if (auto) "בחירה אוטומטית: דלוקה (לפי מדידות במכשיר, כל בחירה מוכרזת)"
           else "בחירה אוטומטית: כבויה (ידני לכל תפקיד)")
    append(if (codeMode) "\nמצב קוד: דלוק" else "\nמצב קוד: כבוי")
}

const val VOICE_UNSUPPORTED_TEXT =
    "הודעות קוליות בטלגרם עדיין לא נתמכות 🎤\n" +
    "תמלול מקומי עובד רק על מיקרופון חי (לא על קובץ), ואין לספק המודלים הנוכחי " +
    "endpoint תמלול חינמי מאומת — לא שולח את האודיו שלך לשירות צד־שלישי חדש בלי אישור. " +
    "כתוב לי בטקסט, או דבר למיקרופון בטאבלט/באי הצף."
