package local.aichat.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

private inline fun <T> readMomentPhoto(read: () -> T): T = try {
    read()
} catch (error: UploadSourceUnavailable) {
    throw error
} catch (error: IOException) {
    throw UploadSourceUnavailable("原图已不可用，请重新选择图片", error)
} catch (error: SecurityException) {
    throw UploadSourceUnavailable("原图已不可用，请重新选择图片", error)
} catch (error: IllegalArgumentException) {
    throw UploadSourceUnavailable("原图已不可用，请重新选择图片", error)
}

private class MomentPhotoStream(source: InputStream) : FilterInputStream(source) {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        readMomentPhoto { super.read(buffer, offset, length) }

    override fun close() = readMomentPhoto { super.close() }
}

/** 草稿与原样重试共用私有图片，上传使用可重复打开的同一份字节。 */
internal class MomentPhotos(private val resolver: ContentResolver, private val root: File) {
    private fun folder(session: Session): File {
        val partition = MessageDigest.getInstance("SHA-256")
            .digest("${session.serverId}:${session.accountId}".toByteArray())
            .toHexString()
        return File(root, partition)
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) return null
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** 先将选择器提供的图片复制为私有文件，成功后才允许 SQLite 引用该路径。 */
    fun retain(session: Session, photo: MomentPhoto): MomentPhoto {
        val directory = folder(session)
        val uri = Uri.parse(photo.location)
        val name = normalizedMediaName(photo.name ?: displayName(uri), DEFAULT_MOMENT_PHOTO_NAME)
        if (uri.scheme == ContentResolver.SCHEME_FILE && uri.path?.let { File(it).parentFile } == directory) {
            val retained = photo.copy(name = name)
            input(retained)
            return retained
        }
        directory.mkdirs()
        val file = File.createTempFile("photo-", ".img", directory)
        var copied = false
        try {
            val source = readMomentPhoto {
                resolver.openInputStream(uri) ?: throw IOException("图片无法打开")
            }
            val length = MomentPhotoStream(source).use { stream ->
                FileOutputStream(file).use { output ->
                    stream.copyTo(output).also { output.fd.sync() }
                }
            }
            if (length == 0L) throw UploadSourceUnavailable("原图已不可用，请重新选择图片")
            copied = true
            return photo.copy(location = Uri.fromFile(file).toString(), name = name)
        } finally {
            if (!copied) file.delete()
        }
    }

    fun input(photo: MomentPhoto): MediaInput {
        val file = File(checkNotNull(Uri.parse(photo.location).path))
        val size = file.length()
        if (size == 0L) throw UploadSourceUnavailable("原图已不可用，请重新选择图片")
        return MediaInput(
            name = checkNotNull(photo.name),
            size = size,
            open = { readMomentPhoto { MomentPhotoStream(file.inputStream()) } },
        )
    }

    /** 回收已断开 SQLite 引用的文件，来不及清理的文件可在下次打开账号时收走。 */
    fun reclaim(session: Session, editor: MomentEditorState) {
        val retained = (editor.savedDraft?.photos.orEmpty() + editor.attempt?.draft?.photos.orEmpty())
            .mapTo(hashSetOf(), MomentPhoto::location)
        folder(session).listFiles()?.forEach { file ->
            if (Uri.fromFile(file).toString() !in retained) file.delete()
        }
    }
}
