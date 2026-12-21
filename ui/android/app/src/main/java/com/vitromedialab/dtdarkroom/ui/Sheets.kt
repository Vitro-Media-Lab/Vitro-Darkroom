package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.AppInfo
import com.vitromedialab.dtdarkroom.ui.theme.Dt

/** The full module list (everything this darktable build offers), grouped, searchable. */
@Composable
fun AddModuleSheet(ui: DarkroomUi, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var q by remember { mutableStateOf("") }
    val shown = ui.shown.map { it.op }.toSet()
    val list = ui.modules.filter { q.isBlank() || it.name.contains(q.trim(), true) || it.op.contains(q.trim(), true) }
        .sortedWith(compareBy({ it.group.ordinal }, { it.name.lowercase() }))
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Dt.panelRaised,
        title = { Text("modules", color = Dt.text) },
        text = {
            Column {
                BasicTextField(q, { q = it }, singleLine = true, cursorBrush = SolidColor(Dt.text),
                    textStyle = TextStyle(color = Dt.text, fontSize = 15.sp),
                    modifier = Modifier.fillMaxWidth().background(Dt.panel).padding(10.dp),
                    decorationBox = { inner -> if (q.isEmpty()) Text("search", color = Dt.textFaint, fontSize = 15.sp); inner() })
                LazyColumn(Modifier.heightIn(max = 420.dp).padding(top = 6.dp)) {
                    var last: String? = null
                    for (m in list) {
                        if (m.group.label != last) {
                            last = m.group.label
                            item(key = "g-${m.group}") {
                                Text(m.group.label, color = Dt.textFaint, fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
                            }
                        }
                        item(key = m.op) {
                            val on = ui.pipe[m.op]?.enabled == true
                            Text(m.name + when { on -> "  (on)"; m.op in shown -> "  (listed)"; else -> "" },
                                color = if (m.op in shown) Dt.textDim else Dt.text, fontSize = 15.sp,
                                modifier = Modifier.fillMaxWidth().clickable { onPick(m.op) }.padding(vertical = 9.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("close", color = Dt.textDim) } },
    )
}

/** Version, engine, what this app does not do (stated, not hidden), licenses, diagnostics. */
@Composable
fun AboutDialog(ui: DarkroomUi, onDismiss: () -> Unit, onLicenses: () -> Unit, onDiagnostics: () -> Unit) {
    val ctx = LocalContext.current
    val version = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Dt.panelRaised,
        title = { Text("${AppInfo.NAME} $version", color = Dt.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                @Composable fun P(t: String, dim: Boolean = true) =
                    Text(t, color = if (dim) Dt.textDim else Dt.text, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp))
                P("darktable's own processing engine (headless), on this phone. Edits are darktable history and " +
                    "round-trip through XMP sidecars with desktop darktable.")
                P("engine: ${ui.backend?.label ?: "starting"}, ${ui.modules.size} modules available")
                P("No network access, no accounts, no analytics. Photos and edits stay on this phone.")
                P("Not in this app:", dim = false)
                for (t in listOf(
                    "drawn and parametric masks (modules apply to the whole image)",
                    "retouch, liquify and spot removal",
                    "HDR merge and panorama",
                    "tone equalizer masking view (its band sliders and mask settings are here)",
                    "GPU processing by default (it can be switched on in diagnostics)",
                )) P("- $t")
                P("${AppInfo.NAME} is free software under the GNU GPL v3 or later, built on darktable (GPL v3). " +
                    "spektrafilm profiles: Andrea Volpato, CC BY-SA 4.0. Lensfun database: CC BY-SA 3.0.")
                P(AppInfo.PUBLISHER)
                Row(Modifier.padding(top = 4.dp)) {
                    TextButton(onLicenses) { Text("open source licenses", color = Dt.text) }
                    TextButton(onDiagnostics) { Text("diagnostics", color = Dt.textDim) }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("close", color = Dt.textDim) } },
    )
}
