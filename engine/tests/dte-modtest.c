/*
  dte-modtest: script driver for the module verification harness (modules agent).
  Uses only dte.h + dte_ext.h, so it links against libdte from the normal build or from the
  GTK stub copy (host/stub_check.sh).

  usage: dte-modtest <raw|-> <xmp|-> cmd...
    env: DTE_DATADIR, DTE_MODULEDIR, DTE_LIBRARY (":memory:"), DTE_EXTRA_ARGS ("-d perf"),
         DTE_TEST_DIR (config + cache dir, created)
  commands (each prints one line "cmd: ok ..." or "cmd: ERR <code> <text>"):
    set:<op>:<json>  enable:<op>:<0|1>  params:<op>  hist  stats
    fit:<W>x<H>:<out.ppm>                 fit view render
    zoom:<z>:<W>x<H>:<cx>:<cy>:<out.ppm>  zoomed render (full pipe, region only)
    export:<out.tif|.jpg|.pfm>:<max long edge>:<hq>
    xmp:<out.xmp>  loadxmp:<in.xmp>
    schema:<op>  info:<op>  presets:<op>  preset:<op>:<name>  films
    stylesave:<out.dtstyle>:<name>  styleapply:<in.dtstyle>
    diff:<a.ppm>:<b.ppm>                  mean/max abs difference
  exit status: 0 when every command succeeded, 1 otherwise.
*/
#include "dte.h"
#include "dte_ext.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

static int write_ppm(const char *path, const uint8_t *rgba, int w, int h)
{
  FILE *f = fopen(path, "wb");
  if(!f) return -1;
  fprintf(f, "P6\n%d %d\n255\n", w, h);
  for(int i = 0; i < w * h; i++) fwrite(rgba + 4 * i, 1, 3, f);
  fclose(f);
  return 0;
}

static unsigned char *read_ppm(const char *path, int *w, int *h)
{
  FILE *f = fopen(path, "rb");
  if(!f) return NULL;
  int mx;
  if(fscanf(f, "P6 %d %d %d", w, h, &mx) != 3)
  {
    fclose(f);
    return NULL;
  }
  fgetc(f);
  const size_t n = (size_t)*w * *h * 3;
  unsigned char *p = malloc(n);
  if(fread(p, 1, n, f) != n)
  {
    free(p);
    p = NULL;
  }
  fclose(f);
  return p;
}

static void print_free(const char *cmd, char *s)
{
  if(s)
  {
    printf("%s: ok %s\n", cmd, s);
    dte_free(s);
  }
  else
    printf("%s: ERR %s\n", cmd, dte_last_error());
}

static int render(dte_image *img, float zoom, int w, int h, float cx, float cy, const char *out)
{
  uint8_t *buf = calloc((size_t)w * h, 4);
  int r = dte_render(img, w, h, zoom, cx, cy, buf, w * 4, NULL);
  if(!r) r = write_ppm(out, buf, w, h) ? DTE_EIO : 0;
  free(buf);
  return r;
}

int main(int argc, char **argv)
{
  if(argc < 3)
  {
    fprintf(stderr, "usage: %s <raw|-> <xmp|-> cmd...\n", argv[0]);
    return 2;
  }
  const char *dir = getenv("DTE_TEST_DIR") ? getenv("DTE_TEST_DIR") : "/tmp/dte-modtest";
  char cfg[1024], cache[1024];
  snprintf(cfg, sizeof cfg, "%s/config", dir);
  snprintf(cache, sizeof cache, "%s/cache", dir);
  mkdir(dir, 0755);
  mkdir(cfg, 0755);
  mkdir(cache, 0755);
  if(dte_init(getenv("DTE_DATADIR"), cfg, cache, 0))
  {
    printf("init: ERR %s\n", dte_last_error());
    return 1;
  }
  dte_image *img = NULL;
  if(strcmp(argv[1], "-"))
  {
    img = dte_open(argv[1]);
    if(!img)
    {
      printf("open: ERR %s\n", dte_last_error());
      return 1;
    }
    if(strcmp(argv[2], "-") && dte_load_xmp(img, argv[2]))
    {
      printf("loadxmp: ERR %s\n", dte_last_error());
      return 1;
    }
  }
  int fails = 0;
  for(int i = 3; i < argc; i++)
  {
    char *c = argv[i];
    char a[1024] = { 0 }, b[4096] = { 0 };
    int r = 0, w = 0, h = 0;
    if(!img && strncmp(c, "schema:", 7) && strncmp(c, "info:", 5) && strncmp(c, "presets:", 8)
       && strcmp(c, "films") && strncmp(c, "diff:", 5))
    {
      printf("%s: ERR no image\n", c);
      fails++;
      continue;
    }
    if(!strncmp(c, "set:", 4) || !strncmp(c, "enable:", 7) || !strncmp(c, "preset:", 7))
    {
      const char *s = strchr(c, ':') + 1, *e = strchr(s, ':');
      if(!e) return 2;
      snprintf(a, sizeof a, "%.*s", (int)(e - s), s);
      r = c[0] == 's' ? dte_set_params_json(img, a, e + 1)
        : c[0] == 'e' ? dte_set_enabled(img, a, atoi(e + 1))
                      : dte_apply_preset(img, a, e + 1);
    }
    else if(!strncmp(c, "fit:", 4))
    {
      if(sscanf(c + 4, "%dx%d:%1023s", &w, &h, a) != 3) return 2;
      r = render(img, 0.f, w, h, .5f, .5f, a);
    }
    else if(!strncmp(c, "zoom:", 5))
    {
      float z, cx, cy;
      if(sscanf(c + 5, "%f:%dx%d:%f:%f:%1023s", &z, &w, &h, &cx, &cy, a) != 6) return 2;
      r = render(img, z, w, h, cx, cy, a);
    }
    else if(!strncmp(c, "export:", 7))
    {
      int mx = 0, hq = 0;
      if(sscanf(c + 7, "%1023[^:]:%d:%d", a, &mx, &hq) != 3) return 2;
      const char *ext = strrchr(a, '.');
      const int fmt = ext && !strcmp(ext, ".tif") ? DTE_FORMAT_TIFF16
                    : ext && !strcmp(ext, ".pfm") ? DTE_FORMAT_PFM32 : DTE_FORMAT_JPEG;
      r = dte_export2(img, a, fmt, 95, mx, hq);
    }
    else if(!strncmp(c, "xmp:", 4))
      r = dte_save_xmp(img, c + 4);
    else if(!strncmp(c, "loadxmp:", 8))
      r = dte_load_xmp(img, c + 8);
    else if(!strncmp(c, "params:", 7))
    {
      char *s = dte_get_params_json(img, c + 7);
      if(!s) fails++;
      print_free(c, s);
      continue;
    }
    else if(!strcmp(c, "hist") || !strcmp(c, "stats") || !strcmp(c, "films") || !strncmp(c, "schema:", 7)
            || !strncmp(c, "info:", 5) || !strncmp(c, "presets:", 8))
    {
      char *s = !strcmp(c, "hist") ? dte_get_history_json(img)
              : !strcmp(c, "stats") ? dte_last_pipe_stats_json()
              : !strcmp(c, "films") ? dte_list_film_profiles_json()
              : c[0] == 's' ? dte_module_schema_json(c + 7)
              : c[0] == 'i' ? dte_module_info_json(c + 5)
                            : dte_module_presets_json(img, c + 8);
      if(!s) fails++;
      print_free(c, s);
      continue;
    }
    else if(!strncmp(c, "stylesave:", 10))
    {
      const char *s = c + 10, *e = strchr(s, ':');
      if(!e) return 2;
      snprintf(a, sizeof a, "%.*s", (int)(e - s), s);
      r = dte_save_style_file(img, a, e + 1);
    }
    else if(!strncmp(c, "styleapply:", 11))
    {
      char *name = NULL;
      r = dte_apply_style_file(img, c + 11, &name);
      if(!r)
      {
        printf("%s: ok style '%s'\n", c, name);
        dte_free(name);
        continue;
      }
    }
    else if(!strncmp(c, "diff:", 5))
    {
      if(sscanf(c + 5, "%1023[^:]:%4095s", a, b) != 2) return 2;
      int w2, h2;
      unsigned char *p1 = read_ppm(a, &w, &h), *p2 = read_ppm(b, &w2, &h2);
      if(!p1 || !p2 || w != w2 || h != h2)
      {
        printf("%s: ERR size mismatch or unreadable\n", c);
        fails++;
      }
      else
      {
        double sum = 0;
        int mx = 0;
        const size_t n = (size_t)w * h * 3;
        for(size_t k = 0; k < n; k++)
        {
          const int d = abs((int)p1[k] - (int)p2[k]);
          sum += d;
          if(d > mx) mx = d;
        }
        printf("%s: ok mean %.4f max %d\n", c, sum / n, mx);
      }
      free(p1);
      free(p2);
      continue;
    }
    else
    {
      fprintf(stderr, "unknown command %s\n", c);
      return 2;
    }
    if(r)
    {
      printf("%s: ERR %d %s\n", c, r, dte_last_error());
      fails++;
    }
    else
      printf("%s: ok\n", c);
    fflush(stdout);
  }
  if(img) dte_close(img);
  dte_shutdown();
  return fails ? 1 : 0;
}
