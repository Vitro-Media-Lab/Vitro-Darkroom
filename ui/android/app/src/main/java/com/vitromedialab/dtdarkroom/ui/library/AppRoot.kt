package com.vitromedialab.dtdarkroom.ui.library

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vitromedialab.dtdarkroom.engine.LibraryEngine
import com.vitromedialab.dtdarkroom.engine.LibraryNative
import com.vitromedialab.dtdarkroom.session.EngineHolder
import com.vitromedialab.dtdarkroom.ui.DarkroomScreen
import com.vitromedialab.dtdarkroom.ui.DarkroomViewModel
import com.vitromedialab.dtdarkroom.ui.theme.Dt

/**
 * Entries the darkroom's top-bar menu shows ahead of its own: back to the library, copy / paste
 * edits, duplicates. Provided by [AppRoot]; empty when the library is not available.
 */
val LocalDarkroomMenu = compositionLocalOf<List<Pair<String, () -> Unit>>> { emptyList() }

/**
 * The app's navigation: the library is home; the loupe and the darkroom open from it, and back
 * returns to the grid at the same place. Dialogs and the progress of library jobs show over
 * every screen.
 */
@Composable
fun AppRoot(dvm: DarkroomViewModel, lvm: LibraryViewModel) {
    val lib by lvm.ui.collectAsStateWithLifecycle()
    val dark by dvm.ui.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    LaunchedEffect(lvm) {
        lvm.events.collect { e ->
            when (e) {
                is LibEvent.OpenDarkroom -> dvm.openUri(e.uri)
                LibEvent.CloseDarkroomImage -> dvm.closeImage()
            }
        }
    }
    LaunchedEffect(lib.message) { lib.message?.let { Toast.makeText(ctx, it, if (it.length > 60) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show(); lvm.consumeMessage() } }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(lvm::openPhoto) }

    val export by com.vitromedialab.dtdarkroom.session.ExportManager.state.collectAsStateWithLifecycle()
    AppFrame(lvm, lib, export, onOpenPhoto = { pickPhoto.launch(arrayOf("image/*")) },
        onDarkroom = { if (dark.image == null) dvm.restoreLast(); lvm.showDarkroom() }) {
        // registered before DarkroomScreen's own handlers, so those (history, diagnostics) win
        BackHandler { lvm.backFromDarkroom() }
        CompositionLocalProvider(LocalDarkroomMenu provides darkroomMenu(lvm, lib)) { DarkroomScreen(dvm) }
    }
}

/**
 * The app's frame, from plain state (so it can be rendered in previews): the screen, and under it
 * the export bar while an export runs. The bar is docked below the library screens, which get that
 * much shorter: it never lies over a screen's own controls (ratings, selection actions). The
 * darkroom has its own bar.
 */
@Composable
internal fun AppFrame(lvm: LibraryViewModel, lib: LibraryUi, export: com.vitromedialab.dtdarkroom.session.ExportState,
                      onOpenPhoto: () -> Unit, onDarkroom: () -> Unit, darkroom: @Composable () -> Unit) {
    val dock = lib.screen != Screen.DARKROOM && export is com.vitromedialab.dtdarkroom.session.ExportState.Running
    Box(Modifier.fillMaxSize().background(Dt.surround)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()
                .then(if (dock) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier)) {
                when (lib.screen) {
                    Screen.DARKROOM -> darkroom()
                    Screen.LOUPE -> LoupeScreen(lvm, lib)
                    // the darkroom button is always there: with no photo open it brings back the last one
                    Screen.LIBRARY -> LibraryScreen(lvm, lib, onOpenPhoto = onOpenPhoto, onDarkroom = onDarkroom)
                }
            }
            if (dock) Box(Modifier.fillMaxWidth().background(Dt.panel).navigationBarsPadding()) {
                com.vitromedialab.dtdarkroom.ui.ExportBar(export, onCancel = { com.vitromedialab.dtdarkroom.session.ExportManager.cancel() })
            }
        }
        lib.job?.let { JobBar(it, lvm, Modifier.align(Alignment.BottomCenter)) }
        LibraryDialogs(lvm, lib)
    }
}

private fun darkroomMenu(lvm: LibraryViewModel, lib: LibraryUi): List<Pair<String, () -> Unit>> {
    val out = ArrayList<Pair<String, () -> Unit>>()
    out += "‹ library" to { lvm.backFromDarkroom() }
    if (lib.status != LibStatus.READY) return out
    if (LibraryEngine.has(LibraryNative.CAP_PASTE)) {
        out += "copy edits" to { lvm.darkroomCopy(false) }
        out += "selective copy…" to { lvm.darkroomCopy(true) }
        lib.clipboard?.let { c ->
            out += "paste edits (${c.name})" to { lvm.darkroomPaste(false) }
            out += "paste edits (overwrite)" to { lvm.darkroomPaste(true) }
        }
    }
    if (LibraryEngine.has(LibraryNative.CAP_DUPLICATE)) {
        out += "duplicate" to { lvm.darkroomDuplicate(false) }
        out += "duplicate (virgin)" to { lvm.darkroomDuplicate(true) }
    }
    return out
}

@Composable
private fun JobBar(job: LibJob, lvm: LibraryViewModel, modifier: Modifier) {
    Column(modifier.safeDrawingPadding().padding(12.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .background(Dt.panelRaised).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(job.title + if (job.total > 0) "  ${job.done} / ${job.total}" else "", color = Dt.text, fontSize = 13.sp,
                modifier = Modifier.weight(1f))
            if (job.cancellable) Text("stop", color = Dt.textDim, fontSize = 13.sp,
                modifier = Modifier.clickable { lvm.cancelJob() }.padding(start = 12.dp, top = 4.dp, bottom = 4.dp))
        }
        val bar = Modifier.fillMaxWidth().padding(top = 8.dp)
        if (job.total > 0) LinearProgressIndicator(progress = { job.done.toFloat() / job.total }, modifier = bar,
            color = Dt.textDim, trackColor = Dt.track, drawStopIndicator = {})
        else LinearProgressIndicator(modifier = bar, color = Dt.textDim, trackColor = Dt.track)
    }
}

@Composable
private fun LibraryDialogs(lvm: LibraryViewModel, lib: LibraryUi) {
    when (val d = lib.dialog) {
        null -> Unit
        is LibDialog.SelectiveCopy -> SelectiveCopyDialog(lvm, d)
        is LibDialog.StyleMode -> Confirm(
            title = "apply style ${d.name}",
            text = "to ${count(d.targets.size)}. Append adds the style's modules on top of each history; overwrite replaces the history.",
            yes = "append" to { lvm.applyStyle(d, overwrite = false) },
            alt = "overwrite" to { lvm.applyStyle(d, overwrite = true) },
            onDismiss = lvm::dismissDialog,
        )
        is LibDialog.AllFilesAccess -> {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Confirm(
                title = "allow access to USB drives?",
                text = "Android hides USB drives and card readers from apps unless they have \"all files access\". " +
                    "Allow it on the next screen and this folder is added in place: nothing is copied. " +
                    "The app restarts once afterwards to pick up the drive.",
                yes = "open settings" to {
                    lvm.dismissDialog()
                    val pkg = android.net.Uri.parse("package:" + ctx.packageName)
                    runCatching {
                        ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg))
                    }.onFailure {
                        runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                    }
                    Unit
                },
                onDismiss = lvm::dismissDialog,
            )
        }
        is LibDialog.BatchExport -> AlertDialog(
            onDismissRequest = lvm::dismissDialog, containerColor = Dt.panelRaised,
            title = { Text("export ${count(d.targets.size)}", color = Dt.text) },
            text = {
                androidx.compose.foundation.layout.Column {
                    Text("Runs in the background, one photo at a time, to Pictures/${com.vitromedialab.dtdarkroom.AppInfo.EXPORT_DIR}. " +
                        "A photo that fails is retried once, then skipped; the rest carry on.", color = Dt.textDim, fontSize = 14.sp)
                    for ((label, tiff, edge) in listOf(Triple("JPEG, full size", false, 0), Triple("JPEG, 4096 px long edge", false, 4096),
                        Triple("JPEG, 2048 px long edge", false, 2048), Triple("TIFF 16-bit, full size", true, 0)))
                        TextButton(onClick = { lvm.exportSelection(d, tiff, edge) }) { Text(label, color = Dt.on) }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = lvm::dismissDialog) { Text("cancel", color = Dt.textDim) } },
        )
        is LibDialog.RemoveRoll -> Confirm(
            title = "remove ${d.roll.name}?",
            text = "The film roll leaves the library with its ratings and edits. The files on the phone are not touched.",
            yes = "remove" to { lvm.removeRoll(d.roll) }, onDismiss = lvm::dismissDialog,
        )
        is LibDialog.Discard -> Confirm(
            title = "discard history?",
            text = "The edits of ${count(d.targets.size)} go back to darktable's defaults.",
            yes = "discard" to { lvm.discard(d.targets) }, onDismiss = lvm::dismissDialog,
        )
        is LibDialog.PasteAll -> Confirm(
            title = if (d.overwrite) "paste (overwrite) onto all?" else "paste onto all?",
            text = "Nothing is selected: paste onto all ${count(d.count)} shown in this film roll" +
                (if (d.overwrite) ", replacing their histories." else ", on top of their histories."),
            yes = "paste" to { lvm.pasteAll(d.overwrite) }, onDismiss = lvm::dismissDialog,
        )
    }
}

private fun count(n: Int) = "$n image${if (n == 1) "" else "s"}"

@Composable
private fun Confirm(title: String, text: String, yes: Pair<String, () -> Unit>, alt: Pair<String, () -> Unit>? = null, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Dt.panelRaised,
        title = { Text(title, color = Dt.text) },
        text = { Text(text, color = Dt.textDim, fontSize = 14.sp) },
        confirmButton = {
            Row {
                alt?.let { (l, a) -> TextButton(onClick = a) { Text(l, color = Dt.text) } }
                TextButton(onClick = yes.second) { Text(yes.first, color = Dt.on) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("cancel", color = Dt.textDim) } },
    )
}

/** darktable's selective copy: which modules of the source history go on the clipboard */
@Composable
private fun SelectiveCopyDialog(lvm: LibraryViewModel, d: LibDialog.SelectiveCopy) {
    val names = remember { EngineHolder.engine?.modules()?.associate { it.op to it.name }.orEmpty() }
    // darktable leaves the image-specific modules out by default (white balance, raw black/white points)
    val unsafe = setOf("rawprepare", "temperature", "lens", "ashift", "crop", "flip", "retouch", "spots", "liquify")
    var picked by remember(d) { mutableStateOf(d.ops.map { it.op }.filter { it !in unsafe }.toSet()) }
    AlertDialog(
        onDismissRequest = lvm::dismissDialog, containerColor = Dt.panelRaised,
        title = { Text("selective copy: ${d.name}", color = Dt.text) },
        text = {
            Column {
                Row {
                    Text("all", color = Dt.textDim, fontSize = 13.sp, modifier = Modifier.clickable { picked = d.ops.map { it.op }.toSet() }.padding(end = 18.dp, bottom = 6.dp))
                    Text("none", color = Dt.textDim, fontSize = 13.sp, modifier = Modifier.clickable { picked = emptySet() }.padding(bottom = 6.dp))
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(d.ops, key = { it.op }) { op ->
                        val on = op.op in picked
                        Row(Modifier.fillMaxWidth().clickable { picked = if (on) picked - op.op else picked + op.op },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(on, { picked = if (it) picked + op.op else picked - op.op },
                                colors = CheckboxDefaults.colors(checkedColor = Dt.fill, checkmarkColor = Dt.on, uncheckedColor = Dt.textDim))
                            Column(Modifier.weight(1f)) {
                                Text(names[op.op] ?: op.op, color = if (op.enabled) Dt.text else Dt.textDim, fontSize = 14.sp)
                                val sub = listOfNotNull(op.multiName.takeIf { it.isNotBlank() }, if (op.enabled) null else "off").joinToString(" · ")
                                if (sub.isNotEmpty()) Text(sub, color = Dt.textFaint, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { lvm.confirmSelectiveCopy(d, d.ops.map { it.op }.filter { it in picked }) }) { Text("copy", color = Dt.on) } },
        dismissButton = { TextButton(onClick = lvm::dismissDialog) { Text("cancel", color = Dt.textDim) } },
    )
}
