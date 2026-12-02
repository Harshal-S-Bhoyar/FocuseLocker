# Proposal: Harden Schedule Workers, Unlock Flow, Gradle ADB Reverse, and VPN Tests

## Why
Code review identified 11 findings across Gradle build tooling, schedule alarm/worker coordination, unlock state handling, instrumented test permissions, and `FocusVpnServiceTest` isolation. Verifying each against current source shows 10 valid fixes and 1 already-satisfied item (`127.0.0.1` cleartext HTTP in debug is already scoped in `app/src/debug/res/xml/network_security_config.xml`).

## Scope (10 Valid Fixes, 1 Skipped)
1. **Skip (`app/build.gradle.kts:37`):** Debug `network_security_config.xml` already permits cleartext `127.0.0.1`, `10.0.2.2`, `localhost` (debug-only; release uses HTTPS).
2. **`app/build.gradle.kts:155` (`adbReverseBackend`):** Target each connected ADB device serial (`-s <serial>`) while preserving single-device behavior and failing on non-zero exit.
3. **`ScheduleJourneyTest.kt:216-217`:** Add `Assume` checks for `isDeviceAdminEnabled` and `isVpnPermissionGranted`.
4. **`WorkScheduler.kt:107-108` (`scheduleNextWindowAlarm`):** Return `Boolean` arming status so `BootReceiver` triggers immediate recovery if reading windows fails.
5. **`WorkScheduler.kt:90-92` & `ScheduleCheckWorker.kt`:** Guard final session activation against concurrent schedule disable via synchronized state check.
6. **`WorkScheduler.kt:82` & `ScheduleCheckWorker.kt`:** Implement `getForegroundInfo()` on `ScheduleCheckWorker` for expedited WorkManager support on Android 8–11.
7. **`UnlockViewModel.kt:158-175`:** Reset `activeScheduleOtp = false` before each schedule unlock request.
8. **`UnlockViewModel.kt:274-278`:** Reject existing emergency bypass only when `existing > System.currentTimeMillis()`.
9. **`FocusVpnServiceTest.kt:421`:** Reset `FocusVpnService.isVpnRunning = false` in `setup()` and `teardown()`.
10. **`FocusVpnServiceTest.kt:180-189`:** Initialize `blockingRepository` and assert auto-block persistence for `casino-news.example.com` with no service started.
11. **`FocusVpnServiceTest.kt:362-370`:** Isolate `onLost(wifiNet)` and `onLinkPropertiesChanged(wifiNet, cellPropsFalse)` precedence assertions with `clearMocks`.
