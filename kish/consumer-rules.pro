# JNI_OnLoad (src/main/rust) registers these classes' natives by class and method name.
-keep class kirizuku.kish.HostNative {
    native <methods>;
}
-keep class kirizuku.kish.TerminalNative {
    native <methods>;
}
