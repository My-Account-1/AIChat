package local.aichat.data

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject

class ApiException(val status: Int, message: String, val code: String? = null) : IOException(message)

/** 本地上传源在打开、读取或关闭时失效，继承 FileNotFoundException 以保留 OkHttp 不重放语义。 */
internal class UploadSourceUnavailable(
    message: String,
    cause: Throwable? = null,
) : FileNotFoundException(message) {
    init {
        if (cause != null) initCause(cause)
    }
}

internal val ApiException.canResign: Boolean
    get() = code == "server_instance" || code == "stale_proof"

internal enum class RequestDisposition { Reconnect, Retry, Rejected }

internal fun IOException.requestDisposition(): RequestDisposition = when {
    this is SessionChanged || this is DeviceCredentialLost || this is ConnectionConfiguration ->
        RequestDisposition.Reconnect
    this is UploadSourceUnavailable -> RequestDisposition.Rejected
    this is ApiException && (status == 401 || code == "device_time") -> RequestDisposition.Reconnect
    this !is ApiException || canResign || status in 500..599 || status in setOf(408, 425, 429) ->
        RequestDisposition.Retry
    else -> RequestDisposition.Rejected
}

private inline fun <T> readUploadSource(action: () -> T): T =
    try {
        action()
    } catch (error: UploadSourceUnavailable) {
        throw error
    } catch (error: IllegalArgumentException) {
        throw UploadSourceUnavailable(
            message = error.message?.takeIf(String::isNotBlank) ?: "无法读取所选附件，请重新选择",
            cause = error,
        )
    } catch (error: SecurityException) {
        throw UploadSourceUnavailable(
            message = "无法读取所选附件，请重新选择",
            cause = error,
        )
    } catch (error: FileNotFoundException) {
        if (error.javaClass == FileNotFoundException::class.java) {
            throw UploadSourceUnavailable(
                message = "找不到所选附件，请重新选择",
                cause = error,
            )
        }
        throw error
    }

private fun closeUploadSource(stream: InputStream, primary: Throwable?) {
    if (primary != null) {
        try {
            stream.close()
        } catch (suppressed: Throwable) {
            primary.addSuppressed(suppressed)
        }
        return
    }
    readUploadSource(stream::close)
}

/** 仅转换本地上传源的打开、读取与关闭错误，不介入网络写入和取消异常。 */
private inline fun consumeUploadSource(
    input: MediaInput,
    consume: (buffer: ByteArray, count: Int) -> Unit,
) {
    val stream = readUploadSource { input.open() }
    var primary: Throwable? = null
    try {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = readUploadSource { stream.read(buffer) }
            if (count == -1) break
            if (count > 0) consume(buffer, count)
        }
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        closeUploadSource(stream, primary)
    }
}

internal fun IOException.connectionFailure(): Boolean =
    requestDisposition() == RequestDisposition.Reconnect ||
        this is ConnectException || this is UnknownHostException ||
        this is ApiException && (status in 502..504 || code == "server_instance")

/** HTTP 传递权威投影，WebSocket 仅提示补收。 */
class RemoteApi {
    private val client =
        OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .build()
    private val liveClient =
        client
            .newBuilder()
            .callTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    private val mediaClient = client.newBuilder().callTimeout(180, TimeUnit.SECONDS).build()
    private val logoutClient = client.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()

    internal val http = TypedHttp(
        calls = Call.Factory { request ->
            val proof = request.tag(SignedHttpRequest::class.java)
            if (proof == null) {
                client.newCall(request)
            } else {
                // Retrofit 已完成 URL 编码和 JSON 转换，此处根据实际传输字节生成摘要。
                val digest = request.body?.let { body ->
                    Buffer().apply { body.writeTo(this) }.sha256().toByteArray()
                }
                client.newCall(
                    signed(
                        request = request,
                        session = proof.session,
                        server = proof.server,
                        digest = digest,
                    ),
                )
            }
        },
        failure = ::failure,
    )

    internal suspend fun request(
        address: String,
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
        session: Session? = null,
        server: ServerIdentity? = null,
    ): JSONObject {
        val builder = Request.Builder().url(serverAddress(address) + path)
        val content = if (method == "GET") null else (body?.toString() ?: "{}").toByteArray()
        if (content != null) {
            builder.method(
                method,
                content.toRequestBody("application/json".toMediaType()),
            )
        }
        val request = builder.build()
        val encoded =
            if (session == null) request
            else signed(request, session, checkNotNull(server), content?.let { sha256().digest(it) })
        return client.newCall(encoded).read { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw failure(response.code, text)
            if (response.code == 204) JSONObject() else decode(text)
        }
    }

    internal suspend fun upload(
        session: Session, server: ServerIdentity, id: String, kind: String, input: MediaInput,
    ): JSONObject {
        val url =
            (serverAddress(session.address) + "/v1/assets/$id")
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("kind", kind)
                .addQueryParameter("name", input.name)
                .build()
        val body =
            object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()

                override fun contentLength() = input.size

                override fun writeTo(sink: BufferedSink) {
                    consumeUploadSource(input) { buffer, count ->
                        sink.write(buffer, 0, count)
                    }
                }
            }
        val request =
            Request.Builder()
                .url(url)
                .put(body)
                .build()
        val digest = sha256()
        consumeUploadSource(input) { buffer, count ->
            digest.update(buffer, 0, count)
        }
        return mediaClient.newCall(signed(request, session, server, digest.digest())).read { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw failure(response.code, text)
            decode(text)
        }
    }

    /** 页面离开或换播时终止附件响应，减少无用的下载。 */
    internal suspend fun download(
        session: Session, server: ServerIdentity, id: String, save: (InputStream) -> Unit,
    ) {
        val request =
            Request.Builder()
                .url(serverAddress(session.address) + "/v1/assets/$id")
                .build()
        mediaClient.newCall(signed(request, session, server)).read { response ->
            if (!response.isSuccessful) throw failure(response.code, response.body.string())
            response.body.byteStream().use(save)
        }
    }

    private suspend fun <T> Call.read(decode: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        continuation.resume(response.use(decode))
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
            })
        }

    private fun failure(code: Int, text: String): ApiException {
        val value = try {
            wireJson.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
        fun field(name: String) =
            (value?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

        val message = field("detail")?.takeIf(String::isNotBlank) ?: when (code) {
            401 -> "请重新登录"
            404 -> "未找到请求的内容"
            413 -> "附件超过服务器大小限制"
            429 -> "请求过多，请稍后再试"
            in 500..599 -> "服务器暂时不可用，请稍后再试"
            else -> "提交内容有误"
        }
        return ApiException(status = code, message = message, code = field("code"))
    }

    internal fun changes(session: Session, server: ServerIdentity) = callbackFlow {
        val request = Request.Builder().url(serverAddress(session.address) + "/v1/live").build()
        val socket =
            liveClient.newWebSocket(
                signed(request, session, server),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            trySend(LiveNotice.decode(text))
                        } catch (error: IOException) {
                            close(error)
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        close(ApiException(if (code == 4401) 401 else 0, "连接已断开"))
                    }

                    override fun onClosing(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        webSocket.close(code, reason)
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        close(normalizeWebSocketFailure(t = t, response = response))
                    }
                },
            )
        awaitClose { socket.cancel() }
    }
        .conflate()

    /** 将非 IO 的实时通道异常收敛为 IOException，保留取消与严重错误传播。 */
    private fun normalizeWebSocketFailure(t: Throwable, response: Response?): Throwable =
        when {
            response != null -> {
                val text = try {
                    response.peekBody(2048).string()
                } catch (_: IOException) {
                    ""
                }
                failure(response.code, text)
            }
            t is IOException || t is CancellationException || t is Error -> t
            else -> IOException(t.message?.takeIf(String::isNotBlank) ?: "实时连接失败", t)
        }

    /** 构造证明以后可以立即移除本机私钥，注销联网部分只占用短连接。 */
    internal fun revocation(session: Session, server: ServerIdentity): () -> Unit {
        val content = "{}".toByteArray()
        val request = Request.Builder()
            .url(serverAddress(session.address) + "/v1/auth/logout")
            .post(content.toRequestBody("application/json".toMediaType()))
            .build()
        val proof = signed(request, session, server, sha256().digest(content))
        return { logoutClient.newCall(proof).execute().close() }
    }

    private fun sha256() = MessageDigest.getInstance("SHA-256")

    private fun signed(
        request: Request, session: Session, server: ServerIdentity, digest: ByteArray? = null,
    ): Request {
        val target = request.url.encodedPath + request.url.encodedQuery
            ?.takeIf(String::isNotEmpty)?.let { "?$it" }.orEmpty()
        val fields = linkedMapOf(
            "@method" to request.method,
            "@request-target" to target,
            "x-aichat-server" to server.id,
            "x-aichat-instance" to server.instance,
            "x-aichat-session" to session.id,
        )
        val builder = request.newBuilder()
        digest?.let { fields["content-digest"] = "sha-256=:${it.base64()}:" }
        for ((name, value) in fields) {
            if (!name.startsWith("@")) builder.header(name, value)
        }
        val fieldsPart = fields.keys.joinToString(" ") { "\"$it\"" }
        val epoch = System.currentTimeMillis() / 1000
        val params = "($fieldsPart);created=$epoch;nonce=\"${UUID.randomUUID()}\";alg=\"ecdsa-p256-sha256\""
        fields["@signature-params"] = params
        val message = fields.entries.joinToString("\n") { (name, value) -> "\"$name\": $value" }
        return builder.header("Signature-Input", "sig1=$params")
            .header("Signature", "sig1=:${DeviceKeys.sign(session.keyAlias, message)}:")
            .build()
    }

    private fun decode(text: String): JSONObject =
        try {
            JSONObject(text)
        } catch (error: JSONException) {
            throw IOException("服务器响应格式不正确", error)
        }
}
