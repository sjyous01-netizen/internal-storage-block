package com.zerocache.guard.cleaner

import android.content.ComponentName
import android.content.Context
import android.os.IBinder
import android.util.Log
import com.zerocache.guard.BuildConfig
import com.zerocache.guard.IPrivilegedCacheService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/** Shizuku engine health published to the UI permission card. */
data class ShizukuState(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val userServiceBound: Boolean = false,
    val runningAsRoot: Boolean = false,
    val serviceBanner: String? = null,
    val lastError: String? = null
) {
    val isReady: Boolean get() = binderAlive && permissionGranted
}

/** Result of one privileged operation. */
sealed interface CleanOutcome {
    data class Ok(val detail: String) : CleanOutcome
    data class Failed(val code: Int, val detail: String) : CleanOutcome
    data object Unavailable : CleanOutcome
}

/**
 * Module 3.1 — Shizuku / ADB privileged engine (primary, automated, no root).
 *
 * Binds the [PrivilegedCacheService] AIDL user service into the Shizuku server
 * process and exposes:
 *  - [trimCaches]  : volume-level `pm trim-caches`
 *  - [clearPackageCache] : per-package `pm clear --cache` fallback
 *
 * OEM note: Shizuku itself is OEM-agnostic, but on MIUI/HyperOS the wireless
 * debugging port rotates on reboot (pair again), and One UI aggressively kills
 * the wireless debugging toggle — the UI card surfaces binder-dead states so
 * the user can re-pair or fall back to the Accessibility engine.
 */
class ShizukuCacheCleaner(private val context: Context) {

    private val _state = MutableStateFlow(ShizukuState())
    val stateFlow: StateFlow<ShizukuState> = _state.asStateFlow()

    private var userService: IPrivilegedCacheService? = null
    private var bound = false

    private val userServiceArgs: Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs.Builder(
            ComponentName(context, PrivilegedCacheService::class.java)
        )
            .daemon(false)
            .processNameSuffix("cache")
            .debuggable(BuildConfig.DEBUG)
            .version(PrivilegedCacheService.VERSION)
            .build()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        _state.value = _state.value.copy(
            binderAlive = true,
            lastError = null,
            permissionGranted = shizukuPermissionGranted()
        )
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder died")
        userService = null
        bound = false
        _state.value = _state.value.copy(
            binderAlive = false,
            userServiceBound = false,
            runningAsRoot = false,
            serviceBanner = null,
            lastError = "Shizuku binder dead (server stopped or device rebooted)"
        )
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            Log.i(TAG, "Shizuku permission result: request=$requestCode grant=$grantResult")
            _state.value = _state.value.copy(
                permissionGranted = grantResult == Shizuku.PERMISSION_GRANTED,
                lastError = if (grantResult == Shizuku.PERMISSION_GRANTED) {
                    null
                } else {
                    "Shizuku permission denied by user"
                }
            )
        }

    private val userServiceListener = object : Shizuku.UserServiceRequestListener {
        override fun onServiceConnected(componentName: ComponentName, binder: IBinder) {
            Log.i(TAG, "user service connected: $componentName")
            userService = IPrivilegedCacheService.Stub.asInterface(binder)
            bound = true
            _state.value = try {
                _state.value.copy(
                    userServiceBound = true,
                    runningAsRoot = userService?.isRoot ?: false,
                    serviceBanner = userService?.ping()
                )
            } catch (t: Throwable) {
                _state.value.copy(userServiceBound = true, serviceBanner = "ping failed: ${t.message}")
            }
        }

        override fun onServiceDisconnected(componentName: ComponentName) {
            Log.w(TAG, "user service disconnected: $componentName")
            userService = null
            bound = false
            _state.value = _state.value.copy(userServiceBound = false)
        }

        override fun onServiceDead(componentName: ComponentName) {
            Log.w(TAG, "user service dead: $componentName")
            userService = null
            bound = false
            _state.value = _state.value.copy(
                userServiceBound = false,
                lastError = "Privileged service process died"
            )
        }
    }

    init {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
    }

    fun isReady(): Boolean =
        Shizuku.pingBinder() && shizukuPermissionGranted()

    private fun shizukuPermissionGranted(): Boolean =
        try {
            Shizuku.checkSelfPermission() == Shizuku.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }

    /** Launches the Shizuku manager's grant dialog (called from the UI card). */
    fun requestPermission(requestCode: Int) {
        try {
            Shizuku.requestPermission(requestCode)
        } catch (t: Throwable) {
            _state.value = _state.value.copy(
                lastError = "Cannot request Shizuku permission: ${t.message} — is the Shizuku app running?"
            )
            Log.w(TAG, "requestPermission failed", t)
        }
    }

    /**
     * Binds the user service (idempotent) and returns its interface, or null
     * when Shizuku is dead / ungranted / the bind times out.
     */
    suspend fun ensureService(): IPrivilegedCacheService? {
        userService?.let { return it }
        if (!Shizuku.pingBinder()) {
            _state.value = _state.value.copy(lastError = "Shizuku binder not alive")
            return null
        }
        if (!shizukuPermissionGranted()) {
            _state.value = _state.value.copy(
                permissionGranted = false,
                lastError = "Shizuku permission not granted"
            )
            return null
        }
        return withTimeoutOrNull(BIND_TIMEOUT_MS) {
            try {
                Shizuku.bindUserService(userServiceArgs, userServiceListener)
            } catch (t: Throwable) {
                Log.w(TAG, "bindUserService failed: ${t.message}")
                return@withTimeoutOrNull null
            }
            while (userService == null) delay(100L)
            userService
        }
    }

    /** Volume-level trim. `desiredFreeBytes` = free space that must exist after the trim. */
    suspend fun trimCaches(desiredFreeBytes: Long, volumeUuid: String? = null): CleanOutcome {
        if (desiredFreeBytes <= 0L) {
            return CleanOutcome.Failed(PrivilegedCacheService.EXIT_BAD_ARGUMENTS, "bad desiredFreeBytes")
        }
        return callPrivileged { svc ->
            val code = svc.trimCaches(desiredFreeBytes, volumeUuid)
            if (code == PrivilegedCacheService.EXIT_OK) {
                CleanOutcome.Ok("pm trim-caches OK (${desiredFreeBytes} B target)")
            } else {
                CleanOutcome.Failed(code, "pm trim-caches exit=$code")
            }
        }
    }

    /** Per-package cache clear (`pm clear --cache` / root rm fallback server-side). */
    suspend fun clearPackageCache(packageName: String): CleanOutcome =
        callPrivileged { svc ->
            val code = svc.clearAppCache(packageName)
            if (code == PrivilegedCacheService.EXIT_OK) {
                CleanOutcome.Ok("$packageName cache cleared")
            } else {
                CleanOutcome.Failed(code, "$packageName exit=$code")
            }
        }

    /** Pings the privileged service to refresh banner / root info in [stateFlow]. */
    suspend fun probe(): CleanOutcome =
        callPrivileged { svc -> CleanOutcome.Ok(svc.ping()) }

    /** Unbinds the user service (Shizuku kills the helper process). */
    fun unbind() {
        if (!bound) return
        try {
            Shizuku.unbindUserService(userServiceArgs, userServiceListener)
        } catch (t: Throwable) {
            Log.w(TAG, "unbindUserService failed: ${t.message}")
        } finally {
            bound = false
            userService = null
            _state.value = _state.value.copy(userServiceBound = false)
        }
    }

    private suspend fun callPrivileged(
        block: (IPrivilegedCacheService) -> CleanOutcome
    ): CleanOutcome = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext CleanOutcome.Unavailable
        try {
            block(svc)
        } catch (t: Throwable) {
            userService = null
            bound = false
            _state.value = _state.value.copy(
                userServiceBound = false,
                lastError = "binder call failed: ${t.javaClass.simpleName}: ${t.message}"
            )
            Log.e(TAG, "privileged call failed", t)
            CleanOutcome.Unavailable
        }
    }

    companion object {
        private const val TAG = "ZeroCacheShizuku"
        private const val BIND_TIMEOUT_MS = 10_000L
        const val PERMISSION_REQUEST_CODE = 4242
    }
}
