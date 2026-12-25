package com.vibe.videocutter.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/** Đọc thông tin, cắt và lưu video. Mọi hàm chạy chặn: gọi từ luồng nền. */
class ExportManager(private val context: Context) {

    /** Mở file nguồn và trả đường dẫn FFmpeg đọc được (/proc/self/fd/N). Nhớ đóng pfd. */
    fun openSource(uri: Uri): Pair<ParcelFileDescriptor, String> {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Không mở được $uri")
        return pfd to "/proc/self/fd/${pfd.fd}"
    }

    /** Tên file gốc (vd. "20261225_101530.mp4"). */
    fun displayName(uri: Uri): String {
        for (col in arrayOf(OpenableColumns.DISPLAY_NAME, MediaStore.MediaColumns.DISPLAY_NAME)) {
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(col), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            if (!name.isNullOrBlank()) return name
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "video.mp4"
    }

    data class Output(val uri: Uri, val name: String, val durationUs: Long)

    /**
     * Cắt các đoạn (đoạn i lấy từ srcPaths[i]) vào một file tạm rồi lưu vào Movies/VideoCutter.
     * Trả Uri của file đã lưu. Ném [CancelledException] nếu bị hủy.
     */
    fun exportOne(
        srcPaths: Array<String>,
        format: String,
        sourceName: String,
        outBaseName: String,
        starts: LongArray,
        ends: LongArray,
        keepAudio: Boolean,
        onCutProgress: (segment: Int, fraction: Float) -> Unit,
        onSaveProgress: (Float) -> Unit,
    ): Output {
        val listener = ProgressListener { s, f -> onCutProgress(s, f) }
        var target = Containers.pick(format, sourceName)
        var tmp = tempFile(target.ext)
        var err = NativeCutter.export(srcPaths, tmp.absolutePath, target.muxer, starts, ends, keepAudio, listener)
        if (err == NativeCutter.CANCELLED) { tmp.delete(); throw CancelledException() }
        if (err != null && err.startsWith("Muxer") && target != Containers.MKV) {
            // Container gốc không chứa được các track này: thử lại với MKV (nhận gần như mọi codec).
            tmp.delete()
            target = Containers.MKV
            tmp = tempFile(target.ext)
            err = NativeCutter.export(srcPaths, tmp.absolutePath, target.muxer, starts, ends, keepAudio, listener)
            if (err == NativeCutter.CANCELLED) { tmp.delete(); throw CancelledException() }
        }
        if (err != null) { tmp.delete(); throw IOException(err) }
        try {
            // Thời lượng thật của file ra
            val dur = NativeCutter.probe(tmp.absolutePath)?.let { VideoInfo.parse(it).durationUs } ?: 0L
            val name = "$outBaseName.${target.ext}"
            val uri = saveToMovies(tmp, name, target.mime, onSaveProgress)
            return Output(uri, displayName(uri), dur)
        } finally {
            tmp.delete()
        }
    }

    companion object {
        /** Tên gốc bỏ đuôi, bỏ ký tự không hợp lệ trong tên file. */
        fun baseName(sourceName: String): String =
            sourceName.substringBeforeLast('.')
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .trim()
                .ifBlank { "video" }
    }

    private fun tempFile(ext: String): File {
        val dir = File(context.cacheDir, "export").apply { mkdirs() }
        return File(dir, "cut_${System.nanoTime()}.$ext")
    }

    private fun saveToMovies(src: File, name: String, mime: String, onProgress: (Float) -> Unit): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/VideoCutter")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("Không tạo được file trong Movies")
        try {
            val total = src.length().coerceAtLeast(1)
            resolver.openOutputStream(uri, "w")!!.use { out ->
                src.inputStream().use { input ->
                    val buf = ByteArray(1 shl 20)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        if (cancelRequested) throw CancelledException()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 50) {
                            lastReport = now
                            onProgress(done.toFloat() / total)
                        }
                    }
                }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            onProgress(1f)
            return uri
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    @Volatile
    var cancelRequested = false

    fun cancel() {
        cancelRequested = true
        NativeCutter.cancel()
    }

    class CancelledException : Exception("cancelled")
}
