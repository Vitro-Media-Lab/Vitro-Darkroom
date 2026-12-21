/*
  dte_ext.h: presets, styles, film list and module info for the dt darkroom app.

  Owner: modules agent. Implementation: dtandroid/engine/dte_ext.c (built into libdte).
  Same contract as dte.h: plain C, 0 / negative DTE_E* codes, char* results are malloc'd and
  released with dte_free(), dte_last_error() has the text of the last failure on the thread.
  Threading: call these on the engine thread (the thread that makes the other dte_* calls),
  never while a dte_render / dte_export2 of the same process is running on another thread.
  Can be included on its own or from dte.h.
*/
#pragma once

#ifdef __cplusplus
extern "C" {
#endif

#ifndef DTE_API_VERSION
typedef struct dte_image dte_image;
#endif

#define DTE_EXT_VERSION 2

/* ---- module info -------------------------------------------------------------------------- */

/** Display info of a module, for building panels:
    {"op":"exposure","name":"exposure","aliases":"brightness|...","version":6,
     "groups":["basic","tone"],"hidden":false,"deprecated":false,"one_instance":false}
    name / aliases are darktable's (English unless a translation catalog is installed).
    Caller dte_free()s. NULL if the module is unknown. */
char *dte_module_info_json(const char *op);

/* ---- presets ------------------------------------------------------------------------------ */

/** The presets of module `op`, darktable's built-in ones first, then user presets:
    {"op":"sigmoid","version":3,"presets":[{"name":"neutral gray|...","path":["neutral gray",...],
      "builtin":true,"autoapply":false,"op_version":3,"applicable":true}, ...]}
    "name" is the key for dte_apply_preset; "path" splits darktable's "|" submenu levels.
    "applicable": darktable's format filter (raw / non-raw / HDR / monochrome) for img's image;
    true for every preset when img is NULL. Presets that are not applicable can still be
    applied (darktable only hides them from its menu). Caller dte_free()s. */
char *dte_module_presets_json(dte_image *img, const char *op);

/** Apply preset `name` of module `op` to the (first instance of the) module, like picking it in
    darktable's presets menu: the preset's params and blend params, module enabled, one new
    history item. Presets made with an older module version are upgraded with the module's
    legacy_params. DTE_ENOMODULE: unknown op; DTE_EINVAL: no such preset. */
int dte_apply_preset(dte_image *img, const char *op, const char *name);

/* ---- styles ------------------------------------------------------------------------------- */

/** Import a desktop darktable .dtstyle file and apply it to the image (darktable's "append"
    mode: each module of the style is merged into the matching instance, new instances are
    created for multi-instance entries; module order from the style is applied when the style
    carries one). A style of the same name already imported is replaced by the file's.
    If style_name_out != NULL and the call succeeds, *style_name_out receives the style's name
    (dte_free() it). */
int dte_apply_style_file(dte_image *img, const char *path, char **style_name_out);

/** Save the image's current history as a .dtstyle file at `path` (all modules of the history,
    module order included), under style name `name`. Overwrites `path`. */
int dte_save_style_file(dte_image *img, const char *path, const char *name);

/* ---- spektrafilm ---------------------------------------------------------------------------- */

/** Every spektrafilm film and paper profile in the installed packs, read at call time, scanned,
    named, sorted and hashed by darktable's spektrafilm module itself:
    {"default_pack":"<dir>","packs":[{"dir":..,"lut_id":..,"lut_hash":N,"hand_installed":false,
      "profiles":[{"stock":"kodak_portra_400","name":"Kodak Portra 400","hash":N,
                   "kind":"film"|"paper","type":"negative"|"positive","bw":false,
                   "use":"still"|"cine"|"","group":"negative color",
                   "class":"negative"|"slide"|"cine"|"bw"|"paper",
                   "target_print":"kodak_portra_endura","target_print_hash":N,"dev_times":[]}, ...]}],
     "tables":[{"label":..,"lut_hash":N,"reflectance":false,"dir":..}]}
    hash is the value of spektrafilm's film_hash (films) / paper_hash (papers) param.
    group is the section darktable's film/paper combobox files the stock under.
    class (added by dte): paper for kind paper, else bw, else slide (positive), else cine
    (use cine), else negative. Caller dte_free()s. NULL (with an error) when the spektrafilm
    module is not installed. */
char *dte_list_film_profiles_json(void);

/* ---- library (LIBRARY_API.md) --------------------------------------------------------------
   darktable's own library.db: film rolls, images, ratings, duplicates, copy/paste, styles,
   thumbnails. All take the engine lock. Ids are darktable's (images.id, film_rolls.id). */

/** import one file (or find it if already imported); film roll = its folder. imgid > 0 or DTE_E*.
    Reads EXIF (and a sidecar XMP if one exists), no decode. */
int dte_lib_import(const char *path);
/** import every supported image of a folder (not recursive) in filename order; returns the film
    roll id or DTE_E*. progress(done, total, user) may be NULL. */
int dte_lib_import_folder(const char *folder, void (*progress)(int done, int total, void *user), void *user);
/** [{"id","folder","name","count","access_timestamp"}] newest first */
char *dte_lib_film_rolls_json(void);
/** images of a film roll in filename then version order: [{"id","path","filename","version",
    "group_id","stars","rejected","altered","history_end","history_hash","width","height",
    "datetime","is_raw","is_ldr"}]. NULL + DTE_EINVAL for an unknown film roll. */
char *dte_lib_images_json(int film_id);
/** one image, same object */
char *dte_lib_image_json(int imgid);
/** remove a film roll and its images from the library (files untouched); DTE_EINVAL while one
    of its images is open */
int dte_lib_remove_film_roll(int film_id);
/** open a library image by id (duplicates share a path); same as dte_open otherwise */
dte_image *dte_open_id(int imgid);
/** stars 0..5 (lifts a rejection, as darktable does) */
int dte_lib_set_rating(int imgid, int stars);
/** set (1) or clear (0) the reject flag; the stars are kept underneath */
int dte_lib_set_rejected(int imgid, int rejected);
/** new version of imgid; virgin 1 = no history ("duplicate virgin"), 0 = full history. Returns
    the new imgid or DTE_E* */
int dte_lib_duplicate(int imgid, int virgin);
/** remove one version from the library; refuses the last version of a file and open images */
int dte_lib_remove_image(int imgid);
/** paste src's history onto dst[0..n-1]: mode 0 append, 1 overwrite; ops NULL = all, else a comma
    separated list of op names (selective paste). Returns the number of images changed. */
int dte_lib_paste_history(int src_imgid, const int *dst, int n, int mode, const char *ops);
/** discard the history of n images; returns the number changed */
int dte_lib_discard_history(const int *imgs, int n);
/** apply a .dtstyle file to n images, mode 0 append, 1 overwrite; returns the number changed */
int dte_lib_apply_style(const char *dtstyle_path, const int *imgs, int n, int mode);
/** JPEG thumbnail (long edge <= max_edge) of imgid at out_path: unaltered images from the
    embedded preview / the JPEG itself (no pipe), altered ones rendered from their history */
int dte_lib_thumbnail(int imgid, int max_edge, const char *out_path);

/* write darktable's sidecar (.xmp) of imgid next to its file. DTE_OK written, 1 skipped (folder not
   writable, or DTE_SIDECARS=0). Ratings, duplicates, paste, discard and styles write it themselves;
   call this after darkroom edits settle. */
int dte_lib_write_sidecar(int imgid);

#ifdef __cplusplus
}
#endif
