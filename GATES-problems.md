# Gates: Review Findings Resolution

Scope: Fix still-valid review findings (items 2, 3, 4, 6, 7, 8, 9, 10, 11, 12) minimally and validate; skip already-fixed items (1, 5, 13, 14).

- [ ] G1: `ScheduleCheckWorker` serializes `scheduleNext` under `withScheduleLock` with `isScheduleEnabledSync()` re-check
  CHECK: powershell -NoProfile -Command ".\gradlew.bat testDebugUnitTest --tests '*ScheduleCheckWorkerTest*'"
  EXPECT: BUILD SUCCESSFUL
  EVIDENCE: pending
  ABANDON: G1 Blocked by pre-existing compileDebugUnitTestKotlin failure in untracked VpnPacketLoopSafeSearchTest.kt (Unresolved reference 'seenQueries' at lines 315, 515, 645, 775) and :app:transformDebugClassesWithAsm failure (Cannot load class com.focuslock.receiver.Hilt_BootReceiver!).

- [ ] G2: `PageSignalFetcherImplTest` tests `activeVpnService` + hostname resolving to loopback rejected before connection
  CHECK: powershell -NoProfile -Command ".\gradlew.bat testDebugUnitTest --tests '*PageSignalFetcherImplTest*'"
  EXPECT: BUILD SUCCESSFUL
  EVIDENCE: pending
  ABANDON: G2 Blocked by pre-existing compileDebugUnitTestKotlin failure in untracked VpnPacketLoopSafeSearchTest.kt (Unresolved reference 'seenQueries' at lines 315, 515, 645, 775) and :app:transformDebugClassesWithAsm failure (Cannot load class com.focuslock.receiver.Hilt_BootReceiver!).

- [ ] G3: `BootstrapDnsTest` looks up `nonexistent.invalid`, asserts `UnknownHostException`, verifies zero `vpnService.protect` calls
  CHECK: powershell -NoProfile -Command ".\gradlew.bat testDebugUnitTest --tests '*BootstrapDnsTest*'"
  EXPECT: BUILD SUCCESSFUL
  EVIDENCE: pending
  ABANDON: G3 Blocked by pre-existing compileDebugUnitTestKotlin failure in untracked VpnPacketLoopSafeSearchTest.kt (Unresolved reference 'seenQueries' at lines 315, 515, 645, 775) and :app:transformDebugClassesWithAsm failure (Cannot load class com.focuslock.receiver.Hilt_BootReceiver!).

- [x] G4: `.opencode/checks/rtk-autopilot.check.mjs` covers `git push` and `curl` denial passthrough and passes
  CHECK: node .opencode/checks/rtk-autopilot.check.mjs
  EXPECT: checks passed
  EVIDENCE: 16/16 checks passed, exit 0

- [x] G5: `.opencode/plugins/rtk-autopilot.js` guards `UNIX_PROXY` with `process.platform === "win32"`
  CHECK: powershell -NoProfile -Command "Select-String -Path '.opencode/plugins/rtk-autopilot.js' -Pattern 'process\.platform === \"win32\".*UNIX_PROXY'"
  EXPECT: UNIX_PROXY
  EVIDENCE: L201 `if (process.platform === "win32" && UNIX_PROXY.test(next) && !resolveGitUnixBin()) return`

- [x] G6: `.swarm/schema.sql` `verdict` CHECK allows only `'success'`, `'failure'`, `'partial'` (nullable)
  CHECK: powershell -NoProfile -Command "Select-String -Path '.swarm/schema.sql' -Pattern \"verdict TEXT CHECK\\(verdict IN \\('success', 'failure', 'partial'\\)\\)\""
  EXPECT: CHECK(verdict IN ('success', 'failure', 'partial'))
  EVIDENCE: L155 `verdict TEXT CHECK(verdict IN ('success', 'failure', 'partial')),`

- [ ] G7: `ForegroundPolicyEvaluator` handles `RESUMED, PAUSED, RESUMED, PAUSED, STOPPED` with `pausedMeansBackground = false` and removes package from `resumedPackages`
  CHECK: powershell -NoProfile -Command ".\gradlew.bat testDebugUnitTest --tests '*ForegroundPolicyEvaluatorTest*'"
  EXPECT: BUILD SUCCESSFUL
  EVIDENCE: pending
  ABANDON: G7 Blocked by pre-existing compileDebugUnitTestKotlin failure in untracked VpnPacketLoopSafeSearchTest.kt (Unresolved reference 'seenQueries' at lines 315, 515, 645, 775) and :app:transformDebugClassesWithAsm failure (Cannot load class com.focuslock.receiver.Hilt_BootReceiver!).

- [x] G8: `docs/designs/accessibility-free-blocking.md`, `PLAN.md`, `proposal.md`, `tasks.md`, `specs/app-startup/spec.md`, `REVIEW.md` aligned with G10 (`specialUse` FGS), fallback timestamp rule, and API 29+ vs 26-28 `ACTIVITY_PAUSED`
  EVIDENCE: Updated docs/designs/accessibility-free-blocking.md (L61, L70, L94-96, L114-115), PLAN.md (L10, L16), proposal.md (L9), tasks.md (L8, L16), specs/app-startup/spec.md (L16), REVIEW.md (L11, L26, L38, L45); Select-String confirmed zero remaining systemExempted/FOREGROUND_SERVICE_SYSTEM_EXEMPTED/lastTimeUsed >= sessionStartedAtMs matches.
