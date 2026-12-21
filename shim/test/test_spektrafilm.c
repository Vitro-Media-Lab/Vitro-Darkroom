/*
  test_spektrafilm: run real darktable kernels (data/kernels/spektrafilm.cl compiled by clspv)
  through the dtvk shim, calling them exactly the way src/iop/spektrafilm.c does, and compare
  against a host reference compiled like spektrafilm's host code (-ffp-contract=off, the
  shared grain.h math).

  Checks: buffer + push constant POD args (lograw), sampled image + literal sampler + storage
  image (crop_out), __local memory via spec constant + local_buffer_opt + explicit local size
  (yvv_row_4c), and fma-pinned parity (scatter_combine).
*/
#include "dtvk_opencl.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "grain.h" /* host dialect: grain_log2f etc., same source the kernel uses */

#define PROG_SPEKTRAFILM 43 /* programs.conf */
#define YVV_TILE_PITCH 65
#define YVV_CHUNK 64

static int g_fail = 0;

static float frand(unsigned *s)
{
  *s = *s * 1664525u + 1013904223u;
  return (float)((*s >> 8) & 0xffffff) / 16777216.0f;
}

static int ulpdiff(float a, float b)
{
  int32_t ia, ib;
  memcpy(&ia, &a, 4);
  memcpy(&ib, &b, 4);
  if(ia < 0) ia = INT32_MIN - ia;
  if(ib < 0) ib = INT32_MIN - ib;
  const int64_t d = (int64_t)ia - ib;
  return (int)(d < 0 ? -d : d);
}

static void report(const char *name, size_t n, size_t exact, int maxulp, double maxabs)
{
  const int ok = maxulp <= 2; /* we expect bit-exact; allow 2 ulp before calling it a failure */
  printf("%-26s %s  %zu values, %zu bit-exact (%.4f%%), max %d ulp, max abs %.3g\n", name,
         ok ? "PASS" : "FAIL", n, exact, 100.0 * exact / (n ? n : 1), maxulp, maxabs);
  if(!ok) g_fail++;
}

static void compare(const char *name, const float *gpu, const float *ref, size_t n, int stride, int skip_w)
{
  size_t exact = 0, cnt = 0;
  int maxulp = 0;
  double maxabs = 0;
  for(size_t i = 0; i < n; i++)
  {
    if(skip_w && (int)(i % stride) == 3) continue;
    cnt++;
    const int u = ulpdiff(gpu[i], ref[i]);
    if(u == 0) exact++;
    if(u > maxulp) maxulp = u;
    const double a = fabs((double)gpu[i] - ref[i]);
    if(a > maxabs) maxabs = a;
  }
  report(name, cnt, exact, maxulp, maxabs);
}

#define CHECK(x)                                                                         \
  do                                                                                     \
  {                                                                                      \
    const int _e = (x);                                                                  \
    if(_e != CL_SUCCESS)                                                                 \
    {                                                                                    \
      printf("FAIL %s:%d %s -> %s (%d) %s\n", __FILE__, __LINE__, #x, cl_errstr(_e), _e, \
             dtvk_last_error());                                                         \
      g_fail++;                                                                          \
      return;                                                                            \
    }                                                                                    \
  } while(0)

/* ---- spektrafilm_lograw ------------------------------------------------------------------ */
static void test_lograw(int devid, int kernel, int w, int h)
{
  const size_t n = (size_t)w * h * 4;
  float *host = malloc(n * 4), *out = malloc(n * 4), *ref = malloc(n * 4);
  unsigned s = 1234u + w;
  for(size_t i = 0; i < n; i++) host[i] = frand(&s) * 4.0f - 0.1f; /* include negatives */
  const float raw_scale = 1.7f;
  for(size_t i = 0; i < n; i++)
  {
    if(i % 4 == 3) { ref[i] = host[i]; continue; }
    /* the kernel: sf_log10f(fmax(p * raw_scale, 0) + SF_LOG_EPS), sf_log10f = grain_log2f * c */
    ref[i] = grain_log2f(fmaxf(host[i] * raw_scale, 0.0f) + 1e-10f) * 0.3010299956639812f;
  }
  cl_mem buf = dt_opencl_alloc_device_buffer(devid, n * 4);
  if(!buf) { printf("FAIL alloc %s\n", dtvk_last_error()); g_fail++; return; }
  CHECK(dt_opencl_write_buffer_to_device(devid, host, buf, 0, n * 4, TRUE));
  CHECK(dt_opencl_enqueue_kernel_2d_args(devid, kernel, w, h, CLARG(buf), CLARG(w), CLARG(h),
                                         CLARG(raw_scale)));
  CHECK(dt_opencl_read_buffer_from_device(devid, out, buf, 0, n * 4, TRUE));
  char name[64];
  snprintf(name, sizeof(name), "lograw %dx%d", w, h);
  compare(name, out, ref, n, 4, 0);
  dt_opencl_release_mem_object(buf);
  free(host);
  free(out);
  free(ref);
}

/* ---- spektrafilm_crop_out ---------------------------------------------------------------- */
static void test_crop_out(int devid, int kernel)
{
  const int w = 61, h = 45, ow = 40, oh = 30, ox = 7, oy = 5, ix = 9, iy = 11;
  float *rgb = malloc(sizeof(float) * 4 * w * h), *in = malloc(sizeof(float) * 4 * w * h);
  float *out = malloc(sizeof(float) * 4 * ow * oh), *ref = malloc(sizeof(float) * 4 * ow * oh);
  unsigned s = 99;
  for(int i = 0; i < 4 * w * h; i++) { rgb[i] = frand(&s); in[i] = frand(&s); }
  for(int y = 0; y < oh; y++)
    for(int x = 0; x < ow; x++)
    {
      const float *v = rgb + 4 * ((size_t)(y + oy) * w + (x + ox));
      const float *px = in + 4 * ((size_t)(y + iy) * w + (x + ix));
      float *o = ref + 4 * ((size_t)y * ow + x);
      o[0] = v[0]; o[1] = v[1]; o[2] = v[2]; o[3] = px[3];
    }
  cl_mem rgb_cl = dt_opencl_alloc_device_buffer(devid, sizeof(float) * 4 * w * h);
  cl_mem in_cl = dt_opencl_copy_host_to_image(devid, in, w, h, 4 * sizeof(float));
  cl_mem out_cl = dt_opencl_alloc_device(devid, ow, oh, 4 * sizeof(float));
  if(!rgb_cl || !in_cl || !out_cl) { printf("FAIL alloc %s\n", dtvk_last_error()); g_fail++; return; }
  CHECK(dt_opencl_write_buffer_to_device(devid, rgb, rgb_cl, 0, sizeof(float) * 4 * w * h, TRUE));
  CHECK(dt_opencl_enqueue_kernel_2d_args(devid, kernel, ow, oh, CLARG(rgb_cl), CLARG(in_cl),
                                         CLARG(out_cl), CLARG(w), CLARG(ow), CLARG(oh), CLARG(ox),
                                         CLARG(oy), CLARG(ix), CLARG(iy)));
  CHECK(dt_opencl_copy_image_to_host(devid, out, out_cl, ow, oh, 4 * sizeof(float)));
  compare("crop_out (image in/out)", out, ref, (size_t)4 * ow * oh, 4, 0);
  dt_opencl_release_mem_object(rgb_cl);
  dt_opencl_release_mem_object(in_cl);
  dt_opencl_release_mem_object(out_cl);
  free(rgb); free(in); free(out); free(ref);
}

/* ---- spektrafilm_yvv_row_4c (host twin of the kernel's serial recursion) ----------------- */
static void yvv_row_ref(const float *src, float *dst, int w, int h, const float B[4],
                        const float B2[4], const float B3[4])
{
  for(int row = 0; row < h; row++)
    for(int c = 0; c < 4; c++)
    {
      const float *s = src + (size_t)row * w * 4;
      float *d = dst + (size_t)row * w * 4;
      float w1 = s[c], w2 = w1, w3 = w1;
      for(int j = 0; j < w; j++)
      {
        const float v = w1 + fmaf(B[c], s[4 * j + c] - w1, fmaf(B2[c], w2 - w1, B3[c] * (w3 - w1)));
        d[4 * j + c] = v; w3 = w2; w2 = w1; w1 = v;
      }
      float v1 = w1, v2 = v1, v3 = v1;
      for(int j = w - 1; j >= 0; j--)
      {
        const float v = v1 + fmaf(B[c], d[4 * j + c] - v1, fmaf(B2[c], v2 - v1, B3[c] * (v3 - v1)));
        d[4 * j + c] = v; v3 = v2; v2 = v1; v1 = v;
      }
    }
}

static void test_yvv_row(int devid, int krow)
{
  const int w = 150, h = 37; /* w > YVV_CHUNK: several chunks, ragged last chunk */
  const size_t n = (size_t)w * h * 4;
  float *src = malloc(n * 4), *out = malloc(n * 4), *ref = malloc(n * 4);
  unsigned s = 7;
  for(size_t i = 0; i < n; i++) src[i] = frand(&s);
  const float B[4] = { 0.31f, 0.27f, 0.22f, 0.5f };
  const float B2[4] = { 0.41f, 0.38f, 0.35f, 0.1f };
  const float B3[4] = { -0.12f, -0.09f, -0.07f, 0.0f };
  yvv_row_ref(src, ref, w, h, B, B2, B3);

  /* exactly what _sf_yvv_blur_cl() does */
  dt_opencl_local_buffer_t locopt = (dt_opencl_local_buffer_t){ .xoffset = 65, .xfactor = 0,
                                                                .yoffset = 0, .yfactor = 1,
                                                                .cellsize = 4 * sizeof(float),
                                                                .overhead = 0, .sizex = 8,
                                                                .sizey = 16 };
  CHECK(dt_opencl_local_buffer_opt(devid, krow, &locopt));
  const size_t row_sizes[2] = { locopt.sizex, ROUNDUP(h, locopt.sizey) };
  const size_t row_local[2] = { locopt.sizex, locopt.sizey };
  const size_t tile_bytes = (size_t)locopt.sizey * 65 * 4 * sizeof(float);
  cl_mem src_cl = dt_opencl_alloc_device_buffer(devid, n * 4);
  cl_mem tmp_cl = dt_opencl_alloc_device_buffer(devid, n * 4);
  CHECK(dt_opencl_write_buffer_to_device(devid, src, src_cl, 0, n * 4, TRUE));
  CHECK(dt_opencl_enqueue_kernel_2d_local_args(devid, krow, row_sizes, row_local, CLARG(src_cl),
                                               CLARG(tmp_cl), CLARG(w), CLARG(h), CLARG(B),
                                               CLARG(B2), CLARG(B3), CLLOCAL(tile_bytes)));
  CHECK(dt_opencl_read_buffer_from_device(devid, out, tmp_cl, 0, n * 4, TRUE));
  char name[96];
  snprintf(name, sizeof(name), "yvv_row_4c (local %dx%d)", locopt.sizex, locopt.sizey);
  compare(name, out, ref, n, 4, 0);
  dt_opencl_release_mem_object(src_cl);
  dt_opencl_release_mem_object(tmp_cl);
  free(src); free(out); free(ref);
}

/* ---- spektrafilm_scatter_combine (fma pinned) -------------------------------------------- */
static void test_scatter_combine(int devid, int kernel)
{
  const int w = 333, h = 211; /* > 64 KiB per buffer: exercises the mapped write path */
  const size_t n = (size_t)w * h * 4, bytes = n * 4;
  float *raw = malloc(bytes), *core = malloc(bytes), *tail = malloc(bytes), *out = malloc(bytes),
        *ref = malloc(bytes);
  unsigned s = 4242;
  for(size_t i = 0; i < n; i++) { raw[i] = frand(&s); core[i] = frand(&s); tail[i] = frand(&s); }
  const float s_amount = 0.37f, ws_r = 0.61f, ws_g = 0.43f, ws_b = 0.29f;
  const float ws[3] = { ws_r, ws_g, ws_b };
  for(size_t k = 0; k < (size_t)w * h; k++)
  {
    for(int c = 0; c < 3; c++)
    {
      const float r = raw[4 * k + c], co = core[4 * k + c], t = tail[4 * k + c];
      ref[4 * k + c] = fmaf(s_amount, fmaf(ws[c], t, (1.f - ws[c]) * co) - r, r);
    }
    ref[4 * k + 3] = raw[4 * k + 3];
  }
  cl_mem b[4];
  for(int i = 0; i < 4; i++) b[i] = dt_opencl_alloc_device_buffer(devid, bytes);
  CHECK(dt_opencl_write_buffer_to_device(devid, raw, b[0], 0, bytes, TRUE));
  CHECK(dt_opencl_write_buffer_to_device(devid, core, b[1], 0, bytes, TRUE));
  CHECK(dt_opencl_write_buffer_to_device(devid, tail, b[2], 0, bytes, TRUE));
  CHECK(dt_opencl_enqueue_kernel_2d_args(devid, kernel, w, h, CLARG(b[0]), CLARG(b[1]), CLARG(b[2]),
                                         CLARG(b[3]), CLARG(w), CLARG(h), CLARG(s_amount),
                                         CLARG(ws_r), CLARG(ws_g), CLARG(ws_b)));
  CHECK(dt_opencl_read_buffer_from_device(devid, out, b[3], 0, bytes, TRUE));
  compare("scatter_combine (fma)", out, ref, n, 4, 0);
  for(int i = 0; i < 4; i++) dt_opencl_release_mem_object(b[i]);
  free(raw); free(core); free(tail); free(out); free(ref);
}

/* ---- error path: wrong argument kind must be rejected, not crash -------------------------- */
static void test_bad_args(int devid, int kernel)
{
  cl_mem img = dt_opencl_alloc_device(devid, 16, 16, 16);
  const int w = 16, h = 16;
  const float sc = 1.0f;
  const int e = dt_opencl_enqueue_kernel_2d_args(devid, kernel, w, h, CLARG(img), CLARG(w), CLARG(h),
                                                 CLARG(sc));
  printf("%-26s %s  image passed where kernel wants a buffer -> %s\n", "arg kind check",
         e == CL_INVALID_ARG_VALUE ? "PASS" : "FAIL", cl_errstr(e));
  if(e != CL_INVALID_ARG_VALUE) g_fail++;
  dt_opencl_release_mem_object(img);
}

int main(int argc, char **argv)
{
  const char *spv = argc > 1 ? argv[1] : SPV_DIR "/spektrafilm.spv";
  dtvk_init_opts_t o = { .device_index = -1, .allow_cpu = 1, .validation = getenv("DTVK_VALIDATION") != NULL,
                         .headroom_mb = 256 };
  if(dtvk_init(&o) < 1)
  {
    printf("no Vulkan device: %s\n", dtvk_last_error());
    return 1;
  }
  const int devid = 0;
  printf("device: %s\n", dtvk_device_name(devid));
  if(dtvk_program_load_file(PROG_SPEKTRAFILM, spv) != CL_SUCCESS)
  {
    printf("load %s failed: %s\n", spv, dtvk_last_error());
    return 1;
  }
  /* init_global() style registration */
  const int k_lograw = dt_opencl_create_kernel(PROG_SPEKTRAFILM, "spektrafilm_lograw");
  const int k_crop = dt_opencl_create_kernel(PROG_SPEKTRAFILM, "spektrafilm_crop_out");
  const int k_yvv = dt_opencl_create_kernel(PROG_SPEKTRAFILM, "spektrafilm_yvv_row_4c");
  const int k_scatter = dt_opencl_create_kernel(PROG_SPEKTRAFILM, "spektrafilm_scatter_combine");

  test_lograw(devid, k_lograw, 37, 23);
  test_lograw(devid, k_lograw, 640, 427);
  test_crop_out(devid, k_crop);
  test_yvv_row(devid, k_yvv);
  test_scatter_combine(devid, k_scatter);
  test_bad_args(devid, k_lograw);

  dt_opencl_free_kernel(k_lograw);
  dt_opencl_free_kernel(k_crop);
  dt_opencl_free_kernel(k_yvv);
  dt_opencl_free_kernel(k_scatter);
  dtvk_cleanup();
  printf("%s (%d failure%s)\n", g_fail ? "FAILED" : "ALL PASSED", g_fail, g_fail == 1 ? "" : "s");
  return g_fail ? 1 : 0;
}
