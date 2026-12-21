package com.vitromedialab.dtdarkroom.crash

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import com.vitromedialab.dtdarkroom.AppInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local crash catcher. Nothing leaves the phone: reports are plain text files in
 * filesDir/crash, shown (and copied by hand) in Diagnostics > last crash.
 *
 *  - Kotlin/Java: a default uncaught exception handler writes java_<process>.txt, then hands
 *    over to the previous handler (Android's), so the system still ends the process normally.
 *  - Native: libdtjni installs signal handlers (SIGSEGV, SIGBUS, SIGFPE, SIGILL, SIGABRT,
 *    SIGTRAP) that write native_<process>.txt (signal, fault address, registers, an unwind
 *    backtrace as library + offset), then chain to Android's own handler (tombstone, logcat).
 *    dtjni takes the handlers back after dte_init, because darktable's dt_init installs its
 *    own SIGSEGV handler (it tries to run gdb).
 */
object CrashReporter {
    private const val TAG = "dt-crash"
    private const val PREFS = "dt-darkroom"
    private const val SEEN = "crash_seen_ms"
    private const val MAX_CHARS = 64 * 1024

    data class Report(val file: File, val kind: String, val time: Long, val text: String)

    fun dir(ctx: Context) = File(ctx.filesDir, "crash")

    fun install(app: Application) {
        val dir = dir(app).apply { mkdirs() }
        val proc = processSuffix()
        val tag = "${AppInfo.NAME} ${versionOf(app)}"
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                write(File(dir, "java_$proc.txt"), tag, thread, error)
            } catch (_: Throwable) {
                // never let the reporter hide the original crash
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else { Process.killProcess(Process.myPid()); kotlin.system.exitProcess(10) }
        }
        try {
            System.loadLibrary("dtjni")
            if (!NativeCrash.nativeInstall(File(dir, "native_$proc.txt").absolutePath, tag))
                Log.w(TAG, "native handler not installed")
        } catch (t: Throwable) {
            // UI-only build without native code: Kotlin reports only
            Log.i(TAG, "native handler unavailable: ${t.message}")
        }
    }

    private fun write(f: File, tag: String, thread: Thread, error: Throwable) {
        val sb = StringBuilder()
        sb.append("$tag, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ")
            .append("${Build.MANUFACTURER} ${Build.MODEL}\n")
        sb.append("process ${processName()}, thread \"${thread.name}\"\n")
        sb.append("time ${stamp(System.currentTimeMillis())}\n\n")
        sb.append(error.stackTraceToString())
        val tmp = File(f.parentFile, f.name + ".part")
        tmp.writeText(if (sb.length > MAX_CHARS) sb.substring(0, MAX_CHARS) + "\n[truncated]\n" else sb.toString())
        tmp.renameTo(f)
    }

    /** Every report on disk, newest first. */
    fun reports(ctx: Context): List<Report> =
        (dir(ctx).listFiles() ?: emptyArray())
            .filter { it.isFile && it.length() > 0 && it.name.endsWith(".txt") }
            .sortedByDescending { it.lastModified() }
            .map { f ->
                val raw = runCatching { f.readText() }.getOrDefault("(unreadable)")
                Report(f, if (f.name.startsWith("native")) "native" else "java", f.lastModified(),
                    if (raw.length > MAX_CHARS) raw.substring(0, MAX_CHARS) + "\n[truncated]\n" else raw)
            }

    fun last(ctx: Context): Report? = reports(ctx).firstOrNull()

    fun clear(ctx: Context) { dir(ctx).listFiles()?.forEach { it.delete() } }

    /** True once per new report: the app says so at the next launch. */
    fun takeUnseen(ctx: Context): Report? {
        val r = last(ctx) ?: return null
        val p = ctx.getSharedPreferences(PREFS, 0)
        if (r.time <= p.getLong(SEEN, 0L)) return null
        p.edit().putLong(SEEN, r.time).apply()
        return r
    }

    fun stamp(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    private fun versionOf(ctx: Context): String = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        "${pi.versionName} (${pi.longVersionCode})"
    }.getOrDefault("?")

    private fun processName(): String = Application.getProcessName()

    /** "main" for the app process, the part after ':' for the others (cpudiag) */
    private fun processSuffix(): String =
        processName().substringAfter(':', "main").replace(Regex("[^A-Za-z0-9_]"), "_")
}

/** libdtjni crash.c. Kept by name in proguard-rules.pro. */
object NativeCrash {
    /** Installs (first call) or takes back (later calls) the native signal handlers. */
    @JvmStatic external fun nativeInstall(path: String, tag: String): Boolean
    /** Diagnostics only: a real SIGSEGV in libdtjni, to check the native report on the phone. */
    @JvmStatic external fun nativeTestCrash()
}
