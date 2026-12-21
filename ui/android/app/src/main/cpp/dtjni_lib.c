/*
 * dtjni_lib: JNI glue for the library API (engine/LIBRARY_API.md, dte_ext.h), used by
 * engine/LibraryNative.kt.
 *
 * Every entry point is optional. They are looked up with dlsym in the engine library that
 * dtjni.c loaded, on the first nativeLibCaps() call after the engine is up. A missing one
 * leaves its CAP bit clear and its JNI function returns DTE_EINVAL / NULL / 0, so the app
 * degrades while the engine side is still being written.
 *
 * Threading: the dte library functions take the engine lock themselves (LIBRARY_API.md).
 * The Kotlin side calls them from its library thread and its thumbnail thread.
 */
#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "dte.h"

/* dtjni.c: the engine library handle, NULL before nativeLoad */
void *dtjni_engine_handle(void);

typedef void (*dtl_progress_fn)(int done, int total, void *user);

static struct
{
  int resolved;
  void (*free_)(void *);
  const char *(*last_error)(void);
  int (*import)(const char *);
  int (*import_folder)(const char *, dtl_progress_fn, void *);
  char *(*film_rolls_json)(void);
  char *(*images_json)(int);
  char *(*image_json)(int);
  int (*remove_film_roll)(int);
  dte_image *(*open_id)(int);
  int (*image_id)(dte_image *);
  int (*set_rating)(int, int);
  int (*set_rejected)(int, int);
  int (*duplicate)(int, int);
  int (*remove_image)(int);
  int (*write_sidecar)(int);
  int (*paste_history)(int, const int *, int, int, const char *);
  int (*discard_history)(const int *, int);
  int (*apply_style)(const char *, const int *, int, int);
  int (*thumbnail)(int, int, const char *);
} L;

static pthread_mutex_t g_resolve_lock = PTHREAD_MUTEX_INITIALIZER;

static int resolve(void)
{
  if(L.resolved) return 1;
  pthread_mutex_lock(&g_resolve_lock);
  void *h = dtjni_engine_handle();
  if(h && !L.resolved)
  {
#define SYM(field, name) *(void **)(&L.field) = dlsym(h, name)
    SYM(free_, "dte_free");
    SYM(last_error, "dte_last_error");
    SYM(import, "dte_lib_import");
    SYM(import_folder, "dte_lib_import_folder");
    SYM(film_rolls_json, "dte_lib_film_rolls_json");
    SYM(images_json, "dte_lib_images_json");
    SYM(image_json, "dte_lib_image_json");
    SYM(remove_film_roll, "dte_lib_remove_film_roll");
    SYM(open_id, "dte_open_id");
    SYM(image_id, "dte_image_id");
    SYM(set_rating, "dte_lib_set_rating");
    SYM(set_rejected, "dte_lib_set_rejected");
    SYM(duplicate, "dte_lib_duplicate");
    SYM(remove_image, "dte_lib_remove_image");
    SYM(write_sidecar, "dte_lib_write_sidecar");
    SYM(paste_history, "dte_lib_paste_history");
    SYM(discard_history, "dte_lib_discard_history");
    SYM(apply_style, "dte_lib_apply_style");
    SYM(thumbnail, "dte_lib_thumbnail");
#undef SYM
    L.resolved = 1;
  }
  pthread_mutex_unlock(&g_resolve_lock);
  return L.resolved;
}

#define JL(name) Java_com_vitromedialab_dtdarkroom_engine_LibraryNative_##name

static jstring take(JNIEnv *env, char *s)
{
  if(!s) return NULL;
  jstring r = (*env)->NewStringUTF(env, s);
  if(L.free_) L.free_(s);
  return r;
}

/* bit i set when symbol i (LibraryNative.CAP_*) was found */
JNIEXPORT jint JNICALL JL(nativeLibCaps)(JNIEnv *env, jclass cls)
{
  if(!resolve()) return 0;
  const void *syms[] = { (void *)L.import, (void *)L.import_folder, (void *)L.film_rolls_json,
                         (void *)L.images_json, (void *)L.image_json, (void *)L.remove_film_roll,
                         (void *)L.open_id, (void *)L.image_id, (void *)L.set_rating,
                         (void *)L.set_rejected, (void *)L.duplicate, (void *)L.remove_image,
                         (void *)L.paste_history, (void *)L.discard_history, (void *)L.apply_style,
                         (void *)L.thumbnail };
  jint caps = 0;
  for(unsigned i = 0; i < sizeof(syms) / sizeof(syms[0]); i++)
    if(syms[i]) caps |= (jint)(1u << i);
  return L.free_ ? caps : 0;
}

JNIEXPORT jstring JNICALL JL(nativeLastError)(JNIEnv *env, jclass cls)
{
  const char *e = resolve() && L.last_error ? L.last_error() : NULL;
  return (*env)->NewStringUTF(env, e ? e : "");
}

JNIEXPORT jint JNICALL JL(nativeImport)(JNIEnv *env, jclass cls, jstring path)
{
  if(!resolve() || !L.import) return DTE_EINVAL;
  const char *p = (*env)->GetStringUTFChars(env, path, NULL);
  const int r = L.import(p);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return r;
}

/* progress goes back to an ImportProgress object; the engine may call it from any thread */
typedef struct
{
  JavaVM *vm;
  jobject cb;
  jmethodID mid;
} progress_ctx;

static void on_progress(int done, int total, void *user)
{
  progress_ctx *p = (progress_ctx *)user;
  if(!p || !p->cb || !p->mid) return;
  JNIEnv *env = NULL;
  int attached = 0;
  if((*p->vm)->GetEnv(p->vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
  {
    if((*p->vm)->AttachCurrentThread(p->vm, &env, NULL) != JNI_OK) return;
    attached = 1;
  }
  (*env)->CallVoidMethod(env, p->cb, p->mid, (jint)done, (jint)total);
  if((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  if(attached) (*p->vm)->DetachCurrentThread(p->vm);
}

JNIEXPORT jint JNICALL JL(nativeImportFolder)(JNIEnv *env, jclass cls, jstring folder, jobject progress)
{
  if(!resolve() || !L.import_folder) return DTE_EINVAL;
  progress_ctx ctx = { 0 };
  if(progress)
  {
    (*env)->GetJavaVM(env, &ctx.vm);
    ctx.cb = (*env)->NewGlobalRef(env, progress);
    jclass pc = (*env)->GetObjectClass(env, progress);
    ctx.mid = (*env)->GetMethodID(env, pc, "onProgress", "(II)V");
    (*env)->DeleteLocalRef(env, pc);
    if(!ctx.mid) (*env)->ExceptionClear(env);
  }
  const char *f = (*env)->GetStringUTFChars(env, folder, NULL);
  const int r = L.import_folder(f, ctx.cb && ctx.mid ? on_progress : NULL, &ctx);
  (*env)->ReleaseStringUTFChars(env, folder, f);
  if(ctx.cb) (*env)->DeleteGlobalRef(env, ctx.cb);
  return r;
}

JNIEXPORT jstring JNICALL JL(nativeFilmRollsJson)(JNIEnv *env, jclass cls)
{
  return resolve() && L.film_rolls_json ? take(env, L.film_rolls_json()) : NULL;
}

JNIEXPORT jstring JNICALL JL(nativeImagesJson)(JNIEnv *env, jclass cls, jint film)
{
  return resolve() && L.images_json ? take(env, L.images_json(film)) : NULL;
}

JNIEXPORT jstring JNICALL JL(nativeImageJson)(JNIEnv *env, jclass cls, jint imgid)
{
  return resolve() && L.image_json ? take(env, L.image_json(imgid)) : NULL;
}

JNIEXPORT jint JNICALL JL(nativeRemoveFilmRoll)(JNIEnv *env, jclass cls, jint film)
{
  return resolve() && L.remove_film_roll ? L.remove_film_roll(film) : DTE_EINVAL;
}

JNIEXPORT jlong JNICALL JL(nativeOpenId)(JNIEnv *env, jclass cls, jint imgid)
{
  return resolve() && L.open_id ? (jlong)(intptr_t)L.open_id(imgid) : 0;
}

JNIEXPORT jint JNICALL JL(nativeImageId)(JNIEnv *env, jclass cls, jlong img)
{
  return resolve() && L.image_id && img ? L.image_id((dte_image *)(intptr_t)img) : -1;
}

JNIEXPORT jint JNICALL JL(nativeSetRating)(JNIEnv *env, jclass cls, jint imgid, jint stars)
{
  return resolve() && L.set_rating ? L.set_rating(imgid, stars) : DTE_EINVAL;
}

JNIEXPORT jint JNICALL JL(nativeSetRejected)(JNIEnv *env, jclass cls, jint imgid, jboolean rejected)
{
  return resolve() && L.set_rejected ? L.set_rejected(imgid, rejected ? 1 : 0) : DTE_EINVAL;
}

JNIEXPORT jint JNICALL JL(nativeDuplicate)(JNIEnv *env, jclass cls, jint imgid, jboolean virgin)
{
  return resolve() && L.duplicate ? L.duplicate(imgid, virgin ? 1 : 0) : DTE_EINVAL;
}

JNIEXPORT jint JNICALL JL(nativeWriteSidecar)(JNIEnv *env, jclass cls, jint imgid)
{
  return resolve() && L.write_sidecar ? L.write_sidecar(imgid) : DTE_EINVAL;
}

JNIEXPORT jint JNICALL JL(nativeRemoveImage)(JNIEnv *env, jclass cls, jint imgid)
{
  return resolve() && L.remove_image ? L.remove_image(imgid) : DTE_EINVAL;
}

JNIEXPORT jint JNICALL JL(nativePasteHistory)(JNIEnv *env, jclass cls, jint src, jintArray dst, jint mode, jstring ops)
{
  if(!resolve() || !L.paste_history) return DTE_EINVAL;
  const jsize n = (*env)->GetArrayLength(env, dst);
  jint *ids = (*env)->GetIntArrayElements(env, dst, NULL);
  const char *o = ops ? (*env)->GetStringUTFChars(env, ops, NULL) : NULL;
  const int r = L.paste_history(src, (const int *)ids, (int)n, mode, o);
  if(o) (*env)->ReleaseStringUTFChars(env, ops, o);
  (*env)->ReleaseIntArrayElements(env, dst, ids, JNI_ABORT);
  return r;
}

JNIEXPORT jint JNICALL JL(nativeDiscardHistory)(JNIEnv *env, jclass cls, jintArray imgs)
{
  if(!resolve() || !L.discard_history) return DTE_EINVAL;
  const jsize n = (*env)->GetArrayLength(env, imgs);
  jint *ids = (*env)->GetIntArrayElements(env, imgs, NULL);
  const int r = L.discard_history((const int *)ids, (int)n);
  (*env)->ReleaseIntArrayElements(env, imgs, ids, JNI_ABORT);
  return r;
}

JNIEXPORT jint JNICALL JL(nativeApplyStyle)(JNIEnv *env, jclass cls, jstring path, jintArray imgs, jint mode)
{
  if(!resolve() || !L.apply_style) return DTE_EINVAL;
  const jsize n = (*env)->GetArrayLength(env, imgs);
  jint *ids = (*env)->GetIntArrayElements(env, imgs, NULL);
  const char *p = (*env)->GetStringUTFChars(env, path, NULL);
  const int r = L.apply_style(p, (const int *)ids, (int)n, mode);
  (*env)->ReleaseStringUTFChars(env, path, p);
  (*env)->ReleaseIntArrayElements(env, imgs, ids, JNI_ABORT);
  return r;
}

JNIEXPORT jint JNICALL JL(nativeThumbnail)(JNIEnv *env, jclass cls, jint imgid, jint maxEdge, jstring out)
{
  if(!resolve() || !L.thumbnail) return DTE_EINVAL;
  const char *p = (*env)->GetStringUTFChars(env, out, NULL);
  const int r = L.thumbnail(imgid, maxEdge, p);
  (*env)->ReleaseStringUTFChars(env, out, p);
  return r;
}
