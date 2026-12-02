package app.kithline.database

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import app.kithline.model.Contact
import app.kithline.model.Conversation
import app.kithline.model.ConversationKind
import app.kithline.model.Message
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

data class ConversationRow(val conversation: Conversation, val contact: Contact?) {
    val title: String
        get() = if (conversation.kind == ConversationKind.GROUP) {
            conversation.title.orEmpty()
        } else {
            (contact ?: Contact(conversation.id)).name
        }
}

/** Live views of the encrypted database for the screens. */
class ChatRepository(database: KithlineDatabase) {
    private val dao = database.dao()

    fun conversations(): Flow<List<ConversationRow>> =
        combine(dao.conversationsFlow(), dao.contactsFlow()) { conversations, contacts ->
            val byId = contacts.associate { it.accountId to it.toModel() }
            conversations.map { ConversationRow(it.toModel(), byId[it.id]) }
        }.flowOn(Dispatchers.Default)

    fun conversation(id: String): Flow<Conversation?> =
        dao.conversationFlow(id).map { it?.toModel() }.distinctUntilChanged().flowOn(Dispatchers.Default)

    fun contact(id: String): Flow<Contact?> =
        dao.contactFlow(id).map { it?.toModel() }.distinctUntilChanged().flowOn(Dispatchers.Default)

    fun contacts(): Flow<List<Contact>> =
        dao.contactsFlow().map { list -> list.map { it.toModel() }.sortedBy { it.name.lowercase() } }.flowOn(Dispatchers.Default)

    fun messages(conversationId: String): Flow<PagingData<Message>> =
        Pager(PagingConfig(pageSize = 40, prefetchDistance = 40, enablePlaceholders = false)) { dao.messagePages(conversationId) }
            .flow.map { page -> page.map { it.toModel() } }

    fun message(conversationId: String, messageId: String): Flow<Message?> =
        dao.messageFlow(conversationId, messageId).map { it?.toModel() }.flowOn(Dispatchers.Default)

    fun starred(): Flow<List<Message>> = dao.starredFlow().map { list -> list.map { it.toModel() } }.flowOn(Dispatchers.Default)

    fun callHistory(): Flow<List<Message>> =
        dao.callHistoryFlow().map { list -> list.map { it.toModel() } }.flowOn(Dispatchers.Default)

    /** Null until an account exists; changes to null again after logout or revocation. */
    fun accountId(): Flow<String?> = dao.preferenceFlow(ACCOUNT_ID).distinctUntilChanged()
}
