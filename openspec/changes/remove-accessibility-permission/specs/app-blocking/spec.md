# Spec Delta: app-blocking

## REMOVED Requirements

### Requirement: URL verdict guard is visible across threads

Removed with `BrowserEventHandler` / `FocusAccessibilityService` deletion (`harden-blocking-and-arming` Accessibility URL-bar check no longer exists; domain and keyword enforcement operate in `FocusVpnService` DNS path).

### Requirement: A superseded verdict applies no side effect

Removed with `BrowserEventHandler` deletion; replaced for async page scans by foreground re-verification (`isBrowserForeground() && isInteractive`) inside `FocusVpnService`.

## MODIFIED Requirements

### Requirement: Only user-launchable apps are listed, critical apps excluded

The system SHALL list only apps the user can launch from the launcher via `PackageManagerInstalledAppsProvider` (`BlockedAppExclusions.SETTINGS_PACKAGES`), SHALL exclude FocusLocker itself and the current launcher, and `ForegroundPolicyEvaluator` SHALL additionally exclude `com.android.systemui`, `com.android.phone`, `android`, `com.android.permissioncontroller`, and `com.google.android.permissioncontroller` from active interception (`G3`).

#### Scenario: Excluded critical packages never blocked even if guarded

- **WHEN** an active session enforces blocked apps and Settings protection
- **THEN** FocusLocker, the active launcher, `com.android.systemui`, `com.android.phone`, `android`, `com.android.permissioncontroller`, and `com.google.android.permissioncontroller` are never intercepted or covered by `BlockingOverlayService`

### Requirement: Hard block of selected apps during active session

The system SHALL, while a session with a non-empty app block list is active, poll `UsageStatsManager.queryEvents()` every `500L` ms (`<= 1000L` ms detection ceiling) while interactive to maintain a `resumedPackages` set across API 26–28 (`MOVE_TO_FOREGROUND=1`, `MOVE_TO_BACKGROUND=2`), API 28+ (`KEYGUARD_SHOWN=17`), and API 29+ (`ACTIVITY_RESUMED=1`, `ACTIVITY_PAUSED=2`, `ACTIVITY_STOPPED=23`), applying a `1500L` ms overlay relaunch cooldown without dropping state events, launch `BlockingOverlayService` with Background Activity Launch (BAL)-safe Home dispatch, and dismiss `BlockingOverlayService` (`hideOverlay(); stopSelf()`) when pressing Back (`G3`).

#### Scenario: Blocked app stays blocked across cooldown or split-screen

- **WHEN** a user re-enters a blocked app during the `1500ms` overlay relaunch cooldown or runs it in split-screen alongside an allowed app
- **THEN** `resumedPackages` retains the blocked package across `500ms` ticks and re-triggers enforcement immediately once the `1500ms` cooldown expires, even with no new resume event

#### Scenario: Pressing Back on blocking overlay does not trap user

- **WHEN** the blocking overlay is displayed over Home or a blocked app and the user presses Back
- **THEN** the system navigates to Home and dismisses `BlockingOverlayService` (`hideOverlay(); stopSelf()`) cleanly within the cooldown settle window rather than leaving the overlay stuck on screen

## ADDED Requirements

### Requirement: Accessibility permission and service completely removed

The system SHALL NOT declare `FocusAccessibilityService` or `BIND_ACCESSIBILITY_SERVICE` in `AndroidManifest.xml`, SHALL delete Accessibility service/handler/URL-check classes and XML config, and SHALL contain zero Accessibility-service enablement checks, setting keys, strings, or `ACTION_ACCESSIBILITY_SETTINGS` navigation across source and test trees (`G1`, `G6`).

#### Scenario: Zero enabled Accessibility Services exposed by FocusLocker

- **WHEN** FocusLocker is built, onboarded, and running an active session
- **THEN** zero `AccessibilityService` components exist in `AndroidManifest.xml` and `AccessibilityManager.getEnabledAccessibilityServiceList` contains no FocusLocker service (`G1`, `G6`)

### Requirement: Usage Access permission checked strictly across API 26–35

The system SHALL verify `PACKAGE_USAGE_STATS` via `AppOpsManager.unsafeCheckOpNoThrow` (API 29+) or `checkOpNoThrow` (API 26–28) using `AppOpsManager.OPSTR_GET_USAGE_STATS` in `PermissionChecker.isUsageAccessGranted`, SHALL return `true` only for `MODE_ALLOWED` or (`MODE_DEFAULT` with `PackageManager.checkSelfPermission == PERMISSION_GRANTED`), and SHALL NEVER treat ungranted `MODE_DEFAULT` as granted (`G2`).

#### Scenario: Fresh install returns false for MODE_DEFAULT

- **WHEN** `AppOpsManager` reports `MODE_DEFAULT` and `PackageManager.checkSelfPermission` does not return `PERMISSION_GRANTED`
- **THEN** `PermissionChecker.isUsageAccessGranted` returns `false`

### Requirement: Guarded Settings packages blocked outside 90s activity-scoped repair grace

The system SHALL block foreground entry into `GUARDED_SETTINGS_PACKAGES` (`SETTINGS_PACKAGES` minus `com.android.systemui`, `com.android.phone`, `android`) during an active session outside a synchronous `REPAIR_GRACE_CEILING_MS` (`90_000L` ms) repair grace granted before `startActivity` via ViewModel/service callbacks or while `isRepairUiForeground()` is `true` (`PermissionRepairActivity` active until all 4 permissions pass), SHALL suppress `PermissionEnforcementService` overlay re-show while grace or `repairUiForeground` is active, SHALL snap grace shut when escaping `PermissionRepairActivity` via Home without tapping Restore, and SHALL fall back to critical notification / post-expiry enforcement if `PACKAGE_USAGE_STATS` itself is revoked (`G3`).

#### Scenario: Direct Settings launch during active lock is blocked while Quick Settings works

- **WHEN** a user opens `com.android.settings` during an active lock without active repair grace
- **THEN** the system intercepts Settings and shows `BlockingOverlayService`, while pulling down `com.android.systemui` Quick Settings continues to work

#### Scenario: Repair grace snaps shut upon switching outside allowed repair packages

- **WHEN** repair grace is active (e.g., from Battery Unrestricted or Private DNS remediation or `PermissionRepairActivity`) and the user switches to any foreground app outside `SETTINGS_PACKAGES`, `com.android.vpndialogs`, permission controller (`com.android.permissioncontroller` / `com.google.android.permissioncontroller`), FocusLocker, and the active launcher
- **THEN** repair grace clears immediately (`clearRepairGrace()`) before the `90_000L` ms ceiling so subsequent Settings launches are blocked again

#### Scenario: Battery Unrestricted button opens Settings under repair grace

- **WHEN** the user taps `"Battery Unrestricted"` on `ActiveSessionScreen` during an active session
- **THEN** `ActiveSessionViewModel` grants `90_000L` ms repair grace synchronously before opening battery settings so Settings is not immediately blocked

### Requirement: SafeSearch DNS enforcement during active sessions

The system SHALL enforce SafeSearch during active `FocusVpnService` sessions (`safeSearchActive = true`) inside `VpnPacketLoop` by matching exact Google (`^(www\.|images\.)?google\.(com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})$`), Bing (`^(www\.)?bing\.com$`), and DuckDuckGo (`^(www\.)?duckduckgo\.com$`) search hosts, resolving the Virtual IP (VIP) target (`forcesafesearch.google.com`, `strict.bing.com`, `safe.duckduckgo.com`), following any VIP `CNAME` chain, synthesizing replies preserving client Question wire bytes with answer pointer `0xC00C` and TTL `<= 60s`, returning `NODATA` (`RCODE=0`, `ANCOUNT=0`) for `QTYPE=64/65` (`SVCB`/`HTTPS`) and empty VIP `AAAA` replies, returning `SERVFAIL` (`RCODE=2`) if VIP DoH resolution fails, and keying DNS cache entries by `domain|qtype|queryFingerprint|safeSearch` (`queryFingerprint` requirement preserved from `harden-blocking-and-arming`) (`G5`). Workspace subdomains (`mail.google.com`, `accounts.google.com`, `play.google.com`) SHALL forward without SafeSearch VIP rewrite.

#### Scenario: Google search host receives SafeSearch VIP preserving client Question

- **WHEN** a query for `www.google.com` (`A`/`AAAA`) arrives during an active focus session
- **THEN** `VpnPacketLoop` responds with the resolved `forcesafesearch.google.com` VIP address, original `www.google.com` Question bytes, pointer `0xC00C`, and TTL `<= 60s`

#### Scenario: Google workspace subdomains stay unaffected

- **WHEN** a query for `mail.google.com` or `accounts.google.com` arrives during an active session
- **THEN** `VpnPacketLoop` forwards it without SafeSearch VIP rewrite and never alters its resolved host

#### Scenario: SafeSearch HTTPS/SVCB and VIP errors fail cleanly

- **WHEN** `QTYPE=65` (`HTTPS`) arrives for `www.google.com` or VIP DoH fails on an `A` query
- **THEN** `VpnPacketLoop` returns `NODATA` for `HTTPS`/`SVCB`, `NODATA` for empty `AAAA` VIP replies, and `SERVFAIL` on VIP DoH error

### Requirement: Private DNS bypass detection and warning

The system SHALL continuously monitor underlying physical non-VPN `LinkProperties.isPrivateDnsActive` (`Build.VERSION.SDK_INT >= Build.VERSION_CODES.P` via `ConnectivityManager.registerNetworkCallback` with `NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_NOT_VPN`) in `FocusVpnService`, propagate state reactively via `SessionEnforcementStateStore` to `ActiveSessionViewModel`/`ActiveSessionScreen` (alongside `ON_RESUME` refresh), display a non-dismissible warning banner when active, and open `Settings.ACTION_WIRELESS_SETTINGS` (fallback `Settings.ACTION_SETTINGS`) wrapped in repair grace (`G5`).

#### Scenario: Private DNS active surfaces reactive remediation banner

- **WHEN** Private DNS becomes active on the underlying non-VPN network during a focus session on Android 9+
- **THEN** `ActiveSessionScreen` updates reactively to show the Private DNS warning banner and tapping Disable grants repair grace via ViewModel before opening network settings
