package com.vibe.videocutter.core

import org.json.JSONObject

/** Nhận tiến trình từ mã native: segment = chỉ số đoạn, fraction = 0..1. */
fun interface ProgressListener {
    fun onProgress(segment: Int, fraction: Float)
}

/** Lớp gọi xuống thư viện C (libcutter). Mọi thời gian tính bằng micro giây. */
object NativeCutter {
    init {
        System.loadLibrary("cutter")
    }

    /** JSON thông tin video, hoặc null nếu không đọc được. */
    external fun probe(path: String): String?

    /** Thời điểm các keyframe (µs, tăng dần), hoặc null nếu lỗi. */
    external fun keyframes(path: String): LongArray?

    /**
     * Cắt (và ghép) các đoạn vào outPath; đoạn i lấy từ inPaths[i] (có thể khác file).
     * Trả null nếu thành công, "CANCELLED" nếu bị hủy, hoặc thông báo lỗi.
     */
    external fun export(
        inPaths: Array<String>,
        outPath: String,
        muxer: String,
        startsUs: LongArray,
        endsUs: LongArray,
        keepAudio: Boolean,
        listener: ProgressListener?,
    ): String?

    external fun cancel()

    const val CANCELLED = "CANCELLED"
}

data class VideoInfo(
    val format: String,
    val durationUs: Long,
    val hasVideo: Boolean,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val fps: Double,
    val videoCodec: String,
    val audioCodec: String,
    val audioTracks: Int,
) {
    /** Thời lượng một khung hình (µs). */
    val frameUs: Long get() = if (fps > 1.0) (1_000_000.0 / fps).toLong() else 33_333L

    companion object {
        fun parse(json: String): VideoInfo {
            val o = JSONObject(json)
            return VideoInfo(
                format = o.optString("format"),
                durationUs = o.optLong("durationUs"),
                hasVideo = o.optBoolean("hasVideo"),
                width = o.optInt("width"),
                height = o.optInt("height"),
                rotation = o.optInt("rotation"),
                fps = o.optDouble("fps", 0.0),
                videoCodec = o.optString("videoCodec"),
                audioCodec = o.optString("audioCodec"),
                audioTracks = o.optInt("audioTracks"),
            )
        }
    }
}

/** Chọn muxer và đuôi file đầu ra giống container gốc. */
object Containers {
    data class Target(val muxer: String, val ext: String, val mime: String)

    val MKV = Target("matroska", "mkv", "video/x-matroska")

    fun pick(format: String, fileName: String): Target {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when {
            format.contains("mp4") || format.contains("mov") ->
                if (ext == "mov") Target("mov", "mov", "video/quicktime") else Target("mp4", "mp4", "video/mp4")
            format.startsWith("matroska") ->
                if (ext == "webm") Target("webm", "webm", "video/webm") else MKV
            format == "mpegts" -> Target("mpegts", "ts", "video/mp2t")
            format == "avi" -> Target("avi", "avi", "video/x-msvideo")
            format == "flv" -> Target("flv", "flv", "video/x-flv")
            else -> MKV
        }
    }
}
