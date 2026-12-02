# Design

## Context

`FocusAccessibilityService` (`app/src/main/java/com/focuslock/service/accessibility/FocusAccessibilityService.kt`) currently couples Accessibility across startup, boot recovery, `ScheduleCheckWorker`, `SessionTimerWorker`, `PermissionEnforcementService`, `PermissionRepairActivity`, `PermissionWatchdogService`, `BrowserEventHandler`, `SettingsGuardHandler`, `SmartScanOrchestrator`, and `CheckUrlForBlockedContentUseCase`. Interface comparison (`design-an-interface`), review resolution (`R1`–`R22` in `REVIEW.md`), and the complete impacted file inventory live in `docs/designs/accessibility-free-blocking.md`.

## Goals / Non-Goals

**Goals:**
1. Zero Accessibility declarations, permissions, classes, XML configs, strings, or setting keys (`G1`, `G6`).
2. Strict `PACKAGE_USAGE_STATS` (`OPSTR_GET_USAGE_STATS`, API 26–35) and non-VPN `LinkProperties.isPrivateDnsActive` (API 28+) detection (`G2`, `G5`).
3. Screen-gated `500L` ms `UsageStatsManager.queryEvents()` (`resumedPackages`) enforcement (`<= 1000L` ms ceiling) for blocked apps and `GUARDED_SETTINGS_PACKAGES` outside a `90_000L` ms repair grace (`G3`).
4. Label-aware DNS hostname keyword blocking, safe `AUTO_BLOCKED` persistence, bounded `SmartScanUseCase` (protected `BootstrapDns` in `PageSignalFetcherImpl`), `<= 60s` SafeSearch Virtual IP (VIP) synthesis (`QTYPE=64/65` & `AAAA` empty `NODATA`, `SERVFAIL` fallback, `queryFingerprint|safeSearch` cache key), and reactive Private DNS UI warning (`G4`, `G5`).
5. Green unit tests and clean debug + `androidTest` compilation (`G7`, `G8`).

**Non-Goals:**
- No Device Owner provisioning (`setPackagesSuspended`, `setUninstallBlocked`).
- No full-device VPN (`0.0.0.0/0`), TLS Server Name Indication (SNI) inspection, or built-in WebView browser.
- No URL path (`/path`) or query-string (`?q=`) extraction inside third-party browsers.
- No unrequested single-implementation interfaces or Room DB schema migrations.

## Decisions

1. **Zero New Interfaces + Pure Domain Evaluators (`R1`, `R2`, `R8`, `R17`):**
   Keep Android services/repositories unchanged in interface count; isolate foreground-transition, `GUARDED_SETTINGS_PACKAGES`/permission-controller exclusions, `90_000L` ms repair grace, label-aware keyword matching, and SafeSearch host matching in `ForegroundPolicyEvaluator` and `DnsPolicyEvaluator` (`domain/`, 0 `android.*/data.*/Timber` imports). Store hot-path flags (`isBrowserForeground`, `repairGraceUntilMs`, `privateDnsActive` + `StateFlow`) `@Volatile` in memory inside `PreferencesSessionEnforcementStateStore` (no `EncryptedSharedPreferences` disk I/O), with default methods on `SessionEnforcementStateStore` and updated test fakes (`BlockingServiceEntryPoint` exposes `sessionEnforcementStateStore()`).
2. **`UsageEvents` State Machine (`minSdk = 26`) & Screen Gate (`R5`, `R6`, `R7`):**
   Move `SUPPORTED_BROWSERS` into `BlockedAppExclusions`. Seed from `PowerManager.isInteractive`, listen to `ACTION_SCREEN_ON`/`OFF` (`ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`), reset `setBrowserForeground(false)` on screen off, run a `500L` ms poll tick (`1500L` ms overlay relaunch cooldown), backfill `60_000L` ms on start/wake (+ 1h `queryUsageStats` fallback if backfill empty while interactive), deduplicate `[max(lastEventTs - 1_000L, now - 5_000L), now]` across overlap with clock-jump clamping, and map API 26–28 (`1`, `2`), API 28+ (`17` `KEYGUARD_SHOWN`), and API 29+ (`1`, `2`, `23`) into `resumedPackages`.
3. **Settings Guard, Grace Suppression, & Routing (`R1`–`R4`, `R18`):**
   Enforce `GUARDED_SETTINGS_PACKAGES` (`SETTINGS_PACKAGES - {"com.android.systemui", "com.android.phone", "android"}`), keeping `PackageManagerInstalledAppsProvider` unchanged while `ForegroundPolicyEvaluator` explicitly excludes `com.android.permissioncontroller`, `com.google.android.permissioncontroller`, `com.android.vpndialogs` (in grace), self, and launcher. Grant `90_000L` ms grace via ViewModel/service callbacks (zero `@Composable` logic) synchronously before `startActivity`, suppress Settings blocking & `PermissionEnforcementService` overlay during grace or `isRepairUiForeground()`, snap closed on unrelated foreground packages, fall back cleanly on Usage Access revocation (`PermissionRepairActivity.onResume` + `90_000L` ms timeout -> notification/re-lock), mandate `PermissionRepairActivity` directly for `"permissions_repair"` (`MainActivity.onCreate` + `onNewIntent`), dismiss overlay cleanly on `KEYCODE_BACK`, dispatch Background Activity Launch (BAL)-safe Home post-`addView`, and guard Foreground Service (FGS) starts (`Build.VERSION.SDK_INT >= Build.VERSION_CODES.S` for `ForegroundServiceStartNotAllowedException`, rethrowing `CancellationException` in `suspend` workers) with notification/timer fallbacks.
4. **Non-Destructive `AUTO_BLOCKED`, TUN-Safe `SmartScan`, & SafeSearch DNS (`R9`–`R14`):**
   Fix `BlockingRepository.addAutoBlockedDomain` using a `minSdk = 26`-compatible `@Transaction` lookup + `insertDomain(IGNORE)` + `@Update` only when `isAutoBlocked == true` (avoiding SQLite 3.24+ `ON CONFLICT DO UPDATE`) so curated rows survive while expired `CLEAN_CACHE` rows still upgrade to `PERMANENT`. Separate `autoBlockedDomains` (`AUTO_BLOCKED` Flow) from curated categories in `FocusVpnService`, pass `persistCleanCache = false` (15m `SimpleLruCache(512)`), gate `SmartScan` dispatch on `KeywordScanner.isReady()` (and rebuild synchronously before scan inside `SmartScanUseCase` if unready), restrict `SmartScan` to DoH-forwarded `A`/`AAAA` queries with non-blocking `Semaphore(2).tryAcquire()`, expand `SEARCH_ENGINE_DOMAINS`, expose `pageSignalFetcher()` on `BlockingServiceEntryPoint` for `@Volatile activeVpnService`, short-circuit numeric IP literals & guard blank `BOOTSTRAP_FALLBACK_SERVERS` before routing `PageSignalFetcherImpl:47` via active `BootstrapDns(vpnService)` + `ProtectedSocketFactory`, lower `VpnPacketLoop.MAX_CACHE_TTL_SECONDS` to `60L` (`DnsTtlParser.withCappedAnswerTtls`), synthesize SafeSearch VIP responses cleanly (`QTYPE=64/65` & `AAAA` empty `NODATA`, CNAME unwrap, `SERVFAIL` on VIP failure, `domain|qtype|queryFingerprint|safeSearch` cache key), and monitor non-VPN `NET_CAPABILITY_INTERNET + NET_CAPABILITY_NOT_VPN` Private DNS in `FocusVpnService`.

## Risks / Trade-offs

- **Third-party browser URL paths/queries:** Without Accessibility or TLS interception, `/path` and `?q=` remain invisible outside `SafeSearch` (`google.<ccTLD>`, `bing.com`, `duckduckgo.com`), and built-in browser Secure DNS bypasses VPN DNS; documented honestly in UI and specs.
- **Coarse Settings blocking:** Outside `90_000L` ms repair grace, `GUARDED_SETTINGS_PACKAGES` blocks benign Settings screens (e.g., Wi-Fi/Display) during active lock; mitigated by Quick Settings remaining open (`com.android.systemui`) and ViewModel-triggered repair grace on remediation links.
- **Secondary profiles / Private Space:** Single-profile `UsageStatsManager` does not observe Android 15 Private Space or Work Profile foreground transitions without cross-profile system permissions.
