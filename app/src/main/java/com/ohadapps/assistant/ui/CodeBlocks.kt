package com.ohadapps.assistant.ui

// ---- Stage 7: light code mode — fenced code blocks in chat (pure) ----
// No IDE, no compiler: clean monospace LTR box + copy + save-to-project.

sealed class CodeSegment {
    data class Text(val text: String) : CodeSegment()
    data class Code(val language: String, val code: String) : CodeSegment()
}

private val FENCE = Regex("```([^\\n`]*)\\n([\\s\\S]*?)(?:```|$)")

// Split a message into text / code segments. An unclosed fence (streaming or
// truncated reply) still renders as code instead of raw backticks.
fun parseCodeBlocks(text: String): List<CodeSegment> {
    val out = mutableListOf<CodeSegment>()
    var pos = 0
    for (m in FENCE.findAll(text)) {
        if (m.range.first > pos) {
            val before = text.substring(pos, m.range.first)
            if (before.isNotBlank()) out.add(CodeSegment.Text(before.trim('\n')))
        }
        out.add(CodeSegment.Code(
            language = m.groupValues[1].trim().lowercase().take(24),
            code = m.groupValues[2].trimEnd('\n')))
        pos = m.range.last + 1
    }
    if (pos < text.length) {
        val tail = text.substring(pos)
        if (tail.isNotBlank()) out.add(CodeSegment.Text(tail.trim('\n')))
    }
    if (out.isEmpty() && text.isNotBlank()) out.add(CodeSegment.Text(text))
    return out
}

fun hasCodeBlock(text: String): Boolean = text.contains("```")

private val LANG_EXTENSIONS = mapOf(
    "kotlin" to "kt", "kt" to "kt", "java" to "java", "python" to "py",
    "py" to "py", "javascript" to "js", "js" to "js", "typescript" to "ts",
    "ts" to "ts", "html" to "html", "css" to "css", "json" to "json",
    "xml" to "xml", "sh" to "sh", "bash" to "sh", "shell" to "sh",
    "sql" to "sql", "c" to "c", "cpp" to "cpp", "c++" to "cpp",
    "rust" to "rs", "rs" to "rs", "go" to "go", "swift" to "swift",
    "yaml" to "yml", "yml" to "yml", "toml" to "toml", "markdown" to "md",
    "md" to "md", "gradle" to "gradle", "php" to "php", "ruby" to "rb")

// Suggested file name when saving a block into the project.
fun codeFileName(language: String, index: Int = 1): String {
    val ext = LANG_EXTENSIONS[language.trim().lowercase()] ?: "txt"
    return if (index <= 1) "code.$ext" else "code-$index.$ext"
}

// Prompt block appended only when code mode is on (routing to the code-role
// model already happens in textRoleFor). Pure so it is unit-testable.
fun codeModePromptBlock(): String =
    " מצב קוד דלוק: כשאתה כותב קוד, שים אותו תמיד בבלוק מגודר עם שם שפה " +
    "(```kotlin וכו׳), קובץ שלם ורץ ככל האפשר ולא קטעים. הסבר קצר בעברית לפני/אחרי הבלוק. " +
    "אם המשתמש מבקש לשמור, שמור עם write_text_file בשם קובץ מתאים לפרויקט. " +
    "אין באפליקציה IDE או קומפיילר — אל תטען שהרצת או קימפלת קוד."
