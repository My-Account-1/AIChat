package local.aichat.app

import android.database.sqlite.SQLiteException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.aichat.data.ChatDraft
import local.aichat.data.ChatMessage
import local.aichat.data.ChatSubmissionStore
import local.aichat.data.MessageLinks
import local.aichat.data.Session

/** 区分待发入队、失败落盘、内存保留与因会话或权限过期取消四种本地结果。 */
internal enum class DraftEnqueueOutcome {
    Pending,
    DurableFailed,
    RetainedFailed,
    Expired,
    ;

    val isPending: Boolean get() = this == Pending
    val isDurable: Boolean get() = this == Pending || this == DurableFailed
}

/** 绑定单次提交所有权的草稿隐藏预约，按对象引用身份精确释放。 */
internal class DraftReservation internal constructor(
    internal val session: Session,
    internal val conversation: String,
    internal val revision: Long,
)

/** 提交期间保留完整修订，失败时沿用同一发件标识提供重试和恢复。 */
internal class ChatDraftSubmissions(private val store: ChatSubmissionStore) {
    private data class Account(val server: String, val user: String)
    private data class Key(val account: Account, val conversation: String)
    private data class RetainedEntry(val message: ChatMessage, val diskBaseline: Long? = null)
    private val submitting = mutableMapOf<Key, MutableList<DraftReservation>>()
    private val highestReserved = mutableMapOf<Key, Long>()
    private val retained = mutableMapOf<Account, LinkedHashMap<String, RetainedEntry>>()

    private fun Session.account() = Account(serverId, accountId)

    private fun sameDraft(left: ChatDraft, right: ChatDraft): Boolean =
        left === right || (left.updatedAt == right.updatedAt && left == right)

    fun latestRevision(session: Session, conversation: String): Long {
        val account = session.account()
        val key = Key(account, conversation)
        val active = submitting[key]?.maxOfOrNull(DraftReservation::revision) ?: 0L
        val reserved = highestReserved[key] ?: 0L
        val retainedMax = retained[account]?.values
            ?.asSequence()
            ?.filter { it.message.conversationId == conversation }
            ?.mapNotNull { it.message.originalDraft?.updatedAt }
            ?.maxOrNull()
            ?: 0L
        return maxOf(active, reserved, retainedMax)
    }

    fun isReserved(session: Session, conversation: String, draft: ChatDraft): Boolean =
        submitting[Key(session.account(), conversation)]
            ?.any { it.session === session && it.revision == draft.updatedAt } == true

    fun isRetainedDraft(session: Session, conversation: String, draft: ChatDraft): Boolean =
        retained[session.account()]?.values?.any { entry ->
            entry.message.conversationId == conversation &&
                entry.message.originalDraft?.let { sameDraft(it, draft) } == true
        } == true

    fun visible(session: Session, drafts: Map<String, ChatDraft>): Map<String, ChatDraft> =
        drafts.filterNot { (id, draft) ->
            isReserved(session, id, draft) || isRetainedDraft(session, id, draft)
        }

    fun reserve(session: Session, conversation: String, draft: ChatDraft): DraftReservation? {
        val key = Key(session.account(), conversation)
        val active = submitting.getOrPut(key, ::mutableListOf)
        if (active.any { it.session === session && it.revision == draft.updatedAt }) return null
        val reservation = DraftReservation(
            session = session,
            conversation = conversation,
            revision = draft.updatedAt,
        )
        active.add(reservation)
        highestReserved[key] = maxOf(highestReserved[key] ?: 0L, draft.updatedAt)
        return reservation
    }

    fun release(reservation: DraftReservation?) {
        if (reservation == null) return
        val key = Key(reservation.session.account(), reservation.conversation)
        submitting[key]?.let { active ->
            active.removeAll { it === reservation }
            if (active.isEmpty()) submitting.remove(key)
        }
    }

    fun recovered(session: Session): List<ChatMessage> =
        retained[session.account()]?.values?.map(RetainedEntry::message).orEmpty()

    fun retained(session: Session, id: String): ChatMessage? = retained[session.account()]?.get(id)?.message

    fun recordDiskBaseline(session: Session, id: String, originalDraft: ChatDraft, baseline: Long) {
        val entries = retained[session.account()] ?: return
        val existing = entries[id] ?: return
        val storedOriginal = existing.message.originalDraft ?: return
        if (existing.diskBaseline != null) return
        if (!sameDraft(storedOriginal, originalDraft)) return
        if (baseline >= storedOriginal.updatedAt) return
        entries[id] = existing.copy(diskBaseline = baseline)
    }

    suspend fun enqueue(
        session: Session,
        message: ChatMessage,
        reservation: DraftReservation? = null,
        persist: (ChatMessage) -> Boolean = {
            store.enqueue(session, it)
            true
        },
    ): DraftEnqueueOutcome {
        try {
            val saved = withContext(Dispatchers.IO) {
                try {
                    persist(message)
                } catch (error: SQLiteException) {
                    if (message.originalDraft == null) throw error
                    null
                }
            }
            return when (saved) {
                true -> {
                    remove(session, message.id)
                    DraftEnqueueOutcome.Pending
                }
                false -> DraftEnqueueOutcome.Expired
                null -> {
                    val failed = message.copy(status = "failed")
                    val fallback = try {
                        withContext(Dispatchers.IO) { persist(failed) }
                    } catch (_: SQLiteException) {
                        null
                    }
                    when (fallback) {
                        true -> {
                            remove(session, message.id)
                            DraftEnqueueOutcome.DurableFailed
                        }
                        false -> DraftEnqueueOutcome.Expired
                        null -> {
                            val entries = retained.getOrPut(session.account(), ::linkedMapOf)
                            val existing = entries[message.id]
                            entries[message.id] = RetainedEntry(message = failed, diskBaseline = existing?.diskBaseline)
                            DraftEnqueueOutcome.RetainedFailed
                        }
                    }
                }
            }
        } finally {
            release(reservation)
        }
    }

    suspend fun restore(
        session: Session,
        message: ChatMessage,
        current: ChatDraft,
        revisionFloor: Long = 0L,
        pendingDraft: ChatDraft? = null,
        canStart: () -> Boolean,
    ): ChatDraft? = restore(
        session = session,
        message = message,
        current = current,
        revisionFloor = revisionFloor,
        pendingDraft = pendingDraft,
        commit = { it() },
        canStart = canStart,
    )

    suspend fun restore(
        session: Session,
        message: ChatMessage,
        current: ChatDraft,
        revisionFloor: Long = 0L,
        pendingDraft: ChatDraft? = null,
        commit: (() -> ChatDraft?) -> ChatDraft?,
        canStart: () -> Boolean,
    ): ChatDraft? {
        val version = current.updatedAt.takeUnless { current.isEmpty }
        val entry = retained[session.account()]?.get(message.id)
        val inMemory = entry != null
        val orig = entry?.message?.originalDraft
        val allowedHiddenVersions = if (inMemory && version == null && orig != null) {
            when {
                pendingDraft == null -> setOf(orig.updatedAt)
                sameDraft(pendingDraft, orig) -> setOfNotNull(orig.updatedAt, entry.diskBaseline)
                else -> emptySet()
            }
        } else {
            emptySet()
        }
        val floor = maxOf(
            version ?: 0L,
            revisionFloor,
            latestRevision(session, message.conversationId),
            entry?.diskBaseline ?: 0L,
        )
        val restored = withContext(Dispatchers.IO) {
            commit {
                if (canStart()) store.restoreDraft(
                    session = session,
                    message = message,
                    expectedVersion = version,
                    retained = inMemory,
                    revisionFloor = floor,
                    allowedHiddenVersions = allowedHiddenVersions,
                ) else null
            }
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
