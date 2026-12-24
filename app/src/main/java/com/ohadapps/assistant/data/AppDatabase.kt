package com.ohadapps.assistant.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update

@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val instructions: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "conversations",
    foreignKeys = [ForeignKey(
        entity = ProjectEntity::class, parentColumns = ["id"],
        childColumns = ["projectId"], onDelete = ForeignKey.SET_NULL)],
    indices = [Index("projectId"), Index("updatedAt")]
)
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val projectId: Long? = null,
    val title: String = "שיחה חדשה",
    val source: String = "chat",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "messages",
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class, parentColumns = ["id"],
        childColumns = ["conversationId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("conversationId")]
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: Long,
    val role: String,
    val text: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "file_refs",
    foreignKeys = [
        ForeignKey(entity = ProjectEntity::class, parentColumns = ["id"],
            childColumns = ["projectId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = ConversationEntity::class, parentColumns = ["id"],
            childColumns = ["conversationId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("projectId"), Index("conversationId")]
)
data class FileRefEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val projectId: Long? = null,
    val conversationId: Long? = null,
    val uri: String,
    val displayName: String,
    val mimeType: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "model_benchmarks", indices = [Index("model"), Index("createdAt")])
data class ModelBenchmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val model: String,
    val kind: String,
    val latencyMs: Long,
    val ok: Boolean,
    val createdAt: Long = System.currentTimeMillis()
)

@Dao
interface ProjectDao {
    @Insert fun insert(p: ProjectEntity): Long
    @Update fun update(p: ProjectEntity)
    @Query("DELETE FROM projects WHERE id = :id") fun delete(id: Long)
    @Query("SELECT * FROM projects ORDER BY updatedAt DESC") fun all(): List<ProjectEntity>
    @Query("SELECT * FROM projects WHERE id = :id") fun byId(id: Long): ProjectEntity?
    @Query("SELECT * FROM projects WHERE name LIKE '%' || :q || '%' ORDER BY updatedAt DESC")
    fun search(q: String): List<ProjectEntity>
}

@Dao
interface ConversationDao {
    @Insert fun insert(c: ConversationEntity): Long
    @Update fun update(c: ConversationEntity)
    @Query("DELETE FROM conversations WHERE id = :id") fun delete(id: Long)
    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC") fun all(): List<ConversationEntity>
    @Query("SELECT * FROM conversations WHERE id = :id") fun byId(id: Long): ConversationEntity?
    @Query("SELECT * FROM conversations WHERE title LIKE '%' || :q || '%' ORDER BY updatedAt DESC")
    fun search(q: String): List<ConversationEntity>
    @Query("UPDATE conversations SET updatedAt = :ts WHERE id = :id") fun touch(id: Long, ts: Long)
    @Query("UPDATE conversations SET title = :title, updatedAt = :ts WHERE id = :id")
    fun retitle(id: Long, title: String, ts: Long)
}

@Dao
interface MessageDao {
    @Insert fun insert(m: MessageEntity): Long
    @Query("SELECT * FROM messages WHERE conversationId = :convId ORDER BY createdAt ASC, id ASC")
    fun forConversation(convId: Long): List<MessageEntity>
    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :convId") fun count(convId: Long): Int
}

@Dao
interface FileRefDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insert(f: FileRefEntity): Long
    @Query("DELETE FROM file_refs WHERE id = :id") fun delete(id: Long)
    @Query("SELECT * FROM file_refs WHERE projectId = :projectId ORDER BY createdAt DESC")
    fun forProject(projectId: Long): List<FileRefEntity>
    @Query("SELECT * FROM file_refs WHERE conversationId = :convId ORDER BY createdAt DESC")
    fun forConversation(convId: Long): List<FileRefEntity>
    @Query("SELECT * FROM file_refs ORDER BY createdAt DESC")
    fun all(): List<FileRefEntity>
}

@Dao
interface ModelBenchmarkDao {
    @Insert fun insert(b: ModelBenchmarkEntity): Long
    @Query("SELECT * FROM model_benchmarks ORDER BY createdAt DESC LIMIT :limit")
    fun recent(limit: Int = 50): List<ModelBenchmarkEntity>
    @Query("SELECT AVG(latencyMs) FROM model_benchmarks WHERE model = :model AND ok = 1")
    fun avgLatency(model: String): Double?
}

@Database(
    entities = [ProjectEntity::class, ConversationEntity::class, MessageEntity::class,
        FileRefEntity::class, ModelBenchmarkEntity::class],
    version = 1, exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun projects(): ProjectDao
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun fileRefs(): FileRefDao
    abstract fun benchmarks(): ModelBenchmarkDao
}
