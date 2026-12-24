package com.ohadapps.assistant.data

import android.content.Context
import androidx.room.Room
import java.util.Calendar

// ---- Pure helpers (unit-tested) ----

fun conversationTitleFrom(text: String): String {
    val t = text.trim().replace(Regex("\\s+"), " ")
    return if (t.isBlank()) "שיחה חדשה" else t.take(42)
}

fun matchesSearch(title: String, projectName: String?, query: String): Boolean {
    val q = query.trim()
    if (q.isBlank()) return true
    return title.contains(q, ignoreCase = true) ||
        (projectName?.contains(q, ignoreCase = true) == true)
}

private fun startOfDay(ts: Long): Long = Calendar.getInstance().apply {
    timeInMillis = ts
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

fun dateGroupLabel(ts: Long, now: Long = System.currentTimeMillis()): String {
    val day = 24L * 60 * 60 * 1000
    val today = startOfDay(now)
    return when {
        ts >= today -> "היום"
        ts >= today - day -> "אתמול"
        ts >= today - 7 * day -> "השבוע"
        ts >= today - 30 * day -> "החודש"
        else -> "קודם"
    }
}

fun groupByDate(
    conversations: List<ConversationEntity>,
    now: Long = System.currentTimeMillis()
): List<Pair<String, List<ConversationEntity>>> {
    val order = listOf("היום", "אתמול", "השבוע", "החודש", "קודם")
    val grouped = conversations.groupBy { dateGroupLabel(it.updatedAt, now) }
    return order.mapNotNull { label -> grouped[label]?.let { label to it } }
}

// ---- Store wrapper ----
// Small local dataset: allowMainThreadQueries keeps every call site simple
// and synchronous (chat UI, island, Telegram service). No secrets stored here.
object Store {
    @Volatile private var db: AppDatabase? = null

    fun db(ctx: Context): AppDatabase = db ?: synchronized(this) {
        db ?: Room.databaseBuilder(
            ctx.applicationContext, AppDatabase::class.java, "assistant.db")
            .allowMainThreadQueries()
            .fallbackToDestructiveMigration()
            .build().also { db = it }
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun activeConversationId(ctx: Context): Long =
        prefs(ctx).getLong("active_conversation_id", 0L)

    fun projects(ctx: Context): List<ProjectEntity> =
        runCatching { db(ctx).projects().all() }.getOrDefault(emptyList())

    fun conversations(ctx: Context): List<ConversationEntity> =
        runCatching { db(ctx).conversations().all() }.getOrDefault(emptyList())

    fun messages(ctx: Context, conversationId: Long): List<MessageEntity> =
        runCatching { db(ctx).messages().forConversation(conversationId) }
            .getOrDefault(emptyList())

    fun projectFiles(ctx: Context, projectId: Long): List<FileRefEntity> =
        runCatching { db(ctx).fileRefs().forProject(projectId) }.getOrDefault(emptyList())

    fun conversationFiles(ctx: Context, conversationId: Long): List<FileRefEntity> =
        runCatching { db(ctx).fileRefs().forConversation(conversationId) }
            .getOrDefault(emptyList())

    // Every file the user attached/pinned or the agent wrote — the ONLY set
    // the file tools may touch (by display name, never by path).
    fun allFileRefs(ctx: Context): List<FileRefEntity> =
        runCatching { db(ctx).fileRefs().all() }.getOrDefault(emptyList())

    fun activeProjectId(ctx: Context): Long =
        prefs(ctx).getLong("active_project_id", 0L)

    fun recentBenchmarks(ctx: Context, limit: Int = 100): List<ModelBenchmarkEntity> =
        runCatching { db(ctx).benchmarks().recent(limit) }.getOrDefault(emptyList())

    fun createProject(ctx: Context, name: String, instructions: String): Long {
        val id = db(ctx).projects().insert(
            ProjectEntity(name = name.trim().ifBlank { "פרויקט" },
                instructions = instructions.trim()))
        syncActiveProjectPrefs(ctx)
        return id
    }

    fun updateProject(ctx: Context, project: ProjectEntity) {
        db(ctx).projects().update(project.copy(
            name = project.name.trim().ifBlank { "פרויקט" },
            instructions = project.instructions.trim(),
            updatedAt = System.currentTimeMillis()))
        syncActiveProjectPrefs(ctx)
    }

    fun deleteProject(ctx: Context, id: Long) {
        db(ctx).projects().delete(id) // conversations keep living, projectId -> NULL
        syncActiveProjectPrefs(ctx)
    }

    fun newConversation(ctx: Context, projectId: Long?, source: String = "chat"): Long {
        val id = db(ctx).conversations().insert(
            ConversationEntity(projectId = projectId, source = source))
        setActiveConversation(ctx, id)
        return id
    }

    fun deleteConversation(ctx: Context, id: Long) {
        db(ctx).conversations().delete(id)
        if (activeConversationId(ctx) == id) {
            val next = conversations(ctx).firstOrNull()
            if (next != null) setActiveConversation(ctx, next.id)
            else newConversation(ctx, null)
        }
    }

    fun setActiveConversation(ctx: Context, id: Long) {
        prefs(ctx).edit().putLong("active_conversation_id", id).apply()
        syncActiveProjectPrefs(ctx)
    }

    // The active conversation, creating one on first use. Survives app close.
    fun ensureActiveConversation(ctx: Context, source: String = "chat"): Long {
        val active = activeConversationId(ctx)
        if (active != 0L && db(ctx).conversations().byId(active) != null) return active
        val latest = conversations(ctx).firstOrNull()
        if (latest != null) { setActiveConversation(ctx, latest.id); return latest.id }
        return newConversation(ctx, null, source)
    }

    fun appendMessage(ctx: Context, conversationId: Long, role: String, text: String) {
        if (text.isBlank()) return
        runCatching {
            val d = db(ctx)
            val conv = d.conversations().byId(conversationId) ?: return
            val firstUser = role == "user" && d.messages().count(conversationId) == 0
            d.messages().insert(MessageEntity(
                conversationId = conversationId, role = role, text = text))
            val now = System.currentTimeMillis()
            if (firstUser || conv.title == "שיחה חדשה" && role == "user")
                d.conversations().retitle(conversationId, conversationTitleFrom(text), now)
            else d.conversations().touch(conversationId, now)
        }
    }

    fun appendToActive(ctx: Context, role: String, text: String, source: String = "chat"): Long {
        val id = ensureActiveConversation(ctx, source)
        appendMessage(ctx, id, role, text)
        return id
    }

    fun addFileRef(ctx: Context, projectId: Long?, conversationId: Long?,
                   uri: String, displayName: String, mimeType: String = ""): Long {
        val id = db(ctx).fileRefs().insert(FileRefEntity(
            projectId = projectId, conversationId = conversationId, uri = uri,
            displayName = displayName, mimeType = mimeType))
        syncActiveProjectPrefs(ctx)
        return id
    }

    fun deleteFileRef(ctx: Context, id: Long) {
        db(ctx).fileRefs().delete(id)
        syncActiveProjectPrefs(ctx)
    }

    fun recordBenchmark(ctx: Context, model: String, kind: String,
                        latencyMs: Long, ok: Boolean) {
        runCatching {
            db(ctx).benchmarks().insert(ModelBenchmarkEntity(
                model = model, kind = kind, latencyMs = latencyMs, ok = ok))
        }
    }

    // Mirror the active conversation's project instructions (+ attached file
    // names) into prefs, where agentInner reads them on every run — so chat,
    // island and Telegram all get the same project context.
    fun syncActiveProjectPrefs(ctx: Context) {
        runCatching {
            val d = db(ctx)
            val conv = d.conversations().byId(activeConversationId(ctx))
            val project = conv?.projectId?.let { d.projects().byId(it) }
            val files = project?.let { d.fileRefs().forProject(it.id) } ?: emptyList()
            val block = buildString {
                if (project != null) {
                    append("פרויקט: ").append(project.name)
                    if (project.instructions.isNotBlank())
                        append("\n").append(project.instructions)
                    if (files.isNotEmpty())
                        append("\nקבצים מוצמדים לפרויקט: ")
                            .append(files.joinToString(", ") { it.displayName })
                }
            }
            prefs(ctx).edit()
                .putString("active_project_instructions", block)
                .putLong("active_project_id", project?.id ?: 0L)
                .apply()
        }
    }
}
