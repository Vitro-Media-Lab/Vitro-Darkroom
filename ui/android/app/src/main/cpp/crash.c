/*
 * crash.c: local native crash report for dt darkroom (no network, nothing leaves the phone).
 *
 * On SIGSEGV/SIGBUS/SIGFPE/SIGILL/SIGABRT/SIGTRAP the handler writes a short report to the file
 * given by CrashReporter.kt (filesDir/crash/native_<process>.txt): signal, code, fault address,
 * thread, pc/lr/sp and an unwind backtrace as "library + offset (nearest symbol)". Then it puts
 * back the handler that was there before the first install (Android's debuggerd handler, via
 * ART's sigchain) and calls it, so the tombstone and logcat crash dump still happen.
 *
 * Only async-signal-safe calls in the report path: open/write/read/close/fsync, clock_gettime,
 * plus _Unwind_Backtrace and dladdr (both take only the linker's recursive lock, never malloc).
 * No snprintf, no malloc: numbers are formatted by hand.
 *
 * darktable's dt_init installs its own SIGSEGV handler (it forks gdb) and re-sets the other
 * handlers with signal(), which drops SA_SIGINFO. dtjni calls dtjni_crash_retake() after
 * dte_init so that this handler is in charge again; the saved originals stay those from the
 * first install, i.e. Android's.
 */
#include <jni.h>
#include <signal.h>
#include <unistd.h>
#include <fcntl.h>
#include <string.h>
#include <stdint.h>
#include <time.h>
#include <dlfcn.h>
#include <unwind.h>
#include <ucontext.h>
#include <stdatomic.h>
#include <sys/syscall.h>
#include <android/log.h>

#define TAG "dt-crash"

static const int k_signals[] = { SIGSEGV, SIGBUS, SIGFPE, SIGILL, SIGABRT, SIGTRAP };
#define N_SIGNALS ((int)(sizeof(k_signals) / sizeof(k_signals[0])))

static struct sigaction g_old[N_SIGNALS];
static int g_installed = 0;
static char g_path[512];
static char g_tag[128];
static atomic_int g_busy = 0;

/* ---- signal-safe formatting ------------------------------------------------------------------ */

static void put(int fd, const char *s)
{
  if(!s) return;
  size_t n = 0;
  while(s[n]) n++;
  while(n > 0)
  {
    ssize_t w = write(fd, s, n);
    if(w <= 0) return;
    s += w;
    n -= (size_t)w;
  }
}

static void put_dec(int fd, long long v)
{
  char b[24];
  int i = (int)sizeof(b) - 1;
  b[i] = 0;
  int neg = v < 0;
  unsigned long long u = neg ? (unsigned long long)(-(v + 1)) + 1ULL : (unsigned long long)v;
  do { b[--i] = (char)('0' + (u % 10)); u /= 10; } while(u && i > 1);
  if(neg) b[--i] = '-';
  put(fd, b + i);
}

static void put_hex(int fd, uintptr_t v)
{
  char b[2 + 16 + 1];
  int i = (int)sizeof(b) - 1;
  b[i] = 0;
  do { b[--i] = "0123456789abcdef"[v & 15]; v >>= 4; } while(v && i > 2);
  b[--i] = 'x';
  b[--i] = '0';
  put(fd, b + i);
}

static const char *sig_name(int sig)
{
  switch(sig)
  {
    case SIGSEGV: return "SIGSEGV";
    case SIGBUS: return "SIGBUS";
    case SIGFPE: return "SIGFPE";
    case SIGILL: return "SIGILL";
    case SIGABRT: return "SIGABRT";
    case SIGTRAP: return "SIGTRAP";
    default: return "signal";
  }
}

static const char *base_name(const char *p)
{
  const char *b = p;
  for(const char *c = p; c && *c; c++)
    if(*c == '/') b = c + 1;
  return b;
}

/* ---- backtrace ------------------------------------------------------------------------------- */

#define MAX_FRAMES 40

struct frames
{
  uintptr_t pc[MAX_FRAMES];
  int n;
};

static _Unwind_Reason_Code unwind_cb(struct _Unwind_Context *ctx, void *arg)
{
  struct frames *f = (struct frames *)arg;
  uintptr_t pc = (uintptr_t)_Unwind_GetIP(ctx);
  if(pc)
  {
    if(f->n >= MAX_FRAMES) return _URC_END_OF_STACK;
    f->pc[f->n++] = pc;
  }
  return _URC_NO_REASON;
}

static void put_frame(int fd, int i, uintptr_t pc, const char *note)
{
  put(fd, "  #");
  if(i < 10) put(fd, "0");
  put_dec(fd, i);
  put(fd, "  ");
  Dl_info di;
  memset(&di, 0, sizeof(di));
  if(pc && dladdr((void *)pc, &di) && di.dli_fname)
  {
    put_hex(fd, pc - (uintptr_t)di.dli_fbase);
    put(fd, "  ");
    put(fd, base_name(di.dli_fname));
    if(di.dli_sname && di.dli_saddr)
    {
      put(fd, " (");
      put(fd, di.dli_sname);
      put(fd, "+");
      put_dec(fd, (long long)(pc - (uintptr_t)di.dli_saddr));
      put(fd, ")");
    }
  }
  else
  {
    put_hex(fd, pc);
    put(fd, "  ?");
  }
  if(note) put(fd, note);
  put(fd, "\n");
}

static void put_thread_name(int fd, pid_t tid)
{
  /* /proc/self/task/<tid>/comm */
  char path[64] = "/proc/self/task/";
  char num[24];
  int i = (int)sizeof(num) - 1;
  num[i] = 0;
  long t = tid;
  do { num[--i] = (char)('0' + t % 10); t /= 10; } while(t && i > 0);
  size_t p = strlen(path);
  for(const char *c = num + i; *c && p < sizeof(path) - 6; c++) path[p++] = *c;
  memcpy(path + p, "/comm", 6);
  int cfd = open(path, O_RDONLY | O_CLOEXEC);
  if(cfd < 0) return;
  char name[32];
  ssize_t n = read(cfd, name, sizeof(name) - 1);
  close(cfd);
  if(n <= 0) return;
  name[n] = 0;
  for(ssize_t k = 0; k < n; k++)
    if(name[k] == '\n') name[k] = 0;
  put(fd, " \"");
  put(fd, name);
  put(fd, "\"");
}

static void write_report(int sig, siginfo_t *info, void *ucv)
{
  int fd = open(g_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if(fd < 0) return;
  struct timespec ts;
  clock_gettime(CLOCK_REALTIME, &ts);

  put(fd, "native crash\n");
  put(fd, g_tag);
  put(fd, "\ntime ");
  put_dec(fd, (long long)ts.tv_sec);
  put(fd, " (unix seconds)\n");
  put(fd, sig_name(sig));
  put(fd, " (");
  put_dec(fd, sig);
  put(fd, "), code ");
  put_dec(fd, info ? info->si_code : 0);
  put(fd, ", fault addr ");
  put_hex(fd, info ? (uintptr_t)info->si_addr : 0);
  put(fd, "\npid ");
  put_dec(fd, getpid());
  put(fd, ", tid ");
  pid_t tid = gettid();
  put_dec(fd, tid);
  put_thread_name(fd, tid);
  put(fd, "\n");

  uintptr_t pc = 0, lr = 0, sp = 0;
#if defined(__aarch64__)
  if(ucv)
  {
    const ucontext_t *uc = (const ucontext_t *)ucv;
    pc = (uintptr_t)uc->uc_mcontext.pc;
    lr = (uintptr_t)uc->uc_mcontext.regs[30];
    sp = (uintptr_t)uc->uc_mcontext.sp;
  }
#elif defined(__x86_64__)
  if(ucv)
  {
    const ucontext_t *uc = (const ucontext_t *)ucv;
    pc = (uintptr_t)uc->uc_mcontext.gregs[REG_RIP];
    sp = (uintptr_t)uc->uc_mcontext.gregs[REG_RSP];
  }
#endif
  put(fd, "pc ");
  put_hex(fd, pc);
  put(fd, "  lr ");
  put_hex(fd, lr);
  put(fd, "  sp ");
  put_hex(fd, sp);
  put(fd, "\n\nfault site (registers):\n");
  put_frame(fd, 0, pc, "  <- pc");
  if(lr) put_frame(fd, 1, lr, "  <- lr (caller)");

  struct frames f;
  f.n = 0;
  _Unwind_Backtrace(unwind_cb, &f);
  /* the unwind starts in this handler: skip to the faulting pc when it shows up */
  int start = 0;
  for(int i = 0; i < f.n; i++)
    if(f.pc[i] == pc || f.pc[i] + 4 == pc || f.pc[i] == pc + 4)
    {
      start = i;
      break;
    }
  put(fd, "\nbacktrace (unwind):\n");
  for(int i = start; i < f.n; i++) put_frame(fd, i - start, f.pc[i], NULL);
  put(fd, "\nOffsets are into the stripped .so in the APK; symbolize with llvm-addr2line -f -e <unstripped lib> <offset>.\n");
  fsync(fd);
  close(fd);
}

/* ---- handler --------------------------------------------------------------------------------- */

static int index_of(int sig)
{
  for(int i = 0; i < N_SIGNALS; i++)
    if(k_signals[i] == sig) return i;
  return -1;
}

static void handler(int sig, siginfo_t *info, void *ucv)
{
  int expected = 0;
  if(g_path[0] && atomic_compare_exchange_strong(&g_busy, &expected, 1)) write_report(sig, info, ucv);

  /* hand over to the original handler (debuggerd): tombstone, logcat, then the process ends */
  int i = index_of(sig);
  if(i >= 0)
  {
    sigaction(sig, &g_old[i], NULL);
    if(g_old[i].sa_flags & SA_SIGINFO)
    {
      if(g_old[i].sa_sigaction)
      {
        g_old[i].sa_sigaction(sig, info, ucv);
        return;
      }
    }
    else if(g_old[i].sa_handler != SIG_DFL && g_old[i].sa_handler != SIG_IGN)
    {
      g_old[i].sa_handler(sig);
      return;
    }
  }
  else
  {
    signal(sig, SIG_DFL);
  }
  /* default action: a fault re-raises on return; send anything else (abort, kill) again */
  if(!info || info->si_code <= 0 || sig == SIGABRT) syscall(SYS_tgkill, getpid(), gettid(), sig);
}

static void install_all(int save)
{
  struct sigaction sa;
  memset(&sa, 0, sizeof(sa));
  sigemptyset(&sa.sa_mask);
  sa.sa_sigaction = handler;
  sa.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_RESTART;
  for(int i = 0; i < N_SIGNALS; i++)
    sigaction(k_signals[i], &sa, save ? &g_old[i] : NULL);
}

/* called by dtjni's nativeInit after dte_init: darktable replaced the handlers */
void dtjni_crash_retake(void)
{
  if(g_installed) install_all(0);
}

static void copy_jstring(JNIEnv *env, jstring s, char *dst, size_t cap)
{
  dst[0] = 0;
  if(!s) return;
  const char *c = (*env)->GetStringUTFChars(env, s, NULL);
  if(!c) return;
  size_t n = strlen(c);
  if(n >= cap) n = cap - 1;
  memcpy(dst, c, n);
  dst[n] = 0;
  (*env)->ReleaseStringUTFChars(env, s, c);
}

JNIEXPORT jboolean JNICALL Java_com_vitromedialab_dtdarkroom_crash_NativeCrash_nativeInstall(JNIEnv *env, jclass cls,
                                                                                            jstring path, jstring tag)
{
  (void)cls;
  copy_jstring(env, path, g_path, sizeof(g_path));
  copy_jstring(env, tag, g_tag, sizeof(g_tag));
  if(!g_path[0]) return JNI_FALSE;
  install_all(!g_installed);
  g_installed = 1;
  __android_log_print(ANDROID_LOG_INFO, TAG, "native crash handler -> %s", g_path);
  return JNI_TRUE;
}

/* Diagnostics > last crash > "test native crash": a real SIGSEGV (write to an unmapped page), to
   check on the phone that the report is written and Android's tombstone still follows. */
JNIEXPORT void JNICALL Java_com_vitromedialab_dtdarkroom_crash_NativeCrash_nativeTestCrash(JNIEnv *env, jclass cls)
{
  (void)env;
  (void)cls;
  volatile int *p = (volatile int *)(uintptr_t)16;
  *p = 1;
}
