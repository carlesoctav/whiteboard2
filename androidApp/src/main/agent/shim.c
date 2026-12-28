// Preloaded into agy, which is built for desktop Linux. Android ends an app process that makes a system
// call outside its list. agy copes with "not supported" (ENOSYS), so answer that instead.
typedef unsigned long u64;

static long rt_sigaction(int signal, const void *action) {
    register long x8 __asm__("x8") = 134;
    register long x0 __asm__("x0") = signal;
    register long x1 __asm__("x1") = (long)action;
    register long x2 __asm__("x2") = 0;
    register long x3 __asm__("x3") = 8;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory");
    return x0;
}

// 184 is the offset of x0, the result of the system call, in the arm64 ucontext_t.
static void on_blocked_call(int signal, void *info, char *context) { *(u64 *)(context + 184) = (u64)-38; }

struct kernel_sigaction { void *handler; u64 flags; void *restorer; u64 mask; };

__attribute__((constructor)) static void init(void) {
    const u64 SIGINFO = 0x4, ONSTACK = 0x08000000, NODEFER = 0x40000000;
    struct kernel_sigaction action = {(void *)on_blocked_call, SIGINFO | ONSTACK | NODEFER, 0, 0};
    rt_sigaction(31 /* SIGSYS */, &action);
}
