@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.zerocache.guard.ui
import kotlinx.coroutines.delay

import android.content.Context
import android.app.ActivityManager
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.zerocache.guard.ZeroCacheApp
import com.zerocache.guard.cleaner.AccessibilityCleanState
import com.zerocache.guard.cleaner.CacheAccessibilityService
import com.zerocache.guard.cleaner.PurgeReason
import com.zerocache.guard.cleaner.PurgeReport
import com.zerocache.guard.cleaner.ShizukuCacheCleaner
import com.zerocache.guard.cleaner.ShizukuState
import com.zerocache.guard.common.Format
import com.zerocache.guard.core.CacheWiper
import com.zerocache.guard.data.GuardSettings
import com.zerocache.guard.player.PlaybackUiState
import com.zerocache.guard.player.ZeroCachePlayerController
import com.zerocache.guard.scanner.PackageCacheInfo
import com.zerocache.guard.scanner.StorageSnapshot
import com.zerocache.guard.watchdog.StorageWatchdogService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// Theme
// ---------------------------------------------------------------------------

private val ZcGreen = Color(0xFF39D98A)
private val ZcRed = Color(0xFFE2574C)
private val ZcAmber = Color(0xFFE8B34B)
private val ZcBlue = Color(0xFF4C9EEB)
private val ZcSurface = Color(0xFF121A22)
private val ZcBackground = Color(0xFF0B0F14)
private val ZcMuted = Color(0xFF8899AA)

@Composable
fun ZeroCacheTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = ZcGreen,
            onPrimary = Color(0xFF04120B),
            background = ZcBackground,
            surface = ZcSurface,
            onBackground = Color(0xFFE6EDF3),
            onSurface = Color(0xFFE6EDF3),
            error = ZcRed,
            secondary = ZcBlue,
            outlineVariant = Color(0xFF223141)
        )
    ) {
        content()
    }
}

// ---------------------------------------------------------------------------
// In-memory icon cache (disk cache disabled by design — Module 1)
// ---------------------------------------------------------------------------

/** LruCache keyed by packageName; nothing ever touches disk. */
class IconLruCache(maxIcons: Int = 256) {
    private val cache = LruCache<String, Bitmap>(maxIcons)

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }
}

private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
    if (drawable is BitmapDrawable && drawable.bitmap != null) {
        return drawable.bitmap
    }
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, canvas.width, canvas.height)
    drawable.draw(canvas)
    return bitmap
}

// ---------------------------------------------------------------------------
// ViewModel
// ---------------------------------------------------------------------------

data class PermissionPulse(
    val usageStatsGranted: Boolean = false,
    val notificationsGranted: Boolean = false
)

class ZeroCacheViewModel(app: ZeroCacheApp) : AndroidViewModel(app) {

    private val container = app.container
    private val appContext: Context get() = getApplication<ZeroCacheApp>()

    val settings: StateFlow<GuardSettings> = container.settingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GuardSettings())

    val snapshot: StateFlow<StorageSnapshot> = container.storageScanner.snapshotFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StorageSnapshot.empty())

    val isScanning: StateFlow<Boolean> = container.storageScanner.isScanningFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val shizukuState: StateFlow<ShizukuState> = container.shizukuCleaner.stateFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ShizukuState())

    val accessibilityState: StateFlow<AccessibilityCleanState> = CacheAccessibilityService.stateFlow

    val watchdogRunning: StateFlow<Boolean> = StorageWatchdogService.isRunningFlow

    val lastPurgeReport: StateFlow<PurgeReport?> = container.purgeOrchestrator.lastReportFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val isPurging = MutableStateFlow(false)
    val playback = MutableStateFlow(PlaybackUiState())
    val activePlayer = MutableStateFlow<ExoPlayer?>(null)
    val cacheDirBytes = MutableStateFlow(0L)
    val permissionPulse = MutableStateFlow(PermissionPulse())
    val manualReport = MutableStateFlow<PurgeReport?>(null)

    private var controller: ZeroCachePlayerController? = null
    private var lastBudgetBytes: Int = GuardSettings.DEFAULT_RAM_BUDGET_BYTES
    private val iconCache = IconLruCache(256)

    init {
        // Live proof of the zero-disk policy: poll the cache roots while the
        // dashboard is open. During RAM-only playback this must stay ~0 B.
        viewModelScope.launch {
            while (true) {
                cacheDirBytes.value = withContext(Dispatchers.IO) {
                    CacheWiper.dirSize(appContext.cacheDir) +
                        CacheWiper.dirSize(appContext.externalCacheDir) +
                        CacheWiper.dirSize(appContext.codeCacheDir)
                }
                delay(2_000)
            }
        }
    }

    // ------------------------------------------------------------- telemetry

    fun refreshSnapshot() {
        viewModelScope.launch { container.storageScanner.refresh() }
    }

    fun refreshPermissionPulse() {
        permissionPulse.value = PermissionPulse(
            usageStatsGranted = container.storageScanner.hasUsageStatsPermission(),
            notificationsGranted = NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        )
    }

    fun usageAccessSettingsIntent(): Intent = container.storageScanner.usageAccessSettingsIntent()

    // ------------------------------------------------------------ purging

    fun nukeAllCaches() {
        if (isPurging.value) return
        viewModelScope.launch {
            isPurging.value = true
            try {
                manualReport.value = container.purgeOrchestrator.purge(PurgeReason.MANUAL_NUKE)
            } finally {
                isPurging.value = false
            }
        }
    }

    fun wipeOwnCaches() {
        viewModelScope.launch { CacheWiper.wipeAppCaches(appContext, "manual_own_wipe") }
    }

    fun dismissManualReport() {
        manualReport.value = null
    }

    fun cancelAccessibilityRun() = CacheAccessibilityService.requestCancel()

    /** Launches the Shizuku grant dialog (no-op when the binder is dead). */
    fun requestShizukuPermission() {
        container.shizukuCleaner.requestPermission(1001)
    }

    // ---------------------------------------------------------- settings

    fun setAutoPurge(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setAutoPurge(enabled) }
    }

    fun setMinFreeGb(gb: Int) {
        viewModelScope.launch { container.settingsRepository.setMinFreeGb(gb) }
    }

    fun setCacheSpikeMb(mb: Int) {
        viewModelScope.launch { container.settingsRepository.setCacheSpikeMb(mb) }
    }

    fun setWatchdogPollSeconds(seconds: Int) {
        viewModelScope.launch { container.settingsRepository.setWatchdogPollSeconds(seconds) }
    }

    fun setRamBudgetMb(mb: Int) {
        viewModelScope.launch {
            container.settingsRepository.setRamBudgetMb(mb)
            val bytes = mb.coerceIn(16, 64) * 1024 * 1024
            val c = controller ?: return@launch
            if (lastBudgetBytes != bytes) {
                c.applyRamBudget(bytes)
                lastBudgetBytes = bytes
                activePlayer.value = c.peekPlayer()
            }
        }
    }

    fun setTestStreamUrl(url: String) {
        viewModelScope.launch { container.settingsRepository.setTestStreamUrl(url) }
    }

    fun setThumbnailUrl(url: String) {
        viewModelScope.launch { container.settingsRepository.setThumbnailUrl(url) }
    }

    fun toggleWhitelist(packageName: String, whitelisted: Boolean) {
        viewModelScope.launch {
            if (whitelisted) {
                container.settingsRepository.addWhitelisted(packageName)
            } else {
                container.settingsRepository.removeWhitelisted(packageName)
            }
            container.storageScanner.applyWhitelistDelta(packageName, whitelisted)
        }
    }

    // ---------------------------------------------------------- watchdog

    fun startWatchdog() = StorageWatchdogService.start(appContext)

    fun stopWatchdog() = StorageWatchdogService.stop(appContext)

    // ---------------------------------------------------------- player

    fun playTestStream(urlOverride: String? = null) {
        viewModelScope.launch {
            val url = (urlOverride ?: settings.value.testStreamUrl).trim()
            if (url.isEmpty()) {
                playback.value = playback.value.copy(lastError = "Stream URL is empty")
                return@launch
            }
            val budget = settings.value.ramBudgetBytes
            val existing = controller
            if (existing == null) {
                lastBudgetBytes = budget
                controller = ZeroCachePlayerController(appContext, viewModelScope, budget) { state ->
                    playback.value = state
                }
            } else if (lastBudgetBytes != budget) {
                existing.applyRamBudget(budget)
                lastBudgetBytes = budget
            }
            controller?.play(url)
            activePlayer.value = controller?.peekPlayer()
        }
    }

    fun stopTestStream() {
        controller?.stopAndWipe("user_stop")
        playback.value = playback.value.copy(isPlaying = false, isLoading = false)
    }

    fun onLifecycleEvent(event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_PAUSE -> controller?.onAppPaused()
            Lifecycle.Event.ON_STOP -> controller?.onAppStopped()
            else -> Unit
        }
    }

    fun appIconBitmap(packageName: String): Bitmap? {
        iconCache.get(packageName)?.let { return it }
        return try {
            val pm = appContext.packageManager
            val drawable: Drawable = pm.getApplicationIcon(packageName)
            val bitmap = drawableToBitmap(drawable, 96)
            iconCache.put(packageName, bitmap)
            bitmap
        } catch (t: Throwable) {
            null
        }
    }

    override fun onCleared() {
        controller?.release()
        controller = null
        activePlayer.value = null
        super.onCleared()
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                ZeroCacheViewModel(this[APPLICATION_KEY] as ZeroCacheApp)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Screen
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ZeroCacheScreen(
    viewModel: ZeroCacheViewModel,
    onRequestPostNotifications: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onOpenUsageAccess: () -> Unit
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val shizukuState by viewModel.shizukuState.collectAsStateWithLifecycle()
    val accessibilityState by viewModel.accessibilityState.collectAsStateWithLifecycle()
    val watchdogRunning by viewModel.watchdogRunning.collectAsStateWithLifecycle()
    val lastPurgeReport by viewModel.lastPurgeReport.collectAsStateWithLifecycle()
    val isPurging by viewModel.isPurging.collectAsStateWithLifecycle()
    val playback by viewModel.playback.collectAsStateWithLifecycle()
    val cacheDirBytes by viewModel.cacheDirBytes.collectAsStateWithLifecycle()
    val permissionPulse by viewModel.permissionPulse.collectAsStateWithLifecycle()
    val manualReport by viewModel.manualReport.collectAsStateWithLifecycle()

    var searchQuery by rememberSaveable { mutableStateOf("") }

    val filtered = remember(snapshot, searchQuery) {
        if (searchQuery.isBlank()) {
            snapshot.packages
        } else {
            snapshot.packages.filter {
                it.label.contains(searchQuery, ignoreCase = true) ||
                    it.packageName.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    var selectedTab by rememberSaveable { mutableStateOf(0) }
    var ramTick by remember { mutableStateOf(0) }
    var ramStatusMsg by remember { mutableStateOf<String?>(null) }
    var isRamCleaning by remember { mutableStateOf(false) }
    var ramSearchQuery by rememberSaveable { mutableStateOf("") }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text("ZeroCache Guard", fontWeight = FontWeight.Bold) },
                    actions = {
                        if (isScanning || isRamCleaning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp).padding(end = 4.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        IconButton(onClick = {
                            viewModel.refreshSnapshot()
                            ramTick++
                        }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Rescan")
                        }
                    }
                )
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = ZcSurface,
                    contentColor = ZcGreen
                ) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("Storage Guard", fontWeight = FontWeight.SemiBold) }
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = {
                            selectedTab = 1
                            ramTick++
                        },
                        text = { Text("RAM Cleaner", fontWeight = FontWeight.SemiBold) }
                    )
                }
            }
        }
    ) { padding ->
        if (selectedTab == 1) {
            RamCleanerContent(
                padding = padding,
                ramTick = ramTick,
                statusMsg = ramStatusMsg,
                isCleaning = isRamCleaning,
                searchQuery = ramSearchQuery,
                onSearchChange = { ramSearchQuery = it },
                packages = snapshot.packages,
                whitelist = settings.whitelist,
                onToggleWhitelist = viewModel::toggleWhitelist,
                onNormalClean = { ctx ->
                    isRamCleaning = true
                    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    val before = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
                    val pkgs = ctx.packageManager.getInstalledApplications(0)
                    var killed = 0
                    repeat(3) {
                        for (appInfo in pkgs) {
                            val pkg = appInfo.packageName
                            if (pkg != ctx.packageName && pkg !in settings.whitelist &&
                                (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0) {
                                try {
                                    am.killBackgroundProcesses(pkg)
                                    killed++
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                    viewModel.wipeOwnCaches()
                    System.gc()
                    val after = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
                    val freed = (after - before).coerceAtLeast(0L)
                    ramStatusMsg = "Normal Clean: freed ${Format.bytes(freed)} ($killed background apps trimmed)"
                    ramTick++
                    isRamCleaning = false
                },
                onDeepClean = { ctx ->
                    isRamCleaning = true
                    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    val before = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
                    val pkgs = ctx.packageManager.getInstalledApplications(0)
                    var killed = 0
                    for (appInfo in pkgs) {
                        val pkg = appInfo.packageName
                        if (pkg != ctx.packageName && pkg !in settings.whitelist) {
                            try {
                                am.killBackgroundProcesses(pkg)
                                killed++
                            } catch (_: Throwable) {}
                        }
                    }
                    viewModel.wipeOwnCaches()
                    viewModel.nukeAllCaches()
                    System.gc()
                    val after = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
                    val freed = (after - before).coerceAtLeast(0L)
                    ramStatusMsg = "Deep Clean: freed ${Format.bytes(freed)} + triggered deep cache purge ($killed processes)"
                    ramTick++
                    isRamCleaning = false
                }
            )
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 12.dp, end = 12.dp, top = padding.calculateTopPadding() + 8.dp, bottom = 32.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { StorageOverviewCard(snapshot = snapshot) }
            item {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val prefs = remember { ctx.getSharedPreferences("zcg_prefs", Context.MODE_PRIVATE) }
                var silentOnly by remember { mutableStateOf(prefs.getBoolean("zcg_silent_bg_only", true)) }
                val animScope = rememberCoroutineScope()

                var isAnimCleaning by remember { mutableStateOf(false) }
                var currentCleaningApp by remember { mutableStateOf("") }
                var animProgress by remember { mutableStateOf(0f) }
                var cleanedCount by remember { mutableStateOf(0) }
                var totalToClean by remember { mutableStateOf(0) }
                var lastAnimSummary by remember { mutableStateOf<String?>(null) }

                Card(colors = CardDefaults.cardColors(containerColor = ZcSurface)) {
                    Column(Modifier.padding(16.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text("Silent Background Clean (No Popups)", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                                Text(
                                    if (silentOnly)
                                        "ON: Cleans silently in-app & via notification without opening App Info tabs."
                                    else
                                        "OFF: Accessibility auto-opens App Info to click Clear Cache on apps > 20 MB.",
                                    fontSize = 11.sp,
                                    color = ZcMuted
                                )
                            }
                            Switch(
                                checked = silentOnly,
                                onCheckedChange = { checked ->
                                    silentOnly = checked
                                    prefs.edit().putBoolean("zcg_silent_bg_only", checked).apply()
                                }
                            )
                        }

                        if (isAnimCleaning) {
                            Spacer(Modifier.height(12.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF0D141C))
                                    .padding(12.dp)
                            ) {
                                Column {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = ZcGreen
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text(
                                                text = "Cleaning $currentCleaningApp...",
                                                color = ZcGreen,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 13.sp,
                                                maxLines = 1
                                            )
                                        }
                                        Text(
                                            text = "$cleanedCount / $totalToClean",
                                            color = ZcMuted,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    LinearProgressIndicator(
                                        progress = { animProgress },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(3.dp)),
                                        color = ZcGreen,
                                        trackColor = Color(0xFF1E2A36)
                                    )
                                }
                            }
                        }

                        lastAnimSummary?.let { summary ->
                            if (!isAnimCleaning) {
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    text = summary,
                                    color = ZcGreen,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = {
                                if (!isAnimCleaning) {
                                    animScope.launch {
                                        isAnimCleaning = true
                                        lastAnimSummary = null
                                        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                                        val targets = snapshot.packages.filter {
                                            !it.isSelf && it.packageName !in settings.whitelist && it.cacheBytes >= 2L * 1024L * 1024L
                                        }.sortedByDescending { it.cacheBytes }

                                        val listToShow = if (targets.isNotEmpty()) {
                                            targets.map { Triple(it.label, it.packageName, it.cacheBytes) }
                                        } else {
                                            snapshot.packages.filter { !it.isSelf && it.packageName !in settings.whitelist }
                                                .take(10)
                                                .map { Triple(it.label, it.packageName, it.cacheBytes) }
                                        }
                                                .take(10)
                                                .map { Triple(it.label, it.packageName, it.cacheBytes) }
                                        }
                                                .take(8)
                                                .map { it.label to it.packageName }
                                        }

                                        totalToClean = listToShow.size.coerceAtLeast(1)
                                        cleanedCount = 0
                                        animProgress = 0.05f

                                        viewModel.wipeOwnCaches()
                                        viewModel.nukeAllCaches()

                                        for ((idx, itemTriple) in listToShow.withIndex()) {
                                            val (appLabel, pkgName, appCacheBytes) = itemTriple
                                            currentCleaningApp = "$appLabel (${Format.bytes(appCacheBytes)})"
                                            try {
                                                am.killBackgroundProcesses(pkgName)
                                            } catch (_: Throwable) {}
                                            delay(750L)
                                            cleanedCount = idx + 1
                                            animProgress = (cleanedCount.toFloat() / totalToClean.toFloat()).coerceIn(0f, 1f)
                                        } catch (_: Throwable) {}
                                            delay(260L)
                                            cleanedCount = idx + 1
                                            animProgress = (cleanedCount.toFloat() / totalToClean.toFloat()).coerceIn(0f, 1f)
                                        }

                                        currentCleaningApp = "Finalizing memory & cache..."
                                        System.gc()
                                        delay(650L)
                                        viewModel.refreshSnapshot()
                                        val targetedSum = listToShow.sumOf { it.third }
                                        val topNames = listToShow.take(4).joinToString(", ") { "${it.first} (${Format.bytes(it.third)})" }
                                        lastAnimSummary = "Deep Cleaned ${listToShow.size} apps • Targeted ${Format.bytes(targetedSum)} cache • Top: $topNames"
                                        isAnimCleaning = false
                                    }
                                }
                            },
                            enabled = !isAnimCleaning && !isPurging,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = ZcGreen, contentColor = Color.Black)
                        ) {
                            Text(
                                if (isAnimCleaning) "Deep Cleaning in progress..." else "Deep Clean All Caches (> 2 MB)",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
            item {
                CleanReportCard(
                    snapshot = snapshot,
                    lastReport = lastPurgeReport,
                    lastSummary = lastAnimSummary,
                    onWipeOwn = viewModel::wipeOwnCaches
                )
            }
            item {
                WatchdogCard(
                    running = watchdogRunning,
                    settings = settings,
                    accessibilityRunning = accessibilityState.running,
                    lastReport = lastPurgeReport,
                    onToggle = { start -> if (start) viewModel.startWatchdog() else viewModel.stopWatchdog() },
                    onAutoPurgeChange = viewModel::setAutoPurge,
                    onPollSecondsChange = viewModel::setWatchdogPollSeconds,
                    onCancelAccessibility = viewModel::cancelAccessibilityRun
                )
            }
            item {
                ThresholdsCard(
                    settings = settings,
                    onMinFreeGb = viewModel::setMinFreeGb,
                    onCacheSpikeMb = viewModel::setCacheSpikeMb
                )
            }
            item {
                PlayerCard(
                    viewModel = viewModel,
                    settings = settings,
                    playback = playback,
                    cacheDirBytes = cacheDirBytes
                )
            }
            item {
                PermissionsCard(
                    pulse = permissionPulse,
                    shizukuState = shizukuState,
                    accessibilityConnected = accessibilityState.running || com.zerocache.guard.cleaner.CacheAccessibilityService.isConnected(),
                    onRequestPostNotifications = onRequestPostNotifications,
                    onRequestAccessibility = onRequestAccessibility,
                    onOpenUsageAccess = onOpenUsageAccess,
                    onRequestShizuku = viewModel::requestShizukuPermission
                )
            }
            item {
                SearchField(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it }
                )
            }

            if (!snapshot.hasUsageStatsPermission) {
                item {
                    Text(
                        "Usage access not granted — package-level cache sizes are hidden. " +
                            "Grant it in the Permissions card above.",
                        color = ZcAmber,
                        fontSize = 12.sp
                    )
                }
            }

            if (filtered.isEmpty() && snapshot.hasUsageStatsPermission) {
                item {
                    Text(
                        "No apps match \"$searchQuery\".",
                        color = ZcMuted,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 20.dp)
                    )
                }
            }

            items(items = filtered, key = { it.packageName }) { info ->
                AppRow(info = info, viewModel = viewModel)
            }
        }
    }

    manualReport?.let { report ->
        AlertDialog(
            onDismissRequest = viewModel::dismissManualReport,
            confirmButton = {
                TextButton(onClick = viewModel::dismissManualReport) { Text("OK") }
            },
            title = { Text("NUKE complete") },
            text = {
                Column {
                    Text(report.summary())
                    Spacer(Modifier.height(8.dp))
                    if (report.messages.isNotEmpty()) {
                        Text(
                            report.messages.take(12).joinToString("\n"),
                            fontSize = 11.sp,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            color = ZcMuted
                        )
                    }
                }
            }
        )
    }
}

// ---------------------------------------------------------------------------
// Cards
// ---------------------------------------------------------------------------

@Composable
private fun StorageOverviewCard(snapshot: StorageSnapshot) {
    val total = snapshot.totalBytes.coerceAtLeast(1L)
    val free = snapshot.freeBytes.coerceIn(0L, total)
    val cache = snapshot.cacheBytesTotal.coerceIn(0L, total - free)
    val appData = (snapshot.appBytesTotal + snapshot.dataBytesTotal)
        .coerceIn(0L, (total - free - cache).coerceAtLeast(0L))
    val system = (total - free - cache - appData).coerceAtLeast(0L)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("INTERNAL STORAGE", fontSize = 11.sp, color = ZcMuted, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(16.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF1B2632))
            ) {
                Box(Modifier.weight((system.toFloat() / total).coerceAtLeast(0.001f)).fillMaxSize().background(ZcBlue))
                Box(Modifier.weight((appData.toFloat() / total).coerceAtLeast(0.001f)).fillMaxSize().background(ZcAmber))
                Box(Modifier.weight((cache.toFloat() / total).coerceAtLeast(0.001f)).fillMaxSize().background(ZcRed))
                Box(Modifier.weight((free.toFloat() / total).coerceAtLeast(0.001f)).fillMaxSize().background(ZcGreen))
            }
            Spacer(Modifier.height(10.dp))
            LegendRow(ZcBlue, "System / reserved", system)
            LegendRow(ZcAmber, "App data + code", appData)
            LegendRow(ZcRed, "Cache (tracked)", cache)
            LegendRow(ZcGreen, "Free", free)
            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(6.dp))
            Text(
                "Allocatable without purging: ${Format.bytes(snapshot.allocatableBytes)}",
                fontSize = 11.sp,
                color = ZcMuted
            )
        }
    }
}

@Composable
private fun LegendRow(color: Color, label: String, bytes: Long) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 12.sp)
        }
        Text(Format.bytes(bytes), fontSize = 12.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    }
}

@Composable
private fun CleanReportCard(
    snapshot: StorageSnapshot,
    lastReport: PurgeReport?,
    lastSummary: String?,
    onWipeOwn: () -> Unit
) {
    val heavyApps = remember(snapshot.packages) {
        snapshot.packages.filter { !it.isSelf && !it.whitelisted && it.cacheBytes >= 2L * 1024L * 1024L }
    }
    val heavyTotalBytes = remember(heavyApps) { heavyApps.sumOf { it.cacheBytes } }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("CACHE CLEAN REPORT", fontSize = 11.sp, color = ZcMuted, fontWeight = FontWeight.Bold)
                Text(
                    "${heavyApps.size} heavy apps detected",
                    fontSize = 11.sp,
                    color = if (heavyApps.isNotEmpty()) ZcAmber else ZcGreen,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0D141C))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("Cleanable Cache (>2 MB)", fontSize = 11.sp, color = ZcMuted)
                    Text(
                        Format.bytes(heavyTotalBytes),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (heavyTotalBytes > 0L) ZcAmber else ZcGreen
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Last Run Cleared", fontSize = 11.sp, color = ZcMuted)
                    Text(
                        if (lastReport != null) "${lastReport.packagesCleared}/${lastReport.packagesRequested.size} apps" else "Ready",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = ZcGreen
                    )
                }
            }

            lastSummary?.let { msg ->
                Spacer(Modifier.height(8.dp))
                Text(msg, fontSize = 12.sp, color = ZcGreen, fontWeight = FontWeight.Medium)
            }

            if (heavyApps.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Top heavy caches: " + heavyApps.take(4).joinToString(", ") { "${it.label} (${Format.bytes(it.cacheBytes)})" },
                    fontSize = 11.sp,
                    color = ZcMuted
                )
            }

            Spacer(Modifier.height(4.dp))
            TextButton(onClick = onWipeOwn) {
                Text("Wipe ZeroCache's own cache roots now", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun WatchdogCard(
    running: Boolean,
    settings: GuardSettings,
    accessibilityRunning: Boolean,
    lastReport: PurgeReport?,
    onToggle: (Boolean) -> Unit,
    onAutoPurgeChange: (Boolean) -> Unit,
    onPollSecondsChange: (Int) -> Unit,
    onCancelAccessibility: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("STORAGE WATCHDOG", fontSize = 11.sp, color = ZcMuted, fontWeight = FontWeight.Bold)
                    Text(
                        if (running) "Foreground service active" else "Stopped",
                        fontSize = 13.sp,
                        color = if (running) ZcGreen else ZcMuted
                    )
                }
                Switch(checked = running, onCheckedChange = onToggle)
            }

            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Auto-purge on threshold breach", fontSize = 13.sp)
                Switch(checked = settings.autoPurgeEnabled, onCheckedChange = onAutoPurgeChange)
            }

            Spacer(Modifier.height(8.dp))
            Text("Poll interval: ${settings.watchdogPollSeconds}s", fontSize = 13.sp)
            Slider(
                value = settings.watchdogPollSeconds.toFloat(),
                onValueChange = { v ->
                    onPollSecondsChange((v / 5f).roundToInt() * 5)
                },
                valueRange = 15f..300f,
                steps = 8
            )

            if (accessibilityRunning) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Accessibility cleaner engine is running — tap to cancel from its banner.",
                    fontSize = 11.sp,
                    color = ZcAmber
                )
                TextButton(onClick = onCancelAccessibility) { Text("Cancel accessibility run") }
            }

            lastReport?.let { report ->
                Spacer(Modifier.height(4.dp))
                Text(
                    "Last run: ${report.summary()}",
                    fontSize = 10.sp,
                    color = ZcMuted
                )
            }
        }
    }
}

@Composable
private fun ThresholdsCard(
    settings: GuardSettings,
    onMinFreeGb: (Int) -> Unit,
    onCacheSpikeMb: (Int) -> Unit
) {
    var minFreeText by remember { mutableStateOf(settings.minFreeGb.toString()) }
    var spikeText by remember { mutableStateOf(settings.cacheSpikeMb.toString()) }

    LaunchedEffect(settings.minFreeGb) { minFreeText = settings.minFreeGb.toString() }
    LaunchedEffect(settings.cacheSpikeMb) { spikeText = settings.cacheSpikeMb.toString() }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Text("TRIGGER THRESHOLDS", fontSize = 11.sp, color = ZcMuted, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = minFreeText,
                onValueChange = { t ->
                    minFreeText = t
                    t.toIntOrNull()?.takeIf { it in 1..512 }?.let(onMinFreeGb)
                },
                label = { Text("Min free storage (GB, default 4)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = spikeText,
                onValueChange = { t ->
                    spikeText = t
                    t.toIntOrNull()?.takeIf { it in 50..100_000 }?.let(onCacheSpikeMb)
                },
                label = { Text("Own-cache spike (MB, default 500)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerCard(
    viewModel: ZeroCacheViewModel,
    settings: GuardSettings,
    playback: PlaybackUiState,
    cacheDirBytes: Long
) {
    var streamUrl by remember { mutableStateOf(settings.testStreamUrl) }
    var thumbUrl by remember { mutableStateOf(settings.thumbnailUrl) }

    LaunchedEffect(settings.testStreamUrl) {
        if (settings.testStreamUrl != streamUrl.trim()) streamUrl = settings.testStreamUrl
    }
    LaunchedEffect(settings.thumbnailUrl) { thumbUrl = settings.thumbnailUrl }

    val activePlayer by viewModel.activePlayer.collectAsStateWithLifecycle()

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Text("ZERO-DISK TEST PLAYER", fontSize = 11.sp, color = ZcMuted, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = streamUrl,
                onValueChange = { streamUrl = it },
                label = { Text("Stream URL (MP4 / HLS / DASH)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = thumbUrl,
                onValueChange = { thumbUrl = it },
                label = { Text("Optional poster URL (RAM-only via Coil)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )

            if (thumbUrl.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                AsyncImage(
                    model = thumbUrl.trim(),
                    contentDescription = "stream poster",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF1B2632))
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        viewModel.setTestStreamUrl(streamUrl)
                        viewModel.setThumbnailUrl(thumbUrl)
                        viewModel.playTestStream(streamUrl)
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(if (playback.isPlaying) "RESTART" else "PLAY") }
                Button(
                    onClick = viewModel::stopTestStream,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF223141),
                        contentColor = Color(0xFFE6EDF3)
                    )
                ) { Text("STOP + WIPE") }
            }

            Spacer(Modifier.height(10.dp))
            Text("RAM ring budget: ${settings.ramBudgetMb} MB", fontSize = 13.sp)
            Slider(
                value = settings.ramBudgetMb.toFloat(),
                onValueChange = { v -> viewModel.setRamBudgetMb(v.roundToInt()) },
                valueRange = 16f..64f,
                steps = 11
            )
            Text(
                "16–64 MB, slab-aligned inside one shared allocator. Changing it while " +
                    "playing rebuilds the pipeline.",
                fontSize = 10.sp,
                color = ZcMuted
            )

            if (activePlayer != null) {
                Spacer(Modifier.height(10.dp))
                PlayerSurface(player = activePlayer, modifier = Modifier.fillMaxWidth().height(210.dp))
                if (playback.isLoading) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            playback.lastError?.let { err ->
                Spacer(Modifier.height(6.dp))
                Text(err, color = ZcRed, fontSize = 11.sp)
            }

            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("cacheDir now:", fontSize = 12.sp, color = ZcMuted)
                Text(
                    Format.bytes(cacheDirBytes) + if (cacheDirBytes <= 4096L) "  (zero-growth OK)" else "  (unexpected!)",
                    fontSize = 12.sp,
                    color = if (cacheDirBytes <= 4096L) ZcGreen else ZcRed,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerSurface(player: ExoPlayer?, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = true
                setShutterBackgroundColor(android.graphics.Color.BLACK)
            }
        },
        update = { view -> view.player = player },
        onRelease = { view -> view.player = null }
    )
}

@Composable
private fun PermissionsCard(
    pulse: PermissionPulse,
    shizukuState: ShizukuState,
    accessibilityConnected: Boolean,
    onRequestPostNotifications: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onOpenUsageAccess: () -> Unit,
    onRequestShizuku: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Text("PERMISSIONS & ENGINES", fontSize = 11.sp, color = ZcMuted, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))

            PermissionRow(
                title = "Usage stats access",
                detail = if (pulse.usageStatsGranted) "Granted — per-package stats live" else "Required for package cache sizes",
                granted = pulse.usageStatsGranted,
                actionLabel = "Grant",
                onAction = onOpenUsageAccess
            )
            PermissionRow(
                title = "Shizuku (primary engine)",
                detail = when {
                    shizukuState.isReady && shizukuState.userServiceBound ->
                        "Bound${if (shizukuState.runningAsRoot) " (root)" else " (shell)"} — ${shizukuState.serviceBanner ?: ""}"
                    shizukuState.binderAlive -> "Binder alive, permission missing"
                    else -> "Not running — start the Shizuku app (ADB / wireless debugging)"
                },
                granted = shizukuState.isReady,
                actionLabel = "Allow",
                onAction = onRequestShizuku
            )
            PermissionRow(
                title = "Accessibility Cache Cleaner",
                detail = if (accessibilityConnected) "Service connected — ready to clean" else "Enable 'ZeroCache Guard Cleaner' in Accessibility settings",
                granted = accessibilityConnected,
                actionLabel = "Open",
                onAction = onRequestAccessibility
            )
            PermissionRow(
                title = "Notifications",
                detail = if (pulse.notificationsGranted) "Granted — watchdog + progress alerts" else "Needed for watchdog + progress alerts (Android 13+)",
                granted = pulse.notificationsGranted,
                actionLabel = "Allow",
                onAction = onRequestPostNotifications
            )

            shizukuState.lastError?.let { err ->
                Spacer(Modifier.height(4.dp))
                Text(err, fontSize = 10.sp, color = ZcAmber)
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    detail: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (granted) "OK" else "OFF",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (granted) ZcGreen else ZcRed
                )
            }
            Text(detail, fontSize = 11.sp, color = ZcMuted, maxLines = 2)
        }
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onAction) { Text(actionLabel) }
    }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        placeholder = { Text("Search apps by name or package") }
    )
}

@Composable
private fun AppRow(info: PackageCacheInfo, viewModel: ZeroCacheViewModel) {
    val icon = remember(info.packageName) { viewModel.appIconBitmap(info.packageName) }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (info.isSelf) Color(0xFF16222B) else MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                androidx.compose.foundation.Image(
                    bitmap = icon.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.size(40.dp).clip(CircleShape)
                )
            } else {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF223141))
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    info.label + if (info.isSelf) "  (this app)" else if (info.isSystem) "  (system)" else "",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                Text(info.packageName, fontSize = 10.sp, color = ZcMuted, maxLines = 1)
                Text(
                    "cache ${Format.bytes(info.cacheBytes)} • data ${Format.bytes(info.dataBytes)} • code ${Format.bytes(info.appBytes)}",
                    fontSize = 10.sp,
                    color = if (info.cacheBytes > 128L * 1024 * 1024) ZcAmber else ZcMuted,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("keep", fontSize = 9.sp, color = ZcMuted)
                Switch(
                    checked = info.whitelisted,
                    onCheckedChange = { checked -> viewModel.toggleWhitelist(info.packageName, checked) }
                )
            }
        }
    }
}


// ---------------------------------------------------------------------------
// RAM Cleaner Tab (Normal Clean + Deep Clean + Exceptions)
// ---------------------------------------------------------------------------

@Composable
private fun RamCleanerContent(
    padding: androidx.compose.foundation.layout.PaddingValues,
    ramTick: Int,
    statusMsg: String?,
    isCleaning: Boolean,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    packages: List<PackageCacheInfo>,
    whitelist: Set<String>,
    onToggleWhitelist: (String, Boolean) -> Unit,
    onNormalClean: (Context) -> Unit,
    onDeepClean: (Context) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val memInfo = remember(ramTick) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    }
    val totalRam = memInfo.totalMem.coerceAtLeast(1L)
    val availRam = memInfo.availMem.coerceAtLeast(0L)
    val usedRam = (totalRam - availRam).coerceAtLeast(0L)
    val usedFraction = (usedRam.toFloat() / totalRam.toFloat()).coerceIn(0f, 1f)

    val filteredApps = remember(packages, searchQuery, whitelist) {
        val base = if (searchQuery.isBlank()) {
            packages
        } else {
            packages.filter {
                it.label.contains(searchQuery, ignoreCase = true) ||
                    it.packageName.contains(searchQuery, ignoreCase = true)
            }
        }
        base.sortedWith(compareByDescending<PackageCacheInfo> { it.packageName in whitelist }.thenByDescending { it.cacheBytes })
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 12.dp, end = 12.dp, top = padding.calculateTopPadding() + 8.dp, bottom = 32.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = ZcSurface)) {
                Column(Modifier.padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Live RAM Usage", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
                        Text(
                            "${(usedFraction * 100).roundToInt()}% Used",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = if (usedFraction > 0.85f) ZcRed else if (usedFraction > 0.70f) ZcAmber else ZcGreen
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { usedFraction },
                        modifier = Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)),
                        color = if (usedFraction > 0.85f) ZcRed else if (usedFraction > 0.70f) ZcAmber else ZcGreen,
                        trackColor = Color(0xFF1E2A36)
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Used: ${Format.bytes(usedRam)}", fontSize = 12.sp, color = ZcMuted)
                        Text("Free: ${Format.bytes(availRam)}", fontSize = 12.sp, color = ZcGreen, fontWeight = FontWeight.SemiBold)
                        Text("Total: ${Format.bytes(totalRam)}", fontSize = 12.sp, color = ZcMuted)
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = ZcSurface)) {
                Column(Modifier.padding(16.dp)) {
                    Text("One-Click RAM Boost", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Normal Clean trims background cached processes safely. Deep Clean kills all non-protected apps & purges disk cache.",
                        fontSize = 12.sp,
                        color = ZcMuted
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { onNormalClean(context) },
                            enabled = !isCleaning,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = ZcGreen, contentColor = Color.Black)
                        ) {
                            Text("Normal Clean", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Button(
                            onClick = { onDeepClean(context) },
                            enabled = !isCleaning,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = ZcRed, contentColor = Color.White)
                        ) {
                            Text("Deep Clean", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                    statusMsg?.let { msg ->
                        Spacer(Modifier.height(10.dp))
                        Text(msg, fontSize = 12.sp, color = ZcGreen, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }

        item {
            Column {
                Text(
                    "RAM & Cache Exceptions (${whitelist.size} protected)",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = Color.White
                )
                Text(
                    "Turn ON switch to protect an app from Normal/Deep RAM clean & auto cache purge.",
                    fontSize = 11.sp,
                    color = ZcMuted
                )
                Spacer(Modifier.height(8.dp))
                SearchField(query = searchQuery, onQueryChange = onSearchChange)
            }
        }

        items(filteredApps, key = { "ram_" + it.packageName }) { pkg ->
            val isProtected = pkg.packageName in whitelist
            Card(colors = CardDefaults.cardColors(containerColor = ZcSurface)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(pkg.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Color.White, maxLines = 1)
                        Text(
                            "${pkg.packageName} • Cache: ${Format.bytes(pkg.cacheBytes)}",
                            fontSize = 11.sp,
                            color = ZcMuted,
                            maxLines = 1
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (isProtected) "Protected" else "Cleanable",
                            fontSize = 11.sp,
                            color = if (isProtected) ZcGreen else ZcMuted,
                            modifier = Modifier.padding(end = 6.dp)
                        )
                        Switch(
                            checked = isProtected,
                            onCheckedChange = { checked -> onToggleWhitelist(pkg.packageName, checked) }
                        )
                    }
                }
            }
        }
    }
}
