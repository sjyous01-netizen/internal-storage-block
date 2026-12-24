# The Shizuku user service is loaded reflectively by the Shizuku server process
# (DexClassLoader over THIS apk), so its class + AIDL binder interface must keep
# their original names.
-keep class com.zerocache.guard.IPrivilegedCacheService { *; }
-keep class com.zerocache.guard.cleaner.PrivilegedCacheService { *; }
-keep class com.zerocache.guard.cleaner.PrivilegedCacheService$* { *; }

-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# Media3 uses optional reflection for module detection (HLS/DASH factories).
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
