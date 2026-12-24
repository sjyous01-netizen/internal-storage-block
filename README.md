# ZeroCache Guard

Zero-disk media streaming + aggressive cache purging for Android.

- **Module 1 — RAM-only player (Media3/ExoPlayer):** custom `DataSource` backed by a
  slab-based in-memory ring buffer (16–64 MB, shared `RamBudgetAllocator`), HTTP/HTTPS
  `Range` support for MP4 / HLS / DASH. No `SimpleCache`, no `CacheDataSource`, no disk
  temp files anywhere. Over-budget allocation fails loudly with
  `IOException("RAM_BUDGET_EXCEEDED")` — there is no disk fallback path. On pause, seek,
  stop or destroy, ring slabs are freed and `cacheDir` / `externalCacheDir` /
  `codeCacheDir` / `noBackupFilesDir` are wiped (keystore/auth files excluded).
- **Module 2 — Telemetry:** `StorageStatsManager.queryStatsForPackage` +
  `StorageManager` volume math published as `StateFlow<StorageSnapshot>`, with a
  DataStore-persisted whitelist.
- **Module 3 — Dual cleanup engines:** Shizuku/ADB user service
  (`IPrivilegedCacheService.aidl` → `pm trim-caches`, `pm clear --cache`) as the
  primary engine, plus an Accessibility fallback that walks each app's Storage screen
  and presses **Clear cache only** — hard-vetoed from ever touching Clear storage /
  Clear data / Uninstall, with per-step timeouts, an overlay banner, a notification
  STOP action and a volume-down long-press cancel hotkey.
- **Module 4 — Watchdog:** foreground service (`specialUse`) polling free space and
  own-cache growth (15–60 s), plus a periodic WorkManager trim worker and self-purge
  hooks on `Application.onCreate` / `Activity.onDestroy`.
- **Module 5 — Compose dashboard:** storage bar, NUKE ALL CACHE button, auto-purge
  toggle, RAM slider (16–64 MB), thresholds (min free GB / spike MB), searchable app
  list with whitelist switches, permission cards, and a test player that shows the live
  `cacheDir` size (must stay ~0 B during playback).

## Building

The repo has no `gradle-wrapper.jar`; CI installs Gradle directly.

- **GitHub Actions (recommended):** push to `main` (or open a PR / run the workflow
  manually). The [Build APK workflow](.github/workflows/build-apk.yml) produces debug
  and release APKs as artifacts. Tag a commit `v1.x` to auto-attach APKs to a Release.
- **Locally:** install JDK 17 and Gradle 8.10+, then:

  ```bash
  gradle :app:assembleDebug
  ```

- **Signed release via CI (optional):** set repository secrets `ZCG_KEYSTORE_B64`
  (base64 of your keystore), `ZCG_KEYSTORE_PASSWORD`, `ZCG_KEY_ALIAS`,
  `ZCG_KEY_PASSWORD`. Without them the release APK is debug-signed so it remains
  installable.

## Setup on device

1. Install the APK, grant **Notifications** (Android 13+).
2. **Usage stats**: grant *Special app access > Usage access* for per-package sizes.
3. **Shizuku (primary engine)**: install the [Shizuku app](https://shizuku.rikka.app),
   start it via wireless debugging (or root), then tap **Allow** on the ZeroCache
   permission card.
4. **Accessibility (fallback engine)**: on Android 13+ first allow *Restricted
   settings* for this app (App info > three-dot menu), then enable
   *ZeroCache Guard Cleaner* in Settings > Accessibility.
5. OEM quirks: on MIUI/HyperOS, ColorOS/OxygenOS and One UI, disable battery
   optimization / enable autostart for both ZeroCache Guard and Shizuku, otherwise the
   watchdog service and the accessibility engine get frozen in the background.

## Verification

- Play the bundled HLS test stream; the dashboard's `cacheDir now:` readout must stay
  at ~0 B for the whole session.
- `adb shell dumpsys diskstats` before/after a NUKE run shows the cache drop.
- Accessibility runs are logged: every click is tagged `CLICK[clear-cache:<pkg>]`;
  forbidden-label clicks are logged as `BLOCKED` and never performed.

## Notes

- The app declares `QUERY_ALL_PACKAGES` (fine for sideloaded/FOSS use; Play would
  reject it).
- `pm clear --cache` needs Android 13+; on older builds the Shizuku engine relies on
  `pm trim-caches` (volume-wide) and root `rm -rf` fallbacks; the Accessibility engine
  works everywhere.
