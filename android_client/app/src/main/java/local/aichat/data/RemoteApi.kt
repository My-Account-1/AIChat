package local.aichat.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject

class ApiException(val status: Int, message: String) : IOException(message)

/** HTTP 传递权威投影，WebSocket 仅提示补收。 */
class RemoteApi {
    private val client =
        OkHttpClient.Builder()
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

    fun request(
        address: String,
        path: String,
        token: String? = null,
        method: String = "GET",
        body: JSONObject? = null,
    ): JSONObject {
        val builder = Request.Builder().url(address + path)
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (method != "GET")
            builder.method(
                method,
                (body?.toString() ?: "{}").toRequestBody("application/json".toMediaType()),
            )
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                val detail = runCatching { JSONObject(text).optString("detail") }.getOrDefault("")
                throw ApiException(
                    response.code,
                    if (detail.isBlank() || detail.startsWith("[")) "提交内容有误" else detail,
                )
            }
            return if (response.code == 204) JSONObject() else decode(text)
        }
    }

    fun changes(session: Session) =
        callbackFlow {
                val address = session.address.replaceFirst("http", "ws")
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
