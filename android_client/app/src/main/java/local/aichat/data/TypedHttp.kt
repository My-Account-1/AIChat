package local.aichat.data

import java.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.GET

/** 一次请求使用发起时的会话和服务端实例签名。 */
internal data class SignedHttpRequest(val session: Session, val server: ServerIdentity)

/** 按用户选择的地址发送类型化的请求，并统一解释 HTTP 和响应格式错误。 */
internal class TypedHttp(
    private val calls: Call.Factory,
    private val failure: (Int, String) -> ApiException,
) {
    private data class Endpoint(val address: String, val retrofit: Retrofit)

    private var endpoint: Endpoint? = null

    @Synchronized
    private fun retrofit(address: String): Retrofit {
        val base = serverAddress(address) + "/"
        endpoint?.takeIf { it.address == base }?.let { return it.retrofit }
        return Retrofit.Builder()
            .baseUrl(base)
            .callFactory(calls)
            .addConverterFactory(wireJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .also { endpoint = Endpoint(address = base, retrofit = it) }
    }

    suspend fun <Api : Any, T : Any> request(
        address: String,
        api: Class<Api>,
        request: suspend Api.() -> Response<T>,
    ): T {
        val service = retrofit(address).create(api)
        val response = try {
            service.request()
        } catch (error: SerializationException) {
            throw IOException("服务器响应格式不正确", error)
        }
        if (!response.isSuccessful) {
            throw failure(response.code(), response.errorBody()?.use { it.string() }.orEmpty())
        }
        return response.body() ?: throw IOException("服务器响应格式不正确")
    }
}

internal interface ServerHttp {
    @GET("v1/server")
    suspend fun identify(): Response<ServerDescription>
}

/** 服务器自报的协议和签名能力由连接流程统一校验。 */
@Serializable
internal data class ServerDescription(
    @SerialName("server_id") val id: String? = null,
    @SerialName("protocol_version") val protocolVersion: Int? = null,
    val instance: String? = null,
    val capabilities: List<String>? = null,
)
