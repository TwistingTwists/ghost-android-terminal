# Keep rules for the JNI surface.
#
# app/src/main/cpp/bridge.cpp and app/src/main/cpp/phonon_android.cpp export symbols with fixed
# names built from the owning Kotlin class:
#
#   #define JNI(name) Java_dev_local_ghostterm_runtime_Native_##name          (bridge.cpp, PTY bridge)
#   #define PHONON_JNI(name) Java_dev_local_ghostterm_runtime_Native_##name##Baseline / ##Dotprod
#   Java_dev_local_ghostterm_runtime_Native_supportsPhononDotprod             (phonon_android.cpp)
#
# Both bridges live in one class, dev.local.ghostterm.runtime.Native (24 external funs: 17 terminal
# and PTY calls plus 7 Phonon calls). JNI links by class name and method name, so R8 must neither
# rename, merge nor remove that class or its native methods. Getting this wrong does not fail the
# build: the app launches and then throws on the first keystroke, which is why the release gate
# types a command into a real shell instead of only checking that the APK installs.
-keep class dev.local.ghostterm.runtime.Native {
    native <methods>;
}
