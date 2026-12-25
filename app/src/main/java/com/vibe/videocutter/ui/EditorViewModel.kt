package com.vibe.videocutter.ui

import android.app.Application
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.vibe.videocutter.core.ExportManager
import com.vibe.videocutter.core.NativeCutter
import com.vibe.videocutter.core.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Một đoạn cắt, thuộc một video nguồn ([sourceId]). */
data class Segment(val id: Long, val sourceId: Long, val startUs: Long, val endUs: Long) {
    val lengthUs: Long get() = endUs - startUs
}

data class Thumb(val timeUs: Long, val image: ImageBitmap)

/** Một video trong phiên cắt. */
data class Source(
    val id: Long,
    val uri: Uri,
    val name: String,
    val info: VideoInfo,
    val keyframes: LongArray,
    val thumbnails: List<Thumb> = emptyList(),
)

enum class ItemStatus { WAITING, RUNNING, SAVING, DONE, ERROR, CANCELLED }

data class ExportItem(
    val label: String,
    /** Thời lượng dự kiến của đoạn (từ keyframe đầu tới điểm cuối). */
    val durationUs: Long = 0,
    /** Tên và thời lượng thật của file ra (khi xuất mỗi đoạn một file). */
    val outName: String? = null,
    val outDurationUs: Long? = null,
    val progress: Float = 0f,
    val status: ItemStatus = ItemStatus.WAITING,
    val message: String? = null,
)

data class ExportUi(
    val merge: Boolean,
    val items: List<ExportItem>,
    /** Tiến trình ghép tổng (chỉ khi merge). */
    val mergeProgress: Float = 0f,
    val mergeStatus: ItemStatus = ItemStatus.WAITING,
    val mergeMessage: String? = null,
    /** Thời lượng dự kiến của file ghép = tổng thời lượng các đoạn. */
    val mergeDurationUs: Long = 0,
    val mergeOutName: String? = null,
    val mergeOutDurationUs: Long? = null,
    val finished: Boolean = false,
    val outputs: List<Uri> = emptyList(),
)

data class EditorState(
    val sources: List<Source> = emptyList(),
    val currentSourceId: Long? = null,
    val loading: Boolean = false,
    val openError: Boolean = false,
    /** Mọi đoạn của mọi video, theo thứ tự ghép. */
    val segments: List<Segment> = emptyList(),
    val selectedId: Long? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val playing: Boolean = false,
    val speed: Float = 1f,
    val export: ExportUi? = null,
) {
    val current: Source? get() = sources.firstOrNull { it.id == currentSourceId }
    val info: VideoInfo? get() = current?.info
    val keyframes: LongArray get() = current?.keyframes ?: LongArray(0)
    val thumbnails: List<Thumb> get() = current?.thumbnails ?: emptyList()
    val durationUs: Long get() = info?.durationUs ?: 0L

    /** Đoạn đang chọn, chỉ khi nó thuộc video đang mở. */
    val selected: Segment? get() = segments.firstOrNull { it.id == selectedId && it.sourceId == currentSourceId }
    val currentSegments: List<Segment> get() = segments.filter { it.sourceId == currentSourceId }

    fun labelOf(seg: Segment): String = segmentLetter(segments.indexOfFirst { it.id == seg.id }.coerceAtLeast(0))
    fun sourceOf(seg: Segment): Source? = sources.firstOrNull { it.id == seg.sourceId }

    /** Các video có đoạn nhưng khác thông số với video của đoạn đầu (không ghép lossless được). */
    fun mergeMismatch(): Boolean {
        val used = segments.mapNotNull { sourceOf(it) }.distinctBy { it.id }
        if (used.size < 2) return false
        val a = used[0].info
        return used.drop(1).any { b ->
            b.info.videoCodec != a.videoCodec || b.info.width != a.width || b.info.height != a.height ||
                b.info.audioCodec != a.audioCodec || b.info.audioTracks != a.audioTracks
        }
    }

    /** Thời lượng thực tế của đoạn khi cắt lossless (bắt đầu từ keyframe <= start). */
    fun effectiveLengthUs(seg: Segment): Long {
        val kf = sourceOf(seg)?.keyframes ?: LongArray(0)
        return seg.endUs - keyframeIn(kf, seg.startUs)
    }

    /** Keyframe thực tế mà đoạn sẽ bắt đầu (<= start). */
    fun keyframeAtOrBefore(us: Long): Long = keyframeIn(keyframes, us)

    private fun keyframeIn(kf: LongArray, us: Long): Long {
        if (kf.isEmpty()) return us
        var lo = 0
        var hi = kf.size - 1
        var best = kf[0]
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (kf[mid] <= us) { best = kf[mid]; lo = mid + 1 } else hi = mid - 1
        }
        return best
    }
}

class EditorViewModel(app: Application) : AndroidViewModel(app) {

    private val manager = ExportManager(app)
    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()

    /** Vị trí kim phát (µs) trong video đang mở. Tách riêng để không vẽ lại cả màn hình. */
    private val _position = MutableStateFlow(0L)
    val position: StateFlow<Long> = _position.asStateFlow()

    val player: ExoPlayer = ExoPlayer.Builder(app).build().apply {
        addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _state.update { it.copy(playing = isPlaying) }
                if (isPlaying) startTicker()
            }
        })
    }

    /** File đang mở của từng video: sourceId -> (pfd, đường dẫn cho FFmpeg). */
    private val files = HashMap<Long, Pair<ParcelFileDescriptor, String>>()
    private val thumbJobs = HashMap<Long, Job>()
    private var tickerJob: Job? = null
    private var exportJob: Job? = null
    private var nextId = 1L
    private val undoStack = ArrayDeque<Pair<List<Segment>, Long?>>()
    private val redoStack = ArrayDeque<Pair<List<Segment>, Long?>>()
    private var lastScrubSeek = 0L

    // ------------------------------------------------------------------ video trong phiên

    /** Thêm một video vào phiên cắt (video đầu tiên cũng mở bằng hàm này). */
    fun addVideo(uri: Uri) {
        if (exportJob?.isActive == true) return
        _state.update { it.copy(loading = true, openError = false) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val (pfd, path) = manager.openSource(uri)
                    try {
                        val json = NativeCutter.probe(path) ?: error("probe")
                        val info = VideoInfo.parse(json)
                        val kf = if (info.hasVideo) NativeCutter.keyframes(path) ?: LongArray(0) else LongArray(0)
                        Triple(pfd to path, info, kf) to manager.displayName(uri)
                    } catch (e: Throwable) {
                        runCatching { pfd.close() }
                        throw e
                    }
                }
            }
            result.onSuccess { (data, name) ->
                val (file, info, kf) = data
                val src = Source(nextId++, uri, name, info, kf)
                files[src.id] = file
                val first = Segment(nextId++, src.id, 0, info.durationUs)
                _state.update {
                    it.copy(
                        sources = it.sources + src, loading = false,
                        segments = it.segments + first, selectedId = first.id,
                    )
                }
                switchSource(src.id)
                loadThumbnails(src)
            }.onFailure {
                _state.update { it.copy(loading = false, openError = it.sources.isEmpty()) }
            }
        }
    }

    /** Mở video khác trong phiên lên khung xem trước. */
    fun switchSource(id: Long) {
        val src = _state.value.sources.firstOrNull { it.id == id } ?: return
        if (_state.value.currentSourceId == id && player.currentMediaItem != null) return
        player.pause()
        player.setMediaItem(MediaItem.fromUri(src.uri))
        player.prepare()
        player.setSeekParameters(SeekParameters.EXACT)
        _position.value = 0
        _state.update { st ->
            val keepSel = st.segments.any { it.id == st.selectedId && it.sourceId == id }
            st.copy(
                currentSourceId = id,
                selectedId = if (keepSel) st.selectedId else st.segments.firstOrNull { it.sourceId == id }?.id,
            )
        }
    }

    /** Bỏ một video khỏi phiên, cùng các đoạn của nó. */
    fun removeSource(id: Long) {
        if (exportJob?.isActive == true) return
        thumbJobs.remove(id)?.cancel()
        files.remove(id)?.first?.let { runCatching { it.close() } }
        val st = _state.value
        val rest = st.sources.filter { it.id != id }
        _state.update {
            it.copy(
                sources = rest,
                segments = it.segments.filter { s -> s.sourceId != id },
                currentSourceId = if (it.currentSourceId == id) null else it.currentSourceId,
            )
        }
        undoStack.clear(); redoStack.clear()
        _state.update { it.copy(canUndo = false, canRedo = false) }
        if (st.currentSourceId == id) {
            player.stop()
            player.clearMediaItems()
            rest.firstOrNull()?.let { switchSource(it.id) }
        }
    }

    /** Xóa hết, bắt đầu phiên mới. */
    fun newSession() {
        if (exportJob?.isActive == true) return
        player.stop()
        player.clearMediaItems()
        thumbJobs.values.forEach { it.cancel() }
        thumbJobs.clear()
        files.values.forEach { runCatching { it.first.close() } }
        files.clear()
        undoStack.clear(); redoStack.clear()
        _position.value = 0
        _state.value = EditorState()
    }

    private fun loadThumbnails(src: Source) {
        thumbJobs[src.id] = viewModelScope.launch(Dispatchers.IO) {
            val durationUs = src.info.durationUs
            val count = (durationUs / 1_000_000L).toInt().coerceIn(12, 80)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(getApplication(), src.uri)
                val list = ArrayList<Thumb>()
                for (i in 0 until count) {
                    if (!isActive) break
                    val t = durationUs * i / count
                    val bmp: Bitmap? = runCatching {
                        retriever.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 192, 192)
                    }.getOrNull()
                    if (bmp != null) {
                        list.add(Thumb(t, bmp.asImageBitmap()))
                        if (i % 4 == 3 || i == count - 1) {
                            val snapshot = list.toList()
                            _state.update { st ->
                                st.copy(sources = st.sources.map { if (it.id == src.id) it.copy(thumbnails = snapshot) else it })
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { retriever.release() }
            }
        }
    }

    // ------------------------------------------------------------------ phát / tua

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = viewModelScope.launch {
            while (isActive && player.isPlaying) {
                _position.value = player.currentPosition * 1000
                delay(30)
            }
            _position.value = player.currentPosition * 1000
        }
    }

    fun togglePlay() {
        if (_state.value.info == null) return
        if (player.isPlaying) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.setSeekParameters(SeekParameters.EXACT)
            player.play()
        }
    }

    fun cycleSpeed() {
        val speeds = listOf(1f, 1.5f, 2f, 0.25f, 0.5f)
        val next = speeds[(speeds.indexOf(_state.value.speed) + 1) % speeds.size]
        player.playbackParameters = PlaybackParameters(next)
        _state.update { it.copy(speed = next) }
    }

    fun seekExact(us: Long) {
        val t = us.coerceIn(0, _state.value.durationUs)
        player.setSeekParameters(SeekParameters.EXACT)
        player.seekTo(t / 1000)
        _position.value = t
    }

    /** Khi đang vuốt timeline: tua nhanh theo keyframe, giới hạn số lần tua. */
    fun scrubTo(us: Long) {
        val t = us.coerceIn(0, _state.value.durationUs)
        _position.value = t
        if (player.isPlaying) player.pause()
        val now = System.currentTimeMillis()
        if (now - lastScrubSeek >= 40) {
            lastScrubSeek = now
            player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            player.seekTo(t / 1000)
        }
    }

    /** Thả tay: hiện đúng khung tại vị trí kim. */
    fun scrubEnd() {
        seekExact(_position.value)
    }

    fun stepFrame(forward: Boolean) {
        val info = _state.value.info ?: return
        player.pause()
        val p = _position.value
        seekExact(if (forward) p + info.frameUs else p - info.frameUs)
    }

    fun jumpKeyframe(forward: Boolean) {
        val kf = _state.value.keyframes
        if (kf.isEmpty()) return
        player.pause()
        val p = _position.value
        val target = if (forward) kf.firstOrNull { it > p + 1000 } else kf.lastOrNull { it < p - 1000 }
        if (target != null) seekExact(target)
    }

    fun goSegmentStart() { _state.value.selected?.let { seekExact(it.startUs) } }
    fun goSegmentEnd() { _state.value.selected?.let { seekExact(it.endUs) } }

    // ------------------------------------------------------------------ đoạn cắt

    private fun commit(segments: List<Segment>, selected: Long?) {
        val s = _state.value
        undoStack.addLast(s.segments to s.selectedId)
        if (undoStack.size > 100) undoStack.removeFirst()
        redoStack.clear()
        _state.update {
            it.copy(segments = segments, selectedId = selected, canUndo = true, canRedo = false)
        }
    }

    fun addSegment() {
        val s = _state.value
        val src = s.current ?: return
        val dur = s.durationUs
        if (dur <= 0) return
        val start = _position.value.coerceIn(0, dur)
        val end = (start + 5_000_000L).coerceAtMost(dur)
        if (end - start < 10_000) return
        val seg = Segment(nextId++, src.id, start, end)
        commit(s.segments + seg, seg.id)
    }

    fun setStart() {
        val s = _state.value
        val src = s.current ?: return
        val dur = s.durationUs
        if (dur <= 0) return
        val p = _position.value.coerceIn(0, dur)
        val sel = s.selected
        if (sel == null) {
            val seg = Segment(nextId++, src.id, p, (p + 5_000_000L).coerceAtMost(dur))
            if (seg.lengthUs >= 10_000) commit(s.segments + seg, seg.id)
            return
        }
        val end = if (p < sel.endUs - 10_000) sel.endUs else (p + 1_000_000L).coerceAtMost(dur)
        if (end - p < 10_000) return
        commit(s.segments.map { if (it.id == sel.id) it.copy(startUs = p, endUs = end) else it }, sel.id)
    }

    fun setEnd() {
        val s = _state.value
        val src = s.current ?: return
        val dur = s.durationUs
        if (dur <= 0) return
        val p = _position.value.coerceIn(0, dur)
        val sel = s.selected
        if (sel == null) {
            val start = (p - 5_000_000L).coerceAtLeast(0)
            if (p - start < 10_000) return
            val seg = Segment(nextId++, src.id, start, p)
            commit(s.segments + seg, seg.id)
            return
        }
        val start = if (p > sel.startUs + 10_000) sel.startUs else (p - 1_000_000L).coerceAtLeast(0)
        if (p - start < 10_000) return
        commit(s.segments.map { if (it.id == sel.id) it.copy(startUs = start, endUs = p) else it }, sel.id)
    }

    private var dragOrigin: Pair<List<Segment>, Long?>? = null
    private var handleDragIsStart = true
    private var handleDragId = -1L

    /** Kéo tay nắm đầu/cuối: cập nhật ngay, chỉ ghi vào lịch sử hoàn tác khi thả tay. */
    fun dragHandle(id: Long, isStart: Boolean, timeUs: Long) {
        val s = _state.value
        val dur = s.durationUs
        val seg = s.segments.firstOrNull { it.id == id } ?: return
        if (dragOrigin == null) dragOrigin = s.segments to s.selectedId
        val minLen = maxOf(10_000L, s.info?.frameUs ?: 0L)
        val t = timeUs.coerceIn(0, dur)
        val updated = if (isStart) seg.copy(startUs = t.coerceAtMost(seg.endUs - minLen))
        else seg.copy(endUs = t.coerceAtLeast(seg.startUs + minLen))
        _state.update { st -> st.copy(segments = st.segments.map { if (it.id == id) updated else it }) }
        // Cho xem khung tại tay nắm (tua nhanh, không dời kim)
        if (player.isPlaying) player.pause()
        val now = System.currentTimeMillis()
        if (now - lastScrubSeek >= 40) {
            lastScrubSeek = now
            player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            player.seekTo((if (isStart) updated.startUs else updated.endUs) / 1000)
        }
        handleDragIsStart = isStart
        handleDragId = id
    }

    fun endHandleDrag() {
        val origin = dragOrigin ?: return
        dragOrigin = null
        undoStack.addLast(origin)
        if (undoStack.size > 100) undoStack.removeFirst()
        redoStack.clear()
        _state.update { it.copy(canUndo = true, canRedo = false) }
        // Đưa kim tới tay nắm vừa thả để chỉnh tiếp từng khung nếu cần
        _state.value.segments.firstOrNull { it.id == handleDragId }?.let {
            seekExact(if (handleDragIsStart) it.startUs else it.endUs)
        }
    }

    /** Chọn một đoạn; nếu đoạn thuộc video khác thì mở video đó. */
    fun select(id: Long) {
        val seg = _state.value.segments.firstOrNull { it.id == id } ?: return
        if (seg.sourceId != _state.value.currentSourceId) {
            switchSource(seg.sourceId)
            _state.update { it.copy(selectedId = id) }
            seekExact(seg.startUs)
        } else {
            _state.update { it.copy(selectedId = id) }
        }
    }

    fun deleteSegment(id: Long) {
        val s = _state.value
        val rest = s.segments.filter { it.id != id }
        val nextSel = if (s.selectedId == id) {
            rest.lastOrNull { it.sourceId == s.currentSourceId }?.id
        } else s.selectedId
        commit(rest, nextSel)
    }

    fun deleteSelected() {
        _state.value.selected?.let { deleteSegment(it.id) }
    }

    fun moveSegment(id: Long, up: Boolean) {
        val list = _state.value.segments.toMutableList()
        val i = list.indexOfFirst { it.id == id }
        val j = if (up) i - 1 else i + 1
        if (i < 0 || j < 0 || j >= list.size) return
        val tmp = list[i]; list[i] = list[j]; list[j] = tmp
        commit(list, _state.value.selectedId)
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        val s = _state.value
        redoStack.addLast(s.segments to s.selectedId)
        _state.update {
            it.copy(segments = prev.first, selectedId = prev.second,
                canUndo = undoStack.isNotEmpty(), canRedo = true)
        }
    }

    fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        val s = _state.value
        undoStack.addLast(s.segments to s.selectedId)
        _state.update {
            it.copy(segments = next.first, selectedId = next.second,
                canUndo = true, canRedo = redoStack.isNotEmpty())
        }
    }

    // ------------------------------------------------------------------ xuất

    fun startExport(merge: Boolean, keepAudio: Boolean) {
        val s = _state.value
        val segs = s.segments
        if (segs.isEmpty() || exportJob?.isActive == true) return
        val srcs = segs.map { s.sourceOf(it) ?: return }
        val paths = segs.map { files[it.sourceId]?.second ?: return }
        player.pause()
        manager.cancelRequested = false

        val labels = segs.indices.map { segmentLetter(it) }
        val lengths = segs.map { s.effectiveLengthUs(it) }
        val items = labels.mapIndexed { i, l -> ExportItem(l, durationUs = lengths[i]) }
        _state.update { it.copy(export = ExportUi(merge = merge, items = items, mergeDurationUs = lengths.sum())) }
        val total = segs.sumOf { it.lengthUs }.coerceAtLeast(1)
        fun baseName(src: Source) = ExportManager.baseName(src.name)

        fun setItem(i: Int, f: (ExportItem) -> ExportItem) = _state.update { st ->
            val ex = st.export ?: return@update st
            st.copy(export = ex.copy(items = ex.items.mapIndexed { k, it -> if (k == i) f(it) else it }))
        }
        fun setExport(f: (ExportUi) -> ExportUi) = _state.update { st -> st.copy(export = st.export?.let(f)) }

        exportJob = viewModelScope.launch(Dispatchers.IO) {
            val outputs = ArrayList<Uri>()
            try {
                if (merge) {
                    setExport { it.copy(mergeStatus = ItemStatus.RUNNING) }
                    val before = LongArray(segs.size)
                    var acc = 0L
                    for (i in segs.indices) { before[i] = acc; acc += segs[i].lengthUs }
                    var lastSeg = -1
                    val out = manager.exportOne(
                        paths.toTypedArray(), srcs[0].info.format, srcs[0].name, "${baseName(srcs[0])}_ghep",
                        segs.map { it.startUs }.toLongArray(), segs.map { it.endUs }.toLongArray(), keepAudio,
                        onCutProgress = { seg, f ->
                            if (seg != lastSeg) {
                                for (k in 0 until seg) setItem(k) { it.copy(progress = 1f, status = ItemStatus.DONE) }
                                lastSeg = seg
                            }
                            setItem(seg) {
                                it.copy(progress = f, status = if (f >= 1f) ItemStatus.DONE else ItemStatus.RUNNING)
                            }
                            val overall = (before[seg] + segs[seg].lengthUs * f) / total.toFloat()
                            setExport { it.copy(mergeProgress = overall * 0.9f) }
                        },
                        onSaveProgress = { f ->
                            setExport { it.copy(mergeProgress = 0.9f + 0.1f * f, mergeStatus = ItemStatus.SAVING) }
                        },
                    )
                    outputs.add(out.uri)
                    for (k in segs.indices) setItem(k) { it.copy(progress = 1f, status = ItemStatus.DONE) }
                    setExport {
                        it.copy(mergeProgress = 1f, mergeStatus = ItemStatus.DONE,
                            mergeOutName = out.name, mergeOutDurationUs = out.durationUs)
                    }
                } else {
                    for (i in segs.indices) {
                        setItem(i) { it.copy(status = ItemStatus.RUNNING) }
                        try {
                            val out = manager.exportOne(
                                arrayOf(paths[i]), srcs[i].info.format, srcs[i].name, "${baseName(srcs[i])}_${labels[i]}",
                                longArrayOf(segs[i].startUs), longArrayOf(segs[i].endUs), keepAudio,
                                onCutProgress = { _, f -> setItem(i) { it.copy(progress = f * 0.9f) } },
                                onSaveProgress = { f ->
                                    setItem(i) { it.copy(progress = 0.9f + 0.1f * f, status = ItemStatus.SAVING) }
                                },
                            )
                            outputs.add(out.uri)
                            setItem(i) {
                                it.copy(progress = 1f, status = ItemStatus.DONE,
                                    outName = out.name, outDurationUs = out.durationUs)
                            }
                        } catch (e: ExportManager.CancelledException) {
                            throw e
                        } catch (e: Exception) {
                            setItem(i) { it.copy(status = ItemStatus.ERROR, message = e.message) }
                        }
                    }
                }
            } catch (e: ExportManager.CancelledException) {
                _state.update { st ->
                    val ex = st.export ?: return@update st
                    st.copy(export = ex.copy(
                        items = ex.items.map { if (it.status == ItemStatus.DONE) it else it.copy(status = ItemStatus.CANCELLED) },
                        mergeStatus = if (ex.merge) ItemStatus.CANCELLED else ex.mergeStatus,
                    ))
                }
            } catch (e: Exception) {
                setExport { it.copy(mergeStatus = ItemStatus.ERROR, mergeMessage = e.message) }
                _state.update { st ->
                    val ex = st.export ?: return@update st
                    st.copy(export = ex.copy(items = ex.items.map {
                        if (it.status == ItemStatus.DONE) it else it.copy(status = ItemStatus.ERROR, message = e.message)
                    }))
                }
            } finally {
                setExport { it.copy(finished = true, outputs = outputs) }
            }
        }
    }

    fun cancelExport() {
        manager.cancel()
    }

    fun dismissExport() {
        if (exportJob?.isActive == true) return
        _state.update { it.copy(export = null) }
    }

    override fun onCleared() {
        manager.cancel()
        player.release()
        files.values.forEach { runCatching { it.first.close() } }
    }
}
