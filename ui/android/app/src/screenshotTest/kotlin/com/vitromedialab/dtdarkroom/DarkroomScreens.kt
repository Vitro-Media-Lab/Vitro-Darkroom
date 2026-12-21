package com.vitromedialab.dtdarkroom

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.vitromedialab.dtdarkroom.engine.Backend
import com.vitromedialab.dtdarkroom.engine.HistoryItem
import com.vitromedialab.dtdarkroom.engine.HistoryState
import com.vitromedialab.dtdarkroom.engine.ImageInfo
import com.vitromedialab.dtdarkroom.engine.InstanceKey
import com.vitromedialab.dtdarkroom.engine.ModuleCatalog
import com.vitromedialab.dtdarkroom.engine.ModuleState
import com.vitromedialab.dtdarkroom.session.EngineHolder
import com.vitromedialab.dtdarkroom.session.ExportManager
import com.vitromedialab.dtdarkroom.session.ExportState
import com.vitromedialab.dtdarkroom.ui.DarkroomScreen
import com.vitromedialab.dtdarkroom.ui.DarkroomUi
import com.vitromedialab.dtdarkroom.ui.DarkroomViewModel
import com.vitromedialab.dtdarkroom.ui.FilmItem

/* The darkroom from plain state, one render per module panel (see LibraryScreens.kt). */

private fun photo(w: Int, h: Int): Bitmap {
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    Canvas(b).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply {
        shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF7090B0.toInt(), 0xFF302018.toInt(), Shader.TileMode.CLAMP)
    })
    return b
}

@Composable
private fun Darkroom(active: String?, export: ExportState = ExportState.Idle, change: (DarkroomUi) -> DarkroomUi = { it }) {
    val ctx = LocalContext.current
    val vm = remember {
        previewBuild()
        val tmp = java.io.File(System.getProperty("java.io.tmpdir"), "dt-preview").apply { mkdirs() }
        val base = object : ContextWrapper(ctx) {
            override fun getFilesDir() = java.io.File(tmp, "files").apply { mkdirs() }
            override fun getCacheDir() = java.io.File(tmp, "cache").apply { mkdirs() }
            override fun getApplicationContext(): Context = this
        }
        val app = Application()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(app, base)
        val v = DarkroomViewModel(app)
        val pipe = ModuleCatalog.all.associate { m -> m.op to ModuleState(InstanceKey(m.op), m.version, true, m.defaults()) }
        val items = ModuleCatalog.all.take(6).mapIndexed { i, m -> HistoryItem(i + 1, InstanceKey(m.op), m.version, true, m.defaults(), m.name) }
        val film = (1..8).map { FilmItem(Uri.parse("dtlib://image/$it"), "DSC0142$it.ARW", photo(96, 64)) }
        ExportManager.state.value = export
        EngineHolder.ui.value = change(DarkroomUi(
            image = ImageInfo("DSC01424.ARW", 9504, 6336, "Sony", "ILCE-7RM4", "DT 0mm F0 SAM", 125f, 1f / 200, 5.6f, 300f, true),
            pipe = pipe, history = HistoryState(items, items.size), preview = photo(720, 480), activeOp = active,
            film = film, currentUri = film[3].uri, engineStarting = false, backend = Backend.CPU, imageW = 9504, imageH = 6336))
        v
    }
    DarkroomScreen(vm)
}

internal fun previewBuild() {
    // the preview's android.os.Build is empty (no FINGERPRINT, SDK_INT 0), and Compose reads both
    runCatching {
        val uc = Class.forName("sun.misc.Unsafe")
        val u = uc.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        fun base(f: java.lang.reflect.Field) = uc.getMethod("staticFieldBase", java.lang.reflect.Field::class.java).invoke(u, f)
        fun off(f: java.lang.reflect.Field) = uc.getMethod("staticFieldOffset", java.lang.reflect.Field::class.java).invoke(u, f)
        if (android.os.Build.FINGERPRINT == null) {
            val f = android.os.Build::class.java.getDeclaredField("FINGERPRINT")
            uc.getMethod("putObject", Any::class.java, Long::class.javaPrimitiveType, Any::class.java).invoke(u, base(f), off(f), "preview")
        }
        if (android.os.Build.VERSION.SDK_INT < 29) {
            val f = android.os.Build.VERSION::class.java.getDeclaredField("SDK_INT")
            uc.getMethod("putInt", Any::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(u, base(f), off(f), 35)
        }
    }
}

private const val W = 360
private const val H = 806

@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E1_Darkroom_Spektrafilm() = Darkroom("spektrafilm")
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E2_Darkroom_Exposure() = Darkroom("exposure")
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E3_Darkroom_ColorZones() = Darkroom("colorzones")
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E4_Darkroom_RgbCurve() = Darkroom("rgbcurve")
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E5_Darkroom_Crop() = Darkroom("crop")
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E6_Darkroom_ColorCalibration() = Darkroom("channelmixerrgb")
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E7_Darkroom_NoPanel() = Darkroom(null)
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E8_Darkroom_Exporting() =
    Darkroom("exposure", ExportState.Running("DSC01424", 0.37f, canCancel = true))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun E9_Darkroom_History() = Darkroom("exposure") { it.copy(showHistory = true) }
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun F1_Darkroom_NoPhoto() =
    androidx.compose.runtime.CompositionLocalProvider(com.vitromedialab.dtdarkroom.ui.library.LocalDarkroomMenu provides listOf<Pair<String, () -> Unit>>("‹ library" to {})) {
        Darkroom(null) { DarkroomUi(engineStarting = false, backend = Backend.CPU) }
    }
@PreviewTest @Preview(widthDp = 806, heightDp = 360) @Composable fun F2_Darkroom_Landscape() = Darkroom("exposure")
@PreviewTest @Preview(widthDp = 806, heightDp = 360) @Composable fun F3_Darkroom_Landscape_ColorZones() = Darkroom("colorzones")
