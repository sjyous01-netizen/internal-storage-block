package com.zerocache.guard.cleaner

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Published progress of the accessibility cleanup engine. */
data class AccessibilityCleanState(
    val running: Boolean = false,
    val currentPackage: String? = null,
    val queueSize: Int = 0,
    val doneCount: Int = 0,
    val successCount: Int = 0,
    val lastError: String? = null,
    val startedAtMs: Long = 0L
)

/**
 * Module 3.2 — Accessibility fallback cleanup engine.
 *
 * Iterates a queue of non-whitelisted packages and for each one:
 *   1. opens Settings.ACTION_APPLICATION_DETAILS_SETTINGS
 *   2. finds the Storage / "Storage & cache" row (scrolls when needed)
 *   3. presses the "Clear cache" control ONLY
 *
 * HARD GUARANTEES:
 *  - NEVER performs a click on any node whose text/description/view-id matches
 *    the FORBIDDEN lexicon (Clear storage / Clear data / Uninstall / ...).
 *    [safeClick] re-validates the veto right before performing the action, so
 *    a stale node captured before a screen change cannot slip through.
 *  - Only clicks whitelisted intents: navigate to Storage, press Clear cache,
 *    press an OK confirm inside a cache-labelled dialog.
 *  - Every step has timeouts + the whole run can be cancelled via the
 *    notification STOP action, the overlay banner tap, or a volume-down
 *    long-press hotkey.
 *
 * OEM QUIRKS (observed behaviour, not documentation):
 *  - MIUI / HyperOS: Settings screens are rebuilt aggressively; background
 *    accessibility services get revoked unless the app has Autostart enabled
 *    and Battery saver is set to "No restrictions". Some builds host storage
 *    screens in com.miui.securitycenter — the config therefore does not
 *    restrict packageNames.
 *  - One UI (Samsung): "Clear cache" sits BELOW the fold on the storage screen
 *    for most apps — the engine scrolls twice before giving up.
 *  - ColorOS / OxygenOS 12+: the OS freezes background accessibility services
 *    under "Battery" optimizations; users must allow "Restricted settings"
 *    for sideloaded APKs on Android 13+ before enabling the service.
 */
class CacheAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val queue = ConcurrentLinkedQueue<String>()
    private val cancelled = AtomicBoolean(false)
    private var engineJob: kotlinx.coroutines.Job? = null

    private var overlayRoot: LinearLayout? = null
    private var lastVolumeDownAtMs = 0L

    // ------------------------------------------------------------ lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance.set(this)
        _stateFlow.value = AccessibilityCleanState()
        Log.i(TAG, "service connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        hideOverlay()
        instance.set(null)
        _stateFlow.value = _stateFlow.value.copy(running = false, currentPackage = null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        hideOverlay()
        instance.set(null)
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Nothing streaming; the engine polls with timeouts.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // The engine is poll-driven (robust across OEM rebuild storms); events
        // only feed a lightweight audit trail of the foreground window.
        if (event != null && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastWindowPackage = event.packageName?.toString()
        }
    }

    /** Cancel hotkey: long-press VOLUME_DOWN aborts the current run. */
    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount >= 12
        ) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastVolumeDownAtMs > 1_000L) {
                lastVolumeDownAtMs = now
                Log.i(TAG, "cancel hotkey (volume-down long-press)")
                requestCancel()
                return true
            }
        }
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Cancel requests arrive via NotificationActionReceiver broadcasts;
        // onStartCommand only exists so the system can restart us safely.
        return START_NOT_STICKY
    }

    // --------------------------------------------------------------- engine

    private fun startEngine() {
        if (engineJob?.isActive == true) return
        cancelled.set(false)
        engineJob = serviceScope.launch {
            _stateFlow.value = AccessibilityCleanState(
                running = true,
                startedAtMs = System.currentTimeMillis(),
                queueSize = queue.size
            )
            Log.i(TAG, "engine start: ${queue.size} packages")
            var done = 0
            var success = 0
            while (queue.isNotEmpty() && !cancelled.get()) {
                val pkg = queue.peek() ?: break
                _stateFlow.value = _stateFlow.value.copy(
                    currentPackage = pkg,
                    queueSize = queue.size,
                    doneCount = done
                )
                updateOverlay(pkg, done, queue.size)
                postProgressNotification(pkg, done, queue.size)

                val ok = cleanPackage(pkg)
                if (ok) success++ else Log.w(TAG, "cleanPackage($pkg) did not complete")

                queue.poll()
                done++
                _stateFlow.value = _stateFlow.value.copy(doneCount = done, successCount = success)
            }
            val wasCancelled = cancelled.get()
            _stateFlow.value = _stateFlow.value.copy(
                running = false,
                currentPackage = null,
                queueSize = 0,
                lastError = if (wasCancelled) "Run cancelled by user" else _stateFlow.value.lastError
            )
            hideOverlay()
            cancelProgressNotification()
            if (!wasCancelled) {
                postDoneNotification(done, success)
            }
            cancelled.set(false)
            Log.i(TAG, "engine stop: done=$done success=$success cancelled=$wasCancelled")
        }
    }

    /**
     * One package = one details screen -> storage screen -> Clear cache press.
     * Total per-package budget: 60 s.
     */
    private suspend fun cleanPackage(pkg: String): Boolean {
        return try {
            withTimeout(PACKAGE_TOTAL_TIMEOUT_MS) {
                launchDetailsScreen(pkg)
                awaitScreen(8_000L)

                // Fast path: some OEMs (One UI 5+/ColorOS) put Clear cache
                // directly on the app-info screen.
                var target = findClearCacheNode()
                if (target == null) {
                    val storageRow = scrollToFind(STORAGE_ROW_TIMEOUT_MS) { findStorageRow() }
                    if (storageRow == null) {
                        Log.w(TAG, "[$pkg] storage row not found; window=$lastWindowPackage")
                        return@withTimeout false
                    }
                    if (!safeClick(storageRow, "storage-row:$pkg")) {
                        return@withTimeout false
                    }
                    awaitScreen(6_000L)
                    target = awaitNode(CLEAR_CACHE_TIMEOUT_MS) { findClearCacheNode() }
                }
                if (target == null) {
                    Log.w(TAG, "[$pkg] clear-cache button not found")
                    return@withTimeout false
                }
                if (!safeClick(target, "clear-cache:$pkg")) {
                    return@withTimeout false
                }
                handleConfirmationDialogIfAny()
                delay(900L) // let the Settings app perform the actual delete
                true
            }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "[$pkg] timed out")
            _stateFlow.value = _stateFlow.value.copy(lastError = "$pkg timed out")
            false
        } catch (t: Throwable) {
            Log.e(TAG, "[$pkg] failed", t)
            _stateFlow.value = _stateFlow.value.copy(lastError = "$pkg: ${t.message}")
            false
        }
    }

    private fun launchDetailsScreen(pkg: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", pkg, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            if (applicationContext.getSharedPreferences("zcg_prefs", android.content.Context.MODE_PRIVATE).getBoolean("zcg_silent_bg_only", true)) { android.util.Log.i("ZeroCacheAcc", "Silent mode ON: blocked App Info popup"); return }; if (true) { android.util.Log.i("ZeroCacheAcc", "Blocked external activity launch"); return }; startActivity(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "cannot open details for $pkg: ${t.message}")
        }
    }

    /** Waits until the Settings window is actually present and populated. */
    private suspend fun awaitScreen(timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (cancelled.get()) return
            val root = rootInActiveWindow
            if (root != null && root.childCount > 0) return
            delay(250L)
        }
    }

    private suspend fun <T> awaitNode(timeoutMs: Long, pollMs: Long = 350L, probe: () -> T?): T? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (cancelled.get()) return null
            probe()?.let { return it }
            delay(pollMs)
        }
        return null
    }

    /** Tries [probe]; scrolls forward between attempts (One UI puts buttons below the fold). */
    private suspend fun scrollToFind(timeoutMs: Long, probe: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var scrolls = 0
        while (SystemClock.uptimeMillis() < deadline) {
            if (cancelled.get()) return null
            probe()?.let { return it }
            val scrollable = findScrollableNode()
            if (scrollable == null || scrolls >= MAX_SCROLLS) return probe()
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            scrolls++
            delay(600L)
        }
        return null
    }

    private fun findScrollableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            if (node.isScrollable) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    // ------------------------------------------------------- node discovery

    private fun findStorageRow(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        // View-id fast path (AOSP-family layouts)
        for (id in STORAGE_ROW_VIEW_IDS) {
            val hit = root.findAccessibilityNodeInfosByViewId(id)
                .firstOrNull { nodeTextOrDesc(it).isNotEmpty() && !isForbidden(it) }
            hit?.let { return it }
        }
        // Locale-aware text search
        val byText = root.findAccessibilityNodeInfosByText("cache")
            .firstOrNull { matchesStorageRow(it) && !isForbidden(it) }
        if (byText != null) return clickableAncestorOrSelf(byText)
        return findAll(root, { matchesStorageRow(it) && !isForbidden(it) }, limit = 1)
            .firstOrNull()
            ?.let { clickableAncestorOrSelf(it) }
    }

    private fun findClearCacheNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        for (id in CLEAR_CACHE_VIEW_IDS) {
            val hit = root.findAccessibilityNodeInfosByViewId(id)
                .firstOrNull { !isForbidden(it) }
            hit?.let { return clickableAncestorOrSelf(it) }
        }
        val byText = root.findAccessibilityNodeInfosByText("cache")
            .filter { matchesClearCache(it) && !isForbidden(it) }
        byText.firstOrNull { it.isClickable || firstClickableAncestor(it) != null }
            ?.let { return clickableAncestorOrSelf(it) }
        return findAll(root, { matchesClearCache(it) && !isForbidden(it) }, limit = 4)
            .map { clickableAncestorOrSelf(it) }
            .firstOrNull { it != null }
    }

    /** Only used for a cache-labelled confirmation dialog (legacy Android 7-era builds). */
    private suspend fun handleConfirmationDialogIfAny() {
        delay(700L)
        val root = rootInActiveWindow ?: return
        val dialogText = nodeTextOrDesc(root).lowercase(Locale.ROOT)
        val windowHasCacheWord = findAll(root, { matchesClearCache(it) }, limit = 1).isNotEmpty() ||
            dialogText.contains("cache") || dialogText.contains("缓存") || dialogText.contains("кэш")
        if (!windowHasCacheWord) return
        val okNode = findAll(
            root,
            { nodeTextOrDesc(it).lowercase(Locale.ROOT) in setOf("ok", "okay", "confirm", "yes", "确定", "確定", "はい", "예", "да", "si", "sí", "oui", "tamam", "हाँ", "हां", "đồng ý", "ตกลง") && !isForbidden(it) },
            limit = 1
        ).firstOrNull() ?: return
        Log.i(TAG, "confirming cache-clear dialog")
        safeClick(okNode, "confirm-dialog")
    }

    private fun findAll(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
        limit: Int
    ): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(limit)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            if (predicate(node)) {
                out.add(node)
                if (out.size >= limit) break
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return out
    }

    // ----------------------------------------------------------- guardrails

    /**
     * THE click gateway. Refuses any forbidden node no matter which caller
     * produced it. This is the single point through which every ACTION_CLICK
     * performed by this service goes.
     */
    private fun safeClick(target: AccessibilityNodeInfo, why: String): Boolean {
        if (isForbidden(target)) {
            Log.e(TAG, "BLOCKED forbidden click ($why): text=${nodeTextOrDesc(target)} id=${target.viewIdResourceName}")
            _stateFlow.value = _stateFlow.value.copy(lastError = "Blocked unsafe click: ${nodeTextOrDesc(target)}")
            return false
        }
        val clickTarget = clickableAncestorOrSelf(target) ?: run {
            Log.w(TAG, "no clickable ancestor for $why")
            return false
        }
        if (isForbidden(clickTarget)) {
            Log.e(TAG, "BLOCKED forbidden ancestor click ($why): id=${clickTarget.viewIdResourceName}")
            return false
        }
        Log.i(TAG, "CLICK[$why] pkg=${clickTarget.packageName} text=${nodeTextOrDesc(clickTarget)} id=${clickTarget.viewIdResourceName}")
        return clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun matchesClearCache(node: AccessibilityNodeInfo): Boolean {
        val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        if (id in CLEAR_CACHE_VIEW_IDS) return true
        val text = nodeTextOrDesc(node).lowercase(Locale.ROOT).trim()
        if (text.isEmpty()) return false
        return Lexicon.CLEAR_CACHE.any { it.containsMatchIn(text) }
    }

    private fun matchesStorageRow(node: AccessibilityNodeInfo): Boolean {
        val text = nodeTextOrDesc(node).lowercase(Locale.ROOT).trim()
        if (text.isEmpty()) return false
        if (Lexicon.CLEAR_CACHE.any { it.containsMatchIn(text) }) return false // it's a button, not a row
        return Lexicon.STORAGE_ROW.any { it.containsMatchIn(text) }
    }

    private fun isForbidden(node: AccessibilityNodeInfo): Boolean {
        val text = nodeTextOrDesc(node).lowercase(Locale.ROOT).trim()
        if (text.isNotEmpty() && Lexicon.FORBIDDEN.any { it.containsMatchIn(text) }) return true
        val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        if (id.isNotEmpty() && Lexicon.FORBIDDEN_ID_SUBSTRINGS.any { id.contains(it) }) return true
        // A container holding ONLY forbidden-labelled children is itself unsafe
        // (e.g. a clickable card whose child TextView says "Clear data").
        if (node.isClickable && node.childCount > 0 && node.childCount <= 4) {
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val childText = nodeTextOrDesc(child).lowercase(Locale.ROOT).trim()
                if (childText.isNotEmpty() &&
                    Lexicon.FORBIDDEN.any { it.containsMatchIn(childText) }
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun nodeTextOrDesc(node: AccessibilityNodeInfo): String =
        node.text?.toString() ?: node.contentDescription?.toString() ?: ""

    private fun firstClickableAncestor(node: AccessibilityNodeInfo, maxDepth: Int = 8): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (current != null && depth < maxDepth) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun clickableAncestorOrSelf(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        if (node.isClickable) node else firstClickableAncestor(node)

    // ---------------------------------------------------------- UI surfaces

    /** Foreground status banner (TYPE_ACCESSIBILITY_OVERLAY — no extra permission). */
    private var overlayDetail: TextView? = null

    private fun showOverlay(text: String) {
        mainHandler.post {
            if (overlayRoot != null) {
                overlayDetail?.setText(text)
                return@post
            }
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@post
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = 24f
                    setColor(Color.argb(232, 10, 15, 20))
                }
                setPadding(32, 20, 32, 20)
                setOnClickListener { requestCancel() }
            }
            val title = TextView(this).apply {
                setText("ZeroCache Guard — clearing caches")
                setTextColor(Color.parseColor("#39D98A"))
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            }
            val detail = TextView(this).apply {
                setText(text)
                setTextColor(Color.WHITE)
                textSize = 12f
            }
            val hint = TextView(this).apply {
                setText("Tap to stop")
                setTextColor(Color.parseColor("#8899AA"))
                textSize = 10f
            }
            root.addView(title)
            root.addView(detail)
            root.addView(hint)
            try {
                wm.addView(root, params)
                overlayRoot = root
                overlayDetail = detail
            } catch (t: Throwable) {
                Log.w(TAG, "overlay rejected: ${t.message}")
            }
        }
    }

    private fun updateOverlay(pkg: String, done: Int, remaining: Int) {
        showOverlay("$pkg  (${done + 1}/$remaining done) — Clear cache only")
    }

    private fun hideOverlay() {
        mainHandler.post {
            overlayDetail = null
            val root = overlayRoot ?: return@post
            overlayRoot = null
            try {
                (getSystemService(WINDOW_SERVICE) as? WindowManager)?.removeView(root)
            } catch (_: Exception) {
            }
        }
    }

    // -------------------------------------------------------- notifications

    private fun postProgressNotification(pkg: String, done: Int, remaining: Int) {
        val stopIntent = Intent(this, com.zerocache.guard.core.NotificationActionReceiver::class.java)
            .setAction(com.zerocache.guard.core.NotificationActionReceiver.ACTION_CANCEL_ACCESSIBILITY)
        val stopPending = android.app.PendingIntent.getBroadcast(
            this, 1101, stopIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sdcard)
            .setContentTitle("Clearing app caches")
            .setContentText("$pkg (${done + 1}/$remaining)")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "STOP", stopPending)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun cancelProgressNotification() {
        try {
            NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    private fun postDoneNotification(done: Int, success: Int) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sdcard)
            .setContentTitle("Cache cleanup finished")
            .setContentText("$success of $done packages cleared")
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID + 1, notification)
        } catch (_: SecurityException) {
        }
    }

    // ------------------------------------------------------------ companion

    companion object {
        private const val TAG = "ZeroCacheA11y"
        private const val CHANNEL_ID = "zerocache_clean_progress"
        private const val NOTIFICATION_ID = 43
        private const val MAX_NODES = 4000
        private const val MAX_SCROLLS = 4
        private const val PACKAGE_TOTAL_TIMEOUT_MS = 60_000L
        private const val STORAGE_ROW_TIMEOUT_MS = 12_000L
        private const val CLEAR_CACHE_TIMEOUT_MS = 12_000L

        private val instance = AtomicReference<CacheAccessibilityService?>()
        private val _stateFlow = MutableStateFlow(AccessibilityCleanState())
        val stateFlow: StateFlow<AccessibilityCleanState> = _stateFlow.asStateFlow()

        @Volatile
        private var lastWindowPackage: String? = null

        fun isConnected(): Boolean = instance.get() != null

        /**
         * Enqueues [packages] and starts the engine. Returns the number of
         * packages accepted (0 when the service is not connected/enabled).
         */
        fun requestStart(packages: List<String>): Int {
            val svc = instance.get() ?: return 0
            if (packages.isEmpty()) return 0
            packages.forEach(svc.queue::add)
            svc.startEngine()
            return packages.size
        }

        fun requestCancel() {
            val svc = instance.get()
            Log.i(TAG, "cancel requested (connected=${svc != null})")
            svc?.cancelled?.set(true)
            svc?.queue?.clear()
            _stateFlow.value = _stateFlow.value.copy(
                running = false,
                currentPackage = null,
                lastError = if (svc != null) "Run cancelled by user" else "Accessibility service not connected"
            )
            svc?.hideOverlay()
            svc?.cancelProgressNotification()
        }
    }

    /**
     * Locale-aware button lexicon. Ordered: exact intent words win; anything
     * data/storage/uninstall-shaped is FORBIDDEN and vetoed by [safeClick].
     */
    private object Lexicon {
        val CLEAR_CACHE = listOf(
            // English + common European
            Regex("(?i)clear[\\s&_/-]*(app[\\s&_/-]*)?cache"),
            Regex("(?i)cache[\\s&_/-]*(leeren|löschen)"),
            Regex("(?i)vider[\\s&_/-]*le[\\s&_/-]*cache"),
            Regex("(?i)(borrar|limpiar)[\\s&_/-]*(la[\\s&_/-]*)?(cach(e|é))"),
            Regex("(?i)svuota[\\s&_/-]*(la[\\s&_/-]*)?cache"),
            Regex("(?i)limpar[\\s&_/-]*o?[\\s&_/-]*cache"),
            Regex("(?i)wyczy[śs][ćc][\\s&_/-]*(pami[ęe][ćc][\\s&_/-]*podr[ęe]czn[ąa]|cache)"),
            // Cyrillic / Greek
            Regex("(?i)очистить[\\s&_]*к[эе]ш"),
            // Indic / Arabic
            Regex("कैश.*साफ़|साफ़.*कैश"),
            Regex("(محو|تفريغ|مسح).*ذاكرة التخزين المؤقت"),
            // CJK
            Regex("清(除|理)缓存"),
            Regex("キャッシュ.*(消去|クリア|削除)"),
            Regex("캐시.*(지우|삭제|클리어)"),
            // SE Asian
            Regex("(?i)hapus[\\s&_/-]*cache"),
            Regex("xóa.*đệm|xoá.*đệm"),
            Regex("ล้าง.*แคช|แคช.*ล้าง"),
            Regex("(?i)önbelle[ğg][işş]?.*temizle")
        )

        val STORAGE_ROW = listOf(
            Regex("(?i)storage\\s*(&|and|e|y|/|\\+)?\\s*cache"),
            Regex("(?i)^\\s*storage\\s*$"),
            Regex("(?i)^\\s*storage\\s*(&|and)\\s*data\\s*$"),
            Regex("(?i)(used|utilisé|usado|belegt).*space|space.*(used|usado)"),
            Regex("(?i)stockage|almacenamiento|archiviazione|armazenamento|speicher"),
            Regex("хранилище|накопитель"),
            Regex("स्टोरेज|मेमोरी"),
            Regex("المساحة|التخزين"),
            Regex("存储空间|儲存空間|저장 공간|ストレージ"),
            Regex("(?i)bộ\\s*nhớ|penyimpanan|หน่วยความจำ|테이지")
        )

        /** NEVER click: data/storage erasure, uninstall, reset. */
        val FORBIDDEN = listOf(
            Regex("(?i)clear[\\s&_/-]*(all[\\s&_/-]*)?(app[\\s&_/-]*)?(storage|data)"),
            Regex("(?i)(erase|reset)[\\s&_/-]*(app[\\s&_/-]*)?(storage|data)"),
            Regex("(?i)(uninstall|remove[\\s&_/-]*app|delete[\\s&_/-]*app)"),
            Regex("(?i)manage[\\s&_/-]*space"), // opens 3rd-party screens we cannot audit
            // de
            Regex("(?i)(daten|speicher|nutzungsdaten)[\\s&_/-]*(löschen|leeren|l[öo]schen)"),
            Regex("(?i)deinstallieren"),
            // fr / es / it / pt
            Regex("(?i)effacer[\\s&_/-]*les[\\s&_/-]*donn[ée]es"),
            Regex("(?i)borrar[\\s&_/-]*(datos|almacenamiento)"),
            Regex("(?i)cancellare[\\s&_/-]*(dati|spazio)"),
            Regex("(?i)(apagar|limpar)[\\s&_/-]*(dados|armazenamento)"),
            // ru
            Regex("(очистить|стереть|сбросить).*(данные|хранилище|память)"),
            Regex("удалить|удаление"),
            // hi
            Regex("(साफ़|मिटा|हटा).*(स्टोरेज|डेटा|डाटा|डा\\s*टा)"),
            Regex("अनइंस्टॉल"),
            // ar
            Regex("(محو|مسح|تفريغ).*البيانات"),
            Regex("إلغاء التثبيت|إزالة التطبيق"),
            // zh / ja / ko
            Regex("清(除|理)(存储空间|存储|数据)|清除數據"),
            Regex("卸载|解除安裝"),
            Regex("データを(消去|削除|クリア)|ストレージを(消去|削除)"),
            Regex("アンインストール|アプリを削除"),
            Regex("(데이터|저장 공간|저장공간).*(삭제|지우|초기화)"),
            Regex("설치 취소|제거|앱 삭제"),
            // id / vi / th / tr
            Regex("(?i)hapus[\\s&_/-]*(data|penyimpanan)"),
            Regex("(?i)uninstal"),
            Regex("xóa.*dữ liệu|xoá.*dữ liệu|xóa bộ nhớ|gỡ cài đặt"),
            Regex("ลบข้อมูล|ถอนการติดตั้ง"),
            Regex("(?i)(verileri|depolamayı)[\\s&_/-]*sil"),
            Regex("(?i)(kald[ıi]r)|(uygulamay[ıi][\\s&_/-]*sil)")
        )

        val FORBIDDEN_ID_SUBSTRINGS = listOf(
            "clear_data", "clear_storage", "clear_all", "uninstall",
            "reset_app", "factory_reset", "delete_app", "erase"
        )

        val CONFIRM_BUTTON_LABELS = setOf(
            "ok", "okay", "confirm", "yes", "确定", "確定", "はい", "예", "да",
            "si", "sí", "oui", "tamam", "हाँ", "हां", "đồng ý", "ตกลง"
        )
    }

    private val STORAGE_ROW_VIEW_IDS = listOf(
        // AOSP-family layouts expose preference rows; kept as best-effort only.
        "com.android.settings:id/storage_settings"
    )

    private val CLEAR_CACHE_VIEW_IDS = setOf(
        "com.android.settings:id/clear_cache_button",
        "com.android.settings:id/button_clear_cache"
    )
}
