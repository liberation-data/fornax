// LD_PRELOAD, for a test only: while $OPENS_ON exists, appends each file opened by a Fornax engine library (or by libstdc++
// or libc on its behalf) and each program run to $OPENS_LOG. Opens the JVM, the driver and the loader make are left out by
// looking at which library the call came from.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
static int (*r_open)(const char *, int, ...);
static __thread int busy;
static void note(const char * what, const char * path, void * from) {
    if (busy) return;
    busy = 1;
    const char * on = getenv("OPENS_ON"), * log = getenv("OPENS_LOG");
    Dl_info i;
    if (on && log && path && access(on, F_OK) == 0 && dladdr(from, &i) && i.dli_fname) {
        const char * lib = strrchr(i.dli_fname, '/');
        lib = lib ? lib + 1 : i.dli_fname;
        if (strstr(lib, "fornax") || strstr(lib, "stable-diffusion") || strstr(lib, "libstdc++") || !strncmp(what, "exec", 4) || !strncmp(what, "spawn", 5)) {
            if (!r_open) r_open = dlsym(RTLD_NEXT, "open");
            char line[4600];
            int n = snprintf(line, sizeof line, "%s %s %s\n", what, lib, path);
            int fd = r_open(log, O_WRONLY | O_APPEND | O_CREAT, 0600);
            if (fd >= 0) { if (write(fd, line, n) < 0) {} close(fd); }
        }
    }
    busy = 0;
}
#define HERE __builtin_return_address(0)
#define OPEN(name) int name(const char * p, int f, ...) { static int (*r)(const char *, int, ...); if (!r) r = dlsym(RTLD_NEXT, #name); \
    va_list a; va_start(a, f); int m = va_arg(a, int); va_end(a); note("open", p, HERE); return r(p, f, m); }
OPEN(open) OPEN(open64)
#define OPENAT(name) int name(int d, const char * p, int f, ...) { static int (*r)(int, const char *, int, ...); if (!r) r = dlsym(RTLD_NEXT, #name); \
    va_list a; va_start(a, f); int m = va_arg(a, int); va_end(a); note("open", p, HERE); return r(d, p, f, m); }
OPENAT(openat) OPENAT(openat64)
#define FOPEN(name) FILE * name(const char * p, const char * m) { static FILE * (*r)(const char *, const char *); if (!r) r = dlsym(RTLD_NEXT, #name); \
    note("open", p, HERE); return r(p, m); }
FOPEN(fopen) FOPEN(fopen64)
#define STAT(name, T) int name(const char * p, struct T * s) { static int (*r)(const char *, struct T *); if (!r) r = dlsym(RTLD_NEXT, #name); \
    note("stat", p, HERE); return r(p, s); }
STAT(stat, stat) STAT(stat64, stat64) STAT(lstat, stat) STAT(lstat64, stat64)
int execve(const char * p, char * const a[], char * const e[]) { static int (*r)(const char *, char * const[], char * const[]); if (!r) r = dlsym(RTLD_NEXT, "execve"); note("exec", p, HERE); return r(p, a, e); }
int execvp(const char * p, char * const a[]) { static int (*r)(const char *, char * const[]); if (!r) r = dlsym(RTLD_NEXT, "execvp"); note("exec", p, HERE); return r(p, a); }
int posix_spawn(pid_t * i, const char * p, const void * f, const void * t, char * const a[], char * const e[]) { static int (*r)(pid_t *, const char *, const void *, const void *, char * const[], char * const[]); if (!r) r = dlsym(RTLD_NEXT, "posix_spawn"); note("spawn", p, HERE); return r(i, p, f, t, a, e); }
int posix_spawnp(pid_t * i, const char * p, const void * f, const void * t, char * const a[], char * const e[]) { static int (*r)(pid_t *, const char *, const void *, const void *, char * const[], char * const[]); if (!r) r = dlsym(RTLD_NEXT, "posix_spawnp"); note("spawn", p, HERE); return r(i, p, f, t, a, e); }
