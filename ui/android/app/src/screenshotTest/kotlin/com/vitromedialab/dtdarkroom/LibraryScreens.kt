package com.vitromedialab.dtdarkroom

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.vitromedialab.dtdarkroom.engine.FilmRoll
import com.vitromedialab.dtdarkroom.engine.LibImage
import com.vitromedialab.dtdarkroom.session.ExportState
import com.vitromedialab.dtdarkroom.ui.library.AppFrame
import com.vitromedialab.dtdarkroom.ui.library.LibDialog
import com.vitromedialab.dtdarkroom.ui.library.LibStatus
import com.vitromedialab.dtdarkroom.ui.library.LibraryUi
import com.vitromedialab.dtdarkroom.ui.library.LibraryViewModel
import com.vitromedialab.dtdarkroom.ui.library.MediaAccess
import com.vitromedialab.dtdarkroom.ui.library.Screen
import com.vitromedialab.dtdarkroom.ui.library.Selection
import com.vitromedialab.dtdarkroom.ui.library.Thumbs

/*
 * Every library screen rendered from plain state at the size of a 720x1612 phone (360x806 dp),
 * to look at the layouts without a device:
 *   ./gradlew updateDebugScreenshotTest   ->   app/src/screenshotTestDebug/reference/...
 */

private const val W = 360
private const val H = 806

private fun pic(i: Int, w: Int, h: Int): Bitmap {
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val hues = intArrayOf(0xFF4E6E8E.toInt(), 0xFF8E6E4E.toInt(), 0xFF4E8E6E.toInt(), 0xFF8E4E6E.toInt(), 0xFF6E6E8E.toInt())
    Canvas(b).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply {
        shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), hues[i % hues.size], 0xFF202020.toInt(), Shader.TileMode.CLAMP)
    })
    return b
}

private val rolls = listOf(
    FilmRoll(1, "/storage/emulated/0/DCIM/Camera", "Camera", 341, 3),
    FilmRoll(2, "/storage/emulated/0/Pictures/dt-darkroom", "dt-darkroom", 13, 2),
    FilmRoll(3, "/mnt/media_rw/5C4D-9C4B/DCIM/101MSDCF", "101MSDCF", 52, 1),
)

private val images = (1..14).map { i ->
    LibImage(id = i, path = "/mnt/media_rw/5C4D-9C4B/DCIM/101MSDCF/DSC0${1410 + i}.ARW", filename = "DSC0${1410 + i}.ARW",
        version = 0, groupId = i, stars = if (i % 3 == 0) 5 else if (i % 4 == 0) 3 else 0, rejected = i == 2, altered = i % 2 == 1,
        historyEnd = if (i % 2 == 1) 9 else 0, width = if (i % 5 == 0) 6336 else 9504, height = if (i % 5 == 0) 9504 else 6336,
        datetime = "2019-02-03T21:52:19", isRaw = true, isLdr = false, iso = 125f, exposure = 1f / 200, aperture = 5.6f,
        focalLength = 300f, camera = "ILCE-7RM4", lens = "DT 0mm F0 SAM")
}

@Composable
private fun vm(): LibraryViewModel {
    val ctx = LocalContext.current
    return remember {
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
        val app = Application()
        // the preview's context has no files or cache directory: give it some
        val tmp = java.io.File(System.getProperty("java.io.tmpdir"), "dt-preview").apply { mkdirs() }
        val base = object : ContextWrapper(ctx) {
            override fun getFilesDir() = java.io.File(tmp, "files").apply { mkdirs() }
            override fun getCacheDir() = java.io.File(tmp, "cache").apply { mkdirs() }
            override fun getApplicationContext(): Context = this
        }
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(app, base)
        val v = LibraryViewModel(app)
        // thumbnails: straight into the memory cache, at every size the screens ask for
        @Suppress("UNCHECKED_CAST")
        val mem = (Thumbs::class.java.getDeclaredField("mem\$delegate").apply { isAccessible = true }.get(Thumbs) as Lazy<*>).value as LruCache<String, Bitmap>
        for (img in images) for (edge in intArrayOf(400, 640, 1024, 1600, 2048)) {
            val land = img.width >= img.height
            mem.put(Thumbs.key(img, edge).fileName, pic(img.id, if (land) 300 else 200, if (land) 200 else 300))
        }
        v
    }
}

@Composable
private fun Frame(ui: LibraryUi, export: ExportState = ExportState.Idle) =
    AppFrame(vm(), ui, export, onOpenPhoto = {}, onDarkroom = {}) {}

private val ready = LibraryUi(status = LibStatus.READY, rolls = rolls, covers = rolls.associate { it.id to images[it.id] },
    access = MediaAccess.FULL)
private val inRoll = ready.copy(roll = rolls[2], images = images)
private val running = ExportState.Running("1 of 3  ·  DSC01424", 0.04f, canCancel = true)

@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun A1_RollList() = Frame(ready)
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun A2_RollList_Exporting() = Frame(ready, running)
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun A3_EngineFailed() =
    Frame(LibraryUi(status = LibStatus.UNAVAILABLE, unavailable = "The darktable engine did not start, so the library and editing are unavailable. " +
        "Your library and edits are not affected. Close the app and open it again; if this stays, restart the phone.\n\ndarktable did not start: dt_init failed (see stderr)"))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun B1_Roll() = Frame(inRoll)
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun B2_Roll_Exporting() = Frame(inRoll, running)
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun B3_Roll_Selection() = Frame(inRoll.copy(selection = Selection(setOf(1, 3, 4), 1)))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun B4_Roll_Selection_Exporting() =
    Frame(inRoll.copy(selection = Selection(setOf(1, 3, 4), 1)), running)
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun B5_Roll_Loading() = Frame(ready.copy(roll = rolls[0], loadingRoll = true))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun C1_Loupe() =
    Frame(inRoll.copy(screen = Screen.LOUPE, loupeIds = images.map { it.id }, loupeId = 9))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun C2_Loupe_Exporting() =
    Frame(inRoll.copy(screen = Screen.LOUPE, loupeIds = images.map { it.id }, loupeId = 9), running)
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun C3_Loupe_Portrait() =
    Frame(inRoll.copy(screen = Screen.LOUPE, loupeIds = images.map { it.id }, loupeId = 5))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun D1_BatchExportDialog() =
    Frame(inRoll.copy(selection = Selection(setOf(1, 3, 4), 1), dialog = LibDialog.BatchExport(listOf(1, 3, 4))))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun D2_RemoveRollDialog() = Frame(ready.copy(dialog = LibDialog.RemoveRoll(rolls[2])))
@PreviewTest @Preview(widthDp = W, heightDp = H) @Composable fun D3_ImportJob() =
    Frame(inRoll.copy(job = com.vitromedialab.dtdarkroom.ui.library.LibJob("adding 101MSDCF", 20, 52, true)))
