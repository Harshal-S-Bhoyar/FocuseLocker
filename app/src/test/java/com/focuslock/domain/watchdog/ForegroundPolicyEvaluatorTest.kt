package com.focuslock.domain.watchdog

import com.focuslock.domain.apps.BlockedAppExclusions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundPolicyEvaluatorTest {

    private val selfPkg = "com.focuslock"
    private val launcherPkg = "com.android.launcher"

    private fun evalInput(
        nowMs: Long = 100_000L,
        isInteractive: Boolean = true,
        sessionActive: Boolean = true,
        resumedPackages: Set<String> = emptySet(),
        resumedActivityClasses: Set<String> = emptySet(),
        singleShotFallbackPkg: String? = null,
        blockedApps: Set<String> = emptySet(),
        usageAccessGranted: Boolean = true,
        overlayGranted: Boolean = true,
        deviceAdminGranted: Boolean = true,
        vpnGranted: Boolean = true,
        repairGraceUntilMs: Long = 0L,
        repairUiForeground: Boolean = false,
        lastOverlayLaunchMs: Long = 0L
    ) = ForegroundPolicyEvaluator.EvalInput(
        nowMs = nowMs,
        isInteractive = isInteractive,
        sessionActive = sessionActive,
        resumedPackages = resumedPackages,
        resumedActivityClasses = resumedActivityClasses,
        singleShotFallbackPkg = singleShotFallbackPkg,
        blockedApps = blockedApps,
        guardedSettingsPackages = BlockedAppExclusions.GUARDED_SETTINGS_PACKAGES,
        settingsPackages = BlockedAppExclusions.SETTINGS_PACKAGES,
        browserPackages = BlockedAppExclusions.SUPPORTED_BROWSERS,
        selfPackage = selfPkg,
        launcherPackage = launcherPkg,
        usageAccessGranted = usageAccessGranted,
        overlayGranted = overlayGranted,
        deviceAdminGranted = deviceAdminGranted,
        vpnGranted = vpnGranted,
        repairGraceUntilMs = repairGraceUntilMs,
        repairUiForeground = repairUiForeground,
        lastOverlayLaunchMs = lastOverlayLaunchMs
    )

    @Test
    fun `applyEvents maps API 26-28 and API 29+ resume, pause, stop, and keyguard events`() {
        val resumed = mutableSetOf<String>()
        var cursor = ForegroundPolicyEvaluator.EventCursor()

        cursor = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.youtube", 1, 1000L),
                ForegroundPolicyEvaluator.UsageEventSample("com.chrome", 1, 1500L),
                ForegroundPolicyEvaluator.UsageEventSample("com.youtube", 2, 2000L)
            ),
            resumedPackages = resumed,
            cursor = cursor
        )
        assertEquals(setOf("com.chrome"), resumed)
        assertEquals(2000L, cursor.lastProcessedTs)

        cursor = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.chrome", 23, 2500L),
                ForegroundPolicyEvaluator.UsageEventSample("com.reddit", 1, 3000L)
            ),
            resumedPackages = resumed,
            cursor = cursor
        )
        assertEquals(setOf("com.reddit"), resumed)

        ForegroundPolicyEvaluator.applyEvents(
            events = listOf(ForegroundPolicyEvaluator.UsageEventSample("android", 17, 3500L)),
            resumedPackages = resumed,
            cursor = cursor
        )
        assertTrue(resumed.isEmpty())
    }

    @Test
    fun `applyEvents deduplicates overlap window and prevents paused app resurrection`() {
        val resumed = mutableSetOf<String>()
        val cursor1 = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.app.a", 1, 5000L),
                ForegroundPolicyEvaluator.UsageEventSample("com.app.a", 2, 5000L)
            ),
            resumedPackages = resumed,
            cursor = ForegroundPolicyEvaluator.EventCursor()
        )
        assertTrue(resumed.isEmpty())

        // Overlap window replays the 5000L events; cursor must skip both already-seen events
        val cursor2 = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.app.a", 1, 5000L),
                ForegroundPolicyEvaluator.UsageEventSample("com.app.a", 2, 5000L),
                ForegroundPolicyEvaluator.UsageEventSample("com.app.b", 1, 5100L)
            ),
            resumedPackages = resumed,
            cursor = cursor1
        )
        assertEquals(setOf("com.app.b"), resumed)
        assertEquals(5100L, cursor2.lastProcessedTs)
        assertEquals(1, cursor2.countProcessedAtTs)
    }

    @Test
    fun `computeQueryStartMs uses 60s backfill on wake and resets cursor on backward clock jump`() {
        val wake = ForegroundPolicyEvaluator.computeQueryStartMs(
            nowMs = 100_000L,
            isWakeOrStart = true,
            cursor = ForegroundPolicyEvaluator.EventCursor(95_000L, 1)
        )
        assertEquals(40_000L, wake.startMs)
        assertFalse(wake.rebuildForegroundState)

        val jump = ForegroundPolicyEvaluator.computeQueryStartMs(
            nowMs = 50_000L,
            isWakeOrStart = false,
            cursor = ForegroundPolicyEvaluator.EventCursor(90_000L, 2)
        )
        assertEquals(45_000L, jump.startMs)
        assertEquals(0L, jump.cursor.lastProcessedTs)
        assertEquals(0, jump.cursor.countProcessedAtTs)
        assertTrue(jump.rebuildForegroundState)
    }

    @Test
    fun `computeQueryStartMs replays a short stall from the cursor and rebuilds after a long stall`() {
        val shortStall = ForegroundPolicyEvaluator.computeQueryStartMs(
            nowMs = 100_000L,
            isWakeOrStart = false,
            cursor = ForegroundPolicyEvaluator.EventCursor(90_000L, 0)
        )
        assertEquals(89_000L, shortStall.startMs)
        assertFalse(shortStall.rebuildForegroundState)

        val longStall = ForegroundPolicyEvaluator.computeQueryStartMs(
            nowMs = 200_000L,
            isWakeOrStart = false,
            cursor = ForegroundPolicyEvaluator.EventCursor(100_000L, 1)
        )
        // A real stall rebuilds from the 1h usage-stats lookback, not just the 60s wake backfill.
        assertEquals(0L, longStall.startMs)
        assertEquals(0L, longStall.cursor.lastProcessedTs)
        assertTrue(longStall.rebuildForegroundState)
    }

    @Test
    fun `event-free poll inside the backfill window does not rebuild foreground state`() {
        val plan = ForegroundPolicyEvaluator.computeQueryStartMs(
            nowMs = 200_000L,
            isWakeOrStart = false,
            cursor = ForegroundPolicyEvaluator.EventCursor(100_000L, 1),
            lastPollMs = 199_800L
        )
        assertEquals(99_000L, plan.startMs)
        assertFalse(plan.rebuildForegroundState)
    }

    @Test
    fun `applyEvents keeps a package while another activity remains resumed`() {
        val resumed = mutableSetOf<String>()
        val activities = mutableMapOf<String, ForegroundPolicyEvaluator.ActivityInstanceState>()
        var cursor = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1000L, "com.app.ActivityA"),
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1100L, "com.app.ActivityB")
            ),
            resumedPackages = resumed,
            cursor = ForegroundPolicyEvaluator.EventCursor(),
            resumedActivities = activities
        )
        assertEquals(setOf("com.app"), resumed)

        cursor = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 23, 1200L, "com.app.ActivityA")
            ),
            resumedPackages = resumed,
            cursor = cursor,
            resumedActivities = activities
        )
        assertEquals(setOf("com.app"), resumed)

        ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 23, 1300L, "com.app.ActivityB")
            ),
            resumedPackages = resumed,
            cursor = cursor,
            resumedActivities = activities
        )
        assertTrue(resumed.isEmpty())
    }

    @Test
    fun `inactive session suppresses enforcement overlay and critical notification`() {
        for (overlayGranted in listOf(true, false)) {
            val decision = ForegroundPolicyEvaluator.evaluate(
                evalInput(
                    sessionActive = false,
                    overlayGranted = overlayGranted,
                    usageAccessGranted = false
                )
            )
            assertFalse(decision.shouldStartEnforcementOverlay)
            assertFalse(decision.shouldPostCriticalNotification)
        }
    }

    @Test
    fun `API 29 pause keeps a visible blocked app until stop`() {
        val resumed = mutableSetOf<String>()
        val activities = mutableMapOf<String, ForegroundPolicyEvaluator.ActivityInstanceState>()
        val cursor = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.blocked", 1, 1000L, "com.blocked.Main"),
                ForegroundPolicyEvaluator.UsageEventSample("com.blocked", 2, 2000L, "com.blocked.Main")
            ),
            resumedPackages = resumed,
            cursor = ForegroundPolicyEvaluator.EventCursor(),
            resumedActivities = activities,
            pausedMeansBackground = false
        )
        assertEquals(setOf("com.blocked"), resumed)

        val decision = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                nowMs = 11_500L,
                resumedPackages = resumed,
                blockedApps = setOf("com.blocked"),
                lastOverlayLaunchMs = 10_000L
            )
        )
        assertEquals("com.blocked", decision.blockedForegroundPackage)

        ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.blocked", 23, 3000L, "com.blocked.Main")
            ),
            resumedPackages = resumed,
            cursor = cursor,
            resumedActivities = activities,
            pausedMeansBackground = false
        )
        assertTrue(resumed.isEmpty())
    }

    @Test
    fun `API 26-28 pause still removes the backgrounded package`() {
        val resumed = mutableSetOf("com.youtube")
        ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.youtube", 2, 2000L, "com.youtube.Main")
            ),
            resumedPackages = resumed,
            cursor = ForegroundPolicyEvaluator.EventCursor(),
            resumedActivities = mutableMapOf(),
            pausedMeansBackground = true
        )
        assertTrue(resumed.isEmpty())
    }

    @Test
    fun `stale stop from an old activity instance keeps the resumed replacement`() {
        val resumed = mutableSetOf<String>()
        val activities = mutableMapOf<String, ForegroundPolicyEvaluator.ActivityInstanceState>()
        val cursor = ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1000L, "com.app.Main"),
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 2, 1100L, "com.app.Main"),
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1200L, "com.app.Main"),
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 23, 1300L, "com.app.Main")
            ),
            resumedPackages = resumed,
            cursor = ForegroundPolicyEvaluator.EventCursor(),
            resumedActivities = activities,
            pausedMeansBackground = false
        )
        assertEquals(setOf("com.app"), resumed)

        ForegroundPolicyEvaluator.applyEvents(
            events = listOf(
                ForegroundPolicyEvaluator.UsageEventSample("com.app", 23, 1400L, "com.app.Main")
            ),
            resumedPackages = resumed,
            cursor = cursor,
            resumedActivities = activities,
            pausedMeansBackground = false
        )
        assertTrue(resumed.isEmpty())
    }

    @Test
    fun `selectFallbackForegroundPackage prefers the latest non-launcher app even before session start`() {
        val stats = listOf(
            ForegroundPolicyEvaluator.UsageStatSample(launcherPkg, 20_000L),
            ForegroundPolicyEvaluator.UsageStatSample("com.old.app", 15_000L),
            ForegroundPolicyEvaluator.UsageStatSample("com.blocked.app", 25_000L)
        )
        assertEquals(
            "com.blocked.app",
            ForegroundPolicyEvaluator.selectFallbackForegroundPackage(stats, launcherPackage = launcherPkg)
        )

        // An app already foreground at activation keeps a lastTimeUsed before session start.
        val preSessionForeground = listOf(
            ForegroundPolicyEvaluator.UsageStatSample(launcherPkg, 5_000L),
            ForegroundPolicyEvaluator.UsageStatSample("com.blocked.app", 10_000L)
        )
        assertEquals(
            "com.blocked.app",
            ForegroundPolicyEvaluator.selectFallbackForegroundPackage(preSessionForeground, launcherPackage = launcherPkg)
        )

        // When launcher is newer, nothing is selected
        val launcherNewer = listOf(
            ForegroundPolicyEvaluator.UsageStatSample(launcherPkg, 30_000L),
            ForegroundPolicyEvaluator.UsageStatSample("com.blocked.app", 25_000L)
        )
        assertNull(
            ForegroundPolicyEvaluator.selectFallbackForegroundPackage(launcherNewer, launcherPackage = launcherPkg)
        )
    }

    @Test
    fun `blocked app stays blocked across cooldown and split-screen`() {
        val decisionDuringCooldown = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                nowMs = 10_500L,
                resumedPackages = setOf("com.allowed.app", "com.blocked.app"),
                blockedApps = setOf("com.blocked.app"),
                lastOverlayLaunchMs = 10_000L
            )
        )
        assertNull(decisionDuringCooldown.blockedForegroundPackage)

        val decisionAfterCooldown = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                nowMs = 11_500L,
                resumedPackages = setOf("com.allowed.app", "com.blocked.app"),
                blockedApps = setOf("com.blocked.app"),
                lastOverlayLaunchMs = 10_000L
            )
        )
        assertEquals("com.blocked.app", decisionAfterCooldown.blockedForegroundPackage)
        assertEquals("APP_BLOCKED", decisionAfterCooldown.blockReason)
    }

    @Test
    fun `guarded settings blocked outside grace while systemui, phone, android, permissioncontroller stay open`() {
        val blockedSettings = ForegroundPolicyEvaluator.evaluate(
            evalInput(resumedPackages = setOf("com.android.settings"))
        )
        assertEquals("com.android.settings", blockedSettings.blockedForegroundPackage)
        assertEquals("SETTINGS_PROTECTED", blockedSettings.blockReason)

        for (allowed in listOf("com.android.systemui", "com.android.phone", "android", "com.android.permissioncontroller", "com.google.android.permissioncontroller")) {
            val res = ForegroundPolicyEvaluator.evaluate(
                evalInput(resumedPackages = setOf(allowed), blockedApps = setOf(allowed))
            )
            assertNull("Expected $allowed to remain unblocked", res.blockedForegroundPackage)
        }
    }

    @Test
    fun `repair grace suppresses enforcement overlay for a missing critical permission`() {
        val inGrace = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                nowMs = 50_000L,
                repairGraceUntilMs = 50_000L + ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS,
                vpnGranted = false
            )
        )
        assertFalse(inGrace.shouldStartEnforcementOverlay)
        assertFalse(inGrace.shouldPostCriticalNotification)
        assertFalse(inGrace.shouldClearRepairGrace)
    }

    @Test
    fun `repair grace allows guarded settings that are otherwise blocked`() {
        val settings = "com.android.settings"

        val withoutGrace = ForegroundPolicyEvaluator.evaluate(
            evalInput(resumedPackages = setOf(settings))
        )
        assertEquals(settings, withoutGrace.blockedForegroundPackage)
        assertEquals("SETTINGS_PROTECTED", withoutGrace.blockReason)

        val withGrace = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                nowMs = 50_000L,
                resumedPackages = setOf(settings),
                repairGraceUntilMs = 50_000L + ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS
            )
        )
        assertNull(withGrace.blockedForegroundPackage)
        assertFalse(withGrace.shouldClearRepairGrace)
    }

    @Test
    fun `unrelated app snaps repair grace shut`() {
        val snapped = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                nowMs = 55_000L,
                resumedPackages = setOf("com.unrelated.app"),
                repairGraceUntilMs = 140_000L
            )
        )
        assertTrue(snapped.shouldClearRepairGrace)
    }

    @Test
    fun `repairUiForeground suppresses enforcement overlay even with zero grace`() {
        val decision = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                usageAccessGranted = false,
                overlayGranted = true,
                repairGraceUntilMs = 0L,
                repairUiForeground = true
            )
        )
        assertFalse(decision.shouldStartEnforcementOverlay)
        assertFalse(decision.shouldPostCriticalNotification)
    }

    @Test
    fun `repairUiForeground and repairGrace suppress critical notification when overlay denied`() {
        val whileRepairUi = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                usageAccessGranted = false,
                overlayGranted = false,
                repairGraceUntilMs = 0L,
                repairUiForeground = true
            )
        )
        assertFalse(whileRepairUi.shouldStartEnforcementOverlay)
        assertFalse(whileRepairUi.shouldPostCriticalNotification)

        val whileGraceInSettings = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                nowMs = 100_000L,
                resumedPackages = setOf("com.android.settings"),
                overlayGranted = false,
                repairGraceUntilMs = 150_000L,
                repairUiForeground = false
            )
        )
        assertFalse(whileGraceInSettings.shouldClearRepairGrace)
        assertFalse(whileGraceInSettings.shouldPostCriticalNotification)
    }

    @Test
    fun `missing critical permission posts notification when overlay denied and starts enforcement when overlay granted`() {
        val withOverlay = ForegroundPolicyEvaluator.evaluate(
            evalInput(usageAccessGranted = false, overlayGranted = true)
        )
        assertTrue(withOverlay.shouldStartEnforcementOverlay)
        assertFalse(withOverlay.shouldPostCriticalNotification)

        val withoutOverlay = ForegroundPolicyEvaluator.evaluate(
            evalInput(usageAccessGranted = false, overlayGranted = false)
        )
        assertFalse(withoutOverlay.shouldStartEnforcementOverlay)
        assertTrue(withoutOverlay.shouldPostCriticalNotification)
    }

    @Test
    fun `browser foreground is true only when interactive, session active, and supported browser resumed`() {
        assertTrue(
            ForegroundPolicyEvaluator.evaluate(
                evalInput(resumedPackages = setOf("com.android.chrome"))
            ).isBrowserForeground
        )
        assertFalse(
            ForegroundPolicyEvaluator.evaluate(
                evalInput(isInteractive = false, resumedPackages = setOf("com.android.chrome"))
            ).isBrowserForeground
        )
    }

    @Test
    fun `applyEvents removes package after RESUMED PAUSED RESUMED PAUSED STOPPED when pausedMeansBackground is false`() {
        val resumed = mutableSetOf<String>()
        val activities = mutableMapOf<String, ForegroundPolicyEvaluator.ActivityInstanceState>()
        val events = listOf(
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1000L, "com.app.Main"),
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 2, 1100L, "com.app.Main"),
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1200L, "com.app.Main"),
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 2, 1300L, "com.app.Main"),
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 23, 1400L, "com.app.Main")
        )
        ForegroundPolicyEvaluator.applyEvents(
            events = events,
            resumedPackages = resumed,
            cursor = ForegroundPolicyEvaluator.EventCursor(),
            resumedActivities = activities,
            pausedMeansBackground = false
        )
        assertTrue(resumed.isEmpty())
        assertTrue(activities.isEmpty())
    }

    @Test
    fun `applyEvents keeps resumed replacement when late STOPPED arrives from old paused instance`() {
        val resumed = mutableSetOf<String>()
        val activities = mutableMapOf<String, ForegroundPolicyEvaluator.ActivityInstanceState>()
        val events = listOf(
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1000L, "com.app.Main"),
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 2, 1100L, "com.app.Main"),
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 1, 1200L, "com.app.Main"),
            ForegroundPolicyEvaluator.UsageEventSample("com.app", 23, 1300L, "com.app.Main")
        )
        ForegroundPolicyEvaluator.applyEvents(
            events = events,
            resumedPackages = resumed,
            cursor = ForegroundPolicyEvaluator.EventCursor(),
            resumedActivities = activities,
            pausedMeansBackground = false
        )
        assertEquals(setOf("com.app"), resumed)
        assertEquals(1, activities["com.app.Main"]?.resumeCount)
    }

    @Test
    fun `evaluate skips SETTINGS_PROTECTED for miui securitycenter when App Lock activity is foreground`() {
        val appLockOnly = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                resumedPackages = setOf("com.miui.securitycenter"),
                resumedActivityClasses = setOf("com.miui.applicationlock.ConfirmAccessControl"),
                blockedApps = setOf("com.android.vending")
            )
        )
        assertNull(appLockOnly.blockedForegroundPackage)
        assertNull(appLockOnly.blockReason)

        val withBlockedApp = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                resumedPackages = setOf("com.miui.securitycenter", "com.android.vending"),
                resumedActivityClasses = setOf("com.miui.applicationlock.ConfirmAccessControl"),
                blockedApps = setOf("com.android.vending")
            )
        )
        assertEquals("com.android.vending", withBlockedApp.blockedForegroundPackage)
        assertEquals("APP_BLOCKED", withBlockedApp.blockReason)

        val nonAppLockSecurity = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                resumedPackages = setOf("com.miui.securitycenter"),
                resumedActivityClasses = setOf("com.miui.securityscan.MainActivity"),
                blockedApps = setOf("com.android.vending")
            )
        )
        assertEquals("com.miui.securitycenter", nonAppLockSecurity.blockedForegroundPackage)
        assertEquals("SETTINGS_PROTECTED", nonAppLockSecurity.blockReason)

        val unrelatedAppLockClass = ForegroundPolicyEvaluator.evaluate(
            evalInput(
                resumedPackages = setOf("com.miui.securitycenter"),
                resumedActivityClasses = setOf("com.other.applock.MainActivity"),
                blockedApps = setOf("com.android.vending")
            )
        )
        assertEquals("com.miui.securitycenter", unrelatedAppLockClass.blockedForegroundPackage)
        assertEquals("SETTINGS_PROTECTED", unrelatedAppLockClass.blockReason)
    }
}
