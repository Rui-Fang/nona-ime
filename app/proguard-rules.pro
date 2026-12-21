# Disable obfuscation for readable crash traces
-dontobfuscate

# Keep Rust JNI bridge and serialized metadata
-keep class online.rayf.nonaime.engine.NonaEngineBridge { *; }
-keep class online.rayf.nonaime.engine.ExternalDictMeta { *; }

# Keep Navigation @Serializable routes
-keep class online.rayf.nonaime.ui.main.settings.SettingsRoute$* { *; }

# Keep sherpa-onnx JNI config/result classes and fields accessed via GetFieldID/GetMethodID
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.k2fsa.sherpa.onnx.**$* { *; }

# Suppress optional codec warnings from commons-compress (we only use BZip2 & Tar)
-dontwarn org.apache.commons.compress.compressors.brotli.**
-dontwarn org.apache.commons.compress.compressors.xz.**
-dontwarn org.apache.commons.compress.compressors.zstandard.**
-dontwarn org.apache.commons.compress.compressors.lzma.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn javax.naming.**
-dontwarn java.lang.invoke.**

# Keep AndroidX / Material reflective constructors
-processkotlinnullchecks remove
-keepattributes SourceFile,LineNumberTable
