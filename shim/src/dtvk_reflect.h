/*
  dtvk_reflect: parse clspv's NonSemantic.ClspvReflection.N instructions out of a SPIR-V
  module. Pure C11, no Vulkan dependency, so it can be unit tested and reused by tools.
*/
#pragma once
#include <stddef.h>
#include <stdint.h>

#define DTVK_MAX_ARGS 64
#define DTVK_MAX_LITSAMPLERS 16
#define DTVK_MAX_CONSTDATA 4

typedef enum dtvk_argkind_t
{
  DTVK_ARG_UNSET = 0,
  DTVK_ARG_BUFFER,          // __global / __constant pointer -> storage buffer
  DTVK_ARG_UBO,             // __constant pointer with -constant-args-ubo -> uniform buffer
  DTVK_ARG_POD_PUSH,        // POD arg in the push constant block
  DTVK_ARG_POD_SSBO,        // POD arg in a storage buffer (clustered)
  DTVK_ARG_POD_UBO,         // POD arg in a uniform buffer (clustered)
  DTVK_ARG_SAMPLED_IMAGE,   // read_only image2d_t
  DTVK_ARG_STORAGE_IMAGE,   // write_only / read_write image2d_t
  DTVK_ARG_SAMPLER,         // sampler_t kernel argument (darktable never does this)
  DTVK_ARG_LOCAL,           // __local pointer -> workgroup array sized by spec constant
} dtvk_argkind_t;

typedef struct dtvk_arginfo_t
{
  dtvk_argkind_t kind;
  uint32_t set, binding;    // descriptor kinds
  uint32_t offset, size;    // POD kinds
  uint32_t spec_id, elem_size; // LOCAL
  char name[48];
} dtvk_arginfo_t;

typedef struct dtvk_litsampler_t
{
  uint32_t set, binding, mask; // mask = OpenCL sampler bitfield (CLK_*)
} dtvk_litsampler_t;

typedef struct dtvk_constdata_t
{
  uint32_t set, binding;
  int is_ubo;
  uint8_t *data;
  size_t size;
} dtvk_constdata_t;

// module scope push constants (offset, size) or -1
typedef struct dtvk_modpc_t
{
  int global_offset[2], enqueued_local_size[2], global_size[2], region_offset[2],
      num_workgroups[2], region_group_offset[2];
} dtvk_modpc_t;

typedef struct dtvk_kinfo_t
{
  char name[96];
  uint32_t decl_id;
  int nargs;
  dtvk_arginfo_t args[DTVK_MAX_ARGS];
  uint32_t reqd_wg[3]; // 0 if none
} dtvk_kinfo_t;

typedef struct dtvk_reflection_t
{
  int revision;
  int nkernels;
  dtvk_kinfo_t *kernels;
  int nlit;
  dtvk_litsampler_t lit[DTVK_MAX_LITSAMPLERS];
  int nconst;
  dtvk_constdata_t constdata[DTVK_MAX_CONSTDATA];
  int has_wg_spec;
  uint32_t wg_spec[3]; // spec ids for workgroup size x/y/z
  int work_dim_spec;   // -1 if none
  int global_offset_spec[3];
  dtvk_modpc_t pc;
  uint32_t pc_size;    // max(offset+size) over all push constants of all kernels
  char error[160];
} dtvk_reflection_t;

/** parse; returns 0 on success. words must stay valid only during the call. */
int dtvk_reflect_parse(const uint32_t *words, size_t nwords, dtvk_reflection_t *out);
void dtvk_reflect_free(dtvk_reflection_t *r);
const dtvk_kinfo_t *dtvk_reflect_find(const dtvk_reflection_t *r, const char *name);
/** push constant bytes used by one kernel (its POD args + module scope push constants) */
uint32_t dtvk_reflect_kernel_pc_size(const dtvk_reflection_t *r, const dtvk_kinfo_t *k);
const char *dtvk_argkind_name(dtvk_argkind_t k);
