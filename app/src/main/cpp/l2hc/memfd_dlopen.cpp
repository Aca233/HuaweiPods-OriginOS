#include "memfd_dlopen.h"

#include <android/dlext.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

namespace l2hc {
namespace {

constexpr off_t kMaxExternalSoBytes = 16 * 1024 * 1024;

void write_err(char* out, size_t cap, const char* msg) {
    if (!out || cap == 0) return;
    snprintf(out, cap, "%s", msg ? msg : "unknown");
}

bool copy_fd_exact(int src_fd, int dst_fd, off_t expected_size, char* err_out, size_t err_cap) {
    unsigned char buf[16 * 1024];
    off_t total = 0;
    while (true) {
        ssize_t n = read(src_fd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EINTR) continue;
            if (err_out && err_cap > 0) {
                snprintf(err_out, err_cap, "read failed: errno=%d (%s)", errno, strerror(errno));
            }
            return false;
        }
        if (n == 0) break;
        if (total + n > kMaxExternalSoBytes) {
            write_err(err_out, err_cap, "external so exceeded max size");
            return false;
        }
        ssize_t written = 0;
        while (written < n) {
            ssize_t w = write(dst_fd, buf + written, static_cast<size_t>(n - written));
            if (w < 0) {
                if (errno == EINTR) continue;
                if (err_out && err_cap > 0) {
                    snprintf(err_out, err_cap, "memfd write failed: errno=%d (%s)",
                             errno, strerror(errno));
                }
                return false;
            }
            written += w;
        }
        total += n;
    }
    if (total != expected_size) {
        if (err_out && err_cap > 0) {
            snprintf(err_out, err_cap, "short copy: got=%lld expected=%lld",
                     static_cast<long long>(total), static_cast<long long>(expected_size));
        }
        return false;
    }
    return true;
}

}  // namespace

void* dlopen_external_via_memfd(
    const char* path,
    const char* soname,
    int flags,
    char* err_out,
    size_t err_cap) {
    if (err_out && err_cap > 0) err_out[0] = '\0';
    if (!path || !path[0] || !soname || !soname[0]) {
        write_err(err_out, err_cap, "invalid path or soname");
        return nullptr;
    }

    const int src_fd = open(path, O_RDONLY | O_CLOEXEC);
    if (src_fd < 0) {
        if (err_out && err_cap > 0) {
            snprintf(err_out, err_cap, "open failed: errno=%d (%s)", errno, strerror(errno));
        }
        return nullptr;
    }

    struct stat st {};
    if (fstat(src_fd, &st) != 0 || !S_ISREG(st.st_mode) ||
        st.st_size <= 0 || st.st_size > kMaxExternalSoBytes) {
        close(src_fd);
        write_err(err_out, err_cap, "invalid external so stat/size");
        return nullptr;
    }

    char primary_err[256] = {0};
    const int mfd = static_cast<int>(syscall(__NR_memfd_create, soname, MFD_CLOEXEC));
    if (mfd < 0) {
        snprintf(primary_err, sizeof(primary_err), "memfd_create failed: errno=%d (%s)",
                 errno, strerror(errno));
    } else {
        const bool copied = copy_fd_exact(src_fd, mfd, st.st_size, primary_err, sizeof(primary_err));
        if (copied && lseek(mfd, 0, SEEK_SET) == 0) {
            android_dlextinfo ext{};
            ext.flags = ANDROID_DLEXT_USE_LIBRARY_FD;
            ext.library_fd = mfd;
            dlerror();
            void* handle = android_dlopen_ext(soname, flags, &ext);
            if (handle) {
                close(mfd);
                close(src_fd);
                return handle;
            }
            const char* err = dlerror();
            snprintf(primary_err, sizeof(primary_err), "android_dlopen_ext: %s",
                     err ? err : "unknown");
        } else if (copied && primary_err[0] == '\0') {
            snprintf(primary_err, sizeof(primary_err), "memfd lseek failed: errno=%d (%s)",
                     errno, strerror(errno));
        }
        close(mfd);
    }
    close(src_fd);

    // Fallback for kernels/environments where memfd execution is disallowed but direct dlopen works.
    dlerror();
    void* fallback = dlopen(path, flags);
    if (fallback) {
        return fallback;
    }
    const char* fb_err = dlerror();
    if (err_out && err_cap > 0) {
        snprintf(err_out, err_cap, "%s; fallback dlopen: %s",
                 primary_err[0] ? primary_err : "memfd unavailable",
                 fb_err ? fb_err : "unknown");
    }
    return nullptr;
}

}  // namespace l2hc
