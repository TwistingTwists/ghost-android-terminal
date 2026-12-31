# JNI resolves native methods by class and method name. Keep both stable through R8.
-keep class dev.local.ghostterm.runtime.Native {
    native <methods>;
}
-keep class dev.local.ghostterm.runtime.TinyAsrNative {
    native <methods>;
}
-keep class dev.local.ghostterm.runtime.MiskalNative {
    native <methods>;
}
-keep class dev.local.ghostterm.runtime.PasteNative {
    native <methods>;
}
-keep class dev.local.ghostterm.runtime.HistoryNative {
    native <methods>;
}
-keep class dev.local.ghostterm.link.transport.LinkNative { native <methods>; }
-keep class dev.local.ghostterm.vt.FrozenPane {
    native <methods>;
}

# Rust constructs this IOException subclass directly through JNI.
-keep class dev.local.ghostterm.link.transport.LinkFailure {
    <init>(int, java.lang.String);
}
