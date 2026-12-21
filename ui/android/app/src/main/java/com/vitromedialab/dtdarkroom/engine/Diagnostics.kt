package com.vitromedialab.dtdarkroom.engine

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Debug
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max

/** Memory figures for the diagnostics screen. */
data class MemoryReport(
    val totalMb: Long, val availMb: Long, val lowMemory: Boolean, val thresholdMb: Long,
    val memoryClassMb: Int, val largeMemoryClassMb: Int, val appRssMb: Long, val nativeHeapMb: Long,
    val javaHeapMb: Long, val javaMaxMb: Long,
) {
    companion object {
        fun read(ctx: Context): MemoryReport {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val rss = runCatching {
                File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }
                    .filter { it.isDigit() }.toLong() / 1024
            }.getOrDefault(-1)
            val rt = Runtime.getRuntime()
            return MemoryReport(mi.totalMem shr 20, mi.availMem shr 20, mi.lowMemory, mi.threshold shr 20,
                am.memoryClass, am.largeMemoryClass, rss, Debug.getNativeHeapAllocatedSize() shr 20,
                (rt.totalMemory() - rt.freeMemory()) shr 20, rt.maxMemory() shr 20)
        }
    }
}

data class DiffStats(val maxDiff: Int, val meanDiff: Double, val over2: Long, val pixels: Long)

data class CompareResult(
    val image: String,
    val width: Int, val height: Int,
    val gpuMs: Long?, val cpuMs: Long?,
    val diff: DiffStats?,
    val gpuStats: String?, val cpuStats: String?,
    val error: String?,
    /** first GPU render in this process: includes compiling kernels not yet in the pipeline cache */
    val gpuColdMs: Long? = null,
)

/**
 * GPU vs CPU render of the same image with the same preset.
 *
 * GPU: the app's own engine (diagRender on a second image handle).
 * CPU: if the engine exports dte_set_gpu, the same process switches; otherwise a
 * separate process (:cpudiag, CpuDiagService) starts its own darktable with
 * use_gpu = 0, renders, writes raw RGBA to cacheDir/cpudiag, and exits. dte_init is
 * once per process, so this is the only way to compare without an engine change.
 */
object GpuCpuCompare {

    suspend fun run(ctx: Context, engine: RealEngine, image: File, w: Int, h: Int): CompareResult {
        // cold run compiles any kernel not yet in the pipeline cache; the warm run is the real speed
        val cold = engine.diagRender(image, w, h)
        return compare(ctx, engine, image, w, h).copy(gpuColdMs = cold.millis)
    }

    private suspend fun compare(ctx: Context, engine: RealEngine, image: File, w: Int, h: Int): CompareResult {
        val gpu = engine.diagRender(image, w, h)
        if (gpu.bitmap == null) return CompareResult(image.name, 0, 0, gpu.millis, null, null, gpu.stats, null,
            "GPU render failed: ${gpu.error}")
        val bw = gpu.bitmap.width; val bh = gpu.bitmap.height

        // CPU in-process when possible
        if (engine.setGpu(false)) {
            val cpu = try { engine.diagRender(image, w, h) } finally { engine.setGpu(true) }
            val cb = cpu.bitmap ?: return CompareResult(image.name, bw, bh, gpu.millis, cpu.millis, null, gpu.stats,
                cpu.stats, "CPU render failed: ${cpu.error}")
            return CompareResult(image.name, bw, bh, gpu.millis, cpu.millis, diff(gpu.bitmap, bitmapBytes(cb)),
                gpu.stats, cpu.stats, null)
        }

        // CPU in a separate process
        val dir = File(ctx.cacheDir, "cpudiag").apply { deleteRecursively(); mkdirs() }
        ctx.startService(Intent(ctx, CpuDiagService::class.java)
            .putExtra("image", image.absolutePath).putExtra("w", bw).putExtra("h", bh))
        val done = File(dir, "result.json")
        val t0 = SystemClock.elapsedRealtime()
        while (!done.exists()) {
            if (SystemClock.elapsedRealtime() - t0 > 10 * 60_000) return CompareResult(image.name, bw, bh, gpu.millis,
                null, null, gpu.stats, null, "CPU process timed out")
            delay(500)
        }
        val res = JSONObject(done.readText())
        if (res.has("error")) return CompareResult(image.name, bw, bh, gpu.millis, null, null, gpu.stats, null,
            "CPU process: ${res.getString("error")}")
        val rgba = File(dir, "result.rgba").readBytes()
        if (res.getInt("w") != bw || res.getInt("h") != bh) return CompareResult(image.name, bw, bh, gpu.millis,
            res.optLong("ms"), null, gpu.stats, res.optString("stats"), "size mismatch: CPU ${res.getInt("w")}x${res.getInt("h")}")
        return CompareResult(image.name, bw, bh, gpu.millis, res.optLong("ms"), diff(gpu.bitmap, rgba),
            gpu.stats, res.optString("stats"), null)
    }

    fun bitmapBytes(b: Bitmap): ByteArray {
        val buf = ByteBuffer.allocate(b.byteCount)
        b.copyPixelsToBuffer(buf)       // ARGB_8888 copies as R,G,B,A bytes
        return buf.array()
    }

    private suspend fun diff(gpu: Bitmap, cpuRgba: ByteArray): DiffStats = withContext(Dispatchers.Default) {
        val g = bitmapBytes(gpu)
        var mx = 0; var sum = 0L; var over = 0L
        val px = minOf(g.size, cpuRgba.size) / 4
        for (i in 0 until px) {
            var pmax = 0
            for (c in 0 until 3) {
                val d = abs((g[i * 4 + c].toInt() and 0xFF) - (cpuRgba[i * 4 + c].toInt() and 0xFF))
                sum += d; pmax = max(pmax, d)
            }
            if (pmax > 2) over++
            mx = max(mx, pmax)
        }
        DiffStats(mx, sum.toDouble() / max(1, px * 3), over, px.toLong())
    }
}

/** Runs in process ":cpudiag" (see AndroidManifest.xml). One render, then exits. */
class CpuDiagService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val image = intent?.getStringExtra("image")
        val w = intent?.getIntExtra("w", 1024) ?: 1024
        val h = intent?.getIntExtra("h", 1024) ?: 1024
        Thread({ work(image, w, h) }, "cpudiag").start()
        return START_NOT_STICKY
    }

    private fun work(image: String?, w: Int, h: Int) {
        val dir = File(cacheDir, "cpudiag").apply { mkdirs() }
        val out = JSONObject()
        try {
            requireNotNull(image) { "no image" }
            val data = DataInstaller(this)
            val inst = data.install()
            check(inst.ok) { inst.message }
            data.setupEnvironment(lowMemory = true)
            check(NativeBridge.loadJni()) { "libdtjni: ${NativeBridge.jniError}" }
            NativeBridge.nativeRedirectStdio()
            val le = NativeBridge.nativeLoad(NativeBridge.ENGINE_CANDIDATES)
            check(le.isEmpty()) { le }
            // own configdir: two darktable instances must not share library.db
            val r = NativeBridge.nativeInit(data.datadir.absolutePath, File(data.root, "config/darktable-cpudiag").absolutePath,
                File(cacheDir, "darktable-cpudiag").absolutePath, false)
            check(r == NativeBridge.DTE_OK) { "dte_init ($r): ${NativeBridge.nativeLastError()}" }
            val img = NativeBridge.nativeOpen(image)
            check(img != 0L) { "open: ${NativeBridge.nativeLastError()}" }
            if (data.presetFile.isFile) NativeBridge.nativeLoadXmp(img, data.presetFile.absolutePath)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val t0 = SystemClock.elapsedRealtime()
            val rr = NativeBridge.nativeRender(img, bmp, 0f, 0.5f, 0.5f, 0)
            val ms = SystemClock.elapsedRealtime() - t0
            check(rr == NativeBridge.DTE_OK) { "render ($rr): ${NativeBridge.nativeLastError()}" }
            File(dir, "result.rgba").writeBytes(GpuCpuCompare.bitmapBytes(bmp))
            out.put("w", w).put("h", h).put("ms", ms).put("stats", NativeBridge.nativePipeStatsJson() ?: "")
            NativeBridge.nativeClose(img)
        } catch (t: Throwable) {
            Log.e("cpudiag", "failed", t)
            out.put("error", t.message ?: t.toString())
        }
        val tmp = File(dir, "result.json.part")
        tmp.writeText(out.toString())
        tmp.renameTo(File(dir, "result.json"))
        stopSelf()
        Process.killProcess(Process.myPid())   // darktable state is per process; start clean next time
    }
}
