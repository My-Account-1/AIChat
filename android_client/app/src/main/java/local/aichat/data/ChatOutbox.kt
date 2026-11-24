package local.aichat.data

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

/** 本机发件箱负责附件生命周期、会话投递顺序和重试。 */
internal class ChatOutbox(private val accounts: AccountRepository, private val media: MediaRepository) {
    private val local = accounts.local
    private val staging = Any()
    private val preparing = Semaphore(2)
    private val workers = Semaphore(3)
    private val delivery = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val stagingIds = mutableSetOf<String>()
    private data class Backoff(val failures: Int, val until: Long)
    private val backoff = ConcurrentHashMap<String, Backoff>()
    private var runningSession: Session? = null

    fun requestDelivery() {
        wake.trySend(Unit)
    }

    suspend fun awaitIdle() {
        delivery.withLock { }
    }

    /** 连接许可变化先结束旧会话的投递，再领取新的会话。 */
    suspend fun deliverWhen(sessions: Flow<Session?>, changed: suspend () -> Unit) {
        sessions.collectLatest { session ->
            if (session == null) return@collectLatest
            delivery.withLock {
                while (true) {
                    try {
                        drain(session, changed)
                    } catch (_: IOException) {
                        // 会话失效或连接降级由请求层通知连接协调器。
                        delay(1_000L)
                        continue
                    }
                    wake.receive()
                }
            }
        }
    }

    suspend fun enqueueMedia(
        session: Session, conversation: String, membership: String?, kind: String, input: () -> MediaInput,
    ) = preparing.withPermit {
        val id = UUID.randomUUID().toString()
        synchronized(staging) { stagingIds.add(id) }
        try {
            val asset = media.stage(session, kind, id, input())
            var enqueued = false
            try {
                local.enqueue(
                    session = session, conversationId = conversation, id = id, text = "",
                    links = MessageLinks(asset = asset), membershipId = membership,
                )
                enqueued = true
            } finally {
                if (!enqueued) media.releaseStaged(session, asset)
            }
        } finally {
            synchronized(staging) { stagingIds.remove(id) }
        }
    }

    /** 新会话获得空闲并发位，正在传输的附件仅阻塞本会话。 */
    private suspend fun drain(session: Session, changed: suspend () -> Unit) = coroutineScope {
        if (runningSession !== session) {
            backoff.clear()
            runningSession = session
        }
        val active = mutableSetOf<String>()
        val finished = Channel<String>(Channel.UNLIMITED)
        while (true) {
            ensureActive()
            val rows = synchronized(staging) {
                val queued = local.outbox(session)
                media.cleanStaged(session, queued.mapNotNullTo(stagingIds.toMutableSet()) { it.links.asset?.id })
                queued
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
                            val attempted = workers.withPermit {
                                val scope = accounts.projectionScope(session)
                                val head = local.nextPending(session, conversation) ?: return@withPermit false
                                send(scope, conversation, head)
                                true
                            }
                            if (!attempted) break
                            changed()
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

    private suspend fun send(scope: ProjectionScope, conversation: String, message: ChatMessage) {
        val session = scope.session
        var links = message.links
        try {
            val staged = links.asset?.takeIf { it.status == "staged" }
            if (staged != null) {
                val uploaded = media.uploadStaged(scope, staged) { asset ->
                    local.confirmUpload(session, message.id, links.copy(asset = asset))
                }
                try {
                    media.cacheUploaded(session, staged, uploaded)
                } catch (_: IOException) {
                    // 缓存空间不足时仍可确认发送，打开附件时从服务器读取。
                }
                links = links.copy(asset = uploaded)
            }
            val body = links.applyTo(
                JSONObject().put("id", message.id).put("text", message.text)
                    .put("membership_id", message.membershipId ?: JSONObject.NULL),
            )
            accounts.projectionCommand(
                scope = scope,
                path = "/v1/conversations/$conversation/messages",
                method = "POST",
                body = body,
            ) { local.confirmSent(session, it) }
            links.asset?.takeIf { it.id == message.id }?.let { media.releaseStaged(session, it) }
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
                    local.outboxStatus(scope.session, message.id, "failed")
                    backoff.remove(conversation)
                } else {
                    val failures = ((backoff[conversation]?.failures ?: 0) + 1).coerceAtMost(5)
                    val wait = (1000L shl failures).coerceAtMost(30_000L)
                    backoff[conversation] = Backoff(failures, SystemClock.elapsedRealtime() + wait)
                }
            }
        } catch (_: ProjectionChanged) {
            backoff.remove(conversation)
        }
    }
}
