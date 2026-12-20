# Disable obfuscation for readable crash traces
-dontobfuscate

# Keep Rust JNI bridge
-keep class org.fcitx.fcitx5.android.engine.NonaEngineBridge { *; }
-keep class org.fcitx.fcitx5.android.engine.ExternalDictMeta { *; }

# Keep AndroidX / Material reflective constructors
-processkotlinnullchecks remove
-keepattributes SourceFile,LineNumberTable
