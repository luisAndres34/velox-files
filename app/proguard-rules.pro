# Keep JNI bridge methods called from Rust or resolving native methods
-keep class com.velox.files.nativecore.VeloxNative {
    native <methods>;
    public *;
}
-keep class com.velox.files.nativecore.NativeHwBitmap { *; }
-keep class com.velox.files.nativecore.NativeEngineStats { *; }

# Keep SMBJ (SMB2/SMB3) & JSch (SFTP/SSH) reflection/crypto classes under R8
-keep class com.hierynomus.** { *; }
-keep class com.jcraft.jsch.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn com.hierynomus.**
-dontwarn com.jcraft.jsch.**
-dontwarn org.bouncycastle.**
-dontwarn net.engio.mbassy.**
-dontwarn org.slf4j.**
-dontwarn javax.security.auth.**
-dontwarn java.lang.management.**

# Keep Shizuku Binder IPC API & reflective newProcess entry points under R8
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
