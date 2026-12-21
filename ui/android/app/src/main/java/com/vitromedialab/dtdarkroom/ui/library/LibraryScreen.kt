package com.vitromedialab.dtdarkroom.ui.library

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.vitromedialab.dtdarkroom.engine.FilmRoll
import com.vitromedialab.dtdarkroom.engine.LibImage
import com.vitromedialab.dtdarkroom.engine.LibraryEngine
import com.vitromedialab.dtdarkroom.engine.LibraryNative
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The library (home screen): film rolls, newest first, or the lighttable grid of one roll.
 * [onOpenPhoto]: the system picker for a single photo; [onDarkroom]: back to the image open in
 * the darkroom (null when none is).
 */
@Composable
fun LibraryScreen(vm: LibraryViewModel, ui: LibraryUi, onOpenPhoto: () -> Unit, onDarkroom: (() -> Unit)?) {
    val ctx = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshAccess() }
    var deniedOnce by remember { mutableStateOf(false) }
    val askMedia = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.refreshAccess()
        if (MediaScan.access(ctx) != MediaAccess.NONE) vm.showFolders() else deniedOnce = true
    }
    val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::importTree) }
    val addFolder = {
        if (MediaScan.access(ctx) == MediaAccess.NONE) askMedia.launch(MediaScan.permissions()) else vm.showFolders()
    }
    val access = AccessActions(
        request = { askMedia.launch(MediaScan.permissions()) },
        settings = { ctx.startActivity(MediaScan.settingsIntent(ctx)) },
    )

    Column(Modifier.fillMaxSize().background(Dt.surround).safeDrawingPadding()) {
        val roll = ui.roll
        if (roll == null) RollList(vm, ui, addFolder, onOpenPhoto, onDarkroom, access, deniedOnce)
        else RollGrid(vm, ui, roll, onOpenPhoto)
    }
    ui.folders?.let { FolderSheet(vm, ui, it, access, onOther = { pickTree.launch(null) }) }
}

private class AccessActions(val request: () -> Unit, val settings: () -> Unit)

// ----------------------------------------------------------------- shared bits

@Composable
private fun Bar(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).background(Dt.panel).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) { content() }
}

@Composable
private fun BarText(label: String, enabled: Boolean = true, strong: Boolean = false, onClick: () -> Unit) {
    Box(Modifier.padding(horizontal = 2.dp).clip(RoundedCornerShape(6.dp)).background(if (strong) Dt.fill else Dt.panel)
        .clickable(enabled, onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp)) {
        Text(label, color = if (enabled) Dt.text else Dt.textFaint, fontSize = if (label.length <= 2) 18.sp else 13.sp, maxLines = 1)
    }
}

/** an overflow menu of (label, enabled, action); label "-" is a divider */
@Composable
internal fun Overflow(items: List<Triple<String, Boolean, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, "more", tint = Dt.textDim) }
        DropdownMenu(open, { open = false }, containerColor = Dt.panelRaised) {
            for ((label, enabled, act) in items) {
                if (label == "-") HorizontalDivider(color = Dt.line)
                else DropdownMenuItem(text = { Text(label, color = if (enabled) Dt.text else Dt.textFaint) },
                    enabled = enabled, onClick = { open = false; act() })
            }
        }
    }
}

internal val sep: Triple<String, Boolean, () -> Unit> = Triple("-", false) {}

@Composable
private fun PrimaryButton(label: String, onClick: () -> Unit) {
    Box(Modifier.padding(6.dp).clip(RoundedCornerShape(8.dp)).background(Dt.fill).clickable(onClick = onClick)
        .padding(horizontal = 22.dp, vertical = 13.dp)) { Text(label, color = Dt.on, fontSize = 15.sp, fontWeight = FontWeight.Medium) }
}

@Composable
private fun SecondaryButton(label: String, onClick: () -> Unit) {
    Box(Modifier.padding(6.dp).clip(RoundedCornerShape(8.dp)).border(1.dp, Dt.line, RoundedCornerShape(8.dp))
        .clickable(onClick = onClick).padding(horizontal = 22.dp, vertical = 13.dp)) { Text(label, color = Dt.text, fontSize = 15.sp) }
}

/** Android 14 "selected photos only" / no access: explain, offer to change it, never block */
@Composable
private fun AccessBanner(access: MediaAccess, deniedOnce: Boolean, actions: AccessActions) {
    val (text, buttons) = when {
        access == MediaAccess.PARTIAL -> "Access to selected photos only: folders show (and import) only the photos you picked." to
            listOf("select more" to actions.request, "allow all" to actions.settings)
        access == MediaAccess.NONE && deniedOnce -> "No access to photos: the library cannot see folders. Allow photo access in the app settings, or open single photos." to
            listOf("settings" to actions.settings)
        else -> return
    }
    Column(Modifier.fillMaxWidth().background(Dt.panelRaised).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text(text, color = Dt.text, fontSize = 13.sp)
        Row { for ((l, a) in buttons) Text(l, color = Dt.on, fontSize = 13.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clickable(onClick = a).padding(end = 18.dp, top = 8.dp, bottom = 2.dp)) }
    }
}

// ----------------------------------------------------------------- film rolls

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RollList(vm: LibraryViewModel, ui: LibraryUi, addFolder: () -> Unit, onOpenPhoto: () -> Unit,
                     onDarkroom: (() -> Unit)?, access: AccessActions, deniedOnce: Boolean) {
    Bar {
        Text("library", color = Dt.text, fontSize = 17.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f).padding(start = 10.dp))
        if (onDarkroom != null) BarText("darkroom ›", onClick = onDarkroom)
        if (ui.status == LibStatus.READY) BarText("+ folder", onClick = addFolder)
        Overflow(listOf(Triple("open photo…", true, onOpenPhoto)))
    }
    if (ui.status == LibStatus.READY) AccessBanner(ui.access, deniedOnce, access)
    when {
        ui.status == LibStatus.STARTING -> Centered {
            CircularProgressIndicator(Modifier.size(28.dp), color = Dt.textDim, strokeWidth = 2.dp)
            Text("starting darktable…", color = Dt.textDim, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
        }
        ui.status == LibStatus.UNAVAILABLE -> Centered {
            Text(ui.unavailable ?: "no library", color = Dt.textDim, fontSize = 14.sp, textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp))
            Row(Modifier.padding(top = 16.dp)) {
                PrimaryButton("Open photo", onOpenPhoto)
                if (onDarkroom != null) SecondaryButton("Darkroom", onDarkroom)
            }
        }
        ui.rolls.isEmpty() -> Centered {
            Text("No film rolls yet", color = Dt.text, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Text("A film roll is a folder of photos, as in darktable. Add one to cull and edit it, or open a single photo.",
                color = Dt.textDim, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 36.dp, vertical = 12.dp))
            Row {
                PrimaryButton("Add folder", addFolder)
                SecondaryButton("Open photo", onOpenPhoto)
            }
        }
        else -> LazyColumn(Modifier.fillMaxSize()) {
            items(ui.rolls, key = { it.id }) { r ->
                var menu by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().combinedClickable(onLongClick = { menu = true }) { vm.openRoll(r) }
                    .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(72.dp).clip(RoundedCornerShape(4.dp)).background(Dt.panel)) {
                        ui.covers[r.id]?.let { c -> ThumbImage(c, ui.stamps[c.id] ?: Thumbs.stamps[c.id], ContentScale.Crop, Modifier.fillMaxSize()) }
                    }
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(r.name, color = Dt.text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${r.count} photo${if (r.count == 1) "" else "s"}", color = Dt.textDim, fontSize = 12.sp)
                        Text(MediaFolders.relativeOf(r.folder), color = Dt.textFaint, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Box {
                        DropdownMenu(menu, { menu = false }, containerColor = Dt.panelRaised) {
                            DropdownMenuItem(text = { Text("open", color = Dt.text) }, onClick = { menu = false; vm.openRoll(r) })
                            DropdownMenuItem(text = { Text("remove from library…", color = Dt.text) },
                                enabled = LibraryEngine.has(LibraryNative.CAP_REMOVE_ROLL), onClick = { menu = false; vm.askRemoveRoll(r) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) { content() }
}

@Composable
private fun ThumbImage(img: LibImage, stamp: Long, scale: ContentScale, modifier: Modifier, alpha: Float = 1f,
                       edge: Int = Thumbs.GRID_EDGE) {
    val bmp by rememberThumb(img, stamp, edge)
    BitmapImage(bmp, scale, modifier, alpha)
}

@Composable
private fun BitmapImage(bmp: Bitmap?, scale: ContentScale, modifier: Modifier, alpha: Float = 1f) {
    val b = bmp ?: return
    val ib = remember(b) { b.asImageBitmap() }
    Image(ib, null, modifier, contentScale = scale, alpha = alpha)
}

// ----------------------------------------------------------------- grid

@Composable
private fun RollGrid(vm: LibraryViewModel, ui: LibraryUi, roll: FilmRoll, onOpenPhoto: () -> Unit) {
    val pickStyle = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::styleChosen) }
    BackHandler { if (ui.selection.active) vm.clearSelection() else vm.closeRoll() }
    val visible = ui.visible
    if (ui.selection.active) SelectionBar(vm, ui) { pickStyle.launch(arrayOf("*/*")) }
    else Bar {
        BarText("‹") { vm.closeRoll() }
        Column(Modifier.weight(1f).padding(start = 6.dp)) {
            Text(roll.name, color = Dt.text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (ui.filter == RatingFilter.ALL) "${ui.images.size} photos" else "${visible.size} of ${ui.images.size} · ${ui.filter.label}",
                color = Dt.textDim, fontSize = 11.sp, maxLines = 1)
        }
        FilterButton(ui.filter, vm::setFilter)
        val clip = ui.clipboard
        Overflow(listOf(
            Triple("select all", visible.isNotEmpty()) { vm.selectAll() },
            Triple(if (clip != null) "paste onto all (${clip.name})" else "paste", clip != null) { vm.paste(false) },
            Triple("paste onto all (overwrite)", clip != null) { vm.paste(true) },
            sep,
            Triple("rescan folder", LibraryEngine.has(LibraryNative.CAP_IMPORT_FOLDER)) { vm.rescanRoll() },
            Triple("remove film roll…", LibraryEngine.has(LibraryNative.CAP_REMOVE_ROLL)) { vm.askRemoveRoll(roll) },
            Triple("open photo…", true, onOpenPhoto),
        ))
    }
    ui.clipboard?.let { c ->
        Text("copied: ${c.name}" + (c.ops?.let { " (${it.size} module${if (it.size == 1) "" else "s"})" } ?: ""),
            color = Dt.textDim, fontSize = 11.sp, maxLines = 1,
            modifier = Modifier.fillMaxWidth().background(Dt.panelRaised).padding(horizontal = 14.dp, vertical = 3.dp))
    }
    when {
        ui.loadingRoll -> Centered { CircularProgressIndicator(Modifier.size(28.dp), color = Dt.textDim, strokeWidth = 2.dp) }
        visible.isEmpty() -> Centered {
            Text(if (ui.images.isEmpty()) "No photos in this film roll" else "No photos match \"${ui.filter.label}\"",
                color = Dt.textDim, fontSize = 14.sp)
            if (ui.images.isNotEmpty()) SecondaryButton("show all") { vm.setFilter(RatingFilter.ALL) }
        }
        else -> {
            // one state per roll; the position comes back from the store (darkroom / loupe / restart)
            val state = remember(roll.id) { LazyGridState(LibraryStore.gridIndex, LibraryStore.gridOffset) }
            LaunchedEffect(state) {
                snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
                    .collect { (i, o) -> vm.setGridPosition(i, o) }
            }
            // back from the loupe or the darkroom: the image looked at is on screen
            LaunchedEffect(ui.focusEpoch, visible.size) {
                val i = visible.indexOfFirst { it.id == ui.focusId }
                if (i < 0) return@LaunchedEffect
                val shown = state.layoutInfo.visibleItemsInfo
                if (shown.isEmpty() || i < shown.first().index || i > shown.last().index) state.scrollToItem(i)
            }
            // pinch to change the number of columns (1 to 6), remembered between sessions
            val gridCtx = androidx.compose.ui.platform.LocalContext.current
            val gridPrefs = remember { gridCtx.getSharedPreferences("dt-library", 0) }
            var cols by remember { mutableStateOf(gridPrefs.getInt("gridCols", 3).coerceIn(1, 6)) }
            LazyVerticalGrid(GridCells.Fixed(cols), Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        var acc = 1f
                        do {
                            val e = awaitPointerEvent(PointerEventPass.Initial)
                            if (e.changes.count { it.pressed } >= 2) {
                                acc *= e.calculateZoom()
                                e.changes.forEach { it.consume() }   // two fingers never scroll or tap
                                val next = when {
                                    acc > 1.22f -> (cols - 1).coerceAtLeast(1)
                                    acc < 0.82f -> (cols + 1).coerceAtMost(6)
                                    else -> cols
                                }
                                if (acc > 1.22f || acc < 0.82f) acc = 1f
                                if (next != cols) { cols = next; gridPrefs.edit().putInt("gridCols", next).apply() }
                            }
                        } while (e.changes.any { it.pressed })
                    }
                }, state = state,
                contentPadding = PaddingValues(3.dp)) {
                items(visible, key = { it.id }, contentType = { 0 }) { img ->
                    Tile(img, ui.stamps[img.id] ?: 0L, selected = img.id in ui.selection, focused = img.id == ui.focusId,
                        selecting = ui.selection.active, onTap = { vm.tap(img.id) }, onLong = { vm.longPress(img.id) },
                        cols = cols, modifier = Modifier.animateItem())
                }
            }
        }
    }
}

@Composable
private fun FilterButton(f: RatingFilter, onPick: (RatingFilter) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        BarText(if (f == RatingFilter.ALL) "filter" else f.label.substringBefore(" or"), strong = f != RatingFilter.ALL) { open = true }
        DropdownMenu(open, { open = false }, containerColor = Dt.panelRaised) {
            for (r in RatingFilter.entries) DropdownMenuItem(text = { Text(r.label, color = if (r == f) Dt.on else Dt.text) },
                onClick = { open = false; onPick(r) })
        }
    }
}

@Composable
private fun SelectionBar(vm: LibraryViewModel, ui: LibraryUi, pickStyle: () -> Unit) {
    val n = ui.selection.size
    val one = n == 1
    val clip = ui.clipboard
    Bar {
        BarText("✕") { vm.clearSelection() }
        Text("$n selected", color = Dt.text, fontSize = 15.sp, modifier = Modifier.weight(1f).padding(start = 6.dp))
        BarText("all") { vm.selectAll() }
        if (one) BarText("edit") { vm.editFocusedSelection() }
        Overflow(listOf(
            Triple("copy", one && LibraryEngine.has(LibraryNative.CAP_PASTE)) { vm.copy(false) },
            Triple("selective copy…", one && LibraryEngine.has(LibraryNative.CAP_PASTE)) { vm.copy(true) },
            Triple(if (clip != null) "paste (${clip.name})" else "paste", clip != null) { vm.paste(false) },
            Triple("paste (overwrite)", clip != null) { vm.paste(true) },
            Triple("discard history…", LibraryEngine.has(LibraryNative.CAP_DISCARD)) { vm.askDiscard() },
            Triple("apply style (.dtstyle)…", LibraryEngine.has(LibraryNative.CAP_APPLY_STYLE), pickStyle),
            sep,
            Triple("duplicate", LibraryEngine.has(LibraryNative.CAP_DUPLICATE)) { vm.duplicateSelection(false) },
            Triple("duplicate (virgin)", LibraryEngine.has(LibraryNative.CAP_DUPLICATE)) { vm.duplicateSelection(true) },
            Triple("remove duplicate", LibraryEngine.has(LibraryNative.CAP_REMOVE_IMAGE)) { vm.removeDuplicates() },
            sep,
            Triple("export…", LibraryEngine.has(LibraryNative.CAP_OPEN_ID)) { vm.askExport() },
            sep,
            Triple("invert selection", true) { vm.invertSelection() },
        ))
    }
    // ratings for the whole selection, one tap
    Row(Modifier.fillMaxWidth().background(Dt.panel).padding(horizontal = 6.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (s in 0..5) RateChip(if (s == 0) "0" else "$s★", Modifier.weight(1f)) { vm.rateSelection(s) }
        RateChip("✕", Modifier.weight(1f)) { vm.rejectSelection() }
    }
}

@Composable
private fun RateChip(label: String, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.height(36.dp).clip(RoundedCornerShape(6.dp)).background(Dt.panelRaised).clickable(onClick = onClick),
        contentAlignment = Alignment.Center) { Text(label, color = Dt.text, fontSize = 14.sp) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(img: LibImage, stamp: Long, selected: Boolean, focused: Boolean, selecting: Boolean,
                 onTap: () -> Unit, onLong: () -> Unit, cols: Int = 3, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(3.dp)
    // big tiles (1 or 2 columns) take the photo's 3:2 shape and a larger thumbnail
    Box(modifier.padding(3.dp).aspectRatio(if (cols <= 2) 1.5f else 1f).clip(shape)
        .background(if (selected) Dt.fill else Dt.panel)
        .border(if (selected) 2.dp else if (focused) 1.dp else 0.dp, if (selected) Dt.on else if (focused) Dt.textDim else Dt.panel, shape)
        .combinedClickable(onLongClick = onLong, onClick = onTap)) {
        ThumbImage(img, stamp, ContentScale.Fit, Modifier.fillMaxSize().padding(5.dp), alpha = if (img.rejected) 0.35f else 1f,
            edge = when (cols) { 1 -> 1024; 2 -> 640; else -> Thumbs.GRID_EDGE })
        if (img.version > 0) Badge("v${img.version}", Modifier.align(Alignment.TopStart))
        if (img.altered) Badge("edited", Modifier.align(Alignment.TopEnd))
        Row(Modifier.align(Alignment.BottomStart).padding(3.dp)) {
            when {
                img.rejected -> Badge("✕ reject", Modifier)
                img.stars > 0 -> Badge("★".repeat(img.stars), Modifier)
            }
        }
        if (selecting) Box(Modifier.align(Alignment.BottomEnd).padding(5.dp).size(18.dp).clip(CircleShape)
            .background(if (selected) Dt.on else Dt.panel.copy(alpha = 0.7f)).border(1.dp, Dt.textDim, CircleShape),
            contentAlignment = Alignment.Center) { if (selected) Text("✓", color = Dt.panel, fontSize = 11.sp) }
    }
}

@Composable
private fun Badge(text: String, modifier: Modifier) {
    Text(text, color = Dt.text, fontSize = 10.sp, maxLines = 1,
        modifier = modifier.padding(3.dp).clip(RoundedCornerShape(3.dp)).background(Dt.panel.copy(alpha = 0.8f))
            .padding(horizontal = 4.dp, vertical = 1.dp))
}

// ----------------------------------------------------------------- add folder

@Composable
private fun FolderSheet(vm: LibraryViewModel, ui: LibraryUi, folders: List<MediaFolder>, access: AccessActions, onOther: () -> Unit) {
    val imported = ui.rolls.map { it.folder.trimEnd('/') }.toSet()
    val dup = folders.groupingBy { it.name }.eachCount()
    AlertDialog(
        onDismissRequest = vm::hideFolders, containerColor = Dt.panelRaised,
        title = { Text("add folder", color = Dt.text) },
        text = {
            Column {
                AccessBanner(ui.access, false, access)
                when {
                    ui.foldersLoading -> Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), color = Dt.textDim, strokeWidth = 2.dp)
                    }
                    folders.isEmpty() -> Text("No folders with photos this app may read.", color = Dt.textDim, fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 16.dp))
                    else -> LazyColumn(Modifier.heightIn(max = 460.dp)) {
                        items(folders, key = { it.path }) { f ->
                            FolderRow(f, f.path in imported, showPath = (dup[f.name] ?: 0) > 1) { vm.importFolder(f.path) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = vm::hideFolders) { Text("close", color = Dt.text) } },
        dismissButton = { TextButton(onClick = onOther) { Text("other folder, SD card or drive…", color = Dt.textDim) } },
    )
}

@Composable
private fun FolderRow(f: MediaFolder, imported: Boolean, showPath: Boolean, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val cover by produceState<Bitmap?>(null, f.coverId) { value = withContext(Dispatchers.IO) { MediaScan.cover(ctx, f, 160) } }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(4.dp)).background(Dt.panel)) {
            BitmapImage(cover, ContentScale.Crop, Modifier.fillMaxSize())
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(f.name, color = Dt.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${f.count} photo${if (f.count == 1) "" else "s"}" + (if (f.raws > 0) " · ${f.raws} raw" else "") +
                (if (showPath) " · ${f.relative}" else ""), color = Dt.textDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (imported) Text("in library", color = Dt.textFaint, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp))
        Spacer(Modifier.width(4.dp))
    }
}
