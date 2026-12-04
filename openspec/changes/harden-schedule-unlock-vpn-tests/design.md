# Design: Harden Schedule Workers, Unlock Flow, Gradle ADB Reverse, and VPN Tests

## Architectural Notes & Exact Seams

### 1. Gradle `adbReverseBackend` Multi-Device Targeting (`app/build.gradle.kts`)
- Replace `tasks.register<Exec>("adbReverseBackend")` with `tasks.register("adbReverseBackend") { group = "install"; description = ...; doLast { ... } }` using `java.lang.ProcessBuilder` (avoids deprecated `project.exec` on Gradle 8.9).
- Check `val envSerial = System.getenv("ANDROID_SERIAL")?.trim()?.takeIf { it.isNotEmpty() }`.
- If `envSerial != null`, target `listOf(envSerial)`. Otherwise execute `adb devices`, throw `GradleException` on non-zero exit, parse `output.lineSequence().map { it.trim() }.filter { it.endsWith("\tdevice") }.map { it.substringBefore('\t') }.toList()`, and throw `GradleException("No connected ADB devices found")` if empty.
- For each serial, run `adb -s $serial reverse tcp:$backendPort tcp:$backendPort` and throw `GradleException` if exit code != 0.

### 2. Schedule Worker Concurrency, Expedited ForegroundInfo, & Alarm Arming
- **Expedited Android 8–11 (`SessionNotificationManager.kt` + `ScheduleCheckWorker.kt`):**
  - Add `const val SCHEDULE_CHECK_NOTIFICATION_ID = 1007` (avoids collisions with `1001`, `1002`, `1005`, `1006`, `4002`, `4003`).
  - Add `fun getScheduleCheckForegroundInfo(): ForegroundInfo` reusing `CHANNEL_ID`, `R.drawable.ic_focuslock_secure`, `NotificationCompat.PRIORITY_LOW`, and neutral check text; return `ForegroundInfo(SCHEDULE_CHECK_NOTIFICATION_ID, notification)`.
  - In `ScheduleCheckWorker`, override `override suspend fun getForegroundInfo(): ForegroundInfo = notificationManager.getScheduleCheckForegroundInfo()`.
- **Disable vs Activation Race (`ScheduleRepository.kt`, `ScheduleCheckWorker.kt`, `UnlockViewModel.kt`, `WorkScheduler.kt`):**
  - Add `private val scheduleStateMutex = Mutex()` + `suspend fun <T> withScheduleLock(block: suspend () -> T): T = scheduleStateMutex.withLock { block() }` on `@Singleton ScheduleRepository` (no new class, no constructor signature changes to `ScheduleCheckWorker` or `WorkScheduler`).
  - Serialize `ScheduleRepository.setScheduleEnabled(enabled: Boolean)` inside `scheduleStateMutex.withLock { ... }` (and update `UnlockViewModel.completeCooldownAndKillSession()` + `CooldownTimerWorker` / `EmergencyBypassWorker` so `setScheduleEnabled(false)` runs **before** checking/deactivating any active session).
  - In `ScheduleCheckWorker.runCheck()`, wrap the final check (`if (!scheduleRepository.isScheduleEnabledSync()) return@withScheduleLock`) + `activateSessionUseCase(remainingMillis)` + `scheduleRepository.setLastFiredSchedule(occurrenceKey)` inside `scheduleRepository.withScheduleLock { ... }`.
  - Keep existing cancellation calls in `WorkScheduler.cancelScheduleChecks()`.
- **`scheduleNextWindowAlarm` Failure Signaling (`WorkScheduler.kt` & `BootReceiver.kt`):**
  - Return `Boolean` from `WorkScheduler.scheduleNextWindowAlarm(...)`: `false` when `getWindowsSync()` throws (rethrows `CancellationException`), `true` after `scheduleAlarmScheduler.scheduleNext(resolvedWindows, now)`.
  - In `BootReceiver.kt`, replace `runCatching { workScheduler.scheduleNextWindowAlarm() }` with `try { if (!workScheduler.scheduleNextWindowAlarm()) workScheduler.triggerScheduleCheckNow() } catch (e: CancellationException) { throw e } catch (e: Exception) { Timber.tag(TAG).w(e, ...); workScheduler.triggerScheduleCheckNow() }`.
  - Stub `coEvery { workScheduler.scheduleNextWindowAlarm(any(), any()) } returns true` in `BootReceiverTest` / `ScheduleBootRearmTest` happy paths so relaxed MockK defaults (`false`) don't mask normal boot behavior.

### 3. `UnlockViewModel` State & Bypass Expiry (`UnlockViewModel.kt`)
- Reset `activeScheduleOtp = false` and `scheduleOtpAttempts = 0` once before `if (session == null)` in `requestUnlock()` so both schedule retries and idle->active transitions clear stale OTP flags.
- Guard existing cooldown/emergency bypass timestamps with `> System.currentTimeMillis()` in **both** `UnlockViewModel.init` (`L77-80`) and `startEmergencyBypass()` (`L275`).

### 4. Test Hardening (`ScheduleJourneyTest` & `FocusVpnServiceTest`)
- `ScheduleJourneyTest`: add `Assume.assumeTrue` for `PermissionChecker.isDeviceAdminEnabled(context)` and `PermissionChecker.isVpnPermissionGranted(context)` after usage-access and overlay checks.
- `FocusVpnServiceTest`:
  - Reset `FocusVpnService.isVpnRunning = false` in `@Before` and `@After` (keeping `unmockkAll()`).
  - Background SmartScan test (`L180-189`): initialize `blockingRepository` and use real `SmartScanUseCase(fetcher, blockingRepository, realScanner)` so `coVerify { blockingRepository.addAutoBlockedDomain("casino-news.example.com", "casino", "PERMANENT", null) }` and `assertTrue(vpnService.isDomainOrParentBlocked("casino-news.example.com"))` both verify persistence while `assertNull(shadowApp.nextStartedService)`.
  - Private DNS test (`L357-368`): remove `cellNet` callback before `onLost(wifiNet)`, `clearMocks(stateStore, recordedCalls = true, answers = false)` before `onLost(wifiNet)`, verify `setPrivateDnsActive(false)` once; then re-deliver `onLinkPropertiesChanged(wifiNet, wifiPropsTrue)`, `clearMocks(...)`, deliver `onLinkPropertiesChanged(wifiNet, cellPropsFalse)` with `cm.getLinkProperties(wifiNet)` returning `wifiPropsTrue`, and verify `verify(exactly = 1) { stateStore.setPrivateDnsActive(false) }`.
