package com.ohadapps.assistant.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.ohadapps.assistant.data.ConversationEntity
import com.ohadapps.assistant.data.FileRefEntity
import com.ohadapps.assistant.data.ProjectEntity
import com.ohadapps.assistant.data.groupByDate
import com.ohadapps.assistant.data.matchesSearch

// RTL chats room: search, projects/folders, conversations grouped by date.
// Sage-green / warm-white bubbles, matching the rest of the app.
@Composable
fun ChatSidebar(
    conversations: List<ConversationEntity>,
    projects: List<ProjectEntity>,
    activeConversationId: Long,
    selectedProjectId: Long?, // null = all; -1 = no project
    projectFiles: List<FileRefEntity>,
    onSelectProject: (Long?) -> Unit,
    onNewConversation: () -> Unit,
    onOpenConversation: (ConversationEntity) -> Unit,
    onDeleteConversation: (ConversationEntity) -> Unit,
    onNewProject: () -> Unit,
    onEditProject: (ProjectEntity) -> Unit,
    onAttachFile: () -> Unit,
    onDeleteFile: (FileRefEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    var query by remember { mutableStateOf("") }
    val projectName = { id: Long? -> projects.firstOrNull { it.id == id }?.name }
    val visible = conversations.filter { c ->
        (selectedProjectId == null ||
            (selectedProjectId == -1L && c.projectId == null) ||
            c.projectId == selectedProjectId) &&
            matchesSearch(c.title, projectName(c.projectId), query)
    }
    val visibleProjects = projects.filter {
        query.isBlank() || it.name.contains(query.trim(), ignoreCase = true)
    }

    Column(
        modifier.fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(28.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("שיחות", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f))
            Button(shape = RoundedCornerShape(50), onClick = onNewConversation,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                Text("+ חדשה")
            }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(query, { query = it }, singleLine = true,
            label = { Text("חיפוש שיחות ופרויקטים") },
            shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("פרויקטים", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f))
            OutlinedButton(shape = RoundedCornerShape(50), onClick = onNewProject,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
                Text("+ פרויקט")
            }
        }
        Spacer(Modifier.height(6.dp))
        ProjectRow("כל השיחות", selectedProjectId == null) { onSelectProject(null) }
        ProjectRow("ללא פרויקט", selectedProjectId == -1L) { onSelectProject(-1L) }
        visibleProjects.forEach { p ->
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                    .background(
                        if (selectedProjectId == p.id) MaterialTheme.colorScheme.primaryContainer
                        else Color.Transparent, RoundedCornerShape(18.dp))
                    .clickable { onSelectProject(p.id) }
                    .padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text("📁", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.bodyLarge)
                    if (p.instructions.isNotBlank())
                        Text(p.instructions.take(60),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("✎", modifier = Modifier.clickable { onEditProject(p) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.primary)
            }
        }
        if (selectedProjectId != null && selectedProjectId > 0) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("קבצים בפרויקט", style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f))
                OutlinedButton(shape = RoundedCornerShape(50), onClick = onAttachFile,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                    Text("צרף קובץ")
                }
            }
            if (projectFiles.isEmpty())
                Text("אין קבצים מוצמדים", style = MaterialTheme.typography.bodySmall)
            projectFiles.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text("📎 " + f.displayName, Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    Text("✕", modifier = Modifier.clickable { onDeleteFile(f) }
                        .padding(horizontal = 6.dp),
                        color = MaterialTheme.colorScheme.error)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (visible.isEmpty()) {
            Text(if (query.isBlank()) "אין שיחות כאן עדיין" else "לא נמצאו שיחות לחיפוש",
                style = MaterialTheme.typography.bodyMedium)
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            groupByDate(visible).forEach { (label, convs) ->
                item(key = "h-$label") {
                    Text(label, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
                }
                items(convs, key = { it.id }) { c ->
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .background(
                                if (c.id == activeConversationId)
                                    MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surface,
                                RoundedCornerShape(20.dp))
                            .clickable { onOpenConversation(c) }
                            .padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(c.title, style = MaterialTheme.typography.bodyLarge,
                                color = if (c.id == activeConversationId)
                                    MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurface)
                            val sub = listOfNotNull(projectName(c.projectId),
                                when (c.source) {
                                    "telegram" -> "טלגרם"; "island" -> "אי צף"; else -> null
                                }).joinToString(" · ")
                            if (sub.isNotBlank()) Text(sub,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (c.id == activeConversationId)
                                    MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f)
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("✕", modifier = Modifier
                            .clickable { onDeleteConversation(c) }
                            .padding(horizontal = 6.dp),
                            color = if (c.id == activeConversationId)
                                MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

// Create / edit / delete a project with standing instructions.
@Composable
fun ProjectDialog(
    existing: ProjectEntity?,
    onDismiss: () -> Unit,
    onSave: (name: String, instructions: String) -> Unit,
    onDelete: (() -> Unit)?
) {
    var name by remember(existing?.id) { mutableStateOf(existing?.name ?: "") }
    var instructions by remember(existing?.id) {
        mutableStateOf(existing?.instructions ?: "")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "פרויקט חדש" else "עריכת פרויקט") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, singleLine = true,
                    label = { Text("שם הפרויקט") }, shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(instructions, { instructions = it },
                    label = { Text("הנחיות קבועות לכל שיחה בפרויקט") },
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp))
                Text("ההנחיות מוזרקות לפרומפט בכל שיחה בפרויקט (גם אי צף וטלגרם).",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(shape = RoundedCornerShape(50), enabled = name.isNotBlank(),
                onClick = { onSave(name, instructions) }) { Text("שמור פרויקט") }
        },
        dismissButton = {
            Row {
                if (onDelete != null) OutlinedButton(shape = RoundedCornerShape(50),
                    onClick = onDelete) { Text("מחק") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(shape = RoundedCornerShape(50),
                    onClick = onDismiss) { Text("ביטול") }
            }
        })
}
