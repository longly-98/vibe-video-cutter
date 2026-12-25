package com.vibe.videocutter

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vibe.videocutter.core.NativeCutter
import com.vibe.videocutter.core.ProgressListener
import com.vibe.videocutter.core.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Test chạy trên điện thoại: ./gradlew connectedAndroidTest
 * Cắt 3 đoạn, ghép lại, rồi kiểm tra file ra lossless và hình–tiếng không lệch.
 */
@RunWith(AndroidJUnit4::class)
class CutterDeviceTest {

    private data class Sample(val isVideo: Boolean, val timeUs: Long, val size: Int, val hash: Long, val key: Boolean)

    private fun readSamples(path: String): List<Sample> {
        val ex = MediaExtractor()
        ex.setDataSource(path)
        val types = HashMap<Int, Boolean>()
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                ex.selectTrack(i)
                types[i] = mime.startsWith("video/")
            }
        }
        val buf = ByteBuffer.allocate(4 shl 20)
        val out = ArrayList<Sample>()
        while (true) {
            val track = ex.sampleTrackIndex
            if (track < 0) break
            buf.clear()
            val n = ex.readSampleData(buf, 0)
            if (n < 0) break
            var h = 1469598103934665603L
            for (k in 0 until n) { h = h xor (buf.get(k).toLong() and 0xff); h *= 1099511628211L }
            out.add(Sample(types[track] == true, ex.sampleTime, n, h,
                (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0))
            ex.advance()
        }
        ex.release()
        return out
    }

    @Test
    fun cutAndMerge_isLosslessAndInSync() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val src = File(ctx.cacheDir, "sync_test.mp4")
        testCtx.assets.open("sync_test.mp4").use { input -> src.outputStream().use { input.copyTo(it) } }
        val out = File(ctx.cacheDir, "sync_out.mp4").apply { delete() }

        val info = VideoInfo.parse(NativeCutter.probe(src.absolutePath)!!)
        assertTrue(info.hasVideo)
        val kf = NativeCutter.keyframes(src.absolutePath)!!
        assertTrue("phải có keyframe", kf.isNotEmpty())

        val starts = longArrayOf(1_123_000, 3_456_000, 6_050_000)
        val ends = longArrayOf(2_500_000, 4_900_000, 7_700_000)
        var lastProgress = 0f
        val err = NativeCutter.export(Array(3) { src.absolutePath }, out.absolutePath, "mp4", starts, ends, true,
            ProgressListener { _, f -> lastProgress = f })
        assertNull("xuất lỗi: $err", err)
        assertEquals(1f, lastProgress, 0.001f)

        val outInfo = VideoInfo.parse(NativeCutter.probe(out.absolutePath)!!)
        assertEquals(info.width, outInfo.width)
        assertEquals(info.height, outInfo.height)
        assertEquals(info.videoCodec, outInfo.videoCodec)

        val a = readSamples(src.absolutePath)
        val b = readSamples(out.absolutePath).sortedBy { it.timeUs }
        val offsets = LongArray(b.size)
        for ((i, s) in b.withIndex()) {
            val m = a.filter { it.isVideo == s.isVideo && it.size == s.size && it.hash == s.hash }
            assertTrue("gói ${s.timeUs} không trùng gói gốc (không lossless)", m.isNotEmpty())
            offsets[i] = s.timeUs - m.first().timeUs
        }
        // Đếm số đoạn theo độ dời của video
        var segs = 0
        var cur = Long.MIN_VALUE
        for ((i, s) in b.withIndex()) {
            if (!s.isVideo) continue
            if (cur == Long.MIN_VALUE || abs(offsets[i] - cur) > 1000) {
                assertTrue("đoạn phải bắt đầu bằng keyframe", s.key)
                segs++
                cur = offsets[i]
            }
        }
        assertEquals(3, segs)
        // Âm thanh phải dời đúng bằng video tại cùng thời điểm
        var worst = 0L
        for ((i, s) in b.withIndex()) {
            if (s.isVideo) continue
            var vo = Long.MIN_VALUE
            for ((j, v) in b.withIndex()) {
                if (!v.isVideo) continue
                if (v.timeUs <= s.timeUs + 1000 || vo == Long.MIN_VALUE) vo = offsets[j]
                if (v.timeUs > s.timeUs + 1000) break
            }
            worst = maxOf(worst, abs(offsets[i] - vo))
        }
        assertTrue("hình và tiếng lệch $worst us", worst <= 1000)
    }
}
