package com.zerocache.guard.common

import java.util.Locale

/** Byte formatting shared by scanner, watchdog notifications and the dashboard UI. */
object Format {

    private const val KB = 1024.0
    private const val MB = 1024.0 * 1024.0
    private const val GB = 1024.0 * 1024.0 * 1024.0
    private const val TB = 1024.0 * 1024.0 * 1024.0 * 1024.0

    fun bytes(bytes: Long): String = when {
        bytes < 0L -> "n/a"
        bytes < 1024L -> "$bytes B"
        bytes < (1024L * 1024L) -> String.format(Locale.US, "%.1f KB", bytes / KB)
        bytes < (1024L * 1024L * 1024L) -> String.format(Locale.US, "%.1f MB", bytes / MB)
        bytes < (1024L * 1024L * 1024L * 1024L) -> String.format(Locale.US, "%.2f GB", bytes / GB)
        else -> String.format(Locale.US, "%.2f TB", bytes / TB)
    }

    fun mb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / MB)
}
