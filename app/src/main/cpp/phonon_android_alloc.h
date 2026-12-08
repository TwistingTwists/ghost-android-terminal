#include <stdlib.h>

// Bionic exposes aligned_alloc starting at API 28. Ghost Terminal supports API 26.
static inline void *phonon_android_aligned_alloc(size_t alignment, size_t size) {
    void *buffer = NULL;
    return posix_memalign(&buffer, alignment, size) == 0 ? buffer : NULL;
}

#define aligned_alloc phonon_android_aligned_alloc
