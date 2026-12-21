/*
 * dtjni: JNI glue for RealEngine.kt over the darktable engine API (dte.h).
 *
 * The engine library is dlopen()ed at runtime (see CMakeLists.txt for why).
 * Threading follows dte.h: every call below except nativeCancel must come from
 * the single engine thread that RealEngine owns. nativeCancel only writes a
 * cancel flag, which dte.h allows from any thread.
 */
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>
#include <pthread.h>

#include "dte.h"

/* crash.c */
void dtjni_crash_retake(void);

#define TAG "dtjni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* ---- resolved entry points ---------------------------------------------------------------- */

static struct
{
  void *lib;
  char libname[64];
  int (*init)(const char *, const char *, const char *, int);
  int (*gpu_active)(void);
  const char *(*gpu_name)(void);
  void (*shutdown)(void);
  const char *(*last_error)(void);
  void (*free_)(void *);
  dte_image *(*open)(const char *);
  int (*load_xmp)(dte_image *, const char *);
  int (*save_xmp)(dte_image *, const char *);
  int (*get_dimensions)(dte_image *, int *, int *);
  void (*close)(dte_image *);
  int (*set_params_json)(dte_image *, const char *, const char *);
  char *(*get_params_json)(dte_image *, const char *);
  int (*set_enabled)(dte_image *, const char *, int);
  char *(*get_history_json)(dte_image *);
  char *(*module_schema_json)(const char *);
  int (*render)(dte_image *, int, int, float, float, float, uint8_t *, int, volatile int *);
  int (*export_)(dte_image *, const char *, int, int);
  char *(*last_pipe_stats_json)(void);
  /* optional, not in dte.h v1: switch the GPU path at runtime */
  int (*set_gpu)(int);
  /* optional, dte api v2 (DTE_V2.md); NULL with a v1 engine */
  int (*export2)(dte_image *, const char *, int, int, int, int);
  double (*export_progress)(void);
  void (*cancel_export)(void);
  void (*trim_memory)(int);
  double (*render_progress)(void);
  /* optional, dte_ext.h (modules agent): module info, presets, styles, film list */
  char *(*module_info_json)(const char *);
  char *(*module_presets_json)(dte_image *, const char *);
  char *(*default_params_json)(dte_image *, const char *);
  void (*cancel_poke)(void);
  int (*history_break)(dte_image *);
  int (*set_before)(dte_image *, int);
  int (*apply_preset)(dte_image *, const char *, const char *);
  int (*apply_style_file)(dte_image *, const char *, char **);
  int (*save_style_file)(dte_image *, const char *, const char *);
  char *(*list_film_profiles_json)(void);
  /* optional: darktable-backed undo/redo/history */
  int (*set_history_end)(dte_image *, int);
  int (*compress_history)(dte_image *);
} E;

static char g_load_error[1024];

/* the loaded engine library (NULL before nativeLoad), for dtjni_lib.c's optional lookups */
void *dtjni_engine_handle(void);
void *dtjni_engine_handle(void) { return E.lib; }

#define CANCEL_SLOTS 16
static volatile int g_cancel[CANCEL_SLOTS];

static int resolve_all(void)
{
#define REQ(field, sym)                                                                         \
  do {                                                                                          \
    *(void **)(&E.field) = dlsym(E.lib, sym);                                                  \
    if(!E.field) { snprintf(g_load_error, sizeof(g_load_error), "%s: missing symbol %s", E.libname, sym); return 0; } \
  } while(0)
  REQ(init, "dte_init");
  REQ(gpu_active, "dte_gpu_active");
  REQ(gpu_name, "dte_gpu_name");
  REQ(shutdown, "dte_shutdown");
  REQ(last_error, "dte_last_error");
  REQ(free_, "dte_free");
  REQ(open, "dte_open");
  REQ(load_xmp, "dte_load_xmp");
  REQ(save_xmp, "dte_save_xmp");
  REQ(get_dimensions, "dte_get_dimensions");
  REQ(close, "dte_close");
  REQ(set_params_json, "dte_set_params_json");
  REQ(get_params_json, "dte_get_params_json");
  REQ(set_enabled, "dte_set_enabled");
  REQ(get_history_json, "dte_get_history_json");
  REQ(module_schema_json, "dte_module_schema_json");
  REQ(render, "dte_render");
  REQ(export_, "dte_export");
  REQ(last_pipe_stats_json, "dte_last_pipe_stats_json");
#undef REQ
  *(void **)(&E.set_gpu) = dlsym(E.lib, "dte_set_gpu");
  *(void **)(&E.export2) = dlsym(E.lib, "dte_export2");
  *(void **)(&E.export_progress) = dlsym(E.lib, "dte_export_progress");
  *(void **)(&E.cancel_export) = dlsym(E.lib, "dte_cancel_export");
  *(void **)(&E.trim_memory) = dlsym(E.lib, "dte_trim_memory");
  *(void **)(&E.render_progress) = dlsym(E.lib, "dte_render_progress");
  *(void **)(&E.module_info_json) = dlsym(E.lib, "dte_module_info_json");
  *(void **)(&E.module_presets_json) = dlsym(E.lib, "dte_module_presets_json");
  *(void **)(&E.default_params_json) = dlsym(E.lib, "dte_get_default_params_json");
  *(void **)(&E.cancel_poke) = dlsym(E.lib, "dte_cancel_poke");
  *(void **)(&E.history_break) = dlsym(E.lib, "dte_history_break");
  *(void **)(&E.set_before) = dlsym(E.lib, "dte_set_before");
  *(void **)(&E.apply_preset) = dlsym(E.lib, "dte_apply_preset");
  *(void **)(&E.apply_style_file) = dlsym(E.lib, "dte_apply_style_file");
  *(void **)(&E.save_style_file) = dlsym(E.lib, "dte_save_style_file");
  *(void **)(&E.list_film_profiles_json) = dlsym(E.lib, "dte_list_film_profiles_json");
  *(void **)(&E.set_history_end) = dlsym(E.lib, "dte_set_history_end");
  *(void **)(&E.compress_history) = dlsym(E.lib, "dte_compress_history");
  return 1;
}

static jstring jstr(JNIEnv *env, const char *s) { return (*env)->NewStringUTF(env, s ? s : ""); }

/* take ownership of a dte string, convert, free */
static jstring take(JNIEnv *env, char *s)
{
  if(!s) return NULL;
  jstring r = (*env)->NewStringUTF(env, s);
  E.free_(s);
  return r;
}

#define JN(name) Java_com_vitromedialab_dtdarkroom_engine_NativeBridge_##name

/* ---- stdout/stderr -> logcat ----------------------------------------------------------------
   darktable reports through dt_print / fprintf(stderr); Android discards both. */
static int g_stdio_pipe[2] = { -1, -1 };

/* Also keep a copy in $DTE_LOG_FILE so the diagnostics screen can show it without adb.
   Rotated to <file>.1 past 4 MB. */
static FILE *g_logf = NULL;
static long g_logsz = 0;

static void logfile_line(const char *line)
{
  const char *path = getenv("DTE_LOG_FILE");
  if(!path || !*path) return;
  if(!g_logf)
  {
    g_logf = fopen(path, "a");
    if(!g_logf) return;
    fseek(g_logf, 0, SEEK_END);
    g_logsz = ftell(g_logf);
  }
  const int n = fprintf(g_logf, "%s\n", line);
  if(n > 0) g_logsz += n;
  fflush(g_logf);
  if(g_logsz > (4L << 20))
  {
    fclose(g_logf);
    g_logf = NULL;
    char old[1024];
    snprintf(old, sizeof(old), "%s.1", path);
    rename(path, old);
  }
}

static void *stdio_reader(void *arg)
{
  char buf[2048];
  size_t used = 0;
  for(;;)
  {
    const ssize_t n = read(g_stdio_pipe[0], buf + used, sizeof(buf) - 1 - used);
    if(n <= 0) break;
    used += (size_t)n;
    buf[used] = 0;
    char *start = buf, *nl;
    while((nl = strchr(start, '\n')))
    {
      *nl = 0;
      __android_log_write(ANDROID_LOG_INFO, "darktable", start);
      logfile_line(start);
      start = nl + 1;
    }
    used = strlen(start);
    if(used == sizeof(buf) - 1) { __android_log_write(ANDROID_LOG_INFO, "darktable", start); used = 0; }
    else memmove(buf, start, used);
  }
  return NULL;
}

JNIEXPORT void JNICALL JN(nativeRedirectStdio)(JNIEnv *env, jclass cls)
{
  if(g_stdio_pipe[0] >= 0) return;
  if(pipe(g_stdio_pipe) != 0) return;
  setvbuf(stdout, NULL, _IOLBF, 0);
  setvbuf(stderr, NULL, _IONBF, 0);
  dup2(g_stdio_pipe[1], STDOUT_FILENO);
  dup2(g_stdio_pipe[1], STDERR_FILENO);
  pthread_t t;
  if(pthread_create(&t, NULL, stdio_reader, NULL) == 0) pthread_detach(t);
}

/* Try each candidate library (sonames, searched in the app's native lib dir).
   Returns "" on success or the accumulated dlerror text. */
JNIEXPORT jstring JNICALL JN(nativeLoad)(JNIEnv *env, jclass cls, jobjectArray candidates)
{
  if(E.lib) return jstr(env, "");
  g_load_error[0] = 0;
  const jsize n = (*env)->GetArrayLength(env, candidates);
  for(jsize i = 0; i < n; i++)
  {
    jstring js = (jstring)(*env)->GetObjectArrayElement(env, candidates, i);
    const char *name = (*env)->GetStringUTFChars(env, js, NULL);
    void *h = dlopen(name, RTLD_NOW | RTLD_GLOBAL);
    if(h && dlsym(h, "dte_init"))
    {
      E.lib = h;
      snprintf(E.libname, sizeof(E.libname), "%s", name);
      (*env)->ReleaseStringUTFChars(env, js, name);
      if(!resolve_all()) { dlclose(h); memset(&E, 0, sizeof(E)); break; }
      LOGI("engine loaded from %s%s", E.libname, E.set_gpu ? " (dte_set_gpu available)" : "");
      return jstr(env, "");
    }
    const char *err = h ? "no dte_init symbol" : dlerror();
    size_t used = strlen(g_load_error);
    snprintf(g_load_error + used, sizeof(g_load_error) - used, "%s%s: %s", used ? "\n" : "", name,
             err ? err : "?");
    if(h) dlclose(h);
    (*env)->ReleaseStringUTFChars(env, js, name);
  }
  LOGE("engine not loaded: %s", g_load_error);
  return jstr(env, g_load_error[0] ? g_load_error : "no candidates");
}

JNIEXPORT jstring JNICALL JN(nativeLibName)(JNIEnv *env, jclass cls) { return jstr(env, E.libname); }
JNIEXPORT jboolean JNICALL JN(nativeHasSetGpu)(JNIEnv *env, jclass cls) { return E.set_gpu != NULL; }

JNIEXPORT jint JNICALL JN(nativeInit)(JNIEnv *env, jclass cls, jstring datadir, jstring configdir,
                                      jstring cachedir, jboolean useGpu)
{
  if(!E.lib) return DTE_ENOINIT;
  const char *d = (*env)->GetStringUTFChars(env, datadir, NULL);
  const char *c = (*env)->GetStringUTFChars(env, configdir, NULL);
  const char *k = (*env)->GetStringUTFChars(env, cachedir, NULL);
  const int r = E.init(d, c, k, useGpu ? 1 : 0);
  dtjni_crash_retake();   /* crash.c: dt_init installed darktable's own SIGSEGV handler */
  (*env)->ReleaseStringUTFChars(env, datadir, d);
  (*env)->ReleaseStringUTFChars(env, configdir, c);
  (*env)->ReleaseStringUTFChars(env, cachedir, k);
  return r;
}

JNIEXPORT jboolean JNICALL JN(nativeGpuActive)(JNIEnv *env, jclass cls) { return E.lib && E.gpu_active(); }
JNIEXPORT jstring JNICALL JN(nativeGpuName)(JNIEnv *env, jclass cls) { return jstr(env, E.lib ? E.gpu_name() : ""); }
JNIEXPORT jint JNICALL JN(nativeSetGpu)(JNIEnv *env, jclass cls, jboolean on)
{
  return E.set_gpu ? E.set_gpu(on ? 1 : 0) : DTE_EINVAL;
}
JNIEXPORT jstring JNICALL JN(nativeLastError)(JNIEnv *env, jclass cls) { return jstr(env, E.lib ? E.last_error() : g_load_error); }
JNIEXPORT void JNICALL JN(nativeShutdown)(JNIEnv *env, jclass cls) { if(E.lib) E.shutdown(); }

JNIEXPORT jlong JNICALL JN(nativeOpen)(JNIEnv *env, jclass cls, jstring path)
{
  if(!E.lib) return 0;
  const char *p = (*env)->GetStringUTFChars(env, path, NULL);
  dte_image *img = E.open(p);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return (jlong)(intptr_t)img;
}

JNIEXPORT void JNICALL JN(nativeClose)(JNIEnv *env, jclass cls, jlong img)
{
  if(E.lib && img) E.close((dte_image *)(intptr_t)img);
}

static int with_path(JNIEnv *env, jlong img, jstring path, int (*fn)(dte_image *, const char *))
{
  const char *p = (*env)->GetStringUTFChars(env, path, NULL);
  const int r = fn((dte_image *)(intptr_t)img, p);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return r;
}

JNIEXPORT jint JNICALL JN(nativeLoadXmp)(JNIEnv *env, jclass cls, jlong img, jstring path)
{
  return E.lib ? with_path(env, img, path, E.load_xmp) : DTE_ENOINIT;
}

JNIEXPORT jint JNICALL JN(nativeSaveXmp)(JNIEnv *env, jclass cls, jlong img, jstring path)
{
  return E.lib ? with_path(env, img, path, E.save_xmp) : DTE_ENOINIT;
}

JNIEXPORT jintArray JNICALL JN(nativeDimensions)(JNIEnv *env, jclass cls, jlong img)
{
  int wh[2] = { 0, 0 };
  if(!E.lib || E.get_dimensions((dte_image *)(intptr_t)img, &wh[0], &wh[1]) != DTE_OK) return NULL;
  jintArray a = (*env)->NewIntArray(env, 2);
  (*env)->SetIntArrayRegion(env, a, 0, 2, wh);
  return a;
}

JNIEXPORT jint JNICALL JN(nativeSetParamsJson)(JNIEnv *env, jclass cls, jlong img, jstring op, jstring json)
{
  if(!E.lib) return DTE_ENOINIT;
  const char *o = (*env)->GetStringUTFChars(env, op, NULL);
  const char *j = (*env)->GetStringUTFChars(env, json, NULL);
  const int r = E.set_params_json((dte_image *)(intptr_t)img, o, j);
  (*env)->ReleaseStringUTFChars(env, op, o);
  (*env)->ReleaseStringUTFChars(env, json, j);
  return r;
}

JNIEXPORT jstring JNICALL JN(nativeGetParamsJson)(JNIEnv *env, jclass cls, jlong img, jstring op)
{
  if(!E.lib) return NULL;
  const char *o = (*env)->GetStringUTFChars(env, op, NULL);
  char *s = E.get_params_json((dte_image *)(intptr_t)img, o);
  (*env)->ReleaseStringUTFChars(env, op, o);
  return take(env, s);
}

JNIEXPORT jint JNICALL JN(nativeSetEnabled)(JNIEnv *env, jclass cls, jlong img, jstring op, jboolean on)
{
  if(!E.lib) return DTE_ENOINIT;
  const char *o = (*env)->GetStringUTFChars(env, op, NULL);
  const int r = E.set_enabled((dte_image *)(intptr_t)img, o, on ? 1 : 0);
  (*env)->ReleaseStringUTFChars(env, op, o);
  return r;
}

JNIEXPORT jstring JNICALL JN(nativeHistoryJson)(JNIEnv *env, jclass cls, jlong img)
{
  return E.lib ? take(env, E.get_history_json((dte_image *)(intptr_t)img)) : NULL;
}

JNIEXPORT jstring JNICALL JN(nativeSchemaJson)(JNIEnv *env, jclass cls, jstring op)
{
  if(!E.lib) return NULL;
  const char *o = (*env)->GetStringUTFChars(env, op, NULL);
  char *s = E.module_schema_json(o);
  (*env)->ReleaseStringUTFChars(env, op, o);
  return take(env, s);
}

JNIEXPORT jstring JNICALL JN(nativePipeStatsJson)(JNIEnv *env, jclass cls)
{
  return E.lib ? take(env, E.last_pipe_stats_json()) : NULL;
}

/* Render straight into a locked ARGB_8888 Bitmap. Android's ARGB_8888 is laid out
   as R,G,B,A bytes in memory, which is exactly dte_render's RGBA8, so no copy. */
JNIEXPORT jint JNICALL JN(nativeRender)(JNIEnv *env, jclass cls, jlong img, jobject bitmap, jfloat zoom,
                                        jfloat cx, jfloat cy, jint slot)
{
  if(!E.lib) return DTE_ENOINIT;
  AndroidBitmapInfo info;
  if(AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS
     || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
    return DTE_EINVAL;
  void *px = NULL;
  if(AndroidBitmap_lockPixels(env, bitmap, &px) != ANDROID_BITMAP_RESULT_SUCCESS || !px) return DTE_ENOMEM;
  volatile int *cancel = &g_cancel[(unsigned)slot % CANCEL_SLOTS];
  *cancel = 0;
  const int r = E.render((dte_image *)(intptr_t)img, (int)info.width, (int)info.height, zoom, cx, cy,
                         (uint8_t *)px, (int)info.stride, cancel);
  AndroidBitmap_unlockPixels(env, bitmap);
  return r;
}

/* Any thread. */
JNIEXPORT void JNICALL JN(nativeCancel)(JNIEnv *env, jclass cls, jint slot)
{
  g_cancel[(unsigned)slot % CANCEL_SLOTS] = 1;
  if(E.lib && E.cancel_poke) E.cancel_poke();   /* stop the render in flight as early as darktable can */
}

JNIEXPORT jint JNICALL JN(nativeExport)(JNIEnv *env, jclass cls, jlong img, jstring path, jint format, jint quality)
{
  if(!E.lib) return DTE_ENOINIT;
  const char *p = (*env)->GetStringUTFChars(env, path, NULL);
  const int r = E.export_((dte_image *)(intptr_t)img, p, format, quality);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return r;
}

/* Vulkan capability report (vkdiag.c), JSON. Independent of the engine library. */
char *dtjni_vulkan_report_json(void);

/* ---- dte api v2, all optional ------------------------------------------------------------- */

/* bit 0 export2, 1 export_progress, 2 cancel_export, 3 trim_memory, 4 set_gpu, 5 render_progress */
JNIEXPORT jint JNICALL JN(nativeCaps)(JNIEnv *env, jclass cls)
{
  if(!E.lib) return 0;
  return (E.export2 ? 1 : 0) | (E.export_progress ? 2 : 0) | (E.cancel_export ? 4 : 0)
         | (E.trim_memory ? 8 : 0) | (E.set_gpu ? 16 : 0) | (E.render_progress ? 32 : 0)
         | (E.module_info_json ? 64 : 0) | (E.module_presets_json && E.apply_preset ? 128 : 0)
         | (E.apply_style_file && E.save_style_file ? 256 : 0) | (E.list_film_profiles_json ? 512 : 0)
         | (E.set_history_end && E.compress_history ? 1024 : 0);
}

/* dte_export2 when present, else dte_export (full size, size args ignored) */
JNIEXPORT jint JNICALL JN(nativeExport2)(JNIEnv *env, jclass cls, jlong img, jstring path, jint format,
                                         jint quality, jint maxLongEdge, jboolean hq)
{
  if(!E.lib) return DTE_ENOINIT;
  const char *p = (*env)->GetStringUTFChars(env, path, NULL);
  const int r = E.export2 ? E.export2((dte_image *)(intptr_t)img, p, format, quality, maxLongEdge, hq ? 1 : 0)
                          : E.export_((dte_image *)(intptr_t)img, p, format, quality);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return r;
}

/* any thread; -1 when the engine has no progress report */
JNIEXPORT jdouble JNICALL JN(nativeExportProgress)(JNIEnv *env, jclass cls)
{
  return E.lib && E.export_progress ? E.export_progress() : -1.0;
}

/* ---- dte_ext.h (engine thread) ---- */
static jstring ustr(JNIEnv *env, jstring s, const char **out) { *out = (*env)->GetStringUTFChars(env, s, NULL); return s; }

JNIEXPORT jstring JNICALL JN(nativeModuleInfoJson)(JNIEnv *env, jclass cls, jstring op)
{
  if(!E.lib || !E.module_info_json) return NULL;
  const char *o; ustr(env, op, &o);
  char *r = E.module_info_json(o);
  (*env)->ReleaseStringUTFChars(env, op, o);
  return take(env, r);
}

JNIEXPORT jstring JNICALL JN(nativeModulePresetsJson)(JNIEnv *env, jclass cls, jlong img, jstring op)
{
  if(!E.lib || !E.module_presets_json) return NULL;
  const char *o; ustr(env, op, &o);
  char *r = E.module_presets_json((dte_image *)(intptr_t)img, o);
  (*env)->ReleaseStringUTFChars(env, op, o);
  return take(env, r);
}

JNIEXPORT jstring JNICALL JN(nativeGetDefaultParamsJson)(JNIEnv *env, jclass cls, jlong img, jstring op)
{
  if(!E.lib || !E.default_params_json) return NULL;
  const char *o; ustr(env, op, &o);
  char *r = E.default_params_json((dte_image *)(intptr_t)img, o);
  (*env)->ReleaseStringUTFChars(env, op, o);
  return take(env, r);
}

JNIEXPORT jint JNICALL JN(nativeHistoryBreak)(JNIEnv *env, jclass cls, jlong img)
{
  return E.lib && E.history_break ? E.history_break((dte_image *)(intptr_t)img) : DTE_EINVAL;
}

/* DTE_EINVAL when the engine has no aligned before view (the caller falls back to history item 0) */
JNIEXPORT jint JNICALL JN(nativeSetBefore)(JNIEnv *env, jclass cls, jlong img, jboolean on)
{
  return E.lib && E.set_before ? E.set_before((dte_image *)(intptr_t)img, on ? 1 : 0) : DTE_EINVAL;
}

JNIEXPORT jint JNICALL JN(nativeApplyPreset)(JNIEnv *env, jclass cls, jlong img, jstring op, jstring name)
{
  if(!E.lib || !E.apply_preset) return DTE_EINVAL;
  const char *o, *n; ustr(env, op, &o); ustr(env, name, &n);
  const int r = E.apply_preset((dte_image *)(intptr_t)img, o, n);
  (*env)->ReleaseStringUTFChars(env, op, o);
  (*env)->ReleaseStringUTFChars(env, name, n);
  return r;
}

/* style name on success, NULL on failure (dte_last_error) */
JNIEXPORT jstring JNICALL JN(nativeApplyStyleFile)(JNIEnv *env, jclass cls, jlong img, jstring path)
{
  if(!E.lib || !E.apply_style_file) return NULL;
  const char *p; ustr(env, path, &p);
  char *name = NULL;
  const int r = E.apply_style_file((dte_image *)(intptr_t)img, p, &name);
  (*env)->ReleaseStringUTFChars(env, path, p);
  if(r != DTE_OK) { if(name) E.free_(name); return NULL; }
  return name ? take(env, name) : jstr(env, "");
}

JNIEXPORT jint JNICALL JN(nativeSaveStyleFile)(JNIEnv *env, jclass cls, jlong img, jstring path, jstring name)
{
  if(!E.lib || !E.save_style_file) return DTE_EINVAL;
  const char *p, *n; ustr(env, path, &p); ustr(env, name, &n);
  const int r = E.save_style_file((dte_image *)(intptr_t)img, p, n);
  (*env)->ReleaseStringUTFChars(env, path, p);
  (*env)->ReleaseStringUTFChars(env, name, n);
  return r;
}

JNIEXPORT jstring JNICALL JN(nativeListFilmProfilesJson)(JNIEnv *env, jclass cls)
{
  if(!E.lib || !E.list_film_profiles_json) return NULL;
  return take(env, E.list_film_profiles_json());
}

JNIEXPORT jint JNICALL JN(nativeSetHistoryEnd)(JNIEnv *env, jclass cls, jlong img, jint end)
{
  return E.lib && E.set_history_end ? E.set_history_end((dte_image *)(intptr_t)img, end) : DTE_EINVAL;
}

JNIEXPORT jint JNICALL JN(nativeCompressHistory)(JNIEnv *env, jclass cls, jlong img)
{
  return E.lib && E.compress_history ? E.compress_history((dte_image *)(intptr_t)img) : DTE_EINVAL;
}

/* any thread; -1 without dte_render_progress */
JNIEXPORT jdouble JNICALL JN(nativeRenderProgress)(JNIEnv *env, jclass cls)
{
  return E.lib && E.render_progress ? E.render_progress() : -1.0;
}

JNIEXPORT void JNICALL JN(nativeCancelExport)(JNIEnv *env, jclass cls)
{
  if(E.lib && E.cancel_export) E.cancel_export();
}

JNIEXPORT void JNICALL JN(nativeTrimMemory)(JNIEnv *env, jclass cls, jint level)
{
  if(E.lib && E.trim_memory) E.trim_memory(level);
}

JNIEXPORT jstring JNICALL JN(nativeVulkanReport)(JNIEnv *env, jclass cls)
{
  char *s = dtjni_vulkan_report_json();
  jstring r = jstr(env, s);
  free(s);
  return r;
}
