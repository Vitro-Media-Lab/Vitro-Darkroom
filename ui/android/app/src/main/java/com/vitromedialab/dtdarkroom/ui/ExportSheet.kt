package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.AppInfo
import com.vitromedialab.dtdarkroom.engine.ExportCaps
import com.vitromedialab.dtdarkroom.engine.ExportFormat
import com.vitromedialab.dtdarkroom.engine.ExportOptions
import com.vitromedialab.dtdarkroom.session.ExportState
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlin.math.roundToInt

/**
 * Export options: format, long edge (2048 / 4096 default / full), JPEG quality, destination.
 * Full size (or any export on an engine without dte_export2, which is always full size) asks
 * once more because it may run out of memory on 4 GB phones; it never blocks.
 * [onExport] gets the options and true for Pictures/<app>, false for "save as".
 * The options scroll, so the sheet works in landscape and split screen; the buttons stay put.
 */
@Composable
fun ExportSheet(caps: ExportCaps, onDismiss: () -> Unit, onExport: (ExportOptions, Boolean) -> Unit) {
    var tiff by rememberSaveable { mutableStateOf(false) }
    var edge by rememberSaveable { mutableIntStateOf(4096) }
    var quality by rememberSaveable { mutableFloatStateOf(95f) }
    var toPictures by rememberSaveable { mutableStateOf(true) }
    var warnFull by remember { mutableStateOf(false) }
    val full = edge == 0 || !caps.scaled

    fun go() = onExport(ExportOptions(
        format = if (tiff) ExportFormat.TIFF16 else ExportFormat.JPEG,
        quality = quality.roundToInt(),
        maxLongEdge = edge,
        // scaled exports process at output size (low memory); full size is 1:1 anyway
        highQualityResampling = edge == 0,
    ), toPictures)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Dt.panelRaised,
        title = { Text("export", color = Dt.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ExLabel("format")
                Row { ExChip("JPEG", !tiff) { tiff = false }; ExChip("TIFF 16-bit", tiff) { tiff = true } }
                ExLabel("long edge")
                Row {
                    ExChip("2048", edge == 2048) { edge = 2048 }
                    ExChip("4096", edge == 4096) { edge = 4096 }
                    ExChip("full", edge == 0) { edge = 0 }
                }
                if (!caps.scaled) Text("This engine build (dte v1) always exports full size.",
                    color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                if (!tiff) {
                    ExLabel("JPEG quality ${quality.roundToInt()}")
                    Slider(quality, { quality = it.roundToInt().toFloat() }, valueRange = 50f..100f,
                        colors = SliderDefaults.colors(thumbColor = Dt.text, activeTrackColor = Dt.on, inactiveTrackColor = Dt.track))
                }
                ExLabel("save to")
                Row { ExChip(AppInfo.EXPORT_PATH, toPictures) { toPictures = true }; ExChip("choose…", !toPictures) { toPictures = false } }
                Text("Keeps running in the background; progress shows in the notification.",
                    color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
            }
        },
        confirmButton = { TextButton({ if (full) warnFull = true else go() }) { Text("export", color = Dt.text) } },
        dismissButton = { TextButton(onDismiss) { Text("cancel", color = Dt.textDim) } },
    )
    if (warnFull) AlertDialog(
        onDismissRequest = { warnFull = false },
        containerColor = Dt.panelRaised,
        title = { Text("Full size export", color = Dt.text) },
        text = { Text("Exporting at full size may run out of memory on 4 GB phones and close the app. Export anyway?",
            color = Dt.textDim) },
        confirmButton = { TextButton({ warnFull = false; go() }) { Text("export full size", color = Dt.text) } },
        dismissButton = { TextButton({ warnFull = false }) { Text("back", color = Dt.textDim) } },
    )
}

/** In-app export progress under the top bar while an export runs. */
@Composable
fun ExportBar(state: ExportState, onCancel: () -> Unit) {
    val s = state as? ExportState.Running ?: return
    Row(Modifier.fillMaxWidth().background(Dt.panel).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text((if (s.cancelling) "cancelling " else "exporting ") + s.name +
                (if (s.progress >= 0) "  ${(s.progress * 100).roundToInt()}%" else ""),
                color = Dt.textDim, fontSize = 12.sp, maxLines = 1)
            val m = Modifier.fillMaxWidth().padding(top = 4.dp)
            if (s.progress >= 0) LinearProgressIndicator(progress = { s.progress }, modifier = m, color = Dt.on, trackColor = Dt.track)
            else LinearProgressIndicator(modifier = m, color = Dt.on, trackColor = Dt.track)
        }
        if (s.canCancel && !s.cancelling) Text("stop", color = Dt.text, fontSize = 13.sp,
            modifier = Modifier.clickable(onClick = onCancel).padding(horizontal = 10.dp, vertical = 8.dp))
    }
}

@Composable
private fun ExLabel(t: String) = Text(t, color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))

@Composable
private fun ExChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(label, color = if (selected) Dt.text else Dt.textDim, fontSize = 13.sp,
        modifier = Modifier.padding(end = 6.dp).clip(RoundedCornerShape(6.dp))
            .background(if (selected) Dt.fillActive else Dt.fill)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 7.dp))
}
