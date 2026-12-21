/*
 * vkdiag: what the phone's Vulkan driver offers, as JSON for the diagnostics
 * screen. Independent of darktable: answers "can dtvk run here at all" even when
 * the engine library failed to load.
 *
 * Reports: instance/device API version, device name and type, driver name/info
 * (VK_KHR_driver_properties or 1.2), memory heaps, and the features the clspv
 * kernels care about: shaderFloat64, shaderInt64, shaderInt16, variablePointers,
 * shaderInt8 + storage 8 bit, shaderFloat16, and float controls (denorm/rounding
 * behaviour, relevant to spektrafilm's precision).
 */
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>

typedef struct { char *s; size_t n, cap; } sb_t;

static void sb_add(sb_t *b, const char *fmt, ...)
{
  va_list ap;
  for(;;)
  {
    va_start(ap, fmt);
    const int need = vsnprintf(b->s ? b->s + b->n : NULL, b->s ? b->cap - b->n : 0, fmt, ap);
    va_end(ap);
    if(need < 0) return;
    if(b->s && b->n + (size_t)need < b->cap) { b->n += (size_t)need; return; }
    size_t cap = b->cap ? b->cap * 2 : 4096;
    while(cap < b->n + (size_t)need + 1) cap *= 2;
    char *ns = realloc(b->s, cap);
    if(!ns) return;
    b->s = ns; b->cap = cap;
  }
}

static int has_ext(const VkExtensionProperties *e, uint32_t n, const char *name)
{
  for(uint32_t i = 0; i < n; i++) if(!strcmp(e[i].extensionName, name)) return 1;
  return 0;
}

static void json_str(sb_t *b, const char *s)
{
  sb_add(b, "\"");
  for(; s && *s; s++)
  {
    if(*s == '"' || *s == '\\') sb_add(b, "\\%c", *s);
    else if((unsigned char)*s < 0x20) sb_add(b, " ");
    else sb_add(b, "%c", *s);
  }
  sb_add(b, "\"");
}

#define VER(v) VK_API_VERSION_MAJOR(v), VK_API_VERSION_MINOR(v), VK_API_VERSION_PATCH(v)

char *dtjni_vulkan_report_json(void)
{
  sb_t b = { 0 };
  uint32_t iver = VK_API_VERSION_1_0;
  PFN_vkEnumerateInstanceVersion eiv =
      (PFN_vkEnumerateInstanceVersion)vkGetInstanceProcAddr(NULL, "vkEnumerateInstanceVersion");
  if(eiv) eiv(&iver);
  sb_add(&b, "{\"instance_version\":\"%u.%u.%u\"", VER(iver));
  if(iver < VK_API_VERSION_1_1)
  {
    sb_add(&b, ",\"error\":\"Vulkan 1.1 not available\",\"devices\":[]}");
    return b.s;
  }

  VkApplicationInfo app = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO, .pApplicationName = "dt-darkroom diag",
                            .apiVersion = VK_API_VERSION_1_1 };
  VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app };
  VkInstance inst = VK_NULL_HANDLE;
  VkResult r = vkCreateInstance(&ici, NULL, &inst);
  if(r != VK_SUCCESS)
  {
    sb_add(&b, ",\"error\":\"vkCreateInstance failed (%d)\",\"devices\":[]}", (int)r);
    return b.s;
  }

  uint32_t ndev = 0;
  vkEnumeratePhysicalDevices(inst, &ndev, NULL);
  VkPhysicalDevice *devs = calloc(ndev ? ndev : 1, sizeof(*devs));
  vkEnumeratePhysicalDevices(inst, &ndev, devs);
  sb_add(&b, ",\"devices\":[");
  for(uint32_t d = 0; d < ndev; d++)
  {
    VkPhysicalDevice pd = devs[d];
    uint32_t next = 0;
    vkEnumerateDeviceExtensionProperties(pd, NULL, &next, NULL);
    VkExtensionProperties *ext = calloc(next ? next : 1, sizeof(*ext));
    vkEnumerateDeviceExtensionProperties(pd, NULL, &next, ext);

    VkPhysicalDeviceProperties base;
    vkGetPhysicalDeviceProperties(pd, &base);
    const int v12 = base.apiVersion >= VK_API_VERSION_1_2;
    const int has_driver = v12 || has_ext(ext, next, "VK_KHR_driver_properties");
    const int has_fc = v12 || has_ext(ext, next, "VK_KHR_shader_float_controls");
    const int has_f16i8 = v12 || has_ext(ext, next, "VK_KHR_shader_float16_int8");
    const int has_8bit = v12 || has_ext(ext, next, "VK_KHR_8bit_storage");

    /* properties chain */
    VkPhysicalDeviceDriverProperties drv = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES };
    VkPhysicalDeviceFloatControlsProperties fc = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FLOAT_CONTROLS_PROPERTIES };
    VkPhysicalDeviceSubgroupProperties sg = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES };
    VkPhysicalDeviceProperties2 p2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &sg };
    if(has_driver) { drv.pNext = p2.pNext; p2.pNext = &drv; }
    if(has_fc) { fc.pNext = p2.pNext; p2.pNext = &fc; }
    vkGetPhysicalDeviceProperties2(pd, &p2);

    /* features chain */
    VkPhysicalDeviceVariablePointersFeatures vp = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VARIABLE_POINTERS_FEATURES };
    VkPhysicalDevice16BitStorageFeatures s16 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES, .pNext = &vp };
    VkPhysicalDeviceShaderFloat16Int8Features f16i8 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES };
    VkPhysicalDevice8BitStorageFeatures s8 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_8BIT_STORAGE_FEATURES };
    VkPhysicalDeviceFeatures2 f2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &s16 };
    if(has_f16i8) { f16i8.pNext = f2.pNext; f2.pNext = &f16i8; }
    if(has_8bit) { s8.pNext = f2.pNext; f2.pNext = &s8; }
    vkGetPhysicalDeviceFeatures2(pd, &f2);

    VkPhysicalDeviceMemoryProperties mem;
    vkGetPhysicalDeviceMemoryProperties(pd, &mem);

    static const char *types[] = { "other", "integrated", "discrete", "virtual", "cpu" };
    sb_add(&b, "%s{\"name\":", d ? "," : "");
    json_str(&b, base.deviceName);
    sb_add(&b, ",\"type\":\"%s\",\"api_version\":\"%u.%u.%u\",\"vendor_id\":%u,\"device_id\":%u,\"driver_version_raw\":%u",
           base.deviceType <= 4 ? types[base.deviceType] : "?", VER(base.apiVersion), base.vendorID, base.deviceID,
           base.driverVersion);
    if(has_driver)
    {
      sb_add(&b, ",\"driver_name\":");
      json_str(&b, drv.driverName);
      sb_add(&b, ",\"driver_info\":");
      json_str(&b, drv.driverInfo);
    }
    const VkPhysicalDeviceFeatures *f = &f2.features;
    sb_add(&b, ",\"features\":{\"shaderFloat64\":%s,\"shaderInt64\":%s,\"shaderInt16\":%s,"
               "\"variablePointers\":%s,\"variablePointersStorageBuffer\":%s,"
               "\"storageBuffer16BitAccess\":%s,\"shaderInt8\":%s,\"shaderFloat16\":%s,"
               "\"storageBuffer8BitAccess\":%s}",
           f->shaderFloat64 ? "true" : "false", f->shaderInt64 ? "true" : "false",
           f->shaderInt16 ? "true" : "false", vp.variablePointers ? "true" : "false",
           vp.variablePointersStorageBuffer ? "true" : "false", s16.storageBuffer16BitAccess ? "true" : "false",
           has_f16i8 && f16i8.shaderInt8 ? "true" : "false", has_f16i8 && f16i8.shaderFloat16 ? "true" : "false",
           has_8bit && s8.storageBuffer8BitAccess ? "true" : "false");
    if(has_fc)
      sb_add(&b, ",\"float_controls\":{\"denormPreserve32\":%s,\"denormFlushToZero32\":%s,"
                 "\"roundingModeRTE32\":%s,\"signedZeroInfNanPreserve32\":%s}",
             fc.shaderDenormPreserveFloat32 ? "true" : "false", fc.shaderDenormFlushToZeroFloat32 ? "true" : "false",
             fc.shaderRoundingModeRTEFloat32 ? "true" : "false",
             fc.shaderSignedZeroInfNanPreserveFloat32 ? "true" : "false");
    else
      sb_add(&b, ",\"float_controls\":null");
    sb_add(&b, ",\"limits\":{\"maxComputeWorkGroupInvocations\":%u,\"maxComputeSharedMemorySize\":%u,"
               "\"maxStorageBufferRange\":%u,\"maxMemoryAllocationCount\":%u,\"subgroupSize\":%u}",
           base.limits.maxComputeWorkGroupInvocations, base.limits.maxComputeSharedMemorySize,
           base.limits.maxStorageBufferRange, base.limits.maxMemoryAllocationCount, sg.subgroupSize);
    sb_add(&b, ",\"heaps\":[");
    for(uint32_t h = 0; h < mem.memoryHeapCount; h++)
      sb_add(&b, "%s{\"size_mb\":%llu,\"device_local\":%s}", h ? "," : "",
             (unsigned long long)(mem.memoryHeaps[h].size >> 20),
             (mem.memoryHeaps[h].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) ? "true" : "false");
    sb_add(&b, "],\"extensions\":%u}", next);
    free(ext);
  }
  sb_add(&b, "]}");
  free(devs);
  vkDestroyInstance(inst, NULL);
  return b.s;
}
