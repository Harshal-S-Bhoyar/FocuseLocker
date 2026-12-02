# Spec Delta: battery-efficiency

## REMOVED Requirements

### Requirement: Event delivery is scoped to watched packages

Removed with `FocusAccessibilityService` deletion (`AccessibilityServiceInfo.packageNames` no longer exists); replaced by `Foreground polling is gated on interactive display state`.

## MODIFIED Requirements

### Requirement: DNS verdicts are cached within TTL bounds

The system SHALL cache DNS-over-HTTPS verdicts keyed by `domain|qtype|queryFingerprint|safeSearch` (`Cached responses only replay for a matching query` from `harden-blocking-and-arming` preserved), SHALL honor server Time-To-Live (TTL) clamped to `60L` seconds maximum (`MAX_CACHE_TTL_SECONDS = 60L`) and cap forwarded DoH wire packet answer TTLs (`DnsTtlParser.withCappedAnswerTtls(..., 60L)`), and SHALL serve cache hits with zero upstream network traffic (`G4`, `G5`).

#### Scenario: Repeated lookup skips the network and caps wire TTL at 60s

- **WHEN** an allowed domain resolves via DoH with a 300s upstream TTL
- **THEN** `VpnPacketLoop` writes the response to TUN capped to `<= 60s`, stores it under `domain|qtype|queryFingerprint|safeSearch`, and serves matching follow-up lookups from cache with zero network traffic

### Requirement: Periodic background work shares wakeups

The system SHALL remove the redundant periodic `AccessibilityHealthWorker` (`accessibility_health_worker`) and its `WorkScheduler.scheduleSessionTimers()` enqueue, keep cancelling legacy `"accessibility_health_worker"` in `cancelSessionTimers()`, and fold Usage Access, Overlay, Device Admin, and VPN health verification into `SessionTimerWorker` (`G1`, `G3`, `G6`).

#### Scenario: Single periodic session timer worker verifies permissions and updates notification

- **WHEN** periodic session monitoring runs every 15 minutes during an active session
- **THEN** `SessionTimerWorker` checks all 4 permissions (`isUsageAccessGranted`, `isOverlayPermissionGranted`, `isDeviceAdminEnabled`, `isVpnPermissionGranted`) in one wakeup window: if any permission is missing and `isOverlayPermissionGranted` is `true` (outside active repair grace/`repairUiForeground`), it starts `PermissionEnforcementService` (rethrowing `CancellationException` and guarding API 31+ `ForegroundServiceStartNotAllowedException` checks with `Build.VERSION_CODES.S` -> critical repair notification fallback); if any permission is missing and `!isOverlayPermissionGranted`, it posts a critical repair notification targeting `PermissionRepairActivity`; and when all 4 permissions are granted it takes no enforcement or notification action

## ADDED Requirements

### Requirement: Foreground polling is gated on interactive display state

The system SHALL NOT bind a background `AccessibilityService`; instead, `PermissionWatchdogService` SHALL seed interactive state from `PowerManager.isInteractive`, listen to `ACTION_SCREEN_ON`/`ACTION_SCREEN_OFF` via `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`, immediately set `SessionEnforcementStateStore.setBrowserForeground(false)` and pause polling when non-interactive, poll `UsageStatsManager.queryEvents()` on a `500L` ms cadence while interactive, and perform a `60_000L` ms (`60s`) wake backfill upon `ACTION_SCREEN_ON` (`G3`).

#### Scenario: Screen off pauses Watchdog polling and clears foreground browser flag

- **WHEN** `ACTION_SCREEN_OFF` fires during an active session while a browser was foregrounded
- **THEN** `PermissionWatchdogService` immediately calls `setBrowserForeground(false)` and halts `500ms` `UsageStatsManager` polling until `ACTION_SCREEN_ON` triggers a `60_000ms` backfill
