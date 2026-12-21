package com.vitromedialab.dtdarkroom.engine

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File
import java.util.Properties
import java.util.zip.ZipInputStream

/**
 * Puts darktable's runtime files where libdarktable expects them.
 *
 * Packaged by Gradle (see app/build.gradle.kts, task stageDtDist):
 *   assets/dt/manifest.properties  data.version, preset, testImage
 *   assets/dt/darktable-data.zip   contents of dist/share: darktable/ (kernels-spv, rawspeed,
 *                                  spektrafilm pack, color profiles, darktableconfig.xml ...)
 *                                  and lensfun/ (lensfun finds its db via XDG_DATA_HOME)
 *   assets/dt/plugins.txt          "<path under moduledir> <file in nativeLibraryDir>" per line
 *   assets/dt/preset.xmp           optional: the 14-module preset used by the diagnostics test render
 *   assets/dt/test-image.*         optional: small raw for the diagnostics GPU/CPU test
 *
 * Layout on the device (agreed with android-native, see dtandroid/apk/README.md):
 *   filesDir/share/darktable/      datadir (dte_init sets XDG_DATA_HOME to filesDir/share,
 *   filesDir/share/lensfun/        so spektrafilm packs and the lensfun db are found)
 *   moduledir (DTE_MODULEDIR)      nativeLibraryDir: darktable's plugins ship as flat,
 *                                  prefixed jniLibs (libdtiop_*.so ...) and android-native's
 *                                  loader patch reads them from there. Native libs are
 *                                  extracted (useLegacyPackaging) so that directory has real
 *                                  files; executing from filesDir is blocked by W^X for
 *                                  targetSdk >= 29, so plugins must never live there.
 *                                  Older dist layouts (lib/darktable/plugins/...) are still
 *                                  handled: Gradle renames them into jniLibs, plugins.txt
 *                                  maps them back, and filesDir/lib/darktable gets symlinks
 *                                  into nativeLibraryDir (the targets pass the W^X check).
 *   filesDir/config/darktable/     configdir (darktablerc, library.db: edits persist)
 *   cacheDir/darktable/            cachedir
 */
class DataInstaller(private val ctx: Context) {

    val root: File = ctx.filesDir
    /** marker file: when present, spektrafilm uses the native-fma GPU kernels (applies at next launch) */
    val nativeFmaFlag: File get() = File(ctx.filesDir, "dtvk_native_fma")
    /** marker file: when present, darktable uses the experimental Vulkan GPU backend.
     *  Off by default: on the Adreno 619 it is slower than the CPU at preview size and the
     *  driver loses the device inside spektrafilm (0.1.3 logs). */
    val useGpuFlag: File get() = File(ctx.filesDir, "use_gpu")
    /** copy of darktable's stdout/stderr (written by libdtjni), shown in diagnostics */
    val logFile: File get() = File(ctx.cacheDir, "darktable.log")
    val share = File(root, "share")
    val datadir = File(share, "darktable")
    private val symlinkModuledir = File(root, "lib/darktable")
    val configdir = File(root, "config/darktable")
    val cachedir = File(ctx.cacheDir, "darktable")
    val assetDir = File(root, "dt-assets")
    val presetFile = File(assetDir, "preset.xmp")
    /** where darktable looks for plugins; set in install() */
    var moduledir: File = File(ctx.applicationInfo.nativeLibraryDir)
        private set
    var testImage: File? = null
        private set

    data class Result(val ok: Boolean, val message: String, val plugins: Int = 0)

    fun hasPackagedData(): Boolean = runCatching { ctx.assets.open("dt/manifest.properties").close(); true }.getOrDefault(false)

    /** Idempotent; cheap after the first run of a given APK. */
    fun install(): Result {
        val manifest = Properties()
        try {
            ctx.assets.open("dt/manifest.properties").use { manifest.load(it) }
        } catch (e: Exception) {
            return Result(false, "no darktable data packaged in this APK (assets/dt missing)")
        }
        val version = manifest.getProperty("data.version", "0") + "/" + appVersion()
        val marker = File(root, ".dt-data-version")
        if (!datadir.isDirectory || marker.takeIf { it.exists() }?.readText() != version) {
            share.deleteRecursively()
            share.mkdirs()
            val n = unzip("dt/darktable-data.zip", share)
            if (n == 0) return Result(false, "darktable-data.zip is empty or missing")
            assetDir.deleteRecursively(); assetDir.mkdirs()
            manifest.getProperty("preset")?.let { copyAsset("dt/$it", presetFile) }
            manifest.getProperty("testImage")?.let { copyAsset("dt/$it", File(assetDir, it)) }
            marker.writeText(version)
            Log.i(TAG, "installed $n data files, version $version")
        }
        testImage = manifest.getProperty("testImage")?.let { File(assetDir, it) }?.takeIf { it.isFile }
        val plugins = linkPlugins()
        configdir.mkdirs(); cachedir.mkdirs()
        return Result(true, "data ${manifest.getProperty("data.version")}, $plugins plugins", plugins)
    }

    /** Rebuilt on every start: nativeLibraryDir changes when the app is updated.
     *  With the flat plugin layout plugins.txt is empty and moduledir = nativeLibraryDir. */
    private fun linkPlugins(): Int {
        val libDir = File(ctx.applicationInfo.nativeLibraryDir)
        symlinkModuledir.deleteRecursively()
        moduledir = libDir
        var n = 0
        val lines = runCatching { ctx.assets.open("dt/plugins.txt").bufferedReader().readLines() }.getOrDefault(emptyList())
        for (line in lines) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size != 2 || line.startsWith("#")) continue
            val link = File(symlinkModuledir, parts[0])
            val target = File(libDir, parts[1])
            if (!target.exists()) { Log.w(TAG, "plugin target missing: $target"); continue }
            link.parentFile?.mkdirs()
            try { Os.symlink(target.absolutePath, link.absolutePath); n++ } catch (e: Exception) {
                Log.e(TAG, "symlink $link -> $target failed: ${e.message}")
            }
        }
        if (n > 0) moduledir = symlinkModuledir
        return n
    }

    /** Process environment darktable/glib read at init. Must run before dte_init. */
    fun setupEnvironment(lowMemory: Boolean) {
        fun set(k: String, v: String) = runCatching { Os.setenv(k, v, true) }
        set("HOME", root.absolutePath)
        set("TMPDIR", ctx.cacheDir.absolutePath)
        set("XDG_CONFIG_HOME", File(root, "config").absolutePath)
        set("XDG_CACHE_HOME", ctx.cacheDir.absolutePath)
        set("DTE_MODULEDIR", moduledir.absolutePath)
        set("DTE_LOG_FILE", logFile.absolutePath)
        // 4 GB phones: darktable's "small" resource level keeps host and device buffers modest
        val extra = buildList {
            // per-module timings and which device ran each module, for the diagnostics log
            add("-d perf -d opencl")
            if (lowMemory) add("--conf resourcelevel=small")
            // single-rounding native fma for spektrafilm: ~7x faster, parity checked in diagnostics
            if (nativeFmaFlag.exists()) add("--conf dtvk_native_fma=TRUE")
            // every GPU module is also run on the CPU and compared ("OpenCL diff stats" log lines)
            if (File(ctx.filesDir, "cl_diffstat").exists()) add("--opencl-diffstat")
        }
        if (extra.isNotEmpty()) set("DTE_EXTRA_ARGS", extra.joinToString(" "))
        // Full size exports run on tiles; what the heavy modules (denoise, spektrafilm) need while
        // they work grows with the tile's area. On phones with little RAM smaller tiles keep the
        // export under what Android leaves a background app (a 4 GB phone: about 850 MB free).
        // Costs time (61 MP with denoise and spektrafilm: about a third more), so only where needed.
        val ramMb = runCatching {
            val mi = android.app.ActivityManager.MemoryInfo()
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
            mi.totalMem / (1024 * 1024)
        }.getOrDefault(4096L)
        set("DTE_EXPORT_TILE_PX", when {
            ramMb <= 4608 -> "1280"
            ramMb <= 6656 -> "1600"
            else -> "0"
        })
    }

    private fun appVersion(): String {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return "${pi.longVersionCode}-${pi.lastUpdateTime}"
    }

    private fun unzip(asset: String, dest: File): Int {
        var n = 0
        val canon = dest.canonicalPath + File.separator
        try {
            ZipInputStream(ctx.assets.open(asset).buffered()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val out = File(dest, e.name)
                    if (!out.canonicalPath.startsWith(canon)) continue   // zip slip
                    if (e.isDirectory) { out.mkdirs(); continue }
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zin.copyTo(it, 1 shl 16) }
                    n++
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "unzip $asset: ${e.message}")
        }
        return n
    }

    private fun copyAsset(asset: String, dest: File) {
        runCatching { ctx.assets.open(asset).use { i -> dest.outputStream().use { o -> i.copyTo(o) } } }
            .onFailure { Log.w(TAG, "asset $asset: ${it.message}") }
    }

    companion object { private const val TAG = "dt-data" }
}
