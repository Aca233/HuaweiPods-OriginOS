#pragma once

#include <stddef.h>

namespace l2hc {

// Copies a regular ELF shared object at `path` into an anonymous memfd and loads it via
// android_dlopen_ext(ANDROID_DLEXT_USE_LIBRARY_FD). This works around SELinux domains such as
// `bluetooth` that may read/map `bluetooth_data_file` but are denied `file:execute`, while being
// allowed `memfd_file:execute`. Falls back to standard dlopen(path, flags) if memfd fails.
void* dlopen_external_via_memfd(
    const char* path,
    const char* soname,
    int flags,
    char* err_out,
    size_t err_cap);

}  // namespace l2hc
