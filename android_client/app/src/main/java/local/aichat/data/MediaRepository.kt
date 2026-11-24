package local.aichat.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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
    private val pendingDirectory: File,
    private val remote: RemoteApi,
) {
    private fun validate(kind: String, input: MediaInput, uploader: Session) {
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
    }

    /** 先持久化系统选择器或录音的内容，稍后按相同编号上传。 */
    internal fun stage(session: Session, kind: String, id: String, input: MediaInput): MediaAsset {
        validate(kind, input, session)
        val asset = MediaAsset(
            id = id, kind = kind, name = input.name, mime = "application/octet-stream",
            size = input.size, durationMs = 0, animated = false, description = "",
            status = "staged", processing = "", mediaText = "", public = false,
        )
        val destination = path(pendingDirectory, session, asset)
        val partial = File(destination.parentFile, "$id.part")
        try {
            FileOutputStream(partial).use { output ->
                val written = input.open().use { source -> source.copyTo(output) }
                if (written != input.size) throw IOException("附件内容已变化")
                output.fd.sync()
            }
            Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            partial.delete()
        }
        return asset
    }

    internal fun stagedInput(session: Session, asset: MediaAsset): MediaInput {
        val source = path(pendingDirectory, session, asset)
        if (!source.isFile) throw ApiException(410, "本机待发附件已不存在")
        return MediaInput(name = asset.name, size = asset.size, open = source::inputStream)
    }

    internal fun releaseStaged(session: Session, asset: MediaAsset) {
        path(pendingDirectory, session, asset).delete()
    }

    /** 确认上传后保留本机副本，已打开的预览可以跨越发件箱确认。 */
    internal fun cacheUploaded(session: Session, staged: MediaAsset, uploaded: MediaAsset) {
        val source = path(pendingDirectory, session, staged)
        val destination = path(directory, session, uploaded)
        if (source.length() != uploaded.size) return
        val partial = File.createTempFile("upload-", ".part", destination.parentFile)
        try {
            Files.copy(source.toPath(), partial.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            partial.delete()
        }
    }

    internal fun cleanStaged(session: Session, keep: Set<String>) {
        folder(pendingDirectory, session).listFiles()?.forEach { file ->
            if (file.nameWithoutExtension !in keep) file.delete()
        }
    }

    suspend fun upload(
        kind: String, input: MediaInput, id: String = UUID.randomUUID().toString(),
        uploader: Session,
    ): MediaAsset {
        validate(kind, input, uploader)
        val asset = accounts.authenticated(uploader) { server ->
            MediaAsset.from(remote.upload(uploader, server, id, kind, input))
        }
        if (kind == "sticker") accounts.pullAfterWrite(uploader)
        return asset
    }

    /** 待发附件的上传确认随消息投递使用同一数据基线。 */
    internal suspend fun uploadStaged(
        scope: ProjectionScope,
        staged: MediaAsset,
        confirmed: (MediaAsset) -> Unit,
    ): MediaAsset {
        val session = scope.session
        val input = stagedInput(session, staged)
        validate(staged.kind, input, session)
        return accounts.projectionResponse(
            scope = scope,
            request = { server -> MediaAsset.from(remote.upload(session, server, staged.id, staged.kind, input)) },
            apply = confirmed,
        )
    }

    internal suspend fun stickers(session: Session): List<MediaAsset> = MediaAsset.list(
        accounts.command(session = session, path = "/v1/stickers", method = "GET").getJSONArray("stickers"),
    )

    private fun folder(parent: File, session: Session): File {
        val partition =
            MessageDigest.getInstance("SHA-256")
                .digest("${session.serverId}:${session.accountId}".toByteArray())
                .toHexString()
        return File(parent, partition).apply { mkdirs() }
    }

    private fun path(parent: File, session: Session, asset: MediaAsset): File {
        // 系统阅读器也会从 FileProvider 查询类型，文件缓存保留服务器确认的后缀。
        val suffix = asset.name.substringAfterLast('.', "").lowercase()
            .takeIf { it.matches(Regex("[a-z0-9]{1,12}")) } ?: "bin"
        return File(folder(parent, session), "${UUID.fromString(asset.id)}.$suffix")
    }

    internal suspend fun file(session: Session, asset: MediaAsset): File {
        accounts.requireCurrent(session)
        val destination = path(directory, session, asset)
        if (destination.isFile && destination.length() == asset.size) {
            accounts.requireCurrent(session)
            return destination
        }
        if (asset.status == "staged") {
            stagedInput(session, asset)
            accounts.requireCurrent(session)
            return path(pendingDirectory, session, asset)
        }
        accounts.authenticated(session) { server ->
            remote.download(session, server, asset.id) { source ->
                val partial = File.createTempFile("download-", ".part", destination.parentFile)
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
