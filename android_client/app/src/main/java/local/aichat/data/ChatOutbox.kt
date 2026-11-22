package local.aichat.data

import android.os.SystemClock
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/** 本机发件箱负责附件生命周期、会话投递顺序和重试。 */
internal class ChatOutbox(private val accounts: AccountRepository, private val media: MediaRepository) {
    private val local = accounts.local
    private val staging = Any()
    private val preparing = Semaphore(2)
    private val stagingIds = mutableSetOf<String>()
    private data class Backoff(val failures: Int, val until: Long)
    private val backoff = ConcurrentHashMap<String, Backoff>()
    private var runningSession: Session? = null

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
                    links = MessageLinks(asset = asset), consumeDraft = false, membershipId = membership,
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
    suspend fun drain(session: Session, wake: Channel<Unit>, changed: suspend () -> Unit) = coroutineScope {
        if (runningSession !== session) {
            backoff.clear()
            runningSession = session
        }
        val workers = Semaphore(3)
        val active = mutableSetOf<String>()
        val finished = Channel<String>(Channel.UNLIMITED)
        while (true) {
            ensureActive()
            val rows = synchronized(staging) {
                val queued = local.outbox(session)
                media.cleanStaged(session, queued.mapNotNullTo(stagingIds.toMutableSet()) { it.links.asset?.id })
                queued
            }
            val queues = rows.filter { it.status == "pending" }.groupBy(ChatMessage::conversationId)
            for ((conversation, messages) in queues) {
                if (!active.add(conversation)) continue
                launch {
                    try {
                        for (message in messages) {
                            while (true) {
                                ensureActive()
                                val wait = (backoff[conversation]?.until ?: 0) - SystemClock.elapsedRealtime()
                                if (wait > 0) delay(wait)
                                val sent = workers.withPermit { send(session, conversation, message) }
                                changed()
                                if (sent) break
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

    private suspend fun send(session: Session, conversation: String, message: ChatMessage): Boolean {
        val previous = backoff[conversation]
        if (previous != null && previous.until > SystemClock.elapsedRealtime()) return false
        var links = message.links
        try {
            val staged = links.asset?.takeIf { it.status == "staged" }
            if (staged != null) {
                val input = media.stagedInput(session, staged)
                val uploaded = media.upload(staged.kind, input, staged.id, session)
                links = links.copy(asset = uploaded)
                accounts.commit(session) { local.confirmUpload(session, message.id, links) }
            }
            val body = links.applyTo(
                JSONObject().put("id", message.id).put("text", message.text)
                    .put("membership_id", message.membershipId ?: JSONObject.NULL),
            )
            val value = accounts.command(session, "/v1/conversations/$conversation/messages", "POST", body)
            accounts.commit(session) { local.confirmSent(session, value) }
            links.asset?.takeIf { it.id == message.id }?.let { media.releaseStaged(session, it) }
            backoff.remove(conversation)
            return true
        } catch (error: IllegalArgumentException) {
            local.outboxStatus(session, message.id, "failed")
            backoff.remove(conversation)
            return true
        } catch (error: IOException) {
            if (error is SessionChanged || error is ConnectionConfiguration ||
                error is ConnectException || error is UnknownHostException ||
                error is ApiException && (error.status == 401 || error.status in 502..504 ||
                    error.code in setOf("server_instance", "device_time", "stale_proof"))
            ) throw error
            if (error is ApiException && error.status !in 500..599 && error.status !in listOf(408, 425, 429)) {
                local.outboxStatus(session, message.id, "failed")
                backoff.remove(conversation)
                return true
            }
            val failures = ((previous?.failures ?: 0) + 1).coerceAtMost(5)
            val delay = (1000L shl failures).coerceAtMost(30_000L)
            backoff[conversation] = Backoff(failures, SystemClock.elapsedRealtime() + delay)
            return false
        }
    }
}
