package local.aichat.platform

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import local.aichat.data.MediaInput
import local.aichat.data.normalizedMediaName

/** 读取系统选择器提供的文件名和大小，上传时再打开内容。 */
internal fun mediaInput(
    resolver: ContentResolver,
    uri: Uri,
    fallback: String,
): MediaInput {
    if (uri.scheme == ContentResolver.SCHEME_FILE) {
        val file = File(checkNotNull(uri.path))
        return MediaInput(fallback, file.length()) { readSelectedMedia(file::inputStream) }
    }
    var name = fallback
    var size = -1L
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    readSelectedMedia {
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameColumn >= 0 && !cursor.isNull(nameColumn)) {
                    name = normalizedMediaName(cursor.getString(nameColumn), fallback)
                }
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
            }
        }
    }
    return MediaInput(name, size) {
        readSelectedMedia {
            resolver.openInputStream(uri) ?: throw FileNotFoundException()
        }
    }
}

private inline fun <T> readSelectedMedia(read: () -> T): T =
    try {
        read()
    } catch (error: SecurityException) {
        throw IllegalArgumentException("无法读取所选附件，请重新选择", error)
    } catch (error: FileNotFoundException) {
        throw IllegalArgumentException("找不到所选附件，请重新选择", error)
    }

internal fun File.voiceInput() = MediaInput("语音.wav", length(), ::inputStream)

private const val sampleRate = 16000

/** PCM 直接封装为可播放且可提交给语音识别的 WAV。 */
@SuppressLint("MissingPermission")
internal suspend fun recordVoice(file: File, stop: Deferred<Unit>, maxSeconds: Int): Long =
    withContext(Dispatchers.IO) {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val size = max(4096, AudioRecord.getMinBufferSize(sampleRate, channel, encoding))
        val recorder =
            AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channel, encoding, size * 2)
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("麦克风暂不可用")
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING)
                throw IOException("无法开始录音")
            RandomAccessFile(file, "rw").use { output ->
                output.seek(44)
                val pcm = ByteArray(size)
                val limit = sampleRate * 2 * maxSeconds
                var count = 0
                while (!stop.isCompleted && count < limit) {
                    val length =
                        recorder.read(
                            pcm,
                            0,
                            minOf(pcm.size, limit - count),
                            AudioRecord.READ_NON_BLOCKING,
                        )
                    if (length < 0) throw IOException("录音已中断")
                    if (length == 0) delay(12L)
                    else {
                        output.write(pcm, 0, length)
                        count += length
                    }
                }
                val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                header
                    .put("RIFF".toByteArray())
                    .putInt(count + 36)
                    .put("WAVEfmt ".toByteArray())
                    .putInt(16)
                    .putShort(1)
                    .putShort(1)
                    .putInt(sampleRate)
                    .putInt(sampleRate * 2)
                    .putShort(2)
                    .putShort(16)
                    .put("data".toByteArray())
                    .putInt(count)
                output.seek(0)
                output.write(header.array())
                count.toLong() * 1000 / (sampleRate * 2)
            }
        } finally {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            recorder.release()
        }
    }
