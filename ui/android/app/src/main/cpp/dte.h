/*
  dte.h: darktable engine C API for the Android app (JNI) and the x86 test driver (dte-cli).

  Owner: host agent. Implementation: dtandroid/engine/dte.c (headless libdarktable, based on
  src/mcp/dt_bridge.c and src/cli/main.c). PLAN.md decision 6.

  Contract
  - Plain C, no glib or darktable types in this header, so JNI code includes only this.
  - Threading (v2): every function may be called from any thread; calls are serialized on one
    internal engine lock, so one call runs at a time (a dte_render issued while dte_export2
    runs waits until the export ends). Recommended: one engine thread for all calls.
    Lock free, from any thread, at any time:
      writing *cancel of a dte_render in flight, dte_export_progress(), dte_cancel_export(),
      dte_trim_memory() (deferred to the end of the call in flight when the engine is busy),
      dte_gpu_active(), dte_gpu_name(), dte_free().
    dte_last_error() is per thread: it reports the last failing call made on that thread.
  - State (v2): each open image keeps a live darktable develop and two persistent pixelpipes
    with darktable's pixelpipe cache, like the darkroom: a preview pipe (fit view, fed from the
    ~1440 px preview mip) and a full pipe (zoomed view, fed from the decoded raw, processing only
    the visible region). Edits (dte_set_params_json, dte_set_enabled, dte_load_xmp) reach the
    pipes on the next dte_render; only the changed module and those after it are reprocessed.
  - Return codes: 0 = success, negative = error (DTE_E*). On error dte_last_error() has text.
  - Strings returned as char* are malloc'd; release with dte_free().
  - Paths are UTF-8 filesystem paths.
*/
#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define DTE_API_VERSION 2

typedef struct dte_image dte_image;

enum dte_error
{
  DTE_OK = 0,
  DTE_EINVAL = -1,     // bad argument
  DTE_ENOINIT = -2,    // dte_init not called or failed
  DTE_EIO = -3,        // file missing / unreadable / unwritable
  DTE_EDECODE = -4,    // raw or XMP could not be parsed
  DTE_ENOMODULE = -5,  // unknown iop name
  DTE_EPARAMS = -6,    // params JSON does not match the module's params
  DTE_EPIPE = -7,      // pixelpipe failed
  DTE_ECANCELED = -8,  // *cancel became nonzero
  DTE_ENOMEM = -9,
};

enum dte_format
{
  DTE_FORMAT_JPEG = 0,   // 8 bit, output profile from the history (sRGB by default), quality 1..100
  DTE_FORMAT_TIFF16 = 1, // 16 bit, output profile from the history (sRGB by default)
  DTE_FORMAT_PFM32 = 2,  // debug/tests: float RGB PFM, linear Rec2020, straight from the pipe
};

/* ---- lifetime --------------------------------------------------------------------------- */

/** Initialize headless darktable.
    datadir:   darktable's share dir (contains darktableconfig.xml, kernels-spv/, rawspeed/,
               color/, lensfun/ ..., and plugins/ for iop .so files unless built in)
    configdir: darktablerc + library.db live here (created if missing)
    cachedir:  mipmap / kernel / pipeline caches
               dte_init sets XDG_DATA_HOME to the PARENT of datadir (before any glib call),
               so data darktable finds via g_get_user_data_dir()/darktable/... lives inside
               datadir too: spektrafilm film packs go in <datadir>/spektrafilm/ (Android:
               datadir = <filesDir>/share/darktable, XDG_DATA_HOME = <filesDir>/share).
    use_gpu:   1 = Vulkan (dtvk) when a usable device exists, else silently CPU;
               0 = CPU only.
    Returns 0 or a negative DTE_E* code. Safe to call once per process. */
int dte_init(const char *datadir, const char *configdir, const char *cachedir, int use_gpu);

/** 1 if the GPU path is active after dte_init, 0 if CPU. */
int dte_gpu_active(void);
/** human readable GPU name ("Adreno (TM) 740 (Vulkan 1.3 ...)") or "" if none. Static string. */
const char *dte_gpu_name(void);

/** Shut darktable down. All images must be closed first. */
void dte_shutdown(void);

/** Text of the last error on the engine thread, or "". Static/thread local, do not free. */
const char *dte_last_error(void);

/** Release a string returned by this API. */
void dte_free(void *p);

/* ---- images ----------------------------------------------------------------------------- */

/** Import a raw (or JPEG/TIFF) file into the library DB and open it for editing.
    Loads a sidecar <file>.xmp if present (darktable's normal import behavior), otherwise the
    image starts with darktable's auto-applied defaults (scene-referred workflow).
    Returns NULL on error. */
dte_image *dte_open(const char *raw_path);

/** Replace the image's history with the one in a darktable XMP (e.g. Elijah's preset).
    The XMP may come from any image; only the history stack and module order are used. */
int dte_load_xmp(dte_image *img, const char *xmp_path);

/** Write the current history as a darktable XMP sidecar to xmp_path. */
int dte_save_xmp(dte_image *img, const char *xmp_path);

/** Size in pixels of the fully processed image (after crop/flip etc.) at 100%. */
int dte_get_dimensions(dte_image *img, int *width, int *height);

void dte_close(dte_image *img);

/* ---- editing ---------------------------------------------------------------------------- */

/** Set the params of the (first instance of the) module `op` (e.g. "exposure", "spektrafilm")
    from a JSON object of field name -> value, using darktable's params introspection.
    Fields not present keep their current values. Adds/updates a history item.
    Creates and enables the module if it is not in the history yet. */
int dte_set_params_json(dte_image *img, const char *op, const char *json);

/** Current params of module `op` as a JSON object (field name -> value). Caller dte_free()s.
    NULL if the module is unknown. */
char *dte_get_params_json(dte_image *img, const char *op);
/* the module's default params for this image as JSON (same shape as dte_get_params_json), e.g.
   color calibration's camera illuminant x, y; NULL on error. Free with dte_free. */
char *dte_get_default_params_json(dte_image *img, const char *op);

/** Enable (1) or disable (0) module `op`. Adds a history item. */
int dte_set_enabled(dte_image *img, const char *op, int enabled);

/** History as JSON: {"iop_order":"v5.0", "items":[{"num":0,"op":"rawprepare",
    "multi_priority":0,"multi_name":"","enabled":true,"params":{...}}, ...],
    "history_end":N}. Caller dte_free()s. */
char *dte_get_history_json(dte_image *img);

/** v2. darktable's history jump (darkroom's history panel): only the first `end` history items
    are active (0 = none, the image as imported with its defaults; dte_get_history_json's
    "history_end" is the current value, items beyond it are the redo tail). The next
    dte_set_params_json / dte_set_enabled after a jump drops the redo tail and appends, as darkroom
    does. Undo = end - 1, redo = end + 1. DTE_EINVAL if end is outside 0..number of items. */
int dte_set_history_end(dte_image *img, int end);

/** v2. darktable's "compress history stack": one item per module instance, history_end at the
    top. A redo tail (history_end below the top) is dropped first, as darkroom does. The rendered
    result does not change. */
int dte_compress_history(dte_image *img);

/** JSON schema of a module's params (field names, types, min/max/default, enum values),
    for building UI controls. Caller dte_free()s. NULL if unknown module. */
char *dte_module_schema_json(const char *op);

/* ---- output ----------------------------------------------------------------------------- */

/** Render into an RGBA8 buffer (sRGB, alpha = 255).
    out_w, out_h: size of the destination in pixels; rgba points at out_h rows of `stride`
                  bytes (stride >= 4 * out_w).
    zoom <= 0: fit the whole processed image into out_w x out_h, centered, borders black
            (letterbox). Preview pipe, fed from the preview mip (about 1440 px on the long edge):
            the result is never larger than that mip (no upscaling), same as v1.
    zoom > 0: scale relative to the full resolution processed image (1.0 = 100%, 0.5 = 50%,
            2.0 = 200%). Renders exactly the out_w x out_h window at that scale centered on
            (cx, cy) with the full pipe from the decoded raw, processing only that region (plus
            the margins modules need). The window is clamped to the image; if the scaled image
            is smaller than the window it is centered with black borders. The first zoom render
            after dte_open or a dte_trim_memory(>= UI_HIDDEN) decodes the raw again.
    cx, cy: center of the view in normalized processed-image coordinates (0..1, clamped);
            ignored when zoom <= 0.
    cancel: optional; if another thread sets *cancel != 0 the render stops before the next
            module and returns DTE_ECANCELED (buffer content undefined). Modules that finished
            stay cached, so the next render continues from there.
    Repeating a render with unchanged history and geometry is a cache hit (a few ms).
    Uses the GPU when dte_gpu_active(). */
int dte_render(dte_image *img, int out_w, int out_h, float zoom, float cx, float cy,
               uint8_t *rgba, int stride, volatile int *cancel);

/** v2. Progress of the dte_render in flight, 0..1, from any thread (lock free): modules done /
    modules that actually run in this render (cache hits excluded; known once the first module
    starts, 0.0 until then, e.g. while the raw loads). 1.0 when no render is running. */
double dte_render_progress(void);

/** v1: full resolution, high quality export (darktable-cli equivalent), same as
    dte_export2(img, out_path, format, quality, 0, 1). format = enum dte_format, quality used for
    JPEG only. Tests: DTE_EXPORT_MAX=N bounds it, DTE_HQ=0 turns hq off. */
int dte_export(dte_image *img, const char *out_path, int format, int quality);

/** v2. Export with a size bound and a quality switch. Thread: engine thread; blocks the
    engine (other calls wait) until done. Poll dte_export_progress() from any thread.
    format:        enum dte_format; quality: JPEG 1..100.
    max_long_edge: 0 = full size, else the long edge of the output in pixels (never upscales).
    hq:            1 = process at full resolution and downscale at the end (darktable's
                   "high quality resampling"; peak memory as a full size export),
                   0 = downscale right after demosaic (darktable's default export; far less
                   memory and time). With hq 0 and max_long_edge <= half the image's long
                   edge, the pipe reads a half size mosaic (2x2 binned, like darkroom's preview
                   input) instead of the full raw, and the decoded raw is dropped from memory
                   for the rest of the export (a later zoom render decodes it again).
                   App default: max_long_edge 4096, hq 0 (61 MP a7R IV, 14 module preset:
                   peak RSS ~950 MB). hq 1 at any size and full size exports need ~3.5-3.9 GB
                   on that file: warn on 4 GB phones. Measurements: STATUS_V2.md.
    Returns 0, DTE_ECANCELED after dte_cancel_export(), or another DTE_E* code. */
int dte_export2(dte_image *img, const char *out_path, int format, int quality, int max_long_edge, int hq);

/** v2. Progress of the export in flight, 0..1, from any thread (lock free).
    Steps: loading the raw, each module of the pipe, writing the file. Returns 1.0 after an
    export finished successfully (until the next one starts), 0.0 when idle, failed or
    canceled. */
double dte_export_progress(void);

/** v2. Ask the export in flight to stop before its next module (any thread, lock free).
    dte_export2 then returns DTE_ECANCELED and no file is written. No-op when idle. */
void dte_cancel_export(void);
/* the next dte_set_params_json / dte_set_enabled starts a new history item even if the same module
   is on top (darktable merges those by default): one undo step per field or gesture */
int dte_history_break(dte_image *img);
/* on: dte_render shows the image "before" the edit but in the edit's geometry: modules that move
   pixels (crop, rotate & perspective, lens, orientation, ...) keep their history, every other
   module is at darktable's defaults. Same dimensions as the edit, so zoom and position line up.
   Nothing is written to the history. Turn it off before editing or exporting. */
int dte_set_before(dte_image *img, int on);
/* any thread, after raising a render's cancel flag: abort it as early as darktable can */
void dte_cancel_poke(void);

/* ---- memory ----------------------------------------------------------------------------- */

/* Android ComponentCallbacks2.onTrimMemory levels, pass them through unchanged */
enum dte_trim_level
{
  DTE_TRIM_RUNNING_MODERATE = 5,
  DTE_TRIM_RUNNING_LOW = 10,
  DTE_TRIM_RUNNING_CRITICAL = 15,
  DTE_TRIM_UI_HIDDEN = 20,
  DTE_TRIM_BACKGROUND = 40,
  DTE_TRIM_MODERATE = 60,
  DTE_TRIM_COMPLETE = 80,
};

/** v2. Drop caches. Callable from any thread: when the engine is busy the trim is deferred
    to the end of the call in flight (never blocks the caller).
    any level:                       zoom (full) pipe cache lines
    >= UI_HIDDEN or RUNNING_CRITICAL: the whole full pipe + the decoded raw (DT_MIPMAP_FULL);
                                      the next zoom render or history change reloads the raw
    >= COMPLETE:                     the preview pipe too (next fit render recomputes all
                                      modules from the small preview mip)
    History, open images and the live develop state are kept at every level. */
void dte_trim_memory(int level);

/* ---- diagnostics ------------------------------------------------------------------------ */

/** Per module timing / device of the last dte_render or dte_export(2) as JSON (v2: only the
    modules that actually ran; cache hits are not listed):
    {"device":"gpu"|"cpu", "total_ms":..., "modules":[{"op":"demosaic","device":"gpu",
    "ms":12.3}, ...]}. Caller dte_free()s. */
char *dte_last_pipe_stats_json(void);

/* extensions (presets, styles, film list, ...): modules agent, dte_ext.c */
#include "dte_ext.h"

#ifdef __cplusplus
}
#endif
