/*
  dtvk_core.h: dtvk specific API (device setup, program registration), shared by the
  standalone shim (dtvk_opencl.h) and the darktable backend (src/common/dtvk/opencl_dtvk.c).
  No CL types here.
*/
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct dtvk_init_opts_t
{
  int device_index;      // -1: pick best (discrete > integrated > virtual > cpu)
  int allow_cpu;         // allow lavapipe/swiftshader (tests, x86 host runs)
  int validation;        // enable VK_LAYER_KHRONOS_validation if present
  size_t headroom_mb;    // memory kept free for the OS and other apps (default 600)
} dtvk_init_opts_t;

typedef struct dtvk_device_info_t
{
  char name[320];
  int is_cpu;                 // lavapipe / swiftshader
  int unified_memory;         // a DEVICE_LOCAL|HOST_VISIBLE memory type exists
  uint32_t vendor_id;
  uint64_t heap_size;         // largest device local heap
  uint64_t max_alloc;         // maxMemoryAllocationSize (or heap size)
  uint32_t max_image_dim;     // maxImageDimension2D
  uint32_t max_wg_invocations;
  uint32_t max_wg_size[3];
  uint32_t max_shared_mem;
  uint32_t max_push_constants;
} dtvk_device_info_t;

/** returns number of usable devices (0 or 1 for now), negative on error */
int dtvk_init(const dtvk_init_opts_t *opts);
void dtvk_cleanup(void);
/** write the Vulkan pipeline cache to $DTVK_PIPELINE_CACHE if new pipelines were built */
void dtvk_save_pipeline_cache(void);
/** pipelines compiled since dtvk_init (cold vs warm diagnostics) */
int dtvk_pipelines_created(void);
int dtvk_get_device_info(int devid, dtvk_device_info_t *info);
const char *dtvk_device_name(int devid);
/** memory budget used by the alloc functions (darktable: dev[].used_available) */
void dtvk_set_budget(size_t bytes);
/** register the SPIR-V for a programs.conf program id (copied). Returns 0 (CL_SUCCESS). */
int dtvk_program_load_spirv(int prog, const uint32_t *words, size_t nwords);
int dtvk_program_load_file(int prog, const char *path);
/** remember a .spv path for a program id; loaded on first use of one of its kernels */
int dtvk_program_set_path(int prog, const char *path);
/** last error text from the shim (thread local) */
const char *dtvk_last_error(void);
/** submit pending work and wait; returns the sticky error of the queue (0 if fine) */
int dtvk_sync(int reset_err);
/** number of dispatches recorded since dtvk_init (diagnostics) */
uint64_t dtvk_dispatch_count(void);

#ifdef __cplusplus
}
#endif
