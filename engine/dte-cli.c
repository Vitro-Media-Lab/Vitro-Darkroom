/*
  dte-cli: x86 test driver for the dte engine API.
    dte-cli <raw> <xmp|-> <out.{tif,jpg,pfm}> [--cpu|--gpu] [--datadir D] [--configdir D]
            [--cachedir D] [--preview WxH out.ppm]
    dte-cli --script <raw> <xmp|-> cmd...   (v2 tests, see script() below)
    dte-cli --lib cmd...                    (library API tests, see lib_mode())
  Environment: see dte.c (DTE_EXTRA_ARGS, DTE_LIBRARY, DTE_MODULEDIR) and the dtvk knobs;
  DTE_CONFIGDIR / DTE_CACHEDIR replace /tmp/dte-config and /tmp/dte-cache
  (DTVK_ALLOW_CPU, DTVK_BUDGET_MB, ...).
*/
#include "dte.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>
#include <pthread.h>
#include <sys/resource.h>

static double now_ms(void)
{
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec * 1e3 + ts.tv_nsec / 1e6;
}

/* dte-cli --make-preset <raw> <out.xmp> [--datadir D]: start from darktable's auto applied
   defaults (scene-referred sigmoid workflow) and enable the rest of Elijah's 14 module stack */
static int make_preset(int argc, char **argv)
{
  if(argc < 4) return 2;
  const char *raw = argv[2], *out = argv[3];
  const char *datadir = argc > 5 && !strcmp(argv[4], "--datadir") ? argv[5] : getenv("DTE_DATADIR");
  if(dte_init(datadir, "/tmp/dte-preset-config", "/tmp/dte-preset-cache", 0))
  {
    fprintf(stderr, "dte_init: %s\n", dte_last_error());
    return 1;
  }
  dte_image *img = dte_open(raw);
  if(!img)
  {
    fprintf(stderr, "dte_open: %s\n", dte_last_error());
    return 1;
  }
  static const char *stack[] = { "rawprepare", "temperature", "highlights", "demosaic", "denoiseprofile",
                                 "flip", "exposure", "colorin", "channelmixerrgb", "contrastntexture",
                                 "sharpen", "sigmoid", "spektrafilm", "colorout", NULL };
  for(int i = 0; stack[i]; i++)
    if(dte_set_enabled(img, stack[i], 1))
      fprintf(stderr, "enable %s: %s\n", stack[i], dte_last_error());
  /* contrast & texture defaults are all zero gains: give it something to do */
  if(dte_set_params_json(img, "contrastntexture", "{\"gain_fine\":0.25,\"gain_medium\":0.2}"))
    fprintf(stderr, "contrastntexture params: %s\n", dte_last_error());
  char *h = dte_get_history_json(img);
  printf("%s\n", h ? h : dte_last_error());
  dte_free(h);
  const int r = dte_save_xmp(img, out);
  printf("preset -> %s: %s\n", out, r ? dte_last_error() : "ok");
  dte_close(img);
  dte_shutdown();
  return r ? 1 : 0;
}

/* ---- v2 test script ----------------------------------------------------------------------
   commands (run in order, each prints one line):
     fit:WxH[:out.ppm]            dte_render zoom 0
     legacy:WxH[:out.ppm]         the v1 export based preview (DTE_RENDER_LEGACY=1)
     zoom:WxH:z:cx:cy[:out.ppm]   dte_render zoom z around (cx, cy)
     set:op:{json}                dte_set_params_json
     enable:op:0|1                dte_set_enabled
     diff:a.ppm:b.ppm             mean / max abs difference of two ppm files
     cancel:ms:<render cmd>       render with a second thread setting *cancel after ms
     export:path:max:hq[:q]       dte_export2, a second thread samples dte_export_progress
     cancelexport:ms:path:max:hq  same, dte_cancel_export after ms
     trim:level                   dte_trim_memory
     rss                          VmRSS / VmHWM of this process
     stats                        per module timings of the last render/export */
static void sleep_ms(int ms)
{
  struct timespec ts = { ms / 1000, (long)(ms % 1000) * 1000000L };
  nanosleep(&ts, NULL);
}

static void rss(long *cur, long *peak)
{
  char line[256];
  *cur = *peak = 0;
  FILE *f = fopen("/proc/self/status", "r");
  if(!f) return;
  while(fgets(line, sizeof(line), f))
  {
    if(!strncmp(line, "VmRSS:", 6)) *cur = atol(line + 6) / 1024;
    if(!strncmp(line, "VmHWM:", 6)) *peak = atol(line + 6) / 1024;
  }
  fclose(f);
}

static int write_ppm(const char *path, const unsigned char *buf, int w, int h)
{
  FILE *f = fopen(path, "wb");
  if(!f) return 1;
  fprintf(f, "P6\n%d %d\n255\n", w, h);
  for(size_t k = 0; k < (size_t)w * h; k++) fwrite(buf + 4 * k, 1, 3, f);
  fclose(f);
  return 0;
}

static unsigned char *read_ppm(const char *path, int *w, int *h)
{
  FILE *f = fopen(path, "rb");
  if(!f) return NULL;
  int mx;
  if(fscanf(f, "P6 %d %d %d", w, h, &mx) != 3) { fclose(f); return NULL; }
  fgetc(f);
  unsigned char *b = malloc((size_t)*w * *h * 3);
  if(fread(b, 3, (size_t)*w * *h, f) != (size_t)*w * *h) { free(b); b = NULL; }
  fclose(f);
  return b;
}

typedef struct { volatile int *flag; int ms; int export; } canceler_t;
static void *canceler(void *p)
{
  canceler_t *c = p;
  sleep_ms(c->ms);
  if(c->export) dte_cancel_export();
  else *c->flag = 1;
  return NULL;
}

static volatile int poll_stop = 0;
static void *poller(void *p)
{
  double (*fn)(void) = p ? (double (*)(void))p : dte_export_progress;
  double last = -1;
  char line[512] = "";
  while(!poll_stop)
  {
    const double v = fn();
    if(v != last && strlen(line) < sizeof(line) - 8)
      snprintf(line + strlen(line), sizeof(line) - strlen(line), " %.2f", v);
    last = v;
    sleep_ms(20);
  }
  printf("  progress samples:%s\n", line);
  return NULL;
}

static void print_stats(void)
{
  char *st = dte_last_pipe_stats_json();
  /* compact: total and op:ms pairs */
  printf("  %s\n", st ? st : "");
  dte_free(st);
}

static int render_cmd(dte_image *img, char *c, volatile int *cancel)
{
  int w, h;
  char out[256] = "";
  float z = 0, cx = 0.5f, cy = 0.5f;
  int legacy = !strncmp(c, "legacy:", 7);
  if(!strncmp(c, "fit:", 4) || legacy)
  {
    if(sscanf(strchr(c, ':') + 1, "%dx%d:%255s", &w, &h, out) < 2) return 2;
  }
  else if(!strncmp(c, "zoom:", 5))
  {
    if(sscanf(c + 5, "%dx%d:%f:%f:%f:%255s", &w, &h, &z, &cx, &cy, out) < 5) return 2;
  }
  else return 2;
  unsigned char *buf = malloc((size_t)w * h * 4);
  if(legacy) setenv("DTE_RENDER_LEGACY", "1", 1);
  struct rusage u0, u1;
  getrusage(RUSAGE_SELF, &u0);
  const double t = now_ms();
  const int r = dte_render(img, w, h, z, cx, cy, buf, w * 4, cancel);
  const double ms = now_ms() - t;
  getrusage(RUSAGE_SELF, &u1);
  const double cpu = (u1.ru_utime.tv_sec - u0.ru_utime.tv_sec) * 1e3 + (u1.ru_utime.tv_usec - u0.ru_utime.tv_usec) / 1e3
                   + (u1.ru_stime.tv_sec - u0.ru_stime.tv_sec) * 1e3 + (u1.ru_stime.tv_usec - u0.ru_stime.tv_usec) / 1e3;
  if(legacy) unsetenv("DTE_RENDER_LEGACY");
  long cur, peak;
  rss(&cur, &peak);
  printf("%s: %.0f ms (cpu %.0f ms), %s, rss %ld MB, peak %ld MB\n", c, ms, cpu, r ? dte_last_error() : "ok", cur,
         peak);
  if(!r && *out) write_ppm(out, buf, w, h);
  free(buf);
  return r ? 1 : 0;
}

static int script(int argc, char **argv)
{
  if(argc < 4) return 2;
  const char *cfg = getenv("DTE_CONFIGDIR"), *cch = getenv("DTE_CACHEDIR");
  if(dte_init(getenv("DTE_DATADIR"), cfg && *cfg ? cfg : "/tmp/dte-config", cch && *cch ? cch : "/tmp/dte-cache", 0))
  {
    fprintf(stderr, "dte_init: %s\n", dte_last_error());
    return 1;
  }
  double t = now_ms();
  dte_image *img = dte_open(argv[2]);
  if(!img || (strcmp(argv[3], "-") && dte_load_xmp(img, argv[3])))
  {
    fprintf(stderr, "open/xmp: %s\n", dte_last_error());
    return 1;
  }
  printf("open+xmp: %.0f ms\n", now_ms() - t);
  for(int i = 4; i < argc; i++)
  {
    char *c = argv[i];
    if(!strncmp(c, "fit:", 4) || !strncmp(c, "zoom:", 5) || !strncmp(c, "legacy:", 7))
      render_cmd(img, c, NULL);
    else if(!strncmp(c, "set:", 4) || !strncmp(c, "enable:", 7))
    {
      char op[64];
      const char *a = strchr(c, ':') + 1, *b = strchr(a, ':');
      if(!b) return 2;
      snprintf(op, sizeof(op), "%.*s", (int)(b - a), a);
      t = now_ms();
      const int r = c[0] == 's' ? dte_set_params_json(img, op, b + 1) : dte_set_enabled(img, op, atoi(b + 1));
      printf("%s: %.0f ms, %s\n", c, now_ms() - t, r ? dte_last_error() : "ok");
    }
    else if(!strncmp(c, "diff:", 5))
    {
      char a[256], b[256];
      if(sscanf(c + 5, "%255[^:]:%255s", a, b) != 2) return 2;
      int w1, h1, w2, h2;
      unsigned char *p1 = read_ppm(a, &w1, &h1), *p2 = read_ppm(b, &w2, &h2);
      if(!p1 || !p2 || w1 != w2 || h1 != h2)
        printf("%s: size mismatch or unreadable\n", c);
      else
      {
        double sum = 0;
        int mx = 0;
        size_t n = (size_t)w1 * h1 * 3, over4 = 0;
        for(size_t k = 0; k < n; k++)
        {
          const int d = abs((int)p1[k] - (int)p2[k]);
          sum += d;
          if(d > mx) mx = d;
          if(d > 4) over4++;
        }
        printf("%s: mean abs %.3f, max %d, %.3f%% of values differ by more than 4\n", c, sum / n, mx,
               100.0 * over4 / n);
      }
      free(p1);
      free(p2);
    }
    else if(!strncmp(c, "editprof:", 9))
    {
      /* editprof:WxH  for each module of his stack: nudge its first float param (x1.05 + 0.01),
         fit render, report the set and render times and which modules ran */
      static const char *ops[] = { "rawprepare", "temperature", "highlights", "demosaic", "denoiseprofile",
                                   "flip", "exposure", "colorin", "channelmixerrgb", "contrastntexture",
                                   "sharpen", "sigmoid", "spektrafilm", "colorout", NULL };
      int w, h;
      if(sscanf(c + 9, "%dx%d", &w, &h) != 2) return 2;
      unsigned char *buf = malloc((size_t)w * h * 4);
      dte_render(img, w, h, 0, 0.5f, 0.5f, buf, w * 4, NULL);
      for(int k = 0; ops[k]; k++)
      {
        char *pj = dte_get_params_json(img, ops[k]);
        char field[64] = "", js[160];
        double v = 0;
        for(char *q = pj; q && (q = strchr(q, '"'));)
        {
          char *e = strchr(q + 1, '"');
          if(!e) break;
          if(e[1] == ':' && strchr("-0123456789", e[2]))
          {
            char *end;
            v = strtod(e + 2, &end);
            if(memchr(e + 2, '.', end - (e + 2)) || memchr(e + 2, 'e', end - (e + 2)))
            {
              snprintf(field, sizeof(field), "%.*s", (int)(e - q - 1), q + 1);
              break;
            }
          }
          q = e + 1;
        }
        dte_free(pj);
        if(!*field)
        {
          printf("%-16s no float param\n", ops[k]);
          continue;
        }
        snprintf(js, sizeof(js), "{\"%s\":%g}", field, v * 1.05 + 0.01);
        double t1 = now_ms();
        const int r = dte_set_params_json(img, ops[k], js);
        const double ts = now_ms() - t1;
        t1 = now_ms();
        const int rr = dte_render(img, w, h, 0, 0.5f, 0.5f, buf, w * 4, NULL);
        const double tr = now_ms() - t1;
        char *st = dte_last_pipe_stats_json();
        int nmod = 0;
        for(char *q = st; q && (q = strstr(q, "\"op\"")); q++) nmod++;
        printf("%-16s %-22s set %5.1f ms %s, render %6.1f ms %s, %d modules ran\n", ops[k], field, ts,
               r ? dte_last_error() : "ok", tr, rr ? dte_last_error() : "ok", nmod);
        dte_free(st);
      }
      free(buf);
    }
    else if(!strcmp(c, "hist") || !strncmp(c, "histend:", 8) || !strcmp(c, "compress"))
    {
      /* hist: print history_end / items; histend:N (absolute) or histend:-K (current end - K);
         compress: dte_compress_history */
      int r = 0;
      char *hj = dte_get_history_json(img);
      const char *he = hj ? strstr(hj, "\"history_end\":") : NULL;
      const int end = he ? atoi(he + 14) : -1;
      dte_free(hj);
      if(c[0] == 'c')
        r = dte_compress_history(img);
      else if(c[4] == 'e')
      {
        const int v = atoi(c + 8);
        r = dte_set_history_end(img, c[8] == '-' ? end + v : v);
      }
      hj = dte_get_history_json(img);
      int items = 0;
      for(char *q = hj; q && (q = strstr(q, "\"num\":")); q++) items++;
      he = hj ? strstr(hj, "\"history_end\":") : NULL;
      printf("%s: %s, history_end %d -> %d, %d items\n", c, r ? dte_last_error() : "ok", end,
             he ? atoi(he + 14) : -1, items);
      dte_free(hj);
    }
    else if(!strncmp(c, "rprog:", 6))  // render with a thread sampling dte_render_progress
    {
      pthread_t th;
      poll_stop = 0;
      pthread_create(&th, NULL, poller, (void *)dte_render_progress);
      render_cmd(img, c + 6, NULL);
      poll_stop = 1;
      pthread_join(th, NULL);
    }
    else if(!strncmp(c, "cancel:", 7))
    {
      volatile int flag = 0;
      canceler_t cc = { &flag, atoi(c + 7), 0 };
      pthread_t th;
      pthread_create(&th, NULL, canceler, &cc);
      render_cmd(img, strchr(c + 7, ':') + 1, &flag);
      pthread_join(th, NULL);
    }
    else if(!strncmp(c, "export:", 7) || !strncmp(c, "cancelexport:", 13))
    {
      const int cx = c[0] == 'c';
      char path[256];
      int max = 0, hq = 0, q = 95, ms = 0;
      const char *a = c + (cx ? 13 : 7);
      if(cx)
      {
        ms = atoi(a);
        a = strchr(a, ':') + 1;
      }
      if(sscanf(a, "%255[^:]:%d:%d:%d", path, &max, &hq, &q) < 3) return 2;
      const char *ext = strrchr(path, '.');
      const int fmt = ext && !strcasecmp(ext, ".pfm") ? DTE_FORMAT_PFM32
                    : ext && !strcasecmp(ext, ".tif") ? DTE_FORMAT_TIFF16 : DTE_FORMAT_JPEG;
      pthread_t th, tc;
      poll_stop = 0;
      pthread_create(&th, NULL, poller, NULL);
      canceler_t cc = { NULL, ms, 1 };
      if(cx) pthread_create(&tc, NULL, canceler, &cc);
      t = now_ms();
      const int r = dte_export2(img, path, fmt, q, max, hq);
      const double el = now_ms() - t;
      poll_stop = 1;
      pthread_join(th, NULL);
      if(cx) pthread_join(tc, NULL);
      long cur, peak;
      rss(&cur, &peak);
      printf("%s: %.0f ms, %s, progress after %.2f, rss %ld MB, peak %ld MB\n", c, el,
             r ? dte_last_error() : "ok", dte_export_progress(), cur, peak);
    }
    else if(!strncmp(c, "trim:", 5))
    {
      dte_trim_memory(atoi(c + 5));
      long cur, peak;
      rss(&cur, &peak);
      printf("%s: rss %ld MB\n", c, cur);
    }
    else if(!strcmp(c, "rss"))
    {
      long cur, peak;
      rss(&cur, &peak);
      printf("rss %ld MB, peak %ld MB\n", cur, peak);
    }
    else if(!strcmp(c, "stats"))
      print_stats();
    else
    {
      fprintf(stderr, "unknown command %s\n", c);
      return 2;
    }
    fflush(stdout);
  }
  dte_close(img);
  dte_shutdown();
  return 0;
}


/* ---- library test mode -------------------------------------------------------------------
   dte-cli --lib cmd...  (engine/tests/lib_test.sh); each command prints one line:
     import:path  importdir:folder  rolls  images:film  image:id  rate:id:stars  reject:id:0|1
     dup:id:virgin  rm:id  rmroll:film  paste:src:id,id,...:mode[:op,op]  discard:id,id,...
     style:file.dtstyle:id,id,...:mode  thumb:id:edge:out.jpg
     open:id  set:op:{json}  fit:WxH:out.ppm  savexmp:path  loadxmp:path  params:op
     savestyle:path:name  close   (one open handle) */
static int parse_ids(const char *s, int *ids, int max)
{
  int n = 0;
  while(s && *s && n < max)
  {
    ids[n++] = atoi(s);
    s = strchr(s, ',');
    if(s) s++;
  }
  return n;
}

static void lib_progress(int done, int total, void *user)
{
  (void)user;
  if(done == total) fprintf(stderr, "  import progress %d/%d\n", done, total);
}

static int lib_mode(int argc, char **argv)
{
  const char *cfg = getenv("DTE_CONFIGDIR"), *cch = getenv("DTE_CACHEDIR");
  double t = now_ms();
  if(dte_init(getenv("DTE_DATADIR"), cfg && *cfg ? cfg : "/tmp/dte-config", cch && *cch ? cch : "/tmp/dte-cache", 0))
  {
    fprintf(stderr, "dte_init: %s\n", dte_last_error());
    return 1;
  }
  printf("init: %.0f ms\n", now_ms() - t);
  dte_image *img = NULL;
  int ids[256];
  for(int i = 2; i < argc; i++)
  {
    char *c = argv[i], a[1024] = "", b[1024] = "", d[256] = "";
    int x = 0, y = 0;
    t = now_ms();
    if(!strncmp(c, "import:", 7))
      printf("%s -> %d\n", c, dte_lib_import(c + 7));
    else if(!strncmp(c, "importdir:", 10))
    {
      const int r = dte_lib_import_folder(c + 10, lib_progress, NULL);
      printf("importdir -> film %d (%.0f ms)%s%s\n", r, now_ms() - t, r < 0 ? " " : "", r < 0 ? dte_last_error() : "");
    }
    else if(!strcmp(c, "rolls") || !strncmp(c, "images:", 7) || !strncmp(c, "image:", 6))
    {
      char *j = c[0] == 'r' ? dte_lib_film_rolls_json()
              : c[5] == 's' ? dte_lib_images_json(atoi(c + 7)) : dte_lib_image_json(atoi(c + 6));
      printf("%s -> %s (%.1f ms)\n", c, j ? j : dte_last_error(), now_ms() - t);
      dte_free(j);
    }
    else if(sscanf(c, "rate:%d:%d", &x, &y) == 2)
      printf("%s -> %d\n", c, dte_lib_set_rating(x, y));
    else if(sscanf(c, "reject:%d:%d", &x, &y) == 2)
      printf("%s -> %d\n", c, dte_lib_set_rejected(x, y));
    else if(sscanf(c, "dup:%d:%d", &x, &y) == 2)
      printf("%s -> %d\n", c, dte_lib_duplicate(x, y));
    else if(sscanf(c, "rm:%d", &x) == 1)
    {
      const int r = dte_lib_remove_image(x);
      printf("%s -> %d %s\n", c, r, r < 0 ? dte_last_error() : "");
    }
    else if(sscanf(c, "rmroll:%d", &x) == 1)
    {
      const int r = dte_lib_remove_film_roll(x);
      printf("%s -> %d %s\n", c, r, r < 0 ? dte_last_error() : "");
    }
    else if(!strncmp(c, "paste:", 6) && sscanf(c + 6, "%d:%1023[^:]:%d:%255s", &x, a, &y, d) >= 3)
    {
      const int n = parse_ids(a, ids, 256);
      const int r = dte_lib_paste_history(x, ids, n, y, *d ? d : NULL);
      printf("%s -> %d %s (%.0f ms)\n", c, r, r < 0 ? dte_last_error() : "", now_ms() - t);
    }
    else if(!strncmp(c, "discard:", 8))
    {
      const int n = parse_ids(c + 8, ids, 256);
      printf("%s -> %d\n", c, dte_lib_discard_history(ids, n));
    }
    else if(!strncmp(c, "style:", 6) && sscanf(c + 6, "%1023[^:]:%1023[^:]:%d", a, b, &y) == 3)
    {
      const int n = parse_ids(b, ids, 256);
      const int r = dte_lib_apply_style(a, ids, n, y);
      printf("%s -> %d %s (%.0f ms)\n", c, r, r < 0 ? dte_last_error() : "", now_ms() - t);
    }
    else if(!strncmp(c, "thumb:", 6) && sscanf(c + 6, "%d:%d:%1023s", &x, &y, a) == 3)
    {
      const int r = dte_lib_thumbnail(x, y, a);
      printf("%s -> %d %s (%.0f ms)\n", c, r, r < 0 ? dte_last_error() : "", now_ms() - t);
    }
    else if(sscanf(c, "open:%d", &x) == 1)
    {
      if(img) dte_close(img);
      img = dte_open_id(x);
      printf("%s -> %s\n", c, img ? "ok" : dte_last_error());
    }
    else if(!strcmp(c, "close"))
    {
      if(img) dte_close(img);
      img = NULL;
      printf("close\n");
    }
    else if(img && !strncmp(c, "set:", 4))
    {
      char op[64];
      const char *p = c + 4, *q = strchr(p, ':');
      if(!q) return 2;
      snprintf(op, sizeof(op), "%.*s", (int)(q - p), p);
      const int r = dte_set_params_json(img, op, q + 1);
      printf("%s -> %d %s\n", c, r, r < 0 ? dte_last_error() : "");
    }
    else if(img && !strncmp(c, "fit:", 4))
      render_cmd(img, c, NULL);
    else if(img && !strncmp(c, "savexmp:", 8))
      printf("%s -> %d\n", c, dte_save_xmp(img, c + 8));
    else if(img && !strncmp(c, "loadxmp:", 8))
      printf("%s -> %d\n", c, dte_load_xmp(img, c + 8));
    else if(img && !strncmp(c, "params:", 7))
    {
      char *j = dte_get_params_json(img, c + 7);
      printf("%s -> %s\n", c, j ? j : dte_last_error());
      dte_free(j);
    }
    else if(img && !strncmp(c, "savestyle:", 10) && sscanf(c + 10, "%1023[^:]:%1023s", a, b) == 2)
      printf("%s -> %d\n", c, dte_save_style_file(img, a, b));
    else
    {
      fprintf(stderr, "unknown or out of order command %s\n", c);
      return 2;
    }
    fflush(stdout);
  }
  if(img) dte_close(img);
  dte_shutdown();
  return 0;
}
int main(int argc, char **argv)
{
  if(argc > 1 && !strcmp(argv[1], "--make-preset")) return make_preset(argc, argv);
  if(argc > 1 && !strcmp(argv[1], "--script")) return script(argc, argv);
  if(argc > 1 && !strcmp(argv[1], "--lib")) return lib_mode(argc, argv);
  if(argc < 4)
  {
    fprintf(stderr, "usage: %s <raw> <xmp|-> <out.tif|out.jpg|out.pfm> [--cpu|--gpu] [--datadir D]\n"
                    "       [--configdir D] [--cachedir D] [--preview WxH out.ppm]\n", argv[0]);
    return 2;
  }
  const char *raw = argv[1], *xmp = argv[2], *out = argv[3];
  int gpu = 0;
  const char *datadir = getenv("DTE_DATADIR");
  const char *configdir = getenv("DTE_CONFIGDIR") ? getenv("DTE_CONFIGDIR") : "/tmp/dte-config";
  const char *cachedir = getenv("DTE_CACHEDIR") ? getenv("DTE_CACHEDIR") : "/tmp/dte-cache";
  int pw = 0, ph = 0;
  const char *pout = NULL;
  for(int i = 4; i < argc; i++)
  {
    if(!strcmp(argv[i], "--gpu")) gpu = 1;
    else if(!strcmp(argv[i], "--cpu")) gpu = 0;
    else if(!strcmp(argv[i], "--datadir") && i + 1 < argc) datadir = argv[++i];
    else if(!strcmp(argv[i], "--configdir") && i + 1 < argc) configdir = argv[++i];
    else if(!strcmp(argv[i], "--cachedir") && i + 1 < argc) cachedir = argv[++i];
    else if(!strcmp(argv[i], "--preview") && i + 2 < argc)
    {
      if(sscanf(argv[++i], "%dx%d", &pw, &ph) != 2) return 2;
      pout = argv[++i];
    }
    else
    {
      fprintf(stderr, "unknown option %s\n", argv[i]);
      return 2;
    }
  }
  const double t0 = now_ms();
  if(dte_init(datadir, configdir, cachedir, gpu))
  {
    fprintf(stderr, "dte_init: %s\n", dte_last_error());
    return 1;
  }
  printf("dte: init %.0f ms, %s%s%s\n", now_ms() - t0, dte_gpu_active() ? "GPU " : "CPU",
         dte_gpu_active() ? dte_gpu_name() : "", gpu && !dte_gpu_active() ? " (GPU requested, not available)" : "");
  dte_image *img = dte_open(raw);
  if(!img)
  {
    fprintf(stderr, "dte_open: %s\n", dte_last_error());
    return 1;
  }
  if(strcmp(xmp, "-") && dte_load_xmp(img, xmp))
  {
    fprintf(stderr, "dte_load_xmp: %s\n", dte_last_error());
    return 1;
  }
  int w = 0, h = 0;
  dte_get_dimensions(img, &w, &h);
  printf("dte: image %dx%d after crop/orientation\n", w, h);
  if(getenv("DTE_PRINT_HISTORY"))
  {
    char *hj = dte_get_history_json(img);
    printf("%s\n", hj ? hj : dte_last_error());
    dte_free(hj);
  }
  if(pout)
  {
    unsigned char *buf = malloc((size_t)pw * ph * 4);
    const double t1 = now_ms();
    const int r = dte_render(img, pw, ph, 0.0f, 0.5f, 0.5f, buf, pw * 4, NULL);
    printf("dte: preview %dx%d -> %s in %.0f ms: %s\n", pw, ph, pout, now_ms() - t1, r ? dte_last_error() : "ok");
    FILE *f = fopen(pout, "wb");
    if(f && !r)
    {
      fprintf(f, "P6\n%d %d\n255\n", pw, ph);
      for(size_t k = 0; k < (size_t)pw * ph; k++) fwrite(buf + 4 * k, 1, 3, f);
    }
    if(f) fclose(f);
    free(buf);
  }
  const char *ext = strrchr(out, '.');
  const int fmt = ext && !strcasecmp(ext, ".pfm") ? DTE_FORMAT_PFM32
                : ext && (!strcasecmp(ext, ".jpg") || !strcasecmp(ext, ".jpeg")) ? DTE_FORMAT_JPEG
                                                                                  : DTE_FORMAT_TIFF16;
  const double t2 = now_ms();
  const int r = dte_export(img, out, fmt, 95);
  char *st = dte_last_pipe_stats_json();
  printf("dte: export -> %s in %.0f ms: %s\n%s\n", out, now_ms() - t2, r ? dte_last_error() : "ok", st);
  dte_free(st);
  dte_close(img);
  dte_shutdown();
  return r ? 1 : 0;
}
