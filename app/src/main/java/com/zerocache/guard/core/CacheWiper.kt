package com.zerocache.guard.core

import android.content.Context
import android.util.Log
import com.zerocache.guard.common.Format
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Lifecycle wipe engine (Module 1 requirement).
 *
 * Deletes the CONTENTS of every app-owned cache root on demand:
 *  - [Context.cacheDir]
 *  - [Context.externalCacheDir]
 *  - [Context.codeCacheDir]
 *  - [Context.noBackupFilesDir]
 *
 * Keystore / auth material is protected by name + extension so a wipe can never
 * lock the user out of their own credentials. This object is intentionally
 * dependency-free so the player controller, watchdog, WorkManager worker and
 * Application.onCreate can all call it safely.
 */
object CacheWiper {

    private const val TAG = "ZeroCacheWiper"

    /** Files that must survive a wipe (keystore / auth tokens). */
    private val PROTECTED_NAMES = setOf(
        "zerocache.keystore",
        "user.keystore",
        "auth_session.bin",
        "auth_token.bin"
    )

    /** Extensions that must survive a wipe (Java/Android key material). */
    private val PROTECTED_SUFFIXES = setOf("jks", "keystore", "bks", "p12", "pfx")

    /** Wipes all app-owned cache directories; returns bytes freed. */
    suspend fun wipeAppCaches(context: Context, reason: String): Long =
        withContext(Dispatchers.IO) {
            var freed = 0L
            val dirs = listOfNotNull(
                context.cacheDir,
                context.externalCacheDir,
                context.codeCacheDir,
                context.noBackupFilesDir
            )
            for (dir in dirs) freed += wipeDirectoryContents(dir, reason)
            freed
        }

    /** Non-suspending variant for lifecycle callbacks that cannot await. */
    fun wipeAppCachesBlocking(context: Context, reason: String): Long {
        var freed = 0L
        val dirs = listOfNotNull(
            context.cacheDir,
            context.externalCacheDir,
            context.codeCacheDir,
            context.noBackupFilesDir
        )
        for (dir in dirs) freed += wipeDirectoryContents(dir, reason)
        return freed
    }

    private fun wipeDirectoryContents(dir: File?, reason: String): Long {
        if (dir == null || !dir.isDirectory) return 0L
        val children = dir.listFiles() ?: return 0L
        var freedBytes = 0L
        var deletedCount = 0
        for (child in children) {
            if (isProtected(child)) {
                Log.i(TAG, "wipe[$reason]: protected, keeping ${child.name}")
                continue
            }
            val size = dirSize(child)
            if (child.deleteRecursively()) {
                freedBytes += size
                deletedCount++
            } else {
                Log.w(TAG, "wipe[$reason]: failed to delete ${child.absolutePath}")
            }
        }
        if (freedBytes > 0L || deletedCount > 0) {
            Log.i(
                TAG,
                "wipe[$reason] ${dir.absolutePath}: freed=${Format.bytes(freedBytes)} entries=$deletedCount"
            )
        }
        return freedBytes
    }

    /** Recursive on-disk size of a file or directory. */
    fun dirSize(file: File?): Long {
        if (file == null) return 0L
        if (file.isFile) return file.length()
        if (!file.isDirectory) return 0L
        var total = 0L
        file.walkBottomUp().forEach { entry -> if (entry.isFile) total += entry.length() }
        return total
    }

    private fun isProtected(file: File): Boolean {
        val name = file.name.lowercase()
        if (name in PROTECTED_NAMES) return true
        return PROTECTED_SUFFIXES.any { name.endsWith(".$it") }
    }
}
