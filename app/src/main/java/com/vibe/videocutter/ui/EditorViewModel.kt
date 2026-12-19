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

data class Segment(val id: Long, val startUs: Long, val endUs: Long) {
    val lengthUs: Long get() = endUs - startUs
}

data class Thumb(val timeUs: Long, val image: ImageBitmap)

enum class ItemStatus { WAITING, RUNNING, SAVING, DONE, ERROR, CANCELLED }

data class ExportItem(
    val label: String,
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
    val finished: Boolean = false,
    val outputs: List<Uri> = emptyList(),
)

data class EditorState(
    val uri: Uri? = null,
    val fileName: String = "",
    val info: VideoInfo? = null,
    val keyframes: LongArray = LongArray(0),
    val loading: Boolean = false,
    val openError: Boolean = false,
    val segments: List<Segment> = emptyList(),
    val selectedId: Long? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val thumbnails: List<Thumb> = emptyList(),
    val playing: Boolean = false,
    val speed: Float = 1f,
    val export: ExportUi? = null,
) {
    val durationUs: Long get() = info?.durationUs ?: 0L
    val selected: Segment? get() = segments.firstOrNull { it.id == selectedId }

    /** Keyframe thực tế mà đoạn sẽ bắt đầu (<= start). */
    fun keyframeAtOrBefore(us: Long): Long {
        if (keyframes.isEmpty()) return us
        var lo = 0
        var hi = keyframes.size - 1
        var best = keyframes[0]
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (keyframes[mid] <= us) { best = keyframes[mid]; lo = mid + 1 } else hi = mid - 1
        }
        return best
    }
}

class EditorViewModel(app: Application) : AndroidViewModel(app) {

    private val manager = ExportManager(app)
    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()

    /** Vị trí kim phát (µs). Tách riêng để không vẽ lại cả màn hình mỗi khung. */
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

    private var sourcePfd: ParcelFileDescriptor? = null
    private var sourcePath: String? = null
    private var tickerJob: Job? = null
    private var thumbJob: Job? = null
    private var exportJob: Job? = null
    private var nextId = 1L
    private val undoStack = ArrayDeque<Pair<List<Segment>, Long?>>()
    private val redoStack = ArrayDeque<Pair<List<Segment>, Long?>>()
    private var lastScrubSeek = 0L

    // ------------------------------------------------------------------ mở video

    fun open(uri: Uri) {
        player.stop()
        thumbJob?.cancel()
        _state.value = EditorState(uri = uri, loading = true)
        _position.value = 0
        undoStack.clear(); redoStack.clear()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    sourcePfd?.close()
                    val (pfd, path) = manager.openSource(uri)
                    sourcePfd = pfd
                    sourcePath = path
                    val json = NativeCutter.probe(path) ?: error("probe")
                    val info = VideoInfo.parse(json)
                    val kf = if (info.hasVideo) NativeCutter.keyframes(path) ?: LongArray(0) else LongArray(0)
                    Triple(info, kf, manager.displayName(uri))
                }
            }
            result.onSuccess { (info, kf, name) ->
                val first = Segment(nextId++, 0, info.durationUs)
                _state.update {
                    it.copy(
                        info = info, keyframes = kf, fileName = name, loading = false,
                        segments = listOf(first), selectedId = first.id,
                    )
                }
                player.setMediaItem(MediaItem.fromUri(uri))
                player.prepare()
                player.setSeekParameters(SeekParameters.EXACT)
                loadThumbnails(uri, info.durationUs)
            }.onFailure {
                _state.update { it.copy(loading = false, openError = true, info = null) }
            }
        }
    }

    private fun loadThumbnails(uri: Uri, durationUs: Long) {
        thumbJob = viewModelScope.launch(Dispatchers.IO) {
            val count = (durationUs / 1_000_000L).toInt().coerceIn(12, 80)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(getApplication(), uri)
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
                            _state.update { it.copy(thumbnails = snapshot) }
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
        val dur = s.durationUs
        if (dur <= 0) return
        val start = _position.value.coerceIn(0, dur)
        val end = (start + 5_000_000L).coerceAtMost(dur)
        if (end - start < 10_000) return
        val seg = Segment(nextId++, start, end)
        commit(s.segments + seg, seg.id)
    }

    fun setStart() {
        val s = _state.value
        val dur = s.durationUs
        if (dur <= 0) return
        val p = _position.value.coerceIn(0, dur)
        val sel = s.selected
        if (sel == null) {
            val seg = Segment(nextId++, p, (p + 5_000_000L).coerceAtMost(dur))
            commit(s.segments + seg, seg.id)
            return
        }
        val end = if (p < sel.endUs - 10_000) sel.endUs else (p + 1_000_000L).coerceAtMost(dur)
        if (end - p < 10_000) return
        commit(s.segments.map { if (it.id == sel.id) it.copy(startUs = p, endUs = end) else it }, sel.id)
    }

    fun setEnd() {
        val s = _state.value
        val dur = s.durationUs
        if (dur <= 0) return
        val p = _position.value.coerceIn(0, dur)
        val sel = s.selected
        if (sel == null) {
            val start = (p - 5_000_000L).coerceAtLeast(0)
            if (p - start < 10_000) return
            val seg = Segment(nextId++, start, p)
            commit(s.segments + seg, seg.id)
            return
        }
        val start = if (p > sel.startUs + 10_000) sel.startUs else (p - 1_000_000L).coerceAtLeast(0)
        if (p - start < 10_000) return
        commit(s.segments.map { if (it.id == sel.id) it.copy(startUs = start, endUs = p) else it }, sel.id)
    }

    private var dragOrigin: Pair<List<Segment>, Long?>? = null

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

    private var handleDragIsStart = true
    private var handleDragId = -1L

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

    fun select(id: Long) {
        _state.update { it.copy(selectedId = id) }
    }

    fun deleteSegment(id: Long) {
        val s = _state.value
        val rest = s.segments.filter { it.id != id }
        commit(rest, if (s.selectedId == id) rest.lastOrNull()?.id else s.selectedId)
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

    fun startExport(merge: Boolean, keepAudio: Boolean, labelOf: (Int) -> String) {
        val s = _state.value
        val info = s.info ?: return
        val path = sourcePath ?: return
        val segs = s.segments
        if (segs.isEmpty() || exportJob?.isActive == true) return
        player.pause()
        manager.cancelRequested = false

        val items = segs.indices.map { ExportItem(labelOf(it)) }
        _state.update { it.copy(export = ExportUi(merge = merge, items = items)) }
        val base = s.fileName.substringBeforeLast('.').ifBlank { "video" }
        val total = segs.sumOf { it.lengthUs }.coerceAtLeast(1)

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
                    val uri = manager.exportOne(
                        path, info.format, s.fileName, "${base}_ghep",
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
                    outputs.add(uri)
                    for (k in segs.indices) setItem(k) { it.copy(progress = 1f, status = ItemStatus.DONE) }
                    setExport { it.copy(mergeProgress = 1f, mergeStatus = ItemStatus.DONE) }
                } else {
                    for (i in segs.indices) {
                        setItem(i) { it.copy(status = ItemStatus.RUNNING) }
                        try {
                            val uri = manager.exportOne(
                                path, info.format, s.fileName, "${base}_${labelOf(i)}",
                                longArrayOf(segs[i].startUs), longArrayOf(segs[i].endUs), keepAudio,
                                onCutProgress = { _, f -> setItem(i) { it.copy(progress = f * 0.9f) } },
                                onSaveProgress = { f ->
                                    setItem(i) { it.copy(progress = 0.9f + 0.1f * f, status = ItemStatus.SAVING) }
                                },
                            )
                            outputs.add(uri)
                            setItem(i) { it.copy(progress = 1f, status = ItemStatus.DONE) }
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
        runCatching { sourcePfd?.close() }
    }
}
