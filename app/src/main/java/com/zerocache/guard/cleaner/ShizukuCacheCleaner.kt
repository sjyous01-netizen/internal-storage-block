package com.zerocache.guard.cleaner

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ShizukuState(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val userServiceBound: Boolean = false,
    val runningAsRoot: Boolean = false,
    val serviceBanner: String? = null,
    val lastError: String? = null
) {
    val isReady: Boolean get() = false
}

sealed interface CleanOutcome {
    data class Ok(val detail: String) : CleanOutcome
    data class Failed(val code: Int, val detail: String) : CleanOutcome
    data object Unavailable : CleanOutcome
}

class ShizukuCacheCleaner(private val context: Context) {
    val stateFlow: StateFlow<ShizukuState> = MutableStateFlow(ShizukuState()).asStateFlow()
    fun isReady(): Boolean = false
    fun requestPermission(requestCode: Int) {}
    suspend fun trimCaches(desiredFreeBytes: Long, volumeUuid: String? = null): CleanOutcome = CleanOutcome.Unavailable
    suspend fun clearPackageCache(packageName: String): CleanOutcome = CleanOutcome.Unavailable
    suspend fun probe(): CleanOutcome = CleanOutcome.Unavailable
    fun unbind() {}
}
