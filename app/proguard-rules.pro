# Keep rules for the JNI surface.
#
# app/src/main/cpp/bridge.cpp, phonon_android.cpp and whistle_android.cpp export symbols with
# fixed names built from the owning Kotlin class:
#
#   #define JNI(name) Java_dev_local_ghostterm_runtime_Native_##name          (bridge.cpp, PTY bridge)
#   #define PASTE_JNI(name) Java_dev_local_ghostterm_runtime_PasteNative_##name (bridge.cpp, paste)
#   #define PHONON_JNI(name) Java_dev_local_ghostterm_runtime_Native_##name##Baseline / ##Dotprod
#   Java_dev_local_ghostterm_runtime_Native_supportsPhononDotprod             (phonon_android.cpp)
#   Java_dev_local_ghostterm_runtime_WhistleNative_open/transcribe                (whistle_android.cpp)
#
# The PTY and Phonon bridges live in one class, dev.local.ghostterm.runtime.Native (24 external
# funs: 17 terminal and PTY calls plus 7 Phonon calls). Paste and Whistle have their own
# declarations in dev.local.ghostterm.runtime.PasteNative and
# dev.local.ghostterm.runtime.WhistleNative so their symbols cannot collide with Phonon's — and
# so no one object grows into several jobs. JNI links by class name and method name, so R8 must
# neither rename, merge nor remove any of those classes or their native methods. Getting this
# wrong does not fail the build: the app launches and then throws on the first keystroke or the
# first paste, which is why the release gate types a command into a real shell instead of only
# checking that the APK installs.
-keep class dev.local.ghostterm.runtime.Native {
    native <methods>;
}
-keep class dev.local.ghostterm.runtime.PasteNative {
    native <methods>;
}
-keep class dev.local.ghostterm.runtime.WhistleNative {
    native <methods>;
}
-keep class dev.local.ghostterm.runtime.HistoryNative {
    native <methods>;
}
-keep class dev.local.ghostterm.link.transport.LinkNative { native <methods>; }
-keep class dev.local.ghostterm.runtime.ReduxNative {
    native <methods>;
}
-keep class dev.local.ghostterm.vt.FrozenPane {
    native <methods>;
}

# Rust constructs this IOException subclass directly through JNI.
-keep class dev.local.ghostterm.link.transport.LinkFailure {
    <init>(int, java.lang.String);
}
