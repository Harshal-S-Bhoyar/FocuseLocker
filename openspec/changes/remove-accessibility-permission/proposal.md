# Proposal

## Why

FocusLocker currently relies on `FocusAccessibilityService` (`BIND_ACCESSIBILITY_SERVICE`) to detect foreground blocked apps, guard Android Settings from permission tampering, and scrape browser address bars for URL/keyword blocking. Keeping Accessibility enabled causes Indian banking and Unified Payments Interface (UPI) apps (GPay, PhonePe, Paytm, bank apps) to freeze or refuse transactions and exposes the app to Google Play Accessibility policy restrictions. Removing `BIND_ACCESSIBILITY_SERVICE` resolves banking/UPI conflicts completely while preserving session lock, anti-tamper, DNS blocking, keyword blocking, and search safety using `UsageStatsManager` (`PACKAGE_USAGE_STATS`) and `FocusVpnService`.

## What Changes

- **Remove Accessibility service, permission, workers, & URL handlers (G1, G6):** Delete `FocusAccessibilityService`, `BrowserEventHandler`, `SettingsGuardHandler`, `SmartScanOrchestrator`, `accessibility_service_config.xml`, `CheckUrlForBlockedContentUseCase`, `AccessibilityHealthWorker`, and `AppSettingKey.ACCESSIBILITY_ACTIVE` (`AppSettingsRepository` + tests updated); strip `BIND_ACCESSIBILITY_SERVICE` and keep `FOREGROUND_SERVICE_SPECIAL_USE` / `foregroundServiceType="specialUse"` with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` on `FocusVpnService` in `AndroidManifest.xml`; update `strings.xml` and all affected callers/tests.
- **Replace Accessibility check with Usage Access + non-VPN Private DNS detection (G2, G5):** Declare `PACKAGE_USAGE_STATS` (`tools:ignore="ProtectedPermissions"`), replace `PermissionChecker.isAccessibilityServiceEnabled` with `isUsageAccessGranted` (`OPSTR_GET_USAGE_STATS` API 26–35 handling `MODE_DEFAULT` via `PackageManager.checkSelfPermission`), add `isPrivateDnsActive` (`Build.VERSION.SDK_INT >= P` non-VPN network check) and `openPrivateDnsSettings`, update `AppPermissionStatus` & `SessionProtectionStatus`, mandate `PermissionRepairActivity` directly for `"permissions_repair"` across `MainActivity.onCreate` & `onNewIntent`, and add Android 15 Foreground Service (FGS) boot notification/timer fallback.
- **Screen-aware UsageStats foreground & Settings enforcement (G3):** Upgrade `PermissionWatchdogService` to a `500L` ms poll loop (`<= 1000L` ms detection ceiling) gated on `PowerManager.isInteractive` + `ACTION_SCREEN_ON`/`OFF` (`RECEIVER_NOT_EXPORTED`, resetting `setBrowserForeground(false)` on screen off), tracking `resumedPackages` across API 26–35 `UsageEvents`, blocking selected apps and `GUARDED_SETTINGS_PACKAGES` outside a `90_000L` ms repair grace, suppressing `PermissionEnforcementService` during grace, and fixing Back-key dismissal across overlays.
- **DNS hostname keyword matching, SafeSearch Virtual IP (VIP) rewrite, & bounded `SmartScan` (G4, G5):** Add pure `DnsPolicyEvaluator` & label-aware `NormalizedMatcher`, protect curated `blocked_domains` rows while upgrading expired auto-blocks (`@Transaction` two-step lookup + `insertDomain(IGNORE)` + `@Update` only when `isAutoBlocked == true`), skip Room `CLEAN_CACHE` writes during VPN scans (`SimpleLruCache(512)` 15m TTL), run foreground-browser-gated `SmartScanUseCase` (`A`/`AAAA` DoH misses, `Semaphore(2).tryAcquire()`, `KeywordScanner` ready gate + sync rebuild fallback, protected `BootstrapDns` in `PageSignalFetcherImpl` with IP-literal short-circuit), lower `VpnPacketLoop` TTL cap to `60L` s (`DnsTtlParser.withCappedAnswerTtls`), synthesize SafeSearch VIP DNS replies, and pipe non-VPN Private DNS state reactively from `FocusVpnService` to `ActiveSessionScreen`.
- **Full verification across JVM & instrumentation suites (G7, G8):** Update all coupled unit and `androidTest` suites/fakes and add pure-JVM tests for foreground/DNS policy evaluators.

## Capabilities

### New Capabilities

None. All work migrates or hardens existing capabilities without adding standalone feature surfaces.

### Modified Capabilities

- `app-blocking`: Replace `FocusAccessibilityService` enforcement with `500L` ms screen-gated `UsageStatsManager` monitoring (`resumedPackages`), `GUARDED_SETTINGS_PACKAGES` + `90_000L` ms repair grace, multi-permission `PermissionEnforcementService`, SafeSearch DNS VIP rewrites, non-VPN Private DNS warning, and remove `harden-blocking-and-arming`'s Accessibility URL verdict guard requirements.
- `custom-keywords`: Move active custom keyword matching to label-aware DNS host matching and bounded foreground-browser-gated `SmartScanUseCase` with separated `CategoryKey.AUTO_BLOCKED` enforcement and curated-row protection; third-party browser URL paths/query params are excluded without Accessibility.
- `app-startup`: Gate onboarding, boot recovery, `SessionTimerWorker`, and repair flows on `PACKAGE_USAGE_STATS` instead of Accessibility, harden Android 15 `BOOT_COMPLETED` FGS fallback, and route `"permissions_repair"` directly to `PermissionRepairActivity`.
- `scheduled-sessions`: Replace Accessibility + Overlay check in `Fires require live enforcement permissions` (`ScheduleCheckWorker`) with `PACKAGE_USAGE_STATS` + Overlay.
- `battery-efficiency`: Replace Accessibility event scoping with interactive-display-gated `PermissionWatchdogService` polling, consolidate duplicate `AccessibilityHealthWorker` into `SessionTimerWorker`, and update `DNS verdicts are cached within TTL bounds` to `<= 60s` keyed by `domain|qtype|queryFingerprint|safeSearch`.

## Impact

- Zero new single-implementation interfaces; 2 pure-JVM helpers (`ForegroundPolicyEvaluator`, `DnsPolicyEvaluator`, 0 `android.*/data.*/Timber` imports).
- Complete file inventory (delete/add/modify across `main`, `res`, `test`, `androidTest`) documented in `docs/designs/accessibility-free-blocking.md` Section 5.
- Verification gated by `G1`–`G8` in `GATES.md`.
