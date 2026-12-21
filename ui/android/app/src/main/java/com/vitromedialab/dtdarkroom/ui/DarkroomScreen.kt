package com.vitromedialab.dtdarkroom.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vitromedialab.dtdarkroom.AppInfo
import com.vitromedialab.dtdarkroom.R
import com.vitromedialab.dtdarkroom.crash.CrashReporter
import com.vitromedialab.dtdarkroom.engine.ExportFormat
import com.vitromedialab.dtdarkroom.engine.ModuleSchema
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/*
 * Layout (Round 3). The window is edge to edge (targetSdk 36); every inset is handled here:
 * system bars and the display cutout pad the whole screen (the bars show the bar/panel grey,
 * never content), the keyboard only pushes the controls pane.
 *
 * The image frame is a fixed rectangle that depends on the window size alone. Panels, the
 * history, banners, export progress and the keyboard never resize it, so opening or closing
 * a panel costs no render. Nothing draws over it except its own status chips.
 *
 *  portrait:   top bar / image frame (fixed share of the height) / controls pane (the rest)
 *  landscape:  image frame (full height, most of the width) | right column: compact top bar
 *              over the controls pane
 *  controls pane: export progress, engine notice, module chips, then the history, the active
 *              module's panel, or (nothing active) the film strip and the module list
 *
 * The viewport is one movable composable: rotating or resizing moves it between layouts with
 * its zoom, pan and last zoomed render intact (no reload). The ViewModel and the engine state
 * live outside the Activity (EngineHolder) and MainActivity handles rotation itself.
 */

/** system bars and the display cutout; the keyboard is handled by the controls pane */
@Composable
private fun safeBars(): WindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)

@Composable
fun DarkroomScreen(vm: DarkroomViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    LaunchedEffect(ui.message) { ui.message?.let { Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show(); vm.consumeMessage() } }
    LaunchedEffect(Unit) {
        val r = withContext(Dispatchers.IO) { CrashReporter.takeUnseen(ctx) }
        if (r != null) vm.showMessage("${AppInfo.NAME} closed unexpectedly last time. Details: menu > diagnostics.")
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::openFolder) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::openUri) }
    val saveJpeg = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { it?.let(vm::exportToDocument) }
    val saveTiff = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/tiff")) { it?.let(vm::exportToDocument) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.onNotificationPermission(it) }
    var exportSheet by remember { mutableStateOf(false) }
    var aboutOpen by remember { mutableStateOf(false) }
    var licensesOpen by remember { mutableStateOf(false) }
    if (aboutOpen) AboutDialog(ui, onDismiss = { aboutOpen = false },
        onLicenses = { aboutOpen = false; licensesOpen = true },
        onDiagnostics = { aboutOpen = false; vm.openDiagnostics() })
    if (exportSheet) ExportSheet(vm.exportCaps(), onDismiss = { exportSheet = false }) { opts, toPictures ->
        exportSheet = false
        val base = ui.image?.displayName?.substringBeforeLast('.') ?: "export"
        when {
            toPictures -> vm.exportToPictures(opts)
            opts.format == ExportFormat.TIFF16 -> { vm.prepareDocumentExport(opts); saveTiff.launch("$base.tif") }
            else -> { vm.prepareDocumentExport(opts); saveJpeg.launch("$base.jpg") }
        }
    }
    val saveXmp = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/rdf+xml")) { it?.let(vm::exportXmp) }
    val loadXmp = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::importXmp) }
    val loadStyle = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::applyStyle) }
    val saveStyle = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { it?.let(vm::saveStyle) }

    val openPhoto = { pickFile.launch(arrayOf("image/*")) }
    val actions = TopActions(
        openFolder = { pickFolder.launch(null) },
        openFile = openPhoto,
        // Android 13+: notifications are asked for the first time they are needed, at the first
        // export (progress and the finished file); a "no" only moves progress into the app
        export = {
            if (ui.image == null) vm.showMessage("open a photo first") else {
                if (vm.shouldAskNotifications()) askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                exportSheet = true
            }
        },
        exportXmp = { saveXmp.launch((ui.image?.displayName ?: "image") + ".xmp") },
        importXmp = { loadXmp.launch(arrayOf("*/*")) },
        closeImage = { vm.closeImage() },
        applyStyle = { loadStyle.launch(arrayOf("*/*")) },
        saveStyle = { saveStyle.launch((ui.image?.displayName?.substringBeforeLast('.') ?: "style") + ".dtstyle") },
        about = { aboutOpen = true },
        licenses = { licensesOpen = true },
        diagnostics = { vm.openDiagnostics() },
    )

    BackHandler(enabled = licensesOpen || ui.diag != null || ui.showHistory) {
        when {
            licensesOpen -> licensesOpen = false
            ui.diag != null -> vm.closeDiagnostics()
            else -> vm.toggleHistory()
        }
    }

    // one viewport and one controls pane for both layouts: moved, not recreated, when the layout
    // switches (zoom, pan, zoomed render, open panel, scroll positions and pickers survive rotation)
    val viewport = remember(vm) {
        movableContentOf { u: DarkroomUi, open: () -> Unit, m: Modifier -> Viewport(vm, u, open, m) }
    }
    val controls = remember(vm) {
        movableContentOf { u: DarkroomUi, ime: Dp, m: Modifier -> ControlsPane(vm, u, ime, m) }
    }

    Box(Modifier.fillMaxSize().background(Dt.panel)) {
        // status bar area: the bar grey, so the top bar reads as one band
        Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(Dt.bar))
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(safeBars())) {
            val landscape = maxWidth > maxHeight && maxWidth >= 480.dp
            val frame: @Composable (Modifier) -> Unit = { m -> viewport(ui, openPhoto, m) }
            val pane: @Composable (Dp, Modifier) -> Unit = { ime, m -> controls(ui, ime, m) }
            if (landscape) LandscapeLayout(vm, ui, actions, maxWidth, frame, pane)
            else PortraitLayout(vm, ui, actions, maxHeight, frame, pane)
        }
        // full-screen pages (own insets, keyboard included)
        ui.diag?.let { d ->
            Box(Modifier.fillMaxSize().background(Dt.panel).windowInsetsPadding(WindowInsets.safeDrawing)) {
                DiagnosticsScreen(vm, ui, d, Modifier.fillMaxSize())
            }
        }
        if (licensesOpen) Box(Modifier.fillMaxSize().background(Dt.panel).windowInsetsPadding(WindowInsets.safeDrawing)) {
            LicensesScreen(onClose = { licensesOpen = false }, modifier = Modifier.fillMaxSize())
        }
    }
}

private class TopActions(
    val openFolder: () -> Unit, val openFile: () -> Unit,
    val export: () -> Unit, val exportXmp: () -> Unit, val importXmp: () -> Unit,
    val closeImage: () -> Unit, val diagnostics: () -> Unit, val about: () -> Unit,
    val licenses: () -> Unit, val applyStyle: () -> Unit, val saveStyle: () -> Unit,
)

/** Keyboard height above the system bar inset (0 when it is down). */
@Composable
private fun imeExtra(): Dp {
    val d = LocalDensity.current
    val ime = WindowInsets.ime.getBottom(d)
    val bars = safeBars().getBottom(d)
    return with(d) { (ime - bars).coerceAtLeast(0).toDp() }
}

// ----------------------------------------------------------------- layouts

@Composable
private fun PortraitLayout(
    vm: DarkroomViewModel, ui: DarkroomUi, actions: TopActions, maxHeight: Dp,
    viewport: @Composable (Modifier) -> Unit, controls: @Composable (Dp, Modifier) -> Unit,
) {
    val barH = 48.dp
    val below = (maxHeight - barH).coerceAtLeast(0.dp)
    // the image frame: a share of the window height, leaving the panel at least ~240 dp when it can
    val frameH = (below * 0.58f).coerceAtMost(below - 240.dp).coerceAtLeast(below * 0.42f)
    // while the keyboard is up the pane grows over the frame (the frame keeps its size: no render)
    val ime = imeExtra()
    val paneH = maxOf(below - frameH, if (ime > 0.dp) ime + 220.dp else 0.dp).coerceIn(0.dp, below)
    Column(Modifier.fillMaxSize()) {
        TopBar(vm, ui, actions, compact = false, modifier = Modifier.height(barH))
        Box(Modifier.fillMaxWidth().height(below)) {
            viewport(Modifier.fillMaxWidth().height(frameH))
            controls(ime, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(paneH))
        }
    }
}

@Composable
private fun LandscapeLayout(
    vm: DarkroomViewModel, ui: DarkroomUi, actions: TopActions, maxWidth: Dp,
    viewport: @Composable (Modifier) -> Unit, controls: @Composable (Dp, Modifier) -> Unit,
) {
    val colW = (maxWidth * 0.4f).coerceIn(300.dp, 420.dp).coerceAtMost(maxOf(maxWidth - 180.dp, maxWidth * 0.5f))
    Row(Modifier.fillMaxSize()) {
        viewport(Modifier.weight(1f).fillMaxHeight())
        Box(Modifier.width(1.dp).fillMaxHeight().background(Dt.divider))
        Column(Modifier.width(colW).fillMaxHeight()) {
            TopBar(vm, ui, actions, compact = true, modifier = Modifier.height(44.dp))
            controls(imeExtra(), Modifier.weight(1f).fillMaxWidth())
        }
    }
}

// ----------------------------------------------------------------- top bar

@Composable
private fun TopBar(vm: DarkroomViewModel, ui: DarkroomUi, actions: TopActions, compact: Boolean, modifier: Modifier) {
    var menu by remember { mutableStateOf(false) }
    Row(
        modifier.fillMaxWidth().background(Dt.bar).padding(start = 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val i = ui.image
        Column(Modifier.weight(1f)) {
            Text(i?.displayName ?: AppInfo.NAME, color = Dt.text, fontSize = if (compact) 13.sp else 14.sp,
                fontWeight = if (i == null) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (i != null) {
                // shooting settings: the library's EXIF (darktable's own read, raws included), else the engine's
                val lib by androidx.compose.runtime.produceState<com.vitromedialab.dtdarkroom.engine.LibImage?>(null, i) {
                    val id = com.vitromedialab.dtdarkroom.session.EngineHolder.engine?.openImageId ?: -1
                    value = if (id > 0 && com.vitromedialab.dtdarkroom.engine.LibraryEngine.has(com.vitromedialab.dtdarkroom.engine.LibraryNative.CAP_IMAGE))
                        runCatching { com.vitromedialab.dtdarkroom.engine.LibraryEngine.image(id) }.getOrNull() else null
                }
                val exif = lib?.let { l -> listOf(l.shootingSettings, l.camera).filter { it.isNotBlank() }.joinToString("  ·  ") }
                    ?.takeIf { it.isNotBlank() }
                    ?: com.vitromedialab.dtdarkroom.engine.ExifText.settings(i.iso ?: 0f, i.exposureTime ?: 0f, i.aperture ?: 0f, 0f, 0f)
                        .let { s -> listOfNotNull(s.takeIf { it.isNotBlank() }, i.model).joinToString("  ·  ") }
                if (exif.isNotEmpty()) Text(exif, color = Dt.textDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (i != null) {
            BarIcon(UndoIcon, "undo", enabled = ui.history.canUndo) { vm.undo() }
            BarIcon(RedoIcon, "redo", enabled = ui.history.canRedo) { vm.redo() }
            BarIcon(HistoryIcon, "history", selected = ui.showHistory) { vm.toggleHistory() }
            Text("export", color = Dt.on, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 4.dp).clip(RoundedCornerShape(16.dp)).background(Dt.fill)
                    .clickable(onClick = actions.export).padding(horizontal = 12.dp, vertical = 6.dp))
        }
        Box {
            Box(Modifier.size(44.dp).clip(CircleShape).clickable { menu = true }, contentAlignment = Alignment.Center) {
                Icon(Icons.Default.MoreVert, "menu", tint = Dt.textDim)
            }
            DropdownMenu(menu, { menu = false }, containerColor = Dt.panelRaised) {
                @Composable fun item(label: String, enabled: Boolean = true, act: () -> Unit) = DropdownMenuItem(
                    text = { Text(label, color = if (enabled) Dt.text else Dt.textFaint) },
                    enabled = enabled, onClick = { menu = false; act() })
                val has = i != null
                // library entries (ui/library/AppRoot): back to the grid, copy / paste edits, duplicates
                val library = com.vitromedialab.dtdarkroom.ui.library.LocalDarkroomMenu.current
                for ((label, act) in library) item(label, act = act)
                if (library.isNotEmpty()) HorizontalDivider(color = Dt.line)
                item("open photo…", act = actions.openFile)
                item("open folder…", act = actions.openFolder)
                item("export…", has, actions.export)
                HorizontalDivider(color = Dt.line)
                item("write XMP sidecar…", has, actions.exportXmp)
                item("load XMP sidecar…", has, actions.importXmp)
                item("apply style (.dtstyle)…", has, actions.applyStyle)
                item("save edit as style…", has, actions.saveStyle)
                item("close photo", has, actions.closeImage)
                HorizontalDivider(color = Dt.line)
                item("about", act = actions.about)
                item("open source licenses", act = actions.licenses)
                item("diagnostics", act = actions.diagnostics)
            }
        }
    }
}

@Composable
private fun BarIcon(icon: ImageVector, label: String, enabled: Boolean = true, selected: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).padding(4.dp).clip(CircleShape)
            .background(if (selected) Dt.fill else Color.Transparent)
            .clickable(enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = if (enabled) Dt.text else Dt.textFaint, modifier = Modifier.size(22.dp)) }
}

private fun vectorIcon(name: String, path: String): ImageVector =
    ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.White))
        .build()

// Material Design icons (Apache 2.0): undo, redo, history
private val UndoIcon by lazy { vectorIcon("undo",
    "M12.5,8c-2.65,0 -5.05,0.99 -6.9,2.6L2,7v9h9l-3.62,-3.62c1.39,-1.16 3.16,-1.88 5.12,-1.88 3.54,0 6.55,2.31 " +
        "7.6,5.5l2.37,-0.78C21.08,11.03 17.15,8 12.5,8z") }
private val RedoIcon by lazy { vectorIcon("redo",
    "M18.4,10.6C16.55,8.99 14.15,8 11.5,8c-4.65,0 -8.58,3.03 -9.96,7.22L3.9,16c1.05,-3.19 4.05,-5.5 7.6,-5.5 " +
        "1.95,0 3.73,0.72 5.12,1.88L13,16h9V7l-3.6,3.6z") }
private val HistoryIcon by lazy { vectorIcon("history",
    "M13,3c-4.97,0 -9,4.03 -9,9L1,12l3.89,3.89 0.07,0.14L9,12L6,12c0,-3.87 3.13,-7 7,-7s7,3.13 7,7 -3.13,7 -7,7" +
        "c-1.93,0 -3.68,-0.79 -4.94,-2.06l-1.42,1.42C8.27,19.99 10.51,21 13,21c4.97,0 9,-4.03 9,-9s-4.03,-9 -9,-9z" +
        "M12,8v5l4.28,2.54 0.72,-1.21 -3.5,-2.08L13.5,8L12,8z") }

// ----------------------------------------------------------------- image frame

@Composable
private fun Viewport(vm: DarkroomViewModel, ui: DarkroomUi, onOpen: () -> Unit, modifier: Modifier) {
    val img = ui.image
    Box(modifier.clipToBounds().background(Dt.surround)) {
        if (img == null) {
            EmptyState(ui.engineStarting, onOpen, Modifier.fillMaxSize())
        } else {
            // the frame itself says what the processed image looks like now (crop, rotation, flip)
            val pv = ui.preview
            ImageViewport(
                preview = ui.preview, detail = ui.detail, detailRoi = ui.detailRoi,
                imageAspect = when {
                    pv != null && pv.height > 0 -> pv.width.toFloat() / pv.height
                    img.height > 0 -> img.width.toFloat() / img.height
                    else -> 1.5f
                },
                fullResWidth = if (ui.imageW > 0) ui.imageW else img.width.coerceAtLeast(1),
                crop = if (ui.cropEditing) CropBinding(ui.pipe["crop"]?.params, ui.cropRatio) { vm.setCrop(it) } else null,
                showBefore = ui.showBefore,
                onViewport = vm::setViewport, onDetail = vm::requestDetail, onDetailPending = vm::detailPending, onBefore = vm::setBefore,
                viewEpoch = ui.viewEpoch, initialZoom = ui.viewZoom, initialCx = ui.viewCx, initialCy = ui.viewCy,
                onView = vm::setView,
                modifier = Modifier.fillMaxSize(),
            )
            RenderStatus(ui.renderFit || ui.openingUri != null, ui.renderDetail, vm.renderProgress, Modifier.fillMaxSize(), opening = ui.openingUri != null)
        }
    }
}

/** First launch (and after "close photo"): nothing is opened automatically. */
@Composable
private fun EmptyState(starting: Boolean, onOpen: () -> Unit, modifier: Modifier) {
    Column(modifier.padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_launcher_monochrome), null, tint = Dt.textFaint, modifier = Modifier.size(96.dp))
        Text("no photo open", color = Dt.textDim, fontSize = 14.sp, modifier = Modifier.padding(bottom = 14.dp))
        // with nothing open the library is where photos come from: one tap back to it
        val toLibrary = com.vitromedialab.dtdarkroom.ui.library.LocalDarkroomMenu.current.firstOrNull { it.first.contains("library") }?.second
        if (toLibrary != null) Text("‹ library", color = Dt.on, fontSize = 15.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(bottom = 10.dp).clip(RoundedCornerShape(22.dp)).background(Dt.fill).clickable(onClick = toLibrary)
                .padding(horizontal = 24.dp, vertical = 12.dp))
        Text("open photo", color = Dt.on, fontSize = 15.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(RoundedCornerShape(22.dp)).background(Dt.fill).clickable(onClick = onOpen)
                .padding(horizontal = 24.dp, vertical = 12.dp))
        if (starting) Text("starting the darktable engine…", color = Dt.textFaint, fontSize = 12.sp,
            modifier = Modifier.padding(top = 12.dp))
    }
}

// ----------------------------------------------------------------- controls pane

@Composable
private fun ControlsPane(vm: DarkroomViewModel, ui: DarkroomUi, imeExtra: Dp, modifier: Modifier) {
    Column(modifier.background(Dt.panel).padding(bottom = imeExtra)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Dt.divider))
        ExportStatus(vm)
        EngineBanner(ui)
        if (ui.image == null) {
            NoPhotoPane(vm, ui, Modifier.weight(1f).fillMaxWidth())
        } else {
            ModuleStrip(vm, ui)
            Box(Modifier.fillMaxWidth().height(1.dp).background(Dt.divider))
            val active = ui.activeOp?.let { op -> ui.modules.firstOrNull { it.op == op } }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    ui.showHistory -> HistoryPanel(vm, ui, Modifier.fillMaxSize())
                    active != null -> key(active.op) {
                        Column(Modifier.fillMaxSize()) {
                            ModuleHeader(active, ui.pipe[active.op], vm, onCollapse = { vm.setActive(null) })
                            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                                ModuleBody(active, ui.pipe[active.op], vm, ui.dynamicChoices)
                            }
                        }
                    }
                    else -> IdlePanel(vm, ui, Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun NoPhotoPane(vm: DarkroomViewModel, ui: DarkroomUi, modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        if (ui.film.isNotEmpty()) Filmstrip(vm, ui, Modifier.fillMaxWidth().height(88.dp))
        Text(
            "Raw files from most cameras, plus JPEG, PNG and TIFF. Edits are darktable history: they " +
                "round-trip through XMP sidecars with desktop darktable. Everything stays on this phone.",
            color = Dt.textFaint, fontSize = 12.sp, lineHeight = 17.sp, textAlign = TextAlign.Start,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

/** Horizontal chips in darktable's display order, with an on/off dot. */
@Composable
private fun ModuleStrip(vm: DarkroomViewModel, ui: DarkroomUi) {
    val addSheet = remember { mutableStateOf(false) }
    if (addSheet.value) AddModuleSheet(ui, onDismiss = { addSheet.value = false }) { addSheet.value = false; vm.addModule(it) }
    LazyRow(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(horizontal = 8.dp),
    ) {
        item(key = "+add") {
            Box(
                Modifier.clip(RoundedCornerShape(16.dp)).border(1.dp, Dt.line, RoundedCornerShape(16.dp))
                    .clickable { addSheet.value = true }.padding(horizontal = 12.dp, vertical = 7.dp),
            ) { Text("+ module", color = Dt.textDim, fontSize = 13.sp) }
        }
        items(ui.shown, key = { it.op }) { m ->
            val sel = ui.activeOp == m.op
            val on = ui.pipe[m.op]?.enabled ?: false
            Row(
                Modifier.clip(RoundedCornerShape(16.dp))
                    .background(if (sel) Dt.fill else Dt.panelRaised)
                    .clickable { vm.setActive(m.op) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(if (on) Dt.on else Dt.off))
                Spacer(Modifier.width(7.dp))
                Text(m.name, color = if (sel) Dt.on else Dt.text, fontSize = 13.sp, maxLines = 1)
            }
        }
    }
}

/** Nothing active: the film strip (when a folder is open) and the module stack, darktable's order. */
@Composable
private fun IdlePanel(vm: DarkroomViewModel, ui: DarkroomUi, modifier: Modifier) {
    Column(modifier) {
        if (ui.film.isNotEmpty()) {
            Filmstrip(vm, ui, Modifier.fillMaxWidth().height(88.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Dt.divider))
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(ui.shown, key = { it.op }) { m -> ModuleRow(m, ui.pipe[m.op]?.enabled ?: false) { vm.setActive(m.op) } }
        }
    }
}

@Composable
private fun ModuleRow(m: ModuleSchema, on: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(44.dp).clickable(onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (on) Dt.on else Dt.off))
        Spacer(Modifier.width(12.dp))
        Text(m.name, color = if (on) Dt.text else Dt.textDim, fontSize = 14.sp, modifier = Modifier.weight(1f),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(m.group.label, color = Dt.textFaint, fontSize = 11.sp)
    }
}

// ----------------------------------------------------------------- filmstrip

@Composable
private fun Filmstrip(vm: DarkroomViewModel, ui: DarkroomUi, modifier: Modifier) {
    // keep the selected image (or the one being opened) in the middle of the strip
    val strip = androidx.compose.foundation.lazy.rememberLazyListState()
    val target = ui.openingUri ?: ui.currentUri
    val itemPx = with(LocalDensity.current) { 104.dp.roundToPx() }
    var centered by remember { mutableStateOf(false) }
    LaunchedEffect(target, ui.film.size) {
        val i = ui.film.indexOfFirst { it.uri == target }
        if (i < 0) return@LaunchedEffect
        // the strip has no size until it is laid out once
        val info = androidx.compose.runtime.snapshotFlow { strip.layoutInfo }.first { it.viewportEndOffset > it.viewportStartOffset }
        val off = -((info.viewportEndOffset - info.viewportStartOffset - itemPx) / 2 - info.beforeContentPadding)
        if (centered) strip.animateScrollToItem(i, off) else { strip.scrollToItem(i, off); centered = true }
    }
    LazyRow(
        modifier.padding(vertical = 8.dp),
        state = strip,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(horizontal = 8.dp),
    ) {
        items(ui.film, key = { it.uri.toString() }) { item ->
            val opening = item.uri == ui.openingUri
            val cur = if (ui.openingUri != null) opening else item.uri == ui.currentUri
            Box(
                Modifier.fillMaxHeight().width(104.dp).clip(RoundedCornerShape(4.dp))
                    .background(Dt.panelRaised)
                    .border(if (cur) 2.dp else 1.dp, if (cur) Dt.on else Dt.line, RoundedCornerShape(4.dp))
                    .clickable { vm.openUri(item.uri) },
            ) {
                item.thumb?.let {
                    Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
                Text(item.name, color = Dt.textDim, fontSize = 10.sp, maxLines = 1,
                    modifier = Modifier.align(Alignment.BottomStart).background(Dt.scrim).padding(3.dp))
                if (opening) Box(Modifier.fillMaxSize().background(Dt.scrim), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.CircularProgressIndicator(Modifier.size(22.dp), color = Dt.on, strokeWidth = 2.dp)
                }
            }
        }
    }
}

// ----------------------------------------------------------------- history

@Composable
private fun HistoryPanel(vm: DarkroomViewModel, ui: DarkroomUi, modifier: Modifier) {
    Column(modifier) {
        Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("history", color = Dt.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            PaneButton("compress") { vm.compress() }
            PaneButton("close") { vm.toggleHistory() }
        }
        // darktable lists newest first; item 0 is "original"
        LazyColumn(Modifier.weight(1f)) {
            val rows = ui.history.items.withIndex().reversed().toList()
            itemsIndexed(rows, key = { _, r -> r.index }) { _, (i, item) ->
                val active = i < ui.history.end
                val isTop = i == ui.history.end - 1
                Row(
                    Modifier.fillMaxWidth().clickable { vm.jumpTo(i + 1) }
                        .background(if (isTop) Dt.fill else Dt.panel)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${i + 1}", color = Dt.textFaint, fontSize = 11.sp, modifier = Modifier.width(28.dp))
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (item.enabled) Dt.on else Dt.off))
                    Spacer(Modifier.width(10.dp))
                    Text(item.label, color = if (active) Dt.text else Dt.textFaint, fontSize = 13.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (i == ui.history.baseline - 1) Text("as opened", color = Dt.textFaint, fontSize = 10.sp)
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().clickable { vm.jumpTo(0) }
                        .background(if (ui.history.end == 0) Dt.fill else Dt.panel)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) { Text("0   original", color = Dt.textDim, fontSize = 13.sp) }
            }
        }
    }
}

@Composable
private fun PaneButton(label: String, onClick: () -> Unit) {
    Text(label, color = Dt.text, fontSize = 13.sp,
        modifier = Modifier.padding(horizontal = 2.dp).clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp))
}

// ----------------------------------------------------------------- status

/** Only when something is wrong (fake engine, GPU requested but unavailable). Tap to hide. */
@Composable
private fun EngineBanner(ui: DarkroomUi) {
    var hidden by remember(ui.banner) { mutableStateOf(false) }
    val b = ui.banner ?: return
    if (hidden) return
    Row(
        Modifier.fillMaxWidth().background(Dt.panelRaised).clickable { hidden = true }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(b, color = Dt.text, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 3,
            overflow = TextOverflow.Ellipsis)
        Text("hide", color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun ExportStatus(vm: DarkroomViewModel) {
    val ex by vm.exportState.collectAsStateWithLifecycle()
    ExportBar(ex, onCancel = vm::cancelExport)
}

/**
 * Render status over the image: a thin bar along the top edge (determinate when the engine
 * reports dte_render_progress) and a chip with a spinner in the top right corner, shown while
 * the frame on screen does not reflect the latest edit or view yet. Neutral grey. Appears after
 * 80 ms so a cached frame does not flash it; hides as soon as the frame is up to date.
 */
@Composable
private fun RenderStatus(fit: Boolean, detail: Boolean, progress: StateFlow<Float>, modifier: Modifier, opening: Boolean = false) {
    val busy = fit || detail
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(busy) { if (busy) { kotlinx.coroutines.delay(80); shown = true } else shown = false }
    if (!shown || !busy) return
    val pRaw by progress.collectAsStateWithLifecycle()
    val p = if (opening) -1f else pRaw   // opening has no percentage yet
    Box(modifier) {
        val bar = Modifier.align(Alignment.TopCenter).fillMaxWidth().height(2.dp)
        if (p >= 0f) LinearProgressIndicator(progress = { p.coerceIn(0f, 1f) }, modifier = bar,
            color = Dt.textDim, trackColor = Dt.track, drawStopIndicator = {})
        else LinearProgressIndicator(modifier = bar, color = Dt.textDim, trackColor = Dt.track)
        Row(
            Modifier.align(Alignment.TopEnd).padding(8.dp).clip(RoundedCornerShape(12.dp))
                .background(Dt.scrim).padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(12.dp), color = Dt.textDim, strokeWidth = 1.5.dp, trackColor = Dt.track)
            Text(when {
                opening -> "opening"
                fit && detail -> "preview + detail"
                detail -> "detail"
                else -> "preview"
            } + if (p >= 0f) " ${(p * 100).toInt()}%" else "", color = Dt.textDim, fontSize = 11.sp,
                modifier = Modifier.padding(start = 6.dp))
        }
    }
}
