# Disable obfuscation for readable crash traces
-dontobfuscate

# Keep Rust JNI bridge
-keep class org.fcitx.fcitx5.android.engine.NonaEngineBridge { *; }
-keep class org.fcitx.fcitx5.android.engine.ExternalDictMeta { *; }

# Keep sherpa-onnx JNI config/result classes and fields accessed via GetFieldID/GetMethodID
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.k2fsa.sherpa.onnx.**$* { *; }

# Keep AndroidX / Material reflective constructors
-processkotlinnullchecks remove
-keepattributes SourceFile,LineNumberTable
