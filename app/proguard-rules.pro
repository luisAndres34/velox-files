# Keep JNI bridge methods called from Rust or resolving native methods
-keep class com.velox.files.nativecore.VeloxNative {
    native <methods>;
    public *;
}
-keep class com.velox.files.nativecore.NativeHwBitmap { *; }
-keep class com.velox.files.nativecore.NativeEngineStats { *; }
