/*
  dte.c: darktable engine C API (dte.h) on headless libdarktable.

  Based on src/cli/main.c (init, import, XMP, export) and src/mcp/dt_bridge.c (headless
  render through an in-memory format module, params JSON via introspection). dt_bridge.c is
  compiled into this translation unit (#include) so its static helpers are reused as is;
  nothing in darktable needs to export them.

  Environment knobs (debug / tests):
    DTE_EXTRA_ARGS   extra darktable command line args, space separated
                     (e.g. "-d opencl -d perf --opencl-diffstat")
    DTE_LIBRARY      library db path (default <configdir>/library.db; ":memory:" for tests)
    DTE_MODULEDIR    darktable plugin dir (iop/imageio .so), default: darktable's own
*/
#include "dte.h"

/* the bridge brings in darktable, develop, imageio, json-glib and cairo headers */
#include "mcp/dt_bridge.c"

#include "common/exif.h"
#include "common/film.h"
#include "common/image_cache.h"
#include "common/history.h"
#include "common/database.h"
#include "common/debug.h"
#include "common/mipmap_cache.h"
#include "imageio/imageio_module.h"
#include "imageio/imageio_common.h"

#include <stdarg.h>
#include <time.h>

#include "develop/pixelpipe_cache.h"
#include "develop/pixelpipe_hook.h"

/* one persistent pixelpipe (preview: DT_MIPMAP_F input, full: DT_MIPMAP_FULL input, ROI only) */
typedef struct _dte_pipe_t
{
  dt_dev_pixelpipe_t *pipe;  // NULL until first use / after dte_trim_memory dropped it
  gboolean need_nodes;       // modules added/removed/reordered: rebuild the nodes, keep the cache
  gboolean need_synch;       // params changed: synch_all
  int lines;                 // pixelpipe cache lines (allocated)
  size_t budget;             // zoom pipes: bytes of module outputs kept between renders (0: no policy)
  gboolean keep_raw;         // zoom pipes: keep the full frame raw stage line (pans)
  int plan[64], nplan;       // zoom pipes: module outputs (iop_order) pinned in the cache during a run
  int raw_order;             // output feeding highlights (full frame raw stage), -1 if none
  size_t est_line;           // largest module output of the last run (bytes)
  int log_seen;              // edits (dte_image.log) this pipe's nodes already have
  int ncost;                 // last measured ms per module (by iop_order), for the keep policy
  int cost_order[64];
  float cost_ms[64];
} _dte_pipe_t;

struct dte_image
{
  dt_imgid_t imgid;
  char *path;
  dt_develop_t *dev;  // live develop (history + modules), NULL until the first render
  gboolean dirty;     // history changed in the library since dev was loaded
  _dte_pipe_t prev, full, half;  // fit view; zoom > 0.5 (full raw); zoom <= 0.5 (half size raw)
  /* edit log: the module each edit touched ("*" = whole history, e.g. dte_load_xmp), so a pipe
     that missed only edits to one module resynchs just that piece (synch_top) */
  char log[64][32];
  int log_n;
  gboolean break_next; // the next edit starts a new history item (dte_history_break)
  int before;          // dte_set_before: renders keep only geometry history
  int size_log; // log_n + 1 when the final size was last computed (0: never)
  void *half_buf;                // half size binned mosaic (dt_mipmap_cache_scaled_input)
  uint32_t half_w, half_h;
  float half_iscale;
};

/* every API call except the cross-thread ones (cancel flag, dte_export_progress,
   dte_cancel_export, a deferred dte_trim_memory) runs under this lock */
static GRecMutex _lock;
static gint _trim_pending = -1;
static GList *_images = NULL;

static __thread char _err[512];
static gboolean _inited = FALSE;
static gboolean _gpu = FALSE;
static char _gpu_name[320];
static double _last_ms = 0.0;
static gboolean _last_gpu = FALSE;

/* pixelpipe hook state (patch 0009). Written on the engine thread only, except the
   export counters and the cancel request, which are atomics. */
typedef struct
{
  char op[32];
  int order;
  float ms;
  int hwm_mb;  // process peak RSS after the module, with DTE_TRACE_RSS=1 (debug)
} _dte_mod_time_t;
#define DTE_MAX_TIMES 96
static _dte_mod_time_t _times[DTE_MAX_TIMES];
static int _ntimes = 0;
static double _mod_t0 = 0.0;
static dt_dev_pixelpipe_t *_run_pipe = NULL;  // pipe of the dte_render in flight
static volatile int *_run_cancel = NULL;
static GMutex _run_mx;
static gint _exp_active = 0, _exp_done = 0, _exp_total = 0, _exp_cancel = 0, _exp_state = 0;
/* _exp_state: 0 idle/never, 1 running, 2 finished ok, 3 failed or canceled */
static gint _rp_active = 0, _rp_done = 0, _rp_total = 0;  // dte_render_progress

static void _trim_now(int level);
static struct _dte_pipe_t *_zoom_pipe = NULL;  // the zoom pipe of the dte_render in flight
static void _cache_pin(struct _dte_pipe_t *P, const dt_iop_module_t *module);
static void _cache_drop_from(struct _dte_pipe_t *P, const int order);
static void _pipe_free(_dte_pipe_t *P);
static int _ensure_half(dte_image *img);
static void _pipe_hook(dt_dev_pixelpipe_t *pipe, dt_iop_module_t *module, int phase);

static void _lock_engine(void) { g_rec_mutex_lock(&_lock); }
static void _unlock_engine(void)
{
  const int pending = g_atomic_int_get(&_trim_pending);
  if(pending >= 0 && g_atomic_int_compare_and_exchange(&_trim_pending, pending, -1)) _trim_now(pending);
  g_rec_mutex_unlock(&_lock);
}

/* Two levels of locking, so the app stays usable while an export runs for minutes.

   _lock   the engine's own state and every short call. An export gives it back while its
           pipeline runs (darktable's export has its own develop and pipe, as the export job
           on desktop), so the library keeps answering: film rolls, images, ratings, import.
   _heavy  everything that runs a pixelpipe or changes an open image: renders, open/close,
           edits, thumbnails, exports. Taken before _lock. An export holds it and lends it
           out between two tiles when somebody waits (dt_imageio_export_tile_yield), so the
           darkroom is slow during an export, not frozen. One pipeline at a time: a 4 GB
           phone has no memory for two. */
static GRecMutex _heavy;
static gint _heavy_waiters = 0;
static dt_imgid_t _exporting_imgid = 0;
static GThread *_export_thread = NULL;  // progress counts this thread's pipe only
static double _export_wait_ms = 0.0;    // time the running export stood aside for other work
static int _export_yields = 0, _export_tile_count = 0;
static double _now_ms(void);

static void _lock_heavy(void)
{
  g_atomic_int_inc(&_heavy_waiters);
  g_rec_mutex_lock(&_heavy);
  g_atomic_int_add(&_heavy_waiters, -1);
  _lock_engine();
}
static void _unlock_heavy(void)
{
  _unlock_engine();
  g_rec_mutex_unlock(&_heavy);
}

/* between two tiles of an export: let a waiting render, edit or open go first */
static void _export_yield(void)
{
  _export_tile_count++;
  if(g_atomic_int_get(&_heavy_waiters) <= 0) return;
  const double w0 = _now_ms();
  g_rec_mutex_unlock(&_heavy);
  // the waiter leaves the count when it has the lock; more may follow (a slider being dragged)
  int quiet = 0;
  while(quiet < 15)
  {
    g_usleep(10000);
    quiet = g_atomic_int_get(&_heavy_waiters) > 0 ? 0 : quiet + 1;
  }
  g_rec_mutex_lock(&_heavy);
  _export_wait_ms += _now_ms() - w0;
  _export_yields++;
}

/* around the pipeline of an export (called with _heavy and _lock held once each) */
static void _export_release(const dt_imgid_t imgid)
{
  _exporting_imgid = imgid;
  _export_thread = g_thread_self();
  _export_wait_ms = 0.0;
  _export_yields = _export_tile_count = 0;
  dt_imageio_export_tile_yield = _export_yield;
  g_rec_mutex_unlock(&_lock);
}
static void _export_reacquire(void)
{
  g_rec_mutex_lock(&_lock);
  dt_imageio_export_tile_yield = NULL;
  _exporting_imgid = 0;
  _export_thread = NULL;
}

static int _fail(int code, const char *fmt, ...)
{
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(_err, sizeof(_err), fmt, ap);
  va_end(ap);
  return code;
}

static int _take_err(int code, char *err)
{
  snprintf(_err, sizeof(_err), "%s", err ? err : "unknown error");
  g_free(err);
  return code;
}

static double _now_ms(void)
{
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec * 1e3 + ts.tv_nsec / 1e6;
}

/* current resident set in MB (debug prints) */
static int _rss_mb(void)
{
  int mb = 0;
  FILE *f = g_fopen("/proc/self/status", "r");
  if(!f) return 0;
  char line[128];
  while(fgets(line, sizeof(line), f))
    if(!strncmp(line, "VmRSS:", 6)) mb = atoi(line + 6) / 1024;
  fclose(f);
  return mb;
}

const char *dte_last_error(void) { return _err; }
void dte_free(void *p) { g_free(p); }
int dte_gpu_active(void) { return _gpu; }
const char *dte_gpu_name(void) { return _gpu ? _gpu_name : ""; }

#ifdef HAVE_DTVK
void dtvk_save_pipeline_cache(void);
#endif
static void _save_pipeline_cache(void)
{
#ifdef HAVE_DTVK
  if(_gpu) dtvk_save_pipeline_cache();
#endif
}

static int _dte_init(const char *datadir, const char *configdir, const char *cachedir, int use_gpu)
{
  if(_inited) return DTE_OK;
  if(!configdir || !cachedir) return _fail(DTE_EINVAL, "configdir and cachedir are required");
  /* spektrafilm (and anything else using g_get_user_data_dir()) looks for its data under
     $XDG_DATA_HOME/darktable/...: point that at the parent of datadir, before glib caches it */
  if(datadir && *datadir)
  {
    gchar *parent = g_path_get_dirname(datadir);
    g_setenv("XDG_DATA_HOME", parent, TRUE);
    g_free(parent);
  }
  g_mkdir_with_parents(configdir, 0700);
  g_mkdir_with_parents(cachedir, 0700);
#ifdef HAVE_DTVK
  // compiled GPU kernels persist across launches; the driver rejects stale data itself
  if(!g_getenv("DTVK_PIPELINE_CACHE"))
  {
    char *pc = g_build_filename(cachedir, "dtvk-pipelines.bin", NULL);
    g_setenv("DTVK_PIPELINE_CACHE", pc, TRUE);
    g_free(pc);
  }
#endif

  /* A lock file left by a run that was killed (Android ends apps without notice: low memory, an
     update, a swipe from recents). darktable takes over such a lock only if no process has the
     recorded pid; on Android that pid soon belongs to some other app, whose /proc entry cannot be
     read, so darktable would refuse to start ("database is locked") until that app ends. An app
     is a single process: nobody else can hold these databases, so the old locks are removed. */
#ifdef __ANDROID__
  const gboolean clear_locks = TRUE;
#else
  const gboolean clear_locks = g_getenv("DTE_CLEAR_LOCKS") != NULL;
#endif
  if(clear_locks)
  {
    const char *l = g_getenv("DTE_LIBRARY");
    char *locks[2] = { g_build_filename(configdir, "data.db.lock", NULL),
                       l && *l ? g_strconcat(l, ".lock", NULL) : g_build_filename(configdir, "library.db.lock", NULL) };
    for(int k = 0; k < 2; k++)
    {
      if(g_file_test(locks[k], G_FILE_TEST_EXISTS))
        fprintf(stderr, "[dte] removing the lock left by an earlier run: %s (%s)\n", locks[k],
                g_unlink(locks[k]) == 0 ? "ok" : g_strerror(errno));
      g_free(locks[k]);
    }
  }

  GPtrArray *a = g_ptr_array_new_with_free_func(g_free);
  g_ptr_array_add(a, g_strdup("dte"));
  const char *lib = g_getenv("DTE_LIBRARY");
  g_ptr_array_add(a, g_strdup("--library"));
  g_ptr_array_add(a, lib && *lib ? g_strdup(lib) : g_build_filename(configdir, "library.db", NULL));
  g_ptr_array_add(a, g_strdup("--configdir"));
  g_ptr_array_add(a, g_strdup(configdir));
  g_ptr_array_add(a, g_strdup("--cachedir"));
  g_ptr_array_add(a, g_strdup(cachedir));
  if(datadir && *datadir)
  {
    g_ptr_array_add(a, g_strdup("--datadir"));
    g_ptr_array_add(a, g_strdup(datadir));
  }
  const char *moddir = g_getenv("DTE_MODULEDIR");
  if(moddir && *moddir)
  {
    g_ptr_array_add(a, g_strdup("--moduledir"));
    g_ptr_array_add(a, g_strdup(moddir));
  }
  /* edits live in library.db; no .xmp next to the images (Android scoped storage cannot create
     files there). DTE_SIDECARS=1: darktable's "after edit" sidecars. dte_save_xmp to an explicit
     path always works. */
  const char *sc = g_getenv("DTE_SIDECARS");
  g_ptr_array_add(a, g_strdup("--conf"));
  g_ptr_array_add(a, g_strdup(sc && *sc == '1' ? "write_sidecar_files=after edit" : "write_sidecar_files=never"));
  g_ptr_array_add(a, g_strdup("--conf"));
  g_ptr_array_add(a, g_strdup_printf("opencl=%s", use_gpu ? "TRUE" : "FALSE"));
  if(!use_gpu) g_ptr_array_add(a, g_strdup("--disable-opencl"));
  const char *extra = g_getenv("DTE_EXTRA_ARGS");
  if(extra && *extra)
  {
    gchar **v = g_strsplit_set(extra, " \t", -1);
    for(gchar **p = v; *p; p++)
      if(**p) g_ptr_array_add(a, g_strdup(*p));
    g_strfreev(v);
  }
  g_ptr_array_add(a, NULL);

  /* dt_init keeps pointers into argv for the process lifetime: leak the array on purpose */
  char **argv = (char **)g_ptr_array_free(a, FALSE);
  int argc = 0;
  while(argv[argc]) argc++;
  if(dt_init(argc, argv, FALSE, FALSE, NULL))
    return _fail(DTE_ENOINIT, "dt_init failed (see stderr)");

  /* the library history is the truth once an image is open; never let a stale sidecar win */
  darktable.prefer_library_history = TRUE;
  /* 8 bit JPEGs stay 8 bit in the full size mipmap (a 50 MP phone JPEG: 200 MB instead of
     800 MB of float); the pipe input converts with the loader's own value / 255 (patch 0016).
     DTE_LDR8=0 turns it off (tests). */
  const char *l8 = g_getenv("DTE_LDR8");
  dt_imageio_ldr_8bit = !(l8 && *l8 == '0');
  /* exports whose largest module needs more than this for its input + output run on tiles of
     the output (patch 0016): half of darktable's available memory (resourcelevel=small on a
     4 GB phone: 512 MB -> 256 MB). DTE_EXPORT_TILE_MB overrides, 0 = never tile. */
  const char *tm = g_getenv("DTE_EXPORT_TILE_MB");
  dt_imageio_export_tile_mem = tm && *tm ? (size_t)atoi(tm) * DT_MEGA : dt_get_available_mem() / 2;
  /* largest tile edge in px (small devices: the heavy modules' working memory grows with the
     tile's area), 0 or unset: no limit */
  const char *tp = g_getenv("DTE_EXPORT_TILE_PX");
  dt_imageio_export_tile_max = tp && *tp ? atoi(tp) : 0;
  _inited = TRUE;
  dt_dev_pixelpipe_hook = _pipe_hook;
  _gpu = use_gpu && dt_opencl_is_enabled();
  if(_gpu && darktable.opencl->num_devs > 0)
    snprintf(_gpu_name, sizeof(_gpu_name), "%s", darktable.opencl->dev[0].fullname);
  return DTE_OK;
}

static void _dte_shutdown(void)
{
  if(!_inited) return;
  dt_dev_pixelpipe_hook = NULL;
  dt_cleanup();
  _inited = FALSE;
}

/* ---- images ----------------------------------------------------------------------------- */

static dte_image *_new_image(const dt_imgid_t id, gchar *abs);
static dte_image *_dte_open(const char *raw_path)
{
  if(!_inited)
  {
    _fail(DTE_ENOINIT, "dte_init not called");
    return NULL;
  }
  if(!raw_path || !g_file_test(raw_path, G_FILE_TEST_IS_REGULAR))
  {
    _fail(DTE_EIO, "no such file: %s", raw_path ? raw_path : "(null)");
    return NULL;
  }
  gchar *abs = g_path_is_absolute(raw_path) ? g_strdup(raw_path)
                                            : g_build_filename(g_get_current_dir(), raw_path, NULL);
  gchar *dir = g_path_get_dirname(abs);
  dt_film_t film;
  const dt_filmid_t filmid = dt_film_new(&film, dir);
  g_free(dir);
  const dt_imgid_t id = dt_image_import(filmid, abs, TRUE, FALSE);
  if(!dt_is_valid_imgid(id))
  {
    _fail(DTE_EDECODE, "import failed: %s", abs);
    g_free(abs);
    return NULL;
  }
  return _new_image(id, abs);
}

/* an open handle on library image id (takes ownership of abs) */
static dte_image *_new_image(const dt_imgid_t id, gchar *abs)
{
  dte_image *img = g_new0(dte_image, 1);
  img->imgid = id;
  img->path = abs;
  img->prev.lines = 24;  // all processed modules of a big stack stay cached (a few MB each)
  /* full pipe: every line holds a (window + module padding) buffer at full resolution, up
     to ~250 MB for the full frame raw stage that opposed highlights needs, so keep only the
     last few modules: edits to late modules (sigmoid, spektrafilm) stay cheap */
  img->full.lines = img->half.lines = 16;
  img->full.budget = 250 * DT_MEGA;  // zoom > 0.5: lines up to ~180 MB each at 1:1
  img->half.budget = 300 * DT_MEGA;  // zoom <= 0.5
  img->half.keep_raw = TRUE;         // 61 MB at half size; 244 MB at full size, not worth it there
  const char *fb = g_getenv("DTE_ZOOM_BUDGET_MB");  // tests
  if(fb && *fb) img->full.budget = img->half.budget = (size_t)atoi(fb) * DT_MEGA;
  _images = g_list_prepend(_images, img);
  return img;
}

static void _dte_close(dte_image *img)
{
  if(!img) return;
  _images = g_list_remove(_images, img);
  _pipe_free(&img->prev);
  _pipe_free(&img->full);
  _pipe_free(&img->half);
  dt_free_align(img->half_buf);
  if(img->dev)
  {
    dt_dev_cleanup(img->dev);
    g_free(img->dev);
  }
  dt_mipmap_cache_evict_at_size(img->imgid, DT_MIPMAP_FULL);
  g_free(img->path);
  g_free(img);
}

static int _dte_load_xmp(dte_image *img, const char *xmp_path)
{
  if(!img) return _fail(DTE_EINVAL, "no image");
  if(!xmp_path || !g_file_test(xmp_path, G_FILE_TEST_IS_REGULAR))
    return _fail(DTE_EIO, "no such XMP: %s", xmp_path ? xmp_path : "(null)");
  dt_image_t *image = dt_image_cache_get(img->imgid, 'w');
  if(!image) return _fail(DTE_EINVAL, "image %d not in cache", img->imgid);
  /* history_only: take the history stack and module order, not tags/ratings/metadata */
  const int r = dt_exif_xmp_read(image, xmp_path, TRUE);
  dt_image_cache_write_release(image, DT_IMAGE_CACHE_RELAXED);
  if(r) return _fail(DTE_EDECODE, "cannot read XMP %s", xmp_path);
  img->dirty = TRUE;
  g_strlcpy(img->log[img->log_n++ % 64], "*", 32);
  return DTE_OK;
}

static int _dte_save_xmp(dte_image *img, const char *xmp_path)
{
  if(!img || !xmp_path) return _fail(DTE_EINVAL, "bad argument");
  if(dt_exif_xmp_write(img->imgid, xmp_path, TRUE))
    return _fail(DTE_EIO, "cannot write XMP %s", xmp_path);
  return DTE_OK;
}

static int _dte_get_dimensions(dte_image *img, int *width, int *height)
{
  if(!img || !width || !height) return _fail(DTE_EINVAL, "bad argument");
  /* darktable caches the final size in the image and only its GUI resets it: after any history
     change (crop, rotation, borders ...) drop the cached size so it is computed again */
  if(img->size_log != img->log_n + 1)
  {
    dt_image_t *image = dt_image_cache_get(img->imgid, 'w');
    if(image)
    {
      image->final_width = image->final_height = 0;
      dt_image_cache_write_release(image, DT_IMAGE_CACHE_RELAXED);
    }
    img->size_log = img->log_n + 1;
  }
  if(!dt_image_get_final_size(img->imgid, width, height) && (*width <= 0 || *height <= 0))
    return _fail(DTE_EPIPE, "cannot compute final size");
  return DTE_OK;
}

/* ---- editing (bridge stack edits) -------------------------------------------------------- */

static int _commit_one(dte_image *img, const char *op, JsonObject *params, int enabled)
{
  JsonArray *stack = json_array_new();
  JsonObject *e = json_object_new();
  json_object_set_string_member(e, "operation", op);
  if(enabled >= 0) json_object_set_boolean_member(e, "enabled", enabled != 0);
  if(params) json_object_set_object_member(e, "params", json_object_ref(params));
  json_array_add_object_element(stack, e);
  int history_end = -1;
  char *err = NULL;
  dt_dev_force_new_history_item = img->break_next;
  img->break_next = FALSE;
  const gboolean ok = _commit_stack(img->imgid, stack, FALSE, &history_end, TRUE /*no sidecar*/, &err);
  dt_dev_force_new_history_item = FALSE;
  json_array_unref(stack);
  img->dirty = TRUE;  // even a failed commit may have touched the history
  g_strlcpy(img->log[img->log_n++ % 64], ok ? op : "*", 32);
  if(!ok) return _take_err(DTE_EPARAMS, err);
  return DTE_OK;
}

/* rotate and perspective: darkroom recomputes the automatic crop (cl, cr, ct, cb) in its GUI on every
   change; headless there is no GUI, so do the same fit here (patch: dt_iop_ashift_autocrop) and send
   the margins with the edit. */
static int _ensure_dev(dte_image *img);
static void _ashift_autocrop(dte_image *img, JsonObject *edit)
{
  static const char *geo[] = { "rotation", "lensshift_v", "lensshift_h", "shear", "f_length", "crop_factor",
                               "orthocorr", "aspect", "mode", "cropmode", NULL };
  gboolean touched = FALSE;
  for(int i = 0; geo[i]; i++) touched |= json_object_has_member(edit, geo[i]);
  if(!touched || _ensure_dev(img)) return;
  dt_iop_module_so_t *so = _find_so("ashift");
  dt_iop_module_t *mod = dt_iop_get_module_by_op_priority(img->dev->iop, "ashift", 0);
  int (*fit)(void *, int, int) = NULL;
  if(!so || !mod || !so->get_f || !g_module_symbol(so->module, "dt_iop_ashift_autocrop", (gpointer *)&fit) || !fit)
    return;
  void *p = g_malloc(mod->params_size);
  memcpy(p, mod->params, mod->params_size);
  for(int i = 0; geo[i]; i++)
  {
    if(!json_object_has_member(edit, geo[i])) continue;
    dt_introspection_field_t *f = so->get_f(geo[i]);
    if(!f) continue;
    JsonNode *n = json_object_get_member(edit, geo[i]);
    char *dst = (char *)p + f->header.offset;
    if(f->header.type == DT_INTROSPECTION_TYPE_FLOAT && JSON_NODE_HOLDS_VALUE(n))
      *(float *)dst = (float)json_node_get_double(n);
    else if(f->header.type == DT_INTROSPECTION_TYPE_ENUM && JSON_NODE_HOLDS_VALUE(n))
    {
      int v = 0;
      if(json_node_get_value_type(n) == G_TYPE_STRING)
      {
        if(dt_introspection_get_enum_value(f, json_node_get_string(n), &v)) *(int *)dst = v;
      }
      else *(int *)dst = (int)json_node_get_int(n);
    }
  }
  const dt_image_t *im = &img->dev->image_storage;
  int w = im->p_width, h = im->p_height;
  if(w <= 0 || h <= 0)
  {
    w = im->width - im->crop_x - im->crop_right;
    h = im->height - im->crop_y - im->crop_bottom;
  }
  /* darkroom runs this fit on its preview buffer (about 1400 px), and the fit's convergence test is
     in absolute pixel units: at full sensor size it runs out of iterations for many keystone
     settings. The margins are relative, so fit at darkroom's scale; if a size still fails, try
     two more before giving up. A failure never switches automatic cropping off (darkroom does
     that with a message; here it would silently stay off for good). */
  dt_introspection_field_t *cmf = so->get_f("cropmode");
  const int want_mode = cmf ? *(int *)((char *)p + cmf->header.offset) : 0;
  static const float edges[] = { 1440.0f, 1024.0f, 1920.0f, 720.0f };
  for(size_t k = 0; k < G_N_ELEMENTS(edges); k++)
  {
    const float sc = edges[k] / (float)MAX(w, h);
    if(cmf) *(int *)((char *)p + cmf->header.offset) = want_mode;
    if(fit(p, MAX(1, (int)roundf(w * sc)), MAX(1, (int)roundf(h * sc)))) break;
  }
  if(cmf) *(int *)((char *)p + cmf->header.offset) = want_mode;
  static const char *out[] = { "cl", "cr", "ct", "cb", NULL };
  for(int i = 0; out[i]; i++)
  {
    dt_introspection_field_t *f = so->get_f(out[i]);
    if(f) json_object_set_double_member(edit, out[i], *(float *)((char *)p + f->header.offset));
  }
  dt_introspection_field_t *cm = so->get_f("cropmode");
  if(cm)
  {
    const int v = *(int *)((char *)p + cm->header.offset);
    const char *name = dt_introspection_get_enum_name(cm, v);
    if(name) json_object_set_string_member(edit, "cropmode", name);
  }
  g_free(p);
}

static int _dte_set_params_json(dte_image *img, const char *op, const char *json)
{
  if(!img || !op || !json) return _fail(DTE_EINVAL, "bad argument");
  if(!_find_so(op)) return _fail(DTE_ENOMODULE, "unknown module '%s'", op);
  JsonParser *p = json_parser_new();
  GError *ge = NULL;
  if(!json_parser_load_from_data(p, json, -1, &ge) || !JSON_NODE_HOLDS_OBJECT(json_parser_get_root(p)))
  {
    const int r = _fail(DTE_EPARAMS, "params is not a JSON object: %s", ge ? ge->message : "");
    if(ge) g_error_free(ge);
    g_object_unref(p);
    return r;
  }
  if(!strcmp(op, "ashift")) _ashift_autocrop(img, json_node_get_object(json_parser_get_root(p)));
  const int r = _commit_one(img, op, json_node_get_object(json_parser_get_root(p)), 1);
  g_object_unref(p);
  return r;
}

static int _dte_set_enabled(dte_image *img, const char *op, int enabled)
{
  if(!img || !op) return _fail(DTE_EINVAL, "bad argument");
  if(!_find_so(op)) return _fail(DTE_ENOMODULE, "unknown module '%s'", op);
  return _commit_one(img, op, NULL, enabled ? 1 : 0);
}

static int _ensure_dev(dte_image *img);
static char *_dte_get_params_json(dte_image *img, const char *op)
{
  if(!img || !op) return NULL;
  dt_iop_module_so_t *so = _find_so(op);
  if(!so || !so->have_introspection)
  {
    _fail(DTE_ENOMODULE, "unknown module or no introspection: '%s'", op ? op : "");
    return NULL;
  }
  /* the live dev (loaded and synced with the library by _ensure_dev) has every module's current
     params after dt_dev_pop_history_items_ext; no second dev, no raw decode */
  if(_ensure_dev(img)) return NULL;
  dt_iop_module_t *mod = dt_iop_get_module_by_op_priority(img->dev->iop, op, 0);
  char *out = NULL;
  if(mod)
  {
    JsonBuilder *b = json_builder_new();
    _write_fields_object(so, mod->params, b);
    out = _builder_to_string(b);
  }
  return out;
}

/* the module's defaults for this image (reload_defaults ran on load): e.g. color calibration's
   illuminant x, y from the camera's as-shot white balance */
static char *_dte_get_default_params_json(dte_image *img, const char *op)
{
  if(!img || !op) return NULL;
  dt_iop_module_so_t *so = _find_so(op);
  if(!so || !so->have_introspection)
  {
    _fail(DTE_ENOMODULE, "unknown module or no introspection: '%s'", op ? op : "");
    return NULL;
  }
  if(_ensure_dev(img)) return NULL;
  dt_iop_module_t *mod = dt_iop_get_module_by_op_priority(img->dev->iop, op, 0);
  char *out = NULL;
  if(mod && mod->default_params)
  {
    JsonBuilder *b = json_builder_new();
    _write_fields_object(so, mod->default_params, b);
    out = _builder_to_string(b);
  }
  return out;
}

/* dt_bridge returns a bare array of {num, operation, version, enabled, iop_order,
   multi_priority, multi_name, fields{...}}. dte.h promises
   {"iop_order", "items":[{num, op, multi_priority, multi_name, enabled, params}],
   "history_end"}, so reshape it here. An empty history must still be an object. */
static char *_dte_get_history_json(dte_image *img)
{
  if(!img) return NULL;
  char *err = NULL;
  char *s = dt_bridge_get_history_json(img->imgid, &err);
  if(!s)
  {
    _take_err(DTE_EPIPE, err);
    return NULL;
  }
  JsonParser *parser = json_parser_new();
  GError *gerr = NULL;
  JsonArray *arr = NULL;
  if(json_parser_load_from_data(parser, s, -1, &gerr))
  {
    JsonNode *root = json_parser_get_root(parser);
    if(root && JSON_NODE_HOLDS_ARRAY(root)) arr = json_node_get_array(root);
  }
  if(gerr) g_error_free(gerr);

  int history_end = 0;
  const char *order = "v5.0";
  dt_image_get_history_end(img->imgid, &history_end);

  JsonBuilder *b = json_builder_new();
  json_builder_begin_object(b);
  json_builder_set_member_name(b, "iop_order");
  json_builder_add_string_value(b, order);
  json_builder_set_member_name(b, "items");
  json_builder_begin_array(b);
  const guint n = arr ? json_array_get_length(arr) : 0;
  for(guint i = 0; i < n; i++)
  {
    JsonObject *it = json_array_get_object_element(arr, i);
    if(!it) continue;
    json_builder_begin_object(b);
    json_builder_set_member_name(b, "num");
    json_builder_add_int_value(b, json_object_get_int_member_with_default(it, "num", i));
    json_builder_set_member_name(b, "op");
    json_builder_add_string_value(b, json_object_get_string_member_with_default(it, "operation", ""));
    json_builder_set_member_name(b, "version");
    json_builder_add_int_value(b, json_object_get_int_member_with_default(it, "version", 0));
    json_builder_set_member_name(b, "multi_priority");
    json_builder_add_int_value(b, json_object_get_int_member_with_default(it, "multi_priority", 0));
    json_builder_set_member_name(b, "multi_name");
    json_builder_add_string_value(b, json_object_get_string_member_with_default(it, "multi_name", ""));
    json_builder_set_member_name(b, "enabled");
    json_builder_add_boolean_value(b, json_object_get_boolean_member_with_default(it, "enabled", TRUE));
    if(json_object_has_member(it, "fields"))
    {
      json_builder_set_member_name(b, "params");
      json_builder_add_value(b, json_node_copy(json_object_get_member(it, "fields")));
    }
    json_builder_end_object(b);
  }
  json_builder_end_array(b);
  json_builder_set_member_name(b, "history_end");
  json_builder_add_int_value(b, history_end);
  json_builder_end_object(b);
  g_object_unref(parser);
  g_free(s);
  char *out = _builder_to_string(b);
  g_object_unref(b);
  return out;
}

static char *_dte_module_schema_json(const char *op)
{
  char *err = NULL;
  char *s = dt_bridge_module_schema_json(op, &err);
  if(!s) _take_err(DTE_ENOMODULE, err);
  return s;
}

/* ---- output ----------------------------------------------------------------------------- */

/* in-memory format: 8 bit RGBA or float RGBA, sized by the export */
typedef struct
{
  dt_imageio_module_data_t head;
  int bpp;      /* 8 or 32 */
  void *buf;
  uint32_t width, height;
} _dte_fmt_t;

static int _mem_write(dt_imageio_module_data_t *data, const char *filename, const void *in,
                      const dt_colorspaces_color_profile_type_t over_type, const char *over_filename,
                      void *exif, const int exif_len, const dt_imgid_t imgid, const int num,
                      const int total, dt_dev_pixelpipe_t *pipe, const gboolean export_masks)
{
  _dte_fmt_t *d = (_dte_fmt_t *)data;
  if(!in) return 1;
  const size_t px = (size_t)data->width * data->height;
  const size_t bytes = d->bpp == 32 ? px * 4 * sizeof(float) : px * 4;
  g_free(d->buf);
  d->buf = g_try_malloc(bytes);
  if(!d->buf) return 1;
  memcpy(d->buf, in, bytes);
  d->width = data->width;
  d->height = data->height;
  return 0;
}
static int _mem_bpp8(dt_imageio_module_data_t *d) { return 8; }
static int _mem_bpp32(dt_imageio_module_data_t *d) { return 32; }
static int _mem_levels8(dt_imageio_module_data_t *d) { return IMAGEIO_RGB | IMAGEIO_INT8; }
static int _mem_levels32(dt_imageio_module_data_t *d) { return IMAGEIO_RGB | IMAGEIO_FLOAT; }
static const char *_mem_mime(dt_imageio_module_data_t *d) { return "memory"; }

static int _render_mem(dte_image *img, int max_w, int max_h, int fp32, int hq, _dte_fmt_t *dat,
                       dt_colorspaces_color_profile_type_t icc)
{
  dt_imageio_module_format_t fmt;
  memset(&fmt, 0, sizeof(fmt));
  fmt.mime = _mem_mime;
  fmt.levels = fp32 ? _mem_levels32 : _mem_levels8;
  fmt.bpp = fp32 ? _mem_bpp32 : _mem_bpp8;
  fmt.write_image = _mem_write;
  memset(dat, 0, sizeof(*dat));
  dat->head.max_width = max_w;
  dat->head.max_height = max_h;
  dat->head.width = max_w;
  dat->head.height = max_h;
  dat->head.style_append = TRUE;
  dat->bpp = fp32 ? 32 : 8;
  const double t0 = _now_ms();
  const gboolean failed = dt_imageio_export_with_flags(
      img->imgid, "memory", &fmt, (dt_imageio_module_data_t *)dat, TRUE /*ignore_exif*/,
      FALSE /*display_byteorder: RGBA*/, hq ? TRUE : FALSE, FALSE /*upscale*/, FALSE, 1.0, FALSE, NULL, FALSE,
      FALSE, icc, NULL, DT_INTENT_LAST, NULL, NULL, 1, 1, NULL, -1);
  _last_ms = _now_ms() - t0;
  _last_gpu = _gpu;
  if(failed || !dat->buf || dat->width == 0 || dat->height == 0)
  {
    g_free(dat->buf);
    dat->buf = NULL;
    return _fail(DTE_EPIPE, "pixelpipe export failed");
  }
  return DTE_OK;
}

/* ---- pixelpipe hook: cancel, export progress, per module timings ------------------------ */

static void _pipe_hook(dt_dev_pixelpipe_t *pipe, dt_iop_module_t *module, int phase)
{
  // the export's own pipe: other export-type pipes (thumbnails) may run on other threads meanwhile
  const gboolean export = pipe != _run_pipe && dt_pipe_is_export(pipe) && g_atomic_int_get(&_exp_active)
                          && (!_export_thread || _export_thread == g_thread_self());
  if(phase == 0)
  {
    if(pipe == _run_pipe && _run_cancel && *_run_cancel)
      dt_dev_pixelpipe_set_shutdown(pipe, DT_DEV_PIXELPIPE_STOP_NODES);
    if(pipe == _run_pipe && module && g_atomic_int_get(&_rp_total) == 0)
    {
      /* the cache lookups are done when the first module starts: what runs is this module
         and every enabled one after it */
      int n = 0;
      for(GList *l = pipe->nodes; l; l = g_list_next(l))
      {
        const dt_dev_pixelpipe_iop_t *pc = l->data;
        if(pc->enabled && pc->module->iop_order != INT_MAX && pc->module->iop_order >= module->iop_order) n++;
      }
      g_atomic_int_set(&_rp_total, MAX(n, 1));
      /* zoom pipe: lines kept from the last render for this module or later are stale now
         (they will be recomputed): free them before the run allocates anything */
      if(_zoom_pipe) _cache_drop_from(_zoom_pipe, module->iop_order);
    }
    if(export)
    {
      if(g_atomic_int_get(&_exp_total) == 0)
      {
        int n = 0;
        for(GList *l = pipe->nodes; l; l = g_list_next(l))
        {
          const dt_dev_pixelpipe_iop_t *pc = l->data;
          if(pc->enabled && pc->module->iop_order != INT_MAX) n++;
        }
        g_atomic_int_set(&_exp_total, MAX(n, 1));
      }
      if(g_atomic_int_get(&_exp_cancel)) dt_dev_pixelpipe_set_shutdown(pipe, DT_DEV_PIXELPIPE_STOP_NODES);
    }
    _mod_t0 = _now_ms();
  }
  else
  {
    if(export) g_atomic_int_inc(&_exp_done);
    if(pipe == _run_pipe && _zoom_pipe && module) _cache_pin(_zoom_pipe, module);
    if(pipe == _run_pipe) g_atomic_int_inc(&_rp_done);
    if(_ntimes < DTE_MAX_TIMES && module)
    {
      g_strlcpy(_times[_ntimes].op, module->op, sizeof(_times[_ntimes].op));
      _times[_ntimes].order = module->iop_order;
      _times[_ntimes].ms = _now_ms() - _mod_t0;
      _times[_ntimes].hwm_mb = 0;
      static int trace = -1;
      if(trace < 0) trace = g_getenv("DTE_TRACE_RSS") != NULL;
      FILE *f = trace ? g_fopen("/proc/self/status", "r") : NULL;
      if(f)
      {
        char line[128];
        while(fgets(line, sizeof(line), f))
        {
          if(!strncmp(line, "VmHWM:", 6)) _times[_ntimes].hwm_mb = atoi(line + 6) / 1024;
          // the memory in use right after each module (debug)
          if(!strncmp(line, "VmRSS:", 6))
            fprintf(stderr, "RSS after %s: %d MB, peak inside %d MB\n", module->op, atoi(line + 6) / 1024, _times[_ntimes].hwm_mb);
        }
        fclose(f);
        // restart the peak counter, so the next module's line shows its own peak
        FILE *cr = g_fopen("/proc/self/clear_refs", "w");
        if(cr)
        {
          fputs("5", cr);
          fclose(cr);
        }
      }
      _ntimes++;
    }
  }
}

/* ---- live dev and persistent pipes ------------------------------------------------------- */

static void _cache_all_lines(_dte_pipe_t *P);
static void _pipe_free(_dte_pipe_t *P)
{
  if(!P->pipe) return;
  _cache_all_lines(P);
  dt_dev_pixelpipe_cleanup(P->pipe);
  g_free(P->pipe);
  P->pipe = NULL;
}

/* (re)load the live dev from the library when the history changed. The pipes keep their
   caches: cache keys are hashes of the module params, so unchanged modules still hit and a
   change to one module reprocesses from that module on. */
/* what the pipe nodes are built from: module instances and their order */
static gchar *_iop_signature(const dt_develop_t *dev)
{
  GString *s = g_string_new(NULL);
  for(const GList *l = dev->iop; l; l = g_list_next(l))
  {
    const dt_iop_module_t *m = l->data;
    g_string_append_printf(s, "%s.%d@%d;", m->op, m->multi_priority, m->iop_order);
  }
  return g_string_free(s, FALSE);
}

/* Load the live dev on first use; after a history change in the library, re-read the history
   into the same dev (darktable's dt_dev_reload_history_items without the GUI) and resynch the
   pipes. The dev keeps its modules and color profile infos, so the pipe cache keys of
   unchanged modules stay the same and a change to one module reprocesses from there on. */
static int _ensure_dev(dte_image *img)
{
  if(img->dev && !img->dirty) return DTE_OK;
  const double t0 = _now_ms();
  if(!img->dev)
  {
    img->dev = g_new0(dt_develop_t, 1);
    dt_dev_init(img->dev, FALSE);
    img->dev->synch_geometry_only = img->before;
    dt_dev_load_image(img->dev, img->imgid);
    dt_dev_pop_history_items_ext(img->dev, img->dev->history_end);
    dt_ioppr_resync_modules_order(img->dev);
    img->prev.need_nodes = img->full.need_nodes = img->half.need_nodes = TRUE;
    /* the dev load decoded the image: build the fit view's preview mip from it now (otherwise
       the first fit render decodes it a second time), then for raws bin it for zoom <= 0.5
       and drop the 120 MB original (only zoom > 0.5 decodes it again). Non-raw images have no
       half size input (zoom reads the full image at any scale): drop the full image too. */
    dt_mipmap_buffer_t fb;
    dt_mipmap_cache_get(&fb, img->imgid, DT_MIPMAP_F, DT_MIPMAP_BLOCKING, 'r');
    dt_mipmap_cache_release(&fb);
    if(dt_image_is_raw(&img->dev->image_storage))
      _ensure_half(img);
    else if(!img->full.pipe)
      dt_mipmap_cache_evict_at_size(img->imgid, DT_MIPMAP_FULL);
    dt_print(DT_DEBUG_PERF, "[dte] dev load %.1f ms", _now_ms() - t0);
  }
  else
  {
    dt_develop_t *dev = img->dev;
    gchar *before = _iop_signature(dev);
    dt_dev_pop_history_items_ext(dev, 0);
    g_list_free_full(dev->history, dt_dev_free_history_item);
    dev->history = NULL;
    dev->history_end = 0;
    dt_dev_read_history_ext(dev, img->imgid, FALSE);
    dt_dev_pop_history_items_ext(dev, dev->history_end);
    dt_ioppr_resync_modules_order(dev);
    gchar *after = _iop_signature(dev);
    const gboolean topology = strcmp(before, after) != 0;
    g_free(before);
    g_free(after);
    /* same modules in the same order: synch_all (params only); else rebuild the nodes */
    if(topology)
      img->prev.need_nodes = img->full.need_nodes = img->half.need_nodes = TRUE;
    else
      img->prev.need_synch = img->full.need_synch = img->half.need_synch = TRUE;
    dt_print(DT_DEBUG_PERF, "[dte] history reload %.1f ms%s", _now_ms() - t0, topology ? " (new nodes)" : "");
  }
  img->dirty = FALSE;
  return DTE_OK;
}

static int _pipe_prepare(dte_image *img, _dte_pipe_t *P, const dt_mipmap_buffer_t *buf, const float iscale)
{
  if(!P->pipe)
  {
    P->pipe = g_new0(dt_dev_pixelpipe_t, 1);
    /* an export type pipe: colorout honours the sRGB override and nothing is presented
       to a (non existent) screen; but with a real cache instead of the two ping-pong lines */
    if(!dt_dev_pixelpipe_init_export(P->pipe, 0, 0, IMAGEIO_RGB | IMAGEIO_INT8, FALSE))
    {
      g_free(P->pipe);
      P->pipe = NULL;
      return _fail(DTE_ENOMEM, "cannot init pixelpipe");
    }
    dt_dev_pixelpipe_cache_cleanup(P->pipe);
    dt_dev_pixelpipe_cache_init(P->pipe, P->lines, 0, 0);
    dt_dev_pixelpipe_set_icc(P->pipe, DT_COLORSPACE_SRGB, NULL, DT_INTENT_LAST);
    P->need_nodes = TRUE;
  }
  dt_dev_pixelpipe_t *pipe = P->pipe;
  dt_dev_pixelpipe_set_input(pipe, img->dev, (float *)buf->buf, buf->width, buf->height, iscale);
  if(P->need_nodes)
  {
    dt_dev_pixelpipe_cleanup_nodes(pipe);
    dt_dev_pixelpipe_create_nodes(pipe, img->dev);
    dt_dev_pixelpipe_synch_all(pipe, img->dev);
    P->need_nodes = P->need_synch = FALSE;
  }
  else if(P->need_synch)
  {
    /* only one module edited since this pipe's last synch (a slider drag): its history item is
       the top one (darktable merges or appends there), so commit just that piece. synch_all
       re-commits ~100 pieces, 20-130 ms on the host. */
    const double t0 = _now_ms();
    gboolean one = img->log_n > P->log_seen && img->log_n - P->log_seen <= 64;
    for(int i = P->log_seen; one && i < img->log_n; i++)
      one = strcmp(img->log[i % 64], "*") && !strcmp(img->log[i % 64], img->log[P->log_seen % 64]);
    if(one)
      dt_dev_pixelpipe_synch_top(pipe, img->dev);
    else
      dt_dev_pixelpipe_synch_all(pipe, img->dev);
    P->need_synch = FALSE;
    dt_print(DT_DEBUG_PERF, "[dte] %s %.1f ms", one ? "synch_top" : "synch_all", _now_ms() - t0);
  }
  P->log_seen = img->log_n;
  dt_dev_pixelpipe_get_dimensions(pipe, img->dev, pipe->iwidth, pipe->iheight, &pipe->processed_width,
                                  &pipe->processed_height);
  return DTE_OK;
}

/* run the pipe on a ROI (in output pixels at `scale`); downscaling happens right after
   demosaic like in darkroom (finalscale off), output is display encoded sRGB float */
static int _pipe_run(dte_image *img, _dte_pipe_t *P, int x, int y, int w, int h, double scale,
                     volatile int *cancel)
{
  dt_dev_pixelpipe_t *pipe = P->pipe;
  dt_dev_pixelpipe_iop_t *fs = NULL;
  for(GList *l = g_list_last(pipe->nodes); l; l = g_list_previous(l))
  {
    dt_dev_pixelpipe_iop_t *pc = l->data;
    if(dt_iop_module_is_finalscale(pc->module))
    {
      fs = pc;
      break;
    }
  }
  if(fs) fs->enabled = FALSE;
  g_mutex_lock(&_run_mx);
  _run_pipe = pipe;
  _run_cancel = cancel;
  g_mutex_unlock(&_run_mx);
  _ntimes = 0;
  g_atomic_int_set(&_rp_done, 0);
  g_atomic_int_set(&_rp_total, 0);
  g_atomic_int_set(&_rp_active, 1);
  dt_atomic_set_int(&pipe->shutdown, DT_DEV_PIXELPIPE_STOP_NO);
  const double t0 = _now_ms();
  const gboolean err = dt_dev_pixelpipe_process_no_gamma(pipe, img->dev, x, y, w, h, (float)scale);
  dt_atomic_exch_int(&pipe->shutdown, DT_DEV_PIXELPIPE_STOP_NO);
  _last_ms = _now_ms() - t0;
  _last_gpu = _gpu;
  g_mutex_lock(&_run_mx);
  _run_pipe = NULL;
  _run_cancel = NULL;
  g_mutex_unlock(&_run_mx);
  g_atomic_int_set(&_rp_active, 0);
  if(fs) fs->enabled = TRUE;
  for(int k = 0; k < _ntimes; k++)  // remember module costs for the keep policy
  {
    int i = 0;
    while(i < P->ncost && P->cost_order[i] != _times[k].order) i++;
    if(i == P->ncost && P->ncost < 64) P->ncost++;
    if(i < 64)
    {
      P->cost_order[i] = _times[k].order;
      P->cost_ms[i] = _times[k].ms;
    }
  }
  if(cancel && *cancel) return _fail(DTE_ECANCELED, "canceled");
  if(err || !pipe->backbuf || pipe->backbuf_width != w || pipe->backbuf_height != h)
    return _fail(DTE_EPIPE, "pixelpipe failed");
  return DTE_OK;
}

/* ---- zoom pipe cache policy ---------------------------------------------------------------
   A zoom render's module outputs are big (window + spektrafilm's halation margin, at up to full
   resolution), so a zoom pipe cannot keep them all like the fit pipe does. After each zoom
   render this keeps, within P->budget bytes:
   - the full frame raw stage line feeding highlights (P->keep_raw): a pan reuses it, since opposed
     highlights always reads the whole frame;
   - the module outputs that save the most recompute time per byte for an edit to any later module
     (greedy, from the measured module times), e.g. denoiseprofile's output and the input of sigmoid;
   then frees everything else and shrinks the cache to the kept lines + 2 free ones, so the next run
   ping-pongs new outputs through 2 lines instead of holding all of them. */
static float _cost_of(const _dte_pipe_t *P, const int order)
{
  for(int i = 0; i < P->ncost; i++)
    if(P->cost_order[i] == order) return P->cost_ms[i];
  return 1.0f;
}

/* total recompute time over one edit at each module, given which module outputs are kept */
static double _edit_cost(const _dte_pipe_t *P, const int *orders, const int n, const gboolean *kept)
{
  double total = 0.0;
  for(int j = 1; j < n; j++)  // edit at orders[j] needs the output of orders[j - 1]
  {
    int from = 0;
    for(int i = j - 1; i >= 0; i--)
      if(kept[i])
      {
        from = i + 1;
        break;
      }
    for(int m = from; m < j; m++) total += _cost_of(P, orders[m]);
  }
  return total;
}

static void _cache_free_line(dt_dev_pixelpipe_cache_t *c, const int k)
{
  if(c->data[k])
  {
    dt_free_align(c->data[k]);
    c->allmem -= c->size[k];
  }
  c->data[k] = NULL;
  c->size[k] = 0;
  c->hash[k] = DT_INVALID_HASH;
  c->ioporder[k] = 0;
}

static gboolean _in_plan(const _dte_pipe_t *P, const int order)
{
  if(P->keep_raw && order == P->raw_order && order > 0) return TRUE;
  for(int i = 0; i < P->nplan; i++)
    if(P->plan[i] == order) return TRUE;
  return FALSE;
}

/* before a zoom run: which module outputs to pin (greedy: recompute time saved over one edit at
   each later module, per byte, within the budget; all outputs taken as the size of the largest one) */
static void _cache_plan(_dte_pipe_t *P)
{
  dt_dev_pixelpipe_t *pipe = P->pipe;
  int orders[64], n = 0, dem = INT_MAX, prev = -1;
  P->raw_order = -1;
  for(GList *l = pipe->nodes; l; l = g_list_next(l))
  {
    const dt_dev_pixelpipe_iop_t *pc = l->data;
    if(!pc->enabled || pc->module->iop_order == INT_MAX) continue;
    const int o = pc->module->iop_order;
    if(dt_iop_module_is(pc->module, "highlights")) P->raw_order = prev;
    if(dt_iop_module_is(pc->module, "demosaic"))
    {
      dem = o;
      if(P->raw_order < 0) P->raw_order = prev;
    }
    if(o >= dem && n < 64) orders[n++] = o;
    prev = o;
  }
  const size_t line = P->est_line ? P->est_line : P->budget / 3;
  int slots = (int)(P->budget / MAX(line, 1));
  gboolean kept[64] = { FALSE };
  P->nplan = 0;
  while(slots-- > 0)
  {
    const double base = _edit_cost(P, orders, n, kept);
    int best = -1;
    double best_gain = 0.0;
    for(int i = 0; i < n; i++)
    {
      if(kept[i]) continue;
      kept[i] = TRUE;
      const double gain = base - _edit_cost(P, orders, n, kept);
      kept[i] = FALSE;
      if(gain > best_gain)
      {
        best_gain = gain;
        best = i;
      }
    }
    if(best < 0) break;
    kept[best] = TRUE;
    P->plan[P->nplan++] = orders[best];
  }
}

/* pixelpipe hook, after a zoom pipe module finished: pin its output line if planned (it then
   outlives the 2 ping-pong lines the rest of the run uses) and drop the line it replaces */
static void _cache_pin(_dte_pipe_t *P, const dt_iop_module_t *module)
{
  dt_dev_pixelpipe_cache_t *c = &P->pipe->cache;
  const int o = module->iop_order, ll = c->lastline;
  if(P->budget == 0 || ll < DT_PIPECACHE_MIN || ll >= c->entries || !c->data[ll]) return;
  if(c->size[ll] > P->est_line && o != P->raw_order) P->est_line = c->size[ll];
  if(!_in_plan(P, o)) return;
  for(int k = DT_PIPECACHE_MIN; k < c->entries; k++)
    if(k != ll && c->ioporder[k] == o && c->used[k] < -500) _cache_free_line(c, k);
  c->used[ll] = -1000;
  if(c->entries < P->lines) c->entries++;  // a fresh free slot for the ping-pong
}

static void _cache_drop_from(_dte_pipe_t *P, const int order)
{
  dt_dev_pixelpipe_cache_t *c = &P->pipe->cache;
  for(int k = DT_PIPECACHE_MIN; k < c->entries; k++)
    if(c->data[k] && c->ioporder[k] >= order && c->used[k] < -500) _cache_free_line(c, k);
}

/* after a zoom run: drop what is not planned, keep the rest (within the budget) */
static void _cache_policy(_dte_pipe_t *P)
{
  if(!P->budget || !P->pipe) return;
  dt_dev_pixelpipe_cache_t *c = &P->pipe->cache;
  c->entries = P->lines;
  size_t used = 0;
  for(int k = DT_PIPECACHE_MIN; k < P->lines; k++)
  {
    if(!c->data[k] || c->hash[k] == DT_INVALID_HASH || !_in_plan(P, c->ioporder[k]))
      _cache_free_line(c, k);
    else
    {
      used += c->size[k];
      c->used[k] = -1000;
    }
  }
}

/* before a zoom run: lines a flush or trim invalidated are freed by the pipe itself (checkmem),
   but entries must again be the valid lines + 2, or the run would hold all its outputs */
static void _cache_before_run(_dte_pipe_t *P)
{
  if(!P->budget || !P->pipe) return;
  dt_dev_pixelpipe_cache_t *c = &P->pipe->cache;
  c->entries = P->lines;
  int nk = 0;
  for(int k = 0; k < P->lines; k++)
  {
    const gboolean valid = k >= DT_PIPECACHE_MIN && c->data[k] && c->hash[k] != DT_INVALID_HASH;
    if(!valid)
    {
      _cache_free_line(c, k);
      continue;
    }
    const int d = DT_PIPECACHE_MIN + nk++;
    if(d != k)
    {
      c->data[d] = c->data[k];
      c->size[d] = c->size[k];
      c->dsc[d] = c->dsc[k];
      c->hash[d] = c->hash[k];
      c->ioporder[d] = c->ioporder[k];
      c->used[d] = c->used[k];
      c->data[k] = NULL;
      c->size[k] = 0;
      c->hash[k] = DT_INVALID_HASH;
    }
  }
  for(int k = DT_PIPECACHE_MIN + nk; k < P->lines; k++) c->used[k] = 64 + k;
  c->entries = MIN(P->lines, DT_PIPECACHE_MIN + nk + 2);
}

/* a zoom pipe's cache before freeing or flushing it: every allocated line visible again */
static void _cache_all_lines(_dte_pipe_t *P)
{
  if(P->pipe && P->budget) P->pipe->cache.entries = P->lines;
}

/* black canvas, then the w x h float sRGB result at (ox, oy) */
static void _blit(const dt_dev_pixelpipe_t *pipe, int w, int h, int out_w, int out_h, uint8_t *rgba, int stride)
{
  const int ox = MAX(0, (out_w - w) / 2), oy = MAX(0, (out_h - h) / 2);
  for(int y = 0; y < out_h; y++)
  {
    uint8_t *d = rgba + (size_t)y * stride;
    memset(d, 0, (size_t)out_w * 4);
    for(int x = 0; x < out_w; x++) d[4 * x + 3] = 255;
  }
  const float *src = (const float *)pipe->backbuf;
  const int cw = MIN(w, out_w), ch = MIN(h, out_h);
  DT_OMP_FOR()
  for(int y = 0; y < ch; y++)
    dt_display_to_8bit_pixels(src + (size_t)4 * w * y, rgba + (size_t)(y + oy) * stride + (size_t)ox * 4, cw, FALSE);
  /* the render can be a pixel or two short of the bitmap from rounding the scale: repeat the edge
     pixels instead of leaving a black line */
  if(out_w - cw > 0 && out_w - cw <= 3 && cw > 0)
    for(int y = oy; y < oy + ch; y++)
    {
      uint8_t *d = rgba + (size_t)y * stride;
      for(int x = 0; x < ox; x++) memcpy(d + 4 * x, d + 4 * ox, 4);
      for(int x = ox + cw; x < out_w; x++) memcpy(d + 4 * x, d + 4 * (ox + cw - 1), 4);
    }
  if(out_h - ch > 0 && out_h - ch <= 3 && ch > 0)
  {
    for(int y = 0; y < oy; y++) memcpy(rgba + (size_t)y * stride, rgba + (size_t)oy * stride, (size_t)out_w * 4);
    for(int y = oy + ch; y < out_h; y++)
      memcpy(rgba + (size_t)y * stride, rgba + (size_t)(oy + ch - 1) * stride, (size_t)out_w * 4);
  }
}

static int _render_zoom(dte_image *img, int out_w, int out_h, float zoom, float cx, float cy, uint8_t *rgba,
                        int stride, volatile int *cancel);
static int _render_fit(dte_image *img, int out_w, int out_h, uint8_t *rgba, int stride, volatile int *cancel)
{
  dt_mipmap_buffer_t buf;
  dt_mipmap_cache_get(&buf, img->imgid, DT_MIPMAP_F, DT_MIPMAP_BLOCKING, 'r');
  if(!buf.buf || !buf.width || !buf.height)
  {
    dt_mipmap_cache_release(&buf);
    return _fail(DTE_EDECODE, "cannot load the preview mip of image %d", img->imgid);
  }
  int r = _pipe_prepare(img, &img->prev, &buf, buf.iscale);
  if(!r)
  {
    dt_dev_pixelpipe_t *pipe = img->prev.pipe;
    /* the preview mip is small: after a crop (or a rotation's automatic crop) what is left of it
       can be smaller than the view. Never pad that with black: render the fit view from the
       real pixels with the zoom pipe instead. */
    if(pipe->processed_width > 0 && pipe->processed_height > 0
       && fmin((double)out_w / pipe->processed_width, (double)out_h / pipe->processed_height) > 1.02)
    {
      int fw = 0, fh = 0;
      dt_mipmap_cache_release(&buf);
      if(!_dte_get_dimensions(img, &fw, &fh) && fw > 0 && fh > 0)
      {
        const double z = fmin(1.0, fmin((double)out_w / fw, (double)out_h / fh));
        return _render_zoom(img, out_w, out_h, (float)z, 0.5f, 0.5f, rgba, stride, cancel);
      }
      return _fail(DTE_EPIPE, "cannot size the cropped image");
    }
    /* same size rule as dt_imageio_export_with_flags (no upscaling), so this matches the
       v1 export based preview */
    const double scale = fmin(1.0, fmin((double)out_w / pipe->processed_width,
                                        (double)out_h / pipe->processed_height));
    const int w = MAX(1, (int)floor(scale * pipe->processed_width));
    const int h = MAX(1, (int)floor(scale * pipe->processed_height));
    r = _pipe_run(img, &img->prev, 0, 0, w, h, scale, cancel);
    if(!r) _blit(pipe, w, h, out_w, out_h, rgba, stride);
  }
  dt_mipmap_cache_release(&buf);
  return r;
}

/* the half size binned mosaic that zoom <= 0.5 renders read (built from the decoded raw, which
   is then dropped: 30 MB instead of 120 MB for his 61 MP file) */
static int _ensure_half(dte_image *img)
{
  if(img->half_buf) return DTE_OK;
  const double t0 = _now_ms();
  const int rss0 = _rss_mb();
  img->half_buf = dt_mipmap_cache_scaled_input(img->imgid, 0.5f, &img->half_w, &img->half_h, &img->half_iscale);
  if(!img->half_buf) return _fail(DTE_EDECODE, "cannot build the half size input of image %d", img->imgid);
  const int rss1 = _rss_mb();
  if(!img->full.pipe) dt_mipmap_cache_evict_at_size(img->imgid, DT_MIPMAP_FULL);
  dt_print(DT_DEBUG_PERF, "[dte] half size input %ux%u in %.0f ms (rss %d -> %d -> %d MB)", img->half_w,
           img->half_h, _now_ms() - t0, rss0, rss1, _rss_mb());
  return DTE_OK;
}

static int _render_zoom(dte_image *img, int out_w, int out_h, float zoom, float cx, float cy, uint8_t *rgba,
                        int stride, volatile int *cancel)
{
  /* zoom <= 0.5: the half size mosaic is enough resolution (pipe scale <= 1 on it), and the raw
     stage, including opposed highlights' full frame pass, runs on 15 MP instead of 61 MP.
     DTE_ZOOM_HALF=0 forces the full raw (tests). */
  const char *zh = g_getenv("DTE_ZOOM_HALF");
  const gboolean half = zoom <= 0.5f && !(zh && *zh == '0') && dt_image_is_raw(&img->dev->image_storage);
  _dte_pipe_t *P = half ? &img->half : &img->full;
  _dte_pipe_t *other = half ? &img->full : &img->half;
  /* one zoom pipe holds memory at a time */
  if(other->pipe)
  {
    _cache_all_lines(other);
    dt_dev_pixelpipe_cache_flush(other->pipe);
    dt_dev_pixelpipe_cache_checkmem(other->pipe, FALSE);
  }
  dt_mipmap_buffer_t buf = { 0 };
  int r = DTE_OK;
  if(half)
  {
    r = _ensure_half(img);
    if(r) return r;
    buf.buf = img->half_buf;
    buf.width = img->half_w;
    buf.height = img->half_h;
    buf.iscale = img->half_iscale;
    buf.size = DT_MIPMAP_NONE;  // not from the mipmap cache: release is a no-op
  }
  else
  {
    dt_mipmap_cache_get(&buf, img->imgid, DT_MIPMAP_FULL, DT_MIPMAP_BLOCKING, 'r');
    if(!buf.buf || !buf.width || !buf.height)
    {
      dt_mipmap_cache_release(&buf);
      return _fail(DTE_EDECODE, "cannot load image %d", img->imgid);
    }
    buf.iscale = 1.0f;
  }
  if(cancel && *cancel)
  {
    dt_mipmap_cache_release(&buf);
    return _fail(DTE_ECANCELED, "canceled");
  }
  r = _pipe_prepare(img, P, &buf, buf.iscale);
  if(!r)
  {
    dt_dev_pixelpipe_t *pipe = P->pipe;
    // zoom is relative to the full resolution; the half pipe's processed size is half of that
    const double scale = zoom * buf.iscale;
    const int sw = MAX(1, (int)floor(scale * pipe->processed_width));
    const int sh = MAX(1, (int)floor(scale * pipe->processed_height));
    const int w = MIN(out_w, sw), h = MIN(out_h, sh);
    int x = CLAMP((int)lround(cx * sw - w / 2.0), 0, sw - w);
    int y = CLAMP((int)lround(cy * sh - h / 2.0), 0, sh - h);
    /* at 1:1 the region starts on an even column and row: one starting on an odd column of a
       Bayer sensor does not show the same pixels as its neighbour (the picture changed slightly
       with every other pixel of panning). At most one pixel off the asked position. */
    if(scale >= 0.999)
    {
      x &= ~1;
      y &= ~1;
    }
    _cache_before_run(P);
    _cache_plan(P);
    _zoom_pipe = P;
    r = _pipe_run(img, P, x, y, w, h, scale, cancel);
    _zoom_pipe = NULL;
    if(!r) _blit(pipe, w, h, out_w, out_h, rgba, stride);
    _cache_policy(P);
  }
  dt_mipmap_cache_release(&buf);
  return r;
}

/* v1 path (one dt_imageio_export per call), kept for tests: DTE_RENDER_LEGACY=1 */
static int _render_legacy(dte_image *img, int out_w, int out_h, uint8_t *rgba, int stride)
{
  _dte_fmt_t dat;
  dt_imageio_export_input_mip = DT_MIPMAP_F;
  const int r = _render_mem(img, out_w, out_h, FALSE, FALSE, &dat, DT_COLORSPACE_SRGB);
  dt_imageio_export_input_mip = DT_MIPMAP_FULL;
  if(r) return r;
  for(int y = 0; y < out_h; y++) memset(rgba + (size_t)y * stride, 0, (size_t)out_w * 4);
  const int ox = MAX(0, (out_w - (int)dat.width) / 2), oy = MAX(0, (out_h - (int)dat.height) / 2);
  const int cw = MIN(out_w, (int)dat.width), ch = MIN(out_h, (int)dat.height);
  for(int y = 0; y < out_h; y++)
    for(int x = 0; x < out_w; x++) rgba[(size_t)y * stride + 4 * x + 3] = 255;
  for(int y = 0; y < ch; y++)
    memcpy(rgba + (size_t)(y + oy) * stride + (size_t)ox * 4, (uint8_t *)dat.buf + (size_t)y * dat.width * 4,
           (size_t)cw * 4);
  g_free(dat.buf);
  return DTE_OK;
}

static int _dte_render(dte_image *img, int out_w, int out_h, float zoom, float cx, float cy, uint8_t *rgba,
                       int stride, volatile int *cancel)
{
  if(!img || !rgba || out_w <= 0 || out_h <= 0 || stride < 4 * out_w)
    return _fail(DTE_EINVAL, "bad argument");
  if(cancel && *cancel) return _fail(DTE_ECANCELED, "canceled");
  const char *lg = g_getenv("DTE_RENDER_LEGACY");
  if(lg && *lg == '1' && zoom <= 0.0f) return _render_legacy(img, out_w, out_h, rgba, stride);
  int r = _ensure_dev(img);
  if(r) return r;
  r = zoom > 0.0f ? _render_zoom(img, out_w, out_h, zoom, CLAMP(cx, 0.0f, 1.0f), CLAMP(cy, 0.0f, 1.0f), rgba,
                                 stride, cancel)
                  : _render_fit(img, out_w, out_h, rgba, stride, cancel);
  _save_pipeline_cache();
  return r;
}

/* tests: DTE_EXPORT_MAX=N bounds v1 dte_export to N x N (darktable-cli --width/--height) */
static int _export_max(void)
{
  const char *e = g_getenv("DTE_EXPORT_MAX");
  return e && *e ? MAX(0, atoi(e)) : 0;
}

static int _export_pfm(dte_image *img, const char *out_path, int max, int hq)
{
  _dte_fmt_t dat;
  /* linear Rec2020 float straight from the end of the pipe (colorout to work profile) */
  const int r = _render_mem(img, max, max, TRUE, hq, &dat, DT_COLORSPACE_LIN_REC2020);
  if(r) return r;
  FILE *f = g_fopen(out_path, "wb");
  if(!f)
  {
    g_free(dat.buf);
    return _fail(DTE_EIO, "cannot write %s", out_path);
  }
  fprintf(f, "PF\n%u %u\n-1.0\n", dat.width, dat.height);
  const float *px = dat.buf;
  for(int y = (int)dat.height - 1; y >= 0; y--)
    for(uint32_t x = 0; x < dat.width; x++) fwrite(px + ((size_t)y * dat.width + x) * 4, sizeof(float), 3, f);
  fclose(f);
  g_free(dat.buf);
  return DTE_OK;
}

static int _dte_export2(dte_image *img, const char *out_path, int format, int quality, int max_long_edge, int hq)
{
  if(!img || !out_path || max_long_edge < 0) return _fail(DTE_EINVAL, "bad argument");
  /* full size and hq exports process the image at full resolution (tiled, patch 0016): the fit
     view's cached module outputs go too (the next fit render recomputes them from the preview mip) */
  if(max_long_edge == 0 || hq) _pipe_free(&img->prev);
  /* the export needs the memory more than the zoom view does: drop the full pipe's cache */
  _dte_pipe_t *zp[2] = { &img->full, &img->half };
  for(int i = 0; i < 2; i++)
    if(zp[i]->pipe)
    {
      _cache_all_lines(zp[i]);
      dt_dev_pixelpipe_cache_flush(zp[i]->pipe);
      dt_dev_pixelpipe_cache_checkmem(zp[i]->pipe, FALSE);
    }
  g_atomic_int_set(&_exp_done, 0);
  g_atomic_int_set(&_exp_total, 0);
  g_atomic_int_set(&_exp_cancel, 0);
  g_atomic_int_set(&_exp_state, 1);
  g_atomic_int_set(&_exp_active, 1);
  _ntimes = 0;
  int r = DTE_OK;
  const double t0 = _now_ms();
  if(format == DTE_FORMAT_PFM32)
    r = _export_pfm(img, out_path, max_long_edge, hq);
  else
  {
    const char *name = format == DTE_FORMAT_JPEG ? "jpeg" : format == DTE_FORMAT_TIFF16 ? "tiff" : NULL;
    dt_imageio_module_format_t *fmt = name ? dt_imageio_get_format_by_name(name) : NULL;
    dt_imageio_module_data_t *fdata = NULL;
    if(!name)
      r = _fail(DTE_EINVAL, "unknown format %d", format);
    else if(!fmt)
      r = _fail(DTE_EINVAL, "format module '%s' not available", name);
    else
    {
      if(format == DTE_FORMAT_TIFF16)
      {
        dt_conf_set_int("plugins/imageio/format/tiff/bpp", 16);
        dt_conf_set_int("plugins/imageio/format/tiff/compress", 0);
      }
      else
        dt_conf_set_int("plugins/imageio/format/jpeg/quality", CLAMP(quality, 1, 100));
      fdata = fmt->get_params(fmt);
      if(!fdata) r = _fail(DTE_EINVAL, "format '%s' has no params", name);
    }
    if(!r)
    {
      /* hq 0 at half the image size or less: the pipe reads a half size mosaic (2x2
         superpixel binning, like darkroom's preview input) instead of the full one, which
         cuts the raw stage and demosaic memory by 4 (darktable patch 0011).
         DTE_EXPORT_HALF=0 turns it off (tests). */
      int fw = 0, fh = 0;
      dt_image_get_final_size(img->imgid, &fw, &fh);
      const char *he = g_getenv("DTE_EXPORT_HALF");
      const dt_image_t *ci = dt_image_cache_get(img->imgid, 'r');
      const gboolean raw = ci && dt_image_is_raw(ci);
      if(ci) dt_image_cache_read_release(ci);
      /* non-raw: the pipe downscales the full image directly (8 bit input: a quarter of the
         memory of the float half size copy, and one resample instead of two) */
      if(!hq && raw && max_long_edge > 0 && 2 * max_long_edge <= MAX(fw, fh) && !(he && *he == '0'))
        dt_imageio_export_input_scale = 0.5f;
      /* a square box: the long edge ends up at max_long_edge, whatever the orientation */
      fdata->max_width = fdata->max_height = max_long_edge;
      /* DT_COLORSPACE_NONE below: darktable's "image settings" export default, so colorout's profile
         and intent from the history apply and the format module embeds that ICC profile */
      fdata->style[0] = '\0';
      fdata->style_append = 1;
      _export_release(img->imgid);
      const gboolean failed = dt_imageio_export_with_flags(
          img->imgid, out_path, fmt, fdata, FALSE, FALSE, hq ? TRUE : FALSE, FALSE, FALSE, 1.0, FALSE, NULL,
          TRUE, FALSE, DT_COLORSPACE_NONE, NULL, DT_INTENT_LAST, NULL, NULL, 1, 1, NULL, -1);
      _export_reacquire();
      dt_imageio_export_input_scale = 0.0f;
      /* the export decoded the full image: give it back unless the zoom view holds it */
      if(!img->full.pipe) dt_mipmap_cache_evict_at_size(img->imgid, DT_MIPMAP_FULL);
      if(failed)
        r = g_atomic_int_get(&_exp_cancel) ? _fail(DTE_ECANCELED, "export canceled")
                                           : _fail(DTE_EPIPE, "export failed");
    }
    if(fdata) fmt->free_params(fmt, fdata);
  }
  _last_ms = _now_ms() - t0;
  _last_gpu = _gpu;
  /* one line per export for the log: how long it took, and how much of that it stood aside */
  fprintf(stderr, "[dte] export %s: %.0f s in all, %.0f s working, %.0f s waiting for other work (%d times), %d tiles\n",
          r ? "ended early" : "done", _last_ms / 1000.0, (_last_ms - _export_wait_ms) / 1000.0,
          _export_wait_ms / 1000.0, _export_yields, _export_tile_count);
  g_atomic_int_set(&_exp_active, 0);
  g_atomic_int_set(&_exp_state, r ? 3 : 2);
  if(!r) _save_pipeline_cache();
  return r;
}

/* v1 tests: DTE_HQ=0 downscales early in dte_export (default 1) */
static int _v1_hq(void)
{
  const char *e = g_getenv("DTE_HQ");
  return !(e && !strcmp(e, "0"));
}

double dte_render_progress(void)
{
  if(!g_atomic_int_get(&_rp_active)) return 1.0;
  const int total = g_atomic_int_get(&_rp_total);
  if(total == 0) return 0.0;
  return MIN(1.0, (double)g_atomic_int_get(&_rp_done) / total);
}

double dte_export_progress(void)
{
  switch(g_atomic_int_get(&_exp_state))
  {
    case 1:
    {
      /* steps: loading the raw, every module of the pipe, writing the file */
      /* tiled export (patch 0016): every tile runs the modules again */
      const int total = g_atomic_int_get(&_exp_total) * MAX(1, dt_imageio_export_tiles);
      if(total == 0) return 0.0;
      const int done = MIN(g_atomic_int_get(&_exp_done), total);
      return (1.0 + done) / (total + 2.0);
    }
    case 2:
      return 1.0;
    default:
      return 0.0;
  }
}

/* any thread: a cancel flag was just raised. Stop the render in flight between tiles and modules
   right away instead of at the next module start. */
void dte_cancel_poke(void)
{
  g_mutex_lock(&_run_mx);
  if(_run_pipe && _run_cancel && *_run_cancel) dt_dev_pixelpipe_set_shutdown(_run_pipe, DT_DEV_PIXELPIPE_STOP_NODES);
  g_mutex_unlock(&_run_mx);
}

/* "before" aligned with the edit: the next renders apply only the geometry modules' history */
static int _dte_set_before(dte_image *img, int on)
{
  if(!img) return _fail(DTE_EINVAL, "no image");
  on = on ? 1 : 0;
  if(img->before == on) return DTE_OK;
  img->before = on;
  if(img->dev) img->dev->synch_geometry_only = on;
  img->prev.need_synch = img->full.need_synch = img->half.need_synch = TRUE;
  g_strlcpy(img->log[img->log_n++ % 64], "*", 32);  // synch_all, not synch_top
  return DTE_OK;
}

static int _dte_history_break(dte_image *img)
{
  if(!img) return _fail(DTE_EINVAL, "no image");
  img->break_next = TRUE;
  return DTE_OK;
}

void dte_cancel_export(void)
{
  if(g_atomic_int_get(&_exp_active)) g_atomic_int_set(&_exp_cancel, 1);
}

/* ---- memory ------------------------------------------------------------------------------ */

static void _trim_now(int level)
{
  for(GList *l = _images; l; l = g_list_next(l))
  {
    dte_image *img = l->data;
    // an export in flight holds this image's decoded raw: waiting for it here would hold _lock
    // for the rest of the export
    if(_exporting_imgid && img->imgid == _exporting_imgid) continue;
    /* any level: the zoom view's cache (largest, cheapest to lose) */
    _dte_pipe_t *zp[2] = { &img->full, &img->half };
    for(int i = 0; i < 2; i++)
      if(zp[i]->pipe)
      {
        _cache_all_lines(zp[i]);
        dt_dev_pixelpipe_cache_flush(zp[i]->pipe);
        dt_dev_pixelpipe_cache_checkmem(zp[i]->pipe, FALSE);
      }
    /* UI hidden / background and the critical running levels: the whole full pipe and the
       decoded raw (DT_MIPMAP_FULL) go; the next zoom render (or history change) reloads it */
    if(level >= DTE_TRIM_UI_HIDDEN || level == DTE_TRIM_RUNNING_CRITICAL)
    {
      _pipe_free(&img->full);
      _pipe_free(&img->half);
      dt_mipmap_cache_evict_at_size(img->imgid, DT_MIPMAP_FULL);
    }
    /* complete: the preview pipe too (the next fit render recomputes from the cached mip) */
    if(level >= DTE_TRIM_COMPLETE)
    {
      _pipe_free(&img->prev);
      dt_free_align(img->half_buf);  // 30 MB; the next zoom <= 0.5 decodes the raw again
      img->half_buf = NULL;
    }
  }
  dt_print(DT_DEBUG_PERF | DT_DEBUG_MEMORY, "[dte] trim memory level %d", level);
}

void dte_trim_memory(int level)
{
  if(!_inited) return;
  if(g_rec_mutex_trylock(&_lock))
  {
    _trim_now(level);
    g_rec_mutex_unlock(&_lock);
  }
  else
  {
    // the engine thread is busy: it trims when the current call returns
    int old;
    do old = g_atomic_int_get(&_trim_pending);
    while(level > old && !g_atomic_int_compare_and_exchange(&_trim_pending, old, level));
  }
}

static char *_dte_last_pipe_stats_json(void)
{
  GString *s = g_string_new(NULL);
  g_string_append_printf(s, "{\"device\":\"%s\",\"total_ms\":%.1f,\"modules\":[", _last_gpu ? "gpu" : "cpu",
                         _last_ms);
  for(int k = 0; k < _ntimes; k++)
  {
    g_string_append_printf(s, "%s{\"op\":\"%s\",\"device\":\"%s\",\"ms\":%.1f", k ? "," : "", _times[k].op,
                           _last_gpu ? "gpu" : "cpu", _times[k].ms);
    if(_times[k].hwm_mb) g_string_append_printf(s, ",\"peak_rss_mb\":%d", _times[k].hwm_mb);
    g_string_append(s, "}");
  }
  g_string_append(s, "]}");
  return g_string_free(s, FALSE);
}

/* ---- public entry points: serialized on the engine lock ---------------------------------- */

#define LOCKED(type, call)  \
  {                         \
    _lock_heavy();          \
    type _r = call;         \
    _unlock_heavy();        \
    return _r;              \
  }

void dte_shutdown(void)
{
  _lock_heavy();
  _dte_shutdown();
  _unlock_heavy();
}
dte_image *dte_open(const char *raw_path) LOCKED(dte_image *, _dte_open(raw_path))
void dte_close(dte_image *img)
{
  _lock_heavy();
  _dte_close(img);
  _unlock_heavy();
}
int dte_load_xmp(dte_image *img, const char *xmp_path) LOCKED(int, _dte_load_xmp(img, xmp_path))
int dte_save_xmp(dte_image *img, const char *xmp_path) LOCKED(int, _dte_save_xmp(img, xmp_path))
int dte_get_dimensions(dte_image *img, int *width, int *height) LOCKED(int, _dte_get_dimensions(img, width, height))
int dte_set_params_json(dte_image *img, const char *op, const char *json)
    LOCKED(int, _dte_set_params_json(img, op, json))
int dte_set_enabled(dte_image *img, const char *op, int enabled) LOCKED(int, _dte_set_enabled(img, op, enabled))
char *dte_get_params_json(dte_image *img, const char *op) LOCKED(char *, _dte_get_params_json(img, op))
int dte_history_break(dte_image *img) LOCKED(int, _dte_history_break(img))
int dte_set_before(dte_image *img, int on) LOCKED(int, _dte_set_before(img, on))
char *dte_get_default_params_json(dte_image *img, const char *op) LOCKED(char *, _dte_get_default_params_json(img, op))
char *dte_get_history_json(dte_image *img) LOCKED(char *, _dte_get_history_json(img))
char *dte_module_schema_json(const char *op) LOCKED(char *, _dte_module_schema_json(op))
int dte_render(dte_image *img, int out_w, int out_h, float zoom, float cx, float cy, uint8_t *rgba, int stride,
               volatile int *cancel) LOCKED(int, _dte_render(img, out_w, out_h, zoom, cx, cy, rgba, stride, cancel))
int dte_export2(dte_image *img, const char *out_path, int format, int quality, int max_long_edge, int hq)
    LOCKED(int, _dte_export2(img, out_path, format, quality, max_long_edge, hq))
/* v1: full size, high quality (DTE_EXPORT_MAX still bounds it for tests) */
int dte_export(dte_image *img, const char *out_path, int format, int quality)
    LOCKED(int, _dte_export2(img, out_path, format, quality, _export_max(), _v1_hq()))
char *dte_last_pipe_stats_json(void) LOCKED(char *, _dte_last_pipe_stats_json())
int dte_init(const char *datadir, const char *configdir, const char *cachedir, int use_gpu)
    LOCKED(int, _dte_init(datadir, configdir, cachedir, use_gpu))

/* ---- history navigation ------------------------------------------------------------------ */

static int _history_count(const dt_imgid_t imgid)
{
  int n = 0;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db),
                              "SELECT COUNT(*) FROM main.history WHERE imgid = ?1", -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
  if(sqlite3_step(stmt) == SQLITE_ROW) n = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  return n;
}

static void _history_changed(dte_image *img)
{
  img->dirty = TRUE;
  g_strlcpy(img->log[img->log_n++ % 64], "*", 32);  // full resynch of every pipe
}

static int _dte_set_history_end(dte_image *img, int end)
{
  if(!img) return _fail(DTE_EINVAL, "no image");
  const int n = _history_count(img->imgid);
  if(end < 0 || end > n) return _fail(DTE_EINVAL, "history end %d outside 0..%d", end, n);
  if(!dt_image_set_history_end(img->imgid, end)) return _fail(DTE_EIO, "cannot set history end");
  _history_changed(img);
  return DTE_OK;
}

static int _dte_compress_history(dte_image *img)
{
  if(!img) return _fail(DTE_EINVAL, "no image");
  int end = 0;
  dt_image_get_history_end(img->imgid, &end);
  // like darkroom: a redo tail is dropped first, compress needs history_end at the top
  if(end < _history_count(img->imgid)) dt_history_truncate_on_image(img->imgid, end);
  const gboolean ok = dt_history_compress(img->imgid);
  _history_changed(img);
  return ok ? DTE_OK : _fail(DTE_EPIPE, "compress history failed");
}

int dte_set_history_end(dte_image *img, int end) LOCKED(int, _dte_set_history_end(img, end))
int dte_compress_history(dte_image *img) LOCKED(int, _dte_compress_history(img))

/* ---- library images by id (LIBRARY_API.md) ----------------------------------------------- */

static dte_image *_dte_open_id(const int imgid)
{
  if(!_inited)
  {
    _fail(DTE_ENOINIT, "dte_init not called");
    return NULL;
  }
  int n = 0;
  sqlite3_stmt *stmt;
  DT_DEBUG_SQLITE3_PREPARE_V2(dt_database_get(darktable.db), "SELECT COUNT(*) FROM main.images WHERE id = ?1",
                              -1, &stmt, NULL);
  DT_DEBUG_SQLITE3_BIND_INT(stmt, 1, imgid);
  if(sqlite3_step(stmt) == SQLITE_ROW) n = sqlite3_column_int(stmt, 0);
  sqlite3_finalize(stmt);
  if(n != 1)
  {
    _fail(DTE_EINVAL, "no image %d in the library", imgid);
    return NULL;
  }
  char path[PATH_MAX] = { 0 };
  gboolean from_cache = FALSE;
  dt_image_full_path(imgid, path, sizeof(path), &from_cache);
  if(!*path || !g_file_test(path, G_FILE_TEST_IS_REGULAR))
  {
    _fail(DTE_EIO, "file of image %d is missing: %s", imgid, path);
    return NULL;
  }
  return _new_image(imgid, g_strdup(path));
}

dte_image *dte_open_id(int imgid) LOCKED(dte_image *, _dte_open_id(imgid))

/* for dte_ext.c: is library image imgid open in a handle (call under the engine lock) */
int dte_imgid_is_open(int imgid)
{
  for(GList *l = _images; l; l = g_list_next(l))
    if(((dte_image *)l->data)->imgid == imgid) return 1;
  return 0;
}

/* for dte_ext.c: the library history of imgid changed (paste, discard, style): every open handle
   on it re-reads it on its next render (engine lock held) */
void dte_imgid_history_changed(int imgid)
{
  for(GList *l = _images; l; l = g_list_next(l))
  {
    dte_image *img = l->data;
    if(img->imgid == imgid) _history_changed(img);
  }
}

/* ---- hooks for dte_ext.c (modules agent, STATUS_MODULES.md R2) ---------------------------- */
int dte_image_id(dte_image *img) { return img ? img->imgid : -1; }
/* the library history changed behind dte's back: the next render re-reads it (synch_all) */
void dte_image_history_changed(dte_image *img)
{
  if(img) _history_changed(img);
}
void dte_set_last_error(int code, const char *msg) { _fail(code, "%s", msg ? msg : ""); }
void dte_engine_lock(void) { _lock_heavy(); }
void dte_engine_unlock(void) { _unlock_heavy(); }
/* the short library calls that may run while an export's pipeline does (dte_ext.c) */
void dte_engine_lock_light(void) { _lock_engine(); }
void dte_engine_unlock_light(void) { _unlock_engine(); }
