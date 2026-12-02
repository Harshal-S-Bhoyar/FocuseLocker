# Spec Delta: app-startup

## ADDED Requirements

### Requirement: Usage Access replaces Accessibility in onboarding, boot recovery, and workers

The system SHALL require Usage Access (`PACKAGE_USAGE_STATS` via `PermissionChecker.isUsageAccessGranted`), Overlay, Device Admin, and VPN permissions across onboarding (`PermissionSetupViewModel.PermissionState.allCriticalGranted` evaluating `usageStatsGranted && deviceAdminGranted && overlayGranted && vpnGranted && (!hasAutostartIntent || autostartAcknowledged) && (!hasBatteryOptimizationIntent || batteryOptimizationIgnored || batteryOptimizationAcknowledged)`, `OnboardingViewModel`), `BootReceiver`, `SessionTimerWorker`, `PermissionEnforcementService`, and `PermissionRepairActivity`, removing the legacy 1.5s Accessibility-binding wait (`G2`, `G3`, `G6`).

#### Scenario: Onboarding proceeds with Usage Access instead of Accessibility

- **WHEN** Usage Access, Overlay, Device Admin, VPN, and active OEM acknowledgment booleans are satisfied during onboarding
- **THEN** `PermissionSetupViewModel.PermissionState.allCriticalGranted` evaluates to `true` with no Accessibility permission required

### Requirement: Android 15 safe foreground-service boot recovery

The system SHALL guard Foreground Service (FGS) start calls across `BootReceiver`, `PermissionWatchdogService.start()`, `SessionRuntimeController.startRuntime()`, `ScheduleCheckWorker`, and `SessionTimerWorker` (`CancellationException` rethrown in `suspend` callers; `Build.VERSION.SDK_INT >= Build.VERSION_CODES.S` guarding `ForegroundServiceStartNotAllowedException` checks); on FGS start failure, the system SHALL post the high-priority critical alert notification (`channel = "critical_failure_channel"` targeting `PermissionRepairActivity`) without crashing while keeping `WorkScheduler` timers enqueued, and SHALL declare `FocusVpnService` with `android:foregroundServiceType="specialUse"`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, and `FOREGROUND_SERVICE_SPECIAL_USE` (`G1`, `G3`, `G8`).

#### Scenario: Boot recovery handles ForegroundServiceStartNotAllowedException with repair notification

- **WHEN** an Android 15 device boots with an active session while Foreground Service (FGS) exemptions were revoked
- **THEN** `BootReceiver` catches the FGS exception, posts the critical repair notification targeting `PermissionRepairActivity`, keeps `WorkScheduler` session timers active, and does not crash

### Requirement: Permission repair navigation routes directly to PermissionRepairActivity

The system SHALL handle `"permissions_repair"` launch intents exclusively via `PermissionRepairActivity` across `MainActivity.onCreate`, `MainActivity.onNewIntent`, and service/worker PendingIntents (never routing to `Screen.PermissionSetup.route` where the onboarding Continue button exists during an active session), and `PermissionRepairActivity` SHALL open overlay settings with a `package:` URI (`G3`, `G6`).

#### Scenario: Active session repair intent lands directly on PermissionRepairActivity without onboarding bypass

- **WHEN** a notification or activity intent delivers `"permissions_repair"` to `MainActivity` (cold start or `onNewIntent`) during an active session
- **THEN** the user lands on `PermissionRepairActivity` and cannot reach `Screen.PermissionSetup` or onboarding flows
