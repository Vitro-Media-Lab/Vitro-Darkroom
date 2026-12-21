package com.vitromedialab.dtdarkroom

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.github.takahirom.roborazzi.captureRoboImage
import com.vitromedialab.dtdarkroom.engine.Backend
import com.vitromedialab.dtdarkroom.engine.FilmRoll
import com.vitromedialab.dtdarkroom.engine.HistoryItem
import com.vitromedialab.dtdarkroom.engine.HistoryState
import com.vitromedialab.dtdarkroom.engine.ImageInfo
import com.vitromedialab.dtdarkroom.engine.InstanceKey
import com.vitromedialab.dtdarkroom.engine.LibImage
import com.vitromedialab.dtdarkroom.engine.ModuleCatalog
import com.vitromedialab.dtdarkroom.engine.ModuleState
import com.vitromedialab.dtdarkroom.session.EngineHolder
import com.vitromedialab.dtdarkroom.session.ExportManager
import com.vitromedialab.dtdarkroom.session.ExportState
import com.vitromedialab.dtdarkroom.ui.DarkroomScreen
import com.vitromedialab.dtdarkroom.ui.DarkroomUi
import com.vitromedialab.dtdarkroom.ui.DarkroomViewModel
import com.vitromedialab.dtdarkroom.ui.theme.DtTheme
import com.vitromedialab.dtdarkroom.ui.FilmItem
import com.vitromedialab.dtdarkroom.ui.library.AppFrame
import com.vitromedialab.dtdarkroom.ui.library.LibStatus
import com.vitromedialab.dtdarkroom.ui.library.LibraryUi
import com.vitromedialab.dtdarkroom.ui.library.LibraryViewModel
import com.vitromedialab.dtdarkroom.ui.library.MediaAccess
import com.vitromedialab.dtdarkroom.ui.library.Screen
import com.vitromedialab.dtdarkroom.ui.library.Thumbs
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/* Store listing screens: the app's own screens at 1080x1920 with sample photos, rendered on the
 * JVM with real frames. Runs only when STORE_SHOTS names a folder with <name>_p.raw / <name>_t.raw
 * (width, height, ARGB pixels; big endian); writes PNGs to STORE_OUT. */

private val DIR = System.getenv("STORE_SHOTS") ?: "/nonexistent"
private val NAMES = listOf("DSC00685", "DSC00721", "DSC01022", "DSC01191")
private fun bmp(name: String, kind: String): Bitmap {
    // the preview's BitmapFactory does not read files: raw ARGB (width, height, pixels; big endian)
    java.io.DataInputStream(java.io.File("$DIR/${name}_$kind.raw").inputStream().buffered(1 shl 20)).use { d ->
        val w = d.readInt(); val h = d.readInt()
        val px = IntArray(w * h) { d.readInt() }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}


private val roll = FilmRoll(1, "/storage/emulated/0/DCIM/100MSDCF", "100MSDCF", NAMES.size, 1)
private val imgs = NAMES.mapIndexed { i, n ->
    LibImage(id = i + 1, path = "/storage/emulated/0/DCIM/100MSDCF/$n.ARW", filename = "$n.ARW", version = 0, groupId = i + 1,
        stars = intArrayOf(5, 3, 4, 5)[i], rejected = false, altered = true, historyEnd = 9, width = 9568, height = 6376,
        datetime = "", isRaw = true, isLdr = false, camera = "ILCE-7RM4")
}

private fun app(ctx: Context): Application = ctx.applicationContext as Application

@Composable
private fun Library(ui: LibraryUi, export: ExportState = ExportState.Idle, big: Boolean = false) {
    val ctx = LocalContext.current
    val vm = remember {
        val v = LibraryViewModel(app(ctx))
        @Suppress("UNCHECKED_CAST")
        val mem = (Thumbs::class.java.getDeclaredField("mem\$delegate").apply { isAccessible = true }.get(Thumbs) as Lazy<*>).value as LruCache<String, Bitmap>
        for ((i, img) in imgs.withIndex()) for (edge in intArrayOf(400, 640, 1024, 1600, 2048))
            mem.put(Thumbs.key(img, edge).fileName, bmp(NAMES[i], if (big && edge > 640) "p" else "t"))
        v
    }
    AppFrame(vm, ui, export, onOpenPhoto = {}, onDarkroom = {}) {}
}

@Composable
private fun Dark(i: Int, active: String?, export: ExportState = ExportState.Idle, change: (DarkroomUi) -> DarkroomUi = { it }) {
    val ctx = LocalContext.current
    val vm = remember {
        val v = DarkroomViewModel(app(ctx))
        val pipe = ModuleCatalog.all.associate { m -> m.op to ModuleState(InstanceKey(m.op), m.version, true, m.defaults()) }
        val items = ModuleCatalog.all.take(6).mapIndexed { k, m -> HistoryItem(k + 1, InstanceKey(m.op), m.version, true, m.defaults(), m.name) }
        val film = NAMES.mapIndexed { k, n -> FilmItem(Uri.parse("dtlib://image/${k + 1}"), "$n.ARW", bmp(n, "t")) }
        ExportManager.state.value = export
        EngineHolder.ui.value = change(DarkroomUi(
            image = ImageInfo("${NAMES[i]}.ARW", 9568, 6376, "Sony", "ILCE-7RM4", null, null, null, null, null, true),
            pipe = pipe, history = HistoryState(items, items.size), preview = bmp(NAMES[i], "p"), activeOp = active,
            film = film, currentUri = film[i].uri, engineStarting = false, backend = Backend.CPU, imageW = 9568, imageH = 6376,
            added = setOfNotNull(active)))
        v
    }
    DarkroomScreen(vm)
}

private val ready = LibraryUi(status = LibStatus.READY, rolls = listOf(roll), covers = mapOf(roll.id to imgs[0]), access = MediaAccess.FULL)
private val inRoll = ready.copy(roll = roll, images = imgs)


@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi", application = Application::class)
class StoreShotsTest {
    private val out = System.getenv("STORE_OUT") ?: "/tmp/store-out"
    private fun shot(name: String, content: @Composable () -> Unit) {
        Assume.assumeTrue(java.io.File(DIR).isDirectory)
        java.io.File(out).mkdirs()
        captureRoboImage("$out/$name.png") { DtTheme { content() } }
    }
    @Test fun s1Library() = shot("1-library") { Library(inRoll) }
    @Test fun s2Loupe() = shot("2-loupe") { Library(inRoll.copy(screen = Screen.LOUPE, loupeIds = imgs.map { it.id }, loupeId = 3), big = true) }
    @Test fun s3Spektrafilm() = shot("3-spektrafilm") {
        Dark(2, "spektrafilm") { it.copy(dynamicChoices = mapOf(
            "spektrafilm.film_hash" to com.vitromedialab.dtdarkroom.engine.SpektraStocks.filmChoices(),
            "spektrafilm.paper_hash" to com.vitromedialab.dtdarkroom.engine.SpektraStocks.paperChoices())) }
    }
    @Test fun s4ColorCalibration() = shot("4-color-calibration") { Dark(0, "channelmixerrgb") }
    @Test fun s5Sigmoid() = shot("5-sigmoid") { Dark(1, "sigmoid") }
    @Test fun s6Exporting() = shot("6-exporting") { Dark(3, "exposure", ExportState.Running("DSC01191", 0.37f, canCancel = true)) }
}
