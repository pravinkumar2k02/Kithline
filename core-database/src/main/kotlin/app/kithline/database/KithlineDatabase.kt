package app.kithline.database

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Blocking queries serve the engine; the ones returning flows serve the screens. */
@Dao
interface KithlineDao {
    @Query("SELECT value FROM secrets WHERE namespace = :namespace AND name = :name")
    fun secret(namespace: String, name: String): ByteArray?

    @Upsert
    fun putSecret(entity: SecretEntity)

    @Query("DELETE FROM secrets WHERE namespace = :namespace AND name = :name")
    fun deleteSecret(namespace: String, name: String)

    @Query("SELECT name FROM secrets WHERE namespace = :namespace")
    fun secretNames(namespace: String): List<String>

    @Query("DELETE FROM secrets")
    fun clearSecrets()

    @Query("SELECT value FROM preferences WHERE name = :name")
    fun preference(name: String): String?

    @Query("SELECT value FROM preferences WHERE name = :name")
    fun preferenceFlow(name: String): Flow<String?>

    @Upsert
    fun putPreference(entity: PreferenceEntity)

    @Query("SELECT * FROM contacts WHERE accountId = :id")
    fun contact(id: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE accountId = :id")
    fun contactFlow(id: String): Flow<ContactEntity?>

    @Query("SELECT * FROM contacts")
    fun contacts(): List<ContactEntity>

    @Query("SELECT * FROM contacts")
    fun contactsFlow(): Flow<List<ContactEntity>>

    @Upsert
    fun putContact(entity: ContactEntity)

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun conversation(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun conversationFlow(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations ORDER BY lastActivityAt DESC")
    fun conversations(): List<ConversationEntity>

    @Query("SELECT * FROM conversations ORDER BY pinned DESC, lastActivityAt DESC")
    fun conversationsFlow(): Flow<List<ConversationEntity>>

    @Upsert
    fun putConversation(entity: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    fun deleteConversation(id: String)

    @Query("DELETE FROM messages WHERE conversationId = :id")
    fun deleteMessagesOf(id: String)

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId AND id = :id")
    fun message(conversationId: String, id: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId AND id = :id")
    fun messageFlow(conversationId: String, id: String): Flow<MessageEntity?>

    @Upsert
    fun putMessage(entity: MessageEntity)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND id = :id")
    fun deleteMessage(conversationId: String, id: String)

    @Query("SELECT * FROM messages WHERE conversationId = :id ORDER BY receivedAt")
    fun messages(id: String): List<MessageEntity>

    /** Newest first, for a list laid out from the bottom. */
    @Query("SELECT * FROM messages WHERE conversationId = :id ORDER BY receivedAt DESC, id DESC")
    fun messagePages(id: String): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE conversationId = :id AND outgoing = 0 AND readAt = 0")
    fun unread(id: String): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE searchText LIKE :pattern ESCAPE '\\' AND deleted = 0 ORDER BY receivedAt DESC LIMIT :limit")
    fun search(pattern: String, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE starred = 1 ORDER BY receivedAt DESC")
    fun starredFlow(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE expiresAt > 0 AND expiresAt <= :now")
    fun expired(now: Long): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE transferStatus IN ('QUEUED', 'RUNNING')")
    fun activeTransfers(): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE system IN ('CALL_MISSED', 'CALL_COMPLETED') ORDER BY receivedAt DESC LIMIT 200")
    fun callHistoryFlow(): Flow<List<MessageEntity>>

    @Upsert
    fun putOutbox(entity: OutboxEntity)

    @Query("SELECT * FROM outbox ORDER BY createdAt, id")
    fun outbox(): List<OutboxEntity>

    @Query("DELETE FROM outbox WHERE id = :id")
    fun deleteOutbox(id: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertSeen(entity: SeenEntity): Long

    @Query("DELETE FROM seen WHERE at < :time")
    fun forgetSeen(time: Long)

    @Upsert
    fun putRecording(entity: RecordingEntity)

    @Query("SELECT * FROM recordings WHERE id = :id")
    fun recording(id: String): RecordingEntity?

    @Query("SELECT * FROM recordings ORDER BY startedAt DESC")
    fun recordingsFlow(): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM recordings WHERE startedAt < :time")
    fun recordingsBefore(time: Long): List<RecordingEntity>

    @Query("DELETE FROM recordings WHERE id = :id")
    fun deleteRecording(id: String)

    @Query("DELETE FROM recordings")
    fun clearRecordings()

    @Query("DELETE FROM preferences")
    fun clearPreferences()

    @Query("DELETE FROM contacts")
    fun clearContacts()

    @Query("DELETE FROM conversations")
    fun clearConversations()

    @Query("DELETE FROM messages")
    fun clearMessages()

    @Query("DELETE FROM outbox")
    fun clearOutbox()

    @Query("DELETE FROM seen")
    fun clearSeen()
}

@Database(
    entities = [
        SecretEntity::class, PreferenceEntity::class, ContactEntity::class, ConversationEntity::class,
        MessageEntity::class, OutboxEntity::class, SeenEntity::class, RecordingEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class KithlineDatabase : RoomDatabase() {
    abstract fun dao(): KithlineDao
}
