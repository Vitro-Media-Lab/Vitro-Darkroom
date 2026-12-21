package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.engine.Choice
import com.vitromedialab.dtdarkroom.engine.HistoryMerge
import com.vitromedialab.dtdarkroom.engine.ModuleSchema
import com.vitromedialab.dtdarkroom.engine.ModuleState
import com.vitromedialab.dtdarkroom.engine.ParamField
import com.vitromedialab.dtdarkroom.engine.ParamValue
import com.vitromedialab.dtdarkroom.engine.ParamValues
import com.vitromedialab.dtdarkroom.engine.Section
import com.vitromedialab.dtdarkroom.engine.SpektraStocks
import com.vitromedialab.dtdarkroom.engine.TempTint
import com.vitromedialab.dtdarkroom.engine.bool
import com.vitromedialab.dtdarkroom.engine.enumValue
import com.vitromedialab.dtdarkroom.engine.float
import com.vitromedialab.dtdarkroom.engine.hash
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlin.math.abs
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu

/** Header row shared by every module: name, on/off, reset. */
@Composable
fun ModuleHeader(schema: ModuleSchema, state: ModuleState?, vm: DarkroomViewModel, onCollapse: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().background(Dt.panel).padding(start = 14.dp, end = 4.dp).height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(schema.name + (state?.multiName?.takeIf { it.isNotBlank() }?.let { "  •  $it" } ?: ""),
            color = Dt.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).let { m -> onCollapse?.let { m.clickable { it() } } ?: m })
        var presets by remember { mutableStateOf(false) }
        if (presets) PresetsDialog(schema, vm) { presets = false }
        if (vm.features.presets) IconButton(onClick = { presets = true }) {
            Icon(Icons.Default.Menu, "presets of ${schema.name}", tint = Dt.textDim)
        }
        if (!schema.alwaysOn) IconButton(onClick = { vm.removeModule(schema.op) }) {
            Icon(Icons.Default.Close, "remove ${schema.name} from the active modules", tint = Dt.textDim)
        }
        IconButton(onClick = { vm.resetModule(schema.op) }) {
            Icon(Icons.Default.Refresh, "reset ${schema.name}", tint = Dt.textDim)
        }
        Switch(
            checked = state?.enabled ?: false,
            onCheckedChange = { vm.toggleEnabled(schema.op) },
            enabled = !schema.alwaysOn,
            colors = neutralSwitch(),
        )
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
fun neutralSwitch() = SwitchDefaults.colors(
    checkedThumbColor = Dt.on, checkedTrackColor = Dt.fill, checkedBorderColor = Dt.fill,
    uncheckedThumbColor = Dt.textDim, uncheckedTrackColor = Dt.track, uncheckedBorderColor = Dt.line,
    disabledCheckedThumbColor = Dt.textDim, disabledCheckedTrackColor = Dt.track,
)

/** Body of the active module: picks the dedicated panel or the generic one. */
@Composable
fun ModuleBody(schema: ModuleSchema, state: ModuleState?, vm: DarkroomViewModel, choices: Map<String, List<Choice>>) {
    val values = state?.params ?: schema.defaults()
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        when (schema.op) {
            "spektrafilm" -> SpektrafilmPanel(schema, values, vm, choices)
            "temperature" -> { WhiteBalanceHeader(vm); GenericPages(schema, values, vm) }
            "crop" -> { CropAspects(vm); GenericPages(schema, values, vm) }
            "rgbcurve" -> { GenericPages(schema, values, vm); RgbCurvePanel(values, vm) }
            "colorzones" -> { GenericPages(schema, values, vm); ColorZonesPanel(values, vm) }
            "rgblevels" -> { GenericPages(schema, values, vm); RgbLevelsPanel(values, vm) }
            else -> GenericPages(schema, values, vm)
        }
        Spacer(Modifier.height(24.dp))
    }
}

// --------------------------------------------------------------------------
// generic schema-driven panel
// --------------------------------------------------------------------------

@Composable
fun GenericPages(schema: ModuleSchema, values: ParamValues, vm: DarkroomViewModel) {
    var page by rememberSaveable(schema.op) { mutableStateOf(0) }
    if (schema.pages.size > 1) {
        TabStrip(schema.pages.map { it.title }, page) { page = it }
    }
    val p = schema.pages[page.coerceIn(0, schema.pages.size - 1)]
    p.toggle?.let { t -> BoolRow(schema.field(t) as ParamField.BoolField, values, schema, vm) }
    val pageOn = p.toggle?.let { values.bool(it, true) } ?: true
    for (s in p.sections) SectionBlock(schema, s, values, vm, enabled = pageOn)
}

@Composable
fun TabStrip(titles: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        titles.forEachIndexed { i, t ->
            val sel = i == selected
            Box(
                Modifier.clip(RoundedCornerShape(16.dp))
                    .background(if (sel) Dt.fill else Dt.panelRaised)
                    .clickable { onSelect(i) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) { Text(t, color = if (sel) Dt.on else Dt.textDim, fontSize = 13.sp) }
        }
    }
}

private val collapsedState = mutableStateMapOf<String, Boolean>()

@Composable
fun SectionBlock(schema: ModuleSchema, section: Section, values: ParamValues, vm: DarkroomViewModel, enabled: Boolean = true) {
    val key = "${schema.op}/${section.title}"
    val collapsed = collapsedState[key] ?: section.collapsedByDefault
    if (section.title.isNotEmpty()) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(4.dp))
                .background(Dt.panelRaised).clickable { collapsedState[key] = !collapsed }
                .padding(start = 10.dp, end = 2.dp).heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (collapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp, null, tint = Dt.textDim)
            Spacer(Modifier.width(6.dp))
            Text(section.title, color = Dt.textDim, fontSize = 13.sp, modifier = Modifier.weight(1f))
            section.toggle?.let { t ->
                Switch(checked = values.bool(t), colors = neutralSwitch(),
                    onCheckedChange = { vm.setParam(schema.op, t, ParamValue.B(it), HistoryMerge.NEW_ITEM) })
            }
        }
    }
    if (!collapsed || section.title.isEmpty()) {
        val secOn = enabled && (section.toggle?.let { values.bool(it) } ?: true)
        for (name in section.fields) {
            if (!schema.isVisible(name, values)) continue
            val f = schema.field(name) ?: continue
            FieldControl(schema, f, values, vm, secOn)
        }
    }
}

@Composable
fun FieldControl(schema: ModuleSchema, f: ParamField, values: ParamValues, vm: DarkroomViewModel, enabled: Boolean = true) {
    // color calibration's custom illuminant: hue/chroma like darkroom instead of raw CIE x/y
    if (schema.op == "channelmixerrgb" && (f.name == "x" || f.name == "y")) {
        if (f.name == "x") CustomIlluminantControls(schema.op, values, vm, enabled)
        return
    }
    when (f) {
        is ParamField.FloatField -> ParamSlider(
            label = f.label, value = values.float(f.name, f.defaultValue), default = f.defaultValue,
            min = f.min, max = f.max, softMin = f.softMin, softMax = f.softMax,
            factor = f.factor, digits = f.digits, unit = f.unit, enabled = enabled,
        ) { vm.setParam(schema.op, f.name, ParamValue.F(it)) }

        is ParamField.IntField -> ParamSlider(
            label = f.label, value = values.float(f.name, f.defaultValue.toFloat()), default = f.defaultValue.toFloat(),
            min = f.min.toFloat(), max = f.max.toFloat(), softMin = f.min.toFloat(),
            softMax = minOf(f.max.toFloat(), maxOf(f.defaultValue * 2f, f.min + 32f)),
            unit = f.unit, integer = true, enabled = enabled,
        ) { vm.setParam(schema.op, f.name, ParamValue.I(it.toInt())) }

        is ParamField.BoolField -> BoolRow(f, values, schema, vm, enabled)

        is ParamField.EnumField -> ChoiceRow(f.label, f.choices, values.enumValue(f.name, f.defaultValue), enabled) {
            vm.setParam(schema.op, f.name, ParamValue.E(it), HistoryMerge.NEW_ITEM)
        }

        is ParamField.HashChoiceField, is ParamField.HiddenField -> Unit
    }
}

@Composable
fun BoolRow(f: ParamField.BoolField, values: ParamValues, schema: ModuleSchema, vm: DarkroomViewModel, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(f.label, color = if (enabled) Dt.text else Dt.textFaint, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(checked = values.bool(f.name, f.defaultValue), enabled = enabled, colors = neutralSwitch(),
            onCheckedChange = { vm.setParam(schema.op, f.name, ParamValue.B(it), HistoryMerge.NEW_ITEM) })
    }
}

@Composable
fun ChoiceRow(label: String, choices: List<Choice>, value: Int, enabled: Boolean = true, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 3.dp).height(44.dp).clip(RoundedCornerShape(4.dp))
                .background(Dt.track).clickable(enabled) { open = true }.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = if (enabled) Dt.text else Dt.textFaint, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Text(choices.firstOrNull { it.value == value }?.label ?: "?", color = Dt.text, fontSize = 13.sp,
                fontWeight = FontWeight.Medium, maxLines = 1)
            Icon(Icons.Default.KeyboardArrowDown, null, tint = Dt.textDim)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Dt.panelRaised) {
            for (c in choices) DropdownMenuItem(
                text = { Text(c.label, color = if (c.value == value) Dt.on else Dt.text) },
                onClick = { open = false; onPick(c.value) },
            )
        }
    }
}

// --------------------------------------------------------------------------
// spektrafilm
// --------------------------------------------------------------------------

private enum class Picker { NONE, FILM, PAPER }

@Composable
fun SpektrafilmPanel(schema: ModuleSchema, values: ParamValues, vm: DarkroomViewModel, choices: Map<String, List<Choice>>) {
    var picker by remember { mutableStateOf(Picker.NONE) }
    val films = choices["spektrafilm.film_hash"].orEmpty()
    val papers = choices["spektrafilm.paper_hash"].orEmpty()
    val filmHash = values.hash("film_hash")
    val film = films.firstOrNull { it.value == filmHash.toInt() } ?: films.firstOrNull()
    val scan = values.bool("scan_film")
    val paperHash = values.hash("paper_hash")
    val paperLabel = when {
        scan -> "none (scan the film)"
        paperHash == 0u -> "auto (film's target print)"
        else -> papers.firstOrNull { it.value == paperHash.toInt() }?.label ?: "unknown paper"
    }

    when (picker) {
        Picker.FILM -> {
            StockPicker("film stock", films, film?.value, onClose = { picker = Picker.NONE }) { c ->
                // positive stocks are scanned, as _film_changed() does in the GTK module
                val slide = c.group == SpektraStocks.Kind.POSITIVE.label || c.group?.startsWith("positive") == true
                val upd = mutableMapOf<String, ParamValue>("film_hash" to ParamValue.H(c.value.toUInt()))
                if (slide) {
                    upd["scan_film"] = ParamValue.B(true)
                    upd["scan_black_correction"] = ParamValue.B(true)
                    upd["scan_white_correction"] = ParamValue.B(true)
                }
                vm.setParams(schema.op, upd, HistoryMerge.NEW_ITEM)
                picker = Picker.NONE
            }
            return
        }
        Picker.PAPER -> {
            val all = listOf(Choice(0, "auto (film's target print)", "follow the film"),
                Choice(-2, "none (scan the film)", "follow the film")) + papers
            val sel = if (scan) -2 else paperHash.toInt()
            StockPicker("print paper", all, sel, onClose = { picker = Picker.NONE }) { c ->
                val upd = if (c.value == -2) mapOf("scan_film" to ParamValue.B(true))
                else mapOf("scan_film" to ParamValue.B(false), "paper_hash" to ParamValue.H(c.value.toUInt()))
                vm.setParams(schema.op, upd, HistoryMerge.NEW_ITEM)
                picker = Picker.NONE
            }
            return
        }
        Picker.NONE -> Unit
    }

    // header: the two choices that define the look, then the format
    StockButton("film stock", film?.label ?: "first available", listOfNotNull(film?.group, film?.detail).joinToString(" · ")) {
        picker = Picker.FILM
    }
    StockButton("print paper", paperLabel, null) { picker = Picker.PAPER }
    FormatChips(schema, values, vm)

    GenericPages(schema, values, vm)
}

@Composable
private fun StockButton(label: String, value: String, detail: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(6.dp))
            .background(Dt.panelRaised).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Dt.textDim, fontSize = 11.sp)
            Text(value, color = Dt.on, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            if (!detail.isNullOrEmpty()) Text(detail, color = Dt.textDim, fontSize = 12.sp)
        }
        Icon(Icons.Default.KeyboardArrowDown, null, tint = Dt.textDim)
    }
}

/** Full-panel picker grouped by stock kind: big targets, no tiny combobox. */
@Composable
private fun StockPicker(title: String, choices: List<Choice>, selected: Int?, onClose: () -> Unit, onPick: (Choice) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Dt.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Text("done", color = Dt.textDim, fontSize = 14.sp, modifier = Modifier.clickable(onClick = onClose).padding(10.dp))
    }
    var q by remember { mutableStateOf("") }
    androidx.compose.foundation.text.BasicTextField(q, { q = it }, singleLine = true,
        cursorBrush = androidx.compose.ui.graphics.SolidColor(Dt.text),
        textStyle = androidx.compose.ui.text.TextStyle(color = Dt.text, fontSize = 15.sp),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(Dt.panelRaised).padding(12.dp),
        decorationBox = { inner -> if (q.isEmpty()) Text("search ${choices.size}", color = Dt.textFaint, fontSize = 15.sp); inner() })
    val shown = choices.filter { c -> q.isBlank() || c.label.contains(q.trim(), true) || c.detail?.contains(q.trim(), true) == true ||
        c.group?.contains(q.trim(), true) == true }
    for ((group, items) in shown.groupBy { it.group ?: "" }) {
        if (group.isNotEmpty()) Text(group, color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
        for (c in items) {
            val sel = c.value == selected
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(6.dp))
                    .background(if (sel) Dt.fill else Dt.panelRaised)
                    .clickable { onPick(c) }.padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (sel) Dt.on else Dt.off))
                Spacer(Modifier.width(10.dp))
                Text(c.label, color = if (sel) Dt.on else Dt.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
                c.detail?.let { Text(it, color = Dt.textDim, fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun FormatChips(schema: ModuleSchema, values: ParamValues, vm: DarkroomViewModel) {
    val presets = schema.valuePresets["film_format_mm"].orEmpty()
    val mm = values.float("film_format_mm", 36f)
    val match = presets.indexOfFirst { abs(it.second - mm) < 0.01f }
    var custom by remember { mutableStateOf(match < 0) }
    Text("format", color = Dt.textDim, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp, start = 2.dp))
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        presets.forEachIndexed { i, (label, v) ->
            Chip(label, selected = i == match && !custom) {
                custom = false
                vm.setParam(schema.op, "film_format_mm", ParamValue.F(v), HistoryMerge.NEW_ITEM)
            }
        }
        Chip("custom", selected = custom || match < 0) { custom = true }
    }
    if (custom || match < 0) {
        (schema.field("film_format_mm") as? ParamField.FloatField)?.let { FieldControl(schema, it, values, vm) }
    }
}

@Composable
fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(14.dp))
            .background(if (selected) Dt.fill else Dt.panelRaised)
            .border(1.dp, if (selected) Dt.fill else Dt.line, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp),
    ) { Text(label, color = if (selected) Dt.on else Dt.textDim, fontSize = 12.sp) }
}

// --------------------------------------------------------------------------
// white balance: temperature / tint are views of the channel coefficients
// --------------------------------------------------------------------------

@Composable
private fun WhiteBalanceHeader(vm: DarkroomViewModel) {
    val tt = vm.tempTint() ?: return
    val asShot = vm.asShotTempTint() ?: tt
    ParamSlider("temperature", tt.kelvin, asShot.kelvin, 1901f, 25000f, 2000f, 12000f, digits = 0, unit = " K") {
        vm.setTempTint(TempTint(it, tt.tint))
    }
    ParamSlider("tint", tt.tint, asShot.tint, 0.135f, 2.326f, 0.5f, 1.5f, digits = 3) {
        vm.setTempTint(TempTint(tt.kelvin, it))
    }
    Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Chip("as shot", selected = abs(tt.kelvin - asShot.kelvin) < 1f && abs(tt.tint - asShot.tint) < 0.001f) {
            vm.setTempTint(asShot)
        }
    }
}

/** Aspect presets for the crop frame (darktable's list, landscape; "flip" turns them portrait). */
@Composable
private fun CropAspects(vm: DarkroomViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val r = ui.cropRatio
    val imageRatio = if (ui.imageW > 0 && ui.imageH > 0) ui.imageW.toFloat() / ui.imageH else 1.5f
    val presets = listOf("free" to 0f, "original" to imageRatio, "square" to 1f, "3:2" to 1.5f, "4:3" to 4f / 3f,
        "5:4" to 1.25f, "7:5" to 1.4f, "16:9" to 16f / 9f, "2:1" to 2f, "65:24" to 65f / 24f)
    Text("drag the frame on the image: corners and edges resize, inside moves", color = Dt.textDim, fontSize = 12.sp,
        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        for ((label, v) in presets) {
            val sel = if (v == 0f) r == 0f else abs(r - v) < 1e-3f || abs(r - 1f / v) < 1e-3f
            Chip(label, sel) { vm.setCropRatio(if (r > 0f && r < 1f && v > 0f) 1f / v else v) }
        }
        Chip("flip", false) { if (r > 0f) vm.setCropRatio(1f / r) }
    }
}

/** darktable's presets for a module (built-in first). Ones darktable would hide for this image
 *  (raw / non-raw filter) are marked but can still be applied. */
@Composable
private fun PresetsDialog(schema: ModuleSchema, vm: DarkroomViewModel, onDismiss: () -> Unit) {
    var list by remember { mutableStateOf<List<com.vitromedialab.dtdarkroom.engine.ModulePreset>?>(null) }
    androidx.compose.runtime.LaunchedEffect(schema.op) { list = vm.presets(schema.op) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss, containerColor = Dt.panelRaised,
        title = { Text("${schema.name} presets", color = Dt.text) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                val l = list
                when {
                    l == null -> Text("loading", color = Dt.textDim)
                    l.isEmpty() -> Text("no presets for this module", color = Dt.textDim)
                    else -> for (p in l) Text(
                        p.path.joinToString(" / ") + (if (!p.builtin) "  (yours)" else "") +
                            (if (!p.applicable) "  (not meant for this image)" else ""),
                        color = if (p.applicable) Dt.text else Dt.textDim, fontSize = 15.sp,
                        modifier = Modifier.fillMaxWidth().clickable { vm.applyPreset(schema.op, p.name); onDismiss() }
                            .padding(vertical = 10.dp))
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onDismiss) { Text("close", color = Dt.textDim) } },
    )
}
