package com.zerocache.guard.cleaner

import android.annotation.SuppressLint
import android.content.Context
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import com.zerocache.guard.IPrivilegedCacheService
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Module 3.1 — Shizuku UserService implementation of [IPrivilegedCacheService].
 *
 * IMPORTANT: this class does NOT run inside the ZeroCache Guard process. Shizuku
 * spawns a child process under the Shizuku uid (shell/2000 via ADB, or 0/root),
 * loads this class from THIS app's APK via DexClassLoader and serves binder calls.
 * Therefore it must:
 *   - stay dependency-free (android.* + the AIDL stub only),
 *   - have a public no-arg constructor (and an optional Context constructor,
 *     which Shizuku uses when present),
 *   - keep its name (see proguard-rules.pro keeps).
 *
 * Exit codes (mirrored in the AIDL docs):
 *   0 ok | 10 bad args | 11 unsupported on this build | 12 timeout | 13 spawn failure
 */
@Keep
class PrivilegedCacheService : IPrivilegedCacheService.Stub {

    private val context: Context?

    constructor() {
        this.context = null
    }

    constructor(context: Context?) {
        this.context = context
    }

    override fun ping(): String =
        "PrivilegedCacheService(v$VERSION, uid=${Process.myUid()}, root=${isRoot()})"

    override fun isRoot(): Boolean = Process.myUid() == 0

    /**
     * `pm trim-caches <SIZE> [<VOLUME-UUID>]` — asks PackageManagerService to
     * free cached data system-wide until SIZE bytes are free. SIZE is accepted
     * as raw bytes on every Android 8+ build and as a human string (e.g. 512G)
     * on newer builds, so both spellings are attempted. "internal" (or an
     * empty/null uuid) targets the internal volume.
     */
    override fun trimCaches(desiredFreeBytes: Long, volumeUuid: String?): Int {
        if (desiredFreeBytes <= 0L) return EXIT_BAD_ARGUMENTS
        val volume = volumeUuid?.trim().orEmpty()
            .takeIf { it.isNotEmpty() && it != "internal" && it != "null" }

        val attempts = mutableListOf<List<String>>()
        if (volume != null) {
            attempts += listOf(PM, "trim-caches", desiredFreeBytes.toString(), volume)
            attempts += listOf(PM, "trim-caches", humanReadableBytes(desiredFreeBytes), volume)
        } else {
            attempts += listOf(PM, "trim-caches", desiredFreeBytes.toString())
            attempts += listOf(PM, "trim-caches", humanReadableBytes(desiredFreeBytes))
        }

        var last = ExecResult(EXIT_GENERIC, "not attempted")
        for (cmd in attempts) {
            last = runCommand(cmd)
            Log.i(TAG, "trimCaches: ${cmd.joinToString(" ")} -> exit=${last.exitCode} out=${last.output.take(200)}")
            if (last.exitCode == 0) return EXIT_OK
        }
        return last.exitCode
    }

    /**
     * Per-package cache clear.
     *
     *  - Android 13+ (T): `pm clear --cache <pkg>` clears ONLY the cache dir —
     *    exactly what we want. The dangerous plain `pm clear <pkg>` (wipes data)
     *    is NEVER issued.
     *  - Older builds: the --cache flag is rejected by the shell; when running
     *    as root we fall back to `rm -rf` on the package's known cache roots.
     *  - Shell uid on older builds: no safe per-package primitive exists;
     *    ERR_UNSUPPORTED is returned and the caller falls back to the
     *    Accessibility engine or volume-level trim-caches.
     */
    @SuppressLint("SdCardPath")
    override fun clearAppCache(packageName: String?): Int {
        val pkg = packageName?.trim().orEmpty()
        if (!PACKAGE_NAME_REGEX.matches(pkg)) return EXIT_BAD_ARGUMENTS

        val result = runCommand(listOf(PM, "clear", "--cache", pkg))
        Log.i(TAG, "clearAppCache($pkg): exit=${result.exitCode} out=${result.output.take(200)}")
        if (result.exitCode == 0) return EXIT_OK

        val unsupported = result.output.contains("Bad argument", ignoreCase = true) ||
            result.output.contains("Unknown option", ignoreCase = true) ||
            result.output.contains("usage", ignoreCase = true)

        if (isRoot()) {
            // Root fallback: delete the package's cache roots directly.
            val paths = listOf(
                "/data/data/$pkg/cache",
                "/data/user/0/$pkg/cache",
                "/data/user_de/0/$pkg/cache",
                "/sdcard/Android/data/$pkg/cache"
            )
            var failures = 0
            for (path in paths) {
                val rm = runCommand(listOf(RM, "-rf", path))
                if (rm.exitCode != 0 && rm.exitCode != 1) failures++
            }
            if (failures == 0) return EXIT_OK
        }

        return if (unsupported) EXIT_UNSUPPORTED else result.exitCode
    }

    override fun exit(): Int {
        Thread {
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
            }
            System.exit(0)
        }.start()
        return EXIT_OK
    }

    // ------------------------------------------------------------------ exec

    private data class ExecResult(val exitCode: Int, val output: String)

    private fun runCommand(command: List<String>, timeoutSeconds: Long = 45L): ExecResult {
        var process: Process? = null
        return try {
            process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    output.appendLine(line)
                    line = reader.readLine()
                }
            }
            val finished = process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                ExecResult(EXIT_TIMEOUT, "TIMEOUT after ${timeoutSeconds}s: ${command.joinToString(" ")}")
            } else {
                ExecResult(process.exitValue(), output.toString().trim())
            }
        } catch (t: Throwable) {
            try {
                process?.destroyForcibly()
            } catch (_: Exception) {
            }
            ExecResult(EXIT_SPAWN_FAILURE, "SPAWN_FAILURE: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Rounds UP to the next human unit so the trim target is never reduced. */
    private fun humanReadableBytes(bytes: Long): String {
        val kib = 1024L
        val mib = kib * 1024
        val gib = mib * 1024
        val tib = gib * 1024
        return when {
            bytes > tib -> "${(bytes + tib - 1) / tib}T"
            bytes > gib -> "${(bytes + gib - 1) / gib}G"
            bytes > mib -> "${(bytes + mib - 1) / mib}M"
            else -> "${(bytes + kib - 1) / kib}K"
        }
    }

    companion object {
        private const val TAG = "PrivilegedCache"
        private const val PM = "/system/bin/pm"
        private const val RM = "/system/bin/rm"

        const val VERSION = 1

        const val EXIT_OK = 0
        const val EXIT_GENERIC = 1
        const val EXIT_BAD_ARGUMENTS = 10
        const val EXIT_UNSUPPORTED = 11
        const val EXIT_TIMEOUT = 12
        const val EXIT_SPAWN_FAILURE = 13

        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
