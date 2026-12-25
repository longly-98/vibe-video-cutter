package com.vibe.videocutter.ui

import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.os.LocaleListCompat
import com.vibe.videocutter.R

@Composable
fun SegmentsDialog(state: EditorState, vm: EditorViewModel, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.segments_title)) },
        text = {
            if (state.segments.isEmpty()) {
                Text(stringResource(R.string.no_segments))
            } else {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    itemsIndexed(state.segments, key = { _, s -> s.id }) { i, s ->
                        val sel = s.id == state.selectedId
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { vm.select(s.id); vm.seekExact(s.startUs) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.segment_label, segmentLetter(i)),
                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                    color = if (sel) MaterialTheme.colorScheme.primary else Color.Unspecified,
                                )
                                Text(
                                    stringResource(R.string.segment_range, formatTime(s.startUs), formatTime(s.endUs), formatTime(s.lengthUs)),
                                    fontSize = 12.sp,
                                )
                                if (state.sources.size > 1) {
                                    val idx = state.sources.indexOfFirst { it.id == s.sourceId }
                                    Text(
                                        "${idx + 1}. ${state.sourceOf(s)?.name ?: ""}",
                                        fontSize = 12.sp, color = Color.Gray, maxLines = 1,
                                    )
                                }
                            }
                            IconButton(onClick = { vm.moveSegment(s.id, true) }, enabled = i > 0) {
                                Icon(Icons.Default.ArrowUpward, stringResource(R.string.move_up))
                            }
                            IconButton(onClick = { vm.moveSegment(s.id, false) }, enabled = i < state.segments.size - 1) {
                                Icon(Icons.Default.ArrowDownward, stringResource(R.string.move_down))
                            }
                            IconButton(onClick = { vm.deleteSegment(s.id) }) {
                                Icon(Icons.Default.Delete, stringResource(R.string.delete))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
fun ExportDialog(
    state: EditorState,
    onStart: (merge: Boolean, keepAudio: Boolean) -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    onOpen: (Uri) -> Unit,
    onShare: (Uri) -> Unit,
) {
    val ex = state.export
    var merge by remember { mutableStateOf(state.segments.size > 1) }
    var keepAudio by remember { mutableStateOf(true) }
    val running = ex != null && !ex.finished

    AlertDialog(
        onDismissRequest = { if (!running) onClose() },
        title = { Text(stringResource(R.string.export_title)) },
        text = {
            Column {
                if (ex == null) {
                    if (state.segments.isEmpty()) {
                        Text(stringResource(R.string.export_need_segment))
                    } else {
                        OptionRow(merge, stringResource(R.string.export_merge)) { merge = true }
                        OptionRow(!merge, stringResource(R.string.export_separate)) { merge = false }
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { keepAudio = !keepAudio }) {
                            Checkbox(checked = keepAudio, onCheckedChange = { keepAudio = it })
                            Text(stringResource(R.string.export_keep_audio))
                        }
                        Spacer(Modifier.width(4.dp))
                        if (merge && state.mergeMismatch()) {
                            Text(stringResource(R.string.merge_mismatch), fontSize = 13.sp, color = DropColor,
                                modifier = Modifier.padding(bottom = 6.dp))
                        }
                        Text(stringResource(R.string.export_note), fontSize = 12.sp)
                    }
                } else {
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        itemsIndexed(ex.items) { _, item ->
                            ProgressRow(
                                stringResource(R.string.segment_label, item.label), item.progress, item.status, item.message,
                                durationUs = item.durationUs, outName = item.outName, outDurationUs = item.outDurationUs,
                            )
                        }
                        if (ex.merge) {
                            item {
                                ProgressRow(
                                    stringResource(R.string.export_merge_progress), ex.mergeProgress, ex.mergeStatus, ex.mergeMessage,
                                    bold = true, durationUs = ex.mergeDurationUs,
                                    outName = ex.mergeOutName, outDurationUs = ex.mergeOutDurationUs,
                                )
                            }
                        }
                    }
                    if (ex.finished && ex.outputs.isNotEmpty()) {
                        Text(stringResource(R.string.export_done), color = KeepColor, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            when {
                ex == null -> TextButton(
                    onClick = { onStart(merge, keepAudio) },
                    enabled = state.segments.isNotEmpty(),
                ) { Text(stringResource(R.string.export_start)) }
                running -> TextButton(onClick = onCancel) { Text(stringResource(R.string.export_cancel)) }
                else -> Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val last = ex.outputs.lastOrNull()
                    if (last != null) {
                        TextButton(onClick = { onShare(last) }) { Text(stringResource(R.string.export_share)) }
                        TextButton(onClick = { onOpen(last) }) { Text(stringResource(R.string.export_open)) }
                    }
                    TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
                }
            }
        },
        dismissButton = {
            if (ex == null) TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
private fun OptionRow(selected: Boolean, label: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label)
    }
}

@Composable
private fun ProgressRow(
    label: String,
    progress: Float,
    status: ItemStatus,
    message: String?,
    bold: Boolean = false,
    durationUs: Long = 0,
    outName: String? = null,
    outDurationUs: Long? = null,
) {
    val pct = (progress * 100).toInt().coerceIn(0, 100)
    val statusText = when (status) {
        ItemStatus.WAITING -> stringResource(R.string.status_waiting)
        ItemStatus.RUNNING -> stringResource(R.string.status_running, pct)
        ItemStatus.SAVING -> stringResource(R.string.status_saving, pct)
        ItemStatus.DONE -> stringResource(R.string.status_done)
        ItemStatus.ERROR -> stringResource(R.string.status_error, message ?: "")
        ItemStatus.CANCELLED -> stringResource(R.string.status_cancelled)
    }
    val color = when (status) {
        ItemStatus.DONE -> KeepColor
        ItemStatus.ERROR -> DropColor
        else -> Color.Unspecified
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(label, Modifier.weight(1f), fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)
            Text(statusText, color = color, fontSize = 13.sp)
        }
        Text(stringResource(R.string.duration_line, formatTime(durationUs)), fontSize = 12.sp, color = Color.Gray)
        LinearProgressIndicator(
            progress = { if (status == ItemStatus.DONE) 1f else progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        if (outName != null && outDurationUs != null) {
            Text(
                stringResource(R.string.output_line, outName, formatTime(outDurationUs)),
                fontSize = 12.sp, color = KeepColor, modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
fun SettingsDialog(onDismiss: () -> Unit) {
    val current = AppCompatDelegate.getApplicationLocales().toLanguageTags().ifBlank { "vi" }
    val context = LocalContext.current
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings)) },
        text = {
            Column {
                Text(stringResource(R.string.settings_language), fontWeight = FontWeight.Bold)
                for ((tag, label) in listOf("vi" to R.string.lang_vi, "en" to R.string.lang_en)) {
                    OptionRow(current.startsWith(tag), stringResource(label)) {
                        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.settings_about), fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
                Text(stringResource(R.string.about_text, version), fontSize = 13.sp)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}
