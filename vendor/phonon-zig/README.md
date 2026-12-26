# Phonon Zig worker

Adapted from phonon-zig e96cffd. Gradle runs build.sh before packaging. Install Zig 0.17.1 and Android NDK 28.2.13676358. The build embeds the Vulkan compute shader and puts a stripped ARM64 PIE in the APK as libphonon_zig.so. Legacy JNI packaging extracts it into nativeLibraryDir. No model weights are bundled.

PhononModel starts one process with the verified model directory as its working directory. Each request contains a little-endian u32 sample count, a single byte (1 for English, 0 for auto), then signed 16-bit little-endian mono PCM at 16 kHz. A reply contains the UTF-8 byte count as a little-endian u32 and exactly that many bytes. Empty text is a successful result. Exit, timeout and invalid frames trigger CPU fallback. See docs/state-machines.md for worker ownership.
