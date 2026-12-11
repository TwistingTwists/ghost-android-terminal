// Force the program's PT_TLS segment to 64-byte alignment.
//
// native-deps/ghostty/arm64-v8a/libghostty-vt.a is a Zig archive whose TLS
// segment is 8-byte aligned. A host-side harness that links it and nothing else
// keeps that alignment, and Bionic refuses to exec the result on arm64:
//
//   executable's TLS segment is underaligned: alignment is 8 (skew 0),
//   needs to be at least 64 for ARM64 Bionic
//
// This translation unit adds one over-aligned thread-local so the merged TLS
// segment reaches 64. Link it with -fno-emulated-tls (otherwise the variable
// lands in emulated TLS and does not affect the real segment).

alignas(64) thread_local char ghostterm_tls_alignment_pad[64] __attribute__((used, retain));
