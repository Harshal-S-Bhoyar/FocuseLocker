# Gates: /b-review-refactor Fixes (`harden-schedule-unlock-vpn-tests`)

Scope: Fix all Critical, High, Medium, and Low review/security/silent-failure/refactor issues with `/ponytail ultra` minimalism and `/unlazy` gate verification.

- [x] G1: `ScheduleCheckWorker` gates activation on active schedule cooldown/emergency deadlines inside `withScheduleLock`, retries on `ActivationResult.Failed` (bounded by `runAttemptCount < 5`), and collapses duplicate `!permissionsOk` checks.
  CHECK: powershell -NoProfile -Command "[xml]$x=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.worker.ScheduleCheckWorkerTest.xml; \"$($x.testsuite.tests) tests, $($x.testsuite.failures) failures, $($x.testsuite.errors) errors\""
  EXPECT: 0 failures, 0 errors
  EVIDENCE: 25 tests, 0 failures, 0 errors

- [x] G2: `CooldownTimerWorker` & `EmergencyBypassWorker` share `completeScheduleUnlock`, pass/check `KEY_ENDS_AT` + stored deadlines, propagate `deactivateSessionUseCase` failure to `Result.retry()`, rethrow `CancellationException`, and cancel schedule checks & unlock timers (`ScheduleEditorViewModel.armSchedule()` also calls `cancelUnlockTimers()`).
  CHECK: powershell -NoProfile -Command "[xml]$a=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.worker.CooldownTimerWorkerTest.xml; [xml]$b=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.worker.EmergencyBypassWorkerTest.xml; \"cool=$($a.testsuite.tests)/$($a.testsuite.failures); emerg=$($b.testsuite.tests)/$($b.testsuite.failures)\""
  EXPECT: /cool=\d+\/0; emerg=\d+\/0/
  EVIDENCE: cool=6/0; emerg=6/0

- [x] G3: `UnlockViewModel` uses `flatMapLatest`, handles missing contact in `verifyOtp`, avoids counting network IO/5xx errors against `scheduleOtpAttempts`, validates earned/expired cooldown & completes deactivation with `NonCancellable` before `UnlockCooldownScreen` navigates (`popUpTo(0)`), and `ActiveSessionViewModel.completeCooldownAndKillSession()` disables schedule before deactivating session.
  CHECK: powershell -NoProfile -Command "[xml]$a=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.ui.session.UnlockViewModelTest.xml; [xml]$b=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.ui.session.ActiveSessionViewModelTest.xml; \"unlock=$($a.testsuite.tests)/$($a.testsuite.failures); active=$($b.testsuite.tests)/$($b.testsuite.failures)\""
  EXPECT: /unlock=\d+\/0; active=\d+\/0/
  EVIDENCE: unlock=18/0; active=10/0

- [x] G4: `ScheduleAlarmScheduler.scheduleNext` falls back to inexact alarm on `SecurityException` and returns `Boolean`; `WorkScheduler` routes all methods via `wm()`, shares `SCHEDULE_ALARM_CHECK_WORK_NAME` with `ScheduleAlarmReceiver`, handles `<= 0` unlock delays, and `ScheduleRepository` serializes `disableScheduleForUnlock()`/`clearScheduleUnlockState()` under `scheduleStateMutex`.
  CHECK: powershell -NoProfile -Command "[xml]$a=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.data.worker.WorkSchedulerTest.xml; [xml]$b=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.data.repository.ScheduleRepositoryTest.xml; \"ws=$($a.testsuite.tests)/$($a.testsuite.failures); repo=$($b.testsuite.tests)/$($b.testsuite.failures)\""
  EXPECT: /ws=\d+\/0; repo=\d+\/0/
  EVIDENCE: ws=24/0; repo=8/0

- [x] G5: `BootReceiver` isolates recovery/cleanup steps, cancels `receiverScope` cleanly, drops redundant `open`, warns on `senderUid < 0`; `adbReverseBackend` bounds `waitFor()` timeouts; `SessionNotificationManager` reuses `PermissionChecker.isNotificationPermissionGranted`; `ScheduleJourneyTest` cleans up schedule checks + notice on teardown.
  CHECK: powershell -NoProfile -Command "[xml]$x=Get-Content app/build/test-results/testDebugUnitTest/TEST-com.focuslock.receiver.BootReceiverTest.xml; \"$($x.testsuite.tests) tests, $($x.testsuite.failures) failures, $($x.testsuite.errors) errors\""
  EXPECT: 0 failures, 0 errors
  EVIDENCE: 9 tests, 0 failures, 0 errors

- [x] G6: Full `testDebugUnitTest` and `compileDebugAndroidTestKotlin` pass after final edit with zero failures and zero errors.
  CHECK: powershell -NoProfile -Command "$env:GRADLE_USER_HOME='C:\Users\harshal.bhoyar\.gradle_clean'; .\gradlew.bat testDebugUnitTest compileDebugAndroidTestKotlin --project-cache-dir C:\Users\harshal.bhoyar\.gradle_clean\project_cache --init-script C:\Users\harshal.bhoyar\.gradle_clean\init.gradle"
  EXPECT: BUILD SUCCESSFUL
  EVIDENCE: BUILD SUCCESSFUL in 14m 20s (exit code 0)
