package ai.okou.android.chat

import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** Only server-confirmed cache data belongs here; drafts and credentials have other owners. */
@Entity(tableName = "chat_scopes")
data class ChatScopeRecord(
    @PrimaryKey val scope: String,
    val authorization: String,
    val confirmedAt: Long,
    val snapshotEventId: String?,
    val snapshotSeqId: Long,
)

@Entity(
    tableName = "chat_thread_snapshot",
    primaryKeys = ["scope", "position"],
    foreignKeys =
        [
            ForeignKey(
                entity = ChatScopeRecord::class,
                parentColumns = ["scope"],
                childColumns = ["scope"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class ChatSnapshotRecord(
    val scope: String,
    val id: String,
    val position: Int,
    val payload: String,
)

@Entity(
    tableName = "chat_thread_events",
    primaryKeys = ["scope", "id"],
    indices = [Index(value = ["scope", "seqId"], unique = true)],
    foreignKeys =
        [
            ForeignKey(
                entity = ChatScopeRecord::class,
                parentColumns = ["scope"],
                childColumns = ["scope"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class ChatEventRecord(
    val scope: String,
    val id: String,
    val seqId: Long,
    val payload: String,
)

@Entity(tableName = "project_scopes")
data class ProjectScopeRecord(
    @PrimaryKey val scope: String,
    val authorization: String,
    val confirmedAt: Long,
    val snapshotEventId: String?,
    val snapshotSeqId: Long,
    @ColumnInfo(defaultValue = "0") val hasArchiveMetadata: Boolean,
)

@Entity(
    tableName = "project_snapshot",
    primaryKeys = ["scope", "id"],
    foreignKeys =
        [
            ForeignKey(
                entity = ProjectScopeRecord::class,
                parentColumns = ["scope"],
                childColumns = ["scope"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class ChatProjectRecord(
    val scope: String,
    val id: String,
    val position: Int,
    val payload: String,
)

@Entity(
    tableName = "project_events",
    primaryKeys = ["scope", "id"],
    indices = [Index(value = ["scope", "seqId"], unique = true)],
    foreignKeys =
        [
            ForeignKey(
                entity = ProjectScopeRecord::class,
                parentColumns = ["scope"],
                childColumns = ["scope"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class ProjectEventRecord(
    val scope: String,
    val id: String,
    val seqId: Long,
    val payload: String,
)

@Entity(tableName = "history_scopes", primaryKeys = ["scope", "threadId"])
data class HistoryScopeRecord(
    val scope: String,
    val threadId: String,
    val authorization: String,
    val eventVersion: Int,
    val confirmedAt: Long,
    val eventId: String?,
    val seqId: Long,
)

@Entity(
    tableName = "history_events",
    primaryKeys = ["scope", "threadId", "id"],
    indices = [Index(value = ["scope", "threadId", "seqId"], unique = true)],
    foreignKeys =
        [
            ForeignKey(
                entity = HistoryScopeRecord::class,
                parentColumns = ["scope", "threadId"],
                childColumns = ["scope", "threadId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class HistoryEventRecord(
    val scope: String,
    val threadId: String,
    val id: String,
    val seqId: Long,
    val payload: String,
)

data class HistoryEventRow(val id: String, val seqId: Long, val payload: String)

@Entity(tableName = "chat_artifact_catalogs", primaryKeys = ["scope", "threadId"])
data class ChatArtifactCatalogRecord(
    val scope: String,
    val threadId: String,
    val authorization: String,
    val confirmedAt: Long,
    val nextCursor: String?,
)

@Entity(
    tableName = "chat_artifact_items",
    primaryKeys = ["scope", "threadId", "position"],
    foreignKeys =
        [
            ForeignKey(
                entity = ChatArtifactCatalogRecord::class,
                parentColumns = ["scope", "threadId"],
                childColumns = ["scope", "threadId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class ChatArtifactItemRecord(
    val scope: String,
    val threadId: String,
    val position: Int,
    val id: String,
    val title: String,
    val kind: String,
    val createdAt: Long,
)

@Entity(tableName = "chat_related_resources", primaryKeys = ["scope", "threadId"])
data class ChatRelatedResourceRecord(
    val scope: String,
    val threadId: String,
    val authorization: String,
    val payload: String,
)

@Dao
interface ChatCacheDao {
    @Query("SELECT * FROM chat_related_resources WHERE scope = :scope AND threadId = :threadId")
    suspend fun relatedResources(scope: String, threadId: String): ChatRelatedResourceRecord?

    @Upsert suspend fun putRelatedResources(record: ChatRelatedResourceRecord)

    @Query(
        "DELETE FROM chat_related_resources WHERE scope = :scope AND (:threadId IS NULL OR threadId = :threadId)",
    )
    suspend fun deleteRelatedResources(scope: String, threadId: String?)

    @Query("SELECT * FROM chat_artifact_catalogs WHERE scope = :scope AND threadId = :threadId")
    suspend fun artifactCatalog(scope: String, threadId: String): ChatArtifactCatalogRecord?

    @Upsert suspend fun putArtifactCatalog(catalog: ChatArtifactCatalogRecord)

    @Query(
        "SELECT * FROM chat_artifact_items WHERE scope = :scope AND threadId = :threadId ORDER BY position",
    )
    suspend fun artifactItems(scope: String, threadId: String): List<ChatArtifactItemRecord>

    @Insert suspend fun putArtifactItems(rows: List<ChatArtifactItemRecord>)

    @Query("DELETE FROM chat_artifact_catalogs WHERE scope = :scope AND threadId = :threadId")
    suspend fun deleteArtifactCatalog(scope: String, threadId: String)

    @Query("DELETE FROM chat_artifact_catalogs WHERE scope = :scope")
    suspend fun deleteArtifactCatalogs(scope: String)

    @Query(
        "DELETE FROM chat_artifact_catalogs WHERE scope = :scope AND threadId IN " +
            "(SELECT threadId FROM chat_artifact_items WHERE scope = :scope AND id IN (:ids))",
    )
    suspend fun invalidateArtifactCatalogs(scope: String, ids: List<String>)

    @Query("SELECT * FROM history_scopes WHERE scope = :scope AND threadId = :threadId")
    suspend fun historyScope(scope: String, threadId: String): HistoryScopeRecord?

    @Query("SELECT * FROM history_scopes WHERE scope = :scope AND threadId IN (:threadIds)")
    suspend fun historyScopes(scope: String, threadIds: List<String>): List<HistoryScopeRecord>

    @Upsert suspend fun putHistoryScope(value: HistoryScopeRecord)

    @Query(
        "SELECT id, seqId, payload FROM history_events " +
            "WHERE scope = :scope AND threadId = :threadId AND seqId >= :start " +
            "ORDER BY seqId LIMIT :limit",
    )
    suspend fun historyEventsPage(
        scope: String,
        threadId: String,
        start: Long,
        limit: Int,
    ): List<HistoryEventRow>

    @Insert suspend fun putHistoryEvents(rows: List<HistoryEventRecord>)

    @Query("DELETE FROM history_scopes WHERE scope = :scope AND threadId = :threadId")
    suspend fun deleteHistory(scope: String, threadId: String)

    @Query("DELETE FROM history_events WHERE scope = :scope AND threadId = :threadId")
    suspend fun clearHistoryEvents(scope: String, threadId: String)

    @Query("SELECT * FROM chat_scopes WHERE scope = :scope")
    suspend fun scope(scope: String): ChatScopeRecord?

    @Upsert suspend fun putScope(value: ChatScopeRecord)

    @Query(
        """
        UPDATE chat_scopes SET confirmedAt = :confirmedAt
        WHERE scope = :scope AND authorization = :authorization AND confirmedAt < :confirmedAt
          AND snapshotEventId IS :snapshotEventId AND snapshotSeqId = :snapshotSeqId
          AND COALESCE((SELECT MAX(seqId) FROM chat_thread_events WHERE scope = :scope), snapshotSeqId) = :seqId
        """,
    )
    suspend fun renewChatConfirmation(
        scope: String,
        authorization: String,
        snapshotEventId: String?,
        snapshotSeqId: Long,
        seqId: Long,
        confirmedAt: Long,
    ): Int

    @Query("DELETE FROM chat_scopes WHERE scope = :scope") suspend fun deleteScope(scope: String)

    @Query("SELECT payload FROM chat_thread_snapshot WHERE scope = :scope ORDER BY position")
    suspend fun snapshot(scope: String): List<String>

    @Query("DELETE FROM chat_thread_snapshot WHERE scope = :scope")
    suspend fun clearSnapshot(scope: String)

    @Insert suspend fun putSnapshot(values: List<ChatSnapshotRecord>)

    @Query("SELECT * FROM chat_thread_events WHERE scope = :scope ORDER BY seqId")
    suspend fun events(scope: String): List<ChatEventRecord>

    @Query("SELECT MAX(seqId) FROM chat_thread_events WHERE scope = :scope")
    suspend fun lastSeqId(scope: String): Long?

    @Query("DELETE FROM chat_thread_events WHERE scope = :scope")
    suspend fun clearEvents(scope: String)

    @Insert suspend fun putEvents(values: List<ChatEventRecord>)

    @Query("SELECT * FROM project_snapshot WHERE scope = :scope ORDER BY position")
    suspend fun projects(scope: String): List<ChatProjectRecord>

    @Query("DELETE FROM project_snapshot WHERE scope = :scope")
    suspend fun clearProjects(scope: String)

    @Insert suspend fun putProjects(values: List<ChatProjectRecord>)

    @Query("SELECT * FROM project_scopes WHERE scope = :scope")
    suspend fun projectScope(scope: String): ProjectScopeRecord?

    @Upsert suspend fun putProjectScope(value: ProjectScopeRecord)

    @Query("DELETE FROM project_scopes WHERE scope = :scope")
    suspend fun deleteProjectScope(scope: String)

    @Query("SELECT * FROM project_events WHERE scope = :scope ORDER BY seqId")
    suspend fun projectEvents(scope: String): List<ProjectEventRecord>

    @Query("SELECT MAX(seqId) FROM project_events WHERE scope = :scope")
    suspend fun lastProjectSeqId(scope: String): Long?

    @Query("DELETE FROM project_events WHERE scope = :scope")
    suspend fun clearProjectEvents(scope: String)

    @Insert suspend fun putProjectEvents(values: List<ProjectEventRecord>)
}

@Database(
    entities =
        [
            ChatScopeRecord::class,
            ChatSnapshotRecord::class,
            ChatEventRecord::class,
            ChatProjectRecord::class,
            ProjectScopeRecord::class,
            ProjectEventRecord::class,
            HistoryScopeRecord::class,
            HistoryEventRecord::class,
            ChatArtifactCatalogRecord::class,
            ChatArtifactItemRecord::class,
            ChatRelatedResourceRecord::class,
        ],
    version = 8,
    exportSchema = true,
    autoMigrations =
        [
            AutoMigration(from = 4, to = 5),
            AutoMigration(from = 5, to = 6),
            AutoMigration(from = 6, to = 7),
            AutoMigration(from = 7, to = 8),
        ],
)
abstract class ChatCacheDatabase : RoomDatabase() {
    abstract fun chats(): ChatCacheDao
}

val chatCacheMigration2To3: Migration =
    object : Migration(2, 3) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE chat_scopes DROP COLUMN projectsEnabled")
        }
    }

val chatCacheMigration3To4: Migration =
    object : Migration(3, 4) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("DROP TABLE chat_agents")
            connection.execSQL("ALTER TABLE chat_scopes DROP COLUMN hasAgents")
        }
    }
