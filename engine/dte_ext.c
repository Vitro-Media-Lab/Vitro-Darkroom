/*
  dte_ext.c: presets, styles, spektrafilm film list and module info (dte_ext.h).

  Owner: modules agent. Built into libdte next to dte.c (engine/CMakeLists.txt).
  Everything here is darktable's own code driven headless:
  - presets: data.presets rows (built-in ones are written by each module's init_presets at
    dt_init), applied through dt_styles_apply_style_item, the path darktable uses to paste a
    module into a history (legacy params upgrade, blend params, merge into the instance)
  - styles: dt_styles_import_from_file / dt_styles_apply_to_image / dt_styles_create_from_image /
    dt_styles_save_to_file
  - films: dt_iop_spektrafilm_profiles_json(), exported by the spektrafilm module (patch
    "spektrafilm: profile list for embedders")
  dte.c owns the image state; the few things needed from it are reached through the functions
  below. They are weak so this file links before dte.c provides them; the fallbacks are
  documented in STATUS_MODULES.md (request R2).
*/
#include <math.h>
#include "common/exif.h"
#include "dte.h"
#include "dte_ext.h"

#include "common/darktable.h"
#include "common/database.h"
#include "common/datetime.h"
#include "common/film.h"
#include "common/grouping.h"
#include "common/mipmap_cache.h"
#include "common/ratings.h"
#include "develop/imageop_math.h"
#include "imageio/imageio_common.h"
#include "imageio/imageio_jpeg.h"
#include "imageio/imageio_module.h"
#include "common/debug.h"
#include "common/history.h"
#include "common/image_cache.h"
#include "common/iop_order.h"
#include "common/presets.h"
#include "common/styles.h"
#include "common/utility.h"
#include "common/spektra_fetch.h"
#include "control/conf.h"
#include "control/control.h"
#include "develop/develop.h"
#include "develop/imageop.h"

#include <glib/gstdio.h>
#include <json-glib/json-glib.h>
#include <stdarg.h>
#include <setjmp.h>

/* ---- glue to dte.c ------------------------------------------------------------------------ */

int dte_image_id(dte_image *img) __attribute__((weak));
void dte_image_history_changed(dte_image *img) __attribute__((weak));
void dte_set_last_error(int code, const char *msg) __attribute__((weak));
void dte_engine_lock(void) __attribute__((weak));
void dte_engine_unlock(void) __attribute__((weak));
void dte_engine_lock_light(void) __attribute__((weak));
void dte_engine_unlock_light(void) __attribute__((weak));
int dte_imgid_is_open(int imgid) __attribute__((weak));
void dte_imgid_history_changed(int imgid) __attribute__((weak));

static __thread char _xerr[512];

static int _xfail(int code, const char *fmt, ...)
{
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(_xerr, sizeof(_xerr), fmt, ap);
  va_end(ap);
  dt_print(DT_DEBUG_ALWAYS, "[dte_ext] %s", _xerr);
  if(dte_set_last_error) dte_set_last_error(code, _xerr);
  return code;
}

static void _lock(void)
{
  if(dte_engine_lock) dte_engine_lock();
}

static void _unlock(void)
{
  if(dte_engine_unlock) dte_engine_unlock();
}

/* fallback: dt_imgid_t imgid is the first member of struct dte_image (dte.c) */
static dt_imgid_t _imgid(dte_image *img)
{
  if(!img) return NO_IMGID;
  return dte_image_id ? dte_image_id(img) : *(const dt_imgid_t *)img;
}

/* the library history of img changed behind dte.c's back: make it reload. Fallback: an XMP
   save + load through the public API (dte_load_xmp marks the image dirty) */
static int _history_changed(dte_image *img)
{
  if(dte_image_history_changed)
  {
    dte_image_history_changed(img);
    return DTE_OK;
  }
  char cache[PATH_MAX] = { 0 };
  dt_loc_get_user_cache_dir(cache, sizeof(cache));
  gchar *tmp = g_strdup_printf("%s/dte_ext_%d.xmp", cache, (int)_imgid(img));
  int r = dte_save_xmp(img, tmp);
  if(!r) r = dte_load_xmp(img, tmp);
  g_unlink(tmp);
  g_free(tmp);
  return r;
}

static dt_iop_module_so_t *_so(const char *op)
{
  if(!op) return NULL;
  for(GList *l = darktable.iop; l; l = g_list_next(l))
  {
    dt_iop_module_so_t *so = l->data;
    if(!strcmp(so->op, op)) return so;
  }
  return NULL;
}

static char *_json_out(JsonBuilder *b)
{
  JsonGenerator *g = json_generator_new();
  JsonNode *root = json_builder_get_root(b);
  json_generator_set_root(g, root);
  gchar *s = json_generator_to_data(g, NULL);
  json_node_unref(root);
  g_object_unref(g);
  g_object_unref(b);
  return s;
}

/* ---- module info -------------------------------------------------------------------------- */

static char *_module_info_json(const char *op)
{
  dt_iop_module_so_t *so = _so(op);
  if(!so)
  {
    _xfail(DTE_ENOMODULE, "unknown module '%s'", op ? op : "(null)");
    return NULL;
  }
  static const struct { int bit; const char *name; } groups[] = {
    { IOP_GROUP_BASIC, "basic" },         { IOP_GROUP_TONE, "tone" },
    { IOP_GROUP_COLOR, "color" },         { IOP_GROUP_CORRECT, "correct" },
    { IOP_GROUP_EFFECT, "effect" },       { IOP_GROUP_TECHNICAL, "technical" },
    { IOP_GROUP_GRADING, "grading" },     { IOP_GROUP_EFFECTS, "effects" },
  };
  const int flags = so->flags ? so->flags() : 0;
  const int grp = so->default_group ? so->default_group() : 0;
  JsonBuilder *b = json_builder_new();
  json_builder_begin_object(b);
  json_builder_set_member_name(b, "op");
  json_builder_add_string_value(b, so->op);
  json_builder_set_member_name(b, "name");
  json_builder_add_string_value(b, so->name ? so->name() : so->op);
  json_builder_set_member_name(b, "aliases");
  json_builder_add_string_value(b, so->aliases ? (so->aliases() ? so->aliases() : "") : "");
  json_builder_set_member_name(b, "version");
  json_builder_add_int_value(b, so->version ? so->version() : 0);
  json_builder_set_member_name(b, "groups");
  json_builder_begin_array(b);
  for(size_t k = 0; k < G_N_ELEMENTS(groups); k++)
    if(grp & groups[k].bit) json_builder_add_string_value(b, groups[k].name);
  json_builder_end_array(b);
  json_builder_set_member_name(b, "hidden");
  json_builder_add_boolean_value(b, (flags & IOP_FLAGS_HIDDEN) != 0);
  json_builder_set_member_name(b, "deprecated");
  json_builder_add_boolean_value(b, (flags & IOP_FLAGS_DEPRECATED) != 0);
  json_builder_set_member_name(b, "one_instance");
  json_builder_add_boolean_value(b, (flags & IOP_FLAGS_ONE_INSTANCE) != 0);
  json_builder_set_member_name(b, "supports_blending");
  json_builder_add_boolean_value(b, (flags & IOP_FLAGS_SUPPORTS_BLENDING) != 0);
  json_builder_end_object(b);
  return _json_out(b);
}

/* spektrafilm's built-in film looks are only created for a pack darktable saw in the
   published manifest (conf plugins/darkroom/spektrafilm/published_packs, written when it
   fetches the manifest). The app ships a published pack and never fetches, so record the
   installed packs as published once and let the module create its presets, the same steps
   darktable takes when a preference changes (_iop_preferences_changed in imageop.c). */
static void _spektrafilm_presets(void)
{
  static gboolean done = FALSE;
  if(done) return;
  done = TRUE;
  dt_iop_module_so_t *so = _so("spektrafilm");
  if(!so || !so->init_presets) return;
  GPtrArray *packs = sf_fetch_list_packs();
  gboolean added = FALSE;
  for(guint i = 0; packs && i < packs->len; i++)
  {
    const sf_fetch_pack_t *fp = g_ptr_array_index(packs, i);
    if(sf_fetch_pack_is_published(fp->dir)) continue;
    uint32_t h = sf_fetch_peek_pack_hash(fp->dir);
    if(!h) h = fp->lut_hash;
    if(!h) continue;
    gchar *had = dt_conf_key_exists("plugins/darkroom/spektrafilm/published_packs")
                   ? dt_conf_get_string("plugins/darkroom/spektrafilm/published_packs") : g_strdup("");
    gchar *now = g_strdup_printf("%s%s%08x", had, *had ? " " : "", h);
    dt_conf_set_string("plugins/darkroom/spektrafilm/published_packs", now);
    g_free(had);
    g_free(now);
    added = TRUE;
  }
  if(packs) g_ptr_array_unref(packs);
  if(added)
  {
    dt_presets_delete_builtin(so->op);
    so->init_presets(so);
  }
}

/* ---- presets ------------------------------------------------------------------------------ */

static char *_module_presets_json(dte_image *img, const char *op)
{
  dt_iop_module_so_t *so = _so(op);
  if(!so)
  {
    _xfail(DTE_ENOMODULE, "unknown module '%s'", op ? op : "(null)");
    return NULL;
  }
  if(!strcmp(op, "spektrafilm")) _spektrafilm_presets();
  const int version = so->version();
  /* darktable's own applicability filter for the image (gui/presets.c menu uses the same) */
  gchar *filter = NULL;
  const dt_imgid_t imgid = _imgid(img);
  if(dt_is_valid_imgid(imgid))
  {
    const dt_image_t *image = dt_image_cache_get(imgid, 'r');
    if(image)
    {
      filter = dt_presets_get_filter(image);
      dt_image_cache_read_release(image);
    }
  }
  gchar *query = g_strdup_printf("SELECT name, writeprotect, autoapply, op_version, (%s)"
                                 " FROM data.presets"
                                 " WHERE operation = ?1 AND op_version = ?2"
                                 " ORDER BY writeprotect DESC, LOWER(name), rowid",
                                 filter ? filter : "1");
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db), query, -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_TEXT(stmt, 1, op, -1, SQLITE_TRANSIENT);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 2, version);
  JsonBuilder *b = json_builder_new();
  json_builder_begin_object(b);
  json_builder_set_member_name(b, "op");
  json_builder_add_string_value(b, op);
  json_builder_set_member_name(b, "version");
  json_builder_add_int_value(b, version);
  json_builder_set_member_name(b, "presets");
  json_builder_begin_array(b);
  while(sqlite3_step(stmt) == SQLITE_ROW)
  {
    const char *name = (const char *)sqlite3_column_text(stmt, 0);
    if(!name) continue;
    json_builder_begin_object(b);
    json_builder_set_member_name(b, "name");
    json_builder_add_string_value(b, name);
    /* what darktable's menu shows: "_builtin_" names localized, "|" separated levels */
    gchar *label = dt_util_localize_segmented_name(name, FALSE);
    json_builder_set_member_name(b, "label");
    json_builder_add_string_value(b, label);
    json_builder_set_member_name(b, "path");
    json_builder_begin_array(b);
    gchar **parts = g_strsplit(label, "|", -1);
    g_free(label);
    for(gchar **p = parts; *p; p++) json_builder_add_string_value(b, *p);
    g_strfreev(parts);
    json_builder_end_array(b);
    json_builder_set_member_name(b, "builtin");
    json_builder_add_boolean_value(b, sqlite3_column_int(stmt, 1) != 0);
    json_builder_set_member_name(b, "autoapply");
    json_builder_add_boolean_value(b, sqlite3_column_int(stmt, 2) != 0);
    json_builder_set_member_name(b, "op_version");
    json_builder_add_int_value(b, sqlite3_column_int(stmt, 3));
    json_builder_set_member_name(b, "applicable");
    json_builder_add_boolean_value(b, sqlite3_column_int(stmt, 4) != 0);
    json_builder_end_object(b);
  }
  sqlite3_finalize(stmt);
  g_free(query);
  g_free(filter);
  json_builder_end_array(b);
  json_builder_end_object(b);
  return _json_out(b);
}

/* the history of imgid with `items` merged in by darktable's paste/style code, written back */
static int _merge_items(const dt_imgid_t imgid, GList *items)
{
  dt_develop_t _dev = { 0 };
  dt_develop_t *dev = &_dev;
  dt_dev_init(dev, FALSE);
  dev->iop = dt_iop_load_modules_ext(dev, TRUE);
  dev->image_storage.id = imgid;
  dt_dev_read_history_ext(dev, imgid, TRUE);
  dt_dev_pop_history_items_ext(dev, dev->history_end);
  dt_ioppr_update_for_style_items(dev, items, FALSE);
  GList *used = NULL;
  for(GList *l = items; l; l = g_list_next(l))
    dt_styles_apply_style_item(dev, (dt_style_item_t *)l->data, &used, FALSE);
  dt_dev_write_history_ext(dev, imgid);
  dt_dev_cleanup(dev);
  g_list_free(used);
  dt_image_update_final_size(imgid);
  return DTE_OK;
}

static int _apply_preset(dte_image *img, const char *op, const char *name)
{
  const dt_imgid_t imgid = _imgid(img);
  if(!dt_is_valid_imgid(imgid) || !name) return _xfail(DTE_EINVAL, "bad argument");
  dt_iop_module_so_t *so = _so(op);
  if(!so) return _xfail(DTE_ENOMODULE, "unknown module '%s'", op ? op : "(null)");
  if(!strcmp(op, "spektrafilm")) _spektrafilm_presets();
  /* the current version's row, else the newest older one (upgraded by legacy_params) */
  int op_version = -1;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT op_version FROM data.presets"
                              " WHERE operation = ?1 AND name = ?2"
                              " ORDER BY op_version = ?3 DESC, op_version DESC LIMIT 1",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_TEXT(stmt, 1, op, -1, SQLITE_TRANSIENT);
  DT_DEBUG_SQLITE3_BIND_TEXT(stmt, 2, name, -1, SQLITE_TRANSIENT);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 3, so->version());
  if(sqlite3_step(stmt) == SQLITE_ROW) op_version = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  dt_presets_params_t pp = { 0 };
  if(op_version < 0 || !dt_presets_get_params(op, op_version, name, &pp))
    return _xfail(DTE_EINVAL, "module '%s' has no preset '%s'", op, name);

  dt_style_item_t *si = g_new0(dt_style_item_t, 1);
  si->operation = g_strdup(op);
  si->multi_name = g_strdup("");
  si->enabled = pp.enabled;
  si->multi_priority = 0;
  si->module_version = op_version;
  si->params_size = pp.op_params_size;
  si->params = g_malloc(pp.op_params_size);
  memcpy(si->params, pp.op_params, pp.op_params_size);
  si->blendop_version = pp.blendop_version;
  si->blendop_params_size = pp.blendop_params_size;
  si->blendop_params = NULL;
  if(pp.blendop_params_size)
  {
    si->blendop_params = g_malloc(pp.blendop_params_size);
    memcpy(si->blendop_params, pp.blendop_params, pp.blendop_params_size);
  }
  dt_presets_params_clear(&pp);
  GList *items = g_list_append(NULL, si);
  _merge_items(imgid, items);
  /* dt_style_item_free uses free(): our members are g_malloc'd */
  g_free(si->operation);
  g_free(si->multi_name);
  g_free(si->params);
  g_free(si->blendop_params);
  g_free(si);
  g_list_free(items);
  return _history_changed(img);
}

/* ---- styles ------------------------------------------------------------------------------- */

typedef struct
{
  int depth_info;  // >0 while inside <info>
  gboolean in_name;
  GString *name;
  gboolean done;
} _style_name_t;

static void _sn_start(GMarkupParseContext *c, const gchar *el, const gchar **an, const gchar **av,
                      gpointer user, GError **e)
{
  _style_name_t *s = user;
  if(s->done) return;
  if(!strcmp(el, "info")) s->depth_info++;
  else if(s->depth_info && !strcmp(el, "name")) s->in_name = TRUE;
}

static void _sn_end(GMarkupParseContext *c, const gchar *el, gpointer user, GError **e)
{
  _style_name_t *s = user;
  if(s->in_name && !strcmp(el, "name"))
  {
    s->in_name = FALSE;
    s->done = TRUE;
  }
  else if(!strcmp(el, "info") && s->depth_info)
    s->depth_info--;
}

static void _sn_text(GMarkupParseContext *c, const gchar *t, gsize n, gpointer user, GError **e)
{
  _style_name_t *s = user;
  if(s->in_name && !s->done) g_string_append_len(s->name, t, n);
}

/* the style name inside a .dtstyle (<darktable_style><info><name>), as darktable's importer
   reads it */
static gchar *_style_name_of(const char *path)
{
  gchar *buf = NULL;
  gsize len = 0;
  if(!g_file_get_contents(path, &buf, &len, NULL)) return NULL;
  _style_name_t s = { 0, FALSE, g_string_new(NULL), FALSE };
  GMarkupParser p = { _sn_start, _sn_end, _sn_text, NULL, NULL };
  GMarkupParseContext *ctx = g_markup_parse_context_new(&p, 0, &s, NULL);
  g_markup_parse_context_parse(ctx, buf, len, NULL);
  g_markup_parse_context_free(ctx);
  g_free(buf);
  gchar *name = g_strstrip(g_string_free(s.name, FALSE));
  if(!*name)
  {
    g_free(name);
    return NULL;
  }
  return name;
}

static int _apply_style_file(dte_image *img, const char *path, char **name_out)
{
  const dt_imgid_t imgid = _imgid(img);
  if(!dt_is_valid_imgid(imgid) || !path) return _xfail(DTE_EINVAL, "bad argument");
  if(!g_file_test(path, G_FILE_TEST_IS_REGULAR)) return _xfail(DTE_EIO, "no such file: %s", path);
  gchar *name = _style_name_of(path);
  if(!name) return _xfail(DTE_EDECODE, "not a darktable style file (no <info><name>): %s", path);
  /* the file wins over an earlier import of the same name (darktable's importer skips a
     name that exists) */
  if(dt_styles_exists(name)) dt_styles_delete_by_name_adv(name, FALSE, FALSE);
  dt_styles_import_from_file(path);
  if(!dt_styles_exists(name))
  {
    const int r = _xfail(DTE_EDECODE, "darktable could not import style '%s' from %s", name, path);
    g_free(name);
    return r;
  }
  dt_styles_apply_to_image(name, FALSE, FALSE, imgid);
  const int r = _history_changed(img);
  if(!r && name_out)
    *name_out = name;
  else
    g_free(name);
  return r;
}

static int _save_style_file(dte_image *img, const char *path, const char *name)
{
  const dt_imgid_t imgid = _imgid(img);
  if(!dt_is_valid_imgid(imgid) || !path || !name || !*name) return _xfail(DTE_EINVAL, "bad argument");
  /* the active state: the last history row of each module instance below history_end, as
     darktable's create style dialog lists them */
  GList *nums = NULL;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT MAX(num) FROM main.history"
                              " WHERE imgid = ?1"
                              "   AND num < (SELECT history_end FROM main.images WHERE id = ?1)"
                              " GROUP BY operation, multi_priority ORDER BY 1",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
  while(sqlite3_step(stmt) == SQLITE_ROW) nums = g_list_append(nums, GINT_TO_POINTER(sqlite3_column_int(stmt, 0)));
  sqlite3_finalize(stmt);
  if(!nums) return _xfail(DTE_EINVAL, "the image has no history to save");

  if(dt_styles_exists(name)) dt_styles_delete_by_name_adv(name, FALSE, FALSE);
  const gboolean ok = dt_styles_create_from_image(name, "", imgid, nums, TRUE);
  g_list_free(nums);
  if(!ok) return _xfail(DTE_EIO, "darktable could not create style '%s'", name);

  char cache[PATH_MAX] = { 0 };
  dt_loc_get_user_cache_dir(cache, sizeof(cache));
  gchar *tmpl = g_build_filename(cache, "dte_style_XXXXXX", NULL);
  gchar *dir = g_mkdtemp(tmpl);
  int r = DTE_OK;
  if(!dir)
    r = _xfail(DTE_EIO, "cannot create a temp dir in %s", cache);
  else
  {
    dt_styles_save_to_file(name, dir, TRUE);
    /* darktable names the file after the style; take whatever single file it wrote */
    GDir *d = g_dir_open(dir, 0, NULL);
    const char *fn = d ? g_dir_read_name(d) : NULL;
    gchar *src = fn ? g_build_filename(dir, fn, NULL) : NULL;
    if(d) g_dir_close(d);
    gchar *buf = NULL;
    gsize len = 0;
    if(!src || !g_file_get_contents(src, &buf, &len, NULL))
      r = _xfail(DTE_EIO, "darktable did not write the style file");
    else if(!g_file_set_contents(path, buf, len, NULL))
      r = _xfail(DTE_EIO, "cannot write %s", path);
    if(src) g_unlink(src);
    g_free(src);
    g_free(buf);
    g_rmdir(dir);
  }
  g_free(tmpl);
  /* keep the library free of styles nobody asked to keep there; the file is the result */
  dt_styles_delete_by_name_adv(name, FALSE, FALSE);
  return r;
}

/* ---- spektrafilm ---------------------------------------------------------------------------- */

static const char *_film_class(JsonObject *p)
{
  const char *kind = json_object_get_string_member_with_default(p, "kind", "film");
  if(!strcmp(kind, "paper")) return "paper";
  if(json_object_get_boolean_member_with_default(p, "bw", FALSE)) return "bw";
  if(!strcmp(json_object_get_string_member_with_default(p, "type", ""), "positive")) return "slide";
  if(!strcmp(json_object_get_string_member_with_default(p, "use", ""), "cine")) return "cine";
  return "negative";
}

static char *_list_film_profiles_json(void)
{
  dt_iop_module_so_t *so = _so("spektrafilm");
  if(!so || !so->module)
  {
    _xfail(DTE_ENOMODULE, "the spektrafilm module is not installed");
    return NULL;
  }
  char *(*fn)(void) = NULL;
  if(!g_module_symbol(so->module, "dt_iop_spektrafilm_profiles_json", (gpointer *)&fn) || !fn)
  {
    _xfail(DTE_ENOMODULE, "spektrafilm module without dt_iop_spektrafilm_profiles_json (patch missing)");
    return NULL;
  }
  gchar *raw = fn();
  JsonParser *parser = json_parser_new();
  if(!raw || !json_parser_load_from_data(parser, raw, -1, NULL)
     || !JSON_NODE_HOLDS_OBJECT(json_parser_get_root(parser)))
  {
    g_object_unref(parser);
    g_free(raw);
    _xfail(DTE_EIO, "spektrafilm returned no profile list");
    return NULL;
  }
  g_free(raw);
  JsonObject *root = json_node_get_object(json_parser_get_root(parser));
  JsonArray *packs = json_object_get_array_member(root, "packs");
  for(guint i = 0; packs && i < json_array_get_length(packs); i++)
  {
    JsonArray *profs = json_object_get_array_member(json_array_get_object_element(packs, i), "profiles");
    for(guint k = 0; profs && k < json_array_get_length(profs); k++)
    {
      JsonObject *p = json_array_get_object_element(profs, k);
      json_object_set_string_member(p, "class", _film_class(p));
    }
  }
  JsonGenerator *g = json_generator_new();
  json_generator_set_root(g, json_parser_get_root(parser));
  gchar *out = json_generator_to_data(g, NULL);
  g_object_unref(g);
  g_object_unref(parser);
  return out;
}


/* ---- library (LIBRARY_API.md) --------------------------------------------------------------
   Everything is darktable's own library.db: dt_film_new / dt_image_import (import),
   dt_image_duplicate + dt_history_copy_and_paste_on_image (duplicates, as darktable's
   duplicate job), dt_history_copy_and_paste_on_image (paste), dt_history_delete_on_image_ext
   (discard), dt_styles_apply_to_image (styles), dt_image_remove / dt_film_remove, and the
   rating flags as ratings.c writes them (without its undo, toasts and toggles). */

static gboolean _is_open(const int imgid)
{
  return dte_imgid_is_open ? dte_imgid_is_open(imgid) : FALSE;
}

static void _changed(const int imgid)
{
  if(dte_imgid_history_changed) dte_imgid_history_changed(imgid);
}

static gboolean _image_exists(const int imgid)
{
  int n = 0;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db), "SELECT COUNT(*) FROM main.images WHERE id = ?1", -1,
                              &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
  if(sqlite3_step(stmt) == SQLITE_ROW) n = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  return n == 1;
}

static int _history_end_db(const int imgid)
{
  int end = 0;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db), "SELECT history_end FROM main.images WHERE id = ?1",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
  if(sqlite3_step(stmt) == SQLITE_ROW && sqlite3_column_type(stmt, 0) != SQLITE_NULL)
    end = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  return end;
}

/* darktable's current history hash, computed as history.c does it for history_hash.current_hash
   (MD5 of the active history items, the module order and the masks up to history_end), read
   only and always current; "" when no module is active */
static gchar *_history_hash(const int imgid)
{
  const int history_end = _history_end_db(imgid);
  GChecksum *checksum = g_checksum_new(G_CHECKSUM_MD5);
  gboolean on = FALSE;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT operation, op_params, blendop_params, enabled, MAX(num)"
                              " FROM main.history WHERE imgid = ?1 AND num <= ?2"
                              " GROUP BY operation, multi_priority ORDER BY num",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 2, history_end);
  while(sqlite3_step(stmt) == SQLITE_ROW)
  {
    if(!sqlite3_column_int(stmt, 3)) continue;
    const char *op = (const char *)sqlite3_column_text(stmt, 0);
    if(op) g_checksum_update(checksum, (const guchar *)op, -1);
    const guchar *b = sqlite3_column_blob(stmt, 1);
    if(b) g_checksum_update(checksum, b, sqlite3_column_bytes(stmt, 1));
    b = sqlite3_column_blob(stmt, 2);
    if(b) g_checksum_update(checksum, b, sqlite3_column_bytes(stmt, 2));
    on = TRUE;
  }
  sqlite3_finalize(stmt);
  if(on)
  {
    DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                                "SELECT version, iop_list FROM main.module_order WHERE imgid = ?1", -1, &stmt,
                                NULL);
    DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
    if(sqlite3_step(stmt) == SQLITE_ROW)
    {
      const int version = sqlite3_column_int(stmt, 0);
      g_checksum_update(checksum, (const guchar *)&version, sizeof(version));
      const char *l = (const char *)sqlite3_column_text(stmt, 1);
      if(version == DT_IOP_ORDER_CUSTOM && l) g_checksum_update(checksum, (const guchar *)l, -1);
    }
    sqlite3_finalize(stmt);
    DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                                "SELECT form, points, points_count, source, MAX(num) FROM main.masks_history"
                                " WHERE imgid = ?1 AND num < ?2 GROUP BY formid ORDER BY formid",
                                -1, &stmt, NULL);
    DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
    DT_DEBUG_SQLITE3_BIND_INT(stmt, 2, history_end);
    while(sqlite3_step(stmt) == SQLITE_ROW)
    {
      const int t = sqlite3_column_int(stmt, 0);
      g_checksum_update(checksum, (const guchar *)&t, sizeof(t));
      const guchar *b = sqlite3_column_blob(stmt, 1);
      if(b) g_checksum_update(checksum, b, sqlite3_column_bytes(stmt, 1));
      const int pc = sqlite3_column_int(stmt, 2);
      g_checksum_update(checksum, (const guchar *)&pc, sizeof(pc));
      b = sqlite3_column_blob(stmt, 3);
      if(b) g_checksum_update(checksum, b, sqlite3_column_bytes(stmt, 3));
    }
    sqlite3_finalize(stmt);
  }
  gchar *hex = g_strdup(on ? g_checksum_get_string(checksum) : "");
  g_checksum_free(checksum);
  return hex;
}

static gboolean _image_obj(JsonBuilder *b, const int imgid)
{
  const dt_image_t *img = dt_image_cache_get(imgid, 'r');
  if(!img || img->id != imgid)
  {
    if(img) dt_image_cache_read_release(img);
    return FALSE;
  }
  char path[PATH_MAX] = { 0 };
  gboolean from_cache = FALSE;
  dt_image_full_path(imgid, path, sizeof(path), &from_cache);
  int w = img->final_width, h = img->final_height;
  if(w <= 0 || h <= 0)
  {
    // not developed yet: the sensor size, oriented
    w = img->p_width > 0 ? img->p_width : img->width;
    h = img->p_height > 0 ? img->p_height : img->height;
    if(img->orientation != ORIENTATION_NULL && (img->orientation & ORIENTATION_SWAP_XY))
    {
      const int t = w;
      w = h;
      h = t;
    }
  }
  char dt[DT_DATETIME_EXIF_LENGTH] = { 0 };
  if(!dt_datetime_img_to_exif(dt, sizeof(dt), img)) dt[0] = '\0';
  // EXIF "YYYY:MM:DD HH:MM:SS[.mmm]" -> ISO 8601 "YYYY-MM-DDTHH:MM:SS[.mmm]"
  if(strlen(dt) >= 19)
  {
    dt[4] = dt[7] = '-';
    dt[10] = 'T';
  }
  const int flags = img->flags;
  const int stars = flags & DT_VIEW_RATINGS_MASK;
  json_builder_begin_object(b);
  json_builder_set_member_name(b, "id");
  json_builder_add_int_value(b, imgid);
  json_builder_set_member_name(b, "path");
  json_builder_add_string_value(b, path);
  json_builder_set_member_name(b, "filename");
  json_builder_add_string_value(b, img->filename);
  // darktable's sidecar name for this version (A.ARW.xmp, A_01.ARW.xmp ...): the file name desktop
  // darktable expects when the XMP of a duplicate is written next to the image
  char side[PATH_MAX] = { 0 };
  g_strlcpy(side, path, sizeof(side));
  dt_image_path_append_version(imgid, side, sizeof(side));
  g_strlcat(side, ".xmp", sizeof(side));
  gchar *side_base = g_path_get_basename(side);
  json_builder_set_member_name(b, "sidecar");
  json_builder_add_string_value(b, side_base);
  g_free(side_base);
  json_builder_set_member_name(b, "version");
  json_builder_add_int_value(b, img->version);
  json_builder_set_member_name(b, "group_id");
  json_builder_add_int_value(b, img->group_id);
  json_builder_set_member_name(b, "stars");
  json_builder_add_int_value(b, stars <= 5 ? stars : 0);
  json_builder_set_member_name(b, "rejected");
  json_builder_add_boolean_value(b, (flags & DT_IMAGE_REJECTED) || stars == 6);
  /* shooting settings as darktable read them from EXIF (0 / "" when unknown) */
  json_builder_set_member_name(b, "exif_iso");
  json_builder_add_double_value(b, isfinite(img->exif_iso) ? img->exif_iso : 0.0);
  json_builder_set_member_name(b, "exif_exposure");
  json_builder_add_double_value(b, isfinite(img->exif_exposure) ? img->exif_exposure : 0.0);
  json_builder_set_member_name(b, "exif_exposure_bias");
  json_builder_add_double_value(b, isfinite(img->exif_exposure_bias) ? img->exif_exposure_bias : 0.0);
  json_builder_set_member_name(b, "exif_aperture");
  json_builder_add_double_value(b, isfinite(img->exif_aperture) ? img->exif_aperture : 0.0);
  json_builder_set_member_name(b, "exif_focal_length");
  json_builder_add_double_value(b, isfinite(img->exif_focal_length) ? img->exif_focal_length : 0.0);
  json_builder_set_member_name(b, "camera");
  json_builder_add_string_value(b, img->camera_alias[0] ? img->camera_alias : img->exif_model);
  json_builder_set_member_name(b, "camera_maker");
  json_builder_add_string_value(b, img->exif_maker);
  json_builder_set_member_name(b, "lens");
  json_builder_add_string_value(b, img->exif_lens);
  dt_image_cache_read_release(img);
  const int end = _history_end_db(imgid);
  json_builder_set_member_name(b, "altered");
  json_builder_add_boolean_value(b, end > 0);
  json_builder_set_member_name(b, "history_end");
  json_builder_add_int_value(b, end);
  gchar *hash = _history_hash(imgid);
  json_builder_set_member_name(b, "history_hash");
  json_builder_add_string_value(b, hash);
  g_free(hash);
  json_builder_set_member_name(b, "width");
  json_builder_add_int_value(b, MAX(w, 0));
  json_builder_set_member_name(b, "height");
  json_builder_add_int_value(b, MAX(h, 0));
  json_builder_set_member_name(b, "datetime");
  json_builder_add_string_value(b, dt);
  json_builder_set_member_name(b, "is_raw");
  json_builder_add_boolean_value(b, (flags & DT_IMAGE_RAW) != 0);
  json_builder_set_member_name(b, "is_ldr");
  json_builder_add_boolean_value(b, (flags & DT_IMAGE_LDR) != 0);
  json_builder_end_object(b);
  return TRUE;
}

static gchar *_abs_path(const char *p)
{
  return g_path_is_absolute(p) ? g_strdup(p) : g_build_filename(g_get_current_dir(), p, NULL);
}

static int _lib_import(const char *path)
{
  if(!path || !g_file_test(path, G_FILE_TEST_IS_REGULAR)) return _xfail(DTE_EIO, "no such file: %s", path ? path : "(null)");
  gchar *abs = _abs_path(path);
  gchar *dir = g_path_get_dirname(abs);
  dt_film_t film;
  const dt_filmid_t filmid = dt_film_new(&film, dir);
  g_free(dir);
  const dt_imgid_t id = dt_is_valid_filmid(filmid) ? dt_image_import(filmid, abs, TRUE, FALSE) : NO_IMGID;
  const int r = dt_is_valid_imgid(id) ? id : _xfail(DTE_EDECODE, "import failed: %s", abs);
  g_free(abs);
  return r;
}

static int _cmp_str(gconstpointer a, gconstpointer b)
{
  return strcmp(*(const char *const *)a, *(const char *const *)b);
}

static int _lib_import_folder(const char *folder, void (*progress)(int, int, void *), void *user)
{
  if(!folder || !g_file_test(folder, G_FILE_TEST_IS_DIR)) return _xfail(DTE_EIO, "no such folder: %s", folder ? folder : "(null)");
  gchar *abs = _abs_path(folder);
  GDir *d = g_dir_open(abs, 0, NULL);
  if(!d)
  {
    g_free(abs);
    return _xfail(DTE_EIO, "cannot read folder %s", folder);
  }
  GPtrArray *files = g_ptr_array_new_with_free_func(g_free);
  const char *name;
  gboolean versioned_sidecars = FALSE;
  while((name = g_dir_read_name(d)))
  {
    // "name_NN.ext.xmp": sidecars of duplicates made on the desktop
    if(g_str_has_suffix(name, ".xmp") && strchr(name, '_')) versioned_sidecars = TRUE;
    gchar *f = g_build_filename(abs, name, NULL);
    if(name[0] != '.' && g_file_test(f, G_FILE_TEST_IS_REGULAR) && dt_supported_image(name))
      g_ptr_array_add(files, f);
    else
      g_free(f);
  }
  g_dir_close(d);
  g_ptr_array_sort(files, _cmp_str);
  dt_film_t film;
  const dt_filmid_t filmid = dt_film_new(&film, abs);
  g_free(abs);
  if(!dt_is_valid_filmid(filmid))
  {
    g_ptr_array_free(files, TRUE);
    return _xfail(DTE_EIO, "cannot create the film roll for %s", folder);
  }
  const int total = files->len;
  if(progress) progress(0, total, user);
  // one directory scan instead of one per image, and the database work in batches of 50 images
  dt_image_skip_duplicates_glob = !versioned_sidecars;
  for(int k = 0; k < total; k++)
  {
    if(k % 50 == 0) dt_database_start_transaction(darktable.db);
    const dt_imgid_t id = dt_image_import(filmid, g_ptr_array_index(files, k), TRUE, FALSE);
    if(!dt_is_valid_imgid(id))
      dt_print(DT_DEBUG_ALWAYS, "[dte_lib_import_folder] skipped %s", (char *)g_ptr_array_index(files, k));
    if(k % 50 == 49 || k == total - 1) dt_database_release_transaction(darktable.db);
    if(progress) progress(k + 1, total, user);
  }
  dt_image_skip_duplicates_glob = FALSE;
  g_ptr_array_free(files, TRUE);
  return filmid;
}

static char *_lib_film_rolls_json(void)
{
  JsonBuilder *b = json_builder_new();
  json_builder_begin_array(b);
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT f.id, f.folder, f.access_timestamp,"
                              "       (SELECT COUNT(*) FROM main.images AS i WHERE i.film_id = f.id)"
                              " FROM main.film_rolls AS f ORDER BY f.access_timestamp DESC, f.id DESC",
                              -1, &stmt, NULL);
  while(sqlite3_step(stmt) == SQLITE_ROW)
  {
    const char *folder = (const char *)sqlite3_column_text(stmt, 1);
    gchar *base = g_path_get_basename(folder ? folder : "");
    json_builder_begin_object(b);
    json_builder_set_member_name(b, "id");
    json_builder_add_int_value(b, sqlite3_column_int(stmt, 0));
    json_builder_set_member_name(b, "folder");
    json_builder_add_string_value(b, folder ? folder : "");
    json_builder_set_member_name(b, "name");
    json_builder_add_string_value(b, base);
    json_builder_set_member_name(b, "count");
    json_builder_add_int_value(b, sqlite3_column_int(stmt, 3));
    json_builder_set_member_name(b, "access_timestamp");
    json_builder_add_int_value(b, sqlite3_column_int64(stmt, 2));
    json_builder_end_object(b);
    g_free(base);
  }
  sqlite3_finalize(stmt);
  json_builder_end_array(b);
  return _json_out(b);
}

static char *_lib_images_json(const int film_id)
{
  int n = 0;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db), "SELECT COUNT(*) FROM main.film_rolls WHERE id = ?1",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, film_id);
  if(sqlite3_step(stmt) == SQLITE_ROW) n = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  if(n != 1)
  {
    _xfail(DTE_EINVAL, "no film roll %d", film_id);
    return NULL;
  }
  GArray *ids = g_array_new(FALSE, FALSE, sizeof(int));
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT id FROM main.images WHERE film_id = ?1 ORDER BY filename, version, id", -1,
                              &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, film_id);
  while(sqlite3_step(stmt) == SQLITE_ROW)
  {
    const int id = sqlite3_column_int(stmt, 0);
    g_array_append_val(ids, id);
  }
  sqlite3_finalize(stmt);
  JsonBuilder *b = json_builder_new();
  json_builder_begin_array(b);
  for(guint k = 0; k < ids->len; k++) _image_obj(b, g_array_index(ids, int, k));
  json_builder_end_array(b);
  g_array_free(ids, TRUE);
  return _json_out(b);
}

static char *_lib_image_json(const int imgid)
{
  if(!_image_exists(imgid))
  {
    _xfail(DTE_EINVAL, "no image %d in the library", imgid);
    return NULL;
  }
  JsonBuilder *b = json_builder_new();
  if(!_image_obj(b, imgid))
  {
    g_object_unref(b);
    _xfail(DTE_EINVAL, "cannot read image %d", imgid);
    return NULL;
  }
  return _json_out(b);
}

static int _lib_remove_film_roll(const int film_id)
{
  sqlite3_stmt *stmt;
  int n = 0, open = 0;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db), "SELECT COUNT(*) FROM main.film_rolls WHERE id = ?1",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, film_id);
  if(sqlite3_step(stmt) == SQLITE_ROW) n = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  if(n != 1) return _xfail(DTE_EINVAL, "no film roll %d", film_id);
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db), "SELECT id FROM main.images WHERE film_id = ?1", -1,
                              &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, film_id);
  while(sqlite3_step(stmt) == SQLITE_ROW) open |= _is_open(sqlite3_column_int(stmt, 0));
  sqlite3_finalize(stmt);
  if(open) return _xfail(DTE_EINVAL, "film roll %d has an open image: dte_close it first", film_id);
  dt_film_remove(film_id);
  return DTE_OK;
}

static void _set_flags(const int imgid, const int clear, const int set)
{
  dt_image_t *image = dt_image_cache_get(imgid, 'w');
  if(!image) return;
  image->flags = (image->flags & ~clear) | set;
  dt_image_cache_write_release_info(image, DT_IMAGE_CACHE_SAFE, "dte_lib");
}

static int _lib_set_rating(const int imgid, const int stars)
{
  if(!_image_exists(imgid)) return _xfail(DTE_EINVAL, "no image %d in the library", imgid);
  if(stars < 0 || stars > 5) return _xfail(DTE_EINVAL, "stars %d outside 0..5", stars);
  // as darktable: a star rating also lifts a rejection
  _set_flags(imgid, DT_IMAGE_REJECTED | DT_VIEW_RATINGS_MASK, stars);
  return DTE_OK;
}

static int _lib_set_rejected(const int imgid, const int rejected)
{
  if(!_image_exists(imgid)) return _xfail(DTE_EINVAL, "no image %d in the library", imgid);
  // the stars stay as they are underneath the reject flag
  _set_flags(imgid, rejected ? 0 : DT_IMAGE_REJECTED, rejected ? DT_IMAGE_REJECTED : 0);
  return DTE_OK;
}

static int _lib_duplicate(const int imgid, const int virgin)
{
  if(!_image_exists(imgid)) return _xfail(DTE_EINVAL, "no image %d in the library", imgid);
  // darktable's duplicate job (control_jobs.c), without its undo group and progress
  const dt_imgid_t newid = dt_image_duplicate(imgid);
  if(!dt_is_valid_imgid(newid)) return _xfail(DTE_EIO, "duplicate of image %d failed", imgid);
  if(virgin)
    dt_history_delete_on_image_ext(newid, FALSE, TRUE);
  else
    dt_history_copy_and_paste_on_image(imgid, newid, FALSE, NULL, TRUE, TRUE, FALSE);
  dt_image_cache_set_change_timestamp_from_image(newid, imgid);
  // ratings and rejection travel with a duplicate in darktable (images row copy); color
  // labels and tags too
  return newid;
}

static int _versions_of(const int imgid)
{
  int n = 0;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT COUNT(*) FROM main.images AS a JOIN main.images AS b"
                              " ON a.film_id = b.film_id AND a.filename = b.filename WHERE b.id = ?1",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
  if(sqlite3_step(stmt) == SQLITE_ROW) n = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  return n;
}

static gboolean _sidecar_path_fwd(const int imgid, char *side, const size_t len);
static int _lib_remove_image(const int imgid)
{
  if(!_image_exists(imgid)) return _xfail(DTE_EINVAL, "no image %d in the library", imgid);
  if(_versions_of(imgid) < 2) return _xfail(DTE_EINVAL, "image %d is the last version of its file", imgid);
  if(_is_open(imgid)) return _xfail(DTE_EINVAL, "image %d is open: dte_close it first", imgid);
  // its sidecar goes too, or the desktop would bring the duplicate back
  char side[PATH_MAX] = { 0 };
  if(_sidecar_path_fwd(imgid, side, sizeof(side))) g_unlink(side);
  dt_image_remove(imgid);
  return DTE_OK;
}

/* history nums of src (active part, latest item per module instance first) whose operation is
   in the comma separated list: what darktable's selective paste dialog hands over */
static GList *_ops_nums(const int src, const char *ops)
{
  gchar **want = g_strsplit(ops, ",", -1);
  for(gchar **w = want; *w; w++) g_strstrip(*w);
  GList *nums = NULL;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT MAX(num), operation FROM main.history WHERE imgid = ?1 AND num < ?2"
                              " GROUP BY operation, multi_priority ORDER BY MAX(num) DESC",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, src);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 2, _history_end_db(src));
  while(sqlite3_step(stmt) == SQLITE_ROW)
  {
    const char *op = (const char *)sqlite3_column_text(stmt, 1);
    for(gchar **w = want; op && *w; w++)
      if(**w && !strcmp(*w, op))
      {
        nums = g_list_append(nums, GINT_TO_POINTER(sqlite3_column_int(stmt, 0)));
        break;
      }
  }
  sqlite3_finalize(stmt);
  g_strfreev(want);
  return nums;
}

static int _lib_paste_history(const int src, const int *dst, const int n, const int mode, const char *ops)
{
  if(!_image_exists(src)) return _xfail(DTE_EINVAL, "no image %d in the library", src);
  if(!dst || n < 0 || mode < 0 || mode > 1) return _xfail(DTE_EINVAL, "bad argument");
  GList *nums = NULL;
  if(ops && *ops)
  {
    nums = _ops_nums(src, ops);
    if(!nums) return _xfail(DTE_EINVAL, "none of '%s' is in the history of image %d", ops, src);
  }
  int changed = 0;
  for(int k = 0; k < n; k++)
  {
    if(dst[k] == src || !_image_exists(dst[k])) continue;
    // darktable's paste: merge (append) or overwrite, the source's module order, "safe"
    // modules only (copy_full off, as darktable's paste), no sidecar write
    if(dt_history_copy_and_paste_on_image(src, dst[k], mode == 0, nums, TRUE, FALSE, FALSE))
    {
      changed++;
      _changed(dst[k]);
    }
  }
  g_list_free(nums);
  return changed;
}

static int _lib_discard_history(const int *imgs, const int n)
{
  if(!imgs || n < 0) return _xfail(DTE_EINVAL, "bad argument");
  int changed = 0;
  for(int k = 0; k < n; k++)
  {
    if(!_image_exists(imgs[k])) continue;
    dt_history_delete_on_image_ext(imgs[k], FALSE, TRUE);
    _changed(imgs[k]);
    changed++;
  }
  return changed;
}

static int _lib_apply_style(const char *path, const int *imgs, const int n, const int mode)
{
  if(!path || !imgs || n < 0 || mode < 0 || mode > 1) return _xfail(DTE_EINVAL, "bad argument");
  if(!g_file_test(path, G_FILE_TEST_IS_REGULAR)) return _xfail(DTE_EIO, "no such file: %s", path);
  gchar *name = _style_name_of(path);
  if(!name) return _xfail(DTE_EDECODE, "not a darktable style file (no <info><name>): %s", path);
  if(dt_styles_exists(name)) dt_styles_delete_by_name_adv(name, FALSE, FALSE);
  dt_styles_import_from_file(path);
  if(!dt_styles_exists(name))
  {
    const int r = _xfail(DTE_EDECODE, "darktable could not import style '%s' from %s", name, path);
    g_free(name);
    return r;
  }
  int changed = 0;
  for(int k = 0; k < n; k++)
  {
    if(!_image_exists(imgs[k])) continue;
    dt_styles_apply_to_image(name, FALSE, mode == 1, imgs[k]);
    _changed(imgs[k]);
    changed++;
  }
  g_free(name);
  return changed;
}

/* ---- thumbnails ---- */

typedef struct
{
  struct jpeg_error_mgr pub;
  jmp_buf jump;
} _jerr_t;

static void _jerr_exit(j_common_ptr c)
{
  longjmp(((_jerr_t *)c->err)->jump, 1);
}

/* an 8 bit JPEG decoded at the smallest libjpeg scale (1/1 .. 1/8) that still covers max_edge */
static uint8_t *_jpeg_scaled(const char *path, const int max_edge, int *w, int *h)
{
  FILE *f = g_fopen(path, "rb");
  if(!f) return NULL;
  struct jpeg_decompress_struct d;
  _jerr_t jerr;
  d.err = jpeg_std_error(&jerr.pub);
  jerr.pub.error_exit = _jerr_exit;
  uint8_t *volatile out = NULL;
  if(setjmp(jerr.jump))
  {
    jpeg_destroy_decompress(&d);
    fclose(f);
    g_free(out);
    return NULL;
  }
  jpeg_create_decompress(&d);
  jpeg_stdio_src(&d, f);
  jpeg_read_header(&d, TRUE);
  const int full = MAX(d.image_width, d.image_height);
  int denom = 1;
  while(denom < 8 && full / (denom * 2) >= max_edge) denom *= 2;
  d.scale_num = 1;
  d.scale_denom = denom;
  d.out_color_space = JCS_RGB;
  jpeg_start_decompress(&d);
  *w = d.output_width;
  *h = d.output_height;
  out = g_malloc((size_t)4 * *w * *h);
  uint8_t *row = g_malloc((size_t)3 * *w);
  while(d.output_scanline < d.output_height)
  {
    JSAMPROW r = row;
    const int y = d.output_scanline;
    jpeg_read_scanlines(&d, &r, 1);
    uint8_t *o = out + (size_t)4 * *w * y;
    for(int x = 0; x < *w; x++)
    {
      o[4 * x] = row[3 * x];
      o[4 * x + 1] = row[3 * x + 1];
      o[4 * x + 2] = row[3 * x + 2];
      o[4 * x + 3] = 255;
    }
  }
  g_free(row);
  jpeg_finish_decompress(&d);
  jpeg_destroy_decompress(&d);
  fclose(f);
  return out;
}

typedef struct
{
  dt_imageio_module_data_t head;
  uint8_t *buf;
  uint32_t width, height;
} _thumb_fmt_t;

static int _thumb_write(dt_imageio_module_data_t *data, const char *filename, const void *in,
                        const dt_colorspaces_color_profile_type_t over_type, const char *over_filename,
                        void *exif, const int exif_len, const dt_imgid_t imgid, const int num, const int total,
                        dt_dev_pixelpipe_t *pipe, const gboolean export_masks)
{
  _thumb_fmt_t *d = (_thumb_fmt_t *)data;
  const size_t bytes = (size_t)data->width * data->height * 4;
  g_free(d->buf);
  d->buf = g_try_malloc(bytes);
  if(!d->buf) return 1;
  memcpy(d->buf, in, bytes);
  d->width = data->width;
  d->height = data->height;
  return 0;
}
static int _thumb_bpp(dt_imageio_module_data_t *d) { return 8; }
static int _thumb_levels(dt_imageio_module_data_t *d) { return IMAGEIO_RGB | IMAGEIO_INT8; }
static const char *_thumb_mime(dt_imageio_module_data_t *d) { return "memory"; }

/* a pipeline render of imgid's history into an RGBA8 buffer whose long edge is <= max_edge:
   from the preview mip (as dte's fit view) when that is big enough, else from a half size
   mosaic (raws) or the full image */
static uint8_t *_thumb_render(const int imgid, const int max_edge, int *w, int *h)
{
  dt_mipmap_buffer_t fb;
  dt_mipmap_cache_get(&fb, imgid, DT_MIPMAP_F, DT_MIPMAP_BLOCKING, 'r');
  const int f_edge = MAX(fb.width, fb.height);
  dt_mipmap_cache_release(&fb);
  const dt_image_t *ci = dt_image_cache_get(imgid, 'r');
  const gboolean raw = ci && dt_image_is_raw(ci);
  if(ci) dt_image_cache_read_release(ci);
  dt_imageio_module_format_t fmt;
  memset(&fmt, 0, sizeof(fmt));
  fmt.mime = _thumb_mime;
  fmt.levels = _thumb_levels;
  fmt.bpp = _thumb_bpp;
  fmt.write_image = _thumb_write;
  _thumb_fmt_t dat;
  memset(&dat, 0, sizeof(dat));
  dat.head.max_width = dat.head.max_height = max_edge;
  dat.head.width = dat.head.height = max_edge;
  dat.head.style_append = TRUE;
  if(f_edge >= max_edge)
    dt_imageio_export_input_mip = DT_MIPMAP_F;
  else if(raw)
    dt_imageio_export_input_scale = 0.5f;
  const gboolean failed = dt_imageio_export_with_flags(
      imgid, "memory", &fmt, (dt_imageio_module_data_t *)&dat, TRUE, FALSE, FALSE, FALSE, FALSE, 1.0, FALSE, NULL,
      FALSE, FALSE, DT_COLORSPACE_SRGB, NULL, DT_INTENT_LAST, NULL, NULL, 1, 1, NULL, -1);
  dt_imageio_export_input_mip = DT_MIPMAP_FULL;
  dt_imageio_export_input_scale = 0.0f;
  // the full image was decoded for this: drop it unless an open handle works on it
  if(!_is_open(imgid)) dt_mipmap_cache_evict_at_size(imgid, DT_MIPMAP_FULL);
  if(failed || !dat.buf)
  {
    g_free(dat.buf);
    return NULL;
  }
  *w = dat.width;
  *h = dat.height;
  return dat.buf;
}

static int _lib_thumbnail(const int imgid, const int max_edge, const char *out_path)
{
  if(!_image_exists(imgid)) return _xfail(DTE_EINVAL, "no image %d in the library", imgid);
  if(max_edge < 16 || !out_path) return _xfail(DTE_EINVAL, "bad argument");
  char path[PATH_MAX] = { 0 };
  gboolean from_cache = FALSE;
  dt_image_full_path(imgid, path, sizeof(path), &from_cache);
  if(!g_file_test(path, G_FILE_TEST_IS_REGULAR)) return _xfail(DTE_EIO, "file of image %d is missing: %s", imgid, path);
  const double t0 = dt_get_wtime();
  uint8_t *src = NULL, *out = NULL;
  int sw = 0, sh = 0;
  uint32_t ow = 0, oh = 0;
  const char *how = "rendered";
  const gboolean altered = dt_image_altered(imgid);
  if(!altered)
  {
    const char *ext = strrchr(path, '.');
    if(ext && (!g_ascii_strcasecmp(ext, ".jpg") || !g_ascii_strcasecmp(ext, ".jpeg")))
    {
      src = _jpeg_scaled(path, max_edge, &sw, &sh);
      how = "decoded";
    }
    else
    {
      int32_t tw = 0, th = 0;
      dt_colorspaces_color_profile_type_t cs;
      uint8_t *tmp = NULL;
      if(!dt_imageio_large_thumbnail(path, &tmp, &tw, &th, &cs))
      {
        // big enough: covers max_edge (or the whole of a small image)
        if(MAX(tw, th) >= max_edge)
        {
          src = g_malloc((size_t)4 * tw * th);
          memcpy(src, tmp, (size_t)4 * tw * th);
          sw = tw;
          sh = th;
          how = "embedded";
        }
        dt_free_align(tmp);
      }
    }
    if(src)
    {
      // embedded previews and JPEG pixels are stored unrotated: apply the image's orientation
      out = g_malloc((size_t)4 * max_edge * max_edge);
      dt_iop_flip_and_zoom_8(src, sw, sh, out, max_edge, max_edge, dt_image_get_orientation(imgid), &ow, &oh);
      g_free(src);
    }
  }
  if(!out)
  {
    int rw = 0, rh = 0;
    out = _thumb_render(imgid, max_edge, &rw, &rh);
    if(!out) return _xfail(DTE_EPIPE, "thumbnail render of image %d failed", imgid);
    ow = rw;
    oh = rh;
    how = "rendered";
  }
  const int r = dt_imageio_jpeg_write(out_path, out, ow, oh, 90, NULL, 0);
  g_free(out);
  if(r) return _xfail(DTE_EIO, "cannot write %s", out_path);
  dt_print(DT_DEBUG_PERF, "[dte_lib_thumbnail] image %d %ux%u %s in %.0f ms", imgid, ow, oh, how,
           1000.0 * (dt_get_wtime() - t0));
  return DTE_OK;
}

/* ---- public, under the engine lock --------------------------------------------------------- */

/* ---- sidecars ------------------------------------------------------------------------------
   darktable's sidecar next to the image (A.ARW.xmp, A_01.ARW.xmp for duplicates), so the folder
   opens on the desktop with every edit, rating and duplicate. Written where the folder allows it;
   a folder that refuses once (Android's DCIM without all files access) is not tried again this
   session. DTE_SIDECARS=0 turns it off. */
static GHashTable *_side_refused = NULL;

static gboolean _sidecar_path(const int imgid, char *side, const size_t len)
{
  gboolean from_cache = FALSE;
  side[0] = 0;
  dt_image_full_path(imgid, side, len, &from_cache);
  if(!side[0]) return FALSE;
  dt_image_path_append_version(imgid, side, len);
  g_strlcat(side, ".xmp", len);
  return TRUE;
}

static int _lib_write_sidecar(const int imgid)
{
  const char *env = g_getenv("DTE_SIDECARS");
  if(env && env[0] == '0') return 1;
  if(!_image_exists(imgid)) return _xfail(DTE_EINVAL, "no image %d in the library", imgid);
  char side[PATH_MAX] = { 0 };
  if(!_sidecar_path(imgid, side, sizeof(side))) return 1;
  gchar *dir = g_path_get_dirname(side);
  if(!_side_refused) _side_refused = g_hash_table_new_full(g_str_hash, g_str_equal, g_free, NULL);
  int r = 1;
  if(!g_hash_table_contains(_side_refused, dir))
  {
    if(g_access(dir, W_OK) == 0 && !dt_exif_xmp_write(imgid, side, TRUE))
      r = DTE_OK;
    else
    {
      dt_print(DT_DEBUG_ALWAYS, "[dte] no sidecars in %s (not writable)", dir);
      g_hash_table_add(_side_refused, g_strdup(dir));
    }
  }
  g_free(dir);
  return r;
}

static void _sidecars(const int *ids, const int n)
{
  for(int k = 0; k < n; k++) _lib_write_sidecar(ids[k]);
}

static gboolean _sidecar_path_fwd(const int imgid, char *side, const size_t len)
{
  return _sidecar_path(imgid, side, len);
}

/* short database calls: these also run while an export's pipeline does (see dte.c, _heavy) */
#define XLIGHT(type, call)                                                                       \
  {                                                                                              \
    if(dte_engine_lock_light) dte_engine_lock_light(); else _lock();                             \
    type _r = call;                                                                              \
    if(dte_engine_unlock_light) dte_engine_unlock_light(); else _unlock();                       \
    return _r;                                                                                   \
  }

#define XLOCKED(type, call)                                                                      \
  {                                                                                              \
    _lock();                                                                                     \
    type _r = call;                                                                              \
    _unlock();                                                                                   \
    return _r;                                                                                   \
  }

char *dte_module_info_json(const char *op) XLOCKED(char *, _module_info_json(op))
char *dte_module_presets_json(dte_image *img, const char *op) XLOCKED(char *, _module_presets_json(img, op))
int dte_apply_preset(dte_image *img, const char *op, const char *name)
  XLOCKED(int, _apply_preset(img, op, name))
int dte_apply_style_file(dte_image *img, const char *path, char **style_name_out)
  XLOCKED(int, _apply_style_file(img, path, style_name_out))
int dte_save_style_file(dte_image *img, const char *path, const char *name)
  XLOCKED(int, _save_style_file(img, path, name))
char *dte_list_film_profiles_json(void) XLOCKED(char *, _list_film_profiles_json())

int dte_lib_import(const char *path) XLIGHT(int, _lib_import(path))
int dte_lib_import_folder(const char *folder, void (*progress)(int done, int total, void *user), void *user)
  XLIGHT(int, _lib_import_folder(folder, progress, user))
char *dte_lib_film_rolls_json(void) XLIGHT(char *, _lib_film_rolls_json())
char *dte_lib_images_json(int film_id) XLIGHT(char *, _lib_images_json(film_id))
char *dte_lib_image_json(int imgid) XLIGHT(char *, _lib_image_json(imgid))
int dte_lib_remove_film_roll(int film_id) XLOCKED(int, _lib_remove_film_roll(film_id))
static int _rating_side(int imgid, int stars)
{
  const int r = _lib_set_rating(imgid, stars);
  if(r == DTE_OK) _lib_write_sidecar(imgid);
  return r;
}
static int _rejected_side(int imgid, int rejected)
{
  const int r = _lib_set_rejected(imgid, rejected);
  if(r == DTE_OK) _lib_write_sidecar(imgid);
  return r;
}
static int _duplicate_side(int imgid, int virgin)
{
  const int r = _lib_duplicate(imgid, virgin);
  if(r > 0) _lib_write_sidecar(r);
  return r;
}
static int _paste_side(int src, const int *dst, int n, int mode, const char *ops)
{
  const int r = _lib_paste_history(src, dst, n, mode, ops);
  if(r >= 0) _sidecars(dst, n);
  return r;
}
static int _discard_side(const int *imgs, int n)
{
  const int r = _lib_discard_history(imgs, n);
  if(r >= 0) _sidecars(imgs, n);
  return r;
}
static int _style_side(const char *path, const int *imgs, int n, int mode)
{
  const int r = _lib_apply_style(path, imgs, n, mode);
  if(r >= 0) _sidecars(imgs, n);
  return r;
}
int dte_lib_set_rating(int imgid, int stars) XLIGHT(int, _rating_side(imgid, stars))
int dte_lib_set_rejected(int imgid, int rejected) XLIGHT(int, _rejected_side(imgid, rejected))
int dte_lib_duplicate(int imgid, int virgin) XLOCKED(int, _duplicate_side(imgid, virgin))
int dte_lib_remove_image(int imgid) XLOCKED(int, _lib_remove_image(imgid))
int dte_lib_paste_history(int src_imgid, const int *dst, int n, int mode, const char *ops)
  XLOCKED(int, _paste_side(src_imgid, dst, n, mode, ops))
int dte_lib_discard_history(const int *imgs, int n) XLOCKED(int, _discard_side(imgs, n))
int dte_lib_apply_style(const char *dtstyle_path, const int *imgs, int n, int mode)
  XLOCKED(int, _style_side(dtstyle_path, imgs, n, mode))
int dte_lib_write_sidecar(int imgid) XLIGHT(int, _lib_write_sidecar(imgid))
int dte_lib_thumbnail(int imgid, int max_edge, const char *out_path)
  XLOCKED(int, _lib_thumbnail(imgid, max_edge, out_path))
