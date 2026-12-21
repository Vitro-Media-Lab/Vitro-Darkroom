/*
  dtvk_reflect.c: clspv reflection parser. See dtvk_reflect.h.
  Instruction numbers follow SPIRV-Headers NonSemanticClspvReflection.h (revision 6;
  clspv 709972b emits revision 5, same numbering for everything used here).
*/
#include "dtvk_reflect.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

enum
{
  OP_STRING = 7,
  OP_EXTINSTIMPORT = 11,
  OP_EXTINST = 12,
  OP_CONSTANT = 43,
};

enum
{
  R_Kernel = 1,
  R_ArgumentInfo = 2,
  R_ArgumentStorageBuffer = 3,
  R_ArgumentUniform = 4,
  R_ArgumentPodStorageBuffer = 5,
  R_ArgumentPodUniform = 6,
  R_ArgumentPodPushConstant = 7,
  R_ArgumentSampledImage = 8,
  R_ArgumentStorageImage = 9,
  R_ArgumentSampler = 10,
  R_ArgumentWorkgroup = 11,
  R_SpecConstantWorkgroupSize = 12,
  R_SpecConstantGlobalOffset = 13,
  R_SpecConstantWorkDim = 14,
  R_PushConstantGlobalOffset = 15,
  R_PushConstantEnqueuedLocalSize = 16,
  R_PushConstantGlobalSize = 17,
  R_PushConstantRegionOffset = 18,
  R_PushConstantNumWorkgroups = 19,
  R_PushConstantRegionGroupOffset = 20,
  R_ConstantDataStorageBuffer = 21,
  R_ConstantDataUniform = 22,
  R_LiteralSampler = 23,
  R_PropertyRequiredWorkgroupSize = 24,
};

typedef struct
{
  uint32_t bound;
  const char **str;   // id -> string (points into words)
  uint32_t *cval;     // id -> constant value
  uint8_t *isconst;
  uint32_t refl_set;  // ext inst import id of the reflection set, 0 if none
  uint32_t *info_name; // ArgumentInfo result id -> name string id
} ctx_t;

static uint32_t C(const ctx_t *c, uint32_t id, int *ok)
{
  if(id >= c->bound || !c->isconst[id])
  {
    *ok = 0;
    return 0;
  }
  return c->cval[id];
}

static const char *S(const ctx_t *c, uint32_t id)
{
  return (id < c->bound && c->str[id]) ? c->str[id] : "";
}

const char *dtvk_argkind_name(dtvk_argkind_t k)
{
  static const char *n[] = { "unset", "buffer", "ubo", "pod_push", "pod_ssbo",
                             "pod_ubo", "sampled_image", "storage_image", "sampler", "local" };
  return (k >= 0 && k <= DTVK_ARG_LOCAL) ? n[k] : "?";
}

static dtvk_kinfo_t *kernel_by_decl(dtvk_reflection_t *r, uint32_t decl)
{
  for(int i = 0; i < r->nkernels; i++)
    if(r->kernels[i].decl_id == decl) return &r->kernels[i];
  return NULL;
}

static int hexval(char ch)
{
  if(ch >= '0' && ch <= '9') return ch - '0';
  if(ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
  if(ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
  return -1;
}

static void set_pc(int *slot, uint32_t off, uint32_t size, dtvk_reflection_t *r)
{
  slot[0] = (int)off;
  slot[1] = (int)size;
  if(off + size > r->pc_size) r->pc_size = off + size;
}

int dtvk_reflect_parse(const uint32_t *w, size_t n, dtvk_reflection_t *r)
{
  memset(r, 0, sizeof(*r));
  r->work_dim_spec = -1;
  for(int i = 0; i < 3; i++) r->global_offset_spec[i] = -1;
  int *pcs = (int *)&r->pc;
  for(size_t i = 0; i < sizeof(r->pc) / sizeof(int); i++) pcs[i] = -1;

  if(n < 5 || w[0] != 0x07230203u)
  {
    snprintf(r->error, sizeof(r->error), "not a SPIR-V module (magic %08x)", n ? w[0] : 0);
    return -1;
  }
  ctx_t c = { 0 };
  c.bound = w[3];
  c.str = calloc(c.bound, sizeof(char *));
  c.cval = calloc(c.bound, sizeof(uint32_t));
  c.isconst = calloc(c.bound, 1);
  c.info_name = calloc(c.bound, sizeof(uint32_t));
  if(!c.str || !c.cval || !c.isconst || !c.info_name) goto oom;

  // pass 1: strings, constants, ext inst import, kernels count
  int nk = 0;
  for(size_t i = 5; i < n;)
  {
    const uint32_t wc = w[i] >> 16, op = w[i] & 0xffff;
    if(wc == 0 || i + wc > n)
    {
      snprintf(r->error, sizeof(r->error), "malformed instruction at word %zu", i);
      goto fail;
    }
    if(op == OP_STRING && wc >= 3 && w[i + 1] < c.bound)
      c.str[w[i + 1]] = (const char *)&w[i + 2];
    else if(op == OP_EXTINSTIMPORT && wc >= 3)
    {
      const char *nm = (const char *)&w[i + 2];
      if(!strncmp(nm, "NonSemantic.ClspvReflection.", 28))
      {
        c.refl_set = w[i + 1];
        r->revision = atoi(nm + 28);
      }
    }
    else if(op == OP_CONSTANT && wc >= 4 && w[i + 2] < c.bound)
    {
      c.cval[w[i + 2]] = w[i + 3];
      c.isconst[w[i + 2]] = 1;
    }
    else if(op == OP_EXTINST && wc >= 5 && c.refl_set && w[i + 3] == c.refl_set
            && w[i + 4] == R_Kernel)
      nk++;
    i += wc;
  }
  if(!c.refl_set)
  {
    snprintf(r->error, sizeof(r->error), "no NonSemantic.ClspvReflection import (not clspv output?)");
    goto fail;
  }
  r->kernels = calloc(nk ? nk : 1, sizeof(dtvk_kinfo_t));
  if(!r->kernels) goto oom;

  // pass 2: reflection instructions (Kernel always precedes its arguments in clspv output,
  // but do not rely on it: collect kernels first)
  for(int pass = 0; pass < 2; pass++)
    for(size_t i = 5; i < n;)
    {
      const uint32_t wc = w[i] >> 16, op = w[i] & 0xffff;
      if(op == OP_EXTINST && wc >= 5 && w[i + 3] == c.refl_set)
      {
        const uint32_t res = w[i + 2], inst = w[i + 4];
        const uint32_t *o = &w[i + 5];
        const int no = (int)wc - 5;
        int ok = 1;
        if(pass == 0)
        {
          if(inst == R_Kernel && no >= 2)
          {
            dtvk_kinfo_t *k = &r->kernels[r->nkernels++];
            k->decl_id = res;
            snprintf(k->name, sizeof(k->name), "%s", S(&c, o[1]));
            if(no >= 3) k->nargs = (int)C(&c, o[2], &ok);
          }
          else if(inst == R_ArgumentInfo && no >= 1 && res < c.bound)
            c.info_name[res] = o[0];
        }
        else
        {
          dtvk_kinfo_t *k = NULL;
          dtvk_arginfo_t *a = NULL;
          switch(inst)
          {
            case R_ArgumentStorageBuffer:
            case R_ArgumentUniform:
            case R_ArgumentSampledImage:
            case R_ArgumentStorageImage:
            case R_ArgumentSampler:
            case R_ArgumentPodStorageBuffer:
            case R_ArgumentPodUniform:
            case R_ArgumentPodPushConstant:
            case R_ArgumentWorkgroup:
            {
              k = kernel_by_decl(r, o[0]);
              const uint32_t ord = C(&c, o[1], &ok);
              if(!k || !ok || ord >= DTVK_MAX_ARGS)
              {
                snprintf(r->error, sizeof(r->error), "bad argument reflection (inst %u)", inst);
                goto fail;
              }
              a = &k->args[ord];
              if((int)ord + 1 > k->nargs) k->nargs = (int)ord + 1;
              int infoidx = -1;
              if(inst == R_ArgumentPodPushConstant)
              {
                a->kind = DTVK_ARG_POD_PUSH;
                a->offset = C(&c, o[2], &ok);
                a->size = C(&c, o[3], &ok);
                if(a->offset + a->size > r->pc_size) r->pc_size = a->offset + a->size;
                infoidx = 4;
              }
              else if(inst == R_ArgumentPodStorageBuffer || inst == R_ArgumentPodUniform)
              {
                a->kind = inst == R_ArgumentPodUniform ? DTVK_ARG_POD_UBO : DTVK_ARG_POD_SSBO;
                a->set = C(&c, o[2], &ok);
                a->binding = C(&c, o[3], &ok);
                a->offset = C(&c, o[4], &ok);
                a->size = C(&c, o[5], &ok);
                infoidx = 6;
              }
              else if(inst == R_ArgumentWorkgroup)
              {
                a->kind = DTVK_ARG_LOCAL;
                a->spec_id = C(&c, o[2], &ok);
                a->elem_size = C(&c, o[3], &ok);
                infoidx = 4;
              }
              else
              {
                a->kind = inst == R_ArgumentStorageBuffer ? DTVK_ARG_BUFFER
                        : inst == R_ArgumentUniform       ? DTVK_ARG_UBO
                        : inst == R_ArgumentSampledImage  ? DTVK_ARG_SAMPLED_IMAGE
                        : inst == R_ArgumentStorageImage  ? DTVK_ARG_STORAGE_IMAGE
                                                          : DTVK_ARG_SAMPLER;
                a->set = C(&c, o[2], &ok);
                a->binding = C(&c, o[3], &ok);
                infoidx = 4;
              }
              if(infoidx >= 0 && no > infoidx && o[infoidx] < c.bound)
                snprintf(a->name, sizeof(a->name), "%s", S(&c, c.info_name[o[infoidx]]));
              break;
            }
            case R_SpecConstantWorkgroupSize:
              r->has_wg_spec = 1;
              for(int d = 0; d < 3; d++) r->wg_spec[d] = C(&c, o[d], &ok);
              break;
            case R_SpecConstantGlobalOffset:
              for(int d = 0; d < 3; d++) r->global_offset_spec[d] = (int)C(&c, o[d], &ok);
              break;
            case R_SpecConstantWorkDim:
              r->work_dim_spec = (int)C(&c, o[0], &ok);
              break;
            case R_PushConstantGlobalOffset:
              set_pc(r->pc.global_offset, C(&c, o[0], &ok), C(&c, o[1], &ok), r);
              break;
            case R_PushConstantEnqueuedLocalSize:
              set_pc(r->pc.enqueued_local_size, C(&c, o[0], &ok), C(&c, o[1], &ok), r);
              break;
            case R_PushConstantGlobalSize:
              set_pc(r->pc.global_size, C(&c, o[0], &ok), C(&c, o[1], &ok), r);
              break;
            case R_PushConstantRegionOffset:
              set_pc(r->pc.region_offset, C(&c, o[0], &ok), C(&c, o[1], &ok), r);
              break;
            case R_PushConstantNumWorkgroups:
              set_pc(r->pc.num_workgroups, C(&c, o[0], &ok), C(&c, o[1], &ok), r);
              break;
            case R_PushConstantRegionGroupOffset:
              set_pc(r->pc.region_group_offset, C(&c, o[0], &ok), C(&c, o[1], &ok), r);
              break;
            case R_LiteralSampler:
              if(r->nlit < DTVK_MAX_LITSAMPLERS)
              {
                dtvk_litsampler_t *l = &r->lit[r->nlit++];
                l->set = C(&c, o[0], &ok);
                l->binding = C(&c, o[1], &ok);
                l->mask = C(&c, o[2], &ok);
              }
              break;
            case R_ConstantDataStorageBuffer:
            case R_ConstantDataUniform:
              if(r->nconst < DTVK_MAX_CONSTDATA)
              {
                dtvk_constdata_t *cd = &r->constdata[r->nconst++];
                cd->set = C(&c, o[0], &ok);
                cd->binding = C(&c, o[1], &ok);
                cd->is_ubo = inst == R_ConstantDataUniform;
                const char *hex = S(&c, o[2]);
                const size_t hl = strlen(hex);
                cd->size = hl / 2;
                cd->data = malloc(cd->size ? cd->size : 1);
                if(!cd->data) goto oom;
                for(size_t b = 0; b < cd->size; b++)
                  cd->data[b] = (uint8_t)(hexval(hex[2 * b]) << 4 | hexval(hex[2 * b + 1]));
              }
              break;
            case R_PropertyRequiredWorkgroupSize:
              k = kernel_by_decl(r, o[0]);
              if(k)
                for(int d = 0; d < 3; d++) k->reqd_wg[d] = C(&c, o[1 + d], &ok);
              break;
            case R_Kernel:
            case R_ArgumentInfo:
              break;
            default:
              // pointer push constants, printf, program scope variables, image channel
              // info: not used by darktable kernels so far; flag loudly.
              snprintf(r->error, sizeof(r->error),
                       "unsupported clspv reflection instruction %u (ignored)", inst);
              break;
          }
          if(!ok)
          {
            snprintf(r->error, sizeof(r->error), "non-constant operand in reflection inst %u", inst);
            goto fail;
          }
        }
      }
      i += wc;
    }

  free(c.str);
  free(c.cval);
  free(c.isconst);
  free(c.info_name);
  return 0;

oom:
  snprintf(r->error, sizeof(r->error), "out of memory");
fail:
  free(c.str);
  free(c.cval);
  free(c.isconst);
  free(c.info_name);
  return -1;
}

void dtvk_reflect_free(dtvk_reflection_t *r)
{
  for(int i = 0; i < r->nconst; i++) free(r->constdata[i].data);
  free(r->kernels);
  memset(r, 0, sizeof(*r));
}

const dtvk_kinfo_t *dtvk_reflect_find(const dtvk_reflection_t *r, const char *name)
{
  for(int i = 0; i < r->nkernels; i++)
    if(!strcmp(r->kernels[i].name, name)) return &r->kernels[i];
  return NULL;
}

uint32_t dtvk_reflect_kernel_pc_size(const dtvk_reflection_t *r, const dtvk_kinfo_t *k)
{
  uint32_t m = 0;
  for(int i = 0; i < k->nargs; i++)
    if(k->args[i].kind == DTVK_ARG_POD_PUSH && k->args[i].offset + k->args[i].size > m)
      m = k->args[i].offset + k->args[i].size;
  const int *pcs = (const int *)&r->pc;
  for(size_t i = 0; i + 1 < sizeof(r->pc) / sizeof(int); i += 2)
    if(pcs[i] >= 0 && (uint32_t)(pcs[i] + pcs[i + 1]) > m) m = (uint32_t)(pcs[i] + pcs[i + 1]);
  return (m + 3u) & ~3u;
}
