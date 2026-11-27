package local.aichat.data

import android.database.sqlite.SQLiteException
import android.os.SystemClock
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

private const val MESSAGE_ASSET_UNAVAILABLE = "message_asset_unavailable"

/** 本机发件箱负责附件生命周期、会话投递顺序和重试。 */
internal class ChatOutbox(private val accounts: AccountRepository, private val media: MediaRepository) {
    private val local = accounts.local
    private val submissions = local.chatSubmissions
    private val staging = Any()
    private val preparing = Semaphore(2)
    private val workers = Semaphore(3)
    private val delivery = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val stagingIds = mutableSetOf<String>()
    private enum class Attempt { Empty, Retry, Done }
    private data class Backoff(val failures: Int, val until: Long)
    private val backoff = ConcurrentHashMap<String, Backoff>()
    private val changeLock = Any()
    private var pendingSession: Session? = null
    private var pendingRevision = 0L
    private val changeSignal = Channel<Unit>(Channel.CONFLATED)
    private var runningSession: Session? = null

    fun requestDelivery() {
        wake.trySend(Unit)
    }

    suspend fun awaitIdle() {
        delivery.withLock { }
    }

    private fun recordBackoff(conversation: String) {
        val failures = ((backoff[conversation]?.failures ?: 0) + 1).coerceAtMost(5)
        val wait = (1000L shl failures).coerceAtMost(30_000L)
        backoff[conversation] = Backoff(failures, SystemClock.elapsedRealtime() + wait)
    }

    private fun markChanged(session: Session) {
        synchronized(changeLock) {
            if (accounts.session !== session) return
            pendingSession = session
            pendingRevision++
        }
        changeSignal.trySend(Unit)
    }

    /** 按实际会话与修订号独立消费本机落盘变更，不随联网投递取消。 */
    suspend fun collectChanges(changed: suspend (Session) -> Unit) {
        var handled = 0L
        while (true) {
            val next = synchronized(changeLock) {
                val current = pendingSession
                if (current == null || pendingRevision == handled) null
                else current to pendingRevision
            }
            if (next == null) {
                changeSignal.receive()
                continue
            }
            val (target, seen) = next
            changed(target)
            synchronized(changeLock) {
                handled = seen
                if (pendingSession === target && pendingRevision == seen) {
                    pendingSession = null
                }
            }
        }
    }

    /** 连接许可变化先结束旧会话的投递，再领取新的会话。 */
    suspend fun deliverWhen(sessions: Flow<Session?>) {
        sessions.collectLatest { session ->
            if (session == null) return@collectLatest
            delivery.withLock {
                if (runningSession !== session) {
                    backoff.clear()
                    runningSession = session
                }
                while (true) {
                    try {
                        drain(session)
                    } catch (_: IOException) {
                        // 会话失效或连接降级由请求层通知连接协调器。
                        delay(1_000L)
                        continue
                    } catch (_: SQLiteException) {
                        delay(1_000L)
                        continue
                    }
                    wake.receive()
                }
            }
        }
    }

    suspend fun enqueueMedia(
        session: Session,
        conversation: String,
        membership: String?,
        kind: String,
        input: () -> MediaInput,
        access: ((Session) -> HistoryAccess?)? = null,
    ): Boolean = preparing.withPermit {
        fun allows(current: HistoryAccess?): Boolean =
            current != null && current.canSend && current.generation == membership

        val allowedBeforeStage = accounts.commit(session) {
            access == null || local.readProjection { allows(access(session)) }
        }
        if (!allowedBeforeStage) return@withPermit false
        val id = UUID.randomUUID().toString()
        synchronized(staging) { stagingIds.add(id) }
        try {
            val asset = media.stage(session, kind, id, input())
            var enqueued = false
            try {
                enqueued = accounts.commit(session) {
                    local.readProjection {
                        if (access != null && !allows(access(session))) return@readProjection false
                        submissions.enqueue(
                            session = session, conversationId = conversation, id = id, text = "",
                            links = MessageLinks(asset = asset), membershipId = membership,
                        )
                        true
                    }
                }
            } finally {
                if (!enqueued) media.releaseStaged(session, asset)
            }
            enqueued
        } finally {
            synchronized(staging) { stagingIds.remove(id) }
        }
    }

    /** 新会话获得空闲并发位，正在传输的附件仅阻塞本会话。 */
    private suspend fun drain(session: Session) = coroutineScope {
        val active = mutableSetOf<String>()
        val finished = Channel<String>(Channel.UNLIMITED)
        while (true) {
            ensureActive()
            val rows = try {
                synchronized(staging) {
                    val queued = submissions.outbox(session)
                    media.cleanStaged(session, queued.mapNotNullTo(stagingIds.toMutableSet()) { it.links.asset?.id })
                    queued
                }
            } catch (error: SQLiteException) {
                if (active.isEmpty()) throw error
                delay(1_000L)
                while (true) {
                    val done = finished.tryReceive().getOrNull() ?: break
                    active.remove(done)
                }
                continue
            }
            val conversations = rows.filter { it.status == "pending" }.map(ChatMessage::conversationId).distinct()
            for (conversation in conversations) {
                if (!active.add(conversation)) continue
                launch {
                    try {
                        while (true) {
                            ensureActive()
                            val wait = (backoff[conversation]?.until ?: 0) - SystemClock.elapsedRealtime()
                            if (wait > 0) delay(wait)
                            val outcome = try {
                                workers.withPermit {
                                    val scope = accounts.projectionScope(session)
                                    val head = submissions.nextPending(session, conversation) ?: return@withPermit Attempt.Empty
                                    send(scope, conversation, head)
                                    Attempt.Done
                                }
                            } catch (_: SQLiteException) {
                                recordBackoff(conversation)
                                Attempt.Retry
                            }
                            when (outcome) {
                                Attempt.Empty -> break
                                Attempt.Retry -> continue
                                Attempt.Done -> Unit
                            }
                        }
                    } finally {
                        finished.trySend(conversation)
                    }
                }
            }
            if (active.isEmpty()) break
            select<Unit> {
                finished.onReceive { active.remove(it) }
                wake.onReceive { }
            }
        }
    }

    /** 补传和首次上传都确认同一发件项，展示缓存可以随后重建。 */
    private suspend fun upload(scope: ProjectionScope, message: ChatMessage, asset: MediaAsset): MediaAsset {
        val session = scope.session
        val uploaded = media.uploadStaged(scope, asset) { confirmed ->
            submissions.confirmUpload(session, message.id, message.links.copy(asset = confirmed))
        }
        try {
            media.cacheUploaded(session, asset, uploaded)
        } catch (_: IOException) {
            // 缓存空间不足时仍可确认发送，打开附件时从服务器读取。
        }
        return uploaded
    }

    private suspend fun send(scope: ProjectionScope, conversation: String, message: ChatMessage) {
        val session = scope.session
        try {
            val asset = message.links.asset?.let {
                if (it.status == "staged") upload(scope, message, it) else it
            }
            val body = message.links.copy(asset = asset).applyTo(
                JSONObject().put("id", message.id).put("text", message.text)
                    .put("membership_id", message.membershipId ?: JSONObject.NULL),
            )
            suspend fun post() {
                accounts.projectionCommand(
                    scope = scope,
                    path = "/v1/conversations/$conversation/messages",
                    method = "POST",
                    body = body,
                ) {
                    local.confirmSent(session, it)
                    markChanged(session)
                }
            }
            try {
                post()
            } catch (error: ApiException) {
                if (error.status != 404 || error.code != MESSAGE_ASSET_UNAVAILABLE ||
                    asset == null || asset.id != message.id || asset.status != "ready" ||
                    asset.public || asset.kind == "sticker"
                ) throw error
                upload(scope, message, asset)
                post()
            }
            asset?.takeIf { it.id == message.id }?.let { media.releaseStaged(session, it) }
            backoff.remove(conversation)
        } catch (_: ProjectionChanged) {
            backoff.remove(conversation)
        } catch (_: IllegalArgumentException) {
            settleFailure(scope, message, RequestDisposition.Rejected)
        } catch (error: IOException) {
            val disposition = error.requestDisposition()
            if (disposition == RequestDisposition.Reconnect) throw error
            settleFailure(scope, message, disposition)
        }
    }

    /** 只有当前投递所见的数据仍然有效，失败才会改变发件项或重试时间。 */
    private suspend fun settleFailure(scope: ProjectionScope, message: ChatMessage, disposition: RequestDisposition) {
        val conversation = message.conversationId
        try {
            accounts.commitProjection(scope) {
                if (disposition == RequestDisposition.Rejected) {
                    submissions.markFailed(scope.session, message.id)
                    backoff.remove(conversation)
                    markChanged(scope.session)
                } else {
                    recordBackoff(conversation)
                }
            }
        } catch (_: ProjectionChanged) {
            backoff.remove(conversation)
        }
    }
}
