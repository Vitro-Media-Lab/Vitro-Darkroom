/* dump clspv reflection as parsed by dtvk_reflect: reflect_dump file.spv [kernel] */
#include "dtvk_reflect.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
int main(int argc, char **argv)
{
  if(argc < 2) { fprintf(stderr, "usage: %s file.spv [kernel]\n", argv[0]); return 2; }
  FILE *f = fopen(argv[1], "rb");
  if(!f) { perror(argv[1]); return 1; }
  fseek(f, 0, SEEK_END); long n = ftell(f); fseek(f, 0, SEEK_SET);
  uint32_t *w = malloc(n);
  if(fread(w, 1, n, f) != (size_t)n) return 1;
  fclose(f);
  dtvk_reflection_t r;
  if(dtvk_reflect_parse(w, n / 4, &r)) { fprintf(stderr, "parse failed: %s\n", r.error); return 1; }
  printf("revision %d, %d kernels, %d literal samplers, %d constant data, wg spec %s (%u %u %u), module push constant bytes %u%s%s\n",
         r.revision, r.nkernels, r.nlit, r.nconst, r.has_wg_spec ? "yes" : "no", r.wg_spec[0],
         r.wg_spec[1], r.wg_spec[2], r.pc_size, r.error[0] ? ", note: " : "", r.error);
  for(int i = 0; i < r.nlit; i++)
    printf("  literal sampler set %u binding %u mask 0x%x\n", r.lit[i].set, r.lit[i].binding, r.lit[i].mask);
  for(int i = 0; i < r.nkernels; i++)
  {
    const dtvk_kinfo_t *k = &r.kernels[i];
    if(argc > 2 && strcmp(argv[2], k->name)) continue;
    printf("kernel %s: %d args, push constants %u bytes%s\n", k->name, k->nargs,
           dtvk_reflect_kernel_pc_size(&r, k), k->reqd_wg[0] ? " (reqd_work_group_size)" : "");
    for(int a = 0; a < k->nargs; a++)
    {
      const dtvk_arginfo_t *x = &k->args[a];
      printf("  %2d %-14s %-16s", a, x->name, dtvk_argkind_name(x->kind));
      if(x->kind == DTVK_ARG_POD_PUSH) printf(" offset %u size %u", x->offset, x->size);
      else if(x->kind == DTVK_ARG_LOCAL) printf(" spec_id %u elem %u", x->spec_id, x->elem_size);
      else if(x->kind == DTVK_ARG_POD_SSBO || x->kind == DTVK_ARG_POD_UBO)
        printf(" set %u binding %u offset %u size %u", x->set, x->binding, x->offset, x->size);
      else if(x->kind != DTVK_ARG_UNSET) printf(" set %u binding %u", x->set, x->binding);
      printf("\n");
    }
  }
  dtvk_reflect_free(&r);
  free(w);
  return 0;
}
