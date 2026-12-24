// IPrivilegedCacheService.aidl
//
// AIDL contract executed INSIDE the Shizuku server process (shell uid 2000 via
// wireless/ADB debugging, or uid 0 when Shizuku runs as root). The implementation
// lives in com.zerocache.guard.cleaner.PrivilegedCacheService and is loaded from
// THIS app's APK by Shizuku's DexClassLoader (see ShizukuCacheCleaner.bindUserService).
//
// Exit codes are returned as ints so callers never need to parse stderr:
//   0                 success
//   10                bad arguments
//   11                operation unsupported on this Android build
//   12                command timed out
//   13                shell spawn failure
//   <other>           exit code / errno reported by the underlying pm/rm command
package com.zerocache.guard;

interface IPrivilegedCacheService {
    // Liveness probe; returns a human readable banner with the executing uid.
    String ping();

    // True when running as uid 0 (root Shizuku), false for shell (adb) Shizuku.
    boolean isRoot();

    // Runs `pm trim-caches <desiredFreeBytes> [<volumeUuid>]`. The OS frees cached
    // app data system-wide until the volume reports the requested free space.
    // Pass totalBytes() to force the most aggressive trim possible.
    int trimCaches(long desiredFreeBytes, in String volumeUuid);

    // Runs `pm clear --cache <packageName>` (Android 13+; on older builds the flag
    // is missing and ERR_UNSUPPORTED is returned, or the root rm -rf path is used).
    int clearAppCache(in String packageName);

    // Asks the hosting user-service process to exit (used on teardown).
    int exit();
}
