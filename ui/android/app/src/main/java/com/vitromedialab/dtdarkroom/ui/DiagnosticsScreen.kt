package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.AppInfo
import com.vitromedialab.dtdarkroom.crash.CrashReporter
import com.vitromedialab.dtdarkroom.crash.NativeCrash
import com.vitromedialab.dtdarkroom.engine.CompareResult
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * What Elijah checks on the phone: which backend runs, what the Vulkan driver
 * offers (the features the clspv kernels need), memory, and a GPU vs CPU render of
 * the same image with timings and the largest per-channel difference.
 */
@Composable
fun DiagnosticsScreen(vm: DarkroomViewModel, ui: DarkroomUi, d: DiagUi, modifier: Modifier) {
    Column(modifier.background(Dt.panel)) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("diagnostics", color = Dt.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text("refresh", color = Dt.textDim, fontSize = 13.sp,
                modifier = Modifier.clickable { vm.openDiagnostics() }.padding(12.dp))
            Text("close", color = Dt.textDim, fontSize = 13.sp,
                modifier = Modifier.clickable { vm.closeDiagnostics() }.padding(12.dp))
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
            LastCrash()
            Heading("engine")
            Kv("backend", ui.backend?.label ?: "starting")
            if (ui.gpuName.isNotEmpty()) Kv("dtvk device", ui.gpuName)
            ui.banner?.let { Line(it) }
            ui.engineDetails.forEach { Line(it) }

            Heading("session")
            d.session.forEach { (k, v) -> Kv(k, v) }

            Heading("memory")
            val m = d.memory
            Kv("device RAM", "${m.availMb} MB free of ${m.totalMb} MB${if (m.lowMemory) "  (LOW)" else ""}")
            Kv("low-memory threshold", "${m.thresholdMb} MB")
            Kv("app RSS", "${m.appRssMb} MB  (native heap ${m.nativeHeapMb} MB)")
            Kv("app Java heap", "${m.javaHeapMb} of ${m.javaMaxMb} MB  (class ${m.memoryClassMb} / large ${m.largeMemoryClassMb})")

            Heading("vulkan")
            VulkanReport(d.vulkanJson)

            Heading("GPU vs CPU render")
            Line("image: ${d.testImage ?: "no test image packaged; uses the open image"}, preset applied, 1024 px fit")
            Row(Modifier.padding(vertical = 8.dp)) {
                Text(
                    if (d.running) "running…" else "run test",
                    color = Dt.on, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                        .clickable(enabled = !d.running) { vm.runGpuCpuCompare() }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
            d.result?.let { CompareView(it) }
            NativeFmaToggle()
            ForceCpuToggle()
            DiffstatToggle()
            LogView()
            Spacer(Modifier.height(40.dp))
        }
    }
}

/**
 * Report last crash: the newest local report (Kotlin exception or native signal) written by
 * CrashReporter / libdtjni crash.c. Shown and copied by hand; nothing is sent anywhere.
 */
@Composable
private fun LastCrash() {
    val ctx = LocalContext.current
    var report by remember { mutableStateOf(CrashReporter.last(ctx)) }
    var full by remember { mutableStateOf(false) }
    Heading("last crash")
    TestCrash()
    val r = report
    if (r == null) { Line("no crash recorded"); return }
    Kv(if (r.kind == "native") "native crash" else "app exception", CrashReporter.stamp(r.time))
    Row(Modifier.padding(vertical = 8.dp)) {
        for ((label, act) in listOf<Pair<String, () -> Unit>>(
            "copy report" to {
                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("${AppInfo.NAME} crash report", r.text))
            },
            (if (full) "less" else "show all") to { full = !full },
            "clear" to { CrashReporter.clear(ctx); report = null },
        )) {
            Text(label, color = Dt.on, fontSize = 14.sp,
                modifier = Modifier.padding(end = 10.dp).clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                    .clickable(onClick = act).padding(horizontal = 14.dp, vertical = 10.dp))
        }
    }
    val lines = r.text.lines()
    Text((if (full) lines else lines.take(40)).joinToString("\n") + if (!full && lines.size > 40) "\n…" else "",
        color = Dt.textDim, fontSize = 10.sp, fontFamily = FontFamily.Monospace, lineHeight = 12.sp)
}

/** Checks the crash catchers on the phone: crashes the app on purpose, after a confirmation. */
@Composable
private fun TestCrash() {
    var ask by remember { mutableStateOf<String?>(null) }
    Row(Modifier.padding(bottom = 4.dp)) {
        for (kind in listOf("app", "native")) Text("test $kind crash", color = Dt.textDim, fontSize = 12.sp,
            modifier = Modifier.padding(end = 10.dp).clip(RoundedCornerShape(6.dp)).background(Dt.panelRaised)
                .clickable { ask = kind }.padding(horizontal = 12.dp, vertical = 8.dp))
    }
    ask?.let { kind ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { ask = null }, containerColor = Dt.panelRaised,
            title = { Text("crash the app now?", color = Dt.text) },
            text = { Text("Closes the app with a $kind crash, to check that the next launch shows its report " +
                "here. Unsaved changes since the app was last in the background are lost.", color = Dt.textDim) },
            confirmButton = { androidx.compose.material3.TextButton({
                ask = null
                if (kind == "native") NativeCrash.nativeTestCrash()
                else throw IllegalStateException("test crash from diagnostics")
            }) { Text("crash", color = Dt.text) } },
            dismissButton = { androidx.compose.material3.TextButton({ ask = null }) { Text("cancel", color = Dt.textDim) } },
        )
    }
}

/** Run darktable on the CPU even with Vulkan available. Takes effect when the app restarts. */
@Composable
private fun ForceCpuToggle() {
    val ctx = LocalContext.current
    val flag = remember { File(ctx.filesDir, "use_gpu") }
    var on by remember { mutableStateOf(flag.exists()) }
    Heading("processing device")
    Line(if (on) "GPU (Vulkan, experimental): on. Known to lose the device in spektrafilm on Adreno 619."
         else "CPU (default). The Vulkan backend is experimental.")
    Row(Modifier.padding(vertical = 8.dp)) {
        Text(
            if (on) "use CPU (restart app)" else "try GPU (restart app)",
            color = Dt.on, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                .clickable {
                    if (on) flag.delete() else runCatching { flag.writeText("1") }
                    on = flag.exists()
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** darktable --opencl-diffstat: each GPU module is rerun on the CPU and the difference logged. */
@Composable
private fun DiffstatToggle() {
    val ctx = LocalContext.current
    val flag = remember { File(ctx.filesDir, "cl_diffstat") }
    var on by remember { mutableStateOf(flag.exists()) }
    Heading("per-module GPU check")
    Line(if (on) "ON: each GPU module is checked against the CPU (slow). Look for \"OpenCL diff stats\" in the log."
         else "OFF")
    Row(Modifier.padding(vertical = 8.dp)) {
        Text(
            if (on) "turn off (restart app)" else "turn on (restart app)",
            color = Dt.on, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                .clickable {
                    if (on) flag.delete() else runCatching { flag.writeText("1") }
                    on = flag.exists()
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** Tail of darktable's own output (-d perf -d opencl): per-module time and device, errors. */
@Composable
private fun LogView() {
    val ctx = LocalContext.current
    val file = remember { File(ctx.cacheDir, "darktable.log") }
    var text by remember { mutableStateOf(readTail(file, 200)) }
    Heading("darktable log")
    Row(Modifier.padding(vertical = 8.dp)) {
        Text(
            "refresh", color = Dt.on, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                .clickable { text = readTail(file, 200) }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            "copy full log", color = Dt.on, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                .clickable {
                    val all = readTail(file, 4000)
                    val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("darktable log", all))
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            "clear", color = Dt.on, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                .clickable { runCatching { file.writeText("") }; text = "" }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
    Text(text.ifEmpty { "(empty)" }, color = Dt.textDim, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
        lineHeight = 12.sp)
}

private fun readTail(f: File, lines: Int): String = runCatching {
    if (!f.isFile) return@runCatching ""
    val all = f.readLines()
    all.takeLast(lines).joinToString("\n")
}.getOrDefault("")

/** Switch spektrafilm to the native-fma kernels. Takes effect when the app restarts. */
@Composable
private fun NativeFmaToggle() {
    val ctx = LocalContext.current
    val flag = remember { File(ctx.filesDir, "dtvk_native_fma") }
    var on by remember { mutableStateOf(flag.exists()) }
    Heading("spektrafilm GPU math")
    Line(if (on) "native fma: ON. Gave wrong output on Adreno 619; check max diff."
         else "native fma: OFF (exact software fma). Only matters when the GPU is on.")
    Row(Modifier.padding(vertical = 8.dp)) {
        Text(
            if (on) "turn off (restart app)" else "turn on (restart app)",
            color = Dt.on, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Dt.fill)
                .clickable {
                    if (on) flag.delete() else runCatching { flag.writeText("1") }
                    on = flag.exists()
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun CompareView(r: CompareResult) {
    r.error?.let { Line("error: $it") }
    if (r.width > 0) Kv("size", "${r.width} x ${r.height}")
    r.gpuColdMs?.let { Kv("GPU render, first run", "$it ms  (includes compiling uncached kernels)") }
    r.gpuMs?.let { Kv("GPU render, warm", "$it ms") }
    r.cpuMs?.let { Kv("CPU render", "$it ms") }
    if (r.gpuMs != null && r.cpuMs != null && r.gpuMs > 0)
        Kv("speedup", String.format(Locale.US, "%.2fx", r.cpuMs.toDouble() / r.gpuMs))
    r.diff?.let {
        Kv("max diff", "${it.maxDiff} / 255  ${if (it.maxDiff <= 2) "(match)" else if (it.maxDiff <= 8) "(close)" else "(MISMATCH)"}")
        Kv("mean diff", String.format(Locale.US, "%.3f", it.meanDiff))
        Kv("pixels off by > 2", String.format(Locale.US, "%d of %d (%.3f%%)", it.over2, it.pixels, 100.0 * it.over2 / it.pixels.coerceAtLeast(1)))
    }
    r.gpuStats?.let { PipeStats("GPU run, per module", it) }
    r.cpuStats?.let { PipeStats("CPU run, per module", it) }
}

/** dte_last_pipe_stats_json: {"device","total_ms","modules":[{"op","device","ms"}]} */
@Composable
private fun PipeStats(title: String, json: String) {
    val o = runCatching { JSONObject(json) }.getOrNull() ?: return
    Text(title, color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
    Kv("pipe", "${o.optString("device")}  ${o.optDouble("total_ms").let { String.format(Locale.US, "%.1f", it) }} ms")
    val mods = o.optJSONArray("modules") ?: JSONArray()
    for (i in 0 until mods.length()) {
        val m = mods.getJSONObject(i)
        Mono(String.format(Locale.US, "%-20s %-4s %8.1f ms", m.optString("op"), m.optString("device"), m.optDouble("ms")))
    }
}

@Composable
private fun VulkanReport(json: String) {
    val o = runCatching { JSONObject(json) }.getOrNull() ?: run { Line(json); return }
    Kv("loader", o.optString("instance_version"))
    o.optString("error").takeIf { it.isNotEmpty() }?.let { Line("error: $it") }
    val devs = o.optJSONArray("devices") ?: JSONArray()
    for (i in 0 until devs.length()) {
        val dv = devs.getJSONObject(i)
        Text(dv.optString("name"), color = Dt.text, fontSize = 14.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(top = 8.dp))
        Kv("type / API", "${dv.optString("type")} / Vulkan ${dv.optString("api_version")}")
        if (dv.has("driver_name")) Kv("driver", "${dv.optString("driver_name")} ${dv.optString("driver_info")}")
        Kv("ids", "vendor 0x%04x device 0x%04x drv %d".format(dv.optInt("vendor_id"), dv.optInt("device_id"), dv.optLong("driver_version_raw")))
        dv.optJSONObject("features")?.let { f ->
            for (k in listOf("shaderFloat64", "variablePointers", "variablePointersStorageBuffer", "shaderInt8",
                "storageBuffer8BitAccess", "shaderInt16", "shaderInt64", "shaderFloat16", "storageBuffer16BitAccess"))
                Kv(k, if (f.optBoolean(k)) "yes" else "no")
        }
        val fc = dv.optJSONObject("float_controls")
        if (fc == null) Kv("float controls", "not reported")
        else for (k in fc.keys()) Kv(k, if (fc.optBoolean(k)) "yes" else "no")
        dv.optJSONObject("limits")?.let { l -> for (k in l.keys()) Kv(k, "${l.opt(k)}") }
        val heaps = dv.optJSONArray("heaps") ?: JSONArray()
        for (h in 0 until heaps.length()) {
            val hp = heaps.getJSONObject(h)
            Kv("heap $h", "${hp.optLong("size_mb")} MB${if (hp.optBoolean("device_local")) "  device local" else ""}")
        }
    }
}

@Composable private fun Heading(t: String) =
    Text(t, color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 18.dp, bottom = 4.dp))

@Composable private fun Line(t: String) =
    Text(t, color = Dt.text, fontSize = 12.sp, modifier = Modifier.padding(vertical = 2.dp))

@Composable private fun Mono(t: String) =
    Text(t, color = Dt.text, fontSize = 11.sp, fontFamily = FontFamily.Monospace)

@Composable
private fun Kv(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(k, color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.width(150.dp))
        Text(v, color = Dt.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
    }
}
