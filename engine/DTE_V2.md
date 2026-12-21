# dte v2: what the engine and the app agree on (coordinator spec, Dec 14)

Elijah tested 0.2.0 on his Moto G 5G 2024 (4 GB RAM, Adreno 619, CPU path). Findings and asks:
- Preview from DT_MIPMAP_F works: his ARW renders the full 14-module stack in ~1.1 s at 720 px.
- Every edit is still slow: each dte_render is a fresh dt_imageio_export (pixelpipe created ~0.1-0.25 s, nothing cached,
  every module recomputed). He wants edits to feel fast.
- Zoom only crops the 1440 px preview mip. He wants zooming to load real resolution.
- Export reads the full 61 MP raw at hq and the app dies (OOM or killed while the system file picker is in front).
- Minimizing the app restarts it (process killed in the background), so the image reloads every time.
- He wants export progress, probably in the notification tray.

## Engine (dte.h API version 2; keep v1 functions working)

1. Persistent pipes per dte_image, like darktable's darkroom:
   - a preview pipe fed from DT_MIPMAP_F (fit view), and
   - a full pipe fed from DT_MIPMAP_FULL that only processes the requested region (zoomed view),
   both kept alive between calls with darktable's pixelpipe cache, so that changing one module's params only
   reprocesses from that module on. History changes from dte_set_params_json / dte_set_enabled / dte_load_xmp must
   reach the live dev/pipes without a full rebuild (darktable's dt_dev_pixelpipe_change / synch_top / synch_all).
2. dte_render(img, out_w, out_h, zoom, cx, cy, rgba, stride, cancel):
   - zoom <= 0: fit the whole image into out_w x out_h from the preview pipe (as now, but cached).
   - zoom > 0: zoom is the scale relative to full resolution (1.0 = 100%, 0.5 = 50%), (cx, cy) the normalized center
     of the view. Render exactly the visible out_w x out_h window at that scale with the full pipe (ROI only,
     never the whole full-res image). Clamp the window to the image.
   - cancel: checked between modules (darktable's pipe shutdown flag), so a newer request stops an older one fast.
3. int dte_export2(dte_image*, const char *path, int format, int quality, int max_long_edge, int hq):
   - max_long_edge 0 = full size. The app's default is 4096. Must not OOM a 4 GB phone at the default; measure peak RSS
     on the host for his 61 MP ARW with the 14-module preset and report it. Full size is allowed (the app warns).
   - double dte_export_progress(void): 0..1 while an export runs (modules done / modules in pipe is fine), thread safe,
     pollable from another thread. dte_cancel_export() optional but nice.
   - dte_export keeps working (calls dte_export2 with max 0, hq 1).
4. void dte_trim_memory(int level): drop caches when Android asks (onTrimMemory), at least the full pipe's cache and
   the mipmap FULL buffer when backgrounded.

## App

- A foreground service (EngineService) keeps the process and the darktable engine alive while an image is open;
  low-priority ongoing notification "dt darkroom: <image name>". Android 14+: foregroundServiceType specialUse with the
  PROPERTY_SPECIAL_USE_FGS_SUBTYPE property; POST_NOTIFICATIONS runtime request. Stop when the image is closed or the
  task is removed.
- The engine is a process singleton (not owned by the ViewModel). A recreated Activity/ViewModel reattaches to the
  engine and the image already open, with its history and last preview bitmap, and does not re-render on resume.
- Export: options sheet with long edge 2048 / 4096 (default) / full (full shows a warning that it may run out of memory
  on 4 GB phones, but lets him proceed), JPEG quality. Progress bar in the notification (and in-app), completion
  notification with an "open" action; export keeps running if the app is backgrounded.
- Rendering: debounce slider drags (render only the latest state, cancel in-flight renders); fit view uses zoom <= 0;
  when the user zooms past fit and the view settles (~150 ms), request a zoom > 0 render of exactly the visible window
  and draw it over the scaled preview until it arrives.
- Call dte_trim_memory from onTrimMemory.
- GPU stays off by default (Adreno 619 loses the device in spektrafilm; slower than CPU at preview size).
