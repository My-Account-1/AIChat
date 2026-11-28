package local.aichat.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Tag

/** 登录、资料回执和同步页采用服务端账号接口的同一字段约定。 */
internal interface AccountHttp {
    @POST("v1/auth/login")
    suspend fun login(@Body credentials: AccountLogin): Response<AccountLoginResult>

    @GET("v1/me")
    suspend fun profile(@Tag proof: SignedHttpRequest): Response<Profile>

    @PATCH("v1/me")
    suspend fun editProfile(@Tag proof: SignedHttpRequest, @Body changes: ProfileEdit): Response<Profile>

    @GET("v1/snapshot")
    suspend fun snapshot(
        @Tag proof: SignedHttpRequest,
        @Query("recover_unread") recoverUnread: Boolean?,
    ): Response<SyncPage>

    @GET("v1/sync")
    suspend fun sync(@Tag proof: SignedHttpRequest, @Query("after") after: Long): Response<SyncPage>
}

/** 密码用于本次鉴权，安装标识和新建公钥标记签发的设备会话。 */
@Serializable
internal data class AccountLogin(
    val username: String,
    val password: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("server_id") val serverId: String,
    val instance: String,
    @SerialName("public_key") val publicKey: String,
)

/** 登录时的资料与已确认会话一起落库。 */
@Serializable
internal data class AccountLoginResult(
    @SerialName("server_id") val serverId: String,
    @SerialName("session_id") val sessionId: String,
    val account: Profile,
)

/** 未改字段由服务端保留，清空头像随请求发送 JSON null。 */
@Serializable
internal class ProfileEdit private constructor(
    private val nickname: String? = null,
    private val avatar: JsonPrimitive? = null,
    private val timezone: String? = null,
) {
    companion object {
        fun nickname(value: String) = ProfileEdit(nickname = value)

        fun avatar(value: String?) = ProfileEdit(avatar = value?.let(::JsonPrimitive) ?: JsonNull)

        fun timezone(value: String) = ProfileEdit(timezone = value)
    }
}
