# TinyASR for Ghost Terminal

The Rust sources, headers, Cargo.toml and Apache-2.0 LICENSE are unmodified
from dkaraush/tinyasr at c2e03f26442ab2e4b9e14c3919a85eede2f86d84.
Cargo.lock was generated locally. No models are vendored here.

The Android build compiles the c-api feature as a static library for
aarch64-linux-android. CMake links it into libghosttinyasr.so, separately
from Miskal. Both streaming and full-context recognition request English
from the official en-ru-uk model.

The app downloads the official INT4 en-ru-uk.tzf.gz and silero_vad.onnx.gz
from TelegramMessenger/TinyASR revision 0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239.
TinyAsrInstallation pins both SHA-256 digests and checks expanded sizes.
TinyASR and the speech model use Apache-2.0. Silero VAD uses the MIT license.
Both licenses are included in the APK under assets/licenses.

Run the upstream tests with cargo test --release --features c-api from
this directory. Both Android variants compile this crate in release mode
and use the default single calling thread. The upstream debug ARM i8mm
test threads_same_bits can overflow an intermediate offset in kernels.rs
with multiple threads. Recheck that path before enabling a thread pool.
