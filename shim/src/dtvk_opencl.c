/*
  dtvk_opencl.c: darktable dt_opencl_* surface on Vulkan compute (single device, phase 1).

  Model (details in DESIGN.md):
  - one VkDevice/queue; one recording command buffer; every enqueue_* records into it with a
    full compute/transfer memory barrier after each command; finish/blocking reads submit
    and wait on a fence, then recycle descriptor pool, POD ring and deferred frees.
  - cl_mem is a dtvk_mem_t: VkBuffer (host visible + device local when the device offers it,
    which is every phone GPU) or VkImage (optimal tiling, kept in VK_IMAGE_LAYOUT_GENERAL).
  - kernels: dt_opencl_create_kernel only records (program, name) like darktable does; the
    VkPipelineLayout is built lazily from clspv reflection, pipelines are cached per
    (local size, __local sizes) because both are specialization constants.
*/
#define _GNU_SOURCE
#ifdef DTVK_IN_DARKTABLE
/* built inside darktable: types and prototypes come from darktable's own opencl.h
   (Khronos CL headers for cl_mem etc.), cl_mem points at our struct _cl_mem */
#include "common/darktable.h"
#include "common/opencl.h"
#include "common/dtvk/dtvk_core.h"
#include "common/dtvk/dtvk_reflect.h"
#define dtvk_mem_t _cl_mem
#include <glib/gstdio.h>
#define DTVK_FOPEN g_fopen /* darktable poisons fopen */
#else
#define DTVK_FOPEN fopen
#include "dtvk_opencl.h"
#include "dtvk_reflect.h"
#endif

#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

#define DTVK_MAX_PIPES 8
#define DTVK_POD_RING (4u << 20)
#define DTVK_MAX_SETS 4

/* ------------------------------------------------------------------------------------------ */
static __thread char g_err[256];
const char *dtvk_last_error(void) { return g_err; }
static int g_verbose = 0;
static uint64_t g_ndispatch = 0;
uint64_t dtvk_dispatch_count(void) { return g_ndispatch; }
#ifdef DTVK_IN_DARKTABLE
#define ERR(...)                                              \
  do                                                          \
  {                                                           \
    snprintf(g_err, sizeof(g_err), __VA_ARGS__);              \
    dt_print(DT_DEBUG_OPENCL, "[dtvk] %s", g_err);            \
  } while(0)
#else
#define ERR(...)                                              \
  do                                                          \
  {                                                           \
    snprintf(g_err, sizeof(g_err), __VA_ARGS__);              \
    if(g_verbose) fprintf(stderr, "[dtvk] %s\n", g_err);      \
  } while(0)
#endif
#ifdef DTVK_IN_DARKTABLE
#define LOG(fmt, ...) dt_print(DT_DEBUG_OPENCL, "[dtvk] " fmt, __VA_ARGS__)
#else
#define LOG(fmt, ...) do { if(g_verbose) fprintf(stderr, "[dtvk] " fmt "\n", __VA_ARGS__); } while(0)
#endif

struct dtvk_mem_t
{
  int is_image;
  VkBuffer buf;
  VkImage img;
  VkImageView view;
  VkDeviceMemory memory;
  void *mapped;
  size_t size;
  int width, height, bpp;
  VkFormat fmt;
  struct dtvk_mem_t *next_free;
  size_t alloc_size; // bytes added to g.used_mem
};

typedef struct pipe_entry_t
{
  VkPipeline pipe;
  uint32_t key[3 + DTVK_MAX_ARGS];
  int nkey;
} pipe_entry_t;

typedef struct kstate_t
{
  int used;
  int prog;
  char name[96];
  // lazily built
  int built, broken;
  const dtvk_kinfo_t *ki;
  VkDescriptorSetLayout dsl[DTVK_MAX_SETS];
  int nsets;
  VkPipelineLayout layout;
  uint32_t pc_size;
  pipe_entry_t pipes[DTVK_MAX_PIPES];
  int npipes;
  // current args (raw, as passed through CLWRAP)
  struct
  {
    int set;
    size_t size;
    int is_local;
    uint8_t val[256];
  } arg[DTVK_MAX_ARGS];
} kstate_t;

typedef struct prog_t
{
  int loaded;
  char *path; // lazily loaded .spv
  int load_failed;
  uint32_t *words;
  size_t nwords;
  dtvk_reflection_t refl;
  VkShaderModule module;
  VkSampler lit[DTVK_MAX_LITSAMPLERS];
  cl_mem constbuf[DTVK_MAX_CONSTDATA];
} prog_t;

typedef struct dtvk_dev_t
{
  int inited;
  pthread_mutex_t lock;
  VkInstance inst;
  VkPhysicalDevice phys;
  VkDevice dev;
  VkPipelineCache pcache;   // persistent across launches (DTVK_PIPELINE_CACHE)
  int pcache_dirty;
  int pipelines_created;
  VkQueue queue;
  uint32_t qfam;
  VkPhysicalDeviceProperties props;
  VkPhysicalDeviceMemoryProperties memprops;
  VkCommandPool cpool;
  VkCommandBuffer cmd;
  int recording;
  VkFence fence;
  VkDescriptorPool dpool;
  cl_mem staging;
  cl_mem pod_ring;
  size_t pod_used;
  cl_mem dummy_buf, dummy_img;
  struct dtvk_mem_t *deferred;
  size_t used_mem, budget;
  int unified;
  int roundup_wd, roundup_ht;
  cl_int sticky_err;
  char name[320];
  VkDeviceSize max_alloc;
  size_t peak_mem;
} dtvk_dev_t;

#ifdef PTHREAD_RECURSIVE_MUTEX_INITIALIZER_NP
static dtvk_dev_t g = { .lock = PTHREAD_RECURSIVE_MUTEX_INITIALIZER_NP };
#define DTVK_STATIC_RECURSIVE 1
#else
static dtvk_dev_t g = { 0 };
#endif
static prog_t g_prog[DT_OPENCL_MAX_PROGRAMS];
static kstate_t g_k[DT_OPENCL_MAX_KERNELS];
static int g_nk = 0;

#define LOCK() pthread_mutex_lock(&g.lock)
#define UNLOCK() pthread_mutex_unlock(&g.lock)
#define DEVOK(d) (g.inited && (d) == 0)

/* ---------------------------------------------------------------- error strings ---------- */
const char *cl_errstr(cl_int e)
{
  switch(e)
  {
    case CL_SUCCESS: return "CL_SUCCESS";
    case CL_DEVICE_NOT_AVAILABLE: return "CL_DEVICE_NOT_AVAILABLE";
    case CL_MEM_OBJECT_ALLOCATION_FAILURE: return "CL_MEM_OBJECT_ALLOCATION_FAILURE";
    case CL_OUT_OF_RESOURCES: return "CL_OUT_OF_RESOURCES";
    case CL_OUT_OF_HOST_MEMORY: return "CL_OUT_OF_HOST_MEMORY";
    case CL_IMAGE_FORMAT_NOT_SUPPORTED: return "CL_IMAGE_FORMAT_NOT_SUPPORTED";
    case CL_INVALID_VALUE: return "CL_INVALID_VALUE";
    case CL_INVALID_MEM_OBJECT: return "CL_INVALID_MEM_OBJECT";
    case CL_INVALID_PROGRAM: return "CL_INVALID_PROGRAM";
    case CL_INVALID_KERNEL_NAME: return "CL_INVALID_KERNEL_NAME";
    case CL_INVALID_KERNEL: return "CL_INVALID_KERNEL";
    case CL_INVALID_ARG_INDEX: return "CL_INVALID_ARG_INDEX";
    case CL_INVALID_ARG_VALUE: return "CL_INVALID_ARG_VALUE";
    case CL_INVALID_ARG_SIZE: return "CL_INVALID_ARG_SIZE";
    case CL_INVALID_KERNEL_ARGS: return "CL_INVALID_KERNEL_ARGS";
    case CL_INVALID_WORK_GROUP_SIZE: return "CL_INVALID_WORK_GROUP_SIZE";
    case CL_INVALID_OPERATION: return "CL_INVALID_OPERATION";
    case DT_OPENCL_DEFAULT_ERROR: return "DT_OPENCL_DEFAULT_ERROR";
    case DT_OPENCL_NODEVICE: return "DT_OPENCL_NODEVICE";
    case DT_OPENCL_PROCESS_CL: return "DT_OPENCL_PROCESS_CL";
    default: return "CL_ERROR(unknown)";
  }
}

/* ---------------------------------------------------------------- command stream --------- */
static int cmd_begin(void)
{
  if(g.recording) return 0;
  VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                  .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
  if(vkBeginCommandBuffer(g.cmd, &bi) != VK_SUCCESS) return -1;
  g.recording = 1;
  return 0;
}

// conservative: every command is followed by a full compute+transfer barrier. Correct for
// in-order OpenCL semantics; hazard tracking to drop needless barriers is a later step.
static void cmd_barrier(void)
{
  VkMemoryBarrier mb = { .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
                         .srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                         .dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT
                                          | VK_ACCESS_TRANSFER_READ_BIT
                                          | VK_ACCESS_TRANSFER_WRITE_BIT
                                          | VK_ACCESS_HOST_READ_BIT };
  vkCmdPipelineBarrier(g.cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                       VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT
                           | VK_PIPELINE_STAGE_HOST_BIT,
                       0, 1, &mb, 0, NULL, 0, NULL);
}

static void mem_destroy(cl_mem m);

static cl_int submit_wait(void)
{
  cl_int err = CL_SUCCESS;
  if(g.recording)
  {
    g.recording = 0;
    if(vkEndCommandBuffer(g.cmd) != VK_SUCCESS) err = CL_OUT_OF_RESOURCES;
    else
    {
      VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1,
                          .pCommandBuffers = &g.cmd };
      VkResult r = vkQueueSubmit(g.queue, 1, &si, g.fence);
      if(r == VK_SUCCESS) r = vkWaitForFences(g.dev, 1, &g.fence, VK_TRUE, UINT64_MAX);
      vkResetFences(g.dev, 1, &g.fence);
      if(r != VK_SUCCESS)
      {
        ERR("queue submit/wait failed: %d", r);
        err = r == VK_ERROR_DEVICE_LOST ? CL_OUT_OF_RESOURCES : CL_OUT_OF_RESOURCES;
      }
    }
    vkResetCommandPool(g.dev, g.cpool, 0);
  }
  vkResetDescriptorPool(g.dev, g.dpool, 0);
  g.pod_used = 0;
  while(g.deferred)
  {
    cl_mem m = g.deferred;
    g.deferred = m->next_free;
    mem_destroy(m);
  }
  if(err != CL_SUCCESS) g.sticky_err = err;
  if(g.used_mem > g.peak_mem) g.peak_mem = g.used_mem;
#ifdef DTVK_IN_DARKTABLE
  dt_print(DT_DEBUG_MEMORY | DT_DEBUG_VERBOSE, "[dtvk] device memory in use %zu MB, peak %zu MB",
           g.used_mem >> 20, g.peak_mem >> 20);
#endif
  return err;
}

/* ---------------------------------------------------------------- memory ----------------- */
static int find_memtype(uint32_t bits, VkMemoryPropertyFlags want)
{
  for(uint32_t i = 0; i < g.memprops.memoryTypeCount; i++)
    if((bits & (1u << i)) && (g.memprops.memoryTypes[i].propertyFlags & want) == want) return (int)i;
  return -1;
}

static cl_mem buffer_create(size_t size, int force_host)
{
  if(size == 0) size = 4;
  cl_mem m = calloc(1, sizeof(*m));
  if(!m) return NULL;
  m->size = size;
  VkBufferCreateInfo bi = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                            .size = (size + 3) & ~(size_t)3,
                            .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                                     | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT
                                     | VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                                     | VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                            .sharingMode = VK_SHARING_MODE_EXCLUSIVE };
  if(vkCreateBuffer(g.dev, &bi, NULL, &m->buf) != VK_SUCCESS) goto fail;
  VkMemoryRequirements req;
  vkGetBufferMemoryRequirements(g.dev, m->buf, &req);
  const VkMemoryPropertyFlags hv = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                                   | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
  int t = -1;
  if(force_host) t = find_memtype(req.memoryTypeBits, hv);
  else
  {
    t = find_memtype(req.memoryTypeBits, hv | VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if(t < 0) t = find_memtype(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if(t < 0) t = find_memtype(req.memoryTypeBits, hv);
  }
  if(t < 0) goto fail;
  VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                              .allocationSize = req.size, .memoryTypeIndex = (uint32_t)t };
  if(vkAllocateMemory(g.dev, &ai, NULL, &m->memory) != VK_SUCCESS) goto fail;
  vkBindBufferMemory(g.dev, m->buf, m->memory, 0);
  if(g.memprops.memoryTypes[t].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)
    vkMapMemory(g.dev, m->memory, 0, VK_WHOLE_SIZE, 0, &m->mapped);
  g.used_mem += req.size;
  m->alloc_size = req.size;
  return m;
fail:
  ERR("buffer_create(%zu) failed", size);
  mem_destroy(m);
  return NULL;
}

static VkFormat bpp_format(int bpp)
{
  switch(bpp)
  {
    case 16: return VK_FORMAT_R32G32B32A32_SFLOAT;
    case 8: return VK_FORMAT_R32G32_SFLOAT;
    case 4: return VK_FORMAT_R32_SFLOAT;
    case 2: return VK_FORMAT_R16_UINT;
    case 1: return VK_FORMAT_R8_UINT;
    default: return VK_FORMAT_UNDEFINED;
  }
}

static cl_mem image_create(int w, int h, int bpp)
{
  const VkFormat fmt = bpp_format(bpp);
  if(fmt == VK_FORMAT_UNDEFINED || w <= 0 || h <= 0)
  {
    ERR("image_create: bad size/bpp %dx%d bpp=%d", w, h, bpp);
    return NULL;
  }
  VkFormatProperties fp;
  vkGetPhysicalDeviceFormatProperties(g.phys, fmt, &fp);
  VkImageUsageFlags usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
  if(fp.optimalTilingFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) usage |= VK_IMAGE_USAGE_SAMPLED_BIT;
  if(fp.optimalTilingFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) usage |= VK_IMAGE_USAGE_STORAGE_BIT;
  cl_mem m = calloc(1, sizeof(*m));
  if(!m) return NULL;
  m->is_image = 1;
  m->width = w;
  m->height = h;
  m->bpp = bpp;
  m->fmt = fmt;
  m->size = (size_t)w * h * bpp;
  VkImageCreateInfo ii = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
                           .imageType = VK_IMAGE_TYPE_2D, .format = fmt,
                           .extent = { (uint32_t)w, (uint32_t)h, 1 }, .mipLevels = 1,
                           .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
                           .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = usage,
                           .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
                           .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED };
  if(vkCreateImage(g.dev, &ii, NULL, &m->img) != VK_SUCCESS) goto fail;
  VkMemoryRequirements req;
  vkGetImageMemoryRequirements(g.dev, m->img, &req);
  int t = find_memtype(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
  if(t < 0) t = find_memtype(req.memoryTypeBits, 0);
  VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                              .allocationSize = req.size, .memoryTypeIndex = (uint32_t)t };
  if(t < 0 || vkAllocateMemory(g.dev, &ai, NULL, &m->memory) != VK_SUCCESS) goto fail;
  vkBindImageMemory(g.dev, m->img, m->memory, 0);
  VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = m->img,
                               .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt,
                               .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
  if(vkCreateImageView(g.dev, &vi, NULL, &m->view) != VK_SUCCESS) goto fail;
  g.used_mem += req.size;
  m->alloc_size = req.size;
  // transition to GENERAL in the command stream; it stays there for its whole life
  if(cmd_begin()) goto fail;
  VkImageMemoryBarrier ib = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
                              .srcAccessMask = 0,
                              .dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT
                                               | VK_ACCESS_TRANSFER_READ_BIT
                                               | VK_ACCESS_TRANSFER_WRITE_BIT,
                              .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
                              .newLayout = VK_IMAGE_LAYOUT_GENERAL,
                              .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                              .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = m->img,
                              .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
  vkCmdPipelineBarrier(g.cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                       VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0,
                       NULL, 0, NULL, 1, &ib);
  return m;
fail:
  ERR("image_create(%dx%d bpp=%d) failed", w, h, bpp);
  mem_destroy(m);
  return NULL;
}

static void mem_destroy(cl_mem m)
{
  if(!m) return;
  if(m->view) vkDestroyImageView(g.dev, m->view, NULL);
  if(m->img) vkDestroyImage(g.dev, m->img, NULL);
  if(m->buf) vkDestroyBuffer(g.dev, m->buf, NULL);
  if(m->memory)
  {
    VkDeviceSize sz = 0;
    (void)sz;
    vkFreeMemory(g.dev, m->memory, NULL);
    g.used_mem = g.used_mem > m->alloc_size ? g.used_mem - m->alloc_size : 0;
  }
  free(m);
}

static int staging_ensure(size_t size)
{
  /* callers chunk large transfers; staging never needs more than DTVK_STAGING_MAX-ish */
  if(g.staging && g.staging->size >= size) return 0;
  submit_wait();
  mem_destroy(g.staging);
  g.staging = buffer_create(size < (1u << 20) ? (1u << 20) : size, 1);
  return g.staging ? 0 : -1;
}

/* ---------------------------------------------------------------- init ------------------- */
static void strip_nonsemantic(uint32_t *w, size_t *n)
{
  // drop OpExtension "SPV_KHR_non_semantic_info", the NonSemantic.* OpExtInstImport and every
  // OpExtInst using it, so drivers without VK_KHR_shader_non_semantic_info accept the module.
  uint32_t ns_ids[8];
  int nns = 0;
  size_t o = 5;
  for(size_t i = 5; i < *n;)
  {
    const uint32_t wc = w[i] >> 16, op = w[i] & 0xffff;
    int drop = 0;
    if(op == 10 && !strcmp((const char *)&w[i + 1], "SPV_KHR_non_semantic_info")) drop = 1;
    else if(op == 11 && !strncmp((const char *)&w[i + 2], "NonSemantic.", 12))
    {
      if(nns < 8) ns_ids[nns++] = w[i + 1];
      drop = 1;
    }
    else if(op == 12)
      for(int k = 0; k < nns; k++)
        if(w[i + 3] == ns_ids[k]) drop = 1;
    if(!drop)
    {
      memmove(&w[o], &w[i], wc * 4);
      o += wc;
    }
    i += wc;
  }
  *n = o;
}

int dtvk_init(const dtvk_init_opts_t *opts)
{
  dtvk_init_opts_t def = { .device_index = -1, .allow_cpu = 0, .validation = 0, .headroom_mb = 600 };
  if(!opts) opts = &def;
  g_verbose = getenv("DTVK_VERBOSE") != NULL;
  if(g.inited) return 1;
#ifndef DTVK_STATIC_RECURSIVE
  pthread_mutexattr_t ma;
  pthread_mutexattr_init(&ma);
  pthread_mutexattr_settype(&ma, PTHREAD_MUTEX_RECURSIVE);
  pthread_mutex_init(&g.lock, &ma);
#endif

  VkApplicationInfo app = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
                            .pApplicationName = "darktable-dtvk", .apiVersion = VK_API_VERSION_1_1 };
  const char *layers[] = { "VK_LAYER_KHRONOS_validation" };
  VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                               .pApplicationInfo = &app,
                               .enabledLayerCount = opts->validation ? 1 : 0,
                               .ppEnabledLayerNames = layers };
  VkResult r = vkCreateInstance(&ici, NULL, &g.inst);
  if(r != VK_SUCCESS && opts->validation)
  {
    ici.enabledLayerCount = 0;
    r = vkCreateInstance(&ici, NULL, &g.inst);
  }
  if(r != VK_SUCCESS)
  {
    ERR("vkCreateInstance failed: %d", r);
    return -1;
  }
  uint32_t npd = 0;
  vkEnumeratePhysicalDevices(g.inst, &npd, NULL);
  VkPhysicalDevice pds[16];
  if(npd > 16) npd = 16;
  vkEnumeratePhysicalDevices(g.inst, &npd, pds);
  int best = -1, bestscore = -1;
  for(uint32_t i = 0; i < npd; i++)
  {
    VkPhysicalDeviceProperties p;
    vkGetPhysicalDeviceProperties(pds[i], &p);
    int score = p.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU     ? 4
              : p.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ? 3
              : p.deviceType == VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU    ? 2
              : p.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU && opts->allow_cpu ? 1
                                                                      : -1;
    if(p.apiVersion < VK_API_VERSION_1_1) score = -1;
    if(opts->device_index >= 0) score = (int)i == opts->device_index ? 10 : -1;
    if(score > bestscore)
    {
      bestscore = score;
      best = (int)i;
    }
  }
  if(best < 0 || bestscore < 0)
  {
    ERR("no usable Vulkan 1.1 device (%u found)", npd);
    return 0;
  }
  g.phys = pds[best];
  vkGetPhysicalDeviceProperties(g.phys, &g.props);
  vkGetPhysicalDeviceMemoryProperties(g.phys, &g.memprops);
  {
    VkPhysicalDeviceMaintenance3Properties m3 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES };
    VkPhysicalDeviceProperties2 p2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &m3 };
    vkGetPhysicalDeviceProperties2(g.phys, &p2);
    g.max_alloc = m3.maxMemoryAllocationSize;
  }
  snprintf(g.name, sizeof(g.name), "%s (Vulkan %u.%u, driver 0x%x)", g.props.deviceName,
           VK_VERSION_MAJOR(g.props.apiVersion), VK_VERSION_MINOR(g.props.apiVersion),
           g.props.driverVersion);

  uint32_t nq = 0;
  vkGetPhysicalDeviceQueueFamilyProperties(g.phys, &nq, NULL);
  VkQueueFamilyProperties qf[16];
  if(nq > 16) nq = 16;
  vkGetPhysicalDeviceQueueFamilyProperties(g.phys, &nq, qf);
  g.qfam = UINT32_MAX;
  for(uint32_t i = 0; i < nq; i++)
    if(qf[i].queueFlags & VK_QUEUE_COMPUTE_BIT)
    {
      g.qfam = i;
      break;
    }
  if(g.qfam == UINT32_MAX)
  {
    ERR("no compute queue");
    return 0;
  }

  const char *exts[8];
  uint32_t next = 0;
  int has_8bit = 0, has_f16i8 = 0;
  uint32_t nde = 0;
  vkEnumerateDeviceExtensionProperties(g.phys, NULL, &nde, NULL);
  VkExtensionProperties *de = calloc(nde ? nde : 1, sizeof(*de));
  vkEnumerateDeviceExtensionProperties(g.phys, NULL, &nde, de);
  for(uint32_t i = 0; i < nde; i++)
  {
    if(!strcmp(de[i].extensionName, "VK_KHR_shader_non_semantic_info"))
      exts[next++] = "VK_KHR_shader_non_semantic_info";
    else if(!strcmp(de[i].extensionName, "VK_KHR_8bit_storage"))
    {
      exts[next++] = "VK_KHR_8bit_storage";
      has_8bit = 1;
    }
    else if(!strcmp(de[i].extensionName, "VK_KHR_shader_float16_int8"))
    {
      exts[next++] = "VK_KHR_shader_float16_int8";
      has_f16i8 = 1;
    }
  }
  free(de);

  // features clspv output may need: enable what the device has (not robustBufferAccess).
  // darktable kernels via clspv use Int8/Int16/Int64, 8 bit storage buffers (uchar masks),
  // VariablePointers(StorageBuffer) and StorageImageWriteWithoutFormat; see DESIGN.md.
  VkPhysicalDevice8BitStorageFeaturesKHR s8 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_8BIT_STORAGE_FEATURES_KHR };
  VkPhysicalDeviceShaderFloat16Int8FeaturesKHR fi8 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES_KHR };
  VkPhysicalDeviceVariablePointersFeatures vp = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VARIABLE_POINTERS_FEATURES };
  VkPhysicalDevice16BitStorageFeatures s16 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES, .pNext = &vp };
  void *tail = &s16;
  if(has_8bit)
  {
    s8.pNext = tail;
    tail = &s8;
  }
  if(has_f16i8)
  {
    fi8.pNext = tail;
    tail = &fi8;
  }
  VkPhysicalDeviceFeatures2 f2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = tail };
  vkGetPhysicalDeviceFeatures2(g.phys, &f2);
  VkPhysicalDeviceFeatures en = { 0 };
  en.shaderInt16 = f2.features.shaderInt16;
  en.shaderInt64 = f2.features.shaderInt64;
  en.shaderFloat64 = f2.features.shaderFloat64; // phones: usually absent, see DESIGN.md
  en.shaderStorageImageWriteWithoutFormat = f2.features.shaderStorageImageWriteWithoutFormat;
  en.shaderStorageImageReadWithoutFormat = f2.features.shaderStorageImageReadWithoutFormat;
  f2.features = en;
  if(!vp.variablePointersStorageBuffer) ERR("warning: variablePointersStorageBuffer missing");

  const float prio = 1.0f;
  VkDeviceQueueCreateInfo qci = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
                                  .queueFamilyIndex = g.qfam, .queueCount = 1,
                                  .pQueuePriorities = &prio };
  VkDeviceCreateInfo dci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .pNext = &f2,
                             .queueCreateInfoCount = 1, .pQueueCreateInfos = &qci,
                             .enabledExtensionCount = next, .ppEnabledExtensionNames = exts };
  if((r = vkCreateDevice(g.phys, &dci, NULL, &g.dev)) != VK_SUCCESS)
  {
    ERR("vkCreateDevice failed: %d", r);
    return -1;
  }
  vkGetDeviceQueue(g.dev, g.qfam, 0, &g.queue);
  {
    // Persistent pipeline cache: the driver validates the header (vendor, device,
    // driver UUID) and ignores stale or foreign data, so a bad file only costs a recompile.
    void *blob = NULL;
    size_t blen = 0;
    const char *cp = getenv("DTVK_PIPELINE_CACHE");
    if(cp && *cp)
    {
      FILE *f = DTVK_FOPEN(cp, "rb");
      if(f)
      {
        if(fseek(f, 0, SEEK_END) == 0)
        {
          const long n = ftell(f);
          if(n > 0 && n < (256L << 20) && fseek(f, 0, SEEK_SET) == 0 && (blob = malloc((size_t)n)))
            blen = fread(blob, 1, (size_t)n, f) == (size_t)n ? (size_t)n : 0;
        }
        fclose(f);
      }
    }
    VkPipelineCacheCreateInfo pci = { .sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO,
                                      .initialDataSize = blen, .pInitialData = blen ? blob : NULL };
    if(vkCreatePipelineCache(g.dev, &pci, NULL, &g.pcache) != VK_SUCCESS)
    {
      pci.initialDataSize = 0;
      pci.pInitialData = NULL;
      if(vkCreatePipelineCache(g.dev, &pci, NULL, &g.pcache) != VK_SUCCESS) g.pcache = VK_NULL_HANDLE;
    }
    free(blob);
    g.pcache_dirty = 0;
    LOG("pipeline cache: %s (%zu bytes loaded)", cp && *cp ? cp : "(memory only)", blen);
  }
  VkCommandPoolCreateInfo cpi = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
                                  .flags = VK_COMMAND_POOL_CREATE_TRANSIENT_BIT,
                                  .queueFamilyIndex = g.qfam };
  vkCreateCommandPool(g.dev, &cpi, NULL, &g.cpool);
  VkCommandBufferAllocateInfo cai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                                      .commandPool = g.cpool,
                                      .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
                                      .commandBufferCount = 1 };
  vkAllocateCommandBuffers(g.dev, &cai, &g.cmd);
  VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
  vkCreateFence(g.dev, &fci, NULL, &g.fence);
  VkDescriptorPoolSize ps[] = { { VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 32768 },
                                { VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 4096 },
                                { VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, 8192 },
                                { VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, 8192 },
                                { VK_DESCRIPTOR_TYPE_SAMPLER, 8192 } };
  VkDescriptorPoolCreateInfo dpi = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
                                     .maxSets = 8192, .poolSizeCount = 5, .pPoolSizes = ps };
  vkCreateDescriptorPool(g.dev, &dpi, NULL, &g.dpool);

  // memory budget: device local heap minus headroom (unified memory on phones: this is
  // system RAM; DESIGN.md explains why we still cap it)
  VkDeviceSize heap = 0;
  for(uint32_t i = 0; i < g.memprops.memoryHeapCount; i++)
    if((g.memprops.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT)
       && g.memprops.memoryHeaps[i].size > heap)
      heap = g.memprops.memoryHeaps[i].size;
  const size_t head = (opts->headroom_mb ? opts->headroom_mb : 600) << 20;
  g.budget = heap > head ? (size_t)(heap - head) : (size_t)heap / 2;
  g.unified = find_memtype(~0u, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
                                    | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) >= 0;
  g.roundup_wd = 16;
  g.roundup_ht = 16;
  g.inited = 1;

  g.pod_ring = buffer_create(DTVK_POD_RING, 1);
  g.dummy_buf = buffer_create(64, 0);
  g.dummy_img = image_create(1, 1, 16);
  submit_wait();
  if(!g.pod_ring || !g.dummy_buf || !g.dummy_img)
  {
    ERR("init allocations failed");
    g.inited = 0;
    return -1;
  }
  return 1;
}

const char *dtvk_device_name(int devid) { return DEVOK(devid) ? g.name : NULL; }

static void kernel_unbuild(kstate_t *k)
{
  for(int i = 0; i < k->npipes; i++) vkDestroyPipeline(g.dev, k->pipes[i].pipe, NULL);
  k->npipes = 0;
  if(k->layout) vkDestroyPipelineLayout(g.dev, k->layout, NULL);
  for(int s = 0; s < DTVK_MAX_SETS; s++)
    if(k->dsl[s]) vkDestroyDescriptorSetLayout(g.dev, k->dsl[s], NULL);
  memset(k->dsl, 0, sizeof(k->dsl));
  k->layout = VK_NULL_HANDLE;
  k->built = 0;
}

static void prog_unload(prog_t *p)
{
  if(!p->loaded) return;
  for(int i = 0; i < DTVK_MAX_LITSAMPLERS; i++)
    if(p->lit[i]) vkDestroySampler(g.dev, p->lit[i], NULL);
  for(int i = 0; i < DTVK_MAX_CONSTDATA; i++) mem_destroy(p->constbuf[i]);
  if(p->module) vkDestroyShaderModule(g.dev, p->module, NULL);
  dtvk_reflect_free(&p->refl);
  free(p->words);
  char *path = p->path;
  memset(p, 0, sizeof(*p));
  p->path = path;
}

static void pcache_save_locked(void)
{
  const char *cp = getenv("DTVK_PIPELINE_CACHE");
  if(!g.pcache || !g.pcache_dirty || !cp || !*cp) return;
  size_t n = 0;
  if(vkGetPipelineCacheData(g.dev, g.pcache, &n, NULL) != VK_SUCCESS || !n) return;
  void *blob = malloc(n);
  if(!blob) return;
  if(vkGetPipelineCacheData(g.dev, g.pcache, &n, blob) == VK_SUCCESS)
  {
    char *tmp = malloc(strlen(cp) + 8);
    if(tmp)
    {
      sprintf(tmp, "%s.tmp", cp);
      FILE *f = DTVK_FOPEN(tmp, "wb");
      int ok = 0;
      if(f)
      {
        ok = fwrite(blob, 1, n, f) == n;
        ok = (fclose(f) == 0) && ok;
      }
      if(ok && rename(tmp, cp) == 0)
      {
        g.pcache_dirty = 0;
        LOG("pipeline cache saved: %zu bytes", n);
      }
      else
        remove(tmp);
      free(tmp);
    }
  }
  free(blob);
}

void dtvk_save_pipeline_cache(void)
{
  if(!g.inited) return;
  LOCK();
  pcache_save_locked();
  UNLOCK();
}

int dtvk_pipelines_created(void)
{
  return g.pipelines_created;
}

void dtvk_cleanup(void)
{
  if(!g.inited) return;
  LOCK();
  submit_wait();
  vkDeviceWaitIdle(g.dev);
  pcache_save_locked();
  for(int i = 0; i < g_nk; i++) kernel_unbuild(&g_k[i]);
  for(int i = 0; i < DT_OPENCL_MAX_PROGRAMS; i++) prog_unload(&g_prog[i]);
  mem_destroy(g.staging);
  mem_destroy(g.pod_ring);
  mem_destroy(g.dummy_buf);
  mem_destroy(g.dummy_img);
  if(g.pcache) vkDestroyPipelineCache(g.dev, g.pcache, NULL);
  g.pcache = VK_NULL_HANDLE;
  vkDestroyDescriptorPool(g.dev, g.dpool, NULL);
  vkDestroyFence(g.dev, g.fence, NULL);
  vkDestroyCommandPool(g.dev, g.cpool, NULL);
  vkDestroyDevice(g.dev, NULL);
  vkDestroyInstance(g.inst, NULL);
  g.inited = 0;
  UNLOCK();
}

/* ---------------------------------------------------------------- programs --------------- */
static VkSampler make_literal_sampler(uint32_t mask)
{
  // OpenCL sampler bits: normalized 0x1; addressing 0x0 none, 0x2 clamp_to_edge, 0x4 clamp,
  // 0x6 repeat, 0x8 mirrored; filter 0x10 nearest, 0x20 linear
  const int norm = mask & 1;
  const uint32_t am = mask & 0xe;
  VkSamplerAddressMode mode = am == 0x4 ? VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER
                            : am == 0x6 ? VK_SAMPLER_ADDRESS_MODE_REPEAT
                            : am == 0x8 ? VK_SAMPLER_ADDRESS_MODE_MIRRORED_REPEAT
                                        : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
  if(!norm && mode != VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER) mode = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
  const VkFilter f = (mask & 0x20) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
  VkSamplerCreateInfo si = { .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .magFilter = f,
                             .minFilter = f, .mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST,
                             .addressModeU = mode, .addressModeV = mode, .addressModeW = mode,
                             .borderColor = VK_BORDER_COLOR_FLOAT_TRANSPARENT_BLACK,
                             .unnormalizedCoordinates = norm ? VK_FALSE : VK_TRUE };
  VkSampler s = VK_NULL_HANDLE;
  vkCreateSampler(g.dev, &si, NULL, &s);
  return s;
}

int dtvk_program_load_spirv(int prog, const uint32_t *words, size_t nwords)
{
  if(!g.inited) return DT_OPENCL_NODEVICE;
  if(prog < 0 || prog >= DT_OPENCL_MAX_PROGRAMS) return CL_INVALID_PROGRAM;
  LOCK();
  prog_t *p = &g_prog[prog];
  prog_unload(p);
  if(dtvk_reflect_parse(words, nwords, &p->refl))
  {
    ERR("program %d: reflection: %s", prog, p->refl.error);
    UNLOCK();
    return CL_INVALID_BINARY;
  }
  p->words = malloc(nwords * 4);
  memcpy(p->words, words, nwords * 4);
  p->nwords = nwords;
  size_t n = nwords;
  strip_nonsemantic(p->words, &n);
  VkShaderModuleCreateInfo smi = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
                                   .codeSize = n * 4, .pCode = p->words };
  VkResult r = vkCreateShaderModule(g.dev, &smi, NULL, &p->module);
  if(r != VK_SUCCESS)
  {
    ERR("program %d: vkCreateShaderModule failed %d", prog, r);
    dtvk_reflect_free(&p->refl);
    free(p->words);
    memset(p, 0, sizeof(*p));
    UNLOCK();
    return CL_INVALID_BINARY;
  }
  for(int i = 0; i < p->refl.nlit; i++) p->lit[i] = make_literal_sampler(p->refl.lit[i].mask);
  for(int i = 0; i < p->refl.nconst; i++)
  {
    p->constbuf[i] = buffer_create(p->refl.constdata[i].size, 0);
    if(p->constbuf[i] && p->constbuf[i]->mapped)
      memcpy(p->constbuf[i]->mapped, p->refl.constdata[i].data, p->refl.constdata[i].size);
    // TODO: staging path for non host visible memory
  }
  p->loaded = 1;
  // kernels already registered against this program get rebuilt lazily
  for(int i = 0; i < g_nk; i++)
    if(g_k[i].used && g_k[i].prog == prog)
    {
      kernel_unbuild(&g_k[i]);
      g_k[i].broken = 0;
    }
  UNLOCK();
  return CL_SUCCESS;
}

int dtvk_program_set_path(int prog, const char *path)
{
  if(prog < 0 || prog >= DT_OPENCL_MAX_PROGRAMS || !path) return CL_INVALID_PROGRAM;
  LOCK();
  free(g_prog[prog].path);
  g_prog[prog].path = strdup(path);
  g_prog[prog].load_failed = 0;
  UNLOCK();
  return CL_SUCCESS;
}

void dtvk_set_budget(size_t bytes)
{
  g.budget = bytes;
}

int dtvk_get_device_info(int devid, dtvk_device_info_t *info)
{
  if(!DEVOK(devid) || !info) return -1;
  memset(info, 0, sizeof(*info));
  snprintf(info->name, sizeof(info->name), "%s", g.name);
  info->is_cpu = g.props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU;
  info->unified_memory = g.unified;
  info->vendor_id = g.props.vendorID;
  VkDeviceSize heap = 0;
  for(uint32_t i = 0; i < g.memprops.memoryHeapCount; i++)
    if((g.memprops.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT)
       && g.memprops.memoryHeaps[i].size > heap)
      heap = g.memprops.memoryHeaps[i].size;
  info->heap_size = heap;
  info->max_alloc = g.max_alloc ? g.max_alloc : heap;
  info->max_image_dim = g.props.limits.maxImageDimension2D;
  info->max_wg_invocations = g.props.limits.maxComputeWorkGroupInvocations;
  for(int d = 0; d < 3; d++) info->max_wg_size[d] = g.props.limits.maxComputeWorkGroupSize[d];
  info->max_shared_mem = g.props.limits.maxComputeSharedMemorySize;
  info->max_push_constants = g.props.limits.maxPushConstantsSize;
  return 0;
}

int dtvk_program_load_file(int prog, const char *path)
{
  FILE *f = DTVK_FOPEN(path, "rb");
  if(!f)
  {
    ERR("cannot open %s", path);
    return CL_INVALID_BINARY;
  }
  fseek(f, 0, SEEK_END);
  const long sz = ftell(f);
  fseek(f, 0, SEEK_SET);
  uint32_t *w = malloc(sz > 0 ? (size_t)sz : 4);
  const size_t rd = fread(w, 1, (size_t)sz, f);
  fclose(f);
  const int err = (rd == (size_t)sz && sz % 4 == 0) ? dtvk_program_load_spirv(prog, w, sz / 4)
                                                    : CL_INVALID_BINARY;
  free(w);
  return err;
}

/* ---------------------------------------------------------------- kernels ---------------- */
int dt_opencl_create_kernel(const int program, const char *name)
{
  if(program < 0 || program >= DT_OPENCL_MAX_PROGRAMS || !name) return -1;
  LOCK();
  if(g_nk >= DT_OPENCL_MAX_KERNELS)
  {
    UNLOCK();
    return -1;
  }
  const int k = g_nk++;
  memset(&g_k[k], 0, sizeof(g_k[k]));
  g_k[k].used = 1;
  g_k[k].prog = program;
  snprintf(g_k[k].name, sizeof(g_k[k].name), "%s", name);
  UNLOCK();
  return k;
}

void dt_opencl_free_kernel(const int kernel)
{
  if(kernel < 0 || kernel >= g_nk) return;
  LOCK();
  if(g.inited)
  {
    submit_wait();
    kernel_unbuild(&g_k[kernel]);
  }
  g_k[kernel].used = 0;
  UNLOCK();
}

static VkDescriptorType desc_type(dtvk_argkind_t k)
{
  switch(k)
  {
    case DTVK_ARG_BUFFER:
    case DTVK_ARG_POD_SSBO: return VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    case DTVK_ARG_UBO:
    case DTVK_ARG_POD_UBO: return VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    case DTVK_ARG_SAMPLED_IMAGE: return VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE;
    case DTVK_ARG_STORAGE_IMAGE: return VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    case DTVK_ARG_SAMPLER: return VK_DESCRIPTOR_TYPE_SAMPLER;
    default: return VK_DESCRIPTOR_TYPE_MAX_ENUM;
  }
}

// lazily build layout for a kernel (darktable's _check_kernel equivalent)
static int kernel_check(int kernel)
{
  if(kernel < 0 || kernel >= g_nk || !g_k[kernel].used) return 0;
  kstate_t *k = &g_k[kernel];
  if(k->built) return 1;
  if(k->broken) return 0;
  prog_t *p = &g_prog[k->prog];
  if(!p->loaded && p->path && !p->load_failed)
  {
    char *path = strdup(p->path);
    if(dtvk_program_load_file(k->prog, path) != CL_SUCCESS) g_prog[k->prog].load_failed = 1;
    free(path);
    p = &g_prog[k->prog];
  }
  if(!p->loaded)
  {
    ERR("kernel %s: program %d not loaded", k->name, k->prog);
    k->broken = 1;
    return 0;
  }
  k->ki = dtvk_reflect_find(&p->refl, k->name);
  if(!k->ki)
  {
    ERR("kernel %s not found in program %d", k->name, k->prog);
    k->broken = 1;
    return 0;
  }
  VkDescriptorSetLayoutBinding b[DTVK_MAX_SETS][DTVK_MAX_ARGS + DTVK_MAX_LITSAMPLERS + DTVK_MAX_CONSTDATA];
  int nb[DTVK_MAX_SETS] = { 0 };
  int maxset = -1;
#define ADDB(S, B, T, IMM)                                                       \
  do                                                                             \
  {                                                                              \
    int dup = 0;                                                                 \
    for(int q = 0; q < nb[S]; q++)                                               \
      if(b[S][q].binding == (B)) dup = 1;                                        \
    if(!dup)                                                                     \
    {                                                                            \
      b[S][nb[S]++] = (VkDescriptorSetLayoutBinding){ .binding = (B),            \
                                                      .descriptorType = (T),     \
                                                      .descriptorCount = 1,      \
                                                      .stageFlags = VK_SHADER_STAGE_COMPUTE_BIT, \
                                                      .pImmutableSamplers = (IMM) }; \
      if((int)(S) > maxset) maxset = (int)(S);                                   \
    }                                                                            \
  } while(0)
  for(int i = 0; i < k->ki->nargs; i++)
  {
    const dtvk_arginfo_t *a = &k->ki->args[i];
    const VkDescriptorType t = desc_type(a->kind);
    if(t == VK_DESCRIPTOR_TYPE_MAX_ENUM) continue;
    if(a->set >= DTVK_MAX_SETS)
    {
      ERR("kernel %s: descriptor set %u out of range", k->name, a->set);
      k->broken = 1;
      return 0;
    }
    ADDB(a->set, a->binding, t, NULL);
  }
  for(int i = 0; i < p->refl.nlit; i++)
    if(p->refl.lit[i].set < DTVK_MAX_SETS)
      ADDB(p->refl.lit[i].set, p->refl.lit[i].binding, VK_DESCRIPTOR_TYPE_SAMPLER, &p->lit[i]);
  for(int i = 0; i < p->refl.nconst; i++)
    if(p->refl.constdata[i].set < DTVK_MAX_SETS)
      ADDB(p->refl.constdata[i].set, p->refl.constdata[i].binding,
           p->refl.constdata[i].is_ubo ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                                       : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
           NULL);
#undef ADDB
  k->nsets = maxset + 1;
  for(int s = 0; s < k->nsets; s++)
  {
    VkDescriptorSetLayoutCreateInfo li = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                           .bindingCount = (uint32_t)nb[s], .pBindings = b[s] };
    if(vkCreateDescriptorSetLayout(g.dev, &li, NULL, &k->dsl[s]) != VK_SUCCESS)
    {
      ERR("kernel %s: descriptor set layout failed", k->name);
      k->broken = 1;
      return 0;
    }
  }
  k->pc_size = dtvk_reflect_kernel_pc_size(&p->refl, k->ki);
  if(k->pc_size > g.props.limits.maxPushConstantsSize)
  {
    ERR("kernel %s: needs %u push constant bytes, device max %u", k->name, k->pc_size,
        g.props.limits.maxPushConstantsSize);
    k->broken = 1;
    return 0;
  }
  VkPushConstantRange pr = { VK_SHADER_STAGE_COMPUTE_BIT, 0, k->pc_size };
  VkPipelineLayoutCreateInfo pli = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
                                     .setLayoutCount = (uint32_t)k->nsets, .pSetLayouts = k->dsl,
                                     .pushConstantRangeCount = k->pc_size ? 1 : 0,
                                     .pPushConstantRanges = &pr };
  if(vkCreatePipelineLayout(g.dev, &pli, NULL, &k->layout) != VK_SUCCESS)
  {
    ERR("kernel %s: pipeline layout failed", k->name);
    k->broken = 1;
    return 0;
  }
  k->built = 1;
  return 1;
}

static VkPipeline kernel_pipeline(kstate_t *k, const uint32_t local[3])
{
  prog_t *p = &g_prog[k->prog];
  uint32_t key[3 + DTVK_MAX_ARGS];
  int nkey = 0;
  VkSpecializationMapEntry me[8 + DTVK_MAX_ARGS];
  uint32_t data[8 + DTVK_MAX_ARGS];
  int ns = 0;
  for(int d = 0; d < 3; d++) key[nkey++] = local[d];
  if(p->refl.has_wg_spec && !k->ki->reqd_wg[0])
    for(int d = 0; d < 3; d++)
    {
      me[ns] = (VkSpecializationMapEntry){ p->refl.wg_spec[d], (uint32_t)(ns * 4), 4 };
      data[ns++] = local[d];
    }
  for(int i = 0; i < k->ki->nargs; i++)
    if(k->ki->args[i].kind == DTVK_ARG_LOCAL)
    {
      const uint32_t es = k->ki->args[i].elem_size ? k->ki->args[i].elem_size : 1;
      const uint32_t n = (uint32_t)((k->arg[i].size + es - 1) / es);
      key[nkey++] = n;
      me[ns] = (VkSpecializationMapEntry){ k->ki->args[i].spec_id, (uint32_t)(ns * 4), 4 };
      data[ns++] = n ? n : 1;
    }
  for(int i = 0; i < k->npipes; i++)
    if(k->pipes[i].nkey == nkey && !memcmp(k->pipes[i].key, key, nkey * 4)) return k->pipes[i].pipe;

  VkSpecializationInfo spi = { .mapEntryCount = (uint32_t)ns, .pMapEntries = me,
                               .dataSize = (size_t)ns * 4, .pData = data };
  VkComputePipelineCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
                                     .stage = { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                                                .stage = VK_SHADER_STAGE_COMPUTE_BIT,
                                                .module = p->module, .pName = k->name,
                                                .pSpecializationInfo = ns ? &spi : NULL },
                                     .layout = k->layout };
  VkPipeline pipe = VK_NULL_HANDLE;
  const VkResult r = vkCreateComputePipelines(g.dev, g.pcache, 1, &ci, NULL, &pipe);
  if(r != VK_SUCCESS)
  {
    ERR("kernel %s: vkCreateComputePipelines failed %d", k->name, r);
    return VK_NULL_HANDLE;
  }
  if(k->npipes == DTVK_MAX_PIPES)
  {
    // evict the oldest; it may still be referenced by recorded work
    submit_wait();
    vkDestroyPipeline(g.dev, k->pipes[0].pipe, NULL);
    memmove(&k->pipes[0], &k->pipes[1], sizeof(pipe_entry_t) * (DTVK_MAX_PIPES - 1));
    k->npipes--;
  }
  g.pcache_dirty = 1;
  g.pipelines_created++;
  pipe_entry_t *e = &k->pipes[k->npipes++];
  e->pipe = pipe;
  e->nkey = nkey;
  memcpy(e->key, key, nkey * 4);
  return pipe;
}

static cl_int set_args_va(const int kernel, int num, va_list ap)
{
  if(kernel < 0 || kernel >= g_nk || !g_k[kernel].used) return CL_INVALID_KERNEL;
  kstate_t *k = &g_k[kernel];
  for(;;)
  {
    const size_t marker = va_arg(ap, size_t);
    if(marker != 0xF111E8)
    {
      ERR("kernel %s: arguments must be wrapped with CLARG/CLLOCAL", k->name);
      return CL_INVALID_KERNEL_ARGS;
    }
    const size_t size = va_arg(ap, size_t);
    if(size == SIZE_MAX) break;
    const void *ptr = va_arg(ap, const void *);
    if(num < 0 || num >= DTVK_MAX_ARGS) return CL_INVALID_ARG_INDEX;
    k->arg[num].set = 1;
    k->arg[num].size = size;
    k->arg[num].is_local = ptr == NULL;
    if(ptr)
    {
      if(size > sizeof(k->arg[num].val)) return CL_INVALID_ARG_SIZE;
      memcpy(k->arg[num].val, ptr, size);
    }
    num++;
  }
  return CL_SUCCESS;
}

int dt_opencl_set_kernel_args_internal(const int dev, const int kernel, int num, ...)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  va_list ap;
  va_start(ap, num);
  LOCK();
  const cl_int err = set_args_va(kernel, num, ap);
  UNLOCK();
  va_end(ap);
  return err;
}

static void pick_local(int dims, const size_t *sizes, uint32_t local[3])
{
  const uint32_t maxinv = g.props.limits.maxComputeWorkGroupInvocations;
  local[0] = local[1] = local[2] = 1;
  const uint32_t pref[3] = { dims == 1 ? 256u : 16u, dims == 1 ? 1u : 16u, 1u };
  for(int d = 0; d < dims && d < 3; d++)
  {
    uint32_t l = pref[d];
    while(l > 1 && (sizes[d] % l || l > g.props.limits.maxComputeWorkGroupSize[d])) l >>= 1;
    local[d] = l;
  }
  while(local[0] * local[1] * local[2] > maxinv)
  {
    if(local[1] >= local[0] && local[1] > 1) local[1] >>= 1;
    else local[0] >>= 1;
  }
}

static void put_u32x3(uint8_t *pc, const int *slot, const uint32_t v[3])
{
  if(slot[0] < 0) return;
  const size_t n = slot[1] < 12 ? (size_t)slot[1] : 12;
  memcpy(pc + slot[0], v, n);
}

int dt_opencl_enqueue_kernel_ndim_with_local(const int dev, const int kernel, const size_t *sizes,
                                             const size_t *local, const int dimensions)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  if(dimensions < 1 || dimensions > 3) return CL_INVALID_WORK_DIMENSION;
  LOCK();
  cl_int err = CL_SUCCESS;
  if(!kernel_check(kernel))
  {
    UNLOCK();
    return CL_INVALID_KERNEL;
  }
  kstate_t *k = &g_k[kernel];
  prog_t *p = &g_prog[k->prog];
  const dtvk_kinfo_t *ki = k->ki;

  uint32_t loc[3] = { 1, 1, 1 };
  if(ki->reqd_wg[0])
    for(int d = 0; d < 3; d++) loc[d] = ki->reqd_wg[d];
  else if(local)
    for(int d = 0; d < dimensions; d++) loc[d] = (uint32_t)local[d];
  else
    pick_local(dimensions, sizes, loc);
  if(loc[0] * loc[1] * loc[2] > g.props.limits.maxComputeWorkGroupInvocations)
  {
    ERR("kernel %s: local size %ux%ux%u too large", k->name, loc[0], loc[1], loc[2]);
    UNLOCK();
    return CL_INVALID_WORK_GROUP_SIZE;
  }
  uint32_t gsz[3] = { 1, 1, 1 }, groups[3] = { 1, 1, 1 };
  for(int d = 0; d < dimensions; d++)
  {
    gsz[d] = (uint32_t)sizes[d];
    groups[d] = (uint32_t)((sizes[d] + loc[d] - 1) / loc[d]);
  }

  // validate args against reflection
  for(int i = 0; i < ki->nargs; i++)
  {
    const dtvk_arginfo_t *a = &ki->args[i];
    if(a->kind == DTVK_ARG_UNSET) continue; // dead argument removed by clspv
    if(!k->arg[i].set)
    {
      ERR("kernel %s: argument %d (%s) not set", k->name, i, a->name);
      UNLOCK();
      return CL_INVALID_KERNEL_ARGS;
    }
    const int is_mem = a->kind == DTVK_ARG_BUFFER || a->kind == DTVK_ARG_UBO
                       || a->kind == DTVK_ARG_SAMPLED_IMAGE || a->kind == DTVK_ARG_STORAGE_IMAGE;
    if(is_mem && k->arg[i].size != sizeof(cl_mem))
    {
      ERR("kernel %s: argument %d (%s) expects a cl_mem, got %zu bytes", k->name, i, a->name,
          k->arg[i].size);
      UNLOCK();
      return CL_INVALID_ARG_SIZE;
    }
    if((a->kind == DTVK_ARG_POD_PUSH || a->kind == DTVK_ARG_POD_SSBO || a->kind == DTVK_ARG_POD_UBO)
       && k->arg[i].size > a->size)
    {
      ERR("kernel %s: argument %d (%s) is %u bytes, got %zu", k->name, i, a->name, a->size,
          k->arg[i].size);
      UNLOCK();
      return CL_INVALID_ARG_SIZE;
    }
  }

  VkPipeline pipe = kernel_pipeline(k, loc);
  if(!pipe)
  {
    UNLOCK();
    return CL_INVALID_KERNEL;
  }

  // POD blobs for SSBO/UBO clustered args
  const VkDeviceSize align = g.props.limits.minStorageBufferOffsetAlignment
                                     > g.props.limits.minUniformBufferOffsetAlignment
                                 ? g.props.limits.minStorageBufferOffsetAlignment
                                 : g.props.limits.minUniformBufferOffsetAlignment;
  size_t podsz = 0;
  for(int i = 0; i < ki->nargs; i++)
    if(ki->args[i].kind == DTVK_ARG_POD_SSBO || ki->args[i].kind == DTVK_ARG_POD_UBO)
      if(ki->args[i].offset + ki->args[i].size > podsz) podsz = ki->args[i].offset + ki->args[i].size;
  size_t podoff = 0;
  if(podsz)
  {
    podoff = (g.pod_used + align - 1) & ~(size_t)(align - 1);
    if(podoff + podsz > DTVK_POD_RING)
    {
      submit_wait();
      podoff = 0;
    }
    g.pod_used = podoff + podsz;
    uint8_t *dst = (uint8_t *)g.pod_ring->mapped + podoff;
    memset(dst, 0, podsz);
    for(int i = 0; i < ki->nargs; i++)
      if(ki->args[i].kind == DTVK_ARG_POD_SSBO || ki->args[i].kind == DTVK_ARG_POD_UBO)
        memcpy(dst + ki->args[i].offset, k->arg[i].val, k->arg[i].size);
  }

  // descriptor sets
  VkDescriptorSet sets[DTVK_MAX_SETS] = { 0 };
  if(k->nsets)
  {
    VkDescriptorSetAllocateInfo dai = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                        .descriptorPool = g.dpool,
                                        .descriptorSetCount = (uint32_t)k->nsets,
                                        .pSetLayouts = k->dsl };
    VkResult r = vkAllocateDescriptorSets(g.dev, &dai, sets);
    if(r != VK_SUCCESS)
    {
      // pool exhausted: drain, which resets the pool (POD blob is rewritten below)
      submit_wait();
      r = vkAllocateDescriptorSets(g.dev, &dai, sets);
      if(r != VK_SUCCESS)
      {
        ERR("descriptor set allocation failed %d", r);
        UNLOCK();
        return CL_OUT_OF_RESOURCES;
      }
      if(podsz)
      {
        podoff = 0;
        g.pod_used = podsz;
        uint8_t *dst = (uint8_t *)g.pod_ring->mapped;
        for(int i = 0; i < ki->nargs; i++)
          if(ki->args[i].kind == DTVK_ARG_POD_SSBO || ki->args[i].kind == DTVK_ARG_POD_UBO)
            memcpy(dst + ki->args[i].offset, k->arg[i].val, k->arg[i].size);
      }
    }
  }
  VkWriteDescriptorSet wr[DTVK_MAX_ARGS + DTVK_MAX_CONSTDATA];
  VkDescriptorBufferInfo bis[DTVK_MAX_ARGS + DTVK_MAX_CONSTDATA];
  VkDescriptorImageInfo iis[DTVK_MAX_ARGS];
  int nw = 0, pod_written = 0;
  for(int i = 0; i < ki->nargs; i++)
  {
    const dtvk_arginfo_t *a = &ki->args[i];
    const VkDescriptorType t = desc_type(a->kind);
    if(t == VK_DESCRIPTOR_TYPE_MAX_ENUM || a->kind == DTVK_ARG_SAMPLER) continue;
    VkWriteDescriptorSet *w = &wr[nw];
    *w = (VkWriteDescriptorSet){ .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                                 .dstSet = sets[a->set], .dstBinding = a->binding,
                                 .descriptorCount = 1, .descriptorType = t };
    if(a->kind == DTVK_ARG_POD_SSBO || a->kind == DTVK_ARG_POD_UBO)
    {
      if(pod_written) continue; // all clustered POD args share one binding
      pod_written = 1;
      bis[nw] = (VkDescriptorBufferInfo){ g.pod_ring->buf, podoff, (podsz + 15) & ~(size_t)15 };
      w->pBufferInfo = &bis[nw];
    }
    else
    {
      cl_mem m;
      memcpy(&m, k->arg[i].val, sizeof(m));
      const int want_img = a->kind == DTVK_ARG_SAMPLED_IMAGE || a->kind == DTVK_ARG_STORAGE_IMAGE;
      if(!m) m = want_img ? g.dummy_img : g.dummy_buf;
      if(m->is_image != want_img)
      {
        ERR("kernel %s: argument %d (%s) expects %s, got %s", k->name, i, a->name,
            want_img ? "an image" : "a buffer", m->is_image ? "an image" : "a buffer");
        err = CL_INVALID_ARG_VALUE;
        break;
      }
      if(want_img)
      {
        iis[nw] = (VkDescriptorImageInfo){ VK_NULL_HANDLE, m->view, VK_IMAGE_LAYOUT_GENERAL };
        w->pImageInfo = &iis[nw];
      }
      else
      {
        bis[nw] = (VkDescriptorBufferInfo){ m->buf, 0, VK_WHOLE_SIZE };
        w->pBufferInfo = &bis[nw];
      }
    }
    nw++;
  }
  for(int i = 0; err == CL_SUCCESS && i < p->refl.nconst; i++)
  {
    if(!p->constbuf[i]) continue;
    bis[nw] = (VkDescriptorBufferInfo){ p->constbuf[i]->buf, 0, VK_WHOLE_SIZE };
    wr[nw] = (VkWriteDescriptorSet){ .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
                                     .dstSet = sets[p->refl.constdata[i].set],
                                     .dstBinding = p->refl.constdata[i].binding,
                                     .descriptorCount = 1,
                                     .descriptorType = p->refl.constdata[i].is_ubo
                                                           ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                                                           : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                                     .pBufferInfo = &bis[nw] };
    nw++;
  }
  if(err != CL_SUCCESS)
  {
    UNLOCK();
    return err;
  }
  if(nw) vkUpdateDescriptorSets(g.dev, (uint32_t)nw, wr, 0, NULL);

  // push constants: POD args + module scope values
  uint8_t pc[256] = { 0 };
  if(k->pc_size)
  {
    for(int i = 0; i < ki->nargs; i++)
      if(ki->args[i].kind == DTVK_ARG_POD_PUSH)
        memcpy(pc + ki->args[i].offset, k->arg[i].val, k->arg[i].size);
    const uint32_t zero[3] = { 0, 0, 0 };
    put_u32x3(pc, p->refl.pc.global_size, gsz);
    put_u32x3(pc, p->refl.pc.global_offset, zero);
    put_u32x3(pc, p->refl.pc.region_offset, zero);
    put_u32x3(pc, p->refl.pc.region_group_offset, zero);
    put_u32x3(pc, p->refl.pc.num_workgroups, groups);
    put_u32x3(pc, p->refl.pc.enqueued_local_size, loc);
  }

  if(cmd_begin())
  {
    UNLOCK();
    return CL_OUT_OF_RESOURCES;
  }
  vkCmdBindPipeline(g.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
  if(k->nsets)
    vkCmdBindDescriptorSets(g.cmd, VK_PIPELINE_BIND_POINT_COMPUTE, k->layout, 0,
                            (uint32_t)k->nsets, sets, 0, NULL);
  if(k->pc_size)
    vkCmdPushConstants(g.cmd, k->layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, k->pc_size, pc);
  vkCmdDispatch(g.cmd, groups[0], groups[1], groups[2]);
  cmd_barrier();
  g_ndispatch++;
#ifdef DTVK_IN_DARKTABLE
  dt_print(DT_DEBUG_OPENCL | DT_DEBUG_VERBOSE, "[dtvk] dispatch %s %ux%ux%u groups of %ux%ux%u",
           k->name, groups[0], groups[1], groups[2], loc[0], loc[1], loc[2]);
#endif
  UNLOCK();
  return err;
}

int dt_opencl_enqueue_kernel_2d(const int dev, const int kernel, const size_t *sizes)
{
  return dt_opencl_enqueue_kernel_ndim_with_local(dev, kernel, sizes, NULL, 2);
}

int dt_opencl_enqueue_kernel_2d_with_local(const int dev, const int kernel, const size_t *sizes,
                                           const size_t *local)
{
  return dt_opencl_enqueue_kernel_ndim_with_local(dev, kernel, sizes, local, 2);
}

int dt_opencl_enqueue_kernel_2d_args_internal(const int dev, const int kernel, const size_t w,
                                              const size_t h, ...)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  va_list ap;
  va_start(ap, h);
  LOCK();
  const cl_int err = set_args_va(kernel, 0, ap);
  UNLOCK();
  va_end(ap);
  if(err != CL_SUCCESS) return err;
  const size_t sizes[2] = { ROUNDUPDWD(w, dev), ROUNDUPDHT(h, dev) };
  return dt_opencl_enqueue_kernel_ndim_with_local(dev, kernel, sizes, NULL, 2);
}

int dt_opencl_enqueue_kernel_2d_local_args_internal(const int dev, const int kernel,
                                                    const size_t *sizes, const size_t *local, ...)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  va_list ap;
  va_start(ap, local);
  LOCK();
  const cl_int err = set_args_va(kernel, 0, ap);
  UNLOCK();
  va_end(ap);
  if(err != CL_SUCCESS) return err;
  return dt_opencl_enqueue_kernel_ndim_with_local(dev, kernel, sizes, local, 2);
}

int dt_opencl_enqueue_kernel_1d_args_internal(const int dev, const int kernel, const size_t x, ...)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  va_list ap;
  va_start(ap, x);
  LOCK();
  const cl_int err = set_args_va(kernel, 0, ap);
  UNLOCK();
  va_end(ap);
  if(err != CL_SUCCESS) return err;
  const size_t sizes[1] = { ROUNDUPDWD(x, dev) };
  return dt_opencl_enqueue_kernel_ndim_with_local(dev, kernel, sizes, NULL, 1);
}

/* ---------------------------------------------------------------- limits ----------------- */
int dt_opencl_get_max_work_item_sizes(const int dev, size_t *sizes)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  for(int d = 0; d < 3; d++) sizes[d] = g.props.limits.maxComputeWorkGroupSize[d];
  return CL_SUCCESS;
}

int dt_opencl_get_work_group_limits(const int dev, size_t *sizes, size_t *workgroupsize,
                                    unsigned long *localmemsize)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  for(int d = 0; d < 3; d++) sizes[d] = g.props.limits.maxComputeWorkGroupSize[d];
  *workgroupsize = g.props.limits.maxComputeWorkGroupInvocations;
  *localmemsize = g.props.limits.maxComputeSharedMemorySize;
  return CL_SUCCESS;
}

int dt_opencl_get_kernel_work_group_size(const int dev, const int kernel, size_t *kwgs)
{
  if(!DEVOK(dev)) return DT_OPENCL_NODEVICE;
  LOCK();
  const int ok = kernel_check(kernel);
  UNLOCK();
  if(!ok) return CL_INVALID_KERNEL;
  // Vulkan has no per pipeline limit; reqd_work_group_size is the only hard constraint
  const dtvk_kinfo_t *ki = g_k[kernel].ki;
  *kwgs = ki->reqd_wg[0] ? (size_t)ki->reqd_wg[0] * ki->reqd_wg[1] * ki->reqd_wg[2]
                         : g.props.limits.maxComputeWorkGroupInvocations;
  return CL_SUCCESS;
}

static int nextpow2(int n)
{
  int k = 1;
  while(k < n) k <<= 1;
  return k;
}

cl_int dt_opencl_local_buffer_opt(const int devid, const int kernel, dt_opencl_local_buffer_t *f)
{
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  size_t maxsizes[3] = { 0 }, wgs = 0, kwgs = 0;
  unsigned long lmem = 0;
  int *bx = &f->sizex, *by = &f->sizey;
  *bx = nextpow2(*bx);
  *by = nextpow2(*by);
  if(*bx < 1) *bx = 1;
  if(*by < 1) *by = 1;
  if(*bx > (1 << 16)) *bx = 1 << 16;
  if(*by > (1 << 16)) *by = 1 << 16;
  if(dt_opencl_get_work_group_limits(devid, maxsizes, &wgs, &lmem) != CL_SUCCESS
     || dt_opencl_get_kernel_work_group_size(devid, kernel, &kwgs) != CL_SUCCESS)
    return CL_INVALID_WORK_GROUP_SIZE;
  while(maxsizes[0] < (size_t)*bx || maxsizes[1] < (size_t)*by
        || lmem < ((f->xfactor * (*bx) + f->xoffset) * (f->yfactor * (*by) + f->yoffset)) * f->cellsize
                      + f->overhead
        || wgs < (size_t)(*bx) * (*by) || kwgs < (size_t)(*bx) * (*by))
  {
    if(*bx == 1 && *by == 1) return CL_INVALID_WORK_GROUP_SIZE;
    if(*bx > *by) *bx >>= 1;
    else *by >>= 1;
  }
  return CL_SUCCESS;
}

/* ---------------------------------------------------------------- memory API ------------- */
void *dt_opencl_alloc_device(const int devid, const int width, const int height, const int bpp)
{
  if(!DEVOK(devid)) return NULL;
  /* same test as darktable's opencl.c: one object must fit the budget; the cumulative
     check is darktable's tiling logic (image_fits_device), not the allocator's */
  if(width > (int)g.props.limits.maxImageDimension2D || height > (int)g.props.limits.maxImageDimension2D
     || (size_t)width * height * bpp > g.budget)
  {
    ERR("alloc_device %dx%d bpp=%d exceeds device limits", width, height, bpp);
    return NULL;
  }
  LOCK();
  cl_mem m = image_create(width, height, bpp);
  UNLOCK();
  return m;
}

void *dt_opencl_alloc_device_buffer(const int devid, const size_t size)
{
  if(!DEVOK(devid)) return NULL;
  if(size > g.budget)
  {
    ERR("alloc_device_buffer %zu exceeds budget", size);
    return NULL;
  }
  LOCK();
  cl_mem m = buffer_create(size, 0);
  UNLOCK();
  return m;
}

void dt_opencl_release_mem_object(cl_mem m)
{
  if(!m || !g.inited) return;
  LOCK();
  if(g.recording)
  {
    m->next_free = g.deferred; // may still be referenced by recorded commands
    g.deferred = m;
  }
  else
    mem_destroy(m);
  UNLOCK();
}

size_t dt_opencl_get_mem_object_size(const cl_mem m) { return m ? m->size : 0; }
int dt_opencl_get_image_width(const cl_mem m) { return m && m->is_image ? m->width : 0; }
int dt_opencl_get_image_height(const cl_mem m) { return m && m->is_image ? m->height : 0; }
int dt_opencl_get_image_element_size(const cl_mem m) { return m && m->is_image ? m->bpp : 0; }

static cl_int buf_upload(cl_mem m, size_t offset, const void *host, size_t size)
{
  if(offset + size > m->size) return CL_INVALID_VALUE;
  if(size <= 65536 && (offset & 3) == 0 && (size & 3) == 0)
  {
    // in stream, no sync: vkCmdUpdateBuffer copies the data at record time
    if(cmd_begin()) return CL_OUT_OF_RESOURCES;
    vkCmdUpdateBuffer(g.cmd, m->buf, offset, size, host);
    cmd_barrier();
    return CL_SUCCESS;
  }
  if(m->mapped)
  {
    const cl_int e = submit_wait();
    memcpy((uint8_t *)m->mapped + offset, host, size);
    return e;
  }
  if(staging_ensure(size)) return CL_MEM_OBJECT_ALLOCATION_FAILURE;
  memcpy(g.staging->mapped, host, size);
  if(cmd_begin()) return CL_OUT_OF_RESOURCES;
  VkBufferCopy bc = { 0, offset, size };
  vkCmdCopyBuffer(g.cmd, g.staging->buf, m->buf, 1, &bc);
  cmd_barrier();
  return submit_wait();
}

void *dt_opencl_copy_host_to_device_constant(const int devid, const size_t size, void *host)
{
  if(!DEVOK(devid)) return NULL;
  LOCK();
  cl_mem m = buffer_create(size, 0);
  if(m && host)
  {
    if(m->mapped) memcpy(m->mapped, host, size); // fresh buffer, nothing in flight uses it
    else if(buf_upload(m, 0, host, size) != CL_SUCCESS)
    {
      mem_destroy(m);
      m = NULL;
    }
  }
  UNLOCK();
  return m;
}

int dt_opencl_write_buffer_to_device(const int devid, void *host, cl_mem buffer, const size_t offset,
                                     const size_t size, const gboolean blocking)
{
  (void)blocking; // always safe to return early: host data is consumed before return
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  if(!buffer || buffer->is_image) return CL_INVALID_MEM_OBJECT;
  LOCK();
  const cl_int e = buf_upload(buffer, offset, host, size);
  UNLOCK();
  return e;
}

int dt_opencl_read_buffer_from_device(const int devid, void *host, cl_mem buffer, const size_t offset,
                                      const size_t size, const gboolean blocking)
{
  (void)blocking; // TODO: non-blocking reads (completion callback on fence)
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  if(!buffer || buffer->is_image || offset + size > buffer->size) return CL_INVALID_MEM_OBJECT;
  LOCK();
  cl_int e;
  if(buffer->mapped)
  {
    e = submit_wait();
    memcpy(host, (uint8_t *)buffer->mapped + offset, size);
  }
  else if(staging_ensure(size)) e = CL_MEM_OBJECT_ALLOCATION_FAILURE;
  else
  {
    cmd_begin();
    VkBufferCopy bc = { offset, 0, size };
    vkCmdCopyBuffer(g.cmd, buffer->buf, g.staging->buf, 1, &bc);
    cmd_barrier();
    e = submit_wait();
    memcpy(host, g.staging->mapped, size);
  }
  UNLOCK();
  return e;
}

int dt_opencl_enqueue_copy_buffer_to_buffer(const int devid, const cl_mem src, cl_mem dst,
                                            const size_t srcoffset, const size_t dstoffset,
                                            const size_t size)
{
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  if(!src || !dst || src->is_image || dst->is_image) return CL_INVALID_MEM_OBJECT;
  if(srcoffset + size > src->size || dstoffset + size > dst->size) return CL_INVALID_VALUE;
  LOCK();
  cmd_begin();
  VkBufferCopy bc = { srcoffset, dstoffset, size };
  vkCmdCopyBuffer(g.cmd, src->buf, dst->buf, 1, &bc);
  cmd_barrier();
  UNLOCK();
  return CL_SUCCESS;
}

int dt_opencl_fill_buffer(const int devid, cl_mem buffer, const size_t pts, const size_t ch,
                          const float val)
{
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  if(ch < 1 || ch > 4) return DT_OPENCL_PROCESS_CL;
  if(!buffer || buffer->is_image) return CL_INVALID_MEM_OBJECT;
  uint32_t bits;
  memcpy(&bits, &val, 4);
  LOCK();
  cmd_begin();
  vkCmdFillBuffer(g.cmd, buffer->buf, 0, (pts * ch * 4 + 3) & ~(size_t)3, bits);
  cmd_barrier();
  UNLOCK();
  return CL_SUCCESS;
}

/* image <-> host through a bounded staging buffer, in row bands: keeps host memory flat
   (a 61 MP RGBA float image is ~1 GB; phones have 4 GB in total) */
#define DTVK_STAGING_MAX ((size_t)64 << 20)
static cl_int img_xfer(cl_mem img, void *host, const size_t *origin, const size_t *region,
                       int rowpitch, int upload)
{
  if(!img || !img->is_image) return CL_INVALID_MEM_OBJECT;
  const size_t ox = origin ? origin[0] : 0, oy = origin ? origin[1] : 0;
  const size_t w = region[0], h = region[1];
  if(ox + w > (size_t)img->width || oy + h > (size_t)img->height) return CL_INVALID_VALUE;
  const size_t row = w * img->bpp;
  const size_t pitch = rowpitch ? (size_t)rowpitch : row;
  size_t band = row ? DTVK_STAGING_MAX / row : h;
  if(band < 1) band = 1;
  if(band > h) band = h;
  if(staging_ensure(row * band)) return CL_MEM_OBJECT_ALLOCATION_FAILURE;
  cl_int e = CL_SUCCESS;
  for(size_t y0 = 0; y0 < h && e == CL_SUCCESS; y0 += band)
  {
    const size_t bh = y0 + band <= h ? band : h - y0;
    const uint8_t *hsrc = (const uint8_t *)host + y0 * pitch;
    uint8_t *hdst = (uint8_t *)host + y0 * pitch;
    if(upload)
    {
      if(pitch == row) memcpy(g.staging->mapped, hsrc, row * bh);
      else
        for(size_t y = 0; y < bh; y++)
          memcpy((uint8_t *)g.staging->mapped + y * row, hsrc + y * pitch, row);
    }
    if(cmd_begin()) return CL_OUT_OF_RESOURCES;
    VkBufferImageCopy bic = { .bufferOffset = 0, .bufferRowLength = 0, .bufferImageHeight = 0,
                              .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                              .imageOffset = { (int32_t)ox, (int32_t)(oy + y0), 0 },
                              .imageExtent = { (uint32_t)w, (uint32_t)bh, 1 } };
    if(upload) vkCmdCopyBufferToImage(g.cmd, g.staging->buf, img->img, VK_IMAGE_LAYOUT_GENERAL, 1, &bic);
    else vkCmdCopyImageToBuffer(g.cmd, img->img, VK_IMAGE_LAYOUT_GENERAL, g.staging->buf, 1, &bic);
    cmd_barrier();
    e = submit_wait();
    if(!upload)
    {
      if(pitch == row) memcpy(hdst, g.staging->mapped, row * bh);
      else
        for(size_t y = 0; y < bh; y++)
          memcpy(hdst + y * pitch, (const uint8_t *)g.staging->mapped + y * row, row);
    }
  }
  return e;
}

int dt_opencl_write_host_to_image_raw(const int devid, const void *host, cl_mem image,
                                      const size_t *origin, const size_t *region,
                                      const int rowpitch, const gboolean blocking)
{
  (void)blocking;
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  LOCK();
  const cl_int e = img_xfer(image, (void *)host, origin, region, rowpitch, 1);
  UNLOCK();
  return e;
}

int dt_opencl_read_host_from_image_raw(const int devid, void *host, cl_mem image,
                                       const size_t *origin, const size_t *region,
                                       const int rowpitch, const gboolean blocking)
{
  (void)blocking;
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  LOCK();
  const cl_int e = img_xfer(image, host, origin, region, rowpitch, 0);
  UNLOCK();
  return e;
}

int dt_opencl_write_host_to_image(const int devid, const void *host, cl_mem image, const int width,
                                  const int height, const int bpp)
{
  const size_t region[2] = { (size_t)width, (size_t)height };
  return dt_opencl_write_host_to_image_raw(devid, host, image, CLIMG_ORIGIN, region, width * bpp, TRUE);
}

int dt_opencl_copy_image_to_host(const int devid, void *host, cl_mem image, const int width,
                                 const int height, const int bpp)
{
  const size_t region[2] = { (size_t)width, (size_t)height };
  return dt_opencl_read_host_from_image_raw(devid, host, image, CLIMG_ORIGIN, region, width * bpp, TRUE);
}

void *dt_opencl_copy_host_to_image(const int devid, void *host, const int width, const int height,
                                   const int bpp)
{
  cl_mem m = dt_opencl_alloc_device(devid, width, height, bpp);
  if(m && dt_opencl_write_host_to_image(devid, host, m, width, height, bpp) != CL_SUCCESS)
  {
    dt_opencl_release_mem_object(m);
    m = NULL;
  }
  return m;
}

int dt_opencl_enqueue_copy_image(const int devid, const cl_mem src, cl_mem dst,
                                 const size_t *orig_src, const size_t *orig_dst, const size_t *region)
{
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  if(!src || !dst || !src->is_image || !dst->is_image || src->fmt != dst->fmt)
    return CL_INVALID_MEM_OBJECT;
  LOCK();
  cmd_begin();
  VkImageCopy ic = { .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                     .srcOffset = { orig_src ? (int32_t)orig_src[0] : 0, orig_src ? (int32_t)orig_src[1] : 0, 0 },
                     .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                     .dstOffset = { orig_dst ? (int32_t)orig_dst[0] : 0, orig_dst ? (int32_t)orig_dst[1] : 0, 0 },
                     .extent = { (uint32_t)region[0], (uint32_t)region[1], 1 } };
  vkCmdCopyImage(g.cmd, src->img, VK_IMAGE_LAYOUT_GENERAL, dst->img, VK_IMAGE_LAYOUT_GENERAL, 1, &ic);
  cmd_barrier();
  UNLOCK();
  return CL_SUCCESS;
}

static int img_buf_copy(const int devid, cl_mem img, cl_mem buf, const size_t offset,
                        const size_t *origin, const size_t *region, const int to_buffer)
{
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  if(!img || !buf || !img->is_image || buf->is_image) return CL_INVALID_MEM_OBJECT;
  const size_t ox = origin ? origin[0] : 0, oy = origin ? origin[1] : 0;
  if(ox + region[0] > (size_t)img->width || oy + region[1] > (size_t)img->height
     || offset + region[0] * region[1] * img->bpp > buf->size)
    return CL_INVALID_VALUE;
  LOCK();
  cmd_begin();
  VkBufferImageCopy bic = { .bufferOffset = offset, .bufferRowLength = 0, .bufferImageHeight = 0,
                            .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
                            .imageOffset = { (int32_t)ox, (int32_t)oy, 0 },
                            .imageExtent = { (uint32_t)region[0], (uint32_t)region[1], 1 } };
  if(to_buffer) vkCmdCopyImageToBuffer(g.cmd, img->img, VK_IMAGE_LAYOUT_GENERAL, buf->buf, 1, &bic);
  else vkCmdCopyBufferToImage(g.cmd, buf->buf, img->img, VK_IMAGE_LAYOUT_GENERAL, 1, &bic);
  cmd_barrier();
  UNLOCK();
  return CL_SUCCESS;
}

int dt_opencl_enqueue_copy_image_to_buffer(const int devid, const cl_mem src_image, cl_mem dst_buffer,
                                           const size_t *origin, const size_t *region, const size_t offset)
{
  return img_buf_copy(devid, src_image, dst_buffer, offset, origin, region, 1);
}

int dt_opencl_enqueue_copy_buffer_to_image(const int devid, const cl_mem src_buffer, cl_mem dst_image,
                                           const size_t offset, const size_t *origin, const size_t *region)
{
  return img_buf_copy(devid, dst_image, src_buffer, offset, origin, region, 0);
}

void *dt_opencl_duplicate_image(const int devid, const cl_mem src)
{
  if(!src || !src->is_image) return NULL;
  cl_mem m = dt_opencl_alloc_device(devid, src->width, src->height, src->bpp);
  const size_t region[2] = { (size_t)src->width, (size_t)src->height };
  if(m && dt_opencl_enqueue_copy_image(devid, src, m, CLIMG_ORIGIN, CLIMG_ORIGIN, region) != CL_SUCCESS)
  {
    dt_opencl_release_mem_object(m);
    m = NULL;
  }
  return m;
}

int dt_opencl_fill_image(const int devid, cl_mem image, const size_t *orig, const size_t *area,
                         const float val)
{
  // vkCmdClearColorImage cannot do sub rectangles: go through the host (blend.c only)
  if(!image || !image->is_image) return CL_INVALID_MEM_OBJECT;
  const size_t n = area[0] * area[1] * (image->bpp / (image->bpp >= 4 ? 4 : 1));
  if(image->bpp < 4) return CL_IMAGE_FORMAT_NOT_SUPPORTED;
  float *tmp = malloc(n * sizeof(float));
  if(!tmp) return CL_OUT_OF_HOST_MEMORY;
  for(size_t i = 0; i < n; i++) tmp[i] = val;
  const cl_int e = dt_opencl_write_host_to_image_raw(devid, tmp, image, orig, area, 0, TRUE);
  free(tmp);
  return e;
}

/* ---------------------------------------------------------------- sync / device ---------- */
gboolean dt_opencl_finish(const int devid)
{
  if(!DEVOK(devid)) return FALSE;
  LOCK();
  const cl_int e = submit_wait();
  UNLOCK();
  return e == CL_SUCCESS;
}

int dtvk_sync(int reset_err)
{
  if(!g.inited) return DT_OPENCL_NODEVICE;
  LOCK();
  submit_wait();
  const cl_int e = g.sticky_err;
  if(reset_err) g.sticky_err = CL_SUCCESS;
  UNLOCK();
  return e;
}

#ifndef DTVK_IN_DARKTABLE
/* standalone versions; inside darktable these come from opencl_dtvk.c, which keeps
   darktable's own policy (priorities, headroom, tiling decisions) */
gboolean dt_opencl_finish_sync_pipe(const int devid, const int pipetype)
{
  (void)pipetype; // async mode not implemented: always synchronous
  return dt_opencl_finish(devid);
}

int dt_opencl_lock_device(const int pipetype)
{
  (void)pipetype;
  if(!g.inited) return -1;
  return 0;
}

void dt_opencl_unlock_device(const int dev) { (void)dev; }
gboolean dt_opencl_is_enabled(void) { return g.inited; }
gboolean dt_opencl_running(void) { return g.inited; }
void dt_opencl_events_reset(const int devid) { (void)devid; g.sticky_err = CL_SUCCESS; }

cl_int dt_opencl_events_flush(const int devid, const gboolean reset)
{
  if(!DEVOK(devid)) return DT_OPENCL_NODEVICE;
  LOCK();
  submit_wait();
  const cl_int e = g.sticky_err;
  if(reset) g.sticky_err = CL_SUCCESS;
  UNLOCK();
  return e;
}

cl_ulong dt_opencl_get_device_available(const int devid)
{
  return DEVOK(devid) ? (cl_ulong)g.budget : 0;
}

dt_opencl_tilemode_t dt_opencl_image_fits_device(const int devid, const int width, const int height,
                                                 const int32_t ibpp, const int32_t obpp,
                                                 const float factor, const float cpu_factor,
                                                 const size_t overhead, const int overlap)
{
  (void)cpu_factor;
  (void)overlap;
  if(!DEVOK(devid)) return DT_OPENCL_FALLBACK;
  if(width > (int)g.props.limits.maxImageDimension2D || height > (int)g.props.limits.maxImageDimension2D)
    return DT_OPENCL_TILING;
  const size_t bpp = (size_t)(ibpp > obpp ? ibpp : obpp);
  const double need = (double)factor * width * height * bpp + overhead;
  return need <= (double)g.budget ? DT_OPENCL_NO_TILING : DT_OPENCL_TILING;
}

int dt_opencl_dev_roundup_width(const int size, const int devid)
{
  const int r = DEVOK(devid) ? g.roundup_wd : 16;
  return ROUNDUP(size, r);
}

int dt_opencl_dev_roundup_height(const int size, const int devid)
{
  const int r = DEVOK(devid) ? g.roundup_ht : 16;
  return ROUNDUP(size, r);
}

gboolean dt_opencl_avoid_atomics(const int devid) { (void)devid; return FALSE; }
gboolean dt_opencl_unified_memory(const int devid) { return DEVOK(devid) ? g.unified : FALSE; }
unsigned int dt_opencl_tiling_align(const int devid) { (void)devid; return 16; }
#endif /* !DTVK_IN_DARKTABLE */

/* debug: write an RGBA/R float image as PFM into $DTVK_DUMP_DIR (darktable writes into its
   own tmp dir; the integration layer can swap the directory) */
void dt_opencl_dump_pipe_pfm(const char *mod, const int devid, const cl_mem img,
                             const gboolean input, const char *pipe)
{
  const char *dir = getenv("DTVK_DUMP_DIR");
  if(!dir || !img || !img->is_image || (img->bpp != 16 && img->bpp != 4)) return;
  const int w = img->width, h = img->height, ch = img->bpp / 4;
  float *buf = malloc((size_t)w * h * img->bpp);
  if(!buf) return;
  if(dt_opencl_copy_image_to_host(devid, buf, img, w, h, img->bpp) == CL_SUCCESS)
  {
    char path[1024];
    snprintf(path, sizeof(path), "%s/%s_%s_%s.pfm", dir, pipe ? pipe : "pipe", mod ? mod : "mod",
             input ? "in" : "out");
    FILE *f = DTVK_FOPEN(path, "wb");
    if(f)
    {
      fprintf(f, "%s\n%d %d\n-1.0\n", ch == 1 ? "Pf" : "PF", w, h);
      for(int y = h - 1; y >= 0; y--) /* PFM is bottom-up */
        for(int x = 0; x < w; x++)
          fwrite(buf + ((size_t)y * w + x) * ch, sizeof(float), ch == 1 ? 1 : 3, f);
      fclose(f);
    }
  }
  free(buf);
}
