# Miskal EN-LM in Ghost Terminal

The Rust CPU runtime comes from erayyap/balbal at 6c8a0ff56022c250a75f6153eff2c07f564d9f24, directory miskal. The vendored subset includes src, include, Cargo.toml and Cargo.lock plus the repository license and notice. The Android build uses build-android.sh with the NDK and the aarch64-linux-android Rust target. It links the static library into libghostterm.so. No runtime download is required.

Local changes to src/capi.rs require the English preset and an external LM on Android and catch unwinding panics at the two inference entry points used by JNI. The Android build enables unwinding. The edits to src/linear.rs and src/model.rs remove ARM build warnings.

The three files under app/src/main/assets/miskal come from freyavoice/miskal-en at 498b3147c4750e775a09d7de59778cbc600a9b82 (Apache 2.0). BundledMiskal verifies the size and SHA-256 of each model file before loading. Update the pins and run MiskalBindingTest on ARM64 when replacing the assets.

The test-only recording app/src/androidTest/assets/miskal.wav is synthetic speech generated with eSpeak NG (en-us, speed 150) and converted to mono 16 kHz PCM16. It says “list all files in the home directory”. The English LM preset decodes this phrase exactly. The greedy decoder misses the last word.
