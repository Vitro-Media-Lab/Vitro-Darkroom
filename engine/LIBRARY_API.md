# Library API (dte_ext): the contract between the engine and the app

Everything lives in darktable's own library.db (images, film_rolls, history, flags), so ratings,
duplicates and copied edits behave like darkroom and round-trip through XMP. All functions are in
`dte_ext.h`, exported from libdte, looked up by the app with dlsym (the app falls back gracefully
when a symbol is missing). All take the engine lock; none may be called during a render on the same
thread (the app calls them on its engine thread). Strings returned are g_malloc'd, free with dte_free.

## Film rolls and images

```c
/* import one file (or find it if already in the library). The film roll is the file's folder,
   created on first use, exactly like darktable's import. Returns the imgid (>0) or a DTE_E* (<0).
   Reads EXIF only: no decode. */
int   dte_lib_import(const char *path);

/* import every supported image in a folder (non-recursive), in filename order.
   Returns the film roll id (>0) or DTE_E*. progress (may be NULL) is called with (done, total). */
int   dte_lib_import_folder(const char *folder, void (*progress)(int done, int total, void *user), void *user);

/* [{ "id", "folder", "name" (last path component), "count", "access_timestamp" }] newest first */
char *dte_lib_film_rolls_json(void);

/* images of a film roll, in filename then version order:
   [{ "id", "path", "filename", "version" (0 = original, 1.. = duplicates), "group_id",
      "stars" (0..5), "rejected" (bool), "altered" (bool: history_end > 0), "history_end",
      "history_hash" (hex MD5 of the active history, "" when none),
      "sidecar" (darktable's XMP file name for this version: "A.ARW.xmp", "A_01.ARW.xmp"),
      "width", "height", "datetime" (EXIF, ISO 8601 or ""), "is_raw", "is_ldr" }] */
char *dte_lib_images_json(int film_id);

/* one image, same object shape as above */
char *dte_lib_image_json(int imgid);

/* remove a film roll from the library (files untouched) */
int   dte_lib_remove_film_roll(int film_id);
```

## Opening

```c
/* open a library image by id (needed for duplicates: they share a path). Same result as dte_open. */
dte_image *dte_open_id(int imgid);
/* id of an open image (exists: dte_image_id) */
```

## Rating and culling

```c
/* stars 0..5; rejected toggles the reject flag (darktable keeps stars and reject separately).
   Writes library.db; the next XMP write carries it. */
int dte_lib_set_rating(int imgid, int stars);
int dte_lib_set_rejected(int imgid, int rejected);
```

## Duplicates

```c
/* new version of imgid: virgin = 1 gives an unedited copy (darktable's "duplicate virgin"),
   virgin = 0 copies the full history ("duplicate"). Returns the new imgid. */
int dte_lib_duplicate(int imgid, int virgin);
/* remove a duplicate (version > 0) from the library; refuses the last remaining version */
int dte_lib_remove_image(int imgid);
```

## Copy / paste edits

```c
/* paste src's history onto each of n dst images, as darktable's "paste" does.
   mode 0 = append (darktable's default), 1 = overwrite.
   ops: NULL or a comma separated list of module op names to paste only those ("selective paste").
   Returns the number of images changed, or DTE_E*. */
int dte_lib_paste_history(int src_imgid, const int *dst, int n, int mode, const char *ops);
/* darktable's "discard history" on n images */
int dte_lib_discard_history(const int *imgs, int n);
/* apply a .dtstyle file to n images (reuses dte_apply_style_file's import), mode as above */
int dte_lib_apply_style(const char *dtstyle_path, const int *imgs, int n, int mode);
```

## Thumbnails

```c
/* write a JPEG thumbnail of imgid with the long edge <= max_edge to out_path.
   Unaltered images: the embedded preview if the file has one big enough (raws, most JPEGs via
   downscale), no pipeline run. Altered images: a pipeline render at thumbnail size (half-size raw
   input). Returns DTE_OK or DTE_E*. Safe to call from a background thread (takes the lock). */
int dte_lib_thumbnail(int imgid, int max_edge, const char *out_path);
```

The app caches thumbnails by (imgid, history hash) in its cache dir; `dte_lib_image_json` gives
"history_end" and the app adds a cheap hash via dte_get_history_json when it needs one.

## Implementation notes (engine, Dec 15)

Status: all functions above are implemented (dte_ext.c, dte_open_id in dte.c) and covered by
`engine/tests/lib_test.sh` (ALL PASS on the host, library.db file, engine restarted between steps).

- `history_hash`: darktable's history hash (the value it stores as history_hash.current_hash:
  MD5 over the active history items, the module order and the masks up to history_end), computed
  read-only on every call so it is always current, also after dte edits, history jumps, pastes and
  discards. "" for an image without active history (fresh import, after discard). Key thumbnails
  on (id, history_hash).
- `sidecar`: the file name desktop darktable expects for this version's XMP; the engine never
  writes it (see sidecars below), the app can pass `<folder>/<sidecar>` to dte_save_xmp when it
  exports XMPs for desktop round trips. The XMP itself carries xmp:Rating and
  xmpMM:DerivedFrom="A.ARW"; the version is in the file name, as in darktable.
- Sidecars: dte never writes .xmp files next to images (darktable conf
  write_sidecar_files=never, set at dte_init; DTE_SIDECARS=1 switches to darktable's "after edit").
  Images in shared storage are only read. library.db holds every edit, rating and duplicate.
  dte_save_xmp to an explicit path works as before. Existing sidecars are read at import.
- Ratings: as darktable, setting stars also lifts a rejection; dte_lib_set_rejected(id, 1) keeps
  the stars underneath, (id, 0) brings them back. A duplicate inherits rating and reject.
- Duplicates: darktable's duplicate job (dt_image_duplicate, then discard for virgin or a full
  history copy). Same group as the original.
- Paste: dt_history_copy_and_paste_on_image with the source's module order and darktable's
  "safe" module filter (copy_full off, as its paste); `ops` selects the latest history item of
  each listed module instance (what darktable's selective paste dialog passes). Open handles on a
  changed image re-read their history on the next render.
- Discard: dt_history_delete_on_image (auto-applied presets apply again on the next open).
- Styles: imported with the same rules as dte_apply_style_file, applied with
  dt_styles_apply_to_image (mode 1 = overwrite).
- Removing: dte_lib_remove_image refuses the last version of a file and open images;
  dte_lib_remove_film_roll refuses while one of its images is open (dte_close first).
- Thumbnails: unaltered (darktable's own "altered" test, so auto-applied defaults do not count)
  raws use the largest embedded preview when it covers max_edge, JPEGs are decoded at 1/2..1/8
  scale by libjpeg; both oriented by EXIF. Everything else is rendered from the history (the
  preview mip, as the fit view; a half size mosaic when max_edge is larger than the mip). Host:
  embedded raw preview 19 ms (512 px), 50 thumbnails of 256 px 28 ms each on average, altered
  61 MP raw 0.6 s, altered 50 MP JPEG 1.8 s (decode + preview mip). Import of 50 files: 140 ms.
- Threading: every function takes the engine lock, so a thumbnail waits for a render in flight
  and blocks the next one; run thumbnails on a background thread and keep them small.
