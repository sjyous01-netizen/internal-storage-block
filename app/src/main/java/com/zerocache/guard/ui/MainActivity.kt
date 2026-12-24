package com.zerocache.guard.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.zerocache.guard.core.CacheWiper

/**
 * Module 5 — single-activity Compose host.
 *
 * Lifecycle wiring (Module 1 + Module 4):
 *  - ON_PAUSE / ON_STOP forward to the player controller (RAM flush, queue
 *    clear, disk-cache wipe).
 *  - ON_RESUME refreshes the permission pulse and re-scans telemetry.
 *  - onDestroy runs the self-purge hook (deletes cacheDir / externalCacheDir /
 *    codeCacheDir / noBackupFilesDir contents, keystore/auth files excluded).
 *
 * NOTE (Android 13+): because this APK is sideloaded, enabling the accessibility
 * cleaner requires Settings > Apps > ZeroCache Guard > three-dot menu >
 * "Allow restricted settings" BEFORE it appears in Accessibility settings.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: ZeroCacheViewModel by viewModels { ZeroCacheViewModel.Factory }

    private var notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            viewModel.refreshPermissionPulse()
        }

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                viewModel.refreshPermissionPulse()
                viewModel.refreshSnapshot()
            }
            Lifecycle.Event.ON_PAUSE -> viewModel.onLifecycleEvent(event)
            Lifecycle.Event.ON_STOP -> viewModel.onLifecycleEvent(event)
            else -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycle.addObserver(lifecycleObserver)

        setContent {
            ZeroCacheTheme {
                ZeroCacheScreen(
                    viewModel = viewModel,
                    onRequestPostNotifications = {
                        if (Build.VERSION.SDK_INT >= 33) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            viewModel.refreshPermissionPulse()
                        }
                    },
                    onRequestAccessibility = {
                        startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    },
                    onOpenUsageAccess = {
                        startActivity(viewModel.usageAccessSettingsIntent())
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Module 4: self-purge hook on every Activity.onDestroy.
        try {
            val freed = CacheWiper.wipeAppCachesBlocking(this, "activity_onDestroy")
            Log.i("ZeroCacheMain", "onDestroy self-purge freed $freed bytes")
        } catch (t: Throwable) {
            Log.w("ZeroCacheMain", "onDestroy self-purge failed: ${t.message}")
        }
        if (isFinishing) {
            lifecycle.removeObserver(lifecycleObserver)
        }
    }
}
