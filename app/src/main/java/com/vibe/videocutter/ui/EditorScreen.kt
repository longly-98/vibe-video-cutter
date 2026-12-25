package com.vibe.videocutter.ui

import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AddBox
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FirstPage
import androidx.compose.material.icons.automirrored.filled.LastPage
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.vibe.videocutter.R

fun formatTime(us: Long): String {
    val t = if (us < 0) 0 else us
    val cs = (t / 10_000) % 100
    val s = (t / 1_000_000) % 60
    val m = (t / 60_000_000) % 60
    val h = t / 3_600_000_000
    return if (h > 0) "%d:%02d:%02d.%02d".format(h, m, s, cs) else "%02d:%02d.%02d".format(m, s, cs)
}

@Composable
fun EditorScreen(vm: EditorViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val position by vm.position.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showOpenMenu by remember { mutableStateOf(false) }
    var showSegments by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var pxPerSec by remember { mutableFloatStateOf(0f) }
    var timelineWidthPx by remember { mutableFloatStateOf(1f) }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.addVideo(uri)
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.addVideo(uri)
    }

    // Mức zoom nhỏ nhất: cả video vừa khung timeline.
    val minPps = if (state.durationUs > 0) timelineWidthPx / (state.durationUs / 1_000_000f) else 1f
    val maxPps = ((state.info?.fps ?: 30.0).toFloat().coerceAtLeast(1f)) * 40f * LocalDensity.current.density
    LaunchedEffect(state.currentSourceId, state.info, timelineWidthPx) {
        if (state.info != null) pxPerSec = minPps.coerceAtMost(maxPps)
    }
    fun zoomBy(f: Float) {
        pxPerSec = (pxPerSec * f).coerceIn(minOf(minPps, maxPps), maxPps)
    }

    // Giữ màn hình sáng khi đang xuất
    val exporting = state.export?.let { !it.finished } == true
    val activity = context as? android.app.Activity
    DisposableEffect(exporting) {
        if (exporting) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .safeDrawingPadding()
    ) {
        // ---------------- thanh trên
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { showSegments = true }, enabled = state.info != null) {
                Icon(Icons.Default.Menu, stringResource(R.string.segments), tint = Color.White)
            }
            Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                BigButton(stringResource(R.string.add), Icons.Default.AddBox) { showOpenMenu = true }
                DropdownMenu(expanded = showOpenMenu, onDismissRequest = { showOpenMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.open_gallery)) },
                        leadingIcon = { Icon(Icons.Default.VideoLibrary, null) },
                        onClick = {
                            showOpenMenu = false
                            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.open_files)) },
                        leadingIcon = { Icon(Icons.Default.Folder, null) },
                        onClick = {
                            showOpenMenu = false
                            pickFile.launch(arrayOf("video/*"))
                        },
                    )
                    if (state.sources.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.new_session)) },
                            leadingIcon = { Icon(Icons.Default.DeleteSweep, null) },
                            onClick = {
                                showOpenMenu = false
                                vm.newSession()
                            },
                        )
                    }
                }
            }
            Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                BigButton(stringResource(R.string.cut), Icons.Default.ContentCut, enabled = state.info != null) {
                    showExport = true
                }
            }
            IconButton(onClick = { showSettings = true }) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.settings), tint = Color.White)
            }
        }

        // ---------------- các video trong phiên
        if (state.sources.isNotEmpty()) {
            SourceChips(
                state = state,
                onSelect = vm::switchSource,
                onRemove = vm::removeSource,
                onAdd = { showOpenMenu = true },
            )
        }

        // ---------------- xem trước
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            when {
                state.loading && state.info == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.loading), color = Color.White)
                }
                state.info == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        stringResource(if (state.openError) R.string.open_failed else R.string.empty_hint),
                        color = Color.White, textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = {
                        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                    }) { Text(stringResource(R.string.open_gallery)) }
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { pickFile.launch(arrayOf("video/*")) }) { Text(stringResource(R.string.open_files)) }
                }
                else -> AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            setShutterBackgroundColor(android.graphics.Color.BLACK)
                            player = vm.player
                        }
                    },
                    modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                        detectTapGestures { vm.togglePlay() }
                    },
                )
            }
        }

        if (state.info != null) {
            val sel = state.selected
            // ---------------- thời gian + điều khiển
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(horizontalAlignment = Alignment.Start) {
                    Text(formatTime(position), color = Color.White, fontSize = 15.sp)
                    TimeBox(formatTime(sel?.startUs ?: 0))
                }
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    CtrlButton(
                        if (pxPerSec > minPps * 1.5f) Icons.Default.ZoomOut else Icons.Default.ZoomIn,
                        stringResource(R.string.zoom),
                        onClick = { if (pxPerSec > minPps * 1.5f) pxPerSec = minPps else zoomBy(20f) },
                    )
                    CtrlButton(Icons.Default.FirstPage, stringResource(R.string.go_segment_start), onClick = vm::goSegmentStart)
                    CtrlButton(Icons.Default.SkipPrevious, stringResource(R.string.prev_frame),
                        onClick = { vm.stepFrame(false) }, onLongClick = { vm.jumpKeyframe(false) })
                    CtrlButton(
                        if (state.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        stringResource(if (state.playing) R.string.pause else R.string.play),
                        onClick = vm::togglePlay, big = true,
                    )
                    CtrlButton(Icons.Default.SkipNext, stringResource(R.string.next_frame),
                        onClick = { vm.stepFrame(true) }, onLongClick = { vm.jumpKeyframe(true) })
                    CtrlButton(Icons.AutoMirrored.Filled.LastPage, stringResource(R.string.go_segment_end), onClick = vm::goSegmentEnd)
                    Text(
                        text = (if (state.speed % 1f == 0f) state.speed.toInt().toString() else state.speed.toString()) + "x",
                        color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(4.dp).pointerInput(Unit) { detectTapGestures { vm.cycleSpeed() } },
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(formatTime(state.durationUs), color = Color.White, fontSize = 15.sp)
                    TimeBox(formatTime(sel?.lengthUs ?: 0))
                }
            }
            if (sel != null) {
                val k = state.keyframeAtOrBefore(sel.startUs)
                if (k < sel.startUs - 1000) {
                    Text(
                        stringResource(R.string.cut_from, formatTime(k)),
                        color = Color(0xFF90CAF9), fontSize = 12.sp,
                        modifier = Modifier.padding(start = 10.dp),
                    )
                }
            }

            // ---------------- thanh tổng quan: xanh = giữ, đỏ = bỏ
            OverviewBar(state, position) { vm.seekExact(it) }

            // ---------------- timeline
            BoxWithConstraints(Modifier.fillMaxWidth().height(150.dp)) {
                val wPx = with(LocalDensity.current) { maxWidth.toPx() }
                LaunchedEffect(wPx) { timelineWidthPx = wPx }
                if (pxPerSec > 0f) {
                    Timeline(
                        durationUs = state.durationUs,
                        positionUs = position,
                        pxPerSec = pxPerSec,
                        thumbnails = state.thumbnails,
                        segments = state.currentSegments,
                        labelOf = state::labelOf,
                        selectedId = state.selectedId,
                        keyframes = state.keyframes,
                        onScrub = vm::scrubTo,
                        onScrubEnd = vm::scrubEnd,
                        onZoom = ::zoomBy,
                        onTapSegment = vm::select,
                        onHandleDrag = vm::dragHandle,
                        onHandleEnd = vm::endHandleDrag,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // ---------------- thanh dưới
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            val on = state.info != null
            BottomItem(Icons.Default.AddBox, stringResource(R.string.add_segment), on, vm::addSegment)
            BottomItem(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.undo), on && state.canUndo, vm::undo)
            BottomItem(Icons.AutoMirrored.Filled.Redo, stringResource(R.string.redo), on && state.canRedo, vm::redo)
            BottomItem(Icons.Default.FirstPage, stringResource(R.string.set_start), on, vm::setStart)
            BottomItem(Icons.AutoMirrored.Filled.LastPage, stringResource(R.string.set_end), on, vm::setEnd)
            val sel = state.selected
            BottomLetter(sel?.let { state.labelOf(it) } ?: "–", stringResource(R.string.segments), on) { showSegments = true }
            BottomItem(Icons.Default.Delete, stringResource(R.string.delete_segment), on && sel != null, vm::deleteSelected)
        }
    }

    if (showSegments) SegmentsDialog(state, vm) { showSegments = false }
    if (showSettings) SettingsDialog { showSettings = false }
    if (showExport || state.export != null) {
        ExportDialog(
            state = state,
            onStart = { merge, audio -> vm.startExport(merge, audio) },
            onCancel = vm::cancelExport,
            onClose = {
                showExport = false
                vm.dismissExport()
            },
            onOpen = { uri -> openUri(context, uri) },
            onShare = { uri -> shareUri(context, uri) },
        )
    }
}

private fun openUri(context: android.content.Context, uri: Uri) {
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(i) }
}

private fun shareUri(context: android.content.Context, uri: Uri) {
    val i = Intent(Intent.ACTION_SEND).setType("video/*").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(Intent.createChooser(i, null)) }
}

@Composable
private fun BigButton(text: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(6.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
    ) {
        Text(text, fontSize = 22.sp, letterSpacing = 2.sp)
        Spacer(Modifier.width(8.dp))
        Icon(icon, null, Modifier.size(28.dp))
    }
}

@Composable
private fun TimeBox(text: String) {
    Text(
        text, color = Color.White, fontSize = 14.sp,
        modifier = Modifier
            .padding(top = 2.dp)
            .border(1.dp, Color.Gray, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CtrlButton(
    icon: ImageVector,
    desc: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    big: Boolean = false,
) {
    Box(
        Modifier
            .size(if (big) 48.dp else 40.dp)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onClickLabel = desc),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, tint = Color.White, modifier = Modifier.size(if (big) 40.dp else 30.dp))
    }
}

@Composable
private fun BottomItem(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    val c = if (enabled) Color.White else Color.Gray
    Column(
        Modifier.width(52.dp).pointerInput(enabled) { if (enabled) detectTapGestures { onClick() } },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, tint = c, modifier = Modifier.size(28.dp))
        Text(label, color = c, fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 2, lineHeight = 12.sp)
    }
}

@Composable
private fun BottomLetter(letter: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.width(52.dp).pointerInput(enabled) { if (enabled) detectTapGestures { onClick() } },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(28.dp).background(SegmentColor, RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center,
        ) { Text(letter, color = Color.Black, fontSize = 15.sp) }
        Text(label, color = if (enabled) Color.White else Color.Gray, fontSize = 11.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun OverviewBar(state: EditorState, position: Long, onSeek: (Long) -> Unit) {
    val dur = state.durationUs.coerceAtLeast(1)
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(14.dp)
            .padding(vertical = 4.dp)
            .pointerInput(dur) {
                detectTapGestures { o -> onSeek((o.x / size.width * dur).toLong()) }
            }
    ) {
        val w = size.width
        val h = size.height
        drawRect(DropColor.copy(alpha = 0.7f), Offset.Zero, Size(w, h))
        for (s in state.currentSegments) {
            val x0 = s.startUs.toFloat() / dur * w
            val x1 = s.endUs.toFloat() / dur * w
            drawRect(KeepColor, Offset(x0, 0f), Size((x1 - x0).coerceAtLeast(2f), h))
        }
        val px = position.toFloat() / dur * w
        drawRect(Color.White, Offset(px - 1.5f, 0f), Size(3f, h))
    }
}

@Composable
private fun SourceChips(
    state: EditorState,
    onSelect: (Long) -> Unit,
    onRemove: (Long) -> Unit,
    onAdd: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        state.sources.forEachIndexed { i, src ->
            val cur = src.id == state.currentSourceId
            val count = state.segments.count { it.sourceId == src.id }
            Row(
                Modifier
                    .padding(end = 6.dp)
                    .background(if (cur) SegmentColor else Color(0xFF2A2A2A), RoundedCornerShape(16.dp))
                    .pointerInput(src.id) { detectTapGestures { onSelect(src.id) } }
                    .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${i + 1}. ${src.name.take(18)} ($count)",
                    color = if (cur) Color.Black else Color.White, fontSize = 13.sp, maxLines = 1,
                )
                Box(
                    Modifier.size(28.dp).pointerInput(src.id) { detectTapGestures { onRemove(src.id) } },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Close, stringResource(R.string.remove_video),
                        tint = if (cur) Color.Black else Color.LightGray, modifier = Modifier.size(16.dp))
                }
            }
        }
        Row(
            Modifier
                .background(Color(0xFF2A2A2A), RoundedCornerShape(16.dp))
                .pointerInput(Unit) { detectTapGestures { onAdd() } }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Add, null, tint = Color.White, modifier = Modifier.size(16.dp))
            Text(stringResource(R.string.add_video), color = Color.White, fontSize = 13.sp)
        }
        if (state.loading) {
            Spacer(Modifier.width(8.dp))
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
    }
}
