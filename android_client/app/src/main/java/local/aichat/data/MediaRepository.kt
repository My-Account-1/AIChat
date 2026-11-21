package local.aichat.data

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 消息和表情目录共用附件标识，文件本体按需缓存。 */
data class MediaAsset(
    val id: String,
    val kind: String,
    val name: String,
    val mime: String,
    val size: Long,
    val durationMs: Long,
    val animated: Boolean,
    val description: String,
    val status: String,
    val processing: String,
    val mediaText: String,
    val public: Boolean,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("kind", kind)
            .put("name", name)
            .put("mime", mime)
            .put("size", size)
            .put("duration_ms", durationMs)
            .put("animated", animated)
            .put("description", description)
            .put("status", status)
            .put("processing", processing)
            .put("media_text", mediaText)
            .put("public", public)

    val preview: String
        get() =
            when (kind) {
                "image" -> "[图片]"
                "voice" -> "[语音]"
                "sticker" -> "[表情]"
                else -> "[文件] $name"
            }

    companion object {
        fun from(value: JSONObject) =
            MediaAsset(
                id = value.getString("id"),
                kind = value.getString("kind"),
                name = value.getString("name"),
                mime = value.getString("mime"),
                size = value.getLong("size"),
                durationMs = value.optLong("duration_ms", 0),
                animated = value.optBoolean("animated"),
                description = value.optString("description"),
                status = value.optString("status"),
                processing = value.optString("processing"),
                mediaText = value.optString("media_text"),
                public = value.optBoolean("public"),
            )

        fun list(value: JSONArray): List<MediaAsset> =
            List(value.length()) { from(value.getJSONObject(it)) }
    }
}

/** 系统选择器和录音文件共用可重复读取的输入。 */
data class MediaInput(val name: String, val size: Long, val open: () -> InputStream)

/** 附件传输复用账号连接，磁盘缓存与消息事件游标无关。 */
class MediaRepository(
    private val accounts: AccountRepository,
    private val directory: File,
    private val remote: RemoteApi,
) {
    fun upload(
        kind: String, input: MediaInput, id: String = UUID.randomUUID().toString(),
        uploader: Session = accounts.current(),
    ): MediaAsset {
        accounts.local.cache(uploader).catalog?.optJSONObject("media_limits")?.let { limits ->
            val limit =
                limits.optLong(
                    (if (kind == "sticker") "image" else kind) + "_bytes",
                    Long.MAX_VALUE,
                )
            require(input.size <= limit) { "附件超过服务器大小限制" }
            if (kind == "file") {
                val formats = limits.getJSONArray("file_formats")
                val extension = "." + input.name.substringAfterLast('.', "").lowercase()
                require((0 until formats.length()).any { formats.getString(it) == extension }) {
                    "暂不支持这种文件格式"
                }
            }
        }
        val asset = accounts.authenticated(uploader) { server ->
            MediaAsset.from(remote.upload(uploader, server, id, kind, input))
        }
        if (kind == "sticker") accounts.pullAfterWrite(uploader)
        return asset
    }

    fun stickers(): List<MediaAsset> =
        MediaAsset.list(accounts.command("/v1/stickers", "GET").getJSONArray("stickers"))

    suspend fun file(asset: MediaAsset): File {
        val session = accounts.session ?: throw ApiException(401, "请重新登录")
        val partition =
            MessageDigest.getInstance("SHA-256")
                .digest("${session.serverId}:${session.accountId}".toByteArray())
                .toHexString()
        val folder = File(directory, partition).apply { mkdirs() }
        // 系统阅读器也会从 FileProvider 查询类型，文件缓存保留服务器确认的后缀。
        val suffix = if (asset.kind == "file") "." + asset.name.substringAfterLast('.').lowercase() else ""
        val destination = File(folder, UUID.fromString(asset.id).toString() + suffix)
        if (destination.length() == asset.size) return destination
        accounts.authenticated(session) { server ->
            remote.download(session, server, asset.id) { source ->
                val partial = File.createTempFile("download-", ".part", folder)
                try {
                    partial.outputStream().use { source.copyTo(it) }
                    if (partial.length() != asset.size) throw java.io.IOException("附件下载不完整")
                    accounts.requireCurrent(session)
                    Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    partial.delete()
                }
            }
        }
        return destination
    }
}
