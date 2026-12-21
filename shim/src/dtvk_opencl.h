/*
  dtvk_opencl.h: darktable's dt_opencl_* wrapper surface implemented on Vulkan compute.

  Signatures match darktable master src/common/opencl.h (022da78) so module process_cl()
  code compiles unchanged against this header. cl_mem is an opaque shim object; the CL types
  and error constants modules use are provided here (no OpenCL ICD or headers needed).

  Standalone build: no glib. Inside darktable the dt_opencl_t / dt_opencl_device_t structs
  stay darktable's (see DESIGN.md "integration"); this library keeps its own device state.
*/
#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ---- CL types and constants that darktable code touches -------------------------------- */
#ifndef DTVK_NO_CL_TYPES
typedef int32_t cl_int;
typedef uint32_t cl_uint;
typedef uint64_t cl_ulong;
typedef float cl_float;
typedef struct dtvk_mem_t *cl_mem;

#define CL_SUCCESS 0
#define CL_DEVICE_NOT_FOUND -1
#define CL_DEVICE_NOT_AVAILABLE -2
#define CL_MEM_OBJECT_ALLOCATION_FAILURE -4
#define CL_OUT_OF_RESOURCES -5
#define CL_OUT_OF_HOST_MEMORY -6
#define CL_IMAGE_FORMAT_NOT_SUPPORTED -10
#define CL_INVALID_VALUE -30
#define CL_INVALID_DEVICE -33
#define CL_INVALID_MEM_OBJECT -38
#define CL_INVALID_IMAGE_SIZE -40
#define CL_INVALID_BINARY -42
#define CL_INVALID_PROGRAM -44
#define CL_INVALID_KERNEL_NAME -46
#define CL_INVALID_KERNEL -48
#define CL_INVALID_ARG_INDEX -49
#define CL_INVALID_ARG_VALUE -50
#define CL_INVALID_ARG_SIZE -51
#define CL_INVALID_KERNEL_ARGS -52
#define CL_INVALID_WORK_DIMENSION -53
#define CL_INVALID_WORK_GROUP_SIZE -54
#define CL_INVALID_OPERATION -59
#define CL_FLT_MAX 340282346638528859811704183484516925440.0f
#endif

#ifndef TRUE
#define TRUE 1
#define FALSE 0
#endif
#ifndef DTVK_HAVE_GBOOLEAN
typedef int gboolean;
#endif

/* darktable pseudo error codes */
#define DT_OPENCL_DEFAULT_ERROR -999
#define DT_OPENCL_SYSMEM_ALLOCATION -998
#define DT_OPENCL_PROCESS_CL -997
#define DT_OPENCL_NODEVICE -996

#define DT_OPENCL_MAX_PROGRAMS 256
#define DT_OPENCL_MAX_KERNELS 512
#define DTVK_MAX_DEVICES 4

#define CLIMG_ORIGIN NULL
#define ROUNDUP(a, n) ((a) % (n) == 0 ? (a) : ((a) / (n) + 1) * (n))
#define ROUNDUPDWD(a, b) dt_opencl_dev_roundup_width(a, b)
#define ROUNDUPDHT(a, b) dt_opencl_dev_roundup_height(a, b)

/* argument wrapping, identical to darktable */
#define CLWRAP(size, ptr) (const size_t)0xF111E8, (const size_t)size, (const void *)ptr
#define CLARG(arg) CLWRAP(sizeof(arg), &arg)
#define CLARGINT(arg) CLWRAP(sizeof(int), &((int){ arg }))
#define CLARGFLOAT(arg) CLWRAP(sizeof(float), &((float){ arg }))
#define CLARRAY(num, arg) CLWRAP(num * sizeof(*arg), arg)
#define CLFLARRAY(num, arg) CLWRAP(num * sizeof(float), arg)
#define CLLOCAL(arg) CLWRAP(arg, NULL)

typedef enum dt_opencl_tilemode_t
{
  DT_OPENCL_NO_TILING,
  DT_OPENCL_FAST_TILING,
  DT_OPENCL_TILING,
  DT_OPENCL_FALLBACK,
} dt_opencl_tilemode_t;

typedef struct dt_opencl_local_buffer_t
{
  const int xoffset;
  const int xfactor;
  const int yoffset;
  const int yfactor;
  const size_t cellsize;
  const size_t overhead;
  int sizex;
  int sizey;
} dt_opencl_local_buffer_t;

#include "dtvk_core.h"

/* ---- darktable surface (same signatures as src/common/opencl.h) ------------------------- */
gboolean dt_opencl_finish(const int devid);
gboolean dt_opencl_finish_sync_pipe(const int devid, const int pipetype);
int dt_opencl_lock_device(const int pipetype);
void dt_opencl_unlock_device(const int dev);
int dt_opencl_create_kernel(const int program, const char *name);
void dt_opencl_free_kernel(const int kernel);
int dt_opencl_get_max_work_item_sizes(const int dev, size_t *sizes);
int dt_opencl_get_work_group_limits(const int dev, size_t *sizes, size_t *workgroupsize,
                                    unsigned long *localmemsize);
int dt_opencl_get_kernel_work_group_size(const int dev, const int kernel,
                                         size_t *kernelworkgroupsize);

#define dt_opencl_set_kernel_args(dev, kernel, num, ...) \
  dt_opencl_set_kernel_args_internal(dev, kernel, num, __VA_ARGS__, CLWRAP(SIZE_MAX, NULL))
int dt_opencl_set_kernel_args_internal(const int dev, const int kernel, int num, ...);

int dt_opencl_enqueue_kernel_2d(const int dev, const int kernel, const size_t *sizes);
int dt_opencl_enqueue_kernel_2d_with_local(const int dev, const int kernel, const size_t *sizes,
                                           const size_t *local);
#define dt_opencl_enqueue_kernel_2d_args(dev, kernel, w, h, ...) \
  dt_opencl_enqueue_kernel_2d_args_internal(dev, kernel, w, h, __VA_ARGS__, CLWRAP(SIZE_MAX, NULL))
#define dt_opencl_enqueue_kernel_2d_local_args(dev, kernel, sizes, local, ...)                 \
  dt_opencl_enqueue_kernel_2d_local_args_internal(dev, kernel, sizes, local, __VA_ARGS__,      \
                                                  CLWRAP(SIZE_MAX, NULL))
#define dt_opencl_enqueue_kernel_1d_args(dev, kernel, x, ...) \
  dt_opencl_enqueue_kernel_1d_args_internal(dev, kernel, x, __VA_ARGS__, CLWRAP(SIZE_MAX, NULL))
int dt_opencl_enqueue_kernel_2d_args_internal(const int dev, const int kernel, const size_t w,
                                              const size_t h, ...);
int dt_opencl_enqueue_kernel_2d_local_args_internal(const int dev, const int kernel,
                                                    const size_t *sizes, const size_t *local, ...);
int dt_opencl_enqueue_kernel_1d_args_internal(const int dev, const int kernel, const size_t x, ...);
int dt_opencl_enqueue_kernel_ndim_with_local(const int dev, const int kernel, const size_t *sizes,
                                             const size_t *local, const int dimensions);

gboolean dt_opencl_is_enabled(void);
gboolean dt_opencl_running(void);

int dt_opencl_copy_image_to_host(const int devid, void *host, cl_mem image, const int width,
                                 const int height, const int bpp);
int dt_opencl_read_host_from_image_raw(const int devid, void *host, cl_mem image,
                                       const size_t *origin, const size_t *region,
                                       const int rowpitch, const gboolean blocking);
int dt_opencl_write_host_to_image(const int devid, const void *host, cl_mem image,
                                  const int width, const int height, const int bpp);
int dt_opencl_write_host_to_image_raw(const int devid, const void *host, cl_mem image,
                                      const size_t *origin, const size_t *region,
                                      const int rowpitch, const gboolean blocking);
int dt_opencl_fill_buffer(const int devid, cl_mem buffer, const size_t pts, const size_t ch,
                          const float val);
int dt_opencl_fill_image(const int devid, cl_mem image, const size_t *orig, const size_t *area,
                         const float val);
void *dt_opencl_copy_host_to_image(const int devid, void *host, const int width, const int height,
                                   const int bpp);
void *dt_opencl_copy_host_to_device_constant(const int devid, const size_t size, void *host);
int dt_opencl_enqueue_copy_image(const int devid, const cl_mem src, cl_mem dst,
                                 const size_t *orig_src, const size_t *orig_dst,
                                 const size_t *region);
void *dt_opencl_alloc_device(const int devid, const int width, const int height, const int bpp);
int dt_opencl_enqueue_copy_image_to_buffer(const int devid, const cl_mem src_image, cl_mem dst_buffer,
                                           const size_t *origin, const size_t *region,
                                           const size_t offset);
int dt_opencl_enqueue_copy_buffer_to_image(const int devid, const cl_mem src_buffer, cl_mem dst_image,
                                           const size_t offset, const size_t *origin,
                                           const size_t *region);
int dt_opencl_enqueue_copy_buffer_to_buffer(const int devid, const cl_mem src_buffer,
                                            cl_mem dst_buffer, const size_t srcoffset,
                                            const size_t dstoffset, const size_t size);
int dt_opencl_read_buffer_from_device(const int devid, void *host, cl_mem buffer,
                                      const size_t offset, const size_t size,
                                      const gboolean blocking);
int dt_opencl_write_buffer_to_device(const int devid, void *host, cl_mem buffer,
                                     const size_t offset, const size_t size,
                                     const gboolean blocking);
void *dt_opencl_alloc_device_buffer(const int devid, const size_t size);
void dt_opencl_release_mem_object(cl_mem mem);
size_t dt_opencl_get_mem_object_size(const cl_mem mem);
int dt_opencl_get_image_width(const cl_mem mem);
int dt_opencl_get_image_height(const cl_mem mem);
int dt_opencl_get_image_element_size(const cl_mem mem);
void *dt_opencl_duplicate_image(const int devid, const cl_mem src);
void dt_opencl_dump_pipe_pfm(const char *mod, const int devid, const cl_mem img,
                             const gboolean input, const char *pipe);
dt_opencl_tilemode_t dt_opencl_image_fits_device(const int devid, const int width,
                                                 const int height, const int32_t ibpp,
                                                 const int32_t obpp, const float factor,
                                                 const float cpu_factor, const size_t overhead,
                                                 const int overlap);
cl_ulong dt_opencl_get_device_available(const int devid);
int dt_opencl_dev_roundup_width(const int size, const int devid);
int dt_opencl_dev_roundup_height(const int size, const int devid);
void dt_opencl_events_reset(const int devid);
cl_int dt_opencl_events_flush(const int devid, const gboolean reset);
cl_int dt_opencl_local_buffer_opt(const int devid, const int kernel,
                                  dt_opencl_local_buffer_t *factors);
gboolean dt_opencl_avoid_atomics(const int devid);
gboolean dt_opencl_unified_memory(const int devid);
unsigned int dt_opencl_tiling_align(const int devid);
const char *cl_errstr(cl_int error);

#ifdef __cplusplus
}
#endif
