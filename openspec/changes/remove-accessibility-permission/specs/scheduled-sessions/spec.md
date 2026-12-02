# Spec Delta: scheduled-sessions

## MODIFIED Requirements

### Requirement: Fires require live enforcement permissions

The system SHALL check `PermissionChecker.isUsageAccessGranted`, `PermissionChecker.isOverlayPermissionGranted`, `PermissionChecker.isDeviceAdminEnabled`, and `PermissionChecker.isVpnPermissionGranted` before starting a scheduled session in `ScheduleCheckWorker` (`FocusAccessibilityService` removed). A fire with missing permissions SHALL skip activation, SHALL leave the occurrence unrecorded, and SHALL route the user through the existing repair notice (`G3`, `G6`, `G7`). Permission repair does not itself re-run the check: a later check that still sees the window due retries the same occurrence, and leaving it unrecorded once the window has passed does not guarantee a retry. `ActivateSessionUseCase` independently re-checks the same permissions through `SessionRuntimeController.ensureRequiredProtectionReady` and fails activation when any is missing.

#### Scenario: Dead Usage Access, Overlay, Device Admin, or VPN permission skips the scheduled fire

- **WHEN** a scheduled window fires while Usage Access (`PACKAGE_USAGE_STATS`), Overlay, Device Admin, or VPN permission is disabled
- **THEN** no session starts, the occurrence stays unrecorded, and the repair notice points to `PermissionRepairActivity`
