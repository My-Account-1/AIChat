package local.aichat.data

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine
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
import okio.BufferedSink
import okio.source
import org.json.JSONException
import org.json.JSONObject

class ApiException(val status: Int, message: String) : IOException(message)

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

    fun request(
        address: String,
        path: String,
        token: String? = null,
        method: String = "GET",
        body: JSONObject? = null,
    ): JSONObject {
        val builder = Request.Builder().url(serverAddress(address) + path)
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (method != "GET")
            builder.method(
                method,
                (body?.toString() ?: "{}").toRequestBody("application/json".toMediaType()),
            )
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw failure(response.code, text)
            return if (response.code == 204) JSONObject() else decode(text)
        }
    }

    fun upload(session: Session, id: String, kind: String, input: MediaInput): JSONObject {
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
                    input.open().source().use { source -> sink.writeAll(source) }
                }
            }
        val request =
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${session.token}")
                .put(body)
                .build()
        mediaClient.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw failure(response.code, text)
            return decode(text)
        }
    }

    /** 页面离开或换播时终止附件响应，减少无用的下载。 */
    suspend fun download(session: Session, id: String, save: (InputStream) -> Unit) {
        val request =
            Request.Builder()
                .url(serverAddress(session.address) + "/v1/assets/$id")
                .header("Authorization", "Bearer ${session.token}")
                .build()
        suspendCancellableCoroutine { continuation ->
            val call = mediaClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use {
                                if (!it.isSuccessful) throw failure(it.code, it.body.string())
                                it.body.byteStream().use(save)
                            }
                            continuation.resume(Unit)
                        } catch (error: IOException) {
                            continuation.resumeWithException(error)
                        }
                    }
                }
            )
        }
    }

    private fun failure(code: Int, text: String): ApiException {
        val detail = runCatching { JSONObject(text).opt("detail") as? String }.getOrNull()
        val message = detail?.takeIf(String::isNotBlank) ?: when (code) {
            401 -> "请重新登录"
            404 -> "未找到请求的内容"
            413 -> "附件超过服务器大小限制"
            429 -> "请求过多，请稍后再试"
            in 500..599 -> "服务器暂时不可用，请稍后再试"
            else -> "提交内容有误"
        }
        return ApiException(code, message)
    }

    fun changes(session: Session) = callbackFlow {
        val address = serverAddress(session.address).replaceFirst("http", "ws")
        val socket =
            liveClient.newWebSocket(
                Request.Builder()
                    .url("$address/v1/live")
                    .header("Authorization", "Bearer ${session.token}")
                    .build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            trySend(decode(text))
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
                        close(
                            if (response?.code == 403 || response?.code == 401)
                                ApiException(401, "请重新登录")
                            else t
                        )
                    }
                },
            )
        awaitClose { socket.cancel() }
    }
        .conflate()

    private fun decode(text: String): JSONObject =
        try {
            JSONObject(text)
        } catch (error: JSONException) {
            throw IOException("服务器响应格式不正确", error)
        }
}
