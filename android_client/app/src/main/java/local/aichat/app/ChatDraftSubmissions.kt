package local.aichat.app

import android.database.sqlite.SQLiteException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.aichat.data.ChatDraft
import local.aichat.data.ChatMessage
import local.aichat.data.LocalStore
import local.aichat.data.MessageLinks
import local.aichat.data.Session

/** 提交期间保留完整修订，失败时沿用同一发件标识提供重试和恢复。 */
internal class ChatDraftSubmissions(private val store: LocalStore) {
    private data class Account(val server: String, val user: String)
    private data class Key(val account: Account, val conversation: String)
    private val submitting = mutableMapOf<Key, MutableSet<Long>>()
    private val retained = mutableMapOf<Account, LinkedHashMap<String, ChatMessage>>()

    private fun Session.account() = Account(serverId, accountId)

    fun latestRevision(session: Session, conversation: String): Long =
        submitting[Key(session.account(), conversation)]?.maxOrNull() ?: 0

    fun visible(session: Session, drafts: Map<String, ChatDraft>): Map<String, ChatDraft> =
        drafts.filterNot { (id, draft) ->
            submitting[Key(session.account(), id)]?.contains(draft.updatedAt) == true
        }

    fun reserve(session: Session, conversation: String, draft: ChatDraft): Boolean =
        submitting.getOrPut(Key(session.account(), conversation), ::mutableSetOf).add(draft.updatedAt)

    fun recovered(session: Session): List<ChatMessage> = retained[session.account()]?.values?.toList().orEmpty()

    fun retained(session: Session, id: String): ChatMessage? = retained[session.account()]?.get(id)

    suspend fun enqueue(session: Session, message: ChatMessage): Boolean {
        val saved = withContext(Dispatchers.IO) {
            try {
                store.enqueue(session, message)
                true
            } catch (error: SQLiteException) {
                if (message.originalDraft == null) throw error
                false
            }
        }
        if (saved) {
            remove(session, message.id)
        } else {
            val failed = message.copy(status = "failed")
            try {
                withContext(Dispatchers.IO) { store.enqueue(session, failed) }
                remove(session, message.id)
            } catch (_: SQLiteException) {
                retained.getOrPut(session.account(), ::linkedMapOf)[message.id] = failed
            }
        }
        message.originalDraft?.let { draft ->
            val key = Key(session.account(), message.conversationId)
            submitting[key]?.let { revisions ->
                revisions.remove(draft.updatedAt)
                if (revisions.isEmpty()) submitting.remove(key)
            }
        }
        return saved
    }

    suspend fun restore(session: Session, message: ChatMessage, current: ChatDraft): ChatDraft? {
        val version = current.updatedAt.takeUnless { current.isEmpty }
        val inMemory = retained(session, message.id) != null
        val restored = withContext(Dispatchers.IO) {
            store.restoreDraft(session, message, version, retained = inMemory)
        }
        if (restored != null) remove(session, message.id)
        return restored
    }

    private fun remove(session: Session, id: String) {
        val account = session.account()
        retained[account]?.let { messages ->
            messages.remove(id)
            if (messages.isEmpty()) retained.remove(account)
        }
    }

    fun message(
        session: Session,
        conversation: String,
        id: String,
        text: String,
        links: MessageLinks,
        membership: String?,
        original: ChatDraft?,
    ) = ChatMessage(
        id = id,
        conversationId = conversation,
        seq = 0,
        senderKind = "user",
        senderName = "",
        text = text,
        createdAt = Instant.now().toString(),
        status = "pending",
        senderId = session.accountId,
        links = links,
        originalDraft = original,
        membershipId = membership,
    )
}
