# Engine contract: Kotlin UI <-> libdarktable (headless)

Status: design for the native engine. The Kotlin side exists and is exercised by
`FakeEngine`; the native side does not exist yet. Source baseline: darktable
master 022da78 (2026-12-11).

Kotlin interface: `android/app/src/main/java/com/vitromedialab/dtdarkroom/engine/DarkroomEngine.kt`.
Schema types: `engine/ParamSchema.kt`. Current hand-written schemas: `engine/ModuleCatalog.kt`.

## 1. Shape of the native engine

`NativeEngine : DarkroomEngine` is a thin Kotlin class over one JNI library,
`libdtengine.so` (arm64-v8a), which links a headless `libdarktable` built with
`init_gui = FALSE`. No GTK, no Lua, no OpenMP threads beyond what the pipe asks
for, OpenCL calls routed into the Vulkan shim (`dtandroid/shim`).

The best template already in the tree is **`src/mcp/` (darktable-mcp)**, new in
master. It is a headless sibling of darktable-cli that links libdarktable
directly and already does most of what this contract needs:

| need | already in `src/mcp/dt_bridge.c` |
|---|---|
| init without GUI, throwaway library | `main.c`: `dt_init(argc, argv, FALSE, TRUE, NULL)` with `--library :memory:` |
| list modules | `dt_bridge_list_modules_json()` |
| param schema from introspection | `dt_bridge_module_schema_json(op)`: name, type, offset, min, max, default, enum values |
| params blob <-> fields | `dt_bridge_decode_params_json(op, hex)`, `dt_bridge_encode_params_hex(op, fields)` |
| import a loose file | `_import_file()` |
| apply history entries | `_apply_entry()` |
| render | `dt_bridge_render_png()` (export pipe into a memory format module) |

Plan: compile `dt_bridge.c` into `libdtengine.so` unchanged where possible and
add a small `jni_engine.c` that keeps a long-lived `dt_develop_t` and preview
pipes (the MCP bridge is request/response and rebuilds state per call; the
darkroom needs a persistent dev with live history).

## 2. Startup and image open

```
JNI_OnLoad
nativeInit(configDir, cacheDir, dataDir)      // dataDir = APK-extracted share/darktable
  dt_init(argc, argv, init_gui=FALSE, load_data=TRUE, NULL)
    argv: --library :memory: --configdir <files>/dt --cachedir <cache>/dt
          --datadir <dataDir> --moduledir <nativeLibDir>  (if iops stay dlopen'ed)
          --conf opencl=TRUE (Vulkan shim) --conf plugins/darkroom/workflow=scene-referred (sigmoid)
nativeOpen(fd, displayName) -> ImageInfo
  rawspeed reads from the fd (dup'ed). Path for dt_image_import: /proc/self/fd/<n>
  is the cheapest; if rawspeed or exiv2 need seeking by path, copy to cache first.
  dt_image_import(film_id, path, ...)  -> imgid
  dt_dev_init(&dev, FALSE); dt_dev_load_image(&dev, imgid)
  auto-applied presets run here (Elijah's main preset applies the 14-module stack)
```

Modules: darktable builds each iop as a shared object loaded with `dlopen`.
On Android, either ship them as `lib*.so` in the APK's native lib dir and point
`--moduledir` there, or link them statically and replace the loader's directory
scan with a table. Static is simpler for the 14-module MVP.

## 3. Schemas

`modules()` returns `List<ModuleSchema>`. Two layers, merged at startup:

1. **Fields, generated.** `dt_bridge_module_schema_json(op)` walks
   `so->get_introspection_linear()`. Each `dt_introspection_field_t` gives
   `header.field_name`, `header.type`, `header.offset`, `header.description`
   (the `$DESCRIPTION`), and per type `Min` / `Max` / `Default` (from `$MIN`,
   `$MAX`, `$DEFAULT`) or the enum value list with their `$DESCRIPTION`s.
   Mapping:
   - FLOAT -> `FloatField`, INT/UINT/SHORT/... -> `IntField`, BOOL -> `BoolField`,
     ENUM -> `EnumField` (darktable integer values, not positions)
   - spektrafilm `film_hash` / `paper_hash` (uint32) -> `HashChoiceField`
     (by name, from the overlay below)
   - ARRAY of scalars -> one field per element named `name[i]`, the same path
     syntax `dt_bauhaus_slider_from_params(self, "saturation[0]")` uses.
     NOTE: `dt_bridge.c` currently skips arrays (`_is_scalar()`); it needs the
     element walk added for channelmixerrgb (`saturation[]`, `lightness[]`, ...)
     and rawprepare (`raw_black_level_separate[]`).
   - char[] and anything else -> `HiddenField` with `ParamValue.Raw`.
   The struct `params_version` becomes `ModuleSchema.version`.
2. **Presentation, hand-maintained overlay** (`assets/schema_overlay/<op>.json`):
   pages, sections, section toggles, soft ranges, display factor and unit,
   digits, visibility rules, value presets (spektrafilm formats). darktable keeps
   all of this in `gui_init()` C code, which introspection cannot see. The
   current `ModuleCatalog.kt` is exactly this overlay plus the fields, written as
   Kotlin; it converts mechanically. Visibility rules become a tiny expression
   form (`"mode == 4"`, `"!scan_film"`).

At startup the engine logs any overlay entry that names a field the introspection
does not have, and any introspected field the overlay does not place. That is
the early warning when master changes a params struct (it does: spektrafilm is
at version 3 and still moving).

Runtime choices: `dynamicChoices("spektrafilm", "film_hash" | "paper_hash")`
lists the installed data pack's profiles (`sf_prof_entry_t`: stock, name, stage)
with their hash, `_name_hash(stock)` = darktable `dt_hash` (djb2 xor, seed 5381)
folded to 32 bits. `SpektraStocks.nameHash()` reproduces it in Kotlin.

## 4. Params and history

Params cross JNI as the raw params blob of the module (`byte[]`, `params_size`
bytes, little-endian, exactly the C struct) plus the op name and
`multi_priority`. Kotlin encodes/decodes with the schema offsets. A string/JSON
path through `dt_bridge_encode_params_hex()` also works and is easier to debug;
use it first, switch to blobs if profiling says so.

| Kotlin | native |
|---|---|
| `setParams(key, values, MERGE_WITH_TOP)` | copy blob into `module->params`, `dt_dev_add_history_item_ext(dev, module, enable=TRUE, ...)` (merges into the top item when it is the same instance, like the GTK darkroom), then `dt_dev_pixelpipe_synch_all` on the next render |
| `setParams(..., NEW_ITEM)` | `dt_dev_add_new_history_item()` semantics: always a new item |
| `setEnabled` | `module->enabled = on`, add history item |
| `resetModule` | copy `module->default_params`, add history item |
| `undo` / `redo` / `jumpTo(n)` | `dt_dev_pop_history_items(dev, n)` with `dev->history_end = n` |
| `compressHistory` | `dt_dev_write_history(dev)`, `dt_history_compress_on_image(imgid)`, reload history |
| `history()` | walk `dev->history` (op, multi_priority, module version, enabled, params) and `dev->history_end` |
| `importXmp(fd)` | `dt_exif_xmp_read(img, path, 1)` then reload dev history |
| `exportXmp(fd)` | `dt_dev_write_history(dev)` then `dt_exif_xmp_write()` / `dt_image_write_sidecar_file()` to a temp path, copy into the fd |

History labels: Kotlin builds them from the schema (`HistoryStack.describe()`),
so the native side only sends data.

Before/after: `HistoryState.baseline` is `history_end` right after open (after
auto-applied presets). The before view is a render with
`PreviewRequest.historyEnd = baseline`, done on a second dev or by temporarily
popping history on a dedicated preview pipe; never by mutating the live
`history_end` (the live pipe cache would be thrown away on every press).

## 5. Rendering

```
renderPreview(PreviewRequest{width,height,roi,historyEnd,buffer,channel}) -> PreviewFrame
```

Pipes, one per channel:

| channel | darktable equivalent | size |
|---|---|---|
| FULL_FRAME | `dt_dev_pixelpipe_init_preview` (the navigation/preview pipe) | viewport size, whole image |
| DETAIL | the darkroom "full" pipe | viewport size, ROI only, at the zoom's scale |
| THUMBNAIL | `dt_dev_pixelpipe_init_thumbnail` | small, filmstrip |

Each render: `dt_dev_pixelpipe_set_input` (mipmap level chosen from scale),
`dt_dev_pixelpipe_synch_all` if history changed, then
`dt_dev_pixelpipe_process(pipe, dev, x, y, w, h, scale)` with `x, y, scale`
computed from `roi` and the requested size. Output is `pipe->backbuf` (8-bit
RGBA after colorout + the display transform; for a P3 phone, set the display
profile to Display P3 and tag the frame).

### Threading

- One native worker thread per pipe, created in `nativeInit`. darktable's pipe
  is not re-entrant; a pipe is only ever touched by its own thread.
- History and params changes go through one **dev lock** thread (darktable's
  `dev->history_mutex`). Kotlin's `setParams` posts to it and suspends until the
  item is added; it does not wait for a render.
- Kotlin calls `renderPreview` from any coroutine. `NativeEngine` keeps the
  current request per channel. A new request on a channel:
  1. calls `dt_dev_pixelpipe_set_shutdown(pipe, DT_DEV_PIXELPIPE_STOP_...)`
     on the running one (the atomic `pipe->shutdown` darktable already checks
     between modules and inside long modules),
  2. resumes the old caller with `CancellationException`,
  3. queues itself. Only the newest request per channel is ever queued.
- Coroutine cancellation (e.g. the UI's `collectLatest`) does the same through
  `suspendCancellableCoroutine { cont.invokeOnCancellation { nativeCancel(id) } }`.
- Export uses its own `dt_dev_pixelpipe_init_export` pipe and thread and never
  cancels or is cancelled by previews.
- OpenCL/Vulkan: one device queue shared by pipes, serialized by the shim, as
  darktable serializes per device (`dt_opencl_lock_device`).

### Buffer ownership

- `PreviewBufferKind.BITMAP`: Kotlin allocates nothing. The native side creates
  an `android.graphics.Bitmap` (ARGB_8888) through JNI
  (`Bitmap.createBitmap`), locks it with `AndroidBitmap_lockPixels`, copies
  `backbuf` in (converting darktable's RGBA float or 8-bit BGRA as needed),
  unlocks, returns it. Ownership is Kotlin's. A small pool keyed by size avoids
  churn during drags; returned frames are recycled only after the next frame
  replaces them on screen.
- `PreviewBufferKind.HARDWARE_BUFFER`: native allocates an `AHardwareBuffer`
  (R8G8B8A8_UNORM, or R16G16B16A16_FLOAT for an HDR/wide-gamut path), writes
  it from the Vulkan shim directly when the last module ran on the GPU (no CPU
  round trip), and returns it wrapped as `android.hardware.HardwareBuffer` via
  `AHardwareBuffer_toHardwareBuffer`. Kotlin wraps it with
  `Bitmap.wrapHardwareBuffer()` for Compose and calls `close()` when done
  (`PreviewFrame.close()`). The native side holds no reference after return.
- The input raw buffer, mipmaps and pipe caches stay native for the life of
  the open image. Nothing large crosses JNI except the output frame.

Memory: a 61 MP a7R IV raw is ~122 MB as uint16 mosaic and ~980 MB as RGBA
float at full size. The preview pipes never run at full size; DETAIL runs only
the visible ROI. Export at full res must tile (darktable's tiling already
handles it; set `--conf host_memory_limit` and `singlebuffer_limit` from
`ActivityManager.getMemoryClass()`).

## 6. JNI surface (proposed)

```kotlin
internal object Jni {
    external fun init(configDir: String, cacheDir: String, dataDir: String, args: Array<String>): Long
    external fun modulesJson(engine: Long): String                  // list + per-op schema JSON
    external fun open(engine: Long, fd: Int, name: String): String   // ImageInfo JSON
    external fun pipeState(engine: Long): ByteArray                  // packed (op, prio, ver, enabled, blob)*
    external fun setParams(engine: Long, op: String, prio: Int, blob: ByteArray, newItem: Boolean): ByteArray // history
    external fun setEnabled(engine: Long, op: String, prio: Int, on: Boolean): ByteArray
    external fun historyOp(engine: Long, kind: Int, arg: Int): ByteArray   // undo/redo/jump/compress/reset
    external fun render(engine: Long, reqId: Long, channel: Int, w: Int, h: Int,
                        l: Float, t: Float, r: Float, b: Float, historyEnd: Int, hw: Boolean): Any? // Bitmap|HardwareBuffer|null if cancelled
    external fun cancel(engine: Long, reqId: Long)
    external fun export(engine: Long, fd: Int, optionsJson: String, progress: ProgressSink): String
    external fun xmpRead(engine: Long, fd: Int): ByteArray
    external fun xmpWrite(engine: Long, fd: Int)
    external fun wbConvert(engine: Long, toTempTint: Boolean, a: Float, b: Float, c: Float, d: Float): FloatArray
    external fun shutdown(engine: Long)
}
```

`render` blocks its calling thread (an engine-owned dispatcher, not
`Dispatchers.Default`), returns `null` when cancelled, and `NativeEngine`
turns that into `CancellationException`.

White balance: temperature and tint are a GUI view over the coefficients in
darktable (`src/iop/temperature.c` converts through the camera matrix). They
need the open image, so they are an engine call (`wbConvert`), not Kotlin math.

## 7. Verification hooks

- `FakeEngine.exportXmp()` writes real params blobs for modules whose struct is
  all 4-byte scalars (spektrafilm, exposure, sigmoid, highlights, sharpen,
  contrastntexture, flip, temperature). Loading such an XMP into desktop
  darktable 022da78+ is a cheap end-to-end check of the schema transcription.
- Once the native engine exists, a unit test should diff
  `ModuleCatalog` fields against `dt_bridge_module_schema_json` for all 14 ops.
