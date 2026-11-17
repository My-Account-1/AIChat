package local.aichat.platform

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.max

/** 头像按小图同步，避免原始照片进入资料事件。 */
fun compressedAvatar(resolver: ContentResolver, uri: Uri): String {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "请选择可读取的图片" }
    val options =
        BitmapFactory.Options().apply {
            inSampleSize = max(bounds.outWidth, bounds.outHeight).div(256).coerceAtLeast(1)
        }
    val bitmap =
        resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("图片读取失败")
    val ratio = (256f / max(bitmap.width, bitmap.height)).coerceAtMost(1f)
    val scaled =
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    val output = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 85, output)
    if (scaled !== bitmap) scaled.recycle()
    bitmap.recycle()
    return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
}
