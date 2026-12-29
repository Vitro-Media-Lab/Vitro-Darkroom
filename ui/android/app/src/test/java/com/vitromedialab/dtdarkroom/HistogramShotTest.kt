package com.vitromedialab.dtdarkroom

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.vitromedialab.dtdarkroom.ui.Histogram
import com.vitromedialab.dtdarkroom.ui.HistogramGlyph
import com.vitromedialab.dtdarkroom.ui.HistogramPanel
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import com.vitromedialab.dtdarkroom.ui.theme.DtTheme
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/* The histogram read from a real Bitmap (the path the app takes), and a picture of the panel.
 * The picture needs STORE_SHOTS (see StoreShotsTest); the Bitmap check always runs. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xxhdpi", application = Application::class)
class HistogramShotTest {
    @Test fun readsABitmap() {
        val px = IntArray(64 * 48) { i -> (0xff shl 24) or ((i % 256) shl 16) or (40 shl 8) or 200 }
        val h = Histogram.of(Bitmap.createBitmap(px, 64, 48, Bitmap.Config.ARGB_8888))!!
        assertEquals(64 * 48, h.r.sum()); assertEquals(64 * 48, h.g[40]); assertEquals(64 * 48, h.b[200])
        assertEquals(12, h.r[0]); assertEquals(12, h.r[255])
    }

    @Test fun panel() {
        val dir = System.getenv("STORE_SHOTS") ?: "/nonexistent"
        Assume.assumeTrue(java.io.File(dir).isDirectory)
        val out = System.getenv("STORE_OUT") ?: "/tmp/store-out"
        val hs = listOf("DSC00685", "DSC01022").map { n ->
            java.io.DataInputStream(java.io.File("$dir/${n}_p.raw").inputStream().buffered(1 shl 20)).use { d ->
                val w = d.readInt(); val h = d.readInt()
                Histogram.of(Bitmap.createBitmap(IntArray(w * h) { d.readInt() }, w, h, Bitmap.Config.ARGB_8888))
            }
        }
        captureRoboImage("$out/histogram.png") {
            DtTheme {
                Column(Modifier.background(Dt.surround).padding(16.dp)) {
                    hs.forEach { HistogramPanel(it, Modifier.padding(bottom = 12.dp)) }
                    HistogramGlyph(Dt.text)
                }
            }
        }
    }
}
