/*
  test_basic: basic.cl kernels from the MVP stack, called the way the modules call them.
  - exposure (exposure.c): RGBA float image in -> image out, literal sampler, POD args
  - rawprepare_1f (rawprepare.c): R/UINT16 raw image read with read_imageui, R/FLOAT out,
    three __global float tables, set_kernel_args + enqueue_kernel_2d path, fma
*/
#include "dtvk_opencl.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define PROG_BASIC 2 /* programs.conf */
static int g_fail = 0;

static float frand(unsigned *s)
{
  *s = *s * 1664525u + 1013904223u;
  return (float)((*s >> 8) & 0xffffff) / 16777216.0f;
}

static void cmp(const char *name, const float *a, const float *b, size_t n)
{
  size_t exact = 0;
  double maxabs = 0;
  for(size_t i = 0; i < n; i++)
  {
    if(!memcmp(&a[i], &b[i], 4)) exact++;
    const double d = fabs((double)a[i] - b[i]);
    if(d > maxabs) maxabs = d;
  }
  const int ok = exact == n;
  printf("%-26s %s  %zu values, %zu bit-exact, max abs %.3g\n", name, ok ? "PASS" : "FAIL", n, exact, maxabs);
  if(!ok) g_fail++;
}

#define CHECK(x)                                                                                  \
  do                                                                                              \
  {                                                                                               \
    const int _e = (x);                                                                           \
    if(_e != CL_SUCCESS)                                                                          \
    {                                                                                             \
      printf("FAIL %s:%d %s -> %s %s\n", __FILE__, __LINE__, #x, cl_errstr(_e), dtvk_last_error()); \
      g_fail++;                                                                                   \
      return;                                                                                     \
    }                                                                                             \
  } while(0)

static void test_exposure(int devid, int kernel)
{
  const int width = 301, height = 199;
  const size_t n = (size_t)width * height * 4;
  float *in = malloc(n * 4), *out = malloc(n * 4), *ref = malloc(n * 4);
  unsigned s = 5;
  for(size_t i = 0; i < n; i++) in[i] = frand(&s) * 2.0f;
  const float black = 0.0123f, scale = 1.87f;
  for(size_t i = 0; i < n; i += 4)
  {
    for(int c = 0; c < 3; c++) ref[i + c] = (in[i + c] - black) * scale;
    ref[i + 3] = in[i + 3];
  }
  cl_mem dev_in = dt_opencl_copy_host_to_image(devid, in, width, height, 4 * sizeof(float));
  cl_mem dev_out = dt_opencl_alloc_device(devid, width, height, 4 * sizeof(float));
  if(!dev_in || !dev_out) { printf("FAIL alloc: %s\n", dtvk_last_error()); g_fail++; return; }
  CHECK(dt_opencl_enqueue_kernel_2d_args(devid, kernel, width, height, CLARG(dev_in), CLARG(dev_out),
                                         CLARG(width), CLARG(height), CLARG(black), CLARG(scale)));
  CHECK(dt_opencl_copy_image_to_host(devid, out, dev_out, width, height, 4 * sizeof(float)));
  cmp("exposure (basic.cl)", out, ref, n);
  dt_opencl_release_mem_object(dev_in);
  dt_opencl_release_mem_object(dev_out);
  free(in); free(out); free(ref);
}

static void test_rawprepare(int devid, int kernel)
{
  const int iw = 260, ih = 180, csx = 4, csy = 2, width = 250, height = 170, rx = 1, ry = 0;
  uint16_t *raw = malloc(sizeof(uint16_t) * iw * ih);
  float *out = malloc(sizeof(float) * width * height), *ref = malloc(sizeof(float) * width * height);
  unsigned s = 77;
  for(int i = 0; i < iw * ih; i++) raw[i] = (uint16_t)(frand(&s) * 16383.0f);
  float sub[4] = { 512.f, 510.f, 514.f, 511.f }, div[4], rdiv[4];
  for(int i = 0; i < 4; i++) { div[i] = 16383.f - sub[i]; rdiv[i] = 1.0f / div[i]; }
  for(int y = 0; y < height; y++)
    for(int x = 0; x < width; x++)
    {
      const float pix = raw[(size_t)(y + csy) * iw + (x + csx)];
      const int id = (((ry + csy + y) & 1) << 1) + ((rx + csx + x) & 1);
      const float nn = pix - sub[id];
      const float q = nn * rdiv[id];
      const float rem = fmaf(-q, div[id], nn);
      ref[(size_t)y * width + x] = fmaf(rem, rdiv[id], q);
    }
  cl_mem dev_in = dt_opencl_copy_host_to_image(devid, raw, iw, ih, sizeof(uint16_t));
  cl_mem dev_out = dt_opencl_alloc_device(devid, width, height, sizeof(float));
  cl_mem dev_sub = dt_opencl_copy_host_to_device_constant(devid, sizeof(sub), sub);
  cl_mem dev_div = dt_opencl_copy_host_to_device_constant(devid, sizeof(div), div);
  cl_mem dev_rdiv = dt_opencl_copy_host_to_device_constant(devid, sizeof(rdiv), rdiv);
  if(!dev_in || !dev_out || !dev_sub) { printf("FAIL alloc: %s\n", dtvk_last_error()); g_fail++; return; }
  /* rawprepare.c's path: set args, then enqueue_kernel_2d with ROUNDUPDWD/HT sizes */
  const size_t sizes[] = { ROUNDUPDWD(width, devid), ROUNDUPDHT(height, devid), 1 };
  CHECK(dt_opencl_set_kernel_args(devid, kernel, 0, CLARG(dev_in), CLARG(dev_out), CLARG(width),
                                  CLARG(height), CLARG(csx), CLARG(csy), CLARG(dev_sub), CLARG(dev_div),
                                  CLARG(dev_rdiv), CLARG(rx), CLARG(ry)));
  CHECK(dt_opencl_enqueue_kernel_2d(devid, kernel, sizes));
  CHECK(dt_opencl_copy_image_to_host(devid, out, dev_out, width, height, sizeof(float)));
  cmp("rawprepare_1f (u16 image)", out, ref, (size_t)width * height);
  dt_opencl_release_mem_object(dev_in);
  dt_opencl_release_mem_object(dev_out);
  dt_opencl_release_mem_object(dev_sub);
  dt_opencl_release_mem_object(dev_div);
  dt_opencl_release_mem_object(dev_rdiv);
  free(raw); free(out); free(ref);
}

int main(int argc, char **argv)
{
  const char *spv = argc > 1 ? argv[1] : SPV_DIR "/basic.spv";
  dtvk_init_opts_t o = { .device_index = -1, .allow_cpu = 1,
                         .validation = getenv("DTVK_VALIDATION") != NULL, .headroom_mb = 256 };
  if(dtvk_init(&o) < 1) { printf("no Vulkan device: %s\n", dtvk_last_error()); return 1; }
  printf("device: %s\n", dtvk_device_name(0));
  if(dtvk_program_load_file(PROG_BASIC, spv) != CL_SUCCESS)
  {
    printf("load %s failed: %s\n", spv, dtvk_last_error());
    return 1;
  }
  const int k_exposure = dt_opencl_create_kernel(PROG_BASIC, "exposure");
  const int k_raw = dt_opencl_create_kernel(PROG_BASIC, "rawprepare_1f");
  test_exposure(0, k_exposure);
  test_rawprepare(0, k_raw);
  dt_opencl_free_kernel(k_exposure);
  dt_opencl_free_kernel(k_raw);
  dtvk_cleanup();
  printf("%s (%d failure%s)\n", g_fail ? "FAILED" : "ALL PASSED", g_fail, g_fail == 1 ? "" : "s");
  return g_fail ? 1 : 0;
}
