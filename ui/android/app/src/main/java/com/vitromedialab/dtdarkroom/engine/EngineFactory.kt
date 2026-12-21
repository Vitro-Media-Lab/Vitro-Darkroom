package com.vitromedialab.dtdarkroom.engine

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class Backend(val label: String) { GPU_VULKAN("GPU Vulkan"), CPU("CPU"), FAKE("fake engine") }

data class EngineSelection(
    val engine: DarkroomEngine,
    val backend: Backend,
    /** shown as a banner when not null: why we are not on the GPU path */
    val banner: String?,
    val gpuName: String = "",
    val details: List<String> = emptyList(),
)

/**
 * Picks the engine at startup:
 *  1. packaged darktable data installed, libdtjni loads, libdte/libdarktable dlopens
 *     and dte_init succeeds  -> RealEngine (GPU if dtvk came up, else CPU)
 *  2. anything above fails   -> FakeEngine with a banner saying what failed
 *
 * Vulkan 1.1 missing does NOT fall back to the fake engine: darktable still runs on
 * the CPU, which is more useful than a placeholder. Set FAKE_WITHOUT_VULKAN to change.
 */
object EngineFactory {

    private const val FAKE_WITHOUT_VULKAN = false
    private const val TAG = "dt-factory"

    suspend fun create(ctx: Context): EngineSelection = withContext(Dispatchers.IO) {
        val details = ArrayList<String>()
        fun fake(why: String): EngineSelection {
            Log.w(TAG, why)
            return EngineSelection(FakeEngine(ctx), Backend.FAKE, why, details = details + why)
        }

        val data = DataInstaller(ctx)
        if (!data.hasPackagedData()) return@withContext fake("This APK has no darktable engine (UI build). Showing the placeholder engine.")
        val inst = data.install()
        details += "data: ${inst.message}"
        if (!inst.ok) return@withContext fake("darktable data could not be installed: ${inst.message}")

        // environment first: glib may cache HOME/TMPDIR as soon as it is loaded
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        data.setupEnvironment(lowMemory = mi.totalMem < 6L * 1024 * 1024 * 1024)

        if (!NativeBridge.loadJni()) return@withContext fake("libdtjni missing: ${NativeBridge.jniError}")
        NativeBridge.nativeRedirectStdio()
        val loadErr = NativeBridge.nativeLoad(NativeBridge.ENGINE_CANDIDATES)
        if (loadErr.isNotEmpty()) return@withContext fake("darktable library did not load:\n$loadErr")
        details += "engine library: ${NativeBridge.nativeLibName()}"

        val vk = runCatching { JSONObject(NativeBridge.nativeVulkanReport()) }.getOrNull()
        val vkOk = vk != null && !vk.has("error") && (vk.optJSONArray("devices")?.length() ?: 0) > 0
        details += if (vkOk) "vulkan: ${vk!!.optString("instance_version")}, " +
            vk.optJSONArray("devices")!!.getJSONObject(0).optString("name")
        else "vulkan: ${vk?.optString("error") ?: "no report"}"
        if (!vkOk && FAKE_WITHOUT_VULKAN) return@withContext fake("Vulkan 1.1 not available")

        val (engine, err) = RealEngine.create(ctx, data, useGpu = vkOk && data.useGpuFlag.exists())
        if (engine == null) return@withContext fake("darktable did not start: $err")
        if (engine.unsupportedFields.isNotEmpty())
            details += "UI-only fields (engine JSON cannot set them yet): " +
                engine.unsupportedFields.entries.joinToString("; ") { "${it.key}: ${it.value.joinToString(",")}" }
        val backend = if (engine.gpuActive) Backend.GPU_VULKAN else Backend.CPU
        val banner = when {
            backend == Backend.GPU_VULKAN -> null
            !data.useGpuFlag.exists() -> null // CPU is the default; GPU is opt-in in diagnostics
            !vkOk -> "No usable Vulkan 1.1 device: darktable runs on the CPU."
            else -> "Vulkan is present but darktable's GPU backend did not start: running on the CPU. See diagnostics."
        }
        EngineSelection(engine, backend, banner, engine.gpuName, details)
    }
}
