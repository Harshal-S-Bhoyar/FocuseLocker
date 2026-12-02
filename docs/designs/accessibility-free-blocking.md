# Accessibility-Free Blocking Architecture & Design Spec

**Change:** `remove-accessibility-permission`  
**Status:** Reviewed (`/b-plan-review` R1–R22 resolved; ready for verification pass)  
**Workspace:** `c:\Users\harshal.bhoyar\Project\FocuseLocker`  
**Target SDKs:** `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35`

> **Acronyms & Terms:** **BAL** = Background Activity Launch; **FGS** = Foreground Service; **VIP** = Virtual IP (SafeSearch host target); **RR** = DNS Resource Record; **`0xC00C`** = 2-byte DNS name compression pointer to offset 12 (the Question `QNAME`); **QPS** = Queries Per Second; **SNI** = Server Name Indication; **OEM** = Original Equipment Manufacturer; **`NODATA`** = DNS `RCODE=0` (`NOERROR`) with `ANCOUNT=0`; **`SERVFAIL`** = DNS `RCODE=2`.

---

## 1. Problem & Goal

Enabling `FocusAccessibilityService` (`BIND_ACCESSIBILITY_SERVICE`) causes Indian banking and Unified Payments Interface (UPI) apps (GPay, PhonePe, Paytm, bank apps) to freeze or refuse transactions because they flag active Accessibility services as overlay/screen-reader fraud risks, and Google Play policy restricts non-assistive Accessibility usage.

**Goal:** Remove `FocusAccessibilityService` and `BIND_ACCESSIBILITY_SERVICE` completely while retaining core app lock, Settings anti-tamper, DNS blocking, keyword blocking, and search safety using `PACKAGE_USAGE_STATS` (`UsageStatsManager`), `FocusVpnService` + `VpnPacketLoop`, SafeSearch DNS rewrites, non-VPN Private DNS detection, and `PermissionWatchdogService`.

---

## 2. Locked Product Decisions (`grill-me`)

1. **Browser Content Blocking (Option B — DNS + Bounded Signals):**
   - Keep DNS-only TUN interface in `FocusVpnService` (`10.0.0.3/32`, `fd00:1:fd00:1:fd00:1:fd00:2/128`).
   - Add **label-aware `NormalizedMatcher`** hostname keyword matching inside `FocusVpnService`.
   - Observe `CategoryKey.AUTO_BLOCKED` live in `FocusVpnService` (in a dedicated Flow separated from the curated `58k–83k` domain set).
   - Run **foreground-browser-gated** asynchronous `SmartScanUseCase` on DoH-forwarded `QTYPE = 1 (A)` or `28 (AAAA)` DNS queries only when `SessionEnforcementStateStore.isBrowserForeground()` is `true` and display `PowerManager.isInteractive` is `true` (`VpnPacketLoop.forwardDnsViaDoH` handles DNS resolution; `SmartScanUseCase` fetches page signals via `PageSignalFetcher`). `FocusVpnService` never used `DoHQueryUseCase`.
   - **Accepted Trade-off:** URL paths (`/r/gambling`) and search-query params (`?q=keyword`) inside Chrome/Firefox/Brave cannot be read without Accessibility or TLS interception. SafeSearch DNS rewrites partially compensate on major search engines.
2. **Settings Anti-Tamper (Option A — Guard `GUARDED_SETTINGS_PACKAGES`):**
   - Enforce `GUARDED_SETTINGS_PACKAGES` (`BlockedAppExclusions.SETTINGS_PACKAGES - setOf("com.android.systemui", "com.android.phone", "android")`) during active lock outside an active repair-grace window (`REPAIR_GRACE_CEILING_MS = 90_000L` ms).
   - Keep `com.android.systemui` (Quick Settings), `com.android.phone` (Dialer), `android` (System/Chooser), `"com.android.permissioncontroller"`, `"com.google.android.permissioncontroller"`, `"com.android.vpndialogs"` (during repair grace), FocusLocker (`context.packageName`), and active default launcher unblocked.
   - `ActiveSessionScreen` Battery and Private DNS remediation actions delegate through `ActiveSessionViewModel` callbacks (never inline logic in `@Composable`) to grant repair grace synchronously before opening Settings.
3. **SafeSearch & Private DNS (Option A — SafeSearch VIP Rewrite + Active Private DNS Warning):**
   - Enforce SafeSearch VIP rewrites inside `VpnPacketLoop` during active sessions on exact Google (`google.<ccTLD>`), Bing, and DuckDuckGo search hosts only.
   - Continuously monitor underlying physical non-VPN `LinkProperties.isPrivateDnsActive` (`Build.VERSION.SDK_INT >= Build.VERSION_CODES.P`, Android 9+) inside `FocusVpnService` via `ConnectivityManager.registerNetworkCallback` with `NetworkRequest` requiring `NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_NOT_VPN`, propagating reactively through `SessionEnforcementStateStore` to `ActiveSessionViewModel`/`ActiveSessionScreen`.
4. **Device Owner Mode (Option A — Explicitly Excluded):**
   - No ADB Device Owner provisioning (`setPackagesSuspended`, `setUninstallBlocked`); keep standard `FocusDeviceAdminReceiver`.

---

## 3. Interface Synthesis (`design-an-interface` + `/ponytail ultra` + Review Hardening)

Three module shapes were compared under `/ponytail ultra` (zero unrequested single-implementation interfaces, deletion over addition, pure-JVM unit testability without Android/Robolectric):

| Aspect | Variant 1 (Monolithic Service Edits) | Variant 2 (Full Clean-Arch Interfaces) | Chosen Synthesis (`/ponytail ultra` + Pure Evaluators) |
|---|---|---|---|
| **New Interfaces** | 0 | 4 (`ForegroundAppMonitor`, `ForegroundPolicyEvaluator`, `DnsHook`, `PrivateDnsMonitor`) | **0 new single-impl interfaces** — reuse `SessionEnforcementStateStore` (default interface methods & in-memory `@Volatile` flags), `BlockedAppExclusions`, `PermissionChecker`, `BlockingServiceEntryPoint`, and lambdas |
| **Pure Logic Seams** | None (coupled to `UsageEvents`) | Full `domain/` wrappers | **2 pure Kotlin helpers** (`domain/`, 0 `android.*`, `com.focuslock.data.*`, or `Timber` imports): `ForegroundPolicyEvaluator` + `DnsPolicyEvaluator` |
| **UsageStats Polling** | Scalar `var lastPkg` in Watchdog | Separate 6th `ForegroundTrackerService` | `PermissionWatchdogService` owns the single `500L` ms screen-gated poll loop maintaining `resumedPackages` (`<= 1000L` ms detection ceiling) |
| **Worker Consolidation** | Keep `AccessibilityHealthWorker` | Wrap health checks behind interface | **Delete** `AccessibilityHealthWorker`; fold 4-permission check into `SessionTimerWorker.doWork()` (`!allCriticalOk && isOverlayGranted && !isRepairGraceOrUi` -> overlay; `!allCriticalOk && !isOverlayGranted` -> critical notification) |

### Architecture Flow (After Accessibility Removal)

```
Screen ON / Boot / Session Start
   │
   ▼
PermissionWatchdogService (Single poll loop: WATCHDOG_POLL_INTERVAL_MS = 500L ms)
   ├─ PowerManager.isInteractive seed + ACTION_SCREEN_ON / ACTION_SCREEN_OFF (RECEIVER_NOT_EXPORTED)
   │    └─ Screen OFF / !isInteractive: setBrowserForeground(false) & suspend loop
   ├─ UsageStatsManager.queryEvents() -> resumedPackages set
   │    ├─ Wake/start backfill: 60_000L ms (+ single-shot queryUsageStats maxByOrNull fallback gated by lastTimeUsed > launcherLastTimeUsed, permitting pre-session timestamps)
   │    └─ Steady window: max(lastEventTs - 1_000L, now - 5_000L) with (lastProcessedTs, countProcessedAtTs) dedup cursor & clock-jump clamp
   ├─ PermissionChecker every tick: isUsageAccessGranted, Overlay, DeviceAdmin, Vpn
   └─ ForegroundPolicyEvaluator (pure domain helper, 0 android.*/data.*/Timber imports):
        ├─ !allCriticalOk && Overlay granted && !(isRepairGraceActive || isRepairUiForeground) -> PermissionEnforcementService
        ├─ !allCriticalOk && !Overlay granted -> Critical notification -> PermissionRepairActivity
        ├─ Active session && resumed in (blockedPackages OR GUARDED_SETTINGS_PACKAGES outside grace) -> BlockingOverlayService (BAL-safe Home dispatch)
        └─ Updates SessionEnforcementStateStore.setBrowserForeground(any resumed in SUPPORTED_BROWSERS)

FocusVpnService + VpnPacketLoop (DNS-only TUN, foregroundServiceType="specialUse")
   ├─ ConnectivityManager.registerNetworkCallback(NET_CAPABILITY_INTERNET + NET_CAPABILITY_NOT_VPN, API 28+)
   │    └─ Updates SessionEnforcementStateStore.setPrivateDnsActive(Boolean) -> reactive StateFlow -> ActiveSessionViewModel
   ├─ Observes GetActiveKeywordsUseCase -> rebuilds KeywordScanner & pre-normalized label matchers
   ├─ Separated Sets: curatedBlockedDomains (per session) + autoBlockedDomainsFlow (AUTO_BLOCKED only)
   └─ Packet path (VpnPacketLoop + DnsPolicyEvaluator):
        ├─ 1. Domain/Parent in curated or AUTO_BLOCKED -> synthetic NXDOMAIN (DNS-only, no overlay on subresources)
        ├─ 2. Hostname label/full NormalizedMatcher hit -> synthetic NXDOMAIN (+ BlockingOverlayService iff QTYPE A/AAAA & browser foreground & interactive)
        ├─ 3. SafeSearch host (exact Google/Bing/DDG search hosts) -> VIP lookup + CNAME unwrap + synthetic answer
        │     (original Question preserved, 0xC00C answer, QTYPE 64/65 NODATA, AAAA empty VIP -> NODATA, VIP fail -> SERVFAIL, TTL <= 60s)
        └─ 4. Allowed query -> protected NextDNS DoH (forwardDnsViaDoH, DnsTtlParser.withCappedAnswerTtls <= 60s before TUN write)
             └─ Iff (QTYPE in {1, 28} && DoH forwarded && isBrowserForeground() && isInteractive && activeKeywords.isNotEmpty()
                     && KeywordScanner.isReady() && !isSearchEngine && !nextDnsHost && Semaphore(2).tryAcquire()):
                  └─ Async SmartScanUseCase (deduped in-flight, persistCleanCache=false -> SimpleLruCache(512) 15m TTL, protected BootstrapDns PageSignalFetcher)
                       └─ Blocked -> persist PERMANENT AUTO_BLOCKED + re-verify isBrowserForeground() && isInteractive -> BlockingOverlayService
```

---

## 4. Critical Engineering Mitigations (`R1`–`R22` Resolved)

### 4.1 Manifest, PermissionChecker & Resource Cleanup (`R16`, `R20`)
- **`AndroidManifest.xml`:**
  - Declare `<uses-permission android:name="android.permission.PACKAGE_USAGE_STATS" tools:ignore="ProtectedPermissions" />`.
  - Declare `<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />`.
  - Remove `<service android:name=".service.accessibility.FocusAccessibilityService" ...>` and `BIND_ACCESSIBILITY_SERVICE`.
  - Keep `FocusVpnService` `android:foregroundServiceType="specialUse"` with `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` (`"Local VPN for domain blocking and DNS filtering"`).
  - Delete `app/src/main/res/xml/accessibility_service_config.xml`.
- **`PermissionChecker.kt` (`OPSTR_GET_USAGE_STATS` API 26–35):**
  - Replace `isAccessibilityServiceEnabled` with `isUsageAccessGranted(context)` using `AppOpsManager.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, ...)` on API 29+ (`Build.VERSION_CODES.Q`) and deprecated `checkOpNoThrow` on API 26–28.
  - Return `true` **only** when `mode == AppOpsManager.MODE_ALLOWED` OR (`mode == AppOpsManager.MODE_DEFAULT && ContextCompat.checkSelfPermission(context, Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED`). Never return `true` for ungranted `MODE_DEFAULT`.
  - Add `openUsageAccessSettings(context)` (wrapping `Settings.ACTION_USAGE_ACCESS_SETTINGS` + `package:` URI in `try/catch (ActivityNotFoundException)` with no-URI fallback; note no `openAccessibilitySettings` previously existed in `PermissionChecker`).
  - Add `isPrivateDnsActive(context)` (API 28+: selects physical non-VPN network having `NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_NOT_VPN` via `ConnectivityManager` rather than `cm.activeNetwork` which returns `TRANSPORT_VPN`, inspecting `LinkProperties.isPrivateDnsActive`) and `openPrivateDnsSettings(context)` (launching `Settings.ACTION_WIRELESS_SETTINGS` wrapped in `try/catch` falling back to `Settings.ACTION_SETTINGS`, because Android SDK 26–35 exposes no `ACTION_PRIVATE_DNS_SETTINGS`).

### 4.2 UsageStats Loop, Exclusions, Repair Grace & Overlay Fixes (`R1`–`R8`, `R15`, `R18`)
- **`BlockedAppExclusions.kt` (`R2`, `R7`):**
  - Keep existing `SETTINGS_PACKAGES` unchanged so `PackageManagerInstalledAppsProvider` (`GetLaunchableAppsUseCase`) continues excluding dialer/systemui/settings in app pickers.
  - Relocate `SUPPORTED_BROWSERS` (10 browser packages previously `private val` in `FocusAccessibilityService.kt`) into `BlockedAppExclusions.kt` before deleting `FocusAccessibilityService`.
  - Expose `GUARDED_SETTINGS_PACKAGES = SETTINGS_PACKAGES - setOf("com.android.systemui", "com.android.phone", "android")`.
  - Explicitly exclude `"com.android.permissioncontroller"`, `"com.google.android.permissioncontroller"`, `"com.android.vpndialogs"` (when repair grace active), `context.packageName`, and `resolveLauncherPackage()` inside `ForegroundPolicyEvaluator` (never claiming `permissioncontroller` was subtracted from `SETTINGS_PACKAGES`).
- **`UsageEvents` & `resumedPackages` State Machine (`R5`, `R6`):**
  - Lock poll tick to **`WATCHDOG_POLL_INTERVAL_MS = 500L`** (`<= 1000L` ms detection ceiling) and overlay relaunch cooldown to **`OVERLAY_COOLDOWN_MS = 1500L`**.
  - Support API 26–35 event types:
    - `1` (`ACTIVITY_RESUMED` API 29+ / `MOVE_TO_FOREGROUND` API 26–28) -> record the activity (when `className` is available) and `resumedPackages.add(pkg)`
    - `2` (`ACTIVITY_PAUSED` API 29+ / `MOVE_TO_BACKGROUND` API 26–28) -> on API 26–28 (`pausedMeansBackground = true`), remove that activity and drop `pkg` only when no other activity of `pkg` remains resumed (falling back to `resumedPackages.remove(pkg)` when activity identity is unavailable); on API 29+ (`pausedMeansBackground = false`), mark the activity paused while retaining it and `pkg` in `resumedPackages` until `ACTIVITY_STOPPED` (supporting split-screen / multi-window enforcement)
    - `23` (`ACTIVITY_STOPPED` API 29+) -> remove that activity from the resumed-activity map, then drop `pkg` from `resumedPackages` only when no other activity of `pkg` remains resumed (package-level removal when the event carries no activity identity)
    - `17` (`KEYGUARD_SHOWN` API 28+) -> `resumedPackages.clear()` and clear the resumed-activity map
  - On start / `ACTION_SCREEN_ON`, query backfill window `[now - 60_000L, now]` (`WAKE_BACKFILL_MS = 60_000L`). In steady state, query from the cursor (`lastEventTs - 1_000L`) so resume events missed during a short poll stall are replayed; if the gap exceeds `WAKE_BACKFILL_MS`, invalidate and rebuild foreground state instead of retaining the old set; if wall-clock moves backwards (`now < lastEventTs`), reset cursor to `now - 5_000L`, clear dedup watermark, and rebuild. Deduplicate events across the 1s overlap window using `(lastProcessedTs, countProcessedAtTs)` so paused apps are never resurrected by replay.
  - If `resumedPackages` is empty after start/`ACTION_SCREEN_ON` backfill while `isInteractive == true`, run a single-shot `UsageStatsManager.queryUsageStats(INTERVAL_DAILY, now - 3_600_000L, now)` fallback passing `launcherPkg`: select the most recent non-launcher package even when `stats.lastTimeUsed` predates `sessionStartedAtMs` (an app already foreground at activation keeps its pre-session timestamp), and track it as a single-shot fallback candidate cleared immediately after enforcement dispatch or on the next poll tick if no resume event arrives (preventing stale Home loops).
  - On `ACTION_SCREEN_OFF` (registered via `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`, seeded from `PowerManager.isInteractive`), set `sessionEnforcementStateStore.setBrowserForeground(false)` immediately and suspend polling until `ACTION_SCREEN_ON`.
- **Repair Grace, `PermissionEnforcementService`, & `BlockingOverlayService` (`R1`, `R3`, `R4`, `R18`, `P2-3`):**
  - Store `@Volatile` in-memory `repairGraceUntilMs: Long`, `repairUiForeground: Boolean`, `browserForeground: Boolean`, and `privateDnsActive` + `MutableStateFlow<Boolean>` inside `PreferencesSessionEnforcementStateStore` (avoiding `EncryptedSharedPreferences` AES disk I/O in hot loops). Add default interface methods on `SessionEnforcementStateStore` AND update its 3 test fakes.
  - Lock **`REPAIR_GRACE_CEILING_MS = 90_000L`** in `ForegroundPolicyEvaluator`. Any repair button (`ActiveSessionViewModel.grantRepairGrace()`, `PermissionRepairActivity` `"Restore ..."` buttons, `PermissionEnforcementService` `"Repair Permissions"` transition) sets grace **synchronously before `startActivity(...)`**, never inline inside `@Composable` bodies.
  - While `isRepairGraceActive(now, repairGraceUntilMs) || isRepairUiForeground()` is `true`, `PermissionWatchdogService` suppresses `GUARDED_SETTINGS_PACKAGES` blocking AND suppresses launching/re-showing `PermissionEnforcementService`.
  - Grace snaps closed (`clearRepairGrace()`) immediately when `resumedPackages` contains ANY package outside `SETTINGS_PACKAGES`, `"com.android.vpndialogs"`, `"com.android.permissioncontroller"`, `"com.google.android.permissioncontroller"`, `context.packageName`, and `resolveLauncherPackage()`.
  - `PermissionRepairActivity.onResume()` sets `setRepairUiForeground(true)` and clears any short launch-transition grace (`clearRepairGrace()`) — calling `setRepairUiForeground(false); clearRepairGrace(); finish()` ONLY once all 4 critical permissions (`isUsageAccessGranted && isOverlayGranted && isDeviceAdminEnabled && isVpnPermissionGranted`) pass (resolving `SessionEnforcementStateStore` via `runCatching { EntryPointAccessors.fromApplication(...) }` so non-Hilt Robolectric `PermissionRepairActivityTest` remains safe). `onPause()` sets `setRepairUiForeground(false)`. Thus returning between fixing multiple permissions keeps `PermissionRepairActivity` protected from `PermissionEnforcementService` overwrite, tapping a `"Restore ..."` button grants `90_000L` ms Settings grace, and pressing Home out of `PermissionRepairActivity` without tapping Restore drops `repairUiForeground` immediately (`0L` grace) so Watchdog re-locks within `500L` ms even when `PACKAGE_USAGE_STATS` is revoked. If Usage Access is revoked inside Settings, fallback ceiling expires after `90_000L` ms and re-engages `PermissionEnforcementService` (if Overlay granted) or critical notification (if `!Overlay granted`).
  - Fix `BlockingOverlayService` and `PermissionEnforcementService` `KEYCODE_BACK` handlers to launch `ACTION_MAIN`/`CATEGORY_HOME` **and** dismiss (`hideOverlay(); stopSelf()`, avoiding stranded overlays, honoring `1500L` ms Watchdog cooldown while Home settles). Dispatch `ACTION_MAIN`/`CATEGORY_HOME` inside `BlockingOverlayService` post-`addView` (BAL-safe).
  - Update `PermissionEnforcementService` + `PermissionEnforcementScreen` to verify all 4 critical permissions (`UsageAccess && Overlay && DeviceAdmin && Vpn`), show `"Repair Permissions"` opening `PermissionRepairActivity` inside repair grace (+ optional OEM Autostart button).
  - Mandate **`PermissionRepairActivity`** directly for `"permissions_repair"` across `BlockingOverlayService`, `PermissionWatchdogService`, `SessionTimerWorker`, `MainActivity.onCreate` (`when (navigateTo)`), and `MainActivity.onNewIntent` (re-routing live intents to `PermissionRepairActivity.createIntent(this)` rather than `Screen.PermissionSetup.route` which permits Continue bypass). Fix `PermissionRepairActivity.kt:38` `ACTION_MANAGE_OVERLAY_PERMISSION` with `Uri.parse("package:$packageName")`.
- **Android 15 FGS Boot & Worker Consolidation (`R15`, `R16`, `R18`):**
  - Wrap `PermissionWatchdogService.start()`, `SessionRuntimeController.startRuntime()`, `BootReceiver`, `ScheduleCheckWorker`, and `SessionTimerWorker` (`suspend setForeground(...)` / `PermissionEnforcementService.start()`) calls in exception-safe guards: rethrow `CancellationException` inside `suspend` callers (`SessionTimerWorker.doWork()`, `ScheduleCheckWorker`), guard explicit `ForegroundServiceStartNotAllowedException` checks with `Build.VERSION.SDK_INT >= Build.VERSION_CODES.S` (`minSdk = 26` safe), and on FGS rejection post critical notification (`"critical_failure_channel"` -> `PermissionRepairActivity`) while keeping scheduled `WorkScheduler` timers intact.
  - Delete `AccessibilityHealthWorker.kt` (+ `AccessibilityHealthWorkerTest.kt`), remove `ACCESSIBILITY_HEALTH_WORK_NAME` & `healthWorkRequest` enqueue from `WorkScheduler.kt` (still cancelling `"accessibility_health_worker"` in `cancelSessionTimers()`), and fold the 4-permission check into `SessionTimerWorker.doWork()`: `if (!allCriticalOk && isOverlayGranted && !isRepairGraceOrUi)` -> `PermissionEnforcementService.start` (under FGS guard with critical-alert fallback); `else if (!allCriticalOk && !isOverlayGranted)` -> critical repair notification targeting `PermissionRepairActivity`; when `allCriticalOk`, no alert/enforcement.

### 4.3 VPN Keywords, TUN-Safe `SmartScan`, SafeSearch & Private DNS (`R8`–`R14`, `R19`)
- **Label-Aware Pre-Normalized Keywords (`R19`):**
  - Pure `DnsPolicyEvaluator.kt` pre-normalizes active keywords once when `GetActiveKeywordsUseCase` emits and pre-compiles `<= 4`-char `\b` regexes.
  - `NormalizedMatcher.matchesHostLabels` checks `<= 4`-char keywords per dot-separated DNS label (with `\b` boundary matching so `"bet"` matches `play.bet.com` and `bet.com` across `.`, without false-positives on `alphabet.com`), and skips full-domain substring concatenation for `<= 4`-char keywords while matching `>= 5`-char keywords on both full normalized host and individual labels.
- **Protecting Curated `blocked_domains` Rows & Eliminating `58k–83k` Room Thrashing (`R11`):**
  - Keep Room `blocked_domains` schema intact (`domain` unique index, `category_key`, `is_auto_blocked`, `block_status = "PERMANENT" | "TEMPORARY" | "CLEAN_CACHE"`, `expires_at`).
  - Fix `BlockingRepository.addAutoBlockedDomain()` via a `minSdk = 26` (SQLite 3.18+) compatible `@Transaction` helper in `BlockedDomainDao`: look up existing row without `expires_at` filtering, `insertDomain(OnConflictStrategy.IGNORE)` if absent, or `@Update` only when `existing.isAutoBlocked == true` (never `OnConflictStrategy.REPLACE` which deletes curated category rows, never blind `IGNORE` which drops expired `CLEAN_CACHE` -> `PERMANENT` upgrades, and never SQLite 3.24+ `ON CONFLICT DO UPDATE` which crashes on API 26–29).
  - Add `persistCleanCache: Boolean = true` to `SmartScanUseCase.invoke(...)`; `FocusVpnService` passes `persistCleanCache = false` so clean VPN scans cache in `SmartScanUseCase`'s `SimpleLruCache(512)` (15m `CACHE_TTL_MS`) without invalidating Room `blocked_domains` Flows.
  - Collect `CategoryKey.AUTO_BLOCKED` in `FocusVpnService` in its own Flow (`autoBlockedDomains`), separated from `curatedBlockedDomains`.
- **TUN-Safe Foreground-Browser-Gated `SmartScanUseCase` (`R8`, `R10`, `R12`):**
  - Remove `DoHQueryUseCase` / `checkUrlForBlockedContentUseCase()` from `BlockingServiceEntryPoint` and expose `sessionEnforcementStateStore()` and `pageSignalFetcher()` (`PageSignalFetcherImpl` singleton).
  - Remove pre-`OkHttpClient` `InetAddress.getByName(url.host)` loopback at `PageSignalFetcherImpl.kt:47` (which looped back into TUN `10.0.0.3`): add `@Volatile var activeVpnService: VpnService? = null` on `@Singleton PageSignalFetcherImpl` (set in `FocusVpnService.onCreate`, cleared in `onDestroy`), short-circuit numeric IPv4/IPv6 literals before DNS lookup (so `"http://127.0.0.1/private"` never hits UDP DNS timeouts), ignore blank entries when parsing `BOOTSTRAP_FALLBACK_SERVERS` in `BootstrapDns`, use `BootstrapDns(activeVpnService).lookup(url.host)` + `ProtectedSocketFactory(activeVpnService)` while `activeVpnService != null`, and fall back to `InetAddress.getAllByName(url.host)` when `activeVpnService == null` (keeping unit tests and `isPrivateHost(addr)` SSRF checks intact).
  - Gate `SmartScanUseCase` on:
    1. `QTYPE in {1 (A), 28 (AAAA)}` DoH-forwarded misses (excluding `QTYPE 65/PTR/TXT`, SafeSearch hosts, `nextDnsHost`, `FALLBACK_DNS_ENDPOINT`, and already blocked domains).
    2. `SessionEnforcementStateStore.isBrowserForeground() && isInteractive && activeKeywords.isNotEmpty() && KeywordScanner.isReady()`.
    3. `KeywordScanner` readiness guard (`automatonRef.get() != null`): `FocusVpnService` skips scheduling while `!KeywordScanner.isReady()`; inside `SmartScanUseCase.invoke`, if `!keywordScanner.isReady()` and `activeKeywords.isNotEmpty()`, synchronously call `keywordScanner.rebuild(activeKeywords)` right before scanning (avoiding startup 15m false `Clean` caching while preserving existing `FetchFailed("timeout" / "db_error" / "fetch_incomplete")` behavior in `SmartScanIntegrationTest`).
    4. In-flight dedup (`ConcurrentHashMap.newKeySet()`) + non-blocking `Semaphore(2).tryAcquire()` (drops excess subresource bursts immediately).
    5. Expand `SEARCH_ENGINE_DOMAINS` in `SmartScanUseCase` / `DnsPolicyEvaluator` to skip SafeSearch-covered Google ccTLDs (`google.<ccTLD>`, `google.co.<ccTLD>`, `bing.com`, `duckduckgo.com`).
    6. On positive match: persist `PERMANENT` `AUTO_BLOCKED`, update `autoBlockedDomains`, and **re-verify `isBrowserForeground() && isInteractive`** right before launching `BlockingOverlayService` (`EXTRA_MATCHED_TERM`, `EXTRA_BLOCK_REASON = "KEYWORD_MATCH"`, `EXTRA_TIME_REMAINING`).
- **SafeSearch Synthetic DNS & Capped Wire TTL (`R13`, `R14`):**
  - `DnsPolicyEvaluator.safeSearchTarget(host)` matches **only**:
    - `^(www\.|images\.)?google\.(com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})$` -> `"forcesafesearch.google.com"`
    - `^(www\.)?bing\.com$` -> `"strict.bing.com"`
    - `^(www\.)?duckduckgo\.com$` -> `"safe.duckduckgo.com"`
    - `mail.google.com`, `accounts.google.com`, `play.google.com` return `null` and forward without SafeSearch VIP rewrite.
  - SafeSearch is active whenever `FocusVpnService` is enforcing a session (`safeSearchActive = true`), appended to `VpnPacketLoop.cacheKey(...)` as `domain|qtype|<queryFingerprint>|safeSearch=$safeSearchActive` (preserving `harden-blocking-and-arming`'s query-fingerprint isolation!).
  - When `safeSearchTarget(domain)` matches inside `VpnPacketLoop`:
    - `QTYPE = 65 (HTTPS)` or `64 (SVCB)` -> immediately reply `NOERROR` `NODATA` (`RCODE=0`, `ANCOUNT=0`).
    - `QTYPE = 1 (A)` or `28 (AAAA)` -> resolve VIP over DoH, follow any CNAME chain in VIP answers to extract matching terminal `A`/`AAAA` RRs, synthesize reply keeping client's original Question wire bytes (`QDCOUNT=1`) and appending terminal RRs under `0xC00C` with TTL `<= 60s`. If `AAAA` yields 0 matching `AAAA` RRs -> return `NOERROR` `NODATA` (allowing IPv4 fallback). If VIP DoH fails -> return `SERVFAIL` (`RCODE=2`).
    - Other QTYPEs -> forward normally without SafeSearch VIP rewrite.
  - Lower `VpnPacketLoop.MAX_CACHE_TTL_SECONDS` from `300L` -> `60L` AND apply `DnsTtlParser.withCappedAnswerTtls(responseData, 0, responseData.size, MAX_CACHE_TTL_SECONDS)` before `buildTunDnsResponse(...)` in `forwardDnsViaDoH`.

---

## 5. Complete Impacted File Inventory (`R15`, `R17`)

### Delete
- `app/src/main/java/com/focuslock/service/accessibility/{FocusAccessibilityService,BrowserEventHandler,SettingsGuardHandler,SmartScanOrchestrator}.kt`
- `app/src/main/res/xml/accessibility_service_config.xml`
- `app/src/main/java/com/focuslock/domain/usecase/CheckUrlForBlockedContentUseCase.kt`
- `app/src/main/java/com/focuslock/data/worker/AccessibilityHealthWorker.kt`
- Obsolete Accessibility tests: `FocusAccessibilityServiceTest.kt`, `PackageGuardHomeTest.kt`, `BrowserEventSingleFlightTest.kt`, `PackageFilterTest.kt`, `SettingsGuardIntegrationTest.kt`, `AccessibilityHealthWorkerTest.kt`, `CheckUrlForBlockedContentUseCaseTest.kt`, `PermissionCheckerFallbackTest.kt`.

### Add
- `app/src/main/java/com/focuslock/domain/watchdog/ForegroundPolicyEvaluator.kt` (0 `android.*/data.*/Timber` imports)
- `app/src/main/java/com/focuslock/domain/vpn/DnsPolicyEvaluator.kt` (0 `android.*/data.*/Timber` imports)
- New unit tests: `ForegroundPolicyEvaluatorTest.kt`, `DnsPolicyEvaluatorTest.kt`, `PermissionCheckerUsageStatsTest.kt`, `VpnPacketLoopSafeSearchTest.kt`.

### Modify (Main Source & Resources)
- `app/src/main/AndroidManifest.xml`, `app/src/main/res/values/strings.xml`
- `app/src/main/java/com/focuslock/util/PermissionChecker.kt`
- `app/src/main/java/com/focuslock/domain/permission/AppPermissionStatus.kt`, `data/permission/AndroidAppPermissionStatusProvider.kt`
- `app/src/main/java/com/focuslock/domain/session/{SessionProtectionStatusProvider,SessionEnforcementStateStore}.kt`, `data/session/{AndroidSessionProtectionStatusProvider,PreferencesSessionEnforcementStateStore,SessionRuntimeController}.kt`
- `app/src/main/java/com/focuslock/domain/apps/BlockedAppExclusions.kt`, `data/apps/PackageManagerInstalledAppsProvider.kt` (verified exclusion intact)
- `app/src/main/java/com/focuslock/data/local/entity/AppSettingEntity.kt`, `data/repository/AppSettingsRepository.kt`
- `app/src/main/java/com/focuslock/service/watchdog/PermissionWatchdogService.kt`
- `app/src/main/java/com/focuslock/service/overlay/{BlockingOverlayService,PermissionEnforcementService}.kt`, `ui/overlay/{PermissionEnforcementScreen,PermissionRepairActivity}.kt`
- `app/src/main/java/com/focuslock/data/worker/WorkScheduler.kt`, `worker/{SessionTimerWorker,ScheduleCheckWorker}.kt`, `receiver/BootReceiver.kt`
- `app/src/main/java/com/focuslock/service/vpn/{FocusVpnService,VpnPacketLoop,BootstrapDns}.kt`, `di/BlockingServiceEntryPoint.kt`
- `app/src/main/java/com/focuslock/domain/usecase/{NormalizedMatcher,KeywordScanner,SmartScanUseCase}.kt`
- `app/src/main/java/com/focuslock/data/local/dao/BlockedDomainDao.kt`, `data/repository/{BlockingRepository,PageSignalFetcherImpl}.kt`
- `app/src/main/java/com/focuslock/MainActivity.kt`, `ui/onboarding/{OnboardingViewModel,OnboardingScreen,PermissionSetupViewModel,PermissionSetupScreen}.kt`, `ui/session/{ActiveSessionViewModel,ActiveSessionScreen}.kt`

### Modify (Existing Unit Tests & `androidTest`)
- `app/src/test/java/com/focuslock/data/repository/{AppSettingsRepositoryTest,BlockingRepositoryTest,PageSignalFetcherImplTest}.kt`
- `app/src/test/java/com/focuslock/data/worker/{WorkSchedulerTest,WorkerFlexTest}.kt`
- `app/src/test/java/com/focuslock/domain/usecase/{NormalizedMatcherTest,SmartScanUseCaseTest,SmartScanIntegrationTest}.kt`
- `app/src/test/java/com/focuslock/service/vpn/{FocusVpnServiceTest,VpnPacketLoopCacheTest,BootstrapDnsTest}.kt`
- `app/src/test/java/com/focuslock/service/watchdog/PermissionWatchdogServiceTest.kt`
- `app/src/test/java/com/focuslock/service/overlay/PermissionEnforcementServiceTest.kt`
- `app/src/test/java/com/focuslock/ui/overlay/PermissionRepairActivityTest.kt`
- `app/src/test/java/com/focuslock/service/admin/FocusDeviceAdminReceiverInstrumentedTest.kt`
- `app/src/test/java/com/focuslock/data/session/SessionRuntimeControllerInstrumentedTest.kt`
- `app/src/test/java/com/focuslock/receiver/{BootReceiverTest,ScheduleBootRearmTest}.kt`
- `app/src/test/java/com/focuslock/worker/ScheduleCheckWorkerTest.kt`
- `app/src/test/java/com/focuslock/integration/{BootSecurityIntegrationTest,PermissionIntegrationTest,PermissionNavigationIntegrationTest,WatchdogIntegrationTest}.kt`
- `app/src/test/java/com/focuslock/ui/onboarding/{PermissionSetupViewModelTest,OnboardingViewModelTest,OnboardingProbeRetryTest}.kt`
- `app/src/test/java/com/focuslock/ui/session/ActiveSessionViewModelTest.kt`
- `app/src/androidTest/java/com/focuslock/util/PermissionCheckerTest.kt`, `app/src/androidTest/java/com/focuslock/schedule/ScheduleJourneyTest.kt`

---

## 6. Feature Parity & Accepted Trade-Offs Matrix

| Capability | With Accessibility (Before) | Accessibility-Free Design (After) | Honesty / Trade-Off |
|---|---|---|---|
| **UPI / Banking App Compatibility** | Banking apps freeze / lock out | Full compatibility (zero `BIND_ACCESSIBILITY_SERVICE`) | **Solved** |
| **Blocked App Launch Interception** | Window event | `500L` ms poll tick (`<= 1000L` ms detection ceiling) via `resumedPackages` + `BlockingOverlayService` | Multi-window supported; Work Profile / Android 15 Private Space blind |
| **Settings Tampering Protection** | Node-text scan on sensitive screens | Coarse `GUARDED_SETTINGS_PACKAGES` block outside `90_000L` ms repair grace (`systemui`, `phone`, `android`, `permissioncontroller` excluded) | Blocks benign Settings sub-screens outside grace; Quick Settings stays accessible |
| **Domain Category Blocking** | `FocusVpnService` + NextDNS DoH | Unchanged (`FocusVpnService` + NextDNS DoH + separated `AUTO_BLOCKED`) | Fixes curated-row `REPLACE` corruption & `AUTO_BLOCKED` Flow gap |
| **Hostname Keyword Blocking** | `BrowserEventHandler` (domain + path) | Label-aware `NormalizedMatcher` in `FocusVpnService` | Catches domain/label keywords; **URL paths & `?q=` invisible** |
| **Search-Query Filtering** | URL keyword match on `?q=` | SafeSearch VIP DNS rewrite on exact Google, Bing, DuckDuckGo search hosts (`TTL <= 60s`) | Bypassable only via built-in browser DoH or active OS Private DNS |
| **Dynamic Page Content (`SmartScan`)** | Triggered on URL change | Triggered on DoH-forwarded `A`/`AAAA` queries while `isBrowserForeground() && isInteractive` (`Semaphore(2).tryAcquire()`) | Inspects root domain HTML; skips specific `/path`; re-verifies foreground before overlay |
| **Private DNS (`dns.google`) Bypass** | No detection | Continuous API 28+ non-VPN `LinkProperties.isPrivateDnsActive` detection -> reactive banner + Settings shortcut in `ActiveSessionScreen` | Passive warning until user turns Private DNS off (Settings guarded outside repair grace) |
