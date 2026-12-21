# Vulkan shim for darktable's dt_opencl_* layer: design

Goal: modules' existing `process_cl()` code runs unchanged on the phone GPU. Kernels are
darktable's .cl files compiled offline by clspv to Vulkan SPIR-V; this shim implements the
dt_opencl_* surface (API_SURFACE.md: 40 entry points for the MVP stack, 12 for spektrafilm)
on Vulkan compute. Everything below marked "done" is in `src/` and tested on lavapipe.

## 1. Compile side (clspv), what the shim assumes

- One .spv per programs.conf file, loaded by program id: `dtvk_program_load_file(43, ".../spektrafilm.spv")`.
  Same `-I data/kernels` and `-D` set opencl.c uses (`-DUNKNOWN=1 -DDT_OPENCL_FAST=0` for now;
  per vendor defines later).
- Required clspv flags: `--fp64=0` (see section 9). Recommended: keep the default POD
  placement (push constants when they fit in 128 bytes, else a clustered UBO/SSBO); the shim
  supports all three.
- clspv default layout (observed with 709972b): kernel arguments in descriptor set 1,
  bindings in argument order (dead args get no binding); literal samplers in set 0
  (basic.spv: bindings 0..2 for masks 0x10, 0x12, 0x22 = samplerA, sampleri, samplerf);
  workgroup size as spec constants 0/1/2; each `__local` kernel arg as its own spec constant
  (array length) starting at 3.
- Reflection: clspv embeds `NonSemantic.ClspvReflection.N` extended instructions. done:
  `dtvk_reflect.c` reads them directly from the module (no sidecar descriptor map):
  - `Kernel(fn, name, nargs, flags, attrs)` gives the entry point name and arg count.
  - `ArgumentStorageBuffer/Uniform/SampledImage/StorageImage(kernel, ordinal, set, binding)`
  - `ArgumentPodPushConstant(kernel, ordinal, offset, size)`: POD bytes go at `offset` in
    the push constant block. float4 args (spektrafilm's B/B2/B3) are 16 byte aligned.
  - `ArgumentPodStorageBuffer/PodUniform(kernel, ordinal, set, binding, offset, size)`: all
    POD args of the kernel share one buffer binding.
  - `ArgumentWorkgroup(kernel, ordinal, spec_id, elem_size)`: CLLOCAL(bytes) becomes
    spec constant `spec_id` = bytes / elem_size.
  - `SpecConstantWorkgroupSize(x, y, z)`, `PushConstantGlobalSize/RegionOffset/NumWorkgroups/
    GlobalOffset/EnqueuedLocalSize/RegionGroupOffset(offset, size)`: module scope values the
    shim fills at dispatch (global size, zero offsets, group counts, local size).
  - `LiteralSampler(set, binding, mask)`: OpenCL sampler bits, turned into immutable
    VkSamplers in the set layout.
  - `ConstantDataStorageBuffer/Uniform(set, binding, hexdata)`: program scope `__constant`
    arrays if clspv is told to put them in a buffer; the shim creates and fills the buffer at
    program load.
  - `PropertyRequiredWorkgroupSize(kernel, x, y, z)`: overrides the local size.
- The reflection instructions are stripped before vkCreateShaderModule (done), so drivers
  without VK_KHR_shader_non_semantic_info still accept the module. Offline alternative:
  `spirv-opt --strip-nonsemantic` plus a sidecar file, if load time ever matters.

## 2. Device and queue selection

- Vulkan 1.1 instance (Android 9+ baseline), pick the integrated GPU (phones have one), one
  queue from the first family with COMPUTE. done.
- Enable every feature clspv output may need that the device has: shaderInt16, shaderInt64,
  shaderInt8 + storageBuffer8BitAccess (VK_KHR_shader_float16_int8, VK_KHR_8bit_storage),
  16 bit storage, variablePointers + variablePointersStorageBuffer,
  shaderStorageImageWriteWithoutFormat / ReadWithoutFormat. Never robustBufferAccess (cost,
  and darktable kernels bounds check). done.
- At program load we should also check the module's OpCapability list against enabled
  features and refuse the program (CPU fallback for those modules) with a clear message,
  instead of letting vkCreateShaderModule or the driver fail. Not done yet.
- Capabilities the MVP programs declare today (from phase0/spv): Int8 (demosaic other/vng/
  rcd/amaze, capture, basic, blendop), Int16 (spektrafilm, colorspaces, basic, blendop),
  Int64 (basic), VariablePointers full (demosaic vng, rcd, amaze), Float64 (basic, blendop,
  fixed by `--fp64=0`).
- One logical device = darktable devid 0. Multi device is pointless on phones.

## 3. Memory objects

`cl_mem` is a `struct dtvk_mem_t *` (opaque to modules, which only pass it around).

Buffers (`alloc_device_buffer`, `copy_host_to_device_constant`): done.
- One VkBuffer with STORAGE | UNIFORM | TRANSFER_SRC | TRANSFER_DST usage.
- Memory type preference: DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT (every Adreno/Mali/
  PowerVR/Xclipse heap offers it), then DEVICE_LOCAL, then HOST_VISIBLE. Host visible buffers
  stay persistently mapped, so reads and large writes are a memcpy after a fence wait, with no
  staging copy.
- `copy_host_to_device_constant` is just a buffer: clspv maps `__constant` pointer args to
  storage buffers by default (spektrafilm's `mats` table included), so there is no 64 KiB
  constant limit to emulate. If we ever pass `-constant-args-ubo`, the reflection says UBO and
  the same VkBuffer is bound as a uniform buffer (maxUniformBufferRange is often 64 KiB on
  phones: that is the reason not to use the flag for big LUTs).

Images (`alloc_device`, `copy_host_to_image`, `duplicate_image`): done.
- bpp to format: 16 -> R32G32B32A32_SFLOAT, 8 -> R32G32_SFLOAT, 4 -> R32_SFLOAT,
  2 -> R16_UINT, 1 -> R8_UINT (same guess as opencl.c).
- Optimal tiling, usage SAMPLED | STORAGE | TRANSFER_SRC | TRANSFER_DST (dropping any the
  format does not support for optimal tiling), transitioned once to VK_IMAGE_LAYOUT_GENERAL
  and kept there. darktable images are CL_MEM_READ_WRITE and the same image is read as
  `read_only image2d_t` (sampled) in one kernel and written as `write_only` (storage) in the
  next, so GENERAL avoids per dispatch layout transitions. On tile based mobile GPUs GENERAL
  costs little for compute only images.
- One VkImageView per image, used for both sampled and storage descriptors.
- RGBA32F linear filtering is optional in Vulkan (VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_
  LINEAR_BIT) and missing on many Mali drivers. darktable's `samplerf` (linear) is used
  by exactly one kernel, basic.cl `clip_rotate_bilinear` (crop/rotate, not in the MVP stack). Plan: check the format feature at
  init; where linear is missing, either compile those kernels with a manual bilinear (a
  `read_imagef` override header for clspv) or fall back to CPU for that module. Nearest
  sampling (`sampleri`, `samplerA`, `samplerc`) works everywhere.
- `CLK_ADDRESS_CLAMP` (samplerc) maps to CLAMP_TO_BORDER with transparent black, which matches
  OpenCL for CL_RGBA.

Release: `dt_opencl_release_mem_object` defers destruction until the current command buffer
has completed (OpenCL semantics: release is safe while commands using the object are
queued). done.

## 4. Kernels, arguments, pipelines

- `dt_opencl_create_kernel(prog, name)` records (prog, name) and returns a global index, as
  darktable does. done. On first use (`kernel_check`, darktable's `_check_kernel`) the shim
  finds the entry point's reflection and builds descriptor set layouts (args + module
  literal samplers + constant data buffers, immutable samplers) and the pipeline layout with
  one push constant range sized to the kernel's POD + module push constants. done.
- `set_kernel_args` / the `*_args` enqueue variants store raw (size, bytes) per argument
  index, exactly what CLWRAP delivers. Interpretation is deferred to dispatch, where the
  reflection says what each ordinal is: done.
  - buffer/UBO/image ordinal: bytes are a `cl_mem`; size must be sizeof(cl_mem), and the
    object must be a buffer or an image as required (CL_INVALID_ARG_VALUE otherwise,
    tested). NULL gets a dummy buffer/image (Vulkan has no null descriptors without
    VK_EXT_robustness2).
  - POD push constant ordinal: copied to `offset` in a 128 byte push constant block.
  - POD SSBO/UBO ordinal: copied into a per dispatch slice of a 4 MiB host visible ring
    buffer, bound with that offset.
  - local ordinal: size becomes the spec constant.
  - args clspv removed as dead have no reflection entry and are ignored.
- Pipelines are specialized on (local size x/y/z, every `__local` length). Cached per kernel
  (8 entries, LRU). Typical darktable use is one or two local sizes per kernel. The cache
  should sit on a VkPipelineCache persisted to disk to replace opencl.c's md5 binary cache
  (next step); pipeline creation from big modules like basic.spv (1.2 MB) is the main cold
  start cost on phones.

## 5. Dispatch

- Global size: whatever darktable passes (enqueue_kernel_2d_args already rounds with
  ROUNDUPDWD/HT, 16 here). done.
- Local size when darktable passes NULL: largest power of two per dimension that divides the
  global size, starting at 16x16 (2D) or 256 (1D), shrunk to maxComputeWorkGroupInvocations.
  Explicit local sizes (from `dt_opencl_local_buffer_opt`) are used as given. done.
- Group count = ceil(global / local); darktable kernels bounds check `x >= width`, and
  module scope push constants report the real global size. Kernels written assuming an
  exact OpenCL NDRange that is not a multiple of the local size (none found in the MVP
  set) would need region splitting: dispatch the bulk, then the remainder strip with a
  second pipeline whose spec constants give the smaller local size and whose
  `PushConstantRegionOffset` points at the strip. clspv emits exactly the push constants
  needed for that. Not done.
- `dt_opencl_local_buffer_opt`: same algorithm as opencl.c on top of
  maxComputeWorkGroupSize, maxComputeWorkGroupInvocations and maxComputeSharedMemorySize.
  `get_kernel_work_group_size` returns maxComputeWorkGroupInvocations (Vulkan has no per
  pipeline limit). done, tested with spektrafilm's YvV row pass (8x16 tile).

## 6. Synchronization and command buffers

- done (phase 1): one recording command buffer. Every enqueue (dispatch, copy, fill, small
  buffer update) is recorded with a full COMPUTE|TRANSFER -> COMPUTE|TRANSFER|HOST memory
  barrier after it. In order OpenCL queue semantics are preserved trivially.
- `dt_opencl_finish`, blocking reads, large writes into a mapped buffer, staging transfers:
  submit, wait on a fence, recycle descriptor pool, POD ring, deferred frees.
- Small aligned buffer writes (<= 64 KiB) use vkCmdUpdateBuffer in stream, no wait. That
  covers spektrafilm's per blur Gaussian weight uploads, which otherwise would force a sync
  per blur.
- Pixelpipe granularity: darktable synchronizes per module unless async mode is on
  (`finish_sync_pipe`). One command buffer per pixelpipe node falls out naturally: module
  process_cl records N dispatches, the pipe calls finish_sync_pipe, we submit. spektrafilm's
  explicit `dt_opencl_finish` between cascaded YvV passes keeps each submission short, which
  also matters for mobile GPU watchdogs (Android kills long submissions after a few
  seconds on some drivers): keep it.
- Next: hazard tracking. Track per cl_mem "last written by command n"; emit a barrier only
  when a command reads or writes something written since the last barrier. Dispatch chains
  in spektrafilm are mostly dependent, so the win is mostly on independent table uploads and
  copies. Lower priority than pipeline cache and allocator.
- Events and profiling: `events_reset/flush` keep darktable's contract (flush returns the
  sticky error of the run). For `-d perf` style timing, write VK timestamps
  (vkCmdWriteTimestamp, one query pair per dispatch, names from the kernel registry) and read
  them at flush; needs timestampComputeAndGraphics. Not done.

## 7. Host <-> device copies

- Images: always through a host visible staging buffer (grown on demand) with
  vkCmdCopyBufferToImage / ImageToBuffer; origin/region/rowpitch handled by packing rows on
  the host side. done. Phones are unified memory, so the copy is a GPU side relayout into
  optimal tiling, not a bus transfer.
- Buffers: memcpy into the persistently mapped allocation after waiting for the queue,
  vkCmdUpdateBuffer for small writes, staging only if the device has no host visible device
  local type. done.
- `blocking == FALSE` is treated as blocking for now. darktable's non blocking image reads
  in pixelpipe_hb.c would become a fence plus deferred memcpy; only worth it once the rest
  is fast.
- Pipe input: `copy_host_to_image` per pixelpipe run. Later, for the preview pipe, keep the
  demosaiced input resident between runs (darktable already caches pipe buffers on the CPU
  side; mirroring that on the GPU saves the biggest upload).

## 8. Memory budget and tiling on phones

- Unified memory: the GPU heap is system RAM. Vulkan reports a device local heap of roughly
  RAM size; Android's low memory killer kills the app long before that. Budget = largest
  device local heap minus headroom (600 MB default, darktable's DT_OPENCL_DEFAULT_HEADROOM),
  and we should also cap it to a fraction of physical RAM (darktable's unified_fraction idea,
  25 to 40 percent on an 8 to 12 GB phone) and use VK_EXT_memory_budget when present. done
  (simple version: heap minus headroom); fraction cap and memory_budget not done.
- `get_device_available` returns the budget, `image_fits_device` compares the module's tiling
  factors against it, so darktable's own tiling (tiling.c, `write_host_to_image_raw` /
  `read_host_from_image_raw` with origin/region) takes over for big exports. Both raw calls
  are implemented.
- One VkDeviceMemory per object is wrong for production (maxMemoryAllocationCount is 4096 on
  most Android drivers and each allocation is slow). Next: a simple arena allocator per size
  class, or VMA (C++, but has a C API).
- spektrafilm allocates 4 full float4 work buffers plus row temporaries plus ~20 LUT tables
  (3D PCHIP tables at 33^3 x 3 floats). For a 24 MP preview at full resolution that is
  ~1.5 GB: the preview pipe on a phone must run at screen resolution (darktable already does
  this for the preview), and exports will tile.

## 9. Precision and spektrafilm parity

spektrafilm is built with `-fno-fast-math -ffp-contract=off` on the host
(src/CMakeLists.txt SPEKTRA_FP_CONTRACT_FLAGS) and `#pragma OPENCL FP_CONTRACT OFF` plus
explicit `fma()` in the kernel, because grain_poisson's inverse CDF turns a 1 ULP difference
into a whole grain quantum. What happens on the Vulkan path:

- **Contraction.** clspv honors the pragma: spektrafilm.spv carries 856 `NoContraction`
  decorations on its FMul/FAdd. Vulkan drivers must not fuse decorated operations. Verified
  bit-exact on lavapipe; must be re-verified on Adreno and Mali (both have had bugs here in
  the past). The parity tests in `test/` are designed for exactly this.
- **Explicit fma().** clspv does not emit GLSL.std.450 Fma (which Vulkan only specifies as
  "inherited from OpFMul followed by OpFAdd", i.e. may be unfused). Instead it links libclc's
  software fma: a ~460 instruction integer routine per call. Result is correctly rounded,
  hence bit-exact with the host's `fmaf` (tests pass at 0 ULP), but it is slow, and it sits
  in spektrafilm's YvV inner loop and every matrix multiply. Plan: build two variants of
  spektrafilm.spv, default and `--use-native-builtins=fma`; at init run a probe kernel with
  inputs where fused and unfused results differ; if the device's native Fma is single
  rounding (expected on Adreno 6xx+, Mali Valhall), load the native variant, otherwise the
  software one. Parity stays exact either way; only speed changes.
- **Division and sqrt.** Vulkan allows 2.5 ULP division and loose sqrt. darktable already
  routes the parity critical ones through `fp32_div()` / `sqrt_refined()` (grain.h
  GRAIN_DIV/GRAIN_SQRT), and log/exp through grain_log2f/grain_exp2f built from + - * /, so
  the precision of OpenCL builtins does not reach the grain sampler. spektrafilm.spv contains
  no GLSL Log/Exp/Pow ext insts at all (only floor, min/max, trunc, clamp, which are exact,
  and 2 Sqrt, reached through sqrt_refined(), which in the DT_OPENCL_FAST=0 build of
  common.h corrects the hardware result with fma steps; verify on device).
  Corollary: always compile spektrafilm.cl with `-DDT_OPENCL_FAST=0` (phase0 does). With
  DT_OPENCL_FAST=1 common.h turns fp32_div/sqrt_refined into plain `/` and `sqrt`, and
  parity is gone.
- **Denormals and rounding.** Vulkan float32 denorm behavior is implementation defined
  unless VK_KHR_shader_float_controls says otherwise (Mali flushes, Adreno varies). OpenCL
  devices are usually also FTZ for float. Host spektrafilm math does not flush. If a parity
  test shows denormal sized differences, compile with clspv `--rounding-mode-rte=32` and
  check `shaderDenormPreserveFloat32` in float controls properties; otherwise accept and
  document.
- **RelaxedPrecision / fp16.** clspv does not emit RelaxedPrecision (0 in spektrafilm.spv)
  and darktable kernels use no half. Do not enable `--cl-native-math` or
  `-cl-fast-relaxed-math` for spektrafilm, ever. For other modules relaxed math is a later,
  per module performance experiment, gated by image diff tests.
- **CPU engine is double, GPU is float.** spektrafilm.cl's header says GPU vs CPU differ by
  ~1e-3 by design (validated with POCL). The parity target for the shim is therefore
  "Vulkan output == OpenCL/POCL output" bit-exact, not "== CPU". The test harness uses the
  kernel's own float host twins (grain.h compiled as C) for that reason.

## 10. Integration with darktable

Two options, in order of preference:

1. **Backend inside opencl.c (recommended).** Keep `HAVE_OPENCL`, keep opencl.h's public
   API and the `dt_opencl_t` / `dt_opencl_device_t` structs (modules read
   `darktable.opencl->blendop` etc., `dev[devid].max_image_width/height`, `used_available`,
   `cname`; see API_SURFACE.md), but compile a `opencl_vk.c` instead of `opencl.c` on
   Android: device init fills those fields from Vulkan limits, program loading reads
   `<kerneldir>/spv/<file>.spv` by the programs.conf id instead of building .cl, and every
   other function is this library. `<CL/cl.h>` is replaced by the type and constant subset in
   `dtvk_opencl.h` (no ICD, no dlopencl). All module code, tiling.c, pixelpipe_hb.c and the
   common helpers compile unchanged.
2. Link this library as a fake OpenCL ICD (implement clCreateBuffer etc.). Rejected: twice
   the surface (darktable uses ~40 cl* entry points inside opencl.c, plus program building
   and info queries), and the CL program/kernel model does not map to offline SPIR-V as
   cleanly as darktable's own registry does.

## 11. Known gaps vs the MVP surface (40 entry points)

Implemented in some form: all 40. Simplified: lock/unlock_device (no priorities),
finish_sync_pipe (always syncs), events_* (no per event status or timing),
image_fits_device (no cpu_factor/overlap), fill_image (host path, float formats only),
dump_pipe_pfm (writes a PFM when DTVK_DUMP_DIR is set; darktable's version picks its own
directory and naming), read/write with `blocking == FALSE` (treated as blocking).
